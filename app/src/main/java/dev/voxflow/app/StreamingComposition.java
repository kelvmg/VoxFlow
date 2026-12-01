package dev.voxflow.app;

import android.os.Build;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.SurroundingText;

/** Text owned by one capture and its original editor connection. */
final class StreamingComposition {
    final InputConnection connection;
    private String replacedSelection = "";
    private String prefix = "";
    private String composing = "";
    private String lastRequest = "";
    private int composingStart = -1;
    private boolean regionReported;

    StreamingComposition(InputConnection connection) {
        this.connection = connection;
    }

    boolean update(String text) {
        String next = prepare(text);
        if (next == null) return false;
        if (next.equals(lastRequest)) return true;

        connection.beginBatchEdit();
        try {
            if (!connection.setComposingText(next, 1)) return false;
            CharSequence before = connection.getTextBeforeCursor(next.length(), 0);
            if (before != null && next.contentEquals(before)) {
                composing = next;
            } else {
                // A length filter can keep only a prefix and remove its
                // composing span. Restore the span using the observed cursor.
                int end = selectionStart();
                int length = end - composingStart;
                if (before == null || composingStart < 0 || length <= 0
                        || length >= next.length() || length > before.length()) return false;
                String actual = before.subSequence(before.length() - length, before.length()).toString();
                if (!next.startsWith(actual)) return false;
                composing = actual;
                if (!connection.setComposingRegion(composingStart, end)) return false;
            }
            lastRequest = next;
            return true;
        } finally {
            connection.endBatchEdit();
        }
    }

    String prepare(String text) {
        if (composing.isEmpty()) {
            composingStart = selectionStart();
            CharSequence selected = connection.getSelectedText(0);
            replacedSelection = selected == null ? "" : selected.toString();
            CharSequence before = connection.getTextBeforeCursor(1, 0);
            prefix = before != null && before.length() > 0
                    && !Character.isWhitespace(before.charAt(before.length() - 1)) ? " " : "";
        } else if (!hasComposingText()) {
            return null;
        }
        return prefix + text;
    }

    void restore() {
        if (!composing.isEmpty() && hasComposingText()) {
            connection.commitText(replacedSelection, 1);
        }
    }

    boolean selectionMoved(int oldStart, int oldEnd, int start, int end,
                           int candidatesStart, int candidatesEnd) {
        if (composing.isEmpty()) return false;
        if (candidatesStart >= 0 && candidatesEnd >= candidatesStart) {
            regionReported = true;
            return start != end || end != candidatesEnd;
        }
        return regionReported || start != oldStart || end != oldEnd;
    }

    private boolean hasComposingText() {
        CharSequence before = connection.getTextBeforeCursor(composing.length(), 0);
        return before != null && composing.contentEquals(before);
    }

    private int selectionStart() {
        if (Build.VERSION.SDK_INT >= 31) {
            SurroundingText surrounding = connection.getSurroundingText(0, 0, 0);
            if (surrounding != null && surrounding.getOffset() >= 0) {
                return surrounding.getOffset()
                        + Math.min(surrounding.getSelectionStart(), surrounding.getSelectionEnd());
            }
        }
        ExtractedText extracted = connection.getExtractedText(new ExtractedTextRequest(), 0);
        if (extracted == null || extracted.selectionStart < 0 || extracted.selectionEnd < 0) return -1;
        return extracted.startOffset + Math.min(extracted.selectionStart, extracted.selectionEnd);
    }
}
