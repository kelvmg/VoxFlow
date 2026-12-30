package dev.voxflow.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.Locale;

/**
 * Wrapper over Android's system {@link TextToSpeech} engine with
 * {@link MicrophoneArbiter} blocking, {@link AudioFocusPauser} focus/noisy
 * headset handling, proactive language availability checks, and safe
 * re-initialization after voice installation.
 */
final class DialogueTts {
    private static final String TAG = "DialogueTts";
    static final int TURN_NONE = -1;

    interface Listener {
        void onSpeakingTurnChanged(int speakingTurnId);
        void onTtsLanguageMissing(String langTag);
        void onTtsUnavailable();
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final AudioFocusPauser audioFocus = new AudioFocusPauser();
    private TextToSpeech tts;
    private boolean initialized = false;
    private boolean failed = false;
    private boolean released = false;
    private int speakingTurnId = TURN_NONE;
    private int utteranceSeq = 0;

    private String pendingText;
    private String pendingLang;
    private int pendingTurnId = TURN_NONE;

    DialogueTts(Context context, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        initEngine();
    }

    private void initEngine() {
        initialized = false;
        failed = false;
        try {
            tts = new TextToSpeech(appContext, status -> {
                if (released) return;
                if (status != TextToSpeech.SUCCESS) {
                    failed = true;
                    Log.w(TAG, "System TTS initialization failed: status=" + status);
                    if (pendingText != null) {
                        clearPending();
                        mainHandler.post(listener::onTtsUnavailable);
                    }
                    return;
                }
                initialized = true;
                attachProgressListener();
                if (pendingText != null) {
                    String text = pendingText;
                    String lang = pendingLang;
                    int turnId = pendingTurnId;
                    clearPending();
                    speakNow(text, lang, turnId);
                }
            });
        } catch (RuntimeException e) {
            failed = true;
            Log.w(TAG, "Cannot create system TextToSpeech", e);
        }
    }

    /** Re-binds the TTS engine (e.g. after returning from Android voice installer). */
    void reinitialize() {
        if (released) return;
        stop();
        if (tts != null) {
            try {
                tts.shutdown();
            } catch (RuntimeException ignored) {
            }
            tts = null;
        }
        initEngine();
    }

    /** Proactively checks whether a voice is available for {@code langTag}. */
    boolean isLanguageReady(String langTag) {
        if (released || failed || !initialized || tts == null) return false;
        try {
            Locale locale = resolveLocale(langTag);
            int avail = tts.isLanguageAvailable(locale);
            if (avail < TextToSpeech.LANG_AVAILABLE && "yue-HK".equals(langTag)) {
                avail = tts.isLanguageAvailable(Locale.SIMPLIFIED_CHINESE);
            }
            return avail >= TextToSpeech.LANG_AVAILABLE;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    int getSpeakingTurnId() {
        return speakingTurnId;
    }

    void toggleSpeak(String text, String langTag, int turnId) {
        if (turnId != TURN_NONE && speakingTurnId == turnId) {
            stop();
            return;
        }
        speak(text, langTag, turnId);
    }

    void speak(String text, String langTag, int turnId) {
        if (released || text == null || text.trim().isEmpty()) return;
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()
                || !MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS)) {
            stop();
            return;
        }
        if (failed || tts == null) {
            mainHandler.post(listener::onTtsUnavailable);
            return;
        }
        if (!initialized) {
            pendingText = text.trim();
            pendingLang = langTag;
            pendingTurnId = turnId;
            return;
        }
        speakNow(text.trim(), langTag, turnId);
    }

    void stop() {
        clearPending();
        audioFocus.abandon(appContext);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        if (tts != null && initialized) {
            try {
                tts.stop();
            } catch (RuntimeException ignored) {
            }
        }
        setSpeakingTurn(TURN_NONE);
    }

    void shutdown() {
        released = true;
        clearPending();
        audioFocus.abandon(appContext);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        speakingTurnId = TURN_NONE;
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (RuntimeException ignored) {
            }
            tts = null;
        }
    }

    private void speakNow(String text, String langTag, int turnId) {
        if (released || tts == null) return;
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()
                || !MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS)) {
            stop();
            return;
        }
        Locale locale = resolveLocale(langTag);
        int availability;
        try {
            availability = tts.isLanguageAvailable(locale);
            if (availability < TextToSpeech.LANG_AVAILABLE && "yue-HK".equals(langTag)) {
                int zhAvail = tts.isLanguageAvailable(Locale.SIMPLIFIED_CHINESE);
                if (zhAvail >= TextToSpeech.LANG_AVAILABLE) {
                    locale = Locale.SIMPLIFIED_CHINESE;
                    availability = zhAvail;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "TTS language check failed", e);
            mainHandler.post(listener::onTtsUnavailable);
            return;
        }

        if (availability == TextToSpeech.LANG_MISSING_DATA
                || availability == TextToSpeech.LANG_NOT_SUPPORTED) {
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
            setSpeakingTurn(TURN_NONE);
            mainHandler.post(() -> listener.onTtsLanguageMissing(langTag));
            return;
        }

        try {
            if (!acquirePlaybackFocusForTts(audioFocus, appContext,
                    headsetDisconnected -> mainHandler.post(this::stop),
                    this::stop)) {
                return;
            }
            tts.setLanguage(locale);
            String utteranceId = "dlg-" + (++utteranceSeq) + "-" + turnId;
            setSpeakingTurn(turnId);
            int result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
            if (result != TextToSpeech.SUCCESS) {
                audioFocus.abandon(appContext);
                MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
                setSpeakingTurn(TURN_NONE);
                mainHandler.post(listener::onTtsUnavailable);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "TTS speak failed", e);
            audioFocus.abandon(appContext);
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
            setSpeakingTurn(TURN_NONE);
            mainHandler.post(listener::onTtsUnavailable);
        }
    }

    static boolean acquirePlaybackFocusForTts(AudioFocusPauser pauser,
                                              Context context,
                                              AudioFocusPauser.InterruptionListener onInterrupted,
                                              Runnable onDeniedStop) {
        if (pauser.requestForPlayback(context, onInterrupted)) {
            return true;
        }
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        if (onDeniedStop != null) {
            onDeniedStop.run();
        }
        return false;
    }

    private void attachProgressListener() {
        if (tts == null) return;
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String utteranceId) {
            }

            @Override
            public void onDone(String utteranceId) {
                clearIfCurrent(utteranceId, false);
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onError(String utteranceId) {
                clearIfCurrent(utteranceId, true);
            }

            @Override
            public void onError(String utteranceId, int errorCode) {
                clearIfCurrent(utteranceId, true);
            }
        });
    }

    private void clearIfCurrent(String utteranceId, boolean errored) {
        if (released) return;
        int finishedTurn = parseTurnId(utteranceId);
        mainHandler.post(() -> {
            if (speakingTurnId == finishedTurn) {
                audioFocus.abandon(appContext);
                MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
                setSpeakingTurn(TURN_NONE);
                if (errored && !released) {
                    listener.onTtsUnavailable();
                }
            }
        });
    }

    private void setSpeakingTurn(int turnId) {
        if (speakingTurnId == turnId) return;
        speakingTurnId = turnId;
        mainHandler.post(() -> {
            if (!released) listener.onSpeakingTurnChanged(turnId);
        });
    }

    private void clearPending() {
        pendingText = null;
        pendingLang = null;
        pendingTurnId = TURN_NONE;
    }

    static Locale resolveLocale(String tag) {
        if ("zh-CN".equals(tag)) return Locale.SIMPLIFIED_CHINESE;
        if ("ru-RU".equals(tag)) return new Locale("ru", "RU");
        if (tag == null || tag.trim().isEmpty()) return Locale.getDefault();
        return Locale.forLanguageTag(tag);
    }

    private static int parseTurnId(String utteranceId) {
        if (utteranceId == null) return TURN_NONE;
        int dash = utteranceId.lastIndexOf('-');
        if (dash < 0 || dash + 1 >= utteranceId.length()) return TURN_NONE;
        try {
            return Integer.parseInt(utteranceId.substring(dash + 1));
        } catch (NumberFormatException e) {
            return TURN_NONE;
        }
    }
}
