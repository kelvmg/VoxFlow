use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use crossbeam_channel::{bounded, select, Sender};
use jni::objects::{GlobalRef, JObject};
use jni::JNIEnv;

use crate::endpoint::Endpointer;
use crate::engine;

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

enum VoiceControlEvent {
    StreamError { capture_id: i32 },
}

// --- Optional auto-stop endpointing ------------------------------------------
/// Trailing silence after speech that triggers auto-stop.
const AUTO_STOP_SILENCE_MS: u64 = 2000;
/// If no speech is ever detected, auto-stop after this long.
const AUTO_STOP_NO_SPEECH_MS: u64 = 8000;

pub struct SendStream(#[allow(dead_code)] pub cpal::Stream);
unsafe impl Send for SendStream {}
unsafe impl Sync for SendStream {}

pub struct VoiceSessionState {
    pub stream: Option<SendStream>,
    pub audio_buffer: Arc<Mutex<Vec<f32>>>,
    pub jvm: Arc<jni::JavaVM>,
    pub target_ref: GlobalRef,
    /// True while the current recording runs; flipped off on stop/cancel so
    /// the auto-stop monitor (if any) exits.
    pub session_active: Arc<AtomicBool>,
    /// Shared cancellation flag for the most recent offline transcription job.
    /// Flipped on cancel, cleanup, or when a newer recording starts so multi-chunk
    /// transcription stops at the next chunk boundary instead of holding GLOBAL_ENGINE.
    pub transcribe_cancel: Arc<AtomicBool>,
    /// Identifier the Java side passed to `start_recording` for the capture
    /// that is currently running (or was last stopped). It is echoed back with
    /// the transcript and with a no-text notification, so a late result from an
    /// aborted dictation is never mistaken for the current one.
    pub capture_id: i32,
}

fn notify_status(env: &mut JNIEnv, obj: &JObject, msg: &str) {
    let res = env.with_local_frame(8, |env| {
        let jmsg = env.new_string(msg)?;
        env.call_method(
            obj,
            "onStatusUpdate",
            "(Ljava/lang/String;)V",
            &[(&jmsg).into()],
        )?;
        Ok::<(), jni::errors::Error>(())
    });
    if res.is_err() {
        let _ = env.exception_clear();
    }
}

pub(crate) fn notify_level(env: &mut JNIEnv, obj: &JObject, level: f32) {
    if env
        .call_method(obj, "onAudioLevel", "(F)V", &[level.into()])
        .is_err()
    {
        let _ = env.exception_clear();
    }
}

/// Forwards audio levels to Java from a helper thread that attaches to the JVM
/// once, keeping JNI calls and thread attach/detach churn out of the real-time
/// `cpal` audio callback.
pub(crate) fn spawn_level_reporter(
    jvm: Arc<jni::JavaVM>,
    target: GlobalRef,
) -> std::io::Result<Sender<f32>> {
    let (tx, rx) = bounded::<f32>(1);
    std::thread::Builder::new()
        .name("voxflow-levels".into())
        .spawn(move || {
            let mut attached = None;
            while let Ok(level) = rx.recv() {
                if attached.is_none() {
                    attached = jvm.attach_current_thread().ok();
                }
                if let Some(env) = attached.as_mut() {
                    notify_level(env, target.as_obj(), level);
                }
            }
        })?;
    Ok(tx)
}

/// Dedicated reporter for `voice_session` with a lossy level channel and a
/// separate reliable control channel so stream errors never panic on thread
/// creation inside the `cpal` callback and cannot be dropped by level updates.
fn spawn_voice_reporter(
    jvm: Arc<jni::JavaVM>,
    target: GlobalRef,
) -> std::io::Result<(Sender<f32>, Sender<VoiceControlEvent>)> {
    let (level_tx, level_rx) = bounded::<f32>(1);
    let (control_tx, control_rx) = bounded::<VoiceControlEvent>(4);
    let (ready_tx, ready_rx) = bounded::<bool>(1);
    let handle = std::thread::Builder::new()
        .name("voxflow-voice-events".into())
        .spawn(move || {
            let Ok(mut env) = jvm.attach_current_thread() else {
                let _ = ready_tx.send(false);
                return;
            };
            let _ = ready_tx.send(true);
            let mut levels_open = true;
            let mut control_open = true;
            while levels_open || control_open {
                // Always drain pending control events before level updates.
                while let Ok(event) = control_rx.try_recv() {
                    match event {
                        VoiceControlEvent::StreamError { capture_id } => {
                            notify_capture_error(&mut env, target.as_obj(), capture_id);
                        }
                    }
                }
                if levels_open && control_open {
                    select! {
                        recv(control_rx) -> msg => match msg {
                            Ok(VoiceControlEvent::StreamError { capture_id }) => {
                                notify_capture_error(&mut env, target.as_obj(), capture_id);
                            }
                            Err(_) => control_open = false,
                        },
                        recv(level_rx) -> msg => match msg {
                            Ok(level) => notify_level(&mut env, target.as_obj(), level),
                            Err(_) => levels_open = false,
                        },
                    }
                } else if control_open {
                    match control_rx.recv() {
                        Ok(VoiceControlEvent::StreamError { capture_id }) => {
                            notify_capture_error(&mut env, target.as_obj(), capture_id);
                        }
                        Err(_) => control_open = false,
                    }
                } else {
                    match level_rx.recv() {
                        Ok(level) => notify_level(&mut env, target.as_obj(), level),
                        Err(_) => levels_open = false,
                    }
                }
            }
        })?;
    if ready_rx.recv().ok() != Some(true) {
        let _ = handle.join();
        return Err(std::io::Error::new(
            std::io::ErrorKind::Other,
            "voice event reporter failed to attach to JVM",
        ));
    }
    Ok((level_tx, control_tx))
}

fn notify_text(env: &mut JNIEnv, obj: &JObject, text: &str, capture_id: i32) {
    let res = env.with_local_frame(8, |env| {
        let jtxt = env.new_string(text)?;
        env.call_method(
            obj,
            "onTextTranscribed",
            "(Ljava/lang/String;I)V",
            &[(&jtxt).into(), capture_id.into()],
        )?;
        Ok::<(), jni::errors::Error>(())
    });
    if res.is_err() {
        let _ = env.exception_clear();
    }
}

/// Tells Java that a capture produced no text, so the waiting state can be
/// cleared without touching a newer dictation.
fn notify_no_text(env: &mut JNIEnv, obj: &JObject, capture_id: i32) {
    if env
        .call_method(
            obj,
            "onTranscriptionFinished",
            "(I)V",
            &[capture_id.into()],
        )
        .is_err()
    {
        let _ = env.exception_clear();
    }
}

/// Reports a microphone/capture error tied to `capture_id` so a late failure
/// from a previous session never clears audio focus or UI of a newer one.
pub(crate) fn notify_capture_error(env: &mut JNIEnv, obj: &JObject, capture_id: i32) {
    if env
        .call_method(obj, "onCaptureError", "(I)V", &[capture_id.into()])
        .is_err()
    {
        let _ = env.exception_clear();
    }
}

pub fn init_session(
    env: &JNIEnv,
    target: JObject,
    preload: bool,
) -> Result<VoiceSessionState, String> {
    android_logger::init_once(
        android_logger::Config::default().with_max_level(log::LevelFilter::Info),
    );

    let vm = env
        .get_java_vm()
        .map_err(|e| format!("Failed to get JavaVM: {e}"))?;
    let vm_arc = Arc::new(vm);
    let target_ref = env
        .new_global_ref(&target)
        .map_err(|e| format!("Failed to ref target: {e}"))?;

    let state = VoiceSessionState {
        stream: None,
        audio_buffer: Arc::new(Mutex::new(Vec::new())),
        jvm: vm_arc.clone(),
        target_ref: target_ref.clone(),
        session_active: Arc::new(AtomicBool::new(false)),
        transcribe_cancel: Arc::new(AtomicBool::new(false)),
        capture_id: 0,
    };

    // Load engine in background
    if preload {
        if let Err(e) = std::thread::Builder::new()
            .name("voxflow-preload".into())
            .spawn(move || {
                let _ = engine::ensure_loaded_from_thread(&vm_arc, &target_ref);
            })
        {
            log::error!("Failed to spawn preload thread: {e}");
        }
    }

    Ok(state)
}

/// Begin microphone capture. With `auto_stop` set, a monitor thread watches
/// for trailing silence after speech (or a no-speech timeout) and invokes the
/// Java-side `onAutoStop()` callback, which is expected to stop the recording
/// the same way a manual tap would.
pub fn start_recording(
    mut env: JNIEnv,
    state: &mut VoiceSessionState,
    auto_stop: bool,
    capture_id: i32,
) {
    state.capture_id = capture_id;
    state.transcribe_cancel.store(true, Ordering::SeqCst);
    state.transcribe_cancel = Arc::new(AtomicBool::new(false));
    let host = cpal::default_host();
    let device = match host.default_input_device() {
        Some(d) => d,
        None => {
            log::error!("No microphone available");
            notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
            return;
        }
    };

    let config = cpal::StreamConfig {
        channels: 1,
        sample_rate: cpal::SampleRate(16000),
        buffer_size: cpal::BufferSize::Default,
    };

    lock_unpoisoned(&state.audio_buffer).clear();
    let buffer_clone = state.audio_buffer.clone();

    // End any previous session's monitor, then arm a fresh flag.
    state.session_active.store(false, Ordering::SeqCst);
    let session_active = Arc::new(AtomicBool::new(true));
    state.session_active = session_active.clone();

    let endpoint = if auto_stop {
        Some(Arc::new(Mutex::new(Endpointer::new())))
    } else {
        None
    };

    let (level_tx, control_tx) =
        match spawn_voice_reporter(state.jvm.clone(), state.target_ref.clone()) {
            Ok(channels) => channels,
            Err(e) => {
                session_active.store(false, Ordering::SeqCst);
                log::error!("Failed to spawn voice event reporter: {e}");
                notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
                return;
            }
        };
    let mut last_sent = Instant::now();
    let endpoint_cb = endpoint.clone();

    let err_active = session_active.clone();
    let err_control_tx = control_tx;

    let stream = device.build_input_stream(
        &config,
        move |data: &[f32], _: &_| {
            lock_unpoisoned(&buffer_clone).extend_from_slice(data);

            // compute RMS
            let mut sum = 0.0f32;
            for &x in data {
                sum += x * x;
            }
            let rms = (sum / (data.len().max(1) as f32)).sqrt();
            let level = (rms * 6.0).clamp(0.0, 1.0);

            if let Some(ep) = &endpoint_cb {
                lock_unpoisoned(ep).push(data);
            }

            // throttle updates without touching JNI on the audio thread
            if last_sent.elapsed() >= Duration::from_millis(50) {
                last_sent = Instant::now();
                let _ = level_tx.try_send(level);
            }
        },
        move |e| {
            log::error!("Stream err: {}", e);
            if err_active.swap(false, Ordering::SeqCst) {
                let _ = err_control_tx.try_send(VoiceControlEvent::StreamError { capture_id });
            }
        },
        None,
    );

    match stream {
        Ok(s) => {
            if let Err(e) = s.play() {
                session_active.store(false, Ordering::SeqCst);
                log::error!("Failed to start microphone stream: {}", e);
                notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
                return;
            }
            state.stream = Some(SendStream(s));
            notify_status(&mut env, state.target_ref.as_obj(), "Listening...");

            // Settings changed in the app since this process loaded the
            // model: reload while the user speaks rather than after.
            if engine::is_engine_loaded() && !engine::is_current() {
                let jvm = state.jvm.clone();
                let target_ref = state.target_ref.clone();
                let _ = std::thread::Builder::new()
                    .name("voxflow-reload".into())
                    .spawn(move || {
                        let _ = engine::ensure_loaded_from_thread(&jvm, &target_ref);
                    });
            }

            if let Some(ep) = endpoint {
                let jvm = state.jvm.clone();
                let target_ref = state.target_ref.clone();
                let started_at = Instant::now();
                let mon_active = session_active.clone();
                if let Err(e) = std::thread::Builder::new()
                    .name("voxflow-autostop".into())
                    .spawn(move || loop {
                        std::thread::sleep(Duration::from_millis(100));
                        if !mon_active.load(Ordering::SeqCst) {
                            return;
                        }
                        let (speech, silence_ms) = {
                            let ep = lock_unpoisoned(&ep);
                            (ep.speech_started(), ep.silence_ms())
                        };
                        let done = (speech && silence_ms >= AUTO_STOP_SILENCE_MS)
                            || (!speech
                                && started_at.elapsed()
                                    >= Duration::from_millis(AUTO_STOP_NO_SPEECH_MS));
                        if done {
                            // Claim the session so a simultaneous manual stop and
                            // this monitor can't both fire.
                            if mon_active.swap(false, Ordering::SeqCst) {
                                if let Ok(mut env) = jvm.attach_current_thread() {
                                    if env
                                        .call_method(
                                            target_ref.as_obj(),
                                            "onAutoStop",
                                            "()V",
                                            &[],
                                        )
                                        .is_err()
                                    {
                                        let _ = env.exception_clear();
                                    }
                                }
                            }
                            return;
                        }
                    })
                {
                    log::error!("Failed to spawn auto-stop monitor: {e}");
                    session_active.store(false, Ordering::SeqCst);
                    state.stream = None;
                    lock_unpoisoned(&state.audio_buffer).clear();
                    notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
                    return;
                }
            }
        }
        Err(e) => {
            session_active.store(false, Ordering::SeqCst);
            log::error!("Failed to open microphone: {}", e);
            notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
        }
    }
}

pub fn stop_recording(mut env: JNIEnv, state: &mut VoiceSessionState) {
    // Drop the stream to stop recording; end the auto-stop monitor if running.
    state.session_active.store(false, Ordering::SeqCst);
    state.stream = None;

    let buffer = std::mem::take(&mut *lock_unpoisoned(&state.audio_buffer));
    // Fixed here, before the worker thread starts: a newer dictation may
    // overwrite `state.capture_id` while this one is still transcribing.
    let capture_id = state.capture_id;

    // Guard against empty buffer (mic permission denied, instant stop, etc.)
    if buffer.is_empty() {
        notify_status(
            &mut env,
            state.target_ref.as_obj(),
            "Error: no audio recorded. Check microphone permissions.",
        );
        notify_no_text(&mut env, state.target_ref.as_obj(), capture_id);
        return;
    }

    let jvm = state.jvm.clone();
    let target_ref = state.target_ref.clone();
    let cancel_flag = state.transcribe_cancel.clone();

    notify_status(&mut env, target_ref.as_obj(), "Transcribing...");

    let spawn_result = std::thread::Builder::new()
        .name("voxflow-transcribe".into())
        .spawn(move || {
            if cancel_flag.load(Ordering::Acquire) {
                return;
            }
            let mut env = match jvm.attach_current_thread() {
                Ok(e) => e,
                Err(_) => return,
            };
            let obj = target_ref.as_obj();

            // Wait for the engine if it is still loading, or reload it if the
            // model settings changed since it was loaded.
            if !engine::is_current() {
                if let Err(_) = engine::ensure_loaded(&mut env, obj) {
                    if !cancel_flag.load(Ordering::Acquire) {
                        notify_no_text(&mut env, obj, capture_id);
                    }
                    return;
                }
            }

            if cancel_flag.load(Ordering::Acquire) {
                return;
            }

            if let Some(eng_arc) = engine::get_engine() {
                let res = engine::transcribe_speech_cancellable(&eng_arc, buffer, &cancel_flag);

                match res {
                    Ok(Some(text)) => {
                        notify_status(&mut env, obj, "Ready");
                        notify_text(&mut env, obj, &text, capture_id);
                    }
                    Ok(None) => {
                        log::info!("transcription canceled for capture {}", capture_id);
                    }
                    Err(e) => {
                        notify_status(&mut env, obj, &format!("Error: {}", e));
                        notify_no_text(&mut env, obj, capture_id);
                    }
                }
            } else {
                notify_status(&mut env, obj, "Error: model not loaded");
                notify_no_text(&mut env, obj, capture_id);
            }
        });
    if let Err(e) = spawn_result {
        log::error!("Failed to spawn transcription thread: {e}");
        notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
    }
}

pub fn cancel_recording(mut env: JNIEnv, state: &mut VoiceSessionState) {
    state.session_active.store(false, Ordering::SeqCst);
    state.transcribe_cancel.store(true, Ordering::SeqCst);
    state.stream = None;
    lock_unpoisoned(&state.audio_buffer).clear();
    notify_status(&mut env, state.target_ref.as_obj(), "Canceled");
}
