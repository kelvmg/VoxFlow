package dev.voxflow.app;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.core.view.ViewCompat;

import java.util.function.IntConsumer;

/**
 * Shared touch handler and pure-icon renderer for the Space key on both voice
 * and letter surfaces: a tap inserts a space, while dragging horizontally
 * slides the editor cursor without inserting a space on release.
 */
final class SpaceSwipeController implements View.OnTouchListener {
    private final int stepPx;
    private final int touchSlop;
    private final IntConsumer onMoveCursor;
    private final GradientDrawable face;
    private final TrackpadHintDrawable hintDrawable;
    private final int normalFill;
    private final int activeFill;
    private final int selectedStroke;
    private final int strokeWidthPx;
    private float startX;
    private float startY;
    private float anchorX;
    private boolean dragged;
    private boolean cancelled;

    SpaceSwipeController(View spaceView, IntConsumer onMoveCursor) {
        Context context = spaceView.getContext();
        float density = context.getResources().getDisplayMetrics().density;
        this.stepPx = Math.round(density * 12f);
        this.touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        this.onMoveCursor = onMoveCursor;
        this.normalFill = context.getColor(R.color.ime_key_letter_fill);
        this.activeFill = context.getColor(R.color.ime_key_action_fill);
        this.selectedStroke = context.getColor(R.color.ime_selected);
        this.strokeWidthPx = Math.max(1, Math.round(1.5f * density));

        this.face = new GradientDrawable();
        this.face.setColor(normalFill);
        this.face.setCornerRadius(Math.round(11f * density));
        this.hintDrawable = new TrackpadHintDrawable(spaceView);

        int ripple = context.getColor(R.color.ime_pressed);
        LayerDrawable content = new LayerDrawable(new Drawable[]{face, hintDrawable});
        spaceView.setBackgroundTintList(null);
        spaceView.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple), content, null));
    }

    static SpaceSwipeController attach(View spaceView, Runnable onTap, IntConsumer onMoveCursor) {
        Context context = spaceView.getContext();
        spaceView.setContentDescription(context.getString(R.string.letter_space_hint));
        spaceView.setOnClickListener(v -> {
            if (v.isEnabled()) onTap.run();
        });
        SpaceSwipeController controller = new SpaceSwipeController(spaceView, onMoveCursor);
        spaceView.setOnTouchListener(controller);
        ViewCompat.addAccessibilityAction(spaceView, context.getString(R.string.letter_move_left),
                (view, args) -> {
                    if (!view.isEnabled()) return false;
                    Haptics.cursorTick(view);
                    onMoveCursor.accept(-1);
                    return true;
                });
        ViewCompat.addAccessibilityAction(spaceView, context.getString(R.string.letter_move_right),
                (view, args) -> {
                    if (!view.isEnabled()) return false;
                    Haptics.cursorTick(view);
                    onMoveCursor.accept(1);
                    return true;
                });
        return controller;
    }

    /** Stops an in-flight swipe cleanly when the key becomes locked or hidden. */
    void cancelGesture(View key) {
        cancelled = true;
        dragged = false;
        setMovingVisual(key, false);
        if (key != null) key.setPressed(false);
    }

    @Override
    public boolean onTouch(View key, MotionEvent event) {
        if (!key.isEnabled()) {
            cancelGesture(key);
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                startX = anchorX = event.getX();
                startY = event.getY();
                dragged = false;
                cancelled = false;
                setMovingVisual(key, false);
                key.setPressed(true);
                Haptics.keyTap(key);
                return true;
            case MotionEvent.ACTION_MOVE:
                move(key, event);
                return true;
            case MotionEvent.ACTION_UP:
                move(key, event);
                key.setPressed(false);
                boolean shouldClick = !dragged && !cancelled;
                setMovingVisual(key, false);
                if (shouldClick) key.performClick();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                cancelGesture(key);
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
            setMovingVisual(key, false);
        }
        if (cancelled || (!dragged && Math.abs(dx) <= touchSlop)) return;
        if (!dragged) {
            dragged = true;
            setMovingVisual(key, true);
        }
        int steps = (int) ((event.getX() - anchorX) / Math.max(1, stepPx));
        if (steps != 0) {
            Haptics.cursorTick(key);
            onMoveCursor.accept(steps);
            anchorX += steps * stepPx;
        }
    }

    private void setMovingVisual(View key, boolean moving) {
        face.setColor(moving ? activeFill : normalFill);
        face.setStroke(moving ? strokeWidthPx : 0, moving ? selectedStroke : Color.TRANSPARENT);
        hintDrawable.setMoving(moving);
        if (key != null) key.invalidate();
    }

    /**
     * Draws the clean spacebar glyph (vf_space) flanked by subtle left/right
     * cursor chevrons (vf_left, vf_right) with zero text clutter.
     */
    private static final class TrackpadHintDrawable extends Drawable {
        private final View host;
        private final float density;
        private final Drawable spaceIcon;
        private final Drawable leftIcon;
        private final Drawable rightIcon;
        private final int secondaryColor;
        private final int selectedColor;
        private boolean moving;

        TrackpadHintDrawable(View host) {
            this.host = host;
            Context context = host.getContext();
            this.density = context.getResources().getDisplayMetrics().density;
            this.secondaryColor = context.getColor(R.color.ime_text_secondary);
            this.selectedColor = context.getColor(R.color.ime_selected);
            this.spaceIcon = context.getDrawable(R.drawable.vf_space).mutate();
            this.leftIcon = context.getDrawable(R.drawable.vf_left).mutate();
            this.rightIcon = context.getDrawable(R.drawable.vf_right).mutate();
        }

        void setMoving(boolean moving) {
            this.moving = moving;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            int left = bounds.width() > 0 ? bounds.left : 0;
            int top = bounds.height() > 0 ? bounds.top : 0;
            int width = bounds.width() > 0 ? bounds.width() : host.getWidth();
            int height = bounds.height() > 0 ? bounds.height() : host.getHeight();
            if (width <= 0 || height <= 0) return;

            int color = moving ? selectedColor : secondaryColor;
            int centerSize = Math.round(24f * density);
            int cx = left + width / 2;
            int cy = top + height / 2;
            spaceIcon.setTint(color);
            spaceIcon.setAlpha(host.isEnabled() ? 255 : 122);
            spaceIcon.setBounds(cx - centerSize / 2, cy - centerSize / 2,
                    cx + centerSize / 2, cy + centerSize / 2);
            spaceIcon.draw(canvas);

            int arrowSize = Math.round(14f * density);
            int inset = Math.round(6f * density);
            if (width >= centerSize + arrowSize * 2 + inset * 3) {
                int arrowAlpha = host.isEnabled() ? (moving ? 255 : 166) : 90;
                leftIcon.setTint(color);
                leftIcon.setAlpha(arrowAlpha);
                leftIcon.setBounds(left + inset, cy - arrowSize / 2,
                        left + inset + arrowSize, cy + arrowSize / 2);
                leftIcon.draw(canvas);

                rightIcon.setTint(color);
                rightIcon.setAlpha(arrowAlpha);
                rightIcon.setBounds(left + width - inset - arrowSize, cy - arrowSize / 2,
                        left + width - inset, cy + arrowSize / 2);
                rightIcon.draw(canvas);
            }
        }

        @Override public void setAlpha(int alpha) {}
        @Override public void setColorFilter(ColorFilter colorFilter) {}
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
