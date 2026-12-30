package dev.voxflow.app;

import android.content.Context;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.ExtractedText;
import android.view.inputmethod.ExtractedTextRequest;
import android.view.inputmethod.InputConnection;

/**
 * Tracks a recently committed dictation anchor so manual corrections in
 * non-sensitive fields can be observed locally by {@link DictationFixStore}
 * when the user finishes editing or starts the next dictation.
 */
final class ImeFixObservationTracker {
    private String insertedText = null;
    private int session = -1;
    private int anchorStart = -1;
    private boolean fieldSensitive = false;

    boolean hasPending() {
        return insertedText != null;
    }

    void recordAnchor(Context context, InputConnection ic, EditorInfo info,
                      String committed, int inputSession, boolean dictationSensitive) {
        if (ic == null || committed == null || committed.trim().isEmpty()) {
            clear();
            return;
        }
        if (dictationSensitive
                || !EditorTarget.isDictationLearningAllowed(info)
                || !DictationFixStore.isLearningEnabled(context)) {
            clear();
            return;
        }
        int anchor = -1;
        ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
        if (et != null && et.startOffset >= 0 && et.selectionEnd >= 0) {
            int absEnd = et.startOffset + et.selectionEnd;
            anchor = Math.max(0, absEnd - committed.length());
        }
        insertedText = committed.trim();
        session = inputSession;
        anchorStart = anchor;
        fieldSensitive = false;
    }

    /** Package-private anchor setter for pure JVM unit tests. */
    void recordAnchorForTest(String inserted, int inputSession, int anchor, boolean sensitive) {
        insertedText = inserted == null ? null : inserted.trim();
        session = inputSession;
        anchorStart = anchor;
        fieldSensitive = sensitive;
    }

    void flush(Context context, InputConnection ic, EditorInfo info, int inputSession) {
        String inserted = insertedText;
        int recordedSession = session;
        int anchor = anchorStart;
        boolean sensitive = fieldSensitive;
        clear();
        if (inserted == null || inserted.isEmpty() || sensitive || recordedSession != inputSession) {
            return;
        }
        if (!DictationFixStore.isLearningEnabled(context)) return;
        if (ic == null || !EditorTarget.isDictationLearningAllowed(info)) return;

        String editedSegment = null;
        ExtractedText et = ic.getExtractedText(new ExtractedTextRequest(), 0);
        if (et != null && et.text != null && et.startOffset >= 0 && anchor >= et.startOffset) {
            editedSegment = extractEditedSegment(et.text.toString(), et.startOffset, anchor, inserted.length());
        } else {
            CharSequence before = ic.getTextBeforeCursor(inserted.length() + 48, 0);
            if (before != null && before.length() > 0) {
                editedSegment = extractFromTextBefore(before.toString());
            }
        }
        if (editedSegment != null && !editedSegment.isEmpty()) {
            DictationFixStore.observeEdit(context, inserted, editedSegment);
        }
    }

    void clear() {
        insertedText = null;
        session = -1;
        anchorStart = -1;
        fieldSensitive = false;
    }

    /** Pure helper extracting the edited single-line span starting at {@code anchorStart}. */
    static String extractEditedSegment(String fullText, int startOffset, int anchorStart, int insertedLength) {
        if (fullText == null || startOffset < 0 || anchorStart < startOffset) return null;
        int relAnchor = anchorStart - startOffset;
        if (relAnchor < 0 || relAnchor > fullText.length()) return null;
        int end = Math.min(fullText.length(), relAnchor + Math.max(0, insertedLength) + 64);
        int nl = fullText.indexOf('\n', relAnchor);
        if (nl >= relAnchor && nl < end) {
            end = nl;
        }
        String trimmed = fullText.substring(relAnchor, end).trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    /** Pure fallback extractor from the last line of {@code textBeforeCursor}. */
    static String extractFromTextBefore(String textBefore) {
        if (textBefore == null || textBefore.isEmpty()) return null;
        int nl = textBefore.lastIndexOf('\n');
        String line = nl >= 0 ? textBefore.substring(nl + 1) : textBefore;
        String trimmed = line.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
