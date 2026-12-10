use jni::objects::{JClass, JObject, JString};
use jni::sys::jboolean;
use jni::JNIEnv;
use once_cell::sync::Lazy;
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard};

use crate::streaming_capture::{self, Capture, ModelCache};
use crate::voice_session::{self, VoiceSessionState};

struct ImeState {
    voice: VoiceSessionState,
    streaming: Option<Capture>,
    streaming_model: ModelCache,
}

static IME_STATE: Lazy<Mutex<Option<ImeState>>> = Lazy::new(|| Mutex::new(None));

fn lock_ime() -> MutexGuard<'static, Option<ImeState>> {
    IME_STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_initNative(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
    preload_offline: jboolean,
) {
    let voice = match voice_session::init_session(&env, service, preload_offline != 0) {
        Ok(voice) => voice,
        Err(error) => {
            log::error!("Cannot init IME native session: {error}");
            return;
        }
    };
    *lock_ime() = Some(ImeState {
        voice,
        streaming: None,
        streaming_model: ModelCache::default(),
    });
}

/// Only clears the session if it still belongs to `service`, so a destroyed
/// older `InputMethodService` instance never drops a newly created session.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_cleanupNative(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
) {
    let mut guard = lock_ime();
    if guard.as_ref().is_some_and(|s| {
        env.is_same_object(&s.voice.target_ref, &service)
            .unwrap_or(false)
    }) {
        if let Some(old) = guard.take() {
            old.voice
                .session_active
                .store(false, std::sync::atomic::Ordering::SeqCst);
            old.voice
                .transcribe_cancel
                .store(true, std::sync::atomic::Ordering::SeqCst);
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_startRecording(
    env: JNIEnv,
    _class: JClass,
    capture_id: jni::sys::jint,
) {
    let mut guard = lock_ime();
    if let Some(state) = guard.as_mut() {
        state.streaming = None;
        state.streaming_model = ModelCache::default();
        voice_session::start_recording(env, &mut state.voice, capture_id);
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_startStreaming(
    mut env: JNIEnv,
    _class: JClass,
    capture_id: jni::sys::jint,
    directory: JString,
    library: JString,
) {
    let mut guard = lock_ime();
    if let Some(state) = guard.as_mut() {
        state.streaming = None;
        let started = (|| {
            let directory = PathBuf::from(String::from(env.get_string(&directory)?));
            let library = PathBuf::from(String::from(env.get_string(&library)?));
            Capture::start(
                &state.voice,
                capture_id,
                state.streaming_model.clone(),
                directory,
                library,
                true,
            )
        })();
        match started {
            Ok(capture) => state.streaming = Some(capture),
            Err(error) => {
                let _ = env.exception_clear();
                log::error!("Cannot start streaming: {error:#}");
                streaming_capture::notify(
                    &mut env,
                    state.voice.target_ref.as_obj(),
                    "",
                    capture_id,
                    true,
                    true,
                );
            }
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_releaseStreamingModel(
    _env: JNIEnv,
    _class: JClass,
) {
    if let Some(state) = lock_ime().as_mut() {
        state.streaming_model = ModelCache::default();
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_stopRecording(
    env: JNIEnv,
    _class: JClass,
) {
    let mut guard = lock_ime();
    if let Some(state) = guard.as_mut() {
        if let Some(capture) = state.streaming.as_mut() {
            capture.stop();
        } else {
            voice_session::stop_recording(env, &mut state.voice);
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_cancelRecording(
    env: JNIEnv,
    _class: JClass,
) {
    let mut guard = lock_ime();
    if let Some(state) = guard.as_mut() {
        if state.streaming.take().is_none() {
            voice_session::cancel_recording(env, &mut state.voice);
        }
    }
}
