package dev.voxflow.app;

import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

/**
 * Tracks the exact committed dictation fragment (operation id, character range,
 * content, and expected cursor/selection) so post-processing and translation
 * retries verify live editor state and perform safe single-step replacement
 * without pre-deleting user text or overwriting manual edits.
 */
final class DictationRangeGuard {

    final int operationId;
    final int start;
    final int end;
    final String expectedText;
    final boolean expectSelected;
    private int expectedSelfSelStart;
    private int expectedSelfSelEnd;
    private boolean selfSelectionPending;

    DictationRangeGuard(int operationId, int start, int end, String expectedText,
                        boolean expectSelected, int expectedSelfSelStart, int expectedSelfSelEnd) {
        this.operationId = operationId;
        this.start = start;
        this.end = end;
        this.expectedText = expectedText == null ? "" : expectedText;
        this.expectSelected = expectSelected;
        this.expectedSelfSelStart = expectedSelfSelStart;
        this.expectedSelfSelEnd = expectedSelfSelEnd;
        this.selfSelectionPending = expectedSelfSelStart >= 0 && expectedSelfSelEnd >= 0;
    }

    /** Captures a snapshot immediately after committing {@code committed} into {@code ic}. */
    static DictationRangeGuard captureAfterCommit(int operationId, InputConnection ic,
                                                  String committed, boolean selectAfter) {
        if (ic == null || committed == null || committed.isEmpty()) return null;
        ExtractedText et = safeExtractedText(ic);
        int rangeStart = -1;
        int rangeEnd = -1;
        int selfStart = -1;
        int selfEnd = -1;
        boolean selected = false;
        if (et != null && et.selectionStart >= 0) {
            int cursorAbs = et.startOffset + et.selectionStart;
            int candidateStart = cursorAbs - committed.length();
            if (candidateStart >= 0) {
                rangeStart = candidateStart;
                rangeEnd = cursorAbs;
                if (selectAfter && ic.setSelection(rangeStart, rangeEnd)) {
                    selected = true;
                    selfStart = rangeStart;
                    selfEnd = rangeEnd;
                } else {
                    selfStart = cursorAbs;
                    selfEnd = cursorAbs;
                }
            }
        }
        return new DictationRangeGuard(operationId, rangeStart, rangeEnd, committed,
                selected, selfStart, selfEnd);
    }

    /**
     * Distinguishes our own expected selection callback (caused by commitText or
     * setSelection) from a genuine user cursor move or manual edit.
     */
    boolean consumeExpectedSelfSelection(int newSelStart, int newSelEnd) {
        if (!selfSelectionPending) return false;
        if (newSelStart == expectedSelfSelStart && newSelEnd == expectedSelfSelEnd) {
            selfSelectionPending = false;
            return true;
        }
        return false;
    }

    /**
     * Pure logic verification testable on JVM without an Android runtime.
     * Checks live editor text and selection even when onUpdateSelection has not fired yet.
     */
    boolean verifyLiveState(String fullText, int startOffset, int selStart, int selEnd,
                            CharSequence selectedText, CharSequence textBeforeCursor) {
        if (expectedText.isEmpty()) return false;
        if (expectSelected) {
            if (selectedText == null || !expectedText.contentEquals(selectedText)) {
                return false;
            }
            if (start >= 0 && selStart >= 0 && selEnd >= 0) {
                int absStart = startOffset + selStart;
                int absEnd = startOffset + selEnd;
                return absStart == start && absEnd == end;
            }
            return true;
        }
        // Unselected mode: any active user selection invalidates replacement.
        if (selectedText != null && selectedText.length() > 0) return false;
        if (selStart >= 0 && selEnd >= 0 && selStart != selEnd) return false;

        if (fullText != null && start >= 0 && end >= start) {
            int absCursor = startOffset + selStart;
            if (selStart >= 0 && absCursor != end) return false;
            int relStart = start - startOffset;
            int relEnd = end - startOffset;
            if (relStart < 0 || relEnd > fullText.length() || relEnd < relStart) return false;
            return expectedText.equals(fullText.substring(relStart, relEnd));
        }
        if (start >= 0) {
            // We had a concrete range, but editor no longer exposes it -> verify text right before cursor.
            return InsertedFragment.matchBeforeCursor(textBeforeCursor, expectedText) != null;
        }
        return InsertedFragment.matchBeforeCursor(textBeforeCursor, expectedText) != null;
    }

    /** Verifies live editor state directly through {@code ic}. */
    boolean verify(InputConnection ic) {
        if (ic == null) return false;
        CharSequence selected = ic.getSelectedText(0);
        CharSequence before = ic.getTextBeforeCursor(expectedText.length(), 0);
        ExtractedText et = safeExtractedText(ic);
        String full = et != null && et.text != null ? et.text.toString() : null;
        int offset = et != null ? et.startOffset : 0;
        int selStart = et != null ? et.selectionStart : -1;
        int selEnd = et != null ? et.selectionEnd : -1;
        return verifyLiveState(full, offset, selStart, selEnd, selected, before);
    }

    /**
     * Atomically replaces the verified fragment with {@code replacement} without
     * pre-deleting existing text. Returns a fresh guard covering the new range
     * and length, or {@code null} if verification failed or the editor rejected
     * safe replacement (leaving the existing text intact).
     */
    DictationRangeGuard replaceSafely(InputConnection ic, String replacement, boolean selectAfter) {
        if (ic == null || replacement == null || replacement.isEmpty()) return null;
        if (!verify(ic)) return null;

        boolean committed = false;
        if (expectSelected) {
            // Selection already covers the exact verified fragment: single-call atomic replace.
            ic.beginBatchEdit();
            try {
                committed = ic.commitText(replacement, 1);
            } finally {
                ic.endBatchEdit();
            }
        } else if (start >= 0 && end >= start) {
            // Non-destructive atomic replace: mark exact range as composing, then commit over it.
            ic.beginBatchEdit();
            try {
                if (ic.setComposingRegion(start, end)) {
                    committed = ic.commitText(replacement, 1);
                    if (!committed) {
                        ic.finishComposingText();
                    }
                }
            } finally {
                ic.endBatchEdit();
            }
        } else {
            // Range was unavailable (editor does not support ExtractedText): only replace via
            // verified surrounding match if we can establish composing region using SurroundingText.
            return null;
        }

        if (!committed) return null;

        // Post-commit verification: confirm the new text actually landed before updating range.
        CharSequence afterCommitBefore = ic.getTextBeforeCursor(replacement.length(), 0);
        if (afterCommitBefore == null || !replacement.contentEquals(afterCommitBefore)) {
            return null;
        }

        int nextStart = start;
        int nextEnd = start >= 0 ? start + replacement.length() : -1;
        int selfStart = nextEnd;
        int selfEnd = nextEnd;
        boolean selected = false;
        if (selectAfter && nextStart >= 0 && nextEnd >= nextStart && ic.setSelection(nextStart, nextEnd)) {
            selected = true;
            selfStart = nextStart;
            selfEnd = nextEnd;
        }
        return new DictationRangeGuard(operationId, nextStart, nextEnd, replacement,
                selected, selfStart, selfEnd);
    }

    /**
     * Captures the live cursor/selection coordinates from {@code ic} before first
     * insertion so we can verify whether the user moved the cursor or selected a
     * different range even before {@code onUpdateSelection} arrives.
     */
    static int[] captureLiveSelection(InputConnection ic) {
        if (ic == null) return null;
        ExtractedText et = safeExtractedText(ic);
        if (et == null || et.startOffset < 0 || et.selectionStart < 0 || et.selectionEnd < 0) {
            return null;
        }
        return new int[] {
                et.startOffset + et.selectionStart,
                et.startOffset + et.selectionEnd
        };
    }

    /** Returns true if no baseline was available or the live selection still matches it. */
    static boolean liveSelectionMatches(int[] expected, int[] actual) {
        if (expected == null || actual == null) return true;
        return expected[0] == actual[0] && expected[1] == actual[1];
    }

    /**
     * Strict selection verification for deferred commits after focus loss:
     * requires both the original and live cursor/selection coordinates to be
     * known and identical, refusing to paste when coordinates are unavailable.
     */
    static boolean liveSelectionMatchesStrict(int[] expected, int[] actual) {
        if (expected == null || actual == null || expected.length < 2 || actual.length < 2) {
            return false;
        }
        return expected[0] == actual[0] && expected[1] == actual[1];
    }

    private static ExtractedText safeExtractedText(InputConnection ic) {
        try {
            return ic.getExtractedText(new ExtractedTextRequest(), 0);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
