package com.hyarto.animit.remote;

import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;

/** Monochrome line icons on a 24x24 grid, drawn in code (the project has no R class). */
final class Icons extends Drawable {
    static final int FEED = 0, HEART = 1, THEATER = 2, SPARK = 3, SLIDERS = 4, SERVER = 5,
            STORAGE = 6, DOWNLOAD = 7, CHIP = 8, BATTERY = 9, HAPTIC = 10, CHEVRON = 11,
            SEARCH = 12, STAR = 13, CHECK = 14, CLOSE = 15, REFRESH = 16, PLUS = 17, BACK = 18,
            SOUND = 19, MUTE = 20, PLAY = 21, TRASH = 22, SORT = 23, BOLT = 24, GLOBE = 25;

    private final int kind;
    private final float density;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private boolean filled;
    private float scale = 1f;
    private ValueAnimator popAnim;

    Icons(int kind, int color, float density) {
        this.kind = kind;
        this.density = density;
        p.setColor(color);
        p.setStrokeWidth(1.8f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
    }

    void set(int color, boolean fill) {
        p.setColor(color);
        filled = fill;
        invalidateSelf();
    }

    /** The "you did it" feedback: only the glyph swells a little and settles; nothing covers content. */
    void pop(android.view.View host) {
        if (popAnim != null) popAnim.cancel();
        popAnim = ValueAnimator.ofFloat(0f, 1f);
        popAnim.setDuration(260);
        popAnim.setInterpolator(UiKit.EASE_OUT);
        popAnim.addUpdateListener(a -> {
            float t = (float) a.getAnimatedValue();
            scale = 1f + 0.22f * (float) Math.sin(Math.PI * t);
            invalidateSelf();
            host.invalidate(); // inside an ImageSpan there is no drawable callback
        });
        popAnim.start();
    }

    @Override public int getIntrinsicWidth() {
        return Math.round(22 * density);
    }

    @Override public int getIntrinsicHeight() {
        return Math.round(22 * density);
    }

    @Override public void draw(Canvas c) {
        c.save();
        c.translate(getBounds().left, getBounds().top);
        c.scale(getBounds().width() / 24f, getBounds().height() / 24f);
        c.scale(scale, scale, 12, 12);
        p.setStyle(Paint.Style.STROKE);
        Paint.Style solid = filled ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE;
        path.rewind();
        switch (kind) {
            case FEED:
                p.setStyle(solid);
                round(c, 4, 4, 10.5f, 13, 2);
                round(c, 13.5f, 4, 20, 9, 2);
                round(c, 4, 16, 10.5f, 20, 1.5f);
                round(c, 13.5f, 12, 20, 20, 2);
                break;
            case HEART:
                p.setStyle(solid);
                path.moveTo(12, 20);
                path.cubicTo(5, 15.5f, 3, 12.5f, 3, 9);
                path.cubicTo(3, 6.2f, 5.2f, 4, 8, 4);
                path.cubicTo(9.7f, 4, 11.2f, 5, 12, 6.4f);
                path.cubicTo(12.8f, 5, 14.3f, 4, 16, 4);
                path.cubicTo(18.8f, 4, 21, 6.2f, 21, 9);
                path.cubicTo(21, 12.5f, 19, 15.5f, 12, 20);
                path.close();
                c.drawPath(path, p);
                break;
            case THEATER:
                round(c, 3, 5, 21, 19, 3);
                p.setStyle(solid);
                path.moveTo(10, 9);
                path.lineTo(15, 12);
                path.lineTo(10, 15);
                path.close();
                c.drawPath(path, p);
                break;
            case SPARK:
                p.setStyle(solid);
                star(10, 13, 8);
                star(18.5f, 5.5f, 3);
                c.drawPath(path, p);
                break;
            case SLIDERS:
                for (int i = 0; i < 3; i++) {
                    float y = 6 + i * 6, x = i == 1 ? 8.5f : 15.5f;
                    c.drawLine(4, y, x - 2.4f, y, p);
                    c.drawLine(x + 2.4f, y, 20, y, p);
                    p.setStyle(solid);
                    c.drawCircle(x, y, 2.2f, p);
                    p.setStyle(Paint.Style.STROKE);
                }
                break;
            case SERVER:
                round(c, 4, 4, 20, 10.5f, 2);
                round(c, 4, 13.5f, 20, 20, 2);
                c.drawLine(7.5f, 7.25f, 8, 7.25f, p);
                c.drawLine(7.5f, 16.75f, 8, 16.75f, p);
                break;
            case STORAGE:
                c.drawOval(new RectF(5, 3.5f, 19, 8.5f), p);
                c.drawLine(5, 6, 5, 18, p);
                c.drawLine(19, 6, 19, 18, p);
                c.drawArc(new RectF(5, 9.5f, 19, 14.5f), 0, 180, false, p);
                c.drawArc(new RectF(5, 15.5f, 19, 20.5f), 0, 180, false, p);
                break;
            case DOWNLOAD:
                c.drawLine(12, 4, 12, 15, p);
                path.moveTo(7.5f, 10.5f);
                path.lineTo(12, 15);
                path.lineTo(16.5f, 10.5f);
                path.moveTo(5, 20);
                path.lineTo(19, 20);
                c.drawPath(path, p);
                break;
            case CHIP:
                round(c, 6.5f, 6.5f, 17.5f, 17.5f, 2);
                round(c, 10, 10, 14, 14, .5f);
                for (float v = 9.5f; v <= 15; v += 5) {
                    c.drawLine(v, 3, v, 6.5f, p);
                    c.drawLine(v, 17.5f, v, 21, p);
                    c.drawLine(3, v, 6.5f, v, p);
                    c.drawLine(17.5f, v, 21, v, p);
                }
                break;
            case BATTERY:
                round(c, 7, 5.5f, 17, 20.5f, 2.5f);
                c.drawLine(10.5f, 3.2f, 13.5f, 3.2f, p);
                path.moveTo(12.8f, 9);
                path.lineTo(10.2f, 13.3f);
                path.lineTo(13.8f, 13);
                path.lineTo(11.2f, 17);
                c.drawPath(path, p);
                break;
            case HAPTIC:
                round(c, 8, 4, 16, 20, 2);
                c.drawLine(4.5f, 8, 4.5f, 16, p);
                c.drawLine(19.5f, 8, 19.5f, 16, p);
                break;
            case SEARCH:
                c.drawCircle(10.5f, 10.5f, 6, p);
                c.drawLine(15, 15, 20, 20, p);
                break;
            case STAR:
                p.setStyle(solid);
                for (int i = 0; i < 10; i++) {
                    double a = -Math.PI / 2 + i * Math.PI / 5;
                    float r = (i & 1) == 0 ? 9f : 4f;
                    float x = 12 + r * (float) Math.cos(a), y = 12.6f + r * (float) Math.sin(a);
                    if (i == 0) path.moveTo(x, y);
                    else path.lineTo(x, y);
                }
                path.close();
                c.drawPath(path, p);
                break;
            case CHECK:
                path.moveTo(4.5f, 12.5f);
                path.lineTo(9.5f, 17.5f);
                path.lineTo(19.5f, 7);
                c.drawPath(path, p);
                break;
            case CLOSE:
                c.drawLine(6, 6, 18, 18, p);
                c.drawLine(18, 6, 6, 18, p);
                break;
            case REFRESH:
                c.drawArc(4.5f, 4.5f, 19.5f, 19.5f, -20, 300, false, p);
                path.moveTo(19.4f, 4.6f);
                path.lineTo(19.1f, 9.4f);
                path.lineTo(14.4f, 9);
                c.drawPath(path, p);
                break;
            case PLUS:
                c.drawLine(12, 5, 12, 19, p);
                c.drawLine(5, 12, 19, 12, p);
                break;
            case BACK:
                path.moveTo(14.5f, 5);
                path.lineTo(7.5f, 12);
                path.lineTo(14.5f, 19);
                c.drawPath(path, p);
                break;
            case SOUND:
            case MUTE:
                path.moveTo(4, 9.5f);
                path.lineTo(7.5f, 9.5f);
                path.lineTo(12, 5.5f);
                path.lineTo(12, 18.5f);
                path.lineTo(7.5f, 14.5f);
                path.lineTo(4, 14.5f);
                path.close();
                c.drawPath(path, p);
                if (kind == SOUND) {
                    c.drawArc(9, 7.5f, 18, 16.5f, -45, 90, false, p);
                    c.drawArc(7, 4.5f, 21, 19.5f, -45, 90, false, p);
                } else {
                    c.drawLine(15.5f, 9.5f, 20.5f, 14.5f, p);
                    c.drawLine(20.5f, 9.5f, 15.5f, 14.5f, p);
                }
                break;
            case PLAY:
                p.setStyle(Paint.Style.FILL_AND_STROKE);
                path.moveTo(8, 5.5f);
                path.lineTo(18.5f, 12);
                path.lineTo(8, 18.5f);
                path.close();
                c.drawPath(path, p);
                break;
            case TRASH:
                c.drawLine(4.5f, 7, 19.5f, 7, p);
                c.drawLine(9.5f, 4, 14.5f, 4, p);
                path.moveTo(6.5f, 7);
                path.lineTo(7.5f, 20);
                path.lineTo(16.5f, 20);
                path.lineTo(17.5f, 7);
                c.drawPath(path, p);
                break;
            case SORT:
                path.moveTo(8, 19);
                path.lineTo(8, 5);
                path.moveTo(4.5f, 8.5f);
                path.lineTo(8, 5);
                path.lineTo(11.5f, 8.5f);
                path.moveTo(16, 5);
                path.lineTo(16, 19);
                path.moveTo(12.5f, 15.5f);
                path.lineTo(16, 19);
                path.lineTo(19.5f, 15.5f);
                c.drawPath(path, p);
                break;
            case BOLT:
                path.moveTo(13, 3);
                path.lineTo(5.5f, 13.5f);
                path.lineTo(11.5f, 13.5f);
                path.lineTo(10.5f, 21);
                path.lineTo(18.5f, 10.5f);
                path.lineTo(12.5f, 10.5f);
                path.close();
                c.drawPath(path, p);
                break;
            case GLOBE:
                c.drawCircle(12, 12, 8.5f, p);
                c.drawOval(8, 3.5f, 16, 20.5f, p);
                c.drawLine(3.5f, 12, 20.5f, 12, p);
                break;
            default: // CHEVRON
                path.moveTo(9.5f, 6);
                path.lineTo(15.5f, 12);
                path.lineTo(9.5f, 18);
                c.drawPath(path, p);
                break;
        }
        c.restore();
    }

    private void round(Canvas c, float l, float t, float r, float b, float rad) {
        c.drawRoundRect(l, t, r, b, rad, rad, p);
    }

    private void star(float x, float y, float r) {
        float k = r * 0.22f;
        path.moveTo(x, y - r);
        path.quadTo(x + k, y - k, x + r, y);
        path.quadTo(x + k, y + k, x, y + r);
        path.quadTo(x - k, y + k, x - r, y);
        path.quadTo(x - k, y - k, x, y - r);
        path.close();
    }

    @Override public void setAlpha(int a) {
        p.setAlpha(a);
    }

    @Override public void setColorFilter(ColorFilter f) {
        p.setColorFilter(f);
    }

    @Override public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
