package dev.voxflow.app;

import android.animation.ValueAnimator;
import android.inputmethodservice.InputMethodService;
import android.text.InputType;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.view.inputmethod.InputConnection;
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
import android.graphics.Color;
import java.io.File;
import java.util.Locale;

import com.google.android.material.color.MaterialColors;

public class RustInputMethodService extends InputMethodService {
    
    private static final String TAG = "VoxFlow";

    static {
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("voxflow");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native libraries", e);
        }
    }

    private TextView statusView;
    private TextView styleChipView;
    private View statusGroup;
    private View stateGroup;
    private View statusDot;
    private ImageView statusIcon;
    private View statusChevron;
    private View actionButton;
    private View settingsButton;
    private RecordPadView recordContainer;
    private ImageView micIcon;
    private WaveformView waveform;
    private View backspaceButton;
    private View spaceButton;
    private View emojiToggle;
    private LinearLayout emojiRow;
    private View enterButton;
    private View switchKeyboardButton;
    private View inputView;
    private LinearLayout mainPanel;
    private View voiceRow;
    private View voiceCapsule;
    private View recoveryPanel;
    private TextView recoveryTitle;
    private TextView recoverySubtitle;
    private com.google.android.material.button.MaterialButton recoveryButton;
    private GradientDrawable capsuleBgDrawable;
    private int capsuleCurrentColor = Color.TRANSPARENT;
    private ValueAnimator capsuleColorAnimator;
    private StylePanelController styleController;
    private TranslationPanelController translationPanel;
    // Night flag the current input view was inflated with, so it can be rebuilt
    // if the theme preference changes while this process stays alive.
    private boolean viewIsNight = false;
    private Handler mainHandler;
    private boolean isRecording = false;
    private View dictationPanel;
    private LetterKeyboardView letterKeyboard;
    private boolean lettersOpen;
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
    // Transcribed text waiting to be committed because no editor was focused
    // when transcription finished. This happens on long transcribes where the
    // target field (e.g. a web field in Firefox/Gemini) drops focus while we
    // process audio. Flushed from onStartInputView once the *same* field is
    // focused again so text is never lost and never lands in another field.
    private String pendingCommitText = null;
    // The raw transcript behind pendingCommitText. If processing is turned off
    // before the text is flushed, the raw text is inserted instead.
    private String pendingCommitRaw = null;
    // Consent period the pending answer was produced in. Toggling processing
    // off and back on before the field returns ends that period, so the answer
    // must not be inserted any more.
    private long pendingCommitEpoch = -1L;
    private EditorTarget pendingCommitTarget = null;
    private int pendingCommitSession = -1;

    // One dictation = one sequence number. Cancelling, hiding with
    // "stop on hide", or starting a new recording increments it, which makes
    // every late recognition or post-processing result stale and unusable.
    private int dictationSeq = 0;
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
        Configuration cfg = getResources().getConfiguration();
        lastConfigOrientation = cfg.orientation;
        lastConfigScreenLayout = cfg.screenLayout;
        lastConfigSmallestWidthDp = cfg.smallestScreenWidthDp;
        Log.d(TAG, "Service onCreate");
        try {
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
            statusDot = view.findViewById(R.id.ime_status_dot);
            statusIcon = view.findViewById(R.id.ime_status_icon);
            statusChevron = view.findViewById(R.id.ime_status_chevron);
            actionButton = view.findViewById(R.id.ime_action);
            settingsButton = view.findViewById(R.id.ime_settings);
            recordContainer = view.findViewById(R.id.ime_record_container);
            micIcon = view.findViewById(R.id.ime_mic_icon);
            waveform = view.findViewById(R.id.ime_waveform);
            waveform.useKeyboardBars();
            backspaceButton = view.findViewById(R.id.ime_backspace);
            spaceButton = view.findViewById(R.id.ime_space);
            enterButton = view.findViewById(R.id.ime_enter);
            switchKeyboardButton = view.findViewById(R.id.ime_switch_keyboard);
            mainPanel = view.findViewById(R.id.ime_panel_main);
            voiceRow = view.findViewById(R.id.ime_voice_row);
            voiceCapsule = view.findViewById(R.id.ime_voice_capsule);
            recoveryPanel = view.findViewById(R.id.ime_recovery_panel);
            recoveryTitle = view.findViewById(R.id.ime_recovery_title);
            recoverySubtitle = view.findViewById(R.id.ime_recovery_subtitle);
            recoveryButton = view.findViewById(R.id.ime_recovery_button);
            if (recoveryButton != null) {
                Haptics.attachKeyTap(recoveryButton);
                recoveryButton.setOnClickListener(v -> onRetryRequested());
            }
            if (capsuleColorAnimator != null) {
                capsuleColorAnimator.cancel();
                capsuleColorAnimator = null;
            }
            capsuleBgDrawable = null;
            capsuleCurrentColor = Color.TRANSPARENT;
            styleController = new StylePanelController(this, view, mainPanel,
                    new StylePanelController.Listener() {
                        @Override
                        public void onProcessingChanged() {
                            updateStatusRow();
                        }

                        @Override
                        public void onEditRequested() {
                            openVariantSettings();
                        }

                        @Override
                        public void onClosed() {
                            updateUiState();
                        }
                    });

            bindEmojiKeys(view);
            translationPanel = new TranslationPanelController(view, mainPanel, () -> {
                if (styleController.isOpen()) styleController.close();
                showEmojiRow(false);
            });
            statusGroup.setOnClickListener(v -> {
                if (!isRecording && !awaitingTranscript && !postProcessingActive) Haptics.keyTap(v);
                openStylePanel();
            });
            Haptics.attachKeyTap(actionButton);
            actionButton.setOnClickListener(v -> onActionClicked());
            Haptics.attachKeyTap(settingsButton);
            settingsButton.setOnClickListener(v -> openAppSettings());

            installTouchTargets(view);

            dictationPanel = view.findViewById(R.id.ime_dictation_panel);
            letterKeyboard = new LetterKeyboardView(themed, new LetterKeyboardView.Listener() {
                @Override public void type(String text) {
                    if (!canEditLetters()) return;
                    cancelBatchPostProcessingOnManualEdit();
                    getCurrentInputConnection().commitText(text, 1);
                }
                @Override public void backspace() {
                    if (!canEditLetters()) return;
                    cancelBatchPostProcessingOnManualEdit();
                    deleteBackward();
                }
                @Override public void enter() {
                    if (!canEditLetters()) return;
                    cancelBatchPostProcessingOnManualEdit();
                    pressEnter();
                }
                @Override public void moveCursor(int steps) {
                    moveCursorBy(steps);
                }
                @Override public void voice() {
                    setLettersOpen(false);
                }
                @Override public void openSettings() {
                    openAppSettings();
                }
            });
            ((LinearLayout) view).addView(letterKeyboard, LinearLayout.LayoutParams.MATCH_PARENT,
                    themed.getResources().getDimensionPixelSize(R.dimen.ime_panel_height));
            applyKeyboardMode();
            Haptics.attachKeyTap(switchKeyboardButton);
            switchKeyboardButton.setOnClickListener(v -> setLettersOpen(true));

            // Key repeat runnable for backspace
            backspaceRepeatRunnable = new Runnable() {
                @Override
                public void run() {
                    Haptics.cursorTick(backspaceButton);
                    deleteBackward();
                    mainHandler.postDelayed(this, REPEAT_INTERVAL);
                }
            };

            // Touch drives the key repeat; the click listeners serve
            // activation without touch (TalkBack, Switch Access, Voice Access),
            // which calls performClick and never sends touch events.
            backspaceButton.setOnTouchListener((v, event) -> {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        Haptics.keyTap(v);
                        deleteBackward();
                        mainHandler.postDelayed(backspaceRepeatRunnable, REPEAT_INITIAL_DELAY);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mainHandler.removeCallbacks(backspaceRepeatRunnable);
                        return true;
                }
                return false;
            });
            backspaceButton.setOnClickListener(v -> deleteBackward());

            SpaceSwipeController.attach(spaceButton, this::insertSpace, this::moveCursorBy);

            Haptics.attachKeyTap(enterButton);
            enterButton.setOnClickListener(v -> pressEnter());

            recordContainer.setOnClickListener(v -> {
                if (!recordContainer.isEnabled()) return;

                // Check microphone permission
                if (!hasMicPermission()) {
                    // An IME cannot show the permission dialog itself. Open the
                    // app, which asks for the microphone right away.
                    openAppForMicPermission();
                    return;
                }

                if (isRecording) {
                    finishCapture();
                } else {
                    startCapture();
                }
            });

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

    /** Expands the small status and style controls to a 44 dp touch target. */
    private void installTouchTargets(View view) {
        if (mainPanel != null) {
            TouchDelegateGroup main = new TouchDelegateGroup(mainPanel);
            main.add(mainPanel, statusGroup, 44);
            main.add(mainPanel, view.findViewById(R.id.translation_trigger), 44);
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
            translationPanel.close();
            if (styleController.isOpen()) styleController.close();
            showEmojiRow(!emojiToggle.isSelected());
        });
        EmojiPalette.populate(emojiRow, emoji -> {
            if (!inputActive || !emojiToggle.isSelected() || captureBusy()) return;
            InputConnection connection = getCurrentInputConnection();
            if (connection != null) connection.commitText(emoji, 1);
            showEmojiRow(false);
        });
    }

    private void showEmojiRow(boolean open) {
        if (emojiToggle == null || emojiToggle.isSelected() == open) return;
        emojiToggle.setSelected(open);
        emojiRow.setVisibility(open ? View.VISIBLE : View.GONE);
        if (voiceRow != null) voiceRow.setVisibility(open ? View.GONE : View.VISIBLE);
    }

    /** Opens the style panel, but never in the middle of a dictation. */
    private void openStylePanel() {
        if (styleController == null) return;
        if (isRecording || awaitingTranscript || postProcessingActive) return;
        translationPanel.close();
        showEmojiRow(false);
        styleController.open();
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
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || !editorStillSame(retryTarget, retrySession)
                || (retryStreamingText != null && (retrySession != inputSession
                || !retryStreamingText.matches(ic)))) {
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        String inserted = committedText;
        if (inserted == null) {
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        PostProcessor.Config base = retryConfig != null ? retryConfig : dictationConfig;
        if (base == null || !PostProcessingSettings.isEnabled(this)
                || !PostProcessingSettings.isConsentCurrent(this, base.consentEpoch)
                || !PostProcessingSettings.isConfigured(this)
                || !base.matchesCurrentServer()) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            showNotice(getString(R.string.ime_not_configured));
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
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || !editorStillSame(retryTarget, retrySession)
                || (retryStreamingText != null && (retrySession != inputSession
                || !retryStreamingText.matches(ic)))) {
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        String inserted = committedText;
        if (inserted == null) {
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        PostProcessor.Config trConfig = retryConfig.forTranslationRetry();
        if (trConfig == null) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            showNotice(getString(R.string.translation_failed));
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
                showNotice(getString(R.string.translation_failed));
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

    /**
     * Removes the fragment the keyboard inserted right before the cursor and
     * returns the part that was actually in the field. Editors may drop the
     * separator space the keyboard added, so the exact match is tried first
     * and then the same fragment without its edge spaces. Null means nothing
     * was removed: the cursor is not right after that fragment.
     */
    private static String removeInserted(InputConnection ic, String text) {
        if (ic == null || text == null || text.isEmpty()) return null;
        // With "select transcription" the inserted fragment is selected, and
        // getTextBeforeCursor looks before the selection start. A selection is
        // only safe to delete when it is exactly the inserted fragment;
        // anything else belongs to the user and must stay untouched.
        CharSequence selected = ic.getSelectedText(0);
        if (selected != null && selected.length() > 0) {
            return text.contentEquals(selected) && ic.commitText("", 1) ? text : null;
        }
        CharSequence before = ic.getTextBeforeCursor(text.length(), 0);
        String matched = InsertedFragment.matchBeforeCursor(before, text);
        if (matched == null) return null;
        ic.deleteSurroundingText(matched.length(), 0);
        return matched;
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
        if (retryAvailable || recoveryKind != RECOVERY_NONE) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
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

    private void pressEnter() {
        if (streaming != null) cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        InputConnection connection = getCurrentInputConnection();
        if (connection == null) return;

        EditorInfo editor = getCurrentInputEditorInfo();
        if (editor != null) {
            int action = editor.imeOptions & EditorInfo.IME_MASK_ACTION;
            boolean enterPerformsAction = (editor.imeOptions & EditorInfo.IME_FLAG_NO_ENTER_ACTION) == 0;
            if (enterPerformsAction && (action == EditorInfo.IME_ACTION_GO
                    || action == EditorInfo.IME_ACTION_SEARCH || action == EditorInfo.IME_ACTION_SEND
                    || action == EditorInfo.IME_ACTION_NEXT)) {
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
        if (streaming != null) cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL));
            ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL));
        }
    }

    private void insertSpace() {
        if (streaming != null) cancelStreaming(true);
        clearRecoveryAndRetryOnEdit();
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.commitText(" ", 1);
        }
    }

    private void moveCursorBy(int steps) {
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
        boolean useStreaming = StreamingSettings.enabled(this);
        File model = null;
        String runtime = null;
        if (useStreaming) {
            model = StreamingSettings.modelDirectory(this);
            if (!StreamingSettings.hasModel(this)) {
                showNotice(getString(R.string.streaming_model_missing));
                return;
            }
            runtime = StreamingSettings.runtimePath(this);
            if (runtime == null) {
                showNotice(getString(R.string.streaming_runtime_missing));
                return;
            }
            InputConnection connection = getCurrentInputConnection();
            if (!inputActive || connection == null) return;
            EditorInfo info = getCurrentInputEditorInfo();
            streamingFieldId = android.os.Build.VERSION.SDK_INT >= 36 && info != null
                    ? info.getAutofillId() : null;
            boolean autoSpace = info == null || DictationSpacing.supportsAutoSpacing(info.inputType);
            streaming = new StreamingComposition(connection, autoSpace);
        } else if (!ModelStore.hasAnyModel(this)) {
            updateUiState();
            return;
        }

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
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
    }

    private boolean captureBusy() {
        return isRecording || awaitingTranscript || postProcessingActive;
    }

    private boolean recordingOrRecognizing() {
        return isRecording || awaitingTranscript;
    }

    private boolean canEditLetters() {
        return lettersOpen && inputActive && !recordingOrRecognizing() && getCurrentInputConnection() != null;
    }

    private void cancelBatchPostProcessingOnManualEdit() {
        if (postProcessingActive && !postProcessingInPlace) {
            invalidateDictation();
            updateUiState();
        }
    }

    private void setLettersOpen(boolean open) {
        if (open == lettersOpen || recordingOrRecognizing() || letterKeyboard == null) return;
        if (open) {
            translationPanel.close();
            styleController.close();
            showEmojiRow(false);
            refreshLetterCase(getCurrentInputEditorInfo());
        } else {
            letterKeyboard.leavePanel();
        }
        lettersOpen = open;
        applyKeyboardMode();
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
        dictationPanel.setVisibility(lettersOpen ? View.GONE : View.VISIBLE);
        letterKeyboard.setVisibility(lettersOpen ? View.VISIBLE : View.GONE);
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
        if (wasVisible || lettersOpen) {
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
        showEmojiRow(false);
        windowVisible = false;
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
        super.onStartInput(attribute, restarting);
        if (letterKeyboard != null) letterKeyboard.leavePanel();
        if (translationPanel != null) translationPanel.close();
        showEmojiRow(false);
        boolean inRotation = isInRotationGrace();
        boolean isEditor = isTextEditor(attribute);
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
                if (pendingCommitText != null && pendingCommitTarget != null
                        && pendingCommitTarget.matches(attribute)) {
                    pendingCommitSession = inputSession;
                }
            }
        }
        inputActive = isEditor;

        // A field change makes both an in-flight clean-up, stale retries, and text
        // deferred for the previous field stale. Drop them instead of pasting into
        // whatever is focused now.
        if (inputActive && retryAvailable && retryTarget != null
                && !isSameField(retryTarget, attribute, retrySession)) {
            clearRetry();
            recoveryKind = RECOVERY_NONE;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
            }
        }
        if (inputActive && postProcessingTask != null && targetEditor != null
                && !isSameField(targetEditor, attribute, targetInputSession)) {
            cancelPostProcessing();
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
            updateUiState();
        }
        if (inputActive && pendingCommitText != null && pendingCommitTarget != null
                && !isSameField(pendingCommitTarget, attribute, pendingCommitSession)) {
            pendingCommitText = null;
            pendingCommitRaw = null;
            pendingCommitEpoch = -1L;
            pendingCommitTarget = null;
            pendingCommitSession = -1;
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
        }
        if (resumed && !streamingRotationHold && isEditor) {
            flushBufferedStreamingResult();
        }
    }

    private boolean sameFieldForRotation(EditorInfo next) {
        return targetEditor != null && targetEditor.matches(next);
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
        if (lettersOpen && letterKeyboard != null) refreshLetterCase(info);
        // Settings can change while the keyboard and its views stay alive.
        updateUiState();
        if (styleController != null && styleController.isOpen()) styleController.refresh();
        if (streaming != null && !streamingRotationHold && inputActive) {
            flushBufferedStreamingResult();
        }
        // A field is focused and the input connection is live again — commit any
        // text that finished transcribing while nothing was focused.
        flushPendingText();
    }

    @Override
    public void onFinishInput() {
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
        stopKeyRepeats();
        if (letterKeyboard != null) letterKeyboard.leavePanel();
        if (translationPanel != null) translationPanel.close();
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
    }

    @Override
    public void onUpdateSelection(int oldSelStart, int oldSelEnd, int newSelStart, int newSelEnd,
                                  int candidatesStart, int candidatesEnd) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd,
                candidatesStart, candidatesEnd);
        if (lettersOpen && inputActive && letterKeyboard != null
                && (oldSelStart != newSelStart || oldSelEnd != newSelEnd)) {
            refreshLetterCase(getCurrentInputEditorInfo());
        }
        if (streaming != null && !streamingRotationHold && streaming.selectionMoved(
                oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)) {
            cancelStreaming(candidatesStart >= 0);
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
        WaveformView.WaveState waveState;
        if (isRecording) {
            waveState = WaveformView.WaveState.RECORDING;
        } else if (postProcessingActive) {
            waveState = WaveformView.WaveState.POST_PROCESSING;
        } else if (awaitingTranscript) {
            waveState = WaveformView.WaveState.TRANSCRIBING;
        } else if (modelLoading) {
            waveState = WaveformView.WaveState.LOADING;
        } else {
            waveState = WaveformView.WaveState.IDLE;
        }
        boolean micGranted = hasMicPermission();
        recordContainer.setContentDescription(getString(
                isRecording ? R.string.ime_tap_to_stop
                        : micGranted ? R.string.ime_tap_to_record
                        : R.string.ime_need_mic));
        recordContainer.setPadState(waveState, micGranted, micIcon);
        if (waveform != null) {
            waveform.setWaveState(waveState);
        }
        updateCapsuleTint(waveState);
    }

    private void updateCapsuleTint(WaveformView.WaveState waveState) {
        if (voiceCapsule == null) return;
        int capsuleBase = uiColor(R.color.ime_capsule_bg);
        int targetFill = capsuleBase;
        if (waveState == WaveformView.WaveState.RECORDING) {
            targetFill = blendColor(capsuleBase, uiColor(R.color.wave_rec_start), viewIsNight ? 0.12f : 0.06f);
        } else if (waveState == WaveformView.WaveState.TRANSCRIBING) {
            targetFill = blendColor(capsuleBase, uiColor(R.color.wave_asr_start), viewIsNight ? 0.12f : 0.06f);
        } else if (waveState == WaveformView.WaveState.POST_PROCESSING) {
            targetFill = blendColor(capsuleBase, uiColor(R.color.wave_ai_start), viewIsNight ? 0.13f : 0.07f);
        }
        if (capsuleBgDrawable == null) {
            capsuleBgDrawable = new GradientDrawable();
            capsuleBgDrawable.setCornerRadius(dp(14));
            capsuleCurrentColor = targetFill;
            capsuleBgDrawable.setColor(targetFill);
            voiceCapsule.setBackground(capsuleBgDrawable);
            return;
        }
        if (capsuleCurrentColor == targetFill) return;
        if (capsuleColorAnimator != null) {
            capsuleColorAnimator.cancel();
            capsuleColorAnimator = null;
        }
        if (!ValueAnimator.areAnimatorsEnabled() || !voiceCapsule.isAttachedToWindow()) {
            capsuleCurrentColor = targetFill;
            capsuleBgDrawable.setColor(targetFill);
            return;
        }
        final int startColor = capsuleCurrentColor;
        final int endColor = targetFill;
        capsuleColorAnimator = ValueAnimator.ofFloat(0f, 1f);
        capsuleColorAnimator.setDuration(420L);
        capsuleColorAnimator.setInterpolator(new DecelerateInterpolator(1.25f));
        capsuleColorAnimator.addUpdateListener(anim -> {
            float f = (float) anim.getAnimatedValue();
            capsuleCurrentColor = blendColor(startColor, endColor, f);
            capsuleBgDrawable.setColor(capsuleCurrentColor);
        });
        capsuleColorAnimator.start();
    }

    @Override
    public void onDestroy() {
        stopKeyRepeats();
        if (capsuleColorAnimator != null) {
            capsuleColorAnimator.cancel();
            capsuleColorAnimator = null;
        }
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
        if (!inputActive || targetInputSession != inputSession) return;
        if (finished && !failed && captureId != pendingTranscriptSeq) return;
        if (!finished && !isRecording) return;
        if (failed) {
            cancelStreaming(true);
            showNotice(getString(R.string.ime_recognize_failed));
            return;
        }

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
        InputConnection connection = streaming.connection;
        String committed = streaming.prepareFinal(text);
        if (committed == null || !connection.commitText(committed, 1)) {
            cancelStreaming(true);
            showNotice(getString(R.string.streaming_editor_unavailable));
            return;
        }
        PostProcessor.Config config = dictationConfig;
        StreamingComposition.CommittedText inserted = config.enabled
                ? streaming.trackCommit(committed) : null;
        streaming = null;
        pendingTranscriptSeq = -1;
        committedText = committed;
        selectCommittedText(connection, committed);
        if (inserted != null && config.isConfigured()) {
            // Keep the original editor attached until processing finishes.
            awaitingTranscript = false;
            startPostProcessing(text, captureId, targetEditor, committed, config, inserted);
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

    // Called from Rust
    public void onStatusUpdate(String status) {
        mainHandler.post(() -> {
            Log.d(TAG, "Status: " + status);
            lastStatus = status;
            boolean failed = status != null && status.startsWith("Error")
                    && !ModelStore.NO_MODEL_STATUS.equals(status);
            // No pending state is cleared here: a status can arrive late from
            // an aborted dictation. Completion of the capture that is actually
            // awaited comes through onTextTranscribed or
            // onTranscriptionFinished, both carrying its dictation number.
            if (failed) {
                // Native errors are English diagnostics. The row shows a
                // short Russian phrase instead of the raw message.
                showNotice(getString(R.string.ime_recognize_failed));
                releaseAudioFocus();
            } else {
                updateUiState();
            }
        });
    }

    private void updateUiState() {
        if (statusView == null) return;
        updateStatusRow();
        updateRecordVisual();
        updateRecoveryPanel();
        // Disable only while busy. After an error the button stays usable:
        // most errors are transient (no audio, storage was full while
        // extracting the model, mic busy), and the next attempt retries.
        boolean busy = awaitingTranscript || postProcessingActive;
        if (translationPanel != null) {
            translationPanel.update((isRecording || busy) && dictationConfig != null
                    ? dictationConfig.targetLanguage : null);
        }
        if (emojiToggle != null) {
            boolean available = !busy && !isRecording;
            if (!available) showEmojiRow(false);
            emojiToggle.setEnabled(available);
            emojiToggle.setAlpha(available ? 1f : 0.5f);
        }
        if (switchKeyboardButton != null) {
            boolean allowLetters = !recordingOrRecognizing();
            switchKeyboardButton.setEnabled(allowLetters);
            switchKeyboardButton.setAlpha(allowLetters ? 1f : 0.5f);
        }
        if (recordContainer != null) {
            recordContainer.setEnabled(!busy);
        }
    }

    /**
     * One line above the wave. The style chip is always the leftmost element,
     * so the chosen variant stays visible while recording and while the text
     * is recognized or processed. The state (timer, icon, message) follows it;
     * action and settings stay on the right.
     */
    private void updateStatusRow() {
        if (statusView == null || styleChipView == null) return;
        boolean streamingEnabled = StreamingSettings.enabled(this);
        boolean enabled = PostProcessingSettings.isEnabled(this);
        boolean noModel = !isRecording && (streamingEnabled
                ? !StreamingSettings.hasModel(this)
                : !ModelStore.hasAnyModel(this));
        CharSequence chip = VariantStore.shortLabel(this, VariantStore.getSelected(this));
        int dot;
        if (noModel || (enabled && !PostProcessingSettings.isConfigured(this))) {
            dot = uiColor(R.color.status_warn);
        } else if (!enabled) {
            dot = MaterialColors.getColor(statusView,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        } else {
            dot = uiColor(R.color.status_ok);
        }
        int icon = 0;
        int iconColor = dot;
        int textColor = MaterialColors.getColor(statusView,
                com.google.android.material.R.attr.colorOnSurface, 0xFF17181C);
        int pillColor = Color.TRANSPARENT;
        String text = "";
        boolean chevron = false;
        int action = ACTION_NONE;
        int actionIcon = 0;
        String actionDesc = null;
        String stateDescription = null;

        if (isRecording) {
            if (micSilenceMonitor.isCurrentlySilenced()) {
                text = getString(R.string.voice_mic_busy);
                icon = R.drawable.ic_error;
                iconColor = uiColor(R.color.status_warn);
                textColor = iconColor;
                pillColor = withAlpha(iconColor, 0.16f);
                action = ACTION_CANCEL;
                actionIcon = R.drawable.ic_close;
                actionDesc = getString(R.string.ime_cancel);
                stateDescription = text;
            } else {
                long elapsed = Math.max(0, SystemClock.elapsedRealtime() - recordingStartedAt) / 1000;
                text = getString(R.string.ime_listening_timer,
                        String.format(Locale.getDefault(), "%d:%02d", elapsed / 60, elapsed % 60));
                icon = R.drawable.ic_mic;
                iconColor = uiColor(R.color.wave_rec_start);
                pillColor = withAlpha(iconColor, 0.16f);
                action = ACTION_CANCEL;
                actionIcon = R.drawable.ic_close;
                actionDesc = getString(R.string.ime_cancel);
                stateDescription = getString(R.string.ime_status_recording, text);
            }
        } else if (postProcessingActive) {
            text = getString(R.string.ime_processing_short);
            icon = R.drawable.ic_sparkles;
            iconColor = uiColor(R.color.wave_ai_start);
            textColor = iconColor;
            pillColor = withAlpha(iconColor, viewIsNight ? 0.18f : 0.13f);
            action = ACTION_CANCEL;
            actionIcon = R.drawable.ic_close;
            actionDesc = getString(R.string.ime_cancel);
            stateDescription = getString(R.string.ime_processing_text);
        } else if (awaitingTranscript) {
            text = getString(R.string.ime_recognizing);
            icon = R.drawable.ic_waveform;
            iconColor = uiColor(R.color.wave_asr_start);
            textColor = iconColor;
            pillColor = withAlpha(iconColor, viewIsNight ? 0.18f : 0.13f);
            action = ACTION_CANCEL;
            actionIcon = R.drawable.ic_close;
            actionDesc = getString(R.string.ime_cancel);
            stateDescription = text;
        } else if (noticeKind == NOTICE_SUCCESS) {
            text = getString(R.string.ime_done_short);
            icon = R.drawable.ic_check_circle;
            iconColor = uiColor(R.color.status_ok);
            textColor = iconColor;
            pillColor = withAlpha(iconColor, 0.15f);
            chevron = true;
            stateDescription = getString(R.string.ime_done);
        } else if (noticeKind == NOTICE_ERROR) {
            text = noticeText != null ? noticeText : getString(R.string.ime_failed);
            icon = R.drawable.ic_error;
            iconColor = uiColor(R.color.status_warn);
            textColor = iconColor;
            pillColor = withAlpha(iconColor, 0.16f);
            chevron = true;
            if (retryAvailable) {
                action = ACTION_RETRY;
                actionIcon = R.drawable.ic_refresh;
                actionDesc = getString(retryKind == RETRY_TRANSLATION
                        ? R.string.ime_retry_translation : R.string.ime_retry);
            }
            stateDescription = text;
        } else if (noticeKind == NOTICE_INFO) {
            text = noticeText != null ? noticeText : getString(R.string.ime_done);
            pillColor = MaterialColors.getColor(statusView,
                    com.google.android.material.R.attr.colorSurfaceContainerHigh, 0xFFEFEFE9);
            chevron = true;
            stateDescription = text;
        } else if (noModel) {
            text = getString(R.string.no_model_title);
            icon = R.drawable.ic_error;
            iconColor = uiColor(R.color.status_warn);
            textColor = iconColor;
            pillColor = withAlpha(iconColor, 0.16f);
            chevron = true;
            stateDescription = text;
        } else if (!hasMicPermission()) {
            text = getString(R.string.ime_need_mic);
            icon = R.drawable.ic_error;
            iconColor = uiColor(R.color.status_warn);
            textColor = iconColor;
            pillColor = withAlpha(iconColor, 0.16f);
            chevron = true;
            stateDescription = text;
        } else {
            chevron = true;
            if (!enabled) {
                text = getString(R.string.ime_mode_local);
                icon = R.drawable.ic_shield;
                iconColor = MaterialColors.getColor(statusView,
                        com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
                textColor = iconColor;
                stateDescription = text;
            } else if (!PostProcessingSettings.isConfigured(this)) {
                text = getString(R.string.ime_mode_unconfigured);
                icon = R.drawable.ic_error;
                iconColor = uiColor(R.color.status_warn);
                textColor = iconColor;
                pillColor = withAlpha(iconColor, 0.16f);
                stateDescription = text;
            } else {
                text = getString(R.string.ime_mode_server);
                icon = R.drawable.ic_sparkles;
                iconColor = uiColor(R.color.wave_ai_start);
                textColor = iconColor;
                pillColor = withAlpha(iconColor, viewIsNight ? 0.18f : 0.12f);
                stateDescription = text;
            }
        }

        boolean stateVisible = icon != 0 || !text.isEmpty();
        styleChipView.setText(chip);
        statusView.setText(text);
        statusView.setTextColor(textColor);
        statusView.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        if (statusDot != null) {
            // The dot belongs to the chip and always answers "will this text
            // be processed, and is the server ready?".
            statusDot.setVisibility(View.VISIBLE);
            statusDot.setBackgroundTintList(ColorStateList.valueOf(dot));
        }
        if (statusIcon != null) {
            statusIcon.setVisibility(icon == 0 ? View.GONE : View.VISIBLE);
            if (icon != 0) {
                statusIcon.setImageResource(icon);
                statusIcon.setColorFilter(iconColor);
            }
        }
        if (stateGroup != null) {
            stateGroup.setVisibility(stateVisible ? View.VISIBLE : View.GONE);
            stateGroup.setContentDescription(stateDescription);
            if (stateVisible && pillColor != Color.TRANSPARENT) {
                GradientDrawable pill = new GradientDrawable();
                pill.setCornerRadius(dp(99));
                pill.setColor(pillColor);
                stateGroup.setBackground(pill);
                stateGroup.setPadding(dp(9), 0, dp(10), 0);
            } else {
                stateGroup.setBackground(null);
                stateGroup.setPadding(dp(4), 0, dp(4), 0);
            }
        }
        if (statusChevron != null) {
            statusChevron.setVisibility(chevron ? View.VISIBLE : View.GONE);
        }
        if (statusGroup != null) {
            // The chip opens the style panel whenever the chevron promises
            // it. Recording, recognition and processing lock the style, so the
            // chip stays readable but does not react to a tap. After insertion,
            // a failure or a message the list is available again.
            statusGroup.setClickable(chevron);
            statusGroup.setContentDescription(chipDescription());
        }
        actionKind = action;
        if (actionButton != null) {
            actionButton.setVisibility(action == ACTION_NONE ? View.GONE : View.VISIBLE);
            if (actionIcon != 0) {
                ((ImageView) actionButton).setImageResource(actionIcon);
                actionButton.setContentDescription(actionDesc);
            }
        }
        if (letterKeyboard != null) {
            boolean showOnLetters = postProcessingActive
                    || noticeKind == NOTICE_ERROR
                    || noticeKind == NOTICE_SUCCESS
                    || noticeKind == NOTICE_INFO;
            if (showOnLetters) {
                String letterStatusText = text.isEmpty() && postProcessingActive
                        ? getString(R.string.ime_processing_short)
                        : text;
                letterKeyboard.setStatusOverlay(dot, chip, icon, iconColor, letterStatusText,
                        pillColor, textColor,
                        actionIcon, actionDesc, action == ACTION_NONE ? null : this::onActionClicked);
            } else {
                letterKeyboard.clearStatusOverlay();
            }
        }
    }

    private void updateRecoveryPanel() {
        if (recoveryPanel == null || waveform == null) return;
        boolean busy = isRecording || awaitingTranscript || postProcessingActive;
        if (busy) {
            recoveryPanel.setVisibility(View.GONE);
            waveform.setVisibility(View.VISIBLE);
            return;
        }
        boolean streamingEnabled = StreamingSettings.enabled(this);
        boolean noModel = streamingEnabled
                ? !StreamingSettings.hasModel(this) : !ModelStore.hasAnyModel(this);
        boolean unconfiguredIdle = recoveryKind == RECOVERY_NONE
                && noticeKind == NOTICE_NONE
                && !noModel && hasMicPermission()
                && PostProcessingSettings.isEnabled(this)
                && !PostProcessingSettings.isConfigured(this);

        if (recoveryKind == RECOVERY_NONE && !unconfiguredIdle) {
            recoveryPanel.setVisibility(View.GONE);
            waveform.setVisibility(View.VISIBLE);
            return;
        }

        waveform.setVisibility(View.GONE);
        recoveryPanel.setVisibility(View.VISIBLE);
        if (recoveryKind == RECOVERY_RAW_IN_FIELD && retryAvailable && retryKind == RETRY_PROCESSING) {
            recoveryTitle.setText(R.string.ime_recovery_raw_title);
            recoverySubtitle.setVisibility(View.GONE);
            recoveryButton.setVisibility(View.VISIBLE);
            recoveryButton.setText(R.string.ime_retry);
        } else if (recoveryKind == RECOVERY_STYLED_IN_FIELD && retryAvailable && retryKind == RETRY_TRANSLATION) {
            recoveryTitle.setText(R.string.ime_recovery_styled_title);
            recoverySubtitle.setVisibility(View.GONE);
            recoveryButton.setVisibility(View.VISIBLE);
            recoveryButton.setText(R.string.ime_retry_translation);
        } else if (recoveryKind == RECOVERY_FIELD_CHANGED) {
            recoveryTitle.setText(R.string.ime_recovery_moved_title);
            recoverySubtitle.setText(R.string.ime_recovery_moved_sub);
            recoverySubtitle.setVisibility(View.VISIBLE);
            recoveryButton.setVisibility(View.GONE);
        } else if (recoveryKind == RECOVERY_DEFERRED) {
            recoveryTitle.setText(R.string.ime_recovery_deferred_title);
            recoverySubtitle.setText(R.string.ime_recovery_deferred_sub);
            recoverySubtitle.setVisibility(View.VISIBLE);
            recoveryButton.setVisibility(View.GONE);
        } else {
            recoveryTitle.setText(R.string.ime_recovery_unconfigured_title);
            recoverySubtitle.setText(R.string.ime_recovery_unconfigured_sub);
            recoverySubtitle.setVisibility(View.VISIBLE);
            recoveryButton.setVisibility(View.GONE);
        }
    }

    /** TalkBack wording for the chip; the chip itself shows number and icon. */
    private String chipDescription() {
        int index = VariantStore.getSelected(this);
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

            PostProcessor.Config config = dictationConfig != null
                    ? dictationConfig : PostProcessor.Config.freeze(this);
            // The switch is locked during a capture; this also covers a change
            // made from another screen while the text was being recognised.
            if (!config.enabled || !PostProcessingSettings.isEnabled(this)) {
                deliverDictationText(text, seq, targetEditor);
                return;
            }
            if (!config.isConfigured()) {
                deliverDictationText(text, seq, targetEditor);
                showNotice(getString(R.string.ime_not_configured));
                return;
            }
            startPostProcessing(text, seq, targetEditor, null, config, null);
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
                || !PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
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

            if (streamingText != null && "disabled".equals(error)) {
                finishDictationUi();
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
                    showNotice(postProcessingFailure(error, config.timeoutMs));
                }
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
                    showNotice(getString(R.string.ime_empty));
                } else if (PostProcessingLogic.isFillerOnly(rawText)) {
                    handleNoSpeech();
                } else {
                    if (deliverDictationText(rawText, seq, target)) {
                        rememberRetry(rawText, target, streamingText, config);
                        recoveryKind = RECOVERY_RAW_IN_FIELD;
                        showNotice(getString(R.string.ime_empty));
                    }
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
                        rememberTranslationRetry(cleaned, target, streamingText, config);
                        recoveryKind = RECOVERY_STYLED_IN_FIELD;
                    }
                    if (!windowVisible) {
                        android.widget.Toast.makeText(getApplicationContext(), R.string.translation_failed,
                                android.widget.Toast.LENGTH_LONG).show();
                    } else {
                        showNotice(getString(R.string.translation_failed));
                    }
                }
            }
        };
        postProcessingTask = streamingText == null
                ? PostProcessor.run(rawText, config, callback)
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
            if (streamingText == null && removeInserted(ic, inserted) != null) {
                commitTranscribedText(ic, info, text);
                finishDictationUi();
                return true;
            }
            if (streamingText != null && targetInputSession == inputSession) {
                String replacement = streamingText.replace(ic, text);
                if (replacement != null) {
                    committedText = replacement;
                    selectCommittedText(ic, replacement);
                    finishDictationUi();
                    return true;
                }
            }
        }
        finishDictationUi();
        clearRetry();
        recoveryKind = RECOVERY_FIELD_CHANGED;
        showNotice(getString(R.string.ime_field_changed));
        return false;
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
            commitTranscribedText(ic, info, text);
            finishDictationUi();
            return true;
        }

        if (editorActive) {
            finishDictationUi();
            clearRetry();
            recoveryKind = RECOVERY_FIELD_CHANGED;
            showNotice(getString(R.string.ime_field_changed));
            return false;
        }

        // No editor is focused right now (common on long transcribes where a
        // web field in Firefox/Gemini dropped focus while we processed audio).
        // Hold the text for the same field instead of losing it.
        pendingCommitText = text;
        pendingCommitRaw = rawFallback;
        pendingCommitEpoch = PostProcessingSettings.getConsentEpoch(this);
        pendingCommitTarget = target;
        pendingCommitSession = targetInputSession;
        finishDictationUi();
        clearRetry();
        recoveryKind = RECOVERY_DEFERRED;
        showNotice(getString(R.string.ime_deferred));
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
        showNotice(getString(micBusy ? R.string.voice_mic_busy : R.string.voice_no_speech));
    }

    private void finishDictationUi() {
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        awaitingTranscript = false;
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
            if (recoveryKind != RECOVERY_DEFERRED || pendingCommitText == null) {
                recoveryKind = RECOVERY_NONE;
            }
            lastStatus = "Ready";
            updateUiState();
        }, timeoutMs);
    }

    private void showNotice(String message) {
        setNotice(NOTICE_ERROR, message, 8000);
    }

    /** Starts a new dictation and makes every older result stale. */
    private void beginDictation() {
        dictationSeq++;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        committedText = null;
        recoveryKind = RECOVERY_NONE;
        clearRetry();
        cancelPostProcessing();
        targetEditor = EditorTarget.from(getCurrentInputEditorInfo());
        targetInputSession = inputSession;
        // The variant and the server settings belong to this dictation. A
        // change made in the panel while it runs must not rewrite the request.
        dictationConfig = PostProcessor.Config.freeze(this);
    }

    /** Cancels the current dictation and every late result it could produce. */
    private void invalidateDictation() {
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        dictationSeq++;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        committedText = null;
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

    // Commits transcribed text into the active input connection with context-aware
    // boundary spacing, optionally selecting it afterwards (select_transcription).
    private void commitTranscribedText(InputConnection ic, EditorInfo info, String rawText) {
        String trimmed = rawText == null ? "" : rawText.trim();
        CharSequence before = ic.getTextBeforeCursor(1, 0);
        CharSequence after = ic.getTextAfterCursor(1, 0);
        boolean autoSpace = info == null || DictationSpacing.supportsAutoSpacing(info.inputType);
        String committed = DictationSpacing.format(before, trimmed, after, autoSpace);
        ic.commitText(committed, 1);
        committedText = committed;
        selectCommittedText(ic, committed);
    }

    private void selectCommittedText(InputConnection ic, String committed) {
        if (new File(getFilesDir(), "select_transcription").exists()) {
            android.view.inputmethod.ExtractedText et = ic.getExtractedText(
                new android.view.inputmethod.ExtractedTextRequest(), 0);
            if (et != null) {
                int end = et.startOffset + et.selectionStart;
                int start = end - committed.length();
                if (start >= 0) {
                    ic.setSelection(start, end);
                }
            }
        }
    }

    // Commits text that finished transcribing while no field was focused. Called
    // from onStartInputView when an editor (and a live input connection) is
    // available again. Only the field the dictation started in may receive it.
    private void flushPendingText() {
        if (pendingCommitText == null) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null) return;

        EditorInfo info = getCurrentInputEditorInfo();
        if (!isSameField(pendingCommitTarget, info, pendingCommitSession)) {
            pendingCommitText = null;
            pendingCommitRaw = null;
            pendingCommitEpoch = -1L;
            pendingCommitTarget = null;
            pendingCommitSession = -1;
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        // Consent may have changed while the text waited for the field, also
        // off and back on. In that case the raw transcript is inserted, not
        // the answer.
        String text = pendingCommitRaw != null
                && !PostProcessingSettings.isConsentCurrent(this, pendingCommitEpoch)
                ? pendingCommitRaw : pendingCommitText;
        commitTranscribedText(ic, info, text);
        pendingCommitText = null;
        pendingCommitRaw = null;
        pendingCommitEpoch = -1L;
        pendingCommitTarget = null;
        pendingCommitSession = -1;
        if (recoveryKind == RECOVERY_DEFERRED) {
            recoveryKind = RECOVERY_NONE;
            if (noticeKind == NOTICE_ERROR) {
                noticeKind = NOTICE_NONE;
                noticeText = null;
            }
            updateUiState();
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
