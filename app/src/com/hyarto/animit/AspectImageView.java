package com.hyarto.animit;

import android.content.Context;
import android.widget.ImageView;

/** Full-width ImageView that keeps the bitmap's aspect ratio (default 2:3 portrait). */
final class AspectImageView extends ImageView {
    private float ratio = 1.5f;   // height / width
    AspectImageView(Context c) { super(c); setScaleType(ScaleType.FIT_XY); }
    void setRatio(float r) { if (r != ratio) { ratio = r; requestLayout(); } }
    @Override protected void onMeasure(int wSpec, int hSpec) {
        int w = MeasureSpec.getSize(wSpec);
        setMeasuredDimension(w, Math.round(w * ratio));
    }
}
