package dev.voxflow.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * Full-height 232 dp inline sheet controller for:
 * - Processing mode selector ("Обработка текста": local vs server)
 * - Keyboard settings menu ("Клавиатура": mode, style, translation, Open VoxFlow)
 * - Explicit server/translation consent (3 cases with sanitized host & model, scrollable body, pinned buttons)
 * - All 10 structured error & recovery panels (speech, error, failed, moved, deferred,
 *   noModel, permission, micBusy, streamMissing, noServer)
 */
final class ImeSheetController {

    enum SheetKind {
        NONE,
        NET,
        SETTINGS,
        CONSENT,
        SPEECH,
        ERROR,
        FAILED,
        MOVED,
        DEFERRED,
        NO_MODEL,
        PERMISSION,
        MIC_BUSY,
        STREAM_MISSING,
        NO_SERVER
    }

    enum ConsentMode {
        PROCESSING_ONLY,
        TRANSLATION_ONLY,
        PROCESSING_AND_TRANSLATION
    }

    interface Host {
        void onSheetClosed(View returnFocusTarget);
        void onSelectLocalOnly();
        void onRequestServerProcessing();
        void onOpenStylesFromSettings();
        void onOpenTranslationFromSettings();
        void onOpenNetFromSettings();
        void onOpenAppHome();
        void onOpenModels();
        void onRequestMicPermission();
        void onOpenServerConfig();
        void onConsentConfirmed(ConsentMode mode, String expectedRecipient, int styleIndex, String language);
        void onSwitchToLetters();
        void onStartNewRecording();
        void onKeepExistingText();
        void onRetryCurrentFailure();
        void onCancelDeferredCommit();
    }

    private final Context context;
    private final FrameLayout container;
    private final View mainPanel;
    private final Host host;
    private SheetKind activeKind = SheetKind.NONE;
    private View openerView;

    ImeSheetController(Context context, FrameLayout container, View mainPanel, Host host) {
        this.context = context;
        this.container = container;
        this.mainPanel = mainPanel;
        this.host = host;
    }

    boolean isOpen() {
        return activeKind != SheetKind.NONE && container.getVisibility() == View.VISIBLE;
    }

    SheetKind getActiveKind() {
        return activeKind;
    }

    void close() {
        if (activeKind == SheetKind.NONE) return;
        activeKind = SheetKind.NONE;
        container.removeAllViews();
        container.setVisibility(View.GONE);
        mainPanel.setVisibility(View.VISIBLE);
        View target = openerView;
        openerView = null;
        host.onSheetClosed(target);
    }

    void closeSilently() {
        activeKind = SheetKind.NONE;
        openerView = null;
        container.removeAllViews();
        container.setVisibility(View.GONE);
    }

    void showNetSheet(View opener) {
        showNetSheet(opener, PostProcessingSettings.isEnabled(context));
    }

    void showNetSheet(View opener, boolean netOn) {
        openBase(SheetKind.NET, opener, false);
        LinearLayout root = buildSheetFrame(context.getString(R.string.ime_sheet_net_title), 0, true);

        LinearLayout choices = new LinearLayout(context);
        choices.setOrientation(LinearLayout.VERTICAL);
        choices.addView(buildChoiceRow(R.drawable.vf_local,
                context.getString(R.string.ime_mode_local_only), !netOn, host::onSelectLocalOnly),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        LinearLayout.LayoutParams secondLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        secondLp.topMargin = dp(4);
        choices.addView(buildChoiceRow(R.drawable.vf_cloud,
                context.getString(R.string.ime_mode_on_server), netOn, host::onRequestServerProcessing),
                secondLp);
        root.addView(choices, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        TextView hint = new TextView(context);
        hint.setText(R.string.ime_sheet_net_hint);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
        hint.setTextColor(context.getColor(R.color.ime_text_secondary));
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.setMargins(dp(6), dp(6), dp(6), dp(2));
        root.addView(hint, hintLp);

        mount(root);
    }

    void showSettingsSheet(View opener) {
        showSettingsSheet(opener, PostProcessingSettings.isEnabled(context), VariantStore.getSelected(context));
    }

    void showSettingsSheet(View opener, boolean netOn, int selectedStyle) {
        openBase(SheetKind.SETTINGS, opener, false);
        LinearLayout root = buildSheetFrame(context.getString(R.string.ime_sheet_settings_title), 0, true);
        StyleIcon styleIcon = VariantStore.getIcon(context, selectedStyle);
        String styleName = VariantStore.getName(context, selectedStyle);
        String activeLang = (netOn && TranslationSettings.available(context))
                ? TranslationSettings.selected(context) : TranslationSettings.ORIGINAL;
        String langLabel = TranslationSettings.ENGLISH.equals(activeLang)
                ? context.getString(R.string.translation_english)
                : TranslationSettings.CHINESE.equals(activeLang)
                ? context.getString(R.string.translation_chinese)
                : context.getString(R.string.translation_none);

        LinearLayout list = new LinearLayout(context);
        list.setOrientation(LinearLayout.VERTICAL);
        list.addView(buildChoiceRow(netOn ? R.drawable.vf_cloud : R.drawable.vf_local,
                context.getString(netOn ? R.string.ime_mode_server_short : R.string.ime_mode_local_only),
                false, host::onOpenNetFromSettings), rowWeightLp(0));
        list.addView(buildChoiceRow(styleIcon != null ? styleIcon.drawable : R.drawable.vf_palette,
                styleName, false, host::onOpenStylesFromSettings), rowWeightLp(2));
        list.addView(buildChoiceRow(R.drawable.vf_translate, langLabel,
                false, host::onOpenTranslationFromSettings), rowWeightLp(2));
        list.addView(buildChoiceRow(R.drawable.vf_settings,
                context.getString(R.string.ime_sheet_open_app),
                false, host::onOpenAppHome), rowWeightLp(2));
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        mount(root);
    }

    void showConsentSheet(View opener, ConsentMode mode, int pendingStyle, String pendingLanguage) {
        String hostName = PostProcessingSettings.displayHost(context);
        String modelName = PostProcessingSettings.getModel(context);
        String expectedRecipient = PostProcessingSettings.recipientKey(context);
        if (expectedRecipient.isEmpty()) {
            showIssueSheet(SheetKind.NO_SERVER, opener, null);
            return;
        }
        openBase(SheetKind.CONSENT, opener, false);

        String langAcc = TranslationSettings.CHINESE.equals(pendingLanguage)
                ? context.getString(R.string.ime_lang_acc_zh)
                : context.getString(R.string.ime_lang_acc_en);
        String title;
        int bodyRes;
        if (mode == ConsentMode.PROCESSING_ONLY) {
            title = context.getString(R.string.ime_consent_processing_title);
            bodyRes = R.string.ime_consent_body_processing;
        } else if (mode == ConsentMode.TRANSLATION_ONLY) {
            title = context.getString(R.string.ime_consent_translation_title, langAcc);
            bodyRes = R.string.ime_consent_body_translation;
        } else {
            title = context.getString(R.string.ime_consent_both_title, langAcc);
            bodyRes = R.string.ime_consent_body_both;
        }

        LinearLayout root = buildSheetFrame(title, 0, false);

        ScrollView scroller = new ScrollView(context);
        scroller.setFillViewport(true);
        LinearLayout bodyCol = new LinearLayout(context);
        bodyCol.setOrientation(LinearLayout.VERTICAL);
        bodyCol.setPadding(dp(5), dp(2), dp(5), dp(6));

        TextView recipientView = new TextView(context);
        recipientView.setText(context.getString(R.string.ime_consent_recipient, hostName, modelName));
        recipientView.setTextColor(context.getColor(R.color.ime_text));
        recipientView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        recipientView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        bodyCol.addView(recipientView);

        TextView bodyView = new TextView(context);
        bodyView.setText(bodyRes);
        bodyView.setTextColor(context.getColor(R.color.ime_text_secondary));
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        bodyView.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(4);
        bodyCol.addView(bodyView, bLp);

        scroller.addView(bodyCol);
        root.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout answers = buildAnswerBar(
                context.getString(R.string.ime_cancel), 0, this::close,
                context.getString(R.string.ime_consent_enable), 0,
                () -> host.onConsentConfirmed(mode, expectedRecipient, pendingStyle, pendingLanguage));
        root.addView(answers);
        mount(root);
    }

    void showIssueSheet(SheetKind kind, View opener, String customReason) {
        openBase(kind, opener, true);
        int headerIcon = kind == SheetKind.DEFERRED ? R.drawable.vf_history : R.drawable.vf_warn;
        String title;
        String body;
        String leftText = null;
        Runnable leftAction = null;
        String rightText = null;
        int rightIcon = 0;
        Runnable rightAction = null;

        switch (kind) {
            case SPEECH:
                title = context.getString(R.string.ime_err_speech_title);
                body = context.getString(R.string.ime_err_speech_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_record);
                rightIcon = R.drawable.vf_record;
                rightAction = host::onStartNewRecording;
                break;
            case ERROR:
                title = customReason != null && !customReason.isEmpty()
                        ? customReason : context.getString(R.string.ime_err_server_title);
                body = context.getString(R.string.ime_err_server_body);
                leftText = context.getString(R.string.ime_btn_keep);
                leftAction = host::onKeepExistingText;
                rightText = context.getString(R.string.ime_btn_retry);
                rightIcon = R.drawable.vf_refresh;
                rightAction = host::onRetryCurrentFailure;
                break;
            case FAILED:
                title = context.getString(R.string.ime_err_translate_title);
                body = context.getString(R.string.ime_err_translate_body);
                leftText = context.getString(R.string.ime_btn_keep);
                leftAction = host::onKeepExistingText;
                rightText = context.getString(R.string.ime_btn_retry);
                rightIcon = R.drawable.vf_refresh;
                rightAction = host::onRetryCurrentFailure;
                break;
            case MOVED:
                title = context.getString(R.string.ime_err_moved_title);
                body = context.getString(R.string.ime_err_moved_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_record);
                rightIcon = R.drawable.vf_record;
                rightAction = host::onStartNewRecording;
                break;
            case DEFERRED:
                title = context.getString(R.string.ime_err_deferred_title);
                body = context.getString(R.string.ime_err_deferred_body);
                leftText = context.getString(R.string.ime_cancel);
                leftAction = host::onCancelDeferredCommit;
                break;
            case NO_MODEL:
                title = context.getString(R.string.ime_err_no_model_title);
                body = context.getString(R.string.ime_err_no_model_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_to_models);
                rightAction = host::onOpenModels;
                break;
            case PERMISSION:
                title = context.getString(R.string.ime_err_permission_title);
                body = context.getString(R.string.ime_err_permission_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_allow_mic);
                rightAction = host::onRequestMicPermission;
                break;
            case MIC_BUSY:
                title = context.getString(R.string.ime_err_mic_busy_title);
                body = context.getString(R.string.ime_err_mic_busy_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_retry);
                rightAction = host::onStartNewRecording;
                break;
            case STREAM_MISSING:
                title = context.getString(R.string.ime_err_stream_missing_title);
                body = context.getString(R.string.ime_err_stream_missing_body);
                leftText = context.getString(R.string.ime_btn_to_letters);
                leftAction = host::onSwitchToLetters;
                rightText = context.getString(R.string.ime_btn_to_models);
                rightAction = host::onOpenModels;
                break;
            case NO_SERVER:
            default:
                title = context.getString(R.string.ime_err_no_server_title);
                body = context.getString(R.string.ime_err_no_server_body);
                leftText = context.getString(R.string.ime_btn_local);
                leftAction = host::onSelectLocalOnly;
                rightText = context.getString(R.string.ime_btn_configure);
                rightAction = host::onOpenServerConfig;
                break;
        }

        LinearLayout root = buildSheetFrame(title, headerIcon, false);
        ScrollView scroller = new ScrollView(context);
        scroller.setFillViewport(true);
        TextView bodyView = new TextView(context);
        bodyView.setText(body);
        bodyView.setTextColor(context.getColor(R.color.ime_text_secondary));
        bodyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        bodyView.setLineSpacing(dp(2), 1f);
        bodyView.setPadding(dp(6), dp(6), dp(6), dp(8));
        scroller.addView(bodyView);
        root.addView(scroller, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.addView(buildAnswerBar(leftText, 0, leftAction, rightText, rightIcon, rightAction));
        mount(root);
    }

    private void openBase(SheetKind kind, View opener, boolean problemPadding) {
        this.activeKind = kind;
        this.openerView = opener;
        int widthPx = container.getWidth() > 0 ? container.getWidth()
                : context.getResources().getDisplayMetrics().widthPixels;
        boolean wide = widthPx >= dp(600);
        int hPad = dp(wide ? (problemPadding ? 56 : 60) : (problemPadding ? 12 : 10));
        int topPad = dp(problemPadding ? 16 : 7);
        int botPad = dp(problemPadding ? 14 : 10);
        container.setPadding(hPad, topPad, hPad, botPad);
    }

    private void mount(LinearLayout root) {
        container.removeAllViews();
        container.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        mainPanel.setVisibility(View.INVISIBLE);
        container.setVisibility(View.VISIBLE);
        if (root.getChildCount() > 0) {
            root.getChildAt(0).sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
    }

    private LinearLayout buildSheetFrame(String title, int leadingIconRes, boolean showClose) {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(context);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(40));

        if (leadingIconRes != 0) {
            ImageView iv = new ImageView(context);
            iv.setImageResource(leadingIconRes);
            iv.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.ime_warning)));
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(22), dp(22));
            ivLp.setMarginEnd(dp(10));
            header.addView(iv, ivLp);
        }

        TextView tv = new TextView(context);
        tv.setText(title);
        tv.setTextColor(context.getColor(R.color.ime_text));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setMaxLines(2);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (leadingIconRes == 0) tvLp.setMarginStart(dp(5));
        header.addView(tv, tvLp);

        if (showClose) {
            ImageView close = new ImageView(context);
            close.setImageResource(R.drawable.vf_close);
            close.setImageTintList(ColorStateList.valueOf(context.getColor(R.color.ime_text)));
            close.setPadding(dp(9), dp(9), dp(9), dp(9));
            close.setClickable(true);
            close.setFocusable(true);
            close.setContentDescription(context.getString(R.string.ime_sheet_close));
            Haptics.attachKeyTap(close);
            close.setOnClickListener(v -> close());
            header.addView(close, new LinearLayout.LayoutParams(dp(40), dp(40)));
        }

        root.addView(header, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return root;
    }

    private View buildChoiceRow(int iconRes, String label, boolean selected, Runnable onClick) {
        int bgColor = context.getColor(selected ? R.color.ime_selected_bg : R.color.ime_key_action_fill);
        int inkColor = context.getColor(selected ? R.color.ime_selected : R.color.ime_text);
        int ripple = context.getColor(R.color.ime_pressed);

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(14), dp(6), dp(14), dp(6));
        row.setClickable(true);
        row.setFocusable(true);
        row.setSelected(selected);

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(selected ? bgColor : Color.TRANSPARENT);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(12));
        mask.setColor(Color.WHITE);
        row.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), selected ? bg : null, mask));

        ImageView iv = new ImageView(context);
        iv.setImageResource(iconRes);
        iv.setImageTintList(ColorStateList.valueOf(inkColor));
        iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        ivLp.setMarginEnd(dp(12));
        row.addView(iv, ivLp);

        TextView tv = new TextView(context);
        tv.setText(label);
        tv.setTextColor(inkColor);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (selected) {
            ImageView tick = new ImageView(context);
            tick.setImageResource(R.drawable.vf_check);
            tick.setImageTintList(ColorStateList.valueOf(inkColor));
            tick.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(tick, new LinearLayout.LayoutParams(dp(18), dp(18)));
        }

        row.setContentDescription(label);
        Haptics.attachKeyTap(row);
        row.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return row;
    }

    private LinearLayout buildAnswerBar(String leftText, int leftIcon, Runnable leftAction,
                                        String rightText, int rightIcon, Runnable rightAction) {
        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(6);
        bar.setLayoutParams(barLp);

        if (leftText != null) {
            bar.addView(buildActionButton(leftText, leftIcon, false, leftAction),
                    new LinearLayout.LayoutParams(0, dp(46), 1f));
        }
        if (rightText != null) {
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(0, dp(46), 1f);
            if (leftText != null) rLp.setMarginStart(dp(8));
            bar.addView(buildActionButton(rightText, rightIcon, true, rightAction), rLp);
        }
        return bar;
    }

    private View buildActionButton(String text, int iconRes, boolean accent, Runnable onClick) {
        int fill = context.getColor(accent ? R.color.ime_accent : R.color.ime_key_action_fill);
        int fg = context.getColor(accent ? R.color.ime_on_accent : R.color.ime_text);
        int outline = context.getColor(R.color.ime_accent_outline);
        int ripple = context.getColor(R.color.ime_pressed);

        LinearLayout btn = new LinearLayout(context);
        btn.setOrientation(LinearLayout.HORIZONTAL);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(dp(8), 0, dp(8), 0);
        btn.setClickable(true);
        btn.setFocusable(true);
        btn.setContentDescription(text);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(12));
        if (accent && Color.alpha(outline) > 0) {
            bg.setStroke(dp(1), outline);
        }
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), bg, null));

        if (iconRes != 0) {
            ImageView iv = new ImageView(context);
            iv.setImageResource(iconRes);
            iv.setImageTintList(ColorStateList.valueOf(fg));
            iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams ivLp = new LinearLayout.LayoutParams(dp(19), dp(19));
            ivLp.setMarginEnd(dp(6));
            btn.addView(iv, ivLp);
        }

        TextView tv = new TextView(context);
        tv.setText(text);
        tv.setTextColor(fg);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        tv.setMaxLines(1);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        btn.addView(tv);

        Haptics.attachKeyTap(btn);
        btn.setOnClickListener(v -> {
            if (onClick != null) onClick.run();
        });
        return btn;
    }

    private LinearLayout.LayoutParams rowWeightLp(int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        if (topMarginDp > 0) lp.topMargin = dp(topMarginDp);
        return lp;
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
