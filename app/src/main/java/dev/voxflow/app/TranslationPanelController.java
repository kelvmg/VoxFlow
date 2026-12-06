package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

import java.util.Locale;

/** The same language chooser replaces the waveform and microphone in both dictation panels. */
final class TranslationPanelController {
    private final Context context;
    private final View trigger;
    private final View choices;
    private final View stop;
    private final View wave;
    private final View microphone;
    private final ImageView icon;
    private final TextView code;
    private final ImageView arrow;
    private final LinearLayout items;
    private boolean open;
    private boolean busy;
    private boolean recording;

    private final SharedPreferences.OnSharedPreferenceChangeListener settingsListener =
            (prefs, key) -> refresh();

    TranslationPanelController(View root, View wave, View microphone, Runnable beforeOpen) {
        this.wave = wave;
        this.microphone = microphone;
        context = root.getContext();
        trigger = root.findViewById(R.id.translation_trigger);
        // Keep the 44 dp touch target, but reclaim decorative padding for the Stop
        // button when large text makes the adjacent language code wider.
        if (context.getResources().getConfiguration().fontScale >= 1.5f) {
            trigger.setPaddingRelative(0, trigger.getPaddingTop(), 0, trigger.getPaddingBottom());
        }
        choices = root.findViewById(R.id.translation_choices);
        items = root.findViewById(R.id.translation_items);
        stop = root.findViewById(R.id.translation_stop);
        icon = root.findViewById(R.id.translation_icon);
        code = root.findViewById(R.id.translation_code);
        arrow = root.findViewById(R.id.translation_arrow);

        addChoice(TranslationSettings.ORIGINAL, R.string.translation_none, "");
        addChoice(TranslationSettings.CHINESE, R.string.translation_chinese, "🇨🇳");
        addChoice(TranslationSettings.ENGLISH, R.string.translation_english, "🇬🇧");
        trigger.setOnClickListener(v -> {
            if (busy || !TranslationSettings.available(context)) return;
            if (!open) beforeOpen.run();
            open = !open;
            refresh();
        });
        stop.setOnClickListener(v -> microphone.performClick());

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

    private void addChoice(String language, int name, String flag) {
        View tile = LayoutInflater.from(context).inflate(R.layout.translation_option, items, false);
        LinearLayout.LayoutParams params = (LinearLayout.LayoutParams) tile.getLayoutParams();
        if (items.getChildCount() != 0) {
            params.setMarginStart(context.getResources().getDimensionPixelSize(R.dimen.translation_tile_gap));
        }
        items.addView(tile, params);
        tile.setTag(language);
        tile.setContentDescription(context.getString(name));
        ((TextView) tile.findViewById(R.id.translation_option_name)).setText(name);
        TextView flagView = tile.findViewById(R.id.translation_flag);
        flagView.setText(flag);
        flagView.setVisibility(flag.isEmpty() ? View.GONE : View.VISIBLE);
        tile.findViewById(R.id.translation_off_icon).setVisibility(flag.isEmpty() ? View.VISIBLE : View.GONE);
        tile.setOnClickListener(v -> {
            if (!open || busy) return;
            TranslationSettings.select(context, language);
            close();
        });
    }

    void update(boolean recording, boolean busy) {
        this.recording = recording;
        this.busy = busy;
        refresh();
    }

    void close() {
        if (open) {
            open = false;
            refresh();
        }
    }

    private void refresh() {
        boolean available = TranslationSettings.available(context);
        String selected = TranslationSettings.selected(context);
        if (!available || busy) open = false;
        trigger.setVisibility(available ? View.VISIBLE : View.GONE);
        trigger.setEnabled(!busy);
        trigger.setAlpha(busy ? 0.5f : 1f);
        choices.setVisibility(open ? View.VISIBLE : View.GONE);
        stop.setVisibility(open && recording ? View.VISIBLE : View.GONE);
        microphone.setVisibility(open ? View.GONE : View.VISIBLE);
        wave.setVisibility(open ? View.GONE : View.VISIBLE);

        boolean original = selected.isEmpty();
        code.setText(selected.toUpperCase(Locale.ROOT));
        code.setVisibility(original ? View.GONE : View.VISIBLE);
        icon.setImageResource(original ? R.drawable.ic_translate_off : R.drawable.ic_translate);
        icon.setColorFilter(MaterialColors.getColor(trigger, original
                ? com.google.android.material.R.attr.colorOnSurfaceVariant
                : com.google.android.material.R.attr.colorPrimary));
        arrow.setImageResource(open ? R.drawable.ic_chevron_up : R.drawable.ic_chevron_down);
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
