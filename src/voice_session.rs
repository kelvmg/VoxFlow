use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use crossbeam_channel::{bounded, select, Sender};
use jni::objects::{GlobalRef, JObject};
use jni::JNIEnv;

use crate::engine;

/// Upper bound for in-memory ordinary dictation / dialogue audio capture:
/// 10 minutes at 16 kHz mono (~36.6 MiB of f32 samples). Prevents unbounded
/// RAM growth if recording is left running indefinitely.
pub const MAX_CAPTURE_SAMPLES: usize = 10 * 60 * 16_000;

/// Typed capture status codes shared with `NativeCaptureStatus.java`.
pub const CAPTURE_STATUS_LISTENING: i32 = 1;
pub const CAPTURE_STATUS_TRANSCRIBING: i32 = 2;
pub const CAPTURE_STATUS_READY: i32 = 3;
pub const CAPTURE_STATUS_CANCELED: i32 = 4;
pub const CAPTURE_STATUS_ERROR_NO_AUDIO: i32 = 5;
pub const CAPTURE_STATUS_ERROR_MODEL_LOAD: i32 = 6;
pub const CAPTURE_STATUS_ERROR_TRANSCRIBE: i32 = 7;
pub const CAPTURE_STATUS_BUFFER_LIMIT_REACHED: i32 = 8;

/// Appends captured PCM samples up to `cap` samples. Returns `true` once the
/// buffer has reached `cap` (including when already full).
pub(crate) fn append_capture_samples(buf: &mut Vec<f32>, data: &[f32], cap: usize) -> bool {
    if buf.len() >= cap {
        return true;
    }
    let remaining = cap - buf.len();
    let take = data.len().min(remaining);
    buf.extend_from_slice(&data[..take]);
    buf.len() >= cap
}

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

enum VoiceControlEvent {
    StreamError { capture_id: i32 },
    BufferLimitReached { capture_id: i32 },
}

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

/// Reports a typed capture-scoped status tied to `capture_id` so late events
/// from an aborted or older dictation can never interfere with a newer one.
pub(crate) fn notify_capture_status(
    env: &mut JNIEnv,
    obj: &JObject,
    capture_id: i32,
    status_code: i32,
    detail: &str,
) {
    let res = env.with_local_frame(8, |env| {
        let jdetail = env.new_string(detail)?;
        env.call_method(
            obj,
            "onCaptureStatus",
            "(IILjava/lang/String;)V",
            &[capture_id.into(), status_code.into(), (&jdetail).into()],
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
                    dispatch_control_event(&mut env, target.as_obj(), event);
                }
                if levels_open && control_open {
                    select! {
                        recv(control_rx) -> msg => match msg {
                            Ok(event) => dispatch_control_event(&mut env, target.as_obj(), event),
                            Err(_) => control_open = false,
                        },
                        recv(level_rx) -> msg => match msg {
                            Ok(level) => notify_level(&mut env, target.as_obj(), level),
                            Err(_) => levels_open = false,
                        },
                    }
                } else if control_open {
                    match control_rx.recv() {
                        Ok(event) => dispatch_control_event(&mut env, target.as_obj(), event),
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

fn dispatch_control_event(env: &mut JNIEnv, obj: &JObject, event: VoiceControlEvent) {
    match event {
        VoiceControlEvent::StreamError { capture_id } => {
            notify_capture_error(env, obj, capture_id);
        }
        VoiceControlEvent::BufferLimitReached { capture_id } => {
            notify_capture_status(env, obj, capture_id, CAPTURE_STATUS_BUFFER_LIMIT_REACHED, "");
        }
    }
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

/// Begin manual microphone capture for the keyboard service.
pub fn start_recording(
    env: JNIEnv,
    state: &mut VoiceSessionState,
    capture_id: i32,
) {
    start_recording_with_override(env, state, capture_id, None, None);
}

/// Begin manual microphone capture with an optional per-session model and
/// language override (used by the two-way Dialogue Translator without altering
/// the keyboard's marker files on disk).
pub fn start_recording_with_override(
    mut env: JNIEnv,
    state: &mut VoiceSessionState,
    capture_id: i32,
    model_override: Option<String>,
    language_override: Option<String>,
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

    let err_active = session_active.clone();
    let err_control_tx = control_tx.clone();
    let limit_notified = Arc::new(AtomicBool::new(false));
    let limit_control_tx = control_tx;

    let stream = device.build_input_stream(
        &config,
        move |data: &[f32], _: &_| {
            let limit_hit = {
                let mut buf = lock_unpoisoned(&buffer_clone);
                append_capture_samples(&mut buf, data, MAX_CAPTURE_SAMPLES)
            };
            if limit_hit && !limit_notified.swap(true, Ordering::SeqCst) {
                log::warn!(
                    "Capture {} reached max buffer limit ({} samples); stopping capture",
                    capture_id,
                    MAX_CAPTURE_SAMPLES
                );
                let _ = limit_control_tx
                    .try_send(VoiceControlEvent::BufferLimitReached { capture_id });
            }

            // compute RMS
            let mut sum = 0.0f32;
            for &x in data {
                sum += x * x;
            }
            let rms = (sum / (data.len().max(1) as f32)).sqrt();
            let level = (rms * 6.0).clamp(0.0, 1.0);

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
            notify_capture_status(
                &mut env,
                state.target_ref.as_obj(),
                capture_id,
                CAPTURE_STATUS_LISTENING,
                "",
            );

            // Settings changed in the app since this process loaded the
            // model: reload while the user speaks rather than after.
            if let Some(model_file) = model_override {
                let jvm = state.jvm.clone();
                let target_ref = state.target_ref.clone();
                let _ = std::thread::Builder::new()
                    .name("voxflow-dialogue-load".into())
                    .spawn(move || {
                        let _ = engine::ensure_loaded_for_from_thread(
                            &jvm,
                            &target_ref,
                            &model_file,
                            language_override,
                        );
                    });
            } else if engine::is_engine_loaded() && !engine::is_current() {
                let jvm = state.jvm.clone();
                let target_ref = state.target_ref.clone();
                let _ = std::thread::Builder::new()
                    .name("voxflow-reload".into())
                    .spawn(move || {
                        let _ = engine::ensure_loaded_from_thread(&jvm, &target_ref);
                    });
            }
        }
        Err(e) => {
            session_active.store(false, Ordering::SeqCst);
            log::error!("Failed to open microphone: {}", e);
            notify_capture_error(&mut env, state.target_ref.as_obj(), capture_id);
        }
    }
}

pub fn stop_recording(env: JNIEnv, state: &mut VoiceSessionState) {
    stop_recording_with_override(env, state, None, None);
}

pub fn stop_recording_with_override(
    mut env: JNIEnv,
    state: &mut VoiceSessionState,
    model_override: Option<String>,
    language_override: Option<String>,
) {
    // Drop the stream to stop recording; end the auto-stop monitor if running.
    state.session_active.store(false, Ordering::SeqCst);
    state.stream = None;

    let buffer = std::mem::take(&mut *lock_unpoisoned(&state.audio_buffer));
    // Fixed here, before the worker thread starts: a newer dictation may
    // overwrite `state.capture_id` while this one is still transcribing.
    let capture_id = state.capture_id;

    // Guard against empty buffer (mic permission denied, instant stop, etc.)
    if buffer.is_empty() {
        notify_capture_status(
            &mut env,
            state.target_ref.as_obj(),
            capture_id,
            CAPTURE_STATUS_ERROR_NO_AUDIO,
            "no audio recorded",
        );
        return;
    }

    let jvm = state.jvm.clone();
    let target_ref = state.target_ref.clone();
    let cancel_flag = state.transcribe_cancel.clone();

    notify_capture_status(
        &mut env,
        target_ref.as_obj(),
        capture_id,
        CAPTURE_STATUS_TRANSCRIBING,
        "",
    );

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

            // Atomically acquire a strong Arc<Mutex<Engine>> (loading if needed)
            // so concurrent memory trim cannot evict the model before we run.
            let load_res = if let Some(ref model_file) = model_override {
                engine::ensure_loaded_for(&mut env, obj, model_file, language_override)
            } else if let Some(eng) = engine::acquire_if_current() {
                Ok(eng)
            } else {
                engine::ensure_loaded(&mut env, obj)
            };
            let eng_arc = match load_res {
                Ok(eng) => eng,
                Err(err) => {
                    if !cancel_flag.load(Ordering::Acquire) {
                        notify_capture_status(
                            &mut env,
                            obj,
                            capture_id,
                            CAPTURE_STATUS_ERROR_MODEL_LOAD,
                            &err,
                        );
                    }
                    return;
                }
            };

            if cancel_flag.load(Ordering::Acquire) {
                return;
            }

            let res = engine::transcribe_speech_cancellable(&eng_arc, buffer, &cancel_flag);
            match res {
                Ok(Some(text)) => {
                    notify_capture_status(&mut env, obj, capture_id, CAPTURE_STATUS_READY, "");
                    notify_text(&mut env, obj, &text, capture_id);
                }
                Ok(None) => {
                    log::info!("transcription canceled for capture {}", capture_id);
                }
                Err(e) => {
                    notify_capture_status(
                        &mut env,
                        obj,
                        capture_id,
                        CAPTURE_STATUS_ERROR_TRANSCRIBE,
                        &e,
                    );
                }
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
    let _ = std::mem::take(&mut *lock_unpoisoned(&state.audio_buffer));
    notify_capture_status(
        &mut env,
        state.target_ref.as_obj(),
        state.capture_id,
        CAPTURE_STATUS_CANCELED,
        "",
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn append_capture_samples_stops_at_cap() {
        let mut buf = Vec::new();
        assert!(!append_capture_samples(&mut buf, &[1.0, 2.0, 3.0], 5));
        assert_eq!(buf, vec![1.0, 2.0, 3.0]);

        assert!(append_capture_samples(&mut buf, &[4.0, 5.0, 6.0, 7.0], 5));
        assert_eq!(buf, vec![1.0, 2.0, 3.0, 4.0, 5.0]);

        // Subsequent appends are no-ops and keep reporting the cap.
        assert!(append_capture_samples(&mut buf, &[8.0, 9.0], 5));
        assert_eq!(buf.len(), 5);
    }

    #[test]
    fn append_capture_samples_exact_boundary() {
        let mut buf = Vec::new();
        assert!(append_capture_samples(&mut buf, &[0.5; 4], 4));
        assert_eq!(buf.len(), 4);
    }
}
