package dev.voxflow.app;

import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Shader;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * Mirrored capsule-bar waveform visualizer (24-32 bars) supporting five
 * semantic states with 60 fps physics, smooth color/height morphing, and zero
 * allocations inside {@link #onDraw(Canvas)}.
 */
public class WaveformView extends View {

    public enum WaveState {
        IDLE,
        LOADING,
        RECORDING,
        TRANSCRIBING,
        POST_PROCESSING
    }

    private static final int MIN_BARS = 24;
    private static final int MAX_BARS = 32;
    private static final float BAR_WIDTH_DP = 3.5f;
    private static final float GAP_DP = 3.5f;
    private static final float MIN_HEIGHT_DP = 3.5f;
    private static final float MAX_KEYBOARD_HEIGHT_DP = 96f;
    private static final int EDGE_FADE_BARS = 4;
    private static final float ATTACK = 0.45f;
    private static final float RELEASE = 0.14f;
    private static final long COLOR_MORPH_MS = 280L;

    private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix shaderMatrix = new Matrix();
    private final ArgbEvaluator argbEvaluator = new ArgbEvaluator();
    private final int[] gradientColors = new int[3];
    private final float[] gradientPositions = new float[]{0f, 0.5f, 1f};

    // Theme tokens resolved once from this view's themed context.
    private int idleColor;
    private int loadingBgColor;
    private int loadingPulseColor;
    private int recStartColor;
    private int recEndColor;
    private int asrStartColor;
    private int asrEndColor;
    private int aiStartColor;
    private int aiEndColor;

    // Active morphed gradient endpoints (center -> tip).
    private int currentStartColor;
    private int currentEndColor;
    private int animFromStart;
    private int animFromEnd;
    private int animToStart;
    private int animToEnd;
    private LinearGradient barShader;
    private int shaderStartColor;
    private int shaderEndColor;
    private ValueAnimator colorAnimator;

    // Pre-allocated per-bar buffers (reallocated only in recomputeBars).
    private int bars = 0;
    private float barWidth;
    private float gap;
    private float cornerRadius;
    private float minHeight;
    private float maxHeight;
    private float[] rawHistory = new float[0];
    private float[] targetLevels = new float[0];
    private float[] currentLevels = new float[0];
    private float[] smoothedLevels = new float[0];
    private float[] bellWeights = new float[0];
    private float[] edgeAlphas = new float[0];

    private WaveState state = WaveState.IDLE;
    private float smoothedRms = 0f;
    private float phaseSeconds = 0f;
    private long lastFrameMs = 0L;
    private boolean frameScheduled = false;

    private final Runnable frameTicker = new Runnable() {
        @Override
        public void run() {
            frameScheduled = false;
            if (!shouldAnimate()) return;
            long now = SystemClock.uptimeMillis();
            float dt = lastFrameMs == 0L ? (1f / 60f) : Math.min(0.05f, Math.max(0.001f, (now - lastFrameMs) / 1000f));
            lastFrameMs = now;
            stepPhysics(dt);
            invalidate();
            scheduleNextFrame();
        }
    };

    public WaveformView(Context context) {
        super(context);
        init(context);
    }

    public WaveformView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public WaveformView(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init(context);
    }

    private void init(Context context) {
        minHeight = dp(MIN_HEIGHT_DP);
        maxHeight = dp(MAX_KEYBOARD_HEIGHT_DP);
        idleColor = context.getColor(R.color.wave_idle);
        loadingBgColor = context.getColor(R.color.wave_loading_bg);
        loadingPulseColor = context.getColor(R.color.wave_loading_pulse);
        recStartColor = context.getColor(R.color.wave_rec_start);
        recEndColor = context.getColor(R.color.wave_rec_end);
        asrStartColor = context.getColor(R.color.wave_asr_start);
        asrEndColor = context.getColor(R.color.wave_asr_end);
        aiStartColor = context.getColor(R.color.wave_ai_start);
        aiEndColor = context.getColor(R.color.wave_ai_end);

        currentStartColor = idleColor;
        currentEndColor = idleColor;
        barPaint.setStyle(Paint.Style.FILL);
        rebuildShaderIfNeeded();
    }

    /** Configures full keyboard capsule vertical amplitude. */
    void useKeyboardBars() {
        minHeight = dp(MIN_HEIGHT_DP);
        maxHeight = dp(MAX_KEYBOARD_HEIGHT_DP);
        if (getWidth() > 0) recomputeBars(getWidth());
    }

    public WaveState getWaveState() {
        return state;
    }

    public void setWaveState(WaveState next) {
        if (next == null || next == state) return;
        WaveState previous = state;
        state = next;
        if (next == WaveState.IDLE || (next == WaveState.RECORDING && previous != WaveState.RECORDING)) {
            smoothedRms = 0f;
            for (int i = 0; i < bars; i++) {
                rawHistory[i] = 0f;
                if (next == WaveState.IDLE) targetLevels[i] = 0f;
            }
        }
        morphColorsTo(next);
        if (!areAnimationsEnabled()) {
            // Settle synchronously when system animations are disabled.
            stepPhysics(0.25f);
        }
        updateAnimationLoop();
        invalidate();
    }

    public void setLevel(float level) {
        if (bars <= 0) return;
        float clamped = Math.max(0f, Math.min(1f, (level - 0.02f) / 0.98f));
        clamped = (float) Math.sqrt(clamped);
        float k = clamped > smoothedRms ? ATTACK : RELEASE;
        smoothedRms += (clamped - smoothedRms) * k;

        // Symmetric outward propagation from the center so mirrored bars feel
        // balanced around the microphone peak while reacting to every syllable.
        int center = bars / 2;
        for (int i = 0; i < center - 1; i++) {
            rawHistory[i] = rawHistory[i + 1];
        }
        for (int i = bars - 1; i > center; i--) {
            rawHistory[i] = rawHistory[i - 1];
        }
        if (center > 0) rawHistory[center - 1] = smoothedRms;
        rawHistory[center] = smoothedRms;

        if (state == WaveState.RECORDING) {
            if (!areAnimationsEnabled() || !frameScheduled) {
                stepPhysics(1f / 60f);
            }
            invalidate();
        }
    }

    public void reset() {
        smoothedRms = 0f;
        for (int i = 0; i < bars; i++) {
            rawHistory[i] = 0f;
            targetLevels[i] = 0f;
            currentLevels[i] = 0f;
            smoothedLevels[i] = 0f;
        }
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        recomputeBars(w);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateAnimationLoop();
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnimationLoop();
        if (colorAnimator != null) {
            colorAnimator.cancel();
            colorAnimator = null;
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

    private void recomputeBars(int width) {
        if (width <= 0) return;
        float desiredBw = dp(BAR_WIDTH_DP);
        float desiredGap = dp(GAP_DP);
        int count = (int) Math.floor((width + desiredGap) / (desiredBw + desiredGap));
        count = Math.max(MIN_BARS, Math.min(MAX_BARS, count));

        float required = count * desiredBw + (count - 1) * desiredGap;
        float scale = required > width ? (width / required) : 1f;
        barWidth = desiredBw * scale;
        gap = desiredGap * scale;
        cornerRadius = barWidth / 2f;
        minHeight = barWidth;

        if (count != bars) {
            bars = count;
            rawHistory = new float[count];
            targetLevels = new float[count];
            currentLevels = new float[count];
            smoothedLevels = new float[count];
            bellWeights = new float[count];
            edgeAlphas = new float[count];
            for (int i = 0; i < count; i++) {
                float x = count > 1 ? i / (float) (count - 1) : 0.5f;
                bellWeights[i] = (float) Math.pow(Math.sin(Math.PI * x), 1.5);
                int edgeDist = Math.min(i, count - 1 - i);
                edgeAlphas[i] = edgeDist >= EDGE_FADE_BARS
                        ? 1.0f
                        : 0.20f + (edgeDist / (float) EDGE_FADE_BARS) * 0.80f;
            }
        }
        invalidate();
    }

    private void morphColorsTo(WaveState next) {
        int targetStart = startColorFor(next);
        int targetEnd = endColorFor(next);
        if (colorAnimator != null) {
            colorAnimator.cancel();
        }
        if (!areAnimationsEnabled() || !isAttachedToWindow()) {
            currentStartColor = targetStart;
            currentEndColor = targetEnd;
            rebuildShaderIfNeeded();
            return;
        }
        animFromStart = currentStartColor;
        animFromEnd = currentEndColor;
        animToStart = targetStart;
        animToEnd = targetEnd;
        colorAnimator = ValueAnimator.ofFloat(0f, 1f);
        colorAnimator.setDuration(COLOR_MORPH_MS);
        colorAnimator.setInterpolator(new DecelerateInterpolator());
        colorAnimator.addUpdateListener(anim -> {
            float fraction = (float) anim.getAnimatedValue();
            currentStartColor = (Integer) argbEvaluator.evaluate(fraction, animFromStart, animToStart);
            currentEndColor = (Integer) argbEvaluator.evaluate(fraction, animFromEnd, animToEnd);
            rebuildShaderIfNeeded();
            invalidate();
        });
        colorAnimator.start();
    }

    private int startColorFor(WaveState s) {
        switch (s) {
            case LOADING: return loadingPulseColor;
            case RECORDING: return recStartColor;
            case TRANSCRIBING: return asrStartColor;
            case POST_PROCESSING: return aiStartColor;
            case IDLE:
            default: return idleColor;
        }
    }

    private int endColorFor(WaveState s) {
        switch (s) {
            case LOADING: return loadingPulseColor;
            case RECORDING: return recEndColor;
            case TRANSCRIBING: return asrEndColor;
            case POST_PROCESSING: return aiEndColor;
            case IDLE:
            default: return idleColor;
        }
    }

    private void rebuildShaderIfNeeded() {
        if (barShader != null
                && shaderStartColor == currentStartColor
                && shaderEndColor == currentEndColor) {
            return;
        }
        shaderStartColor = currentStartColor;
        shaderEndColor = currentEndColor;
        gradientColors[0] = currentEndColor;
        gradientColors[1] = currentStartColor;
        gradientColors[2] = currentEndColor;
        barShader = new LinearGradient(
                0f, 0f, 0f, 1f,
                gradientColors, gradientPositions, Shader.TileMode.CLAMP);
    }

    private void stepPhysics(float dt) {
        if (bars <= 0) return;
        phaseSeconds += dt;
        float frameScale = Math.min(3f, dt * 60f);
        float atk = Math.min(1f, ATTACK * frameScale);
        float rel = Math.min(1f, RELEASE * frameScale);

        switch (state) {
            case IDLE:
                for (int i = 0; i < bars; i++) targetLevels[i] = 0f;
                break;
            case LOADING: {
                float head = ((phaseSeconds * 0.72f) % 1.36f) - 0.18f;
                for (int i = 0; i < bars; i++) {
                    float u = bars > 1 ? i / (float) (bars - 1) : 0.5f;
                    float d = u - head;
                    float pulse = (float) Math.exp(-d * d * 46.0);
                    targetLevels[i] = pulse * 0.34f;
                }
                break;
            }
            case RECORDING:
                for (int i = 0; i < bars; i++) {
                    float u = bars > 1 ? i / (float) (bars - 1) : 0.5f;
                    // Subtle live organic micro-modulation so steady vowels still breathe.
                    float micro = 0.88f + 0.12f * (float) Math.sin(u * 14f - phaseSeconds * 6f);
                    targetLevels[i] = Math.min(1f, rawHistory[i] * micro);
                }
                break;
            case TRANSCRIBING:
                for (int i = 0; i < bars; i++) {
                    float u = bars > 1 ? i / (float) (bars - 1) : 0.5f;
                    float dCenter = Math.abs(u - 0.5f) * 2f;
                    float wave = 0.5f + 0.5f * (float) Math.cos(dCenter * Math.PI * 3.0 - phaseSeconds * 5.2);
                    targetLevels[i] = 0.14f + 0.58f * wave;
                }
                break;
            case POST_PROCESSING:
                for (int i = 0; i < bars; i++) {
                    float u = bars > 1 ? i / (float) (bars - 1) : 0.5f;
                    float centered = (u - 0.5f) * 3.3f;
                    float centerMask = (float) Math.exp(-centered * centered);
                    float shimmer = 0.5f + 0.5f
                            * (float) Math.sin(u * Math.PI * 5.0 + phaseSeconds * 3.0)
                            * (float) Math.cos(u * Math.PI * 2.4 - phaseSeconds * 1.8);
                    targetLevels[i] = centerMask * (0.26f + 0.50f * shimmer);
                }
                break;
        }

        // Spatial neighbor smoothing [0.2, 0.6, 0.2] into smoothedLevels.
        for (int i = 0; i < bars; i++) {
            float left = targetLevels[i > 0 ? i - 1 : 0];
            float mid = targetLevels[i];
            float right = targetLevels[i + 1 < bars ? i + 1 : bars - 1];
            smoothedLevels[i] = 0.2f * left + 0.6f * mid + 0.2f * right;
        }

        // Asymmetric attack / release smoothing per bar.
        for (int i = 0; i < bars; i++) {
            float target = smoothedLevels[i];
            float current = currentLevels[i];
            float k = target > current ? atk : rel;
            currentLevels[i] = current + (target - current) * k;
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (bars <= 0 || getHeight() <= 0) return;

        float totalW = bars * barWidth + (bars - 1) * gap;
        float x = (getWidth() - totalW) / 2f;
        float fullH = getHeight();
        float centerY = fullH / 2f;
        float peakH = Math.min(fullH - dp(4f), maxHeight);
        if (peakH < minHeight) peakH = minHeight;

        boolean animationsOn = areAnimationsEnabled();
        // Smooth comet position for IDLE (bright gliding dot with soft trailing fade).
        float idleHead = ((phaseSeconds * 0.34f) % 1.44f) - 0.22f;
        float loadingHead = ((phaseSeconds * 0.72f) % 1.36f) - 0.18f;

        if (state == WaveState.IDLE) {
            barPaint.setShader(null);
            boolean brightAccent = Color.luminance(currentStartColor) > 0.45f;
            for (int i = 0; i < bars; i++) {
                float u = bars > 1 ? i / (float) (bars - 1) : 0.5f;
                float glow = 0f;
                if (animationsOn) {
                    float delta = idleHead - u; // positive = trailing behind the comet head
                    if (delta >= -0.06f && delta <= 0.30f) {
                        glow = delta < 0f
                                ? (float) Math.exp(-(delta / 0.035f) * (delta / 0.035f))
                                : (float) Math.exp(-(delta / 0.14f) * (delta / 0.14f));
                    }
                }
                int dotColor = (brightAccent && glow > 0.005f)
                        ? blendRgb(currentStartColor, Color.WHITE, glow * 0.48f)
                        : currentStartColor;
                float restingAlpha = 0.30f + 0.70f * glow;
                int alpha = Math.round(255f * edgeAlphas[i] * restingAlpha);
                barPaint.setColor((alpha << 24) | (dotColor & 0x00FFFFFF));
                float h = minHeight + (peakH - minHeight) * currentLevels[i] * bellWeights[i];
                if (h < minHeight) h = minHeight;
                float top = centerY - h / 2f;
                canvas.drawRoundRect(x, top, x + barWidth, top + h, cornerRadius, cornerRadius, barPaint);
                x += barWidth + gap;
            }
            return;
        }

        if (state == WaveState.LOADING) {
            barPaint.setShader(null);
            for (int i = 0; i < bars; i++) {
                float u = bars > 1 ? i / (float) (bars - 1) : 0.5f;
                float d = u - loadingHead;
                float pulse = animationsOn ? Math.min(1f, (float) Math.exp(-d * d * 46.0) * 1.25f) : 0.5f;
                int blended = blendRgb(loadingBgColor, currentStartColor, pulse);
                int alpha = Math.round(255f * edgeAlphas[i]);
                barPaint.setColor((alpha << 24) | (blended & 0x00FFFFFF));
                float h = minHeight + (peakH - minHeight) * currentLevels[i] * bellWeights[i];
                if (h < minHeight) h = minHeight;
                float top = centerY - h / 2f;
                canvas.drawRoundRect(x, top, x + barWidth, top + h, cornerRadius, cornerRadius, barPaint);
                x += barWidth + gap;
            }
            return;
        }

        // RECORDING / TRANSCRIBING / POST_PROCESSING: vertical mirrored gradient via Matrix (0 alloc).
        rebuildShaderIfNeeded();
        barPaint.setShader(barShader);
        for (int i = 0; i < bars; i++) {
            float h = minHeight + (peakH - minHeight) * currentLevels[i] * bellWeights[i];
            if (h < minHeight) h = minHeight;
            float top = centerY - h / 2f;
            shaderMatrix.setScale(1f, h);
            shaderMatrix.postTranslate(0f, top);
            barShader.setLocalMatrix(shaderMatrix);
            barPaint.setAlpha(Math.round(255f * edgeAlphas[i]));
            canvas.drawRoundRect(x, top, x + barWidth, top + h, cornerRadius, cornerRadius, barPaint);
            x += barWidth + gap;
        }
        barPaint.setAlpha(255);
    }

    private boolean shouldAnimate() {
        return isAttachedToWindow()
                && getVisibility() == VISIBLE
                && getWindowVisibility() == VISIBLE
                && areAnimationsEnabled();
    }

    private static boolean areAnimationsEnabled() {
        return ValueAnimator.areAnimatorsEnabled();
    }

    private void updateAnimationLoop() {
        if (shouldAnimate()) {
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
