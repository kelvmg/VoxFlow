use std::path::Path;

use anyhow::{ensure, Context, Result};
use ort::session::{builder::GraphOptimizationLevel, Session};
use ort::value::Tensor;

use crate::ort_runtime;
use crate::streaming_mel::{Mel, N_MELS};

pub const DIRECTORY: &str = "gigaam-multilingual-v2-rnnt";
pub const MAX_SAMPLES: usize = 20 * 16_000;

const ENCODER: &str = "multilingual_v2_rnnt_encoder.int8.onnx";
const ADVANCE: &str = "multilingual_v2_rnnt_advance.onnx";
const VOCABULARY: &str = "multilingual_v2_rnnt_e2e_vocab.txt";
const LANGUAGES: [&str; 21] = [
    "ru", "en", "kk", "ky", "uz", "be", "fr", "es", "ba", "ka", "hy", "ro", "tk", "az", "tg", "de",
    "it", "nl", "pl", "pt", "tt",
];

pub struct Model {
    encoder: Session,
    advance: Session,
    mel: Mel,
    tokens: Vec<String>,
    language: [f32; 32],
}

impl Model {
    pub fn load(path: &Path, library: &Path, language: Option<&str>, threads: i32) -> Result<Self> {
        let environment = ort_runtime::environment(library)?;
        let load = |name| -> Result<Session> {
            Session::builder(environment)?
                .with_intra_threads(threads.max(1) as usize)
                .and_then(|builder| builder.with_inter_threads(1))
                .and_then(|builder| builder.with_optimization_level(GraphOptimizationLevel::Level3))
                .map_err(|error| anyhow::anyhow!("configure ONNX session: {error}"))?
                .commit_from_file(path.join(name))
                .with_context(|| format!("load Multilingual v2 {name}"))
        };
        let vocab = std::fs::read_to_string(path.join(VOCABULARY))?;
        let mut tokens = Vec::new();
        for (index, line) in vocab.lines().enumerate() {
            let (piece, id) = line.rsplit_once(' ').context("invalid RNN-T vocabulary")?;
            ensure!(id.parse::<usize>()? == index, "unordered RNN-T vocabulary");
            tokens.push(piece.to_owned());
        }
        ensure!(
            tokens.len() == 4027 && tokens.last().is_some_and(|piece| piece == "<blk>"),
            "invalid Multilingual v2 vocabulary"
        );
        let mut language_vector = [0.0; 32];
        let language = language
            .unwrap_or("")
            .split(['-', '_'])
            .next()
            .unwrap_or("");
        let slot = LANGUAGES
            .iter()
            .position(|code| code.eq_ignore_ascii_case(language));
        language_vector[slot.map_or(0, |index| index + 1)] = 1.0;
        Ok(Self {
            encoder: load(ENCODER)?,
            advance: load(ADVANCE)?,
            mel: Mel::new(),
            tokens,
            language: language_vector,
        })
    }

    pub fn transcribe(&mut self, samples: &[f32]) -> Result<String> {
        if samples.is_empty() || samples.iter().all(|sample| *sample == 0.0) {
            return Ok(String::new());
        }
        // The export expects short utterances to be padded to one second.
        let mut padded = Vec::new();
        let samples = if samples.len() < 16_000 {
            padded.extend_from_slice(samples);
            padded.resize(16_000, 0.0);
            &padded
        } else {
            samples
        };
        let features = self.mel.log_mel(samples);
        let input = Tensor::from_array(([1, N_MELS, features.frames], features.data))?;
        let length = Tensor::from_array(([1], vec![features.frames as i64]))?;
        let language = Tensor::from_array(([1, 32], self.language.to_vec()))?;
        let encoded = self.encoder.run(ort::inputs![
            "audio_signal" => input,
            "length" => length,
            "language_vector" => language,
        ])?;
        let projected = encoded
            .get("head_outputs")
            .context("missing RNN-T features")?;
        let lengths = encoded
            .get("encoded_len")
            .context("missing RNN-T lengths")?;
        let decoded = self.advance.run(ort::inputs![
            "projected" => projected,
            "lengths" => lengths,
        ])?;
        let output = decoded.get("tokens").context("missing RNN-T tokens")?;
        let (shape, tokens) = output.try_extract_tensor::<i64>()?;
        ensure!(
            shape.len() == 3 && shape[1] == 2 && shape[2] == 1,
            "unexpected Multilingual v2 token shape"
        );
        // Index 0 on the head axis gives formatted text with punctuation.
        let mut text = String::new();
        for frame in tokens.chunks_exact(2) {
            let id = frame[0];
            if id < 0 {
                continue;
            }
            let piece = self
                .tokens
                .get(id as usize)
                .context("invalid RNN-T token id")?;
            if !matches!(piece.as_str(), "<blk>" | "<unk>") {
                text.push_str(piece);
            }
        }
        Ok(text.replace('▁', " ").trim().to_owned())
    }
}
