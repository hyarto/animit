package com.hyarto.animit.remote;

import android.content.Context;
import android.os.Handler;

import java.io.File;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Background Gallery export & Auto-Save HQ/2x-SR queue manager.
 * Guarantees all file/network/MediaStore I/O stays off the UI thread,
 * never loses concurrent retry triggers, and skips double-SR for native server-SR'd images.
 */
final class AutoSaveManager {
    interface Listener {
        void onProgress(String msg);
        void onFinished(String doneMsg);
        void onBatchExportState(boolean exporting, String statusMsg, String toastMsg);
    }

    interface ActiveViewerProvider {
        String getActiveViewerItemId();
    }

    interface SingleSaveCallback {
        void onDone(String savedKind);
    }

    private final Context appCtx;
    private final FeedStore store;
    private final HqFetcher hqFetcher;
    private final SyncManager sync;
    private final LocalSrEngine localSr;
    private final Handler ui;
    private final Listener listener;
    private final ActiveViewerProvider activeViewer;

    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();
    private final ExecutorService manualSaveExec = Executors.newSingleThreadExecutor();
    private final AtomicBoolean queueRunning = new AtomicBoolean(false);
    private final AtomicBoolean retryPending = new AtomicBoolean(false);
    private final AtomicBoolean batchExporting = new AtomicBoolean(false);
    private final java.util.concurrent.atomic.AtomicInteger manualSaving = new java.util.concurrent.atomic.AtomicInteger(0);

    private volatile boolean autoSaveOnMark;
    private volatile boolean autoSrOnMark;
    private volatile boolean localSrFallback;
    private volatile boolean preferLocalSr;
    private volatile String srServerUrl;

    AutoSaveManager(Context ctx, FeedStore store, HqFetcher hqFetcher, SyncManager sync,
                    LocalSrEngine localSr, Handler ui, ActiveViewerProvider activeViewer, Listener listener,
                    boolean autoSaveOnMark, boolean autoSrOnMark, boolean localSrFallback,
                    boolean preferLocalSr, String srServerUrl) {
        this.appCtx = ctx.getApplicationContext();
        this.store = store;
        this.hqFetcher = hqFetcher;
        this.sync = sync;
        this.localSr = localSr;
        this.ui = ui;
        this.activeViewer = activeViewer;
        this.listener = listener;
        this.autoSaveOnMark = autoSaveOnMark;
        this.autoSrOnMark = autoSrOnMark;
        this.localSrFallback = localSrFallback;
        this.preferLocalSr = preferLocalSr;
        this.srServerUrl = SrClient.normUrl(srServerUrl);
    }

    boolean isAutoSaveOnMark() { return autoSaveOnMark; }
    boolean isAutoSrOnMark() { return autoSrOnMark; }
    boolean isLocalSrFallback() { return localSrFallback; }
    boolean isPreferLocalSr() { return preferLocalSr; }
    String getSrServerUrl() { return srServerUrl; }
    boolean isBatchExporting() { return batchExporting.get(); }
    boolean isWorking() { return queueRunning.get() || batchExporting.get() || manualSaving.get() > 0; }

    void setAutoSaveOnMark(boolean enabled) {
        this.autoSaveOnMark = enabled;
        if (enabled && store.autoSaveQueueSize() > 0) {
            triggerQueue(false);
        }
    }

    void setAutoSrOnMark(boolean enabled) {
        this.autoSrOnMark = enabled;
    }

    void setLocalSrFallback(boolean enabled) {
        this.localSrFallback = enabled;
    }

    void setPreferLocalSr(boolean enabled) {
        this.preferLocalSr = enabled;
    }

    void setSrServerUrl(String url) {
        this.srServerUrl = SrClient.normUrl(url);
    }

    /** Async single-item save for Viewer "Save" button (never blocks UI thread). */
    void saveSingleAsync(FeedItem item, SingleSaveCallback cb) {
        if (item == null) return;
        manualSaving.incrementAndGet();
        manualSaveExec.execute(() -> {
            try {
                String kind = FeedStore.saveToGallery(appCtx, store, item);
                if (cb != null) ui.post(() -> cb.onDone(kind));
            } finally {
                manualSaving.decrementAndGet();
            }
        });
    }

    void triggerQueue(boolean allowRetryWhenOff) {
        if (allowRetryWhenOff) {
            retryPending.set(true);
        } else if (!autoSaveOnMark) {
            return;
        }
        if (!queueRunning.compareAndSet(false, true)) return;

        ioExec.execute(() -> {
            int savedSr = 0;
            int savedHq = 0;
            int savedFallback = 0;
            int failedCount = 0;
            try {
                while (true) {
                    boolean forceRun = retryPending.getAndSet(false);
                    if (!autoSaveOnMark && !forceRun) break;
                    List<String> snap = store.snapshotAutoSaveQueue();
                    if (snap.isEmpty()) break;
                    boolean madeProgress = false;

                    for (int i = 0; i < snap.size() && (autoSaveOnMark || forceRun); i++) {
                        String id = snap.get(i);
                        FeedItem it = store.getById(id);
                        if (it == null || !it.marked) {
                            store.removeFromAutoSaveQueue(id);
                            store.clearAutoSaveFailed(id);
                            madeProgress = true;
                            continue;
                        }
                        boolean isRetryItem = store.snapshotAutoSaveFailed().containsKey(id);
                        if (!isRetryItem && store.isExported(id)) {
                            store.removeFromAutoSaveQueue(id);
                            madeProgress = true;
                            continue;
                        }

                        int remaining = store.autoSaveQueueSize();
                        postProgress("后台存原图 (队列 " + remaining + ")…");

                        // Wait briefly if active viewer is already fetching this exact item's HQ
                        if (activeViewer != null && id.equals(activeViewer.getActiveViewerItemId()) && !store.hasHqFile(it)) {
                            for (int w = 0; w < 6 && !store.hasHqFile(it); w++) {
                                try { Thread.sleep(250); } catch (InterruptedException ie) { return; }
                            }
                        }

                        // 1. Fetch lossless HQ (HF Range or LAN .16 PNG)
                        boolean hadHq = store.hasHqFile(it);
                        if (!hadHq) {
                            hadHq = hqFetcher.ensureHqSync(it, sync.getServerUrl());
                        }

                        // 2. Legacy non-SR item: optionally 2x SR via Box #5 (.18), falling back automatically
                        //    to on-device Snapdragon NPU Mini-SR (0.34B-VTCM-GAN) when server is unreachable!
                        //    Skip double-SR for native server-SR'd items (+kf_sr2x or >=960x1600).
                        if (autoSrOnMark && !it.isAlreadySr()) {
                            File srcFile = hadHq ? store.hqFileFor(it) : store.fileFor(it);
                            if (srcFile != null && srcFile.isFile()) {
                                byte[] srPng = null;
                                boolean usedLocal = false;

                                if (!preferLocalSr) {
                                    postProgress("后台 2×超分 (队列 " + remaining + ")…");
                                    srPng = SrClient.upscale2xSync(srServerUrl, srcFile);
                                }
                                if (srPng == null && (preferLocalSr || localSrFallback) && localSr != null) {
                                    usedLocal = true;
                                    LocalSrEngine.UpscaleResult lr = localSr.upscaleFileSync(
                                            srcFile, 2.0f, true,
                                            p -> postProgress("本地 NPU 2×超分 (队列 " + remaining + " · " + p + ")…"));
                                    if (lr != null) srPng = lr.pngBytes;
                                }

                                if (srPng != null) {
                                    String suffix = usedLocal ? "_sr2x_local" : "_sr2x";
                                    String srSaved = FeedStore.saveBytesToGallery(
                                            appCtx, it, srPng, suffix, ".png", "image/png");
                                    if (srSaved != null) {
                                        store.markExported(it.id);
                                        store.clearAutoSaveFailed(id);
                                        store.removeFromAutoSaveQueue(id);
                                        savedSr++;
                                    } else {
                                        store.recordAutoSaveFailed(id, "超分图写入相册失败");
                                        store.removeFromAutoSaveQueue(id);
                                        failedCount++;
                                    }
                                    madeProgress = true;
                                    continue;
                                } else {
                                    if (!store.isExported(id)) {
                                        String fbKind = FeedStore.saveToGallery(appCtx, store, it);
                                        if (fbKind != null) {
                                            store.markExported(it.id);
                                            savedFallback++;
                                        }
                                    }
                                    String errHint = usedLocal && localSr != null && localSr.getLastError() != null
                                            ? ("本地/服务端超分失败: " + localSr.getLastError())
                                            : (hadHq ? "2×超分未连上(已先存原图)" : "2×超分未连上(已先存缓存)");
                                    store.recordAutoSaveFailed(id, errHint);
                                    store.removeFromAutoSaveQueue(id);
                                    failedCount++;
                                    madeProgress = true;
                                    continue;
                                }
                            } else {
                                store.recordAutoSaveFailed(id, "原图与缓存均不可用");
                                store.removeFromAutoSaveQueue(id);
                                failedCount++;
                                madeProgress = true;
                                continue;
                            }
                        }

                        // 3. Direct HQ save (server already SR'd, or auto-SR disabled)
                        if (hadHq) {
                            String savedKind = FeedStore.saveToGallery(appCtx, store, it);
                            if (savedKind != null) {
                                store.markExported(it.id);
                                store.clearAutoSaveFailed(id);
                                store.removeFromAutoSaveQueue(id);
                                savedHq++;
                            } else {
                                store.recordAutoSaveFailed(id, "相册写入失败");
                                store.removeFromAutoSaveQueue(id);
                                failedCount++;
                            }
                            madeProgress = true;
                        } else {
                            boolean alreadyExportedFallback = store.isExported(id);
                            String fbKind = alreadyExportedFallback ? "WebP" : FeedStore.saveToGallery(appCtx, store, it);
                            if (fbKind != null) {
                                store.markExported(it.id);
                                String reason = it.hasHfArchive() ? "HF 高清未拉到(已先存缓存)" : "待归档 HF(已先存缓存)";
                                store.recordAutoSaveFailed(id, reason);
                                store.removeFromAutoSaveQueue(id);
                                savedFallback++;
                                failedCount++;
                            } else {
                                store.recordAutoSaveFailed(id, "原图与缓存均不可用");
                                store.removeFromAutoSaveQueue(id);
                                failedCount++;
                            }
                            madeProgress = true;
                        }
                    }
                    if (!madeProgress && !retryPending.get()) break;
                }
            } finally {
                queueRunning.set(false);
                final String doneMsg = buildDoneMessage(savedSr, savedHq, savedFallback, failedCount);
                if (listener != null) {
                    ui.post(() -> listener.onFinished(doneMsg));
                }
                if ((autoSaveOnMark || retryPending.get()) && store.autoSaveQueueSize() > 0
                        && (savedSr + savedHq + savedFallback + failedCount) > 0) {
                    triggerQueue(retryPending.get());
                }
            }
        });
    }

    /** Batch-export all unexported Marked items on the dedicated I/O thread (never starves decodePool). */
    void startBatchExportMarked() {
        if (!batchExporting.compareAndSet(false, true)) return;
        List<FeedItem> todo = store.listUnexportedMarked();
        if (todo.isEmpty()) {
            batchExporting.set(false);
            if (listener != null) {
                ui.post(() -> listener.onBatchExportState(false, null, "所有已 Mark 图片均已导出过"));
            }
            return;
        }
        final int total = todo.size();
        if (listener != null) {
            ui.post(() -> listener.onBatchExportState(true, "Exporting HQ 0/" + total + "…",
                    "开始批量拉取并导出 " + total + " 张高清图…"));
        }
        ioExec.execute(() -> {
            int ok = 0;
            int hqCount = 0;
            int srCount = 0;
            try {
                for (int i = 0; i < total; i++) {
                    final int idx = i + 1;
                    FeedItem it = todo.get(i);
                    if (listener != null) {
                        ui.post(() -> listener.onBatchExportState(true, "Exporting HQ " + idx + "/" + total + "…", null));
                    }
                    boolean hadHq = hqFetcher.ensureHqSync(it, sync.getServerUrl());
                    if (autoSrOnMark && !it.isAlreadySr()) {
                        File srcFile = hadHq ? store.hqFileFor(it) : store.fileFor(it);
                        if (srcFile != null && srcFile.isFile()) {
                            byte[] srPng = preferLocalSr ? null : SrClient.upscale2xSync(srServerUrl, srcFile);
                            boolean usedLocal = false;
                            if (srPng == null && (preferLocalSr || localSrFallback) && localSr != null) {
                                usedLocal = true;
                                LocalSrEngine.UpscaleResult lr = localSr.upscaleFileSync(srcFile, 2.0f, true, null);
                                if (lr != null) srPng = lr.pngBytes;
                            }
                            if (srPng != null && FeedStore.saveBytesToGallery(
                                    appCtx, it, srPng, usedLocal ? "_sr2x_local" : "_sr2x", ".png", "image/png") != null) {
                                ok++;
                                srCount++;
                                store.markExported(it.id);
                                continue;
                            }
                        }
                    }
                    String savedKind = FeedStore.saveToGallery(appCtx, store, it);
                    if (savedKind != null) {
                        ok++;
                        if (savedKind.startsWith("HQ")) hqCount++;
                        store.markExported(it.id);
                    }
                }
            } finally {
                batchExporting.set(false);
                final String summary = "已导出 " + ok + "/" + total + " 张"
                        + (srCount > 0 ? ("（高清 " + hqCount + " · 2×SR " + srCount + "）") : ("（高清 " + hqCount + " 张）"))
                        + "到相册";
                if (listener != null) {
                    ui.post(() -> listener.onBatchExportState(false, null, summary));
                }
            }
        });
    }

    void shutdown() {
        ioExec.shutdownNow();
        manualSaveExec.shutdownNow();
    }

    private void postProgress(String msg) {
        if (listener != null) ui.post(() -> listener.onProgress(msg));
    }

    private String buildDoneMessage(int savedSr, int savedHq, int savedFallback, int failedCount) {
        if (savedSr == 0 && savedHq == 0 && savedFallback == 0 && failedCount == 0) return null;
        if (failedCount == 0) {
            if (savedSr > 0 && savedHq > 0) return "✓ 已存高清 " + savedHq + " + 补超分 " + savedSr + " 张";
            if (savedSr > 0) return "✓ 已 2×补超分存图 " + savedSr + " 张";
            return "✓ 已自动存原图 " + savedHq + " 张";
        }
        int fc = store.autoSaveFailedCount();
        if (savedSr > 0) return "已超分 " + savedSr + " · 待重试 " + fc;
        if (savedHq > 0) return "已存高清 " + savedHq + " · 待重试 " + fc;
        return "已先存底图 " + savedFallback + " · 待重试 " + fc;
    }
}
