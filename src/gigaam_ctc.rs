use std::path::Path;

use anyhow::{ensure, Context, Result};
use ort::session::{builder::GraphOptimizationLevel, Session};
use ort::value::Tensor;

use crate::ort_runtime;
use crate::streaming_mel::{Mel, N_FFT, N_MELS};

pub const FILE_NAME: &str = "gigaam-v4-ctc-e2e-int8.onnx";
pub const MAX_SAMPLES: usize = 30 * 16_000;

const VOCAB_SIZE: usize = 146;
const BLANK: usize = 145;
const TOKENS: &str = include_str!("gigaam_v4_ctc_tokens.txt");

pub struct Model {
    session: Session,
    mel: Mel,
    tokens: Vec<&'static str>,
}

impl Model {
    pub fn load(path: &Path, library: &Path, threads: i32) -> Result<Self> {
        let environment = ort_runtime::environment(library)?;
        let mut builder = Session::builder(environment)?
            .with_intra_threads(threads.max(1) as usize)
            .and_then(|builder| builder.with_inter_threads(1))
            .and_then(|builder| builder.with_optimization_level(GraphOptimizationLevel::Level3))
            .map_err(|error| anyhow::anyhow!("configure ONNX session: {error}"))?;
        let session = builder
            .commit_from_file(path)
            .context("load GigaAM v4 CTC")?;
        ensure!(
            session.inputs().len() == 2 && session.outputs().len() == 2,
            "unexpected GigaAM v4 CTC model signature"
        );
        let mut tokens = Vec::with_capacity(VOCAB_SIZE);
        for (index, line) in TOKENS.lines().enumerate() {
            let (symbol, id) = line.rsplit_once(' ').context("malformed CTC token")?;
            ensure!(
                id.parse::<usize>()? == index,
                "missing or unordered CTC token"
            );
            tokens.push(symbol);
        }
        ensure!(
            tokens.len() == VOCAB_SIZE && tokens[BLANK] == "<blk>",
            "invalid CTC vocabulary"
        );
        Ok(Self {
            session,
            mel: Mel::new(),
            tokens,
        })
    }

    pub fn transcribe(&mut self, samples: &[f32]) -> Result<String> {
        if samples.is_empty() {
            return Ok(String::new());
        }
        let padded;
        let samples = if samples.len() < N_FFT {
            padded = {
                let mut data = vec![0.0; N_FFT];
                data[..samples.len()].copy_from_slice(samples);
                data
            };
            &padded
        } else {
            samples
        };
        let features = self.mel.log_mel(samples);
        let inputs = Tensor::from_array(([1, N_MELS, features.frames], features.data))?;
        let lengths = Tensor::from_array(([1], vec![features.frames as i64]))?;
        let result = self.session.run(ort::inputs![
            "features" => inputs,
            "feature_lengths" => lengths,
        ])?;
        let (shape, scores) = result[0].try_extract_tensor::<f32>()?;
        let (_, lengths) = result[1].try_extract_tensor::<i64>()?;
        ensure!(
            shape.len() == 3 && shape[0] == 1 && shape[2] == VOCAB_SIZE as i64,
            "unexpected CTC score shape"
        );
        ensure!(
            lengths.len() == 1 && lengths[0] >= 0 && lengths[0] <= shape[1],
            "unexpected CTC output length"
        );
        let mut previous = BLANK;
        let mut result = String::new();
        for frame in scores.chunks_exact(VOCAB_SIZE).take(lengths[0] as usize) {
            let best = frame
                .iter()
                .enumerate()
                .max_by(|a, b| a.1.total_cmp(b.1))
                .map(|(index, _)| index)
                .unwrap_or(BLANK);
            if best != BLANK && previous != best {
                if self.tokens[best] == "▁" {
                    result.push(' ');
                } else {
                    result.push_str(self.tokens[best]);
                }
            }
            previous = best;
        }
        Ok(result.trim().to_owned())
    }
}
