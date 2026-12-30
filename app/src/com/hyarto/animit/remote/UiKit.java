package com.hyarto.animit.remote;

import android.animation.Animator;
import android.animation.ObjectAnimator;
import android.animation.PropertyValuesHolder;
import android.animation.StateListAnimator;
import android.animation.TimeInterpolator;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.AlphaAnimation;
import android.view.animation.AnimationSet;
import android.view.animation.LayoutAnimationController;
import android.view.animation.TranslateAnimation;
import android.widget.FrameLayout;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shared dark theme palette, motion curves, and lightweight View/Drawable factories. */
final class UiKit {
    static final int BG = 0xFF0c0c11;
    static final int SURFACE = 0xFF16161e;
    static final int SURFACE2 = 0xFF22222d;
    static final int ACCENT = 0xFFff6fa5;
    static final int ACCENT2 = 0xFF8f7bff;
    static final int TEXT = 0xFFeeedf6;
    static final int MUTED = 0xFF8b8ba3;
    static final int OK_GREEN = 0xFF5be3a0;
    static final int WARN_AMBER = 0xFFffc14d;
    static final int WARN_ORANGE = 0xFFfb923c;
    static final int ERR_RED = 0xFFff5c5c;
    static final int ACCENT_TINT = 0x2Eff6fa5;
    static final int HAIRLINE = 0x14FFFFFF;

    static final PathInterpolator EASE_OUT = new PathInterpolator(0.2f, 1f, 0.32f, 1f);
    static final PathInterpolator EASE_IN = new PathInterpolator(0.4f, 0f, 1f, 1f);
    static final OvershootInterpolator SPRING_POP = new OvershootInterpolator(1.7f);

    private final Context ctx;
    private final float density;
    private final Haptics haptics;

    UiKit(Context ctx, Haptics haptics) {
        this.ctx = ctx;
        this.density = ctx.getResources().getDisplayMetrics().density;
        this.haptics = haptics;
    }

    int dp(float v) {
        return Math.round(v * density);
    }

    GradientDrawable rounded(int color, float rDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(rDp));
        return g;
    }

    GradientDrawable gradient(float rDp, int... colors) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors);
        g.setCornerRadius(dp(rDp));
        return g;
    }

    Drawable ripple(Drawable bg, float rDp) {
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, rounded(Color.WHITE, rDp));
    }

    TextView tv(String text, float sp, int color) {
        TextView x = new TextView(ctx);
        x.setText(text);
        x.setTextSize(sp);
        x.setTextColor(color);
        return x;
    }

    /**
     * Press-to-shrink feedback. A StateListAnimator follows the framework's pressed state, so it
     * waits out the tap timeout inside scrollers and always releases (no touch listener needed).
     */
    void pressable(View v) {
        StateListAnimator sla = new StateListAnimator();
        sla.addState(new int[]{android.R.attr.state_pressed, android.R.attr.state_enabled}, scaleTo(0.95f, 90, EASE_OUT));
        sla.addState(new int[]{}, scaleTo(1f, 200, SPRING_POP));
        v.setStateListAnimator(sla);
    }

    private static Animator scaleTo(float s, long ms, TimeInterpolator curve) {
        ObjectAnimator a = ObjectAnimator.ofPropertyValuesHolder((Object) null,
                PropertyValuesHolder.ofFloat(View.SCALE_X, s), PropertyValuesHolder.ofFloat(View.SCALE_Y, s));
        a.setDuration(ms);
        a.setInterpolator(curve);
        return a;
    }

    /** Pops a heart in the middle of host, then lets it drift up and fade. */
    void heartBurst(FrameLayout host, float sp) {
        heartBurst(host, 0x2665, sp, ACCENT);
    }

    void heartBurst(FrameLayout host, int glyph, float sp, int color) {
        View old = host.findViewWithTag("heartBurst");
        if (old != null) host.removeView(old);
        TextView pop = tv(String.valueOf((char) glyph), sp, color);
        pop.setTag("heartBurst");
        pop.setShadowLayer(dp(10), 0, dp(2), 0x66000000);
        host.addView(pop, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        pop.setScaleX(0.2f);
        pop.setScaleY(0.2f);
        pop.animate().scaleX(1.25f).scaleY(1.25f).setDuration(260).setInterpolator(SPRING_POP)
                .withEndAction(() -> pop.animate().alpha(0f).translationY(-dp(36)).scaleX(0.9f).scaleY(0.9f)
                        .setStartDelay(120).setDuration(280).setInterpolator(EASE_IN)
                        .withEndAction(() -> host.removeView(pop)).start())
                .start();
    }

    /** Entrance for a single view: fades in while rising a few dp. */
    void fadeUp(View v) {
        v.animate().cancel();
        v.setAlpha(0f);
        v.setTranslationY(dp(14));
        v.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(EASE_OUT).start();
    }

    /** Short staggered fade-up for the children of a list/column on their first layout. */
    LayoutAnimationController staggerIn() {
        AnimationSet set = new AnimationSet(true);
        set.addAnimation(new AlphaAnimation(0f, 1f));
        set.addAnimation(new TranslateAnimation(0, 0, dp(22), 0));
        set.setDuration(280);
        set.setInterpolator(EASE_OUT);
        return new LayoutAnimationController(set, 0.14f);
    }

    /** Soft edges on a horizontal chip scroller, so cut-off chips read as "scroll for more". */
    void fadeEdges(View scroller) {
        scroller.setHorizontalFadingEdgeEnabled(true);
        scroller.setFadingEdgeLength(dp(28));
    }

    TextView pill(String text, int bg, int fg, Runnable onClick) {
        TextView x = tv(text, 12.5f, fg);
        x.setGravity(Gravity.CENTER);
        Drawable d = (bg == ACCENT) ? gradient(20, ACCENT, ACCENT2) : rounded(bg, 20);
        x.setBackground(ripple(d, 20));
        x.setPadding(dp(13), dp(7), dp(13), dp(7));
        if (onClick != null) {
            x.setOnClickListener(v -> {
                if (haptics != null) haptics.tick(v);
                onClick.run();
            });
        }
        pressable(x);
        return x;
    }

    /** The one toggle-chip look: neutral when off, accent tint + accent border when on. */
    void chipState(TextView chip, boolean on) {
        GradientDrawable d = rounded(on ? ACCENT_TINT : SURFACE2, 20);
        if (on) d.setStroke(dp(1), ACCENT);
        chip.setBackground(ripple(d, 20));
        chip.setTextColor(on ? ACCENT : TEXT);
    }

    void addChip(LinearLayout parent, View chip) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        parent.addView(chip, lp);
    }

    void roundClip(View v, float rDp) {
        final int rPx = dp(rDp);
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View x, Outline o) {
                o.setRoundRect(0, 0, x.getWidth(), x.getHeight(), rPx);
            }
        });
        v.setClipToOutline(true);
    }
}
