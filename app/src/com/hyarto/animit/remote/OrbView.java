package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.SystemClock;
import android.view.View;

/** Animated hero used on the setup / download screen: three drifting colour blobs, a spinning ring and a breathing sparkle. */
final class OrbView extends View {
    private final Paint blob = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG), glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF arc = new RectF();
    private final int[] cols = {0xFFff6fa5, 0xFF8f7bff, 0xFF4cc9f0};
    private final RadialGradient[] shaders = new RadialGradient[3];
    private int lastR; private boolean spinning = true;

    OrbView(Context c) {
        super(c);
        ring.setStyle(Paint.Style.STROKE); ring.setStrokeCap(Paint.Cap.ROUND);
        glyph.setTextAlign(Paint.Align.CENTER); glyph.setColor(0xFFFFFFFF);
    }

    void setSpinning(boolean s) { spinning = s; invalidate(); }

    @Override protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight(); if (w == 0) return;
        float R = Math.min(w, h) / 2f; float cx = w / 2f, cy = h / 2f;
        float t = SystemClock.uptimeMillis() / 1000f;
        if (lastR != (int) R) {
            for (int i = 0; i < 3; i++) shaders[i] = new RadialGradient(0, 0, R * 0.8f, new int[]{(cols[i] & 0x00FFFFFF) | 0xA0000000, cols[i] & 0x00FFFFFF}, null, Shader.TileMode.CLAMP);
            lastR = (int) R;
        }
        for (int i = 0; i < 3; i++) {
            float a = t * (0.55f + 0.18f * i) + i * 2.1f;
            c.save(); c.translate(cx + R * 0.32f * (float) Math.cos(a), cy + R * 0.32f * (float) Math.sin(a * 1.13f));
            blob.setShader(shaders[i]); c.drawCircle(0, 0, R * 0.8f, blob); c.restore();
        }
        float rr = R * 0.58f, sw = R * 0.055f;
        ring.setStrokeWidth(sw); ring.setColor(0x22FFFFFF); c.drawCircle(cx, cy, rr, ring);
        arc.set(cx - rr, cy - rr, cx + rr, cy + rr);
        float rot = spinning ? t * 220f : -90f;
        ring.setColor(0xFFff6fa5); c.drawArc(arc, rot, spinning ? 80f : 360f, false, ring);
        if (spinning) { ring.setColor(0xFF8f7bff); c.drawArc(arc, rot + 180f, 50f, false, ring); }
        float br = 0.5f + 0.5f * (float) Math.sin(t * 2.4f);
        glyph.setTextSize(R * (0.62f + 0.06f * br)); glyph.setAlpha((int) (190 + 65 * br));
        glyph.setShadowLayer(R * 0.15f, 0, 0, 0xFFff6fa5);
        c.drawText("\u2726", cx, cy + R * 0.21f, glyph);
        postInvalidateOnAnimation();
    }
}
