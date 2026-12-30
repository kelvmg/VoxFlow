package dev.voxflow.app;

import android.media.AudioManager;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression and unit tests for Stage 3 architectural extractions:
 * - AudioChunker.StreamingLinearResampler (16k passthrough, 48k->16k, 8k->16k, 48k->8k reset)
 * - AudioTranscriber unified consumer logic (early stop, listener stop, diarization budget)
 * - ImeDeleteSlideSession (real onSelect/onCancel/onCommit/mismatch & one-shot restore)
 * - ImeFixObservationTracker (anchor segment extraction and fallback line extraction)
 * - ImeDeferredCommit (session precheck, flush guards, rotation rebind, consent degradation)
 * - ImeStyleSessionRouter (precedence, per-field override scope, server-style resolution)
 * - HomeTabSearchState (per-tab isolation, Bundle-equivalent save/restore & missing-key fallback)
 * - HomeListAudioPlayer (generation isolation on A->B switch, external lock safety, M1/M2 UI updates)
 */
public class Stage3RefactorTest {

    @Test
    public void streamingResamplerPassthroughDownsampleUpsampleAndNon16kRateChange() throws Exception {
        // 1. 16 kHz passthrough
        AudioChunker.StreamingLinearResampler r16 = new AudioChunker.StreamingLinearResampler(16_000);
        List<Float> out16 = new ArrayList<>();
        for (float v : new float[]{0.1f, -0.2f, 0.3f, 0.4f}) {
            assertTrue(r16.push(v, s -> {
                out16.add(s);
                return true;
            }));
        }
        assertEquals(4, out16.size());
        assertEquals(0.3f, out16.get(2), 1e-6f);

        // 2. 48 kHz -> 16 kHz (exact 3:1 decimation: indices 0, 3, 6)
        AudioChunker.StreamingLinearResampler r48 = new AudioChunker.StreamingLinearResampler(48_000);
        List<Float> out48 = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            assertTrue(r48.push((float) i, s -> {
                out48.add(s);
                return true;
            }));
        }
        assertEquals(3, out48.size());
        assertEquals(0f, out48.get(0), 1e-5f);
        assertEquals(3f, out48.get(1), 1e-5f);
        assertEquals(6f, out48.get(2), 1e-5f);

        // 3. 8 kHz -> 16 kHz (2:1 linear interpolation)
        AudioChunker.StreamingLinearResampler r8 = new AudioChunker.StreamingLinearResampler(8_000);
        List<Float> out8 = new ArrayList<>();
        for (float v : new float[]{0.0f, 1.0f, 3.0f}) {
            assertTrue(r8.push(v, s -> {
                out8.add(s);
                return true;
            }));
        }
        assertEquals(5, out8.size());
        assertEquals(0.0f, out8.get(0), 1e-5f);
        assertEquals(0.5f, out8.get(1), 1e-5f);
        assertEquals(1.0f, out8.get(2), 1e-5f);
        assertEquals(2.0f, out8.get(3), 1e-5f);
        assertEquals(3.0f, out8.get(4), 1e-5f);

        // 4. Mid-stream switch between TWO non-16kHz rates (48 kHz -> 8 kHz)
        // Leave r48 mid-fraction with a huge sentinel sample (100.0f); after switching
        // to 8 kHz, interpolation must reset completely without blending 100.0f.
        assertTrue(r48.push(100.0f, s -> true));
        r48.setSampleRate(8_000);
        assertEquals(8_000, r48.sampleRate());
        List<Float> afterSwitch = new ArrayList<>();
        for (float v : new float[]{0.0f, 2.0f}) {
            assertTrue(r48.push(v, s -> {
                afterSwitch.add(s);
                return true;
            }));
        }
        assertEquals(3, afterSwitch.size());
        assertEquals(0.0f, afterSwitch.get(0), 1e-5f);
        assertEquals(1.0f, afterSwitch.get(1), 1e-5f);
        assertEquals(2.0f, afterSwitch.get(2), 1e-5f);

        // 5. Early stop propagated when sink returns false
        assertFalse(r8.push(4.0f, s -> false));
    }

    @Test
    public void unifiedDecoderHandlesSequentialEarlyStopAndDiarizationBudget() throws Exception {
        // 1. Sequential decoder: natural completion stops early as soon as extractor.isDone()
        AudioChunker.Chunk singleChunk = new AudioChunker.Chunk(0, 4);
        List<float[]> delivered = new ArrayList<>();
        AudioChunker.SlidingChunkExtractor okExtractor = new AudioChunker.SlidingChunkExtractor(
                Collections.singletonList(singleChunk),
                (idx, chunk, samples) -> {
                    delivered.add(samples);
                    return true;
                });
        int[] samplesFed = {0};
        boolean okResult = AudioChunker.decodeSequential16kFromSource(consumer -> {
            consumer.onStreamOpened(1_000_000L, 100);
            for (int i = 0; i < 10 && !consumer.isDone(); i++) {
                samplesFed[0]++;
                if (!consumer.onSample(i * 0.1f)) {
                    return consumer.isDone();
                }
            }
            return true;
        }, okExtractor);
        assertTrue(okResult);
        assertEquals(1, delivered.size());
        assertEquals(4, samplesFed[0]);

        // 2. Sequential decoder: listener returning false causes decodeSequential16kFromSource to return false
        AudioChunker.SlidingChunkExtractor stopExtractor = new AudioChunker.SlidingChunkExtractor(
                Collections.singletonList(singleChunk),
                (idx, chunk, samples) -> false);
        boolean stoppedResult = AudioChunker.decodeSequential16kFromSource(consumer -> {
            consumer.onStreamOpened(1_000_000L, 100);
            for (int i = 0; i < 10 && !consumer.isDone(); i++) {
                if (!consumer.onSample(0.2f)) {
                    return consumer.isDone();
                }
            }
            return true;
        }, stopExtractor);
        assertFalse(stoppedResult);

        // 3. Full decode: diarizationMaxSamples < baseMaxSamples throws DiarizationBudgetExceededException
        try {
            AudioChunker.decodeTo16kMonoFromSource(consumer -> {
                consumer.onStreamOpened(1_000_000L, 100);
                for (int i = 0; i < 10; i++) {
                    consumer.onSample(0.5f);
                }
                return true;
            }, 5);
            fail("Expected DiarizationBudgetExceededException");
        } catch (AudioChunker.DiarizationBudgetExceededException expected) {
            // expected
        }

        // 4. Full decode: exceeding baseMaxSamples (no diarization cap) throws plain IOException
        try {
            AudioChunker.decodeTo16kMonoFromSource(consumer -> {
                consumer.onStreamOpened(1_000_000L, 4);
                for (int i = 0; i < 10; i++) {
                    consumer.onSample(0.5f);
                }
                return true;
            }, 0);
            fail("Expected IOException for baseMaxSamples overflow");
        } catch (AudioChunker.DiarizationBudgetExceededException wrong) {
            fail("Base limit overflow must not throw DiarizationBudgetExceededException");
        } catch (IOException expected) {
            // expected
        }
    }

    @Test
    public void deleteSlideSessionExercisesRealSelectCancelCommitAndMismatch() {
        FakeDeleteSlideEditor editor = new FakeDeleteSlideEditor("alpha beta gamma");
        ImeDeleteSlideSession session = new ImeDeleteSlideSession();

        // 1. Real select -> inProgress suppresses updates while dragging
        session.onSelect(editor, 7, 1);
        assertTrue(session.isInProgress());
        assertEquals(5, session.selectedChars()); // "gamma"
        assertEquals(11, editor.selStart);
        assertEquals(16, editor.selEnd);
        assertTrue(session.shouldSuppressSelectionUpdate(7, 11, 16));

        // 2. Real cancel -> restores cursor to 16 and suppresses (7, 16, 16) ONCE
        session.onCancel(editor, 7);
        assertFalse(session.isInProgress());
        assertEquals(16, editor.selStart);
        assertEquals(16, editor.selEnd);
        assertTrue(session.shouldSuppressSelectionUpdate(7, 16, 16));
        assertFalse(session.shouldSuppressSelectionUpdate(7, 16, 16));

        // 3. Real cancel followed by unrelated manual move clears pending suppression
        session.onSelect(editor, 7, 1);
        session.onCancel(editor, 7);
        assertFalse(session.shouldSuppressSelectionUpdate(7, 4, 4));
        assertFalse(session.shouldSuppressSelectionUpdate(7, 16, 16));

        // 4. Real cancel followed by event from a different session is NOT suppressed
        session.onSelect(editor, 7, 1);
        session.onCancel(editor, 7);
        assertFalse(session.shouldSuppressSelectionUpdate(8, 16, 16));

        // 5. Real cancel when setSelection fails does NOT arm suppression
        session.onSelect(editor, 7, 1);
        editor.failNextSetSelection = true;
        session.onCancel(editor, 7);
        assertFalse(session.shouldSuppressSelectionUpdate(7, 16, 16));
        editor.setSelection(16, 16);

        // 6. Real select -> commit deletes verified word and invokes beforeCommitEdit once
        AtomicInteger beforeCommitCalls = new AtomicInteger(0);
        session.onSelect(editor, 7, 1);
        assertTrue(session.onCommit(editor, 7, beforeCommitCalls::incrementAndGet));
        assertEquals(1, beforeCommitCalls.get());
        assertEquals("alpha beta ", editor.text.toString());
        assertFalse(session.isInProgress());

        // 7. Editor shifts selection between onSelect and onCommit -> commit refuses to delete
        session.onSelect(editor, 7, 1);
        editor.selStart = 0;
        editor.selEnd = 5;
        assertFalse(session.onCommit(editor, 7, beforeCommitCalls::incrementAndGet));
        assertEquals(1, beforeCommitCalls.get());
        assertEquals("alpha beta ", editor.text.toString());

        // 8. Editor immediately mismatches selection during onSelect -> rolls back & arms suppression
        editor.setSelection(editor.text.length(), editor.text.length());
        int rollbackPos = editor.text.length();
        editor.corruptNextSelection = true;
        session.onSelect(editor, 7, 1);
        assertEquals(rollbackPos, editor.selStart);
        assertEquals(rollbackPos, editor.selEnd);
        assertFalse(session.onCommit(editor, 7, beforeCommitCalls::incrementAndGet));
        assertEquals(1, beforeCommitCalls.get());
    }

    @Test
    public void fixObservationExtractorSlicesSingleLineAndHandlesFallback() {
        String text = "Hello world\nSecond line here";
        assertEquals("world", ImeFixObservationTracker.extractEditedSegment(text, 0, 6, 5));
        assertEquals("Second line here", ImeFixObservationTracker.extractEditedSegment(text, 0, 12, 6));
        assertNull(ImeFixObservationTracker.extractEditedSegment(text, 10, 5, 5));
        assertNull(ImeFixObservationTracker.extractEditedSegment(text, 0, 100, 5));

        assertEquals("last line", ImeFixObservationTracker.extractFromTextBefore("first\n  last line  "));
        assertNull(ImeFixObservationTracker.extractFromTextBefore("line\n   "));
    }

    @Test
    public void deferredCommitChecksSessionPrecheckSelectionAndConsentDegradation() {
        EditorTarget target = EditorTarget.of("com.example.chat", 42, 1, "", "");
        EditorTarget otherTarget = EditorTarget.of("com.example.chat", 99, 1, "", "");

        ImeDeferredCommit deferred = new ImeDeferredCommit(
                "Styled translation",
                "Raw transcript",
                10L,
                20L,
                "en",
                "https://api.example|model",
                target,
                3,
                5,
                new int[]{10, 10});

        assertTrue(deferred.matchesTarget(target));
        assertFalse(deferred.matchesTarget(otherTarget));

        // Precheck before querying live selection from editor
        assertTrue(deferred.matchesSession(5, true));
        assertFalse(deferred.matchesSession(6, true));
        assertFalse(deferred.matchesSession(5, false));

        assertTrue(deferred.canFlush(5, true, new int[]{10, 10}));
        assertFalse("Mismatched dictationSeq must block flush",
                deferred.canFlush(6, true, new int[]{10, 10}));
        assertFalse("Changed field must block flush",
                deferred.canFlush(5, false, new int[]{10, 10}));
        assertFalse("Moved cursor must block flush",
                deferred.canFlush(5, true, new int[]{11, 11}));
        assertFalse("Unknown live selection must block strict deferred flush",
                deferred.canFlush(5, true, null));

        // Consent degradation: both valid -> processed; either revoked -> raw fallback.
        assertEquals("Styled translation", deferred.resolveText(true, true));
        assertEquals("Raw transcript", deferred.resolveText(false, true));
        assertEquals("Raw transcript", deferred.resolveText(true, false));

        deferred.rebindSession(9);
        assertEquals(9, deferred.session);
    }

    @Test
    public void styleSessionRouterEnforcesPrecedenceAndFieldScopedOverrides() {
        ImeStyleSessionRouter router = new ImeStyleSessionRouter();
        AppStyleRules.Rule messengerRule = new AppStyleRules.Rule(
                "com.example.msg", "Messenger", AppStyleRules.MODE_STYLE, 2);
        AppStyleRules.Rule bankLocalRule = new AppStyleRules.Rule(
                "com.example.bank", "Bank", AppStyleRules.MODE_LOCAL, 0);

        EditorTarget field1 = EditorTarget.of("com.example.msg", 101, 1, "", "");
        EditorTarget field2 = EditorTarget.of("com.example.msg", 202, 1, "", "");
        EditorTarget bankField = EditorTarget.of("com.example.bank", 101, 1, "", "");

        // Enter Messenger field1 with saved rule style=2.
        assertTrue(router.onEditorTargetStarted("com.example.msg", field1, true, false, false, messengerRule));
        assertTrue(router.effectiveProcessingEnabled(false, true));
        assertEquals(2, router.effectiveStyleIndex(false, 0));
        // Password editor always forces local-only regardless of rule or override.
        assertFalse(router.effectiveProcessingEnabled(true, true));

        // Manual M2 override to local on field1.
        router.setManualOverride(true, -1, field1);
        assertFalse(router.effectiveProcessingEnabled(false, true));

        // Rotation on the SAME field1 preserves manual override.
        assertFalse(router.onEditorTargetStarted("com.example.msg", field1, true, true, false, messengerRule));
        assertTrue(router.hasManualOverride());
        assertFalse(router.effectiveProcessingEnabled(false, true));

        // Moving to a DIFFERENT field2 inside the same app clears override even during rotation grace!
        assertFalse(router.onEditorTargetStarted("com.example.msg", field2, true, true, false, messengerRule));
        assertFalse(router.hasManualOverride());
        assertTrue(router.effectiveProcessingEnabled(false, true));
        assertEquals(2, router.effectiveStyleIndex(false, 0));

        // Preserves app rule style when enabling server without explicit style index.
        assertEquals(2, router.resolveOverrideStyleForServer(-1, 0));
        assertEquals(3, router.resolveOverrideStyleForServer(3, 0));

        // Switching to a local-rule app uses global style fallback when lifting local override.
        assertTrue(router.onEditorTargetStarted("com.example.bank", bankField, true, false, false, bankLocalRule));
        assertFalse(router.effectiveProcessingEnabled(false, true));
        assertEquals(1, router.resolveOverrideStyleForServer(-1, 1));
    }

    @Test
    public void homeTabSearchStateIsolatesTabsAndRoundTripsSavedState() {
        String[] queryKeys = {"q_rec", "q_notes", "q_dlg"};
        String[] openKeys = {"search_open_rec", "search_open_notes", "search_open_dlg"};

        HomeTabSearchState state = new HomeTabSearchState();
        state.setOpen(HomeActivity.TAB_RECORDINGS, true);
        state.setQuery(HomeActivity.TAB_RECORDINGS, "budget");
        state.setOpen(HomeActivity.TAB_NOTES, false);
        state.setQuery(HomeActivity.TAB_NOTES, "draft");
        state.setOpen(HomeActivity.TAB_DIALOGUES, true);
        state.setQuery(HomeActivity.TAB_DIALOGUES, "airport");

        // Save into key-value maps simulating Android Bundle
        Map<String, String> savedStrings = new HashMap<>();
        Map<String, Boolean> savedBooleans = new HashMap<>();
        state.saveTo(savedStrings::put, savedBooleans::put, queryKeys, openKeys);

        HomeTabSearchState restored = new HomeTabSearchState();
        restored.restoreFrom(
                (k, def) -> savedStrings.containsKey(k) ? savedStrings.get(k) : def,
                (k, def) -> savedBooleans.containsKey(k) ? savedBooleans.get(k) : def,
                queryKeys, openKeys);
        assertTrue(restored.isOpen(HomeActivity.TAB_RECORDINGS));
        assertEquals("budget", restored.getQuery(HomeActivity.TAB_RECORDINGS));
        assertFalse("Explicit closed state must be preserved even with query",
                restored.isOpen(HomeActivity.TAB_NOTES));
        assertEquals("draft", restored.getQuery(HomeActivity.TAB_NOTES));
        assertTrue(restored.isOpen(HomeActivity.TAB_DIALOGUES));
        assertEquals("airport", restored.getQuery(HomeActivity.TAB_DIALOGUES));

        // Legacy saved state without open keys falls back to !query.isEmpty()
        savedBooleans.clear();
        savedStrings.put("q_notes", "");
        HomeTabSearchState legacy = new HomeTabSearchState();
        legacy.restoreFrom(
                (k, def) -> savedStrings.containsKey(k) ? savedStrings.get(k) : def,
                (k, def) -> savedBooleans.containsKey(k) ? savedBooleans.get(k) : def,
                queryKeys, openKeys);
        assertTrue(legacy.isOpen(HomeActivity.TAB_RECORDINGS));
        assertFalse(legacy.isOpen(HomeActivity.TAB_NOTES));
        assertTrue(legacy.isOpen(HomeActivity.TAB_DIALOGUES));

        // Settings tab (index 3) is non-searchable and must safely be a no-op.
        state.setOpen(HomeActivity.TAB_SETTINGS, true);
        state.setQuery(HomeActivity.TAB_SETTINGS, "ignored");
        assertFalse(state.isOpen(HomeActivity.TAB_SETTINGS));
        assertEquals("", state.getQuery(HomeActivity.TAB_SETTINGS));

        state.close(HomeActivity.TAB_RECORDINGS);
        assertFalse(state.isOpen(HomeActivity.TAB_RECORDINGS));
        assertEquals("", state.getQuery(HomeActivity.TAB_RECORDINGS));
        assertEquals("airport", state.getQuery(HomeActivity.TAB_DIALOGUES));
    }

    @Test
    public void homeListAudioPlayerIsolatesStaleCallbacksProtectsExternalLockAndNotifiesFailures()
            throws Exception {
        File fileA = File.createTempFile("voxflow_track_a_", ".m4a");
        File fileB = File.createTempFile("voxflow_track_b_", ".m4a");
        File missing = new File(fileA.getParentFile(), "voxflow_missing_" + System.nanoTime() + ".m4a");
        try {
            FakePlaybackBackend backend = new FakePlaybackBackend();
            AtomicInteger uiChanges = new AtomicInteger(0);
            HomeListAudioPlayer player = new HomeListAudioPlayer(backend, uiChanges::incrementAndGet);

            // 1. Idle stop() must NOT release an external Owner.PLAYER lock (e.g. RecordingDetailActivity)
            player.stop();
            player.stop();
            assertEquals(0, backend.releasePlaybackCalls);
            assertEquals(0, backend.abandonFocusCalls);

            // 2. Start track A, then switch to track B; stale A focus-loss, completion, and ticker must NOT stop B
            player.toggle(1L, fileA);
            assertTrue(player.isPlayingEntry(1L));
            assertEquals(1, backend.acquirePlaybackCalls);
            assertEquals(1, uiChanges.get());
            Runnable staleFocusA = backend.lastFocusLostCallback;
            Runnable staleCompleteA = backend.lastHandle.completionListener;
            Runnable staleTickerA = backend.lastPostedMain;
            assertNotNull(staleFocusA);
            assertNotNull(staleCompleteA);
            assertNotNull(staleTickerA);

            player.toggle(2L, fileB);
            assertTrue(player.isPlayingEntry(2L));
            assertEquals(2, backend.acquirePlaybackCalls);
            assertEquals(1, backend.releasePlaybackCalls);
            int uiAfterB = uiChanges.get();
            int delayedBeforeStaleTicker = backend.postDelayedCalls;

            // Deliver stale callbacks and stale ticker from track A after B is playing
            staleFocusA.run();
            staleCompleteA.run();
            staleTickerA.run();
            assertTrue("Stale callbacks from A must not stop track B", player.isPlayingEntry(2L));
            assertEquals("Stale callbacks from A must not release B's lock", 1, backend.releasePlaybackCalls);
            assertEquals("Stale callbacks from A must not trigger UI refresh", uiAfterB, uiChanges.get());
            assertEquals("Stale ticker from A must not reschedule itself",
                    delayedBeforeStaleTicker, backend.postDelayedCalls);

            // Active B focus loss DOES stop B and release lock exactly once
            backend.lastFocusLostCallback.run();
            assertFalse(player.isPlaying());
            assertEquals(2, backend.releasePlaybackCalls);
            assertEquals(uiAfterB + 1, uiChanges.get());

            // Repeated stop() after focus-loss does NOT double-release another player's lock
            player.stop();
            assertEquals(2, backend.releasePlaybackCalls);

            // 3. M1: Tapping missing track while A is playing stops A, refreshes UI, never acquires lock
            player.toggle(1L, fileA);
            assertTrue(player.isPlayingEntry(1L));
            int acquiresBeforeMissing = backend.acquirePlaybackCalls;
            int uiBeforeMissing = uiChanges.get();
            player.toggle(99L, missing);
            assertFalse("Tapping missing file must stop currently playing track A", player.isPlaying());
            assertEquals(acquiresBeforeMissing, backend.acquirePlaybackCalls);
            assertEquals(uiBeforeMissing + 1, uiChanges.get());
            assertEquals(R.string.recorder_error_no_audio, backend.lastToastRes);

            // 4. M2: Failed switch A -> B due to arbiter rejection stops A and refreshes UI
            player.toggle(1L, fileA);
            assertTrue(player.isPlayingEntry(1L));
            backend.failNextAcquire = true;
            int uiBeforeArbiterFail = uiChanges.get();
            player.toggle(2L, fileB);
            assertFalse(player.isPlaying());
            assertEquals("UI must refresh so stopped track A resets its button",
                    uiBeforeArbiterFail + 1, uiChanges.get());
            assertEquals(1, backend.conflictToasts);

            // 5. M2: Failed switch A -> B due to prepare IOException stops A, releases lock, refreshes UI
            player.toggle(1L, fileA);
            assertTrue(player.isPlayingEntry(1L));
            backend.failNextPrepare = true;
            int uiBeforePrepareFail = uiChanges.get();
            int releasesBeforePrepareFail = backend.releasePlaybackCalls;
            player.toggle(2L, fileB);
            assertFalse(player.isPlaying());
            assertEquals(releasesBeforePrepareFail + 2, backend.releasePlaybackCalls);
            assertEquals("UI must refresh after failed prepare of track B",
                    uiBeforePrepareFail + 1, uiChanges.get());
            assertEquals(R.string.recorder_error_decode, backend.lastToastRes);

            // 6. I2b: Audio focus denied (requestAudioFocus returns false) stops A, releases handle & lock, notifies UI
            player.toggle(1L, fileA);
            assertTrue(player.isPlayingEntry(1L));
            backend.denyNextFocus = true;
            int uiBeforeFocusDeny = uiChanges.get();
            int releasesBeforeFocusDeny = backend.releasePlaybackCalls;
            player.toggle(2L, fileB);
            assertFalse("Playback must not start when audio focus is denied", player.isPlaying());
            assertTrue("Prepared handle must be released on focus denial", backend.lastHandle.released);
            assertFalse("start() must not be called on focus denial", backend.lastHandle.started);
            assertEquals(releasesBeforeFocusDeny + 2, backend.releasePlaybackCalls);
            assertEquals(uiBeforeFocusDeny + 1, uiChanges.get());
            assertEquals(R.string.audio_conflict_busy, backend.lastToastRes);

            // 7. Synchronous focus loss inside requestAudioFocus releases handle & lock without starting playback
            backend.syncLoseFocusNext = true;
            int uiBeforeSyncLoss = uiChanges.get();
            int releasesBeforeSyncLoss = backend.releasePlaybackCalls;
            player.toggle(1L, fileA);
            assertFalse(player.isPlaying());
            assertTrue(backend.lastHandle.released);
            assertFalse(backend.lastHandle.started);
            assertEquals(releasesBeforeSyncLoss + 1, backend.releasePlaybackCalls);
            assertEquals(uiBeforeSyncLoss + 1, uiChanges.get());

            // 8. start() throwing RuntimeException cleans up player, focus, lock, and refreshes UI
            player.toggle(1L, fileA);
            assertTrue(player.isPlayingEntry(1L));
            backend.failNextStart = true;
            int uiBeforeStartFail = uiChanges.get();
            int releasesBeforeStartFail = backend.releasePlaybackCalls;
            player.toggle(2L, fileB);
            assertFalse(player.isPlaying());
            assertTrue(backend.lastHandle.released);
            assertEquals(releasesBeforeStartFail + 2, backend.releasePlaybackCalls);
            assertEquals(uiBeforeStartFail + 1, uiChanges.get());
            assertEquals(R.string.recorder_error_decode, backend.lastToastRes);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            fileA.delete();
            //noinspection ResultOfMethodCallIgnored
            fileB.delete();
        }
    }

    @Test
    public void realMicrophoneArbiterLeasesIsolateDistinctPlayerInstances() throws Exception {
        File fileA = File.createTempFile("voxflow_real_arbiter_", ".m4a");
        // Ensure clean state before test
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        try {
            // 1. RecordingDetailActivity acquires legacy Owner.PLAYER lock
            assertTrue(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER));

            // 2. HomeListAudioPlayer wired to REAL MicrophoneArbiter cannot alias or steal that lock
            RealArbiterPlaybackBackend homeBackend = new RealArbiterPlaybackBackend();
            AtomicInteger uiChanges = new AtomicInteger(0);
            HomeListAudioPlayer homePlayer = new HomeListAudioPlayer(homeBackend, uiChanges::incrementAndGet);
            homePlayer.toggle(10L, fileA);
            assertFalse("HomeListAudioPlayer must not start while RecordingDetailActivity owns PLAYER",
                    homePlayer.isPlaying());
            assertEquals(MicrophoneArbiter.Conflict.OTHER_BUSY, homeBackend.lastConflict);

            // Stopping idle homePlayer must leave RecordingDetailActivity's lock intact
            homePlayer.stop();
            assertEquals(MicrophoneArbiter.Owner.PLAYER, MicrophoneArbiter.currentMicOwner());

            // 3. Release RecordingDetailActivity -> HomeListAudioPlayer can now acquire its own lease
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());

            homePlayer.toggle(10L, fileA);
            assertTrue(homePlayer.isPlayingEntry(10L));
            assertEquals(MicrophoneArbiter.Owner.PLAYER, MicrophoneArbiter.currentMicOwner());

            // 4. While HomeListAudioPlayer holds a lease:
            //    - Another lease request is refused
            assertEquals(0L, MicrophoneArbiter.tryAcquirePlaybackLease(MicrophoneArbiter.Owner.PLAYER));
            //    - Legacy RecordingDetailActivity acquire is refused (cannot alias leased PLAYER)
            assertFalse(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER));
            assertEquals(MicrophoneArbiter.Conflict.OTHER_BUSY,
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.PLAYER));
            //    - Legacy releasePlayback(PLAYER) cannot steal HomeListAudioPlayer's lease
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
            assertEquals(MicrophoneArbiter.Owner.PLAYER, MicrophoneArbiter.currentMicOwner());
            //    - Wrong lease token cannot release HomeListAudioPlayer's lease
            assertFalse(MicrophoneArbiter.releasePlaybackLease(
                    MicrophoneArbiter.Owner.PLAYER, homeBackend.lastAcquiredToken + 999L));
            assertEquals(MicrophoneArbiter.Owner.PLAYER, MicrophoneArbiter.currentMicOwner());

            // 5. HomeListAudioPlayer.stop() releases its own exact lease cleanly
            homePlayer.stop();
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertTrue(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER));
        } finally {
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
            //noinspection ResultOfMethodCallIgnored
            fileA.delete();
        }
    }

    @Test
    public void audioFocusPauserAbandonsRejectedRequestsWithoutLeakingListenersOrNoisyReceiver() {
        FakeFocusDriver driver = new FakeFocusDriver();
        AudioFocusPauser pauser = new AudioFocusPauser(driver);
        AudioFocusPauser.InterruptionListener listener = headset -> {};

        // 1. Repeated focus denials must abandon every registered request and never register noisy receiver
        driver.nextResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        for (int i = 1; i <= 3; i++) {
            assertFalse(pauser.requestForPlayback(null, listener));
            assertEquals("Rejected focus request must be abandoned immediately to avoid AOSP listener leak",
                    0, driver.registeredListeners.size());
            assertEquals(i, driver.abandonCalls);
            assertEquals(0, driver.registerNoisyCalls);
            assertFalse(driver.noisyRegistered);
            assertFalse(pauser.hasActiveFocusRequest());
        }

        // 2. Exception thrown directly by requestFocus() after AOSP registers the listener must still abandon it
        driver.throwOnRequest = true;
        assertFalse(pauser.requestForPlayback(null, listener));
        assertEquals("Request that threw after registering listener must be abandoned",
                0, driver.registeredListeners.size());
        assertFalse(pauser.hasActiveFocusRequest());
        assertFalse(driver.noisyRegistered);
        driver.throwOnRequest = false;

        // 3. Even if abandonAudioFocusRequest throws on denial, local activeRequest is cleared in finally
        driver.throwOnAbandon = true;
        int abandonCallsBeforeThrow = driver.abandonCalls;
        assertFalse(pauser.requestForPlayback(null, listener));
        assertEquals(abandonCallsBeforeThrow + 1, driver.abandonCalls);
        assertFalse("Local focus reference must be cleared in finally even when abandonFocus throws",
                pauser.hasActiveFocusRequest());
        assertFalse(driver.noisyRegistered);
        // Simulate external framework cleanup separately before next assertion
        assertEquals(1, driver.registeredListeners.size());
        driver.throwOnAbandon = false;
        driver.registeredListeners.clear();

        // 4. Subsequent granted request retains listener + registers noisy receiver until abandon()
        driver.nextResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        assertTrue(pauser.requestForPlayback(null, listener));
        assertEquals(1, driver.registeredListeners.size());
        assertTrue(driver.noisyRegistered);
        assertTrue(pauser.hasActiveFocusRequest());

        pauser.abandon(null);
        assertEquals(0, driver.registeredListeners.size());
        assertFalse(driver.noisyRegistered);
        assertFalse(pauser.hasActiveFocusRequest());
    }

    @Test
    public void recordingDetailAndDialogueTtsAbortPlaybackAndReleaseArbiterOnFocusDenial() {
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
        MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        try {
            FakeFocusDriver driver = new FakeFocusDriver();
            driver.nextResult = AudioManager.AUDIOFOCUS_REQUEST_FAILED;
            AudioFocusPauser deniedPauser = new AudioFocusPauser(driver);

            // 1. RecordingDetailActivity path: focus denial releases PLAYER lock and runs preview/UI cleanup
            assertTrue(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.PLAYER));
            AtomicInteger detailCleanupCalls = new AtomicInteger(0);
            assertFalse(RecordingDetailActivity.acquirePlaybackFocusForDetail(
                    deniedPauser, null, headset -> {}, detailCleanupCalls::incrementAndGet));
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertEquals(1, detailCleanupCalls.get());
            assertEquals(0, driver.registeredListeners.size());
            assertFalse(driver.noisyRegistered);

            // 2. DialogueTts path: focus denial releases DIALOGUE_TTS lock and invokes stop cleanup
            assertTrue(MicrophoneArbiter.tryAcquirePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS));
            AtomicInteger ttsStopCalls = new AtomicInteger(0);
            assertFalse(DialogueTts.acquirePlaybackFocusForTts(
                    deniedPauser, null, headset -> {}, ttsStopCalls::incrementAndGet));
            assertEquals(MicrophoneArbiter.Owner.NONE, MicrophoneArbiter.currentMicOwner());
            assertEquals(1, ttsStopCalls.get());
            assertEquals(0, driver.registeredListeners.size());
            assertFalse(driver.noisyRegistered);
        } finally {
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.PLAYER);
            MicrophoneArbiter.releasePlayback(MicrophoneArbiter.Owner.DIALOGUE_TTS);
        }
    }

    private static final class FakeFocusDriver implements AudioFocusPauser.FocusDriver {
        int nextResult = AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
        boolean throwOnRequest = false;
        boolean throwOnAbandon = false;
        int nextId = 1;
        int abandonCalls = 0;
        int registerNoisyCalls = 0;
        boolean noisyRegistered = false;
        final Set<Object> registeredListeners = new HashSet<>();

        @Override
        public Object buildRequest(int focusGain, AudioFocusPauser.InterruptionListener listener) {
            return "req-" + (nextId++);
        }

        @Override
        public int requestFocus(Object request) {
            // Mirror AOSP AudioManager: listener is registered before service call even when denied.
            registeredListeners.add(request);
            if (throwOnRequest) {
                throw new IllegalStateException("Synthetic requestAudioFocus failure");
            }
            return nextResult;
        }

        @Override
        public void abandonFocus(Object request) {
            abandonCalls++;
            if (throwOnAbandon) {
                throw new IllegalStateException("Synthetic abandon failure");
            }
            registeredListeners.remove(request);
        }

        @Override
        public void registerNoisy(AudioFocusPauser.InterruptionListener listener) {
            registerNoisyCalls++;
            noisyRegistered = true;
        }

        @Override
        public void unregisterNoisy() {
            noisyRegistered = false;
        }
    }

    private static final class FakeDeleteSlideEditor implements ImeDeleteSlideSession.EditorOps {
        final StringBuilder text;
        int selStart;
        int selEnd;
        boolean failNextSetSelection = false;
        boolean corruptNextSelection = false;

        FakeDeleteSlideEditor(String initial) {
            this.text = new StringBuilder(initial);
            this.selStart = initial.length();
            this.selEnd = initial.length();
        }

        @Override
        public int readCollapsedAbsoluteCursor() {
            return selStart == selEnd ? selStart : -1;
        }

        @Override
        public CharSequence getTextBeforeCursor(int n) {
            int start = Math.max(0, selStart - n);
            return text.substring(start, selStart);
        }

        @Override
        public boolean setSelection(int start, int end) {
            if (failNextSetSelection) {
                failNextSetSelection = false;
                return false;
            }
            if (corruptNextSelection) {
                corruptNextSelection = false;
                selStart = 0;
                selEnd = Math.min(2, text.length());
                return true;
            }
            selStart = start;
            selEnd = end;
            return true;
        }

        @Override
        public CharSequence getSelectedText() {
            if (selStart < 0 || selEnd <= selStart || selEnd > text.length()) return "";
            return text.substring(selStart, selEnd);
        }

        @Override
        public int[] readAbsoluteSelection() {
            return new int[]{selStart, selEnd};
        }

        @Override
        public void commitEmpty() {
            if (selEnd > selStart) {
                text.delete(selStart, selEnd);
                selEnd = selStart;
            }
        }
    }

    private static final class FakePlaybackHandle implements HomeListAudioPlayer.PlaybackHandle {
        Runnable completionListener;
        boolean started = false;
        boolean playing = false;
        boolean released = false;
        boolean failStart = false;

        @Override
        public void setOnCompletionListener(Runnable listener) {
            this.completionListener = listener;
        }

        @Override
        public void start() {
            if (failStart) {
                throw new IllegalStateException("Synthetic start failure");
            }
            started = true;
            playing = true;
        }

        @Override
        public int getDuration() {
            return 10_000;
        }

        @Override
        public int getCurrentPosition() {
            return 1_000;
        }

        @Override
        public boolean isPlaying() {
            return playing;
        }

        @Override
        public void stopAndRelease() {
            playing = false;
            released = true;
        }
    }

    private static final class FakePlaybackBackend implements HomeListAudioPlayer.PlaybackBackend {
        boolean blockedByRecorder = false;
        boolean failNextAcquire = false;
        boolean failNextPrepare = false;
        boolean failNextStart = false;
        boolean denyNextFocus = false;
        boolean syncLoseFocusNext = false;
        long nextToken = 1L;
        int acquirePlaybackCalls = 0;
        int releasePlaybackCalls = 0;
        int abandonFocusCalls = 0;
        int conflictToasts = 0;
        int postDelayedCalls = 0;
        int lastToastRes = 0;
        Runnable lastFocusLostCallback;
        Runnable lastPostedMain;
        FakePlaybackHandle lastHandle;

        @Override
        public boolean isPlaybackBlockedByRecorder() {
            return blockedByRecorder;
        }

        @Override
        public long tryAcquirePlaybackLease() {
            if (failNextAcquire) {
                failNextAcquire = false;
                return 0L;
            }
            acquirePlaybackCalls++;
            return nextToken++;
        }

        @Override
        public void releasePlaybackLease(long token) {
            releasePlaybackCalls++;
        }

        @Override
        public boolean requestAudioFocus(Runnable onFocusLost) {
            lastFocusLostCallback = onFocusLost;
            if (syncLoseFocusNext) {
                syncLoseFocusNext = false;
                onFocusLost.run();
                return false;
            }
            if (denyNextFocus) {
                denyNextFocus = false;
                return false;
            }
            return true;
        }

        @Override
        public void abandonAudioFocus() {
            abandonFocusCalls++;
        }

        @Override
        public HomeListAudioPlayer.PlaybackHandle createAndPrepare(File file) throws IOException {
            if (failNextPrepare) {
                failNextPrepare = false;
                throw new IOException("Synthetic decode error");
            }
            lastHandle = new FakePlaybackHandle();
            if (failNextStart) {
                failNextStart = false;
                lastHandle.failStart = true;
            }
            return lastHandle;
        }

        @Override
        public void postMain(Runnable r) {
            lastPostedMain = r;
        }

        @Override
        public void postDelayed(Runnable r, long delayMs) {
            postDelayedCalls++;
        }

        @Override
        public void removeCallbacks(Runnable r) {}

        @Override
        public void showToast(int stringRes) {
            lastToastRes = stringRes;
        }

        @Override
        public void showConflictToast(long heldLeaseToken) {
            conflictToasts++;
        }
    }

    private static final class RealArbiterPlaybackBackend implements HomeListAudioPlayer.PlaybackBackend {
        long lastAcquiredToken = 0L;
        MicrophoneArbiter.Conflict lastConflict = MicrophoneArbiter.Conflict.NONE;

        @Override
        public boolean isPlaybackBlockedByRecorder() {
            return MicrophoneArbiter.isPlaybackBlockedByRecorder();
        }

        @Override
        public long tryAcquirePlaybackLease() {
            long token = MicrophoneArbiter.tryAcquirePlaybackLease(MicrophoneArbiter.Owner.PLAYER);
            if (token > 0L) {
                lastAcquiredToken = token;
            }
            return token;
        }

        @Override
        public void releasePlaybackLease(long token) {
            MicrophoneArbiter.releasePlaybackLease(MicrophoneArbiter.Owner.PLAYER, token);
        }

        @Override
        public boolean requestAudioFocus(Runnable onFocusLost) {
            return true;
        }

        @Override
        public void abandonAudioFocus() {}

        @Override
        public HomeListAudioPlayer.PlaybackHandle createAndPrepare(File file) {
            return new FakePlaybackHandle();
        }

        @Override
        public void postMain(Runnable r) {}

        @Override
        public void postDelayed(Runnable r, long delayMs) {}

        @Override
        public void removeCallbacks(Runnable r) {}

        @Override
        public void showToast(int stringRes) {}

        @Override
        public void showConflictToast(long heldLeaseToken) {
            lastConflict = MicrophoneArbiter.checkAvailabilityForLease(
                    MicrophoneArbiter.Owner.PLAYER, heldLeaseToken);
        }
    }
}
