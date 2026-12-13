package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

/**
 * Privacy & Data Transfer summary screen: clearly distinguishes on-device
 * speech/storage from optional server text processing and allows resetting
 * all saved server consents in one tap.
 */
public class DataTransferActivity extends AppCompatActivity {
    private TextView serverSummaryView;
    private TextView processingValView;
    private TextView mirrorValView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_data_transfer);

        serverSummaryView = findViewById(R.id.txt_data_server_summary);
        processingValView = findViewById(R.id.txt_data_processing_val);
        mirrorValView = findViewById(R.id.txt_data_mirror_val);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.row_data_processing).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, ProcessingActivity.class));
        });
        findViewById(R.id.row_data_mirror).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, MarkdownMirrorActivity.class));
        });
        findViewById(R.id.btn_reset_consents).setOnClickListener(v -> {
            Haptics.keyTap(v);
            PostProcessingSettings.clearKeyboardConsents(this);
            getSharedPreferences("voxflow_note_consent", MODE_PRIVATE).edit().clear().apply();
            getSharedPreferences("voxflow_recording_consent", MODE_PRIVATE).edit().clear().apply();
            getSharedPreferences("voxflow_dialogue_consent", MODE_PRIVATE).edit().clear().apply();
            Toast.makeText(this, R.string.data_transfer_consents_reset_done, Toast.LENGTH_SHORT).show();
            refresh();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        String host = PostProcessingSettings.displayHost(this);
        String model = PostProcessingSettings.getModel(this);
        if (host.isEmpty() || model.isEmpty()) {
            serverSummaryView.setText(R.string.data_transfer_server_none);
        } else {
            serverSummaryView.setText(host + " · " + model);
        }
        processingValView.setText(PostProcessingSettings.isEnabled(this)
                ? R.string.settings_on_short : R.string.settings_off_short);
        if (!MarkdownMirror.isEnabled(this)) {
            mirrorValView.setText(R.string.settings_off_short);
        } else if (MarkdownMirror.hasAccessLost(this)) {
            mirrorValView.setText(R.string.mirror_restore_access);
        } else {
            String label = MarkdownMirror.getFolderLabel(this);
            mirrorValView.setText(label.isEmpty() ? getString(R.string.settings_on_short) : label);
        }
    }
}
