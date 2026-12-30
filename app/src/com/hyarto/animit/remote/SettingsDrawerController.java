package com.hyarto.animit.remote;

import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.Map;
import java.util.concurrent.ExecutorService;

/**
 * Encapsulates the Settings & Sync bottom sheet drawer.
 * Keeps heavy file operations (e.g. clearUnmarkedCache) off the UI thread.
 */
final class SettingsDrawerController {
    interface Host {
        void onDataChanged();
        void onStatusRefreshNeeded();
        void onRetryFailedAutoSaves();
        void onImportModelsRequested();
        boolean isRemoteWorkerRunning();
    }

    private final Context ctx;
    private final AnimitApp app;
    private final UiKit uiKit;
    private final AppPrefs prefs;
    private final FeedStore store;
    private final SyncManager sync;
    private final AutoSaveManager autoSave;
    private final Haptics haptics;
    private final ExecutorService bgExec;
    private final Handler ui;
    private final Host host;

    private FrameLayout settingsLayer;
    private LinearLayout settingsSheet;
    private GradientBar cacheBar;
    private TextView cacheLabel, workerBtn, prefBtn, autoSaveBtn, autoSrBtn, localFallbackBtn, preferLocalBtn, localModelTv, powerStatusTv, bgKeepAliveBtn;
    private TextView autoSaveInfoTv, autoSaveFailedListTv, retryFailedBtn, clearFailedBtn;
    private TextView[] hapticBtns;
    private TextView[] powerBtns;
    private boolean remotePrefEnabled = false;
    private boolean clearingCache = false;

    SettingsDrawerController(Context ctx, AnimitApp app, UiKit uiKit, AppPrefs prefs, FeedStore store,
                             SyncManager sync, AutoSaveManager autoSave, Haptics haptics,
                             ExecutorService bgExec, Handler ui, Host host) {
        this.ctx = ctx;
        this.app = app;
        this.uiKit = uiKit;
        this.prefs = prefs;
        this.store = store;
        this.sync = sync;
        this.autoSave = autoSave;
        this.haptics = haptics;
        this.bgExec = bgExec;
        this.ui = ui;
        this.host = host;
    }

    View buildView() {
        settingsLayer = new FrameLayout(ctx);
        settingsLayer.setBackgroundColor(0xBB000000);
        settingsLayer.setVisibility(View.GONE);
        settingsLayer.setOnClickListener(v -> close());

        settingsSheet = new LinearLayout(ctx);
        settingsSheet.setOrientation(LinearLayout.VERTICAL);
        settingsSheet.setBackground(uiKit.rounded(UiKit.SURFACE, 18));
        settingsSheet.setPadding(uiKit.dp(18), uiKit.dp(16), uiKit.dp(18), uiKit.dp(22));
        settingsSheet.setOnClickListener(v -> {});

        LinearLayout top = new LinearLayout(ctx);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView stTitle = uiKit.tv("Settings & Sync", 17, UiKit.TEXT);
        stTitle.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(stTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(uiKit.pill("Done", UiKit.SURFACE2, UiKit.TEXT, this::close));
        settingsSheet.addView(top);

        ScrollView scroll = new ScrollView(ctx);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(0, uiKit.dp(12), 0, 0);

        buildServerSection(body);
        buildCacheSection(body);
        buildAutoSaveSection(body);
        buildBackgroundSection(body);
        buildHapticsSection(body);
        buildRemoteControlSection(body);

        scroll.addView(body);
        settingsSheet.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        slp.leftMargin = uiKit.dp(8);
        slp.rightMargin = uiKit.dp(8);
        slp.bottomMargin = uiKit.dp(8);
        settingsLayer.addView(settingsSheet, slp);
        return settingsLayer;
    }

    boolean isVisible() {
        return settingsLayer != null && settingsLayer.getVisibility() == View.VISIBLE;
    }

    void open() {
        settingsLayer.animate().cancel();
        settingsSheet.animate().cancel();
        settingsLayer.setAlpha(0f);
        settingsLayer.setVisibility(View.VISIBLE);
        refreshUi();
        updateHapticButtons();
        updatePrefButton();
        sync.fetchPreferenceAsync((ok, en, sum) -> ui.post(() -> {
            if (ok) {
                remotePrefEnabled = en;
                updatePrefButton();
            }
        }));
        settingsSheet.setTranslationY(uiKit.dp(44));
        settingsSheet.setAlpha(0.6f);
        settingsLayer.animate().alpha(1f).setDuration(140).setInterpolator(UiKit.EASE_OUT).start();
        settingsSheet.animate().translationY(0f).alpha(1f).setDuration(165)
                .setInterpolator(UiKit.EASE_OUT).withLayer().start();
    }

    void close() {
        if (!isVisible()) return;
        settingsSheet.animate().translationY(uiKit.dp(36)).alpha(0f).setDuration(125)
                .setInterpolator(UiKit.EASE_IN).withLayer().start();
        settingsLayer.animate().alpha(0f).setDuration(135).setInterpolator(UiKit.EASE_IN)
                .withEndAction(() -> settingsLayer.setVisibility(View.GONE)).start();
    }

    void refreshUi() {
        if (cacheBar != null) {
            int n = store.localCount();
            long mb = store.localBytes() / (1024L * 1024L);
            cacheBar.setProgress(Math.min(1f, store.localBytes() / (float) FeedStore.MAX_CACHE_BYTES));
            long maxMb = FeedStore.MAX_CACHE_BYTES / (1024L * 1024L);
            cacheLabel.setText(mb + " MB / " + maxMb + " MB (" + n + " cached, " + store.unseenLocalCount()
                    + " unseen, " + store.seenCount() + " seen, " + store.markedCount() + " marked)");
        }
        if (workerBtn != null && host != null) {
            workerBtn.setText(host.isRemoteWorkerRunning() ? "Stop .16 Worker" : "Start .16 Worker");
        }
        updateBgKeepAliveButton();
        updateAutoSaveUi();
    }

    private void buildServerSection(LinearLayout body) {
        body.addView(uiKit.tv("Feed Server URL (Box .16)", 12, UiKit.MUTED));
        EditText urlIn = new EditText(ctx);
        urlIn.setText(sync.getServerUrl());
        urlIn.setTextColor(UiKit.TEXT);
        urlIn.setBackground(uiKit.rounded(UiKit.SURFACE2, 10));
        urlIn.setPadding(uiKit.dp(12), uiKit.dp(10), uiKit.dp(12), uiKit.dp(10));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = uiKit.dp(6);
        ulp.bottomMargin = uiKit.dp(10);
        body.addView(urlIn, ulp);

        LinearLayout btnRow = new LinearLayout(ctx);
        TextView testSyncBtn = uiKit.pill("Save & Sync Now", UiKit.ACCENT, Color.WHITE, () -> {
            String nu = SyncManager.normUrl(urlIn.getText().toString());
            prefs.setServerUrl(nu);
            sync.setServerUrl(nu);
            sync.syncNow(true);
            Toast.makeText(ctx, "Syncing from " + nu, Toast.LENGTH_SHORT).show();
        });
        TextView webBtn = uiKit.pill("Open Web Studio", UiKit.SURFACE2, UiKit.TEXT, () -> {
            try {
                ctx.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(sync.getServerUrl() + "/")));
            } catch (Exception e) {
                Toast.makeText(ctx, "Cannot open browser", Toast.LENGTH_SHORT).show();
            }
        });
        uiKit.addChip(btnRow, testSyncBtn);
        btnRow.addView(webBtn);
        body.addView(btnRow);
    }

    private void buildCacheSection(LinearLayout body) {
        TextView ch = uiKit.tv("Local Rolling WebP Cache (16 GB max)", 12, UiKit.MUTED);
        ch.setPadding(0, uiKit.dp(18), 0, uiKit.dp(4));
        body.addView(ch);
        cacheLabel = uiKit.tv("", 12.5f, UiKit.TEXT);
        body.addView(cacheLabel);
        cacheBar = new GradientBar(ctx);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(8));
        blp.topMargin = uiKit.dp(6);
        blp.bottomMargin = uiKit.dp(10);
        body.addView(cacheBar, blp);

        LinearLayout cacheBtns = new LinearLayout(ctx);
        TextView clearBtn = uiKit.pill("Clear Non-Marked Cache", UiKit.SURFACE2, 0xFFfca5a5, () -> {
            if (clearingCache) return;
            clearingCache = true;
            Toast.makeText(ctx, "正在后台清理未收藏缓存…", Toast.LENGTH_SHORT).show();
            bgExec.execute(() -> {
                int rem = store.clearUnmarkedCache();
                ui.post(() -> {
                    clearingCache = false;
                    Toast.makeText(ctx, "Removed " + rem + " cached images", Toast.LENGTH_SHORT).show();
                    host.onDataChanged();
                });
            });
        });
        TextView resetSeenBtn = uiKit.pill("Reset Seen History", UiKit.SURFACE2, UiKit.TEXT, () -> {
            store.clearSeen();
            host.onDataChanged();
            Toast.makeText(ctx, "Seen history cleared", Toast.LENGTH_SHORT).show();
        });
        uiKit.addChip(cacheBtns, clearBtn);
        cacheBtns.addView(resetSeenBtn);
        body.addView(cacheBtns, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildAutoSaveSection(LinearLayout body) {
        TextView ash = uiKit.tv("Mark 自动存原图（新图服务端已 2×SR 直接存无损 PNG；未超分底图可选补超分）", 12, UiKit.MUTED);
        ash.setPadding(0, uiKit.dp(16), 0, uiKit.dp(6));
        body.addView(ash);

        LinearLayout asRow = new LinearLayout(ctx);
        asRow.setGravity(Gravity.CENTER_VERTICAL);
        autoSaveBtn = uiKit.pill("自动存图: 开", UiKit.SURFACE2, Color.WHITE, () -> {
            boolean next = !autoSave.isAutoSaveOnMark();
            prefs.setAutoSaveOnMark(next);
            autoSave.setAutoSaveOnMark(next);
            updateAutoSaveUi();
        });
        autoSrBtn = uiKit.pill("旧图补 2×超分: 开", UiKit.SURFACE2, Color.WHITE, () -> {
            boolean next = !autoSave.isAutoSrOnMark();
            prefs.setAutoSrOnMark(next);
            autoSave.setAutoSrOnMark(next);
            updateAutoSaveUi();
        });
        uiKit.addChip(asRow, autoSaveBtn);
        asRow.addView(autoSrBtn);
        body.addView(asRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout localSrRow = new LinearLayout(ctx);
        localSrRow.setGravity(Gravity.CENTER_VERTICAL);
        localSrRow.setPadding(0, uiKit.dp(6), 0, 0);
        localFallbackBtn = uiKit.pill("断网本地 NPU 超分: 开", UiKit.SURFACE2, Color.WHITE, () -> {
            boolean next = !autoSave.isLocalSrFallback();
            prefs.setLocalSrFallback(next);
            autoSave.setLocalSrFallback(next);
            updateAutoSaveUi();
        });
        preferLocalBtn = uiKit.pill("优先本地 0.25B-GAN: 关", UiKit.SURFACE2, UiKit.TEXT, () -> {
            boolean next = !autoSave.isPreferLocalSr();
            prefs.setPreferLocalSr(next);
            autoSave.setPreferLocalSr(next);
            updateAutoSaveUi();
        });
        uiKit.addChip(localSrRow, localFallbackBtn);
        localSrRow.addView(preferLocalBtn);
        body.addView(localSrRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        localModelTv = uiKit.tv("", 11f, UiKit.MUTED);
        localModelTv.setPadding(uiKit.dp(2), uiKit.dp(6), uiKit.dp(2), uiKit.dp(4));
        body.addView(localModelTv);

        LinearLayout extModelRow = new LinearLayout(ctx);
        extModelRow.setGravity(Gravity.CENTER_VERTICAL);
        uiKit.addChip(extModelRow, uiKit.pill("📥 导入模型包", UiKit.SURFACE2, UiKit.OK_GREEN, () -> {
            if (host != null) host.onImportModelsRequested();
        }));
        uiKit.addChip(extModelRow, uiKit.pill("🌐 下载页", UiKit.SURFACE2, UiKit.ACCENT2, () -> {
            try {
                ctx.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(LocalSrEngine.MODEL_RELEASE_URL)));
            } catch (Exception e) {
                Toast.makeText(ctx, "无法打开浏览器", Toast.LENGTH_SHORT).show();
            }
        }));
        extModelRow.addView(uiKit.pill("🗑 清理模型", UiKit.SURFACE2, 0xFFfca5a5, () -> {
            if (app.localSr.isBusy()) {
                Toast.makeText(ctx, "本地超分运行中，请稍后再清理", Toast.LENGTH_SHORT).show();
                return;
            }
            app.localSr.clearModelsAsync(() -> {
                Toast.makeText(ctx, "已清理外置 SR 模型文件", Toast.LENGTH_SHORT).show();
                updateAutoSaveUi();
            });
        }));
        body.addView(extModelRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Local NPU PowerProfile selector (Auto / Normal / Turbo / Burst)
        TextView pwh = uiKit.tv("本地 NPU 功耗档位（Auto: 近1分≤4张用 Turbo，图多自动降平衡）", 11.5f, UiKit.MUTED);
        pwh.setPadding(0, uiKit.dp(10), 0, uiKit.dp(5));
        body.addView(pwh);

        LinearLayout pwRow = new LinearLayout(ctx);
        pwRow.setGravity(Gravity.CENTER_VERTICAL);
        String[] pwLabels = new String[]{"自动", "平衡", "Turbo", "Burst"};
        powerBtns = new TextView[4];
        for (int i = 0; i < 4; i++) {
            final int mode = i;
            TextView pb = uiKit.pill(pwLabels[i], UiKit.SURFACE2, UiKit.TEXT, () -> {
                prefs.setSrPowerProfile(mode);
                if (app != null && app.localSr != null) app.localSr.setPowerProfile(mode);
                if (haptics != null) haptics.markSwitch(null, true);
                updatePowerProfileUi();
            });
            powerBtns[i] = pb;
            if (i < 3) uiKit.addChip(pwRow, pb);
            else pwRow.addView(pb);
        }
        body.addView(pwRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        powerStatusTv = uiKit.tv("", 11f, UiKit.MUTED);
        powerStatusTv.setPadding(uiKit.dp(2), uiKit.dp(4), uiKit.dp(2), uiKit.dp(2));
        body.addView(powerStatusTv);

        autoSaveInfoTv = uiKit.tv("", 11.5f, UiKit.MUTED);
        autoSaveInfoTv.setPadding(uiKit.dp(2), uiKit.dp(5), uiKit.dp(2), uiKit.dp(2));
        body.addView(autoSaveInfoTv);

        // SR Server URL (Box #5 .18 KF-SR)
        TextView srh = uiKit.tv("旧图补超分服务地址 (Box #5 .18 · KF-0.75B)", 11.5f, UiKit.MUTED);
        srh.setPadding(0, uiKit.dp(8), 0, uiKit.dp(4));
        body.addView(srh);

        LinearLayout srUrlRow = new LinearLayout(ctx);
        srUrlRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText srUrlIn = new EditText(ctx);
        srUrlIn.setText(autoSave.getSrServerUrl());
        srUrlIn.setTextColor(UiKit.TEXT);
        srUrlIn.setTextSize(13f);
        srUrlIn.setSingleLine(true);
        srUrlIn.setBackground(uiKit.rounded(UiKit.SURFACE2, 10));
        srUrlIn.setPadding(uiKit.dp(10), uiKit.dp(8), uiKit.dp(10), uiKit.dp(8));
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        srlp.rightMargin = uiKit.dp(8);
        srUrlRow.addView(srUrlIn, srlp);

        TextView srSaveBtn = uiKit.pill("保存/测速", UiKit.SURFACE2, UiKit.TEXT, () -> {
            String nu = SrClient.normUrl(srUrlIn.getText().toString());
            srUrlIn.setText(nu);
            prefs.setSrServerUrl(nu);
            autoSave.setSrServerUrl(nu);
            SrClient.checkHealthAsync(nu, (ok, msg) -> ui.post(() ->
                    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
            ));
        });
        srUrlRow.addView(srSaveBtn);
        body.addView(srUrlRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout failBtns = new LinearLayout(ctx);
        failBtns.setPadding(0, uiKit.dp(6), 0, 0);
        retryFailedBtn = uiKit.pill("↻ 一键重试失败项", 0xFF7c2d12, 0xFFfde68a, () -> host.onRetryFailedAutoSaves());
        clearFailedBtn = uiKit.pill("清空失败记录", UiKit.SURFACE2, UiKit.MUTED, () -> {
            store.clearAllAutoSaveFailed();
            host.onStatusRefreshNeeded();
        });
        uiKit.addChip(failBtns, retryFailedBtn);
        failBtns.addView(clearFailedBtn);
        body.addView(failBtns, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        autoSaveFailedListTv = uiKit.tv("", 11f, 0xFFfca5a5);
        autoSaveFailedListTv.setPadding(uiKit.dp(2), uiKit.dp(6), uiKit.dp(2), 0);
        autoSaveFailedListTv.setMaxLines(6);
        body.addView(autoSaveFailedListTv, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateAutoSaveUi();
    }

    private void buildBackgroundSection(LinearLayout body) {
        TextView bh = uiKit.tv("省电模式后台运行（下载 / 2×超分时自动挂持续通知防杀后台）", 12, UiKit.MUTED);
        bh.setPadding(0, uiKit.dp(16), 0, uiKit.dp(6));
        body.addView(bh);

        LinearLayout bgRow = new LinearLayout(ctx);
        bgRow.setGravity(Gravity.CENTER_VERTICAL);
        bgKeepAliveBtn = uiKit.pill("后台常驻同步: 关", UiKit.SURFACE2, UiKit.TEXT, () -> {
            boolean next = !app.bgKeepAlive;
            app.setBgKeepAlive(next);
            updateBgKeepAliveButton();
            Toast.makeText(ctx, next ? "已开启持续通知保活（省电模式下也可后台拉图/超分）" : "已关闭常驻保活（仅在下载/超分时挂通知）", Toast.LENGTH_SHORT).show();
        });
        TextView batteryBtn = uiKit.pill("⚡ 电池无限制", UiKit.SURFACE2, UiKit.WARN_AMBER, () -> {
            try {
                ctx.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e) {
                try {
                    Intent det = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + ctx.getPackageName()));
                    ctx.startActivity(det);
                } catch (Exception ignored) {
                    Toast.makeText(ctx, "请在系统设置中将本应用电池策略设为「无限制」", Toast.LENGTH_SHORT).show();
                }
            }
        });
        uiKit.addChip(bgRow, bgKeepAliveBtn);
        bgRow.addView(batteryBtn);
        body.addView(bgRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateBgKeepAliveButton();
    }

    private void updateBgKeepAliveButton() {
        if (bgKeepAliveBtn == null) return;
        boolean on = app != null && app.bgKeepAlive;
        bgKeepAliveBtn.setText(on ? "后台常驻同步: 开" : "后台常驻同步: 关");
        bgKeepAliveBtn.setBackground(uiKit.ripple(
                on ? uiKit.rounded(0xFF059669, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
        bgKeepAliveBtn.setTextColor(on ? Color.WHITE : UiKit.TEXT);
    }

    private void buildHapticsSection(LinearLayout body) {
        TextView hh = uiKit.tv("线性马达触感强度", 12, UiKit.MUTED);
        hh.setPadding(0, uiKit.dp(16), 0, uiKit.dp(6));
        body.addView(hh);

        LinearLayout hapRow = new LinearLayout(ctx);
        String[] hLabels = new String[]{"轻", "标准", "强"};
        hapticBtns = new TextView[3];
        for (int i = 0; i < 3; i++) {
            final int lvl = i;
            TextView hb = uiKit.pill(hLabels[i], UiKit.SURFACE2, UiKit.TEXT, () -> {
                prefs.setHapticLevel(lvl);
                if (haptics != null) {
                    haptics.setLevel(lvl);
                    haptics.markSwitch(null, true);
                }
                updateHapticButtons();
            });
            hapticBtns[i] = hb;
            uiKit.addChip(hapRow, hb);
        }
        updateHapticButtons();
        body.addView(hapRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildRemoteControlSection(LinearLayout body) {
        TextView rh = uiKit.tv("Remote 24h Worker & 偏好加权 (.16)", 12, UiKit.MUTED);
        rh.setPadding(0, uiKit.dp(18), 0, uiKit.dp(6));
        body.addView(rh);

        LinearLayout remRow = new LinearLayout(ctx);
        workerBtn = uiKit.pill("Start .16 Worker", UiKit.SURFACE2, UiKit.TEXT, () ->
                sync.toggleWorkerAsync(!host.isRemoteWorkerRunning(), () -> ui.post(host::onStatusRefreshNeeded))
        );
        prefBtn = uiKit.pill("偏好加权: 关", UiKit.SURFACE2, UiKit.TEXT, () -> {
            boolean next = !remotePrefEnabled;
            sync.setPreferenceEnabledAsync(next, (ok, en, sum) -> ui.post(() -> {
                remotePrefEnabled = en;
                updatePrefButton();
                Toast.makeText(ctx, ok ? ("偏好加权已" + (en ? "开启：" : "关闭：") + sum) : sum, Toast.LENGTH_SHORT).show();
            }));
        });
        uiKit.addChip(remRow, workerBtn);
        remRow.addView(prefBtn);
        body.addView(remRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void updateAutoSaveUi() {
        int q = store.autoSaveQueueSize();
        int fc = store.autoSaveFailedCount();
        boolean saveOn = autoSave.isAutoSaveOnMark();
        boolean srOn = autoSave.isAutoSrOnMark();

        if (autoSaveBtn != null) {
            autoSaveBtn.setText(saveOn ? "自动存图: 开" : "自动存图: 关");
            autoSaveBtn.setBackground(uiKit.ripple(
                    saveOn ? uiKit.rounded(0xFF059669, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            autoSaveBtn.setTextColor(saveOn ? Color.WHITE : UiKit.TEXT);
        }
        if (autoSrBtn != null) {
            autoSrBtn.setText(srOn ? "旧图补 2×超分: 开" : "旧图补 2×超分: 关");
            autoSrBtn.setBackground(uiKit.ripple(
                    srOn ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            autoSrBtn.setTextColor(srOn ? Color.WHITE : UiKit.TEXT);
        }
        if (localFallbackBtn != null) {
            boolean fbOn = autoSave.isLocalSrFallback();
            localFallbackBtn.setText(fbOn ? "断网本地 NPU 超分: 开" : "断网本地 NPU 超分: 关");
            localFallbackBtn.setBackground(uiKit.ripple(
                    fbOn ? uiKit.rounded(0xFF059669, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            localFallbackBtn.setTextColor(fbOn ? Color.WHITE : UiKit.TEXT);
        }
        if (preferLocalBtn != null) {
            boolean plOn = autoSave.isPreferLocalSr();
            preferLocalBtn.setText(plOn ? "优先本地 0.25B-GAN: 开" : "优先本地 0.25B-GAN: 关");
            preferLocalBtn.setBackground(uiKit.ripple(
                    plOn ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            preferLocalBtn.setTextColor(plOn ? Color.WHITE : UiKit.TEXT);
        }
        if (localModelTv != null && app != null && app.localSr != null) {
            localModelTv.setText("外置模型: " + app.localSr.getModelStatusLine());
            localModelTv.setTextColor(app.localSr.hasAllModels() ? UiKit.OK_GREEN : UiKit.WARN_ORANGE);
        }
        updatePowerProfileUi();
        if (autoSaveInfoTv != null) {
            if (q > 0 && fc > 0) autoSaveInfoTv.setText("队列 " + q + " · 失败 " + fc);
            else if (q > 0) autoSaveInfoTv.setText("队列待存 " + q + " 张");
            else if (fc > 0) autoSaveInfoTv.setText("失败待重试 " + fc + " 张");
            else autoSaveInfoTv.setText("队列空闲");
        }
        if (retryFailedBtn != null) {
            retryFailedBtn.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
            retryFailedBtn.setText("↻ 一键重试 (" + fc + ")");
        }
        if (clearFailedBtn != null) {
            clearFailedBtn.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
        }
        if (autoSaveFailedListTv != null && isVisible()) {
            if (fc == 0) {
                autoSaveFailedListTv.setVisibility(View.GONE);
            } else {
                Map<String, String> failed = store.snapshotAutoSaveFailed();
                StringBuilder sb = new StringBuilder();
                int shown = 0;
                for (Map.Entry<String, String> e : failed.entrySet()) {
                    if (shown >= 6) {
                        sb.append("\n… 还有 ").append(failed.size() - shown).append(" 条");
                        break;
                    }
                    if (shown > 0) sb.append("\n");
                    FeedItem it = store.getById(e.getKey());
                    String label = it != null ? ("#" + it.seq) : e.getKey();
                    sb.append("• ").append(label).append(" · ").append(e.getValue());
                    shown++;
                }
                autoSaveFailedListTv.setText(sb.toString());
                autoSaveFailedListTv.setVisibility(View.VISIBLE);
            }
        }
    }

    private void updatePowerProfileUi() {
        if (powerBtns == null || app == null || app.localSr == null) return;
        int cur = app.localSr.getPowerProfile();
        for (int i = 0; i < powerBtns.length; i++) {
            boolean on = (i == cur);
            int bgColor = (i == LocalSrEngine.POWER_NORMAL) ? 0xFF059669
                    : (i == LocalSrEngine.POWER_BURST) ? 0xFFb45309 : UiKit.ACCENT;
            powerBtns[i].setBackground(uiKit.ripple(
                    on ? (i == LocalSrEngine.POWER_AUTO
                            ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2)
                            : uiKit.rounded(bgColor, 20))
                       : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            powerBtns[i].setTextColor(on ? Color.WHITE : UiKit.TEXT);
        }
        if (powerStatusTv != null) {
            powerStatusTv.setText(app.localSr.getPowerDetailLine());
            int eff = app.localSr.peekEffectiveCorner();
            powerStatusTv.setTextColor(eff == 0 ? UiKit.OK_GREEN : (eff == 2 ? UiKit.WARN_AMBER : UiKit.MUTED));
        }
    }

    private void updateHapticButtons() {
        if (hapticBtns == null || haptics == null) return;
        int cur = haptics.getLevel();
        for (int i = 0; i < hapticBtns.length; i++) {
            boolean on = (i == cur);
            hapticBtns[i].setBackground(uiKit.ripple(
                    on ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            hapticBtns[i].setTextColor(on ? Color.WHITE : UiKit.TEXT);
        }
    }

    private void updatePrefButton() {
        if (prefBtn == null) return;
        prefBtn.setText(remotePrefEnabled ? "偏好加权: 开" : "偏好加权: 关");
        prefBtn.setBackground(uiKit.ripple(
                remotePrefEnabled ? uiKit.rounded(0xFF059669, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
        prefBtn.setTextColor(remotePrefEnabled ? Color.WHITE : UiKit.TEXT);
    }
}
