package com.hyarto.animit.remote;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.OverScroller;

/**
 * Pure-Android pinch-to-zoom, pan, and double-tap zoom ImageView.
 * Preserves relative zoom/pan when swapping a low-res preview bitmap for an HQ bitmap.
 */
final class ZoomImageView extends ImageView {
    private static final float MIN_SCALE = 1.0f;
    private static final float MAX_SCALE = 5.5f;
    private static final float DOUBLE_TAP_SCALE = 2.6f;

    private final Matrix drawMatrix = new Matrix();
    private final float[] mVals = new float[9];

    private float baseScale = 1f;
    private float baseTx = 0f;
    private float baseTy = 0f;
    private float userScale = 1f; // relative to fit-center (1.0 .. MAX_SCALE)

    private float lastX, lastY;
    private boolean panning = false;
    private int activePointerId = MotionEvent.INVALID_POINTER_ID;

    private final ScaleGestureDetector scaleDetector;
    private final GestureDetector gestureDetector;
    private final OverScroller flingScroller;
    private static final PathInterpolator ZOOM_EASE = new PathInterpolator(0.2f, 1f, 0.32f, 1f);
    private ValueAnimator zoomAnim;
    private int lastFlingX, lastFlingY;
    private Runnable onZoomHaptic;
    private Runnable onSingleTap;

    void setOnZoomHaptic(Runnable r) { this.onZoomHaptic = r; }
    void setOnSingleTap(Runnable r) { this.onSingleTap = r; }

    private final Runnable flingTick = new Runnable() {
        @Override public void run() {
            if (flingScroller.computeScrollOffset()) {
                int cx = flingScroller.getCurrX();
                int cy = flingScroller.getCurrY();
                drawMatrix.postTranslate(cx - lastFlingX, cy - lastFlingY);
                lastFlingX = cx;
                lastFlingY = cy;
                clampTranslation();
                setImageMatrix(drawMatrix);
                postOnAnimation(this);
            }
        }
    };

    ZoomImageView(Context ctx) {
        super(ctx);
        setScaleType(ScaleType.MATRIX);
        flingScroller = new OverScroller(ctx);

        scaleDetector = new ScaleGestureDetector(ctx, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                cancelAnim();
                float factor = d.getScaleFactor();
                if (Float.isNaN(factor) || Float.isInfinite(factor) || factor <= 0f) return false;
                float target = clamp(userScale * factor, MIN_SCALE, MAX_SCALE);
                float applied = target / userScale;
                userScale = target;
                drawMatrix.postScale(applied, applied, d.getFocusX(), d.getFocusY());
                clampTranslation();
                setImageMatrix(drawMatrix);
                return true;
            }
        });

        gestureDetector = new GestureDetector(ctx, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (onSingleTap != null) {
                    onSingleTap.run();
                    return true;
                }
                return false;
            }

            @Override public boolean onDoubleTap(MotionEvent e) {
                float target = userScale > 1.35f ? MIN_SCALE : DOUBLE_TAP_SCALE;
                if (onZoomHaptic != null) onZoomHaptic.run();
                animateZoomTo(target, e.getX(), e.getY());
                return true;
            }

            @Override public boolean onFling(MotionEvent e1, MotionEvent e2, float vx, float vy) {
                if (!isZoomed()) return false;
                flingScroller.forceFinished(true);
                lastFlingX = 0;
                lastFlingY = 0;
                flingScroller.fling(0, 0, Math.round(vx), Math.round(vy), -6000, 6000, -6000, 6000);
                postOnAnimation(flingTick);
                return true;
            }
        });
    }

    boolean isZoomed() {
        return userScale > 1.03f;
    }

    void resetZoom() {
        cancelAnim();
        userScale = 1f;
        fitCenterNow();
    }

    void setBitmapReset(Bitmap bmp) {
        cancelAnim();
        userScale = 1f;
        super.setImageBitmap(bmp);
        fitCenterNow();
    }

    /**
     * Swap in an HQ bitmap without jumping the user's current zoom level or viewport center.
     */
    void setBitmapKeepZoom(Bitmap bmp) {
        if (bmp == null) return;
        if (!isZoomed() || getWidth() <= 0 || getHeight() <= 0) {
            setBitmapReset(bmp);
            return;
        }
        // Compute current viewport center in normalized [0..1] image coordinates
        Drawable oldD = getDrawable();
        float normCx = 0.5f, normCy = 0.5f;
        if (oldD != null && oldD.getIntrinsicWidth() > 0 && oldD.getIntrinsicHeight() > 0) {
            Matrix inv = new Matrix();
            if (drawMatrix.invert(inv)) {
                float[] pt = new float[]{getWidth() * 0.5f, getHeight() * 0.5f};
                inv.mapPoints(pt);
                normCx = clamp(pt[0] / oldD.getIntrinsicWidth(), 0f, 1f);
                normCy = clamp(pt[1] / oldD.getIntrinsicHeight(), 0f, 1f);
            }
        }
        float savedScale = userScale;
        super.setImageBitmap(bmp);
        computeBaseFit();
        userScale = savedScale;
        float absScale = baseScale * userScale;
        drawMatrix.reset();
        drawMatrix.postScale(absScale, absScale);
        float imgX = normCx * bmp.getWidth() * absScale;
        float imgY = normCy * bmp.getHeight() * absScale;
        drawMatrix.postTranslate(getWidth() * 0.5f - imgX, getHeight() * 0.5f - imgY);
        clampTranslation();
        setImageMatrix(drawMatrix);
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w > 0 && h > 0) {
            userScale = 1f;
            fitCenterNow();
        }
    }

    private void computeBaseFit() {
        Drawable d = getDrawable();
        int vw = getWidth(), vh = getHeight();
        if (d == null || vw <= 0 || vh <= 0) return;
        int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;
        baseScale = Math.min((float) vw / dw, (float) vh / dh);
        baseTx = (vw - dw * baseScale) * 0.5f;
        baseTy = (vh - dh * baseScale) * 0.5f;
    }

    private void fitCenterNow() {
        Drawable d = getDrawable();
        if (d == null || getWidth() <= 0 || getHeight() <= 0) return;
        computeBaseFit();
        drawMatrix.reset();
        drawMatrix.postScale(baseScale, baseScale);
        drawMatrix.postTranslate(baseTx, baseTy);
        setImageMatrix(drawMatrix);
    }

    private void clampTranslation() {
        Drawable d = getDrawable();
        int vw = getWidth(), vh = getHeight();
        if (d == null || vw <= 0 || vh <= 0) return;
        int dw = d.getIntrinsicWidth(), dh = d.getIntrinsicHeight();
        if (dw <= 0 || dh <= 0) return;

        RectF r = new RectF(0, 0, dw, dh);
        drawMatrix.mapRect(r);
        float dx = 0f, dy = 0f;
        if (r.width() <= vw) {
            dx = (vw - r.width()) * 0.5f - r.left;
        } else {
            if (r.left > 0) dx = -r.left;
            else if (r.right < vw) dx = vw - r.right;
        }
        if (r.height() <= vh) {
            dy = (vh - r.height()) * 0.5f - r.top;
        } else {
            if (r.top > 0) dy = -r.top;
            else if (r.bottom < vh) dy = vh - r.bottom;
        }
        drawMatrix.postTranslate(dx, dy);
    }

    private void animateZoomTo(float targetScale, float focusX, float focusY) {
        cancelAnim();
        float startScale = userScale;
        zoomAnim = ValueAnimator.ofFloat(startScale, targetScale);
        zoomAnim.setDuration(160);
        zoomAnim.setInterpolator(ZOOM_EASE);
        zoomAnim.addUpdateListener(a -> {
            float cur = (Float) a.getAnimatedValue();
            float applied = cur / userScale;
            userScale = cur;
            drawMatrix.postScale(applied, applied, focusX, focusY);
            clampTranslation();
            setImageMatrix(drawMatrix);
        });
        zoomAnim.start();
    }

    private void cancelAnim() {
        removeCallbacks(flingTick);
        if (flingScroller != null) flingScroller.forceFinished(true);
        if (zoomAnim != null) {
            zoomAnim.cancel();
            zoomAnim = null;
        }
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (getDrawable() == null) return false;
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            removeCallbacks(flingTick);
            flingScroller.forceFinished(true);
        }
        scaleDetector.onTouchEvent(ev);
        gestureDetector.onTouchEvent(ev);

        int action = ev.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                activePointerId = ev.getPointerId(0);
                lastX = ev.getX();
                lastY = ev.getY();
                panning = isZoomed();
                if (getParent() != null && isZoomed()) getParent().requestDisallowInterceptTouchEvent(true);
                break;

            case MotionEvent.ACTION_POINTER_DOWN:
                panning = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                break;

            case MotionEvent.ACTION_MOVE:
                if (!scaleDetector.isInProgress() && isZoomed() && ev.getPointerCount() == 1) {
                    int idx = ev.findPointerIndex(activePointerId);
                    if (idx < 0) idx = 0;
                    float x = ev.getX(idx), y = ev.getY(idx);
                    if (panning) {
                        drawMatrix.postTranslate(x - lastX, y - lastY);
                        clampTranslation();
                        setImageMatrix(drawMatrix);
                    }
                    lastX = x;
                    lastY = y;
                    panning = true;
                }
                break;

            case MotionEvent.ACTION_POINTER_UP: {
                int upIdx = ev.getActionIndex();
                int upId = ev.getPointerId(upIdx);
                if (upId == activePointerId) {
                    int nextIdx = upIdx == 0 ? 1 : 0;
                    if (nextIdx < ev.getPointerCount()) {
                        activePointerId = ev.getPointerId(nextIdx);
                        lastX = ev.getX(nextIdx);
                        lastY = ev.getY(nextIdx);
                    }
                }
                panning = false;
                break;
            }

            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                activePointerId = MotionEvent.INVALID_POINTER_ID;
                panning = false;
                if (userScale < 1.02f) {
                    userScale = 1f;
                    fitCenterNow();
                }
                break;
        }
        return true;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
