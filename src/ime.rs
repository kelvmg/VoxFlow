use jni::objects::{JClass, JObject, JString};
use jni::sys::jboolean;
use jni::JNIEnv;
use once_cell::sync::Lazy;
use std::path::PathBuf;
use std::sync::Mutex;

use crate::streaming_capture::{self, Capture, ModelCache};
use crate::voice_session::{self, VoiceSessionState};

struct ImeState {
    voice: VoiceSessionState,
    streaming: Option<Capture>,
    streaming_model: ModelCache,
}

static IME_STATE: Lazy<Mutex<Option<ImeState>>> = Lazy::new(|| Mutex::new(None));

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_initNative(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
    preload_offline: jboolean,
) {
    let voice = voice_session::init_session(&env, service, preload_offline != 0);
    *IME_STATE.lock().unwrap() = Some(ImeState {
        voice,
        streaming: None,
        streaming_model: ModelCache::default(),
    });
}

/// Only clears the session if it belongs to `service` (see recognize.rs).
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_cleanupNative(
    env: JNIEnv,
    _class: JClass,
    service: JObject,
) {
    let mut guard = IME_STATE.lock().unwrap();
    if guard.as_ref().is_some_and(|s| {
        env.is_same_object(&s.voice.target_ref, &service)
            .unwrap_or(false)
    }) {
        *guard = None;
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_startRecording(
    env: JNIEnv,
    _class: JClass,
    capture_id: jni::sys::jint,
) {
    let mut guard = IME_STATE.lock().unwrap();
    if let Some(state) = guard.as_mut() {
        state.streaming = None;
        state.streaming_model = ModelCache::default();
        // The IME keyboard is manual tap-to-stop; no silence auto-stop.
        voice_session::start_recording(env, &mut state.voice, false, capture_id);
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
    let mut guard = IME_STATE.lock().unwrap();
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
            )
        })();
        match started {
            Ok(capture) => state.streaming = Some(capture),
            Err(error) => {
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
    if let Some(state) = IME_STATE.lock().unwrap().as_mut() {
        state.streaming_model = ModelCache::default();
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RustInputMethodService_stopRecording(
    env: JNIEnv,
    _class: JClass,
) {
    let mut guard = IME_STATE.lock().unwrap();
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
    let mut guard = IME_STATE.lock().unwrap();
    if let Some(state) = guard.as_mut() {
        if state.streaming.take().is_none() {
            voice_session::cancel_recording(env, &mut state.voice);
        }
    }
}
