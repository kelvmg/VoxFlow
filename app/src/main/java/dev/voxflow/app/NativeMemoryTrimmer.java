package dev.voxflow.app;

import android.content.ComponentCallbacks2;
import android.util.Log;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Coordinates non-blocking native cache eviction on Android memory pressure
 * ({@link android.app.Application#onTrimMemory(int)} and {@code onLowMemory()}).
 *
 * <p>Never loads {@code libvoxflow.so} on its own: if no native feature has
 * been used in this process yet, trim requests are a cheap no-op. Heavy model
 * teardown runs on a single daemon worker so {@code onTrimMemory} never blocks
 * the UI thread.
 */
final class NativeMemoryTrimmer {
    private static final String TAG = "VoxFlowMemoryTrimmer";

    enum TrimPolicy {
        NONE,
        /** Evict rare diarization / voiceprint ONNX caches only. */
        SOFT,
        /** Evict all idle native caches (diarization + streaming + offline engine). */
        AGGRESSIVE
    }

    private static final AtomicBoolean NATIVE_LOADED = new AtomicBoolean(false);
    private static final ExecutorService TRIM_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "voxflow-native-trim");
        t.setDaemon(true);
        return t;
    });

    private NativeMemoryTrimmer() {}

    /** Marks {@code libvoxflow.so} as already loaded in this process. */
    static void markNativeLoaded() {
        NATIVE_LOADED.set(true);
    }

    static boolean isNativeLoaded() {
        return NATIVE_LOADED.get();
    }

    /**
     * Classifies Android's {@link ComponentCallbacks2} trim levels carefully:
     * {@code TRIM_MEMORY_UI_HIDDEN (20)} is numerically greater than
     * {@code TRIM_MEMORY_RUNNING_LOW (10)}, so a naive {@code >=} check would
     * evict the keyboard model every time an Activity goes to the background.
     */
    static TrimPolicy classifyLevel(int level) {
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) {
            return TrimPolicy.AGGRESSIVE;
        }
        if (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
                || level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
            return TrimPolicy.SOFT;
        }
        return TrimPolicy.NONE;
    }

    static void onTrimMemory(int level) {
        TrimPolicy policy = classifyLevel(level);
        if (policy == TrimPolicy.NONE) return;
        trimAsync(policy == TrimPolicy.AGGRESSIVE);
    }

    static void onLowMemory() {
        trimAsync(true);
    }

    static void trimAsync(boolean aggressive) {
        if (!NATIVE_LOADED.get()) return;
        TRIM_EXECUTOR.execute(() -> trimSynchronously(aggressive));
    }

    /**
     * Executes non-blocking native cache eviction on the caller's background
     * thread. If interactive dictation or a transcription job is currently
     * running, downgrades aggressive eviction to soft so active sessions keep
     * their loaded speech model.
     */
    static int trimSynchronously(boolean aggressive) {
        if (!NATIVE_LOADED.get()) return 0;
        boolean effectiveAggressive = aggressive
                && !MicrophoneArbiter.isInteractiveDictationActive()
                && VoxFlowJobQueue.getRunningRequest() == null;
        try {
            return trimMemoryNative(effectiveAggressive);
        } catch (Throwable t) {
            Log.w(TAG, "Native trim failed", t);
            return 0;
        }
    }

    /**
     * Invoked directly by {@link AudioTranscriber} when recovering from an OOM
     * before falling back to windowed ASR. Unlike {@link #trimSynchronously},
     * does not downgrade due to the caller's own active transcription job.
     */
    static int trimForOomRecovery() {
        if (!NATIVE_LOADED.get()) return 0;
        boolean aggressive = !MicrophoneArbiter.isInteractiveDictationActive();
        try {
            return trimMemoryNative(aggressive);
        } catch (Throwable t) {
            Log.w(TAG, "Native OOM recovery trim failed", t);
            return 0;
        }
    }

    private static native int trimMemoryNative(boolean aggressive);
}
