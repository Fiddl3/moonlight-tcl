package com.limelight.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import com.limelight.utils.CoverColorExtractor;

/**
 * GameSplash-inspired glassmorphic focus frame rendered OUTSIDE tileCard so clipToOutline never crops it:
 * 1) Soft outer illumination halo (rotating SweepGradient)
 * 2) Subtle translucent frosted glass collar framing the cover
 * 3) Static diagonal glassmorphic rim highlight (top-left bright -> accent -> soft bottom-right)
 * 4) Orbiting luminous SweepGradient border
 * 5) Sweeping angled specular sheen across the active cover (like _sheenMove in GameSplash.cs)
 *
 * Pre-allocates all Paint/RectF/Path/Matrix/Shader objects outside onDraw() for zero GC overhead.
 * Automatically stops animating when hidden, unfocused, or detached.
 */
public final class FocusBorderView extends View {
    private static final int ROTATION_DURATION_MS = 3600;
    private static final float[] GRADIENT_POSITIONS = {
            0f, 0.12f, 0.22f, 0.34f, 0.62f, 0.84f, 1f
    };

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glassRimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final RectF glowRect = new RectF();
    private final RectF glassFillRect = new RectF();
    private final RectF glassRimRect = new RectF();
    private final RectF borderRect = new RectF();
    private final RectF coverRect = new RectF();
    private final Path coverClipPath = new Path();

    private final Matrix shaderMatrix = new Matrix();
    private final Matrix sheenMatrix = new Matrix();

    private int accentColor = CoverColorExtractor.DEFAULT_ACCENT;
    private int[] gradientColors = buildPalette(CoverColorExtractor.DEFAULT_ACCENT);
    private SweepGradient sweepShader;
    private LinearGradient glassRimShader;
    private LinearGradient sheenShader;

    private float glowRadius;
    private float glassFillRadius;
    private float glassRimRadius;
    private float borderRadius;
    private float centerX;
    private float centerY;
    private float sweepDistance;
    private float progress;
    private boolean active;
    private ValueAnimator animator;

    public FocusBorderView(Context context) {
        super(context);
        init();
    }

    public FocusBorderView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public FocusBorderView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        float density = getResources().getDisplayMetrics().density;

        glowPaint.setStyle(Paint.Style.STROKE);
        glowPaint.setStrokeWidth(6.0f * density);
        glowPaint.setAlpha(68);

        glassFillPaint.setStyle(Paint.Style.STROKE);
        glassFillPaint.setStrokeWidth(4.0f * density);
        glassFillPaint.setColor(0x1AFFFFFF);

        glassRimPaint.setStyle(Paint.Style.STROKE);
        glassRimPaint.setStrokeWidth(1.4f * density);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(2.4f * density);
        borderPaint.setAlpha(255);

        sheenPaint.setStyle(Paint.Style.FILL);
    }

    private static int[] buildPalette(int color) {
        int light = CoverColorExtractor.lighten(color, 0.44f);
        int shiftedPlus = CoverColorExtractor.shiftHue(color, 36f, 0.85f);
        int shiftedMinus = CoverColorExtractor.shiftHue(color, -22f, 0.92f);
        return new int[] { color, light, 0xFFFFFFFF, color, shiftedPlus, shiftedMinus, color };
    }

    public void setAccentColor(int color) {
        if (this.accentColor == color) {
            return;
        }
        this.accentColor = color;
        this.gradientColors = buildPalette(color);
        rebuildShaders();
        invalidate();
    }

    private void rebuildShaders() {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        sweepShader = new SweepGradient(centerX, centerY, gradientColors, GRADIENT_POSITIONS);
        shaderMatrix.setRotate(progress * 360f, centerX, centerY);
        sweepShader.setLocalMatrix(shaderMatrix);
        glowPaint.setShader(sweepShader);
        borderPaint.setShader(sweepShader);

        int accentMid = 0x40000000 | (accentColor & 0x00FFFFFF);
        glassRimShader = new LinearGradient(
                0f, 0f, w, h,
                new int[] { 0x78FFFFFF, accentMid, 0x24FFFFFF },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP);
        glassRimPaint.setShader(glassRimShader);

        float bandW = w * 0.48f;
        sheenShader = new LinearGradient(
                -bandW, 0f, 0f, bandW * 0.35f,
                new int[] { 0x00FFFFFF, 0x2AFFFFFF, 0x00FFFFFF },
                new float[] { 0f, 0.5f, 1f },
                Shader.TileMode.CLAMP);
        sheenPaint.setShader(sheenShader);
        sweepDistance = w + bandW * 2.2f;
        updateSheenMatrix();
    }

    private void updateSheenMatrix() {
        if (sheenShader == null) {
            return;
        }
        float tx = -getWidth() * 0.4f + progress * sweepDistance;
        sheenMatrix.setTranslate(tx, 0f);
        sheenShader.setLocalMatrix(sheenMatrix);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) {
            return;
        }
        float density = getResources().getDisplayMetrics().density;
        centerX = w / 2f;
        centerY = h / 2f;

        // Concentric with tileCard (layout_margin="7dp", corner radius="14dp")
        float glowInset = 4.5f * density;
        glowRadius = 16.5f * density;
        glowRect.set(glowInset, glowInset, w - glowInset, h - glowInset);

        float glassFillInset = 5.0f * density;
        glassFillRadius = 16.0f * density;
        glassFillRect.set(glassFillInset, glassFillInset, w - glassFillInset, h - glassFillInset);

        float glassRimInset = 5.25f * density;
        glassRimRadius = 15.75f * density;
        glassRimRect.set(glassRimInset, glassRimInset, w - glassRimInset, h - glassRimInset);

        float borderInset = 6.25f * density;
        borderRadius = 14.75f * density;
        borderRect.set(borderInset, borderInset, w - borderInset, h - borderInset);

        float coverInset = 7.0f * density;
        float coverRadius = 14.0f * density;
        coverRect.set(coverInset, coverInset, w - coverInset, h - coverInset);
        coverClipPath.reset();
        coverClipPath.addRoundRect(coverRect, coverRadius, coverRadius, Path.Direction.CW);

        rebuildShaders();
    }

    public void setActive(boolean active, boolean animate) {
        this.active = active;
        animate().cancel();
        if (active) {
            setVisibility(VISIBLE);
            if (animate) {
                setAlpha(0f);
                animate().alpha(1f).setDuration(150).start();
            }
            else {
                setAlpha(1f);
            }
            startRotationIfAllowed();
        }
        else {
            stopRotation();
            setAlpha(0f);
            setVisibility(GONE);
        }
    }

    private void startRotationIfAllowed() {
        if (!active || getVisibility() != VISIBLE || !hasWindowFocus()) {
            return;
        }
        if (animator != null && animator.isRunning()) {
            return;
        }
        float scale = Settings.Global.getFloat(
                getContext().getContentResolver(),
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f);
        if (scale <= 0f) {
            invalidate();
            return;
        }
        animator = ValueAnimator.ofFloat(progress, progress + 1f);
        animator.setDuration(ROTATION_DURATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            float raw = (Float) a.getAnimatedValue();
            progress = raw - (float) Math.floor(raw);
            if (sweepShader != null) {
                shaderMatrix.setRotate(progress * 360f, centerX, centerY);
                sweepShader.setLocalMatrix(shaderMatrix);
            }
            updateSheenMatrix();
            invalidate();
        });
        animator.start();
    }

    private void stopRotation() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        if (hasWindowFocus && active && getVisibility() == VISIBLE) {
            startRotationIfAllowed();
        }
        else {
            stopRotation();
        }
    }

    @Override
    protected void onVisibilityChanged(View changedView, int visibility) {
        super.onVisibilityChanged(changedView, visibility);
        if (visibility == VISIBLE && active) {
            startRotationIfAllowed();
        }
        else {
            stopRotation();
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRotation();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        if (!active || sweepShader == null) {
            return;
        }
        // 1. Soft outer illumination halo
        canvas.drawRoundRect(glowRect, glowRadius, glowRadius, glowPaint);
        // 2. Translucent frosted glass collar
        canvas.drawRoundRect(glassFillRect, glassFillRadius, glassFillRadius, glassFillPaint);
        // 3. Static diagonal glassmorphic rim highlight
        canvas.drawRoundRect(glassRimRect, glassRimRadius, glassRimRadius, glassRimPaint);
        // 4. Orbiting luminous gradient border
        canvas.drawRoundRect(borderRect, borderRadius, borderRadius, borderPaint);
        // 5. Specular sheen sweeping gently across the cover surface
        if (sheenShader != null) {
            int save = canvas.save();
            canvas.clipPath(coverClipPath);
            canvas.drawRect(coverRect, sheenPaint);
            canvas.restoreToCount(save);
        }
    }
}
