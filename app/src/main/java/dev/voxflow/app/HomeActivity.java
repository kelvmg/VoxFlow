package dev.voxflow.app;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Dashboard: what is ready, what is not, and one tap to each section.
 *
 * <p>The screen answers three questions in order: can I dictate, is there a
 * speech model, and will the text be processed. Settings that are used less
 * often sit below. Nothing here starts a capture.
 */
public class HomeActivity extends AppCompatActivity {

    /** Set by the keyboard or the recognition window when the microphone is missing. */
    public static final String EXTRA_REQUEST_MIC = "request_mic";
    private static final int REQUEST_MIC = 41;

    private TextView keyboardStatus;
    private TextView modelStatus;
    private TextView processingStatus;
    private TextView subtitlesStatus;
    private TextView themeStatus;
    private final ContentObserver selectedKeyboardObserver = new ContentObserver(
            new Handler(Looper.getMainLooper())) {
        @Override public void onChange(boolean selfChange) {
            refreshKeyboard();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        keyboardStatus = findViewById(R.id.text_keyboard_status);
        modelStatus = findViewById(R.id.text_model_status);
        processingStatus = findViewById(R.id.text_processing_status);
        subtitlesStatus = findViewById(R.id.text_subtitles_status);
        themeStatus = findViewById(R.id.text_theme_status);

        findViewById(R.id.row_keyboard).setOnClickListener(v -> openKeyboardSettings());
        findViewById(R.id.row_model).setOnClickListener(v ->
                startActivity(new Intent(this, ModelsActivity.class)));
        findViewById(R.id.row_processing).setOnClickListener(v ->
                startActivity(new Intent(this, ProcessingActivity.class)));
        findViewById(R.id.row_recording).setOnClickListener(v ->
                startActivity(new Intent(this, RecordingSettingsActivity.class)));
        findViewById(R.id.row_subtitles).setOnClickListener(v ->
                startActivity(new Intent(this, SubtitlesActivity.class)));
        findViewById(R.id.row_theme).setOnClickListener(v -> showTheme());

        ((TextView) findViewById(R.id.text_version)).setText(versionLine());

        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    /** An IME cannot ask for a runtime permission, so the app does it. */
    private void requestMic() {
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) refresh();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    @Override
    protected void onStart() {
        super.onStart();
        getContentResolver().registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                false, selectedKeyboardObserver);
    }

    @Override
    protected void onStop() {
        getContentResolver().unregisterContentObserver(selectedKeyboardObserver);
        super.onStop();
    }

    private void refresh() {
        refreshKeyboard();
        boolean streaming = StreamingSettings.enabled(this);
        String ordinaryModel = ModelStore.ordinaryModelName(this);
        String model = streaming ? getString(R.string.model_gigaam_v4) : ordinaryModel;
        modelStatus.setText(model == null ? getString(R.string.home_model_choose)
                : getString(streaming ? R.string.home_model_streaming : R.string.home_model_ordinary,
                        model));

        int variant = VariantStore.getSelected(this);
        boolean processingOn = PostProcessingSettings.isEnabled(this);
        if (!processingOn) {
            processingStatus.setText(R.string.home_processing_off);
        } else {
            int message = PostProcessingSettings.isConfigured(this)
                    ? R.string.home_processing_on : R.string.home_processing_unconfigured;
            processingStatus.setText(android.text.TextUtils.expandTemplate(getText(message),
                    VariantStore.namedLabel(this, variant)));
        }
        if (!LiveSubtitleService.isSupported()) {
            subtitlesStatus.setText(R.string.subs_state_unsupported);
        } else if (ordinaryModel == null) {
            subtitlesStatus.setText(R.string.home_subtitles_model);
        } else if (!Settings.canDrawOverlays(this)) {
            subtitlesStatus.setText(R.string.subs_state_overlay);
        } else {
            int lines = SubtitlePrefs.getMaxLines(this);
            subtitlesStatus.setText(lines == 0
                    ? getString(R.string.home_subtitles_all)
                    : getString(R.string.home_subtitles_lines, lines));
        }
        themeStatus.setText(themeLabel());
    }

    private boolean isKeyboardEnabled() {
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm == null) return false;
        ComponentName keyboard = new ComponentName(this, RustInputMethodService.class);
        for (InputMethodInfo info : imm.getEnabledInputMethodList()) {
            if (keyboard.equals(info.getComponent())) return true;
        }
        return false;
    }

    private void refreshKeyboard() {
        if (!isKeyboardEnabled()) {
            keyboardStatus.setText(R.string.home_keyboard_off);
            return;
        }
        String id = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        ComponentName selected = id == null ? null : ComponentName.unflattenFromString(id);
        ComponentName keyboard = new ComponentName(this, RustInputMethodService.class);
        keyboardStatus.setText(keyboard.equals(selected)
                ? R.string.home_keyboard_on : R.string.home_keyboard_choose);
    }

    private void openKeyboardSettings() {
        if (isKeyboardEnabled()) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.showInputMethodPicker();
        } else {
            startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
        }
    }

    private void showTheme() {
        String[] options = {
                getString(R.string.home_theme_system),
                getString(R.string.home_theme_light),
                getString(R.string.home_theme_dark)
        };
        int mode = ThemePrefs.getMode(this);
        int checked = mode == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO ? 1
                : mode == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES ? 2 : 0;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.home_theme)
                .setSingleChoiceItems(options, checked, (d, which) -> {
                    ThemePrefs.setMode(this,
                            which == 1 ? androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO
                                    : which == 2
                                    ? androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES
                                    : androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM);
                    d.dismiss();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String themeLabel() {
        int mode = ThemePrefs.getMode(this);
        if (mode == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO) {
            return getString(R.string.home_theme_light);
        }
        if (mode == androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES) {
            return getString(R.string.home_theme_dark);
        }
        return getString(R.string.home_theme_system);
    }

    private String versionLine() {
        try {
            String name = getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName;
            return name + " · " + getPackageName();
        } catch (PackageManager.NameNotFoundException e) {
            return getPackageName();
        }
    }
}
