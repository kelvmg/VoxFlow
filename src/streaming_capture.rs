use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};

use anyhow::{anyhow, bail, Result};
use cpal::traits::{DeviceTrait, HostTrait, StreamTrait};
use crossbeam_channel::{bounded, Receiver, RecvTimeoutError, TrySendError};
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

pub type ModelCache = Arc<Mutex<Option<Model>>>;

pub struct Capture {
    stream: Option<SendStream>,
    canceled: Arc<AtomicBool>,
}

impl Capture {
    pub fn start(
        session: &VoiceSessionState,
        capture_id: i32,
        cache: ModelCache,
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
                    worker.run(cache, directory, library, drop_offline, env.as_deref_mut())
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
        cache: ModelCache,
        directory: PathBuf,
        library: PathBuf,
        drop_offline: bool,
        mut env: Option<&mut JNIEnv>,
    ) -> Result<()> {
        let mut cache = cache
            .lock()
            .map_err(|_| anyhow!("streaming model lock poisoned"))?;
        if self.canceled.load(Ordering::Relaxed) {
            return Ok(());
        }
        if cache.is_none() {
            if drop_offline {
                engine::reset();
            }
            let started = Instant::now();
            *cache = Some(Model::load(&directory, &library)?);
            log::info!(
                "Streaming GigaAM loaded in {} ms",
                started.elapsed().as_millis()
            );
        }
        let model = cache.as_mut().expect("streaming model is loaded");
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
