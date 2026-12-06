use std::sync::Mutex;

use jni::objects::{JClass, JObject};
use jni::JNIEnv;
use once_cell::sync::Lazy;

use crate::voice_session::{self, VoiceSessionState};

static RECOG_STATE: Lazy<Mutex<Option<VoiceSessionState>>> = Lazy::new(|| Mutex::new(None));

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RecognizeActivity_startRecording(
    env: JNIEnv,
    _class: JClass,
    owner: JObject,
    auto_stop: jni::sys::jboolean,
) {
    let mut guard = RECOG_STATE.lock().unwrap();
    // A replacement window can open before the previous window is destroyed.
    if let Some(old) = guard.take() {
        old.session_active
            .store(false, std::sync::atomic::Ordering::SeqCst);
    }
    let mut session = voice_session::init_session(&env, owner, true);
    // Each attempt has a distinct Java callback target.
    voice_session::start_recording(env, &mut session, auto_stop != 0, 0);
    *guard = Some(session);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RecognizeActivity_stopRecording(
    env: JNIEnv,
    _class: JClass,
    owner: JObject,
) {
    let mut guard = RECOG_STATE.lock().unwrap();
    if let Some(session) = guard.as_mut() {
        if env
            .is_same_object(&session.target_ref, &owner)
            .unwrap_or(false)
        {
            voice_session::stop_recording(env, session);
        }
    }
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RecognizeActivity_releaseRecording(
    env: JNIEnv,
    _class: JClass,
    owner: JObject,
) {
    let mut guard = RECOG_STATE.lock().unwrap();
    if guard
        .as_ref()
        .is_some_and(|s| env.is_same_object(&s.target_ref, &owner).unwrap_or(false))
    {
        if let Some(mut session) = guard.take() {
            voice_session::cancel_recording(env, &mut session);
        }
    }
}
