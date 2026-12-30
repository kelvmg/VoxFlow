use jni::objects::JClass;
use jni::sys::{jboolean, jint};
use jni::JNIEnv;

use crate::{diarization, engine, streaming_capture};

pub const EVICTED_DIARIZATION: i32 = 1 << 0;
pub const EVICTED_STREAMING: i32 = 1 << 1;
pub const EVICTED_OFFLINE_ENGINE: i32 = 1 << 2;

/// Non-blocking eviction of inactive native model caches.
///
/// - When `aggressive` is `false`, evicts rare diarization/voiceprint sessions
///   (`DIARIZATION_CACHE` and `EMB_ONLY_CACHE`) if idle.
/// - When `aggressive` is `true`, additionally evicts the shared streaming
///   model cache and the offline `GLOBAL_ENGINE` if idle.
pub fn trim_inactive_caches(aggressive: bool) -> i32 {
    let mut mask = 0;
    if diarization::try_evict_caches() {
        mask |= EVICTED_DIARIZATION;
    }
    if aggressive {
        if streaming_capture::try_evict_streaming_model() {
            mask |= EVICTED_STREAMING;
        }
        if engine::try_evict_if_idle() {
            mask |= EVICTED_OFFLINE_ENGINE;
        }
    }
    if mask != 0 {
        log::info!(
            "trim_inactive_caches(aggressive={}): evicted mask=0x{:x}",
            aggressive,
            mask
        );
    }
    mask
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_NativeMemoryTrimmer_trimMemoryNative(
    _env: JNIEnv,
    _class: JClass,
    aggressive: jboolean,
) -> jint {
    trim_inactive_caches(aggressive != 0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn trim_inactive_caches_is_safe_when_all_caches_empty() {
        assert_eq!(trim_inactive_caches(false), 0);
        assert_eq!(trim_inactive_caches(true), 0);
    }
}
