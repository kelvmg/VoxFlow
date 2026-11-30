package dev.voxflow.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.speech.RecognizerIntent;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Voice-input panel for the {@link RecognizerIntent} entry point.
 *
 * <p>Keeps the original contract (the text is returned through the activity
 * result and the caller inserts it) but uses the same compact layout as the
 * keyboard: a status row, a live wave, one round action button and cancel.
 * The panel never inserts text itself, so a failed network request can be
 * retried or answered with the raw transcript instead of being dropped.
 */
public class RecognizeActivity extends AppCompatActivity {

    private static final String TAG = "VoxFlow";
    /** How long a keyboard gets to insert the result before it is copied. */
    private static final long CLIPBOARD_DELAY_MS = 1000;

    private static final int STATE_ERROR = 0;
    private static final int STATE_RECORDING = 1;
    private static final int STATE_RECOGNIZING = 2;
    private static final int STATE_PROCESSING = 3;

    private static final int ACTION_NONE = 0;
    private static final int ACTION_RECORD = 1;
    private static final int ACTION_RETRY_PROCESSING = 2;
    private static final int ACTION_OPEN_APP = 3;
    private static final int ACTION_OPEN_MODELS = 4;

    static {
        try {
            System.loadLibrary("c++_shared");
            System.loadLibrary("voxflow");
        } catch (UnsatisfiedLinkError e) {
            Log.e(TAG, "Failed to load native libraries", e);
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());

    private TextView status;
    private View statusGroup;
    /** Settings captured when the capture starts; a retry freezes new ones. */
    private PostProcessor.Config sessionConfig;
    private View statusChevron;
    private View statusDot;
    private View recordContainer;
    private ImageView recordIcon;
    private ProgressBar recordProgress;
    private WaveformView waveform;
    private TextView insertRawButton;
    private View mainPanel;
    private View btnClose;
    private StylePanelController styleController;

    private int state = STATE_ERROR;
    private int errorAction = ACTION_NONE;

    private boolean isRecording = false;
    // Set between stopping the capture and delivering (or dropping) the text.
    // Leaving the panel in this window must invalidate the dictation before a
    // late transcript can start a network request.
    private boolean awaitingTranscript = false;
    // False as soon as the panel is closing or the dictation is discarded.
    // Late native callbacks check it before doing any work.
    private boolean dictationActive = false;
    private final AudioFocusPauser audioPauser = new AudioFocusPauser();
    private boolean pauseAudioActive = false;
    private PostProcessor.Task postProcessingTask;
    private boolean resultDelivered = false;
    private String rawForRetry;
    private long recordingStartedAt;

    private final Runnable recordingTick = new Runnable() {
        @Override
        public void run() {
            if (state != STATE_RECORDING) return;
            updateTimerText();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.recognize_activity);

        // The panel is a bottom sheet: its surface must reach the screen edge,
        // while its content stays above the navigation bar. Pad only the
        // content, not the background.
        View panel = findViewById(R.id.panel);
        final int panelPaddingBottom = panel.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(panel, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(),
                    panelPaddingBottom + bars.bottom);
            return insets;
        });

        // Keep the screen awake for the lifetime of this recording screen so it
        // never sleeps mid-capture and cuts the recording short.
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        status = findViewById(R.id.txt_status);
        statusGroup = findViewById(R.id.status_group);
        statusChevron = findViewById(R.id.status_chevron);
        statusDot = findViewById(R.id.status_dot);
        recordContainer = findViewById(R.id.record_container);
        recordIcon = findViewById(R.id.record_icon);
        recordProgress = findViewById(R.id.record_progress);
        waveform = findViewById(R.id.waveform);
        insertRawButton = findViewById(R.id.btn_insert_raw);
        mainPanel = findViewById(R.id.panel_main);

        // The style panel is the same one the keyboard shows: same tiles, same
        // processing switch, same colors. The window has no keys, so the panel
        // replaces the row and the wave while it is open; the capture keeps
        // running and the chosen style applies to the text being dictated.
        styleController = new StylePanelController(this, findViewById(R.id.panel), mainPanel,
                new StylePanelController.Listener() {
                    @Override
                    public void onProcessingChanged() {
                        updateStatusDescription();
                    }

                    @Override
                    public void onEditRequested() {
                        openVariants();
                    }

                    @Override
                    public void onClosed() {
                        updateStatusDescription();
                    }
                });
        statusGroup.setOnClickListener(v -> {
            if (state == STATE_RECORDING || state == STATE_ERROR) styleController.open();
        });

        dictationActive = true;

        btnClose = findViewById(R.id.btn_close);
        btnClose.setOnClickListener(v -> cancelAndFinish());
        findViewById(R.id.btn_settings).setOnClickListener(v -> openMainApp());
        // The window is a thin sheet over the caller: a tap beside the panel
        // dismisses it without inserting anything. The panel itself must eat
        // its own taps, otherwise a tap on its padding would close the window
        // and throw the dictation away.
        findViewById(R.id.root).setOnClickListener(v -> cancelAndFinish());
        panel.setClickable(true);
        panel.setOnClickListener(v -> { });
        recordContainer.setOnClickListener(v -> onPrimaryAction());
        insertRawButton.setOnClickListener(v -> {
            if (state == STATE_ERROR && rawForRetry != null) {
                deliverResult(rawForRetry);
            }
        });

        // Permission check
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            showError(getString(R.string.ime_need_mic), ACTION_OPEN_APP);
            return;
        }

        // Nothing to transcribe with yet: the action button opens the screen
        // that adds a model.
        if (!ModelStore.hasAnyModel(this)) {
            showError(getString(R.string.no_model_title), ACTION_OPEN_MODELS);
            return;
        }

        initNative(this);
        beginRecording();
    }

    /** Starts a capture and paints the recording state. */
    private void beginRecording() {
        if (postProcessingTask != null) {
            postProcessingTask.cancel();
            postProcessingTask = null;
        }
        rawForRetry = null;
        insertRawButton.setVisibility(View.GONE);
        // The variant and the server settings belong to the dictation, not to
        // the moment the answer arrives: changing them in the panel must not
        // rewrite a request that has already been started.
        sessionConfig = PostProcessor.Config.freeze(this);
        // The request uses this frozen state, so the switch must not move
        // while the capture is running.
        if (styleController != null) styleController.setProcessingLocked(true);

        isRecording = true;
        awaitingTranscript = false;
        state = STATE_RECORDING;
        errorAction = ACTION_NONE;
        recordingStartedAt = SystemClock.elapsedRealtime();
        waveform.reset();
        setStatusText(getString(R.string.ime_listening_timer, "0:00"));
        ui.removeCallbacks(recordingTick);
        ui.postDelayed(recordingTick, 1000);
        render();
        if (isPauseAudioEnabled()) {
            audioPauser.request(this);
            pauseAudioActive = true;
        }
        startRecording(isAutoStopEnabled());
    }

    /** Stop capture and transcribe, used by both the stop button and auto-stop. */
    private void finishRecording() {
        if (!isRecording) return;
        isRecording = false;
        if (styleController != null) styleController.setProcessingLocked(false);
        awaitingTranscript = true;
        state = STATE_RECOGNIZING;
        ui.removeCallbacks(recordingTick);
        waveform.reset();
        setStatusText(getString(R.string.ime_recognizing));
        // Silence may end the capture while the style panel is open. Show the
        // progress instead of leaving a panel that hides what is happening.
        if (styleController.isOpen()) styleController.close();
        render();
        stopRecording();
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
    }

    // Called from Rust (monitor thread) when trailing silence is detected.
    public void onAutoStop() {
        runOnUiThread(this::finishRecording);
    }

    private void onPrimaryAction() {
        if (state == STATE_RECORDING) {
            finishRecording();
            return;
        }
        if (state != STATE_ERROR) return;
        switch (errorAction) {
            case ACTION_RECORD:
                beginRecording();
                break;
            case ACTION_RETRY_PROCESSING:
                if (rawForRetry != null) {
                    startProcessing(rawForRetry, PostProcessor.Config.freeze(this));
                }
                break;
            case ACTION_OPEN_APP:
                openMainApp();
                break;
            case ACTION_OPEN_MODELS:
                openModels();
                break;
            default:
                break;
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // The popup is no longer visible (user switched apps or went home).
        // It runs in its own task (singleTask), so it would otherwise keep
        // recording invisibly in the background and never reappear. Discard
        // and close so the next mic tap starts fresh. This also covers the gap
        // between stopping the capture and the transcript arriving: without
        // invalidating the dictation here, a late native callback could still
        // start a network request after the panel is gone.
        if (!isFinishing() && dictationActive) {
            cancelAndFinish();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        dictationActive = false;
        awaitingTranscript = false;
        ui.removeCallbacks(recordingTick);
        if (postProcessingTask != null) {
            postProcessingTask.cancel();
            postProcessingTask = null;
        }
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
        try { cleanupNative(this); } catch (Throwable t) { /* ignore */ }
    }

    // Called from Rust
    public void onStatusUpdate(String s) {
        runOnUiThread(() -> {
            if (!dictationActive) return;
            // Native errors are English diagnostics. The row shows a short
            // Russian phrase instead of the raw message.
            if (s != null && s.startsWith("Error")) {
                if (state == STATE_RECORDING || state == STATE_RECOGNIZING) {
                    showError(getString(R.string.ime_recognize_failed), ACTION_RECORD);
                }
                return;
            }
            // Late "Ready"/"Listening" messages must not overwrite a newer
            // state, for example a pending network request.
            if (state == STATE_RECORDING) {
                updateTimerText();
            } else if (state == STATE_RECOGNIZING) {
                setStatusText(getString(R.string.ime_recognizing));
            } else if (state == STATE_PROCESSING) {
                setStatusText(getString(R.string.ime_processing_text));
            }
        });
    }

    // Called from Rust with 0..1
    public void onAudioLevel(float level) {
        runOnUiThread(() -> {
            if (dictationActive && state == STATE_RECORDING) {
                waveform.setLevel(level);
            }
        });
    }

    /**
     * Called from Rust with the capture number. The popup runs a single
     * dictation per capture; the number is kept for the native contract.
     */
    public void onTextTranscribed(String text, int captureId) {
        onTextTranscribed(text);
    }

    /**
     * Called from Rust when a stopped capture produced no text. The status
     * line already reports the failure; this makes the retry explicit even if
     * the error message itself was missed.
     */
    public void onTranscriptionFinished(int captureId) {
        runOnUiThread(() -> {
            if (!dictationActive || isFinishing() || isDestroyed()) return;
            if (state != STATE_RECOGNIZING) return;
            showError(getString(R.string.ime_recognize_failed), ACTION_RECORD);
        });
    }

    // Called from Rust - keep same method name as IME for code reuse
    public void onTextTranscribed(String text) {
        runOnUiThread(() -> {
            if (!dictationActive || isFinishing() || isDestroyed()) {
                // The panel was closed or left while the engine was still
                // transcribing; the result belongs to a discarded dictation.
                return;
            }
            if (state != STATE_RECOGNIZING) {
                // A late result from a capture that was already replaced by a
                // retry or a new recording.
                return;
            }
            awaitingTranscript = false;

            if (text == null || text.trim().isEmpty()) {
                showError(getString(R.string.voice_no_speech), ACTION_RECORD);
                return;
            }

            String raw = text.trim();
            PostProcessor.Config config = sessionConfig != null
                    ? sessionConfig : PostProcessor.Config.freeze(this);
            // The switch is locked while recording; this second check covers a
            // setting changed from another screen in the meantime.
            if (!config.enabled
                    || !PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
                deliverResult(raw);
                return;
            }
            if (!config.isConfigured()) {
                Toast.makeText(getApplicationContext(), R.string.pp_not_configured,
                        Toast.LENGTH_LONG).show();
                deliverResult(raw);
                return;
            }
            startProcessing(raw, config);
        });
    }

    private void startProcessing(String raw, PostProcessor.Config config) {
        if (!config.enabled
                || !PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
            deliverResult(raw);
            return;
        }
        rawForRetry = raw;
        state = STATE_PROCESSING;
        awaitingTranscript = false;
        insertRawButton.setVisibility(View.GONE);
        setStatusText(getString(R.string.ime_processing_text));
        render();

        postProcessingTask = PostProcessor.run(raw, config, (cleaned, error) -> {
            postProcessingTask = null;
            if (!dictationActive || isFinishing() || isDestroyed() || resultDelivered) return;

            // The answer can arrive after the switch was turned off and on
            // again. PostProcessor already returns the raw text then, but check
            // the period here too before anything is delivered or copied.
            if (!PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
                deliverResult(raw);
                return;
            }

            if (error != null) {
                showError(getString(R.string.ime_failed), ACTION_RETRY_PROCESSING);
                return;
            }
            boolean usable = cleaned != null && !cleaned.trim().isEmpty()
                    && !PostProcessingLogic.isFillerOnly(cleaned);
            if (!usable) {
                if (PostProcessingLogic.isFillerOnly(raw)) {
                    showError(getString(R.string.voice_no_speech), ACTION_RECORD);
                } else {
                    showError(getString(R.string.ime_empty), ACTION_RETRY_PROCESSING);
                }
                return;
            }
            deliverResult(cleaned.trim(), raw);
        });
    }

    /** Shows a recoverable failure and the single action that repairs it. */
    private void showError(String text, int action) {
        state = STATE_ERROR;
        errorAction = action;
        isRecording = false;
        // beginRecording locks the switch before the microphone starts. A
        // failure on that path never reaches finishRecording, so unlock here.
        if (styleController != null) styleController.setProcessingLocked(false);
        awaitingTranscript = false;
        ui.removeCallbacks(recordingTick);
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
        waveform.reset();
        setStatusText(text);
        if (styleController != null && styleController.isOpen()) styleController.close();
        insertRawButton.setVisibility(
                action == ACTION_RETRY_PROCESSING && rawForRetry != null
                        ? View.VISIBLE : View.GONE);
        render();
    }

    /** Paints the dot, the action button and the wave for the current state. */
    private void render() {
        int dot;
        int circle;
        int iconTint;
        int icon = R.drawable.ic_mic;
        boolean showProgress = false;
        boolean enabled = true;
        int description = R.string.ime_tap_to_record;

        if (state == STATE_RECORDING) {
            dot = getColor(R.color.record_red);
            circle = dot;
            iconTint = getColor(android.R.color.white);
            icon = R.drawable.ic_stop;
            description = R.string.ime_tap_to_stop;
        } else if (state == STATE_RECOGNIZING || state == STATE_PROCESSING) {
            dot = getColor(R.color.status_busy);
            circle = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorPrimaryContainer, 0xFFD7FF4F);
            iconTint = MaterialColors.getColor(recordContainer,
                    com.google.android.material.R.attr.colorOnPrimaryContainer, 0xFF14161A);
            showProgress = true;
            enabled = false;
            description = R.string.ime_cancel;
        } else {
            dot = getColor(R.color.status_warn);
            circle = dot;
            iconTint = getColor(android.R.color.white);
            if (errorAction == ACTION_RETRY_PROCESSING) {
                icon = R.drawable.ic_refresh;
                description = R.string.ime_retry;
            } else if (errorAction == ACTION_OPEN_APP
                    || errorAction == ACTION_OPEN_MODELS) {
                icon = R.drawable.ic_settings;
                description = R.string.ime_settings;
            } else {
                icon = R.drawable.ic_mic;
                description = R.string.voice_retry_record;
                enabled = errorAction != ACTION_NONE;
            }
        }

        statusDot.setBackgroundTintList(ColorStateList.valueOf(dot));
        recordContainer.setBackgroundTintList(ColorStateList.valueOf(circle));
        recordContainer.setEnabled(enabled);
        recordContainer.setContentDescription(getString(description));
        recordIcon.setImageResource(icon);
        recordIcon.setColorFilter(iconTint);
        recordIcon.setVisibility(showProgress ? View.GONE : View.VISIBLE);
        recordProgress.setVisibility(showProgress ? View.VISIBLE : View.GONE);
        if (showProgress) {
            recordProgress.setIndeterminateTintList(ColorStateList.valueOf(iconTint));
        }
        waveform.setBarColor(state == STATE_RECORDING
                ? getColor(R.color.record_red)
                : MaterialColors.getColor(waveform,
                        com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96));
        if (statusChevron != null) {
            statusChevron.setVisibility(
                    state == STATE_RECORDING || state == STATE_ERROR
                            ? View.VISIBLE : View.GONE);
        }
        // The cross cancels a capture. While the text is on its way there is
        // nothing to cancel without losing it, so the cross stays hidden.
        if (btnClose != null) {
            btnClose.setVisibility(state == STATE_RECORDING ? View.VISIBLE : View.GONE);
        }
        updateStatusDescription();
    }

    /** Sets the row text and keeps the TalkBack name of the style action. */
    private void setStatusText(CharSequence text) {
        status.setText(text);
        updateStatusDescription();
    }

    private void updateStatusDescription() {
        if (statusGroup == null) return;
        // The row only opens the style panel when the chevron promises it;
        // while the text is on its way it is plain status text.
        boolean opensStyle = state == STATE_RECORDING || state == STATE_ERROR;
        statusGroup.setClickable(opensStyle);
        statusGroup.setContentDescription(opensStyle
                ? status.getText() + ", " + getString(R.string.ime_style_title)
                : null);
    }

    private void updateTimerText() {
        if (state != STATE_RECORDING) return;
        long elapsed = Math.max(0,
                SystemClock.elapsedRealtime() - recordingStartedAt) / 1000;
        setStatusText(getString(R.string.ime_listening_timer,
                String.format(Locale.getDefault(), "%d:%02d", elapsed / 60, elapsed % 60)));
    }

    private void openMainApp() {
        try {
            Intent intent = new Intent(this, HomeActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED) {
                intent.putExtra(HomeActivity.EXTRA_REQUEST_MIC, true);
            }
            startActivity(intent);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open the app", e);
        }
        // Opening the app leaves this window for good, so the capture must be
        // stopped here. The style pencil reaches this path while recording.
        cancelAndFinish();
    }

    /** "Configure variants" opens the variant list itself, as the keyboard does. */
    private void openVariants() {
        try {
            startActivity(new Intent(this, VariantsActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open variants", e);
        }
        cancelAndFinish();
    }

    private void openModels() {
        try {
            startActivity(new Intent(this, ModelsActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(TAG, "could not open the model screen", e);
        }
        cancelAndFinish();
    }

    private void cancelAndFinish() {
        dictationActive = false;
        awaitingTranscript = false;
        ui.removeCallbacks(recordingTick);
        waveform.reset();
        if (isRecording) {
            isRecording = false;
            try {
                cancelRecording();
            } catch (Throwable t) {
                Log.w(TAG, "cancelRecording failed", t);
            }
        }
        if (postProcessingTask != null) {
            postProcessingTask.cancel();
            postProcessingTask = null;
        }
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
        setResult(Activity.RESULT_CANCELED);
        finish();
    }

    private void deliverResult(String text) {
        deliverResult(text, null);
    }

    /**
     * @param rawFallback the unprocessed transcript behind {@code text}. The
     *     clipboard copy is delayed for the keyboard handover, so consent can
     *     be withdrawn before it runs. In that case the raw text is copied
     *     instead of the processed answer.
     */
    private void deliverResult(String text, String rawFallback) {
        if (resultDelivered) return;
        resultDelivered = true;
        dictationActive = false;
        awaitingTranscript = false;
        ui.removeCallbacks(recordingTick);
        waveResetSafely();
        Intent request = getIntent();
        // Search boxes (e.g. Chrome's omnibox) want a query, not a sentence: a
        // trailing period would turn "example.com" into a search for "example.com.".
        if (RecognizerIntent.LANGUAGE_MODEL_WEB_SEARCH.equals(
                request.getStringExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL))
                && text.endsWith(".") && !text.endsWith("..")) {
            text = text.substring(0, text.length() - 1);
        }

        ArrayList<String> results = new ArrayList<>();
        results.add(text);

        Intent data = new Intent();
        data.putStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS, results);
        // Callers such as Chrome's voice search drop results that come without
        // one confidence score per hypothesis. The engine has no calibrated
        // score, so the single hypothesis is reported as confident.
        data.putExtra(RecognizerIntent.EXTRA_CONFIDENCE_SCORES, new float[]{1.0f});

        // Callers may ask for the results via a PendingIntent instead of the
        // activity result (part of the RecognizerIntent contract).
        PendingIntent resultsIntent = request.getParcelableExtra(
                RecognizerIntent.EXTRA_RESULTS_PENDINGINTENT);
        if (resultsIntent != null) {
            Intent fillIn = new Intent();
            Bundle extra = request.getBundleExtra(
                    RecognizerIntent.EXTRA_RESULTS_PENDINGINTENT_BUNDLE);
            if (extra != null) fillIn.putExtras(extra);
            fillIn.putExtras(data);
            try {
                resultsIntent.send(this, Activity.RESULT_OK, fillIn);
            } catch (PendingIntent.CanceledException e) {
                Log.w(TAG, "Results PendingIntent was cancelled", e);
            }
        }

        // Keyboards (e.g. SwiftKey's voice key) insert the result themselves
        // once their field reconnects after this panel closes, and sometimes
        // lose it in that handover. Keep a copy on the clipboard so it can
        // still be pasted, but only after the keyboard had its chance:
        // Android 13+ shows a clipboard preview on copy, which would
        // otherwise pop up in the middle of that handover.
        if (isKeyboard(getCallingPackage())) {
            final String delivered = text;
            final String raw = rawFallback;
            Context app = getApplicationContext();
            long consentEpoch = PostProcessingSettings.getConsentEpoch(app);
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                String copy = raw != null
                        && !PostProcessingSettings.isConsentCurrent(app, consentEpoch)
                        ? raw : delivered;
                copyToClipboard(app, copy);
            }, CLIPBOARD_DELAY_MS);
        }

        setResult(Activity.RESULT_OK, data);
        finish();
    }

    private void waveResetSafely() {
        if (waveform != null) waveform.reset();
    }

    private boolean isKeyboard(String pkg) {
        if (pkg == null) return false;
        InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
        if (imm == null) return false;
        for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
            if (pkg.equals(info.getPackageName())) return true;
        }
        return false;
    }

    private static void copyToClipboard(Context context, String text) {
        ClipboardManager clipboard = (ClipboardManager) context.getSystemService(CLIPBOARD_SERVICE);
        if (clipboard == null) return;
        try {
            clipboard.setPrimaryClip(ClipData.newPlainText("Transcription", text));
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not copy the transcription", e);
            return;
        }
        // Android 13+ confirms copies on its own.
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(context, R.string.file_copied_auto, Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isPauseAudioEnabled() {
        return new java.io.File(getFilesDir(), "pause_audio").exists();
    }

    /** Opt-in via the "Auto-stop after silence" setting (default off). */
    private boolean isAutoStopEnabled() {
        return new java.io.File(getFilesDir(), "auto_stop").exists();
    }

    // Native methods
    private native void initNative(RecognizeActivity activity);
    private native void cleanupNative(RecognizeActivity self);
    private native void startRecording(boolean autoStop);
    private native void stopRecording();
    private native void cancelRecording();
}
