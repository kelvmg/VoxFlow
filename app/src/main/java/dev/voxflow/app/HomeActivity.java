package dev.voxflow.app;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Dashboard: what is ready, what is not, and one tap to each section.
 */
public class HomeActivity extends AppCompatActivity {

    /** Set by the keyboard when the microphone permission is missing. */
    public static final String EXTRA_REQUEST_MIC = "request_mic";
    private static final int REQUEST_MIC = 41;

    private TextView keyboardStatus;
    private TextView modelStatus;
    private TextView recordingStatus;
    private TextView processingStatus;
    private TextView themeStatus;
    private View keyboardDot;
    private View modelDot;
    private View processingDot;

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
        recordingStatus = findViewById(R.id.text_recording_status);
        processingStatus = findViewById(R.id.text_processing_status);
        themeStatus = findViewById(R.id.text_theme_status);
        keyboardDot = findViewById(R.id.dot_keyboard);
        modelDot = findViewById(R.id.dot_model);
        processingDot = findViewById(R.id.dot_processing);

        findViewById(R.id.row_keyboard).setOnClickListener(v -> onKeyboardRowClicked());
        findViewById(R.id.row_model).setOnClickListener(v ->
                startActivity(new Intent(this, ModelsActivity.class)));
        findViewById(R.id.row_processing).setOnClickListener(v ->
                startActivity(new Intent(this, ProcessingActivity.class)));
        findViewById(R.id.row_recording).setOnClickListener(v ->
                startActivity(new Intent(this, RecordingSettingsActivity.class)));
        findViewById(R.id.row_theme).setOnClickListener(v -> showTheme());

        ((TextView) findViewById(R.id.text_version)).setText(versionLine());

        if (getIntent() != null && getIntent().getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_REQUEST_MIC, false)) {
            requestMic();
        }
    }

    /** An IME cannot ask for a runtime permission, so the app does it. */
    private void requestMic() {
        if (!hasMicPermission()) {
            requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
        }
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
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
        setDot(modelDot, model == null ? getColor(R.color.status_warn) : getColor(R.color.status_ok));

        recordingStatus.setText(recordingSummary());

        int variant = VariantStore.getSelected(this);
        boolean processingOn = PostProcessingSettings.isEnabled(this);
        int muted = MaterialColors.getColor(processingDot,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        if (!processingOn) {
            processingStatus.setText(R.string.home_processing_off);
            setDot(processingDot, muted);
        } else if (!PostProcessingSettings.isConfigured(this)) {
            processingStatus.setText(android.text.TextUtils.expandTemplate(
                    getText(R.string.home_processing_unconfigured),
                    VariantStore.getName(this, variant)));
            setDot(processingDot, getColor(R.color.status_warn));
        } else {
            String lang = TranslationSettings.available(this) ? TranslationSettings.selected(this) : "";
            String variantName = VariantStore.getName(this, variant);
            if (!lang.isEmpty()) {
                processingStatus.setText(variantName + " · "
                        + getString(R.string.translation_language) + " "
                        + lang.toUpperCase(Locale.ROOT));
            } else {
                processingStatus.setText(android.text.TextUtils.expandTemplate(
                        getText(R.string.home_processing_on), variantName));
            }
            setDot(processingDot, getColor(R.color.status_ok));
        }
        themeStatus.setText(themeLabel());
    }

    private String recordingSummary() {
        List<String> enabled = new ArrayList<>();
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.AUTO_RECORD, false)) {
            enabled.add(getString(R.string.home_recording_auto));
        }
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.STOP_ON_HIDE, true)) {
            enabled.add(getString(R.string.home_recording_bg));
        }
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.PAUSE_AUDIO, false)) {
            enabled.add(getString(R.string.home_recording_pause));
        }
        if (MarkerPrefs.isEnabled(this, MarkerPrefs.SELECT_TRANSCRIPTION, false)) {
            enabled.add(getString(R.string.home_recording_select));
        }
        if (enabled.isEmpty()) return getString(R.string.home_recording_default);
        return String.join(" · ", enabled);
    }

    private void setDot(View dot, int color) {
        if (dot != null) dot.setBackgroundTintList(ColorStateList.valueOf(color));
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

    private boolean isKeyboardSelected() {
        String id = Settings.Secure.getString(getContentResolver(), Settings.Secure.DEFAULT_INPUT_METHOD);
        ComponentName selected = id == null ? null : ComponentName.unflattenFromString(id);
        return new ComponentName(this, RustInputMethodService.class).equals(selected);
    }

    private void refreshKeyboard() {
        if (!isKeyboardEnabled()) {
            keyboardStatus.setText(R.string.home_keyboard_off);
            setDot(keyboardDot, getColor(R.color.status_warn));
            return;
        }
        if (!isKeyboardSelected()) {
            keyboardStatus.setText(R.string.home_keyboard_choose);
            setDot(keyboardDot, getColor(R.color.status_warn));
            return;
        }
        if (!hasMicPermission()) {
            keyboardStatus.setText(R.string.home_keyboard_no_mic);
            setDot(keyboardDot, getColor(R.color.status_warn));
            return;
        }
        keyboardStatus.setText(R.string.home_keyboard_on);
        setDot(keyboardDot, getColor(R.color.status_ok));
    }

    private void onKeyboardRowClicked() {
        if (!isKeyboardEnabled()) {
            startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS));
            return;
        }
        if (isKeyboardSelected() && !hasMicPermission()) {
            requestMic();
            return;
        }
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        if (imm != null) imm.showInputMethodPicker();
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
            if (getPackageName().endsWith(".debug")) {
                return name + " · " + getPackageName();
            }
            return getString(R.string.app_name) + " " + name;
        } catch (PackageManager.NameNotFoundException e) {
            return getString(R.string.app_name);
        }
    }
}
