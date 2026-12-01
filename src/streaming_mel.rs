// Log-mel front-end matching GigaAM's FeatureExtractor:
// torchaudio MelSpectrogram(n_fft=320, win=320, hop=160, center=False,
// mel_scale=htk, norm=None, f_min=0, f_max=8000, n_mels=64) followed by
// log(clamp(x, 1e-9, 1e9)).
//
// This is the same computation that was checked against torchaudio in the
// GigaAM v4 streaming stand. Only the parts the microphone path needs are kept.

use rustfft::num_complex::Complex;
use rustfft::{Fft, FftPlanner};
use std::sync::Arc;

pub const SAMPLE_RATE: u32 = 16000;
pub const N_MELS: usize = 64;
pub const N_FFT: usize = 320;
pub const HOP: usize = 160;
pub const WIN: usize = 320;
pub const F_MIN: f32 = 0.0;
pub const F_MAX: f32 = 8000.0;

fn hz_to_mel(freq: f64) -> f64 {
    2595.0 * (1.0 + freq / 700.0).log10()
}

fn mel_to_hz(mel: f64) -> f64 {
    700.0 * (10f64.powf(mel / 2595.0) - 1.0)
}

fn mel_filters() -> Vec<Vec<f64>> {
    let n_freqs = N_FFT / 2 + 1;
    let all_freqs: Vec<f64> = (0..n_freqs)
        .map(|i| (SAMPLE_RATE as f64 / 2.0) * i as f64 / (n_freqs - 1) as f64)
        .collect();
    let m_min = hz_to_mel(F_MIN as f64);
    let m_max = hz_to_mel(F_MAX as f64);
    let f_pts: Vec<f64> = (0..(N_MELS + 2))
        .map(|i| mel_to_hz(m_min + (m_max - m_min) * i as f64 / (N_MELS + 1) as f64))
        .collect();

    let mut filters = vec![vec![0.0f64; N_MELS]; n_freqs];
    for (k, freq) in all_freqs.iter().enumerate() {
        for m in 0..N_MELS {
            let left = f_pts[m];
            let center = f_pts[m + 1];
            let right = f_pts[m + 2];
            let down = (freq - left) / (center - left);
            let up = (right - freq) / (right - center);
            let value = down.min(up).max(0.0);
            filters[k][m] = value;
        }
    }
    filters
}

pub struct MelFeatures {
    /// Row-major [N_MELS][frames], the same layout as the exported frontend.
    pub data: Vec<f32>,
    pub frames: usize,
}

/// Precomputed window, filters and FFT plan. Building these once matters in
/// streaming: a new packet arrives every 320 ms and none of them change.
pub struct Mel {
    window: Vec<f64>,
    filters: Vec<Vec<f64>>,
    fft: Arc<dyn Fft<f64>>,
}

impl Mel {
    pub fn new() -> Self {
        let window: Vec<f64> = (0..WIN)
            .map(|n| 0.5 * (1.0 - (2.0 * std::f64::consts::PI * n as f64 / WIN as f64).cos()))
            .collect();
        let mut planner = FftPlanner::<f64>::new();
        let fft = planner.plan_fft_forward(N_FFT);
        Self {
            window,
            filters: mel_filters(),
            fft,
        }
    }

    pub fn log_mel(&self, samples: &[f32]) -> MelFeatures {
        let frames = if samples.len() >= N_FFT {
            (samples.len() - N_FFT) / HOP + 1
        } else {
            0
        };
        let n_freqs = N_FFT / 2 + 1;
        let mut buffer = vec![Complex::new(0.0f64, 0.0f64); N_FFT];
        let mut out = vec![0.0f32; N_MELS * frames];

        for frame in 0..frames {
            let start = frame * HOP;
            for (n, slot) in buffer.iter_mut().enumerate() {
                *slot = Complex::new(samples[start + n] as f64 * self.window[n], 0.0);
            }
            self.fft.process(&mut buffer);

            let mut power = [0.0f64; 161];
            for (k, value) in power.iter_mut().enumerate() {
                *value = buffer[k].re * buffer[k].re + buffer[k].im * buffer[k].im;
            }
            debug_assert_eq!(n_freqs, power.len());

            for m in 0..N_MELS {
                let mut sum = 0.0f64;
                for k in 0..n_freqs {
                    sum += self.filters[k][m] * power[k];
                }
                out[m * frames + frame] = sum.clamp(1e-9, 1e9).ln() as f32;
            }
        }

        MelFeatures { data: out, frames }
    }
}
