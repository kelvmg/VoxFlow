package dev.voxflow.app;

import java.util.ArrayList;
import java.util.List;

/**
 * Splits long 16 kHz mono PCM recordings into model-friendly speech chunks
 * (18 to 28 seconds) by locating the quietest pause window inside the target
 * range, so words are rarely cut mid-syllable and RAM stays bounded.
 */
final class AudioChunker {
    static final int SAMPLE_RATE = 16_000;
    static final int MIN_CHUNK_SEC = 18;
    static final int MAX_CHUNK_SEC = 28;
    private static final int WINDOW_MS = 200;

    static final class Chunk {
        final int startSample;
        final int endSample;
        final int speakerIndex;

        Chunk(int startSample, int endSample) {
            this(startSample, endSample, -1);
        }

        Chunk(int startSample, int endSample, int speakerIndex) {
            this.startSample = startSample;
            this.endSample = endSample;
            this.speakerIndex = speakerIndex;
        }

        long startMs() {
            return (startSample * 1000L) / SAMPLE_RATE;
        }

        int length() {
            return Math.max(0, endSample - startSample);
        }
    }

    private AudioChunker() {}

    /**
     * Computes contiguous chunk ranges covering {@code pcm}. Short recordings
     * (up to {@link #MAX_CHUNK_SEC} seconds) stay as a single chunk.
     */
    static List<Chunk> split(float[] pcm) {
        List<Chunk> out = new ArrayList<>();
        if (pcm == null || pcm.length == 0) return out;

        int minSamples = MIN_CHUNK_SEC * SAMPLE_RATE;
        int maxSamples = MAX_CHUNK_SEC * SAMPLE_RATE;
        int windowSamples = (WINDOW_MS * SAMPLE_RATE) / 1000;

        int pos = 0;
        while (pos < pcm.length) {
            int remaining = pcm.length - pos;
            if (remaining <= maxSamples) {
                out.add(new Chunk(pos, pcm.length));
                break;
            }
            int searchStart = pos + minSamples;
            int searchEnd = Math.min(pcm.length, pos + maxSamples);
            int splitPoint = findQuietestSplit(pcm, searchStart, searchEnd, windowSamples);
            if (splitPoint <= pos) {
                splitPoint = searchEnd;
            }
            out.add(new Chunk(pos, splitPoint));
            pos = splitPoint;
        }
        return out;
    }

    /**
     * Converts diarized speaker intervals into ASR-sized chunks, splitting any single
     * speaker monologue longer than {@link #MAX_CHUNK_SEC} seconds on quiet pause windows.
     */
    static List<Chunk> splitByDiarization(float[] pcm, List<SpeakerMatcher.DiarSegment> segments) {
        List<Chunk> out = new ArrayList<>();
        if (pcm == null || pcm.length == 0 || segments == null || segments.isEmpty()) return out;

        int minSamples = MIN_CHUNK_SEC * SAMPLE_RATE;
        int maxSamples = MAX_CHUNK_SEC * SAMPLE_RATE;
        int windowSamples = (WINDOW_MS * SAMPLE_RATE) / 1000;
        int padSamples = (150 * SAMPLE_RATE) / 1000; // 150 ms margin so first/last syllable isn't clipped

        for (SpeakerMatcher.DiarSegment seg : segments) {
            int s = (int) Math.max(0L, (seg.startMs * SAMPLE_RATE) / 1000L - padSamples);
            int e = (int) Math.min(pcm.length, (seg.endMs * SAMPLE_RATE) / 1000L + padSamples);
            if (e - s < SAMPLE_RATE / 5) continue; // skip tiny <200 ms artifacts

            int pos = s;
            while (pos < e) {
                int remaining = e - pos;
                if (remaining <= maxSamples) {
                    out.add(new Chunk(pos, e, seg.speakerIndex));
                    break;
                }
                int searchStart = pos + minSamples;
                int searchEnd = Math.min(e, pos + maxSamples);
                int splitPoint = findQuietestSplit(pcm, searchStart, searchEnd, windowSamples);
                if (splitPoint <= pos) splitPoint = searchEnd;
                out.add(new Chunk(pos, splitPoint, seg.speakerIndex));
                pos = splitPoint;
            }
        }
        return out;
    }

    private static int findQuietestSplit(float[] pcm, int start, int end, int window) {
        if (end - start <= window) {
            return end;
        }
        int step = Math.max(1, window / 2);
        double bestEnergy = Double.MAX_VALUE;
        int bestMid = end;
        for (int i = start; i + window <= end; i += step) {
            double sumSq = 0.0;
            for (int j = i; j < i + window; j++) {
                double s = pcm[j];
                sumSq += s * s;
            }
            if (sumSq < bestEnergy) {
                bestEnergy = sumSq;
                bestMid = i + (window / 2);
            }
        }
        return bestMid;
    }

    /**
     * Formats transcribed chunks into clean prose for short recordings (single
     * chunk under 30s) or timestamped paragraphs (`[00:00] ...`) for multi-chunk
     * meetings and longer recordings.
     */
    static String formatSegments(List<Segment> segments, boolean forceTimestamps) {
        if (segments == null || segments.isEmpty()) return "";
        List<Segment> nonEmpty = new ArrayList<>();
        for (Segment seg : segments) {
            if (seg != null && seg.text != null && !seg.text.trim().isEmpty()) {
                nonEmpty.add(seg);
            }
        }
        if (nonEmpty.isEmpty()) return "";
        boolean hasSpeakers = false;
        for (Segment seg : nonEmpty) {
            if (!seg.speakerLabel.isEmpty()) {
                hasSpeakers = true;
                break;
            }
        }
        boolean useTimestamps = forceTimestamps || nonEmpty.size() > 1 || hasSpeakers;
        if (!useTimestamps) {
            return nonEmpty.get(0).text.trim();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < nonEmpty.size(); i++) {
            Segment seg = nonEmpty.get(i);
            if (i > 0) sb.append("\n\n");
            sb.append("[").append(RecorderMark.formatTime(seg.startMs)).append("] ");
            if (!seg.speakerLabel.isEmpty()) {
                sb.append("**").append(seg.speakerLabel).append(":** ");
            }
            sb.append(seg.text.trim());
        }
        return sb.toString();
    }

    static float[] resampleLinear(float[] input, int fromRate, int toRate) {
        if (input == null || input.length == 0 || fromRate <= 0 || toRate <= 0 || fromRate == toRate) {
            return input == null ? new float[0] : input;
        }
        int outLen = Math.max(1, (int) Math.round(input.length * ((double) toRate / fromRate)));
        float[] out = new float[outLen];
        double ratio = (double) fromRate / toRate;
        for (int i = 0; i < outLen; i++) {
            double srcPos = i * ratio;
            int idx = (int) srcPos;
            double frac = srcPos - idx;
            float s0 = input[Math.min(idx, input.length - 1)];
            float s1 = input[Math.min(idx + 1, input.length - 1)];
            out[i] = (float) (s0 + (s1 - s0) * frac);
        }
        return out;
    }

    static final class Segment {
        final long startMs;
        final String text;
        final String speakerLabel;

        Segment(long startMs, String text) {
            this(startMs, text, "");
        }

        Segment(long startMs, String text, String speakerLabel) {
            this.startMs = Math.max(0L, startMs);
            this.text = text == null ? "" : text;
            this.speakerLabel = speakerLabel == null ? "" : speakerLabel.trim();
        }
    }
}
