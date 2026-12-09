use std::collections::HashMap;
use std::fs;
use std::path::Path;

use anyhow::{bail, ensure, Context, Result};
use ort::session::builder::GraphOptimizationLevel;
use ort::session::{Session, SessionInputValue};
use ort::value::{Tensor, TensorElementType, Value};

use crate::ort_runtime;
use crate::phrase_boost::{expand_term_variants, PhraseBoost};
use crate::streaming_mel::{Mel, HOP, N_FFT, N_MELS};

const FRAMES: usize = 32;
const STRIDE: usize = FRAMES * HOP;
const ENCODER_WIDTH: i64 = 768;
const DECODER_WIDTH: i64 = 320;
const BLANK: usize = 1024;
const MAX_TOKENS_PER_FRAME: usize = 10;
const VOCABULARY_BOOST: f32 = 2.0;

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
        let environment = ort_runtime::environment(library)?;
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
    boost: PhraseBoost,
    boost_state: usize,
    boost_scratch: Vec<f32>,
}

impl Pipe {
    pub fn new(model: &mut Model, terms: &[String]) -> Result<Self> {
        let zeros = vec![0.0; DECODER_WIDTH as usize];
        let h = tensor([1, 1, DECODER_WIDTH], zeros.clone())?;
        let c = tensor([1, 1, DECODER_WIDTH], zeros)?;
        let boost = build_phrase_boost(&model.pieces, terms);
        Ok(Self {
            mel: Mel::new(),
            pcm: Vec::with_capacity(STRIDE + N_FFT),
            frontend_state: zero_state(&model.frontend, 2)?,
            encoder_state: zero_state(&model.encoder, 4)?,
            decoder_state: decode(&mut model.decoder, BLANK, &h, &c)?,
            position: 0,
            valid: 0,
            text: String::new(),
            boost,
            boost_state: PhraseBoost::ROOT,
            boost_scratch: Vec::new(),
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
                let best = self.boost.biased_argmax(
                    self.boost_state,
                    probabilities,
                    BLANK,
                    &mut self.boost_scratch,
                );
                if best == BLANK {
                    break;
                }
                self.boost_state = self.boost.next(self.boost_state, best);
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

fn build_phrase_boost(pieces: &[String], terms: &[String]) -> PhraseBoost {
    if terms.is_empty() {
        return PhraseBoost::default();
    }
    let variants = expand_term_variants(terms, true);
    if variants.is_empty() {
        return PhraseBoost::default();
    }
    let piece_to_id: HashMap<&str, usize> = pieces
        .iter()
        .enumerate()
        .filter(|(_, piece)| piece.as_str() != " ⁇ ")
        .map(|(id, piece)| (piece.as_str(), id))
        .collect();
    let phrases: Vec<Vec<usize>> = variants
        .iter()
        .filter_map(|variant| encode_bpe_phrase(&piece_to_id, variant))
        .collect();
    PhraseBoost::for_bpe(&phrases, VOCABULARY_BOOST)
}

/// Encodes `term` with GigaAM v4's SentencePiece BPE vocabulary (whose pieces
/// are ordered strictly by BPE merge priority: smaller ID = earlier merge,
/// with `'▁'` already converted to `' '`). Returns `None` if any character is
/// outside the model's vocabulary.
fn encode_bpe_phrase(piece_to_id: &HashMap<&str, usize>, term: &str) -> Option<Vec<usize>> {
    let collapsed = term.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        return None;
    }
    let prefixed = format!(" {collapsed}");
    let mut symbols: Vec<String> = prefixed.chars().map(|ch| ch.to_string()).collect();
    while symbols.len() > 1 {
        let mut best: Option<(usize, usize)> = None;
        for idx in 0..(symbols.len() - 1) {
            let mut merged = String::with_capacity(symbols[idx].len() + symbols[idx + 1].len());
            merged.push_str(&symbols[idx]);
            merged.push_str(&symbols[idx + 1]);
            if let Some(&id) = piece_to_id.get(merged.as_str()) {
                if best.is_none_or(|(best_id, _)| id < best_id) {
                    best = Some((id, idx));
                }
            }
        }
        let Some((_, idx)) = best else {
            break;
        };
        let right = symbols.remove(idx + 1);
        symbols[idx].push_str(&right);
    }
    let mut ids = Vec::with_capacity(symbols.len());
    for sym in &symbols {
        ids.push(*piece_to_id.get(sym.as_str())?);
    }
    Some(ids)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn synthetic_pieces() -> Vec<String> {
        vec![
            " ⁇ ".to_string(),  // 0 (<unk>)
            " ко".to_string(),  // 1 (highest priority merge of " к" + "о")
            "во".to_string(),   // 2
            "ве".to_string(),   // 3
            " V".to_string(),   // 4
            "ow".to_string(),   // 5
            " Ко".to_string(),  // 6 (merge of " К" + "о")
            " к".to_string(),   // 7 (intermediate merge of " " + "к")
            " К".to_string(),   // 8 (intermediate merge of " " + "К")
            " ".to_string(),    // 9
            "к".to_string(),    // 10
            "о".to_string(),    // 11
            "в".to_string(),    // 12
            "е".to_string(),    // 13
            "р".to_string(),    // 14
            "г".to_string(),    // 15
            "К".to_string(),    // 16
            "V".to_string(),    // 17
            "o".to_string(),    // 18
            "x".to_string(),    // 19
            "F".to_string(),    // 20
            "l".to_string(),    // 21
            "w".to_string(),    // 22
        ]
    }

    #[test]
    fn encodes_bpe_phrases_by_merge_rank_and_skips_unknown_chars() {
        let pieces = synthetic_pieces();
        let map: HashMap<&str, usize> = pieces
            .iter()
            .enumerate()
            .filter(|(_, p)| p.as_str() != " ⁇ ")
            .map(|(id, p)| (p.as_str(), id))
            .collect();

        // "коворк" -> [" ко" (1), "во" (2), "р" (14), "к" (10)]
        assert_eq!(encode_bpe_phrase(&map, "коворк"), Some(vec![1, 2, 14, 10]));
        // "VoxFlow" -> [" V" (4), "o" (18), "x" (19), "F" (20), "l" (21), "ow" (5)]
        assert_eq!(
            encode_bpe_phrase(&map, "VoxFlow"),
            Some(vec![4, 18, 19, 20, 21, 5])
        );
        // Unknown character '漢' returns None cleanly without emitting <unk>.
        assert_eq!(encode_bpe_phrase(&map, "Vox漢"), None);
    }

    #[test]
    fn phrase_boost_steers_rnnt_subwords_without_overriding_blank() {
        let pieces = synthetic_pieces();
        let boost = build_phrase_boost(&pieces, &["коворк".to_string()]);
        assert!(!boost.is_empty());

        let blank = pieces.len();
        let mut scratch = Vec::new();
        let mut state = PhraseBoost::ROOT;

        // Step 1: acoustic model starts with " ко" (1).
        let mut logits = vec![-10.0; blank + 1];
        logits[1] = -0.2;
        logits[blank] = -3.0;
        let t1 = boost.biased_argmax(state, &logits, blank, &mut scratch);
        assert_eq!(t1, 1);
        state = boost.next(state, t1);

        // Step 2 (same frame): model prefers BLANK (-0.05) over "во" (-1.5) -> must stay BLANK.
        let mut blank_step = vec![-10.0; blank + 1];
        blank_step[2] = -1.5;
        blank_step[blank] = -0.05;
        assert_eq!(
            boost.biased_argmax(state, &blank_step, blank, &mut scratch),
            blank
        );

        // Step 3 (next frame): model slightly prefers "ве" (3, -0.6) over "во" (2, -1.4),
        // e.g. "коверк" vs "коворк". Dictionary boost (+2.0) steers to "во" (2).
        let mut step2 = vec![-10.0; blank + 1];
        step2[3] = -0.6;
        step2[2] = -1.4;
        step2[blank] = -4.0;
        let t2 = boost.biased_argmax(state, &step2, blank, &mut scratch);
        assert_eq!(t2, 2);
        state = boost.next(state, t2);

        // Steps 4 & 5: "р" (14) and "к" (10) over word-final devoiced "г" (15).
        let mut step3 = vec![-10.0; blank + 1];
        step3[14] = -0.3;
        step3[blank] = -4.0;
        let t3 = boost.biased_argmax(state, &step3, blank, &mut scratch);
        assert_eq!(t3, 14);
        state = boost.next(state, t3);

        let mut step4 = vec![-10.0; blank + 1];
        step4[15] = -0.7; // "г"
        step4[10] = -1.3; // "к"
        step4[blank] = -4.0;
        let t4 = boost.biased_argmax(state, &step4, blank, &mut scratch);
        assert_eq!(t4, 10);
    }
}
