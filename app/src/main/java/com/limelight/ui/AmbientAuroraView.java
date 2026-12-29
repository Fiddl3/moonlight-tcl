package com.limelight.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.provider.Settings;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import com.limelight.utils.CoverColorExtractor;

/**
 * Lightweight Nightjar-balanced ambient aurora backdrop complementing the velvety color-bleed cover.
 * Pre-allocates all gradients in onSizeChanged() so onDraw() performs zero allocations.
 * Hard-stopped via stopAmbient() in Activity onPause()/onStop() for zero streaming overhead.
 */
public final class AmbientAuroraView extends View {
    private static final int DURATION_MS = 20000;
    private static final float TWO_PI = (float) (Math.PI * 2.0);

    private final Paint paintPrimary = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paintSecondary = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint paintTertiary = new Paint(Paint.ANTI_ALIAS_FLAG);

    private int accentColor = CoverColorExtractor.DEFAULT_ACCENT;
    private float radiusPrimary;
    private float radiusSecondary;
    private float radiusTertiary;
    private float phase = 0.15f;
    private ValueAnimator animator;

    public AmbientAuroraView(Context context) {
        super(context);
    }

    public AmbientAuroraView(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public AmbientAuroraView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    public void setAccentColor(int color) {
        if (this.accentColor == color) {
            return;
        }
        this.accentColor = color;
        rebuildShaders();
        invalidate();
    }

    private void rebuildShaders() {
        if (radiusPrimary <= 0f) {
            return;
        }
        int primaryRGB = accentColor & 0x00FFFFFF;
        int shiftedRGB = CoverColorExtractor.shiftHue(accentColor, 38f, 0.85f) & 0x00FFFFFF;
        int warmRGB = CoverColorExtractor.shiftHue(accentColor, -26f, 0.90f) & 0x00FFFFFF;
        paintPrimary.setShader(new RadialGradient(0f, 0f, radiusPrimary,
                0x34000000 | primaryRGB, primaryRGB, Shader.TileMode.CLAMP));
        paintSecondary.setShader(new RadialGradient(0f, 0f, radiusSecondary,
                0x22000000 | shiftedRGB, shiftedRGB, Shader.TileMode.CLAMP));
        paintTertiary.setShader(new RadialGradient(0f, 0f, radiusTertiary,
                0x16000000 | warmRGB, warmRGB, Shader.TileMode.CLAMP));
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) {
            return;
        }
        float maxDim = Math.max(w, h);
        radiusPrimary = maxDim * 0.48f;
        radiusSecondary = maxDim * 0.44f;
        radiusTertiary = maxDim * 0.40f;
        rebuildShaders();
    }

    public void startAmbient() {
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
        animator = ValueAnimator.ofFloat(phase, phase + 1f);
        animator.setDuration(DURATION_MS);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(a -> {
            phase = (Float) a.getAnimatedValue();
            invalidate();
        });
        animator.start();
    }

    public void stopAmbient() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAmbient();
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) {
            return;
        }
        float t = phase * TWO_PI;

        float cx1 = w * (0.74f + 0.08f * (float) Math.sin(t));
        float cy1 = h * (0.20f + 0.06f * (float) Math.cos(t * 0.8f));
        canvas.save();
        canvas.translate(cx1, cy1);
        canvas.drawCircle(0f, 0f, radiusPrimary, paintPrimary);
        canvas.restore();

        float cx2 = w * (0.38f + 0.09f * (float) Math.cos(t * 0.9f + 1.2f));
        float cy2 = h * (0.26f + 0.07f * (float) Math.sin(t * 0.7f + 0.5f));
        canvas.save();
        canvas.translate(cx2, cy2);
        canvas.drawCircle(0f, 0f, radiusSecondary, paintSecondary);
        canvas.restore();

        float cx3 = w * (0.58f + 0.08f * (float) Math.sin(t * 0.6f + 2.4f));
        float cy3 = h * (0.55f + 0.06f * (float) Math.cos(t * 1.1f));
        canvas.save();
        canvas.translate(cx3, cy3);
        canvas.drawCircle(0f, 0f, radiusTertiary, paintTertiary);
        canvas.restore();
    }
}
