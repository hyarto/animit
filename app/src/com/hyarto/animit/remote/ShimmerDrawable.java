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
 * Loading placeholder with a slow diagonal sheen. One instance per View (a Drawable has one set of
 * bounds and one callback). Ticks only while attached: replacing it on the View stops the loop.
 */
final class ShimmerDrawable extends Drawable {
    private static final long PERIOD_MS = 1300;
    private final Paint base = new Paint(), sheen = new Paint();
    private final Matrix matrix = new Matrix();
    private final Runnable tick = this::invalidateSelf;
    private LinearGradient gradient;

    ShimmerDrawable() { base.setColor(UiKit.SURFACE); }

    @Override protected void onBoundsChange(Rect b) {
        float band = Math.max(1, b.width()) * 0.7f;
        gradient = new LinearGradient(0, 0, band, band * 0.35f,
                new int[]{0x00FFFFFF, 0x12FFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP);
        sheen.setShader(gradient);
    }

    @Override public void draw(Canvas c) {
        Rect b = getBounds();
        c.drawRect(b, base);
        if (gradient == null) return;
        long now = SystemClock.uptimeMillis();
        float p = (now % PERIOD_MS) / (float) PERIOD_MS;
        matrix.setTranslate(b.left - b.width() + p * b.width() * 2f, b.top);
        gradient.setLocalMatrix(matrix);
        c.drawRect(b, sheen);
        if (isVisible()) scheduleSelf(tick, now + 32);
    }

    @Override public boolean setVisible(boolean visible, boolean restart) {
        boolean changed = super.setVisible(visible, restart);
        if (!visible) unscheduleSelf(tick);
        else if (changed) invalidateSelf();
        return changed;
    }

    @Override public void setAlpha(int a) {}
    @Override public void setColorFilter(ColorFilter f) {}
    @Override public int getOpacity() { return PixelFormat.OPAQUE; }
}
