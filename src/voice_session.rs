use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use crossbeam_channel::{bounded, Sender};
use jni::objects::{GlobalRef, JObject};
use jni::JNIEnv;

use crate::endpoint::Endpointer;
use crate::engine;

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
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
    /// Identifier the Java side passed to `start_recording` for the capture
    /// that is currently running (or was last stopped). It is echoed back with
    /// the transcript and with a no-text notification, so a late result from an
    /// aborted dictation is never mistaken for the current one.
    pub capture_id: i32,
}

fn notify_status(env: &mut JNIEnv, obj: &JObject, msg: &str) {
    if let Ok(jmsg) = env.new_string(msg) {
        if env
            .call_method(
                obj,
                "onStatusUpdate",
                "(Ljava/lang/String;)V",
                &[(&jmsg).into()],
            )
            .is_err()
        {
            let _ = env.exception_clear();
        }
    } else {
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
pub(crate) fn spawn_level_reporter(jvm: Arc<jni::JavaVM>, target: GlobalRef) -> Sender<f32> {
    let (tx, rx) = bounded::<f32>(1);
    let _ = std::thread::Builder::new()
        .name("voxflow-levels".into())
        .spawn(move || {
            let Ok(mut env) = jvm.attach_current_thread() else {
                return;
            };
            while let Ok(level) = rx.recv() {
                notify_level(&mut env, target.as_obj(), level);
            }
        });
    tx
}

fn notify_text(env: &mut JNIEnv, obj: &JObject, text: &str, capture_id: i32) {
    if let Ok(jtxt) = env.new_string(text) {
        if env
            .call_method(
                obj,
                "onTextTranscribed",
                "(Ljava/lang/String;I)V",
                &[(&jtxt).into(), capture_id.into()],
            )
            .is_err()
        {
            let _ = env.exception_clear();
        }
    } else {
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
        capture_id: 0,
    };

    // Load engine in background
    if preload {
        std::thread::spawn(move || {
            let _ = engine::ensure_loaded_from_thread(&vm_arc, &target_ref);
        });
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
    let host = cpal::default_host();
    let device = match host.default_input_device() {
        Some(d) => d,
        None => {
            notify_status(
                &mut env,
                state.target_ref.as_obj(),
                "Error: no microphone available. Check permissions.",
            );
            notify_no_text(&mut env, state.target_ref.as_obj(), capture_id);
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

    let level_tx = spawn_level_reporter(state.jvm.clone(), state.target_ref.clone());
    let mut last_sent = Instant::now();
    let endpoint_cb = endpoint.clone();

    let err_active = session_active.clone();
    let err_jvm = state.jvm.clone();
    let err_target = state.target_ref.clone();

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
                let jvm = err_jvm.clone();
                let target = err_target.clone();
                let msg = format!("Error: microphone stream failed: {}", e);
                std::thread::spawn(move || {
                    if let Ok(mut env) = jvm.attach_current_thread() {
                        notify_status(&mut env, target.as_obj(), &msg);
                        notify_no_text(&mut env, target.as_obj(), capture_id);
                    }
                });
            }
        },
        None,
    );

    match stream {
        Ok(s) => {
            if let Err(e) = s.play() {
                session_active.store(false, Ordering::SeqCst);
                log::error!("Failed to start microphone stream: {}", e);
                notify_status(
                    &mut env,
                    state.target_ref.as_obj(),
                    &format!("Error: failed to start microphone: {}", e),
                );
                notify_no_text(&mut env, state.target_ref.as_obj(), capture_id);
                return;
            }
            state.stream = Some(SendStream(s));
            notify_status(&mut env, state.target_ref.as_obj(), "Listening...");

            // Settings changed in the app since this process loaded the
            // model: reload while the user speaks rather than after.
            if engine::is_engine_loaded() && !engine::is_current() {
                let jvm = state.jvm.clone();
                let target_ref = state.target_ref.clone();
                std::thread::spawn(move || {
                    let _ = engine::ensure_loaded_from_thread(&jvm, &target_ref);
                });
            }

            if let Some(ep) = endpoint {
                let jvm = state.jvm.clone();
                let target_ref = state.target_ref.clone();
                let started_at = Instant::now();
                std::thread::spawn(move || loop {
                    std::thread::sleep(Duration::from_millis(100));
                    if !session_active.load(Ordering::SeqCst) {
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
                        if session_active.swap(false, Ordering::SeqCst) {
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
                });
            }
        }
        Err(e) => {
            session_active.store(false, Ordering::SeqCst);
            notify_status(
                &mut env,
                state.target_ref.as_obj(),
                &format!("Error: failed to open microphone: {}", e),
            );
            notify_no_text(&mut env, state.target_ref.as_obj(), capture_id);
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

    notify_status(&mut env, target_ref.as_obj(), "Transcribing...");

    std::thread::spawn(move || {
        let mut env = match jvm.attach_current_thread() {
            Ok(e) => e,
            Err(_) => return,
        };
        let obj = target_ref.as_obj();

        // Wait for the engine if it is still loading, or reload it if the
        // model settings changed since it was loaded.
        if !engine::is_current() {
            if let Err(_) = engine::ensure_loaded(&mut env, obj) {
                notify_no_text(&mut env, obj, capture_id);
                return;
            }
        }

        if let Some(eng_arc) = engine::get_engine() {
            let res = engine::transcribe_speech(&eng_arc, buffer);

            match res {
                Ok(text) => {
                    notify_status(&mut env, obj, "Ready");
                    notify_text(&mut env, obj, &text, capture_id);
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
}

pub fn cancel_recording(mut env: JNIEnv, state: &mut VoiceSessionState) {
    state.session_active.store(false, Ordering::SeqCst);
    state.stream = None;
    lock_unpoisoned(&state.audio_buffer).clear();
    notify_status(&mut env, state.target_ref.as_obj(), "Canceled");
}
