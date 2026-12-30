package com.hyarto.animit.remote;

import android.app.Activity;
import android.graphics.Typeface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Bottom-nav page for the experimental local NPU Mini-SR lab. */
final class SrLabPage extends Page {
    private final ExecutorService decodePool = Executors.newFixedThreadPool(2);
    private final SrTabController.Host host;
    private SrTabController srTab;

    SrLabPage(Activity act, UiKit uiKit, Haptics haptics, SrTabController.Host host) {
        super(act, uiKit, haptics);
        this.host = host;
    }

    @Override protected View build() {
        LinearLayout root = new LinearLayout(act);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(UiKit.BG);

        TextView title = uiKit.tv("本地 NPU SR 实验室", 20f, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(uiKit.dp(14), uiKit.dp(14), uiKit.dp(14), uiKit.dp(10));
        root.addView(title);

        srTab = new SrTabController(act, app, uiKit, app.localSr, decodePool, ui, host);
        View srView = srTab.buildView();
        srTab.setVisible(true);
        root.addView(srView, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        return root;
    }

    @Override void onShow() {
        srTab.attach();
        srTab.refresh();
    }

    @Override void onHide() {
        srTab.detach();
    }

    void onImagesPicked(List<android.net.Uri> uris) {
        if (srTab != null) srTab.onImagesPicked(uris);
    }

    void refresh() {
        if (srTab != null) srTab.refresh();
    }

    @Override void destroy() {
        super.destroy();
        decodePool.shutdownNow();
    }
}
