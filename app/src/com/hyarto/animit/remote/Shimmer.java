package com.hyarto.animit.remote;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.os.SystemClock;

/**
 * Skeleton placeholder: a soft light band sweeping over a dark tile plus a breathing sparkle.
 *
 * It is a pure function of the wall clock (+ a fixed per-tile phase), so it carries NO animation state that
 * could go stale when a ListView recycles / re-binds the view (the old ObjectAnimator-on-alpha placeholder
 * restarted and flashed every time the adapter was notified).  Drawing keeps itself alive by invalidating
 * itself, and stops as soon as the drawable is detached from a view.
 */
final class Shimmer extends Drawable {
    private static final long PERIOD = 1700;
    private final Paint base = new Paint(), band = new Paint(Paint.ANTI_ALIAS_FLAG), glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix m = new Matrix();
    private final int hi; private final long phase;
    private LinearGradient grad; private int lastW;

    Shimmer(int baseColor, int highlight, long phaseMs) {
        base.setColor(baseColor); hi = highlight; phase = phaseMs;
        glyph.setColor(0xFFFFFFFF); glyph.setTextAlign(Paint.Align.CENTER);
    }

    @Override public void draw(Canvas c) {
        Rect b = getBounds(); int w = b.width(), h = b.height();
        if (w <= 0 || h <= 0) return;
        c.drawRect(b, base);
        float bandW = w * 0.85f;
        if (grad == null || lastW != w) {
            grad = new LinearGradient(0, 0, bandW, 0, new int[]{0x00FFFFFF & hi, hi, 0x00FFFFFF & hi}, new float[]{0f, 0.5f, 1f}, Shader.TileMode.CLAMP);
            band.setShader(grad); lastW = w;
        }
        long t = (SystemClock.uptimeMillis() + phase) % PERIOD;
        float p = t / (float) PERIOD, e = p * p * (3 - 2 * p);           // smoothstep
        m.setSkew(-0.35f, 0); m.postTranslate(b.left - bandW + e * (w + bandW * 1.6f), 0);
        grad.setLocalMatrix(m);
        c.save(); c.clipRect(b); c.drawRect(b, band); c.restore();
        double breathe = 0.5 + 0.5 * Math.sin((SystemClock.uptimeMillis() + phase) * 2 * Math.PI / 2200.0);
        glyph.setAlpha((int) (22 + 46 * breathe)); glyph.setTextSize(w * (0.16f + 0.02f * (float) breathe));
        c.drawText("\u2726", b.exactCenterX(), b.exactCenterY() + w * 0.055f, glyph);
        invalidateSelf();
    }

    @Override public void setAlpha(int a) { }
    @Override public void setColorFilter(ColorFilter f) { }
    @Override public int getOpacity() { return PixelFormat.OPAQUE; }
}
