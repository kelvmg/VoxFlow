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
        Context context = panel.getContext();
        LayoutInflater inflater = LayoutInflater.from(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER_VERTICAL);
        for (String[] emojis : ROWS) {
            LinearLayout row = new LinearLayout(context);
            row.setBaselineAligned(false);
            row.setLayoutDirection(LinearLayout.LAYOUT_DIRECTION_LTR);
            panel.addView(row);
            for (String emoji : emojis) {
                TextView key = (TextView) inflater.inflate(R.layout.ime_emoji_key, row, false);
                key.setText(emoji);
                Haptics.attachKeyTap(key);
                key.setOnClickListener(v -> {
                    if (key.isShown()) onPick.accept(emoji);
                });
                row.addView(key);
            }
        }
    }
}
