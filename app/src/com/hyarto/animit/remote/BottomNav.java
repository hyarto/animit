package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;

/** Bottom navigation bar: icon in an accent indicator pill, label, optional count badge. */
final class BottomNav extends LinearLayout {
    private static final class Item {
        View indicator;
        Icons icon;
        TextView label, badge;
    }

    private final UiKit uiKit;
    private final Haptics haptics;
    private final IntConsumer onSelect;
    private final List<Item> items = new ArrayList<>();
    private int selected = -1;

    BottomNav(Context ctx, UiKit uiKit, Haptics haptics, IntConsumer onSelect) {
        super(ctx);
        this.uiKit = uiKit;
        this.haptics = haptics;
        this.onSelect = onSelect;
        setBackgroundColor(UiKit.SURFACE);
        setPadding(uiKit.dp(4), 0, uiKit.dp(4), 0);
    }

    void add(int iconKind, String text) {
        final int index = items.size();
        Context ctx = getContext();
        Item it = new Item();

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(VERTICAL);
        col.setGravity(Gravity.CENTER);
        col.setContentDescription(text);

        FrameLayout iconBox = new FrameLayout(ctx);
        it.indicator = new View(ctx);
        it.indicator.setBackground(uiKit.rounded(UiKit.ACCENT_TINT, 15));
        it.indicator.setAlpha(0f);
        iconBox.addView(it.indicator, new FrameLayout.LayoutParams(uiKit.dp(56), uiKit.dp(30), Gravity.CENTER));
        it.icon = new Icons(iconKind, UiKit.MUTED, getResources().getDisplayMetrics().density);
        ImageView iv = new ImageView(ctx);
        iv.setImageDrawable(it.icon);
        iconBox.addView(iv, new FrameLayout.LayoutParams(uiKit.dp(22), uiKit.dp(22), Gravity.CENTER));
        it.badge = uiKit.tv("", 9f, UiKit.ON_ACCENT);
        it.badge.setTypeface(Typeface.DEFAULT_BOLD);
        it.badge.setGravity(Gravity.CENTER);
        it.badge.setMinWidth(uiKit.dp(16));
        it.badge.setPadding(uiKit.dp(4), 0, uiKit.dp(4), uiKit.dp(1));
        it.badge.setBackground(uiKit.rounded(UiKit.ACCENT, 8));
        it.badge.setVisibility(GONE);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, uiKit.dp(15), Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        iconBox.addView(it.badge, blp);
        it.badge.setTranslationX(uiKit.dp(17));
        col.addView(iconBox, new LayoutParams(uiKit.dp(64), uiKit.dp(30)));

        it.label = uiKit.tv(text, 11f, UiKit.MUTED);
        it.label.setGravity(Gravity.CENTER);
        it.label.setSingleLine(true);
        it.label.setPadding(0, uiKit.dp(3), 0, 0);
        col.addView(it.label);

        col.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            onSelect.accept(index);
        });
        items.add(it);
        addView(col, new LayoutParams(0, uiKit.dp(62), 1));
    }

    void select(int index) {
        if (index == selected) return;
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            boolean on = i == index;
            it.icon.set(on ? UiKit.ACCENT : UiKit.MUTED, on);
            it.label.setTextColor(on ? UiKit.TEXT : UiKit.MUTED);
            it.label.setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
            it.indicator.animate().cancel();
            if (on && selected >= 0) {
                it.indicator.setScaleX(0.4f);
                it.indicator.animate().alpha(1f).scaleX(1f).setDuration(240).setInterpolator(UiKit.EASE_OUT).start();
            } else {
                it.indicator.setScaleX(1f);
                it.indicator.setAlpha(on ? 1f : 0f);
            }
        }
        selected = index;
    }

    /** count <= 0 hides the badge. */
    void setBadge(int index, int count) {
        TextView b = items.get(index).badge;
        b.setVisibility(count > 0 ? VISIBLE : GONE);
        if (count > 0) b.setText(count > 99 ? "99+" : String.valueOf(count));
    }
}
