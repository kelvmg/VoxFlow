package dev.voxflow.app;

import android.inputmethodservice.InputMethodService;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewConfiguration;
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
import android.view.MotionEvent;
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
    private DictationRangeGuard committedGuard;
    private boolean recordPendingLoad = false;
    private EditorTarget pendingLoadTarget = null;
    private int pendingLoadSession = -1;
    private String lastErrorReason = null;
    // Night flag the current input view was inflated with, so it can be rebuilt
    // if the theme preference changes while this process stays alive.
    private boolean viewIsNight = false;
    private Handler mainHandler;
    private boolean isRecording = false;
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
    private String lastStatus = "Initializing...";

    private static final int ACTION_NONE = 0;
    private static final int ACTION_CANCEL = 1;
    private static final int ACTION_RETRY = 2;
    private int actionKind = ACTION_NONE;

    private static final int NOTICE_NONE = 0;
    private static final int NOTICE_INFO = 1;
    private static final int NOTICE_SUCCESS = 2;
    private static final int NOTICE_ERROR = 3;
    private int noticeKind = NOTICE_NONE;
    private String noticeText;
    private static final long SUCCESS_NOTICE_MS = 2000;
    private String committedText;
    private static final int RETRY_NONE = 0;
    private static final int RETRY_PROCESSING = 1;
    private static final int RETRY_TRANSLATION = 2;
    private boolean retryAvailable = false;
    private int retryKind = RETRY_NONE;
    private String retryRaw;
    private PostProcessor.Config retryConfig;
    private StreamingComposition.CommittedText retryStreamingText;
    private EditorTarget retryTarget;
    private int retrySession = -1;
    private static final int RECOVERY_NONE = 0;
    private static final int RECOVERY_RAW_IN_FIELD = 1;
    private static final int RECOVERY_STYLED_IN_FIELD = 2;
    private static final int RECOVERY_FIELD_CHANGED = 3;
    private static final int RECOVERY_DEFERRED = 4;
    private int recoveryKind = RECOVERY_NONE;
    private long recordingStartedAt = 0;
    private final Runnable recordingTick = new Runnable() {
        @Override
        public void run() {
            if (!isRecording) return;
            updateStatusRow();
            mainHandler.postDelayed(this, 1000);
        }
    };
    // Key repeat settings
    private static final long REPEAT_INITIAL_DELAY = 400; // ms before repeat starts
    private static final long REPEAT_INTERVAL = 50; // ms between repeats
    private Runnable backspaceRepeatRunnable;
    private Runnable voiceBackspaceHoldRunnable;
    private boolean voiceDelRepeatFired = false;
    private int voiceDelLastWords = 0;
    private boolean voiceDelSlideActive = false;
    private boolean voiceDelAborted = false;
    private int voiceDelSession = -1;
    private int editSelectionAnchor = -1;
    private int editSelectionSession = -1;
    private final AudioFocusPauser audioPauser = new AudioFocusPauser();
    private final MicSilenceMonitor micSilenceMonitor = new MicSilenceMonitor();
    private boolean pauseAudioActive = false;
    private boolean postProcessingInPlace = false;
    // Whether an editor is currently focused/started for input. Tracked via
    // onStartInput/onFinishInput because getCurrentInputConnection() returns a
    // non-null no-op connection when nothing is focused, so commitText would be
    // silently dropped.
    private boolean inputActive = false;
    // Whether the keyboard window is currently on screen. Some frameworks
    // (notably OEM builds) call onWindowShown again for events that don't
    // follow an onWindowHidden, e.g. tapping the text area to move the
    // cursor while the keyboard stays visible. Auto-record must only fire on
    // a genuine hidden -> shown transition, or a cursor tap starts a
    // recording the user never asked for.
    private boolean windowVisible = false;
    private Object backInvokedCallback;
    private boolean backCallbackRegistered = false;
    private final ImeDeleteSlideSession deleteSlide = new ImeDeleteSlideSession();
    // Transcribed text waiting to be committed because no editor was focused
    // when transcription finished. Flushed from onStartInputView once the
    // *same* field is focused again so text is never lost or misrouted.
    private ImeDeferredCommit pendingCommit = null;

    // One dictation = one sequence number. Cancelling, hiding with
    // "stop on hide", or starting a new recording increments it, which makes
    // every late recognition or post-processing result stale and unusable.
    private int dictationSeq = 0;
    /** Sticky flag: once a dictation starts in or enters a password field, never send it to a server or apply/learn fixes. */
    private boolean dictationSensitive = false;
    /** Server settings and the chosen variant captured when the capture starts. */
    private PostProcessor.Config dictationConfig;
    private int pendingTranscriptSeq = -1;
    private StreamingComposition streaming;
    private android.view.autofill.AutofillId streamingFieldId;
    private Runnable nextStreamingResult;
    private static final int EDITOR_CONFIRM_INTERVAL_MS = 50;
    private static final int EDITOR_CONFIRM_ATTEMPTS = 6;
    private EditorTarget targetEditor = null;
    // Incremented on every onStartInput. When a field exposes no stable view id
    // or field name, two different fields can carry identical EditorInfo; an
    // unchanged session is then the only evidence that it is still the same
    // editor. The dictation remembers the session it started in.
    private int inputSession = 0;
    private int targetInputSession = -1;
    // Between "stop" and the final text callback, the record button must stay
    // disabled: otherwise a new recording could start and silently discard the
    // text that is about to arrive.
    private boolean awaitingTranscript = false;

    private PostProcessor.Task postProcessingTask = null;
    private boolean postProcessingActive = false;
    private StreamingComposition.CommittedText activeStreamingCommit = null;
    // Bumped when a new dictation starts, so an old "notice" cannot reset the
    // status line over the new state.
    private int noticeToken = 0;
    private int[] initialDictationSelection = null;

    // Per-app style/mode routing (AppStyleRules) and temporary per-field M2 override.
    private final ImeStyleSessionRouter styleRouter = new ImeStyleSessionRouter();

    // Local learned dictation fixes (DictationFixStore): observes manual post-dictation
    // corrections in non-password fields when user finishes editing or starts next dictation.
    private final ImeFixObservationTracker fixObservation = new ImeFixObservationTracker();

    // Rotation / foldable screen-change resilience: keeps live streaming and
    // offline dictation alive across portrait <-> landscape tilts and Z Fold
    // fold/unfold transitions without relaxing field-change protection.
    private static final long ROTATION_GRACE_MS = 2500L;
    private static final long FINISH_INPUT_RACE_MS = 180L;
    private int lastConfigOrientation = Configuration.ORIENTATION_UNDEFINED;
    private int lastConfigScreenLayout = 0;
    private int lastConfigSmallestWidthDp = 0;
    private long lastConfigChangeAtMs = 0L;
    private boolean streamingRotationHold = false;
    private String bufferedStreamingText = null;
    private int bufferedStreamingSeq = -1;
    private boolean bufferedStreamingFinal = false;
    private final Runnable rotationHoldTimeout = () -> {
        if (streaming != null && streamingRotationHold) {
            Log.d(TAG, "Rotation hold expired without returning to same field; cancelling streaming");
            cancelStreaming(false);
            return;
        }
        if (!windowVisible && isStopOnHideEnabled()
                && (isRecording || awaitingTranscript || postProcessingActive)) {
            if (isRecording || awaitingTranscript) {
                try { cancelRecording(); } catch (Throwable ignored) { }
            }
            invalidateDictation();
            updateRecordButtonUI(false);
            updateUiState();
            releaseAudioFocus();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        clipboardStore = new ImeClipboardStore(this);
        clipboardStore.startListening();
        Configuration cfg = getResources().getConfiguration();
        lastConfigOrientation = cfg.orientation;
        lastConfigScreenLayout = cfg.screenLayout;
        lastConfigSmallestWidthDp = cfg.smallestScreenWidthDp;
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
        boolean layoutChanged = newConfig != null && (
                newConfig.orientation != lastConfigOrientation
                || newConfig.screenLayout != lastConfigScreenLayout
                || newConfig.smallestScreenWidthDp != lastConfigSmallestWidthDp);
        if (layoutChanged) {
            lastConfigOrientation = newConfig.orientation;
            lastConfigScreenLayout = newConfig.screenLayout;
            lastConfigSmallestWidthDp = newConfig.smallestScreenWidthDp;
            lastConfigChangeAtMs = SystemClock.uptimeMillis();
            if (streaming != null) {
                enterStreamingRotationHold(ROTATION_GRACE_MS);
            }
        }
        super.onConfigurationChanged(newConfig);
    }

    private boolean isInRotationGrace() {
        return lastConfigChangeAtMs > 0L
                && (SystemClock.uptimeMillis() - lastConfigChangeAtMs) <= ROTATION_GRACE_MS;
    }

    private void enterStreamingRotationHold(long timeoutMs) {
        streamingRotationHold = true;
        nextStreamingResult = null;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(rotationHoldTimeout);
            mainHandler.postDelayed(rotationHoldTimeout, timeoutMs);
        }
    }

    private void clearStreamingRotationHold() {
        streamingRotationHold = false;
        if (mainHandler != null) {
            mainHandler.removeCallbacks(rotationHoldTimeout);
        }
    }

    private void clearBufferedStreaming() {
        bufferedStreamingText = null;
        bufferedStreamingSeq = -1;
        bufferedStreamingFinal = false;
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

            sheetController = new ImeSheetController(themed, dynamicSheetContainer, mainPanel,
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
                            clearRetry();
                            recoveryKind = RECOVERY_NONE;
                            if (postProcessingActive) {
                                invalidateDictation();
                            }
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
                            startCapture();
                        }
                        @Override public void onKeepExistingText() {
                            clearRetry();
                            recoveryKind = RECOVERY_NONE;
                            lastErrorReason = null;
                            sheetController.close();
                        }
                        @Override public void onRetryCurrentFailure() {
                            sheetController.close();
                            onRetryRequested();
                        }
                        @Override public void onCancelDeferredCommit() {
                            clearPendingCommit();
                            recoveryKind = RECOVERY_NONE;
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
                if (!captureBusy() && !recordPendingLoad) {
                    Haptics.keyTap(v);
                    openStylePanel(statusGroup);
                }
            });
            Haptics.attachKeyTap(netButton);
            netButton.setOnClickListener(v -> {
                if (!captureBusy() && !recordPendingLoad) {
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
                    if (captureBusy() || recordPendingLoad) return;
                    openToolsSheet(toolsButton, false);
                });
            }
            Haptics.attachKeyTap(settingsButton);
            settingsButton.setOnClickListener(v -> {
                if (!captureBusy() && !recordPendingLoad) {
                    closeOverlayPanelsSilently();
                    showEmojiRow(false);
                    sheetController.showSettingsSheet(settingsButton,
                            effectiveProcessingEnabled(), effectiveStyleIndex());
                    syncBackInvokedCallback();
                }
            });

            installTouchTargets(view);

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
                    if (captureBusy() || recordPendingLoad) return;
                    returnToLettersAfterTools = true;
                    lettersOpen = false;
                    numericOpen = false;
                    applyKeyboardMode();
                    openToolsSheet(toolsButton != null ? toolsButton : settingsButton, false);
                }
                @Override public void cancelProcessing() {
                    cancelCurrent();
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
                    if (!numericOpen || !inputActive || captureBusy() || recordPendingLoad
                            || getCurrentInputConnection() == null) return;
                    doubleSpaceController.onNonSpaceInput();
                    cancelBatchPostProcessingOnManualEdit();
                    clearRecoveryAndRetryOnEdit();
                    getCurrentInputConnection().commitText(text, 1);
                }
                @Override public void backspace() {
                    if (!numericOpen || !inputActive || captureBusy() || recordPendingLoad
                            || getCurrentInputConnection() == null) return;
                    doubleSpaceController.onNonSpaceInput();
                    cancelBatchPostProcessingOnManualEdit();
                    deleteBackward();
                }
                @Override public void enter() {
                    if (!numericOpen || !inputActive || captureBusy() || recordPendingLoad
                            || getCurrentInputConnection() == null) return;
                    doubleSpaceController.onNonSpaceInput();
                    cancelBatchPostProcessingOnManualEdit();
                    pressEnter();
                }
                @Override public void openLetters() {
                    if (!numericOpen || captureBusy() || recordPendingLoad) return;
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

            backspaceRepeatRunnable = new Runnable() {
                @Override
                public void run() {
                    if (isBottomBarLocked() || !inputActive
                            || voiceDelSession != inputSession
                            || backspaceButton == null || !backspaceButton.isPressed()) {
                        cancelVoiceBackspaceGesture(true);
                        return;
                    }
                    Haptics.cursorTick(backspaceButton);
                    deleteBackward();
                    mainHandler.postDelayed(this, REPEAT_INTERVAL);
                }
            };

            final int sysLongPress = ViewConfiguration.getLongPressTimeout();
            final DeleteSlideController voiceDeleteSlide = new DeleteSlideController(
                    dp(20), dp(28), dp(14), dp(10));
            final int voiceDangerFill = themed.getColor(R.color.pad_rec_start);
            final int voiceDangerInk = themed.getColor(R.color.pad_rec_icon);
            backspaceButton.setOnTouchListener((v, event) -> {
                if (isBottomBarLocked() || !inputActive) {
                    cancelVoiceBackspaceGesture(true);
                    return false;
                }
                switch (event.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        cancelVoiceBackspaceGesture(true);
                        v.setPressed(true);
                        Haptics.keyTap(v);
                        doubleSpaceController.onNonSpaceInput();
                        voiceDeleteSlide.onDown(event.getRawX(), event.getRawY());
                        voiceDelRepeatFired = false;
                        voiceDelLastWords = 0;
                        voiceDelSlideActive = false;
                        voiceDelAborted = false;
                        final int gestureSession = inputSession;
                        voiceDelSession = gestureSession;
                        voiceBackspaceHoldRunnable = () -> {
                            if (isBottomBarLocked() || !inputActive
                                    || voiceDelSession != gestureSession
                                    || gestureSession != inputSession
                                    || !v.isPressed()
                                    || !voiceDeleteSlide.isStill()
                                    || voiceDelAborted) {
                                return;
                            }
                            voiceDelRepeatFired = true;
                            cancelBatchPostProcessingOnManualEdit();
                            Haptics.cursorTick(v);
                            deleteBackward();
                            mainHandler.postDelayed(backspaceRepeatRunnable, REPEAT_INTERVAL);
                        };
                        mainHandler.postDelayed(voiceBackspaceHoldRunnable, sysLongPress);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (voiceDelRepeatFired || voiceDelAborted || voiceDelSession != inputSession) {
                            return true;
                        }
                        int words = voiceDeleteSlide.onMove(event.getRawX(), event.getRawY());
                        if (!voiceDeleteSlide.isStill()) {
                            stopKeyRepeats();
                        }
                        if (words > 0) voiceDelSlideActive = true;
                        if (words != voiceDelLastWords) {
                            voiceDelLastWords = words;
                            Haptics.cursorTick(v);
                            if (words > 0) {
                                paintVoiceBackspace(voiceDangerFill, voiceDangerInk);
                                onDeleteSlideSelect(words);
                            } else {
                                resetVoiceBackspaceVisual();
                                onDeleteSlideCancel();
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_POINTER_DOWN:
                        cancelVoiceBackspaceGesture(true);
                        return true;
                    case MotionEvent.ACTION_UP:
                        v.setPressed(false);
                        stopKeyRepeats();
                        resetVoiceBackspaceVisual();
                        boolean validGesture = !voiceDelAborted && voiceDelSession == inputSession;
                        int commitWords = voiceDelLastWords;
                        boolean wasSlide = voiceDelSlideActive;
                        boolean wasRepeat = voiceDelRepeatFired;
                        voiceDelLastWords = 0;
                        voiceDelSlideActive = false;
                        voiceDelRepeatFired = false;
                        voiceDelAborted = false;
                        voiceDelSession = -1;
                        if (validGesture) {
                            if (commitWords > 0) {
                                onDeleteSlideCommit(commitWords);
                            } else if (wasSlide) {
                                onDeleteSlideCancel();
                            } else if (!wasRepeat && voiceDeleteSlide.isTap()) {
                                cancelBatchPostProcessingOnManualEdit();
                                deleteBackward();
                            }
                        } else if (wasSlide || commitWords > 0) {
                            onDeleteSlideCancel();
                        }
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        cancelVoiceBackspaceGesture(true);
                        voiceDelAborted = false;
                        return true;
                }
                return false;
            });
            backspaceButton.setOnClickListener(v -> {
                if (!isBottomBarLocked() && inputActive) {
                    cancelBatchPostProcessingOnManualEdit();
                    deleteBackward();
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
                if (isRecording) {
                    finishCapture();
                } else {
                    startCapture();
                }
            });

            updateEnterButtonForEditor(getCurrentInputEditorInfo());
            if (isRecording) {
                view.setKeepScreenOn(true);
                mainHandler.removeCallbacks(recordingTick);
                mainHandler.postDelayed(recordingTick, 1000);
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
            if (isBottomBarLocked() || postProcessingActive) return;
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
            if (!inputActive || !emojiToggle.isSelected() || captureBusy() || recordPendingLoad) return;
            InputConnection connection = getCurrentInputConnection();
            if (connection != null) {
                doubleSpaceController.onNonSpaceInput();
                clearRecoveryAndRetryOnEdit();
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
        boolean shouldIntercept = windowVisible && hasOpenImeOverlay();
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
        if (captureBusy() || recordPendingLoad) return;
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
        boolean processingOn = PostProcessingSettings.isEnabled(this);
        if (!processingOn) {
            translationPanel.closeSilently();
            sheetController.showConsentSheet(triggerView,
                    ImeSheetController.ConsentMode.PROCESSING_AND_TRANSLATION, -1, language);
            return;
        }
        if (!TranslationSettings.featureEnabled(this) || !PostProcessingSettings.hasTranslationConsent(this)) {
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
        TranslationSettings.select(this, language);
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
        if (recoveryKind == RECOVERY_STYLED_IN_FIELD && retryAvailable && retryKind == RETRY_TRANSLATION) {
            sheetController.showIssueSheet(ImeSheetController.SheetKind.FAILED, null, null);
        } else if (recoveryKind == RECOVERY_RAW_IN_FIELD && retryAvailable && retryKind == RETRY_PROCESSING) {
            sheetController.showIssueSheet(ImeSheetController.SheetKind.ERROR, null, lastErrorReason);
        } else if (recoveryKind == RECOVERY_DEFERRED && pendingCommit != null) {
            sheetController.showIssueSheet(ImeSheetController.SheetKind.DEFERRED, null, null);
        } else if (recoveryKind == RECOVERY_FIELD_CHANGED) {
            sheetController.showIssueSheet(ImeSheetController.SheetKind.MOVED, null, null);
        }
    }

    private void clearPendingCommit() {
        pendingCommit = null;
    }

    private void setSessionStyleOverride(boolean local, int styleIndex) {
        styleRouter.setManualOverride(local, styleIndex, EditorTarget.from(getCurrentInputEditorInfo()));
    }

    private void clearSessionStyleOverride() {
        styleRouter.clearManualOverride();
    }

    private void clearRecordPendingLoad() {
        recordPendingLoad = false;
        pendingLoadTarget = null;
        pendingLoadSession = -1;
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
                cancelCurrent();
                break;
            case ACTION_RETRY:
                onRetryRequested();
                break;
            default:
                break;
        }
    }

    private void onRetryRequested() {
        if (retryKind == RETRY_TRANSLATION) {
            retryTranslation();
        } else {
            retryProcessing();
        }
    }

    private void cancelCurrent() {
        if (recordPendingLoad) {
            clearRecordPendingLoad();
            updateUiState();
            return;
        }
        if (streaming != null) {
            cancelStreaming(true);
            return;
        }
        if (isRecording) {
            try {
                cancelRecording();
            } catch (Throwable t) {
                Log.w(TAG, "cancelRecording failed, falling back to stopRecording", t);
                try { stopRecording(); } catch (Throwable ignored) { }
            }
            invalidateDictation();
            updateRecordButtonUI(false);
            updateUiState();
            return;
        }
        if (awaitingTranscript || postProcessingActive) {
            if (awaitingTranscript) {
                try { cancelRecording(); } catch (Throwable ignored) { }
            }
            invalidateDictation();
            finishDictationUi();
        }
    }

    private void retryProcessing() {
        if (!retryAvailable || retryKind == RETRY_TRANSLATION || retryRaw == null) return;
        if (dictationSensitive || isPasswordEditor(getCurrentInputEditorInfo()) || !effectiveProcessingEnabled()) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            updateUiState();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        boolean streamingValid = retryStreamingText != null && retrySession == inputSession
                && retryStreamingText.matches(ic);
        boolean batchValid = retryStreamingText == null && committedGuard != null
                && committedGuard.operationId == dictationSeq && committedGuard.verify(ic);
        if (ic == null || !editorStillSame(retryTarget, retrySession)
                || (!streamingValid && !batchValid)) {
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        String inserted = committedText;
        if (inserted == null) {
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        PostProcessor.Config base = retryConfig != null ? retryConfig : dictationConfig;
        if (base == null
                || !PostProcessingSettings.isConsentedProcessingActive(this, base.consentEpoch, base.recipientKey)
                || PostProcessingSettings.getGlobalRevocationEpoch(this) != base.revocationEpoch
                || !PostProcessingSettings.isConfigured(this)
                || !base.matchesCurrentServer()) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.NO_SERVER, null);
            return;
        }
        String raw = retryRaw;
        EditorTarget target = retryTarget;
        StreamingComposition.CommittedText streamingText = retryStreamingText;
        dictationConfig = base.forRetry();
        clearRetry();
        recoveryKind = RECOVERY_NONE;
        setNotice(NOTICE_NONE, null, 0);
        // Keep the raw transcript in the field until the new answer is ready:
        // a cancelled or failed retry must not leave the user with an empty
        // field.
        startPostProcessing(raw, dictationSeq, target, inserted, dictationConfig, streamingText);
    }

    private void retryTranslation() {
        if (!retryAvailable || retryKind != RETRY_TRANSLATION || retryRaw == null || retryConfig == null) {
            return;
        }
        if (dictationSensitive || isPasswordEditor(getCurrentInputEditorInfo()) || !effectiveProcessingEnabled()) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            updateUiState();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        boolean streamingValid = retryStreamingText != null && retrySession == inputSession
                && retryStreamingText.matches(ic);
        boolean batchValid = retryStreamingText == null && committedGuard != null
                && committedGuard.operationId == dictationSeq && committedGuard.verify(ic);
        if (ic == null || !editorStillSame(retryTarget, retrySession)
                || (!streamingValid && !batchValid)) {
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        String inserted = committedText;
        if (inserted == null) {
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        PostProcessor.Config trConfig = retryConfig.forTranslationRetry();
        if (trConfig == null) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.NO_SERVER, null);
            return;
        }
        String styled = retryRaw;
        EditorTarget target = retryTarget;
        StreamingComposition.CommittedText streamingText = retryStreamingText;
        int seq = dictationSeq;
        clearRetry();
        recoveryKind = RECOVERY_NONE;
        postProcessingActive = true;
        postProcessingInPlace = true;
        activeStreamingCommit = streamingText;
        setNotice(NOTICE_NONE, null, 0);
        updateUiState();

        postProcessingTask = PostProcessor.runTranslationOnly(styled, trConfig, (translated, error) -> {
            if (seq != dictationSeq) return;
            postProcessingTask = null;
            postProcessingActive = false;
            postProcessingInPlace = false;
            activeStreamingCommit = null;
            if ("disabled".equals(error)) {
                finishDictationUi();
                return;
            }
            if (error != null || translated == null || translated.trim().isEmpty()) {
                finishDictationUi();
                if (editorStillSame(target, targetInputSession) && trConfig.forTranslationRetry() != null) {
                    rememberTranslationRetry(styled, target, streamingText, trConfig);
                    recoveryKind = RECOVERY_STYLED_IN_FIELD;
                }
                presentPostProcessingFailure(true, null);
                return;
            }
            if (trConfig.forTranslationRetry() == null) {
                finishDictationUi();
                return;
            }
            boolean replaced = replaceDictationText(translated, seq, target, inserted, streamingText);
            if (replaced) {
                clearRetry();
                recoveryKind = RECOVERY_NONE;
                setNotice(NOTICE_SUCCESS, null, SUCCESS_NOTICE_MS);
            }
        });
    }

    private boolean editorStillSame(EditorTarget target, int session) {
        InputConnection ic = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        return inputActive && ic != null && isTextEditor(info)
                && isSameField(target, info, session);
    }

    private void clearRetry() {
        retryAvailable = false;
        retryKind = RETRY_NONE;
        retryRaw = null;
        retryConfig = null;
        retryStreamingText = null;
        retryTarget = null;
        retrySession = -1;
    }

    private void clearRecoveryAndRetryOnEdit() {
        committedGuard = null;
        if (retryAvailable || recoveryKind != RECOVERY_NONE || lastErrorReason != null) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            lastErrorReason = null;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
            }
            if (sheetController != null && sheetController.isOpen()) {
                ImeSheetController.SheetKind k = sheetController.getActiveKind();
                if (k == ImeSheetController.SheetKind.ERROR
                        || k == ImeSheetController.SheetKind.FAILED
                        || k == ImeSheetController.SheetKind.MOVED) {
                    sheetController.close();
                }
            }
            updateUiState();
        }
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
        if (streaming != null) cancelStreaming(true);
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
        if (streaming != null) cancelStreaming(true);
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
        if (streaming != null) cancelStreaming(true);
        deleteSlide.onSelect(ic, inputSession, wordCount);
    }

    private void onDeleteSlideCommit(int wordCount) {
        deleteSlide.onCommit(getCurrentInputConnection(), inputSession, () -> {
            cancelBatchPostProcessingOnManualEdit();
            clearRecoveryAndRetryOnEdit();
        });
    }

    private void onDeleteSlideCancel() {
        deleteSlide.onCancel(getCurrentInputConnection(), inputSession);
    }

    private void resetDeleteSlideState() {
        deleteSlide.reset();
    }

    /**
     * Holds FLAG_KEEP_SCREEN_ON on the IME window during active recording, recognition,
     * or post-processing (requires no permission) so screen timeout never kills dictation.
     */
    private void syncKeepScreenOn() {
        boolean keepOn = windowVisible && (isRecording || awaitingTranscript
                || recordPendingLoad || postProcessingActive || streaming != null);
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

    private void recordPendingFixAnchor(InputConnection ic, EditorInfo info, String committed) {
        fixObservation.recordAnchor(this, ic, info, committed, inputSession, dictationSensitive);
    }

    private void flushPendingFixObservation() {
        fixObservation.flush(this, getCurrentInputConnection(), getCurrentInputEditorInfo(), inputSession);
    }

    private void clearPendingFixObservation() {
        fixObservation.clear();
    }

    private void insertSpace() {
        if (streaming != null) cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        commitTypedText(" ");
    }

    private static boolean isClipboardAllowed(EditorInfo info) {
        return info != null && !isPasswordEditor(info) && !isNoPersonalizedLearning(info);
    }

    private void commitTypedText(String text) {
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || text == null) return;
        if (" ".equals(text)) {
            EditorInfo info = getCurrentInputEditorInfo();
            boolean isPassword = isPasswordEditor(info);
            boolean enabled = ImeKeyboardPrefs.isDoubleSpacePeriodEnabled(this);
            long now = SystemClock.uptimeMillis();
            int[] sel = ImeDeleteSlideSession.readAbsoluteSelection(ic);
            CharSequence before = (enabled && !isPassword && sel != null && sel[0] == sel[1])
                    ? ic.getTextBeforeCursor(256, 0) : null;
            if (doubleSpaceController.shouldConvertSecondSpace(
                    now, inputSession, sel, before, enabled, isPassword)) {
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
                doubleSpaceController.armFirstSpace(now, inputSession, sel[0] + 1);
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
        editSelectionAnchor = -1;
        editSelectionSession = -1;
        sheetController.showToolsSheet(
                opener,
                isClipboardAllowed(getCurrentInputEditorInfo()),
                openEditTab,
                clipboardStore,
                inputSession);
        syncBackInvokedCallback();
    }

    private void pasteTextIntoEditor(String text, int expectedSession) {
        if (text == null || text.isEmpty()) return;
        if (expectedSession != inputSession || !inputActive) return;
        if (!isClipboardAllowed(getCurrentInputEditorInfo())) return;
        if (clipboardStore == null || !clipboardStore.containsActive(text)) {
            if (sheetController != null) sheetController.refreshToolsSheetIfOpen();
            return;
        }
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (streaming != null) cancelStreaming(true);
        doubleSpaceController.onNonSpaceInput();
        cancelBatchPostProcessingOnManualEdit();
        clearRecoveryAndRetryOnEdit();
        ic.commitText(text, 1);
    }

    private void handleEditorEditAction(ImeSheetController.EditAction action,
                                        boolean selecting,
                                        int expectedSession) {
        if (expectedSession != inputSession || !inputActive) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;
        if (streaming != null) cancelStreaming(true);
        doubleSpaceController.onNonSpaceInput();
        cancelBatchPostProcessingOnManualEdit();
        clearRecoveryAndRetryOnEdit();
        if (!selecting || editSelectionSession != inputSession) {
            editSelectionAnchor = -1;
            editSelectionSession = selecting ? inputSession : -1;
        }
        switch (action) {
            case LEFT:
                performHorizontalEditNav(ic, false, selecting);
                break;
            case RIGHT:
                performHorizontalEditNav(ic, true, selecting);
                break;
            case UP:
                dispatchNavKey(ic, KeyEvent.KEYCODE_DPAD_UP, selecting);
                break;
            case DOWN:
                dispatchNavKey(ic, KeyEvent.KEYCODE_DPAD_DOWN, selecting);
                break;
            case HOME:
                dispatchNavKey(ic, KeyEvent.KEYCODE_MOVE_HOME, selecting);
                break;
            case END:
                dispatchNavKey(ic, KeyEvent.KEYCODE_MOVE_END, selecting);
                break;
            case SELECT_ALL:
                editSelectionAnchor = -1;
                ic.performContextMenuAction(android.R.id.selectAll);
                break;
            case COPY: {
                if (!isClipboardAllowed(getCurrentInputEditorInfo())) return;
                CharSequence sel = ic.getSelectedText(0);
                if (sel == null || sel.length() == 0) return;
                ic.performContextMenuAction(android.R.id.copy);
                if (clipboardStore != null) clipboardStore.refreshFromSystem();
                break;
            }
            case CUT: {
                if (!isClipboardAllowed(getCurrentInputEditorInfo())) return;
                CharSequence sel = ic.getSelectedText(0);
                if (sel == null || sel.length() == 0) return;
                ic.performContextMenuAction(android.R.id.cut);
                if (clipboardStore != null) clipboardStore.refreshFromSystem();
                break;
            }
            case PASTE:
                if (!isClipboardAllowed(getCurrentInputEditorInfo())) return;
                ic.performContextMenuAction(android.R.id.paste);
                break;
            case DELETE_WORD: {
                ImeDeleteSlideSession.DeleteWordResult res = deleteSlide.deleteOneWord(
                        ic, inputSession, this::cancelBatchPostProcessingOnManualEdit);
                if (res == ImeDeleteSlideSession.DeleteWordResult.UNSUPPORTED) {
                    deleteBackward();
                }
                break;
            }
        }
    }

    private void performHorizontalEditNav(InputConnection ic, boolean moveRight, boolean selecting) {
        if (!selecting) {
            editSelectionAnchor = -1;
            dispatchNavKey(ic, moveRight ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT, false);
            return;
        }
        int[] curSel = ImeDeleteSlideSession.readAbsoluteSelection(ic);
        if (curSel != null) {
            CharSequence before = ic.getTextBeforeCursor(4, 0);
            CharSequence selected = ic.getSelectedText(0);
            CharSequence after = ic.getTextAfterCursor(4, 0);
            int[] next = ImeDeleteSlideSession.computeHorizontalSelectionStep(
                    curSel, editSelectionAnchor, moveRight, before, selected, after);
            if (next != null && ic.setSelection(next[0], next[1])) {
                editSelectionAnchor = next[0];
                editSelectionSession = inputSession;
                return;
            }
        }
        dispatchNavKey(ic, moveRight ? KeyEvent.KEYCODE_DPAD_RIGHT : KeyEvent.KEYCODE_DPAD_LEFT, true);
    }

    private static void dispatchNavKey(InputConnection ic, int keyCode, boolean withShift) {
        long now = SystemClock.uptimeMillis();
        if (!withShift) {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, 0));
            return;
        }
        int shiftMeta = KeyEvent.META_SHIFT_ON | KeyEvent.META_SHIFT_LEFT_ON;
        ic.beginBatchEdit();
        try {
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shiftMeta));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, shiftMeta));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, shiftMeta));
            ic.sendKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0));
        } finally {
            ic.endBatchEdit();
        }
    }

    private void cancelVoiceBackspaceGesture(boolean restoreSelection) {
        stopKeyRepeats();
        voiceDelAborted = true;
        voiceDelRepeatFired = false;
        voiceDelSession = -1;
        if (backspaceButton != null) {
            backspaceButton.setPressed(false);
        }
        resetVoiceBackspaceVisual();
        if (voiceDelSlideActive || voiceDelLastWords > 0) {
            voiceDelLastWords = 0;
            voiceDelSlideActive = false;
            if (restoreSelection) {
                onDeleteSlideCancel();
            } else {
                resetDeleteSlideState();
            }
        }
    }

    private void paintVoiceBackspace(int fill, int fg) {
        if (backspaceButton == null) return;
        android.graphics.drawable.GradientDrawable face = new android.graphics.drawable.GradientDrawable();
        face.setColor(fill);
        face.setCornerRadius(dp(11));
        backspaceButton.setBackground(face);
        backspaceButton.setImageTintList(ColorStateList.valueOf(fg));
    }

    private void resetVoiceBackspaceVisual() {
        if (backspaceButton == null) return;
        backspaceButton.setBackgroundResource(R.drawable.bg_ime_key);
        backspaceButton.setImageTintList(ColorStateList.valueOf(uiColor(R.color.ime_text)));
    }

    private void moveCursorBy(int steps) {
        doubleSpaceController.reset();
        if (streaming != null) cancelStreaming(true);
        if (lettersOpen) {
            if (!canEditLetters()) return;
            cancelBatchPostProcessingOnManualEdit();
        } else if (!inputActive || getCurrentInputConnection() == null) {
            return;
        }
        int key = steps < 0 ? KeyEvent.KEYCODE_DPAD_LEFT : KeyEvent.KEYCODE_DPAD_RIGHT;
        for (int i = 0; i < Math.abs(steps); i++) sendDownUpKeyEvents(key);
    }

    private void startCapture() {
        flushPendingFixObservation();
        MicrophoneArbiter.Conflict conflict =
                MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.KEYBOARD);
        if (conflict != MicrophoneArbiter.Conflict.NONE) {
            String msg = MicrophoneArbiter.conflictMessage(this, conflict);
            if (msg != null) {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show();
            }
            return;
        }
        if (!hasMicPermission()) {
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.PERMISSION, null);
            return;
        }
        boolean useStreaming = StreamingSettings.enabled(this);
        File model = null;
        String runtime = null;
        InputConnection streamingConn = null;
        EditorInfo streamingInfo = null;
        if (useStreaming) {
            model = StreamingSettings.modelDirectory(this);
            if (!StreamingSettings.hasModel(this)) {
                presentIssueSheetOrLetterState(ImeSheetController.SheetKind.STREAM_MISSING, null);
                return;
            }
            runtime = StreamingSettings.runtimePath(this);
            if (runtime == null) {
                presentIssueSheetOrLetterState(ImeSheetController.SheetKind.STREAM_MISSING, null);
                return;
            }
            streamingConn = getCurrentInputConnection();
            if (!inputActive || streamingConn == null) return;
            streamingInfo = getCurrentInputEditorInfo();
        } else if (!ModelStore.hasAnyModel(this)) {
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.NO_MODEL, null);
            return;
        } else if (lastStatus != null && lastStatus.startsWith("Loading")) {
            // User explicitly tapped record while the model is still warming up:
            // enter blocking warmup state bound to this exact field/session.
            recordPendingLoad = true;
            pendingLoadTarget = EditorTarget.from(getCurrentInputEditorInfo());
            pendingLoadSession = inputSession;
            closeOverlayPanelsSilently();
            showEmojiRow(false);
            updateUiState();
            return;
        }

        if (!MicrophoneArbiter.tryAcquireMic(MicrophoneArbiter.Owner.KEYBOARD)) {
            String msg = MicrophoneArbiter.conflictMessage(this,
                    MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.KEYBOARD));
            if (msg != null) {
                android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show();
            }
            return;
        }
        clearRecordPendingLoad();
        if (useStreaming) {
            streamingFieldId = android.os.Build.VERSION.SDK_INT >= 36 && streamingInfo != null
                    ? streamingInfo.getAutofillId() : null;
            boolean autoSpace = streamingInfo == null
                    || DictationSpacing.supportsAutoSpacing(streamingInfo.inputType);
            streaming = new StreamingComposition(streamingConn, autoSpace);
        }
        closeOverlayPanelsSilently();
        showEmojiRow(false);
        beginDictation();
        if (isPauseAudioEnabled()) {
            audioPauser.request(this);
            pauseAudioActive = true;
        }
        micSilenceMonitor.start(this, mainHandler, silenced -> updateStatusRow());
        if (useStreaming) {
            startStreaming(dictationSeq, model.getAbsolutePath(), runtime);
        } else {
            startRecording(dictationSeq);
        }
        updateRecordButtonUI(true);
        Haptics.recordStart(recordContainer);
    }

    private void cancelStreaming(boolean restoreSelection) {
        clearStreamingRotationHold();
        clearBufferedStreaming();
        nextStreamingResult = null;
        if (restoreSelection && streaming != null) streaming.restore();
        streaming = null;
        cancelRecording();
        invalidateDictation();
        releaseAudioFocus();
        updateRecordButtonUI(false);
    }

    /**
     * Stops capture and hands the audio to transcription. Audio focus is
     * released right away, so paused media can resume while the (possibly
     * long) transcription runs.
     */
    private void finishCapture() {
        if (!isRecording) return;
        Haptics.recordStop(recordContainer);
        // The text callback may arrive after the user has already moved on.
        // Remember which dictation it belongs to.
        pendingTranscriptSeq = dictationSeq;
        awaitingTranscript = true;
        micSilenceMonitor.stop();
        stopRecording();
        releaseAudioFocus();
        updateRecordButtonUI(false);
        updateUiState();
    }

    private void releaseAudioFocus() {
        MicrophoneArbiter.releaseMic(MicrophoneArbiter.Owner.KEYBOARD);
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
    }

    private boolean captureBusy() {
        return isRecording || awaitingTranscript || postProcessingActive;
    }

    private boolean isBottomBarLocked() {
        return recordPendingLoad || isRecording || awaitingTranscript;
    }

    private boolean recordingOrRecognizing() {
        return recordPendingLoad || isRecording || awaitingTranscript;
    }

    private boolean canEditLetters() {
        return lettersOpen && inputActive && !recordingOrRecognizing() && getCurrentInputConnection() != null;
    }

    private void cancelBatchPostProcessingOnManualEdit() {
        if (postProcessingActive) {
            invalidateDictation();
            updateUiState();
        }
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
        boolean wasVisible = windowVisible;
        windowVisible = true;
        if (mainHandler != null && !streamingRotationHold) {
            mainHandler.removeCallbacks(rotationHoldTimeout);
        }
        if (isRecording) {
            // A background recording is still running (or survived rotation):
            // restore the recording UI.
            updateRecordButtonUI(true);
            return;
        }
        if (wasVisible || lettersOpen || numericOpen) {
            // Not a real hidden -> shown transition (e.g. a cursor tap in the
            // text area); never auto-start a recording from here.
            return;
        }
        if (awaitingTranscript || postProcessingActive) {
            // The previous dictation is still finishing. Starting another one
            // now would silently discard its text.
            updateUiState();
            return;
        }
        if (new File(getFilesDir(), "auto_record").exists()) {
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) {
                startCapture();
            }
        }
    }

    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        stopKeyRepeats();
        if (letterKeyboard != null) letterKeyboard.leavePanel();
        if (numericKeyboard != null) numericKeyboard.cancelGestures();
        resetVoiceBackspaceVisual();
        showEmojiRow(false);
        windowVisible = false;
        if (recordPendingLoad) {
            clearRecordPendingLoad();
        }
        if (!isInRotationGrace()) {
            clearSessionStyleOverride();
        }
        syncBackInvokedCallback();
        syncKeepScreenOn();
        resetDeleteSlideState();
        if (streaming != null) {
            if (isInRotationGrace()) {
                enterStreamingRotationHold(ROTATION_GRACE_MS);
                return;
            }
            cancelStreaming(true);
            return;
        }
        if (isInRotationGrace() && isStopOnHideEnabled()
                && (isRecording || awaitingTranscript || postProcessingActive)) {
            if (mainHandler != null) {
                mainHandler.removeCallbacks(rotationHoldTimeout);
                mainHandler.postDelayed(rotationHoldTimeout, ROTATION_GRACE_MS);
            }
            return;
        }
        if (!isRecording && (awaitingTranscript || postProcessingActive) && isStopOnHideEnabled()) {
            // "Stop on hide" also means: do not paste a result after the user
            // has left the field. This covers the gap between stopping the
            // recording and the transcript arriving, before post-processing
            // has started.
            if (awaitingTranscript) {
                try { cancelRecording(); } catch (Throwable ignored) { }
            }
            invalidateDictation();
            updateUiState();
        } else if (isRecording) {
            if (isStopOnHideEnabled()) {
                // Opt-in behavior: discard the recording when the keyboard hides.
                try {
                    cancelRecording();
                } catch (Throwable t) {
                    Log.w(TAG, "cancelRecording failed, falling back to stopRecording", t);
                    try { stopRecording(); } catch (Throwable ignored) { }
                }
                invalidateDictation();
                updateRecordButtonUI(false);
                updateUiState();
            } else {
                // Default: keep recording in the background. The transcription
                // is committed on return (or held in pendingCommitText).
                return;
            }
        }
        releaseAudioFocus();
    }

    @Override
    public void onStartInput(EditorInfo attribute, boolean restarting) {
        if (!restarting) {
            clearPendingFixObservation();
        }
        super.onStartInput(attribute, restarting);
        String pkg = (attribute != null && attribute.packageName != null)
                ? attribute.packageName : "";
        boolean inRotation = isInRotationGrace();
        boolean isEditor = isTextEditor(attribute);
        styleRouter.onEditorStarted(
                pkg, attribute, isEditor, inRotation, restarting,
                AppStyleRules.findForPackage(this, pkg));
        if (recordPendingLoad && (!restarting || !isSameField(pendingLoadTarget, attribute, pendingLoadSession))) {
            clearRecordPendingLoad();
        }
        if (isPasswordEditor(attribute)) {
            clearPendingFixObservation();
            if (isRecording || awaitingTranscript || postProcessingActive) {
                // Once focus touches a password field during an active dictation, permanently taint
                // this dictation as sensitive so it can never leave the device or apply/learn fixes.
                dictationSensitive = true;
                if (postProcessingActive) {
                    cancelPostProcessing();
                    clearRetry();
                    updateUiState();
                }
            }
        }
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
        editSelectionAnchor = -1;
        editSelectionSession = -1;
        if (translationPanel != null) translationPanel.close();
        showEmojiRow(false);
        int sessionBefore = inputSession;
        boolean resumed = false;

        if (streaming != null) {
            if (restarting && sameStreamingField(attribute)
                    && streaming.reconnect(getCurrentInputConnection())) {
                resumed = true;
                clearStreamingRotationHold();
            } else if ((inRotation || streamingRotationHold) && isEditor
                    && sameFieldForRotation(attribute)
                    && streaming.reconnectAfterRotation(getCurrentInputConnection())) {
                resumed = true;
                clearStreamingRotationHold();
                if (android.os.Build.VERSION.SDK_INT >= 36 && attribute != null) {
                    streamingFieldId = attribute.getAutofillId();
                }
                if (targetEditor == null) {
                    targetEditor = EditorTarget.from(attribute);
                }
            } else if ((inRotation || streamingRotationHold) && !isEditor) {
                // Transient placeholder EditorInfo while host activity is rotating; keep holding.
                resumed = true;
            } else {
                cancelStreaming(false);
            }
        }
        if (!resumed) {
            inputSession++;
            if (inRotation && isEditor) {
                // Screen rotation caused the host app to restart input on the same field.
                // Keep weak-identity fields bound to the active or pending dictation.
                if ((isRecording || awaitingTranscript || postProcessingActive)
                        && targetEditor != null && targetEditor.matches(attribute)) {
                    targetInputSession = inputSession;
                    if (activeStreamingCommit != null) {
                        activeStreamingCommit.rebind(getCurrentInputConnection());
                    }
                }
                if (retryAvailable && retryTarget != null && retryTarget.matches(attribute)) {
                    retrySession = inputSession;
                    if (retryStreamingText != null) {
                        retryStreamingText.rebind(getCurrentInputConnection());
                    }
                }
                if (pendingCommit != null && pendingCommit.matchesEditor(attribute)) {
                    pendingCommit.rebindSession(inputSession);
                }
            }
        }
        if ((!restarting || !isClipboardAllowed(attribute) || inputSession != sessionBefore)
                && sheetController != null
                && sheetController.getActiveKind() == ImeSheetController.SheetKind.TOOLS) {
            returnToLettersAfterTools = false;
            sheetController.closeSilently();
            if (mainPanel != null) mainPanel.setVisibility(View.VISIBLE);
            syncBackInvokedCallback();
        }
        inputActive = isEditor;

        // A field change makes both an in-flight clean-up, stale retries, and text
        // deferred for the previous field stale. Drop them instead of pasting into
        // whatever is focused now.
        if (inputActive && retryAvailable && retryTarget != null
                && !isSameField(retryTarget, attribute, retrySession)) {
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_NONE;
            lastErrorReason = null;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
            }
        }
        if (inputActive && postProcessingTask != null && targetEditor != null
                && !isSameField(targetEditor, attribute, targetInputSession)) {
            cancelPostProcessing();
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
        }
        if (inputActive && pendingCommit != null
                && !isSameField(pendingCommit.target, attribute, pendingCommit.session)) {
            clearPendingCommit();
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
        }
        if (resumed && !streamingRotationHold && isEditor) {
            flushBufferedStreamingResult();
        }
    }

    private boolean sameFieldForRotation(EditorInfo next) {
        if (targetEditor == null || !targetEditor.matches(next)) return false;
        if (android.os.Build.VERSION.SDK_INT >= 36 && streamingFieldId != null
                && next != null && next.getAutofillId() != null) {
            return streamingFieldId.equals(next.getAutofillId());
        }
        return targetEditor.hasStrongIdentity() || isInRotationGrace();
    }

    private boolean sameStreamingField(EditorInfo next) {
        if (targetEditor == null || !targetEditor.matches(next)) return false;
        if (android.os.Build.VERSION.SDK_INT >= 36 && streamingFieldId != null) {
            return streamingFieldId.equals(next.getAutofillId());
        }
        return targetEditor.hasStrongIdentity();
    }

    /**
     * Conservative field identity. A stable view id or field name is trusted;
     * without one, only an unchanged input session confirms that this is still
     * the editor the dictation started in.
     */
    private boolean isSameField(EditorTarget target, EditorInfo info, int session) {
        if (target == null) return session == inputSession;
        return target.matches(info)
                && (target.hasStrongIdentity() || session == inputSession);
    }

    /**
     * Since Android 11 the keyboard also gets onStartInput for windows without
     * any text field (e.g. the launcher after pressing Home, or a browser
     * between page focus changes), with a placeholder EditorInfo. Text
     * committed there is silently lost, so it doesn't count as an editor.
     * Terminal-style views that really use TYPE_NULL still have a view id.
     */
    private static boolean isTextEditor(EditorInfo info) {
        return info != null && !(info.inputType == android.text.InputType.TYPE_NULL
                && info.initialSelStart < 0 && info.fieldId == 0);
    }

    @Override
    public void onStartInputView(EditorInfo info, boolean restarting) {
        super.onStartInputView(info, restarting);
        inputActive = isTextEditor(info);
        if (streaming != null && streamingRotationHold && inputActive
                && sameFieldForRotation(info)
                && streaming.reconnectAfterRotation(getCurrentInputConnection())) {
            clearStreamingRotationHold();
            targetInputSession = inputSession;
            if (android.os.Build.VERSION.SDK_INT >= 36 && info != null) {
                streamingFieldId = info.getAutofillId();
            }
        }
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
        if (clipboardStore != null && inputActive) {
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
        if (streaming != null && !streamingRotationHold && inputActive) {
            flushBufferedStreamingResult();
        }
        // A field is focused and the input connection is live again — commit any
        // text that finished transcribing while nothing was focused.
        flushPendingText();
    }

    @Override
    public void onFinishInput() {
        if (!isInRotationGrace()) {
            flushPendingFixObservation();
        }
        if (streaming != null) {
            // Host app may rotate slightly before or after onConfigurationChanged;
            // hold briefly so rotation can reattach, while genuine exits cancel promptly.
            enterStreamingRotationHold(isInRotationGrace() ? ROTATION_GRACE_MS : FINISH_INPUT_RACE_MS);
        }
        super.onFinishInput();
        inputActive = false;
    }

    @Override
    public void onFinishInputView(boolean finishingInput) {
        if (finishingInput && !isInRotationGrace()) {
            flushPendingFixObservation();
        }
        cancelVoiceBackspaceGesture(true);
        editSelectionAnchor = -1;
        editSelectionSession = -1;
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
        if (streaming != null) {
            if (isInRotationGrace() || streamingRotationHold || !finishingInput) {
                enterStreamingRotationHold(isInRotationGrace() ? ROTATION_GRACE_MS : FINISH_INPUT_RACE_MS);
            } else {
                cancelStreaming(true);
            }
        }
        super.onFinishInputView(finishingInput);
    }

    private void stopKeyRepeats() {
        if (mainHandler == null) return;
        if (backspaceRepeatRunnable != null) mainHandler.removeCallbacks(backspaceRepeatRunnable);
        if (voiceBackspaceHoldRunnable != null) {
            mainHandler.removeCallbacks(voiceBackspaceHoldRunnable);
            voiceBackspaceHoldRunnable = null;
        }
    }

    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd,
                                  int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd);
        boolean selectionChanged = oldSelStart != newSelStart || oldSelEnd != newSelEnd;
        if (lettersOpen && inputActive && letterKeyboard != null && selectionChanged) {
            refreshLetterCase(getCurrentInputEditorInfo());
        }
        if (streaming != null && !streamingRotationHold && streaming.selectionMoved(
                oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)) {
            cancelStreaming(candidatesStart >= 0);
        }
        if (selectionChanged && !isRecording && !awaitingTranscript) {
            if (deleteSlide.shouldSuppressSelectionUpdate(inputSession, newSelStart, newSelEnd)) {
                return;
            }
            boolean ownUpdate = committedGuard != null
                    && committedGuard.consumeExpectedSelfSelection(newSelStart, newSelEnd);
            if (!ownUpdate && (retryAvailable || postProcessingActive
                    || postProcessingInPlace || committedGuard != null)) {
                // User manually moved cursor or edited the field: cancel pending
                // processing/replacement and invalidate retry so manual edits are never overwritten.
                boolean hadPendingInsert = postProcessingActive && !postProcessingInPlace;
                if (postProcessingActive) {
                    invalidateDictation();
                }
                clearRecoveryAndRetryOnEdit();
                if (hadPendingInsert) {
                    recoveryKind = RECOVERY_FIELD_CHANGED;
                    presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
                }
            }
        }
    }

    private void updateRecordButtonUI(boolean recording) {
        boolean wasRecording = isRecording;
        isRecording = recording;
        if (styleController != null) styleController.setProcessingLocked(recording);
        // Keep the screen awake while recording so it never sleeps mid-capture
        // and cuts the recording short. Cleared automatically once we stop.
        if (inputView != null) {
            inputView.setKeepScreenOn(recording);
        }
        mainHandler.removeCallbacks(recordingTick);
        if (recording) {
            if (!wasRecording) recordingStartedAt = SystemClock.elapsedRealtime();
            if (styleController != null && styleController.isOpen()) styleController.close();
            if (waveform != null) waveform.reset();
            mainHandler.postDelayed(recordingTick, 1000);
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
        boolean modelLoading = !StreamingSettings.enabled(this)
                && lastStatus != null
                && lastStatus.startsWith("Loading");
        boolean backgroundPrep = modelLoading && !recordPendingLoad
                && !isRecording && !awaitingTranscript && !postProcessingActive;
        WaveformView.WaveState waveState;
        if (isRecording) {
            waveState = WaveformView.WaveState.RECORDING;
        } else if (postProcessingActive) {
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
        boolean isTranslating = postProcessingActive && dictationConfig != null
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
        clearRecordPendingLoad();
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        if (streaming != null) cancelStreaming(inputActive);
        super.onDestroy();
        cancelPostProcessing();
        cleanupNative(this);
        releaseAudioFocus();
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
        mainHandler.post(() -> applyStreamingResult(text, captureId, finished, failed));
    }

    private void applyStreamingResult(String text, int captureId, boolean finished, boolean failed) {
        if (streaming == null || captureId != dictationSeq) return;
        if (streamingRotationHold) {
            if (failed) {
                cancelStreaming(false);
                showNotice(getString(R.string.ime_recognize_failed));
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
            showNotice(getString(R.string.ime_recognize_failed));
            return;
        }
        if (!inputActive || targetInputSession != inputSession) return;
        if (finished && captureId != pendingTranscriptSeq) return;
        if (!finished && !isRecording) return;

        if (streaming.awaitingEditor()) {
            // Each partial is the entire draft. Keep only the newest result, including the final.
            nextStreamingResult = () -> applyStreamingResult(text, captureId, finished, false);
            return;
        }
        if (!finished) {
            if (!streaming.update(text)) {
                cancelStreaming(true);
                showNotice(getString(R.string.streaming_editor_unavailable));
            } else if (streaming.awaitingEditor()) {
                scheduleDraftConfirmation(streaming, EDITOR_CONFIRM_ATTEMPTS);
            }
            return;
        }

        if (text.isEmpty()) {
            streaming.restore();
            streaming = null;
            pendingTranscriptSeq = -1;
            handleNoSpeech();
            return;
        }
        EditorInfo streamingEditorInfo = getCurrentInputEditorInfo();
        boolean sensitive = dictationSensitive || isPasswordEditor(streamingEditorInfo);
        String fixedText = sensitive
                ? text : DictationFixStore.applyToDictation(this, text);
        InputConnection connection = streaming.connection;
        String committed = streaming.prepareFinal(fixedText);
        if (committed == null || !connection.commitText(committed, 1)) {
            cancelStreaming(true);
            showNotice(getString(R.string.streaming_editor_unavailable));
            return;
        }
        if (!sensitive) {
            recordPendingFixAnchor(connection, streamingEditorInfo, committed);
        } else {
            clearPendingFixObservation();
        }
        PostProcessor.Config config = dictationConfig;
        StreamingComposition.CommittedText inserted = (!sensitive && config != null && config.enabled)
                ? streaming.trackCommit(committed) : null;
        streaming = null;
        pendingTranscriptSeq = -1;
        committedText = committed;
        boolean selectAfter = new File(getFilesDir(), "select_transcription").exists();
        committedGuard = DictationRangeGuard.captureAfterCommit(captureId, connection, committed, selectAfter);
        if (inserted != null && config.isConfigured()) {
            // Keep the original editor attached until processing finishes.
            awaitingTranscript = false;
            startPostProcessing(fixedText, captureId, targetEditor, committed, config, inserted);
            return;
        }
        finishDictationUi();
        if (inserted != null) showNotice(getString(R.string.ime_not_configured));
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
        mainHandler.postDelayed(() -> {
            // Cancelling, changing editors and starting a new capture all discard this owner.
            if (streaming != owner) return;
            if (owner.confirmDraft(attemptsLeft == 1)) {
                Runnable next = nextStreamingResult;
                nextStreamingResult = null;
                if (next != null) next.run();
            } else if (attemptsLeft > 1) {
                scheduleDraftConfirmation(owner, attemptsLeft - 1);
            } else {
                cancelStreaming(true);
                showNotice(getString(R.string.streaming_editor_unavailable));
            }
        }, EDITOR_CONFIRM_INTERVAL_MS);
    }

    // Called from Rust for process-wide model lifecycle events ("Loading...", "Ready", "Error...").
    // Capture-specific errors and state transitions arrive via onCaptureStatus(captureId, ...).
    public void onStatusUpdate(String status) {
        mainHandler.post(() -> {
            Log.d(TAG, "Status: " + status);
            lastStatus = status;
            boolean failed = status != null && status.startsWith("Error")
                    && !ModelStore.NO_MODEL_STATUS.equals(status);
            if (failed) {
                // Only handle untagged model-load errors when this IME is actively
                // waiting for the model to load before starting a dictation. Active
                // captures are governed strictly by captureId-tagged callbacks so a
                // late error from an older session never drops current audio focus.
                if (recordPendingLoad) {
                    clearRecordPendingLoad();
                    presentIssueSheetOrLetterState(ImeSheetController.SheetKind.SPEECH, null);
                    return;
                }
                updateUiState();
                return;
            }
            if (recordPendingLoad && status != null && !status.startsWith("Loading")) {
                EditorTarget expectedTarget = pendingLoadTarget;
                int expectedSession = pendingLoadSession;
                clearRecordPendingLoad();
                if ("Ready".equals(status) && windowVisible && inputActive && !lettersOpen
                        && hasMicPermission() && !isRecording && !awaitingTranscript
                        && isSameField(expectedTarget, getCurrentInputEditorInfo(), expectedSession)) {
                    startCapture();
                    if (!isRecording) {
                        updateUiState();
                    }
                    return;
                }
            }
            updateUiState();
        });
    }

    /**
     * Typed capture-scoped status callback from {@code src/voice_session.rs}.
     * Always validated against {@code captureId} so late status or error events
     * from an earlier dictation never clear audio focus or UI of a newer one.
     */
    public void onCaptureStatus(int captureId, int statusCode, String detail) {
        mainHandler.post(() -> {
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
                    cancelRecording();
                }
                pendingTranscriptSeq = -1;
                awaitingTranscript = false;
                micSilenceMonitor.stop();
                micSilenceMonitor.resetCapture();
                releaseAudioFocus();
                updateRecordButtonUI(false);
                if (statusCode == NativeCaptureStatus.ERROR_NO_AUDIO) {
                    presentIssueSheetOrLetterState(ImeSheetController.SheetKind.SPEECH, null);
                } else {
                    showNotice(getString(R.string.ime_recognize_failed));
                }
                return;
            }
            if (captureId != dictationSeq && captureId != pendingTranscriptSeq) {
                return;
            }
            lastStatus = NativeCaptureStatus.toLegacyLabel(statusCode);
            updateUiState();
        });
    }

    private void updateUiState() {
        syncKeepScreenOn();
        if (statusView == null) return;
        updateStatusRow();
        updateRecordVisual();

        boolean locked = isBottomBarLocked();
        boolean busy = recordPendingLoad || awaitingTranscript || postProcessingActive;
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
            boolean available = !locked && !postProcessingActive;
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
        boolean busy = recordPendingLoad || isRecording || awaitingTranscript || postProcessingActive;
        boolean serverVisual = enabled || postProcessingActive;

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
            statusView.setText(micSilenceMonitor.isCurrentlySilenced()
                    ? getString(R.string.ime_err_mic_busy_title) : timeText);
            statusView.setTextColor(uiColor(micSilenceMonitor.isCurrentlySilenced()
                    ? R.color.ime_warning : R.color.ime_text));
            statusView.setVisibility(View.VISIBLE);
        } else if (noticeKind == NOTICE_SUCCESS && !busy) {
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
        } else if (noticeKind == NOTICE_ERROR && !busy && noticeText != null && !noticeText.isEmpty()) {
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
            if (postProcessingActive) {
                letterKeyboard.setVoiceKeyMode(LetterKeyboardView.MODE_PROCESSING);
            } else if (retryAvailable
                    && (recoveryKind == RECOVERY_RAW_IN_FIELD || recoveryKind == RECOVERY_STYLED_IN_FIELD)) {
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
                    && retryAvailable && letterKeyboard != null) {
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

    private void presentPostProcessingFailure(boolean translationFailed, String reason) {
        lastErrorReason = reason;
        ImeSheetController.SheetKind kind = translationFailed
                ? ImeSheetController.SheetKind.FAILED : ImeSheetController.SheetKind.ERROR;
        if (retryAvailable && (recoveryKind == RECOVERY_RAW_IN_FIELD || recoveryKind == RECOVERY_STYLED_IN_FIELD)) {
            presentIssueSheetOrLetterState(kind, reason);
        } else if (recoveryKind == RECOVERY_DEFERRED && pendingCommit != null) {
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.DEFERRED, null);
        } else {
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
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
        mainHandler.post(() -> {
            if (captureId != pendingTranscriptSeq || captureId != dictationSeq) {
                // A new recording, a cancel or "stop on hide" replaced the
                // capture that produced this text. Do not touch the current
                // state: this stale result can arrive while a newer dictation
                // is still recording, and clearing isRecording here would
                // leave the live microphone running behind an idle button.
                return;
            }
            int seq = captureId;
            pendingTranscriptSeq = -1;
            awaitingTranscript = false;

            if (text == null || text.trim().isEmpty()) {
                // Nothing recognized: don't insert a stray space.
                handleNoSpeech();
                return;
            }
            EditorInfo currentEditorInfo = getCurrentInputEditorInfo();
            boolean sensitiveEditor = dictationSensitive || isPasswordEditor(currentEditorInfo);
            String fixedText = sensitiveEditor
                    ? text : DictationFixStore.applyToDictation(this, text);

            PostProcessor.Config config = dictationConfig != null
                    ? dictationConfig
                    : PostProcessor.Config.freeze(this, effectiveAppRule(), sensitiveEditor);
            // The switch is locked during a capture; this also covers a change,
            // reset, or host/model change made while text was being recognised.
            if (sensitiveEditor || !config.enabled
                    || !PostProcessingSettings.isConsentedProcessingActive(
                            this, config.consentEpoch, config.recipientKey)
                    || PostProcessingSettings.getGlobalRevocationEpoch(this) != config.revocationEpoch) {
                deliverDictationText(fixedText, seq, targetEditor);
                return;
            }
            if (!config.isConfigured()) {
                deliverDictationText(fixedText, seq, targetEditor);
                showNotice(getString(R.string.ime_not_configured));
                return;
            }
            startPostProcessing(fixedText, seq, targetEditor, null, config, null);
        });
    }

    /**
     * Called from Rust when a stopped capture produced no text (empty audio,
     * model failure, inference error). Only the capture that is still awaited
     * may clear the waiting state, so a late notice from an aborted dictation
     * cannot unblock the button of a newer one.
     */
    public void onTranscriptionFinished(int captureId) {
        mainHandler.post(() -> {
            if (captureId != pendingTranscriptSeq) return;
            pendingTranscriptSeq = -1;
            awaitingTranscript = false;
            updateRecordButtonUI(false);
            updateUiState();
        });
    }

    /**
     * Called from Rust when microphone open/start or stream fails for a
     * specific capture. Ignores stale errors from earlier dictations so they
     * never steal audio focus or show an error over a newer recording.
     */
    public void onCaptureError(int captureId) {
        mainHandler.post(() -> {
            if (captureId == pendingTranscriptSeq) {
                pendingTranscriptSeq = -1;
                awaitingTranscript = false;
                micSilenceMonitor.stop();
                micSilenceMonitor.resetCapture();
                releaseAudioFocus();
                updateRecordButtonUI(false);
                showNotice(getString(R.string.ime_recognize_failed));
            } else if (isRecording && streaming == null && captureId == dictationSeq) {
                // Release the native stream and accumulated audio buffer as well
                // as the recording UI state and audio focus.
                micSilenceMonitor.stop();
                micSilenceMonitor.resetCapture();
                cancelRecording();
                releaseAudioFocus();
                updateRecordButtonUI(false);
                showNotice(getString(R.string.ime_recognize_failed));
            }
        });
    }

    /**
     * Processes the final transcript. If it is already in the field, keep it
     * there until a usable answer can replace the original fragment.
     */
    private void startPostProcessing(String rawText, int seq, EditorTarget target,
                                     String replaceInserted, PostProcessor.Config config,
                                     StreamingComposition.CommittedText streamingText) {
        if (!config.enabled
                || PostProcessor.isConsentWithdrawn(config)) {
            // Consent was withdrawn before the request started, even if the
            // switch was turned back on: keep the raw transcript and never
            // open a connection.
            postProcessingActive = false;
            clearRetry();
            setNotice(NOTICE_NONE, null, 0);
            if (replaceInserted == null) {
                deliverDictationText(rawText, seq, target);
            } else if (streamingText != null) {
                finishDictationUi();
            }
            updateUiState();
            return;
        }
        postProcessingActive = true;
        postProcessingInPlace = replaceInserted != null;
        activeStreamingCommit = streamingText;
        clearRetry();
        setNotice(NOTICE_NONE, null, 0);
        updateUiState();

        PostProcessor.Callback callback = (cleaned, error) -> {
            // The callback is on the main thread already.
            if (seq != dictationSeq) {
                // Post-processing was cancelled or a new dictation started;
                // PostProcessor normally suppresses this, but check anyway.
                return;
            }
            postProcessingTask = null;
            postProcessingActive = false;
            postProcessingInPlace = false;
            activeStreamingCommit = null;

            if (replaceInserted != null && "disabled".equals(error)) {
                if (streamingText != null) finishDictationUi();
                else updateUiState();
                return;
            }
            boolean translationFailed = PostProcessor.TRANSLATION_FAILED.equals(error);
            if (error != null && !translationFailed) {
                boolean confirmedInField = false;
                if (replaceInserted != null) {
                    if (streamingText != null) finishDictationUi();
                    confirmedInField = editorStillSame(target, targetInputSession) && committedText != null;
                } else {
                    confirmedInField = deliverDictationText(rawText, seq, target);
                }
                if (confirmedInField) {
                    rememberRetry(rawText, target, streamingText, config);
                    recoveryKind = RECOVERY_RAW_IN_FIELD;
                }
                presentPostProcessingFailure(false, postProcessingFailure(error, config.timeoutMs));
                return;
            }
            // Some models answer "эээ, ммм" with the same filler sounds
            // instead of an empty string. Never insert those; if content was
            // lost, keep the raw transcript instead.
            boolean usable = cleaned != null && !cleaned.trim().isEmpty()
                    && !PostProcessingLogic.isFillerOnly(cleaned);
            if (!usable) {
                if (replaceInserted != null) {
                    if (streamingText != null) finishDictationUi();
                    if (editorStillSame(target, targetInputSession) && committedText != null) {
                        rememberRetry(rawText, target, streamingText, config);
                        recoveryKind = RECOVERY_RAW_IN_FIELD;
                    }
                    presentPostProcessingFailure(false, getString(R.string.ime_empty));
                } else if (PostProcessingLogic.isFillerOnly(rawText)) {
                    handleNoSpeech();
                } else {
                    if (deliverDictationText(rawText, seq, target)) {
                        rememberRetry(rawText, target, streamingText, config);
                        recoveryKind = RECOVERY_RAW_IN_FIELD;
                    }
                    presentPostProcessingFailure(false, getString(R.string.ime_empty));
                }
                return;
            }
            boolean delivered = replaceInserted == null
                    ? deliverDictationText(cleaned, seq, target, rawText)
                    : replaceDictationText(cleaned, seq, target, replaceInserted, streamingText);
            if (delivered) {
                clearRetry();
                recoveryKind = RECOVERY_NONE;
                if (!translationFailed) {
                    setNotice(NOTICE_SUCCESS, null, SUCCESS_NOTICE_MS);
                } else {
                    if (editorStillSame(target, targetInputSession) && config.forTranslationRetry() != null) {
                        StreamingComposition.CommittedText updatedStreaming = streamingText != null
                                ? streamingText.forUpdatedText(committedText) : null;
                        rememberTranslationRetry(cleaned, target, updatedStreaming, config);
                        recoveryKind = RECOVERY_STYLED_IN_FIELD;
                    }
                    if (!windowVisible) {
                        android.widget.Toast.makeText(getApplicationContext(), R.string.translation_failed,
                                android.widget.Toast.LENGTH_LONG).show();
                    } else {
                        presentPostProcessingFailure(true, null);
                    }
                }
            }
        };
        postProcessingTask = streamingText == null
                ? PostProcessor.run(rawText, config, replaceInserted != null, callback)
                : PostProcessor.runOnce(rawText, config, callback);
    }

    /**
     * Names the reason for a failed clean-up request in the status row, and
     * logs only its stable kind. The server answer is never shown or logged:
     * it may repeat the request, while the row is 170 dp wide and cuts long
     * words.
     */
    private String postProcessingFailure(String error, int timeoutMs) {
        Log.w(TAG, "Post-processing failed: " + PostProcessingLogic.failureCode(error));
        return PostProcessingFailure.describe(this, error, timeoutMs);
    }

    /**
     * Swaps a retried transcript for the processed answer. If the raw text was
     * edited or the field changed, nothing is deleted and the user gets a
     * notice instead.
     */
    private boolean replaceDictationText(String text, int seq, EditorTarget target,
                                         String inserted, StreamingComposition.CommittedText streamingText) {
        if (seq != dictationSeq) return false;
        InputConnection ic = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        boolean editorActive = inputActive && ic != null && isTextEditor(info);
        if (editorActive && isSameField(target, info, targetInputSession)) {
            boolean selectAfter = new File(getFilesDir(), "select_transcription").exists();
            if (streamingText == null && committedGuard != null && committedGuard.operationId == seq) {
                String trimmed = text == null ? "" : text.trim();
                String replacement = preserveEdgeSpaces(committedGuard.expectedText, trimmed);
                DictationRangeGuard updated = committedGuard.replaceSafely(ic, replacement, selectAfter);
                if (updated != null) {
                    committedGuard = updated;
                    committedText = updated.expectedText;
                    if (dictationConfig != null && dictationConfig.targetLanguage != null
                            && !dictationConfig.targetLanguage.isEmpty()) {
                        clearPendingFixObservation();
                    } else {
                        recordPendingFixAnchor(ic, info, updated.expectedText);
                    }
                    finishDictationUi();
                    return true;
                }
            }
            if (streamingText != null && targetInputSession == inputSession) {
                String replacement = streamingText.replace(ic, text);
                if (replacement != null) {
                    committedText = replacement;
                    committedGuard = DictationRangeGuard.captureAfterCommit(seq, ic, replacement, selectAfter);
                    if (dictationConfig != null && dictationConfig.targetLanguage != null
                            && !dictationConfig.targetLanguage.isEmpty()) {
                        clearPendingFixObservation();
                    } else {
                        recordPendingFixAnchor(ic, info, replacement);
                    }
                    finishDictationUi();
                    return true;
                }
            }
        }
        finishDictationUi();
        clearRetry();
        committedGuard = null;
        recoveryKind = RECOVERY_FIELD_CHANGED;
        presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
        return false;
    }

    private static String preserveEdgeSpaces(String originalFragment, String nextTrimmed) {
        if (originalFragment == null || originalFragment.isEmpty()) return nextTrimmed;
        boolean leadSpace = originalFragment.startsWith(" ");
        boolean trailSpace = originalFragment.endsWith(" ");
        return (leadSpace ? " " : "") + nextTrimmed + (trailSpace ? " " : "");
    }

    private void rememberRetry(String raw, EditorTarget target,
                               StreamingComposition.CommittedText streamingText,
                               PostProcessor.Config config) {
        retryAvailable = true;
        retryKind = RETRY_PROCESSING;
        retryRaw = raw;
        retryConfig = config;
        retryStreamingText = streamingText;
        retryTarget = target;
        retrySession = targetInputSession;
    }

    private void rememberTranslationRetry(String styled, EditorTarget target,
                                          StreamingComposition.CommittedText streamingText,
                                          PostProcessor.Config config) {
        retryAvailable = true;
        retryKind = RETRY_TRANSLATION;
        retryRaw = styled;
        retryConfig = config;
        retryStreamingText = streamingText;
        retryTarget = target;
        retrySession = targetInputSession;
    }

    /**
     * Inserts text in the field the dictation started in. If that field is gone
     * or a different one is focused, the text is dropped (or deferred for the
     * same field when no editor is live right now) instead of being pasted
     * into the wrong place.
     */
    private boolean deliverDictationText(String text, int seq, EditorTarget target) {
        return deliverDictationText(text, seq, target, null);
    }

    /**
     * @param rawFallback the unprocessed transcript behind {@code text}, kept
     *     with deferred text so withdrawing processing before it is flushed
     *     inserts the raw text instead of the processed answer.
     */
    private boolean deliverDictationText(String text, int seq, EditorTarget target,
                                         String rawFallback) {
        if (seq != dictationSeq) return false;
        if (text == null || text.trim().isEmpty()) {
            handleNoSpeech();
            return false;
        }

        InputConnection ic = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        boolean editorActive = inputActive && ic != null && isTextEditor(info);

        if (editorActive && isSameField(target, info, targetInputSession)) {
            int[] liveSel = DictationRangeGuard.captureLiveSelection(ic);
            if (!DictationRangeGuard.liveSelectionMatches(initialDictationSelection, liveSel)) {
                finishDictationUi();
                clearRetry();
                committedGuard = null;
                recoveryKind = RECOVERY_FIELD_CHANGED;
                presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
                return false;
            }
            boolean committed = commitTranscribedText(ic, info, text, seq);
            finishDictationUi();
            if (!committed) {
                clearRetry();
                committedGuard = null;
                recoveryKind = RECOVERY_FIELD_CHANGED;
                presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
                return false;
            }
            return true;
        }

        if (editorActive || target == null || !target.hasStrongIdentity()
                || initialDictationSelection == null || dictationSensitive) {
            finishDictationUi();
            clearRetry();
            committedGuard = null;
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return false;
        }

        // No editor is focused right now: hold the text for the same field if identifiable
        // AND its exact baseline selection coordinates are known.
        pendingCommit = new ImeDeferredCommit(
                text,
                rawFallback,
                dictationConfig != null ? dictationConfig.consentEpoch : PostProcessingSettings.getConsentEpoch(this),
                dictationConfig != null ? dictationConfig.translationEpoch : TranslationSettings.epoch(this),
                dictationConfig != null && dictationConfig.targetLanguage != null ? dictationConfig.targetLanguage : "",
                dictationConfig != null ? dictationConfig.recipientKey : PostProcessingSettings.recipientKey(this),
                target,
                targetInputSession,
                seq,
                initialDictationSelection);
        finishDictationUi();
        clearRetry();
        committedGuard = null;
        recoveryKind = RECOVERY_DEFERRED;
        presentIssueSheetOrLetterState(ImeSheetController.SheetKind.DEFERRED, null);
        return false;
    }

    private void handleNoSpeech() {
        boolean micBusy = micSilenceMonitor.wasBlockedByOtherApp();
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        awaitingTranscript = false;
        lastStatus = "Ready";
        releaseAudioFocus();
        updateRecordButtonUI(false);
        presentIssueSheetOrLetterState(
                micBusy ? ImeSheetController.SheetKind.MIC_BUSY : ImeSheetController.SheetKind.SPEECH,
                null);
    }

    private void finishDictationUi() {
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        awaitingTranscript = false;
        dictationSensitive = false;
        lastStatus = "Ready";
        releaseAudioFocus();
        updateRecordButtonUI(false);
        updateUiState();
        if (lettersOpen && letterKeyboard != null) refreshLetterCase(getCurrentInputEditorInfo());
    }

    /**
     * Shows a short explanation and returns to the idle status after a few
     * seconds. The token makes sure a newer status (or a new recording) is not
     * overwritten by an older timer. The round button is never repainted for a
     * notice, so the next dictation stays one tap away.
     */
    private void setNotice(int kind, String text, long timeoutMs) {
        if (statusView == null) return;
        final int token = ++noticeToken;
        noticeKind = kind;
        noticeText = text;
        updateUiState();
        if (timeoutMs <= 0) return;
        mainHandler.postDelayed(() -> {
            if (token != noticeToken || isRecording
                    || postProcessingActive || awaitingTranscript) {
                return;
            }
            // An error with a retry stays until the next dictation, a field
            // change or an explicit dismissal: the timer must not remove the
            // only way to repeat the processing.
            if (retryAvailable && noticeKind == NOTICE_ERROR) return;
            noticeKind = NOTICE_NONE;
            noticeText = null;
            if (recoveryKind != RECOVERY_DEFERRED || pendingCommit == null) {
                recoveryKind = RECOVERY_NONE;
            }
            lastStatus = "Ready";
            updateUiState();
        }, timeoutMs);
    }

    private void showNotice(String message) {
        setNotice(NOTICE_ERROR, message, 8000);
        if (statusView != null && windowVisible && message != null && !message.isEmpty()) {
            statusView.announceForAccessibility(message);
        }
    }

    /** Starts a new dictation and makes every older result stale. */
    private void beginDictation() {
        dictationSeq++;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        clearPendingCommit();
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        committedText = null;
        recoveryKind = RECOVERY_NONE;
        clearRetry();
        cancelPostProcessing();
        EditorInfo info = getCurrentInputEditorInfo();
        dictationSensitive = isPasswordEditor(info);
        targetEditor = EditorTarget.from(info);
        targetInputSession = inputSession;
        initialDictationSelection = DictationRangeGuard.captureLiveSelection(getCurrentInputConnection());
        // The variant and the server settings belong to this dictation. A
        // change made in the panel while it runs must not rewrite the request.
        dictationConfig = PostProcessor.Config.freeze(this, effectiveAppRule(), dictationSensitive);
    }

    /** Cancels the current dictation and every late result it could produce. */
    private void invalidateDictation() {
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        dictationSeq++;
        dictationSensitive = false;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        clearPendingCommit();
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        committedText = null;
        committedGuard = null;
        initialDictationSelection = null;
        recoveryKind = RECOVERY_NONE;
        clearRetry();
        cancelPostProcessing();
    }

    private void cancelPostProcessing() {
        if (postProcessingTask != null) {
            postProcessingTask.cancel();
            postProcessingTask = null;
        }
        postProcessingActive = false;
        postProcessingInPlace = false;
        activeStreamingCommit = null;
    }

    private boolean commitTranscribedText(InputConnection ic, EditorInfo info, String rawText, int seq) {
        String trimmed = rawText == null ? "" : rawText.trim();
        CharSequence before = ic.getTextBeforeCursor(1, 0);
        CharSequence after = ic.getTextAfterCursor(1, 0);
        boolean autoSpace = info == null || DictationSpacing.supportsAutoSpacing(info.inputType);
        String committed = DictationSpacing.format(before, trimmed, after, autoSpace);
        if (!ic.commitText(committed, 1)) {
            return false;
        }
        committedText = committed;
        boolean selectAfter = new File(getFilesDir(), "select_transcription").exists();
        committedGuard = DictationRangeGuard.captureAfterCommit(seq, ic, committed, selectAfter);
        if (dictationConfig != null && dictationConfig.targetLanguage != null
                && !dictationConfig.targetLanguage.isEmpty()) {
            clearPendingFixObservation();
        } else {
            recordPendingFixAnchor(ic, info, committed);
        }
        return true;
    }

    private void flushPendingText() {
        ImeDeferredCommit deferred = pendingCommit;
        if (deferred == null) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;

        EditorInfo info = getCurrentInputEditorInfo();
        boolean sameField = deferred.target != null
                && isSameField(deferred.target, info, deferred.session);
        if (!deferred.matchesSession(dictationSeq, sameField)) {
            clearPendingCommit();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        int[] liveSel = DictationRangeGuard.captureLiveSelection(ic);
        if (!deferred.canFlush(dictationSeq, sameField, liveSel)) {
            clearPendingCommit();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
            return;
        }
        boolean processingStillValid = PostProcessingSettings.isConsentedProcessingActive(
                this, deferred.consentEpoch, deferred.recipientKey);
        boolean translationStillValid = deferred.targetLanguage.isEmpty()
                || PostProcessingSettings.isConsentedTranslationActive(
                        this, deferred.consentEpoch, deferred.translationEpoch, deferred.recipientKey);
        String text = deferred.resolveText(processingStillValid, translationStillValid);
        boolean ok = commitTranscribedText(ic, info, text, deferred.dictationSeq);
        clearPendingCommit();
        if (sheetController != null && sheetController.getActiveKind() == ImeSheetController.SheetKind.DEFERRED) {
            sheetController.close();
        }
        if (recoveryKind == RECOVERY_DEFERRED) {
            recoveryKind = RECOVERY_NONE;
        }
        if (ok) {
            setNotice(NOTICE_SUCCESS, null, SUCCESS_NOTICE_MS);
        } else {
            recoveryKind = RECOVERY_FIELD_CHANGED;
            presentIssueSheetOrLetterState(ImeSheetController.SheetKind.MOVED, null);
        }
    }

    public void onAudioLevel(float level) {
        if (mainHandler == null) return;
        mainHandler.post(() -> {
            if (isRecording) micSilenceMonitor.onAudioLevel(level);
            if (waveform != null) waveform.setLevel(level);
        });
    }

    private boolean isPauseAudioEnabled() {
        return new File(getFilesDir(), "pause_audio").exists();
    }

    /** "Record in background" is default ON; the marker file is the opt-out. */
    private boolean isStopOnHideEnabled() {
        return new File(getFilesDir(), "stop_on_hide").exists();
    }
}
