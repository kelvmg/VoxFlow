//! Token-level Aho-Corasick shallow fusion for local ONNX speech recognition
//! (`GigaAM v4 RNN-T` and `GigaAM v4 CTC`).
//!
//! Adapted to Rust from `transcribe-phrase-boost`:
//! - Extending a partial dictionary match earns a tentative log-probability
//!   bonus (`score` in natural-log units).
//! - Breaking an unfinished match returns the tentative bonus (`locked - earned`)
//!   and follows Aho-Corasick failure links so overlapping prefixes are never
//!   lost.
//! - Completing a dictionary term locks its bonus permanently. For character-level
//!   CTC decoding (`for_ctc`), locking requires a right word boundary (space,
//!   punctuation, or end-of-utterance) so short terms never rewrite prefixes of
//!   longer unrelated words.

use std::collections::{HashSet, VecDeque};

/// Minimum non-whitespace character count for acoustic phrase boosting.
/// Ultra-short 1-2 character abbreviations (`ИТ`, `AI`) are left to post-processing
/// so they never bias prefixes of ordinary words.
const MIN_BOOST_CHARS: usize = 3;

#[derive(Clone, Copy, Debug)]
struct Edge {
    token: usize,
    target: usize,
    delta: f32,
    greedy_bonus: f32,
}

#[derive(Clone, Debug, Default)]
struct Node {
    children: Vec<(usize, usize)>, // (token, child_state), sorted by token
    fail: usize,
    earned: f32,
    locked: f32,
    step_bonus: f32,
    eos_end: bool,
}

#[derive(Clone, Debug, Default)]
pub(crate) struct PhraseBoost {
    nodes: Vec<Node>,
    edges: Vec<Vec<Edge>>,
}

impl PhraseBoost {
    pub(crate) const ROOT: usize = 0;

    /// Builds a BPE subword phrase-boost automaton (for greedy RNN-T decoding).
    ///
    /// As in `transcribe-phrase-boost`, the first BPE token of a phrase earns
    /// `0.0` (so ordinary word starts are never rewritten on silence or common
    /// syllables) and each subsequent token earns `score`.
    pub(crate) fn for_bpe(phrases: &[Vec<usize>], score: f32) -> Self {
        let mut nodes = vec![Node::default()];
        let mut end = vec![false];

        for phrase in phrases {
            if phrase.is_empty() {
                continue;
            }
            let mut state = Self::ROOT;
            for &token in phrase {
                let step_bonus = if state == Self::ROOT { 0.0 } else { score };
                state = Self::get_or_add_child(&mut nodes, &mut end, state, token, step_bonus);
            }
            end[state] = true;
            nodes[state].eos_end = true;
        }

        Self::finalize(nodes, &end)
    }

    /// Builds a character-level CTC phrase-boost automaton with right word-boundary
    /// locking (`boundary_tokens` + end-of-utterance).
    ///
    /// Boundary tokens (`▁` and punctuation) earn `0.0` so node scores stay
    /// independent of phrase insertion order; character tokens earn `score`.
    /// Completing `phrase` sets `eos_end` on the leaf and attaches zero-bonus
    /// `boundary_tokens` transitions that permanently lock the term's bonus.
    pub(crate) fn for_ctc(
        phrases: &[Vec<usize>],
        boundary_tokens: &[usize],
        score: f32,
    ) -> Self {
        let mut nodes = vec![Node::default()];
        let mut end = vec![false];
        let is_boundary = |tok: usize| boundary_tokens.contains(&tok);

        let mut leaves = Vec::new();
        for phrase in phrases {
            if phrase.is_empty() {
                continue;
            }
            let mut state = Self::ROOT;
            for &token in phrase {
                let step_bonus = if is_boundary(token) { 0.0 } else { score };
                state = Self::get_or_add_child(&mut nodes, &mut end, state, token, step_bonus);
            }
            nodes[state].eos_end = true;
            leaves.push(state);
        }

        for leaf in leaves {
            for &b in boundary_tokens {
                let next = Self::get_or_add_child(&mut nodes, &mut end, leaf, b, 0.0);
                end[next] = true;
                nodes[next].eos_end = true;
            }
        }

        Self::finalize(nodes, &end)
    }

    fn get_or_add_child(
        nodes: &mut Vec<Node>,
        end: &mut Vec<bool>,
        state: usize,
        token: usize,
        step_bonus: f32,
    ) -> usize {
        if let Ok(idx) = nodes[state].children.binary_search_by_key(&token, |&(t, _)| t) {
            return nodes[state].children[idx].1;
        }
        let next = nodes.len();
        let earned = nodes[state].earned + step_bonus;
        nodes.push(Node {
            earned,
            step_bonus,
            ..Node::default()
        });
        end.push(false);
        let pos = nodes[state]
            .children
            .binary_search_by_key(&token, |&(t, _)| t)
            .unwrap_err();
        nodes[state].children.insert(pos, (token, next));
        next
    }

    fn child(nodes: &[Node], state: usize, token: usize) -> Option<usize> {
        nodes[state]
            .children
            .binary_search_by_key(&token, |&(t, _)| t)
            .ok()
            .map(|idx| nodes[state].children[idx].1)
    }

    fn finalize(mut nodes: Vec<Node>, end: &[bool]) -> Self {
        if nodes.len() <= 1 {
            return Self::default();
        }

        let mut queue = VecDeque::new();
        let root_children = nodes[Self::ROOT].children.clone();
        for &(_, c) in &root_children {
            nodes[c].fail = Self::ROOT;
            nodes[c].locked = if end[c] { nodes[c].earned } else { 0.0 };
            queue.push_back(c);
        }

        while let Some(u) = queue.pop_front() {
            let children = nodes[u].children.clone();
            let u_fail = nodes[u].fail;
            let u_locked = nodes[u].locked;
            for (token, v) in children {
                let mut f = u_fail;
                while f != Self::ROOT && Self::child(&nodes, f, token).is_none() {
                    f = nodes[f].fail;
                }
                let target = Self::child(&nodes, f, token);
                nodes[v].fail = match target {
                    Some(t) if t != v => t,
                    _ => Self::ROOT,
                };
                nodes[v].locked = if end[v] { nodes[v].earned } else { u_locked };
                queue.push_back(v);
            }
        }

        let mut edges = vec![Vec::new(); nodes.len()];
        for s in 0..nodes.len() {
            let from_earned = nodes[s].earned;
            let from_locked = nodes[s].locked;
            let out = &mut edges[s];
            let mut f = s;
            loop {
                for &(token, target) in &nodes[f].children {
                    if let Err(pos) = out.binary_search_by_key(&token, |e: &Edge| e.token) {
                        let extends = f == s;
                        let delta = nodes[target].earned - from_earned
                            + if extends { 0.0 } else { from_locked };
                        out.insert(
                            pos,
                            Edge {
                                token,
                                target,
                                delta,
                                greedy_bonus: nodes[target].step_bonus,
                            },
                        );
                    }
                }
                if f == Self::ROOT {
                    break;
                }
                f = nodes[f].fail;
            }
        }

        Self { nodes, edges }
    }

    #[inline]
    pub(crate) fn is_empty(&self) -> bool {
        self.nodes.len() <= 1
    }

    #[inline]
    pub(crate) fn next(&self, state: usize, token: usize) -> usize {
        if self.is_empty() {
            return Self::ROOT;
        }
        let out = &self.edges[state];
        match out.binary_search_by_key(&token, |e| e.token) {
            Ok(idx) => out[idx].target,
            Err(_) => Self::ROOT,
        }
    }

    #[inline]
    pub(crate) fn delta(&self, state: usize, token: usize) -> f32 {
        if self.is_empty() {
            return 0.0;
        }
        let out = &self.edges[state];
        if let Ok(idx) = out.binary_search_by_key(&token, |e| e.token) {
            return out[idx].delta;
        }
        let from = &self.nodes[state];
        from.locked - from.earned
    }

    /// End-of-utterance score adjustment: revokes any tentative bonus from an
    /// unfinished partial match while preserving terms completed right at EOS.
    #[inline]
    pub(crate) fn eos_delta(&self, state: usize) -> f32 {
        if self.is_empty() {
            return 0.0;
        }
        let node = &self.nodes[state];
        if node.eos_end {
            0.0
        } else {
            node.locked - node.earned
        }
    }

    /// Greedy argmax for 1-beam RNN-T joint log-probabilities:
    /// - The acoustic model alone decides between `blank` and emitting a token.
    /// - Only tokens continuing a dictionary match past its first subword
    ///   receive their per-step `greedy_bonus` (without sunken-cost `-earned`
    ///   penalties on unrelated continuations, since 1-beam greedy decoding has
    ///   no competing prefix hypothesis to fall back to).
    pub(crate) fn biased_argmax(
        &self,
        state: usize,
        logits: &[f32],
        blank: usize,
        scratch: &mut Vec<f32>,
    ) -> usize {
        let unbiased = argmax(logits);
        if self.is_empty() || unbiased == blank {
            return unbiased;
        }
        scratch.clear();
        scratch.extend_from_slice(logits);
        for e in &self.edges[state] {
            if e.token < scratch.len() && e.token != blank {
                scratch[e.token] += e.greedy_bonus;
            }
        }
        if blank < scratch.len() {
            scratch[blank] = f32::NEG_INFINITY;
        }
        argmax(scratch)
    }
}

fn argmax(values: &[f32]) -> usize {
    let mut best = 0;
    for i in 1..values.len() {
        if values[i] > values[best] {
            best = i;
        }
    }
    best
}

/// Filters glossary terms suitable for acoustic biasing (`>= 3` non-whitespace
/// chars) and expands safe sentence-case variants:
/// - All-lowercase entries (`"коворк"`) also match capitalized at sentence start
///   (`"Коворк"`).
/// - When `allow_lowercase_initial` is true (for greedy BPE RNN-T where the first
///   subword is unboosted), single-capitalized non-CamelCase words (`"Кубернетес"`)
///   also match lowercase mid-sentence (`"кубернетес"`), while CamelCase and
///   acronyms (`"VoxFlow"`, `"ClickHouse"`, `"ГосТех"`, `"MCP"`) keep exact casing.
pub(crate) fn expand_term_variants(
    terms: &[String],
    allow_lowercase_initial: bool,
) -> Vec<String> {
    let mut out = Vec::new();
    let mut seen = HashSet::new();
    let mut push = |candidate: String| {
        if seen.insert(candidate.clone()) {
            out.push(candidate);
        }
    };

    for raw in terms {
        let normalized = raw.split_whitespace().collect::<Vec<_>>().join(" ");
        let non_ws_chars = normalized.chars().filter(|c| !c.is_whitespace()).count();
        if non_ws_chars < MIN_BOOST_CHARS {
            continue;
        }
        push(normalized.clone());

        let mut chars = normalized.chars();
        let Some(first) = chars.next() else {
            continue;
        };
        let rest = chars.as_str();
        let has_alpha = normalized.chars().any(char::is_alphabetic);
        if !has_alpha {
            continue;
        }
        let all_lower = normalized
            .chars()
            .filter(|c| c.is_alphabetic())
            .all(char::is_lowercase);
        if all_lower && first.is_lowercase() {
            let cap: String = first.to_uppercase().collect();
            push(format!("{cap}{rest}"));
        } else if allow_lowercase_initial
            && first.is_uppercase()
            && rest.chars().any(char::is_alphabetic)
            && rest
                .chars()
                .filter(|c| c.is_alphabetic())
                .all(char::is_lowercase)
        {
            let low: String = first.to_lowercase().collect();
            push(format!("{low}{rest}"));
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn empty_boost_is_noop() {
        let boost = PhraseBoost::for_bpe(&[], 2.0);
        assert!(boost.is_empty());
        let logits = vec![-1.0, -0.5, -2.0];
        let mut scratch = Vec::new();
        assert_eq!(
            boost.biased_argmax(PhraseBoost::ROOT, &logits, 2, &mut scratch),
            1
        );
        assert!(scratch.is_empty());
        assert_eq!(boost.delta(PhraseBoost::ROOT, 0), 0.0);
        assert_eq!(boost.eos_delta(PhraseBoost::ROOT), 0.0);
    }

    #[test]
    fn bpe_partial_match_rolls_back_on_mismatch_and_locks_on_completion() {
        // Phrase [10, 20, 30] with score 3.0:
        // token 10 -> 0.0, token 20 -> +3.0 (tentative), token 30 -> +3.0 (locked = 6.0).
        let boost = PhraseBoost::for_bpe(&[vec![10, 20, 30]], 3.0);
        let s0 = PhraseBoost::ROOT;
        assert_eq!(boost.delta(s0, 10), 0.0);
        let s1 = boost.next(s0, 10);
        assert_eq!(boost.delta(s1, 20), 3.0);
        let s2 = boost.next(s1, 20);

        // Breaking the unfinished match with token 99 returns -3.0.
        assert_eq!(boost.delta(s2, 99), -3.0);
        assert_eq!(boost.eos_delta(s2), -3.0);

        // Completing the phrase with token 30 earns +3.0 and locks +6.0.
        assert_eq!(boost.delta(s2, 30), 3.0);
        let s3 = boost.next(s2, 30);
        assert_eq!(boost.eos_delta(s3), 0.0);
        // Any subsequent unrelated token keeps the locked +6.0 (delta = 0.0).
        assert_eq!(boost.delta(s3, 99), 0.0);
    }

    #[test]
    fn biased_argmax_never_overrides_blank_and_avoids_sunken_cost_hallucination() {
        // Phrase [1, 2, 3, 4] with per-step bonus 2.0 after token 1.
        let boost = PhraseBoost::for_bpe(&[vec![1, 2, 3, 4]], 2.0);
        let mut scratch = Vec::new();
        let blank = 5;

        let s1 = boost.next(PhraseBoost::ROOT, 1);
        // Model chooses blank (index 5 = -0.1 > token 2 = -1.0): blank must win
        // even though token 2 would earn +2.0.
        let blank_logits = vec![-5.0, -5.0, -1.0, -5.0, -5.0, -0.1];
        assert_eq!(
            boost.biased_argmax(s1, &blank_logits, blank, &mut scratch),
            blank
        );

        // Deep inside partial match [1, 2, 3] (earned = 4.0), speaker says an
        // unrelated continuation token 0 (-0.2) while phrase token 4 is acoustically
        // rejected (-5.0). Because 1-beam greedy argmax applies only +2.0 to token 4
        // (no sunken-cost -4.0 penalty on token 0), token 0 (-0.2) cleanly beats
        // token 4 (-3.0) and blank (-0.5) never steals the step.
        let s2 = boost.next(s1, 2);
        let s3 = boost.next(s2, 3);
        let speech_logits = vec![-0.2, -6.0, -6.0, -6.0, -5.0, -0.5];
        assert_eq!(
            boost.biased_argmax(s3, &speech_logits, blank, &mut scratch),
            0
        );
    }

    #[test]
    fn ctc_requires_right_word_boundary_or_eos_to_keep_bonus() {
        // Boundary token 0 = space; phrase "Vox" = [0, 1, 2, 3].
        let boost = PhraseBoost::for_ctc(&[vec![0, 1, 2, 3]], &[0, 9], 1.5);
        let s_space = boost.next(PhraseBoost::ROOT, 0);
        let s_v = boost.next(s_space, 1);
        let s_vo = boost.next(s_v, 2);
        let s_vox = boost.next(s_vo, 3);

        // At EOS right after "Vox", the completed phrase keeps its +4.5 bonus.
        assert_eq!(boost.eos_delta(s_vox), 0.0);
        // Unfinished "Vo" at EOS loses its +3.0 tentative bonus.
        assert_eq!(boost.eos_delta(s_vo), -3.0);

        // Followed by a non-boundary letter (token 4, e.g. 'з' in "вокзал"),
        // "Vox" revokes all +4.5!
        assert_eq!(boost.delta(s_vox, 4), -4.5);

        // Followed by space (token 0), "Vox" locks +4.5 permanently (delta = 0.0),
        // and any unrelated next word keeps it (delta = 0.0).
        assert_eq!(boost.delta(s_vox, 0), 0.0);
        let s_vox_space = boost.next(s_vox, 0);
        assert_eq!(boost.delta(s_vox_space, 4), 0.0);
        // Even back-to-back repetition "Vox Vox" starts matching the second "Vox"!
        assert_eq!(boost.delta(s_vox_space, 1), 1.5);
    }

    #[test]
    fn expand_term_variants_respects_length_and_casing_rules() {
        let terms = vec![
            "ИТ".to_string(),
            "AI".to_string(),
            "MCP".to_string(),
            "VoxFlow".to_string(),
            "ГосТех".to_string(),
            "коворк".to_string(),
            "Кубернетес".to_string(),
        ];

        assert_eq!(
            expand_term_variants(&terms, false),
            vec![
                "MCP",
                "VoxFlow",
                "ГосТех",
                "коворк",
                "Коворк",
                "Кубернетес",
            ]
        );

        assert_eq!(
            expand_term_variants(&terms, true),
            vec![
                "MCP",
                "VoxFlow",
                "ГосТех",
                "коворк",
                "Коворк",
                "Кубернетес",
                "кубернетес",
            ]
        );
    }
}
