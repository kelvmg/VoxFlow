package dev.voxflow.app;

import android.os.Bundle;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Dictation settings (Variant C): two situational choices (microphone start and
 * keyboard-hide behavior preserving STOP_ON_HIDE semantics), three crisp toggles,
 * conditional mic permission banner, and bottom dictation test entry.
 */
public class RecordingSettingsActivity extends AppCompatActivity {

    private static final int REQUEST_MIC = 42;

    private View micBanner;
    private TextView autoRecordValue;
    private TextView onHideValue;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recording_settings);
        LayoutWidthHelper.applyToFirstScrollContent(
                findViewById(android.R.id.content), getResources().getConfiguration(), 16);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        micBanner = findViewById(R.id.banner_mic_permission);
        findViewById(R.id.btn_grant_mic).setOnClickListener(v -> requestMicPermission());

        autoRecordValue = findViewById(R.id.txt_auto_record_value);
        onHideValue = findViewById(R.id.txt_on_hide_value);

        findViewById(R.id.row_auto_record).setOnClickListener(v -> showMicStartChoice());
        findViewById(R.id.row_record_background).setOnClickListener(v -> showOnHideChoice());

        bind(R.id.row_pause_audio, R.id.switch_pause_audio, MarkerPrefs.PAUSE_AUDIO, false);
        bind(R.id.row_select_transcription, R.id.switch_select_transcription,
                MarkerPrefs.SELECT_TRANSCRIPTION, false);

        CompoundButton hapticsSwitch = findViewById(R.id.switch_haptics);
        hapticsSwitch.setChecked(Haptics.isEnabled(this));
        hapticsSwitch.setOnCheckedChangeListener((button, checked) -> {
            Haptics.setEnabled(this, checked);
            if (checked) Haptics.keyTap(button);
        });
        View hapticsRow = findViewById(R.id.row_haptics);
        hapticsRow.setOnClickListener(v -> hapticsSwitch.toggle());
        TouchTargetHelper.bindSwitchRow(hapticsRow, hapticsSwitch);

        bindKeyboardPref(R.id.row_kb_ru11, R.id.switch_kb_ru11,
                ImeKeyboardPrefs.isCompactRussian11(this),
                checked -> ImeKeyboardPrefs.setCompactRussian11(this, checked));
        bindKeyboardPref(R.id.row_kb_double_space, R.id.switch_kb_double_space,
                ImeKeyboardPrefs.isDoubleSpacePeriodEnabled(this),
                checked -> ImeKeyboardPrefs.setDoubleSpacePeriodEnabled(this, checked));
        bindKeyboardPref(R.id.row_kb_key_preview, R.id.switch_kb_key_preview,
                ImeKeyboardPrefs.isKeyPreviewEnabled(this),
                checked -> ImeKeyboardPrefs.setKeyPreviewEnabled(this, checked));

        findViewById(R.id.btn_dictation_test).setOnClickListener(v -> {
            Haptics.keyTap(v);
            openDictationTest();
        });

        refreshChoiceLabels();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshMicBanner();
        refreshChoiceLabels();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        LayoutWidthHelper.applyToFirstScrollContent(findViewById(android.R.id.content), newConfig, 16);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_MIC) {
            refreshMicBanner();
        }
    }

    private void refreshChoiceLabels() {
        boolean autoStart = MarkerPrefs.isEnabled(this, MarkerPrefs.AUTO_RECORD, false);
        autoRecordValue.setText(autoStart
                ? R.string.dictation_mic_start_auto
                : R.string.dictation_mic_start_tap);

        // STOP_ON_HIDE marker present means stop recording when keyboard hides;
        // marker absent means keep recording in background. Never invert this meaning.
        boolean stopOnHide = MarkerPrefs.isEnabled(this, MarkerPrefs.STOP_ON_HIDE, false);
        onHideValue.setText(stopOnHide
                ? R.string.dictation_on_hide_stop
                : R.string.dictation_on_hide_keep);
    }

    private void showMicStartChoice() {
        boolean autoStart = MarkerPrefs.isEnabled(this, MarkerPrefs.AUTO_RECORD, false);
        CharSequence[] items = {
                getString(R.string.dictation_mic_start_tap),
                getString(R.string.dictation_mic_start_auto)
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dictation_mic_start_label)
                .setSingleChoiceItems(items, autoStart ? 1 : 0, (dialog, which) -> {
                    MarkerPrefs.setEnabled(this, MarkerPrefs.AUTO_RECORD, false, which == 1);
                    refreshChoiceLabels();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void showOnHideChoice() {
        boolean stopOnHide = MarkerPrefs.isEnabled(this, MarkerPrefs.STOP_ON_HIDE, false);
        CharSequence[] items = {
                getString(R.string.dictation_on_hide_keep),
                getString(R.string.dictation_on_hide_stop)
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.dictation_on_hide_label)
                .setSingleChoiceItems(items, stopOnHide ? 1 : 0, (dialog, which) -> {
                    // which == 1 -> STOP_ON_HIDE marker exists; which == 0 -> marker absent.
                    MarkerPrefs.setEnabled(this, MarkerPrefs.STOP_ON_HIDE, false, which == 1);
                    refreshChoiceLabels();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void openDictationTest() {
        boolean streaming = StreamingSettings.enabled(this) && StreamingSettings.hasModel(this);
        String name = streaming ? getString(R.string.model_gigaam_v4) : ModelStore.ordinaryModelName(this);
        if (name == null) name = getString(R.string.home_model_missing);
        String mode = getString(streaming ? R.string.models_badge_streaming : R.string.models_badge_ordinary);
        DictationTestSheet.create(name, mode).show(getSupportFragmentManager(), "dictation_test");
    }

    private void refreshMicBanner() {
        boolean granted = MicPermissionHelper.hasMicPermission(this);
        micBanner.setVisibility(granted ? View.GONE : View.VISIBLE);
    }

    private void requestMicPermission() {
        if (MicPermissionHelper.hasMicPermission(this)) {
            refreshMicBanner();
            return;
        }
        MicPermissionHelper.requestMicOrOpenSettings(this, REQUEST_MIC);
    }

    private void bindKeyboardPref(int rowId, int switchId, boolean initial,
                                  java.util.function.Consumer<Boolean> onToggle) {
        CompoundButton sw = findViewById(switchId);
        sw.setChecked(initial);
        sw.setOnCheckedChangeListener((button, checked) -> {
            onToggle.accept(checked);
            Haptics.keyTap(button);
        });
        View row = findViewById(rowId);
        row.setOnClickListener(v -> sw.toggle());
        TouchTargetHelper.bindSwitchRow(row, sw);
    }

    private void bind(int rowId, int switchId, String fileName, boolean inverted) {
        CompoundButton sw = findViewById(switchId);
        sw.setChecked(MarkerPrefs.isEnabled(this, fileName, inverted));
        sw.setOnCheckedChangeListener((button, checked) ->
                MarkerPrefs.setEnabled(this, fileName, inverted, checked));
        View row = findViewById(rowId);
        row.setOnClickListener(v -> sw.toggle());
        TouchTargetHelper.bindSwitchRow(row, sw);
    }
}
