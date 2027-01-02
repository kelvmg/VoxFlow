package dev.voxflow.app;

import android.content.Context;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;

import androidx.annotation.Nullable;

/**
 * State machine for IME server post-processing, translation retry, in-place
 * replacement retry, and recovery state extracted from {@link RustInputMethodService}.
 *
 * <p>All async network execution is routed through {@link Runner} and all IME
 * interactions through {@link Host}, allowing full JVM unit testing of consent
 * withdrawal, stale sequence suppression, filler-only fallback, retry guards,
 * and editor-moved transitions.
 */
final class ImePostProcessingController {

    static final int RETRY_NONE = 0;
    static final int RETRY_PROCESSING = 1;
    static final int RETRY_TRANSLATION = 2;

    static final int RECOVERY_NONE = 0;
    static final int RECOVERY_RAW_IN_FIELD = 1;
    static final int RECOVERY_STYLED_IN_FIELD = 2;
    static final int RECOVERY_FIELD_CHANGED = 3;
    static final int RECOVERY_DEFERRED = 4;

    interface Runner {
        boolean isConsentWithdrawn(PostProcessor.Config config);
        boolean isRetryServerAllowed(PostProcessor.Config base);
        PostProcessor.Config forProcessingRetry(PostProcessor.Config base);
        @Nullable PostProcessor.Config forTranslationRetry(PostProcessor.Config config);
        PostProcessor.Task runProcessing(String rawText, PostProcessor.Config config,
                                         boolean isRetry, PostProcessor.Callback callback);
        PostProcessor.Task runOnce(String rawText, PostProcessor.Config config,
                                   PostProcessor.Callback callback);
        PostProcessor.Task runTranslationOnly(String styledText, PostProcessor.Config config,
                                              PostProcessor.Callback callback);
    }

    interface Host {
        int currentDictationSeq();
        int currentInputSession();
        int currentTargetInputSession();
        boolean isDictationSensitiveOrPassword();
        boolean isEffectiveProcessingEnabled();
        boolean isWindowVisible();
        @Nullable PostProcessor.Config getDictationConfig();
        void setDictationConfig(PostProcessor.Config config);
        @Nullable String getCommittedText();
        @Nullable InputConnection getInputConnection();
        boolean isCommittedBatchValid(InputConnection ic, int seq);
        boolean editorStillSame(@Nullable EditorTarget target, int session);
        boolean deliverDictationText(String text, int seq, @Nullable EditorTarget target,
                                     @Nullable String rawFallback);
        boolean replaceDictationText(String text, int seq, @Nullable EditorTarget target,
                                     String inserted,
                                     @Nullable StreamingComposition.CommittedText streamingText);
        void handleNoSpeech();
        void finishDictationUi();
        void updateUiState();
        void clearNotice();
        void showSuccessNotice();
        void clearCommittedGuard();
        String describeFailure(String error, int timeoutMs);
        String emptyResultMessage();
        void presentIssue(ImeSheetController.SheetKind kind, @Nullable String reason);
        void presentFailure(boolean translationFailed, @Nullable String reason);
        void showTranslationFailedBackgroundToast();
    }

    interface FieldMatcher {
        boolean isSameField(EditorTarget target, EditorInfo info, int session);
    }

    interface ConnectionSupplier {
        @Nullable InputConnection get();
    }

    private final Runner runner;

    private boolean retryAvailable = false;
    private int retryKind = RETRY_NONE;
    @Nullable private String retryRaw;
    @Nullable private PostProcessor.Config retryConfig;
    @Nullable private StreamingComposition.CommittedText retryStreamingText;
    @Nullable private EditorTarget retryTarget;
    private int retrySession = -1;
    private int recoveryKind = RECOVERY_NONE;

    @Nullable private PostProcessor.Task task = null;
    private boolean active = false;
    private boolean inPlace = false;
    @Nullable private StreamingComposition.CommittedText activeStreamingCommit = null;

    ImePostProcessingController(Runner runner) {
        this.runner = runner;
    }

    static Runner createProductionRunner(Context context) {
        return new Runner() {
            @Override
            public boolean isConsentWithdrawn(PostProcessor.Config config) {
                return PostProcessor.isConsentWithdrawn(config);
            }

            @Override
            public boolean isRetryServerAllowed(PostProcessor.Config base) {
                return base != null
                        && PostProcessingSettings.isConsentedProcessingActive(
                                context, base.consentEpoch, base.recipientKey)
                        && PostProcessingSettings.getGlobalRevocationEpoch(context) == base.revocationEpoch
                        && PostProcessingSettings.isConfigured(context)
                        && base.matchesCurrentServer();
            }

            @Override
            public PostProcessor.Config forProcessingRetry(PostProcessor.Config base) {
                return base.forRetry();
            }

            @Override
            @Nullable
            public PostProcessor.Config forTranslationRetry(PostProcessor.Config config) {
                return config.forTranslationRetry();
            }

            @Override
            public PostProcessor.Task runProcessing(String rawText, PostProcessor.Config config,
                                                    boolean isRetry, PostProcessor.Callback callback) {
                return PostProcessor.run(rawText, config, isRetry, callback);
            }

            @Override
            public PostProcessor.Task runOnce(String rawText, PostProcessor.Config config,
                                              PostProcessor.Callback callback) {
                return PostProcessor.runOnce(rawText, config, callback);
            }

            @Override
            public PostProcessor.Task runTranslationOnly(String styledText, PostProcessor.Config config,
                                                         PostProcessor.Callback callback) {
                return PostProcessor.runTranslationOnly(styledText, config, callback);
            }
        };
    }

    boolean isActive() {
        return active;
    }

    boolean isInPlace() {
        return inPlace;
    }

    boolean hasActiveTask() {
        return task != null;
    }

    boolean isRetryAvailable() {
        return retryAvailable;
    }

    int getRetryKind() {
        return retryKind;
    }

    int getRecoveryKind() {
        return recoveryKind;
    }

    void setRecoveryKind(int kind) {
        recoveryKind = kind;
    }

    boolean hasFieldRetryRecovery() {
        return retryAvailable
                && (recoveryKind == RECOVERY_RAW_IN_FIELD || recoveryKind == RECOVERY_STYLED_IN_FIELD);
    }

    @Nullable
    ImeSheetController.SheetKind resolveRecoverySheet(boolean hasPendingCommit) {
        if (recoveryKind == RECOVERY_STYLED_IN_FIELD && retryAvailable && retryKind == RETRY_TRANSLATION) {
            return ImeSheetController.SheetKind.FAILED;
        }
        if (recoveryKind == RECOVERY_RAW_IN_FIELD && retryAvailable && retryKind == RETRY_PROCESSING) {
            return ImeSheetController.SheetKind.ERROR;
        }
        if (recoveryKind == RECOVERY_DEFERRED && hasPendingCommit) {
            return ImeSheetController.SheetKind.DEFERRED;
        }
        if (recoveryKind == RECOVERY_FIELD_CHANGED) {
            return ImeSheetController.SheetKind.MOVED;
        }
        return null;
    }

    ImeSheetController.SheetKind resolveFailureSheet(boolean translationFailed, boolean hasPendingCommit) {
        ImeSheetController.SheetKind kind = translationFailed
                ? ImeSheetController.SheetKind.FAILED : ImeSheetController.SheetKind.ERROR;
        if (hasFieldRetryRecovery()) {
            return kind;
        }
        if (recoveryKind == RECOVERY_DEFERRED && hasPendingCommit) {
            return ImeSheetController.SheetKind.DEFERRED;
        }
        return ImeSheetController.SheetKind.MOVED;
    }

    void clearRetry() {
        retryAvailable = false;
        retryKind = RETRY_NONE;
        retryRaw = null;
        retryConfig = null;
        retryStreamingText = null;
        retryTarget = null;
        retrySession = -1;
    }

    void cancel() {
        if (task != null) {
            task.cancel();
            task = null;
        }
        active = false;
        inPlace = false;
        activeStreamingCommit = null;
    }

    void resetForNewDictation() {
        recoveryKind = RECOVERY_NONE;
        clearRetry();
        cancel();
    }

    void rebindActiveStreamingCommit(ConnectionSupplier icSupplier) {
        if (activeStreamingCommit != null) {
            activeStreamingCommit.rebind(icSupplier.get());
        }
    }

    void rebindRetryOnRotation(EditorInfo attribute, int newSession, ConnectionSupplier icSupplier) {
        if (retryAvailable && retryTarget != null && retryTarget.matches(attribute)) {
            retrySession = newSession;
            if (retryStreamingText != null) {
                retryStreamingText.rebind(icSupplier.get());
            }
        }
    }

    boolean isRetryStaleForField(EditorInfo attribute, FieldMatcher matcher) {
        return retryAvailable && retryTarget != null
                && !matcher.isSameField(retryTarget, attribute, retrySession);
    }

    void onRetryRequested(Host host) {
        if (retryKind == RETRY_TRANSLATION) {
            retryTranslation(host);
        } else {
            retryProcessing(host);
        }
    }

    void start(String rawText, int seq, @Nullable EditorTarget target,
               @Nullable String replaceInserted, PostProcessor.Config config,
               @Nullable StreamingComposition.CommittedText streamingText,
               Host host) {
        if (!config.enabled || runner.isConsentWithdrawn(config)) {
            active = false;
            clearRetry();
            host.clearNotice();
            if (replaceInserted == null) {
                host.deliverDictationText(rawText, seq, target, null);
            } else if (streamingText != null) {
                host.finishDictationUi();
            }
            host.updateUiState();
            return;
        }
        active = true;
        inPlace = replaceInserted != null;
        activeStreamingCommit = streamingText;
        clearRetry();
        host.clearNotice();
        host.updateUiState();

        PostProcessor.Callback callback = (cleaned, error) -> {
            if (seq != host.currentDictationSeq()) {
                return;
            }
            task = null;
            active = false;
            inPlace = false;
            activeStreamingCommit = null;

            if (replaceInserted != null && "disabled".equals(error)) {
                if (streamingText != null) host.finishDictationUi();
                else host.updateUiState();
                return;
            }
            boolean translationFailed = PostProcessor.TRANSLATION_FAILED.equals(error);
            if (error != null && !translationFailed) {
                boolean confirmedInField;
                if (replaceInserted != null) {
                    if (streamingText != null) host.finishDictationUi();
                    confirmedInField = host.editorStillSame(target, host.currentTargetInputSession())
                            && host.getCommittedText() != null;
                } else {
                    confirmedInField = host.deliverDictationText(rawText, seq, target, null);
                }
                if (confirmedInField) {
                    rememberRetry(rawText, target, host.currentTargetInputSession(), streamingText, config);
                    recoveryKind = RECOVERY_RAW_IN_FIELD;
                }
                host.presentFailure(false, host.describeFailure(error, config.timeoutMs));
                return;
            }
            boolean usable = cleaned != null && !cleaned.trim().isEmpty()
                    && !PostProcessingLogic.isFillerOnly(cleaned);
            if (!usable) {
                if (replaceInserted != null) {
                    if (streamingText != null) host.finishDictationUi();
                    if (host.editorStillSame(target, host.currentTargetInputSession())
                            && host.getCommittedText() != null) {
                        rememberRetry(rawText, target, host.currentTargetInputSession(), streamingText, config);
                        recoveryKind = RECOVERY_RAW_IN_FIELD;
                    }
                    host.presentFailure(false, host.emptyResultMessage());
                } else if (PostProcessingLogic.isFillerOnly(rawText)) {
                    host.handleNoSpeech();
                } else {
                    if (host.deliverDictationText(rawText, seq, target, null)) {
                        rememberRetry(rawText, target, host.currentTargetInputSession(), streamingText, config);
                        recoveryKind = RECOVERY_RAW_IN_FIELD;
                    }
                    host.presentFailure(false, host.emptyResultMessage());
                }
                return;
            }
            boolean delivered = replaceInserted == null
                    ? host.deliverDictationText(cleaned, seq, target, rawText)
                    : host.replaceDictationText(cleaned, seq, target, replaceInserted, streamingText);
            if (delivered) {
                clearRetry();
                recoveryKind = RECOVERY_NONE;
                if (!translationFailed) {
                    host.showSuccessNotice();
                } else {
                    if (host.editorStillSame(target, host.currentTargetInputSession())
                            && runner.forTranslationRetry(config) != null) {
                        StreamingComposition.CommittedText updatedStreaming = streamingText != null
                                ? streamingText.forUpdatedText(host.getCommittedText()) : null;
                        rememberTranslationRetry(cleaned, target, host.currentTargetInputSession(),
                                updatedStreaming, config);
                        recoveryKind = RECOVERY_STYLED_IN_FIELD;
                    }
                    if (!host.isWindowVisible()) {
                        host.showTranslationFailedBackgroundToast();
                    } else {
                        host.presentFailure(true, null);
                    }
                }
            }
        };
        task = streamingText == null
                ? runner.runProcessing(rawText, config, replaceInserted != null, callback)
                : runner.runOnce(rawText, config, callback);
    }

    private void retryProcessing(Host host) {
        if (!retryAvailable || retryKind == RETRY_TRANSLATION || retryRaw == null) return;
        String inserted = validateRetryTarget(host);
        if (inserted == null) return;

        PostProcessor.Config base = retryConfig != null ? retryConfig : host.getDictationConfig();
        if (base == null || !runner.isRetryServerAllowed(base)) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            host.presentIssue(ImeSheetController.SheetKind.NO_SERVER, null);
            return;
        }
        String raw = retryRaw;
        EditorTarget target = retryTarget;
        StreamingComposition.CommittedText streamingText = retryStreamingText;
        PostProcessor.Config retryCfg = runner.forProcessingRetry(base);
        host.setDictationConfig(retryCfg);
        clearRetry();
        recoveryKind = RECOVERY_NONE;
        host.clearNotice();
        start(raw, host.currentDictationSeq(), target, inserted, retryCfg, streamingText, host);
    }

    private void retryTranslation(Host host) {
        if (!retryAvailable || retryKind != RETRY_TRANSLATION || retryRaw == null || retryConfig == null) {
            return;
        }
        String inserted = validateRetryTarget(host);
        if (inserted == null) return;

        PostProcessor.Config trConfig = runner.forTranslationRetry(retryConfig);
        if (trConfig == null) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            host.presentIssue(ImeSheetController.SheetKind.NO_SERVER, null);
            return;
        }
        String styled = retryRaw;
        EditorTarget target = retryTarget;
        StreamingComposition.CommittedText streamingText = retryStreamingText;
        int seq = host.currentDictationSeq();
        clearRetry();
        recoveryKind = RECOVERY_NONE;
        active = true;
        inPlace = true;
        activeStreamingCommit = streamingText;
        host.clearNotice();
        host.updateUiState();

        task = runner.runTranslationOnly(styled, trConfig, (translated, error) -> {
            if (seq != host.currentDictationSeq()) return;
            task = null;
            active = false;
            inPlace = false;
            activeStreamingCommit = null;
            if ("disabled".equals(error)) {
                host.finishDictationUi();
                return;
            }
            if (error != null || translated == null || translated.trim().isEmpty()) {
                host.finishDictationUi();
                if (host.editorStillSame(target, host.currentTargetInputSession())
                        && runner.forTranslationRetry(trConfig) != null) {
                    rememberTranslationRetry(styled, target, host.currentTargetInputSession(),
                            streamingText, trConfig);
                    recoveryKind = RECOVERY_STYLED_IN_FIELD;
                }
                host.presentFailure(true, null);
                return;
            }
            if (runner.forTranslationRetry(trConfig) == null) {
                host.finishDictationUi();
                return;
            }
            boolean replaced = host.replaceDictationText(translated, seq, target, inserted, streamingText);
            if (replaced) {
                clearRetry();
                recoveryKind = RECOVERY_NONE;
                host.showSuccessNotice();
            }
        });
    }

    @Nullable
    private String validateRetryTarget(Host host) {
        if (host.isDictationSensitiveOrPassword() || !host.isEffectiveProcessingEnabled()) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            host.updateUiState();
            return null;
        }
        InputConnection ic = host.getInputConnection();
        boolean streamingValid = retryStreamingText != null
                && retrySession == host.currentInputSession()
                && retryStreamingText.matches(ic);
        boolean batchValid = retryStreamingText == null
                && host.isCommittedBatchValid(ic, host.currentDictationSeq());
        if (ic == null || !host.editorStillSame(retryTarget, retrySession)
                || (!streamingValid && !batchValid)) {
            clearRetry();
            host.clearCommittedGuard();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            host.presentIssue(ImeSheetController.SheetKind.MOVED, null);
            return null;
        }
        String inserted = host.getCommittedText();
        if (inserted == null) {
            clearRetry();
            host.clearCommittedGuard();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            host.presentIssue(ImeSheetController.SheetKind.MOVED, null);
            return null;
        }
        return inserted;
    }

    void rememberRetry(String raw, @Nullable EditorTarget target, int session,
                       @Nullable StreamingComposition.CommittedText streamingText,
                       @Nullable PostProcessor.Config config) {
        retryAvailable = true;
        retryKind = RETRY_PROCESSING;
        retryRaw = raw;
        retryConfig = config;
        retryStreamingText = streamingText;
        retryTarget = target;
        retrySession = session;
    }

    private void rememberTranslationRetry(String styled, @Nullable EditorTarget target, int session,
                                          @Nullable StreamingComposition.CommittedText streamingText,
                                          PostProcessor.Config config) {
        retryAvailable = true;
        retryKind = RETRY_TRANSLATION;
        retryRaw = styled;
        retryConfig = config;
        retryStreamingText = streamingText;
        retryTarget = target;
        retrySession = session;
    }
}
