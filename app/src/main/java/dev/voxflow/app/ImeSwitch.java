package dev.voxflow.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.widget.CompoundButton;

import com.google.android.material.color.MaterialColors;

/**
 * On/off switch for the keyboard panel.
 *
 * <p>Drawn here so the track matches the brand scheme exactly: Material 3 size
 * 52 by 32 dp, primary track with an on-primary thumb when on, and an outline
 * ring when off so the track stays visible on the tonal surface (contrast
 * 4.3:1 instead of the 1.1:1 a bare off track would give). Behaviour,
 * accessibility and change events still come from {@link CompoundButton}.
 */
public class ImeSwitch extends CompoundButton {

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final int outline;
    private final int trackOn;
    private final int trackOff;
    private final int thumbOn;
    private final int thumbOff;
    private final float inset;

    public ImeSwitch(Context context, AttributeSet attrs) {
        super(context, attrs);
        setBackground(null);
        setClickable(true);
        setFocusable(true);
        trackOn = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorPrimary, 0xFF2F6BFF);
        trackOff = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorSurfaceVariant, 0xFFE3E4E9);
        thumbOn = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorOnPrimary, 0xFFFFFFFF);
        thumbOff = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorOnSurfaceVariant, 0xFF5E6158);
        outline = MaterialColors.getColor(this,
                com.google.android.material.R.attr.colorOutline, 0xFF71746B);
        outlinePaint.setStyle(Paint.Style.STROKE);
        outlinePaint.setStrokeWidth(dp(2f));
        inset = dp(3f);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        setMeasuredDimension((int) dp(52f), (int) dp(32f));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float h = getHeight();
        float w = getWidth();
        float radius = h / 2f;
        trackPaint.setColor(isChecked() ? trackOn : trackOff);
        canvas.drawRoundRect(0f, 0f, w, h, radius, radius, trackPaint);
        if (!isChecked()) {
            outlinePaint.setColor(outline);
            float stroke = outlinePaint.getStrokeWidth() / 2f;
            canvas.drawRoundRect(stroke, stroke, w - stroke, h - stroke,
                    radius, radius, outlinePaint);
        }

        float thumbRadius = radius - inset;
        float cx = isChecked() ? w - radius : radius;
        thumbPaint.setColor(isChecked() ? thumbOn : thumbOff);
        canvas.drawCircle(cx, radius, thumbRadius, thumbPaint);
    }

    @Override
    public void setChecked(boolean checked) {
        super.setChecked(checked);
        invalidate();
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
