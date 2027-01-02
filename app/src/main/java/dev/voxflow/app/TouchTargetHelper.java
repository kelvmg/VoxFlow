package dev.voxflow.app;

import android.graphics.Rect;
import android.view.TouchDelegate;
import android.view.View;
import android.widget.CompoundButton;

import androidx.annotation.NonNull;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

/**
 * Shared accessibility helpers for touch target expansion ({@code >= 48dp}) and
 * single-focus TalkBack switch rows.
 */
final class TouchTargetHelper {

    private TouchTargetHelper() {}

    /**
     * Expands {@code child}'s hit rectangle inside {@code parent} to at least
     * {@code minDp x minDp} via {@link TouchDelegate}. Recomputes automatically
     * when {@code parent} lays out again (e.g. inside a recycled list item).
     */
    static void expandTouchTarget(@NonNull View parent, @NonNull View child, int minDp) {
        if (child.getVisibility() != View.VISIBLE) {
            parent.setTouchDelegate(null);
            return;
        }
        Runnable apply = () -> applyTouchDelegate(parent, child, minDp);
        parent.post(apply);
        Object existing = parent.getTag(R.id.tag_touch_delegate_listener);
        if (existing instanceof View.OnLayoutChangeListener) {
            parent.removeOnLayoutChangeListener((View.OnLayoutChangeListener) existing);
        }
        View.OnLayoutChangeListener listener = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (child.getVisibility() == View.VISIBLE) {
                applyTouchDelegate(parent, child, minDp);
            } else {
                parent.setTouchDelegate(null);
            }
        };
        parent.setTag(R.id.tag_touch_delegate_listener, listener);
        parent.addOnLayoutChangeListener(listener);
    }

    static void clearTouchTarget(@NonNull View parent) {
        Object existing = parent.getTag(R.id.tag_touch_delegate_listener);
        if (existing instanceof View.OnLayoutChangeListener) {
            parent.removeOnLayoutChangeListener((View.OnLayoutChangeListener) existing);
            parent.setTag(R.id.tag_touch_delegate_listener, null);
        }
        parent.setTouchDelegate(null);
    }

    private static void applyTouchDelegate(@NonNull View parent, @NonNull View child, int minDp) {
        if (child.getVisibility() != View.VISIBLE || parent.getWidth() <= 0 || parent.getHeight() <= 0) {
            parent.setTouchDelegate(null);
            return;
        }
        Rect rect = new Rect();
        child.getHitRect(rect);
        // Walk up to parent coordinates if child is nested deeper than a direct child.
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

    /**
     * Prevents TalkBack double-focus on a clickable settings row that contains a
     * {@link CompoundButton} / {@code MaterialSwitch}. TalkBack sees a single
     * checkable Switch node on {@code row}, while direct taps on either {@code row}
     * or {@code toggle} continue to work cleanly.
     */
    static void bindSwitchRow(@NonNull View row, @NonNull CompoundButton toggle) {
        toggle.setFocusable(false);
        toggle.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ViewCompat.setAccessibilityDelegate(row, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                          @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Switch.class.getName());
                info.setCheckable(true);
                info.setChecked(toggle.isChecked());
            }
        });
    }
}
