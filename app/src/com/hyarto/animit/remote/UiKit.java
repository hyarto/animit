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
import android.graphics.Typeface;
import android.text.TextUtils;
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
import android.widget.ImageView;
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
    static final int TEXT = 0xFFeeedf6;
    static final int MUTED = 0xFF8b8ba3;
    static final int OK_GREEN = 0xFF5be3a0;
    static final int WARN_AMBER = 0xFFffc14d;
    static final int WARN_ORANGE = 0xFFfb923c;
    static final int ERR_RED = 0xFFff5c5c;
    static final int ACCENT_TINT = 0x2Eff6fa5;
    static final int HAIRLINE = 0x14FFFFFF;
    /** Text / glyphs on a solid accent fill. */
    static final int ON_ACCENT = 0xFF1a0b12;
    /** Destructive actions and failures. */
    static final int DANGER = 0xFFff7b7b;
    static final float CARD_RADIUS = 18;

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

    /** Puts a small line icon before the label (survives later setText calls). */
    Icons icon(TextView v, int kind, int color) {
        Icons ic = new Icons(kind, color, density);
        int s = Math.round(v.getTextSize() * 1.15f);
        ic.setBounds(0, 0, s, s);
        v.setCompoundDrawables(ic, null, null, null);
        v.setCompoundDrawablePadding(v.length() == 0 ? 0 : dp(4));
        return ic;
    }

    /** The one round header button (refresh, back, close…). */
    ImageView iconButton(int kind, String label, Runnable onClick) {
        ImageView b = new ImageView(ctx);
        b.setImageDrawable(new Icons(kind, TEXT, density));
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        b.setPadding(dp(9), dp(9), dp(9), dp(9));
        b.setBackground(ripple(rounded(SURFACE2, 18), 18));
        b.setContentDescription(label);
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(36), dp(36)));
        b.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            onClick.run();
        });
        pressable(b);
        return b;
    }

    /** Drops leading emoji / symbols from a server label so chips match the line-icon style. */
    static String plain(String s) {
        int i = 0;
        while (i < s.length() && !Character.isLetterOrDigit(s.codePointAt(i))) i += Character.charCount(s.codePointAt(i));
        return i < s.length() ? s.substring(i) : s;
    }

    /** The one screen title. */
    TextView title(String text) {
        TextView t = tv(text, 20f, TEXT);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setMinHeight(dp(36));
        return t;
    }

    /** The one call-to-action look: solid accent, dark bold label. */
    TextView primary(String text, Runnable onClick) {
        TextView b = pill(text, ACCENT, ON_ACCENT, onClick);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        return b;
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
        Drawable d = rounded(bg, 20);
        x.setBackground(ripple(d, 20));
        x.setPadding(dp(12), dp(7), dp(12), dp(7));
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
