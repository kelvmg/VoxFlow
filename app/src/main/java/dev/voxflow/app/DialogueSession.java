package dev.voxflow.app;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Deep in-process state machine for a Dialogue Translator session.
 *
 * <p>Owns the ordered {@link DialogueTurn} list, capture/translation mutual
 * exclusion, monotonic session/capture/translation sequence invalidation,
 * pre-boundary history isolation (zero network context for turns captured
 * before resume/language-change/translation-enablement), streaming in-place
 * delta updates, dirty/revision save tracking, and 180-degree split-view turn
 * projection.
 *
 * <p>Free of Android Views and Activity lifecycles so every invariant can be
 * verified directly on the JVM through this interface without reflection.
 */
final class DialogueSession {

    interface TranslationListener {
        void onStateChanged(boolean rerenderTurns);
        void onTranslationSuccess(@NonNull DialogueTurn turn, boolean shouldAutoSpeak);
        void onTranslationFailed(@NonNull DialogueTurn turn, @Nullable String rawError, int timeoutMs);
        void onConsentAborted();
    }

    enum StreamingAction {
        IGNORED,
        FAILED,
        DELTA_ADDED_NEW_TURN,
        DELTA_UPDATED_IN_PLACE,
        FINAL_EMPTY,
        FINAL_OFFLINE,
        FINAL_NEEDS_TRANSLATION
    }

    static final class StreamingOutcome {
        final StreamingAction action;
        @Nullable final DialogueTurn turn;
        final boolean createdNewTurn;

        StreamingOutcome(StreamingAction action, @Nullable DialogueTurn turn, boolean createdNewTurn) {
            this.action = action;
            this.turn = turn;
            this.createdNewTurn = createdNewTurn;
        }
    }

    enum TranscribedAction {
        IGNORED,
        EMPTY,
        OFFLINE,
        NEEDS_TRANSLATION
    }

    static final class TranscribedOutcome {
        final TranscribedAction action;
        @Nullable final DialogueTurn turn;

        TranscribedOutcome(TranscribedAction action, @Nullable DialogueTurn turn) {
            this.action = action;
            this.turn = turn;
        }
    }

    enum CaptureStatusAction {
        IGNORED,
        UPDATED,
        AUTO_STOP_OFFLINE,
        ERROR_NO_AUDIO,
        ERROR_RECOGNIZE_FAILED
    }

    static final class CaptureStatusOutcome {
        final CaptureStatusAction action;
        final boolean wasRecording;

        CaptureStatusOutcome(CaptureStatusAction action, boolean wasRecording) {
            this.action = action;
            this.wasRecording = wasRecording;
        }
    }

    private final List<DialogueTurn> turns = new ArrayList<>();

    private String langA = "";
    private String langB = "";
    private boolean offlineOnly = false;
    private boolean sessionAutoSpeak = false;
    private int networkContextStartTurnId = 0;

    private boolean resumedFromSavedEntry = false;
    private long savedEntryId = -1L;
    private int loadedEntryRevision = 0;
    private String savedTitle = "";
    private String lastSavedSnapshot = "";

    private int nextTurnId = 1;
    private int captureSeq = 0;
    private int activeCaptureId = -1;
    private boolean recording = false;
    private boolean streamingCapture = false;
    private boolean awaitingTranscript = false;
    private boolean translating = false;
    private boolean activeSideA = true;
    private String lastNativeStatus = "Ready";
    @Nullable private DialogueTurn liveStreamingTurn;
    @Nullable private PostProcessor.Task activeTranslationTask;
    private int translatingTurnId = -1;
    private long dialogueSessionId = 1L;
    private long translationRequestSeq = 0L;
    private String consentedRecipientKey = "";
    private long consentedRevocationEpoch = -1L;
    private int speakingTurnId = DialogueTts.TURN_NONE;

    /**
     * Shared preparation helper for strictly one-shot single-turn retry with
     * zero conversation context, used by both {@link DialogueActivity}
     * (pre-boundary turns) and {@link DialogueDetailActivity} (saved history).
     */
    static AiExecutionGateway.ConsentCheck prepareSingleShotRetry(
            @NonNull AiExecutionGateway gateway,
            @NonNull DialogueTurn turn,
            @Nullable String glossaryPrefix) {
        String template = DialoguePrompt.buildTemplate(
                turn.sourceLang,
                turn.targetLang,
                Collections.emptyList(),
                glossaryPrefix == null ? "" : glossaryPrefix,
                false);
        return gateway.prepareConsent(
                AiExecutionGateway.ConsentScope.DIALOGUE_SINGLE_SHOT, template, 0, false);
    }

    List<DialogueTurn> getTurns() {
        return turns;
    }

    boolean isEmpty() {
        return turns.isEmpty();
    }

    int getNextTurnId() {
        return nextTurnId;
    }

    String getLangA() {
        return langA;
    }

    String getLangB() {
        return langB;
    }

    void setLanguages(String langA, String langB) {
        this.langA = langA == null ? "" : langA;
        this.langB = langB == null ? "" : langB;
    }

    boolean isOfflineOnly() {
        return offlineOnly;
    }

    void setOfflineOnly(boolean offlineOnly) {
        this.offlineOnly = offlineOnly;
    }

    void enableTranslationMode() {
        offlineOnly = false;
        // Server context must never include turns captured before explicit translation enablement.
        networkContextStartTurnId = nextTurnId;
    }

    boolean isSessionAutoSpeak() {
        return sessionAutoSpeak;
    }

    void setSessionAutoSpeak(boolean enabled) {
        this.sessionAutoSpeak = enabled;
    }

    boolean toggleAutoSpeak() {
        sessionAutoSpeak = !sessionAutoSpeak;
        return sessionAutoSpeak;
    }

    int getNetworkContextStartTurnId() {
        return networkContextStartTurnId;
    }

    boolean isPreBoundaryTurn(@NonNull DialogueTurn turn) {
        return turn.id < networkContextStartTurnId;
    }

    boolean isResumedFromSavedEntry() {
        return resumedFromSavedEntry;
    }

    long getSavedEntryId() {
        return savedEntryId;
    }

    int getLoadedEntryRevision() {
        return loadedEntryRevision;
    }

    String getSavedTitle() {
        return savedTitle;
    }

    String getLastSavedSnapshot() {
        return lastSavedSnapshot;
    }

    String getConsentedRecipientKey() {
        return consentedRecipientKey;
    }

    long getConsentedRevocationEpoch() {
        return consentedRevocationEpoch;
    }

    void rememberConsentedRecipient(String recipientKey, long revocationEpoch) {
        this.consentedRecipientKey = recipientKey == null ? "" : recipientKey;
        this.consentedRevocationEpoch = revocationEpoch;
    }

    int getSpeakingTurnId() {
        return speakingTurnId;
    }

    void setSpeakingTurnId(int turnId) {
        this.speakingTurnId = turnId;
    }

    boolean isRecording() {
        return recording;
    }

    boolean isStreamingCapture() {
        return streamingCapture;
    }

    boolean isAwaitingTranscript() {
        return awaitingTranscript;
    }

    boolean isTranslating() {
        return translating;
    }

    boolean isActiveSideA() {
        return activeSideA;
    }

    int getTranslatingTurnId() {
        return translatingTurnId;
    }

    String getLastNativeStatus() {
        return lastNativeStatus;
    }

    void setLastNativeStatus(@Nullable String status) {
        this.lastNativeStatus = status == null ? "" : status;
    }

    @Nullable
    DialogueTurn getLiveStreamingTurn() {
        return liveStreamingTurn;
    }

    boolean isOperationActive() {
        return recording || awaitingTranscript || translating;
    }

    void restoreState(List<DialogueTurn> restoredTurns,
                      int nextTurnId,
                      long savedEntryId,
                      int loadedEntryRevision,
                      String savedTitle,
                      String lastSavedSnapshot,
                      boolean offlineOnly,
                      int networkContextStartTurnId,
                      boolean sessionAutoSpeak,
                      String consentedRecipientKey,
                      long consentedRevocationEpoch,
                      boolean resumedFromSavedEntry,
                      String langA,
                      String langB) {
        turns.clear();
        if (restoredTurns != null) {
            turns.addAll(restoredTurns);
        }
        this.nextTurnId = Math.max(1, nextTurnId);
        this.savedEntryId = savedEntryId;
        this.loadedEntryRevision = loadedEntryRevision;
        this.savedTitle = savedTitle == null ? "" : savedTitle;
        this.lastSavedSnapshot = lastSavedSnapshot == null ? "" : lastSavedSnapshot;
        this.offlineOnly = offlineOnly;
        this.networkContextStartTurnId = networkContextStartTurnId;
        this.sessionAutoSpeak = sessionAutoSpeak;
        this.consentedRecipientKey = consentedRecipientKey == null ? "" : consentedRecipientKey;
        this.consentedRevocationEpoch = consentedRevocationEpoch;
        this.resumedFromSavedEntry = resumedFromSavedEntry;
        this.langA = langA == null ? "" : langA;
        this.langB = langB == null ? "" : langB;
    }

    void loadResumedEntry(@NonNull JournalEntry existing) {
        resumedFromSavedEntry = true;
        savedEntryId = existing.id;
        loadedEntryRevision = existing.revision;
        savedTitle = existing.title == null ? "" : existing.title;
        turns.clear();
        turns.addAll(existing.parseTurns());
        int maxId = 0;
        for (DialogueTurn t : turns) {
            if (t.id > maxId) maxId = t.id;
        }
        nextTurnId = maxId + 1;
        // Resumed history stays on device; network context starts with new turns.
        networkContextStartTurnId = nextTurnId;
        lastSavedSnapshot = JournalEntry.encodeTurns(turns);
        if (!existing.langA.isEmpty() && !existing.langB.isEmpty()) {
            // Session-local languages: never overwrite global DialogueSettings on resume.
            langA = existing.langA;
            langB = existing.langB;
        }
    }

    boolean hasUnsavedChanges() {
        if (turns.isEmpty()) return false;
        return savedEntryId <= 0 || !lastSavedSnapshot.equals(JournalEntry.encodeTurns(turns));
    }

    boolean isSavedUpToDate() {
        return !turns.isEmpty()
                && savedEntryId > 0
                && lastSavedSnapshot.equals(JournalEntry.encodeTurns(turns));
    }

    void markSaved(long entryId, int revision, String title) {
        this.savedEntryId = entryId;
        this.loadedEntryRevision = revision;
        this.savedTitle = title == null ? "" : title;
        this.lastSavedSnapshot = JournalEntry.encodeTurns(turns);
    }

    /**
     * Applies updated language pair preferences. Returns {@code true} if the
     * language pair changed (resetting the network context boundary and consent).
     */
    boolean applyLanguagePair(String newLangA, String newLangB) {
        String prevA = langA;
        String prevB = langB;
        langA = newLangA == null ? "" : newLangA;
        langB = newLangB == null ? "" : newLangB;
        boolean pairChanged = prevA != null && prevB != null
                && !prevA.isEmpty() && !prevB.isEmpty()
                && (!prevA.equals(langA) || !prevB.equals(langB));
        if (pairChanged) {
            networkContextStartTurnId = nextTurnId;
            consentedRecipientKey = "";
            consentedRevocationEpoch = -1L;
        }
        return pairChanged;
    }

    /**
     * Reconciles cached consent tracking with live recipient/epoch settings.
     * Returns {@code true} if a prior consent became invalid (cancelling any
     * in-flight translation and advancing the network context boundary).
     */
    boolean reconcileRecipient(String currentRecipient, long currentRevocationEpoch) {
        if (consentedRecipientKey.isEmpty()) return false;
        if (consentedRecipientKey.equals(currentRecipient)
                && consentedRevocationEpoch == currentRevocationEpoch) {
            return false;
        }
        consentedRecipientKey = "";
        consentedRevocationEpoch = -1L;
        networkContextStartTurnId = nextTurnId;
        if (activeTranslationTask != null) {
            activeTranslationTask.cancel();
            activeTranslationTask = null;
            int cancelledTurnId = translatingTurnId;
            translating = false;
            translatingTurnId = -1;
            DialogueTurn cancelledTurn = findTurnById(cancelledTurnId);
            if (cancelledTurn != null) {
                cancelledTurn.translating = false;
            }
        }
        return true;
    }

    /**
     * Starts a new recording capture for side A or B. Returns the allocated
     * capture ID, or {@code -1} if another operation is already active.
     */
    int beginRecording(boolean sideA, boolean streaming) {
        if (isOperationActive()) return -1;
        if (activeTranslationTask != null) {
            activeTranslationTask.cancel();
            activeTranslationTask = null;
        }
        activeSideA = sideA;
        captureSeq++;
        activeCaptureId = captureSeq;
        recording = true;
        streamingCapture = streaming;
        awaitingTranscript = false;
        translating = false;
        liveStreamingTurn = null;
        lastNativeStatus = "Listening...";
        return activeCaptureId;
    }

    /** Reverts a started recording when the native runtime cannot open. */
    void abortRecordingStart() {
        recording = false;
        streamingCapture = false;
        activeCaptureId = -1;
    }

    /** Stops an active recording and transitions to awaiting transcript. */
    boolean stopActiveRecording() {
        if (!recording) return false;
        recording = false;
        awaitingTranscript = true;
        return true;
    }

    /**
     * Cancels any active recording, transcription wait, or in-flight
     * translation. Returns {@code true} if the turn list or a turn's
     * translating flag was modified and requires UI re-render.
     */
    boolean cancelActiveSession() {
        int cancelledTurnId = translatingTurnId;
        captureSeq++;
        translationRequestSeq++;
        activeCaptureId = -1;
        recording = false;
        streamingCapture = false;
        awaitingTranscript = false;
        translating = false;
        translatingTurnId = -1;
        boolean turnsChanged = false;
        if (cancelledTurnId > 0) {
            DialogueTurn cancelledTurn = findTurnById(cancelledTurnId);
            if (cancelledTurn != null && cancelledTurn.translating) {
                cancelledTurn.translating = false;
                turnsChanged = true;
            }
        }
        if (liveStreamingTurn != null) {
            turns.remove(liveStreamingTurn);
            liveStreamingTurn = null;
            turnsChanged = true;
        }
        lastNativeStatus = "Ready";
        if (activeTranslationTask != null) {
            activeTranslationTask.cancel();
            activeTranslationTask = null;
        }
        return turnsChanged;
    }

    /** Cancels in-flight work during Activity teardown. */
    void destroy() {
        if (activeTranslationTask != null) {
            activeTranslationTask.cancel();
            activeTranslationTask = null;
        }
        activeCaptureId = -1;
        recording = false;
        streamingCapture = false;
        awaitingTranscript = false;
        translating = false;
        translatingTurnId = -1;
    }

    /** Clears all turns, resets saved metadata, and starts a fresh session epoch. */
    void clearAll() {
        dialogueSessionId++;
        cancelActiveSession();
        turns.clear();
        savedEntryId = -1L;
        loadedEntryRevision = 0;
        savedTitle = "";
        lastSavedSnapshot = "";
        resumedFromSavedEntry = false;
        consentedRecipientKey = "";
        consentedRevocationEpoch = -1L;
        networkContextStartTurnId = nextTurnId;
        sessionAutoSpeak = false;
    }

    CaptureStatusOutcome onCaptureStatus(int captureId, int statusCode) {
        if (captureId != activeCaptureId) {
            return new CaptureStatusOutcome(CaptureStatusAction.IGNORED, false);
        }
        lastNativeStatus = NativeCaptureStatus.toLegacyLabel(statusCode);
        if (statusCode == NativeCaptureStatus.BUFFER_LIMIT_REACHED) {
            if (recording && !streamingCapture) {
                return new CaptureStatusOutcome(CaptureStatusAction.AUTO_STOP_OFFLINE, true);
            }
            return new CaptureStatusOutcome(CaptureStatusAction.IGNORED, false);
        }
        if (NativeCaptureStatus.isError(statusCode)) {
            boolean wasRecording = recording;
            activeCaptureId = -1;
            recording = false;
            streamingCapture = false;
            awaitingTranscript = false;
            liveStreamingTurn = null;
            CaptureStatusAction action = statusCode == NativeCaptureStatus.ERROR_NO_AUDIO
                    ? CaptureStatusAction.ERROR_NO_AUDIO
                    : CaptureStatusAction.ERROR_RECOGNIZE_FAILED;
            return new CaptureStatusOutcome(action, wasRecording);
        }
        return new CaptureStatusOutcome(CaptureStatusAction.UPDATED, false);
    }

    boolean onCaptureError(int captureId) {
        if (captureId != activeCaptureId) return false;
        activeCaptureId = -1;
        recording = false;
        streamingCapture = false;
        awaitingTranscript = false;
        liveStreamingTurn = null;
        return true;
    }

    boolean onTranscriptionEmptyFinished(int captureId) {
        if (captureId != activeCaptureId) return false;
        activeCaptureId = -1;
        recording = false;
        streamingCapture = false;
        awaitingTranscript = false;
        return true;
    }

    /**
     * Updates the active streaming turn in-place without forcing full history
     * teardown on subsequent partial deltas. Returns {@code true} if a brand
     * new turn was created and appended (requiring full render).
     */
    boolean applyStreamingDeltaInPlace(@NonNull String trimmed) {
        if (liveStreamingTurn == null) {
            String src = activeSideA ? langA : langB;
            String dst = activeSideA ? langB : langA;
            liveStreamingTurn = new DialogueTurn(nextTurnId++, activeSideA, src, dst, trimmed);
            turns.add(liveStreamingTurn);
            return true;
        }
        liveStreamingTurn.originalText = trimmed;
        return false;
    }

    StreamingOutcome onStreamingResult(int captureId, @Nullable String text,
                                       boolean finalResult, boolean failed) {
        if (captureId != activeCaptureId) {
            return new StreamingOutcome(StreamingAction.IGNORED, null, false);
        }
        String trimmed = text == null ? "" : text.trim();
        if (failed) {
            activeCaptureId = -1;
            recording = false;
            streamingCapture = false;
            awaitingTranscript = false;
            liveStreamingTurn = null;
            return new StreamingOutcome(StreamingAction.FAILED, null, false);
        }
        boolean createdNew = false;
        if (!trimmed.isEmpty()) {
            createdNew = applyStreamingDeltaInPlace(trimmed);
        }
        if (finalResult) {
            activeCaptureId = -1;
            recording = false;
            streamingCapture = false;
            awaitingTranscript = false;
            DialogueTurn finished = liveStreamingTurn;
            liveStreamingTurn = null;
            if (finished != null && !finished.originalText.trim().isEmpty()) {
                if (offlineOnly) {
                    finished.localOnly = true;
                    return new StreamingOutcome(StreamingAction.FINAL_OFFLINE, finished, createdNew);
                }
                return new StreamingOutcome(StreamingAction.FINAL_NEEDS_TRANSLATION, finished, createdNew);
            }
            return new StreamingOutcome(StreamingAction.FINAL_EMPTY, null, false);
        }
        if (trimmed.isEmpty()) {
            return new StreamingOutcome(StreamingAction.IGNORED, null, false);
        }
        return new StreamingOutcome(
                createdNew ? StreamingAction.DELTA_ADDED_NEW_TURN : StreamingAction.DELTA_UPDATED_IN_PLACE,
                liveStreamingTurn,
                createdNew);
    }

    TranscribedOutcome onOfflineTranscribed(int captureId, @Nullable String text) {
        if (captureId != activeCaptureId) {
            return new TranscribedOutcome(TranscribedAction.IGNORED, null);
        }
        activeCaptureId = -1;
        recording = false;
        awaitingTranscript = false;
        String trimmed = text == null ? "" : text.trim();
        if (trimmed.isEmpty()) {
            return new TranscribedOutcome(TranscribedAction.EMPTY, null);
        }
        String src = activeSideA ? langA : langB;
        String dst = activeSideA ? langB : langA;
        DialogueTurn turn = new DialogueTurn(nextTurnId++, activeSideA, src, dst, trimmed);
        if (offlineOnly) {
            turn.localOnly = true;
            turns.add(turn);
            return new TranscribedOutcome(TranscribedAction.OFFLINE, turn);
        }
        turns.add(turn);
        return new TranscribedOutcome(TranscribedAction.NEEDS_TRANSLATION, turn);
    }

    /**
     * Prepares a live-dialogue translation {@link AiExecutionGateway.ConsentCheck}
     * including only post-boundary conversation context.
     */
    AiExecutionGateway.ConsentCheck prepareLiveTranslation(@NonNull AiExecutionGateway gateway,
                                                           @NonNull DialogueTurn turn,
                                                           @Nullable String glossaryPrefix) {
        List<DialoguePrompt.ContextLine> history =
                DialoguePrompt.selectNetworkContext(turns, turn.id, networkContextStartTurnId);
        String template = DialoguePrompt.buildTemplate(
                turn.sourceLang,
                turn.targetLang,
                history,
                glossaryPrefix == null ? "" : glossaryPrefix,
                true);
        return gateway.prepareConsent(AiExecutionGateway.ConsentScope.DIALOGUE_LIVE, template, 0, false);
    }

    /**
     * Executes an authorized translation request for {@code turn} through
     * {@code gateway}. Refuses to start (without mutating {@code activeSideA}
     * or {@code translating}) while another capture or translation is active.
     */
    boolean beginTranslation(@NonNull DialogueTurn turn,
                             @NonNull AiExecutionGateway gateway,
                             @Nullable PostProcessor.Config config,
                             @NonNull TranslationListener listener) {
        if (isOperationActive()) {
            listener.onStateChanged(false);
            return false;
        }
        if (config == null || gateway.isConsentWithdrawn(config)) {
            listener.onConsentAborted();
            return false;
        }
        if (activeTranslationTask != null) {
            activeTranslationTask.cancel();
            activeTranslationTask = null;
        }
        String quoted = DialoguePrompt.quoteUtterance(turn.originalText);

        translating = true;
        translatingTurnId = turn.id;
        activeSideA = turn.fromSideA;
        turn.translating = true;
        turn.translationError = null;
        listener.onStateChanged(true);

        final int turnId = turn.id;
        final long sessionId = dialogueSessionId;
        final long reqSeq = ++translationRequestSeq;
        final String sentSrc = turn.sourceLang;
        final String sentDst = turn.targetLang;
        final PostProcessor.Config sentConfig = config;

        activeTranslationTask = gateway.run(quoted, sentConfig, true, true, (resultText, error) -> {
            if (sessionId != dialogueSessionId
                    || reqSeq != translationRequestSeq
                    || translatingTurnId != turnId) {
                return;
            }
            activeTranslationTask = null;
            translating = false;
            translatingTurnId = -1;
            if (gateway.isConsentWithdrawn(sentConfig)) {
                DialogueTurn target = findTurnById(turnId);
                if (target != null) target.translating = false;
                listener.onStateChanged(true);
                return;
            }
            DialogueTurn target = findTurnById(turnId);
            if (target == null || !sentSrc.equals(target.sourceLang) || !sentDst.equals(target.targetLang)) {
                listener.onStateChanged(false);
                return;
            }
            target.translating = false;
            String cleaned = DialoguePrompt.cleanTranslation(resultText);
            if (error == null && !cleaned.isEmpty()) {
                target.translatedText = cleaned;
                target.translationError = null;
                listener.onTranslationSuccess(target, !recording && sessionAutoSpeak);
            } else {
                listener.onTranslationFailed(target, error, sentConfig.timeoutMs);
            }
            listener.onStateChanged(true);
        });
        return true;
    }

    DialogueTurn addSyntheticTurn(boolean fromSideA, String original, @Nullable String translated,
                                  @Nullable String error, boolean localOnly) {
        String src = fromSideA ? langA : langB;
        String dst = fromSideA ? langB : langA;
        DialogueTurn turn = new DialogueTurn(nextTurnId++, fromSideA, src, dst, original);
        turn.translatedText = translated == null ? "" : translated;
        turn.translationError = error;
        turn.localOnly = localOnly;
        turns.add(turn);
        return turn;
    }

    @Nullable
    DialogueTurn findTurnById(int id) {
        for (DialogueTurn t : turns) {
            if (t.id == id) return t;
        }
        return null;
    }

    @Nullable
    DialogueTurn latestTurnForSide(boolean fromSideA) {
        for (int i = turns.size() - 1; i >= 0; i--) {
            DialogueTurn t = turns.get(i);
            if (t.fromSideA == fromSideA) return t;
        }
        return null;
    }
}
