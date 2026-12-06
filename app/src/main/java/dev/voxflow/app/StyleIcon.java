package dev.voxflow.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ReplacementSpan;

/** Names are persisted as stable keys. Drawables follow the surrounding text color and size. */
enum StyleIcon {
    TEXT(R.drawable.ic_style_text, R.string.style_icon_text),
    BRIEFCASE(R.drawable.ic_style_briefcase, R.string.style_icon_briefcase),
    CAKE(R.drawable.ic_style_cake, R.string.style_icon_cake),
    LIST(R.drawable.ic_style_list, R.string.style_icon_list),
    MAIL(R.drawable.ic_style_mail, R.string.style_icon_mail),
    CHAT(R.drawable.ic_style_chat, R.string.style_icon_chat),
    HEART(R.drawable.ic_style_heart, R.string.style_icon_heart),
    HAND(R.drawable.ic_style_hand, R.string.style_icon_hand),
    NOTEBOOK(R.drawable.ic_style_notebook, R.string.style_icon_notebook),
    CALENDAR(R.drawable.ic_style_calendar, R.string.style_icon_calendar),
    FLAG(R.drawable.ic_style_flag, R.string.style_icon_flag),
    BULB(R.drawable.ic_style_bulb, R.string.style_icon_bulb);

    final int drawable;
    final int label;

    StyleIcon(int drawable, int label) {
        this.drawable = drawable;
        this.label = label;
    }

    static StyleIcon fromKey(String key) {
        for (StyleIcon icon : values()) {
            if (icon.name().equals(key)) return icon;
        }
        return null;
    }

    CharSequence symbol(Context context) {
        SpannableString text = new SpannableString(context.getString(label));
        Drawable image = context.getDrawable(drawable).mutate();
        text.setSpan(new ReplacementSpan() {
            @Override
            public int getSize(Paint paint, CharSequence text, int start, int end, Paint.FontMetricsInt fm) {
                if (fm != null) paint.getFontMetricsInt(fm);
                return Math.round(paint.getTextSize());
            }

            @Override
            public void draw(Canvas canvas, CharSequence text, int start, int end, float x,
                             int top, int baseline, int bottom, Paint paint) {
                int size = Math.round(paint.getTextSize());
                image.setBounds(0, 0, size, size);
                image.setTint(paint.getColor());
                canvas.save();
                canvas.translate(x, baseline + (paint.descent() + paint.ascent() - size) / 2);
                image.draw(canvas);
                canvas.restore();
            }
        }, 0, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return text;
    }
}
