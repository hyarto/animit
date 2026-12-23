package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.SystemClock;
import android.view.View;

/** Small status dot with an expanding halo. */
final class PulseDot extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int color = 0xFF8b8ba3; private long periodMs = 1400; private boolean pulsing = true;

    PulseDot(Context c) { super(c); }

    void set(int color, boolean pulsing, long periodMs) { this.color = color; this.pulsing = pulsing; this.periodMs = periodMs; invalidate(); }

    @Override protected void onDraw(Canvas c) {
        float cx = getWidth() / 2f, cy = getHeight() / 2f, r = Math.min(cx, cy);
        if (pulsing) {
            float t = (SystemClock.uptimeMillis() % periodMs) / (float) periodMs;
            p.setColor(color); p.setAlpha((int) (110 * (1 - t))); c.drawCircle(cx, cy, r * (0.45f + 0.55f * t), p);
        }
        p.setColor(color); p.setAlpha(255); c.drawCircle(cx, cy, r * 0.42f, p);
        if (pulsing) postInvalidateOnAnimation();
    }
}
