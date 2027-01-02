package dev.voxflow.app;

import android.annotation.SuppressLint;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.widget.NestedScrollView;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import io.noties.markwon.Markwon;

/**
 * Detail screen for a voice recording saved in {@link JournalStore}: sticky bottom
 * YouTube-style dock player with speaker-colored segmented timeline, playback speed
 * and -10s/+10s controls, interactive replica cards with live highlight and per-turn
 * speaker reassignment, chunked on-device transcription, and Plaud-style AI Summary
 * with clickable {@code [MM:SS]} chapter timestamps.
 */
public class RecordingDetailActivity extends AppCompatActivity implements VoxFlowJobQueue.Listener {
    public static final String EXTRA_ENTRY_ID = "entry_id";
    public static final String EXTRA_AUTO_TRANSCRIBE = "auto_transcribe";
    public static final String EXTRA_MODEL_KEY = "model_key";
    public static final String EXTRA_SEARCH_QUERY = "search_query";
    public static final String EXTRA_HIGHLIGHT_MS = "highlight_ms";
    public static final String EXTRA_AUTOPLAY_MS = "autoplay_ms";
    private static final String TAG = "VoxFlowRecordingDetail";

    private static final long SEEK_STEP_MS = 10_000L;

    private JournalStore store;
    private RecordingDocumentSession doc;
    private Markwon markwon;
    private long entryId = -1L;
    private static final int TAB_TEXT = RecordingDocumentSession.TAB_TEXT;
    private static final int TAB_SUMMARY = RecordingDocumentSession.TAB_SUMMARY;
    private static final int TAB_TASKS = RecordingDocumentSession.TAB_TASKS;

    private int activeTab = TAB_TEXT;
    private boolean editingSummary = false;
    private boolean editingTranscript = false;
    private String selectedTemplateId = JournalAiTemplates.ID_MEETING;
    private String activeSearchQuery = "";
    private int activeSearchHitIndex = 0;
    private final List<RecordingDocumentSession.SearchHit> searchHits = new ArrayList<>();

    private int[] speakerPalette;
    private List<TranscriptTurns.Turn> parsedTurns = new ArrayList<>();
    private RecordingTranscriptCardsController transcriptCards;
    private Map<String, Integer> speakerColorSlots = Collections.emptyMap();

    private TextView titleView;
    private NestedScrollView detailScroll;
    private NestedScrollView transcriptTextScroll;
    private View audioMetaRow;
    private View playerCard;
    private View dockSpeakerDot;
    private TextView dockSpeakerLabel;
    private TimelineSeekBarView timelineView;
    private ImageView playToggleButton;
    private TextView rewindButton;
    private TextView forwardButton;
    private TextView speedButton;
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
    private TextView tabTasks;
    private View summaryPane;
    private View transcriptPane;
    private View tasksPane;
    private View tasksProgressRow;
    private TextView tasksProgressText;
    private android.widget.ProgressBar tasksProgressBar;
    private View tasksEmptyCard;
    private LinearLayout templateChipsContainer;
    private View templateChipsScroll;
    private View tabIndicatorTranscript;
    private View tabIndicatorSummary;
    private View tabIndicatorTasks;
    private View aiSetupCard;
    private View aiProgressCard;
    private WaveformView aiWaveform;
    private TextView summaryTemplateMeta;
    private TextView summaryRegenerateCompact;
    private TextView summaryModeToggle;
    private TextView summaryPreview;
    private View summaryMdToolbar;
    private EditText summaryInput;
    private TextView transcriptHintView;
    private TextView transcriptModeToggle;
    private RecyclerView transcriptTurnsContainer;
    private TextView transcriptPreview;
    private EditText transcriptInput;

    private MaterialButton aiRunButton;
    private View moreButton;
    private View searchPrevButton;
    private View searchNextButton;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private RecordingPlaybackController playback;
    private View searchRow;
    private EditText recordingSearchInput;
    private View recordingSearchClearBtn;
    private TextView recordingSearchCountsView;
    private LinearLayout recordingTasksContainer;

    @SuppressLint("ClickableViewAccessibility")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_recording_detail);
        store = JournalStore.get(this);
        markwon = VoxFlowMarkdown.create(this);
        entryId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);
        doc = RecordingDocumentSession.createProduction(this, entryId);
        speakerPalette = new int[]{
                getColor(R.color.speaker_color_0),
                getColor(R.color.speaker_color_1),
                getColor(R.color.speaker_color_2),
                getColor(R.color.speaker_color_3),
                getColor(R.color.speaker_color_4),
                getColor(R.color.speaker_color_5)
        };
        playback = new RecordingPlaybackController(this, mainHandler, new RecordingPlaybackController.Callbacks() {
            @Override
            public long getFallbackDurationMs() {
                JournalEntry cur = doc.getEntry();
                return cur == null ? 1L : Math.max(1L, cur.durationMs);
            }

            @Override
            public void onDurationChanged(long durationMs) {
                if (timelineView != null) {
                    timelineView.setDurationMs(Math.max(1L, durationMs));
                }
            }

            @Override
            public void onTimeDisplayChanged(long positionMs, long durationMs, boolean updateTimeline) {
                if (updateTimeline && timelineView != null) {
                    timelineView.setProgressMs(positionMs);
                }
                if (playerTimeView != null && durationMs > 0L) {
                    playerTimeView.setText(RecorderMark.formatTime(positionMs) + " / " + RecorderMark.formatTime(durationMs));
                }
            }

            @Override
            public void onPlayingStateChanged(boolean playing) {
                if (playToggleButton != null) {
                    playToggleButton.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
                    playToggleButton.setContentDescription(getString(
                            playing ? R.string.recording_detail_pause : R.string.recording_detail_play));
                }
            }

            @Override
            public void onPositionHighlightChanged(long positionMs, boolean playing,
                                                   boolean allowAutoScroll, boolean updateSpeakerPill) {
                if (updateSpeakerPill) {
                    updateDockSpeakerPill(positionMs);
                }
                updateActiveTurnHighlight(positionMs, playing, allowAutoScroll);
            }

            @Override
            public void onTimelinePrepared() {
                refreshTimelineSegments();
                updateDockSpeakerPill(0L);
            }

            @Override
            public void onSpeedLabelChanged(String label) {
                if (speedButton != null) {
                    speedButton.setText(label);
                }
            }

            @Override
            public void onPlaybackConflict(String message) {
                Snackbar.make(titleView, message, Snackbar.LENGTH_LONG).show();
            }

            @Override
            public void onAudioFocusDenied() {
                Snackbar.make(titleView, R.string.audio_conflict_busy, Snackbar.LENGTH_LONG).show();
            }
        });

        titleView = findViewById(R.id.txt_recording_title);
        detailScroll = findViewById(R.id.recording_detail_scroll);
        transcriptTextScroll = findViewById(R.id.transcript_text_scroll);
        audioMetaRow = findViewById(R.id.row_audio_meta);
        playerCard = findViewById(R.id.card_recording_player);
        setupEdgeToEdgeInsets();
        dockSpeakerDot = findViewById(R.id.view_dock_speaker_dot);
        dockSpeakerLabel = findViewById(R.id.txt_dock_speaker_label);
        timelineView = findViewById(R.id.timeline_recording);
        playToggleButton = findViewById(R.id.btn_player_toggle);
        rewindButton = findViewById(R.id.btn_player_rewind);
        forwardButton = findViewById(R.id.btn_player_forward);
        speedButton = findViewById(R.id.btn_player_speed);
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
        tabTasks = findViewById(R.id.tab_recording_tasks);
        summaryPane = findViewById(R.id.pane_recording_summary);
        transcriptPane = findViewById(R.id.pane_recording_transcript);
        tasksPane = findViewById(R.id.pane_recording_tasks);
        tasksProgressRow = findViewById(R.id.row_tasks_progress);
        tasksProgressText = findViewById(R.id.txt_tasks_progress);
        tasksProgressBar = findViewById(R.id.progress_recording_tasks);
        tasksEmptyCard = findViewById(R.id.card_recording_tasks_empty);
        View openSummaryFromTasks = findViewById(R.id.btn_tasks_open_summary);
        if (openSummaryFromTasks != null) {
            openSummaryFromTasks.setOnClickListener(v -> {
                Haptics.keyTap(v);
                switchTab(TAB_SUMMARY);
            });
        }
        templateChipsContainer = findViewById(R.id.ai_template_chips);
        templateChipsScroll = findViewById(R.id.ai_template_chips_scroll);
        tabIndicatorTranscript = findViewById(R.id.tab_indicator_transcript);
        tabIndicatorSummary = findViewById(R.id.tab_indicator_summary);
        tabIndicatorTasks = findViewById(R.id.tab_indicator_tasks);
        aiSetupCard = findViewById(R.id.card_ai_setup_needed);
        aiProgressCard = findViewById(R.id.card_ai_progress);
        aiWaveform = findViewById(R.id.ai_waveform);
        summaryTemplateMeta = findViewById(R.id.txt_summary_template_meta);
        summaryRegenerateCompact = findViewById(R.id.btn_summary_regenerate_compact);
        summaryModeToggle = findViewById(R.id.btn_summary_mode_toggle);
        if (summaryRegenerateCompact != null) {
            summaryRegenerateCompact.setOnClickListener(v -> {
                Haptics.keyTap(v);
                if (!PostProcessingSettings.isConfigured(this)) {
                    startActivity(new Intent(this, ConnectionActivity.class));
                    return;
                }
                showAiTemplatePickerDialog();
            });
        }
        summaryPreview = findViewById(R.id.txt_recording_summary_preview);
        summaryMdToolbar = findViewById(R.id.summary_md_toolbar);
        summaryInput = findViewById(R.id.input_recording_summary);
        transcriptHintView = findViewById(R.id.txt_transcript_hint);
        transcriptModeToggle = findViewById(R.id.btn_transcript_mode_toggle);
        transcriptTurnsContainer = findViewById(R.id.transcript_turns_container);
        transcriptPreview = findViewById(R.id.txt_recording_transcript_preview);
        transcriptInput = findViewById(R.id.input_recording_transcript);
        MarkdownToolbarHelper.bind(summaryMdToolbar, summaryInput);

        aiRunButton = findViewById(R.id.btn_recording_ai_run);
        moreButton = findViewById(R.id.btn_recording_more);
        searchRow = findViewById(R.id.row_recording_search);
        recordingSearchInput = findViewById(R.id.input_recording_search);
        recordingSearchClearBtn = findViewById(R.id.btn_clear_recording_search);
        searchPrevButton = findViewById(R.id.btn_recording_search_prev);
        searchNextButton = findViewById(R.id.btn_recording_search_next);
        recordingSearchCountsView = findViewById(R.id.txt_recording_search_counts);
        recordingTasksContainer = findViewById(R.id.recording_tasks_container);
        transcriptCards = new RecordingTranscriptCardsController(
                this,
                transcriptTurnsContainer,
                new RecordingTranscriptCardsController.Host() {
                    @Override public boolean isFinishing() { return RecordingDetailActivity.this.isFinishing(); }
                    @Override public boolean hasAudioFile() { return RecordingDetailActivity.this.hasAudioFile(); }
                    @Override public boolean isPlayerPlaying() { return RecordingDetailActivity.this.isPlayerPlaying(); }
                    @Override public long getCurrentPlaybackPositionMs() { return playback.getCurrentPositionMs(); }
                    @Override public boolean isTextTabReadingMode() {
                        return activeTab == TAB_TEXT && !editingTranscript;
                    }
                    @Override public int speakerColorFor(String speakerName) {
                        return RecordingDetailActivity.this.speakerColorFor(speakerName);
                    }
                    @Override public GradientDrawable createColorDotDrawable(int color, float sizeDp) {
                        return RecordingDetailActivity.this.createColorDotDrawable(color, sizeDp);
                    }
                    @Override public void onReassignTurnSpeaker(TranscriptTurns.Turn turn) {
                        showReassignTurnSpeakerSheet(turn);
                    }
                    @Override public void onPausePlayback() { pausePlayback(); }
                    @Override public void onSeekAndPlay(long timeMs) { seekAndPlay(timeMs); }
                    @Override public void onTurnCopied() {
                        Snackbar.make(titleView, R.string.turn_copied, Snackbar.LENGTH_SHORT).show();
                    }
                });
        speedButton.setText(formatSpeedLabel(playback.getPlaybackSpeed()));

        View searchToggleBtn = findViewById(R.id.btn_recording_search);
        if (searchToggleBtn != null && searchRow != null) {
            searchToggleBtn.setOnClickListener(v -> {
                Haptics.keyTap(v);
                boolean show = searchRow.getVisibility() != View.VISIBLE;
                searchRow.setVisibility(show ? View.VISIBLE : View.GONE);
                if (show && recordingSearchInput != null) {
                    recordingSearchInput.requestFocus();
                } else if (!show && recordingSearchInput != null) {
                    recordingSearchInput.setText("");
                }
            });
        }
        if (searchPrevButton != null) {
            searchPrevButton.setOnClickListener(v -> stepSearchHit(-1));
        }
        if (searchNextButton != null) {
            searchNextButton.setOnClickListener(v -> stepSearchHit(1));
        }
        if (recordingSearchInput != null) {
            recordingSearchInput.addTextChangedListener(new android.text.TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
                @Override public void afterTextChanged(android.text.Editable s) {
                    activeSearchQuery = s == null ? "" : s.toString().trim();
                    activeSearchHitIndex = 0;
                    if (recordingSearchClearBtn != null) {
                        recordingSearchClearBtn.setVisibility(activeSearchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                    }
                    updateSearchAcrossSections();
                    if (!searchHits.isEmpty()) {
                        navigateToSearchHit(0);
                    }
                }
            });
        }
        if (recordingSearchClearBtn != null) {
            recordingSearchClearBtn.setOnClickListener(v -> {
                if (recordingSearchInput != null) recordingSearchInput.setText("");
            });
        }

        detailScroll.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                transcriptCards.markUserScrolled();
            }
            return false;
        });
        if (transcriptTextScroll != null) {
            transcriptTextScroll.setOnTouchListener((v, event) -> {
                if (event.getActionMasked() == MotionEvent.ACTION_MOVE) {
                    transcriptCards.markUserScrolled();
                }
                return false;
            });
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finishWithAutoSave());
        titleView.setOnClickListener(v -> promptRename());
        if (moreButton != null) {
            moreButton.setOnClickListener(this::showRecordingOverflowMenu);
        }
        findViewById(R.id.btn_delete_audio_only).setOnClickListener(v -> confirmDeleteAudioOnly());
        findViewById(R.id.btn_transcribe_cancel).setOnClickListener(v -> cancelTranscription());
        findViewById(R.id.btn_ai_cancel).setOnClickListener(v -> cancelAiAnalysis());
        findViewById(R.id.btn_ai_open_connection).setOnClickListener(v ->
                startActivity(new Intent(this, ConnectionActivity.class)));
        playToggleButton.setOnClickListener(v -> togglePlayback());
        rewindButton.setOnClickListener(v -> seekByDelta(-SEEK_STEP_MS));
        forwardButton.setOnClickListener(v -> seekByDelta(SEEK_STEP_MS));
        speedButton.setOnClickListener(v -> cyclePlaybackSpeed());
        aiRunButton.setOnClickListener(v -> showAiTemplatePickerDialog());

        tabTranscript.setOnClickListener(v -> switchTab(TAB_TEXT));
        tabSummary.setOnClickListener(v -> switchTab(TAB_SUMMARY));
        if (tabTasks != null) tabTasks.setOnClickListener(v -> switchTab(TAB_TASKS));
        summaryModeToggle.setOnClickListener(v -> toggleSummaryEditMode());
        transcriptModeToggle.setOnClickListener(v -> toggleTranscriptEditMode());

        timelineView.setListener(new TimelineSeekBarView.Listener() {
            @Override
            public void onScrubStart() {
                playback.onScrubStart();
            }

            @Override
            public void onScrubProgress(long positionMs) {
                playback.onScrubProgress(positionMs);
            }

            @Override
            public void onScrubStop(long positionMs) {
                playback.onScrubStop(positionMs);
            }

            @Override
            public void onScrubCancel(long originalPositionMs) {
                playback.onScrubCancel(originalPositionMs);
            }
        });

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                finishWithAutoSave();
            }
        });

        String qExtra = getIntent().getStringExtra(EXTRA_SEARCH_QUERY);
        activeSearchQuery = qExtra == null ? "" : qExtra.trim();
        if (!activeSearchQuery.isEmpty() && searchRow != null && recordingSearchInput != null) {
            searchRow.setVisibility(View.VISIBLE);
            recordingSearchInput.setText(activeSearchQuery);
        }
        long highlightMs = getIntent().getLongExtra(EXTRA_HIGHLIGHT_MS, -1L);
        long autoplayMs = getIntent().getLongExtra(EXTRA_AUTOPLAY_MS, -1L);

        reloadEntry();

        JournalEntry loaded = doc.getEntry();
        if (loaded != null && getIntent().getBooleanExtra(EXTRA_AUTO_TRANSCRIBE, false)
                && loaded.body.trim().isEmpty()) {
            switchTab(TAB_TEXT);
            String preferredKey = getIntent().getStringExtra(EXTRA_MODEL_KEY);
            startTranscriptionWithModel(resolveModelByKey(preferredKey));
        } else if (loaded != null && (!activeSearchQuery.isEmpty() || highlightMs >= 0L || autoplayMs >= 0L)) {
            switchTab(TAB_TEXT);
            if (autoplayMs >= 0L && hasAudioFile()) {
                titleView.post(() -> seekAndPlay(autoplayMs));
            } else if (highlightMs >= 0L) {
                titleView.post(() -> seekSilentlyAndHighlight(highlightMs));
            }
        } else if (loaded != null) {
            switchTab(!loaded.summary.trim().isEmpty() ? TAB_SUMMARY : TAB_TEXT);
        }
    }

    private void seekSilentlyAndHighlight(long positionMs) {
        long target = playback.seekSilently(positionMs);
        updateDockSpeakerPill(target);
        transcriptCards.resetUserScrollCooldown();
        updateActiveTurnHighlight(target, false, true);
    }

    @Override
    protected void onStart() {
        super.onStart();
        VoxFlowJobQueue.addListener(this);
        syncActiveJobUi();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAiSetupBanner();
        syncActiveJobUi();
    }

    @Override
    protected void onStop() {
        VoxFlowJobQueue.removeListener(this);
        super.onStop();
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
        // Background transcription continues in VoxFlowJobQueue/TranscriptionService.
        doc.cancelAiSummary();
        super.onDestroy();
    }

    private String liveTranscriptText() {
        return transcriptInput == null || transcriptInput.getText() == null
                ? "" : transcriptInput.getText().toString();
    }

    private String liveSummaryText() {
        return summaryInput == null || summaryInput.getText() == null
                ? "" : summaryInput.getText().toString();
    }

    @Override
    public void onJobUpdated(VoxFlowJobQueue.JobSnapshot snapshot) {
        if (snapshot == null || snapshot.entryId != entryId || isFinishing() || isDestroyed()) return;
        renderJobUpdate(doc.handleJobSnapshot(snapshot, liveSummaryText()));
    }

    private void syncActiveJobUi() {
        renderJobUpdate(doc.syncJobSnapshot(liveSummaryText()));
    }

    private void renderJobUpdate(RecordingDocumentSession.JobUpdateResult result) {
        switch (result.outcome) {
            case IGNORED:
                return;
            case ACTIVE: {
                VoxFlowJobQueue.JobSnapshot snap = result.snapshot;
                progressCard.setVisibility(View.VISIBLE);
                transcribeWaveform.setWaveState(WaveformView.WaveState.TRANSCRIBING);
                // Lock transcript editing while background ASR is active so user edits cannot be clobbered.
                transcriptModeToggle.setEnabled(false);
                transcriptModeToggle.setAlpha(0.4f);
                if (editingTranscript) {
                    editingTranscript = false;
                    updateTranscriptDisplay();
                }
                if (snap != null && JournalStore.BackgroundJob.STATUS_DIARIZING.equals(snap.status)) {
                    progressStatusView.setText(R.string.diar_status_diarizing);
                } else if (snap != null
                        && JournalStore.BackgroundJob.STATUS_RUNNING.equals(snap.status)
                        && snap.totalChunks > 0) {
                    int pct = Math.min(100, (snap.doneChunks * 100) / snap.totalChunks);
                    String statusLine = getString(R.string.transcribe_notif_progress, pct);
                    if (!snap.partialTranscript.isEmpty()) {
                        String preview = snap.partialTranscript.length() > 140
                                ? "…" + snap.partialTranscript.substring(snap.partialTranscript.length() - 140)
                                : snap.partialTranscript;
                        progressStatusView.setText(statusLine + "\n" + preview);
                    } else {
                        progressStatusView.setText(statusLine);
                    }
                } else {
                    progressStatusView.setText(R.string.transcribe_notif_queued);
                }
                return;
            }
            case INTERRUPTED:
                progressCard.setVisibility(View.VISIBLE);
                transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
                progressStatusView.setText(R.string.job_interrupted_by_system);
                transcriptModeToggle.setEnabled(true);
                transcriptModeToggle.setAlpha(1f);
                return;
            case COMPLETED:
                clearProgressBanner();
                bindLoadedEntry(result.preservedUnsavedSummary);
                if (result.summarySaveFailed) {
                    Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                } else {
                    Snackbar.make(titleView, R.string.recording_detail_transcribed, Snackbar.LENGTH_SHORT).show();
                }
                return;
            case CANCELLED:
                clearProgressBanner();
                if (result.restoredTranscript != null) {
                    transcriptInput.setText(result.restoredTranscript);
                    updateTranscriptDisplay();
                }
                Snackbar.make(titleView, R.string.recording_detail_transcribe_cancelled, Snackbar.LENGTH_SHORT).show();
                return;
            case FAILED:
                clearProgressBanner();
                if (result.restoredTranscript != null) {
                    transcriptInput.setText(result.restoredTranscript);
                    updateTranscriptDisplay();
                }
                String msg = result.errorMessage.isEmpty()
                        ? getString(R.string.recorder_error_transcribe) : result.errorMessage;
                Snackbar.make(titleView, msg, Snackbar.LENGTH_LONG).show();
                return;
        }
    }

    private void clearProgressBanner() {
        progressCard.setVisibility(View.GONE);
        transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
        transcriptModeToggle.setEnabled(true);
        transcriptModeToggle.setAlpha(1f);
    }

    private void reloadEntry() {
        doc.reload();
        bindLoadedEntry(null);
    }

    private void bindLoadedEntry(@Nullable String preservedUnsavedSummary) {
        JournalEntry cur = doc.getEntry();
        if (cur == null) {
            finish();
            return;
        }
        titleView.setText(cur.title.isEmpty() ? getString(R.string.recording_detail_title) : cur.title);
        transcriptInput.setText(cur.body);
        if (preservedUnsavedSummary != null) {
            summaryInput.setText(preservedUnsavedSummary);
            editingSummary = true;
        } else {
            summaryInput.setText(cur.summary);
            editingSummary = cur.summary.trim().isEmpty();
        }
        editingTranscript = cur.body.trim().isEmpty() && !doc.isTranscriptionRunning();
        bindAudioSection();
        bindMarks();
        updateTranscriptDisplay();
        bindSpeakers();
        updateSummaryDisplay();
        updateSummaryMeta();
        renderTemplateChips();
        updateAiSetupBanner();
    }

    private long getEffectiveDurationMs() {
        return playback.getEffectiveDurationMs();
    }

    private boolean isPlayerPlaying() {
        return playback.isPlaying();
    }

    private boolean hasAudioFile() {
        return doc.hasAudioFile();
    }

    private int speakerColorFor(@Nullable String speakerName) {
        int slot = TranscriptTurns.colorSlotFor(speakerColorSlots, speakerName);
        if (slot >= 0 && speakerPalette != null && speakerPalette.length > 0) {
            return speakerPalette[slot % speakerPalette.length];
        }
        return getColor(R.color.md_primary);
    }

    private GradientDrawable createColorDotDrawable(int color, float sizeDp) {
        float d = getResources().getDisplayMetrics().density;
        int px = Math.max(1, Math.round(sizeDp * d));
        GradientDrawable dot = new GradientDrawable();
        dot.setShape(GradientDrawable.OVAL);
        dot.setSize(px, px);
        dot.setColor(color);
        return dot;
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
        if (templateChipsScroll != null) {
            templateChipsScroll.setVisibility(!editingSummary && hasText ? View.GONE : View.VISIBLE);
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
            String renderedText = doc.summaryForStructuredPreview(text);
            VoxFlowMarkdown.render(markwon, summaryPreview, renderedText, updated -> {
                // Only fires when preview contains checkboxes (e.g., unstructured checklist-only summary).
                summaryInput.setText(updated);
                if (doc.applySummaryPreviewCheckboxEdit(updated)) {
                    renderRecordingTasks();
                } else {
                    Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                }
            }, this::jumpToTimecode);
            if (!activeSearchQuery.isEmpty()) {
                applySearchHighlightPreservingSpans(
                        summaryPreview,
                        activeSearchQuery,
                        getColor(R.color.md_primary_container),
                        getColor(R.color.md_on_primary_container));
            }
        }
        updateAiSetupBanner();
        renderRecordingTasks();
        updateSearchCountsBanner();
        updateAiRunButtonLabel();
    }

    private static void applySearchHighlightPreservingSpans(TextView tv, String query, int bgColor, int fgColor) {
        if (tv == null || query == null || query.trim().isEmpty()) return;
        CharSequence existing = tv.getText();
        if (existing == null || existing.length() == 0) return;
        String needle = query.trim().toLowerCase(java.util.Locale.ROOT);
        String hay = existing.toString().toLowerCase(java.util.Locale.ROOT);
        int idx = hay.indexOf(needle);
        if (idx < 0) return;
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder(existing);
        while (idx >= 0) {
            int end = Math.min(sb.length(), idx + needle.length());
            sb.setSpan(new android.text.style.BackgroundColorSpan(bgColor),
                    idx, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            sb.setSpan(new android.text.style.ForegroundColorSpan(fgColor),
                    idx, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            idx = hay.indexOf(needle, end);
        }
        tv.setText(sb, TextView.BufferType.SPANNABLE);
    }

    private void updateSearchAcrossSections() {
        updateTranscriptDisplay();
        updateSummaryDisplay();
    }

    private void updateSearchCountsBanner() {
        searchHits.clear();
        if (recordingSearchCountsView == null) return;
        if (activeSearchQuery.isEmpty()) {
            recordingSearchCountsView.setVisibility(View.GONE);
            if (searchPrevButton != null) searchPrevButton.setVisibility(View.GONE);
            if (searchNextButton != null) searchNextButton.setVisibility(View.GONE);
            return;
        }
        String rawSumText = liveSummaryText();
        String visibleSumText = (!editingSummary && summaryPreview != null && summaryPreview.getVisibility() == View.VISIBLE)
                ? (summaryPreview.getText() == null ? "" : summaryPreview.getText().toString())
                : rawSumText;
        RecordingDocumentSession.SearchIndex index = doc.buildSearchIndex(
                activeSearchQuery,
                editingTranscript,
                parsedTurns,
                !transcriptCards.isEmpty(),
                liveTranscriptText(),
                visibleSumText,
                rawSumText);
        searchHits.addAll(index.hits);

        if (activeSearchHitIndex >= searchHits.size()) activeSearchHitIndex = 0;
        recordingSearchCountsView.setVisibility(View.VISIBLE);
        String counts = getString(R.string.recording_search_counts,
                index.transcriptMatches, index.summaryMatches, index.taskMatches);
        if (!searchHits.isEmpty()) {
            String pos = getString(R.string.search_match_pos, activeSearchHitIndex + 1, searchHits.size());
            recordingSearchCountsView.setText(pos + " · " + counts);
        } else {
            recordingSearchCountsView.setText(counts);
        }
        int navVis = searchHits.isEmpty() ? View.GONE : View.VISIBLE;
        if (searchPrevButton != null) searchPrevButton.setVisibility(navVis);
        if (searchNextButton != null) searchNextButton.setVisibility(navVis);
    }

    private void stepSearchHit(int delta) {
        if (searchHits.isEmpty()) return;
        Haptics.keyTap(searchNextButton);
        int nextIndex = (activeSearchHitIndex + delta + searchHits.size()) % searchHits.size();
        if (navigateToSearchHit(nextIndex)) {
            activeSearchHitIndex = nextIndex;
            updateSearchCountsBanner();
        }
    }

    private boolean navigateToSearchHit(int index) {
        if (index < 0 || index >= searchHits.size()) return false;
        RecordingDocumentSession.SearchHit hit = searchHits.get(index);
        if (activeTab != hit.tab && !switchTab(hit.tab)) {
            return false;
        }
        titleView.post(() -> {
            if (isFinishing()) return;
            if (hit.tab == TAB_TEXT) {
                if (!editingTranscript && hit.itemIndex >= 0 && hit.itemIndex < transcriptCards.size()) {
                    transcriptCards.scrollTurnIntoViewIfNeeded(hit.itemIndex);
                } else if (transcriptTextScroll != null && transcriptTextScroll.getChildCount() > 0) {
                    View scrollRoot = transcriptTextScroll.getChildAt(0);
                    if (editingTranscript && transcriptInput != null
                            && transcriptInput.getVisibility() == View.VISIBLE) {
                        scrollTextViewOffset(transcriptTextScroll, transcriptInput, hit.charOffset, scrollRoot);
                    } else if (transcriptPreview != null && transcriptPreview.getVisibility() == View.VISIBLE) {
                        scrollTextViewOffset(transcriptTextScroll, transcriptPreview, hit.charOffset, scrollRoot);
                    }
                }
            } else if (detailScroll != null && detailScroll.getChildCount() > 0) {
                View scrollRoot = detailScroll.getChildAt(0);
                if (hit.tab == TAB_SUMMARY) {
                    if (editingSummary && summaryInput != null
                            && summaryInput.getVisibility() == View.VISIBLE) {
                        scrollTextViewOffset(detailScroll, summaryInput, hit.charOffset, scrollRoot);
                    } else if (summaryPreview != null && summaryPreview.getVisibility() == View.VISIBLE) {
                        scrollTextViewOffset(detailScroll, summaryPreview, hit.charOffset, scrollRoot);
                    }
                } else if (hit.tab == TAB_TASKS && recordingTasksContainer != null
                        && hit.itemIndex >= 0 && hit.itemIndex < recordingTasksContainer.getChildCount()) {
                    View row = recordingTasksContainer.getChildAt(hit.itemIndex);
                    if (row instanceof LinearLayout && ((LinearLayout) row).getChildCount() > 1
                            && ((LinearLayout) row).getChildAt(1) instanceof TextView) {
                        scrollTextViewOffset(detailScroll, (TextView) ((LinearLayout) row).getChildAt(1),
                                hit.charOffset, scrollRoot);
                    } else {
                        RecordingTranscriptCardsController.scrollViewInNestedScroll(detailScroll, row, isFinishing());
                    }
                }
            }
        });
        return true;
    }

    private void jumpToTimecode(long timeMs) {
        if (editingTranscript) {
            persistEditsIfChanged();
            editingTranscript = false;
            updateTranscriptDisplay();
        }
        if (activeTab != TAB_TEXT) {
            switchTab(TAB_TEXT);
        }
        if (hasAudioFile()) {
            titleView.post(() -> {
                if (isFinishing()) return;
                seekAndPlay(timeMs);
                int idx = TranscriptTurns.findActiveTurnIndex(parsedTurns, timeMs);
                if (idx >= 0 && idx < transcriptCards.size()) {
                    transcriptCards.scrollTurnIntoViewIfNeeded(idx);
                }
            });
        } else {
            titleView.post(() -> {
                if (isFinishing()) return;
                seekSilentlyAndHighlight(timeMs);
                int idx = TranscriptTurns.findActiveTurnIndex(parsedTurns, timeMs);
                if (idx >= 0 && idx < transcriptCards.size()) {
                    transcriptCards.scrollTurnIntoViewIfNeeded(idx);
                }
            });
            Snackbar.make(titleView, R.string.recording_detail_audio_removed_banner, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void scrollTextViewOffset(NestedScrollView scroll, TextView tv, int charOffset, View scrollRoot) {
        int y = 0;
        View cur = tv;
        while (cur != null && cur != scrollRoot) {
            y += cur.getTop();
            android.view.ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        if (tv.getLayout() != null && charOffset >= 0 && charOffset < tv.length()) {
            int line = tv.getLayout().getLineForOffset(charOffset);
            y += tv.getLayout().getLineTop(line);
        }
        scroll.smoothScrollTo(0, Math.max(0, y - 48));
    }

    private void renderRecordingTasks() {
        if (recordingTasksContainer == null) return;
        JournalEntry cur = doc.getEntry();
        String liveSummary = summaryInput.getText() == null
                ? (cur == null ? "" : cur.summary)
                : summaryInput.getText().toString();
        List<RecordingTasks.TaskItem> tasks = doc.resolveEffectiveTasks(liveSummary);
        int done = 0;
        for (RecordingTasks.TaskItem t : tasks) {
            if (t.done) done++;
        }
        if (tabTasks != null) {
            tabTasks.setText(R.string.recording_tab_tasks);
        }
        if (tasks.isEmpty()) {
            recordingTasksContainer.setVisibility(View.GONE);
            if (tasksProgressRow != null) tasksProgressRow.setVisibility(View.GONE);
            if (tasksEmptyCard != null) tasksEmptyCard.setVisibility(View.VISIBLE);
            return;
        }
        if (tasksEmptyCard != null) tasksEmptyCard.setVisibility(View.GONE);
        if (tasksProgressRow != null) {
            tasksProgressRow.setVisibility(View.VISIBLE);
            if (tasksProgressText != null) {
                tasksProgressText.setText(getString(R.string.recording_tasks_done_progress, done, tasks.size()));
            }
            if (tasksProgressBar != null) {
                tasksProgressBar.setProgress((done * 100) / Math.max(1, tasks.size()));
            }
        }
        recordingTasksContainer.setVisibility(View.VISIBLE);
        RecordingTasksViewRenderer.renderRows(
                this,
                recordingTasksContainer,
                tasks,
                activeSearchQuery,
                isNarrowOrLargeFont(),
                new RecordingTasksViewRenderer.Callbacks() {
                    @Override
                    public void onToggleTask(List<RecordingTasks.TaskItem> allTasks, RecordingTasks.TaskItem item) {
                        RecordingDocumentSession.TaskToggleResult res =
                                doc.toggleTask(allTasks, item.id, summaryInput.getText() == null
                                        ? null : summaryInput.getText().toString());
                        if (res.saved) {
                            summaryInput.setText(res.syncedSummary);
                            updateSummaryDisplay();
                        } else {
                            Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                        }
                    }

                    @Override
                    public void onJumpToTimecode(long timeMs) {
                        jumpToTimecode(timeMs);
                    }
                });
    }

    private void toggleTranscriptEditMode() {
        if (doc.isTranscriptionRunning()) return;
        if (editingTranscript) {
            persistEditsIfChanged();
            String current = liveTranscriptText().trim();
            editingTranscript = current.isEmpty();
        } else {
            editingTranscript = true;
        }
        updateTranscriptDisplay();
    }

    private void updateTranscriptDisplay() {
        String text = liveTranscriptText();
        boolean hasText = !text.trim().isEmpty();
        boolean jobRunning = doc.isTranscriptionRunning();
        transcriptInput.setEnabled(!jobRunning);
        if (jobRunning) {
            editingTranscript = false;
        } else if (!hasText) {
            editingTranscript = true;
        }

        JournalEntry cur = doc.getEntry();
        List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers =
                SpeakerMatcher.decodeRecordingSpeakers(cur == null ? "" : cur.speakersJson);
        parsedTurns = TranscriptTurns.parse(text, getEffectiveDurationMs());
        speakerColorSlots = TranscriptTurns.buildSpeakerColorSlots(
                recordingSpeakers, parsedTurns, speakerPalette.length);
        refreshTimelineSegments();
        updateDockSpeakerPill(playback.getCurrentPositionMs());

        if (editingTranscript) {
            transcriptTurnsContainer.setVisibility(View.GONE);
            if (transcriptTextScroll != null) transcriptTextScroll.setVisibility(View.VISIBLE);
            transcriptPreview.setVisibility(View.GONE);
            transcriptHintView.setVisibility(View.GONE);
            transcriptInput.setVisibility(View.VISIBLE);
            transcriptModeToggle.setVisibility(hasText ? View.VISIBLE : View.GONE);
            transcriptModeToggle.setText(R.string.md_mode_done);
        } else {
            transcriptInput.setVisibility(View.GONE);
            transcriptModeToggle.setVisibility(View.VISIBLE);
            transcriptModeToggle.setText(R.string.md_mode_edit);
            if (!parsedTurns.isEmpty()) {
                transcriptPreview.setVisibility(View.GONE);
                if (transcriptTextScroll != null) transcriptTextScroll.setVisibility(View.GONE);
                transcriptTurnsContainer.setVisibility(View.VISIBLE);
                transcriptHintView.setVisibility(View.GONE);
                renderTranscriptCards(recordingSpeakers);
            } else {
                transcriptCards.clear();
                transcriptTurnsContainer.setVisibility(View.GONE);
                if (transcriptTextScroll != null) transcriptTextScroll.setVisibility(View.VISIBLE);
                transcriptHintView.setVisibility(View.GONE);
                transcriptPreview.setVisibility(View.VISIBLE);
                if (!activeSearchQuery.isEmpty()) {
                    transcriptPreview.setText(JournalSearchMatch.highlightMatch(
                            text,
                            activeSearchQuery,
                            getColor(R.color.md_primary_container),
                            getColor(R.color.md_on_primary_container)));
                } else {
                    VoxFlowMarkdown.renderTranscriptWithTimestamps(transcriptPreview, text, this::seekAndPlay);
                }
            }
        }
        updateSearchCountsBanner();
    }

    private void renderTranscriptCards(List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers) {
        transcriptCards.renderCards(parsedTurns, recordingSpeakers, activeSearchQuery);
    }

    private void refreshTimelineSegments() {
        long duration = getEffectiveDurationMs();
        timelineView.setDurationMs(duration);
        List<TimelineSeekBarView.Segment> segs = new ArrayList<>();
        for (TranscriptTurns.Turn t : parsedTurns) {
            if (!t.hasTimestamp()) continue;
            long end = Math.max(t.startMs + 500L, Math.min(t.endMs, duration));
            segs.add(new TimelineSeekBarView.Segment(t.startMs, end, speakerColorFor(t.speakerName)));
        }
        List<Long> markTimes = new ArrayList<>();
        JournalEntry cur = doc.getEntry();
        if (cur != null) {
            for (RecorderMark m : RecorderMark.decodeList(cur.marksJson)) {
                if (m != null && m.timeMs >= 0L) {
                    markTimes.add(m.timeMs);
                }
            }
        }
        timelineView.setTimelineData(segs, markTimes);
    }

    private void updateDockSpeakerPill(long positionMs) {
        int idx = TranscriptTurns.findActiveTurnIndex(parsedTurns, positionMs);
        String timeStr = RecorderMark.formatTime(positionMs);
        if (idx >= 0 && idx < parsedTurns.size()) {
            TranscriptTurns.Turn t = parsedTurns.get(idx);
            int color = speakerColorFor(t.speakerName);
            dockSpeakerDot.setBackground(createColorDotDrawable(color, 7f));
            if (t.hasSpeaker()) {
                dockSpeakerLabel.setText(timeStr + " · " + t.speakerName);
            } else {
                dockSpeakerLabel.setText(timeStr);
            }
        } else {
            dockSpeakerDot.setBackground(createColorDotDrawable(getColor(R.color.md_primary), 7f));
            dockSpeakerLabel.setText(timeStr);
        }
    }

    private void updateActiveTurnHighlight(long positionMs, boolean isPlaying, boolean allowAutoScroll) {
        transcriptCards.updateActiveHighlight(parsedTurns, positionMs, isPlaying, allowAutoScroll);
    }

    private void showReassignTurnSpeakerSheet(TranscriptTurns.Turn turn) {
        JournalEntry cur = doc.getEntry();
        if (cur == null) return;
        RecordingSpeakerReassignSheet.show(
                this,
                new RecordingSpeakerReassignSheet.Host() {
                    @Override public boolean hasAudioFile() {
                        return RecordingDetailActivity.this.hasAudioFile();
                    }
                    @Override public boolean isPlayerPrepared() {
                        return playback.isPrepared();
                    }
                    @Override public boolean isPlayerPlaying() {
                        return playback.isPlaying();
                    }
                    @Override public void playTurnPreview(TranscriptTurns.Turn t, Runnable onStopped) {
                        RecordingDetailActivity.this.playTurnPreview(t, onStopped);
                    }
                    @Override public void stopPreviewPlayback() {
                        playback.clearPreviewAutoStop();
                        playback.pause();
                    }
                    @Override public int speakerColorFor(String speakerName) {
                        return RecordingDetailActivity.this.speakerColorFor(speakerName);
                    }
                    @Override public GradientDrawable createColorDotDrawable(int color, float sizeDp) {
                        return RecordingDetailActivity.this.createColorDotDrawable(color, sizeDp);
                    }
                    @Override public void resetSpeakerToGeneric(
                            List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers, int pos) {
                        RecordingDetailActivity.this.resetSpeakerToGeneric(recordingSpeakers, pos);
                    }
                    @Override public void applySpeakerAssignment(
                            TranscriptTurns.Turn t, String newName, long profileId,
                            boolean scopeAll, boolean remember) {
                        RecordingDetailActivity.this.applySpeakerAssignment(
                                t, newName, profileId, scopeAll, remember);
                    }
                },
                cur,
                turn,
                parsedTurns,
                store.listSpeakerProfiles());
    }

    private void applySpeakerAssignment(
            TranscriptTurns.Turn turn,
            String newSpeakerName,
            long matchedProfileId,
            boolean applyToAllOfOldSpeaker,
            boolean rememberVoice) {
        RecordingDocumentSession.SpeakerAssignmentResult res = doc.applySpeakerAssignment(
                turn, liveTranscriptText(), newSpeakerName, matchedProfileId,
                applyToAllOfOldSpeaker, rememberVoice);
        if (res == null) return;

        transcriptInput.setText(res.updatedTranscript);
        updateTranscriptDisplay();
        bindSpeakers();

        String msg = res.canRenameAll
                ? getString(R.string.diar_reassign_all_done, res.oldName, res.cleanName)
                : getString(R.string.diar_reassign_done, res.timestampLabel, res.cleanName);
        Snackbar.make(titleView, msg, Snackbar.LENGTH_SHORT).show();

        if (res.needAsyncSliceEmbedding && turn.hasTimestamp() && hasAudioFile()
                && DiarizationModels.isInstalled(this)) {
            extractAndSaveSliceVoiceprint(res.cleanName, res.targetProfileId, turn.startMs, turn.endMs);
        }
    }

    private void extractAndSaveSliceVoiceprint(
            String speakerName, long profileIdHint, long startMs, long endMs) {
        File audioFile = doc.getAudioFile();
        if (audioFile == null || !audioFile.exists()) return;
        AudioTranscriber.extractSpeakerEmbeddingAsync(this, audioFile, startMs, endMs, embedding -> {
            if (isFinishing() || doc.isDeleted() || embedding == null || embedding.length == 0) return;
            if (doc.applyExtractedSliceVoiceprint(speakerName, profileIdHint, embedding)) {
                bindSpeakers();
                Snackbar.make(titleView,
                        getString(R.string.diar_reassign_voice_learned, speakerName),
                        Snackbar.LENGTH_SHORT).show();
            }
        });
    }

    private boolean switchTab(int tab) {
        if (tab == TAB_TASKS) {
            if (!persistSummaryEditsOnly()) {
                Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                return false;
            }
            if (editingSummary) {
                String current = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
                editingSummary = current.isEmpty();
                updateSummaryDisplay();
            } else {
                renderRecordingTasks();
            }
        }
        activeTab = tab;
        int muted = MaterialColors.getColor(tabSummary,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        int activeInk = MaterialColors.getColor(tabSummary,
                com.google.android.material.R.attr.colorOnSurface, 0xFF14161A);

        tabTranscript.setTextColor(tab == TAB_TEXT ? activeInk : muted);
        tabTranscript.setTypeface(null, tab == TAB_TEXT ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        if (tabIndicatorTranscript != null) {
            tabIndicatorTranscript.setVisibility(tab == TAB_TEXT ? View.VISIBLE : View.INVISIBLE);
        }

        tabSummary.setTextColor(tab == TAB_SUMMARY ? activeInk : muted);
        tabSummary.setTypeface(null, tab == TAB_SUMMARY ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        if (tabIndicatorSummary != null) {
            tabIndicatorSummary.setVisibility(tab == TAB_SUMMARY ? View.VISIBLE : View.INVISIBLE);
        }

        if (tabTasks != null) {
            tabTasks.setTextColor(tab == TAB_TASKS ? activeInk : muted);
            tabTasks.setTypeface(null, tab == TAB_TASKS ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
        }
        if (tabIndicatorTasks != null) {
            tabIndicatorTasks.setVisibility(tab == TAB_TASKS ? View.VISIBLE : View.INVISIBLE);
        }

        transcriptPane.setVisibility(tab == TAB_TEXT ? View.VISIBLE : View.GONE);
        if (detailScroll != null) {
            detailScroll.setVisibility(tab == TAB_TEXT ? View.GONE : View.VISIBLE);
        }
        summaryPane.setVisibility(tab == TAB_SUMMARY ? View.VISIBLE : View.GONE);
        if (tasksPane != null) {
            tasksPane.setVisibility(tab == TAB_TASKS ? View.VISIBLE : View.GONE);
        }
        updateAiRunButtonLabel();
        return true;
    }

    private void setupEdgeToEdgeInsets() {
        View root = findViewById(R.id.recording_detail_root);
        View topBar = findViewById(R.id.recording_detail_top_bar);
        View coordinator = findViewById(R.id.recording_detail_coordinator);
        if (root == null || topBar == null) return;
        ActivityChrome.enableEdgeToEdgeWithOptionalDock(
                this, root, topBar, playerCard, coordinator, true);
    }

    private void showRecordingOverflowMenu(View anchor) {
        Haptics.keyTap(anchor);
        android.widget.PopupMenu menu = new android.widget.PopupMenu(this, anchor);
        final int ID_EXPORT = 1;
        final int ID_COPY = 2;
        final int ID_UPDATE_SUMMARY = 6;
        final int ID_RETRANSCRIBE = 3;
        final int ID_DELETE_AUDIO = 4;
        final int ID_DELETE_ENTRY = 5;
        menu.getMenu().add(0, ID_EXPORT, 0, R.string.recording_export_title);
        menu.getMenu().add(0, ID_COPY, 1, R.string.journal_copy);
        String curSummary = liveSummaryText().trim();
        if (!curSummary.isEmpty() && !doc.isAiRunning()) {
            menu.getMenu().add(0, ID_UPDATE_SUMMARY, 2, R.string.ai_btn_regenerate);
        }
        JournalEntry cur = doc.getEntry();
        if (hasAudioFile() && !doc.isTranscriptionRunning()) {
            menu.getMenu().add(0, ID_RETRANSCRIBE, 3,
                    cur != null && cur.body.trim().isEmpty()
                            ? R.string.recording_detail_transcribe_now
                            : R.string.recording_detail_retranscribe);
        }
        if (hasAudioFile()) {
            menu.getMenu().add(0, ID_DELETE_AUDIO, 4, R.string.recording_detail_delete_audio);
        }
        menu.getMenu().add(0, ID_DELETE_ENTRY, 5, R.string.journal_delete);
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == ID_EXPORT) {
                showSelectiveExportDialog();
                return true;
            } else if (id == ID_COPY) {
                copyActiveText();
                return true;
            } else if (id == ID_UPDATE_SUMMARY) {
                if (!PostProcessingSettings.isConfigured(this)) {
                    startActivity(new Intent(this, ConnectionActivity.class));
                } else {
                    showAiTemplatePickerDialog();
                }
                return true;
            } else if (id == ID_RETRANSCRIBE) {
                showModelPickerAndTranscribe();
                return true;
            } else if (id == ID_DELETE_AUDIO) {
                confirmDeleteAudioOnly();
                return true;
            } else if (id == ID_DELETE_ENTRY) {
                confirmDeleteEntry();
                return true;
            }
            return false;
        });
        menu.show();
    }

    private boolean isNarrowOrLargeFont() {
        android.content.res.Configuration cfg = getResources().getConfiguration();
        return cfg.screenWidthDp < 360 || cfg.fontScale >= 1.25f;
    }

    private void updateAiRunButtonLabel() {
        String currentSummary = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
        boolean hasSummary = !currentSummary.isEmpty();
        if (aiRunButton != null) {
            aiRunButton.setText(hasSummary ? R.string.ai_btn_regenerate : R.string.ai_btn_generate);
            aiRunButton.setVisibility(hasSummary ? View.GONE : View.VISIBLE);
        }
        if (summaryRegenerateCompact != null) {
            // On narrow/large-font viewports, keep "Update summary" in the overflow menu so
            // template meta + "Edit" stay crisp and summary content stays visible above the player.
            boolean showInline = hasSummary && !doc.isAiRunning() && !isNarrowOrLargeFont();
            summaryRegenerateCompact.setVisibility(showInline ? View.VISIBLE : View.GONE);
        }
    }

    private void updateAiSetupBanner() {
        if (aiSetupCard == null) return;
        boolean configured = PostProcessingSettings.isConfigured(this);
        boolean hasSummary = !liveSummaryText().trim().isEmpty();
        aiSetupCard.setVisibility((configured || hasSummary) ? View.GONE : View.VISIBLE);
    }

    private void updateSummaryMeta() {
        JournalEntry cur = doc.getEntry();
        if (cur != null && !cur.summaryTemplate.isEmpty() && !cur.summary.trim().isEmpty()) {
            summaryTemplateMeta.setVisibility(View.VISIBLE);
            summaryTemplateMeta.setText(getString(R.string.ai_summary_template_label, cur.summaryTemplate));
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
        int selectedFg = getColor(R.color.ai_cta_fg);

        for (JournalAiTemplates.Template tpl : JournalAiTemplates.BUILTIN) {
            TextView chip = new TextView(this);
            boolean selected = tpl.id.equals(selectedTemplateId);
            chip.setText(tpl.labelRes);
            chip.setTextSize(12.5f);
            chip.setPadding(padH, padV, padH, padV);
            chip.setBackgroundResource(selected ? R.drawable.bg_pill_ai : R.drawable.bg_filter_chip);
            chip.setTextColor(selected ? selectedFg : muted);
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
                if (PostProcessingSettings.isConfigured(this) && !doc.isAiRunning()) {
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
        customChip.setTextColor(customSelected ? selectedFg : muted);
        customChip.setClickable(true);
        customChip.setFocusable(true);
        customChip.setOnClickListener(v -> promptCustomAiInstruction());
        templateChipsContainer.addView(customChip);
    }

    private void showAiTemplatePickerDialog() {
        List<JournalAiTemplates.Template> templates = JournalAiTemplates.BUILTIN;
        String[] items = new String[templates.size() + 1];
        for (int i = 0; i < templates.size(); i++) {
            items[i] = getString(templates.get(i).labelRes);
        }
        items[templates.size()] = getString(R.string.ai_tpl_custom);
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.ai_btn_regenerate)
                .setItems(items, (dialog, which) -> {
                    if (which < templates.size()) {
                        JournalAiTemplates.Template tpl = templates.get(which);
                        selectedTemplateId = tpl.id;
                        renderTemplateChips();
                        runAiSummary(getString(tpl.labelRes), tpl.instruction);
                    } else {
                        promptCustomAiInstruction();
                    }
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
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
        RecordingDocumentSession.AiPrepareResult prep =
                doc.prepareAiSummary(instruction, liveTranscriptText(), liveSummaryText());
        switch (prep.status) {
            case ALREADY_RUNNING:
            case ENTRY_MISSING:
                return;
            case NOT_CONFIGURED:
                updateAiSetupBanner();
                Snackbar.make(summaryInput, R.string.ai_setup_needed_title, Snackbar.LENGTH_SHORT).show();
                return;
            case NEED_TRANSCRIPT:
                Snackbar.make(summaryInput, R.string.ai_need_transcript, Snackbar.LENGTH_SHORT).show();
                return;
            case SAVE_FAILED:
                Snackbar.make(summaryInput, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                return;
            case AUTHORIZED:
                if (prep.authorizedConfig == null) {
                    Snackbar.make(summaryInput, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                    return;
                }
                executeAiSummaryConfirmed(templateLabel, prep.sourceText, prep.authorizedConfig);
                return;
            case NEEDS_CONSENT: {
                AiExecutionGateway.ConsentCheck check = prep.consentCheck;
                if (check == null) return;
                StringBuilder disclosure = new StringBuilder();
                disclosure.append(check.destinationSummary()).append("\n\n");
                disclosure.append(check.glossaryCount > 0
                        ? getString(R.string.recording_ai_disclosure_glossary, check.glossaryCount)
                        : getString(R.string.recording_ai_disclosure));
                if (prep.marksCount > 0) {
                    disclosure.append(" (+").append(prep.marksCount).append(" ")
                            .append(getString(R.string.recorder_marks_header, prep.marksCount)).append(")");
                }
                disclosure.append("\n\n").append(getString(R.string.consent_remembered_hint));

                new MaterialAlertDialogBuilder(this)
                        .setTitle(templateLabel)
                        .setMessage(disclosure.toString())
                        .setNegativeButton(R.string.variant_cancel, null)
                        .setPositiveButton(R.string.note_ai_send_btn, (d, w) -> {
                            PostProcessor.Config config = doc.confirmAiConsent(check);
                            if (config == null) {
                                Snackbar.make(summaryInput, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                                return;
                            }
                            executeAiSummaryConfirmed(templateLabel, prep.sourceText, config);
                        })
                        .show();
                return;
            }
        }
    }

    private void executeAiSummaryConfirmed(String templateLabel,
                                           String sourceText,
                                           PostProcessor.Config config) {
        doc.executeAiSummary(templateLabel, sourceText, liveSummaryText(), config,
                new RecordingDocumentSession.AiCallbacks() {
                    @Override public boolean isUiDestroyed() {
                        return isFinishing() || isDestroyed();
                    }
                    @Override public String getLiveSummaryEditorText() {
                        return liveSummaryText();
                    }
                    @Override public void onAiStarted() {
                        aiProgressCard.setVisibility(View.VISIBLE);
                        aiWaveform.setWaveState(WaveformView.WaveState.POST_PROCESSING);
                        aiRunButton.setEnabled(false);
                        if (summaryRegenerateCompact != null) summaryRegenerateCompact.setVisibility(View.GONE);
                    }
                    @Override public void onAiFinishedUi() {
                        aiProgressCard.setVisibility(View.GONE);
                        aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
                        aiRunButton.setEnabled(true);
                        updateAiRunButtonLabel();
                    }
                    @Override public void onAiError(String error, int timeoutMs) {
                        String friendly = PostProcessingFailure.describe(
                                RecordingDetailActivity.this, error, timeoutMs);
                        Snackbar.make(summaryInput,
                                getString(R.string.ai_error_prefix, friendly),
                                Snackbar.LENGTH_LONG).show();
                    }
                    @Override public void onAiConflict(String currentShown, String cleaned, String label) {
                        String conflictMsg = getString(R.string.note_conflict_title) + "\n\n"
                                + getString(R.string.note_conflict_now_label) + ":\n"
                                + (currentShown.length() > 260 ? currentShown.substring(0, 260) + "…" : currentShown)
                                + "\n\n" + label + ":\n"
                                + (cleaned.length() > 360 ? cleaned.substring(0, 360) + "…" : cleaned);
                        new MaterialAlertDialogBuilder(RecordingDetailActivity.this)
                                .setTitle(R.string.note_conflict_title)
                                .setMessage(conflictMsg)
                                .setNegativeButton(R.string.variant_cancel, null)
                                .setPositiveButton(R.string.note_conflict_copy_result, (d, w) -> {
                                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                                    if (cm != null) {
                                        cm.setPrimaryClip(ClipData.newPlainText("VoxFlow AI", cleaned));
                                        Snackbar.make(titleView, R.string.ai_summary_copied, Snackbar.LENGTH_SHORT).show();
                                    }
                                })
                                .show();
                    }
                    @Override public void onAiConfirmOverwrite(String priorSummary, String cleaned,
                                                               String label, int expectedRevision) {
                        String previewMsg = getString(R.string.note_conflict_sent_label) + ":\n"
                                + (priorSummary.length() > 260 ? priorSummary.substring(0, 260) + "…" : priorSummary)
                                + "\n\n" + label + ":\n"
                                + (cleaned.length() > 360 ? cleaned.substring(0, 360) + "…" : cleaned);
                        new MaterialAlertDialogBuilder(RecordingDetailActivity.this)
                                .setTitle(label)
                                .setMessage(previewMsg)
                                .setNegativeButton(R.string.variant_cancel, null)
                                .setPositiveButton(R.string.note_save, (d, w) -> {
                                    String synced = doc.applyAiSummaryResult(cleaned, label, expectedRevision);
                                    if (synced != null) {
                                        onAiApplied(synced);
                                    } else {
                                        onAiSaveFailed();
                                    }
                                })
                                .show();
                    }
                    @Override public void onAiApplied(String syncedSummary) {
                        summaryInput.setText(syncedSummary);
                        editingSummary = syncedSummary.isEmpty();
                        updateSummaryDisplay();
                        updateSummaryMeta();
                        Snackbar.make(titleView, R.string.ai_summary_ready, Snackbar.LENGTH_SHORT).show();
                    }
                    @Override public void onAiSaveFailed() {
                        Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                    }
                    @Override public void onAiConsentAborted() {
                        Snackbar.make(summaryInput, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                    }
                });
    }

    private void cancelAiAnalysis() {
        if (doc.cancelAiSummary()) {
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            aiRunButton.setEnabled(true);
            updateAiRunButtonLabel();
        }
    }

    private void bindAudioSection() {
        JournalEntry cur = doc.getEntry();
        File audioFile = doc.getAudioFile();
        boolean available = audioFile != null && audioFile.exists() && audioFile.length() > 0L;
        if (available && cur != null) {
            audioMetaRow.setVisibility(View.VISIBLE);
            playerCard.setVisibility(View.VISIBLE);
            audioRemovedBanner.setVisibility(View.GONE);
            String sizeText = RecorderMark.formatBytes(audioFile.length());
            playerMetaView.setText(cur.modelName.isEmpty()
                    ? getString(R.string.journal_audio_meta, sizeText)
                    : getString(R.string.journal_audio_meta_model, sizeText, cur.modelName));
            timelineView.setDurationMs(Math.max(1L, cur.durationMs));
            timelineView.setProgressMs(0L);
            playback.resetPosition();
            playerTimeView.setText("00:00 / " + RecorderMark.formatTime(cur.durationMs));
            preparePlayer(audioFile);
        } else {
            releasePlayer();
            audioMetaRow.setVisibility(View.GONE);
            playerCard.setVisibility(View.GONE);
            audioRemovedBanner.setVisibility(View.VISIBLE);
        }
        View root = findViewById(R.id.recording_detail_root);
        if (root != null) ViewCompat.requestApplyInsets(root);
    }

    private void bindMarks() {
        JournalEntry cur = doc.getEntry();
        List<RecorderMark> marks = RecorderMark.decodeList(cur == null ? "" : cur.marksJson);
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
        JournalEntry cur = doc.getEntry();
        List<SpeakerMatcher.RecordingSpeaker> speakers =
                SpeakerMatcher.decodeRecordingSpeakers(cur == null ? "" : cur.speakersJson);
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
        int dotPad = Math.round(6 * d);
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
            chip.setCompoundDrawablesWithIntrinsicBounds(
                    createColorDotDrawable(speakerColorFor(spk.name), 7f), null, null, null);
            chip.setCompoundDrawablePadding(dotPad);
            chip.setClickable(true);
            chip.setFocusable(true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMarginEnd(gap);
            chip.setLayoutParams(lp);
            chip.setOnClickListener(v -> {
                if (doc.isTranscriptionRunning()) return;
                showRenameSpeakerDialog(speakers, spkPos);
            });
            speakersChips.addView(chip);
        }
    }

    private void showRenameSpeakerDialog(List<SpeakerMatcher.RecordingSpeaker> speakers, int pos) {
        RecordingSpeakerRenameDialog.show(
                this,
                titleView,
                store,
                doc.getEntry(),
                speakers,
                parsedTurns,
                pos,
                new RecordingSpeakerRenameDialog.Callbacks() {
                    @Override
                    public String getCurrentTranscript() {
                        return liveTranscriptText();
                    }

                    @Override
                    public void onSpeakerRenamed(String updatedTranscript,
                                                 List<SpeakerMatcher.RecordingSpeaker> updatedSpeakers) {
                        if (!doc.applySpeakerRename(updatedTranscript, updatedSpeakers)) {
                            // Re-decode fresh speaker chips from stored entry so dialog mutations
                            // cannot poison a subsequent retry after SQLite failure.
                            bindSpeakers();
                            Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
                            return;
                        }
                        transcriptInput.setText(updatedTranscript);
                        updateTranscriptDisplay();
                        bindSpeakers();
                        Snackbar.make(titleView, R.string.diar_speaker_saved, Snackbar.LENGTH_SHORT).show();
                    }

                    @Override
                    public void onResetSpeakerToGeneric(List<SpeakerMatcher.RecordingSpeaker> list, int index) {
                        resetSpeakerToGeneric(list, index);
                    }
                });
    }

    /**
     * Rejects a wrong automatic match (or clears an assigned speaker name) across the recording,
     * restoring a clean generic "Спикер N" label and unlinking it from any Voice DB profile.
     */
    private void resetSpeakerToGeneric(List<SpeakerMatcher.RecordingSpeaker> speakers, int pos) {
        RecordingDocumentSession.SpeakerResetResult res = doc.resetSpeakerToGeneric(
                speakers, parsedTurns, pos, liveTranscriptText(),
                getString(R.string.diar_speaker_default));
        if (res == null) {
            bindSpeakers();
            return;
        }
        transcriptInput.setText(res.updatedTranscript);
        updateTranscriptDisplay();
        bindSpeakers();
        Snackbar.make(titleView,
                getString(R.string.diar_speaker_reset_done, res.oldName, res.genericLabel),
                Snackbar.LENGTH_SHORT).show();
    }

    private void cyclePlaybackSpeed() {
        Haptics.keyTap(speedButton);
        playback.cycleSpeed();
    }

    static String formatSpeedLabel(float speed) {
        return RecordingPlaybackController.formatSpeedLabel(speed);
    }

    private void preparePlayer(File audioFile) {
        playback.prepare(audioFile);
    }

    static boolean acquirePlaybackFocusForDetail(
            AudioFocusPauser pauser,
            Context context,
            AudioFocusPauser.InterruptionListener onInterrupted,
            Runnable onDeniedCleanup) {
        return RecordingPlaybackController.acquirePlaybackFocusForDetail(
                pauser, context, onInterrupted, onDeniedCleanup);
    }

    private void playTurnPreview(TranscriptTurns.Turn turn, Runnable onStopped) {
        playback.playTurnPreview(turn, onStopped);
    }

    private void togglePlayback() {
        if (!playback.isPrepared()) return;
        Haptics.keyTap(playToggleButton);
        playback.togglePlayback();
    }

    private void seekByDelta(long deltaMs) {
        Haptics.keyTap(deltaMs < 0 ? rewindButton : forwardButton);
        playback.seekByDelta(deltaMs);
    }

    private void seekAndPlay(long timeMs) {
        playback.seekAndPlay(timeMs);
    }

    private void pausePlayback() {
        playback.pause();
    }

    private void releasePlayer() {
        playback.release();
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
        if (doc.isTranscriptionRunning()) return;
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
        JournalEntry cur = doc.getEntry();
        if (cur == null || model == null) return;
        File audioFile = doc.getAudioFile();
        if (audioFile == null || !audioFile.exists()) {
            Snackbar.make(titleView, R.string.recorder_error_no_audio, Snackbar.LENGTH_SHORT).show();
            return;
        }
        if (AudioImporter.isImportedFile(audioFile)
                && AudioImporter.isOverTranscribeLimit(cur.durationMs, audioFile.length())) {
            Snackbar.make(titleView, R.string.recorder_import_limit_note, Snackbar.LENGTH_LONG).show();
            return;
        }
        String currentText = liveTranscriptText().trim();
        if (!currentText.isEmpty()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.recording_detail_retranscribe)
                    .setMessage(R.string.recorder_retranscribe_warn)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.recording_detail_retranscribe, (d, w) ->
                            enqueueBackgroundTranscription(model))
                    .show();
            return;
        }
        enqueueBackgroundTranscription(model);
    }

    private void enqueueBackgroundTranscription(DialogueSettings.InstalledModel model) {
        pausePlayback();
        doc.enqueueTranscription(model, liveTranscriptText(), liveSummaryText());
        syncActiveJobUi();
    }

    private void cancelTranscription() {
        doc.cancelTranscription();
    }

    private void confirmDeleteAudioOnly() {
        JournalEntry cur = doc.getEntry();
        if (cur == null) return;
        File audioFile = doc.getAudioFile();
        String sizeText = RecorderMark.formatBytes(audioFile == null ? cur.audioSizeBytes : audioFile.length());
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recording_detail_delete_audio_title)
                .setMessage(getString(R.string.recording_detail_delete_audio_body, sizeText)
                        + "\n\n" + getString(R.string.recorder_delete_audio_irreversible))
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    releasePlayer();
                    doc.deleteAudioOnly(liveTranscriptText(), liveSummaryText());
                    bindAudioSection();
                    updateTranscriptDisplay();
                    Snackbar.make(titleView, R.string.recording_detail_audio_deleted, Snackbar.LENGTH_SHORT).show();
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
                    long timeoutMs = DeletionFinalizer.softDeleteWithUndo(this, entryId, null);
                    if (timeoutMs <= 0) return;
                    doc.setDeleted(true);
                    Snackbar snackbar = Snackbar.make(titleView, R.string.undo_deleted_recording,
                            (int) Math.min(Integer.MAX_VALUE, timeoutMs));
                    snackbar.setAction(R.string.undo_delete_action, v -> {
                        if (DeletionFinalizer.undoDelete(this, entryId)) {
                            doc.setDeleted(false);
                            reloadEntry();
                            Snackbar.make(titleView, R.string.undo_restored, Snackbar.LENGTH_SHORT).show();
                        }
                    });
                    snackbar.addCallback(new Snackbar.Callback() {
                        @Override
                        public void onDismissed(Snackbar transientBottomBar, int event) {
                            if (doc.isDeleted() && !isFinishing() && !isDestroyed()) {
                                finish();
                            }
                        }
                    });
                    snackbar.show();
                })
                .show();
    }

    private void promptRename() {
        if (doc.getEntry() == null) return;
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
                    if (doc.renameTitle(next)) {
                        titleView.setText(next);
                    }
                })
                .show();
    }

    private String composeActiveExportText() {
        String title = titleView.getText() == null ? "" : titleView.getText().toString();
        return doc.composeActiveExportText(title, activeTab, liveTranscriptText(), liveSummaryText());
    }

    static String cleanTaskText(String text) {
        return RecordingDocumentSession.cleanTaskText(text);
    }

    static String formatTasksAsMarkdown(List<RecordingTasks.TaskItem> tasks, boolean includeTimecodes) {
        return RecordingDocumentSession.formatTasksAsMarkdown(tasks, includeTimecodes);
    }

    static String stripChecklistFromSummary(String summary) {
        return RecordingExportDialog.stripChecklistFromSummary(summary);
    }

    static String stripMarksAndSpeakers(String transcript) {
        return RecordingExportDialog.stripMarksAndSpeakers(transcript);
    }

    private String composeSelectiveExport(boolean includeText, boolean includeSummary,
                                          boolean includeTasks, boolean includeMarks) {
        String title = titleView.getText() == null ? "" : titleView.getText().toString();
        RecordingDocumentSession.ExportLabels labels = new RecordingDocumentSession.ExportLabels(
                getString(R.string.recording_tab_summary),
                getString(R.string.recording_tab_tasks),
                getString(R.string.recording_export_part_marks),
                getString(R.string.recording_tab_text));
        return doc.composeSelectiveExport(
                title, liveTranscriptText(), liveSummaryText(),
                includeText, includeSummary, includeTasks, includeMarks, labels);
    }

    private void copyActiveText() {
        String text = composeActiveExportText();
        if (text.isEmpty()) return;
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow recording", text));
            Snackbar.make(titleView,
                    activeTab == TAB_SUMMARY ? R.string.ai_summary_copied : R.string.recording_detail_copied,
                    Snackbar.LENGTH_SHORT).show();
        }
    }

    private void showSelectiveExportDialog() {
        persistEditsIfChanged();
        JournalEntry current = doc.refreshEntry();
        File audioFile = doc.getAudioFile();
        String rawTr = liveTranscriptText().trim();
        String rawSum = liveSummaryText().trim();
        List<RecordingTasks.TaskItem> tasks = doc.resolveEffectiveTasks(rawSum);
        RecordingExportDialog.show(
                this, current, audioFile, rawTr, rawSum, tasks,
                this::composeSelectiveExport, titleView);
    }

    private boolean persistSummaryEditsOnly() {
        String prevSummary = doc.getLastPersistedSummary();
        String curSummary = liveSummaryText();
        boolean ok = doc.persistSummaryEditsOnly(curSummary);
        if (ok && !curSummary.equals(prevSummary)) {
            renderRecordingTasks();
        }
        return ok;
    }

    private boolean persistEditsIfChanged() {
        String prevSummary = doc.getLastPersistedSummary();
        String prevTranscript = doc.getLastPersistedTranscript();
        String curTranscript = liveTranscriptText();
        String curSummary = liveSummaryText();
        boolean ok = doc.persistEditsIfChanged(curTranscript, curSummary);
        if (ok && (!curTranscript.equals(prevTranscript) || !curSummary.equals(prevSummary))) {
            renderRecordingTasks();
        }
        return ok;
    }

    private void finishWithAutoSave() {
        if (!persistEditsIfChanged()) {
            Snackbar.make(summaryInput, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
            return;
        }
        if (doc.refreshEntry() == null) return;
        finish();
    }
}
