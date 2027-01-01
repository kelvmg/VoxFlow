package dev.voxflow.app;

import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.widget.ImageView;

import androidx.annotation.Nullable;

/**
 * Manages the M2 voice-panel Backspace key: tap delete, hold-to-repeat,
 * horizontal {@link DeleteSlideController} word selection, visual danger tint,
 * and safe cancellation on input-session switch, panel lock, or hide.
 *
 * <p>Core state transitions are driven through {@link Host} so the entire
 * gesture/session/lock state machine is directly verifiable on the JVM.
 */
final class ImeVoiceBackspaceController {
    static final long REPEAT_INTERVAL_MS = 50L;

    interface Host {
        boolean isBottomBarLocked();
        boolean isInputActive();
        int currentSession();
        void onNonSpaceInput();
        void cancelBatchPostProcessingOnManualEdit();
        void deleteBackward();
        void onDeleteSlideSelect(int words);
        void onDeleteSlideCommit(int words);
        void onDeleteSlideCancel();
        void resetDeleteSlideState();
        void postDelayed(Runnable r, long delayMs);
        void removeCallbacks(Runnable r);
        void hapticKeyTap();
        void hapticCursorTick();
        void setButtonPressed(boolean pressed);
        boolean isButtonPressed();
        void paintDangerVisual();
        void resetNormalVisual();
    }

    private final Host host;
    private final DeleteSlideController slide;
    private final long longPressTimeoutMs;

    private boolean repeatFired = false;
    private int lastWords = 0;
    private boolean slideActive = false;
    private boolean aborted = false;
    private int gestureSession = -1;
    @Nullable
    private Runnable holdRunnable;

    private final Runnable repeatRunnable = new Runnable() {
        @Override
        public void run() {
            onRepeatTick();
        }
    };

    ImeVoiceBackspaceController(Host host, DeleteSlideController slide, long longPressTimeoutMs) {
        this.host = host;
        this.slide = slide;
        this.longPressTimeoutMs = longPressTimeoutMs;
    }

    /** Convenience factory wired to an Android M2 {@link ImageView} and {@link Handler}. */
    static ImeVoiceBackspaceController attach(
            ImageView button,
            Handler mainHandler,
            int dangerFill,
            int dangerInk,
            int normalInk,
            float cornerRadiusPx,
            float startSlopPx,
            float wordStepPx,
            float cancelRightPx,
            float verticalCancelPx,
            HostCallbacks callbacks) {
        Host host = new Host() {
            @Override public boolean isBottomBarLocked() { return callbacks.isBottomBarLocked(); }
            @Override public boolean isInputActive() { return callbacks.isInputActive(); }
            @Override public int currentSession() { return callbacks.currentSession(); }
            @Override public void onNonSpaceInput() { callbacks.onNonSpaceInput(); }
            @Override public void cancelBatchPostProcessingOnManualEdit() {
                callbacks.cancelBatchPostProcessingOnManualEdit();
            }
            @Override public void deleteBackward() { callbacks.deleteBackward(); }
            @Override public void onDeleteSlideSelect(int words) { callbacks.onDeleteSlideSelect(words); }
            @Override public void onDeleteSlideCommit(int words) { callbacks.onDeleteSlideCommit(words); }
            @Override public void onDeleteSlideCancel() { callbacks.onDeleteSlideCancel(); }
            @Override public void resetDeleteSlideState() { callbacks.resetDeleteSlideState(); }
            @Override public void postDelayed(Runnable r, long delayMs) {
                if (mainHandler != null) mainHandler.postDelayed(r, delayMs);
            }
            @Override public void removeCallbacks(Runnable r) {
                if (mainHandler != null) mainHandler.removeCallbacks(r);
            }
            @Override public void hapticKeyTap() { Haptics.keyTap(button); }
            @Override public void hapticCursorTick() { Haptics.cursorTick(button); }
            @Override public void setButtonPressed(boolean pressed) { button.setPressed(pressed); }
            @Override public boolean isButtonPressed() { return button.isPressed(); }
            @Override public void paintDangerVisual() {
                GradientDrawable face = new GradientDrawable();
                face.setColor(dangerFill);
                face.setCornerRadius(cornerRadiusPx);
                button.setBackground(face);
                button.setImageTintList(ColorStateList.valueOf(dangerInk));
            }
            @Override public void resetNormalVisual() {
                button.setBackgroundResource(R.drawable.bg_ime_key);
                button.setImageTintList(ColorStateList.valueOf(normalInk));
            }
        };
        ImeVoiceBackspaceController controller = new ImeVoiceBackspaceController(
                host,
                new DeleteSlideController(startSlopPx, wordStepPx, cancelRightPx, verticalCancelPx),
                ViewConfiguration.getLongPressTimeout());
        button.setOnTouchListener((v, event) -> controller.onTouchEvent(event));
        button.setOnClickListener(v -> controller.onAccessibleClick());
        return controller;
    }

    interface HostCallbacks {
        boolean isBottomBarLocked();
        boolean isInputActive();
        int currentSession();
        void onNonSpaceInput();
        void cancelBatchPostProcessingOnManualEdit();
        void deleteBackward();
        void onDeleteSlideSelect(int words);
        void onDeleteSlideCommit(int words);
        void onDeleteSlideCancel();
        void resetDeleteSlideState();
    }

    boolean onTouchEvent(MotionEvent event) {
        if (host.isBottomBarLocked() || !host.isInputActive()) {
            cancel(true);
            return false;
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                onDown(event.getRawX(), event.getRawY());
                return true;
            case MotionEvent.ACTION_MOVE:
                onMove(event.getRawX(), event.getRawY());
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                cancel(true);
                return true;
            case MotionEvent.ACTION_UP:
                onUp();
                return true;
            case MotionEvent.ACTION_CANCEL:
                cancel(true);
                aborted = false;
                return true;
            default:
                return false;
        }
    }

    void onAccessibleClick() {
        if (!host.isBottomBarLocked() && host.isInputActive()) {
            host.cancelBatchPostProcessingOnManualEdit();
            host.deleteBackward();
        }
    }

    void onDown(float rawX, float rawY) {
        cancel(true);
        host.setButtonPressed(true);
        host.hapticKeyTap();
        host.onNonSpaceInput();
        slide.onDown(rawX, rawY);
        repeatFired = false;
        lastWords = 0;
        slideActive = false;
        aborted = false;
        final int capturedSession = host.currentSession();
        gestureSession = capturedSession;
        holdRunnable = () -> onHoldTimeout(capturedSession);
        host.postDelayed(holdRunnable, longPressTimeoutMs);
    }

    void onMove(float rawX, float rawY) {
        if (repeatFired || aborted || gestureSession != host.currentSession()) {
            return;
        }
        int words = slide.onMove(rawX, rawY);
        if (!slide.isStill()) {
            stopTimers();
        }
        if (words > 0) slideActive = true;
        if (words != lastWords) {
            lastWords = words;
            host.hapticCursorTick();
            if (words > 0) {
                host.paintDangerVisual();
                host.onDeleteSlideSelect(words);
            } else {
                host.resetNormalVisual();
                host.onDeleteSlideCancel();
            }
        }
    }

    void onUp() {
        host.setButtonPressed(false);
        stopTimers();
        host.resetNormalVisual();
        boolean validGesture = !aborted && gestureSession == host.currentSession();
        int commitWords = lastWords;
        boolean wasSlide = slideActive;
        boolean wasRepeat = repeatFired;
        lastWords = 0;
        slideActive = false;
        repeatFired = false;
        aborted = false;
        gestureSession = -1;
        if (validGesture) {
            if (commitWords > 0) {
                host.onDeleteSlideCommit(commitWords);
            } else if (wasSlide) {
                host.onDeleteSlideCancel();
            } else if (!wasRepeat && slide.isTap()) {
                host.cancelBatchPostProcessingOnManualEdit();
                host.deleteBackward();
            }
        } else if (wasSlide || commitWords > 0) {
            host.onDeleteSlideCancel();
        }
    }

    void onHoldTimeout(int capturedSession) {
        if (host.isBottomBarLocked() || !host.isInputActive()
                || gestureSession != capturedSession
                || capturedSession != host.currentSession()
                || !host.isButtonPressed()
                || !slide.isStill()
                || aborted) {
            return;
        }
        repeatFired = true;
        host.cancelBatchPostProcessingOnManualEdit();
        host.hapticCursorTick();
        host.deleteBackward();
        host.postDelayed(repeatRunnable, REPEAT_INTERVAL_MS);
    }

    void onRepeatTick() {
        if (host.isBottomBarLocked() || !host.isInputActive()
                || gestureSession != host.currentSession()
                || !host.isButtonPressed()) {
            cancel(true);
            return;
        }
        host.hapticCursorTick();
        host.deleteBackward();
        host.postDelayed(repeatRunnable, REPEAT_INTERVAL_MS);
    }

    void stopTimers() {
        host.removeCallbacks(repeatRunnable);
        if (holdRunnable != null) {
            host.removeCallbacks(holdRunnable);
            holdRunnable = null;
        }
    }

    void resetVisual() {
        host.resetNormalVisual();
    }

    void cancel(boolean restoreSelection) {
        stopTimers();
        aborted = true;
        repeatFired = false;
        gestureSession = -1;
        host.setButtonPressed(false);
        host.resetNormalVisual();
        if (slideActive || lastWords > 0) {
            lastWords = 0;
            slideActive = false;
            if (restoreSelection) {
                host.onDeleteSlideCancel();
            } else {
                host.resetDeleteSlideState();
            }
        }
    }
}
