package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.color.MaterialColors;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Unified local journal listing user notes and explicitly saved dialogue
 * translator sessions, with Unicode search and type filter chips.
 */
public class JournalActivity extends AppCompatActivity {
    private static final String FILTER_ALL = "";

    private JournalStore store;
    private TextView countText;
    private EditText searchInput;
    private View searchClearButton;
    private TextView chipAll;
    private TextView chipRecordings;
    private TextView chipNotes;
    private TextView chipDialogues;
    private LinearLayout listContainer;
    private View scrollView;
    private View emptyState;
    private TextView emptyTitle;
    private TextView emptyBody;

    private String activeFilter = FILTER_ALL;
    private String searchQuery = "";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_journal);
        store = JournalStore.get(this);

        countText = findViewById(R.id.txt_journal_count);
        searchInput = findViewById(R.id.input_journal_search);
        searchClearButton = findViewById(R.id.btn_journal_search_clear);
        chipAll = findViewById(R.id.chip_filter_all);
        chipRecordings = findViewById(R.id.chip_filter_recordings);
        chipNotes = findViewById(R.id.chip_filter_notes);
        chipDialogues = findViewById(R.id.chip_filter_dialogues);
        listContainer = findViewById(R.id.journal_list_container);
        scrollView = findViewById(R.id.journal_scroll);
        emptyState = findViewById(R.id.journal_empty_state);
        emptyTitle = findViewById(R.id.txt_journal_empty_title);
        emptyBody = findViewById(R.id.txt_journal_empty_body);

        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_journal_record).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, RecorderActivity.class));
        });
        findViewById(R.id.btn_journal_new_note).setOnClickListener(v -> {
            Haptics.keyTap(v);
            startActivity(new Intent(this, NoteEditorActivity.class));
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
                reloadList();
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateChips();
        reloadList();
    }

    private void selectFilter(String filter) {
        activeFilter = filter;
        updateChips();
        reloadList();
    }

    private void updateChips() {
        int allCount = store.countAll();
        int recordingsCount = store.countByKind(JournalEntry.KIND_RECORDING);
        int notesCount = store.countByKind(JournalEntry.KIND_NOTE);
        int dialoguesCount = store.countByKind(JournalEntry.KIND_DIALOGUE);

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
        List<JournalEntry> entries = store.list(activeFilter, searchQuery);
        listContainer.removeAllViews();

        if (entries.isEmpty()) {
            scrollView.setVisibility(View.GONE);
            emptyState.setVisibility(View.VISIBLE);
            boolean filtering = !searchQuery.trim().isEmpty() || !FILTER_ALL.equals(activeFilter);
            emptyTitle.setText(filtering ? R.string.journal_empty_search_title : R.string.journal_empty_title);
            emptyBody.setText(filtering ? R.string.journal_empty_search_body : R.string.journal_empty_body);
            return;
        }

        scrollView.setVisibility(View.VISIBLE);
        emptyState.setVisibility(View.GONE);
        LayoutInflater inflater = LayoutInflater.from(this);
        int muted = MaterialColors.getColor(listContainer,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);

        for (JournalEntry entry : entries) {
            View card = inflater.inflate(R.layout.item_journal_entry, listContainer, false);
            TextView titleView = card.findViewById(R.id.txt_entry_title);
            TextView badgeView = card.findViewById(R.id.txt_entry_badge);
            TextView snippetView = card.findViewById(R.id.txt_entry_snippet);
            TextView metaLeftView = card.findViewById(R.id.txt_entry_meta_left);
            TextView metaDateView = card.findViewById(R.id.txt_entry_meta_date);

            if (entry.isRecording()) {
                String fallbackTitle = getString(R.string.recorder_default_title,
                        RecorderMark.formatTime(entry.durationMs));
                titleView.setText(entry.title.isEmpty() ? fallbackTitle : entry.title);
                badgeView.setText(RecorderMark.formatTime(entry.durationMs));
                badgeView.setBackgroundResource(R.drawable.bg_error_banner);
                badgeView.setTextColor(getColor(R.color.wave_rec_start));
                boolean hasSummary = !entry.summary.trim().isEmpty();
                String snippet = JournalEntry.buildSnippet(entry.title, hasSummary ? entry.summary : entry.body);
                snippetView.setText(snippet);
                snippetView.setVisibility(snippet.isEmpty() ? View.GONE : View.VISIBLE);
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
                titleView.setText(entry.title.isEmpty() ? fallbackTitle : entry.title);
                badgeView.setText(getString(R.string.journal_badge_dialogue, entry.turnCount));
                badgeView.setBackgroundResource(R.drawable.bg_pill_streaming);
                badgeView.setTextColor(getColor(R.color.md_primary));
                String preview = JournalEntry.buildDialoguePreview(entry.parseTurns());
                snippetView.setText(preview);
                snippetView.setVisibility(preview.isEmpty() ? View.GONE : View.VISIBLE);
                metaLeftView.setText(R.string.journal_saved_manually);
            } else {
                String displayTitle = JournalEntry.deriveNoteTitle(
                        entry.title, entry.body, getString(R.string.journal_note_untitled));
                titleView.setText(displayTitle);
                badgeView.setText(R.string.journal_badge_note);
                badgeView.setBackgroundResource(R.drawable.bg_model_capability);
                badgeView.setTextColor(muted);
                String snippet = JournalEntry.buildSnippet(displayTitle, entry.body);
                snippetView.setText(snippet);
                snippetView.setVisibility(snippet.isEmpty() ? View.GONE : View.VISIBLE);
                int words = countWords(entry.body);
                metaLeftView.setText(words > 0
                        ? getResources().getQuantityString(R.plurals.note_word_count, words, words)
                        : "");
            }

            metaDateView.setText(formatTimestamp(entry.updatedAt));
            card.setOnClickListener(v -> openEntry(entry));
            listContainer.addView(card);
        }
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
