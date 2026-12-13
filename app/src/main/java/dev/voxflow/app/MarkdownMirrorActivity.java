package dev.voxflow.app;

import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;

/**
 * Unified Markdown folder mirror settings screen (shared across Recordings,
 * Notes, Dialogues, and Data Transfer).
 */
public class MarkdownMirrorActivity extends AppCompatActivity {
    private View accessLostBanner;
    private TextView folderNameView;
    private TextView folderStatusView;
    private TextView lastErrorView;
    private MaterialButton disableButton;
    private MaterialButton primaryButton;

    private final ActivityResultLauncher<Uri> folderPicker = registerForActivityResult(
            new ActivityResultContracts.OpenDocumentTree(),
            uri -> {
                if (uri == null) return;
                String label = MarkdownMirror.setFolder(this, uri);
                refresh();
                runExportAll();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_markdown_mirror);

        accessLostBanner = findViewById(R.id.banner_mirror_access_lost);
        folderNameView = findViewById(R.id.txt_mirror_folder_name);
        folderStatusView = findViewById(R.id.txt_mirror_folder_status);
        lastErrorView = findViewById(R.id.txt_mirror_last_error);
        disableButton = findViewById(R.id.btn_mirror_disable);
        primaryButton = findViewById(R.id.btn_mirror_primary);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.row_mirror_folder).setOnClickListener(v -> {
            Haptics.keyTap(v);
            folderPicker.launch(MarkdownMirror.getTreeUri(this));
        });
        disableButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            MarkdownMirror.disable(this);
            Toast.makeText(this, R.string.md_mirror_disabled_toast, Toast.LENGTH_SHORT).show();
            refresh();
        });
        primaryButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            if (!MarkdownMirror.isEnabled(this) || MarkdownMirror.hasAccessLost(this)) {
                folderPicker.launch(MarkdownMirror.getTreeUri(this));
            } else {
                runExportAll();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean enabled = MarkdownMirror.isEnabled(this);
        boolean accessLost = MarkdownMirror.hasAccessLost(this);
        String label = MarkdownMirror.getFolderLabel(this);
        String err = MarkdownMirror.getLastError(this);

        accessLostBanner.setVisibility(accessLost ? View.VISIBLE : View.GONE);
        disableButton.setVisibility(enabled ? View.VISIBLE : View.GONE);

        if (!enabled) {
            folderNameView.setText(R.string.settings_markdown_copies);
            folderStatusView.setText(R.string.mirror_copies_disabled);
            primaryButton.setText(R.string.mirror_choose_folder_btn);
        } else if (accessLost) {
            folderNameView.setText(label.isEmpty() ? getString(R.string.mirror_screen_title) : label);
            folderStatusView.setText(R.string.mirror_restore_access);
            primaryButton.setText(R.string.mirror_restore_access);
        } else {
            folderNameView.setText(label.isEmpty() ? getString(R.string.mirror_screen_title) : label);
            folderStatusView.setText(R.string.mirror_copies_enabled);
            primaryButton.setText(R.string.mirror_export_all_now);
        }

        if (!accessLost && !err.isEmpty()) {
            lastErrorView.setVisibility(View.VISIBLE);
            lastErrorView.setText(err);
        } else {
            lastErrorView.setVisibility(View.GONE);
        }
    }

    private void runExportAll() {
        primaryButton.setEnabled(false);
        MarkdownMirror.syncAllDetailedAsync(this, JournalStore.get(this), (written, failed, err) -> {
            if (isFinishing() || isDestroyed()) return;
            primaryButton.setEnabled(true);
            refresh();
            if ("access_lost".equals(err)) {
                Toast.makeText(this, R.string.mirror_access_lost_banner, Toast.LENGTH_LONG).show();
            } else if (failed > 0) {
                Toast.makeText(this,
                        getString(R.string.mirror_partial_failure, written, failed),
                        Toast.LENGTH_LONG).show();
            } else if (err != null) {
                Toast.makeText(this, getString(R.string.md_mirror_sync_error, err), Toast.LENGTH_LONG).show();
            } else {
                String label = MarkdownMirror.getFolderLabel(this);
                Toast.makeText(this, getString(R.string.md_mirror_sync_done, written, label),
                        Toast.LENGTH_SHORT).show();
            }
        });
    }
}
