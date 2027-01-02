package dev.voxflow.app;

import android.content.res.Configuration;
import android.os.Build;
import android.text.InputType;
import android.util.Log;
import android.view.autofill.AutofillId;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.io.File;

/**
 * Deep, self-contained keyboard dictation session owning the complete lifecycle
 * of one voice-input flow inside {@link RustInputMethodService}:
 *
 * <ul>
 *   <li>capture start / stop / cancel and model-warmup wait ({@code recordPendingLoad}),</li>
 *   <li>streaming composition, draft confirmation retries, and portrait/landscape/foldable
 *       rotation hold &amp; reattachment,</li>
 *   <li>strict editor identity, live cursor/selection verification, password tainting,
 *       and {@link ImeDeferredCommit} holding/flushing,</li>
 *   <li>range-guarded in-place replacement ({@link DictationRangeGuard}) and server
 *       post-processing/translation retry via {@link ImePostProcessingController},</li>
 *   <li>dictation sequence invalidation so late native or network callbacks can never
 *       corrupt a newer session or paste into another field.</li>
 * </ul>
 *
 * <p>All Android framework, native JNI, and UI dependencies are injected behind
 * narrow {@link NativeBridge}, {@link EditorAdapter}, {@link SystemAdapter},
 * and {@link UiCallbacks} interfaces, allowing full lifecycle verification on
 * the JVM without Android instrumentation.
 */
final class ImeDictationSession {

    private static final String TAG = "VoxFlowDictation";

    static final int NOTICE_NONE = 0;
    static final int NOTICE_INFO = 1;
    static final int NOTICE_SUCCESS = 2;
    static final int NOTICE_ERROR = 3;

    static final long SUCCESS_NOTICE_MS = 2000L;
    static final long ERROR_NOTICE_MS = 8000L;
    static final long ROTATION_GRACE_MS = 2500L;
    static final long FINISH_INPUT_RACE_MS = 180L;
    static final int EDITOR_CONFIRM_INTERVAL_MS = 50;
    static final int EDITOR_CONFIRM_ATTEMPTS = 6;

    enum UiMessage {
        EMPTY_RESULT,
        RECOGNIZE_FAILED,
        STREAMING_EDITOR_UNAVAILABLE,
        NOT_CONFIGURED
    }

    static final class StartInputResult {
        final int sessionBefore;
        final int sessionAfter;
        final boolean isEditor;
        final boolean resumedStreaming;

        StartInputResult(int sessionBefore, int sessionAfter,
                         boolean isEditor, boolean resumedStreaming) {
            this.sessionBefore = sessionBefore;
            this.sessionAfter = sessionAfter;
            this.isEditor = isEditor;
            this.resumedStreaming = resumedStreaming;
        }
    }

    interface NativeBridge {
        void startRecording(int captureId);
        void stopRecording();
        void cancelRecording();
        void startStreaming(int captureId, String modelDirectory, String runtimePath);
    }

    interface EditorAdapter {
        @Nullable InputConnection getInputConnection();
        @Nullable EditorInfo getEditorInfo();
        boolean isSelectTranscriptionEnabled();
        String applyDictationFixes(String text);
        void recordFixAnchor(InputConnection ic, @Nullable EditorInfo info,
                             String committed, int session, boolean sensitive);
        void flushFixObservation();
        void clearFixObservation();
    }

    interface SystemAdapter {
        long uptimeMs();
        void post(Runnable action);
        void postDelayed(Runnable action, long delayMs);
        void removeCallbacks(Runnable action);

        boolean hasMicPermission();
        boolean isStreamingEnabled();
        @Nullable File streamingModelDirectory();
        boolean hasStreamingModel();
        @Nullable String streamingRuntimePath();
        boolean hasAnyOfflineModel();

        boolean isPauseAudioEnabled();
        boolean isStopOnHideEnabled();
        boolean isAutoRecordEnabled();

        MicrophoneArbiter.Conflict checkMicAvailability();
        boolean tryAcquireMic();
        void releaseMic();
        @Nullable String micConflictMessage(MicrophoneArbiter.Conflict conflict);

        void requestAudioPause();
        void abandonAudioPause();

        void startMicSilenceMonitor(Runnable onSilencedChanged);
        void stopMicSilenceMonitor();
        void resetMicSilenceCapture();
        boolean isMicCurrentlySilenced();
        boolean wasMicBlockedByOtherApp();
        void onMicAudioLevel(float level);

        PostProcessor.Config freezeConfig(boolean sensitive);
        boolean isEffectiveProcessingEnabled();
        boolean isConsentedProcessingActive(long consentEpoch, String recipientKey);
        boolean isConsentedTranslationActive(long consentEpoch, long translationEpoch, String recipientKey);
        long getConsentEpoch();
        long getTranslationEpoch();
        String getRecipientKey();
        long getGlobalRevocationEpoch();

        String describePostProcessingFailure(String error, int timeoutMs);
        String message(UiMessage msg);
    }

    interface UiCallbacks {
        boolean isLettersSurfaceOpen();
        void onRecordingStateChanged(boolean recording, boolean wasRecording);
        void onUiStateChanged();
        void onStatusRowUpdated();
        void onCloseOverlaysForCapture();
        void onRecordHaptic(boolean start);
        void onAudioLevelVisual(float level);
        void onShowToast(String message);
        void onShowTranslationFailedBackgroundToast();
        void onAnnounceNotice(String message);
        void onPresentIssue(ImeSheetController.SheetKind kind, @Nullable String reason);
        void onCloseDeferredSheetIfOpen();
        void onCloseRecoverySheetsIfOpen();
        void onRefreshLetterCaseIfOpen();
    }

    private final NativeBridge nativeBridge;
    private final EditorAdapter editor;
    private final SystemAdapter sys;
    private final UiCallbacks ui;
    final ImePostProcessingController postProc;

    private boolean isRecording = false;
    private boolean awaitingTranscript = false;
    private int dictationSeq = 0;
    private int pendingTranscriptSeq = -1;
    private boolean dictationSensitive = false;
    @Nullable private PostProcessor.Config dictationConfig;
    @Nullable private String committedText;
    @Nullable private DictationRangeGuard committedGuard;
    @Nullable private ImeDeferredCommit pendingCommit;
    @Nullable private EditorTarget targetEditor;
    private int inputSession = 0;
    private int targetInputSession = -1;
    private boolean inputActive = false;
    private boolean windowVisible = false;
    @Nullable private int[] initialDictationSelection;

    private boolean recordPendingLoad = false;
    @Nullable private EditorTarget pendingLoadTarget;
    private int pendingLoadSession = -1;

    private String lastStatus = "Initializing...";
    @Nullable private String lastErrorReason;
    private boolean pauseAudioActive = false;

    private int noticeKind = NOTICE_NONE;
    @Nullable private String noticeText;
    private int noticeToken = 0;
    @Nullable private Runnable activeNoticeTimer;

    private static final class PendingStreamingResult {
        final String text;
        final int captureId;
        final boolean finished;

        PendingStreamingResult(String text, int captureId, boolean finished) {
            this.text = text;
            this.captureId = captureId;
            this.finished = finished;
        }
    }

    @Nullable private StreamingComposition streaming;
    @Nullable private AutofillId streamingFieldId;
    @Nullable private PendingStreamingResult nextStreamingResult;
    @Nullable private Runnable draftConfirmTimer;
    private int lastConfigOrientation = Configuration.ORIENTATION_UNDEFINED;
    private int lastConfigScreenLayout = 0;
    private int lastConfigSmallestWidthDp = 0;
    private long lastConfigChangeAtMs = 0L;
    private boolean streamingRotationHold = false;
    @Nullable private String bufferedStreamingText;
    private int bufferedStreamingSeq = -1;
    private boolean bufferedStreamingFinal = false;

    private final Runnable rotationHoldTimeout = this::onRotationHoldTimeout;

    private void onRotationHoldTimeout() {
        if (streaming != null && streamingRotationHold) {
            logDebug("Rotation hold expired without returning to same field; cancelling streaming");
            cancelStreaming(false);
            return;
        }
        if (!windowVisible && sys.isStopOnHideEnabled()
                && (isRecording || awaitingTranscript || postProc.isActive())) {
            if (isRecording || awaitingTranscript) {
                try {
                    nativeBridge.cancelRecording();
                } catch (Throwable ignored) {
                }
            }
            invalidateDictation();
            setRecordingState(false);
            ui.onUiStateChanged();
            releaseAudioFocus();
        }
    }

    private final ImePostProcessingController.Host postProcHost = new ImePostProcessingController.Host() {
        @Override public int currentDictationSeq() { return dictationSeq; }
        @Override public int currentInputSession() { return inputSession; }
        @Override public int currentTargetInputSession() { return targetInputSession; }
        @Override public boolean isDictationSensitiveOrPassword() {
            return dictationSensitive || EditorTarget.isPasswordEditor(editor.getEditorInfo());
        }
        @Override public boolean isEffectiveProcessingEnabled() {
            return sys.isEffectiveProcessingEnabled();
        }
        @Override public boolean isWindowVisible() { return windowVisible; }
        @Override public PostProcessor.Config getDictationConfig() { return dictationConfig; }
        @Override public void setDictationConfig(PostProcessor.Config config) { dictationConfig = config; }
        @Override public String getCommittedText() { return committedText; }
        @Override public InputConnection getInputConnection() { return editor.getInputConnection(); }
        @Override public boolean isCommittedBatchValid(InputConnection ic, int seq) {
            return committedGuard != null && committedGuard.operationId == seq && committedGuard.verify(ic);
        }
        @Override public boolean editorStillSame(@Nullable EditorTarget target, int session) {
            return ImeDictationSession.this.editorStillSame(target, session);
        }
        @Override public boolean deliverDictationText(String text, int seq, @Nullable EditorTarget target,
                                                      @Nullable String rawFallback) {
            return ImeDictationSession.this.deliverDictationText(text, seq, target, rawFallback);
        }
        @Override public boolean replaceDictationText(String text, int seq, @Nullable EditorTarget target,
                                                      String inserted,
                                                      @Nullable StreamingComposition.CommittedText streamingText) {
            return ImeDictationSession.this.replaceDictationText(text, seq, target, inserted, streamingText);
        }
        @Override public void handleNoSpeech() { ImeDictationSession.this.handleNoSpeech(); }
        @Override public void finishDictationUi() { ImeDictationSession.this.finishDictationUi(); }
        @Override public void updateUiState() { ui.onUiStateChanged(); }
        @Override public void clearNotice() { setNotice(NOTICE_NONE, null, 0); }
        @Override public void showSuccessNotice() { setNotice(NOTICE_SUCCESS, null, SUCCESS_NOTICE_MS); }
        @Override public void clearCommittedGuard() { committedGuard = null; }
        @Override public String describeFailure(String error, int timeoutMs) {
            return sys.describePostProcessingFailure(error, timeoutMs);
        }
        @Override public String emptyResultMessage() {
            return sys.message(UiMessage.EMPTY_RESULT);
        }
        @Override public void presentIssue(ImeSheetController.SheetKind kind, @Nullable String reason) {
            ui.onPresentIssue(kind, reason);
        }
        @Override public void presentFailure(boolean translationFailed, @Nullable String reason) {
            presentPostProcessingFailure(translationFailed, reason);
        }
        @Override public void showTranslationFailedBackgroundToast() {
            ui.onShowTranslationFailedBackgroundToast();
        }
    };

    ImeDictationSession(@NonNull NativeBridge nativeBridge,
                        @NonNull EditorAdapter editor,
                        @NonNull SystemAdapter sys,
                        @NonNull UiCallbacks ui,
                        @NonNull AiExecutionGateway gateway) {
        this.nativeBridge = nativeBridge;
        this.editor = editor;
        this.sys = sys;
        this.ui = ui;
        this.postProc = new ImePostProcessingController(gateway);
    }

    // ---- Read-only state queries for IME UI ----

    boolean isRecording() { return isRecording; }
    boolean isAwaitingTranscript() { return awaitingTranscript; }
    boolean isRecordPendingLoad() { return recordPendingLoad; }
    boolean isPostProcessingActive() { return postProc.isActive(); }
    boolean isStreamingActive() { return streaming != null; }
    boolean isCaptureBusy() { return isRecording || awaitingTranscript || postProc.isActive(); }
    boolean isBottomBarLocked() { return recordPendingLoad || isRecording || awaitingTranscript; }
    boolean isRecordingOrRecognizing() { return recordPendingLoad || isRecording || awaitingTranscript; }
    boolean isInputActive() { return inputActive; }
    boolean isWindowVisible() { return windowVisible; }
    int getInputSession() { return inputSession; }
    int getDictationSeq() { return dictationSeq; }
    String getLastStatus() { return lastStatus; }
    @Nullable String getLastErrorReason() { return lastErrorReason; }
    @Nullable PostProcessor.Config getDictationConfig() { return dictationConfig; }
    int getNoticeKind() { return noticeKind; }
    @Nullable String getNoticeText() { return noticeText; }
    boolean isRetryAvailable() { return postProc.isRetryAvailable(); }
    boolean hasFieldRetryRecovery() { return postProc.hasFieldRetryRecovery(); }
    boolean hasPendingCommit() { return pendingCommit != null; }
    boolean isMicSilenced() { return sys.isMicCurrentlySilenced(); }

    boolean shouldKeepScreenOn() {
        return windowVisible && (isRecording || awaitingTranscript
                || recordPendingLoad || postProc.isActive() || streaming != null);
    }

    boolean isInRotationGrace() {
        return lastConfigChangeAtMs > 0L
                && (sys.uptimeMs() - lastConfigChangeAtMs) <= ROTATION_GRACE_MS;
    }

    @Nullable
    ImeSheetController.SheetKind resolveRecoverySheet() {
        return postProc.resolveRecoverySheet(pendingCommit != null);
    }

    void initConfiguration(int orientation, int screenLayout, int smallestWidthDp) {
        lastConfigOrientation = orientation;
        lastConfigScreenLayout = screenLayout;
        lastConfigSmallestWidthDp = smallestWidthDp;
    }

    // ---- User / Capture commands ----

    void startCapture() {
        editor.flushFixObservation();
        MicrophoneArbiter.Conflict conflict = sys.checkMicAvailability();
        if (conflict != MicrophoneArbiter.Conflict.NONE) {
            String msg = sys.micConflictMessage(conflict);
            if (msg != null) ui.onShowToast(msg);
            return;
        }
        if (!sys.hasMicPermission()) {
            ui.onPresentIssue(ImeSheetController.SheetKind.PERMISSION, null);
            return;
        }
        boolean useStreaming = sys.isStreamingEnabled();
        File model = null;
        String runtime = null;
        InputConnection streamingConn = null;
        EditorInfo streamingInfo = null;
        if (useStreaming) {
            model = sys.streamingModelDirectory();
            if (!sys.hasStreamingModel() || model == null) {
                ui.onPresentIssue(ImeSheetController.SheetKind.STREAM_MISSING, null);
                return;
            }
            runtime = sys.streamingRuntimePath();
            if (runtime == null) {
                ui.onPresentIssue(ImeSheetController.SheetKind.STREAM_MISSING, null);
                return;
            }
            streamingConn = editor.getInputConnection();
            if (!inputActive || streamingConn == null) return;
            streamingInfo = editor.getEditorInfo();
        } else if (!sys.hasAnyOfflineModel()) {
            ui.onPresentIssue(ImeSheetController.SheetKind.NO_MODEL, null);
            return;
        } else if (lastStatus != null && lastStatus.startsWith("Loading")) {
            // User explicitly tapped record while the model is still warming up:
            // enter blocking warmup state bound to this exact field/session.
            recordPendingLoad = true;
            pendingLoadTarget = EditorTarget.from(editor.getEditorInfo());
            pendingLoadSession = inputSession;
            ui.onCloseOverlaysForCapture();
            ui.onUiStateChanged();
            return;
        }

        if (!sys.tryAcquireMic()) {
            String msg = sys.micConflictMessage(sys.checkMicAvailability());
            if (msg != null) ui.onShowToast(msg);
            return;
        }
        clearRecordPendingLoad();
        if (useStreaming) {
            streamingFieldId = readAutofillId(streamingInfo);
            boolean autoSpace = streamingInfo == null
                    || DictationSpacing.supportsAutoSpacing(streamingInfo.inputType);
            streaming = new StreamingComposition(streamingConn, autoSpace);
        }
        ui.onCloseOverlaysForCapture();
        beginDictation();
        if (sys.isPauseAudioEnabled()) {
            sys.requestAudioPause();
            pauseAudioActive = true;
        }
        sys.startMicSilenceMonitor(ui::onStatusRowUpdated);
        if (useStreaming) {
            nativeBridge.startStreaming(dictationSeq, model.getAbsolutePath(), runtime);
        } else {
            nativeBridge.startRecording(dictationSeq);
        }
        setRecordingState(true);
        ui.onRecordHaptic(true);
    }

    /**
     * Stops capture and hands audio to transcription. Releases audio focus
     * immediately so paused media can resume while transcription finishes.
     */
    void finishCapture() {
        if (!isRecording) return;
        ui.onRecordHaptic(false);
        pendingTranscriptSeq = dictationSeq;
        awaitingTranscript = true;
        sys.stopMicSilenceMonitor();
        nativeBridge.stopRecording();
        releaseAudioFocus();
        setRecordingState(false);
        ui.onUiStateChanged();
    }

    void cancelCurrent() {
        if (recordPendingLoad) {
            clearRecordPendingLoad();
            ui.onUiStateChanged();
            return;
        }
        if (streaming != null) {
            cancelStreaming(true);
            return;
        }
        if (isRecording) {
            try {
                nativeBridge.cancelRecording();
            } catch (Throwable t) {
                logWarn("cancelRecording failed, falling back to stopRecording", t);
                try {
                    nativeBridge.stopRecording();
                } catch (Throwable ignored) {
                }
            }
            invalidateDictation();
            releaseAudioFocus();
            setRecordingState(false);
            ui.onUiStateChanged();
            return;
        }
        if (awaitingTranscript || postProc.isActive()) {
            if (awaitingTranscript) {
                try {
                    nativeBridge.cancelRecording();
                } catch (Throwable ignored) {
                }
            }
            invalidateDictation();
            finishDictationUi();
        }
    }

    void cancelStreaming(boolean restoreSelection) {
        clearStreamingRotationHold();
        clearBufferedStreaming();
        cancelDraftConfirmation();
        nextStreamingResult = null;
        if (restoreSelection && streaming != null) streaming.restore();
        streaming = null;
        nativeBridge.cancelRecording();
        invalidateDictation();
        releaseAudioFocus();
        setRecordingState(false);
    }

    void onRetryRequested() {
        postProc.onRetryRequested(postProcHost);
    }

    void onSelectLocalOnly() {
        postProc.clearRetry();
        postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
        if (postProc.isActive()) {
            invalidateDictation();
        }
    }

    void onKeepExistingText() {
        postProc.clearRetry();
        postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
        lastErrorReason = null;
    }

    void onCancelDeferredCommit() {
        clearPendingCommit();
        postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
    }

    void cancelBatchPostProcessingOnManualEdit() {
        if (postProc.isActive()) {
            invalidateDictation();
            ui.onUiStateChanged();
        }
    }

    void clearRecoveryAndRetryOnEdit() {
        committedGuard = null;
        if (postProc.isRetryAvailable()
                || postProc.getRecoveryKind() != ImePostProcessingController.RECOVERY_NONE
                || lastErrorReason != null) {
            postProc.clearRetry();
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
            lastErrorReason = null;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
            }
            ui.onCloseRecoverySheetsIfOpen();
            ui.onUiStateChanged();
        }
    }

    void invalidateDictation() {
        sys.stopMicSilenceMonitor();
        sys.resetMicSilenceCapture();
        dictationSeq++;
        dictationSensitive = false;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        clearPendingCommit();
        cancelNoticeTimer();
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        committedText = null;
        committedGuard = null;
        initialDictationSelection = null;
        postProc.resetForNewDictation();
    }

    // ---- IME lifecycle hooks ----

    void onConfigurationChanged(int orientation, int screenLayout, int smallestWidthDp) {
        boolean layoutChanged = orientation != lastConfigOrientation
                || screenLayout != lastConfigScreenLayout
                || smallestWidthDp != lastConfigSmallestWidthDp;
        if (layoutChanged) {
            lastConfigOrientation = orientation;
            lastConfigScreenLayout = screenLayout;
            lastConfigSmallestWidthDp = smallestWidthDp;
            lastConfigChangeAtMs = sys.uptimeMs();
            if (streaming != null) {
                enterStreamingRotationHold(ROTATION_GRACE_MS);
            }
        }
    }

    void onWindowShown(boolean lettersOrNumericOpen) {
        boolean wasVisible = windowVisible;
        windowVisible = true;
        if (!streamingRotationHold) {
            sys.removeCallbacks(rotationHoldTimeout);
        }
        if (isRecording) {
            setRecordingState(true);
            return;
        }
        if (wasVisible || lettersOrNumericOpen) {
            return;
        }
        if (awaitingTranscript || postProc.isActive()) {
            ui.onUiStateChanged();
            return;
        }
        if (sys.isAutoRecordEnabled() && sys.hasMicPermission()) {
            startCapture();
        }
    }

    void onWindowHidden() {
        windowVisible = false;
        if (recordPendingLoad) {
            clearRecordPendingLoad();
        }
        if (streaming != null) {
            if (isInRotationGrace()) {
                enterStreamingRotationHold(ROTATION_GRACE_MS);
                return;
            }
            cancelStreaming(true);
            return;
        }
        if (isInRotationGrace() && sys.isStopOnHideEnabled()
                && (isRecording || awaitingTranscript || postProc.isActive())) {
            sys.removeCallbacks(rotationHoldTimeout);
            sys.postDelayed(rotationHoldTimeout, ROTATION_GRACE_MS);
            return;
        }
        if (!isRecording && (awaitingTranscript || postProc.isActive()) && sys.isStopOnHideEnabled()) {
            if (awaitingTranscript) {
                try {
                    nativeBridge.cancelRecording();
                } catch (Throwable ignored) {
                }
            }
            invalidateDictation();
            ui.onUiStateChanged();
        } else if (isRecording) {
            if (sys.isStopOnHideEnabled()) {
                try {
                    nativeBridge.cancelRecording();
                } catch (Throwable t) {
                    logWarn("cancelRecording failed, falling back to stopRecording", t);
                    try {
                        nativeBridge.stopRecording();
                    } catch (Throwable ignored) {
                    }
                }
                invalidateDictation();
                setRecordingState(false);
                ui.onUiStateChanged();
            } else {
                return;
            }
        }
        releaseAudioFocus();
    }

    StartInputResult onStartInput(@Nullable EditorInfo attribute, boolean restarting) {
        boolean inRotation = isInRotationGrace();
        boolean isEditor = isTextEditor(attribute);

        if (recordPendingLoad && (!restarting || !isSameField(pendingLoadTarget, attribute, pendingLoadSession))) {
            clearRecordPendingLoad();
        }
        if (EditorTarget.isPasswordEditor(attribute)) {
            editor.clearFixObservation();
            if (isRecording || awaitingTranscript || postProc.isActive()) {
                dictationSensitive = true;
                if (postProc.isActive()) {
                    postProc.cancel();
                    postProc.clearRetry();
                    ui.onUiStateChanged();
                }
            }
        }

        int sessionBefore = inputSession;
        boolean resumed = false;
        if (streaming != null) {
            if (restarting && sameStreamingField(attribute)
                    && streaming.reconnect(editor.getInputConnection())) {
                resumed = true;
                clearStreamingRotationHold();
                resumeDraftConfirmationIfNeeded();
            } else if ((inRotation || streamingRotationHold) && isEditor
                    && sameFieldForRotation(attribute)
                    && streaming.reconnectAfterRotation(editor.getInputConnection())) {
                resumed = true;
                clearStreamingRotationHold();
                streamingFieldId = readAutofillId(attribute);
                if (targetEditor == null) {
                    targetEditor = EditorTarget.from(attribute);
                }
                resumeDraftConfirmationIfNeeded();
            } else if ((inRotation || streamingRotationHold) && !isEditor) {
                resumed = true;
            } else {
                cancelStreaming(false);
            }
        }
        if (!resumed) {
            inputSession++;
            if (inRotation && isEditor) {
                if ((isRecording || awaitingTranscript || postProc.isActive())
                        && targetEditor != null && targetEditor.matches(attribute)) {
                    targetInputSession = inputSession;
                    postProc.rebindActiveStreamingCommit(editor::getInputConnection);
                }
                postProc.rebindRetryOnRotation(attribute, inputSession, editor::getInputConnection);
                if (pendingCommit != null && pendingCommit.matchesEditor(attribute)) {
                    pendingCommit.rebindSession(inputSession);
                }
            }
        }

        inputActive = isEditor;

        if (inputActive && postProc.isRetryStaleForField(attribute, this::isSameField)) {
            postProc.clearRetry();
            committedGuard = null;
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
            lastErrorReason = null;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
            }
        }
        if (inputActive && postProc.hasActiveTask() && targetEditor != null
                && !isSameField(targetEditor, attribute, targetInputSession)) {
            postProc.cancel();
            postProc.clearRetry();
            committedGuard = null;
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
            ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
        }
        if (inputActive && pendingCommit != null
                && !isSameField(pendingCommit.target, attribute, pendingCommit.session)) {
            clearPendingCommit();
            postProc.clearRetry();
            committedGuard = null;
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
            ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
        }
        if (resumed && !streamingRotationHold && isEditor) {
            flushBufferedStreamingResult();
        }
        return new StartInputResult(sessionBefore, inputSession, isEditor, resumed);
    }

    void onStartInputViewBegin(@Nullable EditorInfo info) {
        inputActive = isTextEditor(info);
        if (streaming != null && streamingRotationHold && inputActive
                && sameFieldForRotation(info)
                && streaming.reconnectAfterRotation(editor.getInputConnection())) {
            clearStreamingRotationHold();
            targetInputSession = inputSession;
            streamingFieldId = readAutofillId(info);
            resumeDraftConfirmationIfNeeded();
        }
    }

    void onStartInputViewReady() {
        if (streaming != null && !streamingRotationHold && inputActive) {
            flushBufferedStreamingResult();
        }
        flushPendingText();
    }

    void onFinishInput() {
        if (!isInRotationGrace()) {
            editor.flushFixObservation();
        }
        if (streaming != null) {
            enterStreamingRotationHold(isInRotationGrace() ? ROTATION_GRACE_MS : FINISH_INPUT_RACE_MS);
        }
        inputActive = false;
    }

    void onFinishInputView(boolean finishingInput) {
        if (finishingInput && !isInRotationGrace()) {
            editor.flushFixObservation();
        }
        if (streaming != null) {
            if (isInRotationGrace() || streamingRotationHold || !finishingInput) {
                enterStreamingRotationHold(isInRotationGrace() ? ROTATION_GRACE_MS : FINISH_INPUT_RACE_MS);
            } else {
                cancelStreaming(true);
            }
        }
    }

    void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd,
                           int candidatesStart, int candidatesEnd, boolean suppressedByDeleteSlide) {
        boolean selectionChanged = oldSelStart != newSelStart || oldSelEnd != newSelEnd;
        if (streaming != null && !streamingRotationHold && streaming.selectionMoved(
                oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)) {
            cancelStreaming(candidatesStart >= 0);
        }
        if (selectionChanged && !isRecording && !awaitingTranscript) {
            if (suppressedByDeleteSlide) {
                return;
            }
            boolean ownUpdate = committedGuard != null
                    && committedGuard.consumeExpectedSelfSelection(newSelStart, newSelEnd);
            if (!ownUpdate && (postProc.isRetryAvailable() || postProc.isActive()
                    || postProc.isInPlace() || committedGuard != null)) {
                boolean hadPendingInsert = postProc.isActive() && !postProc.isInPlace();
                if (postProc.isActive()) {
                    invalidateDictation();
                }
                clearRecoveryAndRetryOnEdit();
                if (hadPendingInsert) {
                    postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
                    ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
                }
            }
        }
    }

    void onDestroyBeforeCleanup() {
        clearRecordPendingLoad();
        sys.stopMicSilenceMonitor();
        sys.resetMicSilenceCapture();
        if (streaming != null) cancelStreaming(inputActive);
    }

    void onDestroyAfterSuperBeforeNativeCleanup() {
        postProc.cancel();
    }

    void onDestroyAfterNativeCleanup() {
        releaseAudioFocus();
        sys.removeCallbacks(rotationHoldTimeout);
        cancelDraftConfirmation();
        cancelNoticeTimer();
    }

    // ---- Native JNI callbacks ----

    void onStreamingResult(String text, int captureId, boolean finished, boolean failed) {
        sys.post(() -> applyStreamingResult(text, captureId, finished, failed));
    }

    void applyStreamingResult(String text, int captureId, boolean finished, boolean failed) {
        if (streaming == null || captureId != dictationSeq) return;
        if (streamingRotationHold) {
            if (failed) {
                cancelStreaming(false);
                showNotice(sys.message(UiMessage.RECOGNIZE_FAILED));
                return;
            }
            if (finished && captureId != pendingTranscriptSeq) return;
            if (!finished && !isRecording) return;
            bufferedStreamingText = text;
            bufferedStreamingSeq = captureId;
            bufferedStreamingFinal = bufferedStreamingFinal || finished;
            return;
        }
        if (failed) {
            boolean canRestore = inputActive && targetInputSession == inputSession;
            cancelStreaming(canRestore);
            showNotice(sys.message(UiMessage.RECOGNIZE_FAILED));
            return;
        }
        if (!inputActive || targetInputSession != inputSession) return;
        if (finished && captureId != pendingTranscriptSeq) return;
        if (!finished && !isRecording) return;

        if (streaming.awaitingEditor()) {
            boolean combinedFinal = finished || (nextStreamingResult != null
                    && nextStreamingResult.captureId == captureId && nextStreamingResult.finished);
            nextStreamingResult = new PendingStreamingResult(text, captureId, combinedFinal);
            return;
        }
        if (!finished) {
            if (!streaming.update(text)) {
                cancelStreaming(true);
                showNotice(sys.message(UiMessage.STREAMING_EDITOR_UNAVAILABLE));
            } else if (streaming.awaitingEditor()) {
                scheduleDraftConfirmation(streaming, EDITOR_CONFIRM_ATTEMPTS);
            }
            return;
        }

        if (text == null || text.isEmpty()) {
            streaming.restore();
            streaming = null;
            pendingTranscriptSeq = -1;
            handleNoSpeech();
            return;
        }
        EditorInfo streamingEditorInfo = editor.getEditorInfo();
        boolean sensitive = dictationSensitive || EditorTarget.isPasswordEditor(streamingEditorInfo);
        String fixedText = sensitive ? text : editor.applyDictationFixes(text);
        InputConnection connection = streaming.connection;
        String committed = streaming.prepareFinal(fixedText);
        if (committed == null || !connection.commitText(committed, 1)) {
            cancelStreaming(true);
            showNotice(sys.message(UiMessage.STREAMING_EDITOR_UNAVAILABLE));
            return;
        }
        if (!sensitive) {
            editor.recordFixAnchor(connection, streamingEditorInfo, committed, inputSession, false);
        } else {
            editor.clearFixObservation();
        }
        PostProcessor.Config config = dictationConfig;
        StreamingComposition.CommittedText inserted = (!sensitive && config != null && config.enabled)
                ? streaming.trackCommit(committed) : null;
        streaming = null;
        pendingTranscriptSeq = -1;
        committedText = committed;
        committedGuard = DictationRangeGuard.captureAfterCommit(
                captureId, connection, committed, editor.isSelectTranscriptionEnabled());
        if (inserted != null && config.isConfigured()) {
            awaitingTranscript = false;
            postProc.start(fixedText, captureId, targetEditor, committed, config, inserted, postProcHost);
            return;
        }
        finishDictationUi();
        if (inserted != null) showNotice(sys.message(UiMessage.NOT_CONFIGURED));
    }

    void onStatusUpdate(String status) {
        sys.post(() -> {
            logDebug("Status: " + status);
            lastStatus = status;
            boolean failed = status != null && status.startsWith("Error")
                    && !ModelStore.NO_MODEL_STATUS.equals(status);
            if (failed) {
                if (recordPendingLoad) {
                    clearRecordPendingLoad();
                    ui.onPresentIssue(ImeSheetController.SheetKind.SPEECH, null);
                    return;
                }
                ui.onUiStateChanged();
                return;
            }
            if (recordPendingLoad && status != null && !status.startsWith("Loading")) {
                EditorTarget expectedTarget = pendingLoadTarget;
                int expectedSession = pendingLoadSession;
                clearRecordPendingLoad();
                if ("Ready".equals(status) && windowVisible && inputActive
                        && !ui.isLettersSurfaceOpen() && sys.hasMicPermission()
                        && !isRecording && !awaitingTranscript
                        && isSameField(expectedTarget, editor.getEditorInfo(), expectedSession)) {
                    startCapture();
                    if (!isRecording) {
                        ui.onUiStateChanged();
                    }
                    return;
                }
            }
            ui.onUiStateChanged();
        });
    }

    void onCaptureStatus(int captureId, int statusCode, String detail) {
        sys.post(() -> {
            if (statusCode == NativeCaptureStatus.BUFFER_LIMIT_REACHED) {
                if (isRecording && streaming == null && captureId == dictationSeq) {
                    finishCapture();
                }
                return;
            }
            if (NativeCaptureStatus.isError(statusCode)) {
                boolean matchesPending = captureId == pendingTranscriptSeq;
                boolean matchesRecording = isRecording && streaming == null && captureId == dictationSeq;
                if (!matchesPending && !matchesRecording) {
                    return;
                }
                lastStatus = NativeCaptureStatus.toLegacyLabel(statusCode);
                if (matchesRecording) {
                    nativeBridge.cancelRecording();
                }
                pendingTranscriptSeq = -1;
                awaitingTranscript = false;
                sys.stopMicSilenceMonitor();
                sys.resetMicSilenceCapture();
                releaseAudioFocus();
                setRecordingState(false);
                if (statusCode == NativeCaptureStatus.ERROR_NO_AUDIO) {
                    ui.onPresentIssue(ImeSheetController.SheetKind.SPEECH, null);
                } else {
                    showNotice(sys.message(UiMessage.RECOGNIZE_FAILED));
                }
                return;
            }
            if (captureId != dictationSeq && captureId != pendingTranscriptSeq) {
                return;
            }
            lastStatus = NativeCaptureStatus.toLegacyLabel(statusCode);
            ui.onUiStateChanged();
        });
    }

    void onTextTranscribed(String text, int captureId) {
        sys.post(() -> {
            if (captureId != pendingTranscriptSeq || captureId != dictationSeq) {
                return;
            }
            int seq = captureId;
            pendingTranscriptSeq = -1;
            awaitingTranscript = false;

            if (text == null || text.trim().isEmpty()) {
                handleNoSpeech();
                return;
            }
            EditorInfo currentEditorInfo = editor.getEditorInfo();
            boolean sensitiveEditor = dictationSensitive || EditorTarget.isPasswordEditor(currentEditorInfo);
            String fixedText = sensitiveEditor ? text : editor.applyDictationFixes(text);

            PostProcessor.Config config = dictationConfig != null
                    ? dictationConfig
                    : sys.freezeConfig(sensitiveEditor);
            if (sensitiveEditor || !config.enabled
                    || !sys.isConsentedProcessingActive(config.consentEpoch, config.recipientKey)
                    || sys.getGlobalRevocationEpoch() != config.revocationEpoch) {
                deliverDictationText(fixedText, seq, targetEditor, null);
                return;
            }
            if (!config.isConfigured()) {
                deliverDictationText(fixedText, seq, targetEditor, null);
                showNotice(sys.message(UiMessage.NOT_CONFIGURED));
                return;
            }
            postProc.start(fixedText, seq, targetEditor, null, config, null, postProcHost);
        });
    }

    void onTranscriptionFinished(int captureId) {
        sys.post(() -> {
            if (captureId != pendingTranscriptSeq) return;
            pendingTranscriptSeq = -1;
            awaitingTranscript = false;
            setRecordingState(false);
            ui.onUiStateChanged();
        });
    }

    void onCaptureError(int captureId) {
        sys.post(() -> {
            if (captureId == pendingTranscriptSeq) {
                pendingTranscriptSeq = -1;
                awaitingTranscript = false;
                sys.stopMicSilenceMonitor();
                sys.resetMicSilenceCapture();
                releaseAudioFocus();
                setRecordingState(false);
                showNotice(sys.message(UiMessage.RECOGNIZE_FAILED));
            } else if (isRecording && streaming == null && captureId == dictationSeq) {
                sys.stopMicSilenceMonitor();
                sys.resetMicSilenceCapture();
                nativeBridge.cancelRecording();
                releaseAudioFocus();
                setRecordingState(false);
                showNotice(sys.message(UiMessage.RECOGNIZE_FAILED));
            }
        });
    }

    void onAudioLevel(float level) {
        sys.post(() -> {
            if (isRecording) sys.onMicAudioLevel(level);
            ui.onAudioLevelVisual(level);
        });
    }

    // ---- Delivery, replacement, and deferred commit ----

    boolean deliverDictationText(String text, int seq, @Nullable EditorTarget target) {
        return deliverDictationText(text, seq, target, null);
    }

    boolean deliverDictationText(String text, int seq, @Nullable EditorTarget target,
                                 @Nullable String rawFallback) {
        if (seq != dictationSeq) return false;
        if (text == null || text.trim().isEmpty()) {
            handleNoSpeech();
            return false;
        }

        InputConnection ic = editor.getInputConnection();
        EditorInfo info = editor.getEditorInfo();
        boolean editorActive = inputActive && ic != null && isTextEditor(info);

        if (editorActive && isSameField(target, info, targetInputSession)) {
            int[] liveSel = DictationRangeGuard.captureLiveSelection(ic);
            if (!DictationRangeGuard.liveSelectionMatches(initialDictationSelection, liveSel)) {
                finishDictationUi();
                postProc.clearRetry();
                committedGuard = null;
                postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
                ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
                return false;
            }
            boolean committed = commitTranscribedText(ic, info, text, seq);
            finishDictationUi();
            if (!committed) {
                postProc.clearRetry();
                committedGuard = null;
                postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
                ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
                return false;
            }
            return true;
        }

        if (editorActive || target == null || !target.hasStrongIdentity()
                || initialDictationSelection == null || dictationSensitive) {
            finishDictationUi();
            postProc.clearRetry();
            committedGuard = null;
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
            ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
            return false;
        }

        pendingCommit = new ImeDeferredCommit(
                text,
                rawFallback,
                dictationConfig != null ? dictationConfig.consentEpoch : sys.getConsentEpoch(),
                dictationConfig != null ? dictationConfig.translationEpoch : sys.getTranslationEpoch(),
                dictationConfig != null && dictationConfig.targetLanguage != null
                        ? dictationConfig.targetLanguage : "",
                dictationConfig != null ? dictationConfig.recipientKey : sys.getRecipientKey(),
                target,
                targetInputSession,
                seq,
                initialDictationSelection);
        finishDictationUi();
        postProc.clearRetry();
        committedGuard = null;
        postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_DEFERRED);
        ui.onPresentIssue(ImeSheetController.SheetKind.DEFERRED, null);
        return false;
    }

    private boolean replaceDictationText(String text, int seq, @Nullable EditorTarget target,
                                         String inserted,
                                         @Nullable StreamingComposition.CommittedText streamingText) {
        if (seq != dictationSeq) return false;
        InputConnection ic = editor.getInputConnection();
        EditorInfo info = editor.getEditorInfo();
        boolean editorActive = inputActive && ic != null && isTextEditor(info);
        if (editorActive && isSameField(target, info, targetInputSession)) {
            boolean selectAfter = editor.isSelectTranscriptionEnabled();
            if (streamingText == null && committedGuard != null && committedGuard.operationId == seq) {
                String trimmed = text == null ? "" : text.trim();
                String replacement = preserveEdgeSpaces(committedGuard.expectedText, trimmed);
                DictationRangeGuard updated = committedGuard.replaceSafely(ic, replacement, selectAfter);
                if (updated != null) {
                    committedGuard = updated;
                    committedText = updated.expectedText;
                    updateFixAnchorAfterCommit(ic, info, updated.expectedText);
                    finishDictationUi();
                    return true;
                }
            }
            if (streamingText != null && targetInputSession == inputSession) {
                String replacement = streamingText.replace(ic, text);
                if (replacement != null) {
                    committedText = replacement;
                    committedGuard = DictationRangeGuard.captureAfterCommit(seq, ic, replacement, selectAfter);
                    updateFixAnchorAfterCommit(ic, info, replacement);
                    finishDictationUi();
                    return true;
                }
            }
        }
        finishDictationUi();
        postProc.clearRetry();
        committedGuard = null;
        postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
        ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
        return false;
    }

    private boolean commitTranscribedText(InputConnection ic, @Nullable EditorInfo info,
                                          String rawText, int seq) {
        String trimmed = rawText == null ? "" : rawText.trim();
        CharSequence before = ic.getTextBeforeCursor(1, 0);
        CharSequence after = ic.getTextAfterCursor(1, 0);
        boolean autoSpace = info == null || DictationSpacing.supportsAutoSpacing(info.inputType);
        String committed = DictationSpacing.format(before, trimmed, after, autoSpace);
        if (!ic.commitText(committed, 1)) {
            return false;
        }
        committedText = committed;
        committedGuard = DictationRangeGuard.captureAfterCommit(
                seq, ic, committed, editor.isSelectTranscriptionEnabled());
        updateFixAnchorAfterCommit(ic, info, committed);
        return true;
    }

    private void updateFixAnchorAfterCommit(InputConnection ic, @Nullable EditorInfo info,
                                            String committed) {
        if (dictationConfig != null && dictationConfig.targetLanguage != null
                && !dictationConfig.targetLanguage.isEmpty()) {
            editor.clearFixObservation();
        } else {
            editor.recordFixAnchor(ic, info, committed, inputSession, dictationSensitive);
        }
    }

    private void flushPendingText() {
        ImeDeferredCommit deferred = pendingCommit;
        if (deferred == null) return;
        InputConnection ic = editor.getInputConnection();
        if (ic == null) return;

        EditorInfo info = editor.getEditorInfo();
        boolean sameField = deferred.target != null
                && isSameField(deferred.target, info, deferred.session);
        if (!deferred.matchesSession(dictationSeq, sameField)) {
            clearPendingCommit();
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
            ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        int[] liveSel = DictationRangeGuard.captureLiveSelection(ic);
        if (!deferred.canFlush(dictationSeq, sameField, liveSel)) {
            clearPendingCommit();
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
            ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        boolean processingStillValid = sys.isConsentedProcessingActive(
                deferred.consentEpoch, deferred.recipientKey);
        boolean translationStillValid = deferred.targetLanguage.isEmpty()
                || sys.isConsentedTranslationActive(
                        deferred.consentEpoch, deferred.translationEpoch, deferred.recipientKey);
        String text = deferred.resolveText(processingStillValid, translationStillValid);
        boolean ok = commitTranscribedText(ic, info, text, deferred.dictationSeq);
        clearPendingCommit();
        ui.onCloseDeferredSheetIfOpen();
        if (postProc.getRecoveryKind() == ImePostProcessingController.RECOVERY_DEFERRED) {
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
        }
        if (ok) {
            setNotice(NOTICE_SUCCESS, null, SUCCESS_NOTICE_MS);
        } else {
            postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_FIELD_CHANGED);
            ui.onPresentIssue(ImeSheetController.SheetKind.MOVED, null);
        }
    }

    // ---- Internal helpers ----

    private void beginDictation() {
        dictationSeq++;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        clearPendingCommit();
        cancelNoticeTimer();
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        committedText = null;
        postProc.resetForNewDictation();
        EditorInfo info = editor.getEditorInfo();
        dictationSensitive = EditorTarget.isPasswordEditor(info);
        targetEditor = EditorTarget.from(info);
        targetInputSession = inputSession;
        initialDictationSelection = DictationRangeGuard.captureLiveSelection(editor.getInputConnection());
        dictationConfig = sys.freezeConfig(dictationSensitive);
    }

    private void handleNoSpeech() {
        boolean micBusy = sys.wasMicBlockedByOtherApp();
        sys.stopMicSilenceMonitor();
        sys.resetMicSilenceCapture();
        awaitingTranscript = false;
        lastStatus = "Ready";
        releaseAudioFocus();
        setRecordingState(false);
        ui.onPresentIssue(
                micBusy ? ImeSheetController.SheetKind.MIC_BUSY : ImeSheetController.SheetKind.SPEECH,
                null);
    }

    private void finishDictationUi() {
        sys.stopMicSilenceMonitor();
        sys.resetMicSilenceCapture();
        awaitingTranscript = false;
        dictationSensitive = false;
        lastStatus = "Ready";
        releaseAudioFocus();
        setRecordingState(false);
        ui.onUiStateChanged();
        ui.onRefreshLetterCaseIfOpen();
    }

    private void presentPostProcessingFailure(boolean translationFailed, @Nullable String reason) {
        lastErrorReason = reason;
        ImeSheetController.SheetKind sheet = postProc.resolveFailureSheet(
                translationFailed, pendingCommit != null);
        String sheetReason = (sheet == ImeSheetController.SheetKind.ERROR
                || sheet == ImeSheetController.SheetKind.FAILED) ? reason : null;
        ui.onPresentIssue(sheet, sheetReason);
    }

    private void setRecordingState(boolean recording) {
        boolean wasRecording = isRecording;
        isRecording = recording;
        ui.onRecordingStateChanged(recording, wasRecording);
    }

    private void releaseAudioFocus() {
        sys.releaseMic();
        if (pauseAudioActive) {
            sys.abandonAudioPause();
            pauseAudioActive = false;
        }
    }

    private void setNotice(int kind, @Nullable String text, long timeoutMs) {
        cancelNoticeTimer();
        final int token = ++noticeToken;
        noticeKind = kind;
        noticeText = text;
        ui.onUiStateChanged();
        if (timeoutMs <= 0) return;
        Runnable timer = () -> {
            if (token != noticeToken || isRecording
                    || postProc.isActive() || awaitingTranscript) {
                return;
            }
            if (postProc.isRetryAvailable() && noticeKind == NOTICE_ERROR) return;
            noticeKind = NOTICE_NONE;
            noticeText = null;
            if (postProc.getRecoveryKind() != ImePostProcessingController.RECOVERY_DEFERRED
                    || pendingCommit == null) {
                postProc.setRecoveryKind(ImePostProcessingController.RECOVERY_NONE);
            }
            lastStatus = "Ready";
            ui.onUiStateChanged();
        };
        activeNoticeTimer = timer;
        sys.postDelayed(timer, timeoutMs);
    }

    private void showNotice(String message) {
        setNotice(NOTICE_ERROR, message, ERROR_NOTICE_MS);
        if (windowVisible && message != null && !message.isEmpty()) {
            ui.onAnnounceNotice(message);
        }
    }

    private void cancelNoticeTimer() {
        if (activeNoticeTimer != null) {
            sys.removeCallbacks(activeNoticeTimer);
            activeNoticeTimer = null;
        }
    }

    private void enterStreamingRotationHold(long timeoutMs) {
        streamingRotationHold = true;
        cancelDraftConfirmation();
        if (nextStreamingResult != null && nextStreamingResult.captureId == dictationSeq) {
            bufferedStreamingText = nextStreamingResult.text;
            bufferedStreamingSeq = nextStreamingResult.captureId;
            bufferedStreamingFinal = bufferedStreamingFinal || nextStreamingResult.finished;
        }
        nextStreamingResult = null;
        sys.removeCallbacks(rotationHoldTimeout);
        sys.postDelayed(rotationHoldTimeout, timeoutMs);
    }

    private void cancelDraftConfirmation() {
        if (draftConfirmTimer != null) {
            sys.removeCallbacks(draftConfirmTimer);
            draftConfirmTimer = null;
        }
    }

    private void resumeDraftConfirmationIfNeeded() {
        if (streaming != null && !streamingRotationHold && streaming.awaitingEditor()) {
            scheduleDraftConfirmation(streaming, EDITOR_CONFIRM_ATTEMPTS);
        }
    }

    private void clearStreamingRotationHold() {
        streamingRotationHold = false;
        sys.removeCallbacks(rotationHoldTimeout);
    }

    private void clearBufferedStreaming() {
        bufferedStreamingText = null;
        bufferedStreamingSeq = -1;
        bufferedStreamingFinal = false;
    }

    private void flushBufferedStreamingResult() {
        if (bufferedStreamingText == null || streaming == null || streamingRotationHold) return;
        String text = bufferedStreamingText;
        int seq = bufferedStreamingSeq;
        boolean fin = bufferedStreamingFinal;
        clearBufferedStreaming();
        applyStreamingResult(text, seq, fin, false);
    }

    private void scheduleDraftConfirmation(StreamingComposition owner, int attemptsLeft) {
        cancelDraftConfirmation();
        Runnable task = () -> {
            draftConfirmTimer = null;
            if (streaming != owner || streamingRotationHold) return;
            if (owner.confirmDraft(attemptsLeft == 1)) {
                PendingStreamingResult next = nextStreamingResult;
                nextStreamingResult = null;
                if (next != null) {
                    applyStreamingResult(next.text, next.captureId, next.finished, false);
                }
            } else if (attemptsLeft > 1) {
                scheduleDraftConfirmation(owner, attemptsLeft - 1);
            } else {
                cancelStreaming(true);
                showNotice(sys.message(UiMessage.STREAMING_EDITOR_UNAVAILABLE));
            }
        };
        draftConfirmTimer = task;
        sys.postDelayed(task, EDITOR_CONFIRM_INTERVAL_MS);
    }

    private void clearPendingCommit() {
        pendingCommit = null;
    }

    private void clearRecordPendingLoad() {
        recordPendingLoad = false;
        pendingLoadTarget = null;
        pendingLoadSession = -1;
    }

    private boolean editorStillSame(@Nullable EditorTarget target, int session) {
        InputConnection ic = editor.getInputConnection();
        EditorInfo info = editor.getEditorInfo();
        return inputActive && ic != null && isTextEditor(info)
                && isSameField(target, info, session);
    }

    private boolean sameFieldForRotation(@Nullable EditorInfo next) {
        if (targetEditor == null || !targetEditor.matches(next)) return false;
        AutofillId nextId = readAutofillId(next);
        if (streamingFieldId != null && nextId != null) {
            return streamingFieldId.equals(nextId);
        }
        return targetEditor.hasStrongIdentity() || isInRotationGrace();
    }

    private boolean sameStreamingField(@Nullable EditorInfo next) {
        if (targetEditor == null || !targetEditor.matches(next)) return false;
        if (streamingFieldId != null) {
            return streamingFieldId.equals(readAutofillId(next));
        }
        return targetEditor.hasStrongIdentity();
    }

    boolean isSameField(@Nullable EditorTarget target, @Nullable EditorInfo info, int session) {
        if (target == null) return session == inputSession;
        return target.matches(info)
                && (target.hasStrongIdentity() || session == inputSession);
    }

    static boolean isTextEditor(@Nullable EditorInfo info) {
        return info != null && !(info.inputType == InputType.TYPE_NULL
                && info.initialSelStart < 0 && info.fieldId == 0);
    }

    static String preserveEdgeSpaces(@Nullable String originalFragment, String nextTrimmed) {
        if (originalFragment == null || originalFragment.isEmpty()) return nextTrimmed;
        boolean leadSpace = originalFragment.startsWith(" ");
        boolean trailSpace = originalFragment.endsWith(" ");
        return (leadSpace ? " " : "") + nextTrimmed + (trailSpace ? " " : "");
    }

    @Nullable
    private static AutofillId readAutofillId(@Nullable EditorInfo info) {
        if (info == null) return null;
        try {
            return Build.VERSION.SDK_INT >= 36 ? info.getAutofillId() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void logDebug(String msg) {
        try {
            Log.d(TAG, msg);
        } catch (RuntimeException ignored) {
        }
    }

    private static void logWarn(String msg, @Nullable Throwable err) {
        try {
            if (err != null) Log.w(TAG, msg, err);
            else Log.w(TAG, msg);
        } catch (RuntimeException ignored) {
        }
    }
}
