package dev.voxflow.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.text.InputType;
import android.view.inputmethod.EditorInfo;

import org.junit.Test;

public class DictationRangeGuardTest {

    @Test
    public void verifyLiveStateChecksMiddleRangeAndRejectsMovedCursorOrSelection() {
        DictationRangeGuard guard = new DictationRangeGuard(
                42, 7, 18, "сырой текст", false, 18, 18);

        // Exact match in middle of text (left and right text preserved).
        assertTrue(guard.verifyLiveState("Начало сырой текст конец", 0, 18, 18, null, "сырой текст"));

        // Cursor moved earlier (even before onUpdateSelection arrived).
        assertFalse(guard.verifyLiveState("Начало сырой текст конец", 0, 5, 5, null, "Начал"));

        // User selected text inside the field.
        assertFalse(guard.verifyLiveState("Начало сырой текст конец", 0, 7, 12, "сырой", "Начало "));

        // User edited the committed fragment.
        assertFalse(guard.verifyLiveState("Начало иной! текст конец", 0, 18, 18, null, "иной! текст"));

        // Non-zero startOffset window works accurately.
        assertTrue(guard.verifyLiveState("сырой текст конец", 7, 11, 11, null, "сырой текст"));
    }

    @Test
    public void verifyLiveStateHandlesSelectedFragmentMode() {
        DictationRangeGuard guard = new DictationRangeGuard(
                7, 0, 11, "сырой текст", true, 0, 11);

        assertTrue(guard.verifyLiveState("сырой текст", 0, 0, 11, "сырой текст", ""));
        // Selection changed to different range or text.
        assertFalse(guard.verifyLiveState("сырой текст", 0, 0, 5, "сырой", ""));
        assertFalse(guard.verifyLiveState("сырой текст", 0, 11, 11, "", "сырой текст"));
    }

    @Test
    public void consumeExpectedSelfSelectionDistinguishesOwnUpdateFromManualMove() {
        DictationRangeGuard guard = new DictationRangeGuard(
                1, 0, 5, "привет", false, 5, 5);

        // Manual move to another position is NOT consumed as self-selection.
        assertFalse(guard.consumeExpectedSelfSelection(2, 2));
        // Own expected cursor arrival is consumed once.
        assertTrue(guard.consumeExpectedSelfSelection(5, 5));
        // A second callback at the same position is no longer pending self-selection.
        assertFalse(guard.consumeExpectedSelfSelection(5, 5));
    }

    @Test
    public void liveSelectionMatchesDetectsMovementBeforeFirstInsert() {
        assertTrue(DictationRangeGuard.liveSelectionMatches(new int[]{10, 10}, new int[]{10, 10}));
        assertTrue(DictationRangeGuard.liveSelectionMatches(new int[]{4, 9}, new int[]{4, 9}));
        assertFalse(DictationRangeGuard.liveSelectionMatches(new int[]{10, 10}, new int[]{3, 3}));
        assertFalse(DictationRangeGuard.liveSelectionMatches(new int[]{10, 10}, new int[]{10, 15}));
        assertTrue(DictationRangeGuard.liveSelectionMatches(null, new int[]{3, 3}));
    }

    @Test
    public void enterIconAndLabelFollowEditorOptions() {
        assertEquals(R.drawable.vf_search, LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_SEARCH));
        assertEquals(R.drawable.vf_send, LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_SEND));
        assertEquals(R.drawable.vf_forward, LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_NEXT));
        assertEquals(R.drawable.vf_forward, LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_GO));
        assertEquals(R.drawable.vf_return, LetterKeyboardView.enterIconForOptions(EditorInfo.IME_ACTION_NONE));
        assertEquals(R.drawable.vf_return, LetterKeyboardView.enterIconForOptions(
                EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_ENTER_ACTION));
        assertEquals(R.string.ime_enter_search, LetterKeyboardView.enterLabelForOptions(EditorInfo.IME_ACTION_SEARCH));
        assertEquals(R.string.ime_enter, LetterKeyboardView.enterLabelForOptions(
                EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_ENTER_ACTION));
    }

    @Test
    public void recipientKeyAndDisplayHostBindConsentWithoutLeakingCredentials() {
        String host = PostProcessingSettings.hostOf("https://user:secret@api.example.invalid:8443/v1/chat?k=1");
        assertEquals("api.example.invalid", host);
        assertFalse(host.contains("secret"));
        assertFalse(host.contains("user"));
        assertFalse(host.contains("/v1"));

        String keyA = PostProcessingSettings.recipientKeyFor("https://api.example.invalid/v1", "model-a");
        String keyB = PostProcessingSettings.recipientKeyFor("https://api.example.invalid/v1", "model-b");
        String keyC = PostProcessingSettings.recipientKeyFor("https://other.example.invalid/v1", "model-a");
        assertFalse("changing model must produce a distinct consent key", keyA.equals(keyB));
        assertFalse("changing host must produce a distinct consent key", keyA.equals(keyC));
        assertEquals("", PostProcessingSettings.recipientKeyFor("", "model-a"));
        assertEquals("", PostProcessingSettings.recipientKeyFor("https://api.example.invalid/v1", ""));
    }

    @Test
    public void webInputTypeIsDetectedAsWeakIdentityWithoutFieldName() {
        assertTrue(EditorTarget.isWebInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EDIT_TEXT));
        assertTrue(EditorTarget.isWebInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS));
        assertFalse(EditorTarget.isWebInputType(
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_NORMAL));
    }
}
