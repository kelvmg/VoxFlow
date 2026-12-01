package dev.voxflow.app;

import android.os.Bundle;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.Toast;

import java.io.File;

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
        if (StreamingSettings.available(this)) {
            findViewById(R.id.row_streaming).setVisibility(View.VISIBLE);
            findViewById(R.id.divider_streaming).setVisibility(View.VISIBLE);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!StreamingSettings.available(this)) return;
        CompoundButton toggle = findViewById(R.id.switch_streaming);
        toggle.setOnCheckedChangeListener(null);
        toggle.setChecked(StreamingSettings.enabled(this));
        toggle.setOnCheckedChangeListener((button, checked) -> {
            if (checked) {
                File directory = StreamingSettings.modelDirectory(this);
                if (!StreamingSettings.hasModel(directory)) {
                    Toast.makeText(this, getString(R.string.streaming_model_missing,
                            StreamingSettings.expectedPath(this, directory)), Toast.LENGTH_LONG).show();
                    toggle.setChecked(false);
                    return;
                }
            }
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
