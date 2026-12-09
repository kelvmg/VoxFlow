package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

import java.util.Locale;

/**
 * Translation T3 panel: shares the same 178dp slot above the unified bottom bar
 * as {@link StylePanelController}, with a monochrome header trigger and vector
 * flag tiles inside the panel.
 */
final class TranslationPanelController {
    private final Context context;
    private final View mainPanel;
    private final View panel;
    private final View trigger;
    private final ImageView icon;
    private final TextView code;
    private final ImageView arrow;
    private final TextView statusBadge;
    private final LinearLayout items;
    private boolean open;
    // Null while the user may choose a language, empty for an untranslated session.
    private String sessionLanguage;

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener =
            (prefs, key) -> refresh();

    TranslationPanelController(View root, View mainPanel, Runnable beforeOpen) {
        this.mainPanel = mainPanel;
        context = root.getContext();
        panel = root.findViewById(R.id.ime_panel_translation);
        trigger = root.findViewById(R.id.translation_trigger);
        items = root.findViewById(R.id.translation_items);
        icon = root.findViewById(R.id.translation_icon);
        code = root.findViewById(R.id.translation_code);
        arrow = root.findViewById(R.id.translation_arrow);
        statusBadge = root.findViewById(R.id.translation_status_badge);

        addChoice(TranslationSettings.ORIGINAL, R.string.translation_none_short, R.string.translation_none, 0);
        addChoice(TranslationSettings.CHINESE, R.string.translation_chinese, R.string.translation_chinese, R.drawable.ic_flag_cn);
        addChoice(TranslationSettings.ENGLISH, R.string.translation_english, R.string.translation_english, R.drawable.ic_flag_gb);

        View back = panel.findViewById(R.id.translation_back);
        Haptics.attachKeyTap(back);
        back.setOnClickListener(v -> close());
        TouchDelegateGroup touchGroup = new TouchDelegateGroup(panel);
        touchGroup.add((ViewGroup) panel, back, 44);
        touchGroup.install(panel);

        trigger.setOnClickListener(v -> {
            if (sessionLanguage != null || !TranslationSettings.available(context)) return;
            Haptics.keyTap(v);
            if (!open) {
                beforeOpen.run();
                setOpen(true);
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
                close();
            }
        });
        if (root.isAttachedToWindow()) TranslationSettings.registerListener(context, settingsListener);
        refresh();
    }

    private void addChoice(String language, int shortNameRes, int fullNameRes, int flagDrawableRes) {
        View tile = LayoutInflater.from(context).inflate(R.layout.translation_option, items, false);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) tile.getLayoutParams();
        if (items.getChildCount() != 0) {
            params.setMarginStart(context.getResources().getDimensionPixelSize(R.dimen.translation_tile_gap));
        }
        items.addView(tile, params);
        tile.setTag(language);
        tile.setContentDescription(context.getString(fullNameRes));
        ((TextView) tile.findViewById(R.id.translation_option_name)).setText(shortNameRes);

        ImageView offIcon = tile.findViewById(R.id.translation_off_icon);
        ImageView flagView = tile.findViewById(R.id.translation_flag);
        if (flagDrawableRes == 0) {
            offIcon.setVisibility(View.VISIBLE);
            flagView.setVisibility(View.GONE);
        } else {
            offIcon.setVisibility(View.GONE);
            flagView.setImageResource(flagDrawableRes);
            flagView.setVisibility(View.VISIBLE);
        }

        Haptics.attachKeyTap(tile);
        tile.setOnClickListener(v -> {
            if (!open) return;
            TranslationSettings.select(context, language);
            close();
        });
    }

    boolean isOpen() {
        return open;
    }

    void update(String sessionLanguage) {
        this.sessionLanguage = sessionLanguage;
        refresh();
    }

    void close() {
        if (open) {
            setOpen(false);
        }
    }

    private void setOpen(boolean value) {
        if (open == value) return;
        open = value;
        panel.setVisibility(open ? View.VISIBLE : View.GONE);
        panel.jumpDrawablesToCurrentState();
        mainPanel.setVisibility(open ? View.INVISIBLE : View.VISIBLE);
        mainPanel.jumpDrawablesToCurrentState();
        refresh();
    }

    private void refresh() {
        boolean available = TranslationSettings.available(context);
        boolean editable = sessionLanguage == null;
        String selected = editable ? TranslationSettings.selected(context) : sessionLanguage;
        if ((!available || !editable) && open) {
            open = false;
            panel.setVisibility(View.GONE);
            mainPanel.setVisibility(View.VISIBLE);
        }
        trigger.setVisibility(available ? View.VISIBLE : View.GONE);
        trigger.setEnabled(editable);
        trigger.setClickable(editable);
        arrow.setVisibility(editable ? View.VISIBLE : View.GONE);

        boolean original = selected.isEmpty();
        String upperCode = selected.toUpperCase(Locale.ROOT);
        code.setText(upperCode);
        code.setVisibility(original ? View.GONE : View.VISIBLE);
        icon.setImageResource(original ? R.drawable.ic_translate_off : R.drawable.ic_translate);
        icon.setColorFilter(MaterialColors.getColor(trigger, original
                ? com.google.android.material.R.attr.colorOnSurfaceVariant
                : com.google.android.material.R.attr.colorPrimary));
        arrow.setImageResource(open ? R.drawable.ic_chevron_up : R.drawable.ic_chevron_down);

        if (statusBadge != null) {
            statusBadge.setText(original ? context.getString(R.string.translation_badge_off) : upperCode);
        }

        for (int i = 0; i < items.getChildCount(); i++) {
            View tile = items.getChildAt(i);
            boolean current = selected.equals(tile.getTag());
            tile.setSelected(current);
            if (current) {
                trigger.setContentDescription(context.getString(R.string.translation_language)
                        + ", " + tile.getContentDescription());
            }
        }
    }
}
