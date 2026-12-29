package com.limelight.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.SweepGradient;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import com.limelight.utils.CoverColorExtractor;

/**
 * Animated concentric focus border rendered OUTSIDE tileCard so clipToOutline never crops it.
 * Uses a rotating GPU SweepGradient with zero per-frame allocations.
 * Automatically stops animating when hidden, unfocused (e.g. dialog open / streaming), or detached.
 */
public final class FocusBorderView extends View {
    private static final int ROTATION_DURATION_MS = 3200;
    private static final float[] GRADIENT_POSITIONS = {
            0f, 0.12f, 0.22f, 0.34f, 0.62f, 0.84f, 1f
    };

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF glowRect = new RectF();
    private final RectF borderRect = new RectF();
    private final Matrix shaderMatrix = new Matrix();

    private int accentColor = CoverColorExtractor.DEFAULT_ACCENT;
    private int[] gradientColors = buildPalette(CoverColorExtractor.DEFAULT_ACCENT);
    private SweepGradient shader;
    private float glowRadius;
    private float borderRadius;
    private float centerX;
    private float centerY;
    private float angle;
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
        glowPaint.setStrokeWidth(5f * density);
        glowPaint.setAlpha(72);

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(2.5f * density);
        borderPaint.setAlpha(255);
    }

    private static int[] buildPalette(int color) {
        int light = CoverColorExtractor.lighten(color, 0.42f);
        int shiftedPlus = CoverColorExtractor.shiftHue(color, 35f, 0.82f);
        int shiftedMinus = CoverColorExtractor.shiftHue(color, -20f, 0.92f);
        return new int[] { color, light, 0xFFFFFFFF, color, shiftedPlus, shiftedMinus, color };
    }

    public void setAccentColor(int color) {
        if (this.accentColor == color) {
            return;
        }
        this.accentColor = color;
        this.gradientColors = buildPalette(color);
        rebuildShader();
        invalidate();
    }

    private void rebuildShader() {
        if (getWidth() <= 0 || getHeight() <= 0) {
            return;
        }
        shader = new SweepGradient(centerX, centerY, gradientColors, GRADIENT_POSITIONS);
        shaderMatrix.setRotate(angle, centerX, centerY);
        shader.setLocalMatrix(shaderMatrix);
        glowPaint.setShader(shader);
        borderPaint.setShader(shader);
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
        float glowInset = 5.5f * density;
        glowRadius = 15.5f * density;
        glowRect.set(glowInset, glowInset, w - glowInset, h - glowInset);

        float borderInset = 6.25f * density;
        borderRadius = 14.75f * density;
        borderRect.set(borderInset, borderInset, w - borderInset, h - borderInset);

        rebuildShader();
    }

    public void setActive(boolean active, boolean animate) {
        this.active = active;
        animate().cancel();
        if (active) {
            setVisibility(VISIBLE);
            if (animate) {
                setAlpha(0f);
                animate().alpha(1f).setDuration(140).start();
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
        animator = ValueAnimator.ofFloat(angle, angle + 360f);
        animator.setDuration(ROTATION_DURATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            angle = (Float) a.getAnimatedValue();
            if (shader != null) {
                shaderMatrix.setRotate(angle, centerX, centerY);
                shader.setLocalMatrix(shaderMatrix);
            }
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
        if (!active || shader == null) {
            return;
        }
        canvas.drawRoundRect(glowRect, glowRadius, glowRadius, glowPaint);
        canvas.drawRoundRect(borderRect, borderRadius, borderRadius, borderPaint);
    }
}
