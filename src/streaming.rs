use std::fs;
use std::path::Path;

use anyhow::{bail, ensure, Context, Result};
use once_cell::sync::OnceCell;
use ort::environment::Environment;
use ort::session::builder::GraphOptimizationLevel;
use ort::session::{Session, SessionInputValue};
use ort::value::{Tensor, TensorElementType, Value};

use crate::streaming_mel::{Mel, HOP, N_FFT, N_MELS};

const FRAMES: usize = 32;
const STRIDE: usize = FRAMES * HOP;
const ENCODER_WIDTH: i64 = 768;
const DECODER_WIDTH: i64 = 320;
const BLANK: usize = 1024;
const MAX_TOKENS_PER_FRAME: usize = 10;

// ORT permits one environment per process, even after all sessions are dropped.
static ORT_ENVIRONMENT: OnceCell<Environment> = OnceCell::new();

pub struct Model {
    frontend: Session,
    encoder: Session,
    decoder: Session,
    joint: Session,
    pieces: Vec<String>,
}

impl Model {
    pub fn load(directory: &Path, library: &Path) -> Result<Self> {
        let pieces = read_pieces(&directory.join("rnnt_320ms_e2e_tokenizer.model"))?;
        let environment = ORT_ENVIRONMENT.get_or_try_init(|| -> Result<Environment> {
            Ok(ort::init_from(library)?
                .with_name("voxflow-streaming")
                .build()?)
        })?;
        let load = |name: &str| -> Result<Session> {
            let mut builder = Session::builder(environment)?
                .with_intra_threads(1)
                .and_then(|builder| builder.with_inter_threads(1))
                .and_then(|builder| builder.with_optimization_level(GraphOptimizationLevel::Level3))
                .map_err(|error| anyhow::anyhow!("configure ONNX session: {error}"))?;
            builder
                .commit_from_file(directory.join(name))
                .with_context(|| format!("load {name}"))
        };
        let model = Self {
            frontend: load("rnnt_320ms_stream_frontend.onnx")?,
            encoder: load("rnnt_320ms_stream_step.onnx")?,
            decoder: load("rnnt_320ms_e2e_decoder.onnx")?,
            joint: load("rnnt_320ms_e2e_joint.onnx")?,
            pieces,
        };
        for (session, inputs, outputs) in [
            (&model.frontend, 6, 6),
            (&model.encoder, 58, 58),
            (&model.decoder, 3, 3),
            (&model.joint, 2, 1),
        ] {
            ensure!(
                session.inputs().len() == inputs && session.outputs().len() == outputs,
                "incompatible GigaAM graph"
            );
        }
        Ok(model)
    }
}

pub struct Pipe {
    mel: Mel,
    pcm: Vec<f32>,
    frontend_state: Vec<Value>,
    encoder_state: Vec<Value>,
    decoder_state: [Value; 3],
    position: i64,
    valid: i64,
    text: String,
}

impl Pipe {
    pub fn new(model: &mut Model) -> Result<Self> {
        let zeros = vec![0.0; DECODER_WIDTH as usize];
        let h = tensor([1, 1, DECODER_WIDTH], zeros.clone())?;
        let c = tensor([1, 1, DECODER_WIDTH], zeros)?;
        Ok(Self {
            mel: Mel::new(),
            pcm: Vec::with_capacity(STRIDE + N_FFT),
            frontend_state: zero_state(&model.frontend, 2)?,
            encoder_state: zero_state(&model.encoder, 4)?,
            decoder_state: decode(&mut model.decoder, BLANK, &h, &c)?,
            position: 0,
            valid: 0,
            text: String::new(),
        })
    }

    pub fn push(&mut self, model: &mut Model, pcm: &[f32]) -> Result<Option<&str>> {
        self.pcm.extend_from_slice(pcm);
        let initial_len = self.text.len();
        while self.pcm.len() >= STRIDE + N_FFT - HOP {
            self.process_packet(model, STRIDE + N_FFT - HOP)?;
            // The next window overlaps the final window in this packet.
            self.pcm.drain(..STRIDE);
        }
        Ok((self.text.len() != initial_len).then_some(self.text.trim()))
    }

    pub fn finish(&mut self, model: &mut Model) -> Result<&str> {
        if self.pcm.len() >= N_FFT {
            self.process_packet(model, self.pcm.len())?;
        }
        self.pcm.clear();
        Ok(self.text.trim())
    }

    fn process_packet(&mut self, model: &mut Model, count: usize) -> Result<()> {
        let features = self.mel.log_mel(&self.pcm[..count]);
        let mut padded = vec![0.0; N_MELS * FRAMES];
        for (slot, source) in padded
            .chunks_exact_mut(FRAMES)
            .zip(features.data.chunks_exact(features.frames))
        {
            slot[..features.frames].copy_from_slice(source);
        }

        let features_input = tensor([1, N_MELS as i64, FRAMES as i64], padded)?;
        let feature_length = scalar(features.frames as i64)?;
        let mut inputs: Vec<SessionInputValue> =
            vec![(&features_input).into(), (&feature_length).into()];
        inputs.extend(self.frontend_state.iter().map(SessionInputValue::from));
        let front = model.frontend.run(inputs.as_slice())?;
        let (shape, _) = front[0].try_extract_tensor::<f32>()?;
        ensure!(shape.len() == 3 && shape[0] == 1, "invalid frontend output");

        // The validated export passes the padded width to the encoder. The
        // encoder itself reports which of its output frames are usable.
        let length = scalar(shape[1])?;
        let position = scalar(self.position)?;
        let valid = scalar(self.valid)?;
        let mut inputs: Vec<SessionInputValue> = vec![
            (&front[0]).into(),
            (&length).into(),
            (&position).into(),
            (&valid).into(),
        ];
        inputs.extend(self.encoder_state.iter().map(SessionInputValue::from));
        let encoded = model.encoder.run(inputs.as_slice())?;
        let valid_frames = read_scalar(&encoded[1])?;
        let position = read_scalar(&encoded[2])?;
        let valid = read_scalar(&encoded[3])?;
        let (shape, vectors) = encoded[0].try_extract_tensor::<f32>()?;
        ensure!(
            shape.len() == 3
                && shape[0] == 1
                && shape[1] == ENCODER_WIDTH
                && shape[2] > 0
                && valid_frames >= 0,
            "invalid encoder output"
        );
        let stride = shape[2] as usize;
        for frame in 0..stride.min(valid_frames as usize) {
            let samples = vectors.chunks_exact(stride).map(|row| row[frame]).collect();
            let input = tensor([1, ENCODER_WIDTH, 1], samples)?;
            for _ in 0..MAX_TOKENS_PER_FRAME {
                let [prediction, h, c] = &self.decoder_state;
                let outputs = model.joint.run(ort::inputs![&input, prediction])?;
                let (_, probabilities) = outputs[0].try_extract_tensor::<f32>()?;
                ensure!(probabilities.len() == BLANK + 1, "invalid vocabulary size");
                let mut best = 0;
                for token in 1..probabilities.len() {
                    if probabilities[token] > probabilities[best] {
                        best = token;
                    }
                }
                if best == BLANK {
                    break;
                }
                self.text.push_str(&model.pieces[best]);
                self.decoder_state = decode(&mut model.decoder, best, h, c)?;
            }
        }

        let front_state = (2..front.len())
            .map(|i| copy_tensor(&front[i]))
            .collect::<Result<_>>()?;
        let encoder_state = (4..encoded.len())
            .map(|i| copy_tensor(&encoded[i]))
            .collect::<Result<_>>()?;
        self.frontend_state = front_state;
        self.encoder_state = encoder_state;
        self.position = position;
        self.valid = valid;
        Ok(())
    }
}

fn zero_state(session: &Session, start: usize) -> Result<Vec<Value>> {
    session.inputs()[start..]
        .iter()
        .map(|input| {
            let shape = input
                .dtype()
                .tensor_shape()
                .context("expected tensor state")?;
            ensure!(
                input.dtype().tensor_type() == Some(TensorElementType::Float32),
                "invalid state type"
            );
            let size = shape
                .iter()
                .try_fold(1usize, |size, &dim| {
                    let dim = usize::try_from(dim).ok()?;
                    size.checked_mul(dim).filter(|&count| count <= 1024 * 1024)
                })
                .context("unsupported state shape")?;
            ensure!(size > 0, "empty state tensor");
            Ok(Tensor::from_array((shape.clone(), vec![0.0f32; size]))?.into())
        })
        .collect()
}

fn tensor<const N: usize>(shape: [i64; N], data: Vec<f32>) -> Result<Value> {
    Ok(Tensor::from_array((shape, data))?.into())
}

fn scalar(value: i64) -> Result<Value> {
    Ok(Tensor::from_array(([1i64], vec![value]))?.into())
}

fn read_scalar(value: &Value) -> Result<i64> {
    let (_, data) = value.try_extract_tensor::<i64>()?;
    data.first().copied().context("empty scalar")
}

fn copy_tensor(value: &Value) -> Result<Value> {
    let (shape, data) = value.try_extract_tensor::<f32>()?;
    Ok(Tensor::from_array((shape.clone(), data.to_vec()))?.into())
}

fn decode(decoder: &mut Session, token: usize, h: &Value, c: &Value) -> Result<[Value; 3]> {
    let input = Tensor::from_array(([1i64, 1], vec![token as i64]))?;
    let outputs = decoder.run(ort::inputs![&input, h, c])?;
    let (_, prediction) = outputs[0].try_extract_tensor::<f32>()?;
    Ok([
        tensor([1, DECODER_WIDTH, 1], prediction.to_vec())?,
        copy_tensor(&outputs[1])?,
        copy_tensor(&outputs[2])?,
    ])
}

// This export uses SentencePiece with ordinary pieces and the unknown piece.
// Only ModelProto.pieces and SentencePiece.{piece,type} are needed for decode.
fn read_pieces(path: &Path) -> Result<Vec<String>> {
    use std::io::Read;

    const MAX_BYTES: u64 = 128 * 1024;
    let mut data = Vec::new();
    fs::File::open(path)?
        .take(MAX_BYTES + 1)
        .read_to_end(&mut data)?;
    ensure!(data.len() as u64 <= MAX_BYTES, "tokenizer too large");
    let mut pieces = Vec::new();
    let mut data = data.as_slice();
    while !data.is_empty() {
        let key = varint(&mut data)?;
        if key != 10 {
            skip_field(&mut data, key)?;
            continue;
        }
        let mut entry = bytes(&mut data)?;
        let mut piece = None;
        let mut kind = 1;
        while !entry.is_empty() {
            match varint(&mut entry)? {
                10 => piece = Some(std::str::from_utf8(bytes(&mut entry)?)?),
                24 => kind = varint(&mut entry)?,
                key => skip_field(&mut entry, key)?,
            }
        }
        let piece = piece.context("missing tokenizer piece")?;
        pieces.push(match kind {
            1 => piece.replace('▁', " "),
            2 => " ⁇ ".to_owned(),
            _ => bail!("unsupported tokenizer piece type {kind}"),
        });
    }
    ensure!(
        pieces.len() == BLANK,
        "unexpected tokenizer vocabulary size"
    );
    Ok(pieces)
}

fn varint(data: &mut &[u8]) -> Result<u64> {
    let mut result = 0;
    for shift in (0..64).step_by(7) {
        let byte = take(data, 1)?[0];
        ensure!(shift != 63 || byte <= 1, "invalid protobuf integer");
        result |= u64::from(byte & 127) << shift;
        if byte < 128 {
            return Ok(result);
        }
    }
    bail!("invalid protobuf integer")
}

fn take<'a>(data: &mut &'a [u8], count: usize) -> Result<&'a [u8]> {
    let (head, tail) = data
        .split_at_checked(count)
        .context("truncated tokenizer")?;
    *data = tail;
    Ok(head)
}

fn bytes<'a>(data: &mut &'a [u8]) -> Result<&'a [u8]> {
    let count = usize::try_from(varint(data)?)?;
    take(data, count)
}

fn skip_field(data: &mut &[u8], key: u64) -> Result<()> {
    match key & 7 {
        0 => {
            varint(data)?;
        }
        1 => {
            take(data, 8)?;
        }
        2 => {
            bytes(data)?;
        }
        5 => {
            take(data, 4)?;
        }
        _ => bail!("unsupported tokenizer field"),
    }
    Ok(())
}
