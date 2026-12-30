package dev.voxflow.app;

import java.util.ArrayList;
import java.util.Arrays;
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
    /** Max growth step (5 minutes @ 16 kHz) for full-file diarization buffers. */
    static final int BUFFER_MAX_GROWTH_STEP = 5 * 60 * SAMPLE_RATE;
    private static final int WINDOW_MS = 200;

    static final class Chunk {
        final int startSample;
        final int endSample;
        final int speakerIndex;
        final long absoluteStartSample;

        Chunk(int startSample, int endSample) {
            this(startSample, endSample, -1, startSample);
        }

        Chunk(int startSample, int endSample, int speakerIndex) {
            this(startSample, endSample, speakerIndex, startSample);
        }

        Chunk(int startSample, int endSample, int speakerIndex, long absoluteStartSample) {
            this.startSample = startSample;
            this.endSample = endSample;
            this.speakerIndex = speakerIndex;
            this.absoluteStartSample = Math.max(0L, absoluteStartSample);
        }

        long startMs() {
            return (absoluteStartSample * 1000L) / SAMPLE_RATE;
        }

        long endMs() {
            return ((absoluteStartSample + length()) * 1000L) / SAMPLE_RATE;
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
        if (pcm == null || pcm.length == 0) return new ArrayList<>();
        return splitPrefix(pcm, pcm.length, 0L);
    }

    /**
     * Computes contiguous chunk ranges covering {@code pcm[0..length]} while
     * preserving each chunk's global {@link Chunk#startMs()} offset within a
     * longer streamed recording.
     */
    static List<Chunk> splitPrefix(float[] pcm, int length, long baseSampleOffset) {
        List<Chunk> out = new ArrayList<>();
        if (pcm == null || length <= 0) return out;
        int clampedLen = Math.min(length, pcm.length);

        int minSamples = MIN_CHUNK_SEC * SAMPLE_RATE;
        int maxSamples = MAX_CHUNK_SEC * SAMPLE_RATE;
        int windowSamples = (WINDOW_MS * SAMPLE_RATE) / 1000;

        int pos = 0;
        while (pos < clampedLen) {
            int remaining = clampedLen - pos;
            if (remaining <= maxSamples) {
                out.add(new Chunk(pos, clampedLen, -1, baseSampleOffset + pos));
                break;
            }
            int searchStart = pos + minSamples;
            int searchEnd = Math.min(clampedLen, pos + maxSamples);
            int splitPoint = findQuietestSplit(pcm, searchStart, searchEnd, windowSamples);
            if (splitPoint <= pos) {
                splitPoint = searchEnd;
            }
            out.add(new Chunk(pos, splitPoint, -1, baseSampleOffset + pos));
            pos = splitPoint;
        }
        return out;
    }

    /**
     * Locates the quietest pause boundary within the final
     * {@code searchTailSamples} of {@code pcm[0..length]} so streaming decode
     * windows cut cleanly between words instead of mid-syllable.
     */
    static int findQuietBoundary(float[] pcm, int length, int searchTailSamples) {
        if (pcm == null || length <= 0) return 0;
        int clampedLen = Math.min(length, pcm.length);
        int windowSamples = (WINDOW_MS * SAMPLE_RATE) / 1000;
        if (searchTailSamples <= windowSamples || clampedLen <= searchTailSamples) {
            return clampedLen;
        }
        int searchStart = clampedLen - searchTailSamples;
        int split = findQuietestSplit(pcm, searchStart, clampedLen, windowSamples);
        return (split > searchStart && split <= clampedLen) ? split : clampedLen;
    }

    /** Estimates ASR chunk count from container duration in microseconds. */
    static int estimateChunkCount(long durationUs) {
        if (durationUs <= 0L) return 1;
        double seconds = durationUs / 1_000_000.0;
        return Math.max(1, (int) Math.ceil(seconds / 23.0));
    }

    /** Maximum in-memory PCM size (~44 min @ 16 kHz f32) eligible for full-file diarization. */
    static final long MAX_DIARIZATION_PCM_BYTES = 160L * 1024L * 1024L;
    /** Extra JVM heap headroom required alongside full-file PCM + native copy. */
    static final long DIARIZATION_HEAP_HEADROOM_BYTES = 48L * 1024L * 1024L;
    /** Minimum budget (1 minute) required to attempt diarization when container duration is unknown. */
    static final int MIN_UNKNOWN_DURATION_DIAR_SAMPLES = 60 * SAMPLE_RATE;

    /**
     * Computes the hard maximum number of 16 kHz f32 PCM samples that can be
     * decoded into memory for full-file diarization within the given JVM heap
     * budget (accounting for a 2x copy factor plus headroom and the hard 160 MiB cap).
     */
    static int maxDiarizationSamplesForHeap(long maxHeapBytes, long usedHeapBytes) {
        if (maxHeapBytes <= 0L) return 0;
        long availableHeap = Math.max(0L, maxHeapBytes - Math.max(0L, usedHeapBytes));
        if (availableHeap <= DIARIZATION_HEAP_HEADROOM_BYTES) {
            return 0;
        }
        long maxPcmBytes = Math.min(
                MAX_DIARIZATION_PCM_BYTES,
                (availableHeap - DIARIZATION_HEAP_HEADROOM_BYTES) / 2L);
        return (int) Math.min(Integer.MAX_VALUE / 4, maxPcmBytes / 4L);
    }

    /**
     * Checks whether full-file PCM decoding for diarization fits safely within
     * the available JVM heap budget (accounting for peak buffer + copy headroom).
     * When {@code durationUs <= 0}, requires at least one minute of budget AND
     * callers must enforce {@link #maxDiarizationSamplesForHeap(long, long)}
     * during decoding so unknown or understated durations still fall back to
     * windowed ASR before exceeding the budget.
     */
    static boolean hasDiarizationMemoryBudget(long durationUs, long maxHeapBytes, long usedHeapBytes) {
        int maxAllowedSamples = maxDiarizationSamplesForHeap(maxHeapBytes, usedHeapBytes);
        if (maxAllowedSamples < SAMPLE_RATE) {
            return false;
        }
        if (durationUs <= 0L) {
            return maxAllowedSamples >= MIN_UNKNOWN_DURATION_DIAR_SAMPLES;
        }
        long estimatedSamples = (durationUs * SAMPLE_RATE) / 1_000_000L;
        return estimatedSamples <= maxAllowedSamples;
    }

    /**
     * Extracts indexed PCM chunks from a single sequential 16 kHz sample stream
     * using a small sliding buffer (bounded to one chunk plus overlap headroom),
     * guaranteeing exact sample-timeline parity with a full-file first pass even
     * on containers with non-zero initial PTS or timestamp discontinuities.
     */
    static final class SlidingChunkExtractor {
        /** Max tolerated tail shortfall (200 ms) on the final chunk at EOF. */
        static final int EOF_TOLERANCE_SAMPLES = (200 * SAMPLE_RATE) / 1000;

        interface ChunkListener {
            boolean onChunk(int index, Chunk chunk, float[] pcm);
        }

        private final List<Chunk> chunks;
        private final ChunkListener listener;
        private float[] buf = new float[16_384];
        private int bufStart = 0;
        private int bufLen = 0;
        private int nextIdx = 0;
        private boolean stoppedEarly = false;
        private boolean integrityFailed = false;

        SlidingChunkExtractor(List<Chunk> chunks, ChunkListener listener) {
            this.chunks = chunks == null ? new ArrayList<>() : new ArrayList<>(chunks);
            this.chunks.sort((a, b) -> Integer.compare(a.startSample, b.startSample));
            this.listener = listener;
        }

        boolean isDone() {
            return nextIdx >= chunks.size();
        }

        boolean wasStoppedEarly() {
            return stoppedEarly;
        }

        boolean hasIntegrityFailure() {
            return integrityFailed;
        }

        /**
         * Feeds the next sequential 16 kHz sample at global index {@code globalPos}.
         * Returns {@code false} when all chunks are emitted or the listener
         * requested early stop (cancellation/error).
         */
        boolean pushSample(int globalPos, float sample) {
            if (stoppedEarly || integrityFailed || nextIdx >= chunks.size()) {
                return false;
            }
            Chunk current = chunks.get(nextIdx);
            if (globalPos < current.startSample) {
                bufStart = globalPos + 1;
                bufLen = 0;
                return true;
            }
            if (bufLen == 0) {
                bufStart = globalPos;
            }
            if (bufLen == buf.length) {
                int nextCap = Math.min(buf.length * 2, Math.max(buf.length + 16_384, (MAX_CHUNK_SEC + 4) * SAMPLE_RATE));
                buf = Arrays.copyOf(buf, Math.max(nextCap, bufLen + 1));
            }
            buf[bufLen++] = sample;

            int streamEnd = bufStart + bufLen;
            while (nextIdx < chunks.size()) {
                Chunk c = chunks.get(nextIdx);
                if (streamEnd < c.endSample) {
                    break;
                }
                if (c.startSample < bufStart) {
                    integrityFailed = true;
                    return false;
                }
                int relStart = c.startSample - bufStart;
                int relEnd = c.endSample - bufStart;
                float[] slice = Arrays.copyOfRange(buf, relStart, relEnd);
                int idx = nextIdx++;
                if (!listener.onChunk(idx, c, slice)) {
                    stoppedEarly = true;
                    return false;
                }
                compactBufferForNextChunk();
                streamEnd = bufStart + bufLen;
            }
            return nextIdx < chunks.size();
        }

        /**
         * Finalizes at EOF. Emits a trailing chunk only if it is within
         * {@link #EOF_TOLERANCE_SAMPLES} of its expected length; otherwise marks
         * an integrity failure so callers never overwrite a transcript with
         * silently truncated audio.
         */
        boolean finish() {
            if (stoppedEarly || integrityFailed) {
                return false;
            }
            int streamEnd = bufStart + bufLen;
            while (nextIdx < chunks.size()) {
                Chunk c = chunks.get(nextIdx);
                if (c.startSample < bufStart || c.startSample >= streamEnd) {
                    integrityFailed = true;
                    return false;
                }
                int availableEnd = Math.min(streamEnd, c.endSample);
                int missing = c.endSample - availableEnd;
                if (missing > EOF_TOLERANCE_SAMPLES || availableEnd <= c.startSample) {
                    integrityFailed = true;
                    return false;
                }
                float[] slice = Arrays.copyOfRange(buf, c.startSample - bufStart, availableEnd - bufStart);
                int idx = nextIdx++;
                if (!listener.onChunk(idx, c, slice)) {
                    stoppedEarly = true;
                    return false;
                }
                compactBufferForNextChunk();
                streamEnd = bufStart + bufLen;
            }
            return !integrityFailed && !stoppedEarly;
        }

        private void compactBufferForNextChunk() {
            if (nextIdx >= chunks.size()) {
                bufLen = 0;
                return;
            }
            int keepFrom = chunks.get(nextIdx).startSample;
            if (keepFrom <= bufStart) {
                return;
            }
            int drop = keepFrom - bufStart;
            if (drop >= bufLen) {
                bufStart = keepFrom;
                bufLen = 0;
            } else {
                System.arraycopy(buf, drop, buf, 0, bufLen - drop);
                bufStart = keepFrom;
                bufLen -= drop;
            }
        }
    }

    static int computeInitialCapacity(long durationUs, int maxSamples) {
        if (maxSamples <= 0) return 0;
        if (durationUs <= 0L) {
            return Math.min(16_384, maxSamples);
        }
        long estimated = (durationUs * SAMPLE_RATE) / 1_000_000L;
        long withMargin = estimated + Math.max(16_384L, estimated / 20L);
        return (int) Math.max(16_384L, Math.min(withMargin, maxSamples));
    }

    /**
     * Growable float buffer capped at {@code maxSamples} with bounded growth
     * increments (at most {@link #BUFFER_MAX_GROWTH_STEP} per resize) so large
     * allocations never double past the cap.
     */
    static final class BoundedFloatBuffer {
        private float[] data;
        private int size = 0;
        private final int maxSamples;

        BoundedFloatBuffer(int initialCapacity, int maxSamples) {
            this.maxSamples = Math.max(0, maxSamples);
            int cap = Math.max(0, Math.min(Math.max(1, initialCapacity), this.maxSamples));
            this.data = new float[cap];
        }

        boolean add(float v) {
            if (size >= maxSamples) return false;
            if (size == data.length) {
                int step = Math.min(Math.max(16_384, data.length), BUFFER_MAX_GROWTH_STEP);
                int nextCap = (int) Math.min((long) data.length + step, maxSamples);
                if (nextCap <= data.length) return false;
                data = Arrays.copyOf(data, nextCap);
            }
            data[size++] = v;
            return true;
        }

        int size() {
            return size;
        }

        int capacity() {
            return data.length;
        }

        float[] toArray() {
            if (size == data.length) {
                return data;
            }
            return Arrays.copyOf(data, size);
        }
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

    /**
     * Streaming linear resampler from an arbitrary input rate to 16 kHz mono.
     * Resets interpolation state cleanly whenever the decoder changes sample
     * rate on {@code INFO_OUTPUT_FORMAT_CHANGED}.
     */
    static final class StreamingLinearResampler {
        interface SampleSink {
            boolean accept(float sample16k) throws java.io.IOException;
        }

        private int sampleRate;
        private double step;
        private double resamplePos = 0.0;
        private float prevSample = 0f;
        private boolean hasPrevSample = false;

        StreamingLinearResampler(int initialSampleRate) {
            this.sampleRate = Math.max(1, initialSampleRate);
            this.step = (double) this.sampleRate / SAMPLE_RATE;
        }

        int sampleRate() {
            return sampleRate;
        }

        void setSampleRate(int newSampleRate) {
            int safe = Math.max(1, newSampleRate);
            if (safe != sampleRate) {
                sampleRate = safe;
                step = (double) safe / SAMPLE_RATE;
                hasPrevSample = false;
                resamplePos = 0.0;
            }
        }

        /** Pushes one mono sample at {@link #sampleRate()}, emitting 0..N 16 kHz samples. */
        boolean push(float sample, SampleSink sink) throws java.io.IOException {
            if (sampleRate == SAMPLE_RATE) {
                return sink.accept(sample);
            }
            if (!hasPrevSample) {
                prevSample = sample;
                hasPrevSample = true;
                resamplePos = step;
                return sink.accept(sample);
            }
            while (resamplePos <= 1.0) {
                float interp = (float) (prevSample + (sample - prevSample) * resamplePos);
                if (!sink.accept(interp)) {
                    return false;
                }
                resamplePos += step;
            }
            resamplePos -= 1.0;
            prevSample = sample;
            return true;
        }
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

    /** Thrown when full-file diarization decoding exceeds the dynamic heap budget. */
    static final class DiarizationBudgetExceededException extends java.io.IOException {
        DiarizationBudgetExceededException(String message) {
            super(message);
        }
    }

    interface Pcm16kStreamConsumer {
        default void onStreamOpened(long durationUs, int baseMaxSamples) throws java.io.IOException {}
        boolean onSample(float sample16k) throws java.io.IOException;
        default boolean isDone() {
            return false;
        }
    }

    @FunctionalInterface
    interface Pcm16kStreamSource {
        boolean streamTo(Pcm16kStreamConsumer consumer) throws java.io.IOException;
    }

    static boolean decodeSequential16kFromSource(Pcm16kStreamSource source,
                                                 SlidingChunkExtractor extractor)
            throws java.io.IOException {
        int[] globalPos = {0};
        int[] maxSamplesHolder = {SAMPLE_RATE * 60 * 120};
        boolean streamOk = source.streamTo(new Pcm16kStreamConsumer() {
            @Override
            public void onStreamOpened(long durationUs, int baseMaxSamples) {
                maxSamplesHolder[0] = baseMaxSamples;
            }

            @Override
            public boolean onSample(float sample16k) throws java.io.IOException {
                if (globalPos[0] >= maxSamplesHolder[0]) {
                    throw new java.io.IOException("Audio exceeds bounded transcription memory limit");
                }
                return extractor.pushSample(globalPos[0]++, sample16k);
            }

            @Override
            public boolean isDone() {
                return extractor.isDone();
            }
        });
        return streamOk && !extractor.hasIntegrityFailure() && !extractor.wasStoppedEarly();
    }

    static float[] decodeTo16kMonoFromSource(Pcm16kStreamSource source, int diarizationMaxSamples)
            throws java.io.IOException {
        BoundedFloatBuffer[] bufferHolder = {null};
        boolean[] budgetCappedHolder = {false};

        boolean completed = source.streamTo(new Pcm16kStreamConsumer() {
            @Override
            public void onStreamOpened(long durationUs, int baseMaxSamples) {
                boolean budgetCapped = diarizationMaxSamples > 0 && diarizationMaxSamples < baseMaxSamples;
                int maxSamples = budgetCapped ? diarizationMaxSamples : baseMaxSamples;
                int initialCapacity = computeInitialCapacity(durationUs, maxSamples);
                budgetCappedHolder[0] = budgetCapped;
                bufferHolder[0] = new BoundedFloatBuffer(initialCapacity, maxSamples);
            }

            @Override
            public boolean onSample(float sample16k) throws java.io.IOException {
                if (!bufferHolder[0].add(sample16k)) {
                    if (budgetCappedHolder[0]) {
                        throw new DiarizationBudgetExceededException(
                                "Diarization PCM exceeded heap sample cap");
                    }
                    throw new java.io.IOException("Audio exceeds bounded transcription memory limit");
                }
                return true;
            }
        });
        if (!completed || bufferHolder[0] == null) {
            return new float[0];
        }
        return bufferHolder[0].toArray();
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
