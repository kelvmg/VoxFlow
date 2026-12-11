package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import io.noties.markwon.Markwon;

/**
 * Detail screen for a voice recording saved in {@link JournalStore}: embedded
 * audio playback with seeking, bookmark jump chips, chunked on-device
 * transcription / re-transcription, Plaud-style AI Summary tab with templates,
 * editable transcript and summary, and one-tap "Delete audio (keep transcript)".
 */
public class RecordingDetailActivity extends AppCompatActivity {
    public static final String EXTRA_ENTRY_ID = "entry_id";
    public static final String EXTRA_AUTO_TRANSCRIBE = "auto_transcribe";
    public static final String EXTRA_MODEL_KEY = "model_key";
    private static final String TAG = "VoxFlowRecordingDetail";

    private JournalStore store;
    private Markwon markwon;
    private long entryId = -1L;
    private JournalEntry entry;
    private boolean deleted = false;
    private String lastPersistedTranscript = "";
    private String lastPersistedSummary = "";
    private boolean showingSummaryTab = false;
    private boolean editingSummary = false;
    private boolean editingTranscript = false;
    private String selectedTemplateId = JournalAiTemplates.ID_MEETING;

    private TextView titleView;
    private View playerCard;
    private ImageView playToggleButton;
    private SeekBar seekBar;
    private TextView playerTimeView;
    private TextView playerMetaView;
    private View audioRemovedBanner;
    private View progressCard;
    private TextView progressStatusView;
    private WaveformView transcribeWaveform;
    private View marksScroll;
    private LinearLayout marksChips;
    private View speakersScroll;
    private LinearLayout speakersChips;

    private TextView tabSummary;
    private TextView tabTranscript;
    private View summaryPane;
    private View transcriptPane;
    private LinearLayout templateChipsContainer;
    private View aiSetupCard;
    private View aiProgressCard;
    private WaveformView aiWaveform;
    private TextView summaryTemplateMeta;
    private TextView summaryModeToggle;
    private TextView summaryPreview;
    private View summaryMdToolbar;
    private EditText summaryInput;
    private TextView transcriptModeToggle;
    private TextView transcriptPreview;
    private EditText transcriptInput;

    private MaterialButton aiRunButton;
    private MaterialButton retranscribeButton;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private boolean playerPrepared = false;
    private boolean userSeeking = false;
    private AudioTranscriber.Handle transcribeHandle;
    private PostProcessor.Task aiTask;

    private final Runnable playerTick = new Runnable() {
        @Override
        public void run() {
            if (player != null && playerPrepared && player.isPlaying()) {
                int pos = player.getCurrentPosition();
                int dur = Math.max(1, player.getDuration());
                if (!userSeeking) {
                    seekBar.setProgress(pos);
                }
                playerTimeView.setText(RecorderMark.formatTime(pos) + " / " + RecorderMark.formatTime(dur));
                mainHandler.postDelayed(this, 200L);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recording_detail);
        store = JournalStore.get(this);
        markwon = VoxFlowMarkdown.create(this);
        entryId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);

        titleView = findViewById(R.id.txt_recording_title);
        playerCard = findViewById(R.id.card_recording_player);
        playToggleButton = findViewById(R.id.btn_player_toggle);
        seekBar = findViewById(R.id.seek_recording);
        playerTimeView = findViewById(R.id.txt_player_time);
        playerMetaView = findViewById(R.id.txt_player_meta);
        audioRemovedBanner = findViewById(R.id.txt_audio_removed_banner);
        progressCard = findViewById(R.id.card_transcribe_progress);
        progressStatusView = findViewById(R.id.txt_transcribe_status);
        transcribeWaveform = findViewById(R.id.transcribe_waveform);
        marksScroll = findViewById(R.id.recording_marks_scroll);
        marksChips = findViewById(R.id.recording_marks_chips);
        speakersScroll = findViewById(R.id.recording_speakers_scroll);
        speakersChips = findViewById(R.id.recording_speakers_chips);

        tabSummary = findViewById(R.id.tab_recording_summary);
        tabTranscript = findViewById(R.id.tab_recording_transcript);
        summaryPane = findViewById(R.id.pane_recording_summary);
        transcriptPane = findViewById(R.id.pane_recording_transcript);
        templateChipsContainer = findViewById(R.id.ai_template_chips);
        aiSetupCard = findViewById(R.id.card_ai_setup_needed);
        aiProgressCard = findViewById(R.id.card_ai_progress);
        aiWaveform = findViewById(R.id.ai_waveform);
        summaryTemplateMeta = findViewById(R.id.txt_summary_template_meta);
        summaryModeToggle = findViewById(R.id.btn_summary_mode_toggle);
        summaryPreview = findViewById(R.id.txt_recording_summary_preview);
        summaryMdToolbar = findViewById(R.id.summary_md_toolbar);
        summaryInput = findViewById(R.id.input_recording_summary);
        transcriptModeToggle = findViewById(R.id.btn_transcript_mode_toggle);
        transcriptPreview = findViewById(R.id.txt_recording_transcript_preview);
        transcriptInput = findViewById(R.id.input_recording_transcript);
        MarkdownToolbarHelper.bind(summaryMdToolbar, summaryInput);

        aiRunButton = findViewById(R.id.btn_recording_ai_run);
        retranscribeButton = findViewById(R.id.btn_recording_retranscribe);

        findViewById(R.id.btn_back).setOnClickListener(v -> finishWithAutoSave());
        titleView.setOnClickListener(v -> promptRename());
        findViewById(R.id.btn_recording_rename).setOnClickListener(v -> promptRename());
        findViewById(R.id.btn_recording_copy).setOnClickListener(v -> copyActiveText());
        findViewById(R.id.btn_recording_copy_bottom).setOnClickListener(v -> copyActiveText());
        findViewById(R.id.btn_recording_share).setOnClickListener(v -> shareActiveText());
        findViewById(R.id.btn_recording_delete).setOnClickListener(v -> confirmDeleteEntry());
        findViewById(R.id.btn_delete_audio_only).setOnClickListener(v -> confirmDeleteAudioOnly());
        findViewById(R.id.btn_transcribe_cancel).setOnClickListener(v -> cancelTranscription());
        findViewById(R.id.btn_ai_cancel).setOnClickListener(v -> cancelAiAnalysis());
        findViewById(R.id.btn_ai_open_connection).setOnClickListener(v ->
                startActivity(new Intent(this, ConnectionActivity.class)));
        playToggleButton.setOnClickListener(v -> togglePlayback());
        retranscribeButton.setOnClickListener(v -> showModelPickerAndTranscribe());
        aiRunButton.setOnClickListener(v -> runSelectedTemplate());

        tabSummary.setOnClickListener(v -> switchTab(true));
        tabTranscript.setOnClickListener(v -> switchTab(false));
        summaryModeToggle.setOnClickListener(v -> toggleSummaryEditMode());
        transcriptModeToggle.setOnClickListener(v -> toggleTranscriptEditMode());

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && entry != null) {
                    long total = playerPrepared && player != null ? player.getDuration() : entry.durationMs;
                    playerTimeView.setText(RecorderMark.formatTime(progress) + " / " + RecorderMark.formatTime(total));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { userSeeking = true; }
            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userSeeking = false;
                if (player != null && playerPrepared) {
                    player.seekTo(sb.getProgress());
                }
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                finishWithAutoSave();
            }
        });

        reloadEntry();

        if (entry != null && getIntent().getBooleanExtra(EXTRA_AUTO_TRANSCRIBE, false)
                && entry.body.trim().isEmpty()) {
            switchTab(false);
            String preferredKey = getIntent().getStringExtra(EXTRA_MODEL_KEY);
            startTranscriptionWithModel(resolveModelByKey(preferredKey));
        } else if (entry != null) {
            switchTab(!entry.summary.trim().isEmpty());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAiSetupBanner();
    }

    @Override
    protected void onPause() {
        super.onPause();
        pausePlayback();
        persistEditsIfChanged();
    }

    @Override
    protected void onDestroy() {
        mainHandler.removeCallbacksAndMessages(null);
        releasePlayer();
        if (transcribeHandle != null) {
            transcribeHandle.cancel();
            transcribeHandle = null;
        }
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        super.onDestroy();
    }

    private void reloadEntry() {
        entry = store.getById(entryId);
        if (entry == null) {
            finish();
            return;
        }
        titleView.setText(entry.title.isEmpty() ? getString(R.string.recording_detail_title) : entry.title);
        lastPersistedTranscript = entry.body;
        lastPersistedSummary = entry.summary;
        transcriptInput.setText(entry.body);
        summaryInput.setText(entry.summary);
        editingSummary = entry.summary.trim().isEmpty();
        editingTranscript = entry.body.trim().isEmpty();
        updateSummaryDisplay();
        updateTranscriptDisplay();
        updateSummaryMeta();
        bindAudioSection();
        bindMarks();
        bindSpeakers();
        renderTemplateChips();
        updateAiSetupBanner();
    }

    private void toggleSummaryEditMode() {
        if (editingSummary) {
            persistEditsIfChanged();
            String current = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
            editingSummary = current.isEmpty();
        } else {
            editingSummary = true;
        }
        updateSummaryDisplay();
    }

    private void updateSummaryDisplay() {
        String text = summaryInput.getText() == null ? "" : summaryInput.getText().toString();
        boolean hasText = !text.trim().isEmpty();
        if (!hasText) {
            editingSummary = true;
        }
        if (editingSummary) {
            summaryPreview.setVisibility(View.GONE);
            summaryInput.setVisibility(View.VISIBLE);
            summaryMdToolbar.setVisibility(View.VISIBLE);
            summaryModeToggle.setVisibility(hasText ? View.VISIBLE : View.GONE);
            summaryModeToggle.setText(R.string.md_mode_done);
        } else {
            summaryInput.setVisibility(View.GONE);
            summaryMdToolbar.setVisibility(View.GONE);
            summaryPreview.setVisibility(View.VISIBLE);
            summaryModeToggle.setVisibility(View.VISIBLE);
            summaryModeToggle.setText(R.string.md_mode_edit);
            VoxFlowMarkdown.render(markwon, summaryPreview, text, updated -> {
                summaryInput.setText(updated);
                lastPersistedSummary = updated;
                store.updateSummary(entryId, updated, null);
                entry = store.getById(entryId);
            });
        }
    }

    private void toggleTranscriptEditMode() {
        if (editingTranscript) {
            persistEditsIfChanged();
            String current = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString().trim();
            editingTranscript = current.isEmpty();
        } else {
            editingTranscript = true;
        }
        updateTranscriptDisplay();
    }

    private void updateTranscriptDisplay() {
        String text = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString();
        boolean hasText = !text.trim().isEmpty();
        if (!hasText) {
            editingTranscript = true;
        }
        if (editingTranscript) {
            transcriptPreview.setVisibility(View.GONE);
            transcriptInput.setVisibility(View.VISIBLE);
            transcriptModeToggle.setVisibility(hasText ? View.VISIBLE : View.GONE);
            transcriptModeToggle.setText(R.string.md_mode_done);
        } else {
            transcriptInput.setVisibility(View.GONE);
            transcriptPreview.setVisibility(View.VISIBLE);
            transcriptModeToggle.setVisibility(View.VISIBLE);
            transcriptModeToggle.setText(R.string.md_mode_edit);
            VoxFlowMarkdown.renderTranscriptWithTimestamps(transcriptPreview, text, this::seekAndPlay);
        }
    }

    private void switchTab(boolean summaryTab) {
        showingSummaryTab = summaryTab;
        int muted = MaterialColors.getColor(tabSummary,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);

        if (summaryTab) {
            tabSummary.setBackgroundResource(R.drawable.bg_pill_ai);
            tabSummary.setTextColor(0xFFFFFFFF);
            tabTranscript.setBackground(null);
            tabTranscript.setTextColor(muted);
            summaryPane.setVisibility(View.VISIBLE);
            transcriptPane.setVisibility(View.GONE);
        } else {
            tabSummary.setBackground(null);
            tabSummary.setTextColor(muted);
            tabTranscript.setBackgroundResource(R.drawable.bg_segment_selected);
            tabTranscript.setTextColor(getColor(R.color.md_on_primary_container));
            summaryPane.setVisibility(View.GONE);
            transcriptPane.setVisibility(View.VISIBLE);
        }
        updateBottomPrimaryButton();
    }

    private void updateBottomPrimaryButton() {
        if (showingSummaryTab) {
            retranscribeButton.setVisibility(View.GONE);
            aiRunButton.setVisibility(View.VISIBLE);
            String currentSummary = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
            aiRunButton.setText(currentSummary.isEmpty() ? R.string.ai_btn_generate : R.string.ai_btn_regenerate);
        } else {
            aiRunButton.setVisibility(View.GONE);
            File audioFile = entry == null ? null : store.audioFileFor(entry);
            boolean hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L;
            retranscribeButton.setVisibility(hasAudio ? View.VISIBLE : View.GONE);
        }
    }

    private void updateAiSetupBanner() {
        if (aiSetupCard == null) return;
        boolean configured = PostProcessingSettings.isConfigured(this);
        aiSetupCard.setVisibility(configured ? View.GONE : View.VISIBLE);
    }

    private void updateSummaryMeta() {
        if (entry != null && !entry.summaryTemplate.isEmpty() && !entry.summary.trim().isEmpty()) {
            summaryTemplateMeta.setVisibility(View.VISIBLE);
            summaryTemplateMeta.setText(getString(R.string.ai_summary_template_label, entry.summaryTemplate));
        } else {
            summaryTemplateMeta.setVisibility(View.GONE);
        }
    }

    private void renderTemplateChips() {
        templateChipsContainer.removeAllViews();
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(12 * d);
        int padV = Math.round(7 * d);
        int gap = Math.round(8 * d);
        int muted = MaterialColors.getColor(templateChipsContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);

        for (JournalAiTemplates.Template tpl : JournalAiTemplates.BUILTIN) {
            TextView chip = new TextView(this);
            boolean selected = tpl.id.equals(selectedTemplateId);
            chip.setText(tpl.labelRes);
            chip.setTextSize(12.5f);
            chip.setPadding(padH, padV, padH, padV);
            chip.setBackgroundResource(selected ? R.drawable.bg_pill_ai : R.drawable.bg_filter_chip);
            chip.setTextColor(selected ? 0xFFFFFFFF : muted);
            chip.setClickable(true);
            chip.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(gap);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                selectedTemplateId = tpl.id;
                renderTemplateChips();
                if (PostProcessingSettings.isConfigured(this) && aiTask == null) {
                    runAiSummary(getString(tpl.labelRes), tpl.instruction);
                }
            });
            templateChipsContainer.addView(chip);
        }

        // "+ Custom" chip
        TextView customChip = new TextView(this);
        boolean customSelected = JournalAiTemplates.ID_CUSTOM.equals(selectedTemplateId);
        customChip.setText(R.string.ai_tpl_custom);
        customChip.setTextSize(12.5f);
        customChip.setPadding(padH, padV, padH, padV);
        customChip.setBackgroundResource(customSelected ? R.drawable.bg_pill_ai : R.drawable.bg_filter_chip);
        customChip.setTextColor(customSelected ? 0xFFFFFFFF : muted);
        customChip.setClickable(true);
        customChip.setFocusable(true);
        customChip.setOnClickListener(v -> promptCustomAiInstruction());
        templateChipsContainer.addView(customChip);
    }

    private void runSelectedTemplate() {
        if (JournalAiTemplates.ID_CUSTOM.equals(selectedTemplateId)) {
            promptCustomAiInstruction();
            return;
        }
        JournalAiTemplates.Template tpl = JournalAiTemplates.byId(selectedTemplateId);
        runAiSummary(getString(tpl.labelRes), tpl.instruction);
    }

    private void promptCustomAiInstruction() {
        EditText input = new EditText(this);
        input.setHint(R.string.ai_custom_hint);
        input.setMinLines(2);
        input.setText(JournalAiTemplates.getLastCustomInstruction(this));
        input.setSelection(input.getText().length());

        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ai_custom_title)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.ai_run_action, (d, w) -> {
                    String instr = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!instr.isEmpty()) {
                        JournalAiTemplates.saveLastCustomInstruction(this, instr);
                        selectedTemplateId = JournalAiTemplates.ID_CUSTOM;
                        renderTemplateChips();
                        runAiSummary(getString(R.string.ai_tpl_custom).replace("+ ", ""), instr);
                    }
                })
                .show();
    }

    private void runAiSummary(String templateLabel, String instruction) {
        if (aiTask != null) return;
        if (!PostProcessingSettings.isConfigured(this)) {
            updateAiSetupBanner();
            Snackbar.make(summaryInput, R.string.ai_setup_needed_title, Snackbar.LENGTH_SHORT).show();
            return;
        }
        String sourceText = transcriptInput.getText() == null
                ? "" : transcriptInput.getText().toString().trim();
        if (sourceText.isEmpty()) {
            Snackbar.make(summaryInput, R.string.ai_need_transcript, Snackbar.LENGTH_SHORT).show();
            return;
        }
        persistEditsIfChanged();

        List<RecorderMark> marks = entry == null ? new ArrayList<>() : RecorderMark.decodeList(entry.marksJson);
        String promptTemplate = JournalAiTemplates.buildPromptTemplate(instruction, marks);
        PostProcessor.Config config = PostProcessor.Config.forJournalAnalysis(this, promptTemplate);

        aiProgressCard.setVisibility(View.VISIBLE);
        aiWaveform.setWaveState(WaveformView.WaveState.POST_PROCESSING);
        aiRunButton.setEnabled(false);

        aiTask = PostProcessor.run(sourceText, config, true, (resultText, error) -> {
            aiTask = null;
            if (isFinishing()) return;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            aiRunButton.setEnabled(true);

            if (error != null) {
                String friendly = PostProcessingFailure.describe(this, error, config.timeoutMs);
                Snackbar.make(summaryInput,
                        getString(R.string.ai_error_prefix, friendly),
                        Snackbar.LENGTH_LONG).show();
                return;
            }
            String cleaned = resultText == null ? "" : resultText.trim();
            summaryInput.setText(cleaned);
            lastPersistedSummary = cleaned;
            store.updateSummary(entryId, cleaned, templateLabel);
            entry = store.getById(entryId);
            editingSummary = cleaned.isEmpty();
            updateSummaryDisplay();
            updateSummaryMeta();
            updateBottomPrimaryButton();
            Snackbar.make(titleView, R.string.ai_summary_ready, Snackbar.LENGTH_SHORT).show();
        });
    }

    private void cancelAiAnalysis() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            aiRunButton.setEnabled(true);
        }
    }

    private void bindAudioSection() {
        File audioFile = store.audioFileFor(entry);
        boolean available = audioFile != null && audioFile.exists() && audioFile.length() > 0L;
        if (available) {
            playerCard.setVisibility(View.VISIBLE);
            audioRemovedBanner.setVisibility(View.GONE);
            retranscribeButton.setText(entry.body.trim().isEmpty()
                    ? R.string.recording_detail_transcribe_now
                    : R.string.recording_detail_retranscribe);
            String sizeText = RecorderMark.formatBytes(audioFile.length());
            playerMetaView.setText(entry.modelName.isEmpty()
                    ? getString(R.string.journal_audio_meta, sizeText)
                    : getString(R.string.journal_audio_meta_model, sizeText, entry.modelName));
            seekBar.setMax((int) Math.max(1L, entry.durationMs));
            seekBar.setProgress(0);
            playerTimeView.setText("00:00 / " + RecorderMark.formatTime(entry.durationMs));
            preparePlayer(audioFile);
        } else {
            releasePlayer();
            playerCard.setVisibility(View.GONE);
            audioRemovedBanner.setVisibility(View.VISIBLE);
        }
        updateBottomPrimaryButton();
    }

    private void bindMarks() {
        List<RecorderMark> marks = RecorderMark.decodeList(entry.marksJson);
        marksChips.removeAllViews();
        if (marks.isEmpty()) {
            marksScroll.setVisibility(View.GONE);
            return;
        }
        marksScroll.setVisibility(View.VISIBLE);
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(11 * d);
        int padV = Math.round(6 * d);
        int gap = Math.round(8 * d);

        for (RecorderMark mark : marks) {
            TextView chip = new TextView(this);
            String label = mark.label.isEmpty() ? getString(R.string.recorder_mark_default) : mark.label;
            chip.setText("\u2605 " + RecorderMark.formatTime(mark.timeMs) + " · " + label);
            chip.setTextSize(12f);
            chip.setTextColor(getColor(R.color.md_primary));
            chip.setBackgroundResource(R.drawable.bg_pill_streaming);
            chip.setPadding(padH, padV, padH, padV);
            chip.setClickable(true);
            chip.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(gap);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> seekAndPlay(mark.timeMs));
            marksChips.addView(chip);
        }
    }

    private void bindSpeakers() {
        List<SpeakerMatcher.RecordingSpeaker> speakers =
                SpeakerMatcher.decodeRecordingSpeakers(entry == null ? "" : entry.speakersJson);
        speakersChips.removeAllViews();
        if (speakers.isEmpty()) {
            speakersScroll.setVisibility(View.GONE);
            return;
        }
        speakersScroll.setVisibility(View.VISIBLE);
        float d = getResources().getDisplayMetrics().density;
        int padH = Math.round(11 * d);
        int padV = Math.round(6 * d);
        int gap = Math.round(8 * d);
        int onSurface = MaterialColors.getColor(speakersChips,
                com.google.android.material.R.attr.colorOnSurface, 0xFFEAECEF);

        for (int i = 0; i < speakers.size(); i++) {
            final int spkPos = i;
            SpeakerMatcher.RecordingSpeaker spk = speakers.get(i);
            TextView chip = new TextView(this);
            boolean hasSuggestion = !spk.confirmed && !spk.autoMatched
                    && spk.suggestedName != null && !spk.suggestedName.isEmpty();
            boolean showAutoConf = !spk.confirmed && spk.autoMatched && spk.matchConfidence > 0f;

            String label;
            if (hasSuggestion) {
                label = getString(R.string.diar_chip_suggest_badge, spk.name, spk.suggestedName);
                chip.setBackgroundResource(R.drawable.bg_warn_banner);
                chip.setTextColor(onSurface);
            } else if (showAutoConf) {
                int pct = Math.round(spk.matchConfidence * 100f);
                label = getString(R.string.diar_chip_matched_badge, spk.name, pct);
                chip.setBackgroundResource(R.drawable.bg_pill_streaming);
                chip.setTextColor(getColor(R.color.md_primary));
            } else {
                label = spk.name;
                chip.setBackgroundResource(spk.confirmed ? R.drawable.bg_pill_streaming : R.drawable.bg_filter_chip);
                chip.setTextColor(spk.confirmed ? getColor(R.color.md_primary) : onSurface);
            }
            chip.setText(label);
            chip.setTextSize(12f);
            chip.setPadding(padH, padV, padH, padV);
            chip.setClickable(true);
            chip.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(gap);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> showRenameSpeakerDialog(speakers, spkPos));
            speakersChips.addView(chip);
        }
    }

    private void showRenameSpeakerDialog(List<SpeakerMatcher.RecordingSpeaker> speakers, int pos) {
        if (entry == null || pos < 0 || pos >= speakers.size()) return;
        SpeakerMatcher.RecordingSpeaker spk = speakers.get(pos);
        float d = getResources().getDisplayMetrics().density;
        int pad = Math.round(20 * d);
        int onSurface = MaterialColors.getColor(titleView,
                com.google.android.material.R.attr.colorOnSurface, 0xFFEAECEF);

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        container.setPadding(pad, Math.round(10 * d), pad, 0);

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.diar_rename_speaker_hint);
        input.setText(spk.name);
        input.setSelection(input.getText().length());
        container.addView(input);

        // Quick-pick suggestion chips from the voice database
        List<SpeakerMatcher.SpeakerProfile> profiles = store.listSpeakerProfiles();
        boolean hasSuggestion = spk.suggestedName != null && !spk.suggestedName.isEmpty();
        if (hasSuggestion || !profiles.isEmpty()) {
            HorizontalScrollView chipsScroll = new HorizontalScrollView(this);
            chipsScroll.setHorizontalScrollBarEnabled(false);
            LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            sLp.topMargin = Math.round(10 * d);

            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            chipsScroll.addView(row);

            if (hasSuggestion) {
                int pct = Math.round(spk.matchConfidence * 100f);
                TextView sugChip = new TextView(this);
                sugChip.setText(getString(R.string.diar_suggest_chip, spk.suggestedName, pct));
                sugChip.setTextSize(12.5f);
                sugChip.setTextColor(getColor(R.color.md_on_primary_container));
                sugChip.setBackgroundResource(R.drawable.bg_pill_lime);
                sugChip.setPadding(Math.round(12 * d), Math.round(6 * d), Math.round(12 * d), Math.round(6 * d));
                sugChip.setClickable(true);
                sugChip.setFocusable(true);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cLp.setMarginEnd(Math.round(8 * d));
                sugChip.setLayoutParams(cLp);
                sugChip.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    input.setText(spk.suggestedName);
                    input.setSelection(input.getText().length());
                });
                row.addView(sugChip);
            }

            for (SpeakerMatcher.SpeakerProfile p : profiles) {
                if (hasSuggestion && p.name.equalsIgnoreCase(spk.suggestedName)) continue;
                TextView pChip = new TextView(this);
                pChip.setText(p.name);
                pChip.setTextSize(12.5f);
                pChip.setTextColor(onSurface);
                pChip.setBackgroundResource(R.drawable.bg_filter_chip);
                pChip.setPadding(Math.round(12 * d), Math.round(6 * d), Math.round(12 * d), Math.round(6 * d));
                pChip.setClickable(true);
                pChip.setFocusable(true);
                LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                cLp.setMarginEnd(Math.round(8 * d));
                pChip.setLayoutParams(cLp);
                pChip.setOnClickListener(v -> {
                    Haptics.keyTap(v);
                    input.setText(p.name);
                    input.setSelection(input.getText().length());
                });
                row.addView(pChip);
            }
            container.addView(chipsScroll, sLp);
        }

        CheckBox rememberVoice = new CheckBox(this);
        rememberVoice.setText(R.string.diar_remember_voice);
        rememberVoice.setChecked(spk.embedding.length > 0);
        rememberVoice.setVisibility(spk.embedding.length > 0 ? View.VISIBLE : View.GONE);
        LinearLayout.LayoutParams cbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cbLp.topMargin = Math.round(10 * d);
        container.addView(rememberVoice, cbLp);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.diar_rename_speaker_title)
                .setView(container)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_save, (d2, w) -> {
                    String nextName = input.getText() == null ? "" : input.getText().toString().trim();
                    if (nextName.isEmpty()) return;
                    String oldName = spk.name;
                    boolean wasConfirmed = spk.confirmed;
                    long prevProfileId = spk.matchedProfileId;
                    spk.name = nextName;
                    spk.confirmed = true;
                    spk.autoMatched = false;

                    if (rememberVoice.isChecked() && spk.embedding.length > 0) {
                        boolean sameAlreadySaved = wasConfirmed && prevProfileId > 0
                                && nextName.equalsIgnoreCase(oldName);
                        if (!sameAlreadySaved) {
                            long targetProfileId = nextName.equalsIgnoreCase(spk.suggestedName)
                                    ? spk.matchedProfileId : -1L;
                            long savedProfileId = store.upsertSpeakerProfile(targetProfileId, nextName, spk.embedding);
                            if (savedProfileId > 0) {
                                spk.matchedProfileId = savedProfileId;
                            }
                        }
                    }

                    // Rename occurrences in the transcript and persist both transcript & speakersJson
                    String currentTranscript = transcriptInput.getText() == null
                            ? "" : transcriptInput.getText().toString();
                    String updatedTranscript = SpeakerMatcher.renameSpeakerInTranscript(
                            currentTranscript, oldName, nextName);
                    transcriptInput.setText(updatedTranscript);
                    lastPersistedTranscript = updatedTranscript;
                    store.updateRecordingTranscript(entryId, null, updatedTranscript, null);
                    store.updateRecordingSpeakers(entryId, SpeakerMatcher.encodeRecordingSpeakers(speakers));
                    entry = store.getById(entryId);
                    bindSpeakers();
                    updateTranscriptDisplay();
                    Snackbar.make(titleView, R.string.diar_speaker_saved, Snackbar.LENGTH_SHORT).show();
                })
                .show();
    }

    private void preparePlayer(File audioFile) {
        releasePlayer();
        try {
            player = new MediaPlayer();
            player.setDataSource(audioFile.getAbsolutePath());
            player.prepare();
            playerPrepared = true;
            int duration = Math.max(1, player.getDuration());
            seekBar.setMax(duration);
            playerTimeView.setText("00:00 / " + RecorderMark.formatTime(duration));
            player.setOnCompletionListener(mp -> {
                playToggleButton.setImageResource(R.drawable.ic_play);
                playToggleButton.setContentDescription(getString(R.string.recording_detail_play));
                seekBar.setProgress(0);
                playerTimeView.setText("00:00 / " + RecorderMark.formatTime(duration));
            });
        } catch (IOException | RuntimeException e) {
            Log.w(TAG, "Cannot prepare MediaPlayer", e);
            releasePlayer();
        }
    }

    private void togglePlayback() {
        if (player == null || !playerPrepared) return;
        Haptics.keyTap(playToggleButton);
        if (player.isPlaying()) {
            pausePlayback();
        } else {
            player.start();
            playToggleButton.setImageResource(R.drawable.ic_pause);
            playToggleButton.setContentDescription(getString(R.string.recording_detail_pause));
            mainHandler.post(playerTick);
        }
    }

    private void seekAndPlay(long timeMs) {
        if (player == null || !playerPrepared) return;
        int target = (int) Math.min(Math.max(0L, timeMs), player.getDuration());
        player.seekTo(target);
        seekBar.setProgress(target);
        if (!player.isPlaying()) {
            player.start();
            playToggleButton.setImageResource(R.drawable.ic_pause);
            playToggleButton.setContentDescription(getString(R.string.recording_detail_pause));
        }
        mainHandler.removeCallbacks(playerTick);
        mainHandler.post(playerTick);
    }

    private void pausePlayback() {
        mainHandler.removeCallbacks(playerTick);
        if (player != null && playerPrepared && player.isPlaying()) {
            try {
                player.pause();
            } catch (RuntimeException ignored) {
            }
        }
        if (playToggleButton != null) {
            playToggleButton.setImageResource(R.drawable.ic_play);
            playToggleButton.setContentDescription(getString(R.string.recording_detail_play));
        }
    }

    private void releasePlayer() {
        mainHandler.removeCallbacks(playerTick);
        playerPrepared = false;
        if (player != null) {
            try {
                player.release();
            } catch (RuntimeException ignored) {
            }
            player = null;
        }
    }

    private List<DialogueSettings.InstalledModel> loadInstalledModels() {
        List<ModelCatalog.Entry> catalog = new ArrayList<>();
        try {
            catalog = ModelCatalog.load(this);
        } catch (Exception e) {
            Log.w(TAG, "Cannot load catalog", e);
        }
        return DialogueSettings.listInstalledModels(this, catalog);
    }

    private DialogueSettings.InstalledModel resolveModelByKey(String key) {
        List<DialogueSettings.InstalledModel> models = loadInstalledModels();
        if (models.isEmpty()) return null;
        if (key != null && !key.isEmpty()) {
            for (DialogueSettings.InstalledModel m : models) {
                if (key.equals(m.key)) return m;
            }
        }
        return RecorderActivity.defaultActiveModel(models);
    }

    private void showModelPickerAndTranscribe() {
        if (transcribeHandle != null) return;
        List<DialogueSettings.InstalledModel> models = loadInstalledModels();
        if (models.isEmpty()) {
            Snackbar.make(titleView, R.string.recorder_error_no_model, Snackbar.LENGTH_LONG).show();
            return;
        }
        boolean diarInstalled = DiarizationModels.isInstalled(this);
        if (models.size() == 1 && diarInstalled) {
            startTranscriptionWithModel(models.get(0));
            return;
        }
        List<String> names = new ArrayList<>();
        for (DialogueSettings.InstalledModel m : models) {
            names.add(m.name);
        }
        if (!diarInstalled) {
            names.add(getString(DiarizationModels.needsSegmentationUpgrade(this)
                    ? R.string.diar_picker_upgrade_option
                    : R.string.diar_picker_download_option));
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recorder_model_picker_title)
                .setItems(names.toArray(new String[0]), (d, which) -> {
                    if (which < models.size()) {
                        startTranscriptionWithModel(models.get(which));
                    } else {
                        SpeakerProfilesDialog.show(this, null);
                    }
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void startTranscriptionWithModel(DialogueSettings.InstalledModel model) {
        if (entry == null || model == null) return;
        File audioFile = store.audioFileFor(entry);
        if (audioFile == null || !audioFile.exists()) {
            Snackbar.make(titleView, R.string.recorder_error_no_audio, Snackbar.LENGTH_SHORT).show();
            return;
        }
        pausePlayback();
        progressCard.setVisibility(View.VISIBLE);
        progressStatusView.setText(R.string.recording_detail_transcribing_init);
        transcribeWaveform.setWaveState(WaveformView.WaveState.TRANSCRIBING);
        retranscribeButton.setEnabled(false);

        String lang = "";
        transcribeHandle = AudioTranscriber.transcribeFile(
                this, audioFile, model, lang, new AudioTranscriber.Callback() {
                    @Override
                    public void onDiarizing() {
                        if (isFinishing()) return;
                        progressStatusView.setText(R.string.diar_status_diarizing);
                    }

                    @Override
                    public void onProgress(int doneChunks, int totalChunks, String partialTranscript) {
                        if (isFinishing()) return;
                        progressStatusView.setText(getString(
                                R.string.recording_detail_transcribing_progress,
                                Math.min(doneChunks + 1, totalChunks), totalChunks));
                        if (!partialTranscript.isEmpty()) {
                            transcriptInput.setText(partialTranscript);
                        }
                    }

                    @Override
                    public void onCompleted(String transcript, String modelName, String speakersJson) {
                        transcribeHandle = null;
                        if (isFinishing()) return;
                        progressCard.setVisibility(View.GONE);
                        transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
                        retranscribeButton.setEnabled(true);
                        transcriptInput.setText(transcript);
                        lastPersistedTranscript = transcript;
                        store.updateRecordingTranscript(entryId, null, transcript, modelName);
                        store.updateRecordingSpeakers(entryId, speakersJson);
                        entry = store.getById(entryId);
                        editingTranscript = transcript.trim().isEmpty();
                        bindSpeakers();
                        updateTranscriptDisplay();
                        bindAudioSection();
                        Snackbar.make(titleView, R.string.recording_detail_transcribed, Snackbar.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onCancelled() {
                        transcribeHandle = null;
                        if (isFinishing()) return;
                        progressCard.setVisibility(View.GONE);
                        transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
                        retranscribeButton.setEnabled(true);
                        Snackbar.make(titleView, R.string.recording_detail_transcribe_cancelled, Snackbar.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onError(String message) {
                        transcribeHandle = null;
                        if (isFinishing()) return;
                        progressCard.setVisibility(View.GONE);
                        transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
                        retranscribeButton.setEnabled(true);
                        Snackbar.make(titleView, message, Snackbar.LENGTH_LONG).show();
                    }
                });
    }

    private void cancelTranscription() {
        if (transcribeHandle != null) {
            transcribeHandle.cancel();
        }
    }

    private void confirmDeleteAudioOnly() {
        if (entry == null) return;
        File audioFile = store.audioFileFor(entry);
        String sizeText = RecorderMark.formatBytes(audioFile == null ? entry.audioSizeBytes : audioFile.length());
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recording_detail_delete_audio_title)
                .setMessage(getString(R.string.recording_detail_delete_audio_body, sizeText))
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    cancelTranscription();
                    releasePlayer();
                    persistEditsIfChanged();
                    store.deleteAudioOnly(entryId);
                    entry = store.getById(entryId);
                    bindAudioSection();
                    Snackbar.make(transcriptInput, R.string.recording_detail_audio_deleted, Snackbar.LENGTH_SHORT).show();
                })
                .show();
    }

    private void confirmDeleteEntry() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recording_detail_delete_title)
                .setMessage(R.string.recording_detail_delete_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    cancelTranscription();
                    cancelAiAnalysis();
                    releasePlayer();
                    store.deleteEntry(entryId);
                    deleted = true;
                    finish();
                })
                .show();
    }

    private void promptRename() {
        if (entry == null) return;
        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setHint(R.string.recording_detail_rename_hint);
        input.setText(titleView.getText());
        input.setSelection(input.getText().length());

        int pad = Math.round(20 * getResources().getDisplayMetrics().density);
        FrameLayout wrap = new FrameLayout(this);
        wrap.setPadding(pad, pad / 2, pad, 0);
        wrap.addView(input);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recording_detail_rename)
                .setView(wrap)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_save, (d, w) -> {
                    String next = input.getText() == null ? "" : input.getText().toString().trim();
                    if (!next.isEmpty()) {
                        store.updateTitle(entryId, next);
                        entry = store.getById(entryId);
                        titleView.setText(next);
                    }
                })
                .show();
    }

    private String composeActiveExportText() {
        String title = titleView.getText() == null ? "" : titleView.getText().toString().trim();
        EditText activeField = showingSummaryTab ? summaryInput : transcriptInput;
        String body = activeField.getText() == null ? "" : activeField.getText().toString().trim();
        if (body.isEmpty()) return title;
        if (title.isEmpty()) return body;
        return title + "\n\n" + body;
    }

    private void copyActiveText() {
        String text = composeActiveExportText();
        if (text.isEmpty()) return;
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow recording", text));
            Snackbar.make(titleView,
                    showingSummaryTab ? R.string.ai_summary_copied : R.string.recording_detail_copied,
                    Snackbar.LENGTH_SHORT).show();
        }
    }

    private void shareActiveText() {
        persistEditsIfChanged();
        JournalEntry latest = store.getById(entryId);
        JournalEntry current = latest != null ? latest : entry;
        String text = composeActiveExportText();
        File audioFile = current == null ? null : store.audioFileFor(current);
        boolean hasAudio = audioFile != null && audioFile.exists() && audioFile.length() > 0L;
        if (text.isEmpty() && current == null) return;

        List<CharSequence> items = new ArrayList<>();
        items.add(getString(R.string.md_share_text));
        items.add(getString(R.string.md_share_file));
        if (hasAudio) {
            items.add(getString(R.string.md_share_audio, RecorderMark.formatBytes(audioFile.length())));
        }

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.md_share_title)
                .setItems(items.toArray(new CharSequence[0]), (d, which) -> {
                    if (which == 0) {
                        if (text.isEmpty()) return;
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_TEXT, text);
                        startActivity(Intent.createChooser(send, getString(R.string.note_share)));
                    } else if (which == 1) {
                        boolean ok = VoxFlowMarkdown.shareAsMarkdownFile(
                                this, current, getString(R.string.note_share));
                        if (!ok) {
                            Snackbar.make(titleView, R.string.md_share_failed, Snackbar.LENGTH_SHORT).show();
                        }
                    } else if (which == 2 && hasAudio) {
                        boolean ok = VoxFlowMarkdown.shareAudioFile(
                                this, current, audioFile, getString(R.string.note_share));
                        if (!ok) {
                            Snackbar.make(titleView, R.string.md_share_audio_failed, Snackbar.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
    }

    private void persistEditsIfChanged() {
        if (deleted || entryId <= 0) return;
        if (transcribeHandle == null) {
            String currentTranscript = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString();
            if (!currentTranscript.equals(lastPersistedTranscript)) {
                store.updateRecordingTranscript(entryId, null, currentTranscript, null);
                lastPersistedTranscript = currentTranscript;
            }
        }
        if (aiTask == null) {
            String currentSummary = summaryInput.getText() == null ? "" : summaryInput.getText().toString();
            if (!currentSummary.equals(lastPersistedSummary)) {
                store.updateSummary(entryId, currentSummary, null);
                lastPersistedSummary = currentSummary;
            }
        }
    }

    private void finishWithAutoSave() {
        persistEditsIfChanged();
        finish();
    }
}
