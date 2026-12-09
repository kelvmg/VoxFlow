//! Trimming of quiet stretches around finished recordings before they are
//! transcribed.
//!
//! Works on fixed 20 ms frames and compares each frame's energy to an adaptive
//! noise floor: a low percentile over the whole recording. Because the floor
//! follows the quiet parts of whatever is recorded, it adapts to steady
//! background noise (fan, car, café) as well as to quiet or loud microphones.

/// 20 ms frames at 16 kHz.
const FRAME: usize = 320;
/// Percentile of the recording used as the floor (robust to dropout frames).
const FLOOR_PERCENTILE: f32 = 0.1;
/// A frame is voiced this far above the noise floor.
const SPEECH_DB: f32 = 10.0;
/// ...and above this absolute level (ignores near-silent hiss).
const MIN_SPEECH_DB: f32 = -55.0;
/// Consecutive voiced frames (60 ms) that count as speech, not a click.
const MIN_VOICED_RUN: u32 = 3;
/// Frames below this are digital silence (many devices deliver zeros while
/// the input stream warms up); they would drag the noise floor far below the
/// real background, so they are skipped.
const DIGITAL_SILENCE_DB: f32 = -90.0;

/// Audio kept before the first and after the last speech when trimming.
const TRIM_MARGIN: usize = 16_000;
/// Quiet stretches shorter than this are left alone.
const MIN_TRIM: usize = 2 * 16_000;

/// The part of a finished recording worth transcribing. Long quiet stretches
/// before the first and after the last speech are cut, keeping a margin:
/// after ~10 s of quiet the model drops or garbles a short phrase, and it
/// invents sentences in long trailing silence (the user paused before
/// speaking, or forgot to stop). The noise floor is taken over the whole
/// recording, so speech right at the start still stands out. Empty if the
/// recording is digital silence only; the whole recording if no speech is
/// found (very quiet speech is left to the model).
pub fn speech_range(samples: &[f32]) -> std::ops::Range<usize> {
    let mut prev: Option<f32> = None;
    let smoothed: Vec<Option<f32>> = samples
        .chunks(FRAME)
        .map(|frame| {
            let energy = frame.iter().map(|x| x * x).sum::<f32>() / frame.len() as f32;
            let db = 10.0 * (energy + 1e-10).log10();
            if db < DIGITAL_SILENCE_DB {
                prev = None;
                return None;
            }
            let s = prev.map_or(db, |p| 0.5 * p + 0.5 * db);
            prev = Some(s);
            Some(s)
        })
        .collect();

    let mut live: Vec<f32> = smoothed.iter().flatten().copied().collect();
    if live.is_empty() {
        return 0..0;
    }
    live.sort_by(|a, b| a.total_cmp(b));
    let floor = live[((live.len() - 1) as f32 * FLOOR_PERCENTILE) as usize];

    let (mut first, mut last, mut run) = (None, 0, 0);
    for (i, s) in smoothed.iter().enumerate() {
        let voiced = s.is_some_and(|s| s > floor + SPEECH_DB && s > MIN_SPEECH_DB);
        run = if voiced { run + 1 } else { 0 };
        if run >= MIN_VOICED_RUN as usize {
            first.get_or_insert(i + 1 - run);
            last = i + 1;
        }
    }
    let Some(first) = first else {
        return 0..samples.len();
    };
    let mut start = (first * FRAME).saturating_sub(TRIM_MARGIN);
    let mut end = (last * FRAME + TRIM_MARGIN).min(samples.len());
    if start < MIN_TRIM {
        start = 0;
    }
    if samples.len() - end < MIN_TRIM {
        end = samples.len();
    }
    start..end
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn digital_silence_returns_empty_range() {
        let silence = vec![0.0_f32; 16_000 * 3];
        assert_eq!(speech_range(&silence), 0..0);
    }

    #[test]
    fn uniform_quiet_noise_without_speech_peak_keeps_full_recording() {
        let hiss = vec![0.001_f32; 16_000 * 3];
        assert_eq!(speech_range(&hiss), 0..hiss.len());
    }

    #[test]
    fn trims_long_leading_and_trailing_quiet_with_one_second_margin() {
        // 10 seconds at 16 kHz: low noise floor, with clear speech at [4s..6s].
        let mut samples = vec![0.001_f32; 16_000 * 10];
        for s in &mut samples[16_000 * 4..16_000 * 6] {
            *s = 0.25;
        }
        let r = speech_range(&samples);
        // Speech starts at 64_000 -> trimmed to ~48_000 (3s); ends at 96_000 -> ~112_000 (7s).
        assert!(r.start >= 44_000 && r.start <= 50_000, "unexpected start {}", r.start);
        assert!(r.end >= 110_000 && r.end <= 116_000, "unexpected end {}", r.end);
    }

    #[test]
    fn keeps_short_quiet_edges_under_two_seconds() {
        // 4 seconds total with speech at [1s..3s]: after 1s margin, edges are 0s (< MIN_TRIM).
        let mut samples = vec![0.001_f32; 16_000 * 4];
        for s in &mut samples[16_000..16_000 * 3] {
            *s = 0.25;
        }
        assert_eq!(speech_range(&samples), 0..samples.len());
    }
}
