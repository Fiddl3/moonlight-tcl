package com.limelight.utils;

import android.graphics.Bitmap;
import android.graphics.Color;

/**
 * Extracts a vibrant, OLED-safe accent color from a game's cached box art in <0.5 ms.
 * Handles Android 14 Config.HARDWARE bitmaps safely by copying to a temporary software bitmap
 * and recycling it immediately in finally.
 */
public final class CoverColorExtractor {
    public static final int DEFAULT_ACCENT = 0xFF38BDF8;
    private static final int BUCKETS = 12;

    private CoverColorExtractor() {
    }

    public static int extractAccent(Bitmap bitmap) {
        if (bitmap == null || bitmap.isRecycled()) {
            return DEFAULT_ACCENT;
        }
        Bitmap sample = bitmap;
        boolean copied = false;
        try {
            if (bitmap.getConfig() == Bitmap.Config.HARDWARE) {
                Bitmap sw = bitmap.copy(Bitmap.Config.ARGB_8888, false);
                if (sw == null) {
                    return DEFAULT_ACCENT;
                }
                sample = sw;
                copied = true;
            }
            int w = sample.getWidth();
            int h = sample.getHeight();
            if (w < 8 || h < 8) {
                return DEFAULT_ACCENT;
            }

            float[] bucketWeight = new float[BUCKETS];
            float[] bucketSumR = new float[BUCKETS];
            float[] bucketSumG = new float[BUCKETS];
            float[] bucketSumB = new float[BUCKETS];
            float[] hsv = new float[3];

            for (int iy = 0; iy < 12; iy++) {
                int y = (int) (h * (0.10f + 0.80f * (iy / 11f)));
                for (int ix = 0; ix < 12; ix++) {
                    int x = (int) (w * (0.10f + 0.80f * (ix / 11f)));
                    int px = sample.getPixel(x, y);
                    if (Color.alpha(px) < 180) {
                        continue;
                    }
                    Color.colorToHSV(px, hsv);
                    float sat = hsv[1];
                    float val = hsv[2];
                    if (val < 0.22f || sat < 0.24f) {
                        continue;
                    }
                    float score = sat * (0.45f + 0.55f * val);
                    int bucket = Math.min(BUCKETS - 1, Math.max(0, (int) (hsv[0] / 30f)));
                    bucketWeight[bucket] += score;
                    bucketSumR[bucket] += Color.red(px) * score;
                    bucketSumG[bucket] += Color.green(px) * score;
                    bucketSumB[bucket] += Color.blue(px) * score;
                }
            }

            int bestBucket = -1;
            float bestWeight = 0f;
            for (int i = 0; i < BUCKETS; i++) {
                if (bucketWeight[i] > bestWeight) {
                    bestWeight = bucketWeight[i];
                    bestBucket = i;
                }
            }
            if (bestBucket < 0 || bestWeight < 1.2f) {
                return DEFAULT_ACCENT;
            }

            int r = Math.round(bucketSumR[bestBucket] / bestWeight);
            int g = Math.round(bucketSumG[bestBucket] / bestWeight);
            int b = Math.round(bucketSumB[bestBucket] / bestWeight);
            Color.RGBToHSV(r, g, b, hsv);
            hsv[1] = clamp(hsv[1], 0.58f, 0.92f);
            hsv[2] = clamp(hsv[2], 0.82f, 1.00f);
            return Color.HSVToColor(0xFF, hsv);
        } catch (Throwable ignored) {
            return DEFAULT_ACCENT;
        } finally {
            if (copied && !sample.isRecycled()) {
                sample.recycle();
            }
        }
    }

    public static int lighten(int color, float factor) {
        float t = clamp(factor, 0f, 1f);
        int r = Math.round(Color.red(color) + (255 - Color.red(color)) * t);
        int g = Math.round(Color.green(color) + (255 - Color.green(color)) * t);
        int b = Math.round(Color.blue(color) + (255 - Color.blue(color)) * t);
        return Color.argb(0xFF, r, g, b);
    }

    public static int shiftHue(int color, float degrees, float valueScale) {
        float[] hsv = new float[3];
        Color.colorToHSV(color, hsv);
        hsv[0] = (hsv[0] + degrees) % 360f;
        if (hsv[0] < 0f) {
            hsv[0] += 360f;
        }
        hsv[1] = clamp(hsv[1], 0.50f, 0.92f);
        hsv[2] = clamp(hsv[2] * valueScale, 0.45f, 1.0f);
        return Color.HSVToColor(0xFF, hsv);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }
}
