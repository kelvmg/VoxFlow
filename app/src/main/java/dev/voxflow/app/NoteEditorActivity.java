package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

import java.util.Collections;

import io.noties.markwon.Markwon;

/**
 * Markdown-native editor and viewer for local text/dictated notes in {@link JournalStore}.
 * Existing notes open in rendered Markdown preview with interactive task checkboxes;
 * new notes open directly in edit mode with a Markdown formatting toolbar.
 */
public class NoteEditorActivity extends AppCompatActivity {
    public static final String EXTRA_ENTRY_ID = "entry_id";

    private JournalStore store;
    private Markwon markwon;
    private long entryId = -1L;
    private boolean deleted = false;
    private boolean editMode = true;
    private String initialTitle = "";
    private String initialBody = "";

    private TextView screenTitle;
    private ImageView modeToggleButton;
    private View previewContainer;
    private TextView previewTitleView;
    private TextView previewBodyView;
    private View editContainer;
    private EditText titleInput;
    private EditText bodyInput;
    private View mdToolbar;
    private TextView statsText;
    private MaterialButton saveButton;
    private View deleteButton;
    private View aiProgressCard;
    private WaveformView aiWaveform;
    private PostProcessor.Task aiTask;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_note_editor);
        store = JournalStore.get(this);
        markwon = VoxFlowMarkdown.create(this);

        screenTitle = findViewById(R.id.txt_note_screen_title);
        modeToggleButton = findViewById(R.id.btn_note_mode_toggle);
        previewContainer = findViewById(R.id.note_preview_container);
        previewTitleView = findViewById(R.id.txt_note_title_preview);
        previewBodyView = findViewById(R.id.txt_note_body_preview);
        editContainer = findViewById(R.id.note_edit_container);
        titleInput = findViewById(R.id.input_note_title);
        bodyInput = findViewById(R.id.input_note_body);
        mdToolbar = findViewById(R.id.note_md_toolbar);
        statsText = findViewById(R.id.txt_note_stats);
        saveButton = findViewById(R.id.btn_note_save);
        deleteButton = findViewById(R.id.btn_note_delete);
        aiProgressCard = findViewById(R.id.card_note_ai_progress);
        aiWaveform = findViewById(R.id.note_ai_waveform);

        MarkdownToolbarHelper.bind(mdToolbar, bodyInput);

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
                // Existing notes open in rendered Markdown preview by default.
                editMode = entry.body.trim().isEmpty() && entry.title.trim().isEmpty();
            } else {
                entryId = -1L;
                editMode = true;
            }
        } else {
            editMode = true;
        }

        findViewById(R.id.btn_back).setOnClickListener(v -> finishWithAutoSave());
        modeToggleButton.setOnClickListener(v -> toggleEditMode());
        saveButton.setOnClickListener(v -> {
            if (editMode) {
                saveExplicitly();
            } else {
                setEditMode(true);
            }
        });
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

        applyModeUi(false);
        if (editMode && entryId <= 0) {
            bodyInput.requestFocus();
        }
        updateStats();

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                finishWithAutoSave();
            }
        });
    }

    private void toggleEditMode() {
        if (editMode) {
            persistIfChanged();
            setEditMode(false);
        } else {
            setEditMode(true);
        }
    }

    private void setEditMode(boolean nextEdit) {
        if (editMode == nextEdit) return;
        editMode = nextEdit;
        applyModeUi(true);
    }

    private void applyModeUi(boolean adjustKeyboard) {
        if (editMode) {
            previewContainer.setVisibility(View.GONE);
            editContainer.setVisibility(View.VISIBLE);
            mdToolbar.setVisibility(View.VISIBLE);
            modeToggleButton.setImageResource(R.drawable.ic_visibility);
            modeToggleButton.setContentDescription(getString(R.string.md_mode_preview));
            saveButton.setText(R.string.note_save);
            if (adjustKeyboard) {
                bodyInput.requestFocus();
                bodyInput.setSelection(bodyInput.getText() == null ? 0 : bodyInput.getText().length());
                InputMethodManager imm = getSystemService(InputMethodManager.class);
                if (imm != null) imm.showSoftInput(bodyInput, InputMethodManager.SHOW_IMPLICIT);
            }
        } else {
            if (adjustKeyboard) {
                hideKeyboard();
            }
            editContainer.setVisibility(View.GONE);
            mdToolbar.setVisibility(View.GONE);
            previewContainer.setVisibility(View.VISIBLE);
            modeToggleButton.setImageResource(R.drawable.ic_edit);
            modeToggleButton.setContentDescription(getString(R.string.md_mode_edit));
            saveButton.setText(R.string.md_mode_edit);
            renderPreview();
        }
    }

    private void renderPreview() {
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        String resolvedTitle = JournalEntry.deriveNoteTitle(
                title, body, getString(R.string.journal_note_untitled));
        previewTitleView.setText(resolvedTitle);
        VoxFlowMarkdown.render(markwon, previewBodyView, body, updated -> {
            bodyInput.setText(updated);
            persistIfChanged();
            updateStats();
        });
    }

    private void hideKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = getSystemService(InputMethodManager.class);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
        }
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
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        persist(title, body);
        Haptics.keyTap(saveButton);
        setEditMode(false);
        Snackbar.make(saveButton, R.string.note_saved, Snackbar.LENGTH_SHORT).show();
    }

    private void persistIfChanged() {
        if (deleted) return;
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        boolean changed = !title.equals(initialTitle) || !body.equals(initialBody);
        if (changed && (!title.isEmpty() || !body.trim().isEmpty())) {
            persist(title, body);
        }
    }

    private void finishWithAutoSave() {
        persistIfChanged();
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

    private JournalEntry buildCurrentEntrySnapshot() {
        persistIfChanged();
        if (entryId > 0) {
            JournalEntry stored = store.getById(entryId);
            if (stored != null) return stored;
        }
        String title = titleInput.getText() == null ? "" : titleInput.getText().toString().trim();
        String body = bodyInput.getText() == null ? "" : bodyInput.getText().toString();
        String resolved = JournalEntry.deriveNoteTitle(title, body, getString(R.string.journal_note_untitled));
        long now = System.currentTimeMillis();
        return new JournalEntry(
                Math.max(0L, entryId), JournalEntry.KIND_NOTE, resolved, body,
                "", "", null, 0L, 0L, "", "", "", 0, "", "", now, now);
    }

    private void copyNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("VoxFlow note", text));
            Snackbar.make(saveButton, R.string.note_copied, Snackbar.LENGTH_SHORT).show();
        }
    }

    private void shareNote() {
        String text = composeExportText();
        if (text.isEmpty()) {
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
            return;
        }
        CharSequence[] items = {
                getString(R.string.md_share_text),
                getString(R.string.md_share_file)
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.md_share_title)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        Intent send = new Intent(Intent.ACTION_SEND);
                        send.setType("text/plain");
                        send.putExtra(Intent.EXTRA_TEXT, text);
                        startActivity(Intent.createChooser(send, getString(R.string.note_share)));
                    } else {
                        boolean ok = VoxFlowMarkdown.shareAsMarkdownFile(
                                this, buildCurrentEntrySnapshot(), getString(R.string.note_share));
                        if (!ok) {
                            Snackbar.make(saveButton, R.string.md_share_failed, Snackbar.LENGTH_SHORT).show();
                        }
                    }
                })
                .show();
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
            Snackbar.make(saveButton, R.string.note_empty_warning, Snackbar.LENGTH_SHORT).show();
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
                Snackbar.make(saveButton, getString(R.string.ai_error_prefix, friendly), Snackbar.LENGTH_LONG).show();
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
                        Snackbar.make(saveButton, R.string.ai_summary_copied, Snackbar.LENGTH_SHORT).show();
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
