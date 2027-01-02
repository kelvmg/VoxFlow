package dev.voxflow.app;

import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.snackbar.Snackbar;

/**
 * Entry point for dictation text processing and translation preferences.
 * Uses one single 3-mode control (As is / Style / Translate) routed through
 * explicit recipient consent before enabling any server transmission.
 */
public class ProcessingActivity extends AppCompatActivity {
    private android.widget.LinearLayout modeCardsContainer;
    private android.widget.LinearLayout modeCardRaw;
    private android.widget.LinearLayout modeCardStyle;
    private android.widget.LinearLayout modeCardTranslate;
    private ImageView iconModeRaw;
    private ImageView iconModeStyle;
    private ImageView iconModeTranslate;
    private TextView txtModeRaw;
    private TextView txtModeStyle;
    private TextView txtModeTranslate;
    private TextView txtSampleCaption;
    private TextView txtSamplePreview;
    private View translationLangSegments;
    private TextView segLangEn;
    private TextView segLangZh;
    private View rowTextSettingsToggle;
    private TextView txtTextSettingsSummary;
    private ImageView iconTextSettingsChevron;
    private View groupTextSettings;
    private boolean localTextSettingsExpanded = false;
    private TextView variant;
    private TextView commonRules;
    private TextView glossary;
    private TextView appStyles;
    private TextView connection;
    private View connectionDot;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_processing);
        if (state != null) {
            localTextSettingsExpanded = state.getBoolean("local_text_settings_expanded", false);
        }
        findViewById(R.id.btn_back).setOnClickListener(v -> finish());
        findViewById(R.id.btn_profile_menu).setOnClickListener(v ->
                ProfileTransferSheet.create().show(getSupportFragmentManager(), ProfileTransferSheet.RESULT));
        getSupportFragmentManager().setFragmentResultListener(ProfileTransferSheet.RESULT, this, (k, res) -> {
            refreshSummaries();
            String msg = res.getString(ProfileTransferSheet.MESSAGE, "");
            if (!msg.isEmpty()) {
                Snackbar.make(findViewById(android.R.id.content), msg, Snackbar.LENGTH_SHORT).show();
            }
        });

        modeCardsContainer = findViewById(R.id.mode_cards_container);
        modeCardRaw = findViewById(R.id.mode_card_raw);
        modeCardStyle = findViewById(R.id.mode_card_style);
        modeCardTranslate = findViewById(R.id.mode_card_translate);
        iconModeRaw = findViewById(R.id.icon_mode_raw);
        iconModeStyle = findViewById(R.id.icon_mode_style);
        iconModeTranslate = findViewById(R.id.icon_mode_translate);
        txtModeRaw = findViewById(R.id.txt_mode_raw);
        txtModeStyle = findViewById(R.id.txt_mode_style);
        txtModeTranslate = findViewById(R.id.txt_mode_translate);
        applyResponsiveModeLayout();
        txtSampleCaption = findViewById(R.id.txt_sample_caption);
        txtSamplePreview = findViewById(R.id.txt_sample_preview);
        translationLangSegments = findViewById(R.id.translation_lang_segments);
        segLangEn = findViewById(R.id.seg_lang_en);
        segLangZh = findViewById(R.id.seg_lang_zh);
        rowTextSettingsToggle = findViewById(R.id.row_text_settings_toggle);
        txtTextSettingsSummary = findViewById(R.id.txt_text_settings_summary);
        iconTextSettingsChevron = findViewById(R.id.icon_text_settings_chevron);
        groupTextSettings = findViewById(R.id.group_text_settings);

        modeCardRaw.setOnClickListener(v -> {
            Haptics.keyTap(v);
            PostProcessingSettings.setLocalMode(this);
            refreshSummaries();
        });
        modeCardStyle.setOnClickListener(v -> {
            Haptics.keyTap(v);
            requestStyleMode();
        });
        modeCardTranslate.setOnClickListener(v -> {
            Haptics.keyTap(v);
            requestTranslateMode();
        });
        findViewById(R.id.btn_sample_compare).setOnClickListener(v -> {
            Haptics.keyTap(v);
            showCompareDialog();
        });

        segLangEn.setOnClickListener(v -> {
            Haptics.keyTap(v);
            selectOrConsentTranslationLanguage(TranslationSettings.ENGLISH);
        });
        segLangZh.setOnClickListener(v -> {
            Haptics.keyTap(v);
            selectOrConsentTranslationLanguage(TranslationSettings.CHINESE);
        });

        rowTextSettingsToggle.setOnClickListener(v -> {
            Haptics.keyTap(v);
            localTextSettingsExpanded = !localTextSettingsExpanded;
            updateTextSettingsVisibility(activeMode());
        });

        variant = settingRow(R.id.row_variants, R.string.processing_variants, R.drawable.ic_style_text,
                v -> startActivity(new Intent(this, VariantsActivity.class)));
        commonRules = settingRow(R.id.row_common_rules, R.string.common_rules, R.drawable.ic_edit,
                v -> startActivity(new Intent(this, CommonRulesActivity.class)));
        glossary = settingRow(R.id.btn_glossary, R.string.glossary_title, R.drawable.ic_style_notebook,
                v -> startActivity(new Intent(this, GlossaryActivity.class)));
        appStyles = settingRow(R.id.row_app_styles, R.string.app_styles_title, R.drawable.ic_style_list,
                v -> startActivity(new Intent(this, AppStyleRulesActivity.class)));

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
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("local_text_settings_expanded", localTextSettingsExpanded);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshSummaries();
    }

    private int activeMode() {
        if (!PostProcessingSettings.isEnabled(this)) return 0;
        if (TranslationSettings.available(this) && !TranslationSettings.selected(this).isEmpty()) {
            return 2;
        }
        return 1;
    }

    private void requestStyleMode() {
        if (!PostProcessingSettings.isConfigured(this)) {
            showServerRequiredDialog();
            return;
        }
        String recipient = PostProcessingSettings.recipientKey(this);
        if (PostProcessingSettings.hasProcessingConsentFor(this, recipient)) {
            PostProcessingSettings.enableProcessingMode(this, recipient);
            refreshSummaries();
            return;
        }
        String host = PostProcessingSettings.displayHost(this);
        String model = PostProcessingSettings.getModel(this);
        int glossaryCount = VariantStore.glossaryCount(this);
        String body = getString(R.string.processing_consent_style_body, host, model);
        if (glossaryCount > 0) {
            body = body + "\n\n" + getString(R.string.processing_consent_glossary_count, glossaryCount);
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.processing_consent_style_title)
                .setMessage(body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.ime_consent_enable, (d, w) -> {
                    if (!PostProcessingSettings.enableProcessingMode(this, recipient)) {
                        Snackbar.make(findViewById(android.R.id.content),
                                R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                    }
                    refreshSummaries();
                })
                .show();
    }

    private void requestTranslateMode() {
        if (!PostProcessingSettings.isConfigured(this)) {
            showServerRequiredDialog();
            return;
        }
        String currentLang = TranslationSettings.selected(this);
        if (TranslationSettings.available(this) && !currentLang.isEmpty()) {
            refreshSummaries();
            return;
        }
        // Always let the user explicitly pick target language first, then confirm server consent.
        final String[] codes = { TranslationSettings.ENGLISH, TranslationSettings.CHINESE };
        final String[] labels = {
                getString(R.string.translation_english) + " (EN)",
                getString(R.string.translation_chinese) + " (ZH)"
        };
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.processing_choose_language_title)
                .setItems(labels, (d, which) -> selectOrConsentTranslationLanguage(codes[which]))
                .setNegativeButton(R.string.variant_cancel, null)
                .show();
    }

    private void selectOrConsentTranslationLanguage(String language) {
        if (!PostProcessingSettings.isConfigured(this)) {
            showServerRequiredDialog();
            return;
        }
        String recipient = PostProcessingSettings.recipientKey(this);
        if (PostProcessingSettings.hasProcessingConsentFor(this, recipient)
                && PostProcessingSettings.hasTranslationConsentFor(this, recipient)) {
            PostProcessingSettings.enableTranslationMode(this, recipient, language);
            refreshSummaries();
            return;
        }
        String host = PostProcessingSettings.displayHost(this);
        String model = PostProcessingSettings.getModel(this);
        String langName = TranslationSettings.CHINESE.equals(language)
                ? getString(R.string.translation_chinese)
                : getString(R.string.translation_english);
        int glossaryCount = VariantStore.glossaryCount(this);
        String body = getString(R.string.processing_consent_translate_body, langName, host, model);
        if (glossaryCount > 0) {
            body = body + "\n\n" + getString(R.string.processing_consent_glossary_count, glossaryCount);
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.processing_consent_translate_title)
                .setMessage(body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.ime_consent_enable, (d, w) -> {
                    if (!PostProcessingSettings.enableTranslationMode(this, recipient, language)) {
                        Snackbar.make(findViewById(android.R.id.content),
                                R.string.ai_recipient_changed_abort, Snackbar.LENGTH_LONG).show();
                    }
                    refreshSummaries();
                })
                .show();
    }

    private void showServerRequiredDialog() {
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.processing_server_required_title)
                .setMessage(R.string.processing_server_required_body)
                .setNegativeButton(R.string.variant_cancel, null)
                .setPositiveButton(R.string.processing_open_connection,
                        (d, w) -> startActivity(new Intent(this, ConnectionActivity.class)))
                .show();
    }

    private void showCompareDialog() {
        int mode = activeMode();
        StringBuilder msg = new StringBuilder();
        msg.append(getString(R.string.processing_mode_raw)).append(":\n")
                .append(getString(R.string.processing_sample_raw))
                .append("\n\n")
                .append(getString(R.string.processing_mode_style)).append(":\n")
                .append(getString(R.string.processing_sample_styled));
        if (mode == 2) {
            String lang = TranslationSettings.selected(this);
            String translated = TranslationSettings.CHINESE.equals(lang)
                    ? getString(R.string.processing_sample_translated_zh)
                    : getString(R.string.processing_sample_translated_en);
            msg.append("\n\n")
                    .append(getString(R.string.processing_mode_translate))
                    .append(" (").append(lang.toUpperCase(java.util.Locale.ROOT)).append("):\n")
                    .append(translated);
        }
        new MaterialAlertDialogBuilder(this)
                .setTitle(R.string.processing_compare_action)
                .setMessage(msg.toString())
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private void refreshSummaries() {
        int mode = activeMode();
        updateModeCards(mode);
        updateTextSettingsVisibility(mode);

        String activeStyle = VariantStore.getName(this, VariantStore.getSelected(this));
        variant.setText(getResources().getQuantityString(
                R.plurals.processing_variants_count, VariantStore.COUNT,
                activeStyle, VariantStore.COUNT));

        commonRules.setText(VariantStore.isCommonRulesModified(this)
                ? R.string.processing_rules_modified : R.string.processing_rules_default);

        int count = VariantStore.glossaryCount(this);
        String glossaryText = count == 0
                ? getString(R.string.processing_glossary_empty)
                : getResources().getQuantityString(R.plurals.processing_glossary_count, count, count);
        glossary.setText(glossaryText);
        if (appStyles != null) {
            int rulesCount = AppStyleRules.count(this);
            appStyles.setText(rulesCount == 0
                    ? getString(R.string.app_styles_none)
                    : getString(R.string.app_styles_count, rulesCount));
        }
        if (txtTextSettingsSummary != null) {
            txtTextSettingsSummary.setText(activeStyle + " · " + glossaryText);
        }

        boolean configured = PostProcessingSettings.isConfigured(this);
        connection.setText(connectionSummary());
        connectionDot.setBackgroundTintList(ColorStateList.valueOf(
                getColor(configured ? R.color.status_ok : R.color.status_warn)));
    }

    private void updateTextSettingsVisibility(int mode) {
        if (mode == 0) {
            rowTextSettingsToggle.setVisibility(View.VISIBLE);
            groupTextSettings.setVisibility(localTextSettingsExpanded ? View.VISIBLE : View.GONE);
            if (iconTextSettingsChevron != null) {
                iconTextSettingsChevron.setRotation(localTextSettingsExpanded ? 180f : 0f);
            }
        } else {
            rowTextSettingsToggle.setVisibility(View.GONE);
            groupTextSettings.setVisibility(View.VISIBLE);
        }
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

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyResponsiveModeLayout(newConfig);
    }

    private void applyResponsiveModeLayout() {
        applyResponsiveModeLayout(getResources().getConfiguration());
    }

    void applyResponsiveModeLayout(android.content.res.Configuration cfg) {
        if (cfg == null) return;
        LayoutWidthHelper.applyToFirstScrollContent(findViewById(android.R.id.content), cfg, 16);
        if (modeCardsContainer == null) return;
        boolean stackVertically = cfg.screenWidthDp < 360 || cfg.fontScale >= 1.25f;
        float density = getResources().getDisplayMetrics().density;
        int padH = Math.round((stackVertically ? 14 : 8) * density);
        int padV = Math.round((stackVertically ? 12 : 8) * density);
        int gap = Math.round(6 * density);
        int iconGap = Math.round((stackVertically ? 12 : 4) * density);
        int minH = Math.round((stackVertically ? 48 : 68) * density);

        modeCardsContainer.setOrientation(stackVertically
                ? android.widget.LinearLayout.VERTICAL
                : android.widget.LinearLayout.HORIZONTAL);

        android.widget.LinearLayout[] cards = { modeCardRaw, modeCardStyle, modeCardTranslate };
        TextView[] labels = { txtModeRaw, txtModeStyle, txtModeTranslate };
        for (int i = 0; i < cards.length; i++) {
            android.widget.LinearLayout card = cards[i];
            TextView lbl = labels[i];
            if (card == null || lbl == null) continue;
            android.widget.LinearLayout.LayoutParams lp;
            if (stackVertically) {
                card.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                card.setGravity(android.view.Gravity.CENTER_VERTICAL);
                lp = new android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT);
                lp.topMargin = i > 0 ? gap : 0;
            } else {
                card.setOrientation(android.widget.LinearLayout.VERTICAL);
                card.setGravity(android.view.Gravity.CENTER);
                lp = new android.widget.LinearLayout.LayoutParams(
                        0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
                lp.setMarginStart(i == 1 ? gap : 0);
                lp.setMarginEnd(i == 1 ? gap : 0);
            }
            card.setLayoutParams(lp);
            card.setMinimumHeight(minH);
            card.setPadding(padH, padV, padH, padV);
            android.widget.LinearLayout.LayoutParams lblLp =
                    (android.widget.LinearLayout.LayoutParams) lbl.getLayoutParams();
            if (stackVertically) {
                lblLp.topMargin = 0;
                lblLp.setMarginStart(iconGap);
            } else {
                lblLp.topMargin = iconGap;
                lblLp.setMarginStart(0);
            }
            lbl.setLayoutParams(lblLp);
        }
    }

    private void updateModeCards(int activeMode) {
        styleModeCard(modeCardRaw, iconModeRaw, txtModeRaw, activeMode == 0);
        styleModeCard(modeCardStyle, iconModeStyle, txtModeStyle, activeMode == 1);
        styleModeCard(modeCardTranslate, iconModeTranslate, txtModeTranslate, activeMode == 2);
        translationLangSegments.setVisibility(activeMode == 2 ? View.VISIBLE : View.GONE);
        if (activeMode == 0) {
            txtSampleCaption.setText(R.string.processing_stays_local);
            txtSamplePreview.setText(R.string.processing_sample_raw);
        } else if (activeMode == 1) {
            String styleName = VariantStore.getName(this, VariantStore.getSelected(this));
            txtSampleCaption.setText(styleName);
            txtSamplePreview.setText(R.string.processing_sample_styled);
        } else {
            String styleName = VariantStore.getName(this, VariantStore.getSelected(this));
            String lang = TranslationSettings.selected(this);
            HomeActivity.styleSegment(segLangEn, TranslationSettings.ENGLISH.equals(lang));
            HomeActivity.styleSegment(segLangZh, TranslationSettings.CHINESE.equals(lang));
            txtSampleCaption.setText(styleName + " · " + lang.toUpperCase(java.util.Locale.ROOT));
            txtSamplePreview.setText(TranslationSettings.CHINESE.equals(lang)
                    ? R.string.processing_sample_translated_zh
                    : R.string.processing_sample_translated_en);
        }
    }

    private void styleModeCard(View card, ImageView icon, TextView label, boolean active) {
        if (card == null || icon == null || label == null) return;
        card.setSelected(active);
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
