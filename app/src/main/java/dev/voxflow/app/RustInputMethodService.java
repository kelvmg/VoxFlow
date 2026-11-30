package dev.voxflow.app;

import android.inputmethodservice.InputMethodService;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.view.MotionEvent;
import android.view.inputmethod.EditorInfo;
import android.content.res.ColorStateList;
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
    private View statusGroup;
    private View statusDot;
    private ImageView statusIcon;
    private View statusChevron;
    private View actionButton;
    private View settingsButton;
    private View recordContainer;
    private ImageView micIcon;
    private ProgressBar recordProgress;
    private WaveformView waveform;
    private View backspaceButton;
    private View spaceButton;
    private View enterButton;
    private View switchKeyboardButton;
    private View inputView;
    private LinearLayout mainPanel;
    private StylePanelController styleController;
    // Night flag the current input view was inflated with, so it can be rebuilt
    // if the theme preference changes while this process stays alive.
    private boolean viewIsNight = false;
    private Handler mainHandler;
    private boolean isRecording = false;
    private boolean pendingSwitchBack = false;
    private String lastStatus = "Initializing...";

    private static final int ACTION_NONE = 0;
    private static final int ACTION_CANCEL = 1;
    private static final int ACTION_UNDO = 2;
    private static final int ACTION_RETRY = 3;
    private int actionKind = ACTION_NONE;

    private static final int NOTICE_NONE = 0;
    private static final int NOTICE_INFO = 1;
    private static final int NOTICE_SUCCESS = 2;
    private static final int NOTICE_ERROR = 3;
    private int noticeKind = NOTICE_NONE;
    private String noticeText;
    // While the success notice is newer than this, the round button shows a
    // check. Then it goes back to the microphone: the check is a receipt, not
    // a locked state, and the next dictation must be one obvious tap away.
    private long doneVisualUntil = 0;
    private static final long DONE_BUTTON_MS = 2200;
    private static final long SUCCESS_NOTICE_MS = 15000;
    private boolean undoAvailable = false;
    private String undoInserted;
    private String undoRaw;
    private EditorTarget undoTarget;
    private int undoSession = -1;
    private String committedText;
    private boolean retryAvailable = false;
    private String retryRaw;
    private EditorTarget retryTarget;
    private int retrySession = -1;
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
    private Runnable spaceRepeatRunnable;
    private final AudioFocusPauser audioPauser = new AudioFocusPauser();
    private boolean pauseAudioActive = false;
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
    // Bumped when a new dictation starts, so an old "notice" cannot reset the
    // status line over the new state.
    private int noticeToken = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        mainHandler = new Handler(Looper.getMainLooper());
        Log.d(TAG, "Service onCreate");
        try {
            initNative(this);
        } catch (Throwable t) {
            // Native may be unavailable (e.g. wrong-ABI emulator); don't crash the IME.
            Log.e(TAG, "Error in initNative", t);
        }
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
            statusGroup = view.findViewById(R.id.ime_status_group);
            statusDot = view.findViewById(R.id.ime_status_dot);
            statusIcon = view.findViewById(R.id.ime_status_icon);
            statusChevron = view.findViewById(R.id.ime_status_chevron);
            actionButton = view.findViewById(R.id.ime_action);
            settingsButton = view.findViewById(R.id.ime_settings);
            recordContainer = view.findViewById(R.id.ime_record_container);
            micIcon = view.findViewById(R.id.ime_mic_icon);
            recordProgress = view.findViewById(R.id.ime_record_progress);
            waveform = view.findViewById(R.id.ime_waveform);
            backspaceButton = view.findViewById(R.id.ime_backspace);
            spaceButton = view.findViewById(R.id.ime_space);
            enterButton = view.findViewById(R.id.ime_enter);
            switchKeyboardButton = view.findViewById(R.id.ime_switch_keyboard);
            mainPanel = view.findViewById(R.id.ime_panel_main);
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

            statusGroup.setOnClickListener(v -> openStylePanel());
            actionButton.setOnClickListener(v -> onActionClicked());
            settingsButton.setOnClickListener(v -> openAppSettings());

            installTouchTargets(view);

            switchKeyboardButton.setOnClickListener(v -> {
                if (isRecording) {
                    pendingSwitchBack = true;
                    finishCapture();
                } else {
                    switchAwayFromVoiceKeyboard();
                }
            });

            // Key repeat runnable for backspace
            backspaceRepeatRunnable = new Runnable() {
                @Override
                public void run() {
                    deleteBackward();
                    mainHandler.postDelayed(this, REPEAT_INTERVAL);
                }
            };

            // Key repeat runnable for space
            spaceRepeatRunnable = new Runnable() {
                @Override
                public void run() {
                    insertSpace();
                    mainHandler.postDelayed(this, REPEAT_INTERVAL);
                }
            };

            // Touch drives the key repeat; the click listeners serve
            // activation without touch (TalkBack, Switch Access, Voice Access),
            // which calls performClick and never sends touch events.
            backspaceButton.setOnTouchListener((v, event) -> {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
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

            spaceButton.setOnTouchListener((v, event) -> {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        insertSpace();
                        mainHandler.postDelayed(spaceRepeatRunnable, REPEAT_INITIAL_DELAY);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        mainHandler.removeCallbacks(spaceRepeatRunnable);
                        return true;
                }
                return false;
            });
            spaceButton.setOnClickListener(v -> insertSpace());

            enterButton.setOnClickListener(v -> {
                InputConnection ic = getCurrentInputConnection();
                if (ic != null) {
                    android.view.inputmethod.EditorInfo editorInfo = getCurrentInputEditorInfo();
                    if (editorInfo == null) {
                        ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER));
                        ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER));
                        return;
                    }
                    int imeOptions = editorInfo.imeOptions;
                    int action = imeOptions & android.view.inputmethod.EditorInfo.IME_MASK_ACTION;
                    boolean noEnterAction = (imeOptions & android.view.inputmethod.EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0;

                    // If the editor flags IME_FLAG_NO_ENTER_ACTION (e.g. multi-line fields in
                    // messaging apps like Signal), or if there's no meaningful action, insert a
                    // newline. Otherwise perform the editor action (Go, Search, Send, etc.).
                    if (!noEnterAction && (
                            action == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
                            action == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH ||
                            action == android.view.inputmethod.EditorInfo.IME_ACTION_SEND ||
                            action == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT)) {
                        ic.performEditorAction(action);
                    } else {
                        ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_ENTER));
                        ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_ENTER));
                    }
                }
            });

            recordContainer.setOnClickListener(v -> {
                if (!recordContainer.isEnabled()) return;

                // Check microphone permission
                if (!hasMicPermission()) {
                    // An IME cannot show the permission dialog itself. Open the
                    // app, which asks for the microphone right away.
                    openAppForMicPermission();
                    return;
                }

                if (!isRecording && !ModelStore.hasAnyModel(this)) {
                    updateUiState();
                    return;
                }

                if (isRecording) {
                    finishCapture();
                } else {
                    beginDictation();
                    if (isPauseAudioEnabled()) {
                        audioPauser.request(this);
                        pauseAudioActive = true;
                    }
                    startRecording(dictationSeq);
                    updateRecordButtonUI(true);
                }
            });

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
            main.add(mainPanel, actionButton, 44);
            main.add(mainPanel, settingsButton, 44);
            main.install(mainPanel);
        }
    }

    /** Opens the style panel, but never in the middle of a dictation. */
    private void openStylePanel() {
        if (styleController == null) return;
        if (isRecording || awaitingTranscript || postProcessingActive) return;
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
            case ACTION_UNDO:
                undoProcessedText();
                break;
            case ACTION_RETRY:
                retryProcessing();
                break;
            default:
                break;
        }
    }

    private void cancelCurrent() {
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
            invalidateDictation();
            awaitingTranscript = false;
            updateRecordButtonUI(false);
            updateUiState();
        }
    }

    /**
     * Puts the raw transcript back in place of the processed one. Only when the
     * same field is still focused and the inserted fragment is untouched right
     * before the cursor; otherwise the replacement could eat someone else's
     * text, so it is refused with a notice.
     */
    private void undoProcessedText() {
        if (!undoAvailable || undoInserted == null || undoRaw == null) return;
        InputConnection ic = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        // The session can change when the host restarts input after the insert
        // (some editors do that on every text change). Do not refuse the undo
        // for that alone: the fragment itself is checked right below.
        if (ic == null || !inputActive || !isTextEditor(info)
                || undoTarget == null || !undoTarget.matches(info)) {
            clearUndo();
            showNotice(getString(R.string.ime_undo_field));
            return;
        }
        if (removeInserted(ic, undoInserted) == null) {
            if (!isSameField(undoTarget, info, undoSession)) {
                clearUndo();
                showNotice(getString(R.string.ime_undo_field));
                return;
            }
            // The same field is focused, so the text is still there, but the
            // cursor is not right after it. Keep the undo and say what to do
            // instead of claiming that the field changed and dropping it.
            showNotice(getString(R.string.ime_undo_cursor));
            return;
        }
        String raw = undoRaw;
        clearUndo();
        committedText = null;
        if (raw != null) {
            Log.d(TAG, "undo: restored rawLen=" + raw.length());
            // The processed fragment carried a trailing separator so text that
            // followed it stayed apart. Restore the same separator, otherwise
            // the returned words glue to the next word in the field.
            commitTranscribedText(ic, raw.endsWith(" ") ? raw : raw + " ");
        }
        showSuccess(getString(R.string.ime_undo_done));
    }

    private void retryProcessing() {
        if (!retryAvailable || retryRaw == null) return;
        InputConnection ic = getCurrentInputConnection();
        if (ic == null || !editorStillSame(retryTarget, retrySession)) {
            clearRetry();
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        String inserted = committedText;
        if (inserted == null) {
            clearRetry();
            showNotice(getString(R.string.ime_field_changed));
            return;
        }
        String raw = retryRaw;
        EditorTarget target = retryTarget;
        clearRetry();
        setNotice(NOTICE_NONE, null, 0);
        // Keep the raw transcript in the field until the new answer is ready:
        // a cancelled or failed retry must not leave the user with an empty
        // field.
        startPostProcessing(raw, dictationSeq, target, inserted);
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

    private void clearUndo() {
        undoAvailable = false;
        undoInserted = null;
        undoRaw = null;
        undoTarget = null;
        undoSession = -1;
    }

    private void clearRetry() {
        retryAvailable = false;
        retryRaw = null;
        retryTarget = null;
        retrySession = -1;
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static int withAlpha(int color, float alpha) {
        return Color.argb(Math.round(255 * alpha), Color.red(color),
                Color.green(color), Color.blue(color));
    }

    private void deleteBackward() {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_DEL));
            ic.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_DEL));
        }
    }

    private void insertSpace() {
        InputConnection ic = getCurrentInputConnection();
        if (ic != null) {
            ic.commitText(" ", 1);
        }
    }

    /**
     * Stops capture and hands the audio to transcription. Audio focus is
     * released right away, so paused media can resume while the (possibly
     * long) transcription runs.
     */
    private void finishCapture() {
        if (!isRecording) return;
        // The text callback may arrive after the user has already moved on.
        // Remember which dictation it belongs to.
        pendingTranscriptSeq = dictationSeq;
        awaitingTranscript = true;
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

    /**
     * Leaves the voice keyboard. There is no previous keyboard when ours was
     * picked in the system settings (common on Android TV) or after the input
     * method history was reset; then fall back to the next enabled keyboard,
     * and finally to the system picker, so the button never does nothing.
     */
    private void switchAwayFromVoiceKeyboard() {
        if (switchToLastKeyboard() || switchToNextKeyboard()) return;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm != null) imm.showInputMethodPicker();
    }

    // InputMethodService#switchToPreviousInputMethod / #switchToNextInputMethod
    // only exist since API 28; older versions take the window token.
    @SuppressWarnings("deprecation")
    private boolean switchToLastKeyboard() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return switchToPreviousInputMethod();
            }
            IBinder token = imeWindowToken();
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            return token != null && imm != null && imm.switchToLastInputMethod(token);
        } catch (RuntimeException e) {
            Log.w(TAG, "switching to the previous keyboard failed", e);
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    private boolean switchToNextKeyboard() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                return switchToNextInputMethod(false);
            }
            IBinder token = imeWindowToken();
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            return token != null && imm != null && imm.switchToNextInputMethod(token, false);
        } catch (RuntimeException e) {
            Log.w(TAG, "switching to the next keyboard failed", e);
            return false;
        }
    }

    private IBinder imeWindowToken() {
        android.app.Dialog window = getWindow();
        if (window == null || window.getWindow() == null) return null;
        return window.getWindow().getAttributes().token;
    }

    @Override
    public void onWindowShown() {
        super.onWindowShown();
        boolean wasVisible = windowVisible;
        windowVisible = true;
        if (isRecording) {
            // A background recording is still running (record-in-background
            // setting): restore the recording UI.
            updateRecordButtonUI(true);
            return;
        }
        if (wasVisible) {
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
                beginDictation();
                if (isPauseAudioEnabled()) {
                    audioPauser.request(this);
                    pauseAudioActive = true;
                }
                startRecording(dictationSeq);
                updateRecordButtonUI(true);
            }
        }
    }

    @Override
    public void onWindowHidden() {
        super.onWindowHidden();
        windowVisible = false;
        if (!isRecording && (awaitingTranscript || postProcessingActive) && isStopOnHideEnabled()) {
            // "Stop on hide" also means: do not paste a result after the user
            // has left the field. This covers the gap between stopping the
            // recording and the transcript arriving, before post-processing
            // has started.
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
        inputSession++;
        inputActive = isTextEditor(attribute);

        // A field change makes both an in-flight clean-up and text deferred for
        // the previous field stale. Drop them instead of pasting into whatever
        // is focused now.
        if (inputActive && postProcessingTask != null && targetEditor != null
                && !isSameField(targetEditor, attribute, targetInputSession)) {
            cancelPostProcessing();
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
            showNotice(getString(R.string.ime_field_changed));
        }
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
        inputActive = true;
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
        // A field is focused and the input connection is live again — commit any
        // text that finished transcribing while nothing was focused.
        flushPendingText();
    }

    @Override
    public void onFinishInput() {
        super.onFinishInput();
        inputActive = false;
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

    /**
     * Paints the round button for the current state: accent microphone when
     * idle, red stop while recording, spinner while text is on its way, green
     * check after a processed insert, amber warning after a failure.
     */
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

    private void updateRecordVisual() {
        if (recordContainer == null || micIcon == null) return;
        boolean busy = awaitingTranscript || postProcessingActive;
        int circle;
        int iconTint;
        int icon = R.drawable.ic_mic;
        boolean showProgress = false;
        int onStatusColor = viewIsNight ? 0xFF17171A : 0xFFFFFFFF;
        if (isRecording) {
            circle = getColor(R.color.record_red);
            iconTint = onStatusColor;
            icon = R.drawable.ic_stop;
        } else if (busy) {
            circle = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorPrimaryContainer, 0xFFD7FF4F);
            iconTint = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorOnPrimaryContainer, 0xFF14161A);
            showProgress = true;
        } else if (noticeKind == NOTICE_ERROR) {
            circle = getColor(R.color.status_warn);
            iconTint = onStatusColor;
            icon = R.drawable.ic_error;
        } else if (noticeKind == NOTICE_SUCCESS
                && SystemClock.elapsedRealtime() < doneVisualUntil) {
            circle = getColor(R.color.status_ok);
            iconTint = onStatusColor;
            icon = R.drawable.ic_check;
        } else if (!hasMicPermission()) {
            circle = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorSurfaceContainerHighest, 0xFFE4E4DC);
            iconTint = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5C5F66);
            icon = R.drawable.ic_mic_off;
        } else {
            circle = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorPrimaryContainer, 0xFFD7FF4F);
            iconTint = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorOnPrimaryContainer, 0xFF14161A);
        }
        recordContainer.setBackgroundTintList(ColorStateList.valueOf(circle));
        recordContainer.setContentDescription(getString(
                isRecording ? R.string.ime_tap_to_stop
                        : hasMicPermission() ? R.string.ime_tap_to_record
                        : R.string.ime_need_mic));
        micIcon.setImageResource(icon);
        micIcon.setColorFilter(iconTint);
        micIcon.setVisibility(showProgress ? View.GONE : View.VISIBLE);
        if (recordProgress != null) {
            recordProgress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) {
                recordProgress.setIndeterminateTintList(ColorStateList.valueOf(iconTint));
            }
        }
        if (waveform != null) {
            waveform.setBarColor(isRecording
                    ? getColor(R.color.record_red)
                    : MaterialColors.getColor(waveform,
                            com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96));
        }
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        cancelPostProcessing();
        cleanupNative(this);
        releaseAudioFocus();
    }

    // Native methods
    private native void initNative(RustInputMethodService service);
    private native void cleanupNative(RustInputMethodService self);
    // The dictation number is echoed back with the transcript so a late
    // result from an aborted dictation can never be used for a newer one.
    private native void startRecording(int captureId);
    private native void stopRecording();
    private native void cancelRecording();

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
            if (pendingSwitchBack && failed) {
                pendingSwitchBack = false;
                switchAwayFromVoiceKeyboard();
            }
        });
    }

    private void updateUiState() {
        if (statusView == null) return;
        updateStatusRow();
        updateRecordVisual();
        // Disable only while busy. After an error the button stays usable:
        // most errors are transient (no audio, storage was full while
        // extracting the model, mic busy), and the next attempt retries.
        boolean busy = awaitingTranscript || postProcessingActive;
        if (recordContainer != null) {
            recordContainer.setEnabled(!busy);
        }
    }

    /**
     * One line above the wave: state on the left, action and settings on the
     * right. Busy states are shown by an icon and, while recording, the timer;
     * the words that used to repeat "recognizing" and "processing" are gone.
     * Results keep a short word because the reason matters there.
     */
    private void updateStatusRow() {
        if (statusView == null) return;
        boolean enabled = PostProcessingSettings.isEnabled(this);
        boolean noModel = !isRecording && !ModelStore.hasAnyModel(this);
        int dot;
        int icon = 0;
        int textColor = MaterialColors.getColor(statusView,
                com.google.android.material.R.attr.colorOnSurface, 0xFF17181C);
        String text;
        boolean chevron = false;
        int action = ACTION_NONE;
        int actionIcon = 0;
        String actionDesc = null;

        if (isRecording) {
            dot = getColor(R.color.record_red);
            long elapsed = Math.max(0, SystemClock.elapsedRealtime() - recordingStartedAt) / 1000;
            text = getString(R.string.ime_listening_timer,
                    String.format(Locale.getDefault(), "%d:%02d", elapsed / 60, elapsed % 60));
            icon = R.drawable.ic_mic;
            action = ACTION_CANCEL;
            actionIcon = R.drawable.ic_close;
            actionDesc = getString(R.string.ime_cancel);
        } else if (postProcessingActive) {
            dot = getColor(R.color.status_busy);
            text = "";
            icon = R.drawable.ic_sparkles;
            action = ACTION_CANCEL;
            actionIcon = R.drawable.ic_close;
            actionDesc = getString(R.string.ime_cancel);
        } else if (awaitingTranscript) {
            dot = getColor(R.color.status_busy);
            text = "";
            icon = R.drawable.ic_waveform;
            action = ACTION_CANCEL;
            actionIcon = R.drawable.ic_close;
            actionDesc = getString(R.string.ime_cancel);
        } else if (noticeKind == NOTICE_SUCCESS) {
            dot = getColor(R.color.status_ok);
            text = noticeText != null ? noticeText : getString(R.string.ime_done_short);
            icon = R.drawable.ic_check_circle;
            if (undoAvailable) {
                action = ACTION_UNDO;
                actionIcon = R.drawable.ic_undo;
                actionDesc = getString(R.string.ime_undo);
            }
        } else if (noticeKind == NOTICE_ERROR) {
            dot = getColor(R.color.status_warn);
            text = noticeText != null ? noticeText : getString(R.string.ime_failed);
            icon = R.drawable.ic_error;
            if (retryAvailable) {
                action = ACTION_RETRY;
                actionIcon = R.drawable.ic_refresh;
                actionDesc = getString(R.string.ime_retry);
            } else if (undoAvailable) {
                // The undo could not run because the cursor moved. Keep the
                // arrow so the user can put the cursor back and try again.
                action = ACTION_UNDO;
                actionIcon = R.drawable.ic_undo;
                actionDesc = getString(R.string.ime_undo);
            }
        } else if (noticeKind == NOTICE_INFO) {
            dot = getColor(R.color.status_busy);
            text = noticeText != null ? noticeText : getString(R.string.ime_done);
        } else if (noModel) {
            dot = getColor(R.color.status_warn);
            text = getString(R.string.no_model_title);
            chevron = true;
        } else {
            // Idle chip: the variant number and emoji, no words. The name is
            // already on the panel tiles; a word here made the keyboard repeat
            // the settings screen. The dot shows whether processing is on.
            dot = enabled
                    ? getColor(R.color.status_busy)
                    : MaterialColors.getColor(statusView,
                            com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
            text = VariantStore.shortLabel(this, VariantStore.getSelected(this));
            chevron = true;
        }

        statusView.setText(text);
        statusView.setTextColor(textColor);
        if (statusDot != null) {
            statusDot.setVisibility(icon == 0 ? View.VISIBLE : View.GONE);
            statusDot.setBackgroundTintList(ColorStateList.valueOf(dot));
        }
        if (statusIcon != null) {
            statusIcon.setVisibility(icon == 0 ? View.GONE : View.VISIBLE);
            if (icon != 0) {
                statusIcon.setImageResource(icon);
                statusIcon.setColorFilter(dot);
            }
        }
        if (statusChevron != null) {
            statusChevron.setVisibility(chevron ? View.VISIBLE : View.GONE);
        }
        if (statusGroup != null) {
            // The row only opens the style panel when the chevron promises it;
            // during recording and processing the row is plain status, so it
            // must not react to a tap. The description names the state for
            // TalkBack, which cannot read the icon alone.
            statusGroup.setClickable(chevron);
            String description = null;
            if (chevron) {
                description = statusDescription(text);
            } else if (isRecording) {
                description = getString(R.string.ime_status_recording, text);
            } else if (postProcessingActive) {
                description = getString(R.string.ime_processing_text);
            } else if (awaitingTranscript) {
                description = getString(R.string.ime_recognizing);
            } else if (noticeKind == NOTICE_SUCCESS) {
                description = getString(R.string.ime_done);
            } else if (noticeKind == NOTICE_ERROR || noticeKind == NOTICE_INFO) {
                description = text;
            }
            statusGroup.setContentDescription(description);
        }
        actionKind = action;
        if (actionButton != null) {
            actionButton.setVisibility(action == ACTION_NONE ? View.GONE : View.VISIBLE);
            if (actionIcon != 0) {
                ((ImageView) actionButton).setImageResource(actionIcon);
                actionButton.setContentDescription(actionDesc);
            }
        }
    }

    /** TalkBack wording for the chip; the chip itself shows no words. */
    private String statusDescription(String visibleText) {
        if (!visibleText.isEmpty()) {
            return visibleText + ", " + getString(R.string.ime_style_title);
        }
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
            startPostProcessing(text, seq, targetEditor, null, config);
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
     * Runs the optional clean-up request. The raw text is kept aside: every
     * failure path (network, timeout, HTTP error, truncated or empty answer)
     * inserts it unchanged.
     */
    private void startPostProcessing(String rawText, int seq, EditorTarget target) {
        startPostProcessing(rawText, seq, target, null);
    }

    /**
     * Runs the optional clean-up request. The raw text is kept aside: every
     * failure path (network, timeout, HTTP error, truncated or empty answer)
     * leaves it in the field.
     *
     * @param replaceInserted exact fragment already in the field, when this is
     *     a retry. It is replaced only by a usable answer and stays untouched
     *     if the request fails or is cancelled.
     */
    private void startPostProcessing(String rawText, int seq, EditorTarget target,
                                     String replaceInserted) {
        startPostProcessing(rawText, seq, target, replaceInserted,
                PostProcessor.Config.freeze(this));
    }

    private void startPostProcessing(String rawText, int seq, EditorTarget target,
                                     String replaceInserted, PostProcessor.Config config) {
        if (!config.enabled
                || !PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
            // Consent was withdrawn before the request started, even if the
            // switch was turned back on: keep the raw transcript and never
            // open a connection.
            postProcessingActive = false;
            clearRetry();
            setNotice(NOTICE_NONE, null, 0);
            if (replaceInserted == null) deliverDictationText(rawText, seq, target);
            updateUiState();
            return;
        }
        postProcessingActive = true;
        clearRetry();
        setNotice(NOTICE_NONE, null, 0);
        updateUiState();

        postProcessingTask = PostProcessor.run(rawText, config, (cleaned, error) -> {
            // The callback is on the main thread already.
            if (seq != dictationSeq) {
                // Post-processing was cancelled or a new dictation started;
                // PostProcessor normally suppresses this, but check anyway.
                return;
            }
            postProcessingTask = null;
            postProcessingActive = false;

            if (error != null) {
                if (replaceInserted != null) {
                    rememberRetry(rawText, target);
                } else if (deliverDictationText(rawText, seq, target)) {
                    rememberRetry(rawText, target);
                }
                showNotice(getString(R.string.ime_failed));
                return;
            }
            // Some models answer "эээ, ммм" with the same filler sounds
            // instead of an empty string. Never insert those; if content was
            // lost, keep the raw transcript instead.
            boolean usable = cleaned != null && !cleaned.trim().isEmpty()
                    && !PostProcessingLogic.isFillerOnly(cleaned);
            if (!usable) {
                if (replaceInserted != null) {
                    rememberRetry(rawText, target);
                    showNotice(getString(R.string.ime_empty));
                } else if (PostProcessingLogic.isFillerOnly(rawText)) {
                    handleNoSpeech();
                } else {
                    if (deliverDictationText(rawText, seq, target)) {
                        rememberRetry(rawText, target);
                    }
                    showNotice(getString(R.string.ime_empty));
                }
                return;
            }
            boolean delivered = replaceInserted == null
                    ? deliverDictationText(cleaned, seq, target, rawText)
                    : replaceDictationText(cleaned, seq, target, replaceInserted);
            if (delivered) {
                rememberUndo(cleaned, rawText, target);
            }
        });
    }

    /**
     * Swaps a retried transcript for the processed answer. If the raw text was
     * edited or the field changed, nothing is deleted and the user gets a
     * notice instead.
     */
    private boolean replaceDictationText(String text, int seq, EditorTarget target,
                                         String inserted) {
        if (seq != dictationSeq) return false;
        InputConnection ic = getCurrentInputConnection();
        EditorInfo info = getCurrentInputEditorInfo();
        boolean editorActive = inputActive && ic != null && isTextEditor(info);
        if (editorActive && isSameField(target, info, targetInputSession)
                && removeInserted(ic, inserted) != null) {
            commitTranscribedText(ic, text + " ");
            finishDictationUi();
            return true;
        }
        finishDictationUi();
        clearRetry();
        showNotice(getString(R.string.ime_field_changed));
        return false;
    }

    private void rememberUndo(String inserted, String raw, EditorTarget target) {
        undoAvailable = true;
        undoInserted = committedText != null ? committedText : inserted;
        undoRaw = raw;
        undoTarget = target;
        undoSession = targetInputSession;
        clearRetry();
        setNotice(NOTICE_SUCCESS, getString(R.string.ime_done_short), SUCCESS_NOTICE_MS);
    }

    private void rememberRetry(String raw, EditorTarget target) {
        retryAvailable = true;
        retryRaw = raw;
        retryTarget = target;
        retrySession = targetInputSession;
        clearUndo();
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
            commitTranscribedText(ic, text + " ");
            finishDictationUi();
            return true;
        }

        if (editorActive) {
            finishDictationUi();
            showNotice(getString(R.string.ime_field_changed));
            return false;
        }

        // No editor is focused right now (common on long transcribes where a
        // web field in Firefox/Gemini dropped focus while we processed audio).
        // Hold the text for the same field instead of losing it.
        pendingCommitText = text + " ";
        pendingCommitRaw = rawFallback == null ? null : rawFallback + " ";
        pendingCommitEpoch = PostProcessingSettings.getConsentEpoch(this);
        pendingCommitTarget = target;
        pendingCommitSession = targetInputSession;
        finishDictationUi();
        if (!pendingSwitchBack) {
            showNotice(getString(R.string.ime_deferred));
        }
        return false;
    }

    private void handleNoSpeech() {
        awaitingTranscript = false;
        lastStatus = "Ready";
        releaseAudioFocus();
        updateRecordButtonUI(false);
        showNotice(getString(R.string.voice_no_speech));
        if (pendingSwitchBack) {
            pendingSwitchBack = false;
            switchAwayFromVoiceKeyboard();
        }
    }

    private void finishDictationUi() {
        awaitingTranscript = false;
        lastStatus = "Ready";
        releaseAudioFocus();
        updateRecordButtonUI(false);
        updateUiState();
        if (pendingSwitchBack) {
            pendingSwitchBack = false;
            switchAwayFromVoiceKeyboard();
        }
    }

    /**
     * Shows a short explanation and returns to the idle status after a few
     * seconds. The token makes sure a newer status (or a new recording) is not
     * overwritten by an older timer. Success keeps the undo arrow for a while,
     * but the round button goes back to the microphone after two seconds so
     * the next dictation never looks blocked.
     */
    private void setNotice(int kind, String text, long timeoutMs) {
        if (statusView == null) return;
        final int token = ++noticeToken;
        noticeKind = kind;
        noticeText = text;
        doneVisualUntil = kind == NOTICE_SUCCESS
                ? SystemClock.elapsedRealtime() + DONE_BUTTON_MS
                : 0;
        updateUiState();
        if (kind == NOTICE_SUCCESS) {
            mainHandler.postDelayed(() -> {
                if (token == noticeToken) updateRecordVisual();
            }, DONE_BUTTON_MS);
        }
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
            // The undo arrow lives in the success row; when the row goes back
            // to idle the arrow is gone, so the saved fragment goes with it.
            // The same applies to an error shown after a refused undo: after
            // the message disappears there is no arrow left to retry from.
            if (noticeKind == NOTICE_SUCCESS || undoAvailable) clearUndo();
            doneVisualUntil = 0;
            noticeKind = NOTICE_NONE;
            noticeText = null;
            lastStatus = "Ready";
            updateUiState();
        }, timeoutMs);
    }

    private void showNotice(String message) {
        setNotice(NOTICE_ERROR, message, 8000);
    }

    private void showSuccess(String message) {
        setNotice(NOTICE_SUCCESS, message, SUCCESS_NOTICE_MS);
    }

    /** Starts a new dictation and makes every older result stale. */
    private void beginDictation() {
        dictationSeq++;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        doneVisualUntil = 0;
        committedText = null;
        clearUndo();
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
        dictationSeq++;
        pendingTranscriptSeq = -1;
        awaitingTranscript = false;
        noticeToken++;
        noticeKind = NOTICE_NONE;
        noticeText = null;
        doneVisualUntil = 0;
        committedText = null;
        clearUndo();
        clearRetry();
        cancelPostProcessing();
    }

    private void cancelPostProcessing() {
        if (postProcessingTask != null) {
            postProcessingTask.cancel();
            postProcessingTask = null;
        }
        postProcessingActive = false;
    }

    // Commits transcribed text into the active input connection, optionally
    // selecting it afterwards (select_transcription setting).
    private void commitTranscribedText(InputConnection ic, String committed) {
        // Keep the dictation apart from a word right before the cursor
        // ("hello wor" + "Weather" must not become "hello worWeather").
        CharSequence before = ic.getTextBeforeCursor(1, 0);
        if (before != null && before.length() > 0
                && !Character.isWhitespace(before.charAt(before.length() - 1))) {
            committed = " " + committed;
        }
        ic.commitText(committed, 1);
        committedText = committed;

        if (!pendingSwitchBack && new File(getFilesDir(), "select_transcription").exists()) {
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
        commitTranscribedText(ic, text);
        pendingCommitText = null;
        pendingCommitRaw = null;
        pendingCommitEpoch = -1L;
        pendingCommitTarget = null;
        pendingCommitSession = -1;
    }

    public void onAudioLevel(float level) {
        if (waveform != null) {
            mainHandler.post(() -> waveform.setLevel(level));
        }
    }

    private boolean isPauseAudioEnabled() {
        return new File(getFilesDir(), "pause_audio").exists();
    }

    /** "Record in background" is default ON; the marker file is the opt-out. */
    private boolean isStopOnHideEnabled() {
        return new File(getFilesDir(), "stop_on_hide").exists();
    }
}
