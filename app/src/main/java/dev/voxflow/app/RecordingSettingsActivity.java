package dev.voxflow.app;

import android.content.Context;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Recording options that used to live only on the legacy all-in-one screen.
 *
 * <p>Every switch is a marker file read by the keyboard service and the native
 * capture code, so this screen and a running dictation always agree.
 */
public class RecordingSettingsActivity extends AppCompatActivity {
    // Accessed on the UI thread. A recreated screen observes the same copy.
    private static CompletableFuture<Boolean> preparation;
    private CompletableFuture<Boolean> observedPreparation;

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
        bindStreaming();
    }

    private void bindStreaming() {
        if (!StreamingSettings.available(this)) return;
        CompoundButton toggle = findViewById(R.id.switch_streaming);
        TextView description = findViewById(R.id.streaming_description);
        CompletableFuture<Boolean> task = preparation;
        boolean pending = task != null && !task.isDone();
        toggle.setOnCheckedChangeListener(null);
        toggle.setChecked(pending || StreamingSettings.enabled(this));
        toggle.setEnabled(!pending);
        description.setText(pending ? R.string.streaming_preparing : R.string.setting_streaming_desc);
        toggle.setOnCheckedChangeListener(this::onStreamingChanged);

        if (task != null && task != observedPreparation) {
            observedPreparation = task;
            task.thenAccept(success -> runOnUiThread(() -> {
                if (isDestroyed() || preparation != task) return;
                preparation = null;
                bindStreaming();
                if (!success && !isFinishing()) {
                    Toast.makeText(this, R.string.streaming_prepare_failed, Toast.LENGTH_LONG).show();
                }
            }));
        }
    }

    private void onStreamingChanged(CompoundButton toggle, boolean checked) {
        if (!checked) {
            MarkerPrefs.setEnabled(this, MarkerPrefs.STREAMING_MODE, false, false);
            RustInputMethodService.dropStreamingModel();
            return;
        }
        if (StreamingSettings.hasModel(this)) {
            MarkerPrefs.setEnabled(this, MarkerPrefs.STREAMING_MODE, false, true);
            return;
        }

        Context app = getApplicationContext();
        preparation = CompletableFuture.supplyAsync(() -> {
            try {
                StreamingSettings.prepare(app);
                MarkerPrefs.setEnabled(app, MarkerPrefs.STREAMING_MODE, false, true);
                return StreamingSettings.enabled(app);
            } catch (IOException | RuntimeException e) {
                Log.w("RecordingSettings", "Cannot prepare bundled streaming model", e);
                return false;
            }
        });
        bindStreaming();
    }

    private void bind(int switchId, String fileName, boolean inverted) {
        CompoundButton sw = findViewById(switchId);
        sw.setChecked(MarkerPrefs.isEnabled(this, fileName, inverted));
        sw.setOnCheckedChangeListener((button, checked) ->
                MarkerPrefs.setEnabled(this, fileName, inverted, checked));
    }
}
