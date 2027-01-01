package dev.voxflow.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.view.View;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Selective export dialog and pure-Java Markdown sanitization helpers
 * extracted from {@link RecordingDetailActivity}.
 */
final class RecordingExportDialog {
    interface ExportComposer {
        String compose(boolean includeText, boolean includeSummary,
                       boolean includeTasks, boolean includeMarks);
    }

    private RecordingExportDialog() {}

    static String stripChecklistFromSummary(String summary) {
        if (summary == null || summary.trim().isEmpty()) return "";
        String[] lines = summary.split("\\r?\\n", -1);
        List<String> kept = new ArrayList<>();
        RecordingTasks.FenceTracker fence1 = new RecordingTasks.FenceTracker();
        for (String line : lines) {
            if (fence1.consumeLine(line)) {
                kept.add(line);
                continue;
            }
            if (!fence1.inFence() && line.trim().matches("^[-*+]\\s+\\[[ xX]\\]\\s+.*")) {
                continue;
            }
            kept.add(line);
        }
        List<String> finalLines = new ArrayList<>();
        RecordingTasks.FenceTracker fence2 = new RecordingTasks.FenceTracker();
        for (int i = 0; i < kept.size(); i++) {
            String cur = kept.get(i);
            if (fence2.consumeLine(cur)) {
                finalLines.add(cur);
                continue;
            }
            String trimmed = cur.trim();
            if (!fence2.inFence() && trimmed.matches("(?iu)^#{1,3}\\s+(?:задачи|tasks|action items)\\s*#*$")) {
                boolean hasBody = false;
                for (int j = i + 1; j < kept.size(); j++) {
                    String next = kept.get(j).trim();
                    if (next.isEmpty()) continue;
                    if (next.startsWith("#")) break;
                    hasBody = true;
                    break;
                }
                if (!hasBody) continue;
            }
            finalLines.add(cur);
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < finalLines.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(finalLines.get(i));
        }
        return sb.toString().replaceAll("\\n{3,}", "\n\n").trim();
    }

    static String stripMarksAndSpeakers(String transcript) {
        if (transcript == null || transcript.trim().isEmpty()) return "";
        String[] lines = transcript.split("\\r?\\n", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            if (i > 0) sb.append('\n');
            String orig = lines[i];
            String afterTime = orig.replaceFirst("^\\s*\\[\\d{1,2}:\\d{2}(?::\\d{2})?]\\s*", "");
            boolean hadTimestamp = !afterTime.equals(orig);
            String cur = afterTime;
            // Bold speaker MUST contain a colon (either inside **Name:** or right after **Name**:).
            String noBold = cur.replaceFirst("^\\*\\*[^*\\n:]{1,48}:\\*\\*\\s+|^\\*\\*[^*\\n:]{1,48}\\*\\*:\\s+", "");
            if (!noBold.equals(cur)) {
                cur = noBold;
            } else if (hadTimestamp) {
                // Plain "Speaker: text" is stripped ONLY when anchored by a transcript timestamp.
                cur = cur.replaceFirst("^[\\p{L}\\p{N}_ .-]{1,40}:\\s+(?!//)", "");
            }
            sb.append(cur);
        }
        return sb.toString().trim();
    }

    static void show(Activity activity,
                     @Nullable JournalEntry current,
                     @Nullable File audioFile,
                     String rawTr,
                     String rawSum,
                     List<RecordingTasks.TaskItem> tasks,
                     ExportComposer composer,
                     View snackbarAnchor) {
        boolean hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L;

        float d = activity.getResources().getDisplayMetrics().density;
        LinearLayout container = new LinearLayout(activity);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(Math.round(20 * d), Math.round(12 * d), Math.round(20 * d), Math.round(8 * d));

        CheckBox cbText = new CheckBox(activity);
        cbText.setText(R.string.recording_export_part_text);
        cbText.setChecked(!rawTr.isEmpty());
        cbText.setEnabled(!rawTr.isEmpty());
        container.addView(cbText);

        CheckBox cbSummary = new CheckBox(activity);
        cbSummary.setText(R.string.recording_export_part_summary);
        cbSummary.setChecked(!rawSum.isEmpty());
        cbSummary.setEnabled(!rawSum.isEmpty());
        container.addView(cbSummary);

        CheckBox cbTasks = new CheckBox(activity);
        cbTasks.setText(R.string.recording_export_part_tasks);
        cbTasks.setChecked(!tasks.isEmpty());
        cbTasks.setEnabled(!tasks.isEmpty());
        container.addView(cbTasks);

        CheckBox cbMarks = new CheckBox(activity);
        cbMarks.setText(R.string.recording_export_part_marks);
        cbMarks.setChecked(true);
        container.addView(cbMarks);

        TextView previewLabel = new TextView(activity);
        previewLabel.setText(R.string.recording_export_preview_label);
        previewLabel.setTextSize(12.5f);
        previewLabel.setPadding(0, Math.round(10 * d), 0, Math.round(4 * d));
        previewLabel.setTextColor(MaterialColors.getColor(previewLabel,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158));
        container.addView(previewLabel);

        ScrollView previewScroll = new ScrollView(activity);
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(140 * d));
        previewScroll.setLayoutParams(pLp);
        previewScroll.setBackgroundResource(R.drawable.bg_group);
        TextView previewBox = new TextView(activity);
        previewBox.setPadding(Math.round(10 * d), Math.round(8 * d), Math.round(10 * d), Math.round(8 * d));
        previewBox.setTextSize(12.5f);
        previewBox.setTextColor(MaterialColors.getColor(previewBox,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
        previewScroll.addView(previewBox);
        container.addView(previewScroll);

        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(0, Math.round(12 * d), 0, 0);

        MaterialButton btnCopy = new MaterialButton(activity);
        btnCopy.setText(R.string.recording_export_copy);
        actions.addView(btnCopy);

        MaterialButton btnShareTxt = new MaterialButton(
                activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        btnShareTxt.setText(R.string.recording_export_share_text);
        actions.addView(btnShareTxt);

        MaterialButton btnShareMd = new MaterialButton(
                activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
        btnShareMd.setText(R.string.recording_export_share_md);
        actions.addView(btnShareMd);

        MaterialButton btnShareAudio = null;
        if (hasAudio) {
            btnShareAudio = new MaterialButton(
                    activity, null, com.google.android.material.R.attr.materialButtonOutlinedStyle);
            String audioExt = VoxFlowMarkdown.audioExtensionFor(
                    JournalMarkdownFormatter.buildAudioFileName(current));
            btnShareAudio.setText(activity.getString(R.string.md_share_audio_ext,
                    audioExt, RecorderMark.formatBytes(audioFile.length())));
            actions.addView(btnShareAudio);
        }
        container.addView(actions);

        Runnable refreshPreview = () -> {
            String composed = composer.compose(
                    cbText.isChecked(), cbSummary.isChecked(), cbTasks.isChecked(), cbMarks.isChecked());
            boolean nonEmpty = !composed.isEmpty();
            previewBox.setText(nonEmpty ? composed : activity.getString(R.string.recording_export_empty_selection));
            btnCopy.setEnabled(nonEmpty);
            btnShareTxt.setEnabled(nonEmpty);
            btnShareMd.setEnabled(nonEmpty);
        };
        CompoundButton.OnCheckedChangeListener onToggle = (b, c) -> refreshPreview.run();
        cbText.setOnCheckedChangeListener(onToggle);
        cbSummary.setOnCheckedChangeListener(onToggle);
        cbTasks.setOnCheckedChangeListener(onToggle);
        cbMarks.setOnCheckedChangeListener(onToggle);
        refreshPreview.run();

        ScrollView outer = new ScrollView(activity);
        outer.addView(container);

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.recording_export_title)
                .setView(outer)
                .setNegativeButton(R.string.variant_cancel, null)
                .show();

        btnCopy.setOnClickListener(v -> {
            String text = composer.compose(
                    cbText.isChecked(), cbSummary.isChecked(), cbTasks.isChecked(), cbMarks.isChecked());
            ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
            if (cm != null && !text.isEmpty()) {
                cm.setPrimaryClip(ClipData.newPlainText("VoxFlow export", text));
                Snackbar.make(snackbarAnchor, R.string.journal_copied, Snackbar.LENGTH_SHORT).show();
            }
            dialog.dismiss();
        });
        btnShareTxt.setOnClickListener(v -> {
            String text = composer.compose(
                    cbText.isChecked(), cbSummary.isChecked(), cbTasks.isChecked(), cbMarks.isChecked());
            if (!text.isEmpty()) {
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                activity.startActivity(Intent.createChooser(send, activity.getString(R.string.note_share)));
            }
            dialog.dismiss();
        });
        btnShareMd.setOnClickListener(v -> {
            String md = composer.compose(
                    cbText.isChecked(), cbSummary.isChecked(), cbTasks.isChecked(), cbMarks.isChecked());
            boolean ok = VoxFlowMarkdown.shareCustomMarkdownFile(
                    activity, current, md, activity.getString(R.string.note_share));
            if (!ok) {
                Snackbar.make(snackbarAnchor, R.string.md_share_failed, Snackbar.LENGTH_SHORT).show();
            }
            dialog.dismiss();
        });
        if (btnShareAudio != null) {
            btnShareAudio.setOnClickListener(v -> {
                boolean ok = VoxFlowMarkdown.shareAudioFile(
                        activity, current, audioFile, activity.getString(R.string.note_share));
                if (!ok) {
                    Snackbar.make(snackbarAnchor, R.string.md_share_audio_failed, Snackbar.LENGTH_SHORT).show();
                }
                dialog.dismiss();
            });
        }
    }
}
