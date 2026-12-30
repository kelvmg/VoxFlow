package dev.voxflow.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.os.Build;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Decodes locally recorded audio (M4A/AAC/WAV) to 16 kHz mono float PCM via
 * Android's built-in {@link MediaExtractor} and {@link MediaCodec}, splits long
 * audio on quiet pause boundaries via {@link AudioChunker}, and transcribes
 * each chunk on-device through VoxFlow's Rust JNI engines.
 *
 * <p>When diarization is disabled (or exceeds the heap memory budget), long
 * files are decoded and transcribed in bounded 3-minute streaming windows
 * (~11 MiB PCM peak regardless of recording duration). When diarization runs
 * on recordings longer than one window, the full PCM buffer and diarization
 * session cache are released before ASR starts, and segments are re-extracted
 * in a sequential second pass on the exact same sample-index timeline (~2 MiB
 * sliding window) with strict integrity verification.
 */
final class AudioTranscriber {
    private static final String TAG = "VoxFlowAudioTranscriber";

    /** 3 minutes @ 16 kHz mono (~11 MiB float PCM) per streaming decode window. */
    static final int STREAM_WINDOW_SAMPLES = 3 * 60 * AudioChunker.SAMPLE_RATE;
    /** Quiet-boundary search tail (10 s) at the end of each streaming window. */
    static final int WINDOW_TAIL_SEARCH_SAMPLES = 10 * AudioChunker.SAMPLE_RATE;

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

    interface CancelCheck {
        boolean isCancelled();
    }

    interface WindowConsumer {
        /**
         * Receives one bounded PCM window {@code samples[0..length]} starting
         * at {@code baseSampleOffset} in the full recording. Return {@code false}
         * to stop decoding early (cancelled or failed).
         */
        boolean onWindow(float[] samples, int length, long baseSampleOffset,
                         boolean isFinalWindow, long estimatedDurationUs) throws IOException;
    }

    static {
        try {
            System.loadLibrary("c++_shared");
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Failed to load c++_shared", e);
        }
        System.loadLibrary("voxflow");
        NativeMemoryTrimmer.markNativeLoaded();
    }

    interface Callback {
        default void onDiarizing() {}
        void onProgress(int doneChunks, int totalChunks, String partialTranscript);
        void onCompleted(String transcript, String modelName, String speakersJson);
        void onCancelled();
        void onError(String message);
    }

    static final class Handle {
        private static final AtomicLong NEXT_OP_ID = new AtomicLong(1L);
        final long opId = NEXT_OP_ID.getAndIncrement();
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final CountDownLatch workerDone = new CountDownLatch(1);

        void cancel() {
            cancelled.set(true);
            try {
                cancelJobNative(opId);
            } catch (Throwable t) {
                Log.w(TAG, "cancelJobNative failed", t);
            }
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        void markWorkerDone() {
            workerDone.countDown();
        }

        void awaitWorkerDone() throws InterruptedException {
            workerDone.await();
        }
    }

    /** Thrown when full-file diarization decoding exceeds the dynamic heap budget. */
    private static final class DiarizationBudgetExceededException extends IOException {
        DiarizationBudgetExceededException(String message) {
            super(message);
        }
    }

    private AudioTranscriber() {}

    static Handle transcribeFile(Context context, File audioFile,
                                 DialogueSettings.InstalledModel model,
                                 String languageTag, Callback callback) {
        return transcribeFile(context, audioFile, model, languageTag,
                DiarizationModels.shouldDiarize(context),
                DiarizationModels.getSpeakerCountHint(context),
                true,
                callback);
    }

    static Handle transcribeFile(Context context, File audioFile,
                                 DialogueSettings.InstalledModel model,
                                 String languageTag,
                                 boolean enableDiarization,
                                 int speakerCountHint,
                                 Callback callback) {
        return transcribeFile(context, audioFile, model, languageTag,
                enableDiarization, speakerCountHint, true, callback);
    }

    static Handle transcribeFile(Context context, File audioFile,
                                 DialogueSettings.InstalledModel model,
                                 String languageTag,
                                 boolean enableDiarization,
                                 int speakerCountHint,
                                 boolean dispatchOnMainThread,
                                 Callback callback) {
        Handle handle = new Handle();
        Context appContext = context.getApplicationContext();
        Handler main = dispatchOnMainThread ? new Handler(Looper.getMainLooper()) : null;
        AtomicBoolean terminalDelivered = new AtomicBoolean(false);

        Runnable deliverCancelled = () ->
                deliverTerminal(main, terminalDelivered, callback::onCancelled);
        java.util.function.Consumer<String> deliverError = msg -> {
            String safe = (msg == null || msg.isEmpty())
                    ? appContext.getString(R.string.recorder_error_transcribe) : msg;
            deliverTerminal(main, terminalDelivered, () -> callback.onError(safe));
        };

        WORKER.execute(() -> VoxFlowJobQueue.runWithGuaranteedDone(
                () -> {
                    try {
                        beginJobNative(handle.opId);
                if (handle.isCancelled()) {
                    deliverCancelled.run();
                    return;
                }
                if (audioFile == null || !audioFile.exists() || audioFile.length() == 0L) {
                    deliverError.accept(appContext.getString(R.string.recorder_error_no_audio));
                    return;
                }
                if (AudioImporter.isImportedFile(audioFile)
                        && audioFile.length() > AudioImporter.MAX_IMPORT_TRANSCRIBE_BYTES) {
                    deliverError.accept(appContext.getString(R.string.recorder_import_limit_note));
                    return;
                }
                if (model == null) {
                    deliverError.accept(appContext.getString(R.string.recorder_error_no_model));
                    return;
                }

                String runtimePath = StreamingSettings.runtimePath(appContext);
                if (model.streaming) {
                    File dir = StreamingSettings.modelDirectory(appContext);
                    if (runtimePath == null || dir == null || !dir.isDirectory()) {
                        deliverError.accept(appContext.getString(R.string.recorder_error_no_model));
                        return;
                    }
                }

                boolean canDiarize = enableDiarization
                        && DiarizationModels.isInstalled(appContext)
                        && runtimePath != null;
                int diarMaxSamples = 0;

                if (canDiarize) {
                    long durationUs = probeDurationUs(audioFile);
                    Runtime rt = Runtime.getRuntime();
                    long usedHeap = rt.totalMemory() - rt.freeMemory();
                    diarMaxSamples = AudioChunker.maxDiarizationSamplesForHeap(rt.maxMemory(), usedHeap);
                    if (!AudioChunker.hasDiarizationMemoryBudget(durationUs, rt.maxMemory(), usedHeap)) {
                        Log.w(TAG, "Recording duration exceeds in-memory diarization budget; using windowed ASR");
                        canDiarize = false;
                    }
                }

                if (!canDiarize) {
                    transcribeWindowed(appContext, audioFile, model, languageTag, runtimePath,
                            handle, main, callback, terminalDelivered, deliverCancelled, deliverError);
                    return;
                }

                // Diarization requires full-file clustering. Enforce the computed heap
                // sample cap during decoding so unknown or understated container durations
                // still fall back cleanly to windowed ASR instead of allocating 439 MiB.
                float[] pcm;
                try {
                    pcm = decodeTo16kMono(audioFile, handle::isCancelled, diarMaxSamples);
                } catch (DiarizationBudgetExceededException budgetEx) {
                    Log.w(TAG, "Full audio exceeded diarization heap budget during decode; falling back to windowed ASR");
                    NativeMemoryTrimmer.trimForOomRecovery();
                    transcribeWindowed(appContext, audioFile, model, languageTag, runtimePath,
                            handle, main, callback, terminalDelivered, deliverCancelled, deliverError);
                    return;
                } catch (OutOfMemoryError oom) {
                    Log.w(TAG, "OOM while decoding full audio for diarization; falling back to windowed ASR", oom);
                    NativeMemoryTrimmer.trimForOomRecovery();
                    transcribeWindowed(appContext, audioFile, model, languageTag, runtimePath,
                            handle, main, callback, terminalDelivered, deliverCancelled, deliverError);
                    return;
                } catch (IOException e) {
                    Log.e(TAG, "Failed to decode audio file", e);
                    deliverError.accept(appContext.getString(R.string.recorder_error_decode));
                    return;
                }

                if (handle.isCancelled()) {
                    deliverCancelled.run();
                    return;
                }
                if (pcm.length == 0) {
                    deliverTerminal(main, terminalDelivered, () -> callback.onCompleted("", model.name, ""));
                    return;
                }

                List<AudioChunker.Chunk> chunks = null;
                List<SpeakerMatcher.RecordingSpeaker> speakers = new ArrayList<>();
                String speakersJson = "";

                dispatchCallback(main, callback::onDiarizing);
                String diarRaw = null;
                try {
                    diarRaw = diarizeNative(
                            pcm,
                            DiarizationModels.segFile(appContext).getAbsolutePath(),
                            DiarizationModels.embFile(appContext).getAbsolutePath(),
                            runtimePath,
                            speakerCountHint);
                } catch (OutOfMemoryError oom) {
                    Log.w(TAG, "OOM during diarization; falling back to windowed ASR", oom);
                    pcm = null;
                    NativeMemoryTrimmer.trimForOomRecovery();
                    transcribeWindowed(appContext, audioFile, model, languageTag, runtimePath,
                            handle, main, callback, terminalDelivered, deliverCancelled, deliverError);
                    return;
                } finally {
                    // Release pyannote+CAM++ sessions before loading heavy ASR weights.
                    try {
                        releaseDiarizationCacheNative();
                    } catch (Throwable ignored) {
                    }
                }

                if (handle.isCancelled() || "CANCELLED".equals(diarRaw)) {
                    deliverCancelled.run();
                    return;
                }
                if (diarRaw != null && diarRaw.startsWith("ERR:OOM:")) {
                    Log.w(TAG, "Native OOM during diarization; falling back to windowed ASR: " + diarRaw);
                    pcm = null;
                    NativeMemoryTrimmer.trimForOomRecovery();
                    transcribeWindowed(appContext, audioFile, model, languageTag, runtimePath,
                            handle, main, callback, terminalDelivered, deliverCancelled, deliverError);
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

                if (chunks == null) {
                    if (pcm.length > STREAM_WINDOW_SAMPLES) {
                        pcm = null;
                        transcribeWindowed(appContext, audioFile, model, languageTag, runtimePath,
                                handle, main, callback, terminalDelivered, deliverCancelled, deliverError);
                        return;
                    }
                    chunks = AudioChunker.split(pcm);
                }

                int total = chunks.size();
                boolean forceTimestamps = total > 1 || !speakers.isEmpty();
                List<AudioChunker.Segment> segments = new ArrayList<>(total);
                dispatchCallback(main, () -> callback.onProgress(0, total, ""));

                // For recordings longer than one window (>3 min), free the full PCM buffer
                // before loading ASR weights and re-extract chunks sequentially on the exact
                // same 16 kHz sample-index timeline (~2 MiB sliding buffer).
                if (pcm.length > STREAM_WINDOW_SAMPLES) {
                    pcm = null;
                    final List<SpeakerMatcher.RecordingSpeaker> finalSpeakers = speakers;
                    boolean ok = transcribeDiarizedSequentialPass(
                            appContext, audioFile, chunks, finalSpeakers, total, forceTimestamps,
                            segments, model, languageTag, runtimePath,
                            handle, main, callback, deliverCancelled, deliverError);
                    if (!ok || terminalDelivered.get()) {
                        return;
                    }
                } else {
                    for (int i = 0; i < total; i++) {
                        if (!yieldForInteractiveDictation(handle)) {
                            deliverCancelled.run();
                            return;
                        }
                        AudioChunker.Chunk chunk = chunks.get(i);
                        float[] slice = Arrays.copyOfRange(pcm, chunk.startSample, chunk.endSample);
                        if (!transcribeAndAppendChunk(
                                appContext, slice, chunk, i, total, forceTimestamps,
                                speakers, segments, model, languageTag, runtimePath,
                                handle, main, callback, deliverCancelled, deliverError)) {
                            return;
                        }
                    }
                }

                String finalText = AudioChunker.formatSegments(segments, forceTimestamps);
                final String finalSpeakersJson = speakersJson;
                deliverTerminal(main, terminalDelivered,
                        () -> callback.onCompleted(finalText, model.name, finalSpeakersJson));
                    } catch (Throwable t) {
                        Log.e(TAG, "Unexpected error during audio transcription", t);
                        deliverError.accept(appContext.getString(R.string.recorder_error_transcribe));
                    }
                },
                () -> {
                    try {
                        endJobNative(handle.opId);
                    } catch (Throwable ignored) {
                    }
                    if (!terminalDelivered.get()) {
                        deliverError.accept(appContext.getString(R.string.recorder_error_transcribe));
                    }
                },
                handle::markWorkerDone));

        return handle;
    }

    private static void dispatchCallback(Handler main, Runnable action) {
        Runnable safe = () -> {
            try {
                action.run();
            } catch (Throwable t) {
                Log.e(TAG, "AudioTranscriber callback threw", t);
            }
        };
        if (main == null) {
            safe.run();
        } else {
            try {
                main.post(safe);
            } catch (Throwable t) {
                Log.e(TAG, "Failed to post AudioTranscriber callback", t);
            }
        }
    }

    private static void deliverTerminal(Handler main, AtomicBoolean terminalDelivered, Runnable action) {
        if (!terminalDelivered.compareAndSet(false, true)) return;
        Runnable safe = () -> {
            try {
                action.run();
            } catch (Throwable t) {
                Log.e(TAG, "AudioTranscriber terminal callback threw", t);
            }
        };
        if (main == null) {
            safe.run();
            return;
        }
        try {
            if (!main.post(safe)) {
                terminalDelivered.set(false);
                Log.w(TAG, "Handler.post rejected terminal callback");
            }
        } catch (Throwable t) {
            terminalDelivered.set(false);
            Log.e(TAG, "Handler.post threw for terminal callback", t);
        }
    }

    private static boolean transcribeDiarizedSequentialPass(
            Context appContext,
            File audioFile,
            List<AudioChunker.Chunk> chunks,
            List<SpeakerMatcher.RecordingSpeaker> speakers,
            int total,
            boolean forceTimestamps,
            List<AudioChunker.Segment> segments,
            DialogueSettings.InstalledModel model,
            String languageTag,
            String runtimePath,
            Handle handle,
            Handler main,
            Callback callback,
            Runnable deliverCancelled,
            java.util.function.Consumer<String> deliverError) {
        AudioChunker.SlidingChunkExtractor extractor = new AudioChunker.SlidingChunkExtractor(
                chunks,
                (index, chunk, slice) -> {
                    if (!yieldForInteractiveDictation(handle)) {
                        deliverCancelled.run();
                        return false;
                    }
                    return transcribeAndAppendChunk(
                            appContext, slice, chunk, index, total, forceTimestamps,
                            speakers, segments, model, languageTag, runtimePath,
                            handle, main, callback, deliverCancelled, deliverError);
                });
        try {
            boolean streamOk = decodeSequential16k(audioFile, extractor, handle::isCancelled);
            if (handle.isCancelled()) {
                deliverCancelled.run();
                return false;
            }
            if (!streamOk) {
                if (extractor.hasIntegrityFailure()) {
                    Log.e(TAG, "Indexed second-pass decode timeline mismatch");
                    deliverError.accept(appContext.getString(R.string.recorder_error_decode));
                }
                return false;
            }
            if (!extractor.finish()) {
                if (extractor.hasIntegrityFailure()) {
                    Log.e(TAG, "Indexed second-pass decode ended with incomplete chunks");
                    deliverError.accept(appContext.getString(R.string.recorder_error_decode));
                }
                return false;
            }
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to re-decode diarized recording sequentially", e);
            deliverError.accept(appContext.getString(R.string.recorder_error_decode));
            return false;
        }
    }

    private static boolean transcribeAndAppendChunk(
            Context appContext,
            float[] slice,
            AudioChunker.Chunk chunk,
            int chunkIndex,
            int total,
            boolean forceTimestamps,
            List<SpeakerMatcher.RecordingSpeaker> speakers,
            List<AudioChunker.Segment> segments,
            DialogueSettings.InstalledModel model,
            String languageTag,
            String runtimePath,
            Handle handle,
            Handler main,
            Callback callback,
            Runnable deliverCancelled,
            java.util.function.Consumer<String> deliverError) {
        String raw = runChunkNative(appContext, slice, model, languageTag, runtimePath);
        if (handle.isCancelled() || "CANCELLED".equals(raw)) {
            deliverCancelled.run();
            return false;
        }
        if (raw == null || raw.startsWith("ERR:")) {
            String err = (raw != null && raw.length() > 4)
                    ? raw.substring(4)
                    : appContext.getString(R.string.recorder_error_transcribe);
            deliverError.accept(err);
            return false;
        }
        String chunkText = raw.startsWith("OK:") ? raw.substring(3).trim() : raw.trim();
        if (!chunkText.isEmpty()) {
            String speakerLabel = "";
            if (chunk.speakerIndex >= 0 && chunk.speakerIndex < speakers.size()) {
                speakerLabel = speakers.get(chunk.speakerIndex).name;
            }
            segments.add(new AudioChunker.Segment(chunk.startMs(), chunkText, speakerLabel));
        }
        int done = chunkIndex + 1;
        String partial = AudioChunker.formatSegments(segments, forceTimestamps);
        dispatchCallback(main, () -> callback.onProgress(done, total, partial));
        return true;
    }

    private static void transcribeWindowed(
            Context appContext,
            File audioFile,
            DialogueSettings.InstalledModel model,
            String languageTag,
            String runtimePath,
            Handle handle,
            Handler main,
            Callback callback,
            AtomicBoolean terminalDelivered,
            Runnable deliverCancelled,
            java.util.function.Consumer<String> deliverError) {
        List<AudioChunker.Segment> segments = new ArrayList<>();
        int[] doneChunks = {0};
        boolean[] forceTimestamps = {false};
        boolean[] progressInitialized = {false};

        boolean completedDecode;
        try {
            completedDecode = decodeWindows(audioFile, (window, length, baseOffset, isFinal, durationUs) -> {
                if (handle.isCancelled()) {
                    deliverCancelled.run();
                    return false;
                }
                if (!progressInitialized[0]) {
                    progressInitialized[0] = true;
                    int estTotal = AudioChunker.estimateChunkCount(durationUs);
                    forceTimestamps[0] = !isFinal || durationUs > AudioChunker.MAX_CHUNK_SEC * 1_000_000L;
                    dispatchCallback(main, () -> callback.onProgress(0, estTotal, ""));
                }

                List<AudioChunker.Chunk> chunks = AudioChunker.splitPrefix(window, length, baseOffset);
                if (!isFinal || chunks.size() > 1 || doneChunks[0] > 0) {
                    forceTimestamps[0] = true;
                }
                for (int i = 0; i < chunks.size(); i++) {
                    if (!yieldForInteractiveDictation(handle)) {
                        deliverCancelled.run();
                        return false;
                    }
                    AudioChunker.Chunk chunk = chunks.get(i);
                    float[] slice = Arrays.copyOfRange(window, chunk.startSample, chunk.endSample);
                    String raw = runChunkNative(appContext, slice, model, languageTag, runtimePath);
                    if (handle.isCancelled() || "CANCELLED".equals(raw)) {
                        deliverCancelled.run();
                        return false;
                    }
                    if (raw == null || raw.startsWith("ERR:")) {
                        String err = (raw != null && raw.length() > 4)
                                ? raw.substring(4)
                                : appContext.getString(R.string.recorder_error_transcribe);
                        deliverError.accept(err);
                        return false;
                    }
                    String chunkText = raw.startsWith("OK:") ? raw.substring(3).trim() : raw.trim();
                    if (!chunkText.isEmpty()) {
                        segments.add(new AudioChunker.Segment(chunk.startMs(), chunkText, ""));
                    }
                    doneChunks[0]++;
                    int remainingInWindow = chunks.size() - (i + 1);
                    int displayTotal = isFinal
                            ? (doneChunks[0] + remainingInWindow)
                            : Math.max(AudioChunker.estimateChunkCount(durationUs),
                                    doneChunks[0] + remainingInWindow + 1);
                    int doneSnapshot = doneChunks[0];
                    String partial = AudioChunker.formatSegments(segments, forceTimestamps[0]);
                    dispatchCallback(main, () -> callback.onProgress(doneSnapshot, displayTotal, partial));
                }
                return true;
            }, handle::isCancelled);
        } catch (IOException e) {
            Log.e(TAG, "Failed to decode audio file in streaming windows", e);
            deliverError.accept(appContext.getString(R.string.recorder_error_decode));
            return;
        }

        if (handle.isCancelled()) {
            deliverCancelled.run();
            return;
        }
        if (!completedDecode || terminalDelivered.get()) {
            return;
        }
        String finalText = AudioChunker.formatSegments(segments, forceTimestamps[0]);
        deliverTerminal(main, terminalDelivered, () -> callback.onCompleted(finalText, model.name, ""));
    }

    private static boolean yieldForInteractiveDictation(Handle handle) {
        while (MicrophoneArbiter.isInteractiveDictationActive() && !handle.isCancelled()) {
            try {
                Thread.sleep(150L);
            } catch (InterruptedException ignored) {
                break;
            }
        }
        return !handle.isCancelled();
    }

    private static String runChunkNative(Context appContext, float[] slice,
                                         DialogueSettings.InstalledModel model,
                                         String languageTag, String runtimePath) {
        if (model.streaming) {
            File dir = StreamingSettings.modelDirectory(appContext);
            if (runtimePath == null || dir == null || !dir.isDirectory()) {
                return "ERR:" + appContext.getString(R.string.recorder_error_no_model);
            }
            return transcribeStreamingChunkNative(appContext, slice, dir.getAbsolutePath(), runtimePath);
        }
        return transcribeOfflineChunkNative(
                appContext, slice, model.fileName, languageTag == null ? "" : languageTag);
    }

    private static long probeDurationUs(File file) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(file.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    return f.containsKey(MediaFormat.KEY_DURATION) ? f.getLong(MediaFormat.KEY_DURATION) : -1L;
                }
            }
        } catch (Exception ignored) {
        } finally {
            extractor.release();
        }
        return -1L;
    }

    private static int readPcmEncoding(MediaFormat format) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
                && format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            return format.getInteger(MediaFormat.KEY_PCM_ENCODING);
        }
        return AudioFormat.ENCODING_PCM_16BIT;
    }

    private static int bytesPerSampleForEncoding(int pcmEncoding) throws IOException {
        if (pcmEncoding == AudioFormat.ENCODING_PCM_16BIT) {
            return 2;
        }
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            return 4;
        }
        throw new IOException("Unsupported decoded PCM encoding: " + pcmEncoding);
    }

    private static float readMonoFrame(ByteBuffer le, int channels, int pcmEncoding) {
        if (channels <= 1) {
            return pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT
                    ? clampUnit(le.getFloat())
                    : le.getShort() / 32768f;
        }
        float sum = 0f;
        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            for (int c = 0; c < channels; c++) {
                sum += clampUnit(le.getFloat());
            }
        } else {
            for (int c = 0; c < channels; c++) {
                sum += le.getShort() / 32768f;
            }
        }
        return sum / channels;
    }

    private static float clampUnit(float v) {
        if (!Float.isFinite(v)) return 0f;
        return Math.max(-1.0f, Math.min(1.0f, v));
    }

    /**
     * Single-pass sequential 16 kHz mono decoder feeding samples into a
     * {@link AudioChunker.SlidingChunkExtractor}. Uses the exact same decoding
     * and resampling pipeline as {@link #decodeTo16kMono(File, CancelCheck)}.
     */
    static boolean decodeSequential16k(File file,
                                       AudioChunker.SlidingChunkExtractor extractor,
                                       CancelCheck cancelCheck) throws IOException {
        MediaExtractor mediaExtractor = new MediaExtractor();
        MediaCodec codec = null;
        try {
            mediaExtractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < mediaExtractor.getTrackCount(); i++) {
                MediaFormat f = mediaExtractor.getTrackFormat(i);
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
            mediaExtractor.selectTrack(trackIndex);
            String mime = format.getString(MediaFormat.KEY_MIME);
            int sampleRate = format.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                    ? format.getInteger(MediaFormat.KEY_SAMPLE_RATE) : AudioChunker.SAMPLE_RATE;
            int channels = format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)
                    ? format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int pcmEncoding = readPcmEncoding(format);

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            final int maxSamples = AudioImporter.isImportedFile(file)
                    ? (int) ((AudioImporter.MAX_IMPORT_TRANSCRIBE_MS / 1000L) * AudioChunker.SAMPLE_RATE)
                    : AudioChunker.SAMPLE_RATE * 60 * 120;
            final long decodeLimitMs = AudioImporter.isImportedFile(file)
                    ? AudioImporter.MAX_IMPORT_TRANSCRIBE_MS : Long.MAX_VALUE;

            int globalPos = 0;
            double resamplePos = 0.0;
            float prevSample = 0f;
            boolean hasPrevSample = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone && !extractor.isDone()) {
                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    return false;
                }
                if (!inputDone) {
                    int inIndex = codec.dequeueInputBuffer(10_000L);
                    if (inIndex >= 0) {
                        ByteBuffer inBuf = codec.getInputBuffer(inIndex);
                        if (inBuf != null) {
                            int sampleSize = mediaExtractor.readSampleData(inBuf, 0);
                            if (sampleSize < 0) {
                                codec.queueInputBuffer(inIndex, 0, 0, 0L,
                                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                long ptsUs = mediaExtractor.getSampleTime();
                                if (ptsUs > 0L && (ptsUs / 1000L) > decodeLimitMs) {
                                    throw new IOException("Imported audio exceeds 15-minute transcription limit");
                                }
                                codec.queueInputBuffer(inIndex, 0, sampleSize, ptsUs, 0);
                                mediaExtractor.advance();
                            }
                        }
                    }
                }

                int outIndex = codec.dequeueOutputBuffer(info, 10_000L);
                if (outIndex >= 0) {
                    ByteBuffer outBuf = codec.getOutputBuffer(outIndex);
                    boolean stoppedEarly = false;
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        ByteBuffer le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                        int ch = Math.max(1, channels);
                        int bps = bytesPerSampleForEncoding(pcmEncoding);
                        int frames = (info.size / bps) / ch;
                        double step = (double) Math.max(1, sampleRate) / AudioChunker.SAMPLE_RATE;
                        for (int f = 0; f < frames; f++) {
                            float sample = readMonoFrame(le, ch, pcmEncoding);
                            if (sampleRate == AudioChunker.SAMPLE_RATE) {
                                if (globalPos >= maxSamples) {
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                if (!extractor.pushSample(globalPos++, sample)) {
                                    stoppedEarly = true;
                                    break;
                                }
                            } else if (!hasPrevSample) {
                                prevSample = sample;
                                hasPrevSample = true;
                                if (globalPos >= maxSamples) {
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                if (!extractor.pushSample(globalPos++, sample)) {
                                    stoppedEarly = true;
                                    break;
                                }
                                resamplePos = step;
                            } else {
                                while (resamplePos <= 1.0) {
                                    float interp = (float) (prevSample + (sample - prevSample) * resamplePos);
                                    if (globalPos >= maxSamples) {
                                        throw new IOException("Audio exceeds bounded transcription memory limit");
                                    }
                                    if (!extractor.pushSample(globalPos++, interp)) {
                                        stoppedEarly = true;
                                        break;
                                    }
                                    resamplePos += step;
                                }
                                if (stoppedEarly) break;
                                resamplePos -= 1.0;
                                prevSample = sample;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if (stoppedEarly) {
                        return extractor.isDone() && !extractor.hasIntegrityFailure() && !extractor.wasStoppedEarly();
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    int newRate = outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    if (newRate != sampleRate) {
                        sampleRate = newRate;
                        hasPrevSample = false;
                        resamplePos = 0.0;
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    pcmEncoding = readPcmEncoding(outFmt);
                }
            }
            return !extractor.hasIntegrityFailure() && !extractor.wasStoppedEarly();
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
            mediaExtractor.release();
        }
    }

    /**
     * Single-pass streaming decoder that resamples to 16 kHz mono on the fly
     * and flushes bounded {@link #STREAM_WINDOW_SAMPLES} windows cut on quiet
     * pause boundaries. Peak PCM allocation is bounded to one window (~11 MiB).
     */
    static boolean decodeWindows(File file, WindowConsumer consumer, CancelCheck cancelCheck)
            throws IOException {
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
            int pcmEncoding = readPcmEncoding(format);
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                    ? format.getLong(MediaFormat.KEY_DURATION) : -1L;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            final int maxSamples = AudioImporter.isImportedFile(file)
                    ? (int) ((AudioImporter.MAX_IMPORT_TRANSCRIBE_MS / 1000L) * AudioChunker.SAMPLE_RATE)
                    : AudioChunker.SAMPLE_RATE * 60 * 120; // 2h safety cap for local recorder files
            final long decodeLimitMs = AudioImporter.isImportedFile(file)
                    ? AudioImporter.MAX_IMPORT_TRANSCRIBE_MS : Long.MAX_VALUE;
            if (decodeLimitMs < Long.MAX_VALUE && durationUs > 0L && (durationUs / 1000L) > decodeLimitMs) {
                throw new IOException("Imported audio exceeds 15-minute transcription limit");
            }

            float[] window = new float[STREAM_WINDOW_SAMPLES + 4096];
            int winLen = 0;
            long emittedOffset = 0L;

            double resamplePos = 0.0;
            float prevSample = 0f;
            boolean hasPrevSample = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    return false;
                }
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
                    boolean stoppedEarly = false;
                    if (outBuf != null && info.size > 0) {
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        ByteBuffer le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                        int ch = Math.max(1, channels);
                        int bps = bytesPerSampleForEncoding(pcmEncoding);
                        int frames = (info.size / bps) / ch;
                        double step = (double) Math.max(1, sampleRate) / AudioChunker.SAMPLE_RATE;
                        for (int f = 0; f < frames; f++) {
                            float sample = readMonoFrame(le, ch, pcmEncoding);
                            if (sampleRate == AudioChunker.SAMPLE_RATE) {
                                if (emittedOffset + winLen >= maxSamples) {
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                window[winLen++] = sample;
                                if (winLen >= STREAM_WINDOW_SAMPLES) {
                                    int cut = AudioChunker.findQuietBoundary(
                                            window, winLen, WINDOW_TAIL_SEARCH_SAMPLES);
                                    if (cut <= 0) cut = winLen;
                                    if (!consumer.onWindow(window, cut, emittedOffset, false, durationUs)) {
                                        stoppedEarly = true;
                                        break;
                                    }
                                    int tail = winLen - cut;
                                    if (tail > 0) {
                                        System.arraycopy(window, cut, window, 0, tail);
                                    }
                                    winLen = tail;
                                    emittedOffset += cut;
                                }
                            } else if (!hasPrevSample) {
                                prevSample = sample;
                                hasPrevSample = true;
                                if (emittedOffset + winLen >= maxSamples) {
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                window[winLen++] = sample;
                                resamplePos = step;
                            } else {
                                while (resamplePos <= 1.0) {
                                    float interp = (float) (prevSample + (sample - prevSample) * resamplePos);
                                    if (emittedOffset + winLen >= maxSamples) {
                                        throw new IOException("Audio exceeds bounded transcription memory limit");
                                    }
                                    window[winLen++] = interp;
                                    resamplePos += step;
                                    if (winLen >= STREAM_WINDOW_SAMPLES) {
                                        int cut = AudioChunker.findQuietBoundary(
                                                window, winLen, WINDOW_TAIL_SEARCH_SAMPLES);
                                        if (cut <= 0) cut = winLen;
                                        if (!consumer.onWindow(window, cut, emittedOffset, false, durationUs)) {
                                            stoppedEarly = true;
                                            break;
                                        }
                                        int tail = winLen - cut;
                                        if (tail > 0) {
                                            System.arraycopy(window, cut, window, 0, tail);
                                        }
                                        winLen = tail;
                                        emittedOffset += cut;
                                    }
                                }
                                if (stoppedEarly) break;
                                resamplePos -= 1.0;
                                prevSample = sample;
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if (stoppedEarly) {
                        return false;
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputDone = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = codec.getOutputFormat();
                    int newRate = outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    if (newRate != sampleRate) {
                        sampleRate = newRate;
                        hasPrevSample = false;
                        resamplePos = 0.0;
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    pcmEncoding = readPcmEncoding(outFmt);
                }
            }

            if (cancelCheck != null && cancelCheck.isCancelled()) {
                return false;
            }
            if (winLen > 0) {
                return consumer.onWindow(window, winLen, emittedOffset, true, durationUs);
            }
            return true;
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

    /**
     * Decodes any Android-supported audio container (M4A/AAC, WAV, OGG, MP3) to
     * 16 kHz mono float samples in [-1.0, 1.0] (used when full-file diarization
     * needs global speaker clustering).
     */
    static float[] decodeTo16kMono(File file) throws IOException {
        return decodeTo16kMono(file, null, 0);
    }

    static float[] decodeTo16kMono(File file, CancelCheck cancelCheck) throws IOException {
        return decodeTo16kMono(file, cancelCheck, 0);
    }

    static float[] decodeTo16kMono(File file, CancelCheck cancelCheck, int diarizationMaxSamples)
            throws IOException {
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
            int pcmEncoding = readPcmEncoding(format);
            long durationUs = format.containsKey(MediaFormat.KEY_DURATION)
                    ? format.getLong(MediaFormat.KEY_DURATION) : -1L;

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            final int baseMaxSamples = AudioImporter.isImportedFile(file)
                    ? (int) ((AudioImporter.MAX_IMPORT_TRANSCRIBE_MS / 1000L) * AudioChunker.SAMPLE_RATE)
                    : AudioChunker.SAMPLE_RATE * 60 * 120; // 2h safety cap for local recorder files
            final boolean budgetCapped = diarizationMaxSamples > 0 && diarizationMaxSamples < baseMaxSamples;
            final int maxSamples = budgetCapped ? diarizationMaxSamples : baseMaxSamples;
            final long decodeLimitMs = AudioImporter.isImportedFile(file)
                    ? AudioImporter.MAX_IMPORT_TRANSCRIBE_MS : Long.MAX_VALUE;
            if (decodeLimitMs < Long.MAX_VALUE && durationUs > 0L && (durationUs / 1000L) > decodeLimitMs) {
                throw new IOException("Imported audio exceeds 15-minute transcription limit");
            }
            int initialCapacity = AudioChunker.computeInitialCapacity(durationUs, maxSamples);
            AudioChunker.BoundedFloatBuffer mono16k =
                    new AudioChunker.BoundedFloatBuffer(initialCapacity, maxSamples);
            double resamplePos = 0.0;
            float prevSample = 0f;
            boolean hasPrevSample = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    return new float[0];
                }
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
                        int bps = bytesPerSampleForEncoding(pcmEncoding);
                        int frames = (info.size / bps) / ch;
                        double step = (double) Math.max(1, sampleRate) / AudioChunker.SAMPLE_RATE;
                        for (int f = 0; f < frames; f++) {
                            float sample = readMonoFrame(le, ch, pcmEncoding);
                            if (sampleRate == AudioChunker.SAMPLE_RATE) {
                                if (!mono16k.add(sample)) {
                                    if (budgetCapped) {
                                        throw new DiarizationBudgetExceededException(
                                                "Diarization PCM exceeded heap sample cap");
                                    }
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                            } else if (!hasPrevSample) {
                                prevSample = sample;
                                hasPrevSample = true;
                                if (!mono16k.add(sample)) {
                                    if (budgetCapped) {
                                        throw new DiarizationBudgetExceededException(
                                                "Diarization PCM exceeded heap sample cap");
                                    }
                                    throw new IOException("Audio exceeds bounded transcription memory limit");
                                }
                                resamplePos = step;
                            } else {
                                while (resamplePos <= 1.0) {
                                    float interp = (float) (prevSample + (sample - prevSample) * resamplePos);
                                    if (!mono16k.add(interp)) {
                                        if (budgetCapped) {
                                            throw new DiarizationBudgetExceededException(
                                                    "Diarization PCM exceeded heap sample cap");
                                        }
                                        throw new IOException("Audio exceeds bounded transcription memory limit");
                                    }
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
                    int newRate = outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    if (newRate != sampleRate) {
                        sampleRate = newRate;
                        hasPrevSample = false;
                        resamplePos = 0.0;
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    pcmEncoding = readPcmEncoding(outFmt);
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
                    float[] slice = decodeSliceTo16kMono(audioFile, Math.max(0L, startMs), clampedEnd, null);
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
            } catch (Throwable t) {
                Log.w(TAG, "Cannot extract single-segment speaker embedding", t);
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
     * to 16 kHz mono PCM (resampling on the fly) so voiceprint extraction on long
     * recordings completes in ~50-150 ms.
     */
    static float[] decodeSliceTo16kMono(File file, long startMs, long endMs) throws IOException {
        return decodeSliceTo16kMono(file, startMs, endMs, null);
    }

    static float[] decodeSliceTo16kMono(File file, long startMs, long endMs,
                                        CancelCheck cancelCheck) throws IOException {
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
            int pcmEncoding = readPcmEncoding(format);

            codec = MediaCodec.createDecoderByType(mime);
            codec.configure(format, null, null, 0);
            codec.start();

            int maxSlice16k = (int) Math.min(
                    Integer.MAX_VALUE / 4,
                    Math.max(AudioChunker.SAMPLE_RATE,
                            ((endMs - startMs + 2000L) * AudioChunker.SAMPLE_RATE) / 1000L));
            AudioChunker.BoundedFloatBuffer mono16k = new AudioChunker.BoundedFloatBuffer(
                    Math.min(maxSlice16k, 65_536), maxSlice16k);
            double resamplePos = 0.0;
            float prevSample = 0f;
            boolean hasPrevSample = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean outputDone = false;

            while (!outputDone) {
                if (cancelCheck != null && cancelCheck.isCancelled()) {
                    return new float[0];
                }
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
                        int ch = Math.max(1, channels);
                        int bps = bytesPerSampleForEncoding(pcmEncoding);
                        int frameCount = (info.size / bps) / ch;
                        long bufDurUs = sampleRate > 0 ? (frameCount * 1_000_000L) / sampleRate : 0L;
                        if (framePtsUs + bufDurUs >= startUs && framePtsUs <= endUs) {
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            ByteBuffer le = outBuf.slice().order(ByteOrder.LITTLE_ENDIAN);
                            double step = (double) Math.max(1, sampleRate) / AudioChunker.SAMPLE_RATE;
                            for (int f = 0; f < frameCount; f++) {
                                long samplePts = framePtsUs + (f * 1_000_000L) / Math.max(1, sampleRate);
                                float sampleVal = readMonoFrame(le, ch, pcmEncoding);
                                if (samplePts >= startUs && samplePts <= endUs) {
                                    if (sampleRate == AudioChunker.SAMPLE_RATE) {
                                        if (!mono16k.add(sampleVal)) break;
                                    } else if (!hasPrevSample) {
                                        prevSample = sampleVal;
                                        hasPrevSample = true;
                                        if (!mono16k.add(sampleVal)) break;
                                        resamplePos = step;
                                    } else {
                                        boolean full = false;
                                        while (resamplePos <= 1.0) {
                                            float interp = (float) (prevSample + (sampleVal - prevSample) * resamplePos);
                                            if (!mono16k.add(interp)) {
                                                full = true;
                                                break;
                                            }
                                            resamplePos += step;
                                        }
                                        if (full) break;
                                        resamplePos -= 1.0;
                                        prevSample = sampleVal;
                                    }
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
                    int newRate = outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                            ? outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : sampleRate;
                    if (newRate != sampleRate) {
                        sampleRate = newRate;
                        hasPrevSample = false;
                        resamplePos = 0.0;
                    }
                    if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    }
                    pcmEncoding = readPcmEncoding(outFmt);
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

    private static native void beginJobNative(long opId);
    private static native void cancelJobNative(long opId);
    private static native void endJobNative(long opId);
    private static native void releaseDiarizationCacheNative();
    private static native String transcribeOfflineChunkNative(
            Context context, float[] samples16k, String modelFile, String language);
    private static native String transcribeStreamingChunkNative(
            Context context, float[] samples16k, String directory, String library);
    static native String diarizeNative(
            float[] samples16k, String segModelPath, String embModelPath, String libraryPath, int numSpeakersHint);
    static native String extractSpeakerEmbeddingNative(
            float[] samples16k, String embModelPath, String libraryPath);
}
