use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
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
use crate::voice_session::{notify_level, SendStream, VoiceSessionState};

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
    ) -> Result<Self> {
        let device = cpal::default_host()
            .default_input_device()
            .ok_or_else(|| anyhow!("no microphone available"))?;
        let (sender, receiver) = bounded::<Vec<f32>>(256);
        let canceled = Arc::new(AtomicBool::new(false));
        let failed = Arc::new(AtomicBool::new(false));
        let overrun = failed.clone();
        let input_error = failed.clone();
        let mut last_level = Instant::now();
        let vm = session.jvm.clone();
        let target = session.target_ref.clone();
        let config = cpal::StreamConfig {
            channels: 1,
            sample_rate: cpal::SampleRate(SAMPLE_RATE),
            buffer_size: cpal::BufferSize::Default,
        };
        let stream = device.build_input_stream(
            &config,
            move |samples: &[f32], _| {
                if let Err(TrySendError::Full(_)) = sender.try_send(samples.to_vec()) {
                    overrun.store(true, Ordering::Relaxed);
                }
                if last_level.elapsed() >= Duration::from_millis(50) {
                    last_level = Instant::now();
                    let squares: f32 = samples.iter().map(|value| value * value).sum();
                    let level =
                        (6.0 * (squares / samples.len().max(1) as f32).sqrt()).clamp(0.0, 1.0);
                    if let Ok(mut env) = vm.attach_current_thread() {
                        notify_level(&mut env, target.as_obj(), level);
                    }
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
            capture_id,
            vm: session.jvm.clone(),
            target: session.target_ref.clone(),
            started: Instant::now(),
        };
        thread::Builder::new()
            .name("voxflow-stream".into())
            .spawn(move || {
                if let Err(error) = worker.run(cache, directory, library) {
                    log::error!("Streaming recognition: {error:#}");
                    worker.notify("", true, true);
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
    capture_id: i32,
    vm: Arc<JavaVM>,
    target: GlobalRef,
    started: Instant,
}

impl Worker {
    fn run(&self, cache: ModelCache, directory: PathBuf, library: PathBuf) -> Result<()> {
        let mut cache = cache
            .lock()
            .map_err(|_| anyhow!("streaming model lock poisoned"))?;
        if self.canceled.load(Ordering::Relaxed) {
            return Ok(());
        }
        if cache.is_none() {
            engine::reset();
            let started = Instant::now();
            *cache = Some(Model::load(&directory, &library)?);
            log::info!(
                "Streaming GigaAM loaded in {} ms",
                started.elapsed().as_millis()
            );
        }
        let model = cache.as_mut().expect("streaming model is loaded");
        let mut pipe = Pipe::new(model)?;
        let mut first = true;
        while !self.canceled.load(Ordering::Relaxed) {
            if self.failed.load(Ordering::Relaxed) {
                bail!("microphone failed or streaming audio queue overflowed");
            }
            let samples = match self.receiver.recv_timeout(Duration::from_millis(100)) {
                Ok(samples) => samples,
                Err(RecvTimeoutError::Timeout) => continue,
                Err(RecvTimeoutError::Disconnected) => {
                    self.notify(pipe.finish(model)?, true, false);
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
                self.notify(text, false, false);
            }
        }
        Ok(())
    }

    fn notify(&self, text: &str, final_result: bool, failed: bool) {
        if !self.canceled.load(Ordering::Relaxed) {
            if let Ok(mut env) = self.vm.attach_current_thread() {
                notify(
                    &mut env,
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
    if let Ok(text) = env.new_string(text) {
        let _ = env.call_method(
            target,
            "onStreamingResult",
            "(Ljava/lang/String;IZZ)V",
            &[
                (&text).into(),
                capture_id.into(),
                final_result.into(),
                failed.into(),
            ],
        );
    }
}
