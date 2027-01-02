package dev.voxflow.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import android.widget.SeekBar;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.ColorUtils;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import com.google.android.material.color.MaterialColors;

import java.util.ArrayList;
import java.util.List;

/**
 * YouTube-style segmented audio timeline bar where each transcript turn renders
 * as a speaker-colored chapter block with manual bookmark ticks and smooth scrubbing.
 */
public class TimelineSeekBarView extends View {
    public interface Listener {
        void onScrubStart();
        void onScrubProgress(long positionMs);
        void onScrubStop(long positionMs);
        default void onScrubCancel(long originalPositionMs) {
            onScrubStop(originalPositionMs);
        }
    }

    public static final class Segment {
        public final long startMs;
        public final long endMs;
        public final int color;

        public Segment(long startMs, long endMs, int color) {
            this.startMs = Math.max(0L, startMs);
            this.endMs = Math.max(this.startMs, endMs);
            this.color = color;
        }
    }

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint markPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbStrokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF segRect = new RectF();

    private final List<Segment> segments = new ArrayList<>();
    private final List<Long> bookmarkTimesMs = new ArrayList<>();

    private long durationMs = 1L;
    private long progressMs = 0L;
    private long scrubStartMs = 0L;
    private boolean dragging = false;
    private Listener listener;

    private float density;
    private int defaultActiveColor;
    private int defaultTrackColor;
    private int bookmarkColor;
    private int thumbFillColor;
    private int thumbStrokeColor;

    public TimelineSeekBarView(Context context) {
        super(context);
        init(context);
    }

    public TimelineSeekBarView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public TimelineSeekBarView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private static final long A11Y_STEP_MS = 10_000L;

    private void init(Context context) {
        density = context.getResources().getDisplayMetrics().density;
        defaultActiveColor = context.getColor(R.color.md_primary);
        defaultTrackColor = MaterialColors.getColor(
                this, com.google.android.material.R.attr.colorOutlineVariant, 0xFF3C4148);
        bookmarkColor = context.getColor(R.color.status_warn);
        thumbFillColor = context.getColor(R.color.md_primary_container);
        thumbStrokeColor = context.getColor(R.color.md_on_primary_container);

        trackPaint.setStyle(Paint.Style.FILL);
        markPaint.setStyle(Paint.Style.FILL);
        markPaint.setColor(bookmarkColor);

        thumbFillPaint.setStyle(Paint.Style.FILL);
        thumbFillPaint.setColor(thumbFillColor);

        thumbStrokePaint.setStyle(Paint.Style.STROKE);
        thumbStrokePaint.setStrokeWidth(2f * density);
        thumbStrokePaint.setColor(thumbStrokeColor);

        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        ViewCompat.setAccessibilityDelegate(this, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                          @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(SeekBar.class.getName());
                info.setContentDescription(buildA11yDescription());
                info.setRangeInfo(AccessibilityNodeInfoCompat.RangeInfoCompat.obtain(
                        AccessibilityNodeInfoCompat.RangeInfoCompat.RANGE_TYPE_INT,
                        0f,
                        (float) durationMs,
                        (float) progressMs));
                if (isEnabled() && durationMs > 0L) {
                    if (progressMs < durationMs) {
                        info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_FORWARD);
                    }
                    if (progressMs > 0L) {
                        info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SCROLL_BACKWARD);
                    }
                    info.addAction(AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SET_PROGRESS);
                }
            }

            @Override
            public boolean performAccessibilityAction(@NonNull View host, int action, @Nullable Bundle args) {
                if (!isEnabled() || durationMs <= 0L) {
                    return super.performAccessibilityAction(host, action, args);
                }
                if (action == AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD) {
                    seekFromAccessibility(Math.min(durationMs, progressMs + A11Y_STEP_MS));
                    return true;
                }
                if (action == AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD) {
                    seekFromAccessibility(Math.max(0L, progressMs - A11Y_STEP_MS));
                    return true;
                }
                if (action == AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_SET_PROGRESS.getId()
                        && args != null
                        && args.containsKey(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_PROGRESS_VALUE)) {
                    float val = args.getFloat(AccessibilityNodeInfoCompat.ACTION_ARGUMENT_PROGRESS_VALUE);
                    long target = Math.max(0L, Math.min(durationMs, Math.round(val)));
                    seekFromAccessibility(target);
                    return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
    }

    private String buildA11yDescription() {
        return getContext().getString(
                R.string.timeline_seekbar_cd,
                RecorderMark.formatTime(progressMs),
                RecorderMark.formatTime(durationMs));
    }

    private void seekFromAccessibility(long targetMs) {
        long clamped = Math.max(0L, Math.min(targetMs, durationMs));
        progressMs = clamped;
        invalidate();
        if (listener != null) {
            listener.onScrubStart();
            listener.onScrubProgress(clamped);
            listener.onScrubStop(clamped);
        }
        announceForAccessibility(buildA11yDescription());
    }

    public void setListener(@Nullable Listener listener) {
        this.listener = listener;
    }

    public void setDurationMs(long durationMs) {
        this.durationMs = Math.max(1L, durationMs);
        if (progressMs > this.durationMs) {
            progressMs = this.durationMs;
        }
        invalidate();
    }

    public long getDurationMs() {
        return durationMs;
    }

    public void setProgressMs(long progressMs) {
        long clamped = Math.max(0L, Math.min(progressMs, durationMs));
        if (this.progressMs != clamped) {
            this.progressMs = clamped;
            invalidate();
        }
    }

    public long getProgressMs() {
        return progressMs;
    }

    public void setTimelineData(@Nullable List<Segment> newSegments, @Nullable List<Long> newBookmarks) {
        segments.clear();
        if (newSegments != null) {
            segments.addAll(newSegments);
        }
        bookmarkTimesMs.clear();
        if (newBookmarks != null) {
            bookmarkTimesMs.addAll(newBookmarks);
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int desiredHeight = Math.round(48f * density);
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int height = resolveSize(desiredHeight, heightMeasureSpec);
        setMeasuredDimension(width, height);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float padH = 9f * density;
        float left = getPaddingLeft() + padH;
        float right = getWidth() - getPaddingRight() - padH;
        float trackWidth = right - left;
        if (trackWidth <= 1f) return;

        float centerY = getHeight() * 0.5f;
        float barHeight = (dragging ? 8f : 6f) * density;
        float top = centerY - barHeight * 0.5f;
        float bottom = centerY + barHeight * 0.5f;
        float radius = barHeight * 0.5f;

        float progressFrac = durationMs <= 0L ? 0f : (float) progressMs / (float) durationMs;
        progressFrac = Math.max(0f, Math.min(1f, progressFrac));
        float playheadX = left + trackWidth * progressFrac;

        if (segments.isEmpty()) {
            // Unsegmented fallback bar
            trackPaint.setColor(defaultTrackColor);
            segRect.set(left, top, right, bottom);
            canvas.drawRoundRect(segRect, radius, radius, trackPaint);

            if (playheadX > left) {
                trackPaint.setColor(defaultActiveColor);
                segRect.set(left, top, playheadX, bottom);
                canvas.drawRoundRect(segRect, radius, radius, trackPaint);
            }
        } else {
            // Base subtle background track for any uncovered gaps
            trackPaint.setColor(ColorUtils.setAlphaComponent(defaultTrackColor, 95));
            segRect.set(left, top, right, bottom);
            canvas.drawRoundRect(segRect, radius, radius, trackPaint);

            float gapPx = 2f * density;
            float minSegWidth = 3f * density;
            int count = segments.size();

            for (int i = 0; i < count; i++) {
                Segment seg = segments.get(i);
                float fStart = Math.max(0f, Math.min(1f, (float) seg.startMs / (float) durationMs));
                float fEnd = Math.max(fStart, Math.min(1f, (float) seg.endMs / (float) durationMs));
                float x0 = left + trackWidth * fStart;
                float x1 = left + trackWidth * fEnd;
                if (i > 0) x0 += gapPx * 0.5f;
                if (i < count - 1) x1 -= gapPx * 0.5f;
                if (x1 - x0 < minSegWidth) {
                    x1 = Math.min(right, x0 + minSegWidth);
                }
                if (x1 <= x0) continue;

                // Dim future portion, vivid played portion
                int dimmed = ColorUtils.setAlphaComponent(seg.color, 95);
                if (playheadX <= x0) {
                    trackPaint.setColor(dimmed);
                    segRect.set(x0, top, x1, bottom);
                    canvas.drawRoundRect(segRect, radius, radius, trackPaint);
                } else if (playheadX >= x1) {
                    trackPaint.setColor(seg.color);
                    segRect.set(x0, top, x1, bottom);
                    canvas.drawRoundRect(segRect, radius, radius, trackPaint);
                } else {
                    // Split segment at playhead
                    trackPaint.setColor(dimmed);
                    segRect.set(x0, top, x1, bottom);
                    canvas.drawRoundRect(segRect, radius, radius, trackPaint);

                    canvas.save();
                    canvas.clipRect(x0, top - 1f, playheadX, bottom + 1f);
                    trackPaint.setColor(seg.color);
                    segRect.set(x0, top, x1, bottom);
                    canvas.drawRoundRect(segRect, radius, radius, trackPaint);
                    canvas.restore();
                }
            }
        }

        // Draw user bookmarks as crisp markers right above/on the timeline
        if (!bookmarkTimesMs.isEmpty()) {
            float markR = 2.6f * density;
            for (Long bMs : bookmarkTimesMs) {
                if (bMs == null || bMs < 0L || bMs > durationMs) continue;
                float bx = left + trackWidth * ((float) bMs / (float) durationMs);
                canvas.drawCircle(bx, top - markR - 1.5f * density, markR, markPaint);
            }
        }

        // Draw playhead thumb
        float thumbR = (dragging ? 8f : 6.2f) * density;
        canvas.drawCircle(playheadX, centerY, thumbR, thumbFillPaint);
        canvas.drawCircle(playheadX, centerY, thumbR, thumbStrokePaint);
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (!isEnabled()) return false;
        float padH = 9f * density;
        float left = getPaddingLeft() + padH;
        float right = getWidth() - getPaddingRight() - padH;
        float trackWidth = Math.max(1f, right - left);

        float frac = (event.getX() - left) / trackWidth;
        frac = Math.max(0f, Math.min(1f, frac));
        long targetMs = Math.round(frac * durationMs);

        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragging = true;
                scrubStartMs = progressMs;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                progressMs = targetMs;
                invalidate();
                if (listener != null) {
                    listener.onScrubStart();
                    listener.onScrubProgress(targetMs);
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                progressMs = targetMs;
                invalidate();
                if (listener != null) {
                    listener.onScrubProgress(targetMs);
                }
                return true;
            case MotionEvent.ACTION_UP:
                dragging = false;
                progressMs = targetMs;
                invalidate();
                if (listener != null) {
                    listener.onScrubStop(targetMs);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                progressMs = scrubStartMs;
                invalidate();
                if (listener != null) {
                    listener.onScrubCancel(scrubStartMs);
                }
                return true;
            default:
                return super.onTouchEvent(event);
        }
    }
}
