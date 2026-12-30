package com.hyarto.animit.remote;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

/**
 * Process-wide Application singleton owning long-lived background workers
 * (FeedStore, SyncManager, HqFetcher, AutoSaveManager) so downloads and 2x SR
 * continue uninterrupted in BackgroundWorkService even when MainActivity is
 * backgrounded or destroyed under Battery Saver.
 */
public final class AnimitApp extends Application implements SyncManager.Listener, AutoSaveManager.Listener {
    interface UiListener {
        void onStateChanged();
        void onDataUpdated();
        void onBatchToast(boolean exporting, String toastMsg);
    }

    final Handler ui = new Handler(Looper.getMainLooper());
    AppPrefs prefs;
    FeedStore store;
    SyncManager sync;
    HqFetcher hqFetcher;
    LocalSrEngine localSr;
    AutoSaveManager autoSave;
    StoryStore storyStore;
    WishlistStore wishlistStore;

    volatile boolean remoteOnline = false;
    volatile boolean remoteSyncing = false;
    volatile boolean remoteWorkerRunning = false;
    volatile String remoteTaskName = "";
    volatile String syncMsg = null;
    volatile String autoSaveMsg = null;
    volatile String autoSaveDoneMsg = null;
    volatile String batchExportMsg = null;
    volatile boolean bgKeepAlive = false;

    private volatile UiListener uiListener;
    private volatile AutoSaveManager.ActiveViewerProvider activeViewerProvider;

    private final Runnable clearDoneStatusTick = () -> {
        autoSaveDoneMsg = null;
        notifyUiState();
    };

    @Override public void onCreate() {
        super.onCreate();
        prefs = new AppPrefs(this);
        bgKeepAlive = prefs.isBgKeepAlive();
        store = new FeedStore(this);
        sync = new SyncManager(this, store, prefs.getServerUrl(), this);
        hqFetcher = new HqFetcher(store);
        localSr = new LocalSrEngine(this, ui);
        localSr.setPowerProfile(prefs.getSrPowerProfile());
        localSr.addListener(() -> {
            BackgroundWorkService.syncState(AnimitApp.this);
            notifyUiState();
        });
        autoSave = new AutoSaveManager(
                this, store, hqFetcher, sync, localSr, ui,
                () -> {
                    AutoSaveManager.ActiveViewerProvider p = activeViewerProvider;
                    return p != null ? p.getActiveViewerItemId() : null;
                },
                this,
                prefs.isAutoSaveOnMark(), prefs.isAutoSrOnMark(),
                prefs.isLocalSrFallback(), prefs.isPreferLocalSr(),
                prefs.getSrServerUrl()
        );
        localSr.setExternalBacklogSupplier(() -> autoSave != null ? autoSave.getSrQueueBacklog() : 0);
        storyStore = new StoryStore(this, prefs, ui);
        storyStore.addListener(() -> {
            BackgroundWorkService.syncState(AnimitApp.this);
            notifyUiState();
        });
        storyStore.refreshEpisodes();
        wishlistStore = new WishlistStore(this, prefs, ui);
        wishlistStore.syncAsync(true);
        sync.registerWifiCallback();
        registerActivityLifecycleCallbacks(new ForegroundTracker());
    }

    // --------------------------------------------------------- Foreground sync
    static final long FOREGROUND_POLL_MS = 30_000L;
    private int startedActivities = 0;

    /** Pulls new content while ANY of our screens is visible, not just MainActivity. */
    private final Runnable foregroundTick = new Runnable() {
        @Override public void run() {
            pullNow();
            ui.postDelayed(this, FOREGROUND_POLL_MS);
        }
    };

    void pullNow() {
        sync.syncNow(false);
        if (storyStore != null) storyStore.refreshEpisodes();
        if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) {
            autoSave.triggerQueue(false);
        }
    }

    private final class ForegroundTracker implements ActivityLifecycleCallbacks {
        @Override public void onActivityStarted(Activity a) {
            if (startedActivities++ == 0) {
                ui.removeCallbacks(foregroundTick);
                ui.post(foregroundTick);
            }
        }

        @Override public void onActivityStopped(Activity a) {
            if (--startedActivities <= 0) {
                startedActivities = 0;
                ui.removeCallbacks(foregroundTick);
            }
        }

        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivityResumed(Activity a) {}
        @Override public void onActivityPaused(Activity a) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
        @Override public void onActivityDestroyed(Activity a) {}
    }

    void setUiListener(UiListener l) {
        this.uiListener = l;
    }

    void setActiveViewerProvider(AutoSaveManager.ActiveViewerProvider p) {
        this.activeViewerProvider = p;
    }

    void setBgKeepAlive(boolean enabled) {
        this.bgKeepAlive = enabled;
        prefs.setBgKeepAlive(enabled);
        BackgroundWorkService.syncState(this);
        notifyUiState();
    }

    void onStoppedFromNotification() {
        if (bgKeepAlive) {
            bgKeepAlive = false;
            prefs.setBgKeepAlive(false);
        }
        ui.post(this::notifyUiState);
    }

    boolean isWorkingNow() {
        return remoteSyncing
                || (autoSave != null && autoSave.isWorking())
                || (localSr != null && localSr.isBusy())
                || (storyStore != null && storyStore.getDownloadingCount() > 0);
    }

    boolean hasActiveForegroundWork() {
        return isWorkingNow() || bgKeepAlive;
    }

    String buildForegroundSummary() {
        StringBuilder sb = new StringBuilder();
        if (batchExportMsg != null) {
            sb.append(batchExportMsg);
        } else if (syncMsg != null) {
            sb.append(syncMsg);
        }
        if (autoSaveMsg != null) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(autoSaveMsg);
        } else if (localSr != null && localSr.getActiveProgress() != null) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(localSr.getActiveProgress());
        }
        if (storyStore != null && storyStore.getDownloadingCount() > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("自动离线下载 ").append(storyStore.getDownloadingCount()).append(" 集剧集");
        }
        if (sb.length() == 0) {
            if (bgKeepAlive) {
                int q = store != null ? store.autoSaveQueueSize() : 0;
                int fc = store != null ? store.autoSaveFailedCount() : 0;
                if (q > 0) sb.append("待处理存图队列 ").append(q).append(" 张");
                else if (fc > 0) sb.append("后台守护中 · 待重试 ").append(fc).append(" 张");
                else sb.append("后台保活中 · 每分钟自动同步新图");
            } else {
                sb.append("正在完成后台任务…");
            }
        }
        return sb.toString();
    }

    // --------------------------------------------------------- SyncManager.Listener
    @Override public void onState(boolean online, boolean syncing, String message) {
        if (hqFetcher != null) hqFetcher.setLanOnlineHint(online);
        if (online && wishlistStore != null && wishlistStore.getPendingCount() > 0) {
            wishlistStore.syncAsync(false);
        }
        ui.post(() -> {
            remoteOnline = online;
            remoteSyncing = syncing;
            syncMsg = message;
            BackgroundWorkService.syncState(AnimitApp.this);
            notifyUiState();
        });
    }

    @Override public void onDataUpdated() {
        ui.post(() -> {
            UiListener l = uiListener;
            if (l != null) l.onDataUpdated();
            if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) {
                autoSave.triggerQueue(false);
            }
        });
    }

    @Override public void onPingInfo(JSONObject ping) {
        ui.post(() -> {
            if (ping != null) {
                remoteWorkerRunning = ping.optBoolean("running", false);
                remoteTaskName = ping.optString("active_task", "");
            }
            notifyUiState();
        });
    }

    // --------------------------------------------------------- AutoSaveManager.Listener
    @Override public void onProgress(String msg) {
        ui.removeCallbacks(clearDoneStatusTick);
        autoSaveDoneMsg = null;
        autoSaveMsg = msg;
        BackgroundWorkService.syncState(this);
        notifyUiState();
    }

    @Override public void onFinished(String doneMsg) {
        autoSaveMsg = null;
        if (doneMsg != null) {
            autoSaveDoneMsg = doneMsg;
            ui.removeCallbacks(clearDoneStatusTick);
            ui.postDelayed(clearDoneStatusTick, 4500);
        }
        BackgroundWorkService.syncState(this);
        notifyUiState();
    }

    @Override public void onBatchExportState(boolean exporting, String statusMsg, String toastMsg) {
        batchExportMsg = statusMsg;
        BackgroundWorkService.syncState(this);
        notifyUiState();
        UiListener l = uiListener;
        if (l != null) l.onBatchToast(exporting, toastMsg);
    }

    private void notifyUiState() {
        UiListener l = uiListener;
        if (l != null) l.onStateChanged();
    }
}
