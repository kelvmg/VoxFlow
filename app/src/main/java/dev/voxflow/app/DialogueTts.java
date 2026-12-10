package dev.voxflow.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.util.Locale;

/**
 * Lightweight wrapper over Android's system {@link TextToSpeech} engine for
 * reading translated dialogue turns aloud in Russian, Chinese, and other
 * supported languages without bundling voice weights in the APK.
 */
final class DialogueTts {
    private static final String TAG = "DialogueTts";
    static final int TURN_NONE = -1;

    interface Listener {
        void onSpeakingTurnChanged(int speakingTurnId);
        void onTtsLanguageMissing(String langTag);
        void onTtsUnavailable();
    }

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private TextToSpeech tts;
    private boolean initialized = false;
    private boolean failed = false;
    private boolean released = false;
    private int speakingTurnId = TURN_NONE;
    private int utteranceSeq = 0;

    // Pending request if speak() was called while TTS was still initializing.
    private String pendingText;
    private String pendingLang;
    private int pendingTurnId = TURN_NONE;

    DialogueTts(Context context, Listener listener) {
        this.listener = listener;
        try {
            tts = new TextToSpeech(context.getApplicationContext(), status -> {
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

    int getSpeakingTurnId() {
        return speakingTurnId;
    }

    /** Toggles playback for {@code turnId}: stops if already speaking this turn. */
    void toggleSpeak(String text, String langTag, int turnId) {
        if (turnId != TURN_NONE && speakingTurnId == turnId) {
            stop();
            return;
        }
        speak(text, langTag, turnId);
    }

    void speak(String text, String langTag, int turnId) {
        if (released || text == null || text.trim().isEmpty()) return;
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
        Locale locale = resolveLocale(langTag);
        int availability;
        try {
            availability = tts.isLanguageAvailable(locale);
            // Cantonese voice packs are rare; fall back gracefully to Mandarin if available.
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
            setSpeakingTurn(TURN_NONE);
            mainHandler.post(() -> listener.onTtsLanguageMissing(langTag));
            return;
        }

        try {
            tts.setLanguage(locale);
            String utteranceId = "dlg-" + (++utteranceSeq) + "-" + turnId;
            setSpeakingTurn(turnId);
            int result = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
            if (result != TextToSpeech.SUCCESS) {
                setSpeakingTurn(TURN_NONE);
                mainHandler.post(listener::onTtsUnavailable);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "TTS speak failed", e);
            setSpeakingTurn(TURN_NONE);
            mainHandler.post(listener::onTtsUnavailable);
        }
    }

    private void attachProgressListener() {
        if (tts == null) return;
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override
            public void onStart(String utteranceId) {
            }

            @Override
            public void onDone(String utteranceId) {
                clearIfCurrent(utteranceId);
            }

            @Override
            @SuppressWarnings("deprecation")
            public void onError(String utteranceId) {
                clearIfCurrent(utteranceId);
            }

            @Override
            public void onError(String utteranceId, int errorCode) {
                clearIfCurrent(utteranceId);
            }
        });
    }

    private void clearIfCurrent(String utteranceId) {
        if (released) return;
        int finishedTurn = parseTurnId(utteranceId);
        mainHandler.post(() -> {
            if (speakingTurnId == finishedTurn) {
                setSpeakingTurn(TURN_NONE);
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
