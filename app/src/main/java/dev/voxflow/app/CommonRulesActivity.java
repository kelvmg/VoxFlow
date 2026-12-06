package dev.voxflow.app;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class CommonRulesActivity extends AppCompatActivity {
    private EditText instruction;
    private Button restore;
    private Button save;
    private TextView status;
    private String saved;
    private String defaults;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_common_rules);
        ((TextView) findViewById(R.id.glossary_heading)).setText(R.string.common_rules);
        instruction = findViewById(R.id.rules_input);
        restore = findViewById(R.id.btn_restore_instruction);
        save = findViewById(R.id.btn_save);
        status = findViewById(R.id.rules_status);
        saved = VariantStore.commonRules(this);
        defaults = getString(R.string.variant_rules);
        instruction.setText(saved);
        instruction.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                status.setText("");
                updateButtons();
            }
        });
        updateButtons();
        restore.setOnClickListener(v -> instruction.setText(defaults));
        save.setOnClickListener(v -> {
            VariantStore.saveCommonRules(this, instruction.getText().toString());
            saved = VariantStore.commonRules(this);
            instruction.setText(saved);
            status.setText(R.string.rules_saved);
        });
        findViewById(R.id.btn_back).setOnClickListener(v -> leave());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() { leave(); }
        });
    }

    private void updateButtons() {
        String draft = instruction.getText().toString();
        restore.setEnabled(!draft.equals(defaults));
        save.setEnabled(!draft.equals(saved));
    }

    private void leave() {
        if (!save.isEnabled()) {
            finish();
            return;
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.variant_exit_title)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.variant_exit_confirm, (dialog, which) -> finish())
                .show();
    }
}
