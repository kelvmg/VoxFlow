package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Locale;

/**
 * Full-height 232 dp translation picker sheet with clean vertical rows
 * (Без перевода, EN Английский, ZH Китайский) and top-bar trigger.
 */
final class TranslationPanelController {

    interface Listener {
        void onLanguageChosen(String language);
        void onClosed(View returnFocusTarget);
    }

    private final Context context;
    private final View mainPanel;
    private final View panel;
    private final View trigger;
    private final ImageView icon;
    private final TextView code;
    private final LinearLayout items;
    private final Runnable beforeOpen;
    private final Listener listener;
    private boolean open;
    private View openerView;
    // Null while the user may choose a language, empty for an untranslated session.
    private String sessionLanguage;
    private boolean effectiveProcessingAllowed = true;

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener =
            (prefs, key) -> refresh();

    TranslationPanelController(View root, View mainPanel, Runnable beforeOpen, Listener listener) {
        this.mainPanel = mainPanel;
        this.beforeOpen = beforeOpen;
        this.listener = listener;
        context = root.getContext();
        panel = root.findViewById(R.id.ime_panel_translation);
        trigger = root.findViewById(R.id.translation_trigger);
        items = root.findViewById(R.id.translation_items);
        icon = root.findViewById(R.id.translation_icon);
        code = root.findViewById(R.id.translation_code);

        addChoice(TranslationSettings.ORIGINAL, R.string.translation_none, "");
        addChoice(TranslationSettings.ENGLISH, R.string.translation_english, "EN");
        addChoice(TranslationSettings.CHINESE, R.string.translation_chinese, "ZH");

        View back = panel.findViewById(R.id.translation_back);
        Haptics.attachKeyTap(back);
        back.setOnClickListener(v -> close());
        TouchDelegateGroup touchGroup = new TouchDelegateGroup(panel);
        touchGroup.add((ViewGroup) panel, back, 44);
        touchGroup.install(panel);

        trigger.setOnClickListener(v -> {
            if (sessionLanguage != null) return;
            Haptics.keyTap(v);
            if (!open) {
                open(trigger);
            } else {
                close();
            }
        });

        root.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View view) {
                TranslationSettings.registerListener(context, settingsListener);
                refresh();
            }

            @Override
            public void onViewDetachedFromWindow(View view) {
                TranslationSettings.unregisterListener(context, settingsListener);
                closeSilently();
            }
        });
        if (root.isAttachedToWindow()) TranslationSettings.registerListener(context, settingsListener);
        refresh();
    }

    private void addChoice(String language, int nameRes, String codeLabel) {
        View row = LayoutInflater.from(context).inflate(R.layout.translation_option, items, false);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) row.getLayoutParams();
        if (items.getChildCount() != 0) {
            params.topMargin = dp(4);
        }
        items.addView(row, params);
        row.setTag(language);
        String name = context.getString(nameRes);
        row.setContentDescription(name);
        ((TextView) row.findViewById(R.id.translation_option_name)).setText(name);

        ImageView offIcon = row.findViewById(R.id.translation_off_icon);
        TextView codeView = row.findViewById(R.id.translation_option_code);
        if (codeLabel.isEmpty()) {
            offIcon.setVisibility(View.VISIBLE);
            codeView.setVisibility(View.GONE);
        } else {
            offIcon.setVisibility(View.GONE);
            codeView.setText(codeLabel);
            codeView.setVisibility(View.VISIBLE);
        }

        Haptics.attachKeyTap(row);
        row.setOnClickListener(v -> {
            if (!open) return;
            listener.onLanguageChosen(language);
        });
    }

    boolean isOpen() {
        return open;
    }

    void open(View opener) {
        if (sessionLanguage != null) return;
        beforeOpen.run();
        this.openerView = opener;
        applyWidePadding();
        setOpen(true);
    }

    void update(String sessionLanguage) {
        update(sessionLanguage, true);
    }

    void update(String sessionLanguage, boolean effectiveProcessingAllowed) {
        this.sessionLanguage = sessionLanguage;
        this.effectiveProcessingAllowed = effectiveProcessingAllowed;
        refresh();
    }

    void close() {
        if (open) {
            View target = openerView;
            openerView = null;
            setOpen(false);
            listener.onClosed(target);
        }
    }

    void closeSilently() {
        if (!open) return;
        open = false;
        openerView = null;
        panel.setVisibility(View.GONE);
    }

    private void applyWidePadding() {
        int widthPx = panel.getWidth() > 0 ? panel.getWidth()
                : context.getResources().getDisplayMetrics().widthPixels;
        boolean wide = widthPx >= dp(600);
        int hPad = dp(wide ? 60 : 10);
        panel.setPadding(hPad, dp(7), hPad, dp(10));
    }

    private void setOpen(boolean value) {
        if (open == value) return;
        open = value;
        panel.setVisibility(open ? View.VISIBLE : View.GONE);
        panel.jumpDrawablesToCurrentState();
        mainPanel.setVisibility(open ? View.INVISIBLE : View.VISIBLE);
        mainPanel.jumpDrawablesToCurrentState();
        refresh();
        if (open) {
            View title = panel.findViewById(R.id.translation_title);
            if (title != null) title.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED);
        }
    }

    void refresh() {
        boolean editable = sessionLanguage == null;
        String activeLang;
        if (!editable) {
            activeLang = sessionLanguage;
        } else {
            activeLang = (effectiveProcessingAllowed && TranslationSettings.available(context))
                    ? TranslationSettings.selected(context)
                    : TranslationSettings.ORIGINAL;
        }
        if (!editable && open) {
            open = false;
            openerView = null;
            panel.setVisibility(View.GONE);
            mainPanel.setVisibility(View.VISIBLE);
        }
        trigger.setVisibility(View.VISIBLE);
        trigger.setEnabled(editable);
        trigger.setClickable(editable);
        trigger.setAlpha(editable ? 1f : 0.72f);

        boolean original = activeLang.isEmpty();
        String upperCode = activeLang.toUpperCase(Locale.ROOT);
        code.setText(upperCode);
        code.setVisibility(original ? View.GONE : View.VISIBLE);

        int tint = context.getColor(original ? R.color.ime_text_secondary : R.color.ime_selected);
        icon.setImageResource(R.drawable.vf_translate);
        icon.setImageTintList(ColorStateList.valueOf(tint));
        code.setTextColor(tint);

        GradientDrawable trigBg = new GradientDrawable();
        trigBg.setCornerRadius(dp(11));
        trigBg.setColor(original ? Color.TRANSPARENT : context.getColor(R.color.ime_key_action_fill));
        int ripple = context.getColor(R.color.ime_pressed);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(11));
        mask.setColor(Color.WHITE);
        trigger.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                original ? null : trigBg, mask));

        int selectedBg = context.getColor(R.color.ime_selected_bg);
        int selectedInk = context.getColor(R.color.ime_selected);
        int normalInk = context.getColor(R.color.ime_text);

        for (int i = 0; i < items.getChildCount(); i++) {
            View row = items.getChildAt(i);
            boolean current = activeLang.equals(row.getTag());
            row.setSelected(current);
            GradientDrawable rowBg = new GradientDrawable();
            rowBg.setCornerRadius(dp(12));
            rowBg.setColor(current ? selectedBg : Color.TRANSPARENT);
            GradientDrawable rowMask = new GradientDrawable();
            rowMask.setCornerRadius(dp(12));
            rowMask.setColor(Color.WHITE);
            row.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                    current ? rowBg : null, rowMask));

            int rowInk = current ? selectedInk : normalInk;
            ((TextView) row.findViewById(R.id.translation_option_name)).setTextColor(rowInk);
            ((TextView) row.findViewById(R.id.translation_option_code)).setTextColor(rowInk);
            ((ImageView) row.findViewById(R.id.translation_off_icon))
                    .setImageTintList(ColorStateList.valueOf(rowInk));
            row.findViewById(R.id.translation_check).setVisibility(current ? View.VISIBLE : View.GONE);

            if (current) {
                trigger.setContentDescription(context.getString(R.string.translation_language)
                        + ", " + row.getContentDescription());
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
