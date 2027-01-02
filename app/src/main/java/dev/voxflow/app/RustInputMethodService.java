package dev.voxflow.app;

import android.inputmethodservice.InputMethodService;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.accessibility.AccessibilityEvent;
import android.view.inputmethod.InputConnection;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.view.inputmethod.EditorInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.view.ContextThemeWrapper;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.Color;
import java.io.File;
import java.util.Locale;

public class RustInputMethodService extends InputMethodService {
    
    private static final String TAG = "VoxFlow";

    static {
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("voxflow");
            NativeMemoryTrimmer.markNativeLoaded();
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native libraries", e);
        }
    }

    private TextView statusView;
    private TextView styleChipView;
    private View statusGroup;
    private View stateGroup;
    private View timerDotView;
    private ImageView statusIcon;
    private ImageView statusChevron;
    private ImageView netButton;
    private View actionButton;
    private ImageView toolsButton;
    private View settingsButton;
    private RecordPadView recordContainer;
    private ImageView micIcon;
    private TextView preheatLabel;
    private WaveformView waveform;
    private ImageView backspaceButton;
    private View spaceButton;
    private SpaceSwipeController voiceSpaceController;
    private ImageView emojiToggle;
    private LinearLayout emojiRow;
    private ImageView enterButton;
    private ImageView switchKeyboardButton;
    private View inputView;
    private LinearLayout mainPanel;
    private View voiceRow;
    private FrameLayout dynamicSheetContainer;
    private StylePanelController styleController;
    private TranslationPanelController translationPanel;
    private ImeSheetController sheetController;
    // Night flag the current input view was inflated with, so it can be rebuilt
    // if the theme preference changes while this process stays alive.
    private boolean viewIsNight = false;
    private Handler mainHandler;
    private View dictationPanel;
    private LetterKeyboardView letterKeyboard;
    private NumericKeyboardView numericKeyboard;
    private boolean lettersOpen;
    private boolean numericOpen;
    private boolean numericDismissedInSession;
    private boolean returnToLettersAfterTools;
    private ImeClipboardStore clipboardStore;
    private final ImeKeyboardPrefs.DoubleSpacePeriodController doubleSpaceController =
            new ImeKeyboardPrefs.DoubleSpacePeriodController();

    private static final int ACTION_NONE = 0;
    private static final int ACTION_CANCEL = 1;
    private static final int ACTION_RETRY = 2;
    private int actionKind = ACTION_NONE;

    private long recordingStartedAt = 0;
    private final Runnable recordingTick = new Runnable() {
        @Override
        public void run() {
            if (!dictationSession.isRecording()) return;
            updateStatusRow();
            getMainHandler().postDelayed(this, 1000);
        }
    };
    private ImeVoiceBackspaceController voiceBackspaceController;
    private final ImeEditActionExecutor editActionExecutor = new ImeEditActionExecutor();
    private final ImeEditActionExecutor.Host editActionHost = new ImeEditActionExecutor.Host() {
        @Override public int currentSession() { return dictationSession.getInputSession(); }
        @Override public boolean isInputActive() { return dictationSession.isInputActive(); }
        @Override public boolean isClipboardAllowed() {
            return RustInputMethodService.isClipboardAllowed(getCurrentInputEditorInfo());
        }
        @Override public void prepareForManualEdit() {
            if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
            doubleSpaceController.onNonSpaceInput();
            dictationSession.cancelBatchPostProcessingOnManualEdit();
            dictationSession.clearRecoveryAndRetryOnEdit();
        }
        @Override public InputConnection getInputConnection() {
            return getCurrentInputConnection();
        }
        @Override public void onClipboardMutated() {
            if (clipboardStore != null) clipboardStore.refreshFromSystem();
        }
        @Override public ImeDeleteSlideSession.DeleteWordResult deleteOneWord(InputConnection ic, int session) {
            return deleteSlide.deleteOneWord(
                    ic, session,
                    dictationSession::cancelBatchPostProcessingOnManualEdit);
        }
        @Override public void deleteBackward() {
            RustInputMethodService.this.deleteBackward();
        }
    };
    private final AudioFocusPauser audioPauser = new AudioFocusPauser();
    private final MicSilenceMonitor micSilenceMonitor = new MicSilenceMonitor();
    private Object backInvokedCallback;
    private boolean backCallbackRegistered = false;
    private final ImeDeleteSlideSession deleteSlide = new ImeDeleteSlideSession();

    // Per-app style/mode routing (AppStyleRules) and temporary per-field M2 override.
    private final ImeStyleSessionRouter styleRouter = new ImeStyleSessionRouter();

    // Local learned dictation fixes (DictationFixStore): observes manual post-dictation
    // corrections in non-password fields when user finishes editing or starts next dictation.
    private final ImeFixObservationTracker fixObservation = new ImeFixObservationTracker();

    private final ImeDictationSession dictationSession = createDictationSession();

    private Handler getMainHandler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    private ImeDictationSession createDictationSession() {
        ImeDictationSession.NativeBridge nativeBridge = new ImeDictationSession.NativeBridge() {
            @Override public void startRecording(int captureId) {
                RustInputMethodService.this.startRecording(captureId);
            }
            @Override public void stopRecording() {
                RustInputMethodService.this.stopRecording();
            }
            @Override public void cancelRecording() {
                RustInputMethodService.this.cancelRecording();
            }
            @Override public void startStreaming(int captureId, String modelDirectory, String runtimePath) {
                RustInputMethodService.this.startStreaming(captureId, modelDirectory, runtimePath);
            }
        };

        ImeDictationSession.EditorAdapter editorAdapter = new ImeDictationSession.EditorAdapter() {
            @Override public InputConnection getInputConnection() {
                return getCurrentInputConnection();
            }
            @Override public EditorInfo getEditorInfo() {
                return getCurrentInputEditorInfo();
            }
            @Override public boolean isSelectTranscriptionEnabled() {
                return new File(getFilesDir(), "select_transcription").exists();
            }
            @Override public String applyDictationFixes(String text) {
                return DictationFixStore.applyToDictation(RustInputMethodService.this, text);
            }
            @Override public void recordFixAnchor(InputConnection ic, EditorInfo info,
                                                  String committed, int session, boolean sensitive) {
                fixObservation.recordAnchor(RustInputMethodService.this, ic, info,
                        committed, session, sensitive);
            }
            @Override public void flushFixObservation() {
                fixObservation.flush(RustInputMethodService.this,
                        getCurrentInputConnection(), getCurrentInputEditorInfo(),
                        dictationSession.getInputSession());
            }
            @Override public void clearFixObservation() {
                fixObservation.clear();
            }
        };

        ImeDictationSession.SystemAdapter systemAdapter = new ImeDictationSession.SystemAdapter() {
            @Override public long uptimeMs() { return SystemClock.uptimeMillis(); }
            @Override public void post(Runnable action) { getMainHandler().post(action); }
            @Override public void postDelayed(Runnable action, long delayMs) {
                getMainHandler().postDelayed(action, delayMs);
            }
            @Override public void removeCallbacks(Runnable action) {
                if (mainHandler != null) mainHandler.removeCallbacks(action);
            }
            @Override public boolean hasMicPermission() {
                return RustInputMethodService.this.hasMicPermission();
            }
            @Override public boolean isStreamingEnabled() {
                return StreamingSettings.enabled(RustInputMethodService.this);
            }
            @Override public File streamingModelDirectory() {
                return StreamingSettings.modelDirectory(RustInputMethodService.this);
            }
            @Override public boolean hasStreamingModel() {
                return StreamingSettings.hasModel(RustInputMethodService.this);
            }
            @Override public String streamingRuntimePath() {
                return StreamingSettings.runtimePath(RustInputMethodService.this);
            }
            @Override public boolean hasAnyOfflineModel() {
                return ModelStore.hasAnyModel(RustInputMethodService.this);
            }
            @Override public boolean isPauseAudioEnabled() {
                return new File(getFilesDir(), "pause_audio").exists();
            }
            @Override public boolean isStopOnHideEnabled() {
                return new File(getFilesDir(), "stop_on_hide").exists();
            }
            @Override public boolean isAutoRecordEnabled() {
                return new File(getFilesDir(), "auto_record").exists();
            }
            @Override public MicrophoneArbiter.Conflict checkMicAvailability() {
                return MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.KEYBOARD);
            }
            @Override public boolean tryAcquireMic() {
                return MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.KEYBOARD);
            }
            @Override public void releaseMic() {
                MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.KEYBOARD);
            }
            @Override public String micConflictMessage(MicrophoneArbiter.Conflict conflict) {
                return MicrophoneArbiter.conflictMessage(RustInputMethodService.this, conflict);
            }
            @Override public void requestAudioPause() {
                audioPauser.request(RustInputMethodService.this);
            }
            @Override public void abandonAudioPause() {
                audioPauser.abandon(RustInputMethodService.this);
            }
            @Override public void startMicSilenceMonitor(Runnable onSilencedChanged) {
                micSilenceMonitor.start(RustInputMethodService.this, getMainHandler(),
                        silenced -> onSilencedChanged.run());
            }
            @Override public void stopMicSilenceMonitor() { micSilenceMonitor.stop(); }
            @Override public void resetMicSilenceCapture() { micSilenceMonitor.resetCapture(); }
            @Override public boolean isMicCurrentlySilenced() {
                return micSilenceMonitor.isCurrentlySilenced();
            }
            @Override public boolean wasMicBlockedByOtherApp() {
                return micSilenceMonitor.wasBlockedByOtherApp();
            }
            @Override public void onMicAudioLevel(float level) {
                micSilenceMonitor.onAudioLevel(level);
            }
            @Override public PostProcessor.Config freezeConfig(boolean sensitive) {
                return PostProcessor.Config.freeze(RustInputMethodService.this,
                        effectiveAppRule(), sensitive);
            }
            @Override public boolean isEffectiveProcessingEnabled() {
                return effectiveProcessingEnabled();
            }
            @Override public boolean isConsentedProcessingActive(long consentEpoch, String recipientKey) {
                return PostProcessingSettings.isConsentedProcessingActive(
                        RustInputMethodService.this, consentEpoch, recipientKey);
            }
            @Override public boolean isConsentedTranslationActive(long consentEpoch,
                                                                  long translationEpoch,
                                                                  String recipientKey) {
                return PostProcessingSettings.isConsentedTranslationActive(
                        RustInputMethodService.this, consentEpoch, translationEpoch, recipientKey);
            }
            @Override public long getConsentEpoch() {
                return PostProcessingSettings.getConsentEpoch(RustInputMethodService.this);
            }
            @Override public long getTranslationEpoch() {
                return TranslationSettings.epoch(RustInputMethodService.this);
            }
            @Override public String getRecipientKey() {
                return PostProcessingSettings.recipientKey(RustInputMethodService.this);
            }
            @Override public long getGlobalRevocationEpoch() {
                return PostProcessingSettings.getGlobalRevocationEpoch(RustInputMethodService.this);
            }
            @Override public String describePostProcessingFailure(String error, int timeoutMs) {
                Log.w(TAG, "Post-processing failed: " + PostProcessingLogic.failureCode(error));
                return PostProcessingFailure.describe(RustInputMethodService.this, error, timeoutMs);
            }
            @Override public String message(ImeDictationSession.UiMessage msg) {
                switch (msg) {
                    case EMPTY_RESULT:
                        return getString(R.string.ime_empty);
                    case RECOGNIZE_FAILED:
                        return getString(R.string.ime_recognize_failed);
                    case STREAMING_EDITOR_UNAVAILABLE:
                        return getString(R.string.streaming_editor_unavailable);
                    case NOT_CONFIGURED:
                    default:
                        return getString(R.string.ime_not_configured);
                }
            }
        };

        ImeDictationSession.UiCallbacks uiCallbacks = new ImeDictationSession.UiCallbacks() {
            @Override public boolean isLettersSurfaceOpen() { return lettersOpen; }
            @Override public void onRecordingStateChanged(boolean recording, boolean wasRecording) {
                updateRecordButtonUI(recording, wasRecording);
            }
            @Override public void onUiStateChanged() { updateUiState(); }
            @Override public void onStatusRowUpdated() { updateStatusRow(); }
            @Override public void onCloseOverlaysForCapture() {
                closeOverlayPanelsSilently();
                showEmojiRow(false);
            }
            @Override public void onRecordHaptic(boolean start) {
                if (start) Haptics.recordStart(recordContainer);
                else Haptics.recordStop(recordContainer);
            }
            @Override public void onAudioLevelVisual(float level) {
                if (waveform != null) waveform.setLevel(level);
            }
            @Override public void onShowToast(String message) {
                android.widget.Toast.makeText(RustInputMethodService.this, message,
                        android.widget.Toast.LENGTH_SHORT).show();
            }
            @Override public void onShowTranslationFailedBackgroundToast() {
                android.widget.Toast.makeText(getApplicationContext(), R.string.translation_failed,
                        android.widget.Toast.LENGTH_LONG).show();
            }
            @Override public void onAnnounceNotice(String message) {
                if (statusView != null) statusView.announceForAccessibility(message);
            }
            @Override public void onPresentIssue(ImeSheetController.SheetKind kind, String reason) {
                presentIssueSheetOrLetterState(kind, reason);
            }
            @Override public void onCloseDeferredSheetIfOpen() {
                if (sheetController != null
                        && sheetController.getActiveKind() == ImeSheetController.SheetKind.DEFERRED) {
                    sheetController.close();
                }
            }
            @Override public void onCloseRecoverySheetsIfOpen() {
                if (sheetController != null && sheetController.isOpen()) {
                    ImeSheetController.SheetKind k = sheetController.getActiveKind();
                    if (k == ImeSheetController.SheetKind.ERROR
                            || k == ImeSheetController.SheetKind.FAILED
                            || k == ImeSheetController.SheetKind.MOVED) {
                        sheetController.close();
                    }
                }
            }
            @Override public void onRefreshLetterCaseIfOpen() {
                if (lettersOpen && letterKeyboard != null) {
                    refreshLetterCase(getCurrentInputEditorInfo());
                }
            }
        };

        return new ImeDictationSession(
                nativeBridge, editorAdapter, systemAdapter, uiCallbacks,
                AiExecutionGateway.forApp(this));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        clipboardStore = new ImeClipboardStore(this);
        clipboardStore.startListening();
        Configuration cfg = getResources().getConfiguration();
        dictationSession.initConfiguration(cfg.orientation, cfg.screenLayout, cfg.smallestScreenWidthDp);
        Log.d(TAG, "Service onCreate");
        try {
            ModelStore.migrateLegacyModelIfPresent(this);
            initNative(this, !StreamingSettings.enabled(this));
        } catch (Throwable t) {
            // Native may be unavailable (e.g. wrong-ABI emulator); don't crash the IME.
            Log.e(TAG, "Error in initNative", t);
        }
    }

    @Override
    public boolean onEvaluateFullscreenMode() {
        // Never take over the screen with Android's legacy ExtractEditText in
        // landscape; it tears down the editor connection on accidental tilts.
        return false;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        if (newConfig != null) {
            dictationSession.onConfigurationChanged(
                    newConfig.orientation, newConfig.screenLayout, newConfig.smallestScreenWidthDp);
        }
        super.onConfigurationChanged(newConfig);
    }

    @Override
    public View onCreateInputView() {
        Log.d(TAG, "onCreateInputView");
        try {
            // The IME is a non-AppCompat Service, so AppCompat's delegate can't
            // theme it. Build a context that is night-aware (per the saved
            // preference) and wears the same brand theme as the app, so the
            // keyboard and the app never disagree about colors.
            Context night = ThemePrefs.wrapForNight(this, ThemePrefs.getMode(this));
            viewIsNight = ThemePrefs.isNight(night);
            Context themed = new ContextThemeWrapper(night, R.style.AppTheme);
            View view = LayoutInflater.from(themed).inflate(R.layout.ime_layout, null);
            inputView = view;

            // Keep the keys above the navigation bar: pad the bottom by its
            // height. When the keyboard starts cold, Android 16 can size the
            // window from a layout pass that ran before these insets arrived and
            // keep that size, cutting off the bottom row; lay out again once the
            // padding changes so the window grows to fit it.
            view.setOnApplyWindowInsetsListener((v, insets) -> {
                int paddingBottom = v.getPaddingTop() + insets.getSystemWindowInsetBottom();
                if (v.getPaddingBottom() != paddingBottom) {
                    v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(), paddingBottom);
                    v.post(v::requestLayout);
                }
                return insets;
            });

            statusView = view.findViewById(R.id.ime_status_text);
            styleChipView = view.findViewById(R.id.ime_style_chip);
            statusGroup = view.findViewById(R.id.ime_status_group);
            stateGroup = view.findViewById(R.id.ime_state_group);
            timerDotView = view.findViewById(R.id.ime_timer_dot);
            statusIcon = view.findViewById(R.id.ime_status_icon);
            statusChevron = view.findViewById(R.id.ime_status_chevron);
            netButton = view.findViewById(R.id.ime_net_button);
            actionButton = view.findViewById(R.id.ime_action);
            toolsButton = view.findViewById(R.id.ime_tools);
            settingsButton = view.findViewById(R.id.ime_settings);
            recordContainer = view.findViewById(R.id.ime_record_container);
            recordContainer.setCornerRadiusDp(28f);
            int screenWidthDp = Math.round(themed.getResources().getDisplayMetrics().widthPixels
                    / themed.getResources().getDisplayMetrics().density);
            if (screenWidthDp < 360) {
                android.view.ViewGroup.LayoutParams padLp = recordContainer.getLayoutParams();
                padLp.width = dp(78);
                recordContainer.setLayoutParams(padLp);
            }
            micIcon = view.findViewById(R.id.ime_mic_icon);
            preheatLabel = view.findViewById(R.id.ime_preheat_label);
            waveform = view.findViewById(R.id.ime_waveform);
            waveform.useKeyboardBars();
            backspaceButton = view.findViewById(R.id.ime_backspace);
            spaceButton = view.findViewById(R.id.ime_space);
            enterButton = view.findViewById(R.id.ime_enter);
            switchKeyboardButton = view.findViewById(R.id.ime_switch_keyboard);
            mainPanel = view.findViewById(R.id.ime_panel_main);
            voiceRow = view.findViewById(R.id.ime_voice_row);
            dynamicSheetContainer = view.findViewById(R.id.ime_dynamic_sheet);

            sheetController = createSheetController(themed);

            styleController = new StylePanelController(themed, view, mainPanel,
                    new StylePanelController.Listener() {
                        @Override public void onStyleChosen(int index) {
                            handleStyleChosen(index);
                        }
                        @Override public void onEditRequested() {
                            openVariantSettings();
                        }
                        @Override public void onClosed(View target) {
                            updateUiState();
                            syncBackInvokedCallback();
                            restoreFocus(target);
                        }
                    });

            bindEmojiKeys(view);
            translationPanel = new TranslationPanelController(view, mainPanel, () -> {
                if (styleController.isOpen()) styleController.closeSilently();
                if (sheetController.isOpen()) sheetController.closeSilently();
                showEmojiRow(false);
                if (mainHandler != null) mainHandler.post(this::syncBackInvokedCallback);
            }, new TranslationPanelController.Listener() {
                @Override public void onLanguageChosen(String language) {
                    handleLanguageChosen(language);
                }
                @Override public void onClosed(View target) {
                    updateUiState();
                    syncBackInvokedCallback();
                    restoreFocus(target);
                }
            });

            statusGroup.setOnClickListener(v -> {
                if (!captureBusy() && !dictationSession.isRecordPendingLoad()) {
                    Haptics.keyTap(v);
                    openStylePanel(statusGroup);
                }
            });
            Haptics.attachKeyTap(netButton);
            netButton.setOnClickListener(v -> {
                if (!captureBusy() && !dictationSession.isRecordPendingLoad()) {
                    closeOverlayPanelsSilently();
                    showEmojiRow(false);
                    sheetController.showNetSheet(netButton, effectiveProcessingEnabled());
                    syncBackInvokedCallback();
                }
            });
            Haptics.attachKeyTap(actionButton);
            actionButton.setOnClickListener(v -> onActionClicked());
            if (toolsButton != null) {
                Haptics.attachKeyTap(toolsButton);
                toolsButton.setOnClickListener(v -> {
                    if (captureBusy() || dictationSession.isRecordPendingLoad()) return;
                    openToolsSheet(toolsButton, false);
                });
            }
            Haptics.attachKeyTap(settingsButton);
            settingsButton.setOnClickListener(v -> {
                if (!captureBusy() && !dictationSession.isRecordPendingLoad()) {
                    closeOverlayPanelsSilently();
                    showEmojiRow(false);
                    sheetController.showSettingsSheet(settingsButton,
                            effectiveProcessingEnabled(), effectiveStyleIndex());
                    syncBackInvokedCallback();
                }
            });

            installTouchTargets(view);
            createKeyboards(themed, view);
            bindVoiceBottomControls(themed);

            updateEnterButtonForEditor(getCurrentInputEditorInfo());
            if (dictationSession.isRecording()) {
                view.setKeepScreenOn(true);
                getMainHandler().removeCallbacks(recordingTick);
                getMainHandler().postDelayed(recordingTick, 1000);
            }
            updateUiState();
            return view;
        } catch (Exception e) {
            Log.e(TAG, "Error in onCreateInputView", e);
            TextView errorView = new TextView(this);
            errorView.setText("Error loading keyboard: " + e.getMessage());
            return errorView;
        }
    }

    private ImeSheetController createSheetController(Context themed) {
        return new ImeSheetController(themed, dynamicSheetContainer, mainPanel,
                new ImeSheetController.Host() {
                    @Override public void onSheetClosed(View target) {
                        if (returnToLettersAfterTools) {
                            returnToLettersAfterTools = false;
                            if (!numericOpen && !recordingOrRecognizing()) {
                                lettersOpen = true;
                                applyKeyboardMode();
                            }
                        }
                        updateUiState();
                        syncBackInvokedCallback();
                        restoreFocus(target);
                    }
                    @Override public void onSelectLocalOnly() {
                        if (styleRouter.hasActiveAppRule()) {
                            setSessionStyleOverride(true, -1);
                        } else {
                            clearSessionStyleOverride();
                            PostProcessingSettings.setLocalMode(RustInputMethodService.this);
                        }
                        dictationSession.onSelectLocalOnly();
                        sheetController.close();
                    }
                    @Override public void onRequestServerProcessing() {
                        requestServerProcessing(-1, netButton);
                    }
                    @Override public void onOpenStylesFromSettings() {
                        sheetController.closeSilently();
                        openStylePanel(settingsButton);
                    }
                    @Override public void onOpenTranslationFromSettings() {
                        sheetController.closeSilently();
                        translationPanel.open(settingsButton);
                    }
                    @Override public void onOpenNetFromSettings() {
                        sheetController.showNetSheet(settingsButton, effectiveProcessingEnabled());
                    }
                    @Override public void onOpenAppHome() {
                        sheetController.close();
                        openAppSettings();
                    }
                    @Override public void onOpenModels() {
                        sheetController.close();
                        openModelsActivity();
                    }
                    @Override public void onRequestMicPermission() {
                        sheetController.close();
                        openAppForMicPermission();
                    }
                    @Override public void onOpenServerConfig() {
                        sheetController.close();
                        openServerConfig();
                    }
                    @Override public void onConsentConfirmed(ImeSheetController.ConsentMode mode,
                                                             String expectedRecipient,
                                                             int styleIndex, String language) {
                        handleConsentConfirmed(mode, expectedRecipient, styleIndex, language);
                    }
                    @Override public void onSwitchToLetters() {
                        sheetController.close();
                        setLettersOpen(true);
                    }
                    @Override public void onStartNewRecording() {
                        sheetController.close();
                        dictationSession.startCapture();
                    }
                    @Override public void onKeepExistingText() {
                        dictationSession.onKeepExistingText();
                        sheetController.close();
                    }
                    @Override public void onRetryCurrentFailure() {
                        sheetController.close();
                        onRetryRequested();
                    }
                    @Override public void onCancelDeferredCommit() {
                        dictationSession.onCancelDeferredCommit();
                        sheetController.close();
                    }
                    @Override public void onOpenToolsFromSettings() {
                        sheetController.closeSilently();
                        openToolsSheet(settingsButton, false);
                    }
                    @Override public int getOneHandedMode() {
                        return letterKeyboard != null
                                ? letterKeyboard.getOneHandedMode()
                                : ImeKeyboardPrefs.getOneHandedMode(RustInputMethodService.this);
                    }
                    @Override public void onCycleOneHandedMode() {
                        int cur = getOneHandedMode();
                        int next = cur == ImeKeyboardPrefs.ONE_HAND_OFF
                                ? ImeKeyboardPrefs.ONE_HAND_RIGHT
                                : cur == ImeKeyboardPrefs.ONE_HAND_RIGHT
                                ? ImeKeyboardPrefs.ONE_HAND_LEFT
                                : ImeKeyboardPrefs.ONE_HAND_OFF;
                        if (letterKeyboard != null) {
                            letterKeyboard.setOneHandedMode(next);
                        } else {
                            ImeKeyboardPrefs.setOneHandedMode(RustInputMethodService.this, next);
                        }
                    }
                    @Override public void onPasteClipboardText(String text, int editorSession) {
                        pasteTextIntoEditor(text, editorSession);
                    }
                    @Override public void onEditorEditAction(ImeSheetController.EditAction action,
                                                             boolean selecting,
                                                             int editorSession) {
                        handleEditorEditAction(action, selecting, editorSession);
                    }
                });
    }

    private void createKeyboards(Context themed, View view) {
        dictationPanel = view.findViewById(R.id.ime_dictation_panel);
        letterKeyboard = new LetterKeyboardView(themed, new LetterKeyboardView.Listener() {
            @Override public void type(String text) {
                if (!canEditLetters()) return;
                cancelBatchPostProcessingOnManualEdit();
                clearRecoveryAndRetryOnEdit();
                commitTypedText(text);
            }
            @Override public void backspace() {
                if (!canEditLetters()) return;
                doubleSpaceController.onNonSpaceInput();
                cancelBatchPostProcessingOnManualEdit();
                deleteBackward();
            }
            @Override public void enter() {
                if (!canEditLetters()) return;
                doubleSpaceController.onNonSpaceInput();
                cancelBatchPostProcessingOnManualEdit();
                pressEnter();
            }
            @Override public void moveCursor(int steps) {
                doubleSpaceController.onNonSpaceInput();
                moveCursorBy(steps);
            }
            @Override public void voice() {
                setLettersOpen(false);
            }
            @Override public void openSettings() {
                setLettersOpen(false);
                if (sheetController != null) {
                    closeOverlayPanelsSilently();
                    showEmojiRow(false);
                    sheetController.showSettingsSheet(settingsButton,
                            effectiveProcessingEnabled(), effectiveStyleIndex());
                    syncBackInvokedCallback();
                }
            }
            @Override public void openTools() {
                if (captureBusy() || dictationSession.isRecordPendingLoad()) return;
                returnToLettersAfterTools = true;
                lettersOpen = false;
                numericOpen = false;
                applyKeyboardMode();
                openToolsSheet(toolsButton != null ? toolsButton : settingsButton, false);
            }
            @Override public void cancelProcessing() {
                dictationSession.cancelCurrent();
            }
            @Override public void openRecovery() {
                setLettersOpen(false);
                openActiveRecoverySheet();
                syncBackInvokedCallback();
            }
            @Override public void onOverlayStateChanged() {
                syncBackInvokedCallback();
            }
            @Override public void deleteSlideSelect(int wordCount) {
                if (!canEditLetters()) return;
                doubleSpaceController.onNonSpaceInput();
                onDeleteSlideSelect(wordCount);
            }
            @Override public void deleteSlideCommit(int wordCount) {
                if (!canEditLetters()) return;
                doubleSpaceController.onNonSpaceInput();
                onDeleteSlideCommit(wordCount);
            }
            @Override public void deleteSlideCancel() {
                onDeleteSlideCancel();
            }
            @Override public boolean switchSystemKeyboard() {
                return switchToSystemKeyboard();
            }
        });
        ((LinearLayout) view).addView(letterKeyboard, LinearLayout.LayoutParams.MATCH_PARENT,
                themed.getResources().getDimensionPixelSize(R.dimen.ime_panel_height));
        EditorInfo initialInfo = getCurrentInputEditorInfo();
        letterKeyboard.setEditorPrivacy(
                isPasswordEditor(initialInfo), isNoPersonalizedLearning(initialInfo));

        numericKeyboard = new NumericKeyboardView(themed, new NumericKeyboardView.Listener() {
            @Override public void type(String text) {
                if (!numericOpen || !dictationSession.isInputActive()
                        || captureBusy() || dictationSession.isRecordPendingLoad()
                        || getCurrentInputConnection() == null) return;
                doubleSpaceController.onNonSpaceInput();
                dictationSession.cancelBatchPostProcessingOnManualEdit();
                dictationSession.clearRecoveryAndRetryOnEdit();
                getCurrentInputConnection().commitText(text, 1);
            }
            @Override public void backspace() {
                if (!numericOpen || !dictationSession.isInputActive()
                        || captureBusy() || dictationSession.isRecordPendingLoad()
                        || getCurrentInputConnection() == null) return;
                doubleSpaceController.onNonSpaceInput();
                dictationSession.cancelBatchPostProcessingOnManualEdit();
                deleteBackward();
            }
            @Override public void enter() {
                if (!numericOpen || !dictationSession.isInputActive()
                        || captureBusy() || dictationSession.isRecordPendingLoad()
                        || getCurrentInputConnection() == null) return;
                doubleSpaceController.onNonSpaceInput();
                dictationSession.cancelBatchPostProcessingOnManualEdit();
                pressEnter();
            }
            @Override public void openLetters() {
                if (!numericOpen || captureBusy() || dictationSession.isRecordPendingLoad()) return;
                numericDismissedInSession = true;
                numericOpen = false;
                lettersOpen = true;
                if (letterKeyboard != null) {
                    refreshLetterCase(getCurrentInputEditorInfo());
                }
                applyKeyboardMode();
                updateUiState();
                syncBackInvokedCallback();
            }
        });
        ((LinearLayout) view).addView(numericKeyboard, LinearLayout.LayoutParams.MATCH_PARENT,
                themed.getResources().getDimensionPixelSize(R.dimen.ime_panel_height));
        applyKeyboardMode();
    }

    private void bindVoiceBottomControls(Context themed) {
        Haptics.attachKeyTap(switchKeyboardButton);
        switchKeyboardButton.setOnClickListener(v -> {
            if (!isBottomBarLocked()) setLettersOpen(true);
        });
        String switchKeyboardLabel = themed.getString(R.string.letter_switch_system_keyboard);
        switchKeyboardButton.setHapticFeedbackEnabled(false);
        switchKeyboardButton.setOnLongClickListener(v -> {
            if (isBottomBarLocked() || captureBusy()) return true;
            if (switchToSystemKeyboard()) {
                Haptics.cursorTick(v);
            }
            return true;
        });
        androidx.core.view.ViewCompat.setAccessibilityDelegate(switchKeyboardButton,
                new androidx.core.view.AccessibilityDelegateCompat() {
                    @Override
                    public void onInitializeAccessibilityNodeInfo(
                            View host,
                            androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        info.addAction(new androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_LONG_CLICK,
                                switchKeyboardLabel));
                    }
                });

        voiceBackspaceController = ImeVoiceBackspaceController.attach(
                backspaceButton,
                mainHandler,
                themed.getColor(R.color.pad_rec_start),
                themed.getColor(R.color.pad_rec_icon),
                themed.getColor(R.color.ime_text),
                dp(11),
                dp(20), dp(28), dp(14), dp(10),
                new ImeVoiceBackspaceController.HostCallbacks() {
                    @Override public boolean isBottomBarLocked() {
                        return RustInputMethodService.this.isBottomBarLocked();
                    }
                    @Override public boolean isInputActive() { return dictationSession.isInputActive(); }
                    @Override public int currentSession() { return dictationSession.getInputSession(); }
                    @Override public void onNonSpaceInput() { doubleSpaceController.onNonSpaceInput(); }
                    @Override public void cancelBatchPostProcessingOnManualEdit() {
                        dictationSession.cancelBatchPostProcessingOnManualEdit();
                    }
                    @Override public void deleteBackward() {
                        RustInputMethodService.this.deleteBackward();
                    }
                    @Override public void onDeleteSlideSelect(int words) {
                        RustInputMethodService.this.onDeleteSlideSelect(words);
                    }
                    @Override public void onDeleteSlideCommit(int words) {
                        RustInputMethodService.this.onDeleteSlideCommit(words);
                    }
                    @Override public void onDeleteSlideCancel() {
                        RustInputMethodService.this.onDeleteSlideCancel();
                    }
                    @Override public void resetDeleteSlideState() {
                        RustInputMethodService.this.resetDeleteSlideState();
                    }
                });

        voiceSpaceController = SpaceSwipeController.attach(spaceButton, () -> {
            if (!isBottomBarLocked()) {
                cancelBatchPostProcessingOnManualEdit();
                insertSpace();
            }
        }, steps -> {
            if (!isBottomBarLocked()) moveCursorBy(steps);
        });

        Haptics.attachKeyTap(enterButton);
        enterButton.setOnClickListener(v -> {
            if (!isBottomBarLocked()) {
                cancelBatchPostProcessingOnManualEdit();
                pressEnter();
            }
        });

        recordContainer.setOnClickListener(v -> {
            if (!recordContainer.isEnabled()) return;
            if (!hasMicPermission()) {
                closeOverlayPanelsSilently();
                showEmojiRow(false);
                sheetController.showIssueSheet(ImeSheetController.SheetKind.PERMISSION, recordContainer, null);
                return;
            }
            if (dictationSession.isRecording()) {
                dictationSession.finishCapture();
            } else {
                dictationSession.startCapture();
            }
        });
    }

    /** Expands the top-bar voice controls to a 44 dp touch target without overlap. */
    private void installTouchTargets(View view) {
        if (mainPanel != null) {
            TouchDelegateGroup main = new TouchDelegateGroup(mainPanel);
            main.add(mainPanel, statusGroup, 44);
            main.add(mainPanel, view.findViewById(R.id.translation_trigger), 44);
            main.add(mainPanel, netButton, 44);
            main.add(mainPanel, actionButton, 44);
            main.add(mainPanel, settingsButton, 44);
            main.install(mainPanel);
        }
    }

    private void bindEmojiKeys(View root) {
        emojiRow = root.findViewById(R.id.ime_emoji_row);
        emojiToggle = root.findViewById(R.id.ime_emoji_toggle);
        Haptics.attachKeyTap(emojiToggle);
        emojiToggle.setOnClickListener(v -> {
            if (isBottomBarLocked() || dictationSession.isPostProcessingActive()) return;
            closeOverlayPanelsSilently();
            showEmojiRow(!emojiToggle.isSelected());
        });
        populateVoiceEmojiRow();
    }

    private void populateVoiceEmojiRow() {
        if (emojiRow == null) return;
        int widthDp = Math.round(emojiRow.getContext().getResources().getDisplayMetrics().widthPixels
                / emojiRow.getContext().getResources().getDisplayMetrics().density);
        EditorInfo info = getCurrentInputEditorInfo();
        boolean allowHistory = !isPasswordEditor(info) && !isNoPersonalizedLearning(info);
        EmojiPalette.populate(emojiRow, false, widthDp < 360, allowHistory, emoji -> {
            if (!dictationSession.isInputActive() || !emojiToggle.isSelected()
                    || captureBusy() || dictationSession.isRecordPendingLoad()) return;
            InputConnection connection = getCurrentInputConnection();
            if (connection != null) {
                doubleSpaceController.onNonSpaceInput();
                dictationSession.clearRecoveryAndRetryOnEdit();
                connection.commitText(emoji, 1);
            }
            showEmojiRow(false);
        });
    }

    private void showEmojiRow(boolean open) {
        if (emojiToggle == null || emojiToggle.isSelected() == open) return;
        if (open) {
            populateVoiceEmojiRow();
        }
        emojiToggle.setSelected(open);
        emojiToggle.setContentDescription(getString(open ? R.string.letter_close_emoji : R.string.ime_emojis));
        paintVoiceEmojiToggle(open);
        emojiRow.setVisibility(open ? View.VISIBLE : View.GONE);
        if (voiceRow != null) voiceRow.setVisibility(open ? View.GONE : View.VISIBLE);
    }

    private void paintVoiceEmojiToggle(boolean open) {
        if (emojiToggle == null) return;
        GradientDrawable face = new GradientDrawable();
        face.setColor(uiColor(R.color.ime_key_action_fill));
        face.setCornerRadius(dp(11));
        if (open) {
            face.setStroke(Math.max(1, dp(1.5f)), uiColor(R.color.ime_selected));
        }
        emojiToggle.setBackground(new RippleDrawable(
                ColorStateList.valueOf(uiColor(R.color.ime_pressed)), face, null));
        emojiToggle.setImageTintList(ColorStateList.valueOf(
                uiColor(open ? R.color.ime_selected : R.color.ime_text)));
        syncBackInvokedCallback();
    }

    private boolean hasOpenImeOverlay() {
        if (styleController != null && styleController.isOpen()) return true;
        if (translationPanel != null && translationPanel.isOpen()) return true;
        if (sheetController != null && sheetController.isOpen()) return true;
        if (emojiToggle != null && emojiToggle.isSelected()) return true;
        if (lettersOpen && letterKeyboard != null && letterKeyboard.isEmojiOpen()) return true;
        return false;
    }

    private void syncBackInvokedCallback() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return;
        android.app.Dialog dlg = getWindow();
        if (dlg == null || dlg.getWindow() == null) return;
        android.window.OnBackInvokedDispatcher dispatcher = dlg.getWindow().getOnBackInvokedDispatcher();
        if (dispatcher == null) return;
        boolean shouldIntercept = dictationSession.isWindowVisible() && hasOpenImeOverlay();
        if (shouldIntercept && !backCallbackRegistered) {
            if (backInvokedCallback == null) {
                backInvokedCallback = (android.window.OnBackInvokedCallback) () -> {
                    dismissOpenImeOverlay();
                    syncBackInvokedCallback();
                };
            }
            dispatcher.registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                    (android.window.OnBackInvokedCallback) backInvokedCallback);
            backCallbackRegistered = true;
        } else if (!shouldIntercept && backCallbackRegistered && backInvokedCallback != null) {
            dispatcher.unregisterOnBackInvokedCallback((android.window.OnBackInvokedCallback) backInvokedCallback);
            backCallbackRegistered = false;
        }
    }

    private boolean dismissOpenImeOverlay() {
        if (styleController != null && styleController.isOpen()) {
            styleController.close();
            syncBackInvokedCallback();
            return true;
        }
        if (translationPanel != null && translationPanel.isOpen()) {
            translationPanel.close();
            syncBackInvokedCallback();
            return true;
        }
        if (sheetController != null && sheetController.isOpen()) {
            sheetController.close();
            syncBackInvokedCallback();
            return true;
        }
        if (emojiToggle != null && emojiToggle.isSelected()) {
            showEmojiRow(false);
            syncBackInvokedCallback();
            return true;
        }
        if (lettersOpen && letterKeyboard != null && letterKeyboard.closeEmojiIfOpen()) {
            syncBackInvokedCallback();
            return true;
        }
        return false;
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK && event != null && event.getRepeatCount() == 0) {
            if (isInputViewShown() && dismissOpenImeOverlay()) {
                return true;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    private void closeOverlayPanelsSilently() {
        if (styleController != null && styleController.isOpen()) styleController.closeSilently();
        if (translationPanel != null && translationPanel.isOpen()) translationPanel.closeSilently();
        if (sheetController != null && sheetController.isOpen()) sheetController.closeSilently();
        if (mainPanel != null) mainPanel.setVisibility(View.VISIBLE);
        syncBackInvokedCallback();
    }

    private void restoreFocus(View target) {
        if (target != null && target.isAttachedToWindow() && target.getVisibility() == View.VISIBLE) {
            target.requestFocus();
            target.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
    }

    /** Opens the style panel, but never in the middle of a dictation. */
    private void openStylePanel(View opener) {
        if (styleController == null) return;
        if (captureBusy() || dictationSession.isRecordPendingLoad()) return;
        if (translationPanel != null) translationPanel.closeSilently();
        if (sheetController != null) sheetController.closeSilently();
        showEmojiRow(false);
        styleController.open(opener, effectiveProcessingEnabled(), effectiveStyleIndex());
        syncBackInvokedCallback();
    }

    private void handleStyleChosen(int index) {
        if (!PostProcessingSettings.isConfigured(this)) {
            styleController.closeSilently();
            sheetController.showIssueSheet(ImeSheetController.SheetKind.NO_SERVER, statusGroup, null);
            return;
        }
        if (PostProcessingSettings.isEnabled(this)) {
            if (styleRouter.hasActiveAppRule()) {
                setSessionStyleOverride(false, index);
            } else {
                clearSessionStyleOverride();
                VariantStore.setSelected(this, index);
            }
            styleController.close();
            return;
        }
        styleController.closeSilently();
        // When a per-app rule is active and global processing is OFF, always show the explicit
        // consent sheet instead of silently re-enabling global processing for all apps.
        if (!styleRouter.hasActiveAppRule() && PostProcessingSettings.hasProcessingConsent(this)) {
            clearSessionStyleOverride();
            VariantStore.setSelected(this, index);
            PostProcessingSettings.enableProcessingMode(this, PostProcessingSettings.recipientKey(this));
            updateUiState();
            restoreFocus(statusGroup);
            return;
        }
        sheetController.showConsentSheet(statusGroup,
                ImeSheetController.ConsentMode.PROCESSING_ONLY, index, TranslationSettings.ORIGINAL);
    }

    private void requestServerProcessing(int styleIndex, View opener) {
        if (!PostProcessingSettings.isConfigured(this)) {
            sheetController.showIssueSheet(ImeSheetController.SheetKind.NO_SERVER, opener, null);
            return;
        }
        if (PostProcessingSettings.isEnabled(this)) {
            if (styleRouter.hasActiveAppRule()) {
                int resolvedStyle = styleRouter.resolveOverrideStyleForServer(
                        styleIndex, VariantStore.getSelected(this));
                setSessionStyleOverride(false, resolvedStyle);
            } else {
                clearSessionStyleOverride();
                if (styleIndex >= 0) VariantStore.setSelected(this, styleIndex);
            }
            sheetController.close();
            return;
        }
        // When a per-app rule is active and global processing is OFF, require explicit consent.
        if (!styleRouter.hasActiveAppRule() && PostProcessingSettings.hasProcessingConsent(this)) {
            clearSessionStyleOverride();
            if (styleIndex >= 0) VariantStore.setSelected(this, styleIndex);
            PostProcessingSettings.enableProcessingMode(this, PostProcessingSettings.recipientKey(this));
            sheetController.close();
            return;
        }
        sheetController.showConsentSheet(opener,
                ImeSheetController.ConsentMode.PROCESSING_ONLY, styleIndex, TranslationSettings.ORIGINAL);
    }

    private void handleLanguageChosen(String language) {
        if (isPasswordEditor(getCurrentInputEditorInfo())) {
            translationPanel.close();
            return;
        }
        if (TranslationSettings.ORIGINAL.equals(language)) {
            TranslationSettings.select(this, TranslationSettings.ORIGINAL);
            translationPanel.close();
            return;
        }
        if (!PostProcessingSettings.isConfigured(this)) {
            translationPanel.closeSilently();
            sheetController.showIssueSheet(ImeSheetController.SheetKind.NO_SERVER,
                    inputView != null ? inputView.findViewById(R.id.translation_trigger) : null, null);
            return;
        }
        View triggerView = inputView != null ? inputView.findViewById(R.id.translation_trigger) : null;
        String currentRecipient = PostProcessingSettings.recipientKey(this);
        boolean processingOn = PostProcessingSettings.isEnabled(this);
        if (!processingOn) {
            if (!styleRouter.hasActiveAppRule()
                    && PostProcessingSettings.hasProcessingConsentFor(this, currentRecipient)
                    && PostProcessingSettings.hasTranslationConsentFor(this, currentRecipient)) {
                clearSessionStyleOverride();
                PostProcessingSettings.enableTranslationMode(this, currentRecipient, language);
                translationPanel.close();
                return;
            }
            translationPanel.closeSilently();
            sheetController.showConsentSheet(triggerView,
                    ImeSheetController.ConsentMode.PROCESSING_AND_TRANSLATION, -1, language);
            return;
        }
        if (!PostProcessingSettings.hasTranslationConsentFor(this, currentRecipient)
                || (!TranslationSettings.featureEnabled(this) && styleRouter.hasActiveAppRule())) {
            translationPanel.closeSilently();
            sheetController.showConsentSheet(triggerView,
                    ImeSheetController.ConsentMode.TRANSLATION_ONLY, -1, language);
            return;
        }
        // If this app/session was overridden to local while global processing is on,
        // selecting a translation language explicitly lifts the local override for this session.
        if (!effectiveProcessingEnabled()) {
            int resolvedStyle = styleRouter.resolveOverrideStyleForServer(
                    -1, VariantStore.getSelected(this));
            setSessionStyleOverride(false, resolvedStyle);
        }
        if (!TranslationSettings.featureEnabled(this)) {
            PostProcessingSettings.enableTranslationMode(this, currentRecipient, language);
        } else {
            TranslationSettings.select(this, language);
        }
        translationPanel.close();
    }

    private void handleConsentConfirmed(ImeSheetController.ConsentMode mode, String expectedRecipient,
                                        int styleIndex, String language) {
        String currentRecipient = PostProcessingSettings.recipientKey(this);
        if (currentRecipient.isEmpty() || !currentRecipient.equals(expectedRecipient)) {
            // Recipient changed while the consent dialog was open: never carry approval across servers.
            if (currentRecipient.isEmpty()) {
                sheetController.showIssueSheet(ImeSheetController.SheetKind.NO_SERVER, null, null);
            } else {
                sheetController.showConsentSheet(null, mode, styleIndex, language);
            }
            return;
        }
        if (mode == ImeSheetController.ConsentMode.PROCESSING_ONLY) {
            PostProcessingSettings.enableProcessingMode(this, currentRecipient);
            if (styleRouter.hasActiveAppRule()) {
                int resolvedStyle = styleRouter.resolveOverrideStyleForServer(styleIndex, -1);
                setSessionStyleOverride(false, resolvedStyle);
            } else {
                clearSessionStyleOverride();
                if (styleIndex >= 0) VariantStore.setSelected(this, styleIndex);
            }
        } else {
            PostProcessingSettings.enableTranslationMode(this, currentRecipient, language);
            if (styleRouter.hasActiveAppRule()) {
                int resolvedStyle = styleRouter.resolveOverrideStyleForServer(-1, -1);
                setSessionStyleOverride(false, resolvedStyle);
            } else {
                clearSessionStyleOverride();
            }
        }
        sheetController.close();
    }

    private void openModelsActivity() {
        try {
            Intent intent = new Intent(this, ModelsActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open models", e);
        }
    }

    private void openServerConfig() {
        try {
            Intent intent = new Intent(this, ConnectionActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open connection settings", e);
        }
    }

    private void openActiveRecoverySheet() {
        if (sheetController == null) return;
        closeOverlayPanelsSilently();
        showEmojiRow(false);
        ImeSheetController.SheetKind kind = dictationSession.resolveRecoverySheet();
        if (kind == null) return;
        String reason = kind == ImeSheetController.SheetKind.ERROR
                ? dictationSession.getLastErrorReason() : null;
        sheetController.showIssueSheet(kind, null, reason);
    }

    private void setSessionStyleOverride(boolean local, int styleIndex) {
        styleRouter.setManualOverride(local, styleIndex, EditorTarget.from(getCurrentInputEditorInfo()));
    }

    private void clearSessionStyleOverride() {
        styleRouter.clearManualOverride();
    }

    private void updateEnterButtonForEditor(EditorInfo info) {
        int imeOptions = info != null ? info.imeOptions : 0;
        if (enterButton != null) {
            enterButton.setImageResource(LetterKeyboardView.enterIconForOptions(imeOptions));
            enterButton.setContentDescription(getString(LetterKeyboardView.enterLabelForOptions(imeOptions)));
        }
        if (letterKeyboard != null) {
            letterKeyboard.setEnterImeOptions(imeOptions);
        }
        if (numericKeyboard != null) {
            numericKeyboard.setEnterImeOptions(imeOptions);
        }
    }

    private void openAppsSettings() {
        try {
            Intent intent = new Intent(this, HomeActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open app settings", e);
        }
    }

    private void openAppSettings() {
        openAppsSettings();
    }

    private void openVariantSettings() {
        try {
            Intent intent = new Intent(this, VariantsActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open variants", e);
        }
    }

    private void onActionClicked() {
        switch (actionKind) {
            case ACTION_CANCEL:
                dictationSession.cancelCurrent();
                break;
            case ACTION_RETRY:
                onRetryRequested();
                break;
            default:
                break;
        }
    }

    private void onRetryRequested() {
        dictationSession.onRetryRequested();
    }

    private void cancelBatchPostProcessingOnManualEdit() {
        dictationSession.cancelBatchPostProcessingOnManualEdit();
    }

    private void clearRecoveryAndRetryOnEdit() {
        dictationSession.clearRecoveryAndRetryOnEdit();
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int blendColor(int base, int overlay, float alpha) {
        int r = Math.round(Color.red(base) * (1f - alpha) + Color.red(overlay) * alpha);
        int g = Math.round(Color.green(base) * (1f - alpha) + Color.green(overlay) * alpha);
        int b = Math.round(Color.blue(base) * (1f - alpha) + Color.blue(overlay) * alpha);
        return Color.rgb(r, g, b);
    }

    private static int withAlpha(int color, float alpha) {
        return Color.argb(Math.round(255 * alpha), Color.red(color),
                Color.green(color), Color.blue(color));
    }

    private boolean switchToSystemKeyboard() {
        if (captureBusy()) return false;
        try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P
                    && shouldOfferSwitchingToNextInputMethod()
                    && switchToNextInputMethod(false)) {
                return true;
            }
        } catch (RuntimeException ignored) {
        }
        try {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showInputMethodPicker();
                return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    private void pressEnter() {
        doubleSpaceController.reset();
        flushPendingFixObservation();
        if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        InputConnection connection = getCurrentInputConnection();
        if (connection == null) return;

        EditorInfo editor = getCurrentInputEditorInfo();
        if (editor != null) {
            int action = editor.imeOptions & EditorInfo.IME_MASK_ACTION;
            boolean enterPerformsAction = (editor.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0;
            if (LetterKeyboardView.shouldPerformEditorAction(editor.imeOptions)) {
                connection.performEditorAction(action);
                return;
            }
            boolean newline = !enterPerformsAction || action == EditorInfo.IME_ACTION_NONE
                    || action == EditorInfo.IME_ACTION_UNSPECIFIED;
            if (newline && (editor.inputType & InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT
                    && (editor.inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0) {
                connection.commitText("\n", 1);
                return;
            }
        }
        // Leave other Enter behavior to the editor, including raw key input.
        // The IME helper marks the event as soft input and keeps touch mode.
        sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER);
    }

    private void deleteBackward() {
        doubleSpaceController.reset();
        if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL));
            ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL));
        }
    }

    static int computeAbsoluteCollapsedCursor(int startOffset, int selStart, int selEnd) {
        return DeleteSlideController.computeAbsoluteCollapsedCursor(startOffset, selStart, selEnd);
    }

    private void onDeleteSlideSelect(int wordCount) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || wordCount <= 0) return;
        if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
        deleteSlide.onSelect(ic, dictationSession.getInputSession(), wordCount);
    }

    private void onDeleteSlideCommit(int wordCount) {
        deleteSlide.onCommit(getCurrentInputConnection(), dictationSession.getInputSession(), () -> {
            cancelBatchPostProcessingOnManualEdit();
            clearRecoveryAndRetryOnEdit();
        });
    }

    private void onDeleteSlideCancel() {
        deleteSlide.onCancel(getCurrentInputConnection(), dictationSession.getInputSession());
    }

    private void resetDeleteSlideState() {
        deleteSlide.reset();
    }

    /**
     * Holds FLAG_KEEP_SCREEN_ON on the IME window during active recording, recognition,
     * or post-processing (requires no permission) so screen timeout never kills dictation.
     */
    private void syncKeepScreenOn() {
        boolean keepOn = dictationSession.shouldKeepScreenOn();
        if (inputView != null) {
            inputView.setKeepScreenOn(keepOn);
        }
        android.app.Dialog dlg = getWindow();
        if (dlg == null || dlg.getWindow() == null) return;
        android.view.Window win = dlg.getWindow();
        int flag = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        boolean currentlyOn = (win.getAttributes().flags & flag) != 0;
        if (currentlyOn == keepOn) return;
        if (keepOn) {
            win.addFlags(flag);
        } else {
            win.clearFlags(flag);
        }
    }

    private AppStyleRules.Rule effectiveAppRule() {
        return styleRouter.effectiveRule(isPasswordEditor(getCurrentInputEditorInfo()));
    }

    private boolean effectiveProcessingEnabled() {
        return styleRouter.effectiveProcessingEnabled(
                isPasswordEditor(getCurrentInputEditorInfo()),
                PostProcessingSettings.isEnabled(this));
    }

    private int effectiveStyleIndex() {
        return styleRouter.effectiveStyleIndex(
                isPasswordEditor(getCurrentInputEditorInfo()),
                VariantStore.getSelected(this));
    }

    static boolean isPasswordEditor(EditorInfo info) {
        return EditorTarget.isPasswordEditor(info);
    }

    static boolean isNoPersonalizedLearning(EditorInfo info) {
        return EditorTarget.isNoPersonalizedLearning(info);
    }

    static boolean isDictationLearningAllowed(EditorInfo info) {
        return EditorTarget.isDictationLearningAllowed(info);
    }

    private void flushPendingFixObservation() {
        fixObservation.flush(this, getCurrentInputConnection(), getCurrentInputEditorInfo(),
                dictationSession.getInputSession());
    }

    private void clearPendingFixObservation() {
        fixObservation.clear();
    }

    private void insertSpace() {
        if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        commitTypedText(" ");
    }

    private static boolean isClipboardAllowed(EditorInfo info) {
        return info != null && !isPasswordEditor(info) && !isNoPersonalizedLearning(info);
    }

    private void commitTypedText(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || text == null) return;
        int currentSession = dictationSession.getInputSession();
        if (" ".equals(text)) {
            EditorInfo info = getCurrentInputEditorInfo();
            boolean isPassword = isPasswordEditor(info);
            boolean enabled = ImeKeyboardPrefs.isDoubleSpacePeriodEnabled(this);
            long now = SystemClock.uptimeMillis();
            int[] sel = ImeDeleteSlideSession.readAbsoluteSelection(ic);
            CharSequence before = (enabled && !isPassword && sel != null && sel[0] == sel[1])
                    ? ic.getTextBeforeCursor(256, 0) : null;
            if (doubleSpaceController.shouldConvertSecondSpace(
                    now, currentSession, sel, before, enabled, isPassword)) {
                boolean converted = false;
                ic.beginBatchEdit();
                try {
                    if (ic.deleteSurroundingText(1, 0)) {
                        converted = ic.commitText(". ", 1);
                        if (!converted) {
                            ic.commitText(" ", 1);
                        }
                    }
                } finally {
                    ic.endBatchEdit();
                }
                if (converted) {
                    if (lettersOpen && letterKeyboard != null) {
                        refreshLetterCase(info);
                    }
                    return;
                }
            }
            boolean committed = ic.commitText(" ", 1);
            if (committed && enabled && !isPassword && sel != null && sel[0] >= 0 && sel[0] == sel[1]) {
                doubleSpaceController.armFirstSpace(now, currentSession, sel[0] + 1);
            } else {
                doubleSpaceController.reset();
            }
            return;
        }
        doubleSpaceController.onNonSpaceInput();
        ic.commitText(text, 1);
    }

    private void openToolsSheet(View opener, boolean openEditTab) {
        if (sheetController == null) return;
        if (styleController != null) styleController.closeSilently();
        if (translationPanel != null) translationPanel.closeSilently();
        showEmojiRow(false);
        editActionExecutor.resetSelectionAnchor();
        sheetController.showToolsSheet(
                opener,
                isClipboardAllowed(getCurrentInputEditorInfo()),
                openEditTab,
                clipboardStore,
                dictationSession.getInputSession());
        syncBackInvokedCallback();
    }

    private void pasteTextIntoEditor(String text, int expectedSession) {
        if (text == null || text.isEmpty()) return;
        if (expectedSession != dictationSession.getInputSession()
                || !dictationSession.isInputActive()) return;
        if (!isClipboardAllowed(getCurrentInputEditorInfo())) return;
        if (clipboardStore == null || !clipboardStore.containsActive(text)) {
            if (sheetController != null) sheetController.refreshToolsSheetIfOpen();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
        doubleSpaceController.onNonSpaceInput();
        cancelBatchPostProcessingOnManualEdit();
        clearRecoveryAndRetryOnEdit();
        ic.commitText(text, 1);
    }

    private void handleEditorEditAction(ImeSheetController.EditAction action,
                                        boolean selecting,
                                        int expectedSession) {
        editActionExecutor.execute(action, selecting, expectedSession, editActionHost);
    }

    private void cancelVoiceBackspaceGesture(boolean restoreSelection) {
        if (voiceBackspaceController != null) {
            voiceBackspaceController.cancel(restoreSelection);
        }
    }

    private void resetVoiceBackspaceVisual() {
        if (voiceBackspaceController != null) {
            voiceBackspaceController.resetVisual();
        }
    }

    private void moveCursorBy(int steps) {
        doubleSpaceController.reset();
        if (dictationSession.isStreamingActive()) dictationSession.cancelStreaming(true);
        if (lettersOpen) {
            if (!canEditLetters()) return;
            cancelBatchPostProcessingOnManualEdit();
        } else if (!dictationSession.isInputActive() || getCurrentInputConnection() == null) {
            return;
        }
        int key = steps < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        for (int i = 0; i < Math.abs(steps); i++) sendDownUpKeyEvents(key);
    }

    private boolean captureBusy() {
        return dictationSession.isCaptureBusy();
    }

    private boolean isBottomBarLocked() {
        return dictationSession.isBottomBarLocked();
    }

    private boolean recordingOrRecognizing() {
        return dictationSession.isRecordingOrRecognizing();
    }

    private boolean canEditLetters() {
        return lettersOpen && dictationSession.isInputActive()
                && !recordingOrRecognizing() && getCurrentInputConnection() != null;
    }

    private void setLettersOpen(boolean open) {
        if (open == lettersOpen || recordingOrRecognizing() || letterKeyboard == null) return;
        if (open) {
            closeOverlayPanelsSilently();
            showEmojiRow(false);
            refreshLetterCase(getCurrentInputEditorInfo());
        } else {
            letterKeyboard.leavePanel();
        }
        lettersOpen = open;
        applyKeyboardMode();
        updateUiState();
        syncBackInvokedCallback();
    }

    private void refreshLetterCase(EditorInfo editor) {
        InputConnection connection = getCurrentInputConnection();
        int flags = editor == null ? 0 : letterCapsFlags(editor.inputType);
        letterKeyboard.setUppercase(flags != 0 && connection != null
                && connection.getCursorCapsMode(flags) != 0);
    }

    static int letterCapsFlags(int inputType) {
        if ((inputType & InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return 0;
        int flags = inputType & (InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
                | InputType.TYPE_TEXT_FLAG_CAP_WORDS | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        switch (inputType & InputType.TYPE_MASK_VARIATION) {
            case InputType.TYPE_TEXT_VARIATION_PASSWORD:
            case InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD:
            case InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD:
            case InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS:
            case InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS:
            case InputType.TYPE_TEXT_VARIATION_URI:
                return 0;
            case InputType.TYPE_TEXT_VARIATION_NORMAL:
            case InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE:
            case InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE:
            case InputType.TYPE_TEXT_VARIATION_EMAIL_SUBJECT:
                return flags == 0 ? InputType.TYPE_TEXT_FLAG_CAP_SENTENCES : flags;
            default:
                return flags;
        }
    }

    private void applyKeyboardMode() {
        if (dictationPanel != null) {
            dictationPanel.setVisibility((!lettersOpen && !numericOpen) ? View.VISIBLE : View.GONE);
        }
        if (letterKeyboard != null) {
            letterKeyboard.setVisibility((lettersOpen && !numericOpen) ? View.VISIBLE : View.GONE);
        }
        if (numericKeyboard != null) {
            numericKeyboard.setVisibility(numericOpen ? View.VISIBLE : View.GONE);
        }
    }

    private void applyAutoSurfaceForEditor(EditorInfo info, boolean restarting) {
        if (recordingOrRecognizing()) return;
        if (!restarting) {
            numericDismissedInSession = false;
            returnToLettersAfterTools = false;
        }
        int surface = info == null
                ? ImeKeyboardPrefs.SURFACE_DEFAULT
                : ImeKeyboardPrefs.resolveSurfaceForInputType(info.inputType);
        if ((surface == ImeKeyboardPrefs.SURFACE_NUMBER_NUMPAD
                || surface == ImeKeyboardPrefs.SURFACE_PHONE_NUMPAD)
                && !numericDismissedInSession && numericKeyboard != null) {
            closeOverlayPanelsSilently();
            showEmojiRow(false);
            numericKeyboard.setMode(surface == ImeKeyboardPrefs.SURFACE_PHONE_NUMPAD
                    ? NumericKeyboardView.MODE_PHONE
                    : NumericKeyboardView.MODE_NUMBER);
            numericOpen = true;
            applyKeyboardMode();
        } else if (surface == ImeKeyboardPrefs.SURFACE_LETTERS && letterKeyboard != null) {
            closeOverlayPanelsSilently();
            showEmojiRow(false);
            numericOpen = false;
            lettersOpen = true;
            applyKeyboardMode();
        } else if (numericOpen) {
            numericOpen = false;
            applyKeyboardMode();
        }
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        dictationSession.onWindowShown(lettersOpen || numericOpen);
    }

    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        stopKeyRepeats();
        if (letterKeyboard != null) letterKeyboard.leavePanel();
        if (numericKeyboard != null) numericKeyboard.cancelGestures();
        resetVoiceBackspaceVisual();
        showEmojiRow(false);
        if (!dictationSession.isInRotationGrace()) {
            clearSessionStyleOverride();
        }
        resetDeleteSlideState();
        dictationSession.onWindowHidden();
        syncBackInvokedCallback();
        syncKeepScreenOn();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        if (!restarting) {
            clearPendingFixObservation();
        }
        super.onStartInput(attribute, restarting);
        String pkg = (attribute != null && attribute.packageName != null)
                ? attribute.packageName : "";
        boolean inRotation = dictationSession.isInRotationGrace();
        boolean isEditor = ImeDictationSession.isTextEditor(attribute);
        styleRouter.onEditorStarted(
                pkg, attribute, isEditor, inRotation, restarting,
                AppStyleRules.findForPackage(this, pkg));
        if (clipboardStore != null && isEditor) {
            clipboardStore.setCaptureBlocked(!isClipboardAllowed(attribute));
        }
        // Reset DeleteSlide state before cancelling panel gestures so onStartInput() can never
        // restore an old editor's cursor coordinates through the new InputConnection.
        resetDeleteSlideState();
        if (letterKeyboard != null) {
            letterKeyboard.setEditorPrivacy(
                    isPasswordEditor(attribute), isNoPersonalizedLearning(attribute));
            if (restarting) {
                if (letterKeyboard.closeEmojiIfOpen()) {
                    syncBackInvokedCallback();
                }
                letterKeyboard.cancelGestures();
            } else {
                letterKeyboard.leavePanel();
            }
        }
        if (numericKeyboard != null) {
            numericKeyboard.cancelGestures();
        }
        cancelVoiceBackspaceGesture(false);
        doubleSpaceController.reset();
        editActionExecutor.resetSelectionAnchor();
        if (translationPanel != null) translationPanel.close();
        showEmojiRow(false);

        if ((!restarting || !isClipboardAllowed(attribute))
                && sheetController != null
                && sheetController.getActiveKind() == ImeSheetController.SheetKind.TOOLS) {
            returnToLettersAfterTools = false;
            sheetController.closeSilently();
            if (mainPanel != null) mainPanel.setVisibility(View.VISIBLE);
            syncBackInvokedCallback();
        }

        ImeDictationSession.StartInputResult startResult = dictationSession.onStartInput(attribute, restarting);
        if (startResult.sessionAfter != startResult.sessionBefore
                && sheetController != null
                && sheetController.getActiveKind() == ImeSheetController.SheetKind.TOOLS) {
            returnToLettersAfterTools = false;
            sheetController.closeSilently();
            if (mainPanel != null) mainPanel.setVisibility(View.VISIBLE);
            syncBackInvokedCallback();
        }
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        dictationSession.onStartInputViewBegin(info);
        Haptics.refresh(this);
        styleRouter.setActiveAppRule(AppStyleRules.findForPackage(this, styleRouter.currentEditorPackage()));
        // Rebuild the keyboard if the theme preference changed while this
        // (long-lived) keyboard service stayed alive, so it matches the app
        // setting.
        if (inputView != null
                && ThemePrefs.isNight(ThemePrefs.wrapForNight(this, ThemePrefs.getMode(this))) != viewIsNight) {
            View rebuilt = onCreateInputView();
            setInputView(rebuilt);
            // The window already dispatched its insets to the old view; ask
            // for a new pass so the replacement gets its navigation-bar
            // padding (otherwise the bottom key row is cut off).
            rebuilt.requestApplyInsets();
        }
        if (clipboardStore != null && dictationSession.isInputActive()) {
            clipboardStore.setCaptureBlocked(!isClipboardAllowed(info));
        }
        if (letterKeyboard != null) {
            letterKeyboard.setEditorPrivacy(
                    isPasswordEditor(info), isNoPersonalizedLearning(info));
            letterKeyboard.refreshPrefs();
        }
        applyAutoSurfaceForEditor(info, restarting);
        if (lettersOpen && !numericOpen && letterKeyboard != null) refreshLetterCase(info);
        updateEnterButtonForEditor(info);
        // Settings can change while the keyboard and its views stay alive.
        updateUiState();
        if (styleController != null && styleController.isOpen()) {
            styleController.refresh(effectiveProcessingEnabled(), effectiveStyleIndex());
        }
        dictationSession.onStartInputViewReady();
    }

    @Override
    public void onFinishInput() {
        dictationSession.onFinishInput();
        super.onFinishInput();
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        cancelVoiceBackspaceGesture(true);
        editActionExecutor.resetSelectionAnchor();
        if (voiceSpaceController != null) voiceSpaceController.cancelGesture(spaceButton);
        if (letterKeyboard != null) letterKeyboard.leavePanel();
        if (numericKeyboard != null) numericKeyboard.cancelGestures();
        if (translationPanel != null) translationPanel.closeSilently();
        if (styleController != null) styleController.closeSilently();
        if (sheetController != null && sheetController.isOpen()
                && sheetController.getActiveKind() != ImeSheetController.SheetKind.DEFERRED) {
            returnToLettersAfterTools = false;
            sheetController.closeSilently();
            syncBackInvokedCallback();
        }
        if (mainPanel != null && (sheetController == null || !sheetController.isOpen())) {
            mainPanel.setVisibility(View.VISIBLE);
        }
        dictationSession.onFinishInputView(finishingInput);
        super.onFinishInputView(finishingInput);
    }

    private void stopKeyRepeats() {
        if (voiceBackspaceController != null) {
            voiceBackspaceController.stopTimers();
        }
    }

    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd,
                                  int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd);
        boolean selectionChanged = oldSelStart != newSelStart || oldSelEnd != newSelEnd;
        if (lettersOpen && dictationSession.isInputActive() && letterKeyboard != null && selectionChanged) {
            refreshLetterCase(getCurrentInputEditorInfo());
        }
        boolean suppressedByDeleteSlide = selectionChanged
                && !dictationSession.isRecording() && !dictationSession.isAwaitingTranscript()
                && deleteSlide.shouldSuppressSelectionUpdate(
                        dictationSession.getInputSession(), newSelStart, newSelEnd);
        dictationSession.onUpdateSelection(
                oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd, suppressedByDeleteSlide);
    }

    private void updateRecordButtonUI(boolean recording, boolean wasRecording) {
        if (styleController != null) styleController.setProcessingLocked(recording);
        // Keep the screen awake while recording so it never sleeps mid-capture
        // and cuts the recording short. Cleared automatically once we stop.
        if (inputView != null) {
            inputView.setKeepScreenOn(recording);
        }
        Handler h = mainHandler;
        if (h != null) h.removeCallbacks(recordingTick);
        if (recording) {
            if (!wasRecording) recordingStartedAt = SystemClock.elapsedRealtime();
            if (styleController != null && styleController.isOpen()) styleController.close();
            if (waveform != null) waveform.reset();
            getMainHandler().postDelayed(recordingTick, 1000);
        } else {
            recordingStartedAt = 0;
            if (waveform != null) waveform.reset();
        }
        updateUiState();
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /** Opens the app with a request to ask for the microphone permission. */
    private void openAppForMicPermission() {
        android.content.Intent intent = new android.content.Intent(this, HomeActivity.class);
        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra(HomeActivity.EXTRA_REQUEST_MIC, true);
        startActivity(intent);
    }

    /**
     * Reads a colour through the keyboard's own context. The service follows
     * the system configuration, while the keyboard is inflated with the user's
     * theme choice. Reading a raw colour from the service would take the night
     * value on a dark phone even when the keyboard is set to light, and paint
     * the state icons lime on a light panel.
     */
    private int uiColor(int resId) {
        return (inputView != null ? inputView.getContext() : this).getColor(resId);
    }

    /**
     * Synchronizes the action pad, mirrored bar waveform, and voice capsule
     * ambient tint to one unified state palette. A notice never repaints the
     * pad, so the microphone stays one tap away after transient errors.
     */
    private void updateRecordVisual() {
        if (recordContainer == null || micIcon == null) return;
        String lastStatus = dictationSession.getLastStatus();
        boolean isRecording = dictationSession.isRecording();
        boolean awaitingTranscript = dictationSession.isAwaitingTranscript();
        boolean recordPendingLoad = dictationSession.isRecordPendingLoad();
        boolean postProcActive = dictationSession.isPostProcessingActive();
        PostProcessor.Config dictationConfig = dictationSession.getDictationConfig();
        boolean modelLoading = !StreamingSettings.enabled(this)
                && lastStatus != null
                && lastStatus.startsWith("Loading");
        boolean backgroundPrep = modelLoading && !recordPendingLoad
                && !isRecording && !awaitingTranscript && !postProcActive;
        WaveformView.WaveState waveState;
        if (isRecording) {
            waveState = WaveformView.WaveState.RECORDING;
        } else if (postProcActive) {
            waveState = WaveformView.WaveState.POST_PROCESSING;
        } else if (awaitingTranscript) {
            waveState = WaveformView.WaveState.TRANSCRIBING;
        } else if (modelLoading || recordPendingLoad) {
            waveState = WaveformView.WaveState.LOADING;
        } else {
            waveState = WaveformView.WaveState.IDLE;
        }
        if (preheatLabel != null) {
            preheatLabel.setVisibility(backgroundPrep ? View.VISIBLE : View.GONE);
            recordContainer.setVisibility(backgroundPrep ? View.GONE : View.VISIBLE);
        }
        boolean micGranted = hasMicPermission();
        boolean isTranslating = postProcActive && dictationConfig != null
                && dictationConfig.targetLanguage != null && !dictationConfig.targetLanguage.isEmpty();
        recordContainer.setTranslating(isTranslating);
        recordContainer.setContentDescription(getString(
                isRecording ? R.string.ime_tap_to_stop
                        : micGranted ? R.string.ime_tap_to_record
                        : R.string.ime_need_mic));
        recordContainer.setPadState(waveState, micGranted, micIcon);
        if (waveform != null) {
            waveform.setWaveState(waveState);
        }
    }

    @Override
    public void onDestroy() {
        if (clipboardStore != null) {
            clipboardStore.stopListening();
        }
        stopKeyRepeats();
        dictationSession.onDestroyBeforeCleanup();
        super.onDestroy();
        dictationSession.onDestroyAfterSuperBeforeNativeCleanup();
        cleanupNative(this);
        dictationSession.onDestroyAfterNativeCleanup();
        if (mainHandler != null) mainHandler.removeCallbacksAndMessages(null);
    }

    // Native methods
    private native void initNative(RustInputMethodService service, boolean preloadOffline);
    private native void cleanupNative(RustInputMethodService self);
    // The dictation number is echoed back with the transcript so a late
    // result from an aborted dictation can never be used for a newer one.
    private native void startRecording(int captureId);
    private native void stopRecording();
    private native void cancelRecording();
    private native void startStreaming(int captureId, String modelDirectory, String runtimePath);
    private static native void releaseStreamingModel();

    static void dropStreamingModel() {
        try {
            releaseStreamingModel();
        } catch (UnsatisfiedLinkError e) {
            Log.w(TAG, "Native library unavailable", e);
        }
    }

    public void onStreamingResult(String text, int captureId, boolean finished, boolean failed) {
        dictationSession.onStreamingResult(text, captureId, finished, failed);
    }

    // Called from Rust for process-wide model lifecycle events ("Loading...", "Ready", "Error...").
    // Capture-specific errors and state transitions arrive via onCaptureStatus(captureId, ...).
    public void onStatusUpdate(String status) {
        dictationSession.onStatusUpdate(status);
    }

    /**
     * Typed capture-scoped status callback from {@code src/voice_session.rs}.
     * Always validated against {@code captureId} so late status or error events
     * from an earlier dictation never clear audio focus or UI of a newer one.
     */
    public void onCaptureStatus(int captureId, int statusCode, String detail) {
        dictationSession.onCaptureStatus(captureId, statusCode, detail);
    }

    private void updateUiState() {
        syncKeepScreenOn();
        if (statusView == null) return;
        updateStatusRow();
        updateRecordVisual();

        boolean isRecording = dictationSession.isRecording();
        boolean locked = isBottomBarLocked();
        boolean postProcActive = dictationSession.isPostProcessingActive();
        boolean busy = dictationSession.isRecordPendingLoad()
                || dictationSession.isAwaitingTranscript()
                || postProcActive;
        PostProcessor.Config dictationConfig = dictationSession.getDictationConfig();
        if (locked) {
            cancelVoiceBackspaceGesture(true);
            if (voiceSpaceController != null) voiceSpaceController.cancelGesture(spaceButton);
        }
        if (translationPanel != null) {
            translationPanel.update((isRecording || busy) && dictationConfig != null
                    ? dictationConfig.targetLanguage : null, effectiveProcessingEnabled());
        }
        if (styleController != null) {
            styleController.setProcessingLocked(isRecording || busy);
        }
        if (emojiToggle != null) {
            boolean available = !locked && !postProcActive;
            if (!available) showEmojiRow(false);
            emojiToggle.setEnabled(available);
            emojiToggle.setAlpha(available ? 1f : 0.48f);
        }
        if (switchKeyboardButton != null) {
            boolean allowLetters = !locked;
            switchKeyboardButton.setEnabled(allowLetters);
            switchKeyboardButton.setAlpha(allowLetters ? 1f : 0.48f);
            switchKeyboardButton.setBackgroundResource(allowLetters
                    ? R.drawable.bg_ime_key_accent : R.drawable.bg_ime_key);
            switchKeyboardButton.setImageTintList(ColorStateList.valueOf(uiColor(
                    allowLetters ? R.color.ime_on_accent : R.color.ime_text_secondary)));
        }
        if (spaceButton != null) {
            spaceButton.setEnabled(!locked);
            spaceButton.setAlpha(locked ? 0.48f : 1f);
            spaceButton.invalidate();
        }
        if (backspaceButton != null) {
            backspaceButton.setEnabled(!locked);
            backspaceButton.setAlpha(locked ? 0.48f : 1f);
        }
        if (enterButton != null) {
            enterButton.setEnabled(!locked);
            enterButton.setAlpha(locked ? 0.48f : 1f);
        }
        if (toolsButton != null) {
            boolean showTools = !busy && !isRecording && actionKind == ACTION_NONE;
            toolsButton.setVisibility(showTools ? View.VISIBLE : View.GONE);
            toolsButton.setEnabled(showTools);
        }
        if (recordContainer != null) {
            recordContainer.setEnabled(!busy);
        }
    }

    private void updateStatusRow() {
        if (statusView == null || styleChipView == null) return;
        boolean enabled = effectiveProcessingEnabled();
        boolean isRecording = dictationSession.isRecording();
        boolean postProcActive = dictationSession.isPostProcessingActive();
        boolean busy = dictationSession.isRecordPendingLoad()
                || isRecording
                || dictationSession.isAwaitingTranscript()
                || postProcActive;
        boolean serverVisual = enabled || postProcActive;

        CharSequence chip = VariantStore.shortLabel(this, effectiveStyleIndex());
        styleChipView.setText(chip);

        int styleFg = uiColor(serverVisual ? R.color.ime_selected : R.color.ime_text_secondary);
        styleChipView.setTextColor(styleFg);
        if (statusChevron != null) {
            statusChevron.setVisibility(View.VISIBLE);
            statusChevron.setImageTintList(ColorStateList.valueOf(styleFg));
        }
        if (statusGroup != null) {
            GradientDrawable styleBg = new GradientDrawable();
            styleBg.setCornerRadius(dp(11));
            styleBg.setColor(serverVisual ? uiColor(R.color.ime_key_action_fill) : Color.TRANSPARENT);
            GradientDrawable mask = new GradientDrawable();
            mask.setCornerRadius(dp(11));
            mask.setColor(Color.WHITE);
            statusGroup.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(uiColor(R.color.ime_pressed)),
                    serverVisual ? styleBg : null, mask));
            statusGroup.setClickable(!busy);
            statusGroup.setEnabled(!busy);
            statusGroup.setAlpha(busy ? 0.72f : 1f);
            statusGroup.setContentDescription(chipDescription());
        }

        if (netButton != null) {
            netButton.setImageResource(serverVisual ? R.drawable.vf_cloud : R.drawable.vf_local);
            netButton.setImageTintList(ColorStateList.valueOf(uiColor(R.color.ime_selected)));
            GradientDrawable netBg = new GradientDrawable();
            netBg.setCornerRadius(dp(11));
            netBg.setColor(uiColor(R.color.ime_key_action_fill));
            netButton.setBackground(new RippleDrawable(
                    ColorStateList.valueOf(uiColor(R.color.ime_pressed)), netBg, null));
            netButton.setContentDescription(getString(
                    serverVisual ? R.string.ime_mode_server_short : R.string.ime_mode_local_only));
            netButton.setEnabled(!busy);
            netButton.setClickable(!busy);
            netButton.setAlpha(busy ? 0.72f : 1f);
        }

        int noticeKind = dictationSession.getNoticeKind();
        String noticeText = dictationSession.getNoticeText();
        // Right side: Timer (recording) or brief "Готово" (confirmed insert) + Cancel (busy) or Settings (idle)
        if (isRecording) {
            long elapsed = Math.max(0, SystemClock.elapsedRealtime() - recordingStartedAt) / 1000;
            String timeText = String.format(Locale.getDefault(), "%d:%02d", elapsed / 60, elapsed % 60);
            if (stateGroup != null) {
                stateGroup.setVisibility(View.VISIBLE);
                stateGroup.setContentDescription(getString(R.string.ime_status_recording, timeText));
            }
            if (timerDotView != null) timerDotView.setVisibility(View.VISIBLE);
            if (statusIcon != null) statusIcon.setVisibility(View.GONE);
            boolean micSilenced = dictationSession.isMicSilenced();
            statusView.setText(micSilenced
                    ? getString(R.string.ime_err_mic_busy_title) : timeText);
            statusView.setTextColor(uiColor(micSilenced
                    ? R.color.ime_warning : R.color.ime_text));
            statusView.setVisibility(View.VISIBLE);
        } else if (noticeKind == ImeDictationSession.NOTICE_SUCCESS && !busy) {
            if (stateGroup != null) {
                stateGroup.setVisibility(View.VISIBLE);
                stateGroup.setContentDescription(getString(R.string.ime_done));
            }
            if (timerDotView != null) timerDotView.setVisibility(View.GONE);
            if (statusIcon != null) {
                statusIcon.setVisibility(View.VISIBLE);
                statusIcon.setImageResource(R.drawable.vf_check);
                statusIcon.setImageTintList(ColorStateList.valueOf(uiColor(R.color.ime_selected)));
            }
            statusView.setText(R.string.ime_done_short);
            statusView.setTextColor(uiColor(R.color.ime_selected));
            statusView.setVisibility(View.VISIBLE);
        } else if (noticeKind == ImeDictationSession.NOTICE_ERROR && !busy
                && noticeText != null && !noticeText.isEmpty()) {
            if (stateGroup != null) {
                stateGroup.setVisibility(View.VISIBLE);
                stateGroup.setContentDescription(noticeText);
            }
            if (timerDotView != null) timerDotView.setVisibility(View.GONE);
            if (statusIcon != null) {
                statusIcon.setVisibility(View.VISIBLE);
                statusIcon.setImageResource(R.drawable.vf_warn);
                statusIcon.setImageTintList(ColorStateList.valueOf(uiColor(R.color.ime_warning)));
            }
            statusView.setText(noticeText);
            statusView.setTextColor(uiColor(R.color.ime_warning));
            statusView.setVisibility(View.VISIBLE);
        } else {
            if (stateGroup != null) stateGroup.setVisibility(View.GONE);
            if (timerDotView != null) timerDotView.setVisibility(View.GONE);
            if (statusIcon != null) statusIcon.setVisibility(View.GONE);
        }

        actionKind = busy ? ACTION_CANCEL : ACTION_NONE;
        if (actionButton != null) {
            actionButton.setVisibility(busy ? View.VISIBLE : View.GONE);
        }
        if (settingsButton != null) {
            settingsButton.setVisibility(busy ? View.GONE : View.VISIBLE);
        }

        // Sync letter keyboard bottom-left mode key WITHOUT ever covering digits.
        if (letterKeyboard != null) {
            if (postProcActive) {
                letterKeyboard.setVoiceKeyMode(LetterKeyboardView.MODE_PROCESSING);
            } else if (dictationSession.hasFieldRetryRecovery()) {
                letterKeyboard.setVoiceKeyMode(LetterKeyboardView.MODE_RECOVERY);
            } else {
                letterKeyboard.setVoiceKeyMode(LetterKeyboardView.MODE_NORMAL);
            }
        }
    }

    private void presentIssueSheetOrLetterState(ImeSheetController.SheetKind kind, String customReason) {
        updateUiState();
        if (lettersOpen) {
            if ((kind == ImeSheetController.SheetKind.ERROR || kind == ImeSheetController.SheetKind.FAILED)
                    && dictationSession.isRetryAvailable() && letterKeyboard != null) {
                letterKeyboard.setVoiceKeyMode(LetterKeyboardView.MODE_RECOVERY);
                letterKeyboard.announceForAccessibility(getString(
                        kind == ImeSheetController.SheetKind.FAILED
                                ? R.string.ime_err_translate_title : R.string.ime_err_server_title)
                        + ". " + getString(R.string.ime_open_recovery_options));
                return;
            }
            // Non-retry issues while on letters stay quiet until user switches back to voice.
            return;
        }
        if (sheetController != null) {
            closeOverlayPanelsSilently();
            showEmojiRow(false);
            sheetController.showIssueSheet(kind, null, customReason);
            syncBackInvokedCallback();
        }
    }

    /** TalkBack wording for the chip; the chip itself shows number and icon. */
    private String chipDescription() {
        int index = effectiveStyleIndex();
        return getString(R.string.variant_title, index + 1)
                + ", " + VariantStore.getName(this, index)
                + ", " + getString(R.string.ime_style_title);
    }

    // Called from Rust with the dictation number its capture was started with.
    public void onTextTranscribed(String text, int captureId) {
        dictationSession.onTextTranscribed(text, captureId);
    }

    /**
     * Called from Rust when a stopped capture produced no text (empty audio,
     * model failure, inference error). Only the capture that is still awaited
     * may clear the waiting state, so a late notice from an aborted dictation
     * cannot unblock the button of a newer one.
     */
    public void onTranscriptionFinished(int captureId) {
        dictationSession.onTranscriptionFinished(captureId);
    }

    /**
     * Called from Rust when microphone open/start or stream fails for a
     * specific capture. Ignores stale errors from earlier dictations so they
     * never steal audio focus or show an error over a newer recording.
     */
    public void onCaptureError(int captureId) {
        dictationSession.onCaptureError(captureId);
    }

    public void onAudioLevel(float level) {
        if (mainHandler == null) return;
        dictationSession.onAudioLevel(level);
    }
}
