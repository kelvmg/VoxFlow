package dev.voxflow.app;

import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.materialswitch.MaterialSwitch;

/** Entry points for processing preferences shared by every dictation mode. */
public class ProcessingActivity extends AppCompatActivity {
    private MaterialSwitch processingSwitch;
    private MaterialSwitch translationSwitch;
    private TextView variant;
    private TextView connection;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_processing);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        processingSwitch = findViewById(R.id.switch_processing);
        translationSwitch = findViewById(R.id.switch_translation);
        translationSwitch.setOnCheckedChangeListener((button, enabled) ->
                TranslationSettings.setEnabled(this, enabled));
        processingSwitch.setChecked(PostProcessingSettings.isEnabled(this));
        processingSwitch.setOnCheckedChangeListener((button, enabled) -> {
            PostProcessingSettings.setEnabled(this, enabled);
            updateSwitchLabel();
        });
        variant = settingRow(R.id.row_variants, R.string.processing_variants, R.drawable.ic_style_text,
                v -> startActivity(new Intent(this, VariantsActivity.class)));
        settingRow(R.id.row_common_rules, R.string.common_rules, R.drawable.ic_edit,
                v -> startActivity(new Intent(this, CommonRulesActivity.class)))
                .setText(R.string.common_desc);
        settingRow(R.id.btn_glossary, R.string.glossary_title, R.drawable.ic_style_notebook,
                v -> startActivity(new Intent(this, GlossaryActivity.class)))
                .setText(R.string.dictionary_desc);
        connection = settingRow(R.id.row_connection, R.string.processing_connection, R.drawable.ic_settings,
                v -> startActivity(new Intent(this, ConnectionActivity.class)));
    }

    @Override
    protected void onResume() {
        super.onResume();
        processingSwitch.setChecked(PostProcessingSettings.isEnabled(this));
        updateSwitchLabel();
        variant.setText(VariantStore.namedLabel(this, VariantStore.getSelected(this)));
        connection.setText(PostProcessingSettings.isConfigured(this)
                ? R.string.processing_connection_set : R.string.processing_connection_missing);
    }

    private void updateSwitchLabel() {
        boolean processing = processingSwitch.isChecked();
        translationSwitch.setChecked(TranslationSettings.featureEnabled(this));
        translationSwitch.setEnabled(processing);
        ((TextView) findViewById(R.id.translation_switch_description)).setText(processing
                ? R.string.translation_enable_desc : R.string.translation_needs_processing);
        ((TextView) findViewById(R.id.processing_switch_description)).setText(processingSwitch.isChecked()
                ? R.string.processing_enabled_desc : R.string.processing_enable_desc);
    }

    private TextView settingRow(int id, int title, int icon, View.OnClickListener action) {
        View row = findViewById(id);
        ((ImageView) row.findViewById(R.id.setting_icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.setting_title)).setText(title);
        row.setOnClickListener(action);
        return row.findViewById(R.id.setting_value);
    }
}
