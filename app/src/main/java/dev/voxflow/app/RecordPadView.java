package dev.voxflow.app;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import com.google.android.material.color.MaterialColors;

/**
 * Unified solid-filled action pad for the voice keyboard.
 *
 * <p>Stays solid-filled across all states for consistent visual weight,
 * morphs its gradient fill smoothly along a vibrant HSV arc, crossfades the
 * centered semantic icon (Mic / Stop / Waveform / Sparkles), and draws a
 * zero-allocation luminous progress arc gliding along the rounded-rectangle
 * perimeter during busy states ({@code LOADING}, {@code TRANSCRIBING},
 * {@code POST_PROCESSING}).
 */
public class RecordPadView extends FrameLayout {

    private static final float CORNER_RADIUS_DP = 12f;
    private static final float ARC_STROKE_DP = 2.4f;
    private static final long COLOR_MORPH_MS = 420L;
    private static final float ARC_LAPS_PER_SEC = 0.56f;

    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint outlinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF fillRect = new RectF();
    private final RectF arcRect = new RectF();
    private final Path perimeterPath = new Path();
    private final PathMeasure perimeterMeasure = new PathMeasure();
    private final Path arcSegmentPath = new Path();
    private final Path arcTailPath = new Path();
    private final float[] hsvFrom = new float[3];
    private final float[] hsvTo = new float[3];
    private final float[] hsvOut = new float[3];

    // Theme tokens resolved once from this view's themed context.
    private int idleFillColor;
    private int idleIconColor;
    private int idleOutlineColor;
    private int secondaryIdleFillColor;
    private int secondaryIdleIconColor;
    private boolean secondaryIdleStyle = false;
    private boolean translating = false;
    private int noMicFillColor;
    private int noMicIconColor;
    private int loadingStartColor;
    private int loadingEndColor;
    private int loadingArcColor;
    private int loadingIconColor;
    private int recStartColor;
    private int recEndColor;
    private int recIconColor;
    private int asrStartColor;
    private int asrEndColor;
    private int asrArcColor;
    private int asrIconColor;
    private int aiStartColor;
    private int aiEndColor;
    private int aiArcColor;
    private int aiIconColor;

    // Animated fill / icon / perimeter-arc values.
    private int currentStartColor;
    private int currentEndColor;
    private int currentIconColor;
    private int currentArcColor;
    private float currentArcAlpha = 0f;

    private int fromStartColor;
    private int fromEndColor;
    private int fromIconColor;
    private int fromArcColor;
    private float fromArcAlpha;
    private int toStartColor;
    private int toEndColor;
    private int toIconColor;
    private int toArcColor;
    private float toArcAlpha;

    private LinearGradient fillShader;
    private int shaderStartColor;
    private int shaderEndColor;
    private int shaderHeight = -1;

    private float cornerRadius;
    private float arcStrokeWidth;
    private float perimeterLength = 0f;

    private WaveformView.WaveState state = WaveformView.WaveState.IDLE;
    private boolean hasMicPermission = true;
    private boolean stateInitialized = false;
    private int currentIconRes = 0;

    private ValueAnimator morphAnimator;
    private float arcPhase = 0f;
    private long lastFrameMs = 0L;
    private boolean frameScheduled = false;

    private final Runnable frameTicker = new Runnable() {
        @Override
        public void run() {
            frameScheduled = false;
            if (!shouldAnimateArc()) return;
            long now = SystemClock.uptimeMillis();
            float dt = lastFrameMs == 0L ? (1f / 60f) : Math.min(0.05f, Math.max(0.001f, (now - lastFrameMs) / 1000f));
            lastFrameMs = now;
            arcPhase = (arcPhase + dt * ARC_LAPS_PER_SEC) % 1f;
            invalidate();
            scheduleNextFrame();
        }
    };

    public RecordPadView(Context context) {
        super(context);
        init(context);
    }

    public RecordPadView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public RecordPadView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    private void init(Context context) {
        setWillNotDraw(false);
        cornerRadius = dp(CORNER_RADIUS_DP);
        arcStrokeWidth = dp(ARC_STROKE_DP);

        idleFillColor = context.getColor(R.color.ime_accent);
        idleIconColor = context.getColor(R.color.ime_on_accent);
        idleOutlineColor = context.getColor(R.color.ime_accent_outline);
        secondaryIdleFillColor = context.getColor(R.color.ime_key_letter_fill);
        secondaryIdleIconColor = context.getColor(R.color.ime_text);
        noMicFillColor = context.getColor(R.color.ime_key_action_fill);
        noMicIconColor = context.getColor(R.color.ime_text_secondary);

        loadingStartColor = context.getColor(R.color.pad_loading_start);
        loadingEndColor = context.getColor(R.color.pad_loading_end);
        loadingArcColor = context.getColor(R.color.pad_loading_arc);
        loadingIconColor = context.getColor(R.color.pad_loading_icon);

        recStartColor = context.getColor(R.color.pad_rec_start);
        recEndColor = context.getColor(R.color.pad_rec_end);
        recIconColor = context.getColor(R.color.pad_rec_icon);

        asrStartColor = context.getColor(R.color.pad_asr_start);
        asrEndColor = context.getColor(R.color.pad_asr_end);
        asrArcColor = context.getColor(R.color.pad_asr_arc);
        asrIconColor = context.getColor(R.color.pad_asr_icon);

        aiStartColor = context.getColor(R.color.pad_ai_start);
        aiEndColor = context.getColor(R.color.pad_ai_end);
        aiArcColor = context.getColor(R.color.pad_ai_arc);
        aiIconColor = context.getColor(R.color.pad_ai_icon);

        currentStartColor = idleFillColor;
        currentEndColor = idleFillColor;
        currentIconColor = idleIconColor;
        currentArcColor = loadingArcColor;
        currentArcAlpha = 0f;

        fillPaint.setStyle(Paint.Style.FILL);
        outlinePaint.setStyle(Paint.Style.STROKE);
        outlinePaint.setStrokeWidth(dp(1f));
        trackPaint.setStyle(Paint.Style.STROKE);
        trackPaint.setStrokeWidth(arcStrokeWidth * 0.85f);
        arcPaint.setStyle(Paint.Style.STROKE);
        arcPaint.setStrokeWidth(arcStrokeWidth);
        arcPaint.setStrokeCap(Paint.Cap.ROUND);
        arcPaint.setStrokeJoin(Paint.Join.ROUND);
    }

    public WaveformView.WaveState getPadState() {
        return state;
    }

    public int getCurrentIconRes() {
        return currentIconRes;
    }

    public boolean isShowingProgressArc() {
        return currentArcAlpha > 0.05f || toArcAlpha > 0.05f;
    }

    /** Sets a custom corner radius in dp (e.g. 28 dp for the M2 voice keyboard pad). */
    public void setCornerRadiusDp(float radiusDp) {
        cornerRadius = dp(radiusDp);
        if (getWidth() > 0 && getHeight() > 0) {
            onSizeChanged(getWidth(), getHeight(), getWidth(), getHeight());
        }
        invalidate();
    }

    /** When true, POST_PROCESSING shows vf_translate instead of vf_spark. */
    public void setTranslating(boolean translating) {
        this.translating = translating;
    }

    /** Uses a calm studio surface fill in IDLE (for the secondary speaker pad in Dialogue). */
    public void setSecondaryIdleStyle(boolean secondary) {
        if (this.secondaryIdleStyle == secondary) return;
        this.secondaryIdleStyle = secondary;
        if (!stateInitialized) {
            currentStartColor = secondary ? secondaryIdleFillColor : idleFillColor;
            currentEndColor = currentStartColor;
            currentIconColor = secondary ? secondaryIdleIconColor : idleIconColor;
            shaderHeight = -1;
            invalidate();
        }
    }

    /**
     * Synchronizes this pad's gradient, semantic icon, and perimeter progress
     * arc with the current keyboard state.
     */
    public void setPadState(WaveformView.WaveState nextState, boolean micPermissionGranted, ImageView iconView) {
        setPadState(nextState, micPermissionGranted, iconView, null);
    }

    public void setPadState(
            WaveformView.WaveState nextState,
            boolean micPermissionGranted,
            ImageView iconView,
            TextView labelView
    ) {
        setPadState(nextState, micPermissionGranted, iconView, labelView, null);
    }

    public void setPadState(
            WaveformView.WaveState nextState,
            boolean micPermissionGranted,
            ImageView iconView,
            TextView labelView,
            TextView subtitleView
    ) {
        if (nextState == null) nextState = WaveformView.WaveState.IDLE;
        boolean changed = !stateInitialized || nextState != state || micPermissionGranted != hasMicPermission;
        state = nextState;
        hasMicPermission = micPermissionGranted;

        int targetStart;
        int targetEnd;
        int targetIconTint;
        int targetArcTint;
        float targetArcVis;
        int targetIconRes;

        switch (nextState) {
            case RECORDING:
                targetStart = recStartColor;
                targetEnd = recEndColor;
                targetIconTint = recIconColor;
                targetArcTint = currentArcColor;
                targetArcVis = 0f;
                targetIconRes = R.drawable.vf_stop;
                break;
            case TRANSCRIBING:
                targetStart = asrStartColor;
                targetEnd = asrEndColor;
                targetIconTint = asrIconColor;
                targetArcTint = asrArcColor;
                targetArcVis = 1f;
                targetIconRes = R.drawable.vf_bars;
                break;
            case POST_PROCESSING:
                targetStart = aiStartColor;
                targetEnd = aiEndColor;
                targetIconTint = aiIconColor;
                targetArcTint = aiArcColor;
                targetArcVis = 1f;
                targetIconRes = translating ? R.drawable.vf_translate : R.drawable.vf_spark;
                break;
            case LOADING:
                targetStart = loadingStartColor;
                targetEnd = loadingEndColor;
                targetIconTint = loadingIconColor;
                targetArcTint = loadingArcColor;
                targetArcVis = 1f;
                targetIconRes = R.drawable.vf_bars;
                break;
            case IDLE:
            default:
                if (!micPermissionGranted) {
                    targetStart = noMicFillColor;
                    targetEnd = noMicFillColor;
                    targetIconTint = noMicIconColor;
                    targetIconRes = R.drawable.ic_mic_off;
                } else if (secondaryIdleStyle) {
                    targetStart = secondaryIdleFillColor;
                    targetEnd = secondaryIdleFillColor;
                    targetIconTint = secondaryIdleIconColor;
                    targetIconRes = R.drawable.vf_record;
                } else {
                    targetStart = idleFillColor;
                    targetEnd = idleFillColor;
                    targetIconTint = idleIconColor;
                    targetIconRes = R.drawable.vf_record;
                }
                targetArcTint = currentArcColor;
                targetArcVis = 0f;
                break;
        }

        boolean animate = stateInitialized && changed && ValueAnimator.areAnimatorsEnabled() && isAttachedToWindow();
        stateInitialized = true;

        if (iconView != null) {
            iconView.setVisibility(VISIBLE);
            applyIcon(iconView, targetIconRes, animate);
        }

        if (!changed && currentStartColor == targetStart && currentEndColor == targetEnd) {
            if (iconView != null) iconView.setColorFilter(currentIconColor);
            if (labelView != null) labelView.setTextColor(currentIconColor);
            if (subtitleView != null) subtitleView.setTextColor(currentIconColor);
            updateAnimationLoop();
            return;
        }

        if (morphAnimator != null) {
            morphAnimator.cancel();
            morphAnimator = null;
        }

        toStartColor = targetStart;
        toEndColor = targetEnd;
        toIconColor = targetIconTint;
        toArcColor = targetArcTint;
        toArcAlpha = targetArcVis;

        if (!animate) {
            currentStartColor = targetStart;
            currentEndColor = targetEnd;
            currentIconColor = targetIconTint;
            currentArcColor = targetArcTint;
            currentArcAlpha = targetArcVis;
            rebuildFillShaderIfNeeded();
            if (iconView != null) iconView.setColorFilter(currentIconColor);
            if (labelView != null) labelView.setTextColor(currentIconColor);
            if (subtitleView != null) subtitleView.setTextColor(currentIconColor);
            updateAnimationLoop();
            invalidate();
            return;
        }

        fromStartColor = currentStartColor;
        fromEndColor = currentEndColor;
        fromIconColor = currentIconColor;
        fromArcColor = currentArcColor;
        fromArcAlpha = currentArcAlpha;

        morphAnimator = ValueAnimator.ofFloat(0f, 1f);
        morphAnimator.setDuration(COLOR_MORPH_MS);
        morphAnimator.setInterpolator(new DecelerateInterpolator(1.3f));
        morphAnimator.addUpdateListener(anim -> {
            float f = (float) anim.getAnimatedValue();
            currentStartColor = blendHsv(fromStartColor, toStartColor, f);
            currentEndColor = blendHsv(fromEndColor, toEndColor, f);
            currentIconColor = blendRgb(fromIconColor, toIconColor, f);
            currentArcColor = blendHsv(fromArcColor, toArcColor, f);
            currentArcAlpha = fromArcAlpha + (toArcAlpha - fromArcAlpha) * f;
            rebuildFillShaderIfNeeded();
            if (iconView != null) iconView.setColorFilter(currentIconColor);
            if (labelView != null) labelView.setTextColor(currentIconColor);
            if (subtitleView != null) subtitleView.setTextColor(currentIconColor);
            updateAnimationLoop();
            invalidate();
        });
        morphAnimator.start();
        updateAnimationLoop();
    }

    private void applyIcon(ImageView iconView, int targetIconRes, boolean animate) {
        if (targetIconRes == currentIconRes) return;
        currentIconRes = targetIconRes;
        iconView.animate().cancel();
        if (!animate) {
            iconView.setScaleX(1f);
            iconView.setScaleY(1f);
            iconView.setAlpha(1f);
            iconView.setImageResource(targetIconRes);
            return;
        }
        iconView.animate()
                .alpha(0f)
                .scaleX(0.76f)
                .scaleY(0.76f)
                .setDuration(95L)
                .withEndAction(() -> {
                    iconView.setImageResource(targetIconRes);
                    iconView.setColorFilter(currentIconColor);
                    iconView.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(150L)
                            .start();
                })
                .start();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        fillRect.set(0f, 0f, w, h);
        float inset = arcStrokeWidth * 0.72f;
        arcRect.set(inset, inset, Math.max(inset, w - inset), Math.max(inset, h - inset));
        float innerCorner = Math.max(0f, cornerRadius - inset);
        perimeterPath.rewind();
        if (w > inset * 2f && h > inset * 2f) {
            perimeterPath.addRoundRect(arcRect, innerCorner, innerCorner, Path.Direction.CW);
            perimeterMeasure.setPath(perimeterPath, false);
            perimeterLength = perimeterMeasure.getLength();
        } else {
            perimeterLength = 0f;
        }
        shaderHeight = -1;
        rebuildFillShaderIfNeeded();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (getWidth() <= 0 || getHeight() <= 0) return;

        rebuildFillShaderIfNeeded();
        if (fillShader != null) {
            fillPaint.setShader(fillShader);
        } else {
            fillPaint.setShader(null);
            fillPaint.setColor(currentStartColor);
        }
        canvas.drawRoundRect(fillRect, cornerRadius, cornerRadius, fillPaint);

        if (state == WaveformView.WaveState.IDLE && hasMicPermission && !secondaryIdleStyle
                && Color.alpha(idleOutlineColor) > 0) {
            outlinePaint.setColor(idleOutlineColor);
            float half = outlinePaint.getStrokeWidth() / 2f;
            canvas.drawRoundRect(half, half, getWidth() - half, getHeight() - half,
                    Math.max(0f, cornerRadius - half), Math.max(0f, cornerRadius - half), outlinePaint);
        }

        if (currentArcAlpha > 0.01f && perimeterLength > 0f) {
            int arcRgb = currentArcColor & 0x00FFFFFF;
            // Subtle perimeter track keeps the rounded-rect edge crisp.
            int trackAlpha = Math.round(255f * 0.18f * currentArcAlpha);
            trackPaint.setColor((trackAlpha << 24) | arcRgb);
            canvas.drawPath(perimeterPath, trackPaint);

            // Soft trailing tail behind the luminous progress arc.
            float headLen = perimeterLength * 0.24f;
            float tailLen = perimeterLength * 0.42f;
            float headStart = arcPhase * perimeterLength;
            float tailStart = headStart - (tailLen - headLen);
            if (tailStart < 0f) tailStart += perimeterLength;

            int tailAlpha = Math.round(255f * 0.34f * currentArcAlpha);
            arcPaint.setColor((tailAlpha << 24) | arcRgb);
            drawPerimeterSegment(canvas, arcTailPath, tailStart, tailLen, arcPaint);

            int headAlpha = Math.round(255f * 0.94f * currentArcAlpha);
            arcPaint.setColor((headAlpha << 24) | arcRgb);
            drawPerimeterSegment(canvas, arcSegmentPath, headStart, headLen, arcPaint);
        }
    }

    private void drawPerimeterSegment(Canvas canvas, Path scratch, float start, float len, Paint paint) {
        scratch.rewind();
        float end = start + len;
        if (end <= perimeterLength) {
            perimeterMeasure.getSegment(start, end, scratch, true);
        } else {
            perimeterMeasure.getSegment(start, perimeterLength, scratch, true);
            perimeterMeasure.getSegment(0f, end - perimeterLength, scratch, true);
        }
        canvas.drawPath(scratch, paint);
    }

    private void rebuildFillShaderIfNeeded() {
        int h = getHeight();
        if (h <= 0) return;
        if (fillShader != null
                && shaderHeight == h
                && shaderStartColor == currentStartColor
                && shaderEndColor == currentEndColor) {
            return;
        }
        shaderHeight = h;
        shaderStartColor = currentStartColor;
        shaderEndColor = currentEndColor;
        fillShader = new LinearGradient(
                0f, 0f, 0f, h,
                currentEndColor, currentStartColor,
                Shader.TileMode.CLAMP);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateAnimationLoop();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnimationLoop();
        if (morphAnimator != null) {
            morphAnimator.cancel();
            morphAnimator = null;
        }
        super.onDetachedFromWindow();
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        updateAnimationLoop();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        updateAnimationLoop();
    }

    private boolean shouldAnimateArc() {
        return isAttachedToWindow()
                && getVisibility() == VISIBLE
                && getWindowVisibility() == VISIBLE
                && ValueAnimator.areAnimatorsEnabled()
                && (currentArcAlpha > 0.01f || toArcAlpha > 0.01f);
    }

    private void updateAnimationLoop() {
        if (shouldAnimateArc()) {
            scheduleNextFrame();
        } else {
            stopAnimationLoop();
        }
    }

    private void scheduleNextFrame() {
        if (frameScheduled) return;
        frameScheduled = true;
        postOnAnimation(frameTicker);
    }

    private void stopAnimationLoop() {
        frameScheduled = false;
        lastFrameMs = 0L;
        removeCallbacks(frameTicker);
    }

    private int blendHsv(int from, int to, float ratio) {
        if (ratio <= 0f) return from;
        if (ratio >= 1f) return to;
        Color.colorToHSV(from, hsvFrom);
        Color.colorToHSV(to, hsvTo);
        if (hsvFrom[1] < 0.04f) hsvFrom[0] = hsvTo[0];
        if (hsvTo[1] < 0.04f) hsvTo[0] = hsvFrom[0];
        float dh = hsvTo[0] - hsvFrom[0];
        if (dh > 180f) dh -= 360f;
        if (dh < -180f) dh += 360f;
        hsvOut[0] = (hsvFrom[0] + dh * ratio + 360f) % 360f;
        hsvOut[1] = hsvFrom[1] + (hsvTo[1] - hsvFrom[1]) * ratio;
        hsvOut[2] = hsvFrom[2] + (hsvTo[2] - hsvFrom[2]) * ratio;
        return Color.HSVToColor(hsvOut);
    }

    private static int blendRgb(int from, int to, float ratio) {
        float inv = 1f - ratio;
        int r = Math.round(Color.red(from) * inv + Color.red(to) * ratio);
        int g = Math.round(Color.green(from) * inv + Color.green(to) * ratio);
        int b = Math.round(Color.blue(from) * inv + Color.blue(to) * ratio);
        return Color.rgb(r, g, b);
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }
}
