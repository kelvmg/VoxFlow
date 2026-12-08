//! Native backend for `VoiceRecognitionService`, the `android.speech.RecognitionService`
//! implementation that lets *other* keyboards/apps (SwiftKey, Gboard, …) use this app
//! as their offline speech-to-text provider via the system `SpeechRecognizer` API.
//!
//! Unlike the IME / `RecognizeActivity` surfaces (which have their own UI and a manual
//! "tap to stop" control via `voice_session`), a `RecognitionService` has no UI of its
//! own: the calling keyboard expects *us* to decide when the user has finished speaking.
//! So this module adds trailing-silence endpointing on top of the same `engine` model,
//! and finalises automatically (it also honours an explicit `stopListening`/`cancel`).

use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::{Duration, Instant};

use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use crossbeam_channel::{bounded, select, Sender};
use jni::objects::{GlobalRef, JClass, JObject};
use jni::JNIEnv;
use once_cell::sync::Lazy;

use crate::endpoint::Endpointer;
use crate::engine;
use crate::voice_session::SendStream;

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

enum ServiceControlEvent {
    BeginningOfSpeech,
    StreamError(Arc<Endpoint>, Arc<Mutex<Option<SendStream>>>),
}

// --- Endpointing tuning ------------------------------------------------------
// Speech detection itself lives in `endpoint`. Finalisation always transcribes
// whatever was captured, so endpointing only affects the auto-stop *timing*,
// never whether text is returned.
//
/// Trailing silence after speech that triggers auto-finalisation.
const SILENCE_MS: u64 = 1500;
/// If no speech is ever detected, finalise after this long anyway.
const NO_SPEECH_TIMEOUT_MS: u64 = 7000;
/// Hard cap on a single utterance (the engine internally chunks long audio).
const MAX_SESSION_MS: u64 = 60000;
/// Throttle interval for `rmsChanged` UI callbacks.
const LEVEL_UPDATE_MS: u64 = 50;

// Mirror of android.speech.SpeechRecognizer error codes we report.
const ERROR_AUDIO: i32 = 3;
const ERROR_SERVER: i32 = 4;
const ERROR_NO_MATCH: i32 = 7;

/// State shared between the audio callback, the endpoint-monitor thread and the
/// finaliser. Deliberately does NOT hold the cpal stream, to avoid an Arc cycle
/// (the stream's callback holds an `Arc<Endpoint>`).
struct Endpoint {
    audio_buffer: Mutex<Vec<f32>>,
    endpointer: Mutex<Endpointer>,
    last_level_sent: Mutex<Instant>,
    reporter_join: Mutex<Option<std::thread::JoinHandle<()>>>,
    finalized: AtomicBool,
    cancelled: AtomicBool,
    started_at: Instant,
    jvm: Arc<jni::JavaVM>,
    target: GlobalRef,
}

struct Session {
    shared: Arc<Endpoint>,
    stream: Arc<Mutex<Option<SendStream>>>,
}

static SESSION: Lazy<Mutex<Option<Session>>> = Lazy::new(|| Mutex::new(None));

// --- JNI callbacks into VoiceRecognitionService -------------------------------

fn call_void(env: &mut JNIEnv, obj: &JObject, method: &str) {
    if env.call_method(obj, method, "()V", &[]).is_err() {
        let _ = env.exception_clear();
    }
}

fn call_rms(env: &mut JNIEnv, obj: &JObject, rms_db: f32) {
    if env
        .call_method(obj, "onRmsChanged", "(F)V", &[rms_db.into()])
        .is_err()
    {
        let _ = env.exception_clear();
    }
}

fn call_error(env: &mut JNIEnv, obj: &JObject, code: i32) {
    if env
        .call_method(obj, "onError", "(I)V", &[code.into()])
        .is_err()
    {
        let _ = env.exception_clear();
    }
}

fn call_results(env: &mut JNIEnv, obj: &JObject, text: &str) {
    let res = env.with_local_frame(8, |env| {
        let jtxt = env.new_string(text)?;
        env.call_method(
            obj,
            "onResults",
            "(Ljava/lang/String;)V",
            &[(&jtxt).into()],
        )?;
        Ok::<(), jni::errors::Error>(())
    });
    if res.is_err() {
        let _ = env.exception_clear();
    }
}

fn spawn_callback_reporter(
    shared: Arc<Endpoint>,
) -> std::io::Result<(
    Sender<f32>,
    Sender<ServiceControlEvent>,
    Sender<bool>,
    std::thread::JoinHandle<()>,
)> {
    let (rms_tx, rms_rx) = bounded::<f32>(1);
    let (control_tx, control_rx) = bounded::<ServiceControlEvent>(4);
    let (ready_tx, ready_rx) = bounded::<bool>(1);
    let (start_tx, start_rx) = bounded::<bool>(1);
    let handle = std::thread::Builder::new()
        .name("voxflow-recog-events".into())
        .spawn(move || {
            let Ok(mut env) = shared.jvm.attach_current_thread() else {
                let _ = ready_tx.send(false);
                return;
            };
            let _ = ready_tx.send(true);
            // Wait until startListening publishes the session and spawns the
            // monitor, then emit onReadyForSpeech strictly before any queued
            // onBeginningOfSpeech / RMS / StreamError callbacks.
            if start_rx.recv().ok() != Some(true) {
                return;
            }
            if !shared.cancelled.load(Ordering::SeqCst) {
                call_void(&mut env, shared.target.as_obj(), "onReadyForSpeech");
            }
            let handle_control = |env: &mut JNIEnv, event: ServiceControlEvent| match event {
                ServiceControlEvent::BeginningOfSpeech => {
                    if !shared.cancelled.load(Ordering::SeqCst) {
                        call_void(env, shared.target.as_obj(), "onBeginningOfSpeech");
                    }
                }
                ServiceControlEvent::StreamError(shared_for_err, stream_for_err) => {
                    *lock_unpoisoned(&stream_for_err) = None;
                    if !shared_for_err.cancelled.load(Ordering::SeqCst) {
                        call_error(env, shared_for_err.target.as_obj(), ERROR_AUDIO);
                    }
                    clear_session(&shared_for_err);
                }
            };
            let mut rms_open = true;
            let mut control_open = true;
            while rms_open || control_open {
                while let Ok(event) = control_rx.try_recv() {
                    handle_control(&mut env, event);
                }
                if rms_open && control_open {
                    select! {
                        recv(control_rx) -> msg => match msg {
                            Ok(event) => handle_control(&mut env, event),
                            Err(_) => control_open = false,
                        },
                        recv(rms_rx) -> msg => match msg {
                            Ok(rms_db) => {
                                if !shared.cancelled.load(Ordering::SeqCst) {
                                    call_rms(&mut env, shared.target.as_obj(), rms_db);
                                }
                            }
                            Err(_) => rms_open = false,
                        },
                    }
                } else if control_open {
                    match control_rx.recv() {
                        Ok(event) => handle_control(&mut env, event),
                        Err(_) => control_open = false,
                    }
                } else {
                    match rms_rx.recv() {
                        Ok(rms_db) => {
                            if !shared.cancelled.load(Ordering::SeqCst) {
                                call_rms(&mut env, shared.target.as_obj(), rms_db);
                            }
                        }
                        Err(_) => rms_open = false,
                    }
                }
            }
        })?;
    if ready_rx.recv().ok() != Some(true) {
        let _ = handle.join();
        return Err(std::io::Error::new(
            std::io::ErrorKind::Other,
            "recognition event reporter failed to attach to JVM",
        ));
    }
    Ok((rms_tx, control_tx, start_tx, handle))
}

// --- JNI entry points ---------------------------------------------------------

/// Called from `onCreate`. Warms up the model in the background so the first
/// recognition after a cold bind is as fast as possible.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_VoiceRecognitionService_initNative(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
) {
    android_logger::init_once(
        android_logger::Config::default().with_max_level(log::LevelFilter::Info),
    );

    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(_) => return,
    };
    let target_ref = match env.new_global_ref(&service) {
        Ok(r) => r,
        Err(_) => return,
    };

    if let Err(e) = std::thread::Builder::new()
        .name("voxflow-recog-preload".into())
        .spawn(move || {
            let _ = engine::ensure_loaded_from_thread(&jvm, &target_ref);
        })
    {
        log::error!("Failed to spawn recognition preload thread: {e}");
    }
}

/// Called from `onStartListening`. Begins microphone capture and arms the
/// silence-based endpoint monitor.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_VoiceRecognitionService_startListening(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
) {
    let jvm = match env.get_java_vm() {
        Ok(vm) => Arc::new(vm),
        Err(_) => return,
    };
    let target = match env.new_global_ref(&service) {
        Ok(r) => r,
        Err(_) => return,
    };

    // Tear down any session that is still around (e.g. the keyboard called
    // startListening twice without cancel) so its monitor/finaliser can never
    // deliver stale results to this new session.
    {
        let mut guard = lock_unpoisoned(&SESSION);
        if let Some(old) = guard.take() {
            old.shared.cancelled.store(true, Ordering::SeqCst);
            old.shared.finalized.store(true, Ordering::SeqCst);
            *lock_unpoisoned(&old.stream) = None;
        }
    }

    let now = Instant::now();
    let shared = Arc::new(Endpoint {
        audio_buffer: Mutex::new(Vec::new()),
        endpointer: Mutex::new(Endpointer::new()),
        last_level_sent: Mutex::new(now),
        reporter_join: Mutex::new(None),
        finalized: AtomicBool::new(false),
        cancelled: AtomicBool::new(false),
        started_at: now,
        jvm: jvm.clone(),
        target,
    });
    let stream_holder: Arc<Mutex<Option<SendStream>>> = Arc::new(Mutex::new(None));

    // Open the microphone (16 kHz mono, matching the model + voice_session).
    let host = cpal::default_host();
    let device = match host.default_input_device() {
        Some(d) => d,
        None => {
            if let Ok(mut env2) = jvm.attach_current_thread() {
                call_error(&mut env2, shared.target.as_obj(), ERROR_AUDIO);
            }
            return;
        }
    };
    let config = cpal::StreamConfig {
        channels: 1,
        sample_rate: cpal::SampleRate(16000),
        buffer_size: cpal::BufferSize::Default,
    };

    let (rms_tx, control_tx, start_tx, reporter_handle) =
        match spawn_callback_reporter(shared.clone()) {
            Ok(reporter) => reporter,
            Err(e) => {
                log::error!("Failed to spawn recognition event reporter: {e}");
                if let Ok(mut env2) = jvm.attach_current_thread() {
                    call_error(&mut env2, shared.target.as_obj(), ERROR_AUDIO);
                }
                return;
            }
        };
    *lock_unpoisoned(&shared.reporter_join) = Some(reporter_handle);

    let cb_shared = shared.clone();
    let cb_control_tx = control_tx.clone();
    let err_shared = shared.clone();
    let err_stream = stream_holder.clone();
    let stream = device.build_input_stream(
        &config,
        move |data: &[f32], _: &_| audio_callback(&cb_shared, &rms_tx, &cb_control_tx, data),
        move |e| {
            log::error!("RecognitionService stream error: {}", e);
            if err_shared
                .finalized
                .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                .is_ok()
            {
                let _ = control_tx.try_send(ServiceControlEvent::StreamError(
                    err_shared.clone(),
                    err_stream.clone(),
                ));
            }
        },
        None,
    );

    match stream {
        Ok(s) => {
            if let Err(e) = s.play() {
                let _ = start_tx.send(false);
                log::error!("Failed to start microphone stream: {}", e);
                if let Ok(mut env2) = jvm.attach_current_thread() {
                    call_error(&mut env2, shared.target.as_obj(), ERROR_AUDIO);
                }
                return;
            }
            *lock_unpoisoned(&stream_holder) = Some(SendStream(s));
        }
        Err(e) => {
            let _ = start_tx.send(false);
            log::error!("Failed to open microphone: {}", e);
            if let Ok(mut env2) = jvm.attach_current_thread() {
                call_error(&mut env2, shared.target.as_obj(), ERROR_AUDIO);
            }
            return;
        }
    }

    // Publish the session under the SESSION lock only if the stream did not
    // already fail right after `play()`.
    {
        let mut guard = lock_unpoisoned(&SESSION);
        if shared.finalized.load(Ordering::SeqCst) || shared.cancelled.load(Ordering::SeqCst) {
            *lock_unpoisoned(&stream_holder) = None;
            let _ = start_tx.send(false);
            if !shared.cancelled.load(Ordering::SeqCst) {
                if let Ok(mut env2) = jvm.attach_current_thread() {
                    call_error(&mut env2, shared.target.as_obj(), ERROR_AUDIO);
                }
            }
            return;
        }
        *guard = Some(Session {
            shared: shared.clone(),
            stream: stream_holder.clone(),
        });
    }

    // Endpoint monitor (required to enforce silence and 60 s limits).
    let mon_shared = shared.clone();
    let mon_stream = stream_holder.clone();
    if let Err(e) = std::thread::Builder::new()
        .name("voxflow-recog-monitor".into())
        .spawn(move || endpoint_monitor(mon_shared, mon_stream))
    {
        log::error!("Failed to spawn endpoint monitor: {e}");
        shared.finalized.store(true, Ordering::SeqCst);
        *lock_unpoisoned(&stream_holder) = None;
        clear_session(&shared);
        let _ = start_tx.send(false);
        if let Ok(mut env2) = jvm.attach_current_thread() {
            call_error(&mut env2, shared.target.as_obj(), ERROR_AUDIO);
        }
        return;
    }

    // Release the callback reporter so onReadyForSpeech is delivered strictly
    // before any buffered onBeginningOfSpeech, RMS or StreamError callbacks.
    let _ = start_tx.send(true);
}

/// Called from `onStopListening`: the keyboard asked us to finish now. Finalise
/// with whatever we've captured so far.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_VoiceRecognitionService_stopListening(
    mut env: JNIEnv,
    _class: JClass,
) {
    let session = lock_unpoisoned(&SESSION)
        .as_ref()
        .map(|s| (s.shared.clone(), s.stream.clone()));
    if let Some((shared, stream)) = session {
        let shared_for_err = shared.clone();
        let stream_for_err = stream.clone();
        if let Err(e) = std::thread::Builder::new()
            .name("voxflow-recog-finalize".into())
            .spawn(move || finalize(shared, stream))
        {
            log::error!("Failed to spawn recognition finalizer thread: {e}");
            if shared_for_err
                .finalized
                .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
                .is_ok()
            {
                *lock_unpoisoned(&stream_for_err) = None;
                call_error(&mut env, shared_for_err.target.as_obj(), ERROR_SERVER);
                clear_session(&shared_for_err);
            }
        }
    }
}

/// Called from `onCancel`: discard everything, return nothing.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_VoiceRecognitionService_cancelNative(
    _env: JNIEnv,
    _class: JClass,
) {
    let mut guard = lock_unpoisoned(&SESSION);
    if let Some(session) = guard.as_ref() {
        session.shared.cancelled.store(true, Ordering::SeqCst);
        session.shared.finalized.store(true, Ordering::SeqCst);
        *lock_unpoisoned(&session.stream) = None;
    }
    *guard = None;
}

/// Called from `onDestroy`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_VoiceRecognitionService_destroyNative(
    env: JNIEnv,
    class: JClass,
) {
    Java_dev_voxflow_app_VoiceRecognitionService_cancelNative(env, class);
}

// --- Audio + endpointing ------------------------------------------------------

fn audio_callback(
    shared: &Arc<Endpoint>,
    rms_tx: &Sender<f32>,
    control_tx: &Sender<ServiceControlEvent>,
    data: &[f32],
) {
    if shared.finalized.load(Ordering::SeqCst) {
        return;
    }

    lock_unpoisoned(&shared.audio_buffer).extend_from_slice(data);

    // RMS -> smoothed level in 0..1 (same scaling as voice_session).
    let mut sum = 0.0f32;
    for &x in data {
        sum += x * x;
    }
    let rms = (sum / (data.len().max(1) as f32)).sqrt();
    let level = (rms * 6.0).clamp(0.0, 1.0);

    // First detected speech -> notify beginningOfSpeech via dedicated control channel.
    if lock_unpoisoned(&shared.endpointer).push(data) {
        let _ = control_tx.try_send(ServiceControlEvent::BeginningOfSpeech);
    }

    // Throttled mic-level updates for the keyboard's waveform UI.
    let mut last = lock_unpoisoned(&shared.last_level_sent);
    if last.elapsed() >= Duration::from_millis(LEVEL_UPDATE_MS) {
        *last = Instant::now();
        drop(last);
        let _ = rms_tx.try_send(level * 10.0);
    }
}

fn endpoint_monitor(shared: Arc<Endpoint>, stream: Arc<Mutex<Option<SendStream>>>) {
    loop {
        std::thread::sleep(Duration::from_millis(100));

        if shared.cancelled.load(Ordering::SeqCst) || shared.finalized.load(Ordering::SeqCst) {
            return;
        }

        let elapsed = shared.started_at.elapsed();
        let (speech, silence_ms) = {
            let ep = lock_unpoisoned(&shared.endpointer);
            (ep.speech_started(), ep.silence_ms())
        };

        let done = (speech && silence_ms >= SILENCE_MS)
            || elapsed >= Duration::from_millis(MAX_SESSION_MS)
            || (!speech && elapsed >= Duration::from_millis(NO_SPEECH_TIMEOUT_MS));

        if done {
            finalize(shared, stream);
            return;
        }
    }
}

/// Stop capture, run the model on the buffered audio and deliver results/error.
/// Idempotent: only the first caller (monitor or explicit stop) does the work.
fn finalize(shared: Arc<Endpoint>, stream: Arc<Mutex<Option<SendStream>>>) {
    if shared
        .finalized
        .compare_exchange(false, true, Ordering::SeqCst, Ordering::SeqCst)
        .is_err()
    {
        return; // already finalised/cancelled
    }

    // Stop the microphone (drops the audio callback's Arc<Endpoint> and all
    // event-channel senders so the callback reporter drains and exits).
    *lock_unpoisoned(&stream) = None;
    // Wait for any queued onBeginningOfSpeech to be delivered before sending
    // onEndOfSpeech so speech lifecycle callbacks stay strictly ordered.
    if let Some(handle) = lock_unpoisoned(&shared.reporter_join).take() {
        let _ = handle.join();
    }

    let buffer = std::mem::take(&mut *lock_unpoisoned(&shared.audio_buffer));
    let speech = lock_unpoisoned(&shared.endpointer).speech_started();

    let mut env = match shared.jvm.attach_current_thread() {
        Ok(e) => e,
        Err(_) => return,
    };
    let target = shared.target.as_obj();

    if speech {
        call_void(&mut env, target, "onEndOfSpeech");
    }

    // ~0.2s minimum of audio to bother transcribing.
    if buffer.len() < 3200 {
        call_error(&mut env, target, ERROR_NO_MATCH);
        clear_session(&shared);
        return;
    }

    if shared.cancelled.load(Ordering::SeqCst) {
        clear_session(&shared);
        return;
    }

    if !engine::is_current() {
        if engine::ensure_loaded(&mut env, target).is_err() {
            if !shared.cancelled.load(Ordering::SeqCst) {
                call_error(&mut env, target, ERROR_SERVER);
            }
            clear_session(&shared);
            return;
        }
    }

    if shared.cancelled.load(Ordering::SeqCst) {
        clear_session(&shared);
        return;
    }

    match engine::get_engine() {
        Some(eng_arc) => {
            let res = engine::transcribe_speech_cancellable(&eng_arc, buffer, &shared.cancelled);
            // The client may have cancelled (and started a new session)
            // while this ran; its result must not be delivered anymore.
            if shared.cancelled.load(Ordering::SeqCst) {
                clear_session(&shared);
                return;
            }
            match res {
                Ok(Some(text)) if !text.trim().is_empty() => call_results(&mut env, target, &text),
                Ok(Some(_)) => call_error(&mut env, target, ERROR_NO_MATCH),
                Ok(None) => {}
                Err(e) => {
                    log::error!("Transcription failed: {}", e);
                    call_error(&mut env, target, ERROR_SERVER);
                }
            }
        }
        None => call_error(&mut env, target, ERROR_SERVER),
    }

    clear_session(&shared);
}

/// Clear the global session, but only if it is still *this* session — a newer
/// `startListening` may already have installed a fresh one.
fn clear_session(shared: &Arc<Endpoint>) {
    let mut guard = lock_unpoisoned(&SESSION);
    if let Some(s) = guard.as_ref() {
        if Arc::ptr_eq(&s.shared, shared) {
            *guard = None;
        }
    }
}
