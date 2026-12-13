package dev.voxflow.app;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.color.MaterialColors;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Unified local journal listing user notes, recordings, and explicitly saved dialogue
 * translator sessions, with background Unicode search, highlighted snippets,
 * and silent-vs-playback jump to matching recording turns.
 */
public class JournalActivity extends AppCompatActivity {
    public static final String EXTRA_MODE = "journal_mode";
    public static final String EXTRA_FOCUS_SEARCH = "focus_search";
    private static final String FILTER_ALL = "";
    private static final long SEARCH_DEBOUNCE_MS = 80L;

    private static final class MatchedRow {
        final JournalEntry entry;
        final JournalSearchMatch match;

        MatchedRow(JournalEntry entry, JournalSearchMatch match) {
            this.entry = entry;
            this.match = match;
        }
    }

    private JournalStore store;
    private MarkdownMirrorDialog mirrorDialog;
    private String fixedMode = FILTER_ALL;
    private boolean focusSearchOnOpen = false;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService searchExecutor = Executors.newSingleThreadExecutor();
    private final AtomicLong searchGeneration = new AtomicLong(0L);
    private Runnable pendingSearchRunnable;
    private TextView titleView;
    private TextView countText;
    private ImageView voicesButton;
    private ImageView mdFolderButton;
    private EditText searchInput;
    private View searchClearButton;
    private View speakerFilterRow;
    private TextView speakerFilterChip;
    private View filterScroll;
    private TextView chipAll;
    private TextView chipRecordings;
    private TextView chipNotes;
    private TextView chipDialogues;
    private LinearLayout listContainer;
    private View scrollView;
    private View emptyState;
    private TextView emptyTitle;
    private TextView emptyBody;
    private MaterialButton emptyActionButton;
    private MaterialButton recordButton;
    private MaterialButton newNoteButton;
    private MaterialButton startDialogueButton;

    private String activeFilter = FILTER_ALL;
    private String searchQuery = "";
    private long activeSpeakerProfileId = -1L;
    private String activeSpeakerName = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_journal);
        store = JournalStore.get(this);

        titleView = findViewById(R.id.txt_journal_title);
        countText = findViewById(R.id.txt_journal_count);
        voicesButton = findViewById(R.id.btn_journal_voices);
        mdFolderButton = findViewById(R.id.btn_journal_md_folder);
        voicesButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            SpeakerProfilesDialog.show(this, this::refreshHeaderIcons, (profileId, profileName) -> {
                activeSpeakerProfileId = profileId;
                activeSpeakerName = profileName == null ? "" : profileName.trim();
                if (fixedMode.isEmpty()) {
                    activeFilter = JournalEntry.KIND_RECORDING;
                    updateChips();
                }
                updateSpeakerFilterChip();
                reloadList();
            });
        });
        mirrorDialog = new MarkdownMirrorDialog(this, this::refreshHeaderIcons);
        mdFolderButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, MarkdownMirrorActivity.class));
        });
        searchInput = findViewById(R.id.input_journal_search);
        searchClearButton = findViewById(R.id.btn_journal_search_clear);
        speakerFilterRow = findViewById(R.id.journal_speaker_filter_row);
        speakerFilterChip = findViewById(R.id.txt_journal_speaker_filter);
        speakerFilterChip.setOnClickListener(v -> {
            Haptics.keyTap(v);
            activeSpeakerProfileId = -1L;
            activeSpeakerName = "";
            updateSpeakerFilterChip();
            reloadList();
        });
        filterScroll = findViewById(R.id.journal_filter_scroll);
        chipAll = findViewById(R.id.chip_filter_all);
        chipRecordings = findViewById(R.id.chip_filter_recordings);
        chipNotes = findViewById(R.id.chip_filter_notes);
        chipDialogues = findViewById(R.id.chip_filter_dialogues);
        listContainer = findViewById(R.id.journal_list_container);
        scrollView = findViewById(R.id.journal_scroll);
        emptyState = findViewById(R.id.journal_empty_state);
        emptyTitle = findViewById(R.id.txt_journal_empty_title);
        emptyBody = findViewById(R.id.txt_journal_empty_body);
        emptyActionButton = findViewById(R.id.btn_journal_empty_action);
        recordButton = findViewById(R.id.btn_journal_record);
        newNoteButton = findViewById(R.id.btn_journal_new_note);
        startDialogueButton = findViewById(R.id.btn_journal_start_dialogue);

        String requestedMode = getIntent().getStringExtra(EXTRA_MODE);
        focusSearchOnOpen = getIntent().getBooleanExtra(EXTRA_FOCUS_SEARCH, false);
        if (JournalEntry.KIND_RECORDING.equals(requestedMode)
                || JournalEntry.KIND_NOTE.equals(requestedMode)
                || JournalEntry.KIND_DIALOGUE.equals(requestedMode)) {
            fixedMode = requestedMode;
            activeFilter = requestedMode;
        }
        applyModeChrome();
        if (focusSearchOnOpen) {
            searchInput.requestFocus();
            searchInput.post(() -> {
                InputMethodManager imm = getSystemService(InputMethodManager.class);
                if (imm != null) imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT);
            });
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        recordButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, RecorderActivity.class));
        });
        newNoteButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, NoteEditorActivity.class));
        });
        startDialogueButton.setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, DialogueActivity.class));
        });

        chipAll.setOnClickListener(v -> selectFilter(FILTER_ALL));
        chipRecordings.setOnClickListener(v -> selectFilter(JournalEntry.KIND_RECORDING));
        chipNotes.setOnClickListener(v -> selectFilter(JournalEntry.KIND_NOTE));
        chipDialogues.setOnClickListener(v -> selectFilter(JournalEntry.KIND_DIALOGUE));

        searchClearButton.setOnClickListener(v -> {
            searchInput.setText("");
            searchInput.requestFocus();
        });
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                searchQuery = s == null ? "" : s.toString();
                searchClearButton.setVisibility(searchQuery.isEmpty() ? View.GONE : View.VISIBLE);
                scheduleReloadList();
            }
        });
    }

    @Override
    protected void onDestroy() {
        if (pendingSearchRunnable != null) {
            mainHandler.removeCallbacks(pendingSearchRunnable);
            pendingSearchRunnable = null;
        }
        searchExecutor.shutdownNow();
        super.onDestroy();
    }

    private void scheduleReloadList() {
        if (pendingSearchRunnable != null) {
            mainHandler.removeCallbacks(pendingSearchRunnable);
        }
        pendingSearchRunnable = this::reloadList;
        mainHandler.postDelayed(pendingSearchRunnable, SEARCH_DEBOUNCE_MS);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshHeaderIcons();
        updateChips();
        reloadList();
    }

    private void refreshHeaderIcons() {
        int muted = MaterialColors.getColor(mdFolderButton,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        if (voicesButton != null) {
            boolean showVoices = fixedMode.isEmpty() || JournalEntry.KIND_RECORDING.equals(fixedMode);
            voicesButton.setVisibility(showVoices ? View.VISIBLE : View.GONE);
            boolean diarActive = DiarizationModels.shouldDiarize(this);
            voicesButton.setImageTintList(ColorStateList.valueOf(
                    diarActive ? getColor(R.color.md_primary) : muted));
        }
        if (mdFolderButton != null) {
            boolean active = MarkdownMirror.isEnabled(this)
                    && MarkdownMirror.hasPersistedWritePermission(this)
                    && MarkdownMirror.getLastError(this).isEmpty();
            int tint = active ? getColor(R.color.md_primary)
                    : (MarkdownMirror.isEnabled(this) ? getColor(R.color.status_warn) : muted);
            mdFolderButton.setImageTintList(ColorStateList.valueOf(tint));
        }
    }

    private void applyModeChrome() {
        if (fixedMode.isEmpty()) {
            titleView.setText(focusSearchOnOpen
                    ? R.string.journal_search_title : R.string.journal_title);
            searchInput.setHint(R.string.journal_search_hint);
            filterScroll.setVisibility(View.VISIBLE);
            recordButton.setVisibility(View.VISIBLE);
            newNoteButton.setVisibility(View.VISIBLE);
            startDialogueButton.setVisibility(View.GONE);
            return;
        }
        filterScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams fullLp = new LinearLayout.LayoutParams(
                0, Math.round(48 * getResources().getDisplayMetrics().density), 1f);
        fullLp.setMarginStart(0);
        int limeBg = getColor(R.color.md_primary_container);
        int limeInk = getColor(R.color.md_on_primary_container);

        if (JournalEntry.KIND_RECORDING.equals(fixedMode)) {
            titleView.setText(R.string.journal_title_recordings);
            searchInput.setHint(R.string.journal_search_hint_recordings);
            recordButton.setVisibility(View.VISIBLE);
            recordButton.setLayoutParams(fullLp);
            newNoteButton.setVisibility(View.GONE);
            startDialogueButton.setVisibility(View.GONE);
        } else if (JournalEntry.KIND_NOTE.equals(fixedMode)) {
            titleView.setText(R.string.journal_title_notes);
            searchInput.setHint(R.string.journal_search_hint_notes);
            recordButton.setVisibility(View.GONE);
            newNoteButton.setVisibility(View.VISIBLE);
            newNoteButton.setLayoutParams(fullLp);
            newNoteButton.setText(R.string.note_editor_title_new);
            newNoteButton.setBackgroundTintList(ColorStateList.valueOf(limeBg));
            newNoteButton.setTextColor(limeInk);
            newNoteButton.setIconTint(ColorStateList.valueOf(limeInk));
            startDialogueButton.setVisibility(View.GONE);
        } else if (JournalEntry.KIND_DIALOGUE.equals(fixedMode)) {
            titleView.setText(R.string.journal_title_dialogues);
            searchInput.setHint(R.string.journal_search_hint_dialogues);
            recordButton.setVisibility(View.GONE);
            newNoteButton.setVisibility(View.GONE);
            startDialogueButton.setVisibility(View.VISIBLE);
            startDialogueButton.setLayoutParams(fullLp);
        }
    }

    private void selectFilter(String filter) {
        activeFilter = filter;
        if (!JournalEntry.KIND_RECORDING.equals(filter) && !FILTER_ALL.equals(filter)) {
            activeSpeakerProfileId = -1L;
            activeSpeakerName = "";
            updateSpeakerFilterChip();
        }
        updateChips();
        reloadList();
    }

    private void updateSpeakerFilterChip() {
        if (speakerFilterRow == null || speakerFilterChip == null) return;
        boolean hasSpeaker = activeSpeakerProfileId > 0 || !activeSpeakerName.isEmpty();
        speakerFilterRow.setVisibility(hasSpeaker ? View.VISIBLE : View.GONE);
        if (hasSpeaker) {
            speakerFilterChip.setText(getString(R.string.diar_filter_active, activeSpeakerName));
        }
    }

    private void updateChips() {
        int allCount = store.countAll();
        int recordingsCount = store.countByKind(JournalEntry.KIND_RECORDING);
        int notesCount = store.countByKind(JournalEntry.KIND_NOTE);
        int dialoguesCount = store.countByKind(JournalEntry.KIND_DIALOGUE);

        if (JournalEntry.KIND_RECORDING.equals(fixedMode)) {
            long audioBytes = store.totalAudioBytes();
            if (recordingsCount > 0) {
                String lbl = getResources().getQuantityString(
                        R.plurals.home_recordings_count, recordingsCount, recordingsCount);
                countText.setText(audioBytes > 0L
                        ? lbl + " · " + RecorderMark.formatBytes(audioBytes)
                        : lbl);
            } else {
                countText.setText("");
            }
            return;
        } else if (JournalEntry.KIND_NOTE.equals(fixedMode)) {
            countText.setText(notesCount > 0
                    ? getResources().getQuantityString(R.plurals.home_notes_count, notesCount, notesCount)
                    : "");
            return;
        } else if (JournalEntry.KIND_DIALOGUE.equals(fixedMode)) {
            countText.setText(dialoguesCount > 0
                    ? getResources().getQuantityString(R.plurals.home_journal_count, dialoguesCount, dialoguesCount)
                    : "");
            return;
        }

        chipAll.setText(allCount > 0
                ? getString(R.string.journal_filter_all) + " (" + allCount + ")"
                : getString(R.string.journal_filter_all));
        chipRecordings.setText(recordingsCount > 0
                ? getString(R.string.journal_filter_recordings) + " (" + recordingsCount + ")"
                : getString(R.string.journal_filter_recordings));
        chipNotes.setText(notesCount > 0
                ? getString(R.string.journal_filter_notes) + " (" + notesCount + ")"
                : getString(R.string.journal_filter_notes));
        chipDialogues.setText(dialoguesCount > 0
                ? getString(R.string.journal_filter_dialogues) + " (" + dialoguesCount + ")"
                : getString(R.string.journal_filter_dialogues));

        long audioBytes = store.totalAudioBytes();
        if (allCount > 0) {
            String countLabel = getResources().getQuantityString(
                    R.plurals.home_journal_count, allCount, allCount);
            countText.setText(audioBytes > 0L
                    ? countLabel + " · " + RecorderMark.formatBytes(audioBytes)
                    : countLabel);
        } else {
            countText.setText("");
        }

        styleChip(chipAll, FILTER_ALL.equals(activeFilter));
        styleChip(chipRecordings, JournalEntry.KIND_RECORDING.equals(activeFilter));
        styleChip(chipNotes, JournalEntry.KIND_NOTE.equals(activeFilter));
        styleChip(chipDialogues, JournalEntry.KIND_DIALOGUE.equals(activeFilter));
    }

    private void styleChip(TextView chip, boolean selected) {
        chip.setSelected(selected);
        chip.setBackgroundResource(selected ? R.drawable.bg_pill_lime : R.drawable.bg_filter_chip);
        int onSurfaceVariant = MaterialColors.getColor(chip,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        chip.setTextColor(selected ? getColor(R.color.md_on_primary_container) : onSurfaceVariant);
    }

    private void reloadList() {
        if (pendingSearchRunnable != null) {
            mainHandler.removeCallbacks(pendingSearchRunnable);
            pendingSearchRunnable = null;
        }
        final long gen = searchGeneration.incrementAndGet();
        final String filter = activeFilter;
        final String query = searchQuery;
        final long speakerProfileId = activeSpeakerProfileId;
        final String speakerName = activeSpeakerName;

        searchExecutor.execute(() -> {
            List<JournalEntry> entries = store.list(filter, query);
            boolean filteringSpeaker = speakerProfileId > 0 || !speakerName.isEmpty();
            if (filteringSpeaker) {
                ArrayList<JournalEntry> filtered = new ArrayList<>();
                for (JournalEntry e : entries) {
                    if (e.isRecording() && SpeakerMatcher.recordingHasSpeaker(
                            SpeakerMatcher.decodeRecordingSpeakers(e.speakersJson),
                            speakerProfileId, speakerName)) {
                        filtered.add(e);
                    }
                }
                entries = filtered;
            }
            ArrayList<MatchedRow> rows = new ArrayList<>(entries.size());
            boolean hasQuery = query != null && !query.trim().isEmpty();
            for (JournalEntry entry : entries) {
                JournalSearchMatch match = hasQuery
                        ? JournalSearchMatch.findMatch(entry, query) : null;
                rows.add(new MatchedRow(entry, match));
            }
            mainHandler.post(() -> {
                if (gen != searchGeneration.get() || isFinishing() || isDestroyed()) {
                    return;
                }
                renderList(rows, query, filteringSpeaker);
            });
        });
    }

    private void renderList(List<MatchedRow> rows, String query, boolean filteringSpeaker) {
        listContainer.removeAllViews();

        if (rows.isEmpty()) {
            scrollView.setVisibility(View.GONE);
            emptyState.setVisibility(View.VISIBLE);
            boolean hasQuery = query != null && !query.trim().isEmpty();
            boolean searching = hasQuery
                    || filteringSpeaker
                    || (fixedMode.isEmpty() && !FILTER_ALL.equals(activeFilter));
            if (emptyActionButton != null) emptyActionButton.setVisibility(View.GONE);
            if (searching) {
                emptyTitle.setText(R.string.journal_empty_search_title);
                emptyBody.setText(R.string.journal_empty_search_body);
                if (emptyActionButton != null) {
                    if (!fixedMode.isEmpty() && hasQuery) {
                        emptyActionButton.setVisibility(View.VISIBLE);
                        emptyActionButton.setText(R.string.journal_empty_search_all);
                        emptyActionButton.setOnClickListener(v -> {
                            fixedMode = FILTER_ALL;
                            activeFilter = FILTER_ALL;
                            applyModeChrome();
                            updateChips();
                            reloadList();
                        });
                    } else if (hasQuery) {
                        emptyActionButton.setVisibility(View.VISIBLE);
                        emptyActionButton.setText(R.string.journal_empty_search_clear);
                        emptyActionButton.setOnClickListener(v -> searchInput.setText(""));
                    }
                }
            } else if (JournalEntry.KIND_RECORDING.equals(fixedMode)) {
                emptyTitle.setText(R.string.journal_empty_recordings_title);
                emptyBody.setText(R.string.journal_empty_recordings_body);
            } else if (JournalEntry.KIND_NOTE.equals(fixedMode)) {
                emptyTitle.setText(R.string.journal_empty_notes_title);
                emptyBody.setText(R.string.journal_empty_notes_body);
            } else if (JournalEntry.KIND_DIALOGUE.equals(fixedMode)) {
                emptyTitle.setText(R.string.journal_empty_dialogues_title);
                emptyBody.setText(R.string.journal_empty_dialogues_body);
            } else {
                emptyTitle.setText(R.string.journal_empty_title);
                emptyBody.setText(R.string.journal_empty_body);
            }
            return;
        }

        scrollView.setVisibility(View.VISIBLE);
        emptyState.setVisibility(View.GONE);
        LayoutInflater inflater = LayoutInflater.from(this);
        int muted = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        int highlightBg = getColor(R.color.md_primary_container);
        int highlightInk = getColor(R.color.md_on_primary_container);
        boolean hasQuery = query != null && !query.trim().isEmpty();

        for (MatchedRow row : rows) {
            JournalEntry entry = row.entry;
            JournalSearchMatch match = row.match;
            View card = inflater.inflate(R.layout.item_journal_entry, listContainer, false);
            TextView titleView = card.findViewById(R.id.txt_entry_title);
            TextView badgeView = card.findViewById(R.id.txt_entry_badge);
            TextView snippetView = card.findViewById(R.id.txt_entry_snippet);
            TextView playMatchBtn = card.findViewById(R.id.btn_entry_play_match);
            TextView metaLeftView = card.findViewById(R.id.txt_entry_meta_left);
            TextView metaDateView = card.findViewById(R.id.txt_entry_meta_date);

            if (entry.isRecording()) {
                String fallbackTitle = getString(R.string.recorder_default_title,
                        RecorderMark.formatTime(entry.durationMs));
                String rawTitle = entry.title.isEmpty() ? fallbackTitle : entry.title;
                titleView.setText(hasQuery
                        ? JournalSearchMatch.highlightMatch(rawTitle, query, highlightBg, highlightInk)
                        : rawTitle);
                badgeView.setText(RecorderMark.formatTime(entry.durationMs));
                badgeView.setBackgroundResource(R.drawable.bg_model_capability);
                badgeView.setTextColor(muted);
                boolean hasSummary = !entry.summary.trim().isEmpty();
                String snippet = (match != null && !match.snippet.isEmpty())
                        ? match.snippet
                        : JournalEntry.buildSnippet(entry.title, hasSummary ? entry.summary : entry.body);
                snippetView.setText(hasQuery
                        ? JournalSearchMatch.highlightMatch(snippet, query, highlightBg, highlightInk)
                        : snippet);
                snippetView.setVisibility(snippet.isEmpty() ? View.GONE : View.VISIBLE);

                if (playMatchBtn != null && entry.hasAudio() && match != null && match.hasTurnTimestamp) {
                    playMatchBtn.setVisibility(View.VISIBLE);
                    playMatchBtn.setText(getString(R.string.journal_search_play_match, match.matchedTimestampLabel));
                    playMatchBtn.setOnClickListener(v -> {
                        Haptics.keyTap(v);
                        openRecordingEntry(entry, query, match.matchedStartMs, true);
                    });
                } else if (playMatchBtn != null) {
                    playMatchBtn.setVisibility(View.GONE);
                }

                String audioMeta;
                if (entry.hasAudio()) {
                    String size = RecorderMark.formatBytes(entry.audioSizeBytes);
                    audioMeta = entry.modelName.isEmpty()
                            ? getString(R.string.journal_audio_meta, size)
                            : getString(R.string.journal_audio_meta_model, size, entry.modelName);
                } else {
                    audioMeta = getString(R.string.journal_audio_deleted_meta);
                }
                metaLeftView.setText(hasSummary
                        ? "\u2726 " + getString(R.string.journal_ai_summary_tag) + " · " + audioMeta
                        : audioMeta);
            } else if (entry.isDialogue()) {
                String fallbackTitle = getString(R.string.dialogue_default_title,
                        DialogueSettings.shortCode(entry.langA),
                        DialogueSettings.shortCode(entry.langB));
                String rawTitle = entry.title.isEmpty() ? fallbackTitle : entry.title;
                titleView.setText(hasQuery
                        ? JournalSearchMatch.highlightMatch(rawTitle, query, highlightBg, highlightInk)
                        : rawTitle);
                badgeView.setText(getString(R.string.journal_badge_dialogue, entry.turnCount));
                badgeView.setBackgroundResource(R.drawable.bg_pill_streaming);
                badgeView.setTextColor(getColor(R.color.md_primary));
                String preview = (match != null && !match.snippet.isEmpty())
                        ? match.snippet
                        : JournalEntry.buildDialoguePreview(entry.parseTurns());
                snippetView.setText(hasQuery
                        ? JournalSearchMatch.highlightMatch(preview, query, highlightBg, highlightInk)
                        : preview);
                snippetView.setVisibility(preview.isEmpty() ? View.GONE : View.VISIBLE);
                metaLeftView.setText(R.string.journal_saved_manually);
            } else {
                String displayTitle = JournalEntry.deriveNoteTitle(
                        entry.title, entry.body, getString(R.string.journal_note_untitled));
                titleView.setText(hasQuery
                        ? JournalSearchMatch.highlightMatch(displayTitle, query, highlightBg, highlightInk)
                        : displayTitle);
                badgeView.setText(R.string.journal_badge_note);
                badgeView.setBackgroundResource(R.drawable.bg_model_capability);
                badgeView.setTextColor(muted);
                String snippet = (match != null && !match.snippet.isEmpty())
                        ? match.snippet
                        : JournalEntry.buildSnippet(displayTitle, entry.body);
                snippetView.setText(hasQuery
                        ? JournalSearchMatch.highlightMatch(snippet, query, highlightBg, highlightInk)
                        : snippet);
                snippetView.setVisibility(snippet.isEmpty() ? View.GONE : View.VISIBLE);
                int words = countWords(entry.body);
                metaLeftView.setText(words > 0
                        ? getResources().getQuantityString(R.plurals.note_word_count, words, words)
                        : "");
            }

            metaDateView.setText(formatTimestamp(entry.updatedAt));
            if (entry.isRecording()) {
                long highlightMs = match != null && match.hasTurnTimestamp ? match.matchedStartMs : -1L;
                card.setOnClickListener(v -> openRecordingEntry(entry, query, highlightMs, false));
            } else {
                card.setOnClickListener(v -> openEntry(entry));
            }
            listContainer.addView(card);
        }
    }

    private void openRecordingEntry(JournalEntry entry, String query, long targetMs, boolean autoplay) {
        Intent intent = new Intent(this, RecordingDetailActivity.class);
        intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, entry.id);
        if (query != null && !query.trim().isEmpty()) {
            intent.putExtra(RecordingDetailActivity.EXTRA_SEARCH_QUERY, query.trim());
        }
        if (targetMs >= 0L) {
            intent.putExtra(RecordingDetailActivity.EXTRA_HIGHLIGHT_MS, targetMs);
            if (autoplay) {
                intent.putExtra(RecordingDetailActivity.EXTRA_AUTOPLAY_MS, targetMs);
            }
        }
        startActivity(intent);
    }

    private void openEntry(JournalEntry entry) {
        if (entry.isRecording()) {
            Intent intent = new Intent(this, RecordingDetailActivity.class);
            intent.putExtra(RecordingDetailActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(intent);
        } else if (entry.isDialogue()) {
            Intent intent = new Intent(this, DialogueDetailActivity.class);
            intent.putExtra(DialogueDetailActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(intent);
        } else {
            Intent intent = new Intent(this, NoteEditorActivity.class);
            intent.putExtra(NoteEditorActivity.EXTRA_ENTRY_ID, entry.id);
            startActivity(intent);
        }
    }

    static int countWords(String text) {
        if (text == null) return 0;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return 0;
        return trimmed.split("\\s+").length;
    }

    private String formatTimestamp(long millis) {
        if (millis <= 0) return "";
        Calendar now = Calendar.getInstance();
        Calendar target = Calendar.getInstance();
        target.setTimeInMillis(millis);
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.getDefault());
        if (sameDay(now, target)) {
            return getString(R.string.journal_date_today, hm.format(new Date(millis)));
        }
        Calendar yesterday = Calendar.getInstance();
        yesterday.add(Calendar.DAY_OF_YEAR, -1);
        if (sameDay(yesterday, target)) {
            return getString(R.string.journal_date_yesterday, hm.format(new Date(millis)));
        }
        SimpleDateFormat dayMonth = new SimpleDateFormat("d MMM", Locale.getDefault());
        return dayMonth.format(new Date(millis));
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR)
                && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }
}
