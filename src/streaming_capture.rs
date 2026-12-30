use once_cell::sync::Lazy;
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex, MutexGuard, TryLockError};
use std::thread;
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Result};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use crossbeam_channel::{bounded, unbounded, Receiver, RecvTimeoutError, Sender, TrySendError};
use jni::objects::GlobalRef;
use jni::{JNIEnv, JavaVM};

use crate::engine;
use crate::streaming::{Model, Pipe};
use crate::streaming_mel::SAMPLE_RATE;
use crate::voice_session::{spawn_level_reporter, SendStream, VoiceSessionState};

/// Enough packet headroom for cold-start ONNX loading even with short 6-10 ms
/// low-latency audio callbacks, while `MAX_QUEUED_SAMPLES` bounds total RAM.
const STREAM_QUEUE_PACKETS: usize = 4096;
const MAX_QUEUED_SAMPLES: usize = 30 * SAMPLE_RATE as usize;

pub struct CachedStreamingModel {
    pub directory: PathBuf,
    pub model: Model,
}

static SHARED_STREAMING_MODEL: Lazy<Mutex<Option<CachedStreamingModel>>> =
    Lazy::new(|| Mutex::new(None));

pub fn lock_shared_streaming_model() -> MutexGuard<'static, Option<CachedStreamingModel>> {
    SHARED_STREAMING_MODEL
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner())
}

static DROPPER_ALIVE: AtomicBool = AtomicBool::new(false);

/// Dedicated long-lived background thread for tearing down evicted streaming
/// ONNX models so main-thread IME calls never execute heavy session Drops.
static STREAMING_DROP_TX: Lazy<Option<Sender<CachedStreamingModel>>> = Lazy::new(|| {
    let (tx, rx) = unbounded::<CachedStreamingModel>();
    match thread::Builder::new()
        .name("voxflow-stream-dropper".into())
        .spawn(move || {
            DROPPER_ALIVE.store(true, Ordering::Release);
            while let Ok(model) = rx.recv() {
                drop(model);
            }
            DROPPER_ALIVE.store(false, Ordering::Release);
        }) {
        Ok(_) => {
            DROPPER_ALIVE.store(true, Ordering::Release);
            Some(tx)
        }
        Err(err) => {
            log::warn!("Cannot start streaming model dropper thread: {err}");
            None
        }
    }
});

/// Acquires the shared streaming model mutex while polling `cancel` every
/// 25 ms so a background recorder job can cancel promptly if interactive
/// keyboard/dialogue dictation currently holds the streaming model.
pub fn try_lock_shared_streaming_model_cancellable(
    cancel: &AtomicBool,
) -> Option<MutexGuard<'static, Option<CachedStreamingModel>>> {
    try_lock_shared_streaming_model_cancellable_with_hook(cancel, || {})
}

fn try_lock_shared_streaming_model_cancellable_with_hook(
    cancel: &AtomicBool,
    mut on_would_block: impl FnMut(),
) -> Option<MutexGuard<'static, Option<CachedStreamingModel>>> {
    loop {
        if cancel.load(Ordering::Acquire) {
            return None;
        }
        match SHARED_STREAMING_MODEL.try_lock() {
            Ok(guard) => return Some(guard),
            Err(TryLockError::Poisoned(poisoned)) => return Some(poisoned.into_inner()),
            Err(TryLockError::WouldBlock) => {
                on_would_block();
                thread::sleep(Duration::from_millis(25));
            }
        }
    }
}

/// Drops the shared streaming model cache if it is not currently in use.
/// Never blocks on an active streaming dictation or background transcription.
pub fn try_evict_streaming_model() -> bool {
    let dropped = match SHARED_STREAMING_MODEL.try_lock() {
        Ok(mut guard) => guard.take(),
        Err(_) => return false,
    };
    let evicted = dropped.is_some();
    drop(dropped);
    evicted
}

/// Removes the shared streaming model from cache without blocking and tears
/// down its ONNX sessions on the dedicated background dropper thread so
/// main-thread IME calls (`startRecording` / `releaseStreamingModel`) never
/// stall the UI.
pub fn try_evict_streaming_model_async() -> bool {
    let Some(tx) = STREAMING_DROP_TX.as_ref() else {
        return false;
    };
    if !DROPPER_ALIVE.load(Ordering::Acquire) {
        return false;
    }
    let mut guard = match SHARED_STREAMING_MODEL.try_lock() {
        Ok(guard) => guard,
        Err(_) => return false,
    };
    let Some(model) = guard.take() else {
        return false;
    };
    if let Err(err) = tx.send(model) {
        // Restore into cache under the lock we still hold so the model is never
        // dropped synchronously on the caller's thread.
        *guard = Some(err.0);
        DROPPER_ALIVE.store(false, Ordering::Release);
        return false;
    }
    true
}

pub struct Capture {
    stream: Option<SendStream>,
    canceled: Arc<AtomicBool>,
}

impl Capture {
    pub fn start(
        session: &VoiceSessionState,
        capture_id: i32,
        directory: PathBuf,
        library: PathBuf,
        drop_offline: bool,
    ) -> Result<Self> {
        let device = cpal::default_host()
            .default_input_device()
            .ok_or_else(|| anyhow!("no microphone available"))?;
        let (sender, receiver) = bounded::<Vec<f32>>(STREAM_QUEUE_PACKETS);
        let canceled = Arc::new(AtomicBool::new(false));
        let failed = Arc::new(AtomicBool::new(false));
        let queued_samples = Arc::new(AtomicUsize::new(0));
        let overrun = failed.clone();
        let queued_cb = queued_samples.clone();
        let input_error = failed.clone();
        let mut last_level = Instant::now();
        let level_tx = spawn_level_reporter(session.jvm.clone(), session.target_ref.clone())?;
        let config = cpal::StreamConfig {
            channels: 1,
            sample_rate: cpal::SampleRate(SAMPLE_RATE),
            buffer_size: cpal::BufferSize::Default,
        };
        let stream = device.build_input_stream(
            &config,
            move |samples: &[f32], _| {
                let len = samples.len();
                let current = queued_cb.load(Ordering::Relaxed);
                if current.saturating_add(len) > MAX_QUEUED_SAMPLES {
                    overrun.store(true, Ordering::Relaxed);
                } else {
                    match sender.try_send(samples.to_vec()) {
                        Ok(()) => {
                            queued_cb.fetch_add(len, Ordering::Relaxed);
                        }
                        Err(TrySendError::Full(_)) => {
                            overrun.store(true, Ordering::Relaxed);
                        }
                        Err(TrySendError::Disconnected(_)) => {}
                    }
                }
                if last_level.elapsed() >= Duration::from_millis(50) {
                    last_level = Instant::now();
                    let squares: f32 = samples.iter().map(|value| value * value).sum();
                    let level =
                        (6.0 * (squares / samples.len().max(1) as f32).sqrt()).clamp(0.0, 1.0);
                    let _ = level_tx.try_send(level);
                }
            },
            move |error| {
                log::error!("Streaming microphone: {error}");
                input_error.store(true, Ordering::Relaxed);
            },
            None,
        )?;
        stream.play()?;
        let worker = Worker {
            receiver,
            canceled: canceled.clone(),
            failed,
            queued_samples,
            capture_id,
            vm: session.jvm.clone(),
            target: session.target_ref.clone(),
            started: Instant::now(),
        };
        thread::Builder::new()
            .name("voxflow-stream".into())
            .spawn(move || {
                let mut env = worker.vm.attach_current_thread().ok();
                if let Err(error) =
                    worker.run(directory, library, drop_offline, env.as_deref_mut())
                {
                    log::error!("Streaming recognition: {error:#}");
                    worker.notify(env.as_deref_mut(), "", true, true);
                }
            })?;
        Ok(Self {
            stream: Some(SendStream(stream)),
            canceled,
        })
    }

    /// Closing the audio channel lets the worker consume its last samples.
    pub fn stop(&mut self) {
        self.stream = None;
    }
}

impl Drop for Capture {
    fn drop(&mut self) {
        self.canceled.store(true, Ordering::Relaxed);
    }
}

struct Worker {
    receiver: Receiver<Vec<f32>>,
    canceled: Arc<AtomicBool>,
    failed: Arc<AtomicBool>,
    queued_samples: Arc<AtomicUsize>,
    capture_id: i32,
    vm: Arc<JavaVM>,
    target: GlobalRef,
    started: Instant,
}

impl Worker {
    fn run(
        &self,
        directory: PathBuf,
        library: PathBuf,
        drop_offline: bool,
        mut env: Option<&mut JNIEnv>,
    ) -> Result<()> {
        let mut cache = lock_shared_streaming_model();
        if self.canceled.load(Ordering::Relaxed) {
            return Ok(());
        }
        let needs_load = cache
            .as_ref()
            .map(|entry| entry.directory != directory)
            .unwrap_or(true);
        if needs_load {
            *cache = None;
            if drop_offline {
                engine::reset();
            }
            let started = Instant::now();
            let model = Model::load(&directory, &library)?;
            log::info!(
                "Streaming GigaAM loaded in {} ms",
                started.elapsed().as_millis()
            );
            *cache = Some(CachedStreamingModel {
                directory: directory.clone(),
                model,
            });
        }
        let model = &mut cache.as_mut().expect("streaming model is loaded").model;
        let terms = env
            .as_deref_mut()
            .map(|e| engine::read_glossary_from_context(e, self.target.as_obj()))
            .unwrap_or_default();
        let mut pipe = Pipe::new(model, &terms)?;
        let mut first = true;
        while !self.canceled.load(Ordering::Relaxed) {
            if self.failed.load(Ordering::Relaxed) {
                bail!("microphone failed or streaming audio queue overflowed");
            }
            let samples = match self.receiver.recv_timeout(Duration::from_millis(100)) {
                Ok(samples) => {
                    self.queued_samples
                        .fetch_sub(samples.len(), Ordering::Relaxed);
                    samples
                }
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => {
                    self.notify(env.as_deref_mut(), pipe.finish(model)?, true, false);
                    return Ok(());
                }
            };
            if let Some(text) = pipe.push(model, &samples)?.filter(|text| !text.is_empty()) {
                if first {
                    first = false;
                    log::info!(
                        "Streaming first text in {} ms",
                        self.started.elapsed().as_millis()
                    );
                }
                self.notify(env.as_deref_mut(), text, false, false);
            }
        }
        Ok(())
    }

    fn notify(&self, env: Option<&mut JNIEnv>, text: &str, final_result: bool, failed: bool) {
        if !self.canceled.load(Ordering::Relaxed) {
            if let Some(env) = env {
                notify(
                    env,
                    self.target.as_obj(),
                    text,
                    self.capture_id,
                    final_result,
                    failed,
                );
            } else if let Ok(mut attached) = self.vm.attach_current_thread() {
                notify(
                    &mut attached,
                    self.target.as_obj(),
                    text,
                    self.capture_id,
                    final_result,
                    failed,
                );
            }
        }
    }
}

pub fn notify(
    env: &mut JNIEnv,
    target: &jni::objects::JObject,
    text: &str,
    capture_id: i32,
    final_result: bool,
    failed: bool,
) {
    // Free the local JString reference immediately: the streaming worker stays
    // attached to the JVM for the entire recording.
    let res = env.with_local_frame(8, |env| {
        let jtext = env.new_string(text)?;
        env.call_method(
            target,
            "onStreamingResult",
            "(Ljava/lang/String;IZZ)V",
            &[
                (&jtext).into(),
                capture_id.into(),
                final_result.into(),
                failed.into(),
            ],
        )?;
        Ok::<(), jni::errors::Error>(())
    });
    if res.is_err() {
        let _ = env.exception_clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn try_evict_streaming_model_is_non_blocking_when_locked_or_empty() {
        // When unloaded, eviction is a safe no-op returning false.
        assert!(!try_evict_streaming_model());
        assert!(!try_evict_streaming_model_async());

        // While the shared cache mutex is held by an active session, eviction
        // must immediately return false without blocking or deadlocking.
        let guard = lock_shared_streaming_model();
        assert!(!try_evict_streaming_model());
        assert!(!try_evict_streaming_model_async());

        // Deterministic multi-threaded test: waiter signals immediately upon
        // hitting TryLockError::WouldBlock, main thread then flips cancel from
        // false -> true while still holding the mutex, and asserts the waiter
        // returns None BEFORE the mutex is released.
        let cancel_live = Arc::new(AtomicBool::new(false));
        let cancel_worker = cancel_live.clone();
        let (blocked_tx, blocked_rx) = bounded::<()>(1);
        let (done_tx, done_rx) = bounded::<bool>(1);
        let handle = thread::spawn(move || {
            let mut signaled = false;
            let acquired = try_lock_shared_streaming_model_cancellable_with_hook(
                &cancel_worker,
                || {
                    if !signaled {
                        signaled = true;
                        let _ = blocked_tx.send(());
                    }
                },
            )
            .is_some();
            let _ = done_tx.send(acquired);
        });

        blocked_rx
            .recv_timeout(Duration::from_secs(2))
            .expect("waiter must observe WouldBlock while mutex is held");
        assert!(
            done_rx.try_recv().is_err(),
            "waiter must remain blocked while cancel=false"
        );
        cancel_live.store(true, Ordering::Release);
        let acquired = done_rx
            .recv_timeout(Duration::from_secs(2))
            .expect("waiter must exit promptly after cancel becomes true while mutex is still held");
        assert!(!acquired);
        handle.join().expect("waiter thread panicked");
        drop(guard);

        let not_canceled = AtomicBool::new(false);
        assert!(try_lock_shared_streaming_model_cancellable(&not_canceled).is_some());
    }
}
