package com.hyarto.animit.remote;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * A short action menu in the app's own bottom sheet (replaces system list dialogs). Hosted in a
 * transparent Dialog so it covers any screen and the back key closes it.
 */
final class ActionSheet {
    private final UiKit uiKit;
    private final Dialog dialog;
    private final SheetLayer layer;
    private final LinearLayout rows;

    ActionSheet(Activity act, UiKit uiKit, String title, String message) {
        this.uiKit = uiKit;
        dialog = new Dialog(act, android.R.style.Theme_Translucent_NoTitleBar) {
            @Override public void onBackPressed() {
                layer.dismiss();
            }
        };

        LinearLayout sheet = new LinearLayout(act);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(uiKit.rounded(UiKit.SURFACE, UiKit.CARD_RADIUS));
        sheet.setPadding(uiKit.dp(10), 0, uiKit.dp(10), uiKit.dp(10));

        ScrollView scroll = new ScrollView(act);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);

        TextView head = uiKit.tv(title, 16f, UiKit.TEXT);
        head.setTypeface(Typeface.DEFAULT_BOLD);
        head.setMaxLines(2);
        head.setEllipsize(TextUtils.TruncateAt.END);
        head.setPadding(uiKit.dp(10), 0, uiKit.dp(10), uiKit.dp(8));
        body.addView(head);

        if (!TextUtils.isEmpty(message)) {
            TextView msg = uiKit.tv(message, 13f, UiKit.MUTED);
            msg.setLineSpacing(uiKit.dp(3), 1f);
            msg.setPadding(uiKit.dp(10), 0, uiKit.dp(10), uiKit.dp(10));
            body.addView(msg);
        }

        rows = new LinearLayout(act);
        rows.setOrientation(LinearLayout.VERTICAL);
        body.addView(rows);
        scroll.addView(body);
        sheet.addView(scroll);

        layer = new SheetLayer(act, uiKit, sheet);
        layer.setScroller(scroll);
        layer.setOnHidden(dialog::dismiss);
    }

    ActionSheet add(int icon, String label, Runnable action) {
        return row(icon, label, UiKit.TEXT, v -> close(action));
    }

    /** Irreversible actions ask once more, in place. */
    ActionSheet addDestructive(int icon, String label, Runnable action) {
        boolean[] armed = {false};
        return row(icon, label, UiKit.DANGER, v -> {
            if (armed[0]) {
                close(action);
            } else {
                armed[0] = true;
                ((TextView) v).setText("再点一次确认 · " + label);
                v.setBackground(uiKit.ripple(uiKit.rounded(0x26ff7b7b, 14), 14));
            }
        });
    }

    private void close(Runnable action) {
        layer.dismiss();
        action.run();
    }

    private ActionSheet row(int icon, String label, int color, View.OnClickListener onClick) {
        TextView r = uiKit.tv(label, 14.5f, color);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinHeight(uiKit.dp(50));
        r.setPadding(uiKit.dp(12), uiKit.dp(8), uiKit.dp(12), uiKit.dp(8));
        r.setBackground(uiKit.ripple(uiKit.rounded(Color.TRANSPARENT, 14), 14));
        uiKit.icon(r, icon, color).setBounds(0, 0, uiKit.dp(20), uiKit.dp(20));
        r.setCompoundDrawablesRelative(r.getCompoundDrawables()[0], null, null, null);
        r.setCompoundDrawablePadding(uiKit.dp(14));
        r.setOnClickListener(onClick);
        rows.addView(r, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return this;
    }

    void show() {
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(UiKit.BG);
        }
        dialog.setContentView(layer);
        if (w != null) w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT);
        dialog.show();
        layer.show();
    }
}
