package dev.voxflow.app;

import android.net.Uri;
import android.view.View;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

/**
 * Reusable SAF folder picker and settings dialog for {@link MarkdownMirror}.
 * Attach once in {@code onCreate} of {@link HomeActivity} or {@link JournalActivity}.
 */
final class MarkdownMirrorDialog {
    private final AppCompatActivity activity;
    private final Runnable onStateChanged;
    private final ActivityResultLauncher<Uri> pickFolderLauncher;

    MarkdownMirrorDialog(AppCompatActivity activity, @Nullable Runnable onStateChanged) {
        this.activity = activity;
        this.onStateChanged = onStateChanged;
        this.pickFolderLauncher = activity.registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(),
                uri -> {
                    if (uri == null) return;
                    String label = MarkdownMirror.setFolder(activity, uri);
                    notifyChanged();
                    runFullSync(label);
                });
    }

    void show() {
        boolean enabled = MarkdownMirror.isEnabled(activity);
        boolean hasAccess = enabled && MarkdownMirror.hasPersistedWritePermission(activity)
                && MarkdownMirror.getLastError(activity).isEmpty();
        String label = MarkdownMirror.getFolderLabel(activity);

        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.md_mirror_title);

        if (!enabled) {
            builder.setMessage(R.string.md_mirror_desc_off)
                    .setPositiveButton(R.string.md_mirror_pick, (d, w) -> launchPicker())
                    .setNegativeButton(R.string.variant_cancel, null);
        } else if (!hasAccess) {
            builder.setMessage(activity.getString(R.string.md_mirror_desc_error, label))
                    .setPositiveButton(R.string.md_mirror_pick, (d, w) -> launchPicker())
                    .setNeutralButton(R.string.md_mirror_disable, (d, w) -> disableMirror())
                    .setNegativeButton(R.string.variant_cancel, null);
        } else {
            builder.setMessage(activity.getString(R.string.md_mirror_desc_on, label))
                    .setPositiveButton(R.string.md_mirror_sync_now, (d, w) -> runFullSync(label))
                    .setNeutralButton(R.string.md_mirror_change, (d, w) -> launchPicker())
                    .setNegativeButton(R.string.md_mirror_disable, (d, w) -> disableMirror());
        }
        builder.show();
    }

    private void launchPicker() {
        Uri initial = MarkdownMirror.getTreeUri(activity);
        pickFolderLauncher.launch(initial);
    }

    private void disableMirror() {
        MarkdownMirror.disable(activity);
        notifyChanged();
        View anchor = activity.findViewById(android.R.id.content);
        if (anchor != null) {
            Snackbar.make(anchor, R.string.md_mirror_disabled_toast, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void runFullSync(String label) {
        JournalStore store = JournalStore.get(activity);
        MarkdownMirror.syncAllAsync(activity, store, (written, err) -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            notifyChanged();
            View anchor = activity.findViewById(android.R.id.content);
            if (anchor == null) return;
            if (err != null) {
                Snackbar.make(anchor,
                        activity.getString(R.string.md_mirror_sync_error, err),
                        Snackbar.LENGTH_LONG).show();
            } else {
                Snackbar.make(anchor,
                        activity.getString(R.string.md_mirror_sync_done, written, label),
                        Snackbar.LENGTH_SHORT).show();
            }
        });
    }

    private void notifyChanged() {
        if (onStateChanged != null) {
            onStateChanged.run();
        }
    }

    /** Formats a short status subtitle for HomeActivity's Markdown folder row. */
    static String statusSummary(AppCompatActivity activity) {
        if (!MarkdownMirror.isEnabled(activity)) {
            return activity.getString(R.string.md_mirror_sub_off);
        }
        if (!MarkdownMirror.hasPersistedWritePermission(activity)
                || !MarkdownMirror.getLastError(activity).isEmpty()) {
            return activity.getString(R.string.md_mirror_sub_error);
        }
        return activity.getString(R.string.md_mirror_sub_on, MarkdownMirror.getFolderLabel(activity));
    }
}
