package com.hyarto.animit.remote;

import android.app.Activity;
import android.os.Handler;
import android.os.Looper;
import android.view.View;

/**
 * One bottom-navigation destination hosted by MainActivity. Built lazily on first visit and then
 * kept, so scroll position and form input survive tab switches.
 * "Shown" means: its tab is selected AND the Activity is started.
 */
abstract class Page {
    final Activity act;
    final AnimitApp app;
    final UiKit uiKit;
    final Haptics haptics;
    final Handler ui = new Handler(Looper.getMainLooper());

    private View view;
    private boolean shown;

    Page(Activity act, UiKit uiKit, Haptics haptics) {
        this.act = act;
        this.app = (AnimitApp) act.getApplication();
        this.uiKit = uiKit;
        this.haptics = haptics;
    }

    final View view() {
        if (view == null) view = build();
        return view;
    }

    final void setShown(boolean s) {
        if (s == shown || view == null) return;
        shown = s;
        if (s) onShow();
        else onHide();
    }

    final boolean isShown() {
        return shown;
    }

    protected abstract View build();

    void onShow() {}

    void onHide() {}

    void onConfigChanged() {}

    void destroy() {
        setShown(false);
        ui.removeCallbacksAndMessages(null);
    }
}
