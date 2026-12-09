package dev.voxflow.app;

import android.content.Context;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/**
 * Permissionless system haptic feedback for recording start/stop, cursor swipe
 * detents, and keyboard key presses, backed by {@link MarkerPrefs#HAPTICS_OFF}
 * (enabled by default) with an in-memory cache so typing performs zero disk I/O.
 */
final class Haptics {

    private static volatile Boolean cachedEnabled;

    private Haptics() {
    }

    static boolean isEnabled(Context context) {
        Boolean current = cachedEnabled;
        if (current != null) return current;
        if (context == null) return true;
        boolean enabled = MarkerPrefs.isEnabled(context, MarkerPrefs.HAPTICS_OFF, true);
        cachedEnabled = enabled;
        return enabled;
    }

    static void setEnabled(Context context, boolean enabled) {
        cachedEnabled = enabled;
        if (context != null) {
            MarkerPrefs.setEnabled(context, MarkerPrefs.HAPTICS_OFF, true, enabled);
        }
    }

    static void refresh(Context context) {
        if (context != null) {
            cachedEnabled = MarkerPrefs.isEnabled(context, MarkerPrefs.HAPTICS_OFF, true);
        }
    }

    static void keyTap(View view) {
        if (view == null || !isEnabled(view.getContext())) return;
        perform(view, HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.VIRTUAL_KEY);
    }

    static void cursorTick(View view) {
        if (view == null || !isEnabled(view.getContext())) return;
        perform(view, HapticFeedbackConstants.CLOCK_TICK, HapticFeedbackConstants.KEYBOARD_TAP);
    }

    static void recordStart(View view) {
        if (view == null || !isEnabled(view.getContext())) return;
        int primary = Build.VERSION.SDK_INT >= 30
                ? HapticFeedbackConstants.CONFIRM
                : HapticFeedbackConstants.VIRTUAL_KEY;
        perform(view, primary, HapticFeedbackConstants.VIRTUAL_KEY);
    }

    static void recordStop(View view) {
        if (view == null || !isEnabled(view.getContext())) return;
        perform(view, HapticFeedbackConstants.CONTEXT_CLICK, HapticFeedbackConstants.CLOCK_TICK);
    }

    /**
     * Triggers an immediate key-down tap on touch (and falls back cleanly when
     * activated via TalkBack/Switch Access without touch events) while returning
     * {@code false} so standard click, ripple, and long-press handlers run normally.
     */
    static void attachKeyTap(View view) {
        if (view == null) return;
        view.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN && v.isEnabled()) {
                keyTap(v);
            }
            return false;
        });
    }

    private static void perform(View view, int primaryConstant, int fallbackConstant) {
        int flags = HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING;
        if (!view.performHapticFeedback(primaryConstant, flags) && fallbackConstant != primaryConstant) {
            view.performHapticFeedback(fallbackConstant, flags);
        }
    }
}
