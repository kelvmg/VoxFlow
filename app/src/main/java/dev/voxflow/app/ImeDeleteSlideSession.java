package dev.voxflow.app;

import android.os.Build;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

/**
 * Encapsulates the DeleteSlide gesture's editor selection state, verification,
 * commit, cancel, and one-shot cursor-restore suppression so
 * {@link RustInputMethodService} does not track 11 separate fields inline.
 */
final class ImeDeleteSlideSession {
    enum DeleteWordResult {
        DELETED,
        UNSUPPORTED,
        ABORTED_MISMATCH
    }

    interface EditorOps {
        int readCollapsedAbsoluteCursor();
        CharSequence getTextBeforeCursor(int n);
        boolean setSelection(int start, int end);
        CharSequence getSelectedText();
        int[] readAbsoluteSelection();
        void commitEmpty();
    }

    private boolean inProgress = false;
    private int restoreSession = -1;
    private int restoreCursor = -1;
    private int session = -1;
    private int baseCursor = -1;
    private int expectedStart = -1;
    private int expectedEnd = -1;
    private String textBefore = null;
    private String expectedText = null;
    private boolean hasSelection = false;
    private int selectedChars = 0;

    boolean isInProgress() {
        return inProgress;
    }

    int selectedChars() {
        return selectedChars;
    }

    /**
     * Returns {@code true} when {@code onUpdateSelection} should be ignored
     * because DeleteSlide is currently dragging OR this update matches the
     * exact one-shot cursor-restore coordinates after cancellation.
     */
    boolean shouldSuppressSelectionUpdate(int currentSession, int newSelStart, int newSelEnd) {
        if (inProgress) {
            return true;
        }
        if (restoreCursor >= 0) {
            int expectedPos = restoreCursor;
            int expectedSess = restoreSession;
            restoreCursor = -1;
            restoreSession = -1;
            return currentSession == expectedSess
                    && newSelStart == expectedPos && newSelEnd == expectedPos;
        }
        return false;
    }

    void onSelect(InputConnection ic, int inputSession, int wordCount) {
        if (ic == null) return;
        onSelect(wrap(ic), inputSession, wordCount);
    }

    void onSelect(EditorOps editor, int inputSession, int wordCount) {
        if (editor == null || wordCount <= 0) return;
        if (!inProgress) {
            int absCursor = editor.readCollapsedAbsoluteCursor();
            if (absCursor <= 0) return;
            CharSequence before = editor.getTextBeforeCursor(512);
            if (before == null || before.length() == 0) return;
            textBefore = before.toString();
            baseCursor = absCursor;
            session = inputSession;
            clearPendingSelection();
            inProgress = true;
        }
        if (textBefore == null || session != inputSession || baseCursor <= 0) {
            reset();
            return;
        }
        int startInBefore = DeleteSlideController.selectStartForWords(textBefore, wordCount);
        int charsToDelete = Math.max(0, textBefore.length() - startInBefore);
        if (charsToDelete <= 0 || charsToDelete > baseCursor) {
            return;
        }
        String expected = textBefore.substring(startInBefore);
        int selStart = baseCursor - charsToDelete;
        if (!editor.setSelection(selStart, baseCursor)) {
            clearPendingSelection();
            return;
        }
        CharSequence actual = editor.getSelectedText();
        int[] liveSel = editor.readAbsoluteSelection();
        if (!DeleteSlideController.verifySelectionRangeMatch(
                selStart, baseCursor, expected, liveSel, actual)) {
            if (editor.setSelection(baseCursor, baseCursor)) {
                restoreSession = inputSession;
                restoreCursor = baseCursor;
            }
            clearPendingSelection();
            return;
        }
        selectedChars = charsToDelete;
        expectedStart = selStart;
        expectedEnd = baseCursor;
        expectedText = expected;
        hasSelection = true;
    }

    /**
     * Commits the verified DeleteSlide selection by replacing it with an empty
     * string. Invokes {@code beforeCommitEdit} immediately before committing so
     * callers can cancel pending batch post-processing/retry state only when an
     * edit actually occurs.
     */
    boolean onCommit(InputConnection ic, int inputSession, Runnable beforeCommitEdit) {
        return onCommit(ic == null ? null : wrap(ic), inputSession, beforeCommitEdit);
    }

    boolean onCommit(EditorOps editor, int inputSession, Runnable beforeCommitEdit) {
        if (!inProgress) return false;
        int capturedSession = session;
        int capturedStart = expectedStart;
        int capturedEnd = expectedEnd;
        String capturedExpected = expectedText;
        boolean capturedHasSelection = hasSelection;
        reset();
        if (editor == null || capturedSession != inputSession || !capturedHasSelection
                || capturedExpected == null || capturedExpected.isEmpty()
                || capturedStart < 0 || capturedEnd <= capturedStart) {
            return false;
        }
        CharSequence selected = editor.getSelectedText();
        int[] liveSel = editor.readAbsoluteSelection();
        if (!DeleteSlideController.verifySelectionRangeMatch(
                capturedStart, capturedEnd, capturedExpected, liveSel, selected)) {
            // Editor modified, shifted, or rejected the selection between MOVE and UP: refuse to delete.
            return false;
        }
        if (beforeCommitEdit != null) {
            beforeCommitEdit.run();
        }
        editor.commitEmpty();
        return true;
    }

    /**
     * Atomically selects and deletes one word before a collapsed caret without
     * falling back to deleting an unrelated character/selection when range verification fails.
     */
    DeleteWordResult deleteOneWord(InputConnection ic, int inputSession, Runnable beforeCommitEdit) {
        if (ic == null) return DeleteWordResult.ABORTED_MISMATCH;
        return deleteOneWord(wrap(ic), inputSession, beforeCommitEdit);
    }

    DeleteWordResult deleteOneWord(EditorOps editor, int inputSession, Runnable beforeCommitEdit) {
        if (editor == null) return DeleteWordResult.ABORTED_MISMATCH;
        reset();
        int[] sel = editor.readAbsoluteSelection();
        if (sel == null || sel.length < 2 || sel[0] < 0 || sel[1] < 0) {
            // Even when absolute coordinates are unavailable, never fall back to deleteBackward()
            // if the editor reports an active non-empty selection.
            CharSequence selected = editor.getSelectedText();
            if (selected != null && selected.length() > 0) {
                return DeleteWordResult.ABORTED_MISMATCH;
            }
            return DeleteWordResult.UNSUPPORTED;
        }
        if (sel[0] != sel[1] || sel[0] == 0) {
            return DeleteWordResult.ABORTED_MISMATCH;
        }
        onSelect(editor, inputSession, 1);
        if (!inProgress || !hasSelection) {
            reset();
            return DeleteWordResult.ABORTED_MISMATCH;
        }
        boolean committed = onCommit(editor, inputSession, beforeCommitEdit);
        return committed ? DeleteWordResult.DELETED : DeleteWordResult.ABORTED_MISMATCH;
    }

    /**
     * Pure-Java helper for deterministic arrow-key selection ({@code LEFT}/{@code RIGHT})
     * using absolute document coordinates (including {@code ExtractedText.startOffset}) and
     * UTF-16 surrogate-pair stepping.
     *
     * @param currentSelection absolute {@code [selStart, selEnd]} reported by the editor.
     * @param savedAnchor previous selection anchor, or {@code -1} if starting a new selection.
     * @param moveRight {@code true} for Right, {@code false} for Left.
     * @param beforeMin text immediately before {@code min(selStart, selEnd)}.
     * @param selectedText currently selected text (between {@code min} and {@code max}).
     * @param afterMax text immediately after {@code max(selStart, selEnd)}.
     * @return {@code [newAnchor, newFocus]} to pass to {@link InputConnection#setSelection(int, int)},
     *     or {@code null} when selection coordinates are unavailable.
     */
    static int[] computeHorizontalSelectionStep(int[] currentSelection,
                                                int savedAnchor,
                                                boolean moveRight,
                                                CharSequence beforeMin,
                                                CharSequence selectedText,
                                                CharSequence afterMax) {
        if (currentSelection == null || currentSelection.length < 2
                || currentSelection[0] < 0 || currentSelection[1] < 0) {
            return null;
        }
        int s0 = currentSelection[0];
        int s1 = currentSelection[1];
        int anchor;
        int focus;
        if (s0 == s1) {
            anchor = s0;
            focus = s0;
        } else if (savedAnchor == s0) {
            anchor = s0;
            focus = s1;
        } else if (savedAnchor == s1) {
            anchor = s1;
            focus = s0;
        } else {
            anchor = s0;
            focus = s1;
        }

        int newFocus = focus;
        if (moveRight) {
            if (focus < anchor) {
                // Shrinking a backward selection: step right inside selectedText from index 0
                int step = nextCodePointStep(selectedText, 0);
                newFocus = Math.min(anchor, focus + step);
            } else {
                // Extending forward from collapsed or forward selection: step into afterMax
                int step = nextCodePointStep(afterMax, 0);
                newFocus = focus + step;
            }
        } else {
            if (focus > anchor) {
                // Shrinking a forward selection: step left inside selectedText from its end
                int step = prevCodePointStep(selectedText);
                newFocus = Math.max(anchor, focus - step);
            } else {
                // Extending backward from collapsed or backward selection: step into beforeMin
                int step = prevCodePointStep(beforeMin);
                newFocus = Math.max(0, focus - step);
            }
        }
        return new int[]{anchor, newFocus};
    }

    private static int nextCodePointStep(CharSequence seq, int index) {
        if (seq == null || index < 0 || index >= seq.length()) return 0;
        char c = seq.charAt(index);
        if (Character.isHighSurrogate(c) && index + 1 < seq.length()
                && Character.isLowSurrogate(seq.charAt(index + 1))) {
            return 2;
        }
        return 1;
    }

    private static int prevCodePointStep(CharSequence seq) {
        if (seq == null || seq.length() == 0) return 0;
        int last = seq.length() - 1;
        char c = seq.charAt(last);
        if (Character.isLowSurrogate(c) && last - 1 >= 0
                && Character.isHighSurrogate(seq.charAt(last - 1))) {
            return 2;
        }
        return 1;
    }

    void onCancel(InputConnection ic, int inputSession) {
        onCancel(ic == null ? null : wrap(ic), inputSession);
    }

    void onCancel(EditorOps editor, int inputSession) {
        if (!inProgress) return;
        int capturedSession = session;
        int capturedBaseCursor = baseCursor;
        boolean capturedHasSelection = hasSelection;
        reset();
        if (editor != null && capturedSession == inputSession
                && capturedHasSelection && capturedBaseCursor >= 0) {
            restoreSession = capturedSession;
            restoreCursor = capturedBaseCursor;
            if (!editor.setSelection(capturedBaseCursor, capturedBaseCursor)) {
                restoreSession = -1;
                restoreCursor = -1;
            }
        }
    }

    void reset() {
        inProgress = false;
        restoreSession = -1;
        restoreCursor = -1;
        session = -1;
        baseCursor = -1;
        textBefore = null;
        clearPendingSelection();
    }

    private void clearPendingSelection() {
        hasSelection = false;
        expectedStart = -1;
        expectedEnd = -1;
        expectedText = null;
        selectedChars = 0;
    }

    private static EditorOps wrap(final InputConnection ic) {
        return new EditorOps() {
            @Override
            public int readCollapsedAbsoluteCursor() {
                return ImeDeleteSlideSession.readCollapsedAbsoluteCursor(ic);
            }

            @Override
            public CharSequence getTextBeforeCursor(int n) {
                return ic.getTextBeforeCursor(n, 0);
            }

            @Override
            public boolean setSelection(int start, int end) {
                return ic.setSelection(start, end);
            }

            @Override
            public CharSequence getSelectedText() {
                return ic.getSelectedText(0);
            }

            @Override
            public int[] readAbsoluteSelection() {
                return ImeDeleteSlideSession.readAbsoluteSelection(ic);
            }

            @Override
            public void commitEmpty() {
                ic.commitText("", 1);
            }
        };
    }

    static int readCollapsedAbsoluteCursor(InputConnection ic) {
        if (ic == null) return -1;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                SurroundingText st = ic.getSurroundingText(0, 0, 0);
                if (st != null) {
                    int abs = DeleteSlideController.computeAbsoluteCollapsedCursor(
                            st.getOffset(), st.getSelectionStart(), st.getSelectionEnd());
                    if (abs >= 0) return abs;
                    if (st.getSelectionStart() >= 0 && st.getSelectionEnd() >= 0
                            && st.getSelectionStart() != st.getSelectionEnd()) {
                        return -1;
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
            if (et != null) {
                return DeleteSlideController.computeAbsoluteCollapsedCursor(
                        et.startOffset, et.selectionStart, et.selectionEnd);
            }
        } catch (Throwable ignored) {
        }
        return -1;
    }

    static int[] readAbsoluteSelection(InputConnection ic) {
        if (ic == null) return null;
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                SurroundingText st = ic.getSurroundingText(0, 0, 0);
                if (st != null && st.getOffset() >= 0
                        && st.getSelectionStart() >= 0 && st.getSelectionEnd() >= 0) {
                    return new int[] {
                            st.getOffset() + st.getSelectionStart(),
                            st.getOffset() + st.getSelectionEnd()
                    };
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
            if (et != null && et.startOffset >= 0
                    && et.selectionStart >= 0 && et.selectionEnd >= 0) {
                return new int[] {
                        et.startOffset + et.selectionStart,
                        et.startOffset + et.selectionEnd
                };
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
