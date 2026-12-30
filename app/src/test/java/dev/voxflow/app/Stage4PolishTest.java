package dev.voxflow.app;

import android.media.AudioManager;
import android.speech.tts.TextToSpeech;
import android.view.inputmethod.EditorInfo;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.function.IntConsumer;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Regression and unit tests for Stage 4 polish items:
 * - LetterKeyboardView.ShiftState (single tap, exact 350/351 ms double-tap bounds,
 *   double-tap from auto-uppercase, typing reset vs Caps Lock persistence, reset on leave)
 * - LetterKeyboardView Enter action icons, labels, and performEditorAction predicate
 *   (including IME_ACTION_DONE and IME_ACTION_PREVIOUS)
 * - Comma presence on the #+= symbol layer
 * - Real DialogueTts queued async initialization (I5), reinitialize/shutdown stale init
 *   filtering, turn-switch failure cleanup (I3), stale utteranceId (P2), stale focus loss
 *   (P3), and distinct-instance MicrophoneArbiter lease isolation (P4)
 */
public class Stage4PolishTest {

    @Test
    public void shiftStateSupportsSingleTapDoubleTapFromAutoCapsAndExactWindowBounds() {
        LetterKeyboardView.ShiftState shift = new LetterKeyboardView.ShiftState();
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.mode());
        assertFalse(shift.isUppercase());
        assertFalse(shift.isLocked());

        // 1. Single tap OFF -> ONCE; boundary 351 ms (> 350 ms) goes ONCE -> OFF (no Caps Lock)
        assertEquals(LetterKeyboardView.ShiftState.ONCE, shift.onShiftTap(1000L));
        assertTrue(shift.isUppercase());
        assertFalse(shift.isLocked());
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.onShiftTap(1351L));
        assertFalse(shift.isUppercase());

        // 2. Exact boundary 350 ms (<= 350 ms) OFF -> ONCE -> LOCKED (Caps Lock)
        shift.reset();
        assertEquals(LetterKeyboardView.ShiftState.ONCE, shift.onShiftTap(2000L));
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.onShiftTap(2350L));
        assertTrue(shift.isUppercase());
        assertTrue(shift.isLocked());

        // 3. Typing characters while LOCKED keeps Caps Lock active
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.onCharacterTyped());
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.onCharacterTyped());
        assertTrue(shift.isLocked());

        // 4. Auto-capitalization updates while LOCKED preserve Caps Lock
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.setAutoUppercase(false));
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.setAutoUppercase(true));
        assertTrue(shift.isLocked());

        // 5. Tapping Shift while LOCKED returns cleanly to OFF
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.onShiftTap(3000L));
        assertFalse(shift.isUppercase());
        assertFalse(shift.isLocked());

        // 6. Typing in ONCE resets to OFF and clears double-tap window so next tap is ONCE, not LOCKED
        assertEquals(LetterKeyboardView.ShiftState.ONCE, shift.onShiftTap(4000L));
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.onCharacterTyped());
        assertEquals(LetterKeyboardView.ShiftState.ONCE, shift.onShiftTap(4100L));
        assertFalse(shift.isLocked());

        // 7. Auto-uppercase at start of sentence:
        //    - Single tap disables auto-caps (ONCE -> OFF)
        shift.reset();
        assertEquals(LetterKeyboardView.ShiftState.ONCE, shift.setAutoUppercase(true));
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.onShiftTap(5000L));
        //    - Second tap within 350 ms immediately engages Caps Lock (OFF -> LOCKED)
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.onShiftTap(5150L));
        assertTrue(shift.isLocked());
        //    - Subsequent typed letters remain uppercase under Caps Lock
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.onCharacterTyped());
        assertEquals(LetterKeyboardView.ShiftState.LOCKED, shift.onCharacterTyped());
        assertTrue(shift.isUppercase());

        // 8. reset() clears LOCKED (leaving A2 or switching to another field)
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.reset());
        assertFalse(shift.isUppercase());
        assertFalse(shift.isLocked());

        // 9. Backward clock skew never spuriously triggers Caps Lock
        shift.onShiftTap(7000L);
        assertEquals(LetterKeyboardView.ShiftState.OFF, shift.onShiftTap(6999L));
    }

    @Test
    public void enterActionsIncludeDoneAndPreviousAndRespectNoEnterActionFlag() {
        assertEquals(R.drawable.vf_check,
                LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_DONE));
        assertEquals(R.string.ime_enter_done,
                LetterKeyboardView.enterLabelForOptions(EditorInfo.IME_ACTION_DONE));
        assertTrue(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_DONE));

        assertEquals(R.drawable.vf_left,
                LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_PREVIOUS));
        assertEquals(R.string.ime_enter_previous,
                LetterKeyboardView.enterLabelForOptions(EditorInfo.IME_ACTION_PREVIOUS));
        assertTrue(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_PREVIOUS));

        // Standard actions remain enabled
        assertTrue(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_GO));
        assertTrue(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_SEARCH));
        assertTrue(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_SEND));
        assertTrue(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_NEXT));

        // IME_ACTION_NONE, UNSPECIFIED, and IME_FLAG_NO_ENTER_ACTION must NOT perform action
        assertFalse(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_NONE));
        assertFalse(LetterKeyboardView.shouldPerformEditorAction(EditorInfo.IME_ACTION_UNSPECIFIED));
        int doneDisabled = EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_ENTER_ACTION;
        assertFalse(LetterKeyboardView.shouldPerformEditorAction(doneDisabled));
        assertEquals(R.drawable.vf_return, LetterKeyboardView.enterIconForOptions(doneDisabled));
        assertEquals(R.string.ime_enter, LetterKeyboardView.enterLabelForOptions(doneDisabled));
    }

    @Test
    public void symbolsLayerIncludesComma() {
        boolean foundComma = false;
        for (String row : LetterKeyboardView.SYMBOLS) {
            if (row.indexOf(',') >= 0) {
                foundComma = true;
                break;
            }
        }
        assertTrue("Comma must be directly accessible on the #+= symbol layer", foundComma);
    }

    @Test
    public void dialogueTtsAsyncInitRaceReinitializeShutdownAndLeaseIsolation() {
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        DialogueTts tts1 = null;
        DialogueTts tts2 = null;
        DialogueTts tts3 = null;
        try {
            // 1. I5: Async init error posted from Binder BEFORE speak() is drained AFTER speak() queues pendingText
            QueuedMainPoster poster1 = new QueuedMainPoster();
            FakeFocusDriver focus1 = new FakeFocusDriver();
            FakeTtsListener listener1 = new FakeTtsListener();
            List<IntConsumer> initCallbacks = new ArrayList<>();
            tts1 = new DialogueTts(
                    null,
                    poster1,
                    listener1,
                    new AudioFocusPauser(focus1),
                    cb -> {
                        initCallbacks.add(cb);
                        return new FakeTtsEngine();
                    });
            // Binder thread posts ERROR while main thread has not yet drained the queue
            initCallbacks.get(0).accept(TextToSpeech.ERROR);
            // Main thread calls speak(), acquiring lease and queueing pendingText
            tts1.speak("Hello", "en-US", 1);
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());
            // Main thread now drains posted init error -> must release lease and notify unavailable
            poster1.drainAll();
            assertEquals("Queued async init error must release DIALOGUE_TTS lease",
                    MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertEquals(1, listener1.unavailableCount);

            // Subsequent speak() on already-failed engine must also release immediately
            tts1.speak("Again", "en-US", 2);
            poster1.drainAll();
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertEquals(2, listener1.unavailableCount);

            // 2. I5: Stale init callback from old engine after reinitialize() must NOT corrupt new engine
            tts1.reinitialize();
            assertEquals(2, initCallbacks.size());
            // New engine (gen 2) initializes OK
            initCallbacks.get(1).accept(TextToSpeech.SUCCESS);
            poster1.drainAll();
            tts1.speak("After reinit", "en-US", 5);
            poster1.drainAll();
            assertEquals(5, tts1.getSpeakingTurnId());
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());

            // Stale ERROR from engine 1 arrives late -> must be ignored and must NOT mark new engine failed!
            initCallbacks.get(0).accept(TextToSpeech.ERROR);
            poster1.drainAll();
            assertEquals("Stale engine init error must not disturb new engine",
                    5, tts1.getSpeakingTurnId());
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());
            assertEquals(2, listener1.unavailableCount);
            // Prove failed flag stayed false by successfully speaking a new turn on engine 2
            tts1.speak("New turn after stale error", "en-US", 6);
            poster1.drainAll();
            assertEquals("New engine must continue speaking after ignored stale init error",
                    6, tts1.getSpeakingTurnId());
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());
            assertEquals(2, listener1.unavailableCount);

            // 3. P4: Second DialogueTts instance cannot steal or release first instance's lease
            QueuedMainPoster poster2 = new QueuedMainPoster();
            FakeFocusDriver focus2 = new FakeFocusDriver();
            FakeTtsListener listener2 = new FakeTtsListener();
            FakeTtsEngine engine2 = new FakeTtsEngine();
            tts2 = new DialogueTts(
                    null,
                    poster2,
                    listener2,
                    new AudioFocusPauser(focus2),
                    cb -> {
                        cb.accept(TextToSpeech.SUCCESS);
                        return engine2;
                    });
            poster2.drainAll();
            tts2.speak("Competing turn", "en-US", 99);
            poster2.drainAll();
            assertEquals(DialogueTts.TURN_NONE, tts2.getSpeakingTurnId());
            assertEquals("Second instance stop/refusal must leave first instance's lease intact",
                    MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());
            assertEquals(6, tts1.getSpeakingTurnId());

            // Shutting down idle second instance must ALSO leave first instance's lease intact
            tts2.shutdown();
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());

            // 4. I5 & R3-M3: Queued notifications and stale init callbacks after shutdown() are suppressed
            tts1.shutdown();
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            initCallbacks.get(1).accept(TextToSpeech.ERROR);
            poster1.drainAll();
            assertEquals(2, listener1.unavailableCount);

            // Queued error notification posted BEFORE shutdown() must NOT be delivered after shutdown()
            QueuedMainPoster poster3 = new QueuedMainPoster();
            FakeTtsListener listener3 = new FakeTtsListener();
            FakeTtsEngine engine3 = new FakeTtsEngine();
            engine3.throwOnLangCheck = true;
            tts3 = new DialogueTts(
                    null,
                    poster3,
                    listener3,
                    new AudioFocusPauser(new FakeFocusDriver()),
                    cb -> {
                        cb.accept(TextToSpeech.SUCCESS);
                        return engine3;
                    });
            poster3.drainAll();
            tts3.speak("Will fail", "en-US", 7);
            // Shutdown before queued onTtsUnavailable executes
            tts3.shutdown();
            poster3.drainAll();
            assertEquals("Queued unavailable callback must be suppressed after shutdown()",
                    0, listener3.unavailableCount);
        } finally {
            if (tts1 != null) tts1.shutdown();
            if (tts2 != null) tts2.shutdown();
            if (tts3 != null) tts3.shutdown();
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        }
    }

    @Test
    public void dialogueTtsHandlesTurnSwitchFailuresStaleUtteranceDoneAndStaleFocusLoss() {
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        DialogueTts liveTts = null;
        try {
            QueuedMainPoster poster = new QueuedMainPoster();
            FakeFocusDriver focusDriver = new FakeFocusDriver();
            FakeTtsListener listener = new FakeTtsListener();
            FakeTtsEngine engine = new FakeTtsEngine();
            liveTts = new DialogueTts(
                    null,
                    poster,
                    listener,
                    new AudioFocusPauser(focusDriver),
                    cb -> {
                        cb.accept(TextToSpeech.SUCCESS);
                        return engine;
                    });
            poster.drainAll();

            // 1. I3: Turn A speaking -> Turn B language check throws -> stops A, abandons focus, releases lease
            liveTts.speak("Turn A", "en-US", 10);
            poster.drainAll();
            assertEquals(10, liveTts.getSpeakingTurnId());
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());
            assertTrue(focusDriver.focusHeld);
            int stopsBeforeThrow = engine.stopCalls;

            engine.throwOnLangCheck = true;
            liveTts.speak("Turn B", "ru-RU", 20);
            poster.drainAll();
            assertEquals(DialogueTts.TURN_NONE, liveTts.getSpeakingTurnId());
            assertEquals(stopsBeforeThrow + 1, engine.stopCalls);
            assertFalse(focusDriver.focusHeld);
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertEquals(1, listener.unavailableCount);
            engine.throwOnLangCheck = false;

            // 2. I3: Turn A speaking -> Turn C missing language -> stops A, abandons focus, releases lease
            liveTts.speak("Turn A again", "en-US", 10);
            poster.drainAll();
            assertEquals(10, liveTts.getSpeakingTurnId());
            assertTrue(focusDriver.focusHeld);
            int stopsBeforeMissing = engine.stopCalls;

            engine.nextLangAvailability = TextToSpeech.LANG_MISSING_DATA;
            liveTts.speak("Turn C", "fr-FR", 30);
            poster.drainAll();
            assertEquals(DialogueTts.TURN_NONE, liveTts.getSpeakingTurnId());
            assertEquals(stopsBeforeMissing + 1, engine.stopCalls);
            assertFalse(focusDriver.focusHeld);
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertEquals("fr-FR", listener.lastMissingLang);
            engine.nextLangAvailability = TextToSpeech.LANG_AVAILABLE;

            // 3. P2 & P3: Restarting same turn ignores stale onDone AND stale focus-loss from utterance 1
            liveTts.speak("First play", "en-US", 10);
            poster.drainAll();
            String firstUtteranceId = engine.lastUtteranceId;
            AudioFocusPauser.InterruptionListener staleFocusListener = focusDriver.lastListener;
            assertNotNull(staleFocusListener);

            // Queue stale focus-loss for utterance 1, then start utterance 2 before draining
            staleFocusListener.onAudioInterrupted(false);
            liveTts.speak("Second play", "en-US", 10);
            String secondUtteranceId = engine.lastUtteranceId;
            assertFalse(firstUtteranceId.equals(secondUtteranceId));
            poster.drainAll();

            // Utterance 2 must still be playing despite queued stale focus loss from utterance 1
            assertEquals(10, liveTts.getSpeakingTurnId());
            assertTrue(focusDriver.focusHeld);
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());

            // Stale onDone for utterance 1 must also be ignored
            engine.callbacks.onDone(firstUtteranceId);
            poster.drainAll();
            assertEquals(10, liveTts.getSpeakingTurnId());
            assertTrue(focusDriver.focusHeld);
            assertEquals(MicrophoneArbiter.Owner.DIALOGUE_TTS, MicrophoneArbiter.currentMicOwner());

            // Matching onDone for utterance 2 cleanly stops and releases
            engine.callbacks.onDone(secondUtteranceId);
            poster.drainAll();
            assertEquals(DialogueTts.TURN_NONE, liveTts.getSpeakingTurnId());
            assertFalse(focusDriver.focusHeld);
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
        } finally {
            if (liveTts != null) liveTts.shutdown();
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        }
    }

    private static final class QueuedMainPoster implements DialogueTts.MainPoster {
        private final Queue<Runnable> queue = new ArrayDeque<>();

        @Override
        public void post(Runnable action) {
            queue.add(action);
        }

        void drainAll() {
            while (!queue.isEmpty()) {
                queue.poll().run();
            }
        }
    }

    private static final class FakeTtsListener implements DialogueTts.Listener {
        final List<Integer> turnEvents = new ArrayList<>();
        String lastMissingLang = null;
        int unavailableCount = 0;

        @Override
        public void onSpeakingTurnChanged(int speakingTurnId) {
            turnEvents.add(speakingTurnId);
        }

        @Override
        public void onTtsLanguageMissing(String langTag) {
            lastMissingLang = langTag;
        }

        @Override
        public void onTtsUnavailable() {
            unavailableCount++;
        }
    }

    private static final class FakeTtsEngine implements DialogueTts.Engine {
        int nextLangAvailability = TextToSpeech.LANG_AVAILABLE;
        boolean throwOnLangCheck = false;
        int stopCalls = 0;
        String lastUtteranceId = null;
        DialogueTts.EngineCallbacks callbacks;

        @Override
        public int isLanguageAvailable(Locale locale) {
            if (throwOnLangCheck) {
                throw new IllegalStateException("Synthetic TTS language check error");
            }
            return nextLangAvailability;
        }

        @Override
        public void setLanguage(Locale locale) {}

        @Override
        public int speak(String text, String utteranceId) {
            lastUtteranceId = utteranceId;
            return TextToSpeech.SUCCESS;
        }

        @Override
        public void stop() {
            stopCalls++;
        }

        @Override
        public void shutdown() {}

        @Override
        public void setProgressCallbacks(DialogueTts.EngineCallbacks callbacks) {
            this.callbacks = callbacks;
        }
    }

    private static final class FakeFocusDriver implements AudioFocusPauser.FocusDriver {
        boolean focusHeld = false;
        int nextId = 1;
        AudioFocusPauser.InterruptionListener lastListener;

        @Override
        public Object buildRequest(int focusGain, AudioFocusPauser.InterruptionListener listener) {
            lastListener = listener;
            return "tts-req-" + (nextId++);
        }

        @Override
        public int requestFocus(Object request) {
            focusHeld = true;
            return AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        }

        @Override
        public void abandonFocus(Object request) {
            focusHeld = false;
        }

        @Override
        public void registerNoisy(AudioFocusPauser.InterruptionListener listener) {}

        @Override
        public void unregisterNoisy() {}
    }
}
