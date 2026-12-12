package dev.voxflow.app;

import android.os.Build;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

/** Text owned by one capture and its original editor connection. */
final class StreamingComposition {
    InputConnection connection;
    private final boolean autoSpace;
    private String replacedSelection = "";
    private String beforeAnchor = "";
    private String prefix = "";
    private String composing = "";
    private String lastRequest = "";
    private int composingStart = -1;
    private boolean regionReported;
    private boolean needsComposingRegionRestore;
    private String pendingDraft;
    private static final int SUFFIX_LIMIT = 32;
    private String originalSuffix;

    boolean awaitingEditor() {
        return pendingDraft != null;
    }

    StreamingComposition(InputConnection connection) {
        this(connection, true);
    }

    StreamingComposition(InputConnection connection, boolean autoSpace) {
        this.connection = connection;
        this.autoSpace = autoSpace;
    }

    /** Android may replace the connection when a previously empty editor receives its first word. */
    boolean reconnect(InputConnection replacement) {
        String draft = awaitingEditor() ? pendingDraft : composing;
        if (replacement == null || composingStart < 0 || draft.isEmpty()) return false;
        int end = composingStart + draft.length();
        int[] cursor = selection(replacement);
        if (cursor == null || cursor[0] != end || cursor[1] != end) return false;
        CharSequence before = replacement.getTextBeforeCursor(draft.length(), 0);
        if (before == null || !draft.equalsIgnoreCase(before.toString())
                || !replacement.setComposingRegion(composingStart, end)) return false;
        connection = replacement;
        composing = before.toString();
        // Preserve the outstanding confirmation timer and any final result queued behind it.
        if (awaitingEditor()) pendingDraft = composing;
        lastRequest = draft;
        regionReported = false;
        needsComposingRegionRestore = false;
        return true;
    }

    /**
     * Reattaches to the same editor after a screen rotation or foldable resize.
     *
     * <p>Covers three real-world editor behaviors during rotation:
     * <ol>
     *   <li>No draft had been written yet -> simply swap to the new connection.</li>
     *   <li>The editor kept the previously streamed draft right before the cursor ->
     *       re-establish the composing region so subsequent updates replace it in place.</li>
     *   <li>The editor cleared uncommitted composing text during rotation ->
     *       reset local draft tracking so the buffered full transcript is written cleanly once.</li>
     * </ol>
     */
    boolean reconnectAfterRotation(InputConnection replacement) {
        if (replacement == null) return false;
        String draft = awaitingEditor() ? pendingDraft : composing;
        if (draft == null || draft.isEmpty()) {
            connection = replacement;
            composing = "";
            pendingDraft = null;
            lastRequest = "";
            composingStart = -1;
            regionReported = false;
            needsComposingRegionRestore = false;
            return true;
        }
        if (reconnect(replacement)) {
            return true;
        }
        int[] cursor = selection(replacement);
        CharSequence before = replacement.getTextBeforeCursor(draft.length(), 0);
        if (before != null && draft.equalsIgnoreCase(before.toString())) {
            int end = cursor != null && cursor[0] == cursor[1] ? cursor[0] : -1;
            if (end >= draft.length() && replacement.setComposingRegion(end - draft.length(), end)) {
                connection = replacement;
                composingStart = end - draft.length();
                composing = before.toString();
                pendingDraft = null;
                lastRequest = draft;
                regionReported = false;
                needsComposingRegionRestore = false;
                return true;
            }
            // Draft is already in the editor, but composing region cannot be restored safely.
            return false;
        }
        // Editor discarded uncommitted composing text on rotation: start fresh on the new connection.
        connection = replacement;
        composing = "";
        pendingDraft = null;
        lastRequest = "";
        composingStart = -1;
        regionReported = false;
        needsComposingRegionRestore = false;
        return true;
    }

    boolean update(String text) {
        String next = prepare(text);
        if (next == null) return false;
        if (next.equals(lastRequest)) return true;

        if (awaitingEditor() || !connection.setComposingText(next, 1)) return false;
        needsComposingRegionRestore = false;
        pendingDraft = next;
        confirmDraft(false);
        return true;
    }

    /** Read back a submitted draft without sending it to the editor a second time. */
    boolean confirmDraft(boolean allowFilteredPrefix) {
        String next = pendingDraft;
        if (next == null) return true;
        CharSequence before = connection.getTextBeforeCursor(next.length(), 0);
        if (before == null) return false;
        int end = selectionStart();
        if (next.contentEquals(before)
                && (composingStart < 0 || end < 0 || end == composingStart + next.length())) {
            if (needsComposingRegionRestore) {
                if (composingStart < 0
                        || !connection.setComposingRegion(composingStart, composingStart + next.length())) {
                    return false;
                }
                needsComposingRegionRestore = false;
            }
            composing = next;
        } else {
            // Some editors clamp the text to a length limit and drop its composing span.
            int length = end - composingStart;
            if (!allowFilteredPrefix || composingStart < 0 || length <= 0
                    || length >= next.length() || length > before.length() || !sameSuffix()) return false;
            String actual = before.subSequence(before.length() - length, before.length()).toString();
            if (!next.startsWith(actual) || !connection.setComposingRegion(composingStart, end)) {
                return false;
            }
            needsComposingRegionRestore = false;
            composing = actual;
        }
        lastRequest = next;
        pendingDraft = null;
        return true;
    }

    String prepare(String text) {
        if (composing.isEmpty()) {
            composingStart = selectionStart();
            CharSequence after = connection.getTextAfterCursor(SUFFIX_LIMIT, 0);
            originalSuffix = after != null && after.length() < SUFFIX_LIMIT ? after.toString() : null;
            CharSequence selected = connection.getSelectedText(0);
            replacedSelection = selected == null ? "" : selected.toString();
            CharSequence before = connection.getTextBeforeCursor(1, 0);
            beforeAnchor = before != null ? before.toString() : "";
            prefix = autoSpace ? DictationSpacing.leadingSpace(beforeAnchor, text) : "";
        } else if (!hasComposingText()) {
            return null;
        } else {
            prefix = autoSpace ? DictationSpacing.leadingSpace(beforeAnchor, text) : "";
        }
        return prefix + text;
    }

    String prepareFinal(String text) {
        String base = prepare(text);
        if (base == null) return null;
        CharSequence after = connection.getTextAfterCursor(1, 0);
        String suffix = autoSpace ? DictationSpacing.trailingSpace(text, after) : "";
        return base + suffix;
    }

    void restore() {
        if (awaitingEditor() && !confirmDraft(true)) return;
        if (!composing.isEmpty() && hasComposingText()) {
            connection.commitText(replacedSelection, 1);
        }
    }

    boolean selectionMoved(int oldStart, int oldEnd, int start, int end,
                           int candidatesStart, int candidatesEnd) {
        if (composing.isEmpty() && !awaitingEditor()) return false;
        if (candidatesStart >= 0 && candidatesEnd >= candidatesStart) {
            regionReported = true;
            needsComposingRegionRestore = false;
            return start != end || end != candidatesEnd;
        }
        if (start == end && composingStart >= 0) {
            String submitted = awaitingEditor() ? pendingDraft : composing;
            if (end == composingStart + submitted.length()) {
                // candidatesStart < 0 means the editor may have dropped the
                // composing span (e.g. via finishComposingText). Re-establish it
                // immediately if readable, or remember to restore it once the
                // delayed readback confirms the draft.
                if (matchesBeforeCursor(submitted)) {
                    needsComposingRegionRestore = false;
                    return !connection.setComposingRegion(composingStart, end);
                }
                if (awaitingEditor()) {
                    needsComposingRegionRestore = true;
                    return false;
                }
                return true;
            }
            if (awaitingEditor() && end > composingStart && end < composingStart + submitted.length()
                    && confirmDraft(true)) return false;
        }
        if (start == end && composingStart < 0 && !regionReported && oldStart >= 0 && oldEnd >= 0) {
            String submitted = awaitingEditor() ? pendingDraft : composing;
            int base = Math.min(oldStart, oldEnd);
            // Re-establish the composing span in case the editor dropped it
            // (e.g. via finishComposingText) before reporting selection.
            if (!submitted.isEmpty() && end == base + submitted.length()
                    && matchesBeforeCursor(submitted)
                    && connection.setComposingRegion(base, end)) {
                composingStart = base;
                if (awaitingEditor()) confirmDraft(false);
                return false;
            }
        }
        return regionReported || start != oldStart || end != oldEnd;
    }

    private boolean matchesBeforeCursor(String expected) {
        CharSequence before = connection.getTextBeforeCursor(expected.length(), 0);
        return before != null && expected.contentEquals(before);
    }

    private boolean sameSuffix() {
        if (originalSuffix == null) return false;
        CharSequence after = connection.getTextAfterCursor(SUFFIX_LIMIT, 0);
        return after != null && originalSuffix.contentEquals(after);
    }

    private boolean hasComposingText() {
        CharSequence before = connection.getTextBeforeCursor(composing.length(), 0);
        if (before == null || !composing.contentEquals(before)) return false;
        int end = selectionStart();
        return composingStart < 0 || end < 0 || end == composingStart + composing.length();
    }

    CommittedText trackCommit(String original) {
        if (composingStart < 0) return null;
        CommittedText committed = new CommittedText(
                connection, composingStart, original, beforeAnchor, autoSpace);
        return committed.matches(connection) ? committed : null;
    }

    /** Replaces only the original range in the connection that received it. */
    static final class CommittedText {
        private InputConnection connection;
        private final int start;
        private final String original;
        private final String beforeAnchor;
        private final boolean autoSpace;

        private CommittedText(InputConnection connection, int start, String original,
                              String beforeAnchor, boolean autoSpace) {
            this.connection = connection;
            this.start = start;
            this.original = original;
            this.beforeAnchor = beforeAnchor;
            this.autoSpace = autoSpace;
        }

        /** Rebinds to a recreated InputConnection for the exact same field after screen rotation. */
        void rebind(InputConnection replacement) {
            if (replacement != null) {
                this.connection = replacement;
            }
        }

        /** Returns a fresh handle tracking the updated text and length after step-1 replacement. */
        CommittedText forUpdatedText(String updated) {
            if (updated == null || updated.isEmpty()) return null;
            return new CommittedText(connection, start, updated, beforeAnchor, autoSpace);
        }

        boolean matches(InputConnection current) {
            return current == connection && matchesSelection(selection(current));
        }

        private boolean matchesSelection(int[] selection) {
            if (selection == null) return false;
            int end = start + original.length();
            int left = Math.min(selection[0], selection[1]);
            int right = Math.max(selection[0], selection[1]);
            if (left == end && right == end) {
                return sameText(connection.getTextBeforeCursor(original.length(), 0));
            }
            return left == start && right == end && sameText(connection.getSelectedText(0));
        }

        private boolean sameText(CharSequence text) {
            return text != null && original.contentEquals(text);
        }

        String replace(InputConnection current, String cleaned) {
            if (current != connection) return null;
            int[] previous = selection(current);
            if (!matchesSelection(previous)) return null;
            current.beginBatchEdit();
            try {
                if (!current.setSelection(start, start + original.length())) return null;
                if (sameText(current.getSelectedText(0))) {
                    CharSequence after = current.getTextAfterCursor(1, 0);
                    String replacement = DictationSpacing.format(
                            beforeAnchor, cleaned, after, autoSpace);
                    if (current.commitText(replacement, 1)) {
                        CharSequence landed = current.getTextBeforeCursor(replacement.length(), 0);
                        if (landed != null && replacement.contentEquals(landed)) {
                            return replacement;
                        }
                    }
                }
                current.setSelection(previous[0], previous[1]);
                return null;
            } finally {
                current.endBatchEdit();
            }
        }
    }

    private int selectionStart() {
        int[] selection = selection(connection);
        return selection == null ? -1 : Math.min(selection[0], selection[1]);
    }

    private static int[] selection(InputConnection connection) {
        if (Build.VERSION.SDK_INT >= 31) {
            SurroundingText text = connection.getSurroundingText(0, 0, 0);
            if (text != null && text.getOffset() >= 0
                    && text.getSelectionStart() >= 0 && text.getSelectionEnd() >= 0) {
                return new int[] { text.getOffset() + text.getSelectionStart(),
                        text.getOffset() + text.getSelectionEnd() };
            }
        }
        ExtractedText text = connection.getExtractedText(new ExtractedTextRequest(), 0);
        if (text == null || text.startOffset < 0
                || text.selectionStart < 0 || text.selectionEnd < 0) return null;
        return new int[] { text.startOffset + text.selectionStart,
                text.startOffset + text.selectionEnd };
    }
}
