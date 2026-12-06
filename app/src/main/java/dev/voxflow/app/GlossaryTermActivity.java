package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class GlossaryTermActivity extends AppCompatActivity {
    static final String INDEX = "index";
    static final String TEXT = "term";
    private int index;
    private String original;
    private EditText term;
    private TextInputLayout field;
    private Button save;
    private AlertDialog confirmation;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_glossary_term);
        index = getIntent().getIntExtra(INDEX, -1);
        original = getIntent().getStringExtra(TEXT);
        if (original == null) original = "";
        ((TextView) findViewById(R.id.glossary_heading)).setText(
                index < 0 ? R.string.glossary_add : R.string.glossary_edit);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        term = findViewById(R.id.glossary_term);
        field = findViewById(R.id.glossary_field);
        save = findViewById(R.id.btn_save);
        term.setText(original.trim());
        term.setSelection(term.length());
        term.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                field.setError(null);
                updateSave();
            }
        });
        updateSave();
        save.setOnClickListener(v -> commit(false));
        View delete = findViewById(R.id.glossary_delete);
        delete.setVisibility(index < 0 ? View.GONE : View.VISIBLE);
        delete.setOnClickListener(v -> confirmRemoval());
        if (state != null && state.getBoolean("confirmRemoval")) confirmRemoval();
    }

    private void updateSave() {
        String value = term.getText().toString().trim();
        save.setEnabled(!value.isEmpty() && (index < 0 || !original.trim().equals(value)));
    }

    private void confirmRemoval() {
        confirmation = new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.glossary_confirm, original.trim()))
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.glossary_delete, (dialog, which) -> commit(true))
                .show();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        state.putBoolean("confirmRemoval", confirmation != null && confirmation.isShowing());
    }

    private void commit(boolean remove) {
        String current = VariantStore.getGlossary(this);
        List<String> lines = new ArrayList<>(Arrays.asList(current.split("\n", -1)));
        // Use the stored line, including legacy whitespace, as an optimistic edit check.
        if (index >= 0 && (index >= lines.size() || !original.equals(lines.get(index)))) {
            Toast.makeText(this, R.string.glossary_changed, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        String value = term.getText().toString().trim();
        if (remove) {
            lines.remove(index);
        } else {
            if (value.isEmpty()) return;
            if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
                field.setError(getString(R.string.glossary_single_term));
                return;
            }
            for (int i = 0; i < lines.size(); i++) {
                if (i != index && value.equalsIgnoreCase(lines.get(i).trim())) {
                    field.setError(getString(R.string.glossary_duplicate));
                    return;
                }
            }
            if (index < 0) lines.add(value);
            else lines.set(index, value);
        }
        VariantStore.saveGlossary(this, String.join("\n", lines));
        setResult(RESULT_OK, new Intent().putExtra(TEXT, remove ? "" : value));
        finish();
    }
}
