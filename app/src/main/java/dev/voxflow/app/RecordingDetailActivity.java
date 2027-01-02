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
    private Markwon markwon;
    private long entryId = -1L;
    private JournalEntry entry;
    private boolean deleted = false;
    private String lastPersistedTranscript = "";
    private String lastPersistedSummary = "";
    private static final int TAB_TEXT = 0;
    private static final int TAB_SUMMARY = 1;
    private static final int TAB_TASKS = 2;

    private int activeTab = TAB_TEXT;
    private boolean editingSummary = false;
    private boolean editingTranscript = false;
    private String selectedTemplateId = JournalAiTemplates.ID_MEETING;
    private String activeSearchQuery = "";
    private int activeSearchHitIndex = 0;
    private final List<RecordingSearchHit> searchHits = new ArrayList<>();

    private static final class RecordingSearchHit {
        final int tab;
        final int itemIndex;
        final int charOffset;

        RecordingSearchHit(int tab, int itemIndex, int charOffset) {
            this.tab = tab;
            this.itemIndex = itemIndex;
            this.charOffset = charOffset;
        }
    }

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
    private AudioTranscriber.Handle transcribeHandle;
    private PostProcessor.Task aiTask;
    private long aiRequestSeq = 0L;
    private String activeJobId = null;
    private String interruptedJobId = null;
    @Nullable private String preRetranscribeTranscript = null;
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
                return entry == null ? 1L : Math.max(1L, entry.durationMs);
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

        if (entry != null && getIntent().getBooleanExtra(EXTRA_AUTO_TRANSCRIBE, false)
                && entry.body.trim().isEmpty()) {
            switchTab(TAB_TEXT);
            String preferredKey = getIntent().getStringExtra(EXTRA_MODEL_KEY);
            startTranscriptionWithModel(resolveModelByKey(preferredKey));
        } else if (entry != null && (!activeSearchQuery.isEmpty() || highlightMs >= 0L || autoplayMs >= 0L)) {
            switchTab(TAB_TEXT);
            if (autoplayMs >= 0L && hasAudioFile()) {
                titleView.post(() -> seekAndPlay(autoplayMs));
            } else if (highlightMs >= 0L) {
                titleView.post(() -> seekSilentlyAndHighlight(highlightMs));
            }
        } else if (entry != null) {
            switchTab(!entry.summary.trim().isEmpty() ? TAB_SUMMARY : TAB_TEXT);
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
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        super.onDestroy();
    }

    @Override
    public void onJobUpdated(VoxFlowJobQueue.JobSnapshot snapshot) {
        if (snapshot == null || snapshot.entryId != entryId || isFinishing() || isDestroyed()) return;
        // Ignore late terminal notifications from superseded jobs for this same entry.
        if (activeJobId != null && !activeJobId.equals(snapshot.jobId) && !snapshot.isActive()) {
            return;
        }
        applyJobSnapshot(snapshot);
    }

    private void syncActiveJobUi() {
        VoxFlowJobQueue.JobSnapshot snap = VoxFlowJobQueue.getSnapshotForEntry(this, entryId);
        if (snap != null) {
            applyJobSnapshot(snap);
        }
    }

    private void applyJobSnapshot(VoxFlowJobQueue.JobSnapshot snap) {
        if (snap.isActive()) {
            activeJobId = snap.jobId;
            interruptedJobId = null;
            progressCard.setVisibility(View.VISIBLE);
            transcribeWaveform.setWaveState(WaveformView.WaveState.TRANSCRIBING);
            // Lock transcript editing while background ASR is active so user edits cannot be clobbered.
            transcriptModeToggle.setEnabled(false);
            transcriptModeToggle.setAlpha(0.4f);
            if (editingTranscript) {
                editingTranscript = false;
                updateTranscriptDisplay();
            }
            if (JournalStore.BackgroundJob.STATUS_DIARIZING.equals(snap.status)) {
                progressStatusView.setText(R.string.diar_status_diarizing);
            } else if (JournalStore.BackgroundJob.STATUS_RUNNING.equals(snap.status) && snap.totalChunks > 0) {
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

        if (JournalStore.BackgroundJob.STATUS_INTERRUPTED.equals(snap.status)) {
            // Interrupted job is NOT active: keep activeJobId null so manual edits remain saveable!
            activeJobId = null;
            interruptedJobId = snap.jobId;
            progressCard.setVisibility(View.VISIBLE);
            transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
            progressStatusView.setText(R.string.job_interrupted_by_system);
            transcriptModeToggle.setEnabled(true);
            transcriptModeToggle.setAlpha(1f);
            return;
        }

        activeJobId = null;
        interruptedJobId = null;
        progressCard.setVisibility(View.GONE);
        transcribeWaveform.setWaveState(WaveformView.WaveState.IDLE);
        transcriptModeToggle.setEnabled(true);
        transcriptModeToggle.setAlpha(1f);

        if (JournalStore.BackgroundJob.STATUS_COMPLETED.equals(snap.status)) {
            preRetranscribeTranscript = null;
            VoxFlowJobQueue.clearFinishedEntrySnapshot(entryId);
            // Preserve any unsaved manual summary edit even if SQLite write fails.
            boolean summarySaved = persistSummaryEditsOnly();
            String unsavedSummary = summarySaved
                    ? null
                    : (summaryInput.getText() == null ? "" : summaryInput.getText().toString());
            reloadEntry(unsavedSummary);
            if (!summarySaved) {
                Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
            } else {
                Snackbar.make(titleView, R.string.recording_detail_transcribed, Snackbar.LENGTH_SHORT).show();
            }
        } else if (JournalStore.BackgroundJob.STATUS_CANCELLED.equals(snap.status)) {
            VoxFlowJobQueue.clearFinishedEntrySnapshot(entryId);
            restorePreRetranscribeTranscript();
            Snackbar.make(titleView, R.string.recording_detail_transcribe_cancelled, Snackbar.LENGTH_SHORT).show();
        } else if (JournalStore.BackgroundJob.STATUS_FAILED.equals(snap.status)) {
            VoxFlowJobQueue.clearFinishedEntrySnapshot(entryId);
            restorePreRetranscribeTranscript();
            String msg = snap.errorMessage.isEmpty()
                    ? getString(R.string.recorder_error_transcribe) : snap.errorMessage;
            Snackbar.make(titleView, msg, Snackbar.LENGTH_LONG).show();
        }
    }

    private void restorePreRetranscribeTranscript() {
        String restored = preRetranscribeTranscript;
        preRetranscribeTranscript = null;
        if (restored == null) {
            JournalEntry live = store.getById(entryId);
            if (live != null) restored = live.body;
        }
        if (restored != null) {
            transcriptInput.setText(restored);
            lastPersistedTranscript = restored;
            updateTranscriptDisplay();
        }
    }

    private void reloadEntry() {
        reloadEntry(null);
    }

    private void reloadEntry(@Nullable String preservedUnsavedSummary) {
        entry = store.getById(entryId);
        if (entry == null) {
            finish();
            return;
        }
        titleView.setText(entry.title.isEmpty() ? getString(R.string.recording_detail_title) : entry.title);
        lastPersistedTranscript = entry.body;
        lastPersistedSummary = entry.summary;
        transcriptInput.setText(entry.body);
        if (preservedUnsavedSummary != null) {
            summaryInput.setText(preservedUnsavedSummary);
            editingSummary = true;
        } else {
            summaryInput.setText(entry.summary);
            editingSummary = entry.summary.trim().isEmpty();
        }
        editingTranscript = entry.body.trim().isEmpty() && activeJobId == null && transcribeHandle == null;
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
        File audioFile = entry == null ? null : store.audioFileFor(entry);
        return audioFile != null && audioFile.exists() && audioFile.length() > 0L;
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
            String renderedText = summaryForStructuredPreview(text);
            VoxFlowMarkdown.render(markwon, summaryPreview, renderedText, updated -> {
                // Only fires when preview contains checkboxes (e.g., unstructured checklist-only summary).
                summaryInput.setText(updated);
                long dur = entry == null ? 0L : entry.durationMs;
                List<RecordingTasks.TaskItem> syncedTasks =
                        RecordingTasks.parseFromMarkdown(updated, dur, null);
                String encodedTasks = syncedTasks.isEmpty()
                        ? (entry == null ? "" : entry.tasksJson)
                        : RecordingTasks.encode(syncedTasks);
                if (store.updateSummaryWithTasks(entryId, updated, null, encodedTasks)) {
                    lastPersistedSummary = updated;
                    entry = store.getById(entryId);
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
        String needle = activeSearchQuery.toLowerCase(java.util.Locale.ROOT);
        int trMatches = 0;
        if (!editingTranscript && !parsedTurns.isEmpty() && !transcriptCards.isEmpty()) {
            for (int i = 0; i < parsedTurns.size(); i++) {
                TranscriptTurns.Turn t = parsedTurns.get(i);
                String timeHay = t.timestampLabel == null ? "" : t.timestampLabel.toLowerCase(java.util.Locale.ROOT);
                if (!timeHay.isEmpty() && timeHay.contains(needle)) {
                    searchHits.add(new RecordingSearchHit(TAB_TEXT, i, -1));
                    trMatches++;
                }
                String speakerHay = t.speakerName == null ? "" : t.speakerName.toLowerCase(java.util.Locale.ROOT);
                int spIdx = 0;
                while ((spIdx = speakerHay.indexOf(needle, spIdx)) >= 0) {
                    searchHits.add(new RecordingSearchHit(TAB_TEXT, i, -1));
                    trMatches++;
                    spIdx += needle.length();
                }
                String bodyHay = t.text == null ? "" : t.text.toLowerCase(java.util.Locale.ROOT);
                int idx = 0;
                while ((idx = bodyHay.indexOf(needle, idx)) >= 0) {
                    searchHits.add(new RecordingSearchHit(TAB_TEXT, i, idx));
                    trMatches++;
                    idx += needle.length();
                }
            }
        } else {
            String trText = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString();
            String hay = trText.toLowerCase(java.util.Locale.ROOT);
            int idx = 0;
            while ((idx = hay.indexOf(needle, idx)) >= 0) {
                searchHits.add(new RecordingSearchHit(TAB_TEXT, -1, idx));
                trMatches++;
                idx += needle.length();
            }
        }

        String rawSumText = summaryInput.getText() == null ? "" : summaryInput.getText().toString();
        String visibleSumText = (!editingSummary && summaryPreview != null && summaryPreview.getVisibility() == View.VISIBLE)
                ? (summaryPreview.getText() == null ? "" : summaryPreview.getText().toString())
                : rawSumText;
        String sumHay = visibleSumText.toLowerCase(java.util.Locale.ROOT);
        int sumMatches = 0;
        int sIdx = 0;
        while ((sIdx = sumHay.indexOf(needle, sIdx)) >= 0) {
            searchHits.add(new RecordingSearchHit(TAB_SUMMARY, -1, sIdx));
            sumMatches++;
            sIdx += needle.length();
        }

        List<RecordingTasks.TaskItem> tasks = resolveEffectiveTasks(entry, rawSumText);
        int taskMatches = 0;
        for (int i = 0; i < tasks.size(); i++) {
            RecordingTasks.TaskItem taskItem = tasks.get(i);
            String display = taskItem.timeMs >= 0
                    ? cleanTaskText(taskItem.text) : taskItem.text;
            String hay = display.toLowerCase(java.util.Locale.ROOT);
            int tIdx = 0;
            boolean matchedTask = false;
            while ((tIdx = hay.indexOf(needle, tIdx)) >= 0) {
                searchHits.add(new RecordingSearchHit(TAB_TASKS, i, tIdx));
                taskMatches++;
                matchedTask = true;
                tIdx += needle.length();
            }
            if (!matchedTask && taskItem.timeMs >= 0) {
                String timeText = RecorderMark.formatTime(taskItem.timeMs).toLowerCase(java.util.Locale.ROOT);
                if (timeText.contains(needle)) {
                    searchHits.add(new RecordingSearchHit(TAB_TASKS, i, 0));
                    taskMatches++;
                }
            }
        }

        if (activeSearchHitIndex >= searchHits.size()) activeSearchHitIndex = 0;
        recordingSearchCountsView.setVisibility(View.VISIBLE);
        String counts = getString(R.string.recording_search_counts, trMatches, sumMatches, taskMatches);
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
        RecordingSearchHit hit = searchHits.get(index);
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

    private List<RecordingTasks.TaskItem> resolveEffectiveTasks(JournalEntry cur, String liveSummary) {
        List<RecordingTasks.TaskItem> structured = RecordingTasks.decode(cur == null ? "" : cur.tasksJson);
        if (!structured.isEmpty()) return structured;
        if (liveSummary == null || liveSummary.trim().isEmpty()) return Collections.emptyList();
        long dur = cur == null ? 0L : cur.durationMs;
        return RecordingTasks.parseFromMarkdown(liveSummary, dur, null);
    }

    private void renderRecordingTasks() {
        if (recordingTasksContainer == null) return;
        String liveSummary = summaryInput.getText() == null
                ? (entry == null ? "" : entry.summary)
                : summaryInput.getText().toString();
        List<RecordingTasks.TaskItem> tasks = resolveEffectiveTasks(entry, liveSummary);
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
                        List<RecordingTasks.TaskItem> updated = RecordingTasks.toggleById(allTasks, item.id);
                        String encoded = RecordingTasks.encode(updated);
                        String currentSummary = summaryInput.getText() == null
                                ? (entry == null ? "" : entry.summary)
                                : summaryInput.getText().toString();
                        String syncedSummary = RecordingTasks.syncCheckmarksIntoMarkdown(currentSummary, updated);
                        if (store.updateSummaryWithTasks(entryId, syncedSummary, null, encoded)) {
                            summaryInput.setText(syncedSummary);
                            lastPersistedSummary = syncedSummary;
                            entry = store.getById(entryId);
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
        if (activeJobId != null || transcribeHandle != null) return;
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
        boolean jobRunning = activeJobId != null || transcribeHandle != null;
        transcriptInput.setEnabled(!jobRunning);
        if (jobRunning) {
            editingTranscript = false;
        } else if (!hasText) {
            editingTranscript = true;
        }

        List<SpeakerMatcher.RecordingSpeaker> recordingSpeakers =
                SpeakerMatcher.decodeRecordingSpeakers(entry == null ? "" : entry.speakersJson);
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
        if (entry != null) {
            for (RecorderMark m : RecorderMark.decodeList(entry.marksJson)) {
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
        if (entry == null) return;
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
                entry,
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
        if (entry == null || newSpeakerName == null || newSpeakerName.trim().isEmpty()) return;
        String cleanName = newSpeakerName.trim();
        boolean isGenericTarget = SpeakerMatcher.isGenericSpeakerName(cleanName);
        boolean effectiveRemember = rememberVoice && !isGenericTarget;
        String currentTranscript = transcriptInput.getText() == null
                ? "" : transcriptInput.getText().toString();
        String oldName = turn.hasSpeaker() ? turn.speakerName : "";
        boolean canRenameAll = applyToAllOfOldSpeaker && !oldName.isEmpty();

        String updatedTranscript = canRenameAll
                ? SpeakerMatcher.renameSpeakerInTranscript(currentTranscript, oldName, cleanName)
                : TranscriptTurns.replaceTurnSpeaker(currentTranscript, turn.index, cleanName);
        if (updatedTranscript.equals(currentTranscript)) return;

        transcriptInput.setText(updatedTranscript);
        lastPersistedTranscript = updatedTranscript;
        store.updateRecordingTranscript(entryId, null, updatedTranscript, null);

        List<SpeakerMatcher.RecordingSpeaker> speakers =
                SpeakerMatcher.decodeRecordingSpeakers(entry.speakersJson);
        String normOld = TranscriptTurns.normalizeSpeakerKey(oldName);
        String normNew = TranscriptTurns.normalizeSpeakerKey(cleanName);
        boolean needAsyncSliceEmbedding = false;
        long targetProfileId = matchedProfileId;

        if (canRenameAll) {
            SpeakerMatcher.RecordingSpeaker oldSpk = null;
            SpeakerMatcher.RecordingSpeaker existingTargetSpk = null;
            for (SpeakerMatcher.RecordingSpeaker s : speakers) {
                if (s == null) continue;
                String k = TranscriptTurns.normalizeSpeakerKey(s.name);
                if (k.equals(normOld)) oldSpk = s;
                if (k.equals(normNew)) existingTargetSpk = s;
            }
            if (oldSpk != null) {
                float[] embToSave = oldSpk.embedding;
                if (existingTargetSpk != null && existingTargetSpk != oldSpk) {
                    // Merging old speaker cluster into an existing recording speaker
                    if (targetProfileId <= 0L && existingTargetSpk.matchedProfileId > 0L) {
                        targetProfileId = existingTargetSpk.matchedProfileId;
                    }
                    if (effectiveRemember && embToSave.length > 0) {
                        long savedId = store.upsertSpeakerProfile(targetProfileId, cleanName, embToSave);
                        if (savedId > 0L) existingTargetSpk.matchedProfileId = savedId;
                    }
                    speakers.remove(oldSpk);
                } else {
                    oldSpk.name = cleanName;
                    oldSpk.confirmed = !isGenericTarget;
                    oldSpk.autoMatched = false;
                    if (isGenericTarget) {
                        oldSpk.matchedProfileId = -1L;
                        oldSpk.suggestedName = "";
                        oldSpk.matchConfidence = 0f;
                    }
                    if (targetProfileId <= 0L && cleanName.equalsIgnoreCase(oldSpk.suggestedName)) {
                        targetProfileId = oldSpk.matchedProfileId;
                    }
                    if (effectiveRemember) {
                        if (embToSave.length > 0) {
                            long savedId = store.upsertSpeakerProfile(targetProfileId, cleanName, embToSave);
                            if (savedId > 0L) oldSpk.matchedProfileId = savedId;
                        } else {
                            needAsyncSliceEmbedding = true;
                        }
                    } else if (targetProfileId > 0L) {
                        oldSpk.matchedProfileId = targetProfileId;
                    }
                }
            } else {
                SpeakerMatcher.RecordingSpeaker added =
                        new SpeakerMatcher.RecordingSpeaker(speakers.size(), cleanName, new float[0]);
                added.confirmed = !isGenericTarget;
                if (targetProfileId > 0L) added.matchedProfileId = targetProfileId;
                speakers.add(added);
                if (effectiveRemember) needAsyncSliceEmbedding = true;
            }
        } else {
            SpeakerMatcher.RecordingSpeaker targetSpk = null;
            for (SpeakerMatcher.RecordingSpeaker s : speakers) {
                if (s != null && TranscriptTurns.normalizeSpeakerKey(s.name).equals(normNew)) {
                    targetSpk = s;
                    break;
                }
            }
            if (targetSpk == null) {
                SpeakerMatcher.RecordingSpeaker added =
                        new SpeakerMatcher.RecordingSpeaker(speakers.size(), cleanName, new float[0]);
                added.confirmed = !isGenericTarget;
                if (targetProfileId > 0L) added.matchedProfileId = targetProfileId;
                speakers.add(added);
            } else {
                if (!isGenericTarget) {
                    targetSpk.confirmed = true;
                }
                if (targetProfileId > 0L && targetSpk.matchedProfileId <= 0L) {
                    targetSpk.matchedProfileId = targetProfileId;
                }
            }
            if (effectiveRemember) {
                needAsyncSliceEmbedding = true;
            }
        }

        store.updateRecordingSpeakers(entryId, SpeakerMatcher.encodeRecordingSpeakers(speakers));
        entry = store.getById(entryId);
        updateTranscriptDisplay();
        bindSpeakers();

        String tsLabel = turn.hasTimestamp() ? turn.timestampLabel : "#" + (turn.index + 1);
        String msg = canRenameAll
                ? getString(R.string.diar_reassign_all_done, oldName, cleanName)
                : getString(R.string.diar_reassign_done, tsLabel, cleanName);
        Snackbar.make(titleView, msg, Snackbar.LENGTH_SHORT).show();

        if (needAsyncSliceEmbedding && turn.hasTimestamp() && hasAudioFile()
                && DiarizationModels.isInstalled(this)) {
            extractAndSaveSliceVoiceprint(entryId, cleanName, targetProfileId, turn.startMs, turn.endMs);
        }
    }

    private void extractAndSaveSliceVoiceprint(
            long targetEntryId, String speakerName, long profileIdHint, long startMs, long endMs) {
        if (entry == null) return;
        File audioFile = store.audioFileFor(entry);
        if (audioFile == null || !audioFile.exists()) return;
        AudioTranscriber.extractSpeakerEmbeddingAsync(this, audioFile, startMs, endMs, embedding -> {
            if (isFinishing() || deleted || embedding == null || embedding.length == 0) return;
            long savedProfileId = store.upsertSpeakerProfile(profileIdHint, speakerName, embedding);
            JournalEntry latest = store.getById(targetEntryId);
            if (latest == null) return;
            List<SpeakerMatcher.RecordingSpeaker> list =
                    SpeakerMatcher.decodeRecordingSpeakers(latest.speakersJson);
            String key = TranscriptTurns.normalizeSpeakerKey(speakerName);
            boolean updatedAny = false;
            for (int i = 0; i < list.size(); i++) {
                SpeakerMatcher.RecordingSpeaker s = list.get(i);
                if (s != null && TranscriptTurns.normalizeSpeakerKey(s.name).equals(key)) {
                    SpeakerMatcher.RecordingSpeaker enriched = new SpeakerMatcher.RecordingSpeaker(
                            s.index, s.name, s.embedding.length > 0 ? s.embedding : embedding);
                    enriched.confirmed = true;
                    enriched.matchedProfileId = savedProfileId > 0L ? savedProfileId : s.matchedProfileId;
                    enriched.suggestedName = s.suggestedName;
                    enriched.matchConfidence = s.matchConfidence;
                    list.set(i, enriched);
                    updatedAny = true;
                    break;
                }
            }
            if (updatedAny) {
                store.updateRecordingSpeakers(targetEntryId, SpeakerMatcher.encodeRecordingSpeakers(list));
                entry = store.getById(targetEntryId);
                bindSpeakers();
            }
            Snackbar.make(titleView,
                    getString(R.string.diar_reassign_voice_learned, speakerName),
                    Snackbar.LENGTH_SHORT).show();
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

    @SuppressWarnings("deprecation")
    private void setupEdgeToEdgeInsets() {
        View root = findViewById(R.id.recording_detail_root);
        View topBar = findViewById(R.id.recording_detail_top_bar);
        View coordinator = findViewById(R.id.recording_detail_coordinator);
        if (root == null || topBar == null) return;
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(android.graphics.Color.TRANSPARENT);
        getWindow().setNavigationBarColor(android.graphics.Color.TRANSPARENT);
        SystemBarsHelper.syncSystemBarIcons(this);

        final int rootBaseLeft = root.getPaddingLeft();
        final int rootBaseRight = root.getPaddingRight();
        final int topBaseTop = topBar.getPaddingTop();
        final int dockBaseBottom = playerCard != null ? playerCard.getPaddingBottom() : 0;
        final int coordBaseBottom = coordinator != null ? coordinator.getPaddingBottom() : 0;

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets topCutout = insets.getInsets(
                    WindowInsetsCompat.Type.statusBars() | WindowInsetsCompat.Type.displayCutout());
            Insets sysBars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            Insets navBars = insets.getInsets(WindowInsetsCompat.Type.navigationBars());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());

            v.setPadding(
                    rootBaseLeft + sysBars.left,
                    v.getPaddingTop(),
                    rootBaseRight + sysBars.right,
                    v.getPaddingBottom());
            topBar.setPadding(
                    topBar.getPaddingLeft(),
                    topBaseTop + topCutout.top,
                    topBar.getPaddingRight(),
                    topBar.getPaddingBottom());

            int bottomInset = Math.max(navBars.bottom, ime.bottom);
            boolean dockVisible = playerCard != null && playerCard.getVisibility() == View.VISIBLE;
            if (playerCard != null) {
                playerCard.setPadding(
                        playerCard.getPaddingLeft(),
                        playerCard.getPaddingTop(),
                        playerCard.getPaddingRight(),
                        dockBaseBottom + (dockVisible ? bottomInset : 0));
            }
            if (coordinator != null) {
                coordinator.setPadding(
                        coordinator.getPaddingLeft(),
                        coordinator.getPaddingTop(),
                        coordinator.getPaddingRight(),
                        coordBaseBottom + (dockVisible ? 0 : bottomInset));
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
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
        String curSummary = summaryInput != null && summaryInput.getText() != null
                ? summaryInput.getText().toString().trim() : "";
        if (!curSummary.isEmpty() && aiTask == null) {
            menu.getMenu().add(0, ID_UPDATE_SUMMARY, 2, R.string.ai_btn_regenerate);
        }
        if (hasAudioFile() && activeJobId == null && transcribeHandle == null) {
            menu.getMenu().add(0, ID_RETRANSCRIBE, 3,
                    entry != null && entry.body.trim().isEmpty()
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
            boolean showInline = hasSummary && aiTask == null && !isNarrowOrLargeFont();
            summaryRegenerateCompact.setVisibility(showInline ? View.VISIBLE : View.GONE);
        }
    }

    private void updateAiSetupBanner() {
        if (aiSetupCard == null) return;
        boolean configured = PostProcessingSettings.isConfigured(this);
        boolean hasSummary = summaryInput != null && summaryInput.getText() != null
                && !summaryInput.getText().toString().trim().isEmpty();
        aiSetupCard.setVisibility((configured || hasSummary) ? View.GONE : View.VISIBLE);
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
        customChip.setTextColor(customSelected ? selectedFg : muted);
        customChip.setClickable(true);
        customChip.setFocusable(true);
        customChip.setOnClickListener(v -> promptCustomAiInstruction());
        templateChipsContainer.addView(customChip);
    }

    private String summaryForStructuredPreview(String raw) {
        if (raw == null || raw.trim().isEmpty()) return "";
        long dur = entry == null ? 0L : entry.durationMs;
        List<RecordingTasks.TaskItem> tasks = RecordingTasks.parseFromMarkdown(raw, dur, null);
        if (tasks.isEmpty()) return raw;
        String stripped = stripChecklistFromSummary(raw).trim();
        // Preserve unstructured or checklist-only summaries (e.g. only headings left) without losing text.
        return hasNonHeadingContent(stripped) ? stripped : raw;
    }

    private static boolean hasNonHeadingContent(String text) {
        if (text == null || text.isEmpty()) return false;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
                return true;
            }
        }
        return false;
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
        if (!persistEditsIfChanged()) {
            Snackbar.make(summaryInput, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
            return;
        }
        entry = store.getById(entryId);
        if (entry == null) return;

        // One-time disclosure & consent for recordings per server host+model
        // (separate from note consent; cleared on server/model change or consent reset).
        final String consentedRecipient = PostProcessingSettings.recipientKey(this);
        final long currentRevocationEpoch = PostProcessingSettings.getGlobalRevocationEpoch(this);
        List<RecorderMark> marks = entry == null ? new ArrayList<>() : RecorderMark.decodeList(entry.marksJson);
        String promptTemplate = JournalAiTemplates.buildPromptTemplate(instruction, marks);
        final PostProcessor.Config consentedConfig = PostProcessor.Config.forJournalAnalysis(this, promptTemplate);
        if (PostProcessingSettings.isRecordingAiDestinationConfirmedFor(this, consentedRecipient)) {
            executeAiSummaryConfirmed(templateLabel, sourceText, consentedRecipient, consentedConfig);
            return;
        }
        String host = PostProcessingSettings.displayHost(this);
        String model = PostProcessingSettings.getModel(this);
        int glossaryCount = VariantStore.glossaryCount(this);
        StringBuilder disclosure = new StringBuilder();
        disclosure.append(host).append(" · ").append(model).append("\n\n");
        disclosure.append(glossaryCount > 0
                ? getString(R.string.recording_ai_disclosure_glossary, glossaryCount)
                : getString(R.string.recording_ai_disclosure));
        if (!marks.isEmpty()) {
            disclosure.append(" (+").append(marks.size()).append(" ").append(getString(R.string.recorder_marks_header, marks.size())).append(")");
        }
        disclosure.append("\n\n").append(getString(R.string.consent_remembered_hint));

        new MaterialAlertDialogBuilder(this)
                .setTitle(templateLabel)
                .setMessage(disclosure.toString())
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.note_ai_send_btn, (d, w) -> {
                    if (!consentedRecipient.equals(PostProcessingSettings.recipientKey(this))
                            || currentRevocationEpoch != PostProcessingSettings.getGlobalRevocationEpoch(this)) {
                        Snackbar.make(summaryInput, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                        return;
                    }
                    PostProcessingSettings.confirmRecordingAiDestinationFor(this, consentedRecipient);
                    executeAiSummaryConfirmed(templateLabel, sourceText, consentedRecipient, consentedConfig);
                })
                .show();
    }

    private void executeAiSummaryConfirmed(String templateLabel, String sourceText,
                                           String expectedRecipient, PostProcessor.Config config) {
        if (aiTask != null || entry == null) return;
        if (!expectedRecipient.equals(PostProcessingSettings.recipientKey(this))) {
            Snackbar.make(summaryInput, R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
            return;
        }
        final int expectedRevision = entry.revision;
        final long reqId = ++aiRequestSeq;
        final String priorSummary = summaryInput.getText() == null
                ? "" : summaryInput.getText().toString().trim();

        aiProgressCard.setVisibility(View.VISIBLE);
        aiWaveform.setWaveState(WaveformView.WaveState.POST_PROCESSING);
        aiRunButton.setEnabled(false);
        if (summaryRegenerateCompact != null) summaryRegenerateCompact.setVisibility(View.GONE);

        aiTask = PostProcessor.run(sourceText, config, true, (resultText, error) -> {
            aiTask = null;
            if (isFinishing() || isDestroyed() || deleted || reqId != aiRequestSeq) return;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            aiRunButton.setEnabled(true);
            updateAiRunButtonLabel();

            // Drop stale responses if entry was deleted or recipient changed in flight.
            JournalEntry live = store.getById(entryId);
            if (live == null || live.isDeleted()
                    || !expectedRecipient.equals(PostProcessingSettings.recipientKey(this))) {
                return;
            }

            if (error != null) {
                String friendly = PostProcessingFailure.describe(this, error, config.timeoutMs);
                Snackbar.make(summaryInput,
                        getString(R.string.ai_error_prefix, friendly),
                        Snackbar.LENGTH_LONG).show();
                return;
            }
            String cleaned = resultText == null ? "" : resultText.trim();
            String liveEditorSummary = summaryInput.getText() == null
                    ? "" : summaryInput.getText().toString().trim();
            boolean changedDuringWait = (live.revision != expectedRevision)
                    || !liveEditorSummary.equals(priorSummary)
                    || !live.body.trim().equals(sourceText.trim());
            if (changedDuringWait) {
                String currentShown = !liveEditorSummary.isEmpty() ? liveEditorSummary : live.summary.trim();
                String conflictMsg = getString(R.string.note_conflict_title) + "\n\n"
                        + getString(R.string.note_conflict_now_label) + ":\n"
                        + (currentShown.length() > 260 ? currentShown.substring(0, 260) + "…" : currentShown)
                        + "\n\n" + templateLabel + ":\n"
                        + (cleaned.length() > 360 ? cleaned.substring(0, 360) + "…" : cleaned);
                new MaterialAlertDialogBuilder(this)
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
                return;
            }
            if (!priorSummary.isEmpty() && !priorSummary.equals(cleaned)) {
                String previewMsg = getString(R.string.note_conflict_sent_label) + ":\n"
                        + (priorSummary.length() > 260 ? priorSummary.substring(0, 260) + "…" : priorSummary)
                        + "\n\n" + templateLabel + ":\n"
                        + (cleaned.length() > 360 ? cleaned.substring(0, 360) + "…" : cleaned);
                new MaterialAlertDialogBuilder(this)
                        .setTitle(templateLabel)
                        .setMessage(previewMsg)
                        .setNegativeButton(R.string.variant_cancel, null)
                        .setPositiveButton(R.string.note_save, (d, w) ->
                                applyAiSummaryResult(cleaned, templateLabel, expectedRevision))
                        .show();
            } else {
                applyAiSummaryResult(cleaned, templateLabel, expectedRevision);
            }
        });
    }

    private void applyAiSummaryResult(String cleaned, String templateLabel, int expectedRevision) {
        JournalEntry live = store.getById(entryId);
        if (live == null || live.isDeleted()) return;
        List<RecordingTasks.TaskItem> existingTasks = RecordingTasks.decode(live.tasksJson);
        List<RecordingTasks.TaskItem> parsedTasks =
                RecordingTasks.parseFromMarkdown(cleaned, live.durationMs, existingTasks);
        String tasksJson = parsedTasks.isEmpty() ? live.tasksJson : RecordingTasks.encode(parsedTasks);
        String syncedSummary = parsedTasks.isEmpty()
                ? cleaned
                : RecordingTasks.syncCheckmarksIntoMarkdown(cleaned, parsedTasks);

        boolean ok = expectedRevision > 0
                ? store.updateSummaryWithTasksIfRevisionMatches(entryId, expectedRevision, syncedSummary, templateLabel, tasksJson)
                : store.updateSummaryWithTasks(entryId, syncedSummary, templateLabel, tasksJson);
        if (!ok) {
            Snackbar.make(titleView, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
            return;
        }
        summaryInput.setText(syncedSummary);
        lastPersistedSummary = syncedSummary;
        entry = store.getById(entryId);
        editingSummary = syncedSummary.isEmpty();
        updateSummaryDisplay();
        updateSummaryMeta();
        Snackbar.make(titleView, R.string.ai_summary_ready, Snackbar.LENGTH_SHORT).show();
    }

    private void cancelAiAnalysis() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            aiRunButton.setEnabled(true);
            updateAiRunButtonLabel();
        }
    }

    private void bindAudioSection() {
        File audioFile = store.audioFileFor(entry);
        boolean available = audioFile != null && audioFile.exists() && audioFile.length() > 0L;
        if (available) {
            audioMetaRow.setVisibility(View.VISIBLE);
            playerCard.setVisibility(View.VISIBLE);
            audioRemovedBanner.setVisibility(View.GONE);
            String sizeText = RecorderMark.formatBytes(audioFile.length());
            playerMetaView.setText(entry.modelName.isEmpty()
                    ? getString(R.string.journal_audio_meta, sizeText)
                    : getString(R.string.journal_audio_meta_model, sizeText, entry.modelName));
            timelineView.setDurationMs(Math.max(1L, entry.durationMs));
            timelineView.setProgressMs(0L);
            playback.resetPosition();
            playerTimeView.setText("00:00 / " + RecorderMark.formatTime(entry.durationMs));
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
            chip.setOnClickListener(v -> showRenameSpeakerDialog(speakers, spkPos));
            speakersChips.addView(chip);
        }
    }

    private void showRenameSpeakerDialog(List<SpeakerMatcher.RecordingSpeaker> speakers, int pos) {
        RecordingSpeakerRenameDialog.show(
                this,
                titleView,
                store,
                entry,
                speakers,
                parsedTurns,
                pos,
                new RecordingSpeakerRenameDialog.Callbacks() {
                    @Override
                    public String getCurrentTranscript() {
                        return transcriptInput.getText() == null
                                ? "" : transcriptInput.getText().toString();
                    }

                    @Override
                    public void onSpeakerRenamed(String updatedTranscript,
                                                 List<SpeakerMatcher.RecordingSpeaker> updatedSpeakers) {
                        transcriptInput.setText(updatedTranscript);
                        lastPersistedTranscript = updatedTranscript;
                        store.updateRecordingTranscript(entryId, null, updatedTranscript, null);
                        store.updateRecordingSpeakers(entryId, SpeakerMatcher.encodeRecordingSpeakers(updatedSpeakers));
                        entry = store.getById(entryId);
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
        if (entry == null || pos < 0 || pos >= speakers.size()) return;
        SpeakerMatcher.RecordingSpeaker spk = speakers.get(pos);
        String oldName = spk.name;
        String genericLabel = SpeakerMatcher.nextAvailableGenericName(
                speakers, parsedTurns, getString(R.string.diar_speaker_default), spk.index);

        spk.name = genericLabel;
        spk.confirmed = false;
        spk.autoMatched = false;
        spk.matchedProfileId = -1L;
        spk.suggestedName = "";
        spk.matchConfidence = 0f;

        String currentTranscript = transcriptInput.getText() == null
                ? "" : transcriptInput.getText().toString();
        String updatedTranscript = SpeakerMatcher.renameSpeakerInTranscript(
                currentTranscript, oldName, genericLabel);
        transcriptInput.setText(updatedTranscript);
        lastPersistedTranscript = updatedTranscript;
        store.updateRecordingTranscript(entryId, null, updatedTranscript, null);
        store.updateRecordingSpeakers(entryId, SpeakerMatcher.encodeRecordingSpeakers(speakers));
        entry = store.getById(entryId);
        updateTranscriptDisplay();
        bindSpeakers();
        Snackbar.make(titleView,
                getString(R.string.diar_speaker_reset_done, oldName, genericLabel),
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
        if (AudioImporter.isImportedFile(audioFile)
                && AudioImporter.isOverTranscribeLimit(entry.durationMs, audioFile.length())) {
            Snackbar.make(titleView, R.string.recorder_import_limit_note, Snackbar.LENGTH_LONG).show();
            return;
        }
        String currentText = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString().trim();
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
        persistEditsIfChanged();
        preRetranscribeTranscript = transcriptInput.getText() == null
                ? lastPersistedTranscript : transcriptInput.getText().toString();
        activeJobId = VoxFlowJobQueue.enqueueTranscription(this, entryId, model, "");
        syncActiveJobUi();
    }

    private void cancelTranscription() {
        if (activeJobId != null) {
            VoxFlowJobQueue.cancelJob(this, activeJobId);
        } else {
            VoxFlowJobQueue.cancelJobsForEntry(this, entryId);
        }
        if (transcribeHandle != null) {
            transcribeHandle.cancel();
            transcribeHandle = null;
        }
    }

    private void confirmDeleteAudioOnly() {
        if (entry == null) return;
        File audioFile = store.audioFileFor(entry);
        String sizeText = RecorderMark.formatBytes(audioFile == null ? entry.audioSizeBytes : audioFile.length());
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.recording_detail_delete_audio_title)
                .setMessage(getString(R.string.recording_detail_delete_audio_body, sizeText)
                        + "\n\n" + getString(R.string.recorder_delete_audio_irreversible))
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    cancelTranscription();
                    releasePlayer();
                    persistEditsIfChanged();
                    store.deleteAudioOnly(entryId);
                    entry = store.getById(entryId);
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
                    deleted = true;
                    Snackbar snackbar = Snackbar.make(titleView, R.string.undo_deleted_recording,
                            (int) Math.min(Integer.MAX_VALUE, timeoutMs));
                    snackbar.setAction(R.string.undo_delete_action, v -> {
                        if (DeletionFinalizer.undoDelete(this, entryId)) {
                            deleted = false;
                            reloadEntry();
                            Snackbar.make(titleView, R.string.undo_restored, Snackbar.LENGTH_SHORT).show();
                        }
                    });
                    snackbar.addCallback(new Snackbar.Callback() {
                        @Override
                        public void onDismissed(Snackbar transientBottomBar, int event) {
                            if (deleted && !isFinishing() && !isDestroyed()) {
                                finish();
                            }
                        }
                    });
                    snackbar.show();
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
        String body;
        if (activeTab == TAB_SUMMARY) {
            body = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
        } else if (activeTab == TAB_TASKS) {
            String liveSum = summaryInput.getText() == null ? "" : summaryInput.getText().toString();
            body = formatTasksAsMarkdown(resolveEffectiveTasks(entry, liveSum), true);
        } else {
            body = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString().trim();
        }
        if (body.isEmpty()) return title;
        if (title.isEmpty()) return body;
        return title + "\n\n" + body;
    }

    static String cleanTaskText(String text) {
        if (text == null) return "";
        return text.replaceAll("\\s*\\[\\d{1,2}:\\d{2}(?::\\d{2})?]\\s*", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    static String formatTasksAsMarkdown(List<RecordingTasks.TaskItem> tasks, boolean includeTimecodes) {
        StringBuilder sb = new StringBuilder();
        if (tasks == null) return "";
        for (RecordingTasks.TaskItem t : tasks) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(t.done ? "- [x]" : "- [ ]");
            String cleaned = cleanTaskText(t.text);
            if (includeTimecodes && t.timeMs >= 0) {
                sb.append(" [").append(RecorderMark.formatTime(t.timeMs)).append(']');
            }
            if (!cleaned.isEmpty()) {
                sb.append(' ').append(cleaned);
            }
        }
        return sb.toString();
    }

    /**
     * Removes Markdown checklist items outside fenced code blocks (and an empty
     * "## Задачи" / "## Tasks" heading) from a summary so selective export neither
     * leaks tasks when unchecked nor duplicates them alongside the Tasks section.
     */
    static String stripChecklistFromSummary(String summary) {
        return RecordingExportDialog.stripChecklistFromSummary(summary);
    }

    /**
     * Strips leading "[MM:SS]" / "[H:MM:SS]" timestamps and explicit speaker prefixes
     * ("**Анна:** ", "**Анна**: ", or "[00:18] Борис: ") without touching bold emphasis
     * (e.g. "**Не** переносить") or ordinary prose containing a colon ("Сумма: 500 рублей").
     */
    static String stripMarksAndSpeakers(String transcript) {
        return RecordingExportDialog.stripMarksAndSpeakers(transcript);
    }

    private String composeSelectiveExport(boolean includeText, boolean includeSummary,
                                          boolean includeTasks, boolean includeMarks) {
        StringBuilder sb = new StringBuilder();
        String title = titleView.getText() == null ? "" : titleView.getText().toString().trim();
        if (!title.isEmpty()) {
            sb.append("# ").append(title).append("\n\n");
        }
        String rawSum = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
        if (includeSummary) {
            String sum = stripChecklistFromSummary(rawSum);
            if (!sum.isEmpty()) {
                sb.append("## ").append(getString(R.string.recording_tab_summary)).append("\n\n")
                        .append(sum).append("\n\n");
            }
        }
        if (includeTasks) {
            List<RecordingTasks.TaskItem> tasks = resolveEffectiveTasks(entry, rawSum);
            if (!tasks.isEmpty()) {
                sb.append("## ").append(getString(R.string.recording_tab_tasks)).append("\n\n")
                        .append(formatTasksAsMarkdown(tasks, includeMarks)).append("\n\n");
            }
        }
        if (includeMarks && entry != null) {
            List<RecorderMark> marks = RecorderMark.decodeList(entry.marksJson);
            if (!marks.isEmpty()) {
                sb.append("## ").append(getString(R.string.recording_export_part_marks)).append("\n\n");
                for (RecorderMark m : marks) {
                    sb.append("- [").append(RecorderMark.formatTime(m.timeMs)).append("]");
                    if (m.label != null && !m.label.trim().isEmpty()) {
                        sb.append(' ').append(m.label.trim());
                    }
                    sb.append('\n');
                }
                sb.append('\n');
            }
        }
        if (includeText) {
            String tr = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString().trim();
            if (!tr.isEmpty()) {
                if (!includeMarks) {
                    tr = stripMarksAndSpeakers(tr);
                }
                sb.append("## ").append(getString(R.string.recording_tab_text)).append("\n\n")
                        .append(tr.trim()).append('\n');
            }
        }
        return sb.toString().trim();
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
        JournalEntry latest = store.getById(entryId);
        JournalEntry current = latest != null ? latest : entry;
        File audioFile = current == null ? null : store.audioFileFor(current);
        String rawTr = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString().trim();
        String rawSum = summaryInput.getText() == null ? "" : summaryInput.getText().toString().trim();
        List<RecordingTasks.TaskItem> tasks = resolveEffectiveTasks(current, rawSum);
        RecordingExportDialog.show(
                this, current, audioFile, rawTr, rawSum, tasks,
                this::composeSelectiveExport, titleView);
    }

    private String syncTasksJsonForSummary(String summaryText) {
        long dur = entry == null ? 0L : entry.durationMs;
        List<RecordingTasks.TaskItem> parsed = RecordingTasks.parseFromMarkdown(summaryText, dur, null);
        if (!parsed.isEmpty()) {
            return RecordingTasks.encode(parsed);
        }
        // Distinguish explicit deletion of checklist items that previously existed in the summary
        // from manual edits of a summary that never contained checklist items (where prior tasksJson is preserved).
        List<RecordingTasks.TaskItem> prevParsed =
                RecordingTasks.parseFromMarkdown(lastPersistedSummary, dur, null);
        if (!prevParsed.isEmpty()) {
            return "[]";
        }
        return entry == null ? "" : entry.tasksJson;
    }

    private boolean persistSummaryEditsOnly() {
        if (deleted || entryId <= 0) return true;
        String currentSummary = summaryInput.getText() == null ? "" : summaryInput.getText().toString();
        if (!currentSummary.equals(lastPersistedSummary)) {
            String encodedTasks = syncTasksJsonForSummary(currentSummary);
            if (!store.updateSummaryWithTasks(entryId, currentSummary, null, encodedTasks)) {
                return false;
            }
            lastPersistedSummary = currentSummary;
            entry = store.getById(entryId);
            renderRecordingTasks();
        }
        return true;
    }

    private boolean persistEditsIfChanged() {
        if (deleted || entryId <= 0) return true;
        boolean changed = false;
        if (transcribeHandle == null && activeJobId == null) {
            String currentTranscript = transcriptInput.getText() == null ? "" : transcriptInput.getText().toString();
            if (!currentTranscript.equals(lastPersistedTranscript)) {
                if (!store.updateRecordingTranscript(entryId, null, currentTranscript, null)) {
                    return false;
                }
                lastPersistedTranscript = currentTranscript;
                changed = true;
            }
        }
        String currentSummary = summaryInput.getText() == null ? "" : summaryInput.getText().toString();
        if (!currentSummary.equals(lastPersistedSummary)) {
            String encodedTasks = syncTasksJsonForSummary(currentSummary);
            if (!store.updateSummaryWithTasks(entryId, currentSummary, null, encodedTasks)) {
                return false;
            }
            lastPersistedSummary = currentSummary;
            changed = true;
        }
        if (changed) {
            entry = store.getById(entryId);
            renderRecordingTasks();
        }
        return true;
    }

    private void finishWithAutoSave() {
        if (!persistEditsIfChanged()) {
            Snackbar.make(summaryInput, R.string.note_save_failed_sqlite, Snackbar.LENGTH_LONG).show();
            return;
        }
        entry = store.getById(entryId);
        if (entry == null) return;
        finish();
    }
}
