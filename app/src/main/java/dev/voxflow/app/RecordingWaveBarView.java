package dev.voxflow.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

/**
 * Compact waveform or flat progress bar rendered inside recording list cards.
 * Draws real mirrored bars when extracted audio peaks are available, and falls
 * back to a simple horizontal time track when peaks are not yet stored.
 */
public final class RecordingWaveBarView extends View {

    private float[] peaks = new float[0];
    private float progress = 0f;
    private final Paint mutedPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint activePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public RecordingWaveBarView(Context context) {
        super(context);
        init(context);
    }

    public RecordingWaveBarView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public RecordingWaveBarView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        mutedPaint.setStyle(Paint.Style.FILL);
        mutedPaint.setColor(ContextCompat.getColor(context, R.color.wave_bar_muted));
        activePaint.setStyle(Paint.Style.FILL);
        activePaint.setColor(ContextCompat.getColor(context, R.color.md_primary));
        trackPaint.setStyle(Paint.Style.FILL);
        trackPaint.setColor(ContextCompat.getColor(context, R.color.wave_track_bg));
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    public void setPeaks(@Nullable float[] peaks) {
        this.peaks = peaks == null ? new float[0] : peaks;
        invalidate();
    }

    public void setProgress(float progress) {
        this.progress = Math.max(0f, Math.min(1f, progress));
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0f || h <= 0f) return;

        float d = getResources().getDisplayMetrics().density;
        float cy = h * 0.5f;

        if (peaks.length == 0) {
            float barH = 3.5f * d;
            float r = barH * 0.5f;
            rect.set(0f, cy - r, w, cy + r);
            canvas.drawRoundRect(rect, r, r, trackPaint);
            if (progress > 0f) {
                rect.set(0f, cy - r, w * progress, cy + r);
                canvas.drawRoundRect(rect, r, r, activePaint);
            }
            return;
        }

        float barW = 2.4f * d;
        float gap = 2.0f * d;
        float step = barW + gap;
        int count = Math.max(8, (int) Math.floor((w + gap) / step));
        float totalW = count * barW + (count - 1) * gap;
        float startX = (w - totalW) * 0.5f;
        float minH = 4f * d;
        float maxH = Math.max(minH, h - 2f * d);
        float radius = barW * 0.5f;

        for (int i = 0; i < count; i++) {
            float t = count <= 1 ? 0f : (float) i / (float) (count - 1);
            int idx = Math.min(peaks.length - 1, Math.round(t * (peaks.length - 1)));
            float amp = Math.max(0f, Math.min(1f, peaks[idx]));
            float barH = minH + amp * (maxH - minH);
            float left = startX + i * step;
            float top = cy - barH * 0.5f;
            rect.set(left, top, left + barW, top + barH);
            boolean played = progress > 0f && t <= progress;
            canvas.drawRoundRect(rect, radius, radius, played ? activePaint : mutedPaint);
        }
    }
}
