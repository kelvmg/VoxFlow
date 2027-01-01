package dev.voxflow.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * Compact emoji palette with MRU "Recent" history + 4 quick categories inside
 * the shared IME middle area. The default Recent set starts with the original
 * 12 VoxFlow emojis so muscle memory and existing tests stay intact.
 */
final class EmojiPalette {
    static final String PREFS_NAME = "voxflow_emoji";
    static final String KEY_RECENT = "recent_emojis";
    static final int MAX_RECENT = 18;
    static final int COLS = 6;
    static final int ROWS_PER_PAGE = 3;

    static final String[] DEFAULT_RECENT = {
            "👍", "🙂", "❤️", "🙏", "🔥", "🤝",
            "😂", "🎉", "👏", "✅", "💪", "👀",
            "🤔", "😅", "🚀", "⚡", "📌", "🎯"
    };

    private static final String[] CATEGORY_ICONS = {"🕒", "😄", "👋", "✨", "📎"};
    private static final String[][] CATEGORIES = {
            DEFAULT_RECENT,
            {
                    "😊", "🙂", "😄", "😂", "😅", "😉",
                    "😍", "🥰", "🤔", "😎", "😮", "😢",
                    "😭", "😤", "😴", "🤯", "🥳", "🤗"
            },
            {
                    "👍", "👎", "👌", "✌️", "🤞", "🙏",
                    "👏", "🤝", "💪", "👋", "🫶", "🙌",
                    "👆", "👇", "👈", "👉", "✍️", "👀"
            },
            {
                    "❤️", "🧡", "💛", "💚", "💙", "💜",
                    "🔥", "✨", "⭐", "⚡", "🎉", "🎊",
                    "🚀", "💡", "☀️", "🌈", "☕", "🍕"
            },
            {
                    "✅", "❌", "⚠️", "❗", "❓", "📌",
                    "📎", "📝", "📅", "⏰", "🔔", "🔒",
                    "🎯", "📈", "💬", "📞", "🏠", "🚗"
            }
    };

    /** Pure-Java MRU emoji history helper testable on the JVM. */
    static final class History {
        static List<String> decode(String raw) {
            List<String> out = new ArrayList<>();
            if (raw != null && !raw.isEmpty()) {
                for (String token : raw.split("\t")) {
                    if (!token.isEmpty() && !out.contains(token) && out.size() < MAX_RECENT) {
                        out.add(token);
                    }
                }
            }
            for (String fallback : DEFAULT_RECENT) {
                if (out.size() >= MAX_RECENT) break;
                if (!out.contains(fallback)) {
                    out.add(fallback);
                }
            }
            return out;
        }

        static String encode(List<String> emojis) {
            StringBuilder sb = new StringBuilder();
            if (emojis != null) {
                int limit = Math.min(emojis.size(), MAX_RECENT);
                for (int i = 0; i < limit; i++) {
                    String e = emojis.get(i);
                    if (e == null || e.isEmpty()) continue;
                    if (sb.length() > 0) sb.append('\t');
                    sb.append(e);
                }
            }
            return sb.toString();
        }

        static List<String> recordPick(List<String> current, String picked) {
            List<String> out = new ArrayList<>();
            if (picked != null && !picked.isEmpty()) {
                out.add(picked);
            }
            if (current != null) {
                for (String e : current) {
                    if (out.size() >= MAX_RECENT) break;
                    if (e != null && !e.isEmpty() && !out.contains(e)) {
                        out.add(e);
                    }
                }
            }
            for (String fallback : DEFAULT_RECENT) {
                if (out.size() >= MAX_RECENT) break;
                if (!out.contains(fallback)) {
                    out.add(fallback);
                }
            }
            return out;
        }
    }

    private EmojiPalette() {}

    static void populate(LinearLayout panel, Consumer<String> onPick) {
        populate(panel, false, false, onPick);
    }

    static void populate(LinearLayout panel, boolean split, boolean compact, Consumer<String> onPick) {
        populate(panel, split, compact, true, onPick);
    }

    static void populate(LinearLayout panel, boolean split, boolean compact,
                         boolean allowPersistHistory, Consumer<String> onPick) {
        populateCategory(panel, 0, split, compact, allowPersistHistory, onPick);
    }

    private static void populateCategory(LinearLayout panel, int categoryIndex,
                                         boolean split, boolean compact,
                                         boolean allowPersistHistory,
                                         Consumer<String> onPick) {
        Context context = panel.getContext();
        float d = context.getResources().getDisplayMetrics().density;
        int gap = Math.round(4f * d);
        int splitGap = Math.round(64f * d);
        int fill = context.getColor(R.color.ime_key_action_fill);
        int ripple = context.getColor(R.color.ime_pressed);
        int selectedColor = context.getColor(R.color.ime_selected);
        int selectedBg = context.getColor(R.color.ime_selected_bg);
        float radius = 10f * d;
        float textSp = compact ? 20f : 22f;

        panel.removeAllViews();
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setBaselineAligned(false);

        // Compact 30 dp category tab bar
        LinearLayout tabs = new LinearLayout(context);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setBaselineAligned(false);
        tabs.setLayoutDirection(LinearLayout.LAYOUT_DIRECTION_LTR);
        LinearLayout.LayoutParams tabBarLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(30f * d));
        tabBarLp.bottomMargin = gap;
        panel.addView(tabs, tabBarLp);

        for (int i = 0; i < CATEGORY_ICONS.length; i++) {
            final int tabIdx = i;
            TextView tab = new TextView(context);
            tab.setText(CATEGORY_ICONS[i]);
            tab.setGravity(Gravity.CENTER);
            tab.setIncludeFontPadding(false);
            tab.setSingleLine(true);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
            boolean active = tabIdx == categoryIndex;
            GradientDrawable tabFace = new GradientDrawable();
            tabFace.setColor(active ? selectedBg : fill);
            tabFace.setCornerRadius(Math.round(8f * d));
            if (active) {
                tabFace.setStroke(Math.max(1, Math.round(1.2f * d)), selectedColor);
            }
            tab.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), tabFace, null));
            tab.setClickable(true);
            tab.setFocusable(true);
            Haptics.attachKeyTap(tab);
            tab.setOnClickListener(v -> populateCategory(panel, tabIdx, split, compact, allowPersistHistory, onPick));
            LinearLayout.LayoutParams tLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) tLp.setMarginStart(gap);
            tabs.addView(tab, tLp);
        }

        List<String> items = categoryIndex == 0
                ? loadRecent(context)
                : Arrays.asList(CATEGORIES[categoryIndex]);

        for (int r = 0; r < ROWS_PER_PAGE; r++) {
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            row.setLayoutDirection(LinearLayout.LAYOUT_DIRECTION_LTR);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
            if (r > 0) rowLp.topMargin = gap;
            panel.addView(row, rowLp);
            for (int c = 0; c < COLS; c++) {
                int idx = r * COLS + c;
                if (idx >= items.size()) break;
                final String emoji = items.get(idx);
                if (split && c == 3) {
                    row.addView(new android.widget.Space(context),
                            new LinearLayout.LayoutParams(splitGap, LinearLayout.LayoutParams.MATCH_PARENT));
                }
                TextView key = new TextView(context);
                key.setText(emoji);
                key.setGravity(Gravity.CENTER);
                key.setIncludeFontPadding(false);
                key.setSingleLine(true);
                key.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
                GradientDrawable face = new GradientDrawable();
                face.setColor(fill);
                face.setCornerRadius(radius);
                key.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), face, null));
                key.setClickable(true);
                key.setFocusable(true);
                Haptics.attachKeyTap(key);
                key.setOnClickListener(v -> {
                    if (key.isShown()) {
                        if (allowPersistHistory) {
                            savePickedRecent(context, emoji);
                        }
                        onPick.accept(emoji);
                    }
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                boolean hasGapBefore = c > 0 && !(split && c == 3);
                if (hasGapBefore) lp.setMarginStart(gap);
                row.addView(key, lp);
            }
        }
    }

    private static List<String> loadRecent(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        return History.decode(prefs.getString(KEY_RECENT, ""));
    }

    private static void savePickedRecent(Context context, String picked) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        List<String> updated = History.recordPick(loadRecent(context), picked);
        prefs.edit().putString(KEY_RECENT, History.encode(updated)).apply();
    }
}
