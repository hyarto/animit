package com.hyarto.animit.remote;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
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
 * Bottom-nav settings page: status overview followed by grouped cards.
 * Keeps heavy file operations (e.g. clearUnmarkedCache) off the UI thread.
 */
final class SettingsPage extends Page implements StoryStore.Listener {
    interface Host {
        void onDataChanged();
        void onStatusRefreshNeeded();
        void onRetryFailedAutoSaves();
        void onImportModelsRequested();
    }

    private static final int MAX_CONTENT_DP = 640; // unfolded foldables / tablets

    private final AppPrefs prefs;
    private final FeedStore store;
    private final SyncManager sync;
    private final AutoSaveManager autoSave;
    private final ExecutorService bgExec;
    private final Host host;
    private final SettingsKit kit;

    private PulseDot dot;
    private TextView connTitle, connSub, cacheValue, statCached, statUnseen, statMarked;
    private GradientBar cacheBar;
    private EditText urlIn, srUrlIn, hfUrlIn;
    private SettingsKit.Row workerRow, prefRow, hfRepoRow, hfStatusRow, autoSaveRow, autoSrRow, fallbackRow, preferLocalRow,
            modelRow, keepAliveRow;
    private SettingsKit.Segments storySourceSeg, hfAutoPullSeg, powerSeg, hapticSeg;
    private TextView powerStatus, failedList;
    private LinearLayout failedBlock;
    private boolean remotePrefEnabled = false;
    private boolean clearingCache = false;

    SettingsPage(Activity act, UiKit uiKit, Haptics haptics, ExecutorService bgExec, Host host) {
        super(act, uiKit, haptics);
        this.prefs = app.prefs;
        this.store = app.store;
        this.sync = app.sync;
        this.autoSave = app.autoSave;
        this.bgExec = bgExec;
        this.host = host;
        this.kit = new SettingsKit(act, uiKit, haptics);
    }

    @Override protected View build() {
        ScrollView scroll = new ScrollView(act);
        scroll.setBackgroundColor(UiKit.BG);
        scroll.setClipToPadding(false);
        LinearLayout body = new LinearLayout(act) {
            @Override protected void onMeasure(int w, int h) {
                int max = uiKit.dp(MAX_CONTENT_DP);
                if (MeasureSpec.getSize(w) > max) {
                    w = MeasureSpec.makeMeasureSpec(max, MeasureSpec.EXACTLY);
                }
                super.onMeasure(w, h);
            }
        };
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(uiKit.dp(14), uiKit.dp(14), uiKit.dp(14), uiKit.dp(28));

        TextView title = uiKit.title("设置");
        title.setPadding(0, 0, 0, uiKit.dp(12));
        body.addView(title);

        buildOverview(body);
        buildSync(body);
        buildStoryRemote(body);
        buildAutoSave(body);
        buildLocalSr(body);
        buildBackground(body);
        buildHaptics(body);
        buildStorage(body);
        buildFooter(body);

        scroll.addView(body, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        return scroll;
    }

    @Override void onShow() {
        if (!urlIn.hasFocus()) urlIn.setText(sync.getServerUrl());
        if (!srUrlIn.hasFocus()) srUrlIn.setText(autoSave.getSrServerUrl());
        if (hfUrlIn != null && !hfUrlIn.hasFocus()) hfUrlIn.setText(prefs.getHfEndpoint());
        if (app.storyStore != null) app.storyStore.addListener(this);
        refresh();
        sync.fetchPreferenceAsync((ok, en, sum) -> ui.post(() -> {
            if (ok) remotePrefEnabled = en;
            prefRow.checked(remotePrefEnabled);
            prefRow.sub(sum);
        }));
    }

    @Override void onHide() {
        if (app.storyStore != null) app.storyStore.removeListener(this);
    }

    @Override public void onStoryStoreChanged() {
        refresh();
    }

    // --------------------------------------------------------- Sections
    private void buildOverview(LinearLayout body) {
        LinearLayout card = kit.card();
        card.setPadding(uiKit.dp(16), uiKit.dp(15), uiKit.dp(16), uiKit.dp(16));

        LinearLayout conn = new LinearLayout(act);
        conn.setGravity(Gravity.CENTER_VERTICAL);
        dot = new PulseDot(act);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(uiKit.dp(11), uiKit.dp(11));
        dlp.rightMargin = uiKit.dp(10);
        conn.addView(dot, dlp);
        connTitle = uiKit.tv("", 16f, UiKit.TEXT);
        connTitle.setTypeface(Typeface.DEFAULT_BOLD);
        conn.addView(connTitle);
        card.addView(conn);
        connSub = uiKit.tv("", 12f, UiKit.MUTED);
        connSub.setPadding(uiKit.dp(21), uiKit.dp(2), 0, uiKit.dp(14));
        connSub.setSingleLine(true);
        card.addView(connSub);

        LinearLayout stats = new LinearLayout(act);
        statCached = stat(stats, "已缓存");
        statUnseen = stat(stats, "未看");
        statMarked = stat(stats, "收藏");
        card.addView(stats);

        cacheBar = new GradientBar(act);
        cacheBar.disableShine();
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(6));
        blp.topMargin = uiKit.dp(14);
        blp.bottomMargin = uiKit.dp(7);
        card.addView(cacheBar, blp);
        cacheValue = uiKit.tv("", 12f, UiKit.MUTED);
        card.addView(cacheValue);
        body.addView(card);
    }

    private TextView stat(LinearLayout parent, String label) {
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView value = uiKit.tv("0", 22f, UiKit.TEXT);
        value.setTypeface(Typeface.DEFAULT_BOLD);
        col.addView(value);
        col.addView(uiKit.tv(label, 11.5f, UiKit.MUTED));
        parent.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        return value;
    }

    private void buildSync(LinearLayout body) {
        LinearLayout card = kit.section(body, "同步与服务器");
        urlIn = kit.urlField(kit.block(card), "Feed 服务器 (Box .16)", sync.getServerUrl(), "保存并同步", () -> {
            String nu = SyncManager.normUrl(urlIn.getText().toString());
            urlIn.setText(nu);
            prefs.setServerUrl(nu);
            sync.setServerUrl(nu);
            sync.syncNow(true);
            toast("正在从 " + nu + " 同步");
        });
        kit.action(card, Icons.SERVER, "打开 Web Studio", "在浏览器中管理出图服务",
                () -> browse(sync.getServerUrl() + "/"));
        workerRow = kit.toggle(card, Icons.CHIP, "24h 出图 Worker", "", () ->
                sync.toggleWorkerAsync(!app.remoteWorkerRunning, () -> ui.post(host::onStatusRefreshNeeded)));
        prefRow = kit.toggle(card, Icons.HEART, "偏好加权", "按收藏调整出图偏好", () ->
                sync.setPreferenceEnabledAsync(!remotePrefEnabled, (ok, en, sum) -> ui.post(() -> {
                    remotePrefEnabled = en;
                    prefRow.checked(en);
                    prefRow.sub(sum);
                    if (!ok) toast(sum);
                })));
    }

    private void buildStoryRemote(LinearLayout body) {
        LinearLayout card = kit.section(body, "Lyra 沙龙远程源 (HuggingFace)");
        LinearLayout modeBlock = kit.block(card);
        TextView ml = uiKit.tv("沙龙来源策略（自动模式在局域网离线时无缝切 HF 公开源）", 12f, UiKit.MUTED);
        ml.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        modeBlock.addView(ml);
        storySourceSeg = kit.segments(modeBlock, new String[]{"自动", "仅局域网", "HF 远程"}, mode -> {
            prefs.setStorySourceMode(mode);
            storySourceSeg.select(mode);
            if (app.storyStore != null) app.storyStore.refreshEpisodes();
            refresh();
        });

        hfUrlIn = kit.urlField(kit.block(card), "HF 源地址（自动在官方与 hf-mirror 间备援）",
                prefs.getHfEndpoint(), "保存并同步", () -> {
                    String nu = AppPrefs.normHfEndpoint(hfUrlIn.getText().toString());
                    hfUrlIn.setText(nu);
                    prefs.setHfEndpoint(nu);
                    if (app.storyStore != null) app.storyStore.resetHfCursorAndRefresh();
                    toast("正在从 " + nu + " 同步沙龙目录");
                });

        hfRepoRow = kit.action(card, Icons.GLOBE, "公开数据集仓库", prefs.getHfRepoId(), this::editHfRepo);

        LinearLayout pullBlock = kit.block(card);
        TextView pl = uiKit.tv("HF 远程自动预拉上限（跳过无损原图，单集仅约 3-5 MB）", 12f, UiKit.MUTED);
        pl.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        pullBlock.addView(pl);
        hfAutoPullSeg = kit.segments(pullBlock, new String[]{"手动", "最新 3 集", "最新 10 集", "全部"}, idx -> {
            prefs.setHfAutoPullIndex(idx);
            hfAutoPullSeg.select(idx);
            if (app.storyStore != null) app.storyStore.enqueueAutoDownloads();
            refresh();
        });

        hfStatusRow = kit.action(card, Icons.THEATER, "书架状态与增量游标", "", () -> {
            if (app.storyStore != null) {
                app.storyStore.resetHfCursorAndRefresh();
                toast("已重置 ETag 游标并强制刷新沙龙目录");
            }
        });
    }

    private void editHfRepo() {
        EditText input = new EditText(act);
        input.setText(prefs.getHfRepoId());
        input.setSingleLine(true);
        input.setSelection(input.getText().length());
        int pad = uiKit.dp(16);
        FrameLayout wrap = new FrameLayout(act);
        wrap.setPadding(pad, uiKit.dp(8), pad, 0);
        wrap.addView(input);
        new AlertDialog.Builder(act)
                .setTitle("HuggingFace 沙龙仓库")
                .setMessage("填写 owner/repo（默认公开只读，免 Token）")
                .setView(wrap)
                .setPositiveButton("保存", (d, w) -> {
                    String val = input.getText().toString().trim();
                    prefs.setHfRepoId(val);
                    if (app.storyStore != null) app.storyStore.resetHfCursorAndRefresh();
                    refresh();
                    toast("已切换仓库：" + prefs.getHfRepoId());
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void buildAutoSave(LinearLayout body) {
        LinearLayout card = kit.section(body, "收藏自动存图");
        autoSaveRow = kit.toggle(card, Icons.DOWNLOAD, "收藏时自动存原图", "", () -> {
            boolean next = !autoSave.isAutoSaveOnMark();
            prefs.setAutoSaveOnMark(next);
            autoSave.setAutoSaveOnMark(next);
            refresh();
        });
        autoSrRow = kit.toggle(card, Icons.SPARK, "旧图补 2× 超分", "服务端已超分的新图直接存无损 PNG", () -> {
            boolean next = !autoSave.isAutoSrOnMark();
            prefs.setAutoSrOnMark(next);
            autoSave.setAutoSrOnMark(next);
            refresh();
        });
        srUrlIn = kit.urlField(kit.block(card), "超分服务 (Box .18 · KF-0.75B)", autoSave.getSrServerUrl(),
                "保存/测速", () -> {
                    String nu = SrClient.normUrl(srUrlIn.getText().toString());
                    srUrlIn.setText(nu);
                    prefs.setSrServerUrl(nu);
                    autoSave.setSrServerUrl(nu);
                    SrClient.checkHealthAsync(nu, (ok, msg) -> ui.post(() -> toast(msg)));
                });

        failedBlock = kit.block(card);
        failedList = uiKit.tv("", 12f, UiKit.WARN_AMBER);
        failedList.setMaxLines(8);
        failedBlock.addView(failedList);
        LinearLayout btns = new LinearLayout(act);
        btns.setPadding(0, uiKit.dp(10), 0, 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, uiKit.dp(40), 1);
        lp.rightMargin = uiKit.dp(8);
        btns.addView(kit.button("重试失败项", true, host::onRetryFailedAutoSaves), lp);
        btns.addView(kit.button("清空记录", false, () -> {
            store.clearAllAutoSaveFailed();
            host.onStatusRefreshNeeded();
        }), new LinearLayout.LayoutParams(0, uiKit.dp(40), 1));
        failedBlock.addView(btns);
    }

    private void buildLocalSr(LinearLayout body) {
        LinearLayout card = kit.section(body, "本地 NPU 超分");
        fallbackRow = kit.toggle(card, Icons.CHIP, "断网时用本地 NPU", "超分服务不可达时自动接管", () -> {
            boolean next = !autoSave.isLocalSrFallback();
            prefs.setLocalSrFallback(next);
            autoSave.setLocalSrFallback(next);
            refresh();
        });
        preferLocalRow = kit.toggle(card, Icons.SPARK, "优先本地 0.25B-GAN", "即使服务在线也在手机上超分", () -> {
            boolean next = !autoSave.isPreferLocalSr();
            prefs.setPreferLocalSr(next);
            autoSave.setPreferLocalSr(next);
            refresh();
        });

        LinearLayout power = kit.block(card);
        TextView pl = uiKit.tv("NPU 功耗档位", 12f, UiKit.MUTED);
        pl.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        power.addView(pl);
        powerSeg = kit.segments(power, new String[]{"自动", "平衡", "Turbo", "Burst"}, mode -> {
            prefs.setSrPowerProfile(mode);
            app.localSr.setPowerProfile(mode);
            refresh();
        });
        powerStatus = uiKit.tv("", 11.5f, UiKit.MUTED);
        powerStatus.setPadding(uiKit.dp(2), uiKit.dp(8), uiKit.dp(2), 0);
        power.addView(powerStatus);

        modelRow = kit.action(card, Icons.DOWNLOAD, "导入模型包", "", host::onImportModelsRequested);
        kit.action(card, Icons.SERVER, "下载模型包", "打开发布页",
                () -> browse(LocalSrEngine.MODEL_RELEASE_URL));
        kit.danger(card, Icons.STORAGE, "清理模型文件", "删除已导入的外置模型", () -> {
            if (app.localSr.isBusy()) {
                toast("本地超分运行中，请稍后再清理");
                return;
            }
            confirm("清理模型文件？", "之后需要重新导入模型包才能本地超分。", () ->
                    app.localSr.clearModelsAsync(() -> {
                        toast("已清理外置 SR 模型文件");
                        refresh();
                    }));
        });
    }

    private void buildBackground(LinearLayout body) {
        LinearLayout card = kit.section(body, "后台与电池");
        keepAliveRow = kit.toggle(card, Icons.SERVER, "后台常驻同步", "持续通知保活，省电模式下也能拉图", () -> {
            app.setBgKeepAlive(!app.bgKeepAlive);
            refresh();
        });
        kit.action(card, Icons.BATTERY, "电池无限制", "避免系统杀掉后台下载", this::openBatterySettings);
    }

    private void buildHaptics(LinearLayout body) {
        LinearLayout card = kit.section(body, "触感");
        LinearLayout block = kit.block(card);
        hapticSeg = kit.segments(block, new String[]{"轻", "标准", "强"}, level -> {
            prefs.setHapticLevel(level);
            haptics.setLevel(level);
            hapticSeg.select(level);
        });
    }

    private void buildStorage(LinearLayout body) {
        LinearLayout card = kit.section(body, "存储与记录");
        kit.action(card, Icons.FEED, "重置已看记录", "让看过的图重新出现在图流", () -> {
            store.clearSeen();
            host.onDataChanged();
            toast("已看记录已清空");
        });
        kit.danger(card, Icons.STORAGE, "清理未收藏缓存", "收藏的图片会保留", () ->
                confirm("清理未收藏缓存？", "未收藏的本地图片会被删除。", this::clearCache));
    }

    private void buildFooter(LinearLayout body) {
        String version = "";
        try {
            version = " " + act.getPackageManager().getPackageInfo(act.getPackageName(), 0).versionName;
        } catch (Exception ignored) {
        }
        TextView t = uiKit.tv("Animit Remote" + version, 11.5f, UiKit.MUTED);
        t.setGravity(Gravity.CENTER);
        t.setPadding(0, uiKit.dp(24), 0, 0);
        body.addView(t);
    }

    // --------------------------------------------------------- State
    /** Cheap no-op while hidden; MainActivity calls this on every status change. */
    void refresh() {
        if (!isShown()) return;
        boolean online = app.remoteOnline;
        dot.set(app.remoteSyncing ? UiKit.WARN_AMBER : online ? UiKit.OK_GREEN : UiKit.ERR_RED,
                app.remoteSyncing, 850);
        connTitle.setText(app.remoteSyncing ? "同步中" : online ? "已连接" : "离线");
        connSub.setText(app.syncMsg != null ? app.syncMsg : sync.getServerUrl());

        long bytes = store.localBytes();
        statCached.setText(String.valueOf(store.localCount()));
        statUnseen.setText(String.valueOf(store.unseenLocalCount()));
        statMarked.setText(String.valueOf(store.markedCount()));
        cacheBar.setProgress(Math.min(1f, bytes / (float) FeedStore.MAX_CACHE_BYTES));
        cacheValue.setText("WebP 缓存 " + size(bytes) + " / " + size(FeedStore.MAX_CACHE_BYTES)
                + " · 已看 " + store.seenCount());

        workerRow.checked(app.remoteWorkerRunning);
        workerRow.sub(!online ? "未连接" : !app.remoteWorkerRunning ? "已停止"
                : app.remoteTaskName.isEmpty() ? "运行中" : "运行中 · " + app.remoteTaskName);
        prefRow.checked(remotePrefEnabled);

        int queued = store.autoSaveQueueSize();
        int failed = store.autoSaveFailedCount();
        autoSaveRow.checked(autoSave.isAutoSaveOnMark());
        autoSaveRow.sub(queued > 0 ? "队列待存 " + queued + " 张" : "保存到 Pictures/AnimitRemote");
        autoSrRow.checked(autoSave.isAutoSrOnMark());
        fallbackRow.checked(autoSave.isLocalSrFallback());
        preferLocalRow.checked(autoSave.isPreferLocalSr());
        keepAliveRow.checked(app.bgKeepAlive);
        hapticSeg.select(haptics.getLevel());
        if (storySourceSeg != null) storySourceSeg.select(prefs.getStorySourceMode());
        if (hfAutoPullSeg != null) hfAutoPullSeg.select(prefs.getHfAutoPullIndex());
        if (hfRepoRow != null) hfRepoRow.sub(prefs.getHfRepoId());
        if (hfStatusRow != null && app.storyStore != null) {
            hfStatusRow.sub(app.storyStore.getStatusSummaryLine());
            hfStatusRow.sub.setTextColor(app.storyStore.isOfflineMode() ? UiKit.MUTED : UiKit.OK_GREEN);
        }

        modelRow.sub(app.localSr.getModelStatusLine());
        modelRow.sub.setTextColor(app.localSr.hasAllModels() ? UiKit.OK_GREEN : UiKit.WARN_AMBER);
        powerSeg.select(app.localSr.getPowerProfile());
        powerStatus.setText(app.localSr.getPowerDetailLine());

        // the divider above the block hides with it
        LinearLayout parent = (LinearLayout) failedBlock.getParent();
        int visibility = failed > 0 ? View.VISIBLE : View.GONE;
        failedBlock.setVisibility(visibility);
        parent.getChildAt(parent.indexOfChild(failedBlock) - 1).setVisibility(visibility);
        if (failed > 0) failedList.setText(describeFailures(failed));
    }

    private String describeFailures(int total) {
        StringBuilder sb = new StringBuilder("存图失败 ").append(total).append(" 张");
        int shown = 0;
        for (Map.Entry<String, String> e : store.snapshotAutoSaveFailed().entrySet()) {
            if (shown++ >= 6) {
                sb.append("\n… 还有 ").append(total - 6).append(" 条");
                break;
            }
            FeedItem it = store.getById(e.getKey());
            sb.append("\n• ").append(it != null ? "#" + it.seq : e.getKey()).append(" · ").append(e.getValue());
        }
        return sb.toString();
    }

    private static String size(long bytes) {
        long mb = bytes / (1024L * 1024L);
        return mb >= 1024 ? String.format(java.util.Locale.US, "%.1f GB", mb / 1024f) : mb + " MB";
    }

    // --------------------------------------------------------- Actions
    private void clearCache() {
        if (clearingCache) return;
        clearingCache = true;
        toast("正在后台清理未收藏缓存…");
        bgExec.execute(() -> {
            int removed = store.clearUnmarkedCache();
            ui.post(() -> {
                clearingCache = false;
                toast("已清理 " + removed + " 张缓存图片");
                host.onDataChanged();
            });
        });
    }

    private void openBatterySettings() {
        try {
            act.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (Exception e) {
            try {
                act.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + act.getPackageName())));
            } catch (Exception ignored) {
                toast("请在系统设置中将本应用电池策略设为「无限制」");
            }
        }
    }

    private void browse(String url) {
        try {
            act.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (Exception e) {
            toast("无法打开浏览器");
        }
    }

    private void confirm(String title, String message, Runnable yes) {
        new AlertDialog.Builder(act)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton("清理", (d, w) -> yes.run())
                .setNegativeButton("取消", null)
                .show();
    }

    private void toast(String text) {
        Toast.makeText(act, text, Toast.LENGTH_SHORT).show();
    }
}
