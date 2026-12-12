package dev.voxflow.app;

import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;
import com.google.android.material.snackbar.Snackbar;

import java.util.List;

/**
 * Dialog for managing VoxFlow's optional on-device speaker diarization bundle
 * (~28.5 MB: pyannote-segmentation-3.0 + 3D-Speaker CAM++) and the local
 * speaker voiceprint database stored in {@link JournalStore}.
 */
final class SpeakerProfilesDialog {
    interface OnSpeakerFilterSelected {
        void onFilter(long profileId, String profileName);
    }

    private SpeakerProfilesDialog() {}

    static void show(AppCompatActivity activity, @Nullable Runnable onChanged) {
        show(activity, onChanged, null);
    }

    static void show(AppCompatActivity activity,
                     @Nullable Runnable onChanged,
                     @Nullable OnSpeakerFilterSelected onFilter) {
        final float d = activity.getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        int gap = Math.round(12 * d);

        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, Math.round(12 * d), pad, Math.round(8 * d));
        scroll.addView(root);

        int onSurface = MaterialColors.getColor(
                activity, com.google.android.material.R.attr.colorOnSurface, 0xFFEAECEF);
        int muted = MaterialColors.getColor(
                activity, com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        int primary = activity.getColor(R.color.md_primary);
        int limeBg = activity.getColor(R.color.md_primary_container);
        int limeInk = activity.getColor(R.color.md_on_primary_container);

        final DiarizationModels.Handle[] activeDownload = {null};
        final AlertDialog[] dialogRef = {null};

        Runnable rebuild = new Runnable() {
            @Override
            public void run() {
                root.removeAllViews();
                boolean installed = DiarizationModels.isInstalled(activity);
                boolean needsUpgrade = !installed && DiarizationModels.needsSegmentationUpgrade(activity);

                // Module status summary
                TextView status = new TextView(activity);
                status.setText(installed
                        ? R.string.diar_module_installed
                        : (needsUpgrade ? R.string.diar_module_upgrade_available : R.string.diar_module_not_installed));
                status.setTextSize(13.5f);
                status.setTextColor(muted);
                root.addView(status);

                if (!installed) {
                    ProgressBar bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
                    bar.setMax(100);
                    bar.setVisibility(View.GONE);
                    LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    barLp.topMargin = Math.round(10 * d);
                    root.addView(bar, barLp);

                    TextView dlProgressText = new TextView(activity);
                    dlProgressText.setTextSize(12.5f);
                    dlProgressText.setTextColor(primary);
                    dlProgressText.setVisibility(View.GONE);
                    LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    ptLp.topMargin = Math.round(4 * d);
                    root.addView(dlProgressText, ptLp);

                    MaterialButton btnDownload = new MaterialButton(activity);
                    btnDownload.setText(needsUpgrade ? R.string.diar_module_upgrade : R.string.diar_module_download);
                    btnDownload.setBackgroundColor(limeBg);
                    btnDownload.setTextColor(limeInk);
                    btnDownload.setCornerRadius(Math.round(12 * d));
                    LinearLayout.LayoutParams btnLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    btnLp.topMargin = gap;
                    root.addView(btnDownload, btnLp);

                    btnDownload.setOnClickListener(v -> {
                        if (activeDownload[0] != null) return;
                        btnDownload.setEnabled(false);
                        bar.setVisibility(View.VISIBLE);
                        bar.setProgress(0);
                        dlProgressText.setVisibility(View.VISIBLE);
                        dlProgressText.setText(activity.getString(
                                R.string.diar_module_downloading,
                                RecorderMark.formatBytes(0L),
                                RecorderMark.formatBytes(DiarizationModels.pendingDownloadBytes(activity))));

                        activeDownload[0] = DiarizationModels.downloadAsync(
                                activity, new DiarizationModels.DownloadListener() {
                                    @Override
                                    public void onProgress(long downloaded, long total) {
                                        if (activity.isFinishing()) return;
                                        int pct = total > 0 ? (int) ((downloaded * 100L) / total) : 0;
                                        bar.setProgress(Math.max(0, Math.min(100, pct)));
                                        dlProgressText.setText(activity.getString(
                                                R.string.diar_module_downloading,
                                                RecorderMark.formatBytes(downloaded),
                                                RecorderMark.formatBytes(total)));
                                    }

                                    @Override
                                    public void onCompleted() {
                                        activeDownload[0] = null;
                                        if (activity.isFinishing()) return;
                                        if (onChanged != null) onChanged.run();
                                        View anchor = activity.findViewById(android.R.id.content);
                                        if (anchor != null) {
                                            Snackbar.make(anchor, R.string.diar_module_downloaded,
                                                    Snackbar.LENGTH_SHORT).show();
                                        }
                                        run();
                                    }

                                    @Override
                                    public void onCancelled() {
                                        activeDownload[0] = null;
                                        if (!activity.isFinishing()) run();
                                    }

                                    @Override
                                    public void onError(String message) {
                                        activeDownload[0] = null;
                                        if (activity.isFinishing()) return;
                                        btnDownload.setEnabled(true);
                                        bar.setVisibility(View.GONE);
                                        dlProgressText.setTextColor(activity.getColor(R.color.wave_rec_start));
                                        dlProgressText.setText(activity.getString(
                                                R.string.diar_module_download_error, message));
                                    }
                                });
                    });
                } else {
                    // Enable/disable switch
                    MaterialSwitch toggle = new MaterialSwitch(activity);
                    toggle.setText(R.string.diar_toggle_label);
                    toggle.setTextColor(onSurface);
                    toggle.setChecked(DiarizationModels.isEnabled(activity));
                    LinearLayout.LayoutParams swLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    swLp.topMargin = gap;
                    toggle.setOnCheckedChangeListener((b, checked) -> {
                        DiarizationModels.setEnabled(activity, checked);
                        if (onChanged != null) onChanged.run();
                    });
                    root.addView(toggle, swLp);

                    MaterialSwitch autoMatchToggle = new MaterialSwitch(activity);
                    autoMatchToggle.setText(R.string.diar_auto_match_label);
                    autoMatchToggle.setTextColor(onSurface);
                    autoMatchToggle.setChecked(DiarizationModels.isAutoMatchEnabled(activity));
                    LinearLayout.LayoutParams amLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    amLp.topMargin = Math.round(4 * d);
                    autoMatchToggle.setOnCheckedChangeListener((b, checked) ->
                            DiarizationModels.setAutoMatchEnabled(activity, checked));
                    root.addView(autoMatchToggle, amLp);

                    // Speaker count hint selector: Auto / 2 / 3 / 4
                    TextView countTitle = new TextView(activity);
                    countTitle.setText(R.string.diar_count_label);
                    countTitle.setTextSize(12.5f);
                    countTitle.setTextColor(muted);
                    LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    ctLp.topMargin = Math.round(8 * d);
                    root.addView(countTitle, ctLp);

                    LinearLayout countRow = new LinearLayout(activity);
                    countRow.setOrientation(LinearLayout.HORIZONTAL);
                    LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    crLp.topMargin = Math.round(6 * d);
                    root.addView(countRow, crLp);

                    int[] hints = {0, 2, 3, 4};
                    int currentHint = DiarizationModels.getSpeakerCountHint(activity);
                    for (int h : hints) {
                        TextView chip = new TextView(activity);
                        boolean selected = (h == currentHint);
                        chip.setText(h == 0
                                ? activity.getString(R.string.diar_count_auto)
                                : activity.getString(R.string.diar_count_fixed, h));
                        chip.setTextSize(13f);
                        chip.setGravity(Gravity.CENTER);
                        chip.setPadding(Math.round(14 * d), Math.round(7 * d), Math.round(14 * d), Math.round(7 * d));
                        chip.setBackgroundResource(selected ? R.drawable.bg_pill_lime : R.drawable.bg_filter_chip);
                        chip.setTextColor(selected ? limeInk : onSurface);
                        chip.setClickable(true);
                        chip.setFocusable(true);
                        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                        lp.setMarginEnd(Math.round(6 * d));
                        chip.setLayoutParams(lp);
                        chip.setOnClickListener(v -> {
                            Haptics.keyTap(v);
                            DiarizationModels.setSpeakerCountHint(activity, h);
                            run();
                        });
                        countRow.addView(chip);
                    }

                    // Remove module link
                    TextView btnDeleteModule = new TextView(activity);
                    btnDeleteModule.setText(R.string.diar_module_delete);
                    btnDeleteModule.setTextSize(12.5f);
                    btnDeleteModule.setTextColor(activity.getColor(R.color.wave_rec_start));
                    btnDeleteModule.setPadding(0, Math.round(10 * d), 0, Math.round(4 * d));
                    btnDeleteModule.setClickable(true);
                    btnDeleteModule.setFocusable(true);
                    btnDeleteModule.setOnClickListener(v -> {
                        DiarizationModels.delete(activity);
                        if (onChanged != null) onChanged.run();
                        View anchor = activity.findViewById(android.R.id.content);
                        if (anchor != null) {
                            Snackbar.make(anchor, R.string.diar_module_deleted, Snackbar.LENGTH_SHORT).show();
                        }
                        run();
                    });
                    root.addView(btnDeleteModule);
                }

                // Divider before local voice database
                View divider = new View(activity);
                divider.setBackgroundColor(MaterialColors.getColor(
                        activity, com.google.android.material.R.attr.colorOutlineVariant, 0xFF333742));
                LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, Math.max(1, Math.round(d)));
                divLp.topMargin = gap;
                divLp.bottomMargin = gap;
                root.addView(divider, divLp);

                JournalStore store = JournalStore.get(activity);
                List<SpeakerMatcher.SpeakerProfile> profiles = store.listSpeakerProfiles();
                java.util.Map<Long, Integer> recordingCounts = store.countRecordingsBySpeakerProfile(profiles);

                TextView voicesHeading = new TextView(activity);
                voicesHeading.setText(activity.getString(R.string.diar_voices_heading, profiles.size()));
                voicesHeading.setTextSize(14f);
                voicesHeading.setTextColor(onSurface);
                voicesHeading.setTypeface(voicesHeading.getTypeface(), android.graphics.Typeface.BOLD);
                root.addView(voicesHeading);

                if (profiles.isEmpty()) {
                    TextView empty = new TextView(activity);
                    empty.setText(R.string.diar_voices_empty);
                    empty.setTextSize(13f);
                    empty.setTextColor(muted);
                    LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                    eLp.topMargin = Math.round(6 * d);
                    root.addView(empty, eLp);
                } else {
                    for (SpeakerMatcher.SpeakerProfile profile : profiles) {
                        int recCount = recordingCounts.containsKey(profile.id)
                                ? recordingCounts.get(profile.id) : 0;
                        LinearLayout row = new LinearLayout(activity);
                        row.setOrientation(LinearLayout.HORIZONTAL);
                        row.setGravity(Gravity.CENTER_VERTICAL);
                        row.setBackgroundResource(R.drawable.bg_group);
                        row.setPadding(Math.round(12 * d), Math.round(10 * d),
                                Math.round(10 * d), Math.round(10 * d));
                        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                        rLp.topMargin = Math.round(8 * d);

                        LinearLayout info = new LinearLayout(activity);
                        info.setOrientation(LinearLayout.VERTICAL);
                        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(
                                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                        if (onFilter != null && recCount > 0) {
                            info.setClickable(true);
                            info.setFocusable(true);
                            info.setOnClickListener(v -> {
                                Haptics.keyTap(v);
                                if (dialogRef[0] != null) dialogRef[0].dismiss();
                                onFilter.onFilter(profile.id, profile.name);
                            });
                        }

                        TextView nameTv = new TextView(activity);
                        nameTv.setText(profile.name);
                        nameTv.setTextSize(14.5f);
                        nameTv.setTextColor(onSurface);
                        info.addView(nameTv);

                        TextView metaTv = new TextView(activity);
                        metaTv.setText(activity.getString(R.string.diar_voice_samples, recCount));
                        metaTv.setTextSize(12f);
                        metaTv.setTextColor(onFilter != null && recCount > 0 ? primary : muted);
                        info.addView(metaTv);

                        row.addView(info, iLp);

                        TextView renameBtn = new TextView(activity);
                        renameBtn.setText(R.string.md_mode_edit);
                        renameBtn.setTextSize(12.5f);
                        renameBtn.setTextColor(primary);
                        renameBtn.setPadding(Math.round(8 * d), Math.round(6 * d),
                                Math.round(8 * d), Math.round(6 * d));
                        renameBtn.setClickable(true);
                        renameBtn.setFocusable(true);
                        renameBtn.setOnClickListener(v -> promptRenameProfile(activity, store, profile, this));
                        row.addView(renameBtn);

                        TextView delBtn = new TextView(activity);
                        delBtn.setText(R.string.journal_delete);
                        delBtn.setTextSize(12.5f);
                        delBtn.setTextColor(activity.getColor(R.color.wave_rec_start));
                        delBtn.setPadding(Math.round(8 * d), Math.round(6 * d),
                                Math.round(4 * d), Math.round(6 * d));
                        delBtn.setClickable(true);
                        delBtn.setFocusable(true);
                        delBtn.setOnClickListener(v -> {
                            store.deleteSpeakerProfile(profile.id);
                            View anchor = activity.findViewById(android.R.id.content);
                            if (anchor != null) {
                                Snackbar.make(anchor, R.string.diar_voice_deleted, Snackbar.LENGTH_SHORT).show();
                            }
                            run();
                        });
                        row.addView(delBtn);

                        root.addView(row, rLp);
                    }
                }
            }
        };

        rebuild.run();

        AlertDialog dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.diar_title)
                .setView(scroll)
                .setPositiveButton(R.string.md_mode_done, null)
                .create();
        dialog.setOnDismissListener(d2 -> {
            if (activeDownload[0] != null) {
                activeDownload[0].cancel();
                activeDownload[0] = null;
            }
        });
        dialogRef[0] = dialog;
        dialog.show();
    }

    private static void promptRenameProfile(
            AppCompatActivity activity,
            JournalStore store,
            SpeakerMatcher.SpeakerProfile profile,
            Runnable refresh) {
        EditText input = new EditText(activity);
        input.setSingleLine(true);
        input.setHint(R.string.diar_rename_speaker_hint);
        input.setText(profile.name);
        input.setSelection(input.getText().length());

        int pad = Math.round(20 * activity.getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(activity);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.diar_rename_speaker_title)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_save, (d, w) -> {
                    String next = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!next.isEmpty()) {
                        store.renameSpeakerProfile(profile.id, next);
                        refresh.run();
                    }
                })
                .show();
    }
}
