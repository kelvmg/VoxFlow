use jni::objects::{JClass, JObject, JString};
use jni::JNIEnv;
use once_cell::sync::Lazy;
use std::path::PathBuf;
use std::sync::{Mutex, MutexGuard};

use crate::streaming_capture::{self, Capture, ModelCache};
use crate::voice_session::{self, VoiceSessionState};

struct DialogueState {
    voice: VoiceSessionState,
    streaming: Option<Capture>,
    streaming_model: ModelCache,
    active_model: Option<String>,
    active_language: Option<String>,
}

static DIALOGUE_STATE: Lazy<Mutex<Option<DialogueState>>> = Lazy::new(|| Mutex::new(None));

fn lock_dialogue() -> MutexGuard<'static, Option<DialogueState>> {
    DIALOGUE_STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_DialogueActivity_initNative(
    env: JNIEnv,
    _class: JClass,
    activity: JObject,
) {
    let voice = match voice_session::init_session(&env, activity, false) {
        Ok(voice) => voice,
        Err(error) => {
            log::error!("Cannot init Dialogue native session: {error}");
            return;
        }
    };
    *lock_dialogue() = Some(DialogueState {
        voice,
        streaming: None,
        streaming_model: ModelCache::default(),
        active_model: None,
        active_language: None,
    });
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_DialogueActivity_cleanupNative(
    env: JNIEnv,
    _class: JClass,
    activity: JObject,
) {
    let mut guard = lock_dialogue();
    if guard.as_ref().is_some_and(|s| {
        env.is_same_object(&s.voice.target_ref, &activity)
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
pub unsafe extern "system" fn Java_dev_voxflow_app_DialogueActivity_startOfflineRecording(
    mut env: JNIEnv,
    _class: JClass,
    capture_id: jni::sys::jint,
    model_file: JString,
    language: JString,
) {
    let model_name: Option<String> = env
        .get_string(&model_file)
        .ok()
        .map(String::from)
        .filter(|s| !s.trim().is_empty());
    let lang_tag: Option<String> = env
        .get_string(&language)
        .ok()
        .map(String::from)
        .filter(|s| !s.trim().is_empty());
    let _ = env.exception_clear();

    let mut guard = lock_dialogue();
    if let Some(state) = guard.as_mut() {
        state.streaming = None;
        state.active_model = model_name.clone();
        state.active_language = lang_tag.clone();
        voice_session::start_recording_with_override(
            env,
            &mut state.voice,
            capture_id,
            model_name,
            lang_tag,
        );
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_DialogueActivity_startStreamingRecording(
    mut env: JNIEnv,
    _class: JClass,
    capture_id: jni::sys::jint,
    directory: JString,
    library: JString,
) {
    let mut guard = lock_dialogue();
    if let Some(state) = guard.as_mut() {
        state.streaming = None;
        state.active_model = None;
        state.active_language = None;
        let started = (|| {
            let directory = PathBuf::from(String::from(env.get_string(&directory)?));
            let library = PathBuf::from(String::from(env.get_string(&library)?));
            // Keep GLOBAL_ENGINE intact so streaming Russian (GigaAM v4 RNN-T)
            // and offline Chinese (SenseVoice Small) alternate without reload.
            Capture::start(
                &state.voice,
                capture_id,
                state.streaming_model.clone(),
                directory,
                library,
                false,
            )
        })();
        match started {
            Ok(capture) => state.streaming = Some(capture),
            Err(error) => {
                let _ = env.exception_clear();
                log::error!("Cannot start dialogue streaming: {error:#}");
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
pub unsafe extern "system" fn Java_dev_voxflow_app_DialogueActivity_stopRecording(
    env: JNIEnv,
    _class: JClass,
) {
    let mut guard = lock_dialogue();
    if let Some(state) = guard.as_mut() {
        if let Some(capture) = state.streaming.as_mut() {
            capture.stop();
        } else {
            let model = state.active_model.clone();
            let language = state.active_language.clone();
            voice_session::stop_recording_with_override(env, &mut state.voice, model, language);
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_DialogueActivity_cancelRecording(
    env: JNIEnv,
    _class: JClass,
) {
    let mut guard = lock_dialogue();
    if let Some(state) = guard.as_mut() {
        if state.streaming.take().is_none() {
            voice_session::cancel_recording(env, &mut state.voice);
        }
    }
}
