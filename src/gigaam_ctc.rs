use std::collections::HashMap;
use std::path::{Path, PathBuf};

use anyhow::{ensure, Context, Result};
use ort::session::{builder::GraphOptimizationLevel, Session};
use ort::value::Tensor;

use crate::engine::read_glossary_vocabulary;
use crate::ort_runtime;
use crate::phrase_boost::{expand_term_variants, PhraseBoost};
use crate::streaming_mel::{Mel, N_FFT, N_MELS};

pub const FILE_NAME: &str = "gigaam-v4-ctc-e2e-int8.onnx";
pub const MAX_SAMPLES: usize = 30 * 16_000;

const VOCAB_SIZE: usize = 146;
const BLANK: usize = 145;
const SPACE_TOKEN: usize = 0;
const TOKENS: &str = include_str!("gigaam_v4_ctc_tokens.txt");

const CTC_BEAM_SIZE: usize = 6;
const CTC_BOOST_SCORE: f32 = 1.5;
const CTC_PRUNE_WINDOW: f32 = 8.0;

pub struct Model {
    session: Session,
    mel: Mel,
    tokens: Vec<&'static str>,
    token_to_id: HashMap<char, usize>,
    boundary_ids: Vec<usize>,
    glossary_path: PathBuf,
}

impl Model {
    pub fn load(
        path: &Path,
        library: &Path,
        glossary_path: PathBuf,
        threads: i32,
    ) -> Result<Self> {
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
        let (tokens, token_to_id, boundary_ids) = parse_ctc_vocabulary()?;
        Ok(Self {
            session,
            mel: Mel::new(),
            tokens,
            token_to_id,
            boundary_ids,
            glossary_path,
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
        let terms = read_glossary_vocabulary(&self.glossary_path);
        let boost = build_ctc_phrase_boost(&self.token_to_id, &self.boundary_ids, &terms);
        Ok(decode_ctc(
            scores,
            lengths[0] as usize,
            &self.tokens,
            &boost,
        ))
    }
}

fn parse_ctc_vocabulary() -> Result<(Vec<&'static str>, HashMap<char, usize>, Vec<usize>)> {
    let mut tokens = Vec::with_capacity(VOCAB_SIZE);
    let mut token_to_id = HashMap::with_capacity(VOCAB_SIZE);
    let mut boundary_ids = Vec::new();
    for (index, line) in TOKENS.lines().enumerate() {
        let (symbol, id) = line.rsplit_once(' ').context("malformed CTC token")?;
        ensure!(
            id.parse::<usize>()? == index,
            "missing or unordered CTC token"
        );
        tokens.push(symbol);
        if index < BLANK {
            let mut chars = symbol.chars();
            if let (Some(ch), None) = (chars.next(), chars.next()) {
                token_to_id.insert(ch, index);
                if ch == '▁' {
                    token_to_id.insert(' ', index);
                    boundary_ids.push(index);
                } else if matches!(ch, '!' | '"' | ',' | '-' | '.' | '/' | ':' | ';' | '?') {
                    boundary_ids.push(index);
                }
            }
        }
    }
    ensure!(
        tokens.len() == VOCAB_SIZE && tokens[SPACE_TOKEN] == "▁" && tokens[BLANK] == "<blk>",
        "invalid CTC vocabulary"
    );
    Ok((tokens, token_to_id, boundary_ids))
}

fn build_ctc_phrase_boost(
    token_to_id: &HashMap<char, usize>,
    boundary_ids: &[usize],
    terms: &[String],
) -> PhraseBoost {
    if terms.is_empty() {
        return PhraseBoost::default();
    }
    let variants = expand_term_variants(terms, false);
    if variants.is_empty() {
        return PhraseBoost::default();
    }
    let phrases: Vec<Vec<usize>> = variants
        .iter()
        .filter_map(|term| encode_ctc_phrase(token_to_id, term))
        .collect();
    PhraseBoost::for_ctc(&phrases, boundary_ids, CTC_BOOST_SCORE)
}

fn encode_ctc_phrase(token_to_id: &HashMap<char, usize>, term: &str) -> Option<Vec<usize>> {
    let collapsed = term.split_whitespace().collect::<Vec<_>>().join(" ");
    if collapsed.is_empty() {
        return None;
    }
    let mut ids = Vec::with_capacity(collapsed.chars().count() + 1);
    ids.push(SPACE_TOKEN);
    for ch in collapsed.chars() {
        ids.push(*token_to_id.get(&ch)?);
    }
    Some(ids)
}

#[derive(Clone)]
struct BeamHyp {
    tokens: Vec<usize>,
    boost_state: usize,
    p_blank: f32,
    p_non_blank: f32,
}

impl BeamHyp {
    #[inline]
    fn total(&self) -> f32 {
        log_add_exp(self.p_blank, self.p_non_blank)
    }
}

#[inline]
fn log_add_exp(a: f32, b: f32) -> f32 {
    if a == f32::NEG_INFINITY {
        return b;
    }
    if b == f32::NEG_INFINITY {
        return a;
    }
    let (hi, lo) = if a >= b { (a, b) } else { (b, a) };
    hi + (lo - hi).exp().ln_1p()
}

fn decode_ctc(scores: &[f32], frames: usize, tokens: &[&str], boost: &PhraseBoost) -> String {
    if boost.is_empty() {
        let mut previous = BLANK;
        let mut result = String::new();
        for frame in scores.chunks_exact(VOCAB_SIZE).take(frames) {
            let best = frame
                .iter()
                .enumerate()
                .max_by(|a, b| a.1.total_cmp(b.1))
                .map(|(index, _)| index)
                .unwrap_or(BLANK);
            if best != BLANK && previous != best {
                if tokens[best] == "▁" {
                    result.push(' ');
                } else {
                    result.push_str(tokens[best]);
                }
            }
            previous = best;
        }
        return result.trim().to_owned();
    }

    let initial_state = boost.next(PhraseBoost::ROOT, SPACE_TOKEN);
    let mut beam = vec![BeamHyp {
        tokens: Vec::new(),
        boost_state: initial_state,
        p_blank: 0.0,
        p_non_blank: f32::NEG_INFINITY,
    }];
    let mut candidates = Vec::with_capacity(16);

    for frame in scores.chunks_exact(VOCAB_SIZE).take(frames) {
        let frame_max = frame
            .iter()
            .copied()
            .fold(f32::NEG_INFINITY, f32::max);
        let cutoff = frame_max - CTC_PRUNE_WINDOW;
        candidates.clear();
        for (tok, &lp) in frame[..BLANK].iter().enumerate() {
            if lp >= cutoff {
                candidates.push((tok, lp));
            }
        }
        let lp_blank = frame[BLANK];

        let mut next_hyps: Vec<BeamHyp> = Vec::with_capacity(beam.len() * 4);
        let mut index_by_tokens: HashMap<Vec<usize>, usize> =
            HashMap::with_capacity(beam.len() * 4);

        let mut upsert = |toks: Vec<usize>,
                          boost_state: usize,
                          add_blank: f32,
                          add_non_blank: f32| {
            if let Some(&idx) = index_by_tokens.get(&toks) {
                let entry = &mut next_hyps[idx];
                entry.p_blank = log_add_exp(entry.p_blank, add_blank);
                entry.p_non_blank = log_add_exp(entry.p_non_blank, add_non_blank);
            } else {
                let idx = next_hyps.len();
                index_by_tokens.insert(toks.clone(), idx);
                next_hyps.push(BeamHyp {
                    tokens: toks,
                    boost_state,
                    p_blank: add_blank,
                    p_non_blank: add_non_blank,
                });
            }
        };

        for hyp in &beam {
            let p_total = hyp.total();
            let last = hyp.tokens.last().copied();

            // 1. Blank transition keeps the collapsed prefix and boost_state unchanged.
            upsert(
                hyp.tokens.clone(),
                hyp.boost_state,
                p_total + lp_blank,
                f32::NEG_INFINITY,
            );

            // 2. Non-blank transitions.
            for &(c, lp_c) in &candidates {
                if last == Some(c) {
                    // Repeated token without intervening blank collapses to the same prefix.
                    if hyp.p_non_blank > f32::NEG_INFINITY {
                        upsert(
                            hyp.tokens.clone(),
                            hyp.boost_state,
                            f32::NEG_INFINITY,
                            hyp.p_non_blank + lp_c,
                        );
                    }
                    // Repeated token separated by blank appends a second copy of `c`.
                    if hyp.p_blank > f32::NEG_INFINITY {
                        let mut extended = Vec::with_capacity(hyp.tokens.len() + 1);
                        extended.extend_from_slice(&hyp.tokens);
                        extended.push(c);
                        let next_state = boost.next(hyp.boost_state, c);
                        let delta = boost.delta(hyp.boost_state, c);
                        upsert(
                            extended,
                            next_state,
                            f32::NEG_INFINITY,
                            hyp.p_blank + lp_c + delta,
                        );
                    }
                } else {
                    let mut extended = Vec::with_capacity(hyp.tokens.len() + 1);
                    extended.extend_from_slice(&hyp.tokens);
                    extended.push(c);
                    let next_state = boost.next(hyp.boost_state, c);
                    let delta = boost.delta(hyp.boost_state, c);
                    upsert(
                        extended,
                        next_state,
                        f32::NEG_INFINITY,
                        p_total + lp_c + delta,
                    );
                }
            }
        }

        next_hyps.sort_by(|a, b| b.total().total_cmp(&a.total()));
        next_hyps.truncate(CTC_BEAM_SIZE);
        beam = next_hyps;
    }

    let Some(best) = beam.into_iter().max_by(|a, b| {
        let sa = a.total() + boost.eos_delta(a.boost_state);
        let sb = b.total() + boost.eos_delta(b.boost_state);
        sa.total_cmp(&sb)
    }) else {
        return String::new();
    };

    let mut result = String::new();
    for tok in best.tokens {
        if tokens[tok] == "▁" {
            result.push(' ');
        } else {
            result.push_str(tokens[tok]);
        }
    }
    result.trim().to_owned()
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_frame(token_to_id: &HashMap<char, usize>, entries: &[(Option<char>, f32)]) -> Vec<f32> {
        let mut frame = vec![-20.0; VOCAB_SIZE];
        for &(ch, lp) in entries {
            let idx = match ch {
                Some(c) => token_to_id[&c],
                None => BLANK,
            };
            frame[idx] = lp;
        }
        frame
    }

    #[test]
    fn empty_boost_matches_greedy_ctc_including_blank_separated_repeats() {
        let (tokens, map, _) = parse_ctc_vocabulary().unwrap();
        let frames = [
            make_frame(&map, &[(Some('v'), -0.1)]),
            make_frame(&map, &[(Some('L'), -0.1)]),
            make_frame(&map, &[(None, -0.1)]),
            make_frame(&map, &[(Some('L'), -0.1)]),
            make_frame(&map, &[(Some('M'), -0.1)]),
        ];
        let flat: Vec<f32> = frames.iter().flatten().copied().collect();
        assert_eq!(
            decode_ctc(&flat, frames.len(), &tokens, &PhraseBoost::default()),
            "vLLM"
        );
    }

    #[test]
    fn ctc_phrase_boost_restores_camel_case_term_start_and_mid_sentence() {
        let (tokens, map, boundaries) = parse_ctc_vocabulary().unwrap();
        let boost = build_ctc_phrase_boost(&map, &boundaries, &["ГосТех".to_string()]);

        // Acoustic frames favor lowercase "включи гостех" over "включи ГосТех":
        // 'г' = -0.1 vs 'Г' = -2.0, 'т' = -0.1 vs 'Т' = -2.2.
        let mut frames = Vec::new();
        for ch in "включи ".chars() {
            frames.push(make_frame(&map, &[(Some(ch), -0.05)]));
        }
        frames.push(make_frame(&map, &[(Some('г'), -0.1), (Some('Г'), -2.0)]));
        frames.push(make_frame(&map, &[(Some('о'), -0.05)]));
        frames.push(make_frame(&map, &[(Some('с'), -0.05)]));
        frames.push(make_frame(&map, &[(Some('т'), -0.1), (Some('Т'), -2.2)]));
        frames.push(make_frame(&map, &[(Some('е'), -0.05)]));
        frames.push(make_frame(&map, &[(Some('х'), -0.05)]));
        let flat: Vec<f32> = frames.iter().flatten().copied().collect();

        // Without dictionary: "включи гостех".
        assert_eq!(
            decode_ctc(&flat, frames.len(), &tokens, &PhraseBoost::default()),
            "включи гостех"
        );
        // With dictionary: "включи ГосТех".
        assert_eq!(
            decode_ctc(&flat, frames.len(), &tokens, &boost),
            "включи ГосТех"
        );
    }

    #[test]
    fn ctc_phrase_boost_never_corrupts_unrelated_words_sharing_prefix() {
        let (tokens, map, boundaries) = parse_ctc_vocabulary().unwrap();
        let boost = build_ctc_phrase_boost(
            &map,
            &boundaries,
            &["ГосТех".to_string(), "Vox".to_string()],
        );

        // 1. "государство" shares "гос" with "ГосТех": tentative bonus on "Гос"
        // must roll back completely on 'у' so "государство" stays lowercase.
        let mut frames = Vec::new();
        frames.push(make_frame(&map, &[(Some('г'), -0.1), (Some('Г'), -1.8)]));
        for ch in "осударство".chars() {
            frames.push(make_frame(&map, &[(Some(ch), -0.05)]));
        }
        let flat: Vec<f32> = frames.iter().flatten().copied().collect();
        assert_eq!(
            decode_ctc(&flat, frames.len(), &tokens, &boost),
            "государство"
        );

        // 2. "вокзал" shares acoustic prefix with 3-char "Vox", but lacks a right
        // word boundary before "зал": "Vox" bonus must roll back so "вокзал" wins.
        let mut vox_frames = Vec::new();
        vox_frames.push(make_frame(&map, &[(Some('в'), -0.2), (Some('V'), -1.2)]));
        vox_frames.push(make_frame(&map, &[(Some('о'), -0.2), (Some('o'), -1.2)]));
        vox_frames.push(make_frame(&map, &[(Some('к'), -0.2), (Some('x'), -1.2)]));
        for ch in "зал".chars() {
            vox_frames.push(make_frame(&map, &[(Some(ch), -0.05)]));
        }
        let vox_flat: Vec<f32> = vox_frames.iter().flatten().copied().collect();
        assert_eq!(
            decode_ctc(&vox_flat, vox_frames.len(), &tokens, &boost),
            "вокзал"
        );

        // 3. Unfinished prefix right at EOS ("наш гос") also revokes tentative bonus.
        let mut eos_frames = Vec::new();
        for ch in "наш ".chars() {
            eos_frames.push(make_frame(&map, &[(Some(ch), -0.05)]));
        }
        eos_frames.push(make_frame(&map, &[(Some('г'), -0.1), (Some('Г'), -1.8)]));
        eos_frames.push(make_frame(&map, &[(Some('о'), -0.05)]));
        eos_frames.push(make_frame(&map, &[(Some('с'), -0.05)]));
        let eos_flat: Vec<f32> = eos_frames.iter().flatten().copied().collect();
        assert_eq!(
            decode_ctc(&eos_flat, eos_frames.len(), &tokens, &boost),
            "наш гос"
        );
    }
}
