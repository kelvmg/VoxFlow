package dev.voxflow.app;

import android.graphics.Rect;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Unified touch-target expansion module supporting both multi-target rows
 * (via a shared {@link TouchDelegateGroup}) and single recycled-list targets
 * (via {@link #expandSingleTarget} / {@link #clearSingleTarget}).
 *
 * <p>Rectangles are computed after layout and recomputed whenever the parent
 * changes size, so hit areas stay at least {@code 44-48dp} without inflating
 * visible layout chrome.
 */
public class TouchDelegateGroup extends TouchDelegate {

    /**
     * Expands a single {@code child}'s hit rectangle inside {@code parent} to at
     * least {@code minDp x minDp}, recomputing cleanly on layout changes inside
     * recycled list items.
     */
    public static void expandSingleTarget(@NonNull View parent, @NonNull View child, int minDp) {
        if (child.getVisibility() != View.VISIBLE) {
            parent.setTouchDelegate(null);
            return;
        }
        parent.post(() -> applySingleTouchDelegate(parent, child, minDp));
        Object existing = parent.getTag(R.id.tag_touch_delegate_listener);
        if (existing instanceof View.OnLayoutChangeListener) {
            parent.removeOnLayoutChangeListener((View.OnLayoutChangeListener) existing);
        }
        View.OnLayoutChangeListener listener = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (child.getVisibility() == View.VISIBLE) {
                applySingleTouchDelegate(parent, child, minDp);
            } else {
                parent.setTouchDelegate(null);
            }
        };
        parent.setTag(R.id.tag_touch_delegate_listener, listener);
        parent.addOnLayoutChangeListener(listener);
    }

    public static void clearSingleTarget(@NonNull View parent) {
        Object existing = parent.getTag(R.id.tag_touch_delegate_listener);
        if (existing instanceof View.OnLayoutChangeListener) {
            parent.removeOnLayoutChangeListener((View.OnLayoutChangeListener) existing);
            parent.setTag(R.id.tag_touch_delegate_listener, null);
        }
        parent.setTouchDelegate(null);
    }

    private static void applySingleTouchDelegate(@NonNull View parent, @NonNull View child, int minDp) {
        if (child.getVisibility() != View.VISIBLE || parent.getWidth() <= 0 || parent.getHeight() <= 0) {
            parent.setTouchDelegate(null);
            return;
        }
        Rect rect = new Rect();
        child.getHitRect(rect);
        View current = (child.getParent() instanceof View) ? (View) child.getParent() : null;
        while (current != null && current != parent) {
            rect.offset(current.getLeft(), current.getTop());
            current = (current.getParent() instanceof View) ? (View) current.getParent() : null;
        }
        int minPx = Math.round(minDp * parent.getResources().getDisplayMetrics().density);
        int extraW = Math.max(0, (minPx - rect.width() + 1) / 2);
        int extraH = Math.max(0, (minPx - rect.height() + 1) / 2);
        rect.inset(-extraW, -extraH);
        rect.left = Math.max(0, rect.left);
        rect.top = Math.max(0, rect.top);
        rect.right = Math.min(parent.getWidth(), rect.right);
        rect.bottom = Math.min(parent.getHeight(), rect.bottom);
        parent.setTouchDelegate(new TouchDelegate(rect, child));
    }

    private static final class Target {
        final ViewGroup parent;
        final View child;
        final int minPx;

        Target(ViewGroup parent, View child, int minPx) {
            this.parent = parent;
            this.child = child;
            this.minPx = minPx;
        }
    }

    private final List<Target> targets = new ArrayList<>();
    private final List<TouchDelegate> delegates = new ArrayList<>();
    private TouchDelegate activeDelegate;
    private View installedOn;

    public TouchDelegateGroup(View parent) {
        super(new Rect(), parent);
    }

    /** Expands the child's hit rectangle to at least minSize dp in both axes. */
    public void add(ViewGroup parent, View child, int minSizeDp) {
        if (child == null || parent == null) return;
        int min = Math.round(minSizeDp * child.getResources().getDisplayMetrics().density);
        targets.add(new Target(parent, child, min));
    }

    /** Installs the group on the given parent, if anything was added. */
    public void install(View parent) {
        if (targets.isEmpty()) return;
        installedOn = parent;
        parent.setTouchDelegate(this);
        parent.addOnLayoutChangeListener((v, left, top, right, bottom,
                                          oldLeft, oldTop, oldRight, oldBottom) -> rebuild());
        parent.post(this::rebuild);
    }

    private void rebuild() {
        if (installedOn == null) return;
        delegates.clear();
        for (Target target : targets) {
            // Hidden actions keep their last measured size but are not on
            // screen; a hit area for them would fire invisible buttons.
            if (target.child.getVisibility() != View.VISIBLE) continue;
            // A fresh rectangle per target: TouchDelegate keeps the instance,
            // so a shared one would give every delegate the last child's area.
            Rect bounds = new Rect();
            // offsetDescendantRectToMyCoords only shifts a rectangle, so it
            // has to start from the child's own drawing rect, not empty.
            target.child.getDrawingRect(bounds);
            target.parent.offsetDescendantRectToMyCoords(target.child, bounds);
            if (bounds.isEmpty()) continue;
            int dx = Math.max(0, (target.minPx - bounds.width()) / 2);
            int dy = Math.max(0, (target.minPx - bounds.height()) / 2);
            bounds.inset(-dx, -dy);
            delegates.add(new TouchDelegate(bounds, target.child));
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            // Recompute bounds on gesture start so controls that became
            // VISIBLE inside a fixed-size container still get expanded hit areas.
            rebuild();
            activeDelegate = null;
            for (TouchDelegate delegate : delegates) {
                if (delegate.onTouchEvent(event)) {
                    activeDelegate = delegate;
                    return true;
                }
            }
            return false;
        }
        TouchDelegate target = activeDelegate;
        if (target == null) return false;
        boolean handled = target.onTouchEvent(event);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            activeDelegate = null;
        }
        return handled;
    }
}
