package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.IntConsumer;

/** Grouped-card building blocks for the settings page: one row anatomy, one accent. */
final class SettingsKit {
    private static final int DANGER = UiKit.DANGER;

    /** Icon tile, title + optional subtitle, optional trailing view. */
    static final class Row extends LinearLayout {
        TextView title, sub;
        Toggle toggle;

        Row(Context c) {
            super(c);
        }

        void sub(CharSequence text) {
            sub.setText(text);
            sub.setVisibility(text == null || text.length() == 0 ? GONE : VISIBLE);
        }

        void checked(boolean on) {
            toggle.set(on);
            setContentDescription(title.getText() + (on ? "，开" : "，关"));
        }
    }

    /** Segmented single-choice control. */
    static final class Segments extends LinearLayout {
        private final UiKit uiKit;
        private final TextView[] items;

        private Segments(Context c, UiKit uiKit, String[] labels, Haptics haptics, IntConsumer onPick) {
            super(c);
            this.uiKit = uiKit;
            items = new TextView[labels.length];
            setBackground(uiKit.rounded(UiKit.SURFACE2, 14));
            int pad = uiKit.dp(3);
            setPadding(pad, pad, pad, pad);
            for (int i = 0; i < labels.length; i++) {
                final int idx = i;
                TextView t = uiKit.tv(labels[i], 13f, UiKit.MUTED);
                t.setGravity(Gravity.CENTER);
                t.setOnClickListener(v -> {
                    onPick.accept(idx);
                    if (haptics != null) haptics.tick(v); // after onPick: new strength applies
                });
                uiKit.pressable(t);
                items[i] = t;
                addView(t, new LayoutParams(0, uiKit.dp(36), 1));
            }
        }

        void select(int index) {
            for (int i = 0; i < items.length; i++) {
                boolean on = i == index;
                if (on) {
                    GradientDrawable g = uiKit.rounded(UiKit.ACCENT_TINT, 11);
                    g.setStroke(uiKit.dp(1), UiKit.ACCENT);
                    items[i].setBackground(g);
                } else {
                    items[i].setBackground(null);
                }
                items[i].setTextColor(on ? UiKit.ACCENT : UiKit.MUTED);
                items[i].setTypeface(on ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
                items[i].setSelected(on);
            }
        }
    }

    private final Context ctx;
    private final UiKit uiKit;
    private final Haptics haptics;

    SettingsKit(Context ctx, UiKit uiKit, Haptics haptics) {
        this.ctx = ctx;
        this.uiKit = uiKit;
        this.haptics = haptics;
    }

    /** Adds a titled card to page and returns the card. */
    LinearLayout section(LinearLayout page, String title) {
        TextView h = uiKit.tv(title, 12.5f, UiKit.MUTED);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        h.setPadding(uiKit.dp(6), uiKit.dp(22), 0, uiKit.dp(8));
        page.addView(h);
        LinearLayout card = card();
        page.addView(card);
        return card;
    }

    LinearLayout card() {
        LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(uiKit.rounded(UiKit.SURFACE, 20));
        card.setClipToOutline(true);
        return card;
    }

    private Row row(LinearLayout card, int icon, String title, String sub, boolean danger) {
        divider(card);
        Row row = new Row(ctx);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(uiKit.dp(60));
        row.setPadding(uiKit.dp(14), uiKit.dp(11), uiKit.dp(14), uiKit.dp(11));

        ImageView iv = new ImageView(ctx);
        iv.setImageDrawable(new Icons(icon, danger ? DANGER : UiKit.TEXT,
                ctx.getResources().getDisplayMetrics().density));
        iv.setScaleType(ImageView.ScaleType.CENTER);
        iv.setBackground(uiKit.rounded(UiKit.SURFACE2, 11));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(uiKit.dp(36), uiKit.dp(36));
        ilp.rightMargin = uiKit.dp(13);
        row.addView(iv, ilp);

        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        row.title = uiKit.tv(title, 14.5f, danger ? DANGER : UiKit.TEXT);
        col.addView(row.title);
        row.sub = uiKit.tv("", 12f, UiKit.MUTED);
        row.sub.setPadding(0, uiKit.dp(2), 0, 0);
        col.addView(row.sub);
        row.sub(sub);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        card.addView(row);
        return row;
    }

    private void clickable(View v, Runnable onClick) {
        v.setBackground(uiKit.ripple(uiKit.rounded(0x00000000, 0), 0));
        v.setOnClickListener(x -> {
            if (haptics != null) haptics.tick(x);
            onClick.run();
        });
    }

    /** Status-only row. */
    Row info(LinearLayout card, int icon, String title, String sub) {
        return row(card, icon, title, sub, false);
    }

    /** Navigation / one-shot action row with a chevron. */
    Row action(LinearLayout card, int icon, String title, String sub, Runnable onClick) {
        Row r = row(card, icon, title, sub, false);
        ImageView chev = new ImageView(ctx);
        chev.setImageDrawable(new Icons(Icons.CHEVRON, UiKit.MUTED,
                ctx.getResources().getDisplayMetrics().density));
        r.addView(chev, new LinearLayout.LayoutParams(uiKit.dp(18), uiKit.dp(18)));
        clickable(r, onClick);
        return r;
    }

    Row danger(LinearLayout card, int icon, String title, String sub, Runnable onClick) {
        Row r = row(card, icon, title, sub, true);
        clickable(r, onClick);
        return r;
    }

    Row toggle(LinearLayout card, int icon, String title, String sub, Runnable onClick) {
        Row r = row(card, icon, title, sub, false);
        r.toggle = new Toggle(ctx);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = uiKit.dp(10);
        r.addView(r.toggle, lp);
        clickable(r, onClick);
        return r;
    }

    /** Padded free-form block inside a card. */
    LinearLayout block(LinearLayout card) {
        divider(card);
        LinearLayout b = new LinearLayout(ctx);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(uiKit.dp(14), uiKit.dp(12), uiKit.dp(14), uiKit.dp(14));
        card.addView(b);
        return b;
    }

    Segments segments(LinearLayout block, String[] labels, IntConsumer onPick) {
        Segments s = new Segments(ctx, uiKit, labels, haptics, onPick);
        block.addView(s, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return s;
    }

    /** Label, single-line URL field and an inline confirm button. */
    EditText urlField(LinearLayout block, String label, String value, String button, Runnable onClick) {
        TextView l = uiKit.tv(label, 12f, UiKit.MUTED);
        l.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(6));
        block.addView(l);
        LinearLayout line = new LinearLayout(ctx);
        line.setGravity(Gravity.CENTER_VERTICAL);
        EditText in = new EditText(ctx);
        in.setText(value);
        in.setTextColor(UiKit.TEXT);
        in.setTextSize(13.5f);
        in.setSingleLine(true);
        in.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        in.setBackground(uiKit.rounded(UiKit.SURFACE2, 12));
        in.setPadding(uiKit.dp(12), 0, uiKit.dp(12), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, uiKit.dp(42), 1);
        lp.rightMargin = uiKit.dp(8);
        line.addView(in, lp);
        line.addView(button(button, true, onClick), new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, uiKit.dp(42)));
        block.addView(line);
        return in;
    }

    TextView button(String text, boolean primary, Runnable onClick) {
        TextView b = uiKit.tv(text, 13f, primary ? UiKit.ON_ACCENT : UiKit.TEXT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setPadding(uiKit.dp(15), 0, uiKit.dp(15), 0);
        b.setBackground(uiKit.ripple(uiKit.rounded(primary ? UiKit.ACCENT : UiKit.SURFACE2, 21), 21));
        b.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            onClick.run();
        });
        uiKit.pressable(b);
        return b;
    }

    private void divider(LinearLayout card) {
        if (card.getChildCount() == 0) return;
        View line = new View(ctx);
        line.setBackgroundColor(UiKit.HAIRLINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, uiKit.dp(0.7f)));
        lp.leftMargin = uiKit.dp(14);
        lp.rightMargin = uiKit.dp(14);
        card.addView(line, lp);
    }
}
