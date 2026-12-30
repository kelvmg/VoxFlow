//! On-device speaker diarization powered by the existing ONNX Runtime (`ort`)
//! and `rustfft` dependencies:
//! 1. `pyannote-segmentation-3.0` (int8 ONNX, MIT) extracts per-frame speaker
//!    activity and overlap using a 10 s sliding window and 7-class powerset decoding.
//! 2. `3D-Speaker CAM++` (ONNX, Apache 2.0) extracts 192-dim L2-normalized voice
//!    embeddings from Kaldi 80-bin log-mel Fbank features with global mean normalization.
//! 3. Average-linkage Agglomerative Hierarchical Clustering (AHC) on cosine
//!    similarity groups local speaker turns into global speakers (auto or fixed count)
//!    and returns both clean timestamped speaker segments and each speaker's
//!    192-dim voiceprint centroid for VoxFlow's local speaker voice database.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};

use anyhow::{ensure, Context, Result};
use once_cell::sync::Lazy;
use ort::session::builder::GraphOptimizationLevel;
use ort::session::Session;
use ort::value::Tensor;
use rustfft::num_complex::Complex;
use rustfft::{Fft, FftPlanner};

use crate::ort_runtime;

pub const SAMPLE_RATE: usize = 16_000;
const SEG_WINDOW_SAMPLES: usize = 160_000; // 10.0 s
const SEG_RF_SIZE: usize = 991;
const SEG_RF_SHIFT: usize = 270;
const SEG_LOCAL_SPEAKERS: usize = 3;
const SEG_NUM_CLASSES: usize = 7;

// Kaldi 80-bin Fbank parameters matching 3D-Speaker CAM++ / sherpa-onnx.
const FBANK_WIN: usize = 400; // 25 ms at 16 kHz
const FBANK_HOP: usize = 160; // 10 ms at 16 kHz
const FBANK_NFFT: usize = 512;
const FBANK_MELS: usize = 80;
const FBANK_LOW_FREQ: f64 = 20.0;
const FBANK_HIGH_FREQ: f64 = 8000.0;
const FBANK_PREEMPH: f64 = 0.97;

// Default clustering threshold for 192-dim CAM++ L2-normalized embeddings.
const DEFAULT_CLUSTER_SIMILARITY: f32 = 0.50;
// Post-UPGMA centroid merge threshold (auto mode): merges over-split clusters of the same person.
const CENTROID_MERGE_SIMILARITY: f32 = 0.56;
const MIN_EMBEDDING_FRAMES: usize = 10; // ~0.17 s minimum clean speech to assign an embedding
const MIN_CLUSTER_CLEAN_SAMPLES: usize = 32_000; // 2.0 s (20% of 10 s window) of clean speech to form clusters
const MIN_DURATION_OFF_SEC: f64 = 0.5;
const MIN_DURATION_ON_SEC: f64 = 0.3;
const SAME_SPEAKER_MERGE_GAP_MS: u64 = 1200;

// Step 4.5: fine-grained CAM++ Viterbi re-segmentation parameters.
const REFINE_WIN_SAMPLES: usize = 24_000; // 1.5 s window
const REFINE_HOP_SAMPLES: usize = 12_000; // 0.75 s hop
const REFINE_MIN_SPEECH_SAMPLES: usize = 8_000; // >= 0.5 s active speech in window
const REFINE_SWITCH_PENALTY_CONTIGUOUS: f32 = 0.16;
const REFINE_SWITCH_PENALTY_AFTER_PAUSE: f32 = 0.05;
const REFINE_PYANNOTE_PRIOR: f32 = 0.03;

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct DiarizedSegment {
    pub start_ms: u64,
    pub end_ms: u64,
    pub speaker: usize,
}

#[derive(Debug, Clone)]
pub struct DiarizedSpeaker {
    pub index: usize,
    pub embedding: Vec<f32>,
}

#[derive(Debug, Clone)]
pub struct DiarizationResult {
    pub segments: Vec<DiarizedSegment>,
    pub speakers: Vec<DiarizedSpeaker>,
}

struct DiarizationSessions {
    seg_path: PathBuf,
    emb_path: PathBuf,
    seg_session: Session,
    emb_session: Session,
    fbank: KaldiFbank,
}

struct EmbeddingOnlySession {
    emb_path: PathBuf,
    emb_session: Session,
    fbank: KaldiFbank,
}

static DIARIZATION_CACHE: Lazy<Mutex<Option<DiarizationSessions>>> = Lazy::new(|| Mutex::new(None));
static EMB_ONLY_CACHE: Lazy<Mutex<Option<EmbeddingOnlySession>>> = Lazy::new(|| Mutex::new(None));

/// Non-blocking eviction of the full pyannote+CAM++ diarization session cache.
/// Drops the ONNX sessions outside the lock so active diarization is never blocked.
pub fn try_evict_diarization_only() -> bool {
    let dropped = match DIARIZATION_CACHE.try_lock() {
        Ok(mut guard) => guard.take(),
        Err(_) => return false,
    };
    let evicted = dropped.is_some();
    drop(dropped);
    evicted
}

/// Non-blocking eviction of both diarization and standalone voiceprint caches.
pub fn try_evict_caches() -> bool {
    let diar_evicted = try_evict_diarization_only();
    let dropped_emb = match EMB_ONLY_CACHE.try_lock() {
        Ok(mut guard) => guard.take(),
        Err(_) => None,
    };
    let emb_evicted = dropped_emb.is_some();
    drop(dropped_emb);
    diar_evicted || emb_evicted
}

const SINGLE_EMB_MIN_SAMPLES: usize = 16_000; // 1.0 s minimum for a reliable single-turn voiceprint
const SINGLE_EMB_MAX_SAMPLES: usize = 20 * SAMPLE_RATE; // cap at 20 s to stay <150 ms

/// Extracts a single L2-normalized 192-dim `CAM++` voiceprint from a 16 kHz mono PCM slice.
/// Reuses the cached diarization embedding session if already loaded, otherwise caches
/// a standalone `CAM++` session so we never load `pyannote` unnecessarily.
pub fn extract_embedding(pcm: &[f32], emb_path: &Path, library: &Path) -> Result<Vec<f32>> {
    ensure!(
        pcm.len() >= SINGLE_EMB_MIN_SAMPLES,
        "Audio slice too short for voiceprint ({:.2}s < 1.00s)",
        pcm.len() as f32 / SAMPLE_RATE as f32
    );
    let capped = if pcm.len() > SINGLE_EMB_MAX_SAMPLES {
        &pcm[..SINGLE_EMB_MAX_SAMPLES]
    } else {
        pcm
    };

    // Fast path: reuse already-loaded CAM++ session from DIARIZATION_CACHE if same model path.
    if let Ok(mut guard) = DIARIZATION_CACHE.lock() {
        if let Some(sessions) = guard.as_mut() {
            if sessions.emb_path == emb_path {
                return run_campp_on_slice(capped, &mut sessions.emb_session, &sessions.fbank);
            }
        }
    }

    // Standalone lightweight CAM++ cache (no pyannote loaded).
    let mut guard = EMB_ONLY_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let needs_load = guard
        .as_ref()
        .map(|s| s.emb_path != emb_path)
        .unwrap_or(true);
    if needs_load {
        let environment = ort_runtime::environment(library)?;
        let mut builder = Session::builder(environment)?
            .with_intra_threads(2)
            .and_then(|b| b.with_inter_threads(1))
            .and_then(|b| b.with_optimization_level(GraphOptimizationLevel::Level3))
            .map_err(|e| anyhow::anyhow!("configure CAM++ session: {e}"))?;
        let emb_session = builder
            .commit_from_file(emb_path)
            .with_context(|| format!("load CAM++ from {}", emb_path.display()))?;
        *guard = Some(EmbeddingOnlySession {
            emb_path: emb_path.to_path_buf(),
            emb_session,
            fbank: KaldiFbank::new(),
        });
    }
    let state = guard.as_mut().expect("CAM++ session cached");
    run_campp_on_slice(capped, &mut state.emb_session, &state.fbank)
}

fn run_campp_on_slice(pcm: &[f32], emb_session: &mut Session, fbank: &KaldiFbank) -> Result<Vec<f32>> {
    let (n_frames, feats) = fbank.compute_normalized(pcm);
    ensure!(n_frames >= 5, "Too few acoustic frames for CAM++ ({n_frames})");
    let feat_tensor = Tensor::<f32>::from_array(([1i64, n_frames as i64, FBANK_MELS as i64], feats))
        .map_err(|e| anyhow::anyhow!("create fbank tensor: {e}"))?;
    let out = emb_session
        .run(ort::inputs![feat_tensor])
        .map_err(|e| anyhow::anyhow!("run CAM++ embedding: {e}"))?;
    let (_, emb_slice) = out[0]
        .try_extract_tensor::<f32>()
        .map_err(|e| anyhow::anyhow!("extract CAM++ embedding: {e}"))?;
    let norm = l2_normalize(emb_slice);
    ensure!(!norm.is_empty(), "Empty CAM++ embedding");
    Ok(norm)
}

pub fn embedding_to_json(embedding: &[f32]) -> String {
    let mut out = String::with_capacity(embedding.len() * 10 + 2);
    out.push('[');
    for (i, &v) in embedding.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        let clean = if v.is_finite() { v } else { 0.0 };
        let _ = std::fmt::Write::write_fmt(&mut out, format_args!("{clean:.6}"));
    }
    out.push(']');
    out
}

impl DiarizationSessions {
    fn load(seg_path: &Path, emb_path: &Path, library: &Path) -> Result<Self> {
        let environment = ort_runtime::environment(library)?;
        let load_session = |path: &Path, label: &str| -> Result<Session> {
            let mut builder = Session::builder(environment)?
                .with_intra_threads(2)
                .and_then(|b| b.with_inter_threads(1))
                .and_then(|b| b.with_optimization_level(GraphOptimizationLevel::Level3))
                .map_err(|e| anyhow::anyhow!("configure {label} session: {e}"))?;
            builder
                .commit_from_file(path)
                .with_context(|| format!("load {label} from {}", path.display()))
        };
        let seg_session = load_session(seg_path, "pyannote segmentation")?;
        let emb_session = load_session(emb_path, "CAM++ speaker embedding")?;
        Ok(Self {
            seg_path: seg_path.to_path_buf(),
            emb_path: emb_path.to_path_buf(),
            seg_session,
            emb_session,
            fbank: KaldiFbank::new(),
        })
    }
}

/// Runs full on-device speaker diarization on 16 kHz mono PCM samples in `[-1.0, 1.0]`.
///
/// - `num_speakers_hint`: `0` for automatic speaker count, or `1..=12` for a fixed count.
/// - Returns `Ok(None)` when cancelled via `cancel`.
pub fn diarize(
    pcm: &[f32],
    seg_path: &Path,
    emb_path: &Path,
    library: &Path,
    num_speakers_hint: usize,
    cancel: &AtomicBool,
) -> Result<Option<DiarizationResult>> {
    if pcm.is_empty() {
        return Ok(Some(DiarizationResult {
            segments: Vec::new(),
            speakers: Vec::new(),
        }));
    }
    if cancel.load(Ordering::Acquire) {
        return Ok(None);
    }

    let mut guard = DIARIZATION_CACHE
        .lock()
        .unwrap_or_else(|poisoned| poisoned.into_inner());
    let needs_load = guard
        .as_ref()
        .map(|s| s.seg_path != seg_path || s.emb_path != emb_path)
        .unwrap_or(true);
    if needs_load {
        let loaded = DiarizationSessions::load(seg_path, emb_path, library)?;
        *guard = Some(loaded);
    }
    let sessions = guard.as_mut().expect("diarization sessions cached");

    // Use 1 s step for short recordings (<= 3 min) and 2 s step for longer meetings;
    // Step 4.5 (CAM++ Viterbi re-segmentation) refines turn boundaries at 0.75 s resolution.
    let window_shift = if pcm.len() > 3 * 60 * SAMPLE_RATE {
        32_000
    } else {
        16_000
    };

    // Step 1: Sliding-window pyannote segmentation.
    let mut chunk_offsets: Vec<usize> = Vec::new();
    if pcm.len() <= SEG_WINDOW_SAMPLES {
        chunk_offsets.push(0);
    } else {
        let mut pos = 0usize;
        while pos + SEG_WINDOW_SAMPLES <= pcm.len() {
            chunk_offsets.push(pos);
            pos += window_shift;
        }
        if let Some(&last) = chunk_offsets.last() {
            if last + SEG_WINDOW_SAMPLES < pcm.len() {
                chunk_offsets.push(pos);
            }
        }
    }

    let mut chunk_labels: Vec<Vec<[u8; SEG_LOCAL_SPEAKERS]>> = Vec::with_capacity(chunk_offsets.len());
    let mut window_buf = vec![0.0f32; SEG_WINDOW_SAMPLES];

    for &offset in &chunk_offsets {
        if cancel.load(Ordering::Acquire) {
            return Ok(None);
        }
        window_buf.fill(0.0);
        let avail = pcm.len().saturating_sub(offset).min(SEG_WINDOW_SAMPLES);
        window_buf[..avail].copy_from_slice(&pcm[offset..offset + avail]);

        let input = Tensor::<f32>::from_array(([1i64, 1, SEG_WINDOW_SAMPLES as i64], window_buf.clone()))
            .map_err(|e| anyhow::anyhow!("create segmentation tensor: {e}"))?;
        let outputs = sessions
            .seg_session
            .run(ort::inputs![input])
            .map_err(|e| anyhow::anyhow!("run pyannote segmentation: {e}"))?;
        let (shape, data) = outputs[0]
            .try_extract_tensor::<f32>()
            .map_err(|e| anyhow::anyhow!("extract segmentation output: {e}"))?;
        ensure!(
            shape.len() == 3 && shape[0] == 1 && shape[2] as usize == SEG_NUM_CLASSES,
            "unexpected segmentation output shape: {shape:?}"
        );
        let num_frames = shape[1] as usize;
        let mut frames = Vec::with_capacity(num_frames);
        for f in 0..num_frames {
            let row = &data[f * SEG_NUM_CLASSES..(f + 1) * SEG_NUM_CLASSES];
            let cls = argmax(row);
            frames.push(powerset_class_to_speakers(cls));
        }
        chunk_labels.push(frames);
    }

    if chunk_labels.is_empty() {
        return Ok(Some(DiarizationResult {
            segments: Vec::new(),
            speakers: Vec::new(),
        }));
    }

    let frames_per_chunk = chunk_labels[0].len();
    let total_frames = ((SEG_WINDOW_SAMPLES + (chunk_offsets.len().saturating_sub(1)) * window_shift)
        / SEG_RF_SHIFT)
        + 2;
    let speakers_per_frame = compute_speakers_per_frame(
        &chunk_labels,
        &chunk_offsets,
        total_frames,
    );
    if speakers_per_frame.iter().copied().max().unwrap_or(0) == 0 {
        return Ok(Some(DiarizationResult {
            segments: Vec::new(),
            speakers: Vec::new(),
        }));
    }

    // Step 2: Extract 192-dim CAM++ speaker embeddings for active non-overlapping (chunk, local_speaker) pairs.
    let mut pairs: Vec<(usize, usize)> = Vec::new();
    let mut embeddings: Vec<Vec<f32>> = Vec::new();
    let mut clean_samples_per_emb: Vec<usize> = Vec::new();
    let mut speech_buf: Vec<f32> = Vec::with_capacity(SEG_WINDOW_SAMPLES);

    for (chunk_idx, frames) in chunk_labels.iter().enumerate() {
        if cancel.load(Ordering::Acquire) {
            return Ok(None);
        }
        let sample_offset = chunk_offsets[chunk_idx];
        for spk in 0..SEG_LOCAL_SPEAKERS {
            // Only extract embeddings from non-overlapping frames so simultaneous speech
            // never contaminates voiceprints or spawns phantom mixed-voice clusters.
            speech_buf.clear();
            let mut run_start: Option<usize> = None;
            let mut active_frames = 0usize;
            for (fi, f) in frames.iter().enumerate() {
                let is_clean_on = f[spk] == 1 && (f[0] + f[1] + f[2]) == 1;
                if is_clean_on {
                    active_frames += 1;
                    if run_start.is_none() {
                        run_start = Some(fi);
                    }
                } else if let Some(s) = run_start.take() {
                    append_frame_slice(pcm, sample_offset, s, fi, frames_per_chunk, &mut speech_buf);
                }
            }
            if let Some(s) = run_start {
                append_frame_slice(pcm, sample_offset, s, frames_per_chunk, frames_per_chunk, &mut speech_buf);
            }

            if active_frames < MIN_EMBEDDING_FRAMES || speech_buf.len() < FBANK_WIN + FBANK_HOP * 4 {
                continue;
            }

            let (n_frames, feats) = sessions.fbank.compute_normalized(&speech_buf);
            if n_frames < 5 {
                continue;
            }
            let feat_tensor = Tensor::<f32>::from_array(([1i64, n_frames as i64, FBANK_MELS as i64], feats))
                .map_err(|e| anyhow::anyhow!("create fbank tensor: {e}"))?;
            let out = sessions
                .emb_session
                .run(ort::inputs![feat_tensor])
                .map_err(|e| anyhow::anyhow!("run CAM++ embedding: {e}"))?;
            let (_, emb_slice) = out[0]
                .try_extract_tensor::<f32>()
                .map_err(|e| anyhow::anyhow!("extract CAM++ embedding: {e}"))?;
            let norm = l2_normalize(emb_slice);
            if !norm.is_empty() {
                pairs.push((chunk_idx, spk));
                embeddings.push(norm);
                clean_samples_per_emb.push(speech_buf.len());
            }
        }
    }

    if embeddings.is_empty() {
        return Ok(Some(DiarizationResult {
            segments: Vec::new(),
            speakers: Vec::new(),
        }));
    }

    // Step 3: Cluster long clean embeddings (>= 2 s clean speech) first so short noisy
    // interjections cannot spawn phantom speakers, then assign shorter fragments to the
    // nearest cluster centroid (matching pyannote / sherpa-onnx).
    let target_k = if num_speakers_hint > 0 { Some(num_speakers_hint) } else { None };
    let (cluster_ids, used_for_clustering) = cluster_embeddings_filtered(
        &embeddings,
        &clean_samples_per_emb,
        MIN_CLUSTER_CLEAN_SAMPLES,
        target_k,
        DEFAULT_CLUSTER_SIMILARITY,
    );
    let raw_num_speakers = cluster_ids.iter().copied().max().unwrap_or(0) + 1;

    let mut pair_to_cluster: HashMap<(usize, usize), usize> = HashMap::with_capacity(pairs.len());
    for (&pair, &cid) in pairs.iter().zip(cluster_ids.iter()) {
        pair_to_cluster.insert(pair, cid);
    }

    // Step 4: Vote per frame across overlapping windows.
    let mut votes = vec![vec![0u32; raw_num_speakers]; total_frames];
    for (chunk_idx, frames) in chunk_labels.iter().enumerate() {
        let start_frame = ((chunk_offsets[chunk_idx] as f64) / (SEG_RF_SHIFT as f64) + 0.5) as usize;
        for (fi, f) in frames.iter().enumerate() {
            let gf = start_frame + fi;
            if gf >= total_frames {
                break;
            }
            for spk in 0..SEG_LOCAL_SPEAKERS {
                if f[spk] == 1 {
                    if let Some(&cid) = pair_to_cluster.get(&(chunk_idx, spk)) {
                        votes[gf][cid] += 1;
                    }
                }
            }
        }
    }

    let stop_frame = ((pcm.len() as f64) / (SEG_RF_SHIFT as f64)).ceil() as usize;
    let used_frames = stop_frame.min(total_frames);

    let mut active_grid = vec![vec![false; used_frames]; raw_num_speakers];
    let mut order_buf: Vec<usize> = (0..raw_num_speakers).collect();
    for fi in 0..used_frames {
        let k = (speakers_per_frame[fi] as usize).min(raw_num_speakers);
        if k == 0 {
            continue;
        }
        order_buf.sort_by(|&a, &b| votes[fi][b].cmp(&votes[fi][a]).then_with(|| a.cmp(&b)));
        for &cid in order_buf.iter().take(k) {
            if votes[fi][cid] > 0 {
                active_grid[cid][fi] = true;
            }
        }
    }

    // Step 5: Convert active frames into clean timestamped segments per speaker.
    let scale = (SEG_RF_SHIFT as f64) / (SAMPLE_RATE as f64);
    let scale_offset = (SEG_RF_SIZE as f64) / (SAMPLE_RATE as f64) * 0.5;
    let max_audio_ms = (pcm.len() as u64 * 1000) / (SAMPLE_RATE as u64);

    // Build clean normalized centroids per raw cluster for Step 4.5 refinement and voiceprints.
    let emb_dim = embeddings[0].len();
    let raw_centroids = compute_cluster_centroids(
        &embeddings,
        &cluster_ids,
        &used_for_clustering,
        raw_num_speakers,
        emb_dim,
    );

    // Step 4.5: Fine-grained 1.5 s CAM++ Viterbi re-segmentation over VAD speech when >= 2 speakers
    // are present, catching short turns (1.5-5 s) that pyannote's 10 s window missed or inverted.
    let mut coalesced = if raw_num_speakers >= 2 && pcm.len() >= REFINE_WIN_SAMPLES {
        match refine_segments_viterbi(
            pcm,
            sessions,
            &speakers_per_frame[..used_frames],
            &votes[..used_frames],
            &raw_centroids,
            max_audio_ms,
            cancel,
        )? {
            Some(refined) => refined,
            None => return Ok(None),
        }
    } else {
        Vec::new()
    };

    if coalesced.is_empty() {
        let mut raw_segments: Vec<DiarizedSegment> = Vec::new();
        for cid in 0..raw_num_speakers {
            let mut spk_segs: Vec<(f64, f64)> = Vec::new();
            let mut is_active = false;
            let mut seg_start = 0usize;
            for fi in 0..used_frames {
                if active_grid[cid][fi] {
                    if !is_active {
                        is_active = true;
                        seg_start = fi;
                    }
                } else if is_active {
                    spk_segs.push((
                        seg_start as f64 * scale + scale_offset,
                        fi as f64 * scale + scale_offset,
                    ));
                    is_active = false;
                }
            }
            if is_active {
                spk_segs.push((
                    seg_start as f64 * scale + scale_offset,
                    (used_frames.saturating_sub(1)) as f64 * scale + scale_offset,
                ));
            }

            // Merge short silences within the same speaker.
            let merged = merge_close_intervals(&spk_segs, MIN_DURATION_OFF_SEC);
            for (s, e) in merged {
                if e - s < MIN_DURATION_ON_SEC {
                    continue;
                }
                let start_ms = ((s * 1000.0).round().max(0.0) as u64).min(max_audio_ms);
                let end_ms = ((e * 1000.0).round().max(0.0) as u64).min(max_audio_ms);
                if end_ms > start_ms {
                    raw_segments.push(DiarizedSegment {
                        start_ms,
                        end_ms,
                        speaker: cid,
                    });
                }
            }
        }

        raw_segments.sort_by(|a, b| a.start_ms.cmp(&b.start_ms).then_with(|| a.end_ms.cmp(&b.end_ms)));

        // Merge consecutive segments of the same speaker separated by a brief pause.
        for seg in raw_segments {
            if let Some(last) = coalesced.last_mut() {
                if last.speaker == seg.speaker && seg.start_ms <= last.end_ms + SAME_SPEAKER_MERGE_GAP_MS {
                    last.end_ms = last.end_ms.max(seg.end_ms);
                    continue;
                }
            }
            coalesced.push(seg);
        }
    }

    // Relabel speaker indices cleanly by order of first appearance (0, 1, 2...).
    let mut remap: HashMap<usize, usize> = HashMap::new();
    for seg in &mut coalesced {
        let next_id = remap.len();
        let canonical = *remap.entry(seg.speaker).or_insert(next_id);
        seg.speaker = canonical;
    }

    // Map each canonical speaker to its L2-normalized centroid voiceprint.
    let mut speakers = vec![
        DiarizedSpeaker {
            index: 0,
            embedding: Vec::new(),
        };
        remap.len()
    ];
    for (&raw_cid, &canonical) in &remap {
        speakers[canonical] = DiarizedSpeaker {
            index: canonical,
            embedding: raw_centroids[raw_cid].clone(),
        };
    }

    Ok(Some(DiarizationResult {
        segments: coalesced,
        speakers,
    }))
}

fn compute_cluster_centroids(
    embeddings: &[Vec<f32>],
    cluster_ids: &[usize],
    is_core: &[bool],
    num_clusters: usize,
    emb_dim: usize,
) -> Vec<Vec<f32>> {
    let mut clean_sums = vec![vec![0.0f32; emb_dim]; num_clusters];
    let mut clean_counts = vec![0usize; num_clusters];
    let mut all_sums = vec![vec![0.0f32; emb_dim]; num_clusters];
    let mut all_counts = vec![0usize; num_clusters];

    for ((emb, &cid), &core) in embeddings.iter().zip(cluster_ids.iter()).zip(is_core.iter()) {
        if cid >= num_clusters {
            continue;
        }
        for (c, &v) in all_sums[cid].iter_mut().zip(emb.iter()) {
            *c += v;
        }
        all_counts[cid] += 1;
        if core {
            for (c, &v) in clean_sums[cid].iter_mut().zip(emb.iter()) {
                *c += v;
            }
            clean_counts[cid] += 1;
        }
    }

    clean_sums
        .into_iter()
        .zip(all_sums)
        .enumerate()
        .map(|(cid, (clean_sum, all_sum))| {
            if clean_counts[cid] > 0 {
                l2_normalize(&clean_sum)
            } else if all_counts[cid] > 0 {
                l2_normalize(&all_sum)
            } else {
                all_sum
            }
        })
        .collect()
}

struct RefineWindow {
    owned_start_ms: u64,
    owned_end_ms: u64,
    win_start_sample: usize,
    scores: Vec<f32>,
}

/// Refines multi-speaker turn boundaries by sliding a 1.5 s CAM++ probe (0.75 s hop) across
/// pyannote's active speech frames and solving the optimal speaker path with pause-aware Viterbi.
fn refine_segments_viterbi(
    pcm: &[f32],
    sessions: &mut DiarizationSessions,
    speakers_per_frame: &[u8],
    votes: &[Vec<u32>],
    centroids: &[Vec<f32>],
    max_audio_ms: u64,
    cancel: &AtomicBool,
) -> Result<Option<Vec<DiarizedSegment>>> {
    let num_speakers = centroids.len();
    let num_frames = speakers_per_frame.len();
    if num_speakers < 2 || num_frames == 0 {
        return Ok(Some(Vec::new()));
    }

    let mut windows: Vec<RefineWindow> = Vec::new();
    let mut speech_buf: Vec<f32> = Vec::with_capacity(REFINE_WIN_SAMPLES);
    let mut pos = 0usize;

    while pos < pcm.len() {
        if cancel.load(Ordering::Acquire) {
            return Ok(None);
        }
        let win_end = (pos + REFINE_WIN_SAMPLES).min(pcm.len());
        if win_end - pos < REFINE_MIN_SPEECH_SAMPLES {
            break;
        }

        let f0 = ((pos as f64) / (SEG_RF_SHIFT as f64)).floor() as usize;
        let f1 = (((win_end as f64) / (SEG_RF_SHIFT as f64)).ceil() as usize).min(num_frames);
        if f0 >= f1 {
            pos += REFINE_HOP_SAMPLES;
            continue;
        }

        // Gather only VAD-active samples inside this 1.5 s window and track tight speech bounds.
        speech_buf.clear();
        let mut first_active_f: Option<usize> = None;
        let mut last_active_f: usize = f0;
        let mut vote_sum = vec![0u64; num_speakers];

        for fi in f0..f1 {
            if speakers_per_frame[fi] > 0 {
                if first_active_f.is_none() {
                    first_active_f = Some(fi);
                }
                last_active_f = fi;
                let s = (fi * SEG_RF_SHIFT).max(pos).min(pcm.len());
                let e = ((fi + 1) * SEG_RF_SHIFT).min(win_end).min(pcm.len());
                if e > s {
                    speech_buf.extend_from_slice(&pcm[s..e]);
                }
                for (cid, &v) in votes[fi].iter().enumerate() {
                    if cid < num_speakers {
                        vote_sum[cid] += v as u64;
                    }
                }
            }
        }

        if speech_buf.len() >= REFINE_MIN_SPEECH_SAMPLES {
            let (n_frames, feats) = sessions.fbank.compute_normalized(&speech_buf);
            if n_frames >= 5 {
                let feat_tensor =
                    Tensor::<f32>::from_array(([1i64, n_frames as i64, FBANK_MELS as i64], feats))
                        .map_err(|e| anyhow::anyhow!("create refine fbank tensor: {e}"))?;
                let out = sessions
                    .emb_session
                    .run(ort::inputs![feat_tensor])
                    .map_err(|e| anyhow::anyhow!("run refine CAM++ embedding: {e}"))?;
                let (_, emb_slice) = out[0]
                    .try_extract_tensor::<f32>()
                    .map_err(|e| anyhow::anyhow!("extract refine CAM++ embedding: {e}"))?;
                let emb = l2_normalize(emb_slice);

                let pyannote_best = vote_sum
                    .iter()
                    .enumerate()
                    .max_by_key(|&(_, &v)| v)
                    .filter(|&(_, &v)| v > 0)
                    .map(|(cid, _)| cid);

                let mut scores = Vec::with_capacity(num_speakers);
                for (cid, centroid) in centroids.iter().enumerate() {
                    let mut sc = cosine_similarity(&emb, centroid);
                    if pyannote_best == Some(cid) {
                        sc += REFINE_PYANNOTE_PRIOR;
                    }
                    scores.push(sc);
                }

                // Each window owns its central 0.75 s slot, clamped to actual VAD speech onset/offset.
                let half_hop = REFINE_HOP_SAMPLES / 2;
                let center = pos + (win_end - pos) / 2;
                let slot_start_sample = center.saturating_sub(half_hop).max(pos);
                let slot_end_sample = (center + half_hop).min(win_end);

                let vad_start_sample = first_active_f.unwrap_or(f0) * SEG_RF_SHIFT;
                let vad_end_sample = ((last_active_f + 1) * SEG_RF_SHIFT).min(pcm.len());

                let owned_s = slot_start_sample.max(vad_start_sample).min(pcm.len());
                let owned_e = slot_end_sample.min(vad_end_sample).max(owned_s);
                let owned_start_ms = ((owned_s as u64) * 1000 / SAMPLE_RATE as u64).min(max_audio_ms);
                let owned_end_ms = ((owned_e as u64) * 1000 / SAMPLE_RATE as u64).min(max_audio_ms);

                if owned_end_ms > owned_start_ms {
                    windows.push(RefineWindow {
                        owned_start_ms,
                        owned_end_ms,
                        win_start_sample: pos,
                        scores,
                    });
                }
            }
        }

        pos += REFINE_HOP_SAMPLES;
    }

    if windows.is_empty() {
        return Ok(Some(Vec::new()));
    }

    let path = viterbi_decode_windows(&windows, num_speakers);
    let min_on_ms = (MIN_DURATION_ON_SEC * 1000.0).round() as u64;

    let mut segments: Vec<DiarizedSegment> = Vec::new();
    for (w, &spk) in windows.iter().zip(path.iter()) {
        if let Some(last) = segments.last_mut() {
            if last.speaker == spk && w.owned_start_ms <= last.end_ms + SAME_SPEAKER_MERGE_GAP_MS {
                last.end_ms = last.end_ms.max(w.owned_end_ms);
                continue;
            }
        }
        segments.push(DiarizedSegment {
            start_ms: w.owned_start_ms,
            end_ms: w.owned_end_ms,
            speaker: spk,
        });
    }

    segments.retain(|s| s.end_ms.saturating_sub(s.start_ms) >= min_on_ms);
    Ok(Some(segments))
}

fn viterbi_decode_windows(windows: &[RefineWindow], num_speakers: usize) -> Vec<usize> {
    let n = windows.len();
    if n == 0 || num_speakers == 0 {
        return Vec::new();
    }
    let mut dp = vec![vec![0.0f32; num_speakers]; n];
    let mut back = vec![vec![0usize; num_speakers]; n];

    dp[0].copy_from_slice(&windows[0].scores[..num_speakers]);
    for i in 1..n {
        let sample_gap = windows[i]
            .win_start_sample
            .saturating_sub(windows[i - 1].win_start_sample);
        let penalty = if sample_gap > REFINE_HOP_SAMPLES + REFINE_HOP_SAMPLES / 2 {
            REFINE_SWITCH_PENALTY_AFTER_PAUSE
        } else {
            REFINE_SWITCH_PENALTY_CONTIGUOUS
        };
        for c in 0..num_speakers {
            let mut best_prev = 0usize;
            let mut best_val = f32::NEG_INFINITY;
            for p in 0..num_speakers {
                let v = dp[i - 1][p] - if p == c { 0.0 } else { penalty };
                if v > best_val {
                    best_val = v;
                    best_prev = p;
                }
            }
            dp[i][c] = windows[i].scores[c] + best_val;
            back[i][c] = best_prev;
        }
    }

    let mut path = vec![0usize; n];
    let mut best_last = 0usize;
    let mut best_score = f32::NEG_INFINITY;
    for c in 0..num_speakers {
        if dp[n - 1][c] > best_score {
            best_score = dp[n - 1][c];
            best_last = c;
        }
    }
    path[n - 1] = best_last;
    for i in (0..n - 1).rev() {
        path[i] = back[i + 1][path[i + 1]];
    }
    path
}

/// Serializes [`DiarizationResult`] to compact JSON without needing serde.
pub fn result_to_json(res: &DiarizationResult) -> String {
    let mut out = String::with_capacity(res.segments.len() * 48 + res.speakers.len() * 1800);
    out.push_str("{\"segments\":[");
    for (i, seg) in res.segments.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str(&format!(
            "{{\"startMs\":{},\"endMs\":{},\"speaker\":{}}}",
            seg.start_ms, seg.end_ms, seg.speaker
        ));
    }
    out.push_str("],\"speakers\":[");
    for (i, spk) in res.speakers.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        out.push_str(&format!("{{\"index\":{},\"embedding\":[", spk.index));
        for (j, &v) in spk.embedding.iter().enumerate() {
            if j > 0 {
                out.push(',');
            }
            if v.is_finite() {
                out.push_str(&format!("{v:.5}"));
            } else {
                out.push('0');
            }
        }
        out.push_str("]}");
    }
    out.push_str("]}");
    out
}

fn append_frame_slice(
    pcm: &[f32],
    sample_offset: usize,
    start_frame: usize,
    end_frame: usize,
    frames_per_chunk: usize,
    out: &mut Vec<f32>,
) {
    if frames_per_chunk == 0 || end_frame <= start_frame {
        return;
    }
    let s = sample_offset + (start_frame * SEG_WINDOW_SAMPLES) / frames_per_chunk;
    let e = (sample_offset + (end_frame * SEG_WINDOW_SAMPLES) / frames_per_chunk).min(pcm.len());
    if e > s && s < pcm.len() {
        out.extend_from_slice(&pcm[s..e]);
    }
}

fn argmax(slice: &[f32]) -> usize {
    let mut best_idx = 0usize;
    let mut best_val = f32::NEG_INFINITY;
    for (i, &v) in slice.iter().enumerate() {
        if v > best_val {
            best_val = v;
            best_idx = i;
        }
    }
    best_idx
}

/// 7-class powerset mapping for `pyannote-segmentation-3.0` (`num_speakers=3, max_classes=2`).
pub(crate) fn powerset_class_to_speakers(cls: usize) -> [u8; SEG_LOCAL_SPEAKERS] {
    match cls {
        1 => [1, 0, 0],
        2 => [0, 1, 0],
        3 => [0, 0, 1],
        4 => [1, 1, 0],
        5 => [1, 0, 1],
        6 => [0, 1, 1],
        _ => [0, 0, 0],
    }
}

fn compute_speakers_per_frame(
    chunk_labels: &[Vec<[u8; SEG_LOCAL_SPEAKERS]>],
    chunk_offsets: &[usize],
    total_frames: usize,
) -> Vec<u8> {
    let mut sum = vec![0.0f64; total_frames];
    let mut cnt = vec![0.0f64; total_frames];
    for (chunk_idx, frames) in chunk_labels.iter().enumerate() {
        let start = ((chunk_offsets[chunk_idx] as f64) / (SEG_RF_SHIFT as f64) + 0.5) as usize;
        for (fi, f) in frames.iter().enumerate() {
            let gf = start + fi;
            if gf >= total_frames {
                break;
            }
            sum[gf] += (f[0] + f[1] + f[2]) as f64;
            cnt[gf] += 1.0;
        }
    }
    sum.into_iter()
        .zip(cnt)
        .map(|(s, c)| {
            if c <= 0.0 {
                0
            } else {
                ((s / c) + 0.5).floor().clamp(0.0, 3.0) as u8
            }
        })
        .collect()
}

fn merge_close_intervals(intervals: &[(f64, f64)], max_gap: f64) -> Vec<(f64, f64)> {
    let mut out: Vec<(f64, f64)> = Vec::with_capacity(intervals.len());
    for &(s, e) in intervals {
        if let Some(last) = out.last_mut() {
            if s <= last.1 + max_gap {
                last.1 = last.1.max(e);
                continue;
            }
        }
        out.push((s, e));
    }
    out
}

pub(crate) fn l2_normalize(v: &[f32]) -> Vec<f32> {
    let norm_sq: f64 = v.iter().map(|&x| (x as f64) * (x as f64)).sum();
    if norm_sq <= 1e-12 {
        return vec![0.0f32; v.len()];
    }
    let inv = (1.0 / norm_sq.sqrt()) as f32;
    v.iter().map(|&x| x * inv).collect()
}

pub(crate) fn cosine_similarity(a: &[f32], b: &[f32]) -> f32 {
    if a.len() != b.len() || a.is_empty() {
        return 0.0;
    }
    let mut dot = 0.0f64;
    for (&x, &y) in a.iter().zip(b.iter()) {
        dot += (x as f64) * (y as f64);
    }
    dot.clamp(-1.0, 1.0) as f32
}

/// Clusters long clean embeddings first (`clean_samples >= min_clean_samples`), then assigns
/// shorter fragments to the closest normalized cluster centroid. Returns `(labels, is_core)`
/// where `is_core[i]` indicates whether embedding `i` participated in forming the clusters.
pub(crate) fn cluster_embeddings_filtered(
    embeddings: &[Vec<f32>],
    clean_samples: &[usize],
    min_clean_samples: usize,
    target_clusters: Option<usize>,
    min_similarity: f32,
) -> (Vec<usize>, Vec<bool>) {
    let n = embeddings.len();
    if n == 0 {
        return (Vec::new(), Vec::new());
    }
    let min_keep = target_clusters.unwrap_or(2).max(2);
    let keep: Vec<usize> = (0..n)
        .filter(|&i| clean_samples.get(i).copied().unwrap_or(0) >= min_clean_samples)
        .collect();

    if keep.len() == n || keep.len() <= min_keep {
        let mut labels = cluster_embeddings(embeddings, target_clusters, min_similarity);
        if target_clusters.is_none() {
            labels = merge_similar_centroids(embeddings, labels, CENTROID_MERGE_SIMILARITY);
        }
        return (labels, vec![true; n]);
    }

    let kept_embs: Vec<Vec<f32>> = keep.iter().map(|&i| embeddings[i].clone()).collect();
    let mut kept_labels = cluster_embeddings(&kept_embs, target_clusters, min_similarity);
    if target_clusters.is_none() {
        kept_labels = merge_similar_centroids(&kept_embs, kept_labels, CENTROID_MERGE_SIMILARITY);
    }
    let num_clusters = kept_labels.iter().copied().max().unwrap_or(0) + 1;

    let dim = embeddings[0].len();
    let mut centroid_sums = vec![vec![0.0f32; dim]; num_clusters];
    for (&cid, emb) in kept_labels.iter().zip(kept_embs.iter()) {
        for (c, &v) in centroid_sums[cid].iter_mut().zip(emb.iter()) {
            *c += v;
        }
    }
    let centroids: Vec<Vec<f32>> = centroid_sums.iter().map(|s| l2_normalize(s)).collect();

    let mut labels = vec![0usize; n];
    let mut is_core = vec![false; n];
    for (&idx, &cid) in keep.iter().zip(kept_labels.iter()) {
        labels[idx] = cid;
        is_core[idx] = true;
    }
    for i in 0..n {
        if is_core[i] {
            continue;
        }
        let mut best_cid = 0usize;
        let mut best_sim = f32::NEG_INFINITY;
        for (cid, centroid) in centroids.iter().enumerate() {
            let s = cosine_similarity(&embeddings[i], centroid);
            if s > best_sim {
                best_sim = s;
                best_cid = cid;
            }
        }
        labels[i] = best_cid;
    }
    (labels, is_core)
}

/// O(N^2) Average-linkage (UPGMA) Agglomerative Hierarchical Clustering on L2-normalized embeddings.
///
/// When `target_clusters` is `Some(k)`, merges until at most `k` clusters remain.
/// When `None`, merges pairs whose average cosine similarity is at least `min_similarity`.
pub(crate) fn cluster_embeddings(
    embeddings: &[Vec<f32>],
    target_clusters: Option<usize>,
    min_similarity: f32,
) -> Vec<usize> {
    let n = embeddings.len();
    if n == 0 {
        return Vec::new();
    }
    if n == 1 || target_clusters == Some(1) {
        return vec![0; n];
    }

    // Active cluster similarity matrix updated in O(N) per merge via Lance-Williams UPGMA.
    let mut sim = vec![0.0f32; n * n];
    for i in 0..n {
        sim[i * n + i] = 1.0;
        for j in (i + 1)..n {
            let s = cosine_similarity(&embeddings[i], &embeddings[j]);
            sim[i * n + j] = s;
            sim[j * n + i] = s;
        }
    }

    let mut active: Vec<usize> = (0..n).collect();
    let mut members: Vec<Vec<usize>> = (0..n).map(|i| vec![i]).collect();

    while active.len() > 1 {
        if let Some(k) = target_clusters {
            if active.len() <= k {
                break;
            }
        }

        let mut best_pos: Option<(usize, usize)> = None;
        let mut best_sim = f32::NEG_INFINITY;

        for pos_a in 0..active.len() {
            let a = active[pos_a];
            let row_a = a * n;
            for pos_b in (pos_a + 1)..active.len() {
                let b = active[pos_b];
                let s = sim[row_a + b];
                if s > best_sim {
                    best_sim = s;
                    best_pos = Some((pos_a, pos_b));
                }
            }
        }

        let Some((pos_a, pos_b)) = best_pos else {
            break;
        };
        if target_clusters.is_none() && best_sim < min_similarity {
            break;
        }

        let a = active[pos_a];
        let b = active.swap_remove(pos_b);
        let size_a = members[a].len() as f64;
        let size_b = members[b].len() as f64;
        let denom = size_a + size_b;

        for &k in &active {
            if k == a {
                continue;
            }
            let updated = ((size_a * sim[a * n + k] as f64 + size_b * sim[b * n + k] as f64) / denom) as f32;
            sim[a * n + k] = updated;
            sim[k * n + a] = updated;
        }

        let merged_b = std::mem::take(&mut members[b]);
        members[a].extend(merged_b);
    }

    let mut labels = vec![0usize; n];
    for (cid, &root) in active.iter().enumerate() {
        for &idx in &members[root] {
            labels[idx] = cid;
        }
    }
    labels
}

/// Post-UPGMA centroid-linkage merge pass (Auto mode only): because UPGMA's average pairwise
/// similarity is strictly lower than L2-normalized centroid cosine similarity, normal intra-speaker
/// variance across a long meeting can over-split one speaker into 2-3 clusters whose centroids
/// still match at >= `min_centroid_sim`. Merging them produces clean, non-duplicate speakers.
pub(crate) fn merge_similar_centroids(
    embeddings: &[Vec<f32>],
    mut labels: Vec<usize>,
    min_centroid_sim: f32,
) -> Vec<usize> {
    if embeddings.is_empty() || labels.len() != embeddings.len() {
        return labels;
    }
    let dim = embeddings[0].len();
    loop {
        let num_clusters = labels.iter().copied().max().unwrap_or(0) + 1;
        if num_clusters <= 1 {
            break;
        }
        let mut sums = vec![vec![0.0f32; dim]; num_clusters];
        let mut counts = vec![0usize; num_clusters];
        for (emb, &cid) in embeddings.iter().zip(labels.iter()) {
            for (s, &v) in sums[cid].iter_mut().zip(emb.iter()) {
                *s += v;
            }
            counts[cid] += 1;
        }
        let centroids: Vec<Vec<f32>> = sums.iter().map(|s| l2_normalize(s)).collect();

        let mut best_pair: Option<(usize, usize)> = None;
        let mut best_sim = f32::NEG_INFINITY;
        for a in 0..num_clusters {
            if counts[a] == 0 {
                continue;
            }
            for b in (a + 1)..num_clusters {
                if counts[b] == 0 {
                    continue;
                }
                let s = cosine_similarity(&centroids[a], &centroids[b]);
                if s > best_sim {
                    best_sim = s;
                    best_pair = Some((a, b));
                }
            }
        }
        let Some((a, b)) = best_pair else {
            break;
        };
        if best_sim < min_centroid_sim {
            break;
        }
        for cid in &mut labels {
            if *cid == b {
                *cid = a;
            }
        }
        // Compact cluster IDs to 0..k-1
        let mut remap: HashMap<usize, usize> = HashMap::new();
        for cid in &mut labels {
            let next = remap.len();
            *cid = *remap.entry(*cid).or_insert(next);
        }
    }
    labels
}

/// Kaldi-compatible 80-bin log-mel Fbank extractor matching `sherpa-onnx` / 3D-Speaker CAM++.
pub(crate) struct KaldiFbank {
    window: Vec<f64>,
    mel_filters: Vec<Vec<f64>>, // [FBANK_MELS][FBANK_NFFT/2 + 1]
    fft: Arc<dyn Fft<f64>>,
}

impl KaldiFbank {
    pub(crate) fn new() -> Self {
        // Povey window = Hann^0.85
        let window: Vec<f64> = (0..FBANK_WIN)
            .map(|n| {
                let hann = 0.5 - 0.5 * (2.0 * std::f64::consts::PI * n as f64 / (FBANK_WIN - 1) as f64).cos();
                hann.max(0.0).powf(0.85)
            })
            .collect();
        let mel_filters = build_kaldi_mel_filters();
        let mut planner = FftPlanner::<f64>::new();
        let fft = planner.plan_fft_forward(FBANK_NFFT);
        Self {
            window,
            mel_filters,
            fft,
        }
    }

    /// Computes `[num_frames, 80]` row-major Kaldi log-mel features with global mean subtraction.
    pub(crate) fn compute_normalized(&self, samples: &[f32]) -> (usize, Vec<f32>) {
        if samples.len() < FBANK_WIN {
            return (0, Vec::new());
        }
        let num_frames = (samples.len() - FBANK_WIN) / FBANK_HOP + 1;
        let n_freqs = FBANK_NFFT / 2 + 1;
        let mut buf = vec![Complex::new(0.0f64, 0.0f64); FBANK_NFFT];
        let mut power = vec![0.0f64; n_freqs];
        let mut out = vec![0.0f32; num_frames * FBANK_MELS];
        let mut mean = [0.0f64; FBANK_MELS];

        for frame in 0..num_frames {
            let start = frame * FBANK_HOP;
            let slice = &samples[start..start + FBANK_WIN];

            // 1. Remove per-frame DC offset.
            let dc: f64 = slice.iter().map(|&x| x as f64).sum::<f64>() / (FBANK_WIN as f64);

            // 2. Pre-emphasis (Kaldi: x[0] -= preemph * x[0], x[i] -= preemph * x[i-1]) + Povey window.
            let mut prev = slice[0] as f64 - dc;
            buf[0] = Complex::new((prev - FBANK_PREEMPH * prev) * self.window[0], 0.0);
            for i in 1..FBANK_WIN {
                let cur = slice[i] as f64 - dc;
                buf[i] = Complex::new((cur - FBANK_PREEMPH * prev) * self.window[i], 0.0);
                prev = cur;
            }
            for slot in buf.iter_mut().skip(FBANK_WIN) {
                *slot = Complex::new(0.0, 0.0);
            }

            // 3. 512-point FFT -> power spectrum.
            self.fft.process(&mut buf);
            for k in 0..n_freqs {
                power[k] = buf[k].re * buf[k].re + buf[k].im * buf[k].im;
            }

            // 4. 80 triangular mel bins + natural log floor.
            let row = &mut out[frame * FBANK_MELS..(frame + 1) * FBANK_MELS];
            for m in 0..FBANK_MELS {
                let filter = &self.mel_filters[m];
                let mut e = 0.0f64;
                for k in 0..n_freqs {
                    e += filter[k] * power[k];
                }
                let log_e = e.max(1.1920929e-7).ln();
                row[m] = log_e as f32;
                mean[m] += log_e;
            }
        }

        // 5. Global mean subtraction (CMN) across time for each mel bin.
        let inv_frames = 1.0 / (num_frames as f64);
        for m in 0..FBANK_MELS {
            mean[m] *= inv_frames;
        }
        for frame in 0..num_frames {
            let row = &mut out[frame * FBANK_MELS..(frame + 1) * FBANK_MELS];
            for m in 0..FBANK_MELS {
                row[m] = (row[m] as f64 - mean[m]) as f32;
            }
        }

        (num_frames, out)
    }
}

fn hz_to_kaldi_mel(freq: f64) -> f64 {
    1127.0 * (1.0 + freq / 700.0).ln()
}

fn build_kaldi_mel_filters() -> Vec<Vec<f64>> {
    let n_freqs = FBANK_NFFT / 2 + 1;
    let fft_bin_width = (SAMPLE_RATE as f64) / (FBANK_NFFT as f64);
    let mel_low = hz_to_kaldi_mel(FBANK_LOW_FREQ);
    let mel_high = hz_to_kaldi_mel(FBANK_HIGH_FREQ);
    let mel_delta = (mel_high - mel_low) / ((FBANK_MELS + 1) as f64);

    let mut filters = vec![vec![0.0f64; n_freqs]; FBANK_MELS];
    for bin in 0..FBANK_MELS {
        let left_mel = mel_low + (bin as f64) * mel_delta;
        let center_mel = mel_low + ((bin + 1) as f64) * mel_delta;
        let right_mel = mel_low + ((bin + 2) as f64) * mel_delta;

        for k in 0..(n_freqs - 1) {
            let freq = fft_bin_width * (k as f64);
            let mel = hz_to_kaldi_mel(freq);
            let up = (mel - left_mel) / (center_mel - left_mel);
            let down = (right_mel - mel) / (right_mel - center_mel);
            let w = up.min(down);
            if w > 0.0 {
                filters[bin][k] = w;
            }
        }
    }
    filters
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn powerset_mapping_covers_all_seven_classes() {
        assert_eq!(powerset_class_to_speakers(0), [0, 0, 0]);
        assert_eq!(powerset_class_to_speakers(1), [1, 0, 0]);
        assert_eq!(powerset_class_to_speakers(2), [0, 1, 0]);
        assert_eq!(powerset_class_to_speakers(3), [0, 0, 1]);
        assert_eq!(powerset_class_to_speakers(4), [1, 1, 0]);
        assert_eq!(powerset_class_to_speakers(5), [1, 0, 1]);
        assert_eq!(powerset_class_to_speakers(6), [0, 1, 1]);
    }

    #[test]
    fn kaldi_fbank_produces_zero_mean_80_dim_frames() {
        let fbank = KaldiFbank::new();
        // 1 second of 440 Hz tone
        let pcm: Vec<f32> = (0..SAMPLE_RATE)
            .map(|i| 0.25 * (2.0 * std::f32::consts::PI * 440.0 * i as f32 / SAMPLE_RATE as f32).sin())
            .collect();
        let (frames, data) = fbank.compute_normalized(&pcm);
        assert_eq!(frames, (SAMPLE_RATE - FBANK_WIN) / FBANK_HOP + 1);
        assert_eq!(data.len(), frames * FBANK_MELS);
        // Each mel bin must have ~0 mean after CMN
        for m in 0..FBANK_MELS {
            let avg: f64 = (0..frames).map(|f| data[f * FBANK_MELS + m] as f64).sum::<f64>() / frames as f64;
            assert!(avg.abs() < 1e-4, "bin {m} mean {avg} not zero");
        }
    }

    #[test]
    fn ahc_clusters_distinct_voices_both_auto_and_fixed() {
        let a1 = l2_normalize(&[1.0, 0.05, 0.0, 0.0]);
        let a2 = l2_normalize(&[0.98, 0.10, 0.02, 0.0]);
        let b1 = l2_normalize(&[0.0, 0.0, 1.0, 0.05]);
        let b2 = l2_normalize(&[0.02, 0.0, 0.99, -0.05]);

        let embs = vec![a1, b1, a2, b2];
        let auto = cluster_embeddings(&embs, None, 0.50);
        assert_eq!(auto[0], auto[2]);
        assert_eq!(auto[1], auto[3]);
        assert_ne!(auto[0], auto[1]);

        let fixed = cluster_embeddings(&embs, Some(2), 0.50);
        assert_eq!(fixed[0], fixed[2]);
        assert_eq!(fixed[1], fixed[3]);
        assert_ne!(fixed[0], fixed[1]);
    }

    #[test]
    fn result_json_encodes_segments_and_embeddings() {
        let res = DiarizationResult {
            segments: vec![DiarizedSegment {
                start_ms: 1200,
                end_ms: 4800,
                speaker: 0,
            }],
            speakers: vec![DiarizedSpeaker {
                index: 0,
                embedding: vec![0.5, -0.5],
            }],
        };
        let json = result_to_json(&res);
        assert!(json.contains("\"startMs\":1200"));
        assert!(json.contains("\"endMs\":4800"));
        assert!(json.contains("\"speaker\":0"));
        assert!(json.contains("\"embedding\":[0.50000,-0.50000]"));
    }

    #[test]
    fn filtered_clustering_prevents_short_outliers_from_spawning_phantom_speakers() {
        let a1 = l2_normalize(&[1.0, 0.05, 0.0, 0.0]);
        let a2 = l2_normalize(&[0.98, 0.08, 0.01, 0.0]);
        let b1 = l2_normalize(&[0.0, 0.0, 1.0, 0.04]);
        let b2 = l2_normalize(&[0.02, 0.0, 0.99, -0.05]);
        // A short noisy fragment (0.4 s) far from both centroids, closer to speaker A.
        let noisy_short = l2_normalize(&[0.35, 0.0, 0.0, 0.94]);

        let embs = vec![a1, a2, b1, b2, noisy_short];
        let clean_samples = vec![64_000, 50_000, 60_000, 48_000, 6_400];

        let (labels, is_core) = cluster_embeddings_filtered(
            &embs,
            &clean_samples,
            MIN_CLUSTER_CLEAN_SAMPLES,
            None,
            DEFAULT_CLUSTER_SIMILARITY,
        );

        // Must produce exactly 2 speakers (not 3), assigning noisy_short to speaker A's cluster.
        assert_eq!(labels[0], labels[1]);
        assert_eq!(labels[2], labels[3]);
        assert_ne!(labels[0], labels[2]);
        assert_eq!(labels[4], labels[0]);
        assert_eq!(is_core, vec![true, true, true, true, false]);
    }

    #[test]
    fn centroid_merge_collapses_oversplit_clusters_without_merging_distinct_speakers() {
        // Two sub-clusters of speaker A whose centroids have cosine similarity > 0.56,
        // plus a distinct speaker B (~0.10 similarity).
        let embs = vec![
            l2_normalize(&[1.0, 0.2, 0.0, 0.0]),
            l2_normalize(&[0.9, 0.4, 0.0, 0.0]),
            l2_normalize(&[0.7, 0.7, 0.0, 0.0]),
            l2_normalize(&[0.0, 0.0, 1.0, 0.05]),
        ];
        // Pretend UPGMA left cluster 0 = [0,1], cluster 1 = [2], cluster 2 = [3].
        let merged = merge_similar_centroids(&embs, vec![0, 0, 1, 2], CENTROID_MERGE_SIMILARITY);
        assert_eq!(merged[0], merged[1]);
        assert_eq!(merged[0], merged[2]);
        assert_ne!(merged[0], merged[3]);
    }

    #[test]
    fn viterbi_refinement_catches_short_interjection_and_ignores_single_frame_glitch() {
        let mk = |idx: usize, s0: f32, s1: f32| RefineWindow {
            owned_start_ms: (idx as u64) * 750,
            owned_end_ms: ((idx + 1) as u64) * 750,
            win_start_sample: idx * REFINE_HOP_SAMPLES,
            scores: vec![s0, s1],
        };
        // Long monologue by spk 0 with:
        // - a mild single-window glitch at idx=2 (advantage +0.10 < 2*0.16 penalty -> smoothed out)
        // - a real 2-window interjection by spk 1 at idx=5..=6 (advantage +0.55 each -> caught!)
        let windows = vec![
            mk(0, 0.75, 0.10),
            mk(1, 0.72, 0.12),
            mk(2, 0.40, 0.50), // brief noisy dip
            mk(3, 0.74, 0.10),
            mk(4, 0.70, 0.15),
            mk(5, 0.12, 0.68), // real interjection start
            mk(6, 0.10, 0.72), // real interjection end
            mk(7, 0.74, 0.14),
            mk(8, 0.76, 0.10),
        ];
        let path = viterbi_decode_windows(&windows, 2);
        assert_eq!(path, vec![0, 0, 0, 0, 0, 1, 1, 0, 0]);
    }

    #[test]
    fn embedding_json_roundtrip_and_short_slice_rejection() {
        let json = embedding_to_json(&[0.5, -0.25, f32::NAN]);
        assert_eq!(json, "[0.500000,-0.250000,0.000000]");
        let short = vec![0.0f32; 8_000]; // 0.5 s < 1.0 s minimum
        let err = extract_embedding(&short, Path::new("missing.onnx"), Path::new("missing.so"));
        assert!(err.is_err());
    }

    #[test]
    fn try_evict_caches_is_non_blocking_when_empty_or_locked() {
        assert!(!try_evict_diarization_only());
        assert!(!try_evict_caches());

        let g1 = DIARIZATION_CACHE.lock().unwrap();
        let g2 = EMB_ONLY_CACHE.lock().unwrap();
        assert!(!try_evict_diarization_only());
        assert!(!try_evict_caches());
        drop(g2);
        drop(g1);
    }
}
