package dev.voxflow.app;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.List;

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
    private ImageView keyboardIcon;
    private ImageView modelIcon;
    private ImageView processingIcon;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);

        keyboardStatus = findViewById(R.id.text_keyboard_status);
        modelStatus = findViewById(R.id.text_model_status);
        processingStatus = findViewById(R.id.text_processing_status);
        subtitlesStatus = findViewById(R.id.text_subtitles_status);
        themeStatus = findViewById(R.id.text_theme_status);
        keyboardIcon = findViewById(R.id.img_keyboard_status);
        modelIcon = findViewById(R.id.img_model_status);
        processingIcon = findViewById(R.id.img_processing_status);

        findViewById(R.id.row_keyboard).setOnClickListener(v -> showKeyboardHelp());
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

    private void refresh() {
        boolean keyboardOn = isKeyboardEnabled();
        keyboardStatus.setText(keyboardOn
                ? R.string.home_keyboard_on
                : R.string.home_keyboard_off);
        paintStatus(keyboardIcon, keyboardOn);

        boolean streaming = StreamingSettings.enabled(this);
        String model = streaming ? getString(R.string.model_gigaam_v4)
                : ModelStore.ordinaryModelName(this);
        modelStatus.setText(model == null ? getString(R.string.home_model_missing)
                : getString(streaming ? R.string.home_model_streaming : R.string.home_model_ordinary,
                        model));
        modelIcon.setContentDescription(getString(
                model == null ? R.string.home_model_missing : R.string.home_model_ok));
        paintStatus(modelIcon, model != null);

        int variant = VariantStore.getSelected(this);
        boolean processingOn = PostProcessingSettings.isEnabled(this);
        String label = VariantStore.shortLabel(this, variant) + " · "
                + VariantStore.getName(this, variant);
        if (streaming) {
            processingStatus.setText(R.string.home_processing_streaming);
        } else if (!processingOn) {
            processingStatus.setText(R.string.home_processing_off);
        } else if (!PostProcessingSettings.isConfigured(this)) {
            processingStatus.setText(getString(R.string.home_processing_unconfigured, label));
        } else {
            processingStatus.setText(getString(R.string.home_processing_on, label));
        }
        paintStatus(processingIcon,
                !streaming && processingOn && PostProcessingSettings.isConfigured(this));

        int lines = SubtitlePrefs.getMaxLines(this);
        subtitlesStatus.setText(lines == 0
                ? getString(R.string.home_subtitles_all)
                : getString(R.string.home_subtitles_lines, lines));
        // The raw icon is white, so in the light theme it used to vanish on the
        // cream card; tint it like the other status marks.
        paintStatus(findViewById(R.id.img_subtitles_status),
                LiveSubtitleService.isSupported());

        themeStatus.setText(themeLabel());
    }

    private void paintStatus(ImageView icon, boolean ok) {
        icon.setImageResource(ok ? R.drawable.ic_check_circle : R.drawable.ic_error);
        icon.setImageTintList(android.content.res.ColorStateList.valueOf(ContextCompat.getColor(
                this, ok ? R.color.status_ok : R.color.status_warn)));
    }

    private boolean isKeyboardEnabled() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm == null) return false;
        List<InputMethodInfo> methods = imm.getEnabledInputMethodList();
        if (methods == null) return false;
        for (InputMethodInfo info : methods) {
            if (getPackageName().equals(info.getPackageName())) return true;
        }
        return false;
    }

    private void showKeyboardHelp() {
        if (isKeyboardEnabled()) {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showInputMethodPicker();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.home_keyboard_dialog_title)
                .setMessage(R.string.home_keyboard_dialog_body)
                .setPositiveButton(R.string.home_keyboard_enable, (d, w) ->
                        startActivity(new Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)))
                .setNeutralButton(R.string.home_keyboard_choose, (d, w) -> {
                    InputMethodManager imm =
                            (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showInputMethodPicker();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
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
