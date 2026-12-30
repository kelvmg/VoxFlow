package dev.voxflow.app;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Wrapper over Android's system {@link TextToSpeech} engine with
 * {@link MicrophoneArbiter} lease isolation, {@link AudioFocusPauser}
 * focus/noisy headset handling, proactive language availability checks,
 * and safe re-initialization after voice installation.
 */
final class DialogueTts {
    private static final String TAG = "DialogueTts";
    static final int TURN_NONE = -1;

    interface Listener {
        void onSpeakingTurnChanged(int speakingTurnId);
        void onTtsLanguageMissing(String langTag);
        void onTtsUnavailable();
    }

    interface EngineCallbacks {
        void onDone(String utteranceId);
        void onError(String utteranceId);
    }

    interface Engine {
        int isLanguageAvailable(Locale locale);
        void setLanguage(Locale locale);
        int speak(String text, String utteranceId);
        void stop();
        void shutdown();
        void setProgressCallbacks(EngineCallbacks callbacks);
    }

    interface EngineFactory {
        @Nullable
        Engine create(java.util.function.IntConsumer onInitStatus);
    }

    interface MainPoster {
        void post(Runnable action);
    }

    @Nullable
    private final Context appContext;
    private final MainPoster mainPoster;
    private final Listener listener;
    private final AudioFocusPauser audioFocus;
    private final EngineFactory engineFactory;
    @Nullable
    private Engine tts;
    private boolean initialized = false;
    private boolean failed = false;
    private boolean released = false;
    private int engineGen = 0;
    private int playbackGen = 0;
    private long playbackLeaseToken = 0L;
    private boolean hasAudioFocus = false;
    private int speakingTurnId = TURN_NONE;
    private int utteranceSeq = 0;
    @Nullable
    private String activeUtteranceId = null;

    private String pendingText;
    private String pendingLang;
    private int pendingTurnId = TURN_NONE;

    DialogueTts(Context context, Listener listener) {
        this(context.getApplicationContext(),
                new Handler(Looper.getMainLooper())::post,
                listener,
                new AudioFocusPauser(),
                onInitStatus -> createAndroidEngine(context.getApplicationContext(), onInitStatus));
    }

    DialogueTts(@Nullable Context appContext,
                MainPoster mainPoster,
                Listener listener,
                AudioFocusPauser audioFocus,
                EngineFactory engineFactory) {
        this.appContext = appContext;
        this.mainPoster = mainPoster;
        this.listener = listener;
        this.audioFocus = audioFocus;
        this.engineFactory = engineFactory;
        initEngine();
    }

    @Nullable
    private static Engine createAndroidEngine(Context appContext,
                                              java.util.function.IntConsumer onInitStatus) {
        TextToSpeech[] holder = {null};
        TextToSpeech nativeTts = new TextToSpeech(appContext, onInitStatus::accept);
        holder[0] = nativeTts;
        return new Engine() {
            @Override
            public int isLanguageAvailable(Locale locale) {
                return holder[0].isLanguageAvailable(locale);
            }

            @Override
            public void setLanguage(Locale locale) {
                holder[0].setLanguage(locale);
            }

            @Override
            public int speak(String text, String utteranceId) {
                return holder[0].speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId);
            }

            @Override
            public void stop() {
                holder[0].stop();
            }

            @Override
            public void shutdown() {
                holder[0].shutdown();
            }

            @Override
            public void setProgressCallbacks(EngineCallbacks callbacks) {
                holder[0].setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {}

                    @Override
                    public void onDone(String utteranceId) {
                        callbacks.onDone(utteranceId);
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public void onError(String utteranceId) {
                        callbacks.onError(utteranceId);
                    }

                    @Override
                    public void onError(String utteranceId, int errorCode) {
                        callbacks.onError(utteranceId);
                    }
                });
            }
        };
    }

    private void initEngine() {
        initialized = false;
        failed = false;
        final int gen = ++engineGen;
        try {
            tts = engineFactory.create(status ->
                    mainPoster.post(() -> handleInitStatus(gen, status)));
        } catch (RuntimeException e) {
            failed = true;
            logWarn("Cannot create system TextToSpeech", e);
        }
    }

    private void handleInitStatus(int gen, int status) {
        if (released || gen != engineGen) return;
        if (status != TextToSpeech.SUCCESS || tts == null) {
            failed = true;
            logWarn("System TTS initialization failed: status=" + status, null);
            if (pendingText != null) {
                stop();
                postIfActive(listener::onTtsUnavailable);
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
        if (!ensurePlaybackLease()) {
            stop();
            return;
        }
        if (failed || tts == null) {
            stop();
            postIfActive(listener::onTtsUnavailable);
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
        playbackGen++;
        clearPending();
        activeUtteranceId = null;
        if (hasAudioFocus) {
            hasAudioFocus = false;
            audioFocus.abandon(appContext);
        }
        releaseOwnPlaybackLease();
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
        engineGen++;
        playbackGen++;
        clearPending();
        activeUtteranceId = null;
        if (hasAudioFocus) {
            hasAudioFocus = false;
            audioFocus.abandon(appContext);
        }
        releaseOwnPlaybackLease();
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
        if (!ensurePlaybackLease()) {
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
            logWarn("TTS language check failed", e);
            stop();
            postIfActive(listener::onTtsUnavailable);
            return;
        }

        if (availability == TextToSpeech.LANG_MISSING_DATA
                || availability == TextToSpeech.LANG_NOT_SUPPORTED) {
            stop();
            postIfActive(() -> listener.onTtsLanguageMissing(langTag));
            return;
        }

        try {
            final int playGen = ++playbackGen;
            hasAudioFocus = true;
            if (!acquirePlaybackFocusForTts(audioFocus, appContext,
                    headsetDisconnected -> mainPoster.post(() -> onFocusInterrupted(playGen)),
                    this::stop)) {
                return;
            }
            if (released || playGen != playbackGen) {
                return;
            }
            tts.setLanguage(locale);
            String utteranceId = "dlg-" + (++utteranceSeq) + "-" + turnId;
            activeUtteranceId = utteranceId;
            setSpeakingTurn(turnId);
            int result = tts.speak(text, utteranceId);
            if (result != TextToSpeech.SUCCESS) {
                stop();
                postIfActive(listener::onTtsUnavailable);
            }
        } catch (RuntimeException e) {
            logWarn("TTS speak failed", e);
            stop();
            postIfActive(listener::onTtsUnavailable);
        }
    }

    private void onFocusInterrupted(int playGen) {
        if (released || playGen != playbackGen) return;
        stop();
    }

    private boolean ensurePlaybackLease() {
        if (MicrophoneArbiter.isPlaybackBlockedByRecorder()) return false;
        if (playbackLeaseToken > 0L) return true;
        long token = MicrophoneArbiter.tryAcquirePlaybackLease(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        if (token <= 0L) return false;
        playbackLeaseToken = token;
        return true;
    }

    private void releaseOwnPlaybackLease() {
        if (playbackLeaseToken > 0L) {
            long token = playbackLeaseToken;
            playbackLeaseToken = 0L;
            MicrophoneArbiter.releasePlaybackLease(MicrophoneArbiter.Owner.DIALOGUE_TTS, token);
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
        tts.setProgressCallbacks(new EngineCallbacks() {
            @Override
            public void onDone(String utteranceId) {
                clearIfCurrent(utteranceId, false);
            }

            @Override
            public void onError(String utteranceId) {
                clearIfCurrent(utteranceId, true);
            }
        });
    }

    private void clearIfCurrent(String utteranceId, boolean errored) {
        if (released || utteranceId == null) return;
        mainPoster.post(() -> {
            if (released) return;
            if (utteranceId.equals(activeUtteranceId)) {
                activeUtteranceId = null;
                playbackGen++;
                if (hasAudioFocus) {
                    hasAudioFocus = false;
                    audioFocus.abandon(appContext);
                }
                releaseOwnPlaybackLease();
                setSpeakingTurn(TURN_NONE);
                if (errored && !released) {
                    listener.onTtsUnavailable();
                }
            }
        });
    }

    private void postIfActive(Runnable action) {
        mainPoster.post(() -> {
            if (!released) action.run();
        });
    }

    private void setSpeakingTurn(int turnId) {
        if (speakingTurnId == turnId) return;
        speakingTurnId = turnId;
        postIfActive(() -> listener.onSpeakingTurnChanged(turnId));
    }

    private void clearPending() {
        pendingText = null;
        pendingLang = null;
        pendingTurnId = TURN_NONE;
    }

    private static void logWarn(String message, @Nullable Throwable t) {
        try {
            if (t != null) Log.w(TAG, message, t);
            else Log.w(TAG, message);
        } catch (RuntimeException ignored) {
        }
    }

    static Locale resolveLocale(String tag) {
        if ("zh-CN".equals(tag)) return Locale.SIMPLIFIED_CHINESE;
        if ("ru-RU".equals(tag)) return new Locale("ru", "RU");
        if (tag == null || tag.trim().isEmpty()) return Locale.getDefault();
        return Locale.forLanguageTag(tag);
    }
}
