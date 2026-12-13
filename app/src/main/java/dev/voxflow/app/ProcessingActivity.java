package dev.voxflow.app;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.materialswitch.MaterialSwitch;

/** Entry points for processing and translation preferences. */
public class ProcessingActivity extends AppCompatActivity {
    private View modeCardRaw;
    private View modeCardStyle;
    private View modeCardTranslate;
    private ImageView iconModeRaw;
    private ImageView iconModeStyle;
    private ImageView iconModeTranslate;
    private TextView txtModeRaw;
    private TextView txtModeStyle;
    private TextView txtModeTranslate;
    private TextView txtSampleCaption;
    private TextView txtSamplePreview;
    private MaterialSwitch processingSwitch;
    private MaterialSwitch translationSwitch;
    private View translationLangSegments;
    private TextView segLangNone;
    private TextView segLangEn;
    private TextView segLangZh;
    private TextView variant;
    private TextView commonRules;
    private TextView glossary;
    private TextView connection;
    private View connectionDot;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_processing);
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_profile_menu).setOnClickListener(v ->
                ProfileTransferSheet.create().show(getSupportFragmentManager(), ProfileTransferSheet.RESULT));
        getSupportFragmentManager().setFragmentResultListener(ProfileTransferSheet.RESULT, this, (k, res) -> {
            refreshSummaries();
            String msg = res.getString(ProfileTransferSheet.MESSAGE, "");
            if (!msg.isEmpty()) {
                com.google.android.material.snackbar.Snackbar
                        .make(findViewById(android.R.id.content), msg,
                                com.google.android.material.snackbar.Snackbar.LENGTH_SHORT).show();
            }
        });
        modeCardRaw = findViewById(R.id.mode_card_raw);
        modeCardStyle = findViewById(R.id.mode_card_style);
        modeCardTranslate = findViewById(R.id.mode_card_translate);
        iconModeRaw = findViewById(R.id.icon_mode_raw);
        iconModeStyle = findViewById(R.id.icon_mode_style);
        iconModeTranslate = findViewById(R.id.icon_mode_translate);
        txtModeRaw = findViewById(R.id.txt_mode_raw);
        txtModeStyle = findViewById(R.id.txt_mode_style);
        txtModeTranslate = findViewById(R.id.txt_mode_translate);
        txtSampleCaption = findViewById(R.id.txt_sample_caption);
        txtSamplePreview = findViewById(R.id.txt_sample_preview);
        modeCardRaw.setOnClickListener(v -> {
            Haptics.keyTap(v);
            processingSwitch.setChecked(false);
        });
        modeCardStyle.setOnClickListener(v -> {
            Haptics.keyTap(v);
            PostProcessingSettings.setEnabled(this, true);
            TranslationSettings.setEnabled(this, false);
            processingSwitch.setChecked(true);
            updateSwitchLabel();
        });
        modeCardTranslate.setOnClickListener(v -> {
            Haptics.keyTap(v);
            PostProcessingSettings.setEnabled(this, true);
            TranslationSettings.setEnabled(this, true);
            if (TranslationSettings.selected(this).isEmpty()) {
                TranslationSettings.select(this, TranslationSettings.ENGLISH);
            }
            processingSwitch.setChecked(true);
            updateSwitchLabel();
        });
        findViewById(R.id.btn_sample_compare).setOnClickListener(v -> {
            Haptics.keyTap(v);
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.processing_compare_action)
                    .setMessage(getString(R.string.processing_mode_raw) + ":\n"
                            + getString(R.string.processing_sample_raw)
                            + "\n\n" + getString(R.string.processing_mode_style) + ":\n"
                            + getString(R.string.processing_sample_styled))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        });
        processingSwitch = findViewById(R.id.switch_processing);
        translationSwitch = findViewById(R.id.switch_translation);
        translationLangSegments = findViewById(R.id.translation_lang_segments);
        segLangNone = findViewById(R.id.seg_lang_none);
        segLangEn = findViewById(R.id.seg_lang_en);
        segLangZh = findViewById(R.id.seg_lang_zh);

        findViewById(R.id.row_processing_toggle).setOnClickListener(v -> processingSwitch.toggle());
        findViewById(R.id.row_translation_toggle).setOnClickListener(v -> {
            if (translationSwitch.isEnabled()) translationSwitch.toggle();
        });

        translationSwitch.setOnCheckedChangeListener((button, enabled) -> {
            TranslationSettings.setEnabled(this, enabled);
            updateSwitchLabel();
        });
        processingSwitch.setChecked(PostProcessingSettings.isEnabled(this));
        processingSwitch.setOnCheckedChangeListener((button, enabled) -> {
            PostProcessingSettings.setEnabled(this, enabled);
            updateSwitchLabel();
        });

        segLangNone.setOnClickListener(v -> selectTranslationLanguage(TranslationSettings.ORIGINAL));
        segLangEn.setOnClickListener(v -> selectTranslationLanguage(TranslationSettings.ENGLISH));
        segLangZh.setOnClickListener(v -> selectTranslationLanguage(TranslationSettings.CHINESE));

        variant = settingRow(R.id.row_variants, R.string.processing_variants, R.drawable.ic_style_text,
                v -> startActivity(new Intent(this, VariantsActivity.class)));
        commonRules = settingRow(R.id.row_common_rules, R.string.common_rules, R.drawable.ic_edit,
                v -> startActivity(new Intent(this, CommonRulesActivity.class)));
        glossary = settingRow(R.id.btn_glossary, R.string.glossary_title, R.drawable.ic_style_notebook,
                v -> startActivity(new Intent(this, GlossaryActivity.class)));

        connection = findViewById(R.id.text_connection_value);
        connectionDot = findViewById(R.id.dot_connection);
        findViewById(R.id.row_connection).setOnClickListener(v ->
                startActivity(new Intent(this, ConnectionActivity.class)));
        findViewById(R.id.btn_test_processing).setOnClickListener(v -> {
            String styleName = VariantStore.getName(this, VariantStore.getSelected(this));
            ProcessingTestSheet.forActiveSettings(styleName)
                    .show(getSupportFragmentManager(), "processing_test");
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSummaries();
    }

    private void refreshSummaries() {
        processingSwitch.setChecked(PostProcessingSettings.isEnabled(this));
        updateSwitchLabel();

        String activeStyle = VariantStore.getName(this, VariantStore.getSelected(this));
        variant.setText(getResources().getQuantityString(
                R.plurals.processing_variants_count, VariantStore.COUNT,
                activeStyle, VariantStore.COUNT));

        commonRules.setText(VariantStore.isCommonRulesModified(this)
                ? R.string.processing_rules_modified : R.string.processing_rules_default);

        int count = VariantStore.glossaryCount(this);
        glossary.setText(count == 0
                ? getString(R.string.processing_glossary_empty)
                : getResources().getQuantityString(R.plurals.processing_glossary_count, count, count));

        boolean configured = PostProcessingSettings.isConfigured(this);
        connection.setText(connectionSummary());
        connectionDot.setBackgroundTintList(ColorStateList.valueOf(
                getColor(configured ? R.color.status_ok : R.color.status_warn)));
    }

    private void selectTranslationLanguage(String code) {
        if (!TranslationSettings.available(this)) return;
        TranslationSettings.select(this, code);
        updateSwitchLabel();
    }

    private String connectionSummary() {
        if (!PostProcessingSettings.isConfigured(this)) {
            return getString(R.string.processing_connection_missing);
        }
        String host = PostProcessingSettings.hostOf(PostProcessingSettings.getEndpoint(this));
        String model = PostProcessingSettings.getModel(this);
        if (!host.isEmpty() && !model.isEmpty()) {
            return host + " · " + model;
        }
        return getString(R.string.processing_connection_set);
    }

    private void updateSwitchLabel() {
        boolean processing = processingSwitch.isChecked();
        boolean translation = TranslationSettings.featureEnabled(this);
        translationSwitch.setChecked(translation);
        translationSwitch.setEnabled(processing);
        TextView trDesc = findViewById(R.id.translation_switch_description);
        boolean showSegments = processing && translation;
        translationLangSegments.setVisibility(showSegments ? View.VISIBLE : View.GONE);
        if (!processing) {
            trDesc.setText(R.string.translation_needs_processing);
        } else if (translation) {
            String lang = TranslationSettings.selected(this);
            HomeActivity.styleSegment(segLangNone, lang.isEmpty());
            HomeActivity.styleSegment(segLangEn, TranslationSettings.ENGLISH.equals(lang));
            HomeActivity.styleSegment(segLangZh, TranslationSettings.CHINESE.equals(lang));
            if (TranslationSettings.CHINESE.equals(lang)) {
                trDesc.setText(getString(R.string.translation_enabled_lang,
                        getString(R.string.translation_chinese)));
            } else if (TranslationSettings.ENGLISH.equals(lang)) {
                trDesc.setText(getString(R.string.translation_enabled_lang,
                        getString(R.string.translation_english)));
            } else {
                trDesc.setText(R.string.translation_enable_desc);
            }
        } else {
            trDesc.setText(R.string.translation_enable_desc);
        }
        ((TextView) findViewById(R.id.processing_switch_description)).setText(processing
                ? R.string.processing_enabled_desc : R.string.processing_enable_desc);
        updateModeCards(processing, processing && translation);
    }

    private void updateModeCards(boolean processingOn, boolean translateOn) {
        int activeMode = !processingOn ? 0 : (translateOn ? 2 : 1);
        styleModeCard(modeCardRaw, iconModeRaw, txtModeRaw, activeMode == 0);
        styleModeCard(modeCardStyle, iconModeStyle, txtModeStyle, activeMode == 1);
        styleModeCard(modeCardTranslate, iconModeTranslate, txtModeTranslate, activeMode == 2);
        if (activeMode == 0) {
            txtSampleCaption.setText(R.string.processing_stays_local);
            txtSamplePreview.setText(R.string.processing_sample_raw);
        } else {
            String styleName = VariantStore.getName(this, VariantStore.getSelected(this));
            txtSampleCaption.setText(activeMode == 2
                    ? styleName + " · " + TranslationSettings.selected(this).toUpperCase(java.util.Locale.ROOT)
                    : styleName);
            txtSamplePreview.setText(R.string.processing_sample_styled);
        }
    }

    private void styleModeCard(View card, ImageView icon, TextView label, boolean active) {
        if (card == null || icon == null || label == null) return;
        if (active) {
            card.setBackgroundResource(R.drawable.bg_pill_lime);
            int ink = getColor(R.color.md_on_primary_container);
            icon.setColorFilter(ink);
            label.setTextColor(ink);
        } else {
            card.setBackground(null);
            int muted = com.google.android.material.color.MaterialColors.getColor(card,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
            icon.setColorFilter(muted);
            label.setTextColor(muted);
        }
    }

    private TextView settingRow(int id, int title, int icon, View.OnClickListener action) {
        View row = findViewById(id);
        ((ImageView) row.findViewById(R.id.setting_icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.setting_title)).setText(title);
        row.setOnClickListener(action);
        return row.findViewById(R.id.setting_value);
    }
}
