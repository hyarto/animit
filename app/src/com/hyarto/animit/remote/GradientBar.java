package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/** Rounded progress bar with a smoothly easing fill, a gradient and a travelling shine. progress < 0 = indeterminate. */
final class GradientBar extends View {
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), fill = new Paint(Paint.ANTI_ALIAS_FLAG), shine = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF(); private final Matrix m = new Matrix();
    private float target = 0, shown = 0; private boolean shineOn = true; private LinearGradient shineGrad; private int lastW;

    GradientBar(Context c) { super(c); track.setColor(UiKit.SURFACE2); }

    /** For static gauges (e.g. cache usage): no travelling shine, so no continuous redraw. */
    void disableShine() { shineOn = false; }

    void setProgress(float p) { target = p; invalidate(); }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight(); if (w == 0) return;
        float rad = h / 2f; r.set(0, 0, w, h); c.drawRoundRect(r, rad, rad, track);
        if (fill.getShader() == null || lastW != w) {
            fill.setShader(new LinearGradient(0, 0, w, 0, UiKit.ACCENT, UiKit.ACCENT, Shader.TileMode.CLAMP));
            shineGrad = new LinearGradient(0, 0, w * 0.3f, 0, new int[]{0x00FFFFFF, 0x66FFFFFF, 0x00FFFFFF}, null, Shader.TileMode.CLAMP);
            shine.setShader(shineGrad); lastW = w;
        }
        long now = SystemClock.uptimeMillis();
        if (target < 0) {               // indeterminate: a bouncing segment
            float p = (now % 1400) / 1400f, e = p * p * (3 - 2 * p), seg = w * 0.34f;
            float x = -seg + e * (w + seg);
            c.save(); c.clipRect(0, 0, w, h); r.set(x, 0, x + seg, h); c.drawRoundRect(r, rad, rad, fill); c.restore();
        } else {
            shown += (target - shown) * 0.18f; if (Math.abs(target - shown) < 0.0005f) shown = target;
            if (shown > 0f) {
                float fw = Math.max(h, w * shown);
                r.set(0, 0, fw, h); c.drawRoundRect(r, rad, rad, fill);
                if (shineOn && target < 1f) {
                    float p = (now % 1500) / 1500f;
                    m.setTranslate(-w * 0.3f + p * (fw + w * 0.3f), 0); shineGrad.setLocalMatrix(m);
                    c.save(); c.clipRect(0, 0, fw, h); c.drawRoundRect(r, rad, rad, shine); c.restore();
                    postInvalidateOnAnimation();
                }
            }
            if (shown != target) postInvalidateOnAnimation();
            return;
        }
        postInvalidateOnAnimation();
    }
}
