package dev.voxflow.app;

import android.view.inputmethod.EditorInfo;

/**
 * Holds a transcribed (and optionally post-processed) dictation result deferred
 * because no text editor was focused when recognition finished.
 *
 * <p>Replaces 10 separate nullable {@code pendingCommit*} fields in
 * {@link RustInputMethodService} with a single atomic object whose validity
 * rules (sequence match, strict selection match, and consent fallback to raw
 * text) are directly unit-testable on the JVM.
 */
final class ImeDeferredCommit {
    final String text;
    final String rawFallback;
    final long consentEpoch;
    final long translationEpoch;
    final String targetLanguage;
    final String recipientKey;
    final EditorTarget target;
    final int dictationSeq;
    final int[] selection;
    int session;

    ImeDeferredCommit(String text,
                      String rawFallback,
                      long consentEpoch,
                      long translationEpoch,
                      String targetLanguage,
                      String recipientKey,
                      EditorTarget target,
                      int session,
                      int dictationSeq,
                      int[] selection) {
        this.text = text;
        this.rawFallback = rawFallback;
        this.consentEpoch = consentEpoch;
        this.translationEpoch = translationEpoch;
        this.targetLanguage = targetLanguage == null ? "" : targetLanguage;
        this.recipientKey = recipientKey == null ? "" : recipientKey;
        this.target = target;
        this.session = session;
        this.dictationSeq = dictationSeq;
        this.selection = selection;
    }

    boolean matchesEditor(EditorInfo info) {
        return target != null && target.matches(info);
    }

    boolean matchesTarget(EditorTarget other) {
        return target != null && target.matchesTarget(other);
    }

    void rebindSession(int newSession) {
        this.session = newSession;
    }

    boolean matchesSession(int currentDictationSeq, boolean sameField) {
        return text != null
                && dictationSeq == currentDictationSeq
                && target != null
                && sameField;
    }

    boolean canFlush(int currentDictationSeq, boolean sameField, int[] liveSelection) {
        return matchesSession(currentDictationSeq, sameField)
                && DictationRangeGuard.liveSelectionMatchesStrict(selection, liveSelection);
    }

    /**
     * Returns the processed text only while both processing and (if used)
     * translation consent remain active; otherwise degrades safely to the raw
     * local transcript when available.
     */
    String resolveText(boolean processingStillValid, boolean translationStillValid) {
        boolean translationOk = targetLanguage.isEmpty() || translationStillValid;
        if (rawFallback != null && (!processingStillValid || !translationOk)) {
            return rawFallback;
        }
        return text;
    }
}
