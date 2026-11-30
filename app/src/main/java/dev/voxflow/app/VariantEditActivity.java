package dev.voxflow.app;

import android.os.Bundle;
import android.text.TextUtils;
import android.widget.EditText;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Editor for one processing variant: name, emoji and the full instruction.
 *
 * <p>Leaving with unsaved edits and resetting both ask first, so a long
 * instruction cannot disappear with one stray tap.
 */
public class VariantEditActivity extends AppCompatActivity {

    static final String EXTRA_INDEX = "variant_index";

    private int index;
    private EditText nameInput;
    private EditText emojiInput;
    private EditText promptInput;

    private String startName;
    private String startEmoji;
    private String startPrompt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_variant_edit);

        index = Math.max(0, Math.min(VariantStore.COUNT - 1,
                getIntent().getIntExtra(EXTRA_INDEX, 0)));

        nameInput = findViewById(R.id.input_name);
        emojiInput = findViewById(R.id.input_emoji);
        promptInput = findViewById(R.id.input_prompt);

        ((android.widget.TextView) findViewById(R.id.text_title))
                .setText(getString(R.string.variant_title, index + 1));

        startName = VariantStore.getName(this, index);
        startEmoji = VariantStore.getEmoji(this, index);
        startPrompt = VariantStore.getPrompt(this, index);

        nameInput.setText(startName);
        emojiInput.setText(startEmoji);
        promptInput.setText(startPrompt);

        findViewById(R.id.btn_back).setOnClickListener(v -> confirmExit());
        findViewById(R.id.btn_save).setOnClickListener(v -> save());
        findViewById(R.id.btn_reset).setOnClickListener(v -> confirmReset());
    }

    @Override
    public void onBackPressed() {
        confirmExit();
    }

    private boolean isDirty() {
        return !TextUtils.equals(startName, nameInput.getText().toString().trim())
                || !TextUtils.equals(startEmoji, emojiInput.getText().toString().trim())
                || !TextUtils.equals(startPrompt, promptInput.getText().toString());
    }

    private void confirmExit() {
        if (!isDirty()) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.variant_exit_title)
                .setMessage(R.string.variant_exit_body)
                .setPositiveButton(R.string.variant_exit_confirm, (d, w) -> finish())
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void confirmReset() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.variant_reset_title)
                .setMessage(R.string.variant_reset_body)
                .setPositiveButton(R.string.variant_reset_confirm, (d, w) -> {
                    nameInput.setText(VariantStore.defaultName(this, index));
                    emojiInput.setText(VariantStore.defaultEmoji(index));
                    promptInput.setText(VariantStore.defaultPrompt(this, index));
                })
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void save() {
        String name = nameInput.getText().toString().trim();
        if (name.isEmpty()) {
            nameInput.setError(getString(R.string.variant_name_required));
            nameInput.requestFocus();
            return;
        }
        String prompt = promptInput.getText().toString();
        if (prompt.trim().isEmpty()) {
            promptInput.setError(getString(R.string.variant_instruction_required));
            promptInput.requestFocus();
            return;
        }
        VariantStore.save(this, index, name, emojiInput.getText().toString(), prompt);
        finish();
    }
}
