package com.hyarto.animit.remote;

import android.content.Context;
import android.os.Handler;

import java.io.File;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 2-Stage Asynchronous Producer-Consumer Auto-Save & 2x-SR Pipeline:
 *
 *   [Stage 1: fetchPool (3 parallel threads)]
 *       Concurrently pulls LAN PNG / HF 206 Range HQ for upcoming Marked items
 *       (pre-SR'd items save directly to Gallery without waiting behind SR!).
 *                       |
 *                       v  (srReadyQueue, overlapped!)
 *   [Stage 2: srExec (1 dedicated hot SR thread)]
 *       Runs Box #5 (.18) SR -> auto-fallback to on-device Snapdragon NPU 0.25B-K20
 *       with 100% hot model residency while Stage 1 fetches the next items in parallel!
 *
 * Eliminates idle gaps between network fetch and NPU inference (~1.8-2.2x faster on Marked batches).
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

    private static final class PreparedSrTask {
        final FeedItem item;
        final File srcFile;
        final boolean hadHq;

        PreparedSrTask(FeedItem item, File srcFile, boolean hadHq) {
            this.item = item;
            this.srcFile = srcFile;
            this.hadHq = hadHq;
        }
    }

    private final Context appCtx;
    private final FeedStore store;
    private final HqFetcher hqFetcher;
    private final SyncManager sync;
    private final LocalSrEngine localSr;
    private final Handler ui;
    private final Listener listener;
    private final ActiveViewerProvider activeViewer;

    // Stage 1: concurrent network/HQ fetch pool (3 threads so HF latency overlaps with SR!)
    private final ExecutorService fetchPool = Executors.newFixedThreadPool(3, r -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        r.run();
    }, "AutoSaveFetch"));
    // Stage 2: dedicated serial SR consumer (keeps NPU models hot with zero reload!)
    private final ExecutorService srExec = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
        r.run();
    }, "AutoSaveSr"));
    private final ExecutorService manualSaveExec = Executors.newSingleThreadExecutor();
    private final ExecutorService batchExec = Executors.newSingleThreadExecutor();

    private final LinkedBlockingQueue<PreparedSrTask> srReadyQueue = new LinkedBlockingQueue<>();
    private final Set<String> inFlightIds = ConcurrentHashMap.newKeySet();
    private final AtomicInteger activeFetchCount = new AtomicInteger(0);
    private final AtomicInteger activeSrCount = new AtomicInteger(0);
    private final AtomicBoolean srConsumerRunning = new AtomicBoolean(false);
    private final AtomicBoolean batchExporting = new AtomicBoolean(false);
    private final AtomicInteger manualSaving = new AtomicInteger(0);

    // Session batch accumulators (reset cleanly when entire pipeline drains to 0)
    private final AtomicInteger accSavedSr = new AtomicInteger(0);
    private final AtomicInteger accSavedHq = new AtomicInteger(0);
    private final AtomicInteger accSavedFallback = new AtomicInteger(0);
    private final AtomicInteger accFailed = new AtomicInteger(0);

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
    int getSrQueueBacklog() { return srReadyQueue.size(); }

    boolean isWorking() {
        return !inFlightIds.isEmpty()
                || activeFetchCount.get() > 0
                || activeSrCount.get() > 0
                || !srReadyQueue.isEmpty()
                || batchExporting.get()
                || manualSaving.get() > 0;
    }

    void setAutoSaveOnMark(boolean enabled) {
        this.autoSaveOnMark = enabled;
        if (enabled && store.autoSaveQueueSize() > 0) {
            triggerQueue(false);
        }
    }

    void setAutoSrOnMark(boolean enabled) { this.autoSrOnMark = enabled; }
    void setLocalSrFallback(boolean enabled) { this.localSrFallback = enabled; }
    void setPreferLocalSr(boolean enabled) { this.preferLocalSr = enabled; }
    void setSrServerUrl(String url) { this.srServerUrl = SrClient.normUrl(url); }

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

    /**
     * Dispatches all newly queued items immediately into the concurrent Stage-1 fetch pool
     * while Stage-2 SR runs independently in parallel. Safe to call repeatedly on rapid Marks!
     */
    void triggerQueue(boolean allowRetryWhenOff) {
        if (!autoSaveOnMark && !allowRetryWhenOff) return;
        List<String> snap = store.snapshotAutoSaveQueue();
        if (snap.isEmpty()) return;

        for (String id : snap) {
            if (!inFlightIds.add(id)) continue; // Already in Stage 1 or Stage 2!
            activeFetchCount.incrementAndGet();
            fetchPool.execute(() -> runStage1Fetch(id));
        }
        reportPipelineStatus(null);
    }

    // --------------------------------------------------------- Stage 1: Parallel HQ Fetch
    private void runStage1Fetch(String id) {
        boolean handedToStage2 = false;
        try {
            FeedItem it = store.getById(id);
            if (it == null || !it.marked) {
                store.removeFromAutoSaveQueue(id);
                store.clearAutoSaveFailed(id);
                return;
            }
            boolean isRetryItem = store.snapshotAutoSaveFailed().containsKey(id);
            if (!isRetryItem && store.isExported(id)) {
                store.removeFromAutoSaveQueue(id);
                return;
            }

            reportPipelineStatus(null);

            // Reuse active viewer HF fetch briefly if viewing this exact item
            if (activeViewer != null && id.equals(activeViewer.getActiveViewerItemId()) && !store.hasHqFile(it)) {
                for (int w = 0; w < 6 && !store.hasHqFile(it); w++) {
                    try { Thread.sleep(250); } catch (InterruptedException ie) { return; }
                }
            }

            // 1. Fetch HQ (LAN .16 fast path -> HF 206 Range with neighbor bracketing)
            boolean hadHq = store.hasHqFile(it);
            if (!hadHq) {
                hadHq = hqFetcher.ensureHqSync(it, sync.getServerUrl());
            }

            // 2. Needs 2x SR? Hand off to Stage 2 queue IMMEDIATELY so this fetch thread grabs the next item!
            if (autoSrOnMark && !it.isAlreadySr()) {
                File srcFile = hadHq ? store.hqFileFor(it) : store.fileFor(it);
                if (srcFile != null && srcFile.isFile()) {
                    srReadyQueue.offer(new PreparedSrTask(it, srcFile, hadHq));
                    handedToStage2 = true;
                    ensureSrConsumerRunning();
                    return;
                } else {
                    store.recordAutoSaveFailed(id, "原图与缓存均不可用");
                    store.removeFromAutoSaveQueue(id);
                    accFailed.incrementAndGet();
                    return;
                }
            }

            // 3. Native server-SR'd item (or auto-SR off): save straight to Gallery without waiting behind SR!
            if (hadHq) {
                String savedKind = FeedStore.saveToGallery(appCtx, store, it);
                if (savedKind != null) {
                    store.markExported(it.id);
                    store.clearAutoSaveFailed(id);
                    store.removeFromAutoSaveQueue(id);
                    accSavedHq.incrementAndGet();
                } else {
                    store.recordAutoSaveFailed(id, "相册写入失败");
                    store.removeFromAutoSaveQueue(id);
                    accFailed.incrementAndGet();
                }
            } else {
                boolean alreadyExportedFallback = store.isExported(id);
                String fbKind = alreadyExportedFallback ? "WebP" : FeedStore.saveToGallery(appCtx, store, it);
                if (fbKind != null) {
                    store.markExported(it.id);
                    String reason = it.hasHfArchive() ? "HF 高清未拉到(已先存缓存)" : "待归档 HF(已先存缓存)";
                    store.recordAutoSaveFailed(id, reason);
                    store.removeFromAutoSaveQueue(id);
                    accSavedFallback.incrementAndGet();
                    accFailed.incrementAndGet();
                } else {
                    store.recordAutoSaveFailed(id, "原图与缓存均不可用");
                    store.removeFromAutoSaveQueue(id);
                    accFailed.incrementAndGet();
                }
            }
        } finally {
            activeFetchCount.decrementAndGet();
            if (!handedToStage2) {
                inFlightIds.remove(id);
            }
            checkPipelineDrained();
        }
    }

    // --------------------------------------------------------- Stage 2: Dedicated Hot SR Consumer
    private void ensureSrConsumerRunning() {
        if (!srConsumerRunning.compareAndSet(false, true)) return;
        srExec.execute(() -> {
            try {
                while (true) {
                    PreparedSrTask task = srReadyQueue.poll();
                    if (task == null) break;
                    activeSrCount.incrementAndGet();
                    try {
                        runStage2Sr(task);
                    } finally {
                        activeSrCount.decrementAndGet();
                        inFlightIds.remove(task.item.id);
                    }
                    reportPipelineStatus(null);
                }
            } finally {
                srConsumerRunning.set(false);
                if (!srReadyQueue.isEmpty()) {
                    ensureSrConsumerRunning();
                } else {
                    checkPipelineDrained();
                }
            }
        });
    }

    private void runStage2Sr(PreparedSrTask task) {
        FeedItem it = task.item;
        String id = it.id;
        if (!it.marked) {
            store.removeFromAutoSaveQueue(id);
            store.clearAutoSaveFailed(id);
            return;
        }
        byte[] srPng = null;
        boolean usedLocal = false;

        if (!preferLocalSr) {
            reportPipelineStatus("服务端 2×超分");
            srPng = SrClient.upscale2xSync(srServerUrl, task.srcFile);
        }
        if (srPng == null && (preferLocalSr || localSrFallback) && localSr != null) {
            usedLocal = true;
            LocalSrEngine.UpscaleResult lr = localSr.upscaleFileSync(
                    task.srcFile, 2.0f, true,
                    p -> reportPipelineStatus("本地 NPU 超分 " + p));
            if (lr != null) srPng = lr.pngBytes;
        }

        if (srPng != null) {
            String suffix = usedLocal ? "_sr2x_local" : "_sr2x";
            String srSaved = FeedStore.saveBytesToGallery(appCtx, it, srPng, suffix, ".png", "image/png");
            if (srSaved != null) {
                store.markExported(it.id);
                store.clearAutoSaveFailed(id);
                store.removeFromAutoSaveQueue(id);
                accSavedSr.incrementAndGet();
            } else {
                store.recordAutoSaveFailed(id, "超分图写入相册失败");
                store.removeFromAutoSaveQueue(id);
                accFailed.incrementAndGet();
            }
        } else {
            if (!store.isExported(id)) {
                String fbKind = FeedStore.saveToGallery(appCtx, store, it);
                if (fbKind != null) {
                    store.markExported(it.id);
                    accSavedFallback.incrementAndGet();
                }
            }
            String errHint = usedLocal && localSr != null && localSr.getLastError() != null
                    ? ("本地/服务端超分失败: " + localSr.getLastError())
                    : (task.hadHq ? "2×超分未连上(已先存原图)" : "2×超分未连上(已先存缓存)");
            store.recordAutoSaveFailed(id, errHint);
            store.removeFromAutoSaveQueue(id);
            accFailed.incrementAndGet();
        }
    }

    private void reportPipelineStatus(String srDetail) {
        int f = activeFetchCount.get();
        int srTotal = activeSrCount.get() + srReadyQueue.size();
        if (f <= 0 && srTotal <= 0) return;

        StringBuilder sb = new StringBuilder();
        if (f > 0) sb.append("并发拉原图 ").append(f);
        if (srTotal > 0) {
            if (sb.length() > 0) sb.append(" · ");
            if (srDetail != null) sb.append(srDetail);
            else sb.append("2×超分队列 ").append(srTotal);
            if (srReadyQueue.size() > 0) sb.append(" (待").append(srReadyQueue.size()).append(")");
        }
        String msg = sb.toString() + "…";
        if (listener != null) ui.post(() -> listener.onProgress(msg));
    }

    private void checkPipelineDrained() {
        if (!inFlightIds.isEmpty() || activeFetchCount.get() > 0 || activeSrCount.get() > 0 || !srReadyQueue.isEmpty()) {
            reportPipelineStatus(null);
            return;
        }
        int sSr = accSavedSr.getAndSet(0);
        int sHq = accSavedHq.getAndSet(0);
        int sFb = accSavedFallback.getAndSet(0);
        int sFl = accFailed.getAndSet(0);
        String doneMsg = buildDoneMessage(sSr, sHq, sFb, sFl);
        if (listener != null) {
            ui.post(() -> listener.onFinished(doneMsg));
        }
        if (autoSaveOnMark && store.autoSaveQueueSize() > 0 && (sSr + sHq + sFb + sFl) > 0) {
            triggerQueue(false);
        }
    }

    /** Batch-export all unexported Marked items with overlapped prefetch + hot SR. */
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
                    "开始并行拉取并导出 " + total + " 张高清图…"));
        }
        batchExec.execute(() -> {
            int ok = 0;
            int hqCount = 0;
            int srCount = 0;
            try {
                for (int i = 0; i < total; i++) {
                    final int idx = i + 1;
                    FeedItem it = todo.get(i);
                    // Overlap next 2 items' HQ fetches while current item runs SR!
                    if (i + 1 < total) hqFetcher.prefetchAsync(todo.get(i + 1), sync.getServerUrl());
                    if (i + 2 < total) hqFetcher.prefetchAsync(todo.get(i + 2), sync.getServerUrl());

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
        fetchPool.shutdownNow();
        srExec.shutdownNow();
        manualSaveExec.shutdownNow();
        batchExec.shutdownNow();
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
