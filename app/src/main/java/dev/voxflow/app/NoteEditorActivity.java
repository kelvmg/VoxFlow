package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.util.Collections;

/**
 * Simple, fast editor for local text/dictated notes in {@link JournalStore}.
 * Auto-saves non-empty edits on back navigation so nothing dictated is lost.
 */
public class NoteEditorActivity extends AppCompatActivity {
    public static final String EXTRA_ENTRY_ID = "entry_id";

    private JournalStore store;
    private long entryId = -1L;
    private boolean deleted = false;
    private String initialTitle = "";
    private String initialBody = "";

    private TextView screenTitle;
    private EditText titleInput;
    private EditText bodyInput;
    private TextView statsText;
    private View deleteButton;
    private View aiProgressCard;
    private WaveformView aiWaveform;
    private PostProcessor.Task aiTask;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_note_editor);
        store = JournalStore.get(this);

        screenTitle = findViewById(R.id.txt_note_screen_title);
        titleInput = findViewById(R.id.input_note_title);
        bodyInput = findViewById(R.id.input_note_body);
        statsText = findViewById(R.id.txt_note_stats);
        deleteButton = findViewById(R.id.btn_note_delete);
        aiProgressCard = findViewById(R.id.card_note_ai_progress);
        aiWaveform = findViewById(R.id.note_ai_waveform);

        entryId = getIntent().getLongExtra(EXTRA_ENTRY_ID, -1L);
        if (entryId > 0) {
            JournalEntry entry = store.getById(entryId);
            if (entry != null) {
                initialTitle = entry.title;
                initialBody = entry.body;
                titleInput.setText(entry.title);
                bodyInput.setText(entry.body);
                screenTitle.setText(R.string.note_editor_title_edit);
                deleteButton.setVisibility(View.VISIBLE);
            } else {
                entryId = -1L;
            }
        } else {
            bodyInput.requestFocus();
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finishWithAutoSave());
        findViewById(R.id.btn_note_save).setOnClickListener(v -> saveExplicitly());
        findViewById(R.id.btn_note_ai).setOnClickListener(v -> openAiPicker());
        findViewById(R.id.btn_note_ai_cancel).setOnClickListener(v -> cancelAi());
        findViewById(R.id.btn_note_copy).setOnClickListener(v -> copyNote());
        findViewById(R.id.btn_note_share).setOnClickListener(v -> shareNote());
        deleteButton.setOnClickListener(v -> confirmDelete());

        bodyInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                updateStats();
            }
        });
        updateStats();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                finishWithAutoSave();
            }
        });
    }

    private void updateStats() {
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        int words = JournalActivity.countWords(body);
        statsText.setText(words > 0
                ? getResources().getQuantityString(R.plurals.note_word_count, words, words)
                : "");
    }

    private void saveExplicitly() {
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        if (title.isEmpty() && body.trim().isEmpty()) {
            Snackbar.make(bodyInput, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        persist(title, body);
        Haptics.keyTap(bodyInput);
        Snackbar.make(bodyInput, R.string.note_saved, Snackbar.LENGTH_SHORT).show();
    }

    private void finishWithAutoSave() {
        if (!deleted) {
            String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
            String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
            boolean changed = !title.equals(initialTitle) || !body.equals(initialBody);
            if (changed && (!title.isEmpty() || !body.trim().isEmpty())) {
                persist(title, body);
            }
        }
        finish();
    }

    private void persist(String title, String body) {
        String resolvedTitle = JournalEntry.deriveNoteTitle(
                title, body, getString(R.string.journal_note_untitled));
        if (entryId > 0) {
            store.updateNote(entryId, resolvedTitle, body);
        } else {
            entryId = store.insertNote(resolvedTitle, body);
            screenTitle.setText(R.string.note_editor_title_edit);
            deleteButton.setVisibility(View.VISIBLE);
        }
        initialTitle = resolvedTitle;
        initialBody = body;
    }

    private String composeExportText() {
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        if (title.isEmpty()) return body;
        if (body.isEmpty()) return title;
        return title + "\n\n" + body;
    }

    private void copyNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            Snackbar.make(bodyInput, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow note", text));
            Snackbar.make(bodyInput, R.string.note_copied, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void shareNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            Snackbar.make(bodyInput, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(send, getString(R.string.note_share)));
    }

    @Override
    protected void onDestroy() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
        }
        super.onDestroy();
    }

    private void openAiPicker() {
        if (aiTask != null) return;
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString().trim();
        if (body.isEmpty()) {
            Snackbar.make(bodyInput, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        if (!PostProcessingSettings.isConfigured(this)) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.ai_setup_needed_title)
                    .setMessage(R.string.ai_setup_needed_body)
                    .setNegativeButton(R.string.variant_cancel, null)
                    .setPositiveButton(R.string.ai_setup_open, (d, w) ->
                            startActivity(new Intent(this, ConnectionActivity.class)))
                    .show();
            return;
        }
        int builtinCount = JournalAiTemplates.BUILTIN.size();
        String[] labels = new String[builtinCount + 1];
        for (int i = 0; i < builtinCount; i++) {
            labels[i] = getString(JournalAiTemplates.BUILTIN.get(i).labelRes);
        }
        labels[builtinCount] = getString(R.string.ai_tpl_custom);

        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_ai_picker_title)
                .setItems(labels, (d, which) -> {
                    if (which < builtinCount) {
                        JournalAiTemplates.Template tpl = JournalAiTemplates.BUILTIN.get(which);
                        runAiOnNote(getString(tpl.labelRes), tpl.instruction, body);
                    } else {
                        promptCustomAiOnNote(body);
                    }
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void promptCustomAiOnNote(String body) {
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
                        runAiOnNote(getString(R.string.ai_tpl_custom).replace("+ ", ""), instr, body);
                    }
                })
                .show();
    }

    private void runAiOnNote(String templateLabel, String instruction, String body) {
        String promptTemplate = JournalAiTemplates.buildPromptTemplate(instruction, Collections.emptyList());
        PostProcessor.Config config = PostProcessor.Config.forJournalAnalysis(this, promptTemplate);

        aiProgressCard.setVisibility(View.VISIBLE);
        aiWaveform.setWaveState(WaveformView.WaveState.POST_PROCESSING);

        aiTask = PostProcessor.run(body, config, true, (resultText, error) -> {
            aiTask = null;
            if (isFinishing()) return;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
            if (error != null) {
                String friendly = PostProcessingFailure.describe(this, error, config.timeoutMs);
                Snackbar.make(bodyInput, getString(R.string.ai_error_prefix, friendly), Snackbar.LENGTH_LONG).show();
                return;
            }
            String cleaned = resultText == null ? "" : resultText.trim();
            if (cleaned.isEmpty()) return;
            showAiResultDialog(templateLabel, cleaned);
        });
    }

    private void showAiResultDialog(String templateLabel, String result) {
        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.note_ai_result_title, templateLabel))
                .setMessage(result)
                .setPositiveButton(R.string.note_ai_replace, (d, w) -> {
                    bodyInput.setText(result);
                    bodyInput.setSelection(result.length());
                    saveExplicitly();
                })
                .setNeutralButton(R.string.note_ai_prepend, (d, w) -> {
                    String existing = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
                    String combined = result + "\n\n---\n\n" + existing;
                    bodyInput.setText(combined);
                    saveExplicitly();
                })
                .setNegativeButton(R.string.dialogue_fullscreen_copy, (d, w) -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    if (cm != null) {
                        cm.setPrimaryClip(ClipData.newPlainText("VoxFlow AI", result));
                        Snackbar.make(bodyInput, R.string.ai_summary_copied, Snackbar.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    private void cancelAi() {
        if (aiTask != null) {
            aiTask.cancel();
            aiTask = null;
            aiProgressCard.setVisibility(View.GONE);
            aiWaveform.setWaveState(WaveformView.WaveState.IDLE);
        }
    }

    private void confirmDelete() {
        if (entryId <= 0) return;
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.note_delete_title)
                .setMessage(R.string.note_delete_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.journal_delete, (d, w) -> {
                    store.deleteEntry(entryId);
                    deleted = true;
                    finish();
                })
                .show();
    }
}
