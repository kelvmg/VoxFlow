package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.snackbar.Snackbar;

/**
 * Privacy & Data Transfer summary screen: clearly distinguishes on-device
 * speech/storage, optional AI server processing, and external Markdown folder
 * access, and revokes all saved server consents and active dictation processing.
 */
public class DataTransferActivity extends AppCompatActivity {
    private TextView serverSummaryView;
    private TextView folderSummaryView;
    private TextView processingValView;
    private TextView mirrorValView;
    private TextView resetStatusView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_data_transfer);

        serverSummaryView = findViewById(R.id.txt_data_server_summary);
        folderSummaryView = findViewById(R.id.txt_data_folder_summary);
        processingValView = findViewById(R.id.txt_data_processing_val);
        mirrorValView = findViewById(R.id.txt_data_mirror_val);
        resetStatusView = findViewById(R.id.txt_data_reset_status);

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
            PostProcessingSettings.RevocationReport report =
                    PostProcessingSettings.revokeConsentsAndDisable(this);
            String msg;
            if (!report.persisted) {
                msg = getString(R.string.data_transfer_consents_reset_failed);
            } else {
                boolean hadAnything = report.processingDisabled
                        || report.translationDisabled
                        || report.clearedConsents > 0;
                msg = getString(hadAnything
                        ? R.string.data_transfer_consents_reset_done
                        : R.string.data_transfer_consents_reset_none);
            }
            if (resetStatusView != null) {
                resetStatusView.setText(msg);
                resetStatusView.setVisibility(View.VISIBLE);
            }
            Snackbar.make(findViewById(android.R.id.content), msg, Snackbar.LENGTH_LONG).show();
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
            if (folderSummaryView != null) {
                folderSummaryView.setText(R.string.data_transfer_folder_off);
            }
        } else if (MarkdownMirror.hasAccessLost(this)) {
            String label = MarkdownMirror.getFolderLabel(this);
            mirrorValView.setText(R.string.mirror_restore_access);
            if (folderSummaryView != null) {
                folderSummaryView.setText(getString(R.string.data_transfer_folder_lost,
                        label.isEmpty() ? "Markdown" : label));
            }
        } else {
            String label = MarkdownMirror.getFolderLabel(this);
            String clean = label.isEmpty() ? getString(R.string.settings_on_short) : label;
            mirrorValView.setText(clean);
            if (folderSummaryView != null) {
                folderSummaryView.setText(getString(R.string.data_transfer_folder_on, clean));
            }
        }
    }
}
