package dev.voxflow.app;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.util.ArrayList;
import java.util.List;

/**
 * Voice recorder screen connected to {@link RecorderService}. Supports both
 * short voice thoughts and long background meetings with pause/resume, live
 * waveform, timestamped bookmarks, and automatic local transcription on stop.
 */
public class RecorderActivity extends AppCompatActivity implements RecorderService.Listener {
    private static final String TAG = "VoxFlowRecorderUI";
    private static final int REQUEST_PERMISSIONS = 61;

    private View statusDot;
    private TextView badgeView;
    private TextView timerView;
    private WaveformView waveformView;
    private View modelRow;
    private View modelChevron;
    private LinearLayout secondaryButtonsRow;
    private MaterialButton addMarkButton;
    private TextView modelText;
    private TextView modelSubText;
    private TextView marksHeader;
    private LinearLayout marksContainer;
    private MaterialButton startButton;
    private View activeControls;
    private View cancelButton;
    private MaterialButton pauseButton;
    private MaterialButton stopButton;

    private List<DialogueSettings.InstalledModel> installedModels = new ArrayList<>();
    private DialogueSettings.InstalledModel selectedModel;
    private boolean pendingStartAfterPermission = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recorder);

        statusDot = findViewById(R.id.dot_recorder_status);
        badgeView = findViewById(R.id.txt_recorder_badge);
        timerView = findViewById(R.id.txt_recorder_timer);
        waveformView = findViewById(R.id.recorder_waveform);
        modelRow = findViewById(R.id.row_recorder_model);
        modelChevron = findViewById(R.id.icon_recorder_model_chevron);
        secondaryButtonsRow = findViewById(R.id.recorder_secondary_buttons);
        addMarkButton = findViewById(R.id.btn_recorder_add_mark);
        modelText = findViewById(R.id.txt_recorder_model);
        modelSubText = findViewById(R.id.txt_recorder_model_sub);
        marksHeader = findViewById(R.id.txt_recorder_marks_header);
        marksContainer = findViewById(R.id.recorder_marks_container);
        startButton = findViewById(R.id.btn_recorder_start);
        activeControls = findViewById(R.id.recorder_active_controls);
        cancelButton = findViewById(R.id.btn_recorder_cancel);
        pauseButton = findViewById(R.id.btn_recorder_pause);
        stopButton = findViewById(R.id.btn_recorder_stop);
        applyResponsiveSecondaryButtons(getResources().getConfiguration());

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        modelRow.setOnClickListener(v -> showModelPicker());
        startButton.setOnClickListener(v -> requestAndStart());
        addMarkButton.setOnClickListener(v -> onAddMark());
        pauseButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            RecorderService.togglePause(this);
        });
        stopButton.setOnClickListener(v -> {
            Haptics.recordStop(v);
            boolean canTranscribe = selectedModel != null;
            RecorderService.stopAndSave(this, canTranscribe,
                    selectedModel == null ? "" : selectedModel.name,
                    selectedModel == null ? "" : selectedModel.key);
        });
        cancelButton.setOnClickListener(v -> confirmDiscard());
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyResponsiveSecondaryButtons(newConfig);
    }

    void applyResponsiveSecondaryButtons(android.content.res.Configuration cfg) {
        if (secondaryButtonsRow == null || addMarkButton == null || pauseButton == null || cfg == null) return;
        boolean stack = cfg.screenWidthDp < 360 && cfg.fontScale >= 1.3f;
        float d = getResources().getDisplayMetrics().density;
        int gap = Math.round(8 * d);
        if (stack) {
            secondaryButtonsRow.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp2.topMargin = gap;
            addMarkButton.setLayoutParams(lp1);
            pauseButton.setLayoutParams(lp2);
        } else {
            secondaryButtonsRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp1.setMarginEnd(Math.round(5 * d));
            LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            lp2.setMarginStart(Math.round(5 * d));
            addMarkButton.setLayoutParams(lp1);
            pauseButton.setLayoutParams(lp2);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        RecorderService.addListener(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshModels();
        syncFromService();
    }

    @Override
    protected void onStop() {
        RecorderService.removeListener(this);
        super.onStop();
    }

    private void refreshModels() {
        List<ModelCatalog.Entry> catalog = new ArrayList<>();
        try {
            catalog = ModelCatalog.load(this);
        } catch (Exception e) {
            Log.w(TAG, "Cannot load catalog", e);
        }
        installedModels = DialogueSettings.listInstalledModels(this, catalog);

        if (selectedModel != null) {
            DialogueSettings.InstalledModel stillThere = null;
            for (DialogueSettings.InstalledModel m : installedModels) {
                if (m.key.equals(selectedModel.key)) {
                    stillThere = m;
                    break;
                }
            }
            selectedModel = stillThere;
        }
        if (selectedModel == null && !installedModels.isEmpty()) {
            selectedModel = defaultActiveModel(installedModels);
        }

        boolean active = RecorderService.isActive();
        if (modelRow != null) {
            modelRow.setVisibility(active ? View.GONE : View.VISIBLE);
        }
        if (selectedModel != null) {
            modelText.setText(selectedModel.name);
            modelText.setTextColor(getColor(R.color.md_primary));
            if (modelSubText != null) modelSubText.setVisibility(View.GONE);
            if (modelChevron != null) modelChevron.setVisibility(View.VISIBLE);
            stopButton.setText(R.string.recorder_stop_transcribe);
            stopButton.setOnLongClickListener(v -> {
                Haptics.recordStop(v);
                RecorderService.stopAndSave(this, false, "");
                return true;
            });
        } else {
            modelText.setText(R.string.recorder_audio_only_line1);
            modelText.setTextColor(MaterialColors.getColor(modelText,
                    com.google.android.material.R.attr.colorOnSurface, 0xFF14161A));
            if (modelSubText != null) {
                modelSubText.setText(R.string.recorder_audio_only_line2);
                modelSubText.setVisibility(View.VISIBLE);
            }
            if (modelChevron != null) modelChevron.setVisibility(View.VISIBLE);
            stopButton.setText(R.string.recorder_stop_save);
            stopButton.setOnLongClickListener(null);
        }
    }

    static DialogueSettings.InstalledModel defaultActiveModel(List<DialogueSettings.InstalledModel> models) {
        if (models == null || models.isEmpty()) return null;
        for (DialogueSettings.InstalledModel m : models) {
            if (m.streaming) return m;
        }
        return models.get(0);
    }

    private void showModelPicker() {
        if (installedModels.isEmpty()) {
            startActivity(new Intent(this, ModelsActivity.class));
            return;
        }
        String[] names = new String[installedModels.size()];
        int checked = 0;
        for (int i = 0; i < installedModels.size(); i++) {
            DialogueSettings.InstalledModel m = installedModels.get(i);
            names[i] = m.name;
            if (selectedModel != null && m.key.equals(selectedModel.key)) {
                checked = i;
            }
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recorder_model_picker_title)
                .setSingleChoiceItems(names, checked, (dialog, which) -> {
                    selectedModel = installedModels.get(which);
                    refreshModels();
                    dialog.dismiss();
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void requestAndStart() {
        if (!MicPermissionHelper.hasMicPermission(this)) {
            String extraNotif = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED)
                    ? Manifest.permission.POST_NOTIFICATIONS : null;
            pendingStartAfterPermission = MicPermissionHelper.requestMicOrOpenSettings(
                    this, REQUEST_PERMISSIONS, extraNotif);
            return;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
                && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            // Request notification permission politely alongside starting, never blocking mic.
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQUEST_PERMISSIONS);
        }
        startRecordingNow();
    }

    private void startRecordingNow() {
        MicrophoneArbiter.Conflict conflict =
                MicrophoneArbiter.checkAvailability(MicrophoneArbiter.Owner.RECORDER);
        if (conflict != MicrophoneArbiter.Conflict.NONE) {
            String msg = MicrophoneArbiter.conflictMessage(this, conflict);
            if (msg != null) {
                Snackbar.make(startButton, msg, Snackbar.LENGTH_LONG).show();
            }
            return;
        }
        Haptics.recordStart(startButton);
        RecorderService.startNewRecording(this, selectedModel == null ? "" : selectedModel.name);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS && pendingStartAfterPermission) {
            pendingStartAfterPermission = false;
            if (MicPermissionHelper.hasMicPermission(this)) {
                startRecordingNow();
            } else {
                MicPermissionHelper.showDeniedSnackbar(this, startButton);
            }
        }
    }

    private void onAddMark() {
        Haptics.keyTap(addMarkButton);
        RecorderService.addMark(getString(R.string.recorder_mark_default));
    }

    private void confirmDiscard() {
        boolean paused = RecorderService.isPaused();
        String elapsed = RecorderMark.formatTime(RecorderService.getElapsedMs());
        int bodyRes = paused
                ? R.string.recorder_cancel_confirm_body_paused
                : R.string.recorder_cancel_confirm_body_active;
        int keepRes = paused
                ? R.string.recorder_cancel_keep_paused
                : R.string.recorder_cancel_keep_recording;
        androidx.appcompat.app.AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recorder_cancel_confirm_title)
                .setMessage(getString(bodyRes, elapsed))
                .setNegativeButton(keepRes, null)
                .setPositiveButton(R.string.recorder_discard, (d, w) -> {
                    RecorderService.cancelRecording(this);
                })
                .show();
        android.widget.Button pos = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE);
        if (pos != null) {
            pos.setTextColor(getColor(R.color.md_error));
        }
    }

    private void syncFromService() {
        boolean active = RecorderService.isActive();
        boolean paused = RecorderService.isPaused();
        long elapsed = RecorderService.getElapsedMs();
        renderState(active, paused, elapsed);
        renderMarks(RecorderService.getMarksSnapshot());
    }

    private void renderState(boolean active, boolean paused, long elapsedMs) {
        String timeText = RecorderMark.formatTime(elapsedMs);
        timerView.setText(timeText);
        if (modelRow != null) {
            modelRow.setVisibility(active ? View.GONE : View.VISIBLE);
        }
        if (cancelButton != null) {
            cancelButton.setVisibility(active ? View.VISIBLE : View.GONE);
        }

        int muted = MaterialColors.getColor(badgeView,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        if (active && !paused) {
            badgeView.setText(R.string.recorder_bg_badge_active);
            badgeView.setTextColor(getColor(R.color.pad_rec_start));
            if (statusDot != null) {
                statusDot.setVisibility(View.VISIBLE);
                statusDot.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                        getColor(R.color.pad_rec_start)));
            }
            waveformView.setWaveState(WaveformView.WaveState.RECORDING);
            startButton.setVisibility(View.GONE);
            activeControls.setVisibility(View.VISIBLE);
            pauseButton.setText(R.string.recorder_pause);
            pauseButton.setIconResource(R.drawable.ic_pause);
            pauseButton.setContentDescription(getString(R.string.recorder_pause));
        } else if (active) {
            badgeView.setText(RecorderService.isPausedAfterCall()
                    ? R.string.recorder_paused_after_call
                    : R.string.recorder_bg_badge_paused);
            badgeView.setTextColor(getColor(R.color.status_warn));
            if (statusDot != null) {
                statusDot.setVisibility(View.VISIBLE);
                statusDot.setBackgroundTintList(android.content.res.ColorStateList.valueOf(
                        getColor(R.color.status_warn)));
            }
            waveformView.setWaveState(WaveformView.WaveState.IDLE);
            startButton.setVisibility(View.GONE);
            activeControls.setVisibility(View.VISIBLE);
            pauseButton.setText(R.string.recorder_resume);
            pauseButton.setIconResource(R.drawable.vf_contour_record);
            pauseButton.setContentDescription(getString(R.string.recorder_resume));
        } else {
            badgeView.setText(R.string.recorder_bg_badge_idle);
            badgeView.setTextColor(muted);
            if (statusDot != null) {
                statusDot.setVisibility(View.GONE);
            }
            waveformView.setWaveState(WaveformView.WaveState.IDLE);
            waveformView.setLevel(0f);
            startButton.setVisibility(View.VISIBLE);
            activeControls.setVisibility(View.GONE);
        }
    }

    private void renderMarks(List<RecorderMark> marks) {
        marksContainer.removeAllViews();
        if (marks == null || marks.isEmpty()) {
            marksHeader.setVisibility(View.GONE);
            return;
        }
        marksHeader.setVisibility(View.VISIBLE);
        marksHeader.setText(getString(R.string.recorder_marks_header, marks.size()));

        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(12 * d);
        int padV = Math.round(10 * d);
        int gap = Math.round(8 * d);
        int ink = MaterialColors.getColor(marksContainer,
                com.google.android.material.R.attr.colorOnSurface, 0xFFF3F5F8);
        int muted = MaterialColors.getColor(marksContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);

        for (int i = marks.size() - 1; i >= 0; i--) {
            RecorderMark mark = marks.get(i);
            int index = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(padH, padV, padH, padV);
            row.setBackgroundResource(R.drawable.bg_group);
            row.setClickable(true);
            row.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = gap;
            row.setLayoutParams(lp);

            TextView ts = new TextView(this);
            ts.setText(RecorderMark.formatTime(mark.timeMs));
            ts.setTextColor(getColor(R.color.md_primary));
            ts.setTextSize(13f);
            ts.setPadding(0, 0, Math.round(10 * d), 0);
            row.addView(ts);

            TextView label = new TextView(this);
            label.setText(mark.label.isEmpty() ? getString(R.string.recorder_mark_default) : mark.label);
            label.setTextColor(ink);
            label.setTextSize(14f);
            LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(label, labelLp);

            ImageView edit = new ImageView(this);
            edit.setImageResource(R.drawable.ic_edit);
            edit.setColorFilter(muted);
            int iconSize = Math.round(18 * d);
            row.addView(edit, new LinearLayout.LayoutParams(iconSize, iconSize));

            row.setOnClickListener(v -> promptRenameMark(index, mark.label));
            marksContainer.addView(row);
        }
    }

    private void promptRenameMark(int index, String current) {
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.recorder_mark_hint);
        input.setText(current);
        input.setSelection(input.getText().length());

        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recorder_mark_rename)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_save, (d, w) -> {
                    String next = input.getText() == null ? "" : input.getText().toString().trim();
                    RecorderService.updateMarkLabel(index, next);
                })
                .show();
    }

    @Override
    public void onRecorderStateChanged(boolean active, boolean paused, long elapsedMs) {
        renderState(active, paused, elapsedMs);
    }

    @Override
    public void onRecorderLevel(float normalizedLevel) {
        waveformView.setLevel(normalizedLevel);
    }

    @Override
    public void onRecorderMarksChanged(List<RecorderMark> marks) {
        renderMarks(marks);
    }

    @Override
    public void onRecorderSaved(long entryId, boolean autoTranscribe) {
        if (entryId <= 0) {
            onRecorderError(getString(R.string.recorder_error_save_failed));
            return;
        }
        Intent detail = new Intent(this, RecordingDetailActivity.class);
        detail.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, entryId);
        // RecorderService already enqueued background transcription via VoxFlowJobQueue.
        detail.putExtra(RecordingDetailActivity.EXTRA_AUTO_TRANSCRIBE, false);
        if (selectedModel != null) {
            detail.putExtra(RecordingDetailActivity.EXTRA_MODEL_KEY, selectedModel.key);
        }
        startActivity(detail);
        finish();
    }

    @Override
    public void onRecorderError(String message) {
        if (message != null && !message.isEmpty()) {
            Snackbar.make(timerView, message, Snackbar.LENGTH_LONG).show();
        }
    }
}
