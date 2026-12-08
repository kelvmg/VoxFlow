package dev.voxflow.app;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.speech.RecognizerIntent;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.VisibleForTesting;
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
 * The states follow the keyboard one for one: the round button stays a
 * microphone (stop while recording, progress while busy), the dot answers
 * "is this text going to be processed" rather than "did the last attempt
 * fail", and a failed clean-up request still delivers the raw transcript.
 * The reason is named in a toast, because the panel closes on delivery.
 */
public class RecognizeActivity extends AppCompatActivity {

    private static final String TAG = "VoxFlow";
    /** How long a keyboard gets to insert the result before it is copied. */
    private static final long CLIPBOARD_DELAY_MS = 1000;

    private static final int STATE_ERROR = 0;
    private static final int STATE_RECORDING = 1;
    private static final int STATE_RECOGNIZING = 2;
    private static final int STATE_PROCESSING = 3;

    private static final int STATE_IDLE = 4;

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
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    Capture capture;
    private View statusChevron;
    private View statusDot;
    private ImageView statusIcon;
    private TextView styleChip;
    private View stateGroup;
    private View recordContainer;
    private ImageView recordIcon;
    private ProgressBar recordProgress;
    private WaveformView waveform;
    private View mainPanel;
    private View btnClose;
    private StylePanelController styleController;
    private TranslationPanelController translationPanel;

    private int state = STATE_IDLE;
    private final AudioFocusPauser audioPauser = new AudioFocusPauser();
    private final MicSilenceMonitor micSilenceMonitor = new MicSilenceMonitor();
    private boolean pauseAudioActive = false;
    private PostProcessor.Task postProcessingTask;
    private boolean resultDelivered = false;
    /** True once onNewIntent replaced the original launch: setResult/getCallingPackage still belong to the first caller. */
    private boolean replacedByNewIntent = false;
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
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent == null) return;
        // Abort any in-flight capture or post-processing for the previous
        // request before adopting the new Intent so an earlier transcript can
        // never be delivered to a newer caller's PendingIntent, and cancel the
        // original launch's activity result so the new dictation can never leak
        // to the original getCallingActivity().
        discardCapture();
        replacedByNewIntent = true;
        setResult(Activity.RESULT_CANCELED);
        resultDelivered = false;
        state = STATE_IDLE;
        setIntent(intent);
        if (translationPanel != null) translationPanel.close();
        if (styleController != null && styleController.isOpen()) styleController.close();
        findViewById(R.id.voice_setup).setVisibility(View.GONE);
        mainPanel.setVisibility(View.VISIBLE);
        startFromCurrentIntent();
    }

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
        statusIcon = findViewById(R.id.status_icon);
        styleChip = findViewById(R.id.txt_chip);
        stateGroup = findViewById(R.id.state_group);
        recordContainer = findViewById(R.id.record_container);
        recordIcon = findViewById(R.id.record_icon);
        recordProgress = findViewById(R.id.record_progress);
        waveform = findViewById(R.id.waveform);
        mainPanel = findViewById(R.id.panel_main);

        // The style panel is the same one the keyboard shows: same tiles, same
        // processing switch, same colors. The window has no keys, so the panel
        // replaces the row and the wave while it is open; the capture keeps
        // running with the settings frozen for this attempt.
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
        translationPanel = new TranslationPanelController(panel, waveform, recordContainer,
                () -> { /* The external panel has no emoji row. */ });
        statusGroup.setOnClickListener(v -> {
            if (canChooseStyle()) {
                translationPanel.close();
                styleController.open();
            }
        });

        // The panel only returns the text: the calling app or keyboard inserts
        // it. The package is logged so a lost result can be traced to the
        // caller that did not take it (no user text is logged).
        Log.i(TAG, "Recognize request from "
                + (getCallingPackage() == null ? "unknown" : getCallingPackage()));

        btnClose = findViewById(R.id.btn_close);
        btnClose.setOnClickListener(v -> {
            if (state == STATE_RECORDING) {
                discardCapture();
                state = STATE_IDLE;
                setStatusText("");
                render();
            } else {
                cancelAndFinish();
            }
        });
        findViewById(R.id.btn_settings).setOnClickListener(v -> openMainApp());
        // The window is a thin sheet over the caller: a tap beside the panel
        // dismisses it without inserting anything. The panel itself must eat
        // its own taps, otherwise a tap on its padding would close the window
        // and throw the dictation away.
        findViewById(R.id.root).setOnClickListener(v -> cancelAndFinish());
        panel.setClickable(true);
        panel.setOnClickListener(v -> { });
        recordContainer.setOnClickListener(v -> onPrimaryAction());
        startFromCurrentIntent();
    }

    private void startFromCurrentIntent() {
        if (!hasMicPermission()) {
            showSetup(R.string.ime_need_mic, R.string.voice_permission_settings, v -> {
                Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", getPackageName(), null));
                try {
                    startActivity(settings);
                } catch (ActivityNotFoundException | SecurityException e) {
                    Log.w(TAG, "Could not open app permission settings", e);
                    openMainApp();
                    return;
                }
                cancelAndFinish();
            });
            return;
        }
        String ordinaryModel = ModelStore.ordinaryModelName(this);
        if (ordinaryModel == null) {
            int reason = StreamingSettings.hasModel(this)
                    ? R.string.voice_ordinary_required : R.string.home_model_missing;
            showSetup(reason, R.string.voice_choose_model, v -> openModels());
            return;
        }
        ((TextView) findViewById(R.id.voice_model)).setText(ordinaryModel);
        beginRecording();
    }

    private void showSetup(int reason, int action, View.OnClickListener resolve) {
        mainPanel.setVisibility(View.GONE);
        findViewById(R.id.voice_setup).setVisibility(View.VISIBLE);
        ((TextView) findViewById(R.id.voice_setup_reason)).setText(reason);
        Button button = findViewById(R.id.voice_setup_action);
        button.setText(action);
        button.setOnClickListener(resolve);
        findViewById(R.id.voice_setup_close).setOnClickListener(v -> cancelAndFinish());
    }

    /** Starts a capture and paints the recording state. */
    private void beginRecording() {
        capture = new Capture();
        styleController.setProcessingLocked(true);
        state = STATE_RECORDING;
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
        micSilenceMonitor.start(this, ui, silenced -> {
            if (state == STATE_RECORDING) updateTimerText();
        });
        startRecording(capture, isAutoStopEnabled());
    }

    /** Stop capture and transcribe, used by both the stop button and auto-stop. */
    private void finishRecording() {
        if (state != STATE_RECORDING) return;
        styleController.setProcessingLocked(false);
        state = STATE_RECOGNIZING;
        ui.removeCallbacks(recordingTick);
        waveform.reset();
        // The icon says what is happening; the words stay for TalkBack only,
        // exactly as in the keyboard.
        setStatusText("");
        // Silence may end the capture while the style panel is open. Show the
        // progress instead of leaving a panel that hides what is happening.
        if (styleController.isOpen()) styleController.close();
        render();
        micSilenceMonitor.stop();
        stopRecording(capture);
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
    }

    private void onPrimaryAction() {
        if (state == STATE_RECORDING) {
            finishRecording();
        } else if (state == STATE_IDLE || state == STATE_ERROR) {
            beginRecording();
        }
    }

    private boolean canChooseStyle() {
        return state == STATE_IDLE || state == STATE_RECORDING || state == STATE_ERROR;
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Going home also closes an idle panel, so the next voice request starts fresh.
        if (isFinishing()) {
            discardCapture();
        } else {
            cancelAndFinish();
        }
    }

    @Override
    protected void onDestroy() {
        discardCapture();
        super.onDestroy();
    }

    /** Each capture has its own native callback target, including the silence monitor. */
    @VisibleForTesting(otherwise = VisibleForTesting.PRIVATE)
    final class Capture extends ContextWrapper {
        final PostProcessor.Config config;

        Capture() {
            super(RecognizeActivity.this.getApplicationContext());
            config = PostProcessor.Config.freeze(this);
        }

        private void post(Runnable action) {
            ui.post(() -> {
                if (capture == this && !isFinishing() && !isDestroyed()) action.run();
            });
        }

        public void onAutoStop() {
            post(RecognizeActivity.this::finishRecording);
        }

        public void onAudioLevel(float level) {
            post(() -> {
                if (state == STATE_RECORDING) {
                    micSilenceMonitor.onAudioLevel(level);
                    waveform.setLevel(level);
                }
            });
        }

        public void onStatusUpdate(String message) {
            if (message == null || !message.startsWith("Error")) return;
            post(() -> {
                if (state == STATE_RECORDING || state == STATE_RECOGNIZING) {
                    showError(getString(R.string.ime_recognize_failed));
                }
            });
        }

        public void onTranscriptionFinished(int captureId) {
            post(() -> {
                if (state == STATE_RECOGNIZING) showError(getString(R.string.ime_recognize_failed));
            });
        }

        public void onCaptureError(int captureId) {
            post(() -> {
                if (state == STATE_RECORDING || state == STATE_RECOGNIZING) {
                    showError(getString(R.string.ime_recognize_failed));
                }
            });
        }

        public void onTextTranscribed(String text, int captureId) {
            post(() -> {
                if (state == STATE_RECOGNIZING) acceptTranscript(text, config);
            });
        }
    }

    private void acceptTranscript(String text, PostProcessor.Config config) {
        if (text == null || text.trim().isEmpty()) {
            boolean micBusy = micSilenceMonitor.wasBlockedByOtherApp();
            showError(getString(micBusy ? R.string.voice_mic_busy : R.string.voice_no_speech));
            return;
        }
        String raw = text.trim();
        if (!config.enabled || !PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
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
    }

    private void startProcessing(String raw, PostProcessor.Config config) {
        if (!config.enabled
                || !PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
            deliverResult(raw);
            return;
        }
        state = STATE_PROCESSING;
        setStatusText("");
        render();

        postProcessingTask = PostProcessor.run(raw, config, (cleaned, error) -> {
            if (capture == null || capture.config != config || isFinishing() || isDestroyed()
                    || resultDelivered) return;
            postProcessingTask = null;

            // The answer can arrive after the switch was turned off and on
            // again. PostProcessor already returns the raw text then, but check
            // the period here too before anything is delivered or copied.
            if (!PostProcessingSettings.isConsentCurrent(this, config.consentEpoch)) {
                deliverResult(raw);
                return;
            }

            // The keyboard inserts the raw transcript on every failure and
            // names the reason in its status row. The panel closes on delivery,
            // so the reason comes as a toast, but the text is treated the same
            // way: a failed or empty answer never costs the user a dictation.
            if (PostProcessor.TRANSLATION_FAILED.equals(error)) {
                Toast.makeText(getApplicationContext(), R.string.translation_failed, Toast.LENGTH_LONG).show();
                deliverResult(cleaned, raw);
                return;
            }
            if (error != null) {
                Toast.makeText(getApplicationContext(),
                        PostProcessingFailure.describe(this, error, config.timeoutMs),
                        Toast.LENGTH_LONG).show();
                deliverResult(raw);
                return;
            }
            boolean usable = cleaned != null && !cleaned.trim().isEmpty()
                    && !PostProcessingLogic.isFillerOnly(cleaned);
            if (!usable) {
                if (PostProcessingLogic.isFillerOnly(raw)) {
                    showError(getString(R.string.voice_no_speech));
                } else {
                    Toast.makeText(getApplicationContext(), R.string.ime_empty,
                            Toast.LENGTH_LONG).show();
                    deliverResult(raw);
                }
                return;
            }
            deliverResult(cleaned.trim(), raw);
        });
    }

    /** Shows a recoverable failure and the single action that repairs it. */
    private void showError(String text) {
        discardCapture();
        state = STATE_ERROR;
        setStatusText(text);
        if (styleController != null && styleController.isOpen()) styleController.close();
        render();
    }

    /** Paints the readiness dot, the state icon, the action button and the wave. */
    private void render() {
        translationPanel.update(capture == null ? null : capture.config.targetLanguage);
        int dot = readinessDot();
        int circle;
        int iconTint;
        int icon = R.drawable.ic_mic;
        boolean showProgress = false;
        boolean enabled = true;
        int description = R.string.ime_tap_to_record;

        if (state == STATE_RECORDING) {
            circle = uiColor(R.color.record_red);
            iconTint = uiColor(android.R.color.white);
            icon = R.drawable.ic_stop;
            description = R.string.ime_tap_to_stop;
        } else if (state == STATE_RECOGNIZING || state == STATE_PROCESSING) {
            circle = panelColor(com.google.android.material.R.attr.colorPrimaryContainer,
                    0xFFD7FF4F);
            iconTint = panelColor(com.google.android.material.R.attr.colorOnPrimaryContainer,
                    0xFF14161A);
            showProgress = true;
            enabled = false;
            description = R.string.ime_cancel;
        } else {
            circle = panelColor(com.google.android.material.R.attr.colorPrimaryContainer,
                    0xFFD7FF4F);
            iconTint = panelColor(com.google.android.material.R.attr.colorOnPrimaryContainer,
                    0xFF14161A);
            if (state == STATE_ERROR) description = R.string.voice_retry_record;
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
        renderStatusIcon();
        waveform.setBarColor(state == STATE_RECORDING
                ? uiColor(R.color.record_red)
                : panelColor(com.google.android.material.R.attr.colorOnSurfaceVariant,
                        0xFF8A8C96));
        if (statusChevron != null) {
            statusChevron.setVisibility(canChooseStyle() ? View.VISIBLE : View.GONE);
        }
        boolean recording = state == STATE_RECORDING;
        btnClose.setVisibility(recording || state == STATE_IDLE || state == STATE_ERROR
                ? View.VISIBLE : View.GONE);
        btnClose.setContentDescription(getString(recording ? R.string.ime_cancel : R.string.models_catalog_close));
        updateStatusDescription();
    }

    /** The state icon of the row, the same set the keyboard uses. */
    private void renderStatusIcon() {
        if (statusIcon == null) return;
        int icon;
        int color;
        if (state == STATE_RECORDING) {
            icon = R.drawable.ic_mic;
            color = uiColor(R.color.record_red);
        } else if (state == STATE_RECOGNIZING) {
            icon = R.drawable.ic_waveform;
            color = uiColor(R.color.status_busy);
        } else if (state == STATE_PROCESSING) {
            icon = R.drawable.ic_sparkles;
            color = uiColor(R.color.status_busy);
        } else if (state == STATE_ERROR) {
            icon = R.drawable.ic_error;
            color = uiColor(R.color.status_warn);
        } else {
            statusIcon.setVisibility(View.GONE);
            return;
        }
        statusIcon.setImageResource(icon);
        statusIcon.setColorFilter(color);
        statusIcon.setVisibility(View.VISIBLE);
    }

    /**
     * The dot answers the keyboard's question, not "did the last attempt
     * fail": will this text be processed, and is the server ready?
     */
    private int readinessDot() {
        boolean enabled = PostProcessingSettings.isEnabled(this);
        boolean noModel = !ModelStore.hasAnyModel(this);
        if (noModel || (enabled && !PostProcessingSettings.isConfigured(this))) {
            return uiColor(R.color.status_warn);
        }
        if (!enabled) {
            return panelColor(com.google.android.material.R.attr.colorOnSurfaceVariant,
                    0xFF8A8C96);
        }
        return uiColor(R.color.status_ok);
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /**
     * Fixed-meaning colors (recording red, ready green, busy accent) come from
     * the panel's own context, not the application context. The application
     * context follows the system theme, while this activity may be light by the
     * user's choice: on a dark phone with a light panel the dot turned pale
     * green and the waveform and sparkles lime. The keyboard resolves the same
     * colors through its view for the same reason.
     */
    private int uiColor(int res) {
        Context context = status != null ? status.getContext() : this;
        return androidx.core.content.ContextCompat.getColor(context, res);
    }

    private int panelColor(int attr, int fallback) {
        return MaterialColors.getColor(status, attr, fallback);
    }

    /** Sets the row text and keeps the TalkBack name of the style action. */
    private void setStatusText(CharSequence text) {
        status.setText(text);
        boolean hasText = text != null && text.length() > 0;
        // While the text is on its way the row shows only the icon. The words
        // are not repeated on screen; TalkBack still announces them.
        boolean busy = state == STATE_RECOGNIZING || state == STATE_PROCESSING;
        if (stateGroup != null) {
            stateGroup.setVisibility(hasText || busy ? View.VISIBLE : View.GONE);
            stateGroup.setContentDescription(busy
                    ? getString(state == STATE_RECOGNIZING
                            ? R.string.ime_recognizing : R.string.ime_processing_text)
                    : null);
        }
        updateStatusDescription();
    }

    /**
     * Paints the variant chip and keeps the TalkBack name of the style action.
     * The chip carries the same label as the keyboard's (number and icon), so
     * one glance at the panel tells which style will be applied.
     */
    private void updateStatusDescription() {
        if (statusGroup == null) return;
        int index = VariantStore.getSelected(this);
        CharSequence chip = VariantStore.shortLabel(this, index);
        if (styleChip != null) styleChip.setText(chip);
        // The chip only opens the style panel when the chevron promises it;
        // while the text is on its way the style no longer changes the request.
        boolean opensStyle = canChooseStyle();
        statusGroup.setClickable(opensStyle);
        statusGroup.setContentDescription(opensStyle
                ? getString(R.string.variant_title, index + 1) + ", "
                        + VariantStore.getName(this, index) + ", "
                        + getString(R.string.ime_style_title)
                : chip);
    }

    private void updateTimerText() {
        if (state != STATE_RECORDING) return;
        if (micSilenceMonitor.isCurrentlySilenced()) {
            setStatusText(getString(R.string.voice_mic_busy));
            return;
        }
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

    /** Invalidate queued UI callbacks before releasing the microphone or cancelling network work. */
    private void discardCapture() {
        Capture old = capture;
        capture = null;
        micSilenceMonitor.stop();
        micSilenceMonitor.resetCapture();
        if (old != null) releaseRecording(old);
        ui.removeCallbacks(recordingTick);
        waveResetSafely();
        if (styleController != null) styleController.setProcessingLocked(false);
        if (postProcessingTask != null) {
            postProcessingTask.cancel();
            postProcessingTask = null;
        }
        if (pauseAudioActive) {
            audioPauser.abandon(this);
            pauseAudioActive = false;
        }
    }

    private void cancelAndFinish() {
        discardCapture();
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
        discardCapture();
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
        // setResult() and getCallingPackage() always target the original launch
        // of this Activity instance; never send a replacement intent's text to
        // the earlier caller.
        if (!replacedByNewIntent) {
            final String caller = getCallingPackage();
            if (isKeyboard(caller)) {
                final String delivered = text;
                final String raw = rawFallback;
                Context app = getApplicationContext();
                long consentEpoch = PostProcessingSettings.getConsentEpoch(app);
                new Handler(Looper.getMainLooper()).postDelayed(() -> {
                    String copy = raw != null
                            && !PostProcessingSettings.isConsentCurrent(app, consentEpoch)
                            ? raw : delivered;
                    Log.i(TAG, "Keeping a copy on the clipboard for " + caller);
                    copyToClipboard(app, copy);
                }, CLIPBOARD_DELAY_MS);
            }
            setResult(Activity.RESULT_OK, data);
        }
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
            Toast.makeText(context, R.string.voice_copied_auto, Toast.LENGTH_SHORT).show();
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
    private native void startRecording(Capture owner, boolean autoStop);
    private native void stopRecording(Capture owner);
    private native void releaseRecording(Capture owner);
}
