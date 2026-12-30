//! Loads and serves ordinary speech recognition for GGUF and GigaAM ONNX.
//!
//! The engine is a process-wide singleton behind `Arc<Mutex<..>>`: a
//! transcribe.cpp session may only be used by one thread at a time, which the
//! mutex guarantees. Model selection is read from marker files in filesDir.
//! ModelStore maintains the selected model under filesDir/models.

use once_cell::sync::Lazy;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Condvar, Mutex, MutexGuard};
use std::time::SystemTime;

fn lock_unpoisoned<T>(mutex: &Mutex<T>) -> MutexGuard<'_, T> {
    mutex.lock().unwrap_or_else(|poisoned| poisoned.into_inner())
}

fn wait_unpoisoned<'a, T>(cvar: &Condvar, guard: MutexGuard<'a, T>) -> MutexGuard<'a, T> {
    cvar.wait(guard)
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

use jni::objects::{GlobalRef, JObject, JString, JValue};
use jni::JNIEnv;

use crate::{gigaam_ctc, gigaam_multilingual};

/// Name of the selected model under filesDir/models.
const ACTIVE_MODEL_FILE: &str = "active_model";
/// File in filesDir with an optional language hint — a locale like `en-US`
/// or `auto`. Absent or empty = let the model autodetect.
const MODEL_LANGUAGE_FILE: &str = "model_language";
/// Optional file in filesDir with the CPU thread count for inference.
/// Absent/invalid/0 = automatic thread selection.
const MODEL_THREADS_FILE: &str = "model_threads";
/// Optional file in filesDir with newline-separated glossary terms synced from
/// VariantStore. Read before each recognition run so dictionary edits apply on
/// the next dictation without reloading model weights.
pub(crate) const MODEL_GLOSSARY_FILE: &str = "model_glossary";
/// Cap on terms handed to `transcribe-cpp` per run; `transcribe-cpp` itself
/// binary-searches the exact prefix that fits the model's token budget.
const MAX_VOCABULARY_TERMS: usize = 256;

/// Longest audio passed to the model in one run (60 s). Offline conformer
/// models use full self-attention, whose cost grows quadratically with input
/// length, so an unbounded recording would exhaust memory on a phone.
/// Longer input is split at quiet points and the texts joined.
const MAX_RUN_SAMPLES: usize = 60 * 16_000;
/// When splitting, search this far back from the hard boundary for the
/// quietest point so words aren't cut mid-syllable.
const SPLIT_SEARCH_SAMPLES: usize = 10 * 16_000;

/// A loaded transcribe.cpp session plus the options applied to every run.
struct GgufEngine {
    session: transcribe_cpp::Session,
    language: Option<String>,
    /// Family-specific decode options attached to every run; `None` for
    /// models that don't take the whisper run extension.
    run_ext: Option<transcribe_cpp::RunExtension>,
    /// Whether the loaded GGUF architecture accepts `RunOptions::vocabulary`
    /// (Whisper `<|startofprev|>`, Parakeet TDT/RNN-T biasing, Qwen3-ASR, etc.).
    supports_vocabulary: bool,
    glossary_path: PathBuf,
}

impl GgufEngine {
    fn load(
        model_path: &Path,
        files_dir: &Path,
        language: Option<String>,
        threads: i32,
    ) -> Result<Self, String> {
        check_cpu_features()?;
        if !model_path.is_file() {
            return Err(format!("model file not found: {}", model_path.display()));
        }
        let model = transcribe_cpp::Model::load(model_path).map_err(|e| e.to_string())?;
        // Whisper's stock recipe re-decodes a chunk at up to five higher
        // temperatures when its quality gates fail, so one noisy chunk can
        // cost several full decodes. For an interactive app a single greedy
        // pass is the better trade: worst case is a worse line of text, not
        // a multiplied wait. temperature_inc = 0 turns the retry ladder off;
        // models that don't take the whisper run extension are unaffected.
        let run_ext = if model.accepts_ext(
            transcribe_cpp::ExtSlot::Run,
            transcribe_cpp::sys::TRANSCRIBE_EXT_KIND_WHISPER_RUN,
        ) {
            Some(transcribe_cpp::RunExtension::Whisper(
                transcribe_cpp::WhisperRunOptions {
                    temperature_inc: Some(0.0),
                    ..Default::default()
                },
            ))
        } else {
            None
        };
        let supports_vocabulary = model.supports(transcribe_cpp::Feature::Vocabulary);

        log::info!(
            "engine: {} threads, single-pass decode: {}, vocabulary: {}",
            threads,
            run_ext.is_some(),
            supports_vocabulary
        );
        let options = transcribe_cpp::SessionOptions {
            n_threads: threads,
            ..Default::default()
        };
        let session = model.session_with(&options).map_err(|e| e.to_string())?;
        Ok(Self {
            session,
            language,
            run_ext,
            supports_vocabulary,
            glossary_path: files_dir.join(MODEL_GLOSSARY_FILE),
        })
    }

    /// One model run. A rejected language hint is degraded instead of
    /// failing the transcription: `de-DE` retries as `de`, then as no hint
    /// (each model knows a different set of tags — e.g. Parakeet v3 takes
    /// locales/short codes, English-only models take none). The degraded
    /// value is kept so later runs skip the rejected attempts.
    fn run(&mut self, samples: &[f32]) -> Result<String, String> {
        let mut vocabulary = if self.supports_vocabulary {
            read_glossary_vocabulary(&self.glossary_path)
        } else {
            Vec::new()
        };
        loop {
            let opts = transcribe_cpp::RunOptions {
                language: self.language.clone(),
                task: transcribe_cpp::Task::Transcribe,
                family: self.run_ext.clone(),
                vocabulary: vocabulary.clone(),
                ..Default::default()
            };
            match self.session.run(samples, &opts) {
                Ok(t) => return Ok(t.text),
                // Some model families stop a decode that hit its length
                // budget or started repeating itself; the text up to that
                // point is still the best answer, so keep it.
                Err(transcribe_cpp::Error::OutputTruncated { message, partial })
                | Err(transcribe_cpp::Error::OutputRepetition { message, partial }) => {
                    log::warn!("decode stopped early ({}); using the partial text", message);
                    return Ok(partial.map(|t| t.text).unwrap_or_default());
                }
                Err(transcribe_cpp::Error::Unsupported(msg)) if self.language.is_some() => {
                    let lang = self.language.take().unwrap();
                    self.language = lang.split_once('-').map(|(primary, _)| primary.to_string());
                    log::warn!(
                        "language hint '{}' rejected ({}); retrying with {:?}",
                        lang,
                        msg,
                        self.language
                    );
                }
                // A glossary term that happens to collide with a model-specific
                // control token literal (`[PAD]`, `<unk>`, etc.) must never
                // break offline dictation: drop the vocabulary for this run.
                Err(transcribe_cpp::Error::InvalidArgument(msg)) if !vocabulary.is_empty() => {
                    log::warn!(
                        "vocabulary rejected by model ({}); retrying without vocabulary",
                        msg
                    );
                    vocabulary.clear();
                }
                Err(e) => return Err(e.to_string()),
            }
        }
    }
}

/// Holds the loaded engine singleton.
static GLOBAL_ENGINE: Lazy<Mutex<Option<Arc<Mutex<Engine>>>>> =
    Lazy::new(|| Mutex::new(None));

pub struct Engine(Backend);

enum Backend {
    Gguf(GgufEngine),
    GigaamV4(gigaam_ctc::Model),
    MultilingualV2(gigaam_multilingual::Model),
}

impl Engine {
    fn load(
        env: &mut JNIEnv,
        context: &JObject,
        files_dir: &Path,
        model_path: &Path,
        language: Option<String>,
        threads: i32,
    ) -> Result<Self, String> {
        let model_name = model_path.file_name().and_then(|name| name.to_str());
        if !matches!(model_name, Some(gigaam_ctc::FILE_NAME | gigaam_multilingual::DIRECTORY)) {
            return GgufEngine::load(model_path, files_dir, language, threads)
                .map(|model| Self(Backend::Gguf(model)));
        }

        let runtime = (|| -> jni::errors::Result<JObject> {
            // Loader threads are attached from Rust. Use the Android app
            // class loader instead of FindClass's default system loader.
            let loader = env
                .call_method(context, "getClassLoader", "()Ljava/lang/ClassLoader;", &[])?
                .l()?;
            let name = env.new_string("dev.voxflow.app.StreamingSettings")?;
            let class = env
                .call_method(
                    loader,
                    "loadClass",
                    "(Ljava/lang/String;)Ljava/lang/Class;",
                    &[JValue::Object(&name)],
                )?
                .l()?;
            env.call_static_method(
                jni::objects::JClass::from(class),
                "runtimePath",
                "(Landroid/content/Context;)Ljava/lang/String;",
                &[JValue::Object(context)],
            )?
            .l()
        })()
        .map_err(|error| {
            let _ = env.exception_clear();
            format!("find ONNX Runtime: {error}")
        })?;
        if runtime.is_null() {
            return Err("ONNX Runtime is unavailable".to_string());
        }
        let library: String = env
            .get_string(&JString::from(runtime))
            .map_err(|error| error.to_string())?
            .into();
        let library = Path::new(&library);
        let backend = if model_name == Some(gigaam_multilingual::DIRECTORY) {
            gigaam_multilingual::Model::load(model_path, library, language.as_deref(), threads)
                .map(Backend::MultilingualV2)
        } else {
            gigaam_ctc::Model::load(
                model_path,
                library,
                files_dir.join(MODEL_GLOSSARY_FILE),
                threads,
            )
            .map(Backend::GigaamV4)
        };
        backend.map(Self).map_err(|error| error.to_string())
    }

    fn set_language_in_place(&mut self, language: Option<String>) -> bool {
        match &mut self.0 {
            Backend::Gguf(model) => {
                model.language = language;
                true
            }
            Backend::GigaamV4(_) => true,
            Backend::MultilingualV2(_) => false,
        }
    }

    fn run(&mut self, samples: &[f32]) -> Result<String, String> {
        match &mut self.0 {
            Backend::Gguf(model) => model.run(samples),
            Backend::GigaamV4(model) => model.transcribe(samples).map_err(|error| error.to_string()),
            Backend::MultilingualV2(model) => model.transcribe(samples).map_err(|error| error.to_string()),
        }
    }

    /// Transcribes 16 kHz mono samples, splitting long inputs at quiet points.
    /// Returns `Ok(None)` if `cancelled` becomes true before a chunk runs.
    pub fn transcribe_cancellable(
        &mut self,
        samples: Vec<f32>,
        cancelled: &AtomicBool,
    ) -> Result<Option<String>, String> {
        if cancelled.load(Ordering::Acquire) {
            return Ok(None);
        }
        let limit = match &self.0 {
            Backend::Gguf(_) => MAX_RUN_SAMPLES,
            Backend::GigaamV4(_) => gigaam_ctc::MAX_SAMPLES,
            Backend::MultilingualV2(_) => gigaam_multilingual::MAX_SAMPLES,
        };
        if samples.len() <= limit {
            return self.run(&samples).map(Some);
        }
        let mut text = String::new();
        let mut rest = samples.as_slice();
        while !rest.is_empty() {
            if cancelled.load(Ordering::Acquire) {
                log::info!("transcription canceled before next chunk");
                return Ok(None);
            }
            let take = if rest.len() <= limit {
                rest.len()
            } else {
                crate::audio::find_quietest_split(rest, limit - SPLIT_SEARCH_SAMPLES, limit)
            };
            let piece = self.run(&rest[..take])?;
            if cancelled.load(Ordering::Acquire) {
                log::info!("transcription canceled after chunk");
                return Ok(None);
            }
            let piece = piece.trim();
            if !piece.is_empty() {
                if !text.is_empty() {
                    text.push(' ');
                }
                text.push_str(piece);
            }
            rest = &rest[take..];
        }
        Ok(Some(text))
    }
}

/// The settings the loaded engine was built from, and where they live.
/// Comparing against the files on disk before transcribing makes any user of
/// the engine pick up a changed model or language, whichever screen changed
/// it, instead of keeping the old one until the process dies.
static LOADED_CONFIG: Lazy<Mutex<Option<(PathBuf, EngineConfig)>>> =
    Lazy::new(|| Mutex::new(None));

#[derive(Debug, Clone, PartialEq)]
struct EngineConfig {
    active_model: Option<String>,
    /// Size and mtime of the imported model file, so re-importing a file
    /// under the same name also reloads.
    model_stamp: Option<(u64, Option<SystemTime>)>,
    language: Option<String>,
    threads: Option<i32>,
}

impl EngineConfig {
    fn read(files_dir: &Path) -> EngineConfig {
        let active_model = read_config(&files_dir.join(ACTIVE_MODEL_FILE));
        let model_stamp = active_model.as_ref().and_then(|name| {
            let meta = std::fs::metadata(files_dir.join("models").join(name)).ok()?;
            Some((meta.len(), meta.modified().ok()))
        });
        EngineConfig {
            active_model,
            model_stamp,
            // Absent/empty or "auto" = no hint (the model's automatic mode).
            // A tag the model doesn't know is degraded per run (Engine::run).
            language: read_config(&files_dir.join(MODEL_LANGUAGE_FILE))
                .filter(|l| !l.eq_ignore_ascii_case("auto")),
            threads: read_config(&files_dir.join(MODEL_THREADS_FILE))
                .and_then(|s| s.parse::<i32>().ok())
                .filter(|&n| n > 0),
        }
    }

    fn for_override(files_dir: &Path, model_file: &str, language: Option<String>) -> EngineConfig {
        let active_model = if model_file.trim().is_empty() {
            None
        } else {
            Some(model_file.trim().to_string())
        };
        let model_stamp = active_model.as_ref().and_then(|name| {
            let meta = std::fs::metadata(files_dir.join("models").join(name)).ok()?;
            Some((meta.len(), meta.modified().ok()))
        });
        let normalized_lang = language
            .map(|l| l.trim().to_string())
            .filter(|l| !l.is_empty() && !l.eq_ignore_ascii_case("auto"));
        EngineConfig {
            active_model,
            model_stamp,
            language: normalized_lang,
            threads: read_config(&files_dir.join(MODEL_THREADS_FILE))
                .and_then(|s| s.parse::<i32>().ok())
                .filter(|&n| n > 0),
        }
    }
}

/// True if the model settings changed since the engine was loaded.
fn config_is_stale() -> bool {
    match &*lock_unpoisoned(&LOADED_CONFIG) {
        Some((dir, loaded)) => EngineConfig::read(dir) != *loaded,
        None => false,
    }
}

/// True if the engine is loaded and matches the current settings.
pub fn is_current() -> bool {
    is_engine_loaded() && !config_is_stale()
}

/// Atomically returns a strong reference to the currently loaded engine if it
/// matches the on-disk config and no reload is in progress. Holding the
/// returned `Arc` prevents `try_evict_if_idle()` from dropping the engine
/// before transcription starts.
pub fn acquire_if_current() -> Option<Arc<Mutex<Engine>>> {
    let (lock, _cvar) = &*LOAD_STATE;
    let state = lock_unpoisoned(lock);
    if *state == LoadState::Loading {
        return None;
    }
    if config_is_stale() {
        return None;
    }
    lock_unpoisoned(&GLOBAL_ENGINE).clone()
}

/// Loading coordination state + condvar for waiters.
static LOAD_STATE: Lazy<(Mutex<LoadState>, Condvar)> =
    Lazy::new(|| (Mutex::new(LoadState::Idle), Condvar::new()));

#[derive(Debug, Clone, PartialEq)]
enum LoadState {
    /// No load in progress
    Idle,
    /// A thread is currently loading the model
    Loading,
    /// Loading completed successfully
    Done,
    /// Loading failed
    Failed(String),
}

pub fn get_engine() -> Option<Arc<Mutex<Engine>>> {
    lock_unpoisoned(&GLOBAL_ENGINE).clone()
}

/// Leave out long quiet stretches before and after the dictated speech.
/// Returns `Ok(None)` when `cancelled` stops the run before completion.
pub fn transcribe_speech_cancellable(
    engine: &Arc<Mutex<Engine>>,
    samples: Vec<f32>,
    cancelled: &AtomicBool,
) -> Result<Option<String>, String> {
    if cancelled.load(Ordering::Acquire) {
        return Ok(None);
    }
    let speech = crate::endpoint::speech_range(&samples);
    if speech.is_empty() {
        log::info!("only digital silence recorded; nothing to transcribe");
        return Ok(Some(String::new()));
    }
    let samples = if speech.len() < samples.len() {
        log::info!(
            "transcribing {:.1}-{:.1}s of {:.1}s (quiet start/end left out)",
            speech.start as f64 / 16_000.0,
            speech.end as f64 / 16_000.0,
            samples.len() as f64 / 16_000.0
        );
        samples[speech].to_vec()
    } else {
        samples
    };
    transcribe_guarded(engine, samples, cancelled)
}

/// Runs a transcription on the shared engine. Two layers of hardening keep a
/// single bad run from freezing every later one (the symptom would be an IME
/// stuck at "Processing" until its process dies, since notify callbacks stop
/// coming): a panic anywhere in the engine stack is caught and surfaced as a
/// normal error, and a lock poisoned by an earlier panic is recovered instead
/// of propagating the poison forever.
fn transcribe_guarded(
    engine: &Arc<Mutex<Engine>>,
    samples: Vec<f32>,
    cancelled: &AtomicBool,
) -> Result<Option<String>, String> {
    let audio_secs = samples.len() as f64 / 16_000.0;
    let started = std::time::Instant::now();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if cancelled.load(Ordering::Acquire) {
            return Ok(None);
        }
        let mut guard = engine.lock().unwrap_or_else(|poisoned| poisoned.into_inner());
        guard.transcribe_cancellable(samples, cancelled)
    }))
    .unwrap_or_else(|_| {
        log::error!("transcription panicked; reporting as error");
        Err("transcription failed unexpectedly, please try again".to_string())
    });
    log::info!(
        "transcribed {:.1}s audio in {:.2}s",
        audio_secs,
        started.elapsed().as_secs_f64()
    );
    result
}

pub fn is_engine_loaded() -> bool {
    lock_unpoisoned(&GLOBAL_ENGINE).is_some()
}

/// Drops the loaded engine and clears the load state so the next
/// `ensure_loaded*` call reloads with the current model selection. Waits for
/// an in-flight load to finish first, so a reload can't race a load of the
/// previous selection. Call from a background thread.
pub fn reset() {
    let (lock, cvar) = &*LOAD_STATE;
    let mut state = lock_unpoisoned(lock);
    while *state == LoadState::Loading {
        state = wait_unpoisoned(cvar, state);
    }
    *lock_unpoisoned(&GLOBAL_ENGINE) = None;
    *lock_unpoisoned(&LOADED_CONFIG) = None;
    *state = LoadState::Idle;
}

/// Non-blocking eviction of `GLOBAL_ENGINE` for memory trim callbacks.
///
/// Only evicts when no model load is in progress and no caller holds a cloned
/// `Arc<Mutex<Engine>>` (`Arc::strong_count == 1`). Heavy model teardown runs
/// after releasing all locks.
pub fn try_evict_if_idle() -> bool {
    let (lock, _cvar) = &*LOAD_STATE;
    let Ok(mut state) = lock.try_lock() else {
        return false;
    };
    if *state == LoadState::Loading {
        return false;
    }
    let Ok(mut loaded_cfg) = LOADED_CONFIG.try_lock() else {
        return false;
    };
    let Ok(mut global_engine) = GLOBAL_ENGINE.try_lock() else {
        return false;
    };
    let dropped = match global_engine.as_ref() {
        Some(eng_arc) => {
            if Arc::strong_count(eng_arc) != 1 {
                return false;
            }
            if eng_arc.try_lock().is_err() {
                return false;
            }
            *loaded_cfg = None;
            *state = LoadState::Idle;
            global_engine.take()
        }
        None => return false,
    };
    drop(global_engine);
    drop(loaded_cfg);
    drop(state);
    let evicted = dropped.is_some();
    drop(dropped);
    evicted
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

/// Ensures `LOAD_STATE` never stays stuck in `Loading` if loading unwinds.
struct LoadResetGuard {
    finished: bool,
}

impl Drop for LoadResetGuard {
    fn drop(&mut self) {
        if !self.finished {
            let (lock, cvar) = &*LOAD_STATE;
            *lock_unpoisoned(lock) =
                LoadState::Failed("model loading failed unexpectedly".to_string());
            cvar.notify_all();
        }
    }
}

/// Ensures the requested override model and language are loaded in
/// `GLOBAL_ENGINE` without modifying the keyboard's marker files on disk.
///
/// When the same GGUF model is already loaded and only the language tag
/// changes (for example switching `Qwen3-ASR 0.6B` between `ru-RU` and
/// `zh-CN`), the language is updated in place in 0 ms without reloading weights.
pub fn ensure_loaded_for(
    env: &mut JNIEnv,
    context: &JObject,
    model_file: &str,
    language: Option<String>,
) -> Result<Arc<Mutex<Engine>>, String> {
    let jvm = Arc::new(env.get_java_vm().map_err(|e| e.to_string())?);
    let context_ref = env.new_global_ref(context).map_err(|e| e.to_string())?;
    ensure_loaded_for_from_thread(&jvm, &context_ref, model_file, language)
}

pub fn ensure_loaded_for_from_thread(
    jvm: &Arc<jni::JavaVM>,
    target_ref: &GlobalRef,
    model_file: &str,
    language: Option<String>,
) -> Result<Arc<Mutex<Engine>>, String> {
    let notify = |msg: &str| {
        if let Ok(mut env) = jvm.attach_current_thread() {
            notify_status(&mut env, target_ref.as_obj(), msg);
        }
    };

    let files_dir_path = {
        let mut env = jvm
            .attach_current_thread()
            .map_err(|e| format!("Failed to attach JNI thread: {e}"))?;
        files_dir(&mut env, target_ref.as_obj()).map_err(|e| {
            let msg = format!("Failed to resolve filesDir: {}", e);
            notify_status(&mut env, target_ref.as_obj(), &format!("Error: {}", msg));
            msg
        })?
    };
    let desired = EngineConfig::for_override(&files_dir_path, model_file, language);

    // Serialize override switches through LOAD_STATE so two turns cannot race.
    let (lock, cvar) = &*LOAD_STATE;
    let mut state = lock_unpoisoned(lock);
    while *state == LoadState::Loading {
        state = wait_unpoisoned(cvar, state);
    }

    // Fast path 1: exact same model, stamp, threads and language already loaded.
    // Keep the cloned Arc before releasing LOAD_STATE so trim cannot evict it.
    let mut reused_engine: Option<Arc<Mutex<Engine>>> = None;
    {
        let mut loaded_cfg = lock_unpoisoned(&LOADED_CONFIG);
        if let (Some((dir, loaded)), Some(eng_arc)) = (loaded_cfg.as_ref(), get_engine()) {
            if *dir == files_dir_path && *loaded == desired {
                reused_engine = Some(eng_arc);
            } else if *dir == files_dir_path
                && loaded.active_model == desired.active_model
                && loaded.model_stamp == desired.model_stamp
                && loaded.threads == desired.threads
            {
                let mut eng = eng_arc
                    .lock()
                    .unwrap_or_else(|poisoned| poisoned.into_inner());
                if eng.set_language_in_place(desired.language.clone()) {
                    *loaded_cfg = Some((files_dir_path.clone(), desired.clone()));
                    drop(eng);
                    reused_engine = Some(eng_arc);
                }
            }
        }
    }
    if let Some(eng_arc) = reused_engine {
        drop(state);
        notify("Ready");
        return Ok(eng_arc);
    }

    // Different model (or MultilingualV2 language change): drop and reload.
    *lock_unpoisoned(&GLOBAL_ENGINE) = None;
    *lock_unpoisoned(&LOADED_CONFIG) = None;
    *state = LoadState::Loading;
    drop(state);

    let mut guard = LoadResetGuard { finished: false };
    let desired_for_load = desired.clone();
    let files_dir_for_load = files_dir_path.clone();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        if let Ok(mut env) = jvm.attach_current_thread() {
            do_load_config(&mut env, target_ref.as_obj(), files_dir_for_load, desired_for_load)
        } else {
            Err("Failed to attach JNI thread".to_string())
        }
    }))
    .unwrap_or_else(|_| {
        log::error!("model loading panicked; reporting as error");
        notify("Error: model loading failed unexpectedly");
        Err("model loading failed unexpectedly".to_string())
    });

    let mut state = lock_unpoisoned(lock);
    match &result {
        Ok(_) => *state = LoadState::Done,
        Err(msg) => *state = LoadState::Failed(msg.clone()),
    }
    guard.finished = true;
    cvar.notify_all();
    result
}

/// Ensures the engine is loaded. Safe to call from multiple threads
/// concurrently; reports status via the target's `onStatusUpdate` callback.
///
/// Convenience wrapper around [`ensure_loaded_from_thread`] for JNI entry
/// points that already hold an attached `JNIEnv`.
pub fn ensure_loaded(env: &mut JNIEnv, context: &JObject) -> Result<Arc<Mutex<Engine>>, String> {
    let jvm = Arc::new(env.get_java_vm().map_err(|e| e.to_string())?);
    let context_ref = env.new_global_ref(context).map_err(|e| e.to_string())?;
    ensure_loaded_from_thread(&jvm, &context_ref)
}

#[derive(Debug, PartialEq, Eq)]
enum PostWaitAction {
    UseLoaded,
    Reload,
    Fail(String),
}

fn decide_after_load_wait(state: &LoadState, has_engine: bool, stale: bool) -> PostWaitAction {
    match state {
        LoadState::Failed(msg) => PostWaitAction::Fail(msg.clone()),
        LoadState::Idle => PostWaitAction::Reload,
        LoadState::Loading => PostWaitAction::Reload,
        LoadState::Done => {
            if !has_engine || stale {
                PostWaitAction::Reload
            } else {
                PostWaitAction::UseLoaded
            }
        }
    }
}

/// Ensures the engine is loaded. Safe to call from multiple threads concurrently.
///
/// - If already loaded and matching on-disk config, returns immediately with a strong reference.
/// - If another thread is loading, waits for it to finish, then re-validates state and config
///   under the lock (reloading if evicted while idle or if another caller loaded an override).
/// - If no one is loading, this thread takes ownership of loading.
/// - If a previous load failed, retries.
///
/// Reports status via the target's `onStatusUpdate` JNI callback.
pub fn ensure_loaded_from_thread(
    jvm: &Arc<jni::JavaVM>,
    target_ref: &GlobalRef,
) -> Result<Arc<Mutex<Engine>>, String> {
    let notify = |msg: &str| {
        if let Ok(mut env) = jvm.attach_current_thread() {
            notify_status(&mut env, target_ref.as_obj(), msg);
        }
    };

    let (lock, cvar) = &*LOAD_STATE;
    let mut state = lock_unpoisoned(lock);

    loop {
        match &*state {
            LoadState::Loading => {
                // Another thread is loading — wait for it, then re-evaluate state
                // and config under the lock instead of assuming GLOBAL_ENGINE still
                // holds our model.
                notify("Waiting for model...");
                while *state == LoadState::Loading {
                    state = wait_unpoisoned(cvar, state);
                }
                let stale = config_is_stale();
                let eng_opt = if stale {
                    None
                } else {
                    lock_unpoisoned(&GLOBAL_ENGINE).clone()
                };
                match decide_after_load_wait(&state, eng_opt.is_some(), stale) {
                    PostWaitAction::UseLoaded => {
                        let eng = eng_opt.expect("engine present for UseLoaded");
                        drop(state);
                        notify("Ready");
                        return Ok(eng);
                    }
                    PostWaitAction::Fail(msg) => {
                        drop(state);
                        notify(&format!("Error: {}", msg));
                        return Err(msg);
                    }
                    PostWaitAction::Reload => {
                        if stale {
                            *lock_unpoisoned(&GLOBAL_ENGINE) = None;
                            *lock_unpoisoned(&LOADED_CONFIG) = None;
                        }
                        *state = LoadState::Idle;
                        continue;
                    }
                }
            }
            LoadState::Done => {
                if config_is_stale() {
                    *lock_unpoisoned(&GLOBAL_ENGINE) = None;
                    *lock_unpoisoned(&LOADED_CONFIG) = None;
                    *state = LoadState::Idle;
                    continue;
                }
                if let Some(eng) = lock_unpoisoned(&GLOBAL_ENGINE).clone() {
                    drop(state);
                    notify("Ready");
                    return Ok(eng);
                }
                // Evicted while idle: transition to Idle and reload below.
                *state = LoadState::Idle;
            }
            LoadState::Idle | LoadState::Failed(_) => {
                // Re-check under lock in case a concurrent load succeeded with matching config.
                if !config_is_stale() {
                    if let Some(eng) = lock_unpoisoned(&GLOBAL_ENGINE).clone() {
                        *state = LoadState::Done;
                        drop(state);
                        notify("Ready");
                        return Ok(eng);
                    }
                } else {
                    *lock_unpoisoned(&GLOBAL_ENGINE) = None;
                    *lock_unpoisoned(&LOADED_CONFIG) = None;
                }
                // We take ownership of loading (retry on previous failure)
                *state = LoadState::Loading;
                drop(state);

                let mut guard = LoadResetGuard { finished: false };
                let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
                    if let Ok(mut env) = jvm.attach_current_thread() {
                        do_load(&mut env, target_ref.as_obj())
                    } else {
                        Err("Failed to attach JNI thread".to_string())
                    }
                }))
                .unwrap_or_else(|_| {
                    log::error!("model loading panicked; reporting as error");
                    notify("Error: model loading failed unexpectedly");
                    Err("model loading failed unexpectedly".to_string())
                });

                let mut state = lock_unpoisoned(lock);
                match &result {
                    Ok(_) => *state = LoadState::Done,
                    Err(msg) => *state = LoadState::Failed(msg.clone()),
                }
                guard.finished = true;
                cvar.notify_all();
                return result;
            }
        }
    }
}

/// Inference thread count: the number of performance cores, capped at 4.
///
/// Phone SoCs are heterogeneous: fast cores paired with slow efficiency
/// cores. ggml synchronizes all threads after each operation, so a thread
/// on a slow core stalls the whole pool, and using every core is slower
/// than using only the fast ones. Cores are classified by their maximum
/// frequency from sysfs: within 70% of the fastest core counts as fast.
/// The count is capped at 4 because grabbing every fast core leaves none
/// for the rest of the system (audio pipeline, the app playing the sound),
/// and any preempted worker stalls the pool at the next op barrier; past
/// 4 threads the matmuls are memory-bound on phone-class SoCs anyway, and
/// more threads mainly build up heat. If sysfs is unreadable, falls back
/// to a conservative 4. The `model_threads` config file (user-settable in
/// the Models screen) overrides the heuristic.
fn performance_core_count() -> i32 {
    let mut freqs: Vec<u64> = Vec::new();
    for i in 0..64 {
        let path = format!("/sys/devices/system/cpu/cpu{i}/cpufreq/cpuinfo_max_freq");
        match std::fs::read_to_string(&path) {
            Ok(s) => match s.trim().parse::<u64>() {
                Ok(f) => freqs.push(f),
                Err(_) => break,
            },
            Err(_) => break,
        }
    }
    match freqs.iter().max() {
        Some(&max) if max > 0 => {
            let fast = freqs.iter().filter(|&&f| f * 10 >= max * 7).count();
            let threads = fast.clamp(1, 4);
            log::info!(
                "cpu clusters {:?} kHz -> {} performance cores -> {} threads",
                freqs,
                fast,
                threads
            );
            threads as i32
        }
        _ => std::thread::available_parallelism()
            .map(|n| n.get())
            .unwrap_or(4)
            .min(4) as i32,
    }
}

/// CPU features this build's ggml kernels require (see GGML_CPU_ARM_ARCH in
/// the gradle build): dot-product and half-precision SIMD, present on arm64
/// cores since ~2018. Without this check, an older CPU would crash with an
/// illegal instruction mid-inference instead of showing an error.
#[cfg(all(target_arch = "aarch64", any(target_os = "android", target_os = "linux")))]
fn check_cpu_features() -> Result<(), String> {
    const HWCAP_ASIMHP: libc::c_ulong = 1 << 10; // FEAT_FP16 (asimdhp)
    const HWCAP_ASIMDDP: libc::c_ulong = 1 << 20; // FEAT_DotProd (asimddp)
    let hwcap = unsafe { libc::getauxval(libc::AT_HWCAP) };
    if hwcap & HWCAP_ASIMDDP == 0 || hwcap & HWCAP_ASIMHP == 0 {
        return Err(
            "this device's CPU is too old for this app version (needs arm64 \
             dotprod/fp16, available on phones from ~2018 on)"
                .to_string(),
        );
    }
    Ok(())
}

#[cfg(not(all(target_arch = "aarch64", any(target_os = "android", target_os = "linux"))))]
fn check_cpu_features() -> Result<(), String> {
    Ok(())
}

/// Reads a single-value config file (trimmed); `None` if absent or empty.
fn read_config(path: &Path) -> Option<String> {
    let s = std::fs::read_to_string(path).ok()?;
    let s = s.trim();
    if s.is_empty() {
        None
    } else {
        Some(s.to_string())
    }
}

/// True if `term` contains a `<|...|>` special-token literal, which Whisper
/// and LLM-based GGUF tokenizers reject in plain vocabulary strings.
fn contains_pipe_special_token(term: &str) -> bool {
    let bytes = term.as_bytes();
    let mut i = 0;
    while i + 3 < bytes.len() {
        if bytes[i] == b'<' && bytes[i + 1] == b'|' {
            if let Some(rel) = term[i + 2..].find("|>") {
                if rel <= 48 {
                    return true;
                }
            }
        }
        i += 1;
    }
    false
}

/// Parses newline-separated glossary text into sanitized, case-insensitively
/// deduplicated vocabulary terms in priority order, capped at
/// [`MAX_VOCABULARY_TERMS`].
pub(crate) fn parse_glossary_vocabulary(raw: &str) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen_lower = std::collections::HashSet::new();
    for line in raw.lines() {
        let cleaned = if line.contains('\0') {
            std::borrow::Cow::Owned(line.replace('\0', ""))
        } else {
            std::borrow::Cow::Borrowed(line)
        };
        let term = cleaned.trim();
        if term.is_empty() || contains_pipe_special_token(term) {
            continue;
        }
        if seen_lower.insert(term.to_lowercase()) {
            out.push(term.to_string());
            if out.len() >= MAX_VOCABULARY_TERMS {
                break;
            }
        }
    }
    out
}

pub(crate) fn read_glossary_vocabulary(path: &Path) -> Vec<String> {
    match std::fs::read_to_string(path) {
        Ok(raw) => parse_glossary_vocabulary(&raw),
        Err(_) => Vec::new(),
    }
}

pub(crate) fn read_glossary_from_context(env: &mut JNIEnv, context: &JObject) -> Vec<String> {
    match files_dir(env, context) {
        Ok(dir) => read_glossary_vocabulary(&dir.join(MODEL_GLOSSARY_FILE)),
        Err(_) => Vec::new(),
    }
}

/// Resolves the app's `filesDir` via the given Context.
fn files_dir(env: &mut JNIEnv, context: &JObject) -> anyhow::Result<PathBuf> {
    let result = (|| -> anyhow::Result<PathBuf> {
        let files_dir_obj = env
            .call_method(context, "getFilesDir", "()Ljava/io/File;", &[])?
            .l()?;
        let path_str_obj = env
            .call_method(
                &files_dir_obj,
                "getAbsolutePath",
                "()Ljava/lang/String;",
                &[],
            )?
            .l()?;
        let path_string: String = env.get_string(&path_str_obj.into())?.into();
        Ok(PathBuf::from(path_string))
    })();
    if result.is_err() {
        let _ = env.exception_clear();
    }
    result
}

/// Matched by ModelStore to display the localized empty state.
const NO_MODEL_STATUS: &str = "Error: no speech model installed";

fn do_load(env: &mut JNIEnv, context: &JObject) -> Result<Arc<Mutex<Engine>>, String> {
    let files_dir = files_dir(env, context).map_err(|e| {
        let msg = format!("Failed to resolve filesDir: {}", e);
        notify_status(env, context, &format!("Error: {}", msg));
        msg
    })?;
    let config = EngineConfig::read(&files_dir);
    do_load_config(env, context, files_dir, config)
}

fn do_load_config(
    env: &mut JNIEnv,
    context: &JObject,
    files_dir: PathBuf,
    config: EngineConfig,
) -> Result<Arc<Mutex<Engine>>, String> {
    let Some(name) = config.active_model.as_deref() else {
        notify_status(env, context, NO_MODEL_STATUS);
        return Err(NO_MODEL_STATUS.trim_start_matches("Error: ").to_string());
    };
    let path = files_dir.join("models").join(name);
    let threads = config.threads.unwrap_or_else(performance_core_count);
    notify_status(env, context, &format!("Loading model {}...", name));
    let engine = Engine::load(
        env,
        context,
        &files_dir,
        &path,
        config.language.clone(),
        threads,
    )
    .map_err(|error| {
        log::error!("Failed to load {}: {}", path.display(), error);
        let message = format!("Error loading {}: {}", name, error);
        notify_status(env, context, &message);
        message
    })?;
    let eng_arc = Arc::new(Mutex::new(engine));
    *lock_unpoisoned(&GLOBAL_ENGINE) = Some(eng_arc.clone());
    *lock_unpoisoned(&LOADED_CONFIG) = Some((files_dir, config));
    notify_status(env, context, "Ready");
    Ok(eng_arc)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_glossary_trims_and_deduplicates_case_insensitively() {
        let raw = "  VoxFlow \r\n\n  voxflow\nКириллица\nкириллица\nClickHouse  ";
        assert_eq!(
            parse_glossary_vocabulary(raw),
            vec!["VoxFlow", "Кириллица", "ClickHouse"]
        );
    }

    #[test]
    fn filters_pipe_special_tokens_and_interior_nuls() {
        let raw = "Kubernetes\0\n<|endoftext|>\nprefix <|startofprev|> suffix\nC++ <3\n[v2]";
        assert_eq!(
            parse_glossary_vocabulary(raw),
            vec!["Kubernetes", "C++ <3", "[v2]"]
        );
    }

    #[test]
    fn caps_glossary_vocabulary_at_max_terms() {
        let mut raw = String::new();
        for i in 0..(MAX_VOCABULARY_TERMS + 40) {
            raw.push_str(&format!("Term_{i}\n"));
        }
        let parsed = parse_glossary_vocabulary(&raw);
        assert_eq!(parsed.len(), MAX_VOCABULARY_TERMS);
        assert_eq!(parsed[0], "Term_0");
        assert_eq!(parsed[MAX_VOCABULARY_TERMS - 1], format!("Term_{}", MAX_VOCABULARY_TERMS - 1));
    }

    #[test]
    fn missing_glossary_file_returns_empty_vec() {
        let missing = std::env::temp_dir().join("voxflow_nonexistent_model_glossary_test");
        let _ = std::fs::remove_file(&missing);
        assert!(read_glossary_vocabulary(&missing).is_empty());
    }

    #[test]
    fn try_evict_if_idle_returns_false_when_unloaded_or_loading() {
        assert!(!try_evict_if_idle());
        let (lock, _cvar) = &*LOAD_STATE;
        let mut guard = lock_unpoisoned(lock);
        let prev = std::mem::replace(&mut *guard, LoadState::Loading);
        drop(guard);
        assert!(!try_evict_if_idle());
        assert!(acquire_if_current().is_none());
        *lock_unpoisoned(lock) = prev;
    }

    #[test]
    fn post_wait_decision_reloads_on_eviction_or_stale_override_and_fails_only_on_error() {
        // Evicted between load completion and waiter wakeup: must reload, not fail.
        assert_eq!(
            decide_after_load_wait(&LoadState::Idle, false, false),
            PostWaitAction::Reload
        );
        assert_eq!(
            decide_after_load_wait(&LoadState::Done, false, false),
            PostWaitAction::Reload
        );
        // Concurrent override loaded another model/language: must reload matching config.
        assert_eq!(
            decide_after_load_wait(&LoadState::Done, true, true),
            PostWaitAction::Reload
        );
        // Matching loaded engine: reuse directly.
        assert_eq!(
            decide_after_load_wait(&LoadState::Done, true, false),
            PostWaitAction::UseLoaded
        );
        // Confirmed load failure: propagate error.
        assert_eq!(
            decide_after_load_wait(&LoadState::Failed("boom".to_string()), false, false),
            PostWaitAction::Fail("boom".to_string())
        );
    }
}
