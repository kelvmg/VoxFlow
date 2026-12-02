package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Recording options that used to live only on the legacy all-in-one screen.
 *
 * <p>Every switch is a marker file read by the keyboard service and the native
 * capture code, so this screen and a running dictation always agree.
 */
public class RecordingSettingsActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recording_settings);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());

        bind(R.id.switch_auto_record, MarkerPrefs.AUTO_RECORD, false);
        bind(R.id.switch_select_transcription, MarkerPrefs.SELECT_TRANSCRIPTION, false);
        bind(R.id.switch_pause_audio, MarkerPrefs.PAUSE_AUDIO, false);
        bind(R.id.switch_record_background, MarkerPrefs.STOP_ON_HIDE, true);
        bind(R.id.switch_auto_stop, MarkerPrefs.AUTO_STOP, false);
        findViewById(R.id.download_streaming_model).setOnClickListener(v ->
                startActivity(new Intent(this, ModelsActivity.class)
                        .putExtra(ModelsActivity.EXTRA_SHOW_STREAMING, true)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        String ordinary = ModelStore.ordinaryModelName(this);
        ((TextView) findViewById(R.id.recognition_ordinary_model)).setText(
                getString(R.string.recognition_ordinary_model,
                        ordinary == null ? getString(R.string.home_model_missing) : ordinary));
        TextView streamingModel = findViewById(R.id.recognition_streaming_model);
        boolean available = StreamingSettings.available(this);
        boolean installed = available && StreamingSettings.hasModel(this);
        streamingModel.setText(getString(R.string.recognition_streaming_model,
                !available ? getString(R.string.streaming_runtime_missing_short)
                        : installed ? getString(R.string.model_gigaam_v4)
                        : getString(R.string.recognition_model_to_download,
                                getString(R.string.model_gigaam_v4))));
        findViewById(R.id.download_streaming_model).setVisibility(
                available && !installed ? View.VISIBLE : View.GONE);
        findViewById(R.id.row_streaming).setVisibility(available ? View.VISIBLE : View.GONE);
        findViewById(R.id.divider_streaming).setVisibility(available ? View.VISIBLE : View.GONE);
        CompoundButton toggle = findViewById(R.id.switch_streaming);
        toggle.setOnCheckedChangeListener(null);
        toggle.setChecked(StreamingSettings.enabled(this));
        toggle.setEnabled(installed);
        toggle.setOnCheckedChangeListener((button, checked) -> {
            MarkerPrefs.setEnabled(this, MarkerPrefs.STREAMING_MODE, false, checked);
            if (!checked) RustInputMethodService.dropStreamingModel();
        });
    }

    private void bind(int switchId, String fileName, boolean inverted) {
        CompoundButton sw = findViewById(switchId);
        sw.setChecked(MarkerPrefs.isEnabled(this, fileName, inverted));
        sw.setOnCheckedChangeListener((button, checked) ->
                MarkerPrefs.setEnabled(this, fileName, inverted, checked));
    }
}
