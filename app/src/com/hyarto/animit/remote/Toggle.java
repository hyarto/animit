package com.hyarto.animit.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.view.View;

/** Accent switch indicator. The owning row is the click target; this only draws state. */
final class Toggle extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float d;
    private ValueAnimator anim;
    private float pos;
    private boolean on;

    Toggle(Context ctx) {
        super(ctx);
        d = ctx.getResources().getDisplayMetrics().density;
    }

    boolean isOn() {
        return on;
    }

    void set(boolean value) {
        if (value == on) return;
        on = value;
        if (anim != null) anim.cancel();
        if (!isShown()) {
            pos = on ? 1f : 0f;
            invalidate();
            return;
        }
        anim = ValueAnimator.ofFloat(pos, on ? 1f : 0f);
        anim.setDuration(200);
        anim.setInterpolator(UiKit.EASE_OUT);
        anim.addUpdateListener(a -> {
            pos = (float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
    }

    @Override protected void onMeasure(int w, int h) {
        setMeasuredDimension(Math.round(46 * d), Math.round(28 * d));
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        p.setColor(blend(0xFF34343f, UiKit.ACCENT, pos));
        c.drawRoundRect(0, 0, w, h, h / 2, h / 2, p);
        float r = h / 2 - (4f - pos) * d; // knob grows slightly when on
        p.setColor(blend(0xFFa9a9bd, Color.WHITE, pos));
        c.drawCircle(h / 2 + (w - h) * pos, h / 2, r, p);
    }

    private static int blend(int a, int b, float t) {
        return Color.rgb(
                Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
                Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
                Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
    }
}
