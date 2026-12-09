package dev.voxflow.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.TextView;

import androidx.core.view.ViewCompat;
import com.google.android.material.color.MaterialColors;

import java.util.function.IntConsumer;

/**
 * Shared touch handler for the Space key on both voice and letter surfaces:
 * a tap inserts a space, while dragging horizontally slides the editor cursor
 * without inserting a space on release.
 */
final class SpaceSwipeController implements View.OnTouchListener {
    private final int stepPx;
    private final int touchSlop;
    private final IntConsumer onMoveCursor;
    private float startX;
    private float startY;
    private float anchorX;
    private boolean dragged;
    private boolean cancelled;

    SpaceSwipeController(Context context, IntConsumer onMoveCursor) {
        this.stepPx = Math.round(context.getResources().getDisplayMetrics().density * 12f);
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        this.onMoveCursor = onMoveCursor;
    }

    static void attach(View spaceView, Runnable onTap, IntConsumer onMoveCursor) {
        Context context = spaceView.getContext();
        spaceView.setContentDescription(context.getString(R.string.letter_space_hint));
        spaceView.setOnClickListener(v -> onTap.run());
        spaceView.setOnTouchListener(new SpaceSwipeController(context, onMoveCursor));
        applySpaceTrackBackground(spaceView);
        ViewCompat.addAccessibilityAction(spaceView, context.getString(R.string.letter_move_left),
                (view, args) -> {
                    Haptics.cursorTick(view);
                    onMoveCursor.accept(-1);
                    return true;
                });
        ViewCompat.addAccessibilityAction(spaceView, context.getString(R.string.letter_move_right),
                (view, args) -> {
                    Haptics.cursorTick(view);
                    onMoveCursor.accept(1);
                    return true;
                });
    }

    @Override
    public boolean onTouch(View key, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX = anchorX = event.getX();
                startY = event.getY();
                dragged = false;
                cancelled = false;
                key.setPressed(true);
                Haptics.keyTap(key);
                return true;
            case MotionEvent.ACTION_MOVE:
                move(key, event);
                return true;
            case MotionEvent.ACTION_UP:
                move(key, event);
                key.setPressed(false);
                if (!dragged && !cancelled) key.performClick();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                cancelled = true;
                key.setPressed(false);
                return true;
            default:
                return true;
        }
    }

    private void move(View key, MotionEvent event) {
        float dx = event.getX() - startX;
        float dy = event.getY() - startY;
        if (!dragged && Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx)) {
            cancelled = true;
        }
        if (cancelled || (!dragged && Math.abs(dx) <= touchSlop)) return;
        dragged = true;
        int steps = (int) ((event.getX() - anchorX) / Math.max(1, stepPx));
        if (steps != 0) {
            Haptics.cursorTick(key);
            onMoveCursor.accept(steps);
            anchorX += steps * stepPx;
        }
    }

    private static void applySpaceTrackBackground(View spaceView) {
        Context context = spaceView.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        GradientDrawable face = new GradientDrawable();
        face.setColor(context.getColor(R.color.ime_key_letter_fill));
        face.setCornerRadius(Math.round(9f * density));
        int ripple = MaterialColors.getColor(spaceView, android.R.attr.colorControlHighlight, 0x33000000);
        LayerDrawable content = new LayerDrawable(new Drawable[]{face, new TrackpadHintDrawable(spaceView)});
        spaceView.setBackgroundTintList(null);
        spaceView.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), content, null));
    }

    /**
     * Draws subtle left and right cursor-track chevrons on the Spacebar without
     * altering the label text, padding, or TalkBack description. Automatically
     * hides when the key is too narrow to leave clean clearance around the label.
     */
    private static final class TrackpadHintDrawable extends Drawable {
        private final View host;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final float density;

        TrackpadHintDrawable(View host) {
            this.host = host;
            this.density = host.getResources().getDisplayMetrics().density;
            int muted = MaterialColors.getColor(host,
                    com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
            int alpha = Math.round(255 * 0.44f);
            paint.setColor((alpha << 24) | (muted & 0x00FFFFFF));
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.4f * density);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            int left = bounds.width() > 0 ? bounds.left : 0;
            int top = bounds.height() > 0 ? bounds.top : 0;
            int width = bounds.width() > 0 ? bounds.width() : host.getWidth();
            int height = bounds.height() > 0 ? bounds.height() : host.getHeight();
            if (width <= 0 || height <= 0) return;
            float textWidth = 0f;
            if (host instanceof TextView) {
                TextView tv = (TextView) host;
                CharSequence label = tv.getText();
                if (label != null && label.length() > 0) {
                    textWidth = tv.getPaint().measureText(label, 0, label.length());
                }
            }
            if (width < textWidth + 40f * density) return;

            float cy = top + height / 2f;
            float inset = 11f * density;
            float armW = 3.5f * density;
            float armH = 3.8f * density;

            path.reset();
            float lx = left + inset;
            path.moveTo(lx + armW, cy - armH);
            path.lineTo(lx, cy);
            path.lineTo(lx + armW, cy + armH);

            float rx = left + width - inset;
            path.moveTo(rx - armW, cy - armH);
            path.lineTo(rx, cy);
            path.lineTo(rx - armW, cy + armH);

            canvas.drawPath(path, paint);
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
