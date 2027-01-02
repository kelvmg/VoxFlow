package dev.voxflow.app;

import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.Locale;

public class CommonRulesActivity extends AppCompatActivity {
    private static final String STATE_RAW_MODE = "raw_mode";

    private EditText instruction;
    private Button restore;
    private Button save;
    private TextView status;
    private TextView tabBuilder;
    private TextView tabRaw;
    private View builderPane;
    private View rawPane;
    private View customBanner;
    private MaterialSwitch swNoPeriod;
    private MaterialSwitch swNoEmDash;
    private MaterialSwitch swFillers;
    private MaterialSwitch swEmoji;
    private MaterialSwitch swSlang;

    private String saved;
    private String defaults;
    private boolean russian;
    private boolean rawMode;
    private boolean syncingSwitches;
    private boolean syncingText;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_common_rules);
        ((TextView) findViewById(R.id.glossary_heading)).setText(R.string.common_rules);

        instruction = findViewById(R.id.rules_input);
        restore = findViewById(R.id.btn_restore_instruction);
        save = findViewById(R.id.btn_save);
        status = findViewById(R.id.rules_status);
        tabBuilder = findViewById(R.id.tab_rules_builder);
        tabRaw = findViewById(R.id.tab_rules_raw);
        builderPane = findViewById(R.id.rules_builder_pane);
        rawPane = findViewById(R.id.rules_raw_pane);
        customBanner = findViewById(R.id.rules_custom_banner);

        swNoPeriod = findViewById(R.id.sw_opt_no_period);
        swNoEmDash = findViewById(R.id.sw_opt_no_emdash);
        swFillers = findViewById(R.id.sw_opt_fillers);
        swEmoji = findViewById(R.id.sw_opt_emoji);
        swSlang = findViewById(R.id.sw_opt_slang);

        Locale locale = getResources().getConfiguration().getLocales().get(0);
        russian = locale != null && "ru".equalsIgnoreCase(locale.getLanguage());
        saved = VariantStore.commonRules(this);
        defaults = getString(R.string.variant_rules);

        if (state == null) {
            instruction.setText(saved);
            rawMode = CommonRulesBuilder.match(saved, defaults, russian) == null;
        } else {
            rawMode = state.getBoolean(STATE_RAW_MODE, false);
        }

        bindSwitchRow(R.id.row_opt_no_period, swNoPeriod);
        bindSwitchRow(R.id.row_opt_no_emdash, swNoEmDash);
        bindSwitchRow(R.id.row_opt_fillers, swFillers);
        bindSwitchRow(R.id.row_opt_emoji, swEmoji);
        bindSwitchRow(R.id.row_opt_slang, swSlang);

        tabBuilder.setOnClickListener(v -> setRawMode(false));
        tabRaw.setOnClickListener(v -> setRawMode(true));

        instruction.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable text) {
                if (syncingText) return;
                status.setText("");
                syncSwitchesFromText();
                updateButtons();
            }
        });

        getSupportFragmentManager().setFragmentResultListener(RulesAiSheet.RESULT, this, (k, res) -> {
            String updated = res.getString(RulesAiSheet.UPDATED_RULES, "");
            if (!updated.isEmpty()) {
                instruction.setText(updated);
                setRawMode(true);
            }
        });

        View.OnClickListener openAi = v -> RulesAiSheet.create(instruction.getText().toString())
                .show(getSupportFragmentManager(), RulesAiSheet.RESULT);
        findViewById(R.id.btn_rules_ai_builder).setOnClickListener(openAi);
        findViewById(R.id.btn_rules_ai_raw).setOnClickListener(openAi);
        findViewById(R.id.btn_rules_test_raw).setOnClickListener(v -> testDraftRules());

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

        syncSwitchesFromText();
        setRawMode(rawMode);
        updateButtons();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean(STATE_RAW_MODE, rawMode);
    }

    private void bindSwitchRow(int rowId, MaterialSwitch sw) {
        View row = findViewById(rowId);
        row.setOnClickListener(v -> sw.toggle());
        TouchTargetHelper.bindSwitchRow(row, sw);
        sw.setOnCheckedChangeListener((btn, checked) -> {
            if (syncingSwitches) return;
            CommonRulesBuilder.Options opts = new CommonRulesBuilder.Options(
                    swNoPeriod.isChecked(),
                    swNoEmDash.isChecked(),
                    swFillers.isChecked(),
                    swEmoji.isChecked(),
                    swSlang.isChecked()
            );
            String built = CommonRulesBuilder.build(opts, defaults, russian);
            syncingText = true;
            instruction.setText(built);
            syncingText = false;
            customBanner.setVisibility(View.GONE);
            status.setText("");
            updateButtons();
        });
    }

    private void syncSwitchesFromText() {
        String draft = instruction.getText().toString();
        CommonRulesBuilder.Options matched = CommonRulesBuilder.match(draft, defaults, russian);
        customBanner.setVisibility(matched == null ? View.VISIBLE : View.GONE);
        CommonRulesBuilder.Options display = matched != null ? matched : new CommonRulesBuilder.Options();
        syncingSwitches = true;
        swNoPeriod.setChecked(display.noFinalPeriod);
        swNoEmDash.setChecked(display.noEmDash);
        swFillers.setChecked(display.removeFillers);
        swEmoji.setChecked(display.allowCasualEmoji);
        swSlang.setChecked(display.keepSlang);
        syncingSwitches = false;
    }

    private void setRawMode(boolean raw) {
        rawMode = raw;
        HomeActivity.styleSegment(tabBuilder, !raw);
        HomeActivity.styleSegment(tabRaw, raw);
        builderPane.setVisibility(raw ? View.GONE : View.VISIBLE);
        rawPane.setVisibility(raw ? View.VISIBLE : View.GONE);
    }

    private void testDraftRules() {
        int active = VariantStore.getSelected(this);
        String styleTask = VariantStore.styleTask(this, active);
        String draftRules = instruction.getText().toString().trim();
        String fullPrompt = styleTask + "\n\n" + draftRules
                + "\n\n" + getString(R.string.dictation_template, PostProcessingLogic.PLACEHOLDER);
        ProcessingTestSheet.forStyleDraft(getString(R.string.common_rules), fullPrompt)
                .show(getSupportFragmentManager(), "rules_draft_test");
    }

    private void updateButtons() {
        String draft = instruction.getText().toString();
        boolean canRestore = !draft.equals(defaults);
        restore.setEnabled(canRestore);
        restore.setAlpha(canRestore ? 1f : 0.45f);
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
