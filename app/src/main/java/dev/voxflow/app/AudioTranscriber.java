package dev.voxflow.app;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Decodes locally recorded audio (M4A/AAC/WAV) to 16 kHz mono float PCM via
 * Android's built-in {@link MediaExtractor} and {@link MediaCodec}, splits long
 * audio on quiet pause boundaries via {@link AudioChunker}, and transcribes
 * each chunk on-device through VoxFlow's Rust JNI engines.
 */
final class AudioTranscriber {
    private static final String TAG = "VoxFlowAudioTranscriber";
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-recorder-asr");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService EMBED_WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-speaker-embed");
        t.setDaemon(true);
        return t;
    });

    interface EmbeddingCallback {
        void onResult(float[] embedding);
    }

    static {
        try {
            System.loadLibrary("c++_shared");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Failed to load c++_shared", e);
        }
        System.loadLibrary("voxflow");
    }

    interface Callback {
        default void onDiarizing() {}
        void onProgress(int doneChunks, int totalChunks, String partialTranscript);
        void onCompleted(String transcript, String modelName, String speakersJson);
        void onCancelled();
        void onError(String message);
    }

    static final class Handle {
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        void cancel() {
            cancelled.set(true);
            cancelNative();
        }

        boolean isCancelled() {
            return cancelled.get();
        }
    }

    private AudioTranscriber() {}

    static Handle transcribeFile(Context context, File audioFile,
                                 DialogueSettings.InstalledModel model,
                                 String languageTag, Callback callback) {
        return transcribeFile(context, audioFile, model, languageTag,
                DiarizationModels.shouldDiarize(context),
                DiarizationModels.getSpeakerCountHint(context),
                callback);
    }

    static Handle transcribeFile(Context context, File audioFile,
                                 DialogueSettings.InstalledModel model,
                                 String languageTag,
                                 boolean enableDiarization,
                                 int speakerCountHint,
                                 Callback callback) {
        Handle handle = new Handle();
        Context appContext = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());

        WORKER.execute(() -> {
            resetCancelNative();
            if (handle.isCancelled()) {
                main.post(callback::onCancelled);
                return;
            }
            if (audioFile == null || !audioFile.exists() || audioFile.length() == 0L) {
                main.post(() -> callback.onError(appContext.getString(R.string.recorder_error_no_audio)));
                return;
            }
            if (AudioImporter.isImportedFile(audioFile)
                    && audioFile.length() > AudioImporter.MAX_IMPORT_TRANSCRIBE_BYTES) {
                main.post(() -> callback.onError(appContext.getString(R.string.recorder_import_limit_note)));
                return;
            }
            if (model == null) {
                main.post(() -> callback.onError(appContext.getString(R.string.recorder_error_no_model)));
                return;
            }

            float[] pcm;
            try {
                pcm = decodeTo16kMono(audioFile);
            } catch (Exception e) {
                Log.e(TAG, "Failed to decode audio file", e);
                main.post(() -> callback.onError(appContext.getString(R.string.recorder_error_decode)));
                return;
            }

            if (handle.isCancelled()) {
                main.post(callback::onCancelled);
                return;
            }
            if (pcm.length == 0) {
                main.post(() -> callback.onCompleted("", model.name, ""));
                return;
            }

            String runtimePath = StreamingSettings.runtimePath(appContext);
            List<AudioChunker.Chunk> chunks = null;
            List<SpeakerMatcher.RecordingSpeaker> speakers = new ArrayList<>();
            String speakersJson = "";

            if (enableDiarization && DiarizationModels.isInstalled(appContext) && runtimePath != null) {
                main.post(callback::onDiarizing);
                String diarRaw = diarizeNative(
                        pcm,
                        DiarizationModels.segFile(appContext).getAbsolutePath(),
                        DiarizationModels.embFile(appContext).getAbsolutePath(),
                        runtimePath,
                        speakerCountHint);
                if (handle.isCancelled() || "CANCELLED".equals(diarRaw)) {
                    main.post(callback::onCancelled);
                    return;
                }
                if (diarRaw != null && diarRaw.startsWith("OK:")) {
                    SpeakerMatcher.NativeDiarization parsed =
                            SpeakerMatcher.parseNativeDiarization(diarRaw.substring(3));
                    if (!parsed.segments.isEmpty() && !parsed.speakers.isEmpty()) {
                        List<SpeakerMatcher.SpeakerProfile> profiles =
                                JournalStore.get(appContext).listSpeakerProfiles();
                        SpeakerMatcher.matchAndAssign(
                                parsed.speakers,
                                profiles,
                                appContext.getString(R.string.diar_speaker_default),
                                DiarizationModels.isAutoMatchEnabled(appContext));
                        List<AudioChunker.Chunk> diarChunks =
                                AudioChunker.splitByDiarization(pcm, parsed.segments);
                        if (!diarChunks.isEmpty()) {
                            chunks = diarChunks;
                            speakers = parsed.speakers;
                            speakersJson = SpeakerMatcher.encodeRecordingSpeakers(speakers);
                        }
                    }
                } else {
                    Log.w(TAG, "Diarization fallback to standard chunking: " + diarRaw);
                }
            }

            if (chunks == null) {
                chunks = AudioChunker.split(pcm);
            }
            int total = chunks.size();
            boolean forceTimestamps = total > 1 || !speakers.isEmpty();
            List<AudioChunker.Segment> segments = new ArrayList<>(total);

            main.post(() -> callback.onProgress(0, total, ""));

            for (int i = 0; i < total; i++) {
                // Yield cleanly between chunks when interactive keyboard/dialogue dictation is active.
                while (MicrophoneArbiter.isInteractiveDictationActive() && !handle.isCancelled()) {
                    try {
                        Thread.sleep(150L);
                    } catch (InterruptedException ignored) {
                        break;
                    }
                }
                if (handle.isCancelled()) {
                    main.post(callback::onCancelled);
                    return;
                }
                AudioChunker.Chunk chunk = chunks.get(i);
                float[] slice = Arrays.copyOfRange(pcm, chunk.startSample, chunk.endSample);

                String raw;
                if (model.streaming) {
                    File dir = StreamingSettings.modelDirectory(appContext);
                    if (runtimePath == null || dir == null || !dir.isDirectory()) {
                        main.post(() -> callback.onError(appContext.getString(R.string.recorder_error_no_model)));
                        return;
                    }
                    raw = transcribeStreamingChunkNative(
                            appContext, slice, dir.getAbsolutePath(), runtimePath);
                } else {
                    raw = transcribeOfflineChunkNative(
                            appContext, slice, model.fileName, languageTag == null ? "" : languageTag);
                }

                if (handle.isCancelled() || "CANCELLED".equals(raw)) {
                    main.post(callback::onCancelled);
                    return;
                }
                if (raw == null || raw.startsWith("ERR:")) {
                    String err = (raw != null && raw.length() > 4)
                            ? raw.substring(4)
                            : appContext.getString(R.string.recorder_error_transcribe);
                    main.post(() -> callback.onError(err));
                    return;
                }
                String chunkText = raw.startsWith("OK:") ? raw.substring(3).trim() : raw.trim();
                if (!chunkText.isEmpty()) {
                    String speakerLabel = "";
                    if (chunk.speakerIndex >= 0 && chunk.speakerIndex < speakers.size()) {
                        speakerLabel = speakers.get(chunk.speakerIndex).name;
                    }
                    segments.add(new AudioChunker.Segment(chunk.startMs(), chunkText, speakerLabel));
                }
                int done = i + 1;
                String partial = AudioChunker.formatSegments(segments, forceTimestamps);
                main.post(() -> callback.onProgress(done, total, partial));
            }

            String finalText = AudioChunker.formatSegments(segments, forceTimestamps);
            final String finalSpeakersJson = speakersJson;
            main.post(() -> callback.onCompleted(finalText, model.name, finalSpeakersJson));
        });

        return handle;
    }

    /**
     * Decodes any Android-supported audio container (M4A/AAC, WAV, OGG, MP3) to
     * 16 kHz mono float samples in [-1.0, 1.0].
     */
    static float[] decodeTo16kMono(File file) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0 || format == null) {
                throw new IOException("No audio track found in " + file.getName());
            }
            extractor.selectTrack(trackIndex);
            String mime = format.getString(MediaFormat.KEY_MIME);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : AudioChunker.SAMPLE_RATE;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            // Stream-resample directly to 16 kHz mono while decoding to keep peak memory bounded
            // (avoids buffering 44.1/48 kHz PCM and avoids allocating a duplicate resampled array).
            final int maxSamples = AudioImporter.isImportedFile(file)
                    ? (int) ((AudioImporter.MAX_IMPORT_TRANSCRIBE_MS / 1000L) * AudioChunker.SAMPLE_RATE)
                    : AudioChunker.SAMPLE_RATE * 60 * 120; // 2h safety cap for local recorder files
            final long decodeLimitMs = AudioImporter.isImportedFile(file)
                    ? AudioImporter.MAX_IMPORT_TRANSCRIBE_MS : Long.MAX_VALUE;
            FloatBufferList mono16k = new FloatBufferList();
            double resamplePos = 0.0;
            float prevSample = 0f;
            boolean hasPrevSample = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(10_000L);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long ptsUs = extractor.getSampleTime();
                                if (ptsUs > 0L && (ptsUs / 1000L) > decodeLimitMs) {
                                    throw new IOException("Imported audio exceeds 15-minute transcription limit");
                                }
                                codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10_000L);
                if (outIndex >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        ByteBuffer le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                        int ch = Math.max(1, channels);
                        int frames = (info.size / 2) / ch;
                        double step = (double) Math.max(1, sampleRate) / AudioChunker.SAMPLE_RATE;
                        for (int f = 0; f < frames; f++) {
                            float sample;
                            if (ch == 1) {
                                sample = le.getShort() / 32768f;
                            } else {
                                float sum = 0f;
                                for (int c = 0; c < ch; c++) {
                                    sum += le.getShort() / 32768f;
                                }
                                sample = sum / ch;
                            }
                            if (sampleRate == AudioChunker.SAMPLE_RATE) {
                                if (mono16k.size >= maxSamples) {
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                mono16k.add(sample);
                            } else if (!hasPrevSample) {
                                prevSample = sample;
                                hasPrevSample = true;
                                if (mono16k.size >= maxSamples) {
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                mono16k.add(sample);
                                resamplePos = step;
                            } else {
                                while (resamplePos <= 1.0) {
                                    float interp = (float) (prevSample + (sample - prevSample) * resamplePos);
                                    if (mono16k.size >= maxSamples) {
                                        throw new IOException("Audio exceeds bounded transcription memory limit");
                                    }
                                    mono16k.add(interp);
                                    resamplePos += step;
                                }
                                resamplePos -= 1.0;
                                prevSample = sample;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                }
            }

            return mono16k.toArray();
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                try {
                    codec.release();
                } catch (RuntimeException ignored) {
                }
            }
            extractor.release();
        }
    }

    private static final class FloatBufferList {
        private float[] data = new float[16_384];
        private int size = 0;

        void add(float v) {
            if (size == data.length) {
                data = Arrays.copyOf(data, data.length * 2);
            }
            data[size++] = v;
        }

        float[] toArray() {
            return Arrays.copyOf(data, size);
        }
    }

    /**
     * Decodes a specific {@code [startMs, endMs]} slice of an audio file to 16 kHz mono PCM
     * and extracts a 192-dim {@code CAM++} voiceprint on a background thread.
     */
    static void extractSpeakerEmbeddingAsync(
            Context context,
            File audioFile,
            long startMs,
            long endMs,
            EmbeddingCallback callback) {
        Context appContext = context.getApplicationContext();
        Handler main = new Handler(Looper.getMainLooper());
        EMBED_WORKER.execute(() -> {
            float[] result = new float[0];
            try {
                String runtimePath = StreamingSettings.runtimePath(appContext);
                File embFile = DiarizationModels.embFile(appContext);
                if (audioFile != null && audioFile.exists() && audioFile.length() > 0L
                        && runtimePath != null && embFile.exists() && embFile.length() > 0L) {
                    long clampedEnd = Math.min(Math.max(endMs, startMs + 1_500L), startMs + 20_000L);
                    float[] slice = decodeSliceTo16kMono(audioFile, Math.max(0L, startMs), clampedEnd);
                    if (slice.length >= AudioChunker.SAMPLE_RATE) {
                        String raw = extractSpeakerEmbeddingNative(
                                slice, embFile.getAbsolutePath(), runtimePath);
                        if (raw != null && raw.startsWith("OK:")) {
                            result = SpeakerMatcher.decodeEmbedding(raw.substring(3));
                        } else {
                            Log.w(TAG, "Single-segment embedding failed: " + raw);
                        }
                    }
                }
            } catch (Exception e) {
                Log.w(TAG, "Cannot extract single-segment speaker embedding", e);
            }
            final float[] finalResult = result;
            main.post(() -> {
                if (callback != null) {
                    callback.onResult(finalResult);
                }
            });
        });
    }

    /**
     * Seeks near {@code startMs} and decodes only the {@code [startMs, endMs]} window
     * to 16 kHz mono PCM so voiceprint extraction on long recordings completes in ~50-150 ms.
     */
    static float[] decodeSliceTo16kMono(File file, long startMs, long endMs) throws IOException {
        if (endMs <= startMs) return new float[0];
        long startUs = Math.max(0L, startMs) * 1000L;
        long endUs = endMs * 1000L;
        long seekUs = Math.max(0L, startUs - 400_000L);

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    trackIndex = i;
                    format = f;
                    break;
                }
            }
            if (trackIndex < 0 || format == null) {
                throw new IOException("No audio track found in " + file.getName());
            }
            extractor.selectTrack(trackIndex);
            extractor.seekTo(seekUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            String mime = format.getString(MediaFormat.KEY_MIME);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : AudioChunker.SAMPLE_RATE;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            FloatBufferList mono = new FloatBufferList();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(10_000L);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            long sampleTimeUs = extractor.getSampleTime();
                            if (sampleSize < 0 || sampleTimeUs > endUs + 300_000L) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                codec.queueInputBuffer(inIndex, 0, sampleSize, sampleTimeUs, 0);
                                extractor.advance();
                            }
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10_000L);
                if (outIndex >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                    if (outBuf != null && info.size > 0) {
                        long framePtsUs = info.presentationTimeUs;
                        int shorts = info.size / 2;
                        int frameCount = channels <= 1 ? shorts : shorts / channels;
                        long bufDurUs = sampleRate > 0 ? (frameCount * 1_000_000L) / sampleRate : 0L;
                        if (framePtsUs + bufDurUs >= startUs && framePtsUs <= endUs) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            ByteBuffer le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                            for (int f = 0; f < frameCount; f++) {
                                long samplePts = framePtsUs + (f * 1_000_000L) / Math.max(1, sampleRate);
                                float sampleVal;
                                if (channels <= 1) {
                                    sampleVal = le.getShort() / 32768f;
                                } else {
                                    float sum = 0f;
                                    for (int c = 0; c < channels; c++) {
                                        sum += le.getShort() / 32768f;
                                    }
                                    sampleVal = sum / channels;
                                }
                                if (samplePts >= startUs && samplePts <= endUs) {
                                    mono.add(sampleVal);
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                            || info.presentationTimeUs > endUs + 200_000L) {
                        outputDone = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                }
            }

            float[] raw = mono.toArray();
            if (sampleRate == AudioChunker.SAMPLE_RATE || raw.length == 0) {
                return raw;
            }
            return AudioChunker.resampleLinear(raw, sampleRate, AudioChunker.SAMPLE_RATE);
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                try {
                    codec.release();
                } catch (RuntimeException ignored) {
                }
            }
            extractor.release();
        }
    }

    private static native void resetCancelNative();
    private static native void cancelNative();
    private static native String transcribeOfflineChunkNative(
            Context context, float[] samples16k, String modelFile, String language);
    private static native String transcribeStreamingChunkNative(
            Context context, float[] samples16k, String directory, String library);
    static native String diarizeNative(
            float[] samples16k, String segModelPath, String embModelPath, String libraryPath, int numSpeakersHint);
    static native String extractSpeakerEmbeddingNative(
            float[] samples16k, String embModelPath, String libraryPath);
}
