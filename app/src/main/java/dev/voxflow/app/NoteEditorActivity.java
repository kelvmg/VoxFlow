package dev.voxflow.app;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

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
