use jni::objects::{JClass, JFloatArray, JObject, JString};
use jni::sys::{jlong, jstring};
use jni::JNIEnv;
use once_cell::sync::Lazy;
use std::collections::VecDeque;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Mutex;

use crate::diarization;
use crate::engine;
use crate::streaming::{Model as StreamingModel, Pipe as StreamingSession};
use crate::streaming_capture::{self, CachedStreamingModel};

static RECORDER_CANCEL: AtomicBool = AtomicBool::new(false);

struct RecorderOpState {
    active_op_id: i64,
    pre_cancelled: VecDeque<i64>,
}

static RECORDER_OP_STATE: Lazy<Mutex<RecorderOpState>> = Lazy::new(|| {
    Mutex::new(RecorderOpState {
        active_op_id: 0,
        pre_cancelled: VecDeque::new(),
    })
});

fn begin_recorder_op(op_id: i64) {
    let mut state = RECORDER_OP_STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    state.active_op_id = op_id;
    let was_pre_cancelled = if let Some(pos) = state.pre_cancelled.iter().position(|&id| id == op_id) {
        state.pre_cancelled.remove(pos);
        true
    } else {
        false
    };
    RECORDER_CANCEL.store(was_pre_cancelled, Ordering::SeqCst);
}

fn cancel_recorder_op(op_id: i64) {
    if op_id <= 0 {
        return;
    }
    let mut state = RECORDER_OP_STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if state.active_op_id == op_id {
        RECORDER_CANCEL.store(true, Ordering::SeqCst);
    } else if op_id > state.active_op_id {
        // Cancel arrived before WORKER called begin_recorder_op(op_id).
        if !state.pre_cancelled.contains(&op_id) {
            if state.pre_cancelled.len() >= 64 {
                state.pre_cancelled.pop_front();
            }
            state.pre_cancelled.push_back(op_id);
        }
    }
    // Late cancel for an older op_id (< active_op_id) is ignored so it can
    // never cancel a newer transcription job.
}

fn end_recorder_op(op_id: i64) {
    let mut state = RECORDER_OP_STATE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    if state.active_op_id == op_id {
        state.active_op_id = 0;
        RECORDER_CANCEL.store(false, Ordering::SeqCst);
    }
}

fn to_jstring(env: &mut JNIEnv, text: &str) -> jstring {
    env.new_string(text)
        .map(|s| s.into_raw())
        .unwrap_or(std::ptr::null_mut())
}

fn try_alloc_pcm_buffer(len: usize) -> Result<Vec<f32>, String> {
    let mut buf = Vec::new();
    buf.try_reserve_exact(len)
        .map_err(|_| format!("OOM:not enough native memory for {} PCM samples", len))?;
    buf.resize(len, 0.0f32);
    Ok(buf)
}

fn read_pcm_f32(env: &JNIEnv, array: &JFloatArray) -> Result<Vec<f32>, String> {
    let len = env
        .get_array_length(array)
        .map_err(|e| format!("Cannot read PCM length: {e}"))? as usize;
    if len == 0 {
        return Ok(Vec::new());
    }
    let mut buf = try_alloc_pcm_buffer(len)?;
    env.get_float_array_region(array, 0, &mut buf)
        .map_err(|e| format!("Cannot copy PCM buffer: {e}"))?;
    Ok(buf)
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_beginJobNative(
    _env: JNIEnv,
    _class: JClass,
    op_id: jlong,
) {
    begin_recorder_op(op_id);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_cancelJobNative(
    _env: JNIEnv,
    _class: JClass,
    op_id: jlong,
) {
    cancel_recorder_op(op_id);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_endJobNative(
    _env: JNIEnv,
    _class: JClass,
    op_id: jlong,
) {
    end_recorder_op(op_id);
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_releaseDiarizationCacheNative(
    _env: JNIEnv,
    _class: JClass,
) {
    diarization::try_evict_diarization_only();
}

/// Transcribes one 16 kHz mono f32 PCM chunk with any offline model managed by
/// `GLOBAL_ENGINE` (GigaAM v4 CTC, GigaAM Multilingual, Parakeet, SenseVoice,
/// Qwen3-ASR, or imported GGUF). Reuses the loaded engine across chunks.
///
/// Returns `OK:<text>`, `CANCELLED`, or `ERR:<message>`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_transcribeOfflineChunkNative(
    mut env: JNIEnv,
    _class: JClass,
    context: JObject,
    samples: JFloatArray,
    model_file: JString,
    language: JString,
) -> jstring {
    if RECORDER_CANCEL.load(Ordering::Acquire) {
        return to_jstring(&mut env, "CANCELLED");
    }
    let model: String = match env.get_string(&model_file) {
        Ok(s) => String::from(s),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid model name: {e}")),
    };
    let lang: Option<String> = env
        .get_string(&language)
        .ok()
        .map(String::from)
        .filter(|s| !s.trim().is_empty());
    let _ = env.exception_clear();

    let pcm = match read_pcm_f32(&env, &samples) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &format!("ERR:{e}")),
    };
    if pcm.is_empty() {
        return to_jstring(&mut env, "OK:");
    }

    let eng = match engine::ensure_loaded_for(&mut env, &context, &model, lang) {
        Ok(eng) => eng,
        Err(err) => return to_jstring(&mut env, &format!("ERR:{err}")),
    };
    if RECORDER_CANCEL.load(Ordering::Acquire) {
        return to_jstring(&mut env, "CANCELLED");
    }

    match engine::transcribe_speech_cancellable(&eng, pcm, &RECORDER_CANCEL) {
        Ok(Some(text)) => to_jstring(&mut env, &format!("OK:{text}")),
        Ok(None) => to_jstring(&mut env, "CANCELLED"),
        Err(err) => to_jstring(&mut env, &format!("ERR:{err}")),
    }
}

/// Transcribes one 16 kHz mono f32 PCM chunk with the streaming GigaAM v4 RNN-T
/// ONNX bundle, reusing the loaded model across chunks and applying the user's
/// local glossary vocabulary.
///
/// Returns `OK:<text>`, `CANCELLED`, or `ERR:<message>`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_transcribeStreamingChunkNative(
    mut env: JNIEnv,
    _class: JClass,
    context: JObject,
    samples: JFloatArray,
    directory: JString,
    library: JString,
) -> jstring {
    if RECORDER_CANCEL.load(Ordering::Acquire) {
        return to_jstring(&mut env, "CANCELLED");
    }
    let dir = match env.get_string(&directory) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid model directory: {e}")),
    };
    let lib = match env.get_string(&library) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid runtime library: {e}")),
    };
    let pcm = match read_pcm_f32(&env, &samples) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &format!("ERR:{e}")),
    };
    if pcm.is_empty() {
        return to_jstring(&mut env, "OK:");
    }

    let terms = engine::read_glossary_from_context(&mut env, &context);

    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| -> Result<Option<String>, String> {
        let Some(mut guard) =
            streaming_capture::try_lock_shared_streaming_model_cancellable(&RECORDER_CANCEL)
        else {
            return Ok(None);
        };
        let needs_load = guard
            .as_ref()
            .map(|entry| entry.directory != dir)
            .unwrap_or(true);
        if needs_load {
            *guard = None;
            let loaded = StreamingModel::load(&dir, &lib)
                .map_err(|e| format!("Cannot load streaming model: {e:#}"))?;
            *guard = Some(CachedStreamingModel {
                directory: dir.clone(),
                model: loaded,
            });
        }
        let model = &mut guard.as_mut().expect("streaming model cached").model;
        let mut session = StreamingSession::new(model, &terms)
            .map_err(|e| format!("Cannot start streaming session: {e:#}"))?;

        const STEP: usize = 3200; // 200 ms steps for responsive cancellation
        for slice in pcm.chunks(STEP) {
            if RECORDER_CANCEL.load(Ordering::Acquire) {
                return Ok(None);
            }
            let _ = session
                .push(model, slice)
                .map_err(|e| format!("Streaming decode failed: {e:#}"))?;
        }
        if RECORDER_CANCEL.load(Ordering::Acquire) {
            return Ok(None);
        }
        let text = session
            .finish(model)
            .map_err(|e| format!("Streaming finish failed: {e:#}"))?;
        Ok(Some(text.trim().to_string()))
    }))
    .unwrap_or_else(|_| Err("Streaming transcription panicked".to_string()));

    match result {
        Ok(Some(text)) => to_jstring(&mut env, &format!("OK:{text}")),
        Ok(None) => to_jstring(&mut env, "CANCELLED"),
        Err(err) => to_jstring(&mut env, &format!("ERR:{err}")),
    }
}

/// Runs local ONNX speaker diarization (`pyannote-segmentation-3.0` + `CAM++`)
/// on a full 16 kHz mono recording and returns `OK:<json>`, `CANCELLED`, or `ERR:<msg>`.
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_diarizeNative(
    mut env: JNIEnv,
    _class: JClass,
    samples: JFloatArray,
    seg_model_path: JString,
    emb_model_path: JString,
    library_path: JString,
    num_speakers_hint: jni::sys::jint,
) -> jstring {
    if RECORDER_CANCEL.load(Ordering::Acquire) {
        return to_jstring(&mut env, "CANCELLED");
    }
    let seg_path = match env.get_string(&seg_model_path) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid segmentation path: {e}")),
    };
    let emb_path = match env.get_string(&emb_model_path) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid embedding path: {e}")),
    };
    let lib_path = match env.get_string(&library_path) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid runtime library: {e}")),
    };
    let pcm = match read_pcm_f32(&env, &samples) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &format!("ERR:{e}")),
    };
    let hint = num_speakers_hint.max(0) as usize;

    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        diarization::diarize(&pcm, &seg_path, &emb_path, &lib_path, hint, &RECORDER_CANCEL)
            .map_err(|e| format!("{e:#}"))
    }))
    .unwrap_or_else(|_| Err("Diarization panicked".to_string()));

    match result {
        Ok(Some(res)) => to_jstring(&mut env, &format!("OK:{}", diarization::result_to_json(&res))),
        Ok(None) => to_jstring(&mut env, "CANCELLED"),
        Err(err) => to_jstring(&mut env, &format!("ERR:{err}")),
    }
}

/// Extracts a single 192-dim L2-normalized `CAM++` voiceprint from a 16 kHz mono
/// audio slice (for saving a brand-new speaker directly from one transcript turn).
#[no_mangle]
pub unsafe extern "system" fn Java_dev_voxflow_app_AudioTranscriber_extractSpeakerEmbeddingNative(
    mut env: JNIEnv,
    _class: JClass,
    samples: JFloatArray,
    emb_model_path: JString,
    library_path: JString,
) -> jstring {
    let emb_path = match env.get_string(&emb_model_path) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid embedding path: {e}")),
    };
    let lib_path = match env.get_string(&library_path) {
        Ok(s) => PathBuf::from(String::from(s)),
        Err(e) => return to_jstring(&mut env, &format!("ERR:invalid runtime library: {e}")),
    };
    let pcm = match read_pcm_f32(&env, &samples) {
        Ok(v) => v,
        Err(e) => return to_jstring(&mut env, &format!("ERR:{e}")),
    };

    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        diarization::extract_embedding(&pcm, &emb_path, &lib_path)
            .map_err(|e| format!("{e:#}"))
    }))
    .unwrap_or_else(|_| Err("Embedding extraction panicked".to_string()));

    match result {
        Ok(emb) => to_jstring(&mut env, &format!("OK:{}", diarization::embedding_to_json(&emb))),
        Err(err) => to_jstring(&mut env, &format!("ERR:{err}")),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn try_alloc_pcm_buffer_succeeds_for_small_and_reports_oom_for_impossible_size() {
        let small = try_alloc_pcm_buffer(16).expect("small PCM alloc should succeed");
        assert_eq!(small.len(), 16);

        let err = try_alloc_pcm_buffer(usize::MAX / 4)
            .expect_err("impossible PCM allocation must return OOM error without aborting");
        assert!(err.starts_with("OOM:"));
    }

    #[test]
    fn late_cancel_for_older_op_never_cancels_newer_job() {
        // Start op 10, end it, start op 11, then fire a late cancel for op 10.
        begin_recorder_op(10);
        assert!(!RECORDER_CANCEL.load(Ordering::Acquire));
        end_recorder_op(10);

        begin_recorder_op(11);
        assert!(!RECORDER_CANCEL.load(Ordering::Acquire));
        cancel_recorder_op(10);
        assert!(
            !RECORDER_CANCEL.load(Ordering::Acquire),
            "late cancel for op 10 must not cancel active op 11"
        );

        // Cancel for active op 11 DOES cancel it.
        cancel_recorder_op(11);
        assert!(RECORDER_CANCEL.load(Ordering::Acquire));
        end_recorder_op(11);

        // Pre-cancel before begin_recorder_op(12) takes effect when op 12 begins.
        cancel_recorder_op(12);
        begin_recorder_op(12);
        assert!(RECORDER_CANCEL.load(Ordering::Acquire));
        end_recorder_op(12);
    }
}
