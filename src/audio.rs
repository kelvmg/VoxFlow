//! Small audio helpers for splitting long recordings.

/// Centre of the quietest 100 ms window in `samples[from..to]`; used to pick a
/// natural split point when audio must be cut mid-speech.
pub fn find_quietest_split(samples: &[f32], from: usize, to: usize) -> usize {
    const WIN: usize = 1_600; // 100 ms
    if from + WIN > to {
        return to;
    }
    let mut best_pos = to;
    let mut best_energy = f32::MAX;
    let mut i = from;
    while i + WIN <= to {
        let energy: f32 = samples[i..i + WIN].iter().map(|&x| x * x).sum();
        if energy < best_energy {
            best_energy = energy;
            best_pos = i + WIN / 2;
        }
        i += WIN / 2;
    }
    best_pos
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn returns_end_when_slice_shorter_than_window() {
        let samples = vec![0.1_f32; 3_000];
        assert_eq!(find_quietest_split(&samples, 500, 1_500), 1_500);
    }

    #[test]
    fn picks_center_of_quietest_window_between_louder_segments() {
        let mut samples = vec![0.5_f32; 8_000];
        // Insert a silent 100 ms gap at [3200..4800], center = 4000.
        for s in &mut samples[3_200..4_800] {
            *s = 0.0;
        }
        let split = find_quietest_split(&samples, 800, 7_200);
        assert_eq!(split, 4_000);
    }
}
