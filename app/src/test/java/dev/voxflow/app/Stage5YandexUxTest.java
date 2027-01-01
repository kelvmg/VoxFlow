package dev.voxflow.app;

import android.text.InputType;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * JVM unit tests for v0.41.0 keyboard UX improvements (Option C 244dp + Yandex-inspired ergonomics)
 * and R1 audit regression coverage:
 * - Context-aware input surface selection (Phone/Number numpad, Password -> Letters, normal -> Default)
 * - Double-space to ". " controller (timing, exact cursor/session, selection, password, URLs/domains/decimals)
 * - Privacy-safe ImeClipboardStore.Core (private field capture blocking, suppression on unblock,
 *   no resurrection after remove/clear/TTL expiry, active-check before paste, pin persistence)
 * - Horizontal arrow selection math (forward, backward, shrink, non-zero startOffset, UTF-16 surrogates)
 * - Safe single-word deletion tri-state (DELETED vs UNSUPPORTED vs ABORTED_MISMATCH)
 * - EmojiPalette.History (MRU promotion, deduplication, default fallback preservation)
 * - Option C enlarged 1..0 top digit row, 11-key RU layout, symbol layer (? ! ,), punctuation popup math
 */
public class Stage5YandexUxTest {

    @Test
    public void inputSurfaceResolutionSelectsNumpadForNumbersPhoneAndLettersForPasswords() {
        assertEquals(ImeKeyboardPrefs.SURFACE_PHONE_NUMPAD,
                ImeKeyboardPrefs.resolveSurfaceForInputType(InputType.TYPE_CLASS_PHONE));
        assertEquals(ImeKeyboardPrefs.SURFACE_NUMBER_NUMPAD,
                ImeKeyboardPrefs.resolveSurfaceForInputType(InputType.TYPE_CLASS_NUMBER));
        assertEquals(ImeKeyboardPrefs.SURFACE_NUMBER_NUMPAD,
                ImeKeyboardPrefs.resolveSurfaceForInputType(
                        InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD));
        assertEquals(ImeKeyboardPrefs.SURFACE_NUMBER_NUMPAD,
                ImeKeyboardPrefs.resolveSurfaceForInputType(InputType.TYPE_CLASS_DATETIME));

        assertEquals(ImeKeyboardPrefs.SURFACE_LETTERS,
                ImeKeyboardPrefs.resolveSurfaceForInputType(
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD));
        assertEquals(ImeKeyboardPrefs.SURFACE_LETTERS,
                ImeKeyboardPrefs.resolveSurfaceForInputType(
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD));
        assertEquals(ImeKeyboardPrefs.SURFACE_LETTERS,
                ImeKeyboardPrefs.resolveSurfaceForInputType(
                        InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));

        assertEquals(ImeKeyboardPrefs.SURFACE_DEFAULT,
                ImeKeyboardPrefs.resolveSurfaceForInputType(InputType.TYPE_CLASS_TEXT));
        assertEquals(ImeKeyboardPrefs.SURFACE_DEFAULT,
                ImeKeyboardPrefs.resolveSurfaceForInputType(InputType.TYPE_NULL));
    }

    @Test
    public void doubleSpacePeriodRequiresExactCursorSessionCollapsedSelectionAndNonPassword() {
        ImeKeyboardPrefs.DoubleSpacePeriodController ctrl =
                new ImeKeyboardPrefs.DoubleSpacePeriodController();

        // 1. Happy path: first space armed at pos 7, second space at pos 7 within 450 ms converts
        ctrl.armFirstSpace(1000L, 1, 7);
        assertTrue(ctrl.shouldConvertSecondSpace(1450L, 1, new int[]{7, 7}, "Привет ", true, false));
        // Third immediate space must NOT convert again (armed state cleared + trailing ". ")
        assertFalse(ctrl.shouldConvertSecondSpace(1500L, 1, new int[]{8, 8}, "Привет. ", true, false));

        // 2. Cursor moved to another space within 450 ms -> rejected
        ctrl.armFirstSpace(2000L, 1, 7);
        assertFalse(ctrl.shouldConvertSecondSpace(2100L, 1, new int[]{3, 3}, "да ", true, false));

        // 3. Active selection (selStart != selEnd) -> rejected so selection is never replaced
        ctrl.armFirstSpace(3000L, 1, 7);
        assertFalse(ctrl.shouldConvertSecondSpace(3100L, 1, new int[]{7, 10}, "Привет ", true, false));

        // 4. Missing coordinates (null) -> rejected safely
        ctrl.armFirstSpace(3200L, 1, 7);
        assertFalse(ctrl.shouldConvertSecondSpace(3300L, 1, null, "Привет ", true, false));

        // 5. Session changed -> rejected
        ctrl.armFirstSpace(3400L, 1, 7);
        assertFalse(ctrl.shouldConvertSecondSpace(3500L, 2, new int[]{7, 7}, "Привет ", true, false));

        // 6. Password field -> rejected
        ctrl.armFirstSpace(3600L, 1, 7);
        assertFalse(ctrl.shouldConvertSecondSpace(3700L, 1, new int[]{7, 7}, "secret ", true, true));

        // 7. Outside 450 ms window (451 ms) -> rejected
        ctrl.armFirstSpace(4000L, 1, 6);
        assertFalse(ctrl.shouldConvertSecondSpace(4451L, 1, new int[]{6, 6}, "hello ", true, false));

        // 8. Non-space input breaks double-space sequence
        ctrl.armFirstSpace(5000L, 1, 3);
        ctrl.onNonSpaceInput();
        assertFalse(ctrl.shouldConvertSecondSpace(5100L, 1, new int[]{3, 3}, "ok ", true, false));

        // 9. Disabled flag never converts
        ctrl.armFirstSpace(6000L, 1, 5);
        assertFalse(ctrl.shouldConvertSecondSpace(6100L, 1, new int[]{5, 5}, "test ", false, false));

        // 10. Rejects URLs, domains, decimals, emails, double spaces, and existing punctuation
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("https://example.org "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("example.org "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("path/to/file "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("3.14 "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("user@example.org "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("word  "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("word. "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("word, "));
        assertFalse(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace(" "));
        assertTrue(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("123 "));
        assertTrue(ImeKeyboardPrefs.DoubleSpacePeriodController.canConvertTrailingSpace("слово "));
    }

    @Test
    public void clipboardStoreEnforcesPrivacyDeduplicationNoResurrectionAndExpiry() {
        AtomicLong clock = new AtomicLong(10_000L);
        List<List<String>> persistedSnapshots = new ArrayList<>();
        final String[] persistedLastKey = {null};
        ImeClipboardStore.Core store = new ImeClipboardStore.Core(
                clock::get,
                pins -> persistedSnapshots.add(new ArrayList<>(pins)),
                Collections.singletonList("Pinned address"),
                null,
                key -> persistedLastKey[0] = key);

        // Core starts fail-closed (captureBlocked == true) until an allowed editor unblocks it
        assertTrue(store.isCaptureBlocked());
        assertFalse(store.observeSystemClip("ts:0", "before-allowed-editor", false, false));
        store.setCaptureBlocked(false);

        assertEquals(1, store.totalCount());
        assertTrue(store.listAll().get(0).pinned);

        // Sensitive clips are always rejected
        assertFalse(store.observeSystemClip("ts:1", "super-secret-123", true, true));
        assertEquals(1, store.totalCount());

        // Blank or oversized clips are rejected
        assertFalse(store.observeSystemClip("ts:2", "   \n  ", false, true));
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i <= ImeClipboardStore.MAX_CLIP_CHARS; i++) huge.append('a');
        assertFalse(store.observeSystemClip("ts:3", huge.toString(), false, true));

        // Private/password field blocks capture AND suppresses clip across passive refresh,
        // delayed change callbacks, AND service restart (persisted opaque key)
        store.setCaptureBlocked(true);
        assertFalse(store.observeSystemClip("ts:4", "my-password-token", false, true));
        store.setCaptureBlocked(false);
        assertFalse(store.observeSystemClip("ts:4", "my-password-token", false, false));
        assertFalse(store.observeSystemClip("ts:4", "my-password-token", false, true));
        assertFalse(store.containsActive("my-password-token"));
        assertEquals("ts:4", persistedLastKey[0]);

        // Service restart with persistedLastKey refuses to retroactively import suppressed clip
        ImeClipboardStore.Core restartedStore = new ImeClipboardStore.Core(
                clock::get, null, Collections.emptyList(), persistedLastKey[0], null);
        restartedStore.setCaptureBlocked(false);
        assertFalse(restartedStore.observeSystemClip("ts:4", "my-password-token", false, false));
        assertFalse(restartedStore.containsActive("my-password-token"));

        // Timestamp-less clip uses salted SHA-256 hash (no plaintext retained) and blocks delayed callback
        String opaqueHash = ImeClipboardStore.hashClipKey("test-salt", "secret-without-ts");
        assertTrue(opaqueHash.startsWith("h:"));
        assertFalse(opaqueHash.contains("secret-without-ts"));
        store.setCaptureBlocked(true);
        store.suppressSystemClip(opaqueHash);
        store.setCaptureBlocked(false);
        assertFalse(store.observeSystemClip(opaqueHash, "secret-without-ts", false, false));
        assertFalse(store.observeSystemClip(opaqueHash, "secret-without-ts", false, true));
        assertFalse(store.containsActive("secret-without-ts"));

        // Unreadable private clip key (suppressSystemClip(null)) persists UNKNOWN_PRIVATE_CLIP_KEY:
        // neither delayed callback, passive refresh, nor service restart can import that clip
        // until a confirmed distinct clip replaces it.
        store.setCaptureBlocked(true);
        store.suppressSystemClip(null);
        assertEquals(ImeClipboardStore.UNKNOWN_PRIVATE_CLIP_KEY, persistedLastKey[0]);
        store.setCaptureBlocked(false);
        // Delayed callback carrying the unreadable private clip is absorbed & suppressed
        assertFalse(store.observeSystemClip("ts:4b", "unreadable-private-secret", false, true));
        assertFalse(store.containsActive("unreadable-private-secret"));
        assertFalse(store.observeSystemClip("ts:4b", "unreadable-private-secret", false, false));

        // Service restart while UNKNOWN_PRIVATE_CLIP_KEY is persisted also absorbs first clip
        ImeClipboardStore.Core restartedAfterUnknown = new ImeClipboardStore.Core(
                clock::get, null, Collections.emptyList(),
                ImeClipboardStore.UNKNOWN_PRIVATE_CLIP_KEY, null);
        restartedAfterUnknown.setCaptureBlocked(false);
        assertFalse(restartedAfterUnknown.observeSystemClip("ts:4c", "private-after-restart", false, true));
        assertFalse(restartedAfterUnknown.containsActive("private-after-restart"));
        // Confirmed distinct subsequent clip IS accepted
        assertTrue(restartedAfterUnknown.observeSystemClip("ts:4d", "normal-new-clip", false, true));
        assertTrue(restartedAfterUnknown.containsActive("normal-new-clip"));

        // Exception during blocked clipboard notification (R4-1) still persists UNKNOWN_PRIVATE_CLIP_KEY
        // so a service restart before leaving the private field cannot leak the private clip.
        store.setCaptureBlocked(true);
        assertTrue(ImeClipboardStore.handleIfCaptureBlocked(store, true, () -> {
            throw new SecurityException("clipboard access denied in background");
        }));
        assertEquals(ImeClipboardStore.UNKNOWN_PRIVATE_CLIP_KEY, persistedLastKey[0]);
        ImeClipboardStore.Core restartedAfterBlockedError = new ImeClipboardStore.Core(
                clock::get, null, Collections.emptyList(), persistedLastKey[0], null);
        restartedAfterBlockedError.setCaptureBlocked(false);
        assertFalse(restartedAfterBlockedError.observeSystemClip("ts:4e", "leaked-after-exc", false, false));
        assertFalse(restartedAfterBlockedError.containsActive("leaked-after-exc"));
        assertTrue(restartedAfterBlockedError.observeSystemClip("ts:4f", "fresh-normal-clip", false, true));
        assertTrue(restartedAfterBlockedError.containsActive("fresh-normal-clip"));

        // Blocked change event when reader returns null (e.g. hasPrimaryClip() == false) also persists unknown
        store.suppressSystemClip("ts:4g");
        assertTrue(ImeClipboardStore.handleIfCaptureBlocked(store, true, () -> null));
        assertEquals(ImeClipboardStore.UNKNOWN_PRIVATE_CLIP_KEY, persistedLastKey[0]);
        store.setCaptureBlocked(false);
        assertFalse(store.observeSystemClip("ts:4h", "blocked-null-read", false, false));
        assertFalse(store.containsActive("blocked-null-read"));

        // Genuine new clip after leaving private field is captured normally
        assertTrue(store.observeSystemClip("ts:5", "clip-1", false, true));
        clock.addAndGet(1000L);
        assertTrue(store.observeSystemClip("ts:6", "clip-2", false, true));

        // Removing the latest clip and passively refreshing does NOT resurrect it
        store.remove("clip-2");
        assertFalse(store.observeSystemClip("ts:6", "clip-2", false, false));
        assertFalse(store.containsActive("clip-2"));

        // Clearing unpinned and passively refreshing does NOT resurrect cleared clip
        assertTrue(store.observeSystemClip("ts:7", "clip-3", false, true));
        store.clearUnpinned();
        assertFalse(store.observeSystemClip("ts:7", "clip-3", false, false));
        assertFalse(store.containsActive("clip-3"));

        // Passive refresh with same clipKey does NOT extend the 1-hour TTL, and expired clip
        // CANNOT be pinned from a stale UI button
        assertTrue(store.observeSystemClip("ts:8", "expiring-clip", false, true));
        clock.addAndGet(ImeClipboardStore.RECENT_TTL_MS - 5000L);
        assertFalse(store.observeSystemClip("ts:8", "expiring-clip", false, false));
        clock.addAndGet(6000L);
        assertFalse(store.containsActive("expiring-clip"));
        assertFalse(store.togglePin("expiring-clip"));
        assertEquals(0, persistedSnapshots.size());
        assertFalse(store.observeSystemClip("ts:8", "expiring-clip", false, false));
        assertFalse(store.containsActive("expiring-clip"));

        // Pinning an active clip promotes it and persists
        assertTrue(store.observeSystemClip("ts:9", "pin-me", false, true));
        assertTrue(store.togglePin("pin-me"));
        assertEquals(1, persistedSnapshots.size());
        assertEquals(Arrays.asList("pin-me", "Pinned address"), persistedSnapshots.get(0));
        clock.addAndGet(ImeClipboardStore.RECENT_TTL_MS + 1000L);
        assertTrue(store.containsActive("pin-me"));
    }

    @Test
    public void clipboardPinsJsonRoundTripHandlesMalformedInputAndCap() {
        List<String> pins = Arrays.asList("one", "two", "three");
        String json = ImeClipboardStore.encodePinsJson(pins);
        assertEquals(pins, ImeClipboardStore.decodePinsJson(json));
        assertTrue(ImeClipboardStore.decodePinsJson("not-json").isEmpty());
        assertTrue(ImeClipboardStore.decodePinsJson(null).isEmpty());
    }

    @Test
    public void horizontalSelectionStepSupportsForwardBackwardShrinkingOffsetAndEmojiSurrogates() {
        // Collapsed at absolute pos 105 (e.g. ExtractedText.startOffset == 100, local == 5)
        int[] forward1 = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                new int[]{105, 105}, -1, true, "abcde", "", "fg");
        assertArrayEquals(new int[]{105, 106}, forward1);

        // Extend forward again
        int[] forward2 = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                new int[]{105, 106}, 105, true, "abcde", "f", "g");
        assertArrayEquals(new int[]{105, 107}, forward2);

        // Shrink forward selection with LEFT
        int[] shrunk = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                new int[]{105, 107}, 105, false, "abcde", "fg", "");
        assertArrayEquals(new int[]{105, 106}, shrunk);

        // Backward extend with LEFT from collapsed pos 105 across an emoji surrogate pair ("👍" = 2 UTF-16 chars)
        int[] backEmoji = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                new int[]{105, 105}, -1, false, "ab👍", "", "cd");
        assertArrayEquals(new int[]{105, 103}, backEmoji);

        // Shrink backward selection with RIGHT across the emoji surrogate pair
        int[] shrinkBack = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                new int[]{103, 105}, 105, true, "ab", "👍", "cd");
        assertArrayEquals(new int[]{105, 105}, shrinkBack);

        // Forward extend across an emoji surrogate pair
        int[] fwdEmoji = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                new int[]{105, 105}, -1, true, "ab", "", "👍cd");
        assertArrayEquals(new int[]{105, 107}, fwdEmoji);
    }

    @Test
    public void deleteOneWordDistinguishesDeletedUnsupportedAndSafetyMismatch() {
        ImeDeleteSlideSession session = new ImeDeleteSlideSession();

        // 1. Editor without absolute selection support AND no selected text -> UNSUPPORTED
        ImeDeleteSlideSession.EditorOps unsupportedOps = new ImeDeleteSlideSession.EditorOps() {
            @Override public int readCollapsedAbsoluteCursor() { return -1; }
            @Override public CharSequence getTextBeforeCursor(int n) { return null; }
            @Override public boolean setSelection(int start, int end) { return false; }
            @Override public CharSequence getSelectedText() { return null; }
            @Override public int[] readAbsoluteSelection() { return null; }
            @Override public void commitEmpty() {}
        };
        assertEquals(ImeDeleteSlideSession.DeleteWordResult.UNSUPPORTED,
                session.deleteOneWord(unsupportedOps, 1, null));

        // 1b. Editor without absolute selection support BUT with active getSelectedText() -> ABORTED_MISMATCH
        ImeDeleteSlideSession.EditorOps unknownCoordsWithSelection = new ImeDeleteSlideSession.EditorOps() {
            @Override public int readCollapsedAbsoluteCursor() { return -1; }
            @Override public CharSequence getTextBeforeCursor(int n) { return null; }
            @Override public boolean setSelection(int start, int end) { return false; }
            @Override public CharSequence getSelectedText() { return "selected phrase"; }
            @Override public int[] readAbsoluteSelection() { return null; }
            @Override public void commitEmpty() {}
        };
        assertEquals(ImeDeleteSlideSession.DeleteWordResult.ABORTED_MISMATCH,
                session.deleteOneWord(unknownCoordsWithSelection, 1, null));

        // 2. Editor where selection shifts/mismatches between select and verify -> ABORTED_MISMATCH
        AtomicBoolean committedOnMismatch = new AtomicBoolean(false);
        ImeDeleteSlideSession.EditorOps mismatchOps = new ImeDeleteSlideSession.EditorOps() {
            @Override public int readCollapsedAbsoluteCursor() { return 12; }
            @Override public CharSequence getTextBeforeCursor(int n) { return "hello world "; }
            @Override public boolean setSelection(int start, int end) { return true; }
            @Override public CharSequence getSelectedText() { return "DIFFERENT"; }
            @Override public int[] readAbsoluteSelection() { return new int[]{12, 12}; }
            @Override public void commitEmpty() { committedOnMismatch.set(true); }
        };
        assertEquals(ImeDeleteSlideSession.DeleteWordResult.ABORTED_MISMATCH,
                session.deleteOneWord(mismatchOps, 1, null));
        assertFalse(committedOnMismatch.get());

        // 3. Existing active selection -> ABORTED_MISMATCH (never silently deletes unrelated range)
        ImeDeleteSlideSession.EditorOps activeSelOps = new ImeDeleteSlideSession.EditorOps() {
            @Override public int readCollapsedAbsoluteCursor() { return -1; }
            @Override public CharSequence getTextBeforeCursor(int n) { return "hello"; }
            @Override public boolean setSelection(int start, int end) { return true; }
            @Override public CharSequence getSelectedText() { return "el"; }
            @Override public int[] readAbsoluteSelection() { return new int[]{1, 3}; }
            @Override public void commitEmpty() {}
        };
        assertEquals(ImeDeleteSlideSession.DeleteWordResult.ABORTED_MISMATCH,
                session.deleteOneWord(activeSelOps, 1, null));

        // 4. Happy path -> DELETED and commitEmpty called once
        final String full = "hello world";
        final int[] curSel = {11, 11};
        final AtomicBoolean didCommit = new AtomicBoolean(false);
        ImeDeleteSlideSession.EditorOps happyOps = new ImeDeleteSlideSession.EditorOps() {
            @Override public int readCollapsedAbsoluteCursor() {
                return curSel[0] == curSel[1] ? curSel[0] : -1;
            }
            @Override public CharSequence getTextBeforeCursor(int n) {
                return full.substring(0, curSel[0]);
            }
            @Override public boolean setSelection(int start, int end) {
                curSel[0] = start;
                curSel[1] = end;
                return true;
            }
            @Override public CharSequence getSelectedText() {
                return full.substring(curSel[0], curSel[1]);
            }
            @Override public int[] readAbsoluteSelection() {
                return new int[]{curSel[0], curSel[1]};
            }
            @Override public void commitEmpty() {
                didCommit.set(true);
            }
        };
        assertEquals(ImeDeleteSlideSession.DeleteWordResult.DELETED,
                session.deleteOneWord(happyOps, 1, null));
        assertTrue(didCommit.get());
        assertArrayEquals(new int[]{6, 11}, curSel);
    }

    @Test
    public void emojiHistoryPromotesMruDeduplicatesAndKeepsDefaults() {
        List<String> initial = EmojiPalette.History.decode("");
        assertEquals(EmojiPalette.MAX_RECENT, initial.size());
        assertEquals("👍", initial.get(0));
        assertTrue(initial.contains("🔥"));

        List<String> afterPick = EmojiPalette.History.recordPick(initial, "🚀");
        assertEquals("🚀", afterPick.get(0));
        assertEquals(EmojiPalette.MAX_RECENT, afterPick.size());
        assertEquals(1, Collections.frequency(afterPick, "🚀"));

        String encoded = EmojiPalette.History.encode(afterPick);
        assertEquals(afterPick, EmojiPalette.History.decode(encoded));
    }

    @Test
    public void letterKeyboardOptionCDigitsRussian11SymbolsAndPunctuationPopupMath() {
        assertEquals(10, LetterKeyboardView.TOP_NUMBERS.length);
        assertEquals(5, LetterKeyboardView.SPLIT_DIGITS_LEFT.length);
        assertEquals(5, LetterKeyboardView.SPLIT_DIGITS_RIGHT.length);

        assertEquals(11, LetterKeyboardView.RUSSIAN_11[0].length());
        assertEquals(-1, LetterKeyboardView.RUSSIAN_11[0].indexOf('ъ'));
        assertEquals(12, LetterKeyboardView.RUSSIAN_12[0].length());
        assertTrue(LetterKeyboardView.RUSSIAN_12[0].indexOf('ъ') >= 0);

        String joinedSymbols = String.join("", LetterKeyboardView.SYMBOLS);
        assertTrue(joinedSymbols.indexOf(',') >= 0);
        assertTrue(joinedSymbols.indexOf('?') >= 0);
        assertTrue(joinedSymbols.indexOf('!') >= 0);
        assertTrue(joinedSymbols.indexOf('<') >= 0);
        assertTrue(joinedSymbols.indexOf('>') >= 0);

        int n = LetterKeyboardView.PUNCTUATION_POPUP_ITEMS.length;
        assertEquals(",", LetterKeyboardView.PUNCTUATION_POPUP_ITEMS[
                LetterKeyboardView.resolvePunctuationPopupIndex(0f, 34f, n)]);
        assertEquals(",", LetterKeyboardView.PUNCTUATION_POPUP_ITEMS[
                LetterKeyboardView.resolvePunctuationPopupIndex(20f, 34f, n)]);
        assertEquals("?", LetterKeyboardView.PUNCTUATION_POPUP_ITEMS[
                LetterKeyboardView.resolvePunctuationPopupIndex(-34f, 34f, n)]);
        assertEquals("!", LetterKeyboardView.PUNCTUATION_POPUP_ITEMS[
                LetterKeyboardView.resolvePunctuationPopupIndex(-68f, 34f, n)]);
        assertEquals("«»", LetterKeyboardView.PUNCTUATION_POPUP_ITEMS[
                LetterKeyboardView.resolvePunctuationPopupIndex(-500f, 34f, n)]);
    }
}
