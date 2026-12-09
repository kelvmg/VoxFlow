package dev.voxflow.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import com.google.android.material.color.MaterialColors;

/**
 * Equalizer-style channel tracks (W2): vertical full-height slots with live
 * symmetric level fill scrolling from right (newest) to left (oldest).
 */
public class WaveformView extends View {

    private static final int MAX_LEVELS = 64;
    private static final float MIN_BAR_DP = 4f;
    private static final float MAX_BAR_DP = 36f;
    private static final float BAR_WIDTH_DP = 4f;
    private static final float GAP_DP = 7f;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float[] levels = new float[0];
    private int bars = 0;
    private float barWidth;
    private float gap;
    private float radius;
    private float minHeight;
    private float maxHeight;
    private float smoothed;
    private boolean keyboardBars;
    private int trackColor = Color.TRANSPARENT;
    private int baseBarColor = 0xFF8A8C96;

    public WaveformView(Context context) {
        super(context);
        init();
    }

    public WaveformView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public WaveformView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init();
    }

    private void init() {
        radius = dp(2f);
        minHeight = dp(MIN_BAR_DP);
        maxHeight = dp(MAX_BAR_DP);
        baseBarColor = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF8A8C96);
        paint.setColor(baseBarColor);
        trackPaint.setColor(trackColor);
    }

    void useKeyboardBars() {
        keyboardBars = true;
        minHeight = dp(4f);
        maxHeight = dp(104f);
        radius = minHeight / 2f;
        if (getWidth() > 0) recomputeBars(getWidth());
    }

    public void setLevel(float level) {
        if (bars <= 0) return;
        // Drop the quiet-room noise floor so silence reads as calm centers, then
        // lift soft speech with a square root so a voice at arm's length moves cleanly.
        float clamped = Math.max(0f, Math.min(1f, (level - 0.02f) / 0.98f));
        clamped = (float) Math.sqrt(clamped);
        smoothed = smoothed * 0.50f + clamped * 0.50f;
        System.arraycopy(levels, 1, levels, 0, bars - 1);
        levels[bars - 1] = smoothed;
        invalidate();
    }

    public void reset() {
        smoothed = 0f;
        for (int i = 0; i < bars; i++) levels[i] = 0f;
        invalidate();
    }

    public void setBarColor(int color) {
        baseBarColor = color;
        paint.setColor(color);
        invalidate();
    }

    public void setTrackColor(int color) {
        trackColor = color;
        trackPaint.setColor(color);
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        recomputeBars(w);
    }

    private void recomputeBars(int width) {
        float bw = dp(keyboardBars ? 4f : BAR_WIDTH_DP);
        float wantedGap = dp(keyboardBars ? 5f : GAP_DP);
        int count = Math.max(8, (int) Math.floor((width + wantedGap) / (bw + wantedGap)));
        count = Math.min(count, MAX_LEVELS);
        // A very narrow view still needs a positive gap.
        while (count > 8 && count * bw + (count - 1) * dp(3f) > width) {
            count--;
        }
        bars = count;
        barWidth = bw;
        radius = bw / 2f;
        gap = count > 1 ? Math.max(0f, (width - count * bw) / (count - 1)) : 0f;
        levels = new float[count];
        smoothed = 0f;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bars <= 0 || getHeight() <= 0) return;
        float total = bars * barWidth + (bars - 1) * gap;
        float x = (getWidth() - total) / 2f;
        float fullH = getHeight();
        float centerY = fullH / 2f;
        float peakH = keyboardBars ? fullH : Math.min(fullH, maxHeight);
        boolean drawTracks = Color.alpha(trackColor) > 0;
        paint.setColor(baseBarColor);
        for (int i = 0; i < bars; i++) {
            if (drawTracks) {
                canvas.drawRoundRect(x, 0f, x + barWidth, fullH, radius, radius, trackPaint);
            }
            float height = minHeight + (peakH - minHeight)
                    * (float) Math.pow(levels[i], 0.7);
            height = Math.min(fullH, height);
            float top = centerY - height / 2f;
            canvas.drawRoundRect(x, top, x + barWidth, top + height, radius, radius, paint);
            x += barWidth + gap;
        }
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
