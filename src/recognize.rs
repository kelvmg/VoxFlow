use std::sync::{Mutex, MutexGuard};

use jni::objects::{JClass, JObject};
use jni::JNIEnv;
use once_cell::sync::Lazy;

use crate::voice_session::{self, VoiceSessionState};

static RECOG_STATE: Lazy<Mutex<Option<VoiceSessionState>>> = Lazy::new(|| Mutex::new(None));

fn lock_recog() -> MutexGuard<'static, Option<VoiceSessionState>> {
    RECOG_STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RecognizeActivity_startRecording(
    mut env: JNIEnv,
    _class: JClass,
    owner: JObject,
    auto_stop: jni::sys::jboolean,
) {
    let mut guard = lock_recog();
    // A replacement window can open before the previous window is destroyed.
    // Notify the displaced owner so a paused translucent window never stays
    // stuck in STATE_RECORDING / STATE_RECOGNIZING.
    if let Some(mut old) = guard.take() {
        old.session_active
            .store(false, std::sync::atomic::Ordering::SeqCst);
        old.transcribe_cancel
            .store(true, std::sync::atomic::Ordering::SeqCst);
        old.stream = None;
        voice_session::notify_capture_error(&mut env, old.target_ref.as_obj(), 0);
    }
    let mut session = match voice_session::init_session(&env, owner, true) {
        Ok(session) => session,
        Err(error) => {
            log::error!("Cannot init RecognizeActivity native session: {error}");
            return;
        }
    };
    // Each attempt has a distinct Java callback target.
    voice_session::start_recording(env, &mut session, auto_stop != 0, 0);
    *guard = Some(session);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RecognizeActivity_stopRecording(
    mut env: JNIEnv,
    _class: JClass,
    owner: JObject,
) {
    let mut guard = lock_recog();
    if let Some(session) = guard.as_mut() {
        if env
            .is_same_object(&session.target_ref, &owner)
            .unwrap_or(false)
        {
            voice_session::stop_recording(env, session);
            return;
        }
    }
    // The owner's native session was already displaced or released; notify it
    // so it does not wait forever in STATE_RECOGNIZING.
    voice_session::notify_capture_error(&mut env, &owner, 0);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_RecognizeActivity_releaseRecording(
    env: JNIEnv,
    _class: JClass,
    owner: JObject,
) {
    let mut guard = lock_recog();
    if guard
        .as_ref()
        .is_some_and(|s| env.is_same_object(&s.target_ref, &owner).unwrap_or(false))
    {
        if let Some(mut session) = guard.take() {
            voice_session::cancel_recording(env, &mut session);
        }
    }
}
