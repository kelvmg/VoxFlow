package dev.voxflow.app;

import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;

import androidx.core.view.ViewCompat;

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
}
