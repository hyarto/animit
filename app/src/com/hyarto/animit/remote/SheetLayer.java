package com.hyarto.animit.remote;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;

/**
 * Scrim + bottom sheet. Slides its full height, can be dragged down to dismiss (when the content is
 * scrolled to the top), and every transition starts from wherever the sheet currently is.
 */
final class SheetLayer extends FrameLayout {
    private final UiKit uiKit;
    private final LinearLayout sheet;
    private final int slop;
    private ScrollView scroll;
    private ValueAnimator anim;
    private VelocityTracker tracker;
    private float downX, downY, dragStartY, startOffset;
    private boolean dragging, open;
    private Runnable onHidden;

    SheetLayer(Context ctx, UiKit uiKit, LinearLayout sheet) {
        super(ctx);
        this.uiKit = uiKit;
        this.sheet = sheet;
        this.slop = ViewConfiguration.get(ctx).getScaledTouchSlop();
        setBackgroundColor(0xBB000000);
        setVisibility(GONE);
        setPadding(0, uiKit.dp(44), 0, 0); // the sheet never covers the whole screen
        setOnClickListener(v -> dismiss());
        sheet.setOnClickListener(v -> {});

        View grabber = new View(ctx);
        grabber.setBackground(uiKit.rounded(0x40FFFFFF, 2));
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(uiKit.dp(36), uiKit.dp(4));
        glp.gravity = Gravity.CENTER_HORIZONTAL;
        glp.bottomMargin = uiKit.dp(12);
        sheet.addView(grabber, 0, glp);
        sheet.setPadding(sheet.getPaddingLeft(), uiKit.dp(8), sheet.getPaddingRight(), sheet.getPaddingBottom());

        LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        lp.leftMargin = lp.rightMargin = lp.bottomMargin = uiKit.dp(8);
        addView(sheet, lp);
    }

    /** Content scroller: a downward drag only moves the sheet once this is at its top. */
    void setScroller(ScrollView s) { this.scroll = s; }

    /** Runs after the close animation, e.g. to drop a hosting window. */
    void setOnHidden(Runnable r) { this.onHidden = r; }

    boolean isOpenOrClosing() { return getVisibility() == VISIBLE; }

    void show() {
        if (open) return;
        open = true;
        boolean wasGone = getVisibility() != VISIBLE;
        setVisibility(VISIBLE);
        if (wasGone) {
            if (scroll != null) scroll.scrollTo(0, 0);
            // Park off-screen until the first layout pass gives us the real height.
            sheet.setTranslationY(getResources().getDisplayMetrics().heightPixels);
            getBackground().setAlpha(0);
            post(() -> {
                if (!open) return;
                setOffset(hiddenOffset());
                animateTo(0f, 280, null);
            });
        } else {
            animateTo(0f, 220, null);
        }
    }

    void dismiss() {
        if (!open) return;
        open = false;
        InputMethodManager ime = (InputMethodManager) getContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (ime != null) ime.hideSoftInputFromWindow(getWindowToken(), 0);
        animateTo(hiddenOffset(), 200, () -> {
            setVisibility(GONE);
            if (onHidden != null) onHidden.run();
        });
    }

    private float hiddenOffset() {
        int h = sheet.getHeight() > 0 ? sheet.getHeight() : getResources().getDisplayMetrics().heightPixels;
        return h + uiKit.dp(8);
    }

    private void setOffset(float y) {
        sheet.setTranslationY(y);
        float shown = 1f - Math.min(1f, Math.max(0f, y / hiddenOffset()));
        getBackground().setAlpha(Math.round(0xBB * shown));
    }

    private void animateTo(float target, long ms, Runnable end) {
        cancelAnim();
        anim = ValueAnimator.ofFloat(sheet.getTranslationY(), target);
        anim.setDuration(ms);
        anim.setInterpolator(UiKit.EASE_OUT);
        anim.addUpdateListener(a -> setOffset((Float) a.getAnimatedValue()));
        if (end != null) {
            anim.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled;
                @Override public void onAnimationCancel(Animator a) { cancelled = true; }
                @Override public void onAnimationEnd(Animator a) { if (!cancelled) end.run(); }
            });
        }
        anim.start();
    }

    private void cancelAnim() {
        if (anim != null) anim.cancel();
        anim = null;
    }

    @Override public boolean onInterceptTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getRawX();
                downY = ev.getRawY();
                dragging = false;
                break;
            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getRawX() - downX, dy = ev.getRawY() - downY;
                boolean inSheet = downY >= sheetScreenTop();
                if (open && inSheet && dy > slop && dy > Math.abs(dx) * 1.2f
                        && (scroll == null || !scroll.canScrollVertically(-1))) {
                    beginDrag(ev);
                    return true;
                }
                break;
            }
            default:
                break;
        }
        return false;
    }

    private int sheetScreenTop() {
        int[] loc = new int[2];
        sheet.getLocationOnScreen(loc);
        return loc[1];
    }

    private void beginDrag(MotionEvent ev) {
        cancelAnim();
        dragging = true;
        dragStartY = ev.getRawY();
        startOffset = sheet.getTranslationY();
        tracker = VelocityTracker.obtain();
        track(ev);
    }

    private void track(MotionEvent ev) {
        // Use screen coordinates: the sheet itself moves under the finger.
        MotionEvent copy = MotionEvent.obtain(ev);
        copy.setLocation(ev.getRawX(), ev.getRawY());
        tracker.addMovement(copy);
        copy.recycle();
    }

    @Override public boolean onTouchEvent(MotionEvent ev) {
        if (!dragging) return super.onTouchEvent(ev);
        track(ev);
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                setOffset(Math.max(0f, startOffset + ev.getRawY() - dragStartY));
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                tracker.computeCurrentVelocity(1000);
                float vy = tracker.getYVelocity();
                tracker.recycle();
                tracker = null;
                dragging = false;
                boolean fling = vy > uiKit.dp(700);
                boolean far = sheet.getTranslationY() > sheet.getHeight() * 0.3f && vy > -uiKit.dp(300);
                if (ev.getActionMasked() == MotionEvent.ACTION_UP && (fling || far)) dismiss();
                else animateTo(0f, 220, null);
                break;
            }
            default:
                break;
        }
        return true;
    }
}
