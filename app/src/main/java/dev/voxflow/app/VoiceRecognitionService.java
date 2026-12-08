package dev.voxflow.app;

import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.speech.RecognitionService;
import android.speech.SpeechRecognizer;
import android.util.Log;

import java.util.ArrayList;

/**
 * Exposes the offline transcriber as a system speech-to-text provider via
 * {@link android.speech.RecognitionService}. This is the API that keyboards
 * (Microsoft SwiftKey, Gboard, …) use through {@link SpeechRecognizer} to find
 * and drive an on-device recognizer.
 *
 * <p>Because the service is declared in the manifest, it is discoverable at all
 * times — even when the app process is not running or has been force-stopped by
 * the OS — so {@code SpeechRecognizer.isRecognitionAvailable()} stays true and
 * keyboards no longer report that "Google Speech Services aren't installed".
 *
 * <p>The heavy lifting (capture, silence endpointing, model inference) happens in
 * native code ({@code src/recog_service.rs}); this class only bridges the
 * {@link RecognitionService.Callback} to it.
 */
public class VoiceRecognitionService extends RecognitionService {

    private static final String TAG = "VoxFlow";

    static {
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("voxflow");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native libraries", e);
        }
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    /** The session in progress, or null. Touched on the main thread only. */
    private Session session;

    @Override
    public void onCreate() {
        super.onCreate();
        try {
            initNative(this);
        } catch (Throwable t) {
            Log.e(TAG, "initNative failed", t);
        }
    }

    @Override
    protected void onStartListening(Intent recognizerIntent, Callback callback) {
        if (session != null) {
            session.end();
            session = null;
            try {
                cancelNative();
            } catch (Throwable t) {
                Log.e(TAG, "cancel before restart failed", t);
            }
        }
        session = new Session(callback);

        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "RECORD_AUDIO not granted — open the app to grant it");
            session.onError(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS);
            return;
        }

        if (!ModelStore.hasAnyModel(this)) {
            Log.w(TAG, "No speech model installed — open the app to add one");
            // "Supported, but not downloaded yet"; older callers only know
            // the generic server error.
            session.onError(Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ? SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE
                    : SpeechRecognizer.ERROR_SERVER);
            return;
        }

        try {
            startListening(session);
        } catch (Throwable t) {
            Log.e(TAG, "startListening failed", t);
            session.onError(SpeechRecognizer.ERROR_CLIENT);
        }
    }

    @Override
    protected void onStopListening(Callback callback) {
        if (session == null || !session.matches(callback)) return;
        try {
            stopListening();
        } catch (Throwable t) {
            Log.e(TAG, "stopListening failed", t);
        }
    }

    @Override
    protected void onCancel(Callback callback) {
        if (session == null || !session.matches(callback)) return;
        session.end();
        session = null;
        try {
            cancelNative();
        } catch (Throwable t) {
            Log.e(TAG, "cancel failed", t);
        }
    }

    @Override
    public void onDestroy() {
        if (session != null) session.end();
        try {
            destroyNative();
        } catch (Throwable t) {
            Log.e(TAG, "destroyNative failed", t);
        }
        super.onDestroy();
    }

    /** Invoked by the shared engine loader during model warm-up; UI-less here. */
    public void onStatusUpdate(String status) {
        Log.d(TAG, "engine: " + status);
    }

    private interface Call {
        void run(Callback cb) throws RemoteException;
    }

    /**
     * One recognition session. Native code reports to it (from any thread);
     * it forwards to its own Callback on the main thread until the session
     * ends. Clients often cancel and restart while a transcription is still
     * running, and the late result of the cancelled session must not reach
     * the new one (it would replace what the user just said).
     */
    final class Session {
        // Native code calls onResults from its own thread while the main
        // thread can cancel the session at any moment.
        private volatile Callback callback;
        private volatile PostProcessor.Task postProcessingTask;
        /** Frozen when the session starts, so a settings change cannot rewrite it. */
        private final PostProcessor.Config config;

        Session(Callback callback) {
            this.callback = callback;
            this.config = PostProcessor.Config.freeze(VoiceRecognitionService.this);
        }

        boolean matches(Callback candidate) {
            return candidate != null && callback == candidate;
        }

        /** Main thread only. */
        void end() {
            callback = null;
            if (postProcessingTask != null) {
                postProcessingTask.cancel();
                postProcessingTask = null;
            }
        }

        private void post(Call call, boolean last) {
            mainHandler.post(() -> {
                Callback cb = callback;
                if (cb == null) return;
                if (last) {
                    end();
                    if (session == this) session = null;
                }
                try {
                    call.run(cb);
                } catch (RemoteException ignored) {
                }
            });
        }

        // --- Called from native code (any thread) ---------------------------

        public void onReadyForSpeech() {
            post(cb -> cb.readyForSpeech(new Bundle()), false);
        }

        public void onBeginningOfSpeech() {
            post(Callback::beginningOfSpeech, false);
        }

        public void onRmsChanged(float rmsdB) {
            post(cb -> cb.rmsChanged(rmsdB), false);
        }

        public void onEndOfSpeech() {
            post(Callback::endOfSpeech, false);
        }

        public void onResults(String text) {
            // Native code calls this from its own thread. Do the callback check
            // and the task publication on the main thread, where end() also
            // runs, so a cancellation cannot slip between them and leave an
            // uncancellable request behind.
            mainHandler.post(() -> handleResultsOnMain(text));
        }

        /** Main thread only. */
        private void handleResultsOnMain(String text) {
            if (callback == null) return;
            // A session started with processing on must also honour the switch
            // being turned off before the transcript arrives.
            if (!config.enabled
                    || !PostProcessingSettings.isConsentCurrent(
                            VoiceRecognitionService.this, config.consentEpoch)
                    || !config.isConfigured()) {
                deliverResults(text);
                return;
            }

            if (postProcessingTask != null) {
                postProcessingTask.cancel();
            }
            postProcessingTask = PostProcessor.run(text, config,
                    (cleaned, error) -> {
                        postProcessingTask = null;
                        if (callback == null) return; // cancelled or replaced session

                        if (PostProcessor.TRANSLATION_FAILED.equals(error)) {
                            android.widget.Toast.makeText(VoiceRecognitionService.this, R.string.translation_failed,
                                    android.widget.Toast.LENGTH_LONG).show();
                            deliverResults(cleaned, text);
                            return;
                        }
                        if (error != null) {
                            Log.w(TAG, "Post-processing failed, returning the raw transcript");
                            deliverResults(text);
                            return;
                        }
                        boolean usable = cleaned != null && !cleaned.trim().isEmpty()
                                && !PostProcessingLogic.isFillerOnly(cleaned);
                        if (!usable) {
                            if (PostProcessingLogic.isFillerOnly(text)) {
                                post(cb -> cb.error(SpeechRecognizer.ERROR_NO_MATCH), true);
                            } else {
                                deliverResults(text);
                            }
                            return;
                        }
                        deliverResults(cleaned.trim(), text);
                    });
        }

        private void deliverResults(String text) {
            deliverResults(text, null);
        }

        /**
         * @param rawFallback the unprocessed transcript behind {@code text}.
         *     The answer is queued on the main thread, so the switch can still
         *     be turned off before this runnable runs. In that case the raw
         *     text is returned instead of the processed answer.
         */
        private void deliverResults(String text, String rawFallback) {
            long consentEpoch = PostProcessingSettings.getConsentEpoch(
                    VoiceRecognitionService.this);
            post(cb -> {
                String result = rawFallback != null
                        && !PostProcessingSettings.isConsentCurrent(
                            VoiceRecognitionService.this, consentEpoch)
                        ? rawFallback : text;
                ArrayList<String> hypotheses = new ArrayList<>();
                hypotheses.add(result);
                Bundle bundle = new Bundle();
                bundle.putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, hypotheses);
                // Some clients drop results without a score per hypothesis.
                bundle.putFloatArray(SpeechRecognizer.CONFIDENCE_SCORES, new float[]{1.0f});
                cb.results(bundle);
            }, true);
        }

        public void onError(int errorCode) {
            post(cb -> cb.error(errorCode), true);
        }

        /** Engine loading progress while finishing; UI-less here. */
        public void onStatusUpdate(String status) {
            Log.d(TAG, "engine: " + status);
        }
    }

    // --- Native methods (implemented in src/recog_service.rs) ----------------

    private native void initNative(VoiceRecognitionService service);
    private native void startListening(Session session);
    private native void stopListening();
    private native void cancelNative();
    private native void destroyNative();
}
