package dev.voxflow.app;

import android.os.Bundle;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.TextView;
import android.text.Editable;
import android.text.TextWatcher;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

/**
 * Editor for one processing variant: name, icon and processing instruction.
 */
public class VariantEditActivity extends AppCompatActivity {

    static final String EXTRA_INDEX = "variant_index";

    private int index;
    private boolean legacy;
    private boolean startedLegacy;
    private EditText nameInput;
    private TextView iconButton;
    private String defaultTask;
    private StyleIcon icon;
    private EditText promptInput;

    private String startName;
    private StyleIcon startIcon;
    private String legacyEmoji;
    private String startPrompt;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_variant_edit);

        index = Math.max(0, Math.min(VariantStore.COUNT - 1,
                getIntent().getIntExtra(EXTRA_INDEX, 0)));

        nameInput = findViewById(R.id.input_name);
        iconButton = findViewById(R.id.pick_style_icon);
        defaultTask = VariantStore.defaultTask(this, index);
        promptInput = findViewById(R.id.input_prompt);

        ((android.widget.TextView) findViewById(R.id.text_title))
                .setText(getString(R.string.variant_title, index + 1));

        startName = VariantStore.getName(this, index);
        startIcon = VariantStore.getIcon(this, index);
        legacyEmoji = VariantStore.legacyEmoji(this, index);
        icon = savedInstanceState == null ? startIcon
                : StyleIcon.fromKey(savedInstanceState.getString(StyleIconSheet.ICON));
        String old = VariantStore.legacyPrompt(this, index);
        startedLegacy = old != null;
        legacy = savedInstanceState == null ? startedLegacy : savedInstanceState.getBoolean("legacy");
        startPrompt = startedLegacy ? old : VariantStore.styleTask(this, index);
        updateLabels();

        nameInput.setText(startName);
        renderIcon();
        promptInput.setText(startPrompt);

        getSupportFragmentManager().setFragmentResultListener(StyleIconSheet.RESULT, this, (key, result) -> {
            icon = StyleIcon.fromKey(result.getString(StyleIconSheet.ICON));
            renderIcon();
            updateButtons();
        });
        iconButton.setOnClickListener(v -> StyleIconSheet.create(icon)
                .show(getSupportFragmentManager(), StyleIconSheet.RESULT));
        TextWatcher watcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) { updateButtons(); }
        };
        nameInput.addTextChangedListener(watcher);
        promptInput.addTextChangedListener(watcher);
        updateButtons();
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { confirmExit(); }
        });
        findViewById(R.id.btn_back).setOnClickListener(v -> confirmExit());
        findViewById(R.id.btn_save).setOnClickListener(v -> save());
        findViewById(R.id.btn_restore_instruction).setOnClickListener(v -> restoreInstruction());
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("legacy", legacy);
        if (icon != null) out.putString(StyleIconSheet.ICON, icon.name());
    }

    private void renderIcon() {
        CharSequence symbol = icon == null ? legacyEmoji : icon.symbol(this);
        iconButton.setText(symbol);
        iconButton.setContentDescription(TextUtils.concat(getText(R.string.style_icon_title), " ", symbol.toString()));
    }

    private void updateButtons() {
        findViewById(R.id.btn_restore_instruction).setEnabled(legacy
                || !TextUtils.equals(defaultTask, promptInput.getText()));
        boolean valid = !nameInput.getText().toString().trim().isEmpty()
                && !promptInput.getText().toString().trim().isEmpty();
        findViewById(R.id.btn_save).setEnabled(valid && isDirty());
    }

    private void updateLabels() {
        com.google.android.material.textfield.TextInputLayout layout = findViewById(R.id.layout_style_task);
        layout.setHint(legacy ? R.string.legacy_title : R.string.variant_instruction);
        android.widget.TextView hint = findViewById(R.id.style_task_hint);
        hint.setText(legacy ? R.string.legacy_hint : R.string.variant_placeholder_hint);
    }

    private boolean isDirty() {
        return legacy != startedLegacy || !TextUtils.equals(startName, nameInput.getText().toString().trim())
                || icon != startIcon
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

    private void restoreInstruction() {
        legacy = false;
        updateLabels();
        promptInput.setText(defaultTask);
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
        VariantStore.save(this, index, name, icon, prompt, legacy);
        finish();
    }
}
