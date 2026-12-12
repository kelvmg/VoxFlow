package dev.voxflow.app;

import android.content.Context;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;

final class EmojiPalette {
    private static final String[][] ROWS = {
            {"👍", "🙂", "❤️", "🙏", "🔥", "🤝"},
            {"😂", "🎉", "👏", "✅", "💪", "👀"}
    };

    private EmojiPalette() {}

    static void populate(LinearLayout panel, Consumer<String> onPick) {
        populate(panel, false, false, onPick);
    }

    static void populate(LinearLayout panel, boolean split, boolean compact, Consumer<String> onPick) {
        Context context = panel.getContext();
        float d = context.getResources().getDisplayMetrics().density;
        int gap = Math.round(4f * d);
        int splitGap = Math.round(64f * d);
        int fill = context.getColor(R.color.ime_key_action_fill);
        int ripple = context.getColor(R.color.ime_pressed);
        float radius = 12f * d;
        float textSp = compact ? 24f : 27f;

        panel.removeAllViews();
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        panel.setBaselineAligned(false);
        for (int r = 0; r < ROWS.length; r++) {
            String[] emojis = ROWS[r];
            LinearLayout row = new LinearLayout(context);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            row.setLayoutDirection(LinearLayout.LAYOUT_DIRECTION_LTR);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
            if (r > 0) rowLp.topMargin = gap;
            panel.addView(row, rowLp);
            for (int i = 0; i < emojis.length; i++) {
                String emoji = emojis[i];
                if (split && i == 3) {
                    row.addView(new android.widget.Space(context),
                            new LinearLayout.LayoutParams(splitGap, LinearLayout.LayoutParams.MATCH_PARENT));
                }
                TextView key = new TextView(context);
                key.setText(emoji);
                key.setGravity(Gravity.CENTER);
                key.setIncludeFontPadding(false);
                key.setSingleLine(true);
                key.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, textSp);
                android.graphics.drawable.GradientDrawable face = new android.graphics.drawable.GradientDrawable();
                face.setColor(fill);
                face.setCornerRadius(radius);
                key.setBackground(new android.graphics.drawable.RippleDrawable(
                        android.content.res.ColorStateList.valueOf(ripple), face, null));
                key.setClickable(true);
                key.setFocusable(true);
                Haptics.attachKeyTap(key);
                key.setOnClickListener(v -> {
                    if (key.isShown()) onPick.accept(emoji);
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
                boolean hasGapBefore = i > 0 && !(split && i == 3);
                if (hasGapBefore) lp.setMarginStart(gap);
                row.addView(key, lp);
            }
        }
    }
}
