package com.hyarto.animit.remote;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Handler;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Process-wide on-device QNN HTP v75 Mini-SR engine with externalized model storage.
 *
 * Models are NOT bundled in the APK (keeping APK ~24 MB for instant upgrades).
 * Users import a model pack (.zip) or individual .bin files (Enc / DiT / Dec) once via SAF;
 * existing v2.0/v2.1 extracted models are automatically migrated in-place on upgrade.
 */
final class LocalSrEngine {
    static final String MODEL_RELEASE_URL = "https://github.com/hyarto/animit/releases/tag/sr-models-025b-k20-v1";

    private static final String EXT_MODEL_DIR = "sr_models_ext";
    private static final String SLOT_ENC = "enc.bin";
    private static final String SLOT_DIT = "dit.bin";
    private static final String SLOT_DEC = "dec.bin";
    private static final String META_FILE = "models_meta.json";
    private static final long IDLE_UNLOAD_MS = 120_000L;
    private static final int MAX_OUT_LONG_EDGE = 2560;

    interface ProgressCallback {
        void onProgress(String text);
    }

    interface ImportCallback {
        void onResult(boolean ok, String message);
    }

    interface StateListener {
        void onLocalSrStateChanged();
    }

    static final class UpscaleResult {
        final byte[] pngBytes;
        final int inW, inH, outW, outH, tiles;
        final int encMs, ditMs, decMs, totalMs;
        final String engineLabel;

        UpscaleResult(byte[] pngBytes, int inW, int inH, int outW, int outH, int tiles,
                      int encMs, int ditMs, int decMs, int totalMs, String engineLabel) {
            this.pngBytes = pngBytes;
            this.inW = inW;
            this.inH = inH;
            this.outW = outW;
            this.outH = outH;
            this.tiles = tiles;
            this.encMs = encMs;
            this.ditMs = ditMs;
            this.decMs = decMs;
            this.totalMs = totalMs;
            this.engineLabel = engineLabel;
        }

        String summaryLine() {
            if (tiles > 0) {
                return String.format(Locale.US,
                        "%d×%d → %d×%d · %d tiles · %.2fs (Enc %.2fs + DiT %.2fs + Dec %.2fs)",
                        inW, inH, outW, outH, tiles,
                        totalMs / 1000.0, encMs / 1000.0, ditMs / 1000.0, decMs / 1000.0);
            }
            return String.format(Locale.US, "%d×%d → %d×%d · %s · %.2fs",
                    inW, inH, outW, outH, engineLabel, totalMs / 1000.0);
        }
    }

    static final class ExpJob {
        static final int STATUS_QUEUED = 0;
        static final int STATUS_RUNNING = 1;
        static final int STATUS_DONE = 2;
        static final int STATUS_FAILED = 3;

        final String id = UUID.randomUUID().toString().substring(0, 8);
        final Uri srcUri;
        final String label;
        final float scale;
        final boolean colorFix;
        final boolean autoSaveGallery;
        final boolean preferServer;

        volatile int status = STATUS_QUEUED;
        volatile String progressText = "排队中…";
        volatile String summary = "";
        volatile String error = null;
        volatile File srcPreviewFile;
        volatile File outPngFile;
        volatile boolean savedToGallery = false;

        ExpJob(Uri srcUri, String label, float scale, boolean colorFix,
               boolean autoSaveGallery, boolean preferServer) {
            this.srcUri = srcUri;
            this.label = label != null && !label.isEmpty() ? label : ("img_" + id);
            this.scale = scale;
            this.colorFix = colorFix;
            this.autoSaveGallery = autoSaveGallery;
            this.preferServer = preferServer;
        }
    }

    private final Context appCtx;
    private final Handler ui;
    private final File expDir;
    private final File modelDir;
    private final ExecutorService serialExec = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
        r.run();
    }, "LocalSrWorker"));
    private final Object nativeLock = new Object();
    private final AtomicInteger pendingJobs = new AtomicInteger(0);
    private final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<>();
    private final ArrayList<ExpJob> expJobs = new ArrayList<>();

    private volatile boolean importing = false;
    private volatile boolean loading = false;
    private volatile String activeProgress = null;
    private volatile String lastError = null;
    private volatile String lastTimingSummary = "";

    private volatile String encLabel = "";
    private volatile String ditLabel = "";
    private volatile String decLabel = "";
    private volatile boolean modelsReady = false;

    private final Runnable idleUnloadTick = () -> serialExec.execute(() -> {
        if (pendingJobs.get() > 0) return;
        synchronized (nativeLock) {
            if (pendingJobs.get() == 0 && LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                LocalSrNative.nativeRelease();
                notifyChanged();
            }
        }
    });

    LocalSrEngine(Context ctx, Handler ui) {
        this.appCtx = ctx.getApplicationContext();
        this.ui = ui;
        this.expDir = new File(appCtx.getCacheDir(), "sr_lab");
        this.expDir.mkdirs();
        this.modelDir = new File(appCtx.getNoBackupFilesDir(), EXT_MODEL_DIR);
        this.modelDir.mkdirs();
        migrateLegacyModelsIfPresent();
        refreshModelMeta();
    }

    void addListener(StateListener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(StateListener l) {
        listeners.remove(l);
    }

    boolean isBusy() {
        return pendingJobs.get() > 0 || importing || loading;
    }

    int getPendingCount() {
        return Math.max(0, pendingJobs.get());
    }

    boolean hasAllModels() {
        return modelsReady;
    }

    boolean isModelLoaded() {
        return LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded();
    }

    String getActiveProgress() {
        return activeProgress;
    }

    String getLastError() {
        return lastError;
    }

    String getLastTimingSummary() {
        return lastTimingSummary;
    }

    String getModelStatusLine() {
        File enc = new File(modelDir, SLOT_ENC);
        File dit = new File(modelDir, SLOT_DIT);
        File dec = new File(modelDir, SLOT_DEC);
        if (enc.isFile() && dit.isFile() && dec.isFile()) {
            long totalMb = (enc.length() + dit.length() + dec.length()) / (1024L * 1024L);
            String dShort = shortenModelName(ditLabel, "DiT");
            return "已导入 (" + totalMb + " MB): " + dShort + " + "
                    + shortenModelName(encLabel, "Enc") + " + " + shortenModelName(decLabel, "Dec");
        }
        StringBuilder miss = new StringBuilder("未就绪 · 缺少: ");
        boolean first = true;
        if (!enc.isFile()) { miss.append("Enc"); first = false; }
        if (!dit.isFile()) { if (!first) miss.append("/"); miss.append("DiT"); first = false; }
        if (!dec.isFile()) { if (!first) miss.append("/"); miss.append("Dec"); }
        return miss.append("（请导入模型包 .zip / .bin）").toString();
    }

    synchronized List<ExpJob> getExpJobsSnapshot() {
        return new ArrayList<>(expJobs);
    }

    synchronized void clearFinishedExpJobs() {
        for (int i = expJobs.size() - 1; i >= 0; i--) {
            int st = expJobs.get(i).status;
            if (st == ExpJob.STATUS_DONE || st == ExpJob.STATUS_FAILED) {
                ExpJob j = expJobs.remove(i);
                if (j.srcPreviewFile != null) j.srcPreviewFile.delete();
                if (j.outPngFile != null) j.outPngFile.delete();
            }
        }
        notifyChanged();
    }

    void unloadNowAsync() {
        ui.removeCallbacks(idleUnloadTick);
        serialExec.execute(() -> {
            if (pendingJobs.get() > 0) return;
            synchronized (nativeLock) {
                if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                    LocalSrNative.nativeRelease();
                }
            }
            notifyChanged();
        });
    }

    void clearModelsAsync(Runnable done) {
        ui.removeCallbacks(idleUnloadTick);
        serialExec.execute(() -> {
            synchronized (nativeLock) {
                if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                    LocalSrNative.nativeRelease();
                }
                new File(modelDir, SLOT_ENC).delete();
                new File(modelDir, SLOT_DIT).delete();
                new File(modelDir, SLOT_DEC).delete();
                new File(modelDir, META_FILE).delete();
                refreshModelMeta();
            }
            notifyChanged();
            if (done != null) ui.post(done);
        });
    }

    /**
     * Import one or more user-selected files (.zip model pack or individual .bin files)
     * into externalized storage. Unloads any active QNN session first so the new weights take effect cleanly.
     */
    void importFromUrisAsync(List<Uri> uris, ImportCallback cb) {
        if (uris == null || uris.isEmpty()) return;
        ui.removeCallbacks(idleUnloadTick);
        pendingJobs.incrementAndGet();
        importing = true;
        activeProgress = "准备导入本地 SR 模型…";
        notifyChanged();

        serialExec.execute(() -> {
            int importedCount = 0;
            ArrayList<String> importedSlots = new ArrayList<>();
            String errMsg = null;
            try {
                synchronized (nativeLock) {
                    if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                        LocalSrNative.nativeRelease();
                    }
                    ContentResolver cr = appCtx.getContentResolver();
                    for (Uri uri : uris) {
                        String name = queryDisplayName(cr, uri);
                        boolean isZip = isZipUri(cr, uri, name);
                        if (isZip) {
                            try (InputStream rawIn = cr.openInputStream(uri);
                                 ZipInputStream zin = new ZipInputStream(new BufferedInputStream(rawIn, 262144))) {
                                ZipEntry ze;
                                while ((ze = zin.getNextEntry()) != null) {
                                    if (ze.isDirectory()) continue;
                                    String ename = baseName(ze.getName());
                                    if (!ename.toLowerCase(Locale.ROOT).endsWith(".bin")) continue;
                                    String slot = classifySlot(ename, ze.getSize());
                                    if (slot == null) continue;
                                    activeProgress = "导入模型: " + shortenModelName(ename, slot) + "…";
                                    notifyChanged();
                                    copyStreamToSlot(zin, slot, ename);
                                    importedCount++;
                                    importedSlots.add(slot.replace(".bin", "").toUpperCase(Locale.ROOT));
                                }
                            }
                        } else if (name.toLowerCase(Locale.ROOT).endsWith(".bin") || uris.size() <= 3) {
                            long size = queryFileSize(cr, uri);
                            String slot = classifySlot(name, size);
                            if (slot == null) {
                                errMsg = "无法识别模型类型: " + name + "（文件名需含 enc / dec / dit / student）";
                                continue;
                            }
                            activeProgress = "导入模型: " + shortenModelName(name, slot) + "…";
                            notifyChanged();
                            try (InputStream in = cr.openInputStream(uri)) {
                                if (in != null) {
                                    copyStreamToSlot(in, slot, name);
                                    importedCount++;
                                    importedSlots.add(slot.replace(".bin", "").toUpperCase(Locale.ROOT));
                                }
                            }
                        } else {
                            errMsg = "不支持的文件格式: " + name + "（请选择 .zip 模型包或 .bin 文件）";
                        }
                    }
                    saveModelMeta();
                    refreshModelMeta();
                }
            } catch (Throwable t) {
                errMsg = "导入失败: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                lastError = errMsg;
            } finally {
                importing = false;
                activeProgress = null;
                pendingJobs.decrementAndGet();
                notifyChanged();
            }

            final boolean ok = importedCount > 0 && errMsg == null;
            final String msg;
            if (importedCount > 0) {
                msg = "已导入 " + importedCount + " 个模型 (" + String.join("/", importedSlots) + ")"
                        + (modelsReady ? " · 本地 NPU 已就绪！" : " · 还差其余分段");
            } else {
                msg = errMsg != null ? errMsg : "未在所选文件中找到有效 .bin 模型";
            }
            if (cb != null) ui.post(() -> cb.onResult(ok, msg));
        });
    }

    /**
     * Synchronous 2x SR on local Snapdragon QNN HTP v75 (used by AutoSaveManager fallback).
     * Never unloads the model between consecutive calls — stays hot until idle timeout.
     */
    UpscaleResult upscaleFileSync(File srcFile, float scale, boolean colorFix, ProgressCallback progCb) {
        if (srcFile == null || !srcFile.isFile()) return null;
        if (!modelsReady) {
            lastError = "未导入本地 SR 模型包";
            return null;
        }
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
        ui.removeCallbacks(idleUnloadTick);
        pendingJobs.incrementAndGet();
        try {
            Bitmap srcBmp = decodeFileBitmap(srcFile);
            if (srcBmp == null) {
                lastError = "图片解码失败";
                return null;
            }
            try {
                return runLocalOnBitmap(srcBmp, scale, colorFix, progCb);
            } finally {
                srcBmp.recycle();
            }
        } finally {
            int rem = pendingJobs.decrementAndGet();
            if (rem <= 0) {
                activeProgress = null;
                synchronized (nativeLock) {
                    if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                        LocalSrNative.nativeSetPerf(false);
                    }
                }
                scheduleIdleUnload();
            }
            notifyChanged();
        }
    }

    /** Enqueue an arbitrary gallery/file image into the Experimental SR Tab queue (models stay hot!). */
    ExpJob enqueueExperiment(Uri uri, String displayName, float scale, boolean colorFix,
                             boolean autoSaveGallery, boolean preferServer, String serverSrUrl) {
        ExpJob job = new ExpJob(uri, displayName, scale, colorFix, autoSaveGallery, preferServer);
        synchronized (this) {
            expJobs.add(0, job);
            while (expJobs.size() > 24) {
                ExpJob old = expJobs.remove(expJobs.size() - 1);
                if (old.srcPreviewFile != null) old.srcPreviewFile.delete();
                if (old.outPngFile != null) old.outPngFile.delete();
            }
        }
        ui.removeCallbacks(idleUnloadTick);
        pendingJobs.incrementAndGet();
        notifyChanged();

        serialExec.execute(() -> {
            try {
                runExpJob(job, serverSrUrl);
            } finally {
                int rem = pendingJobs.decrementAndGet();
                if (rem <= 0) {
                    activeProgress = null;
                    synchronized (nativeLock) {
                        if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                            LocalSrNative.nativeSetPerf(false);
                        }
                    }
                    scheduleIdleUnload();
                }
                notifyChanged();
            }
        });
        return job;
    }

    /** Runs a quick 2-mode NPU benchmark (Turbo vs Burst, 544x960->1088x1920) + PNG decode sanity check. */
    void runProfileMatrixAsync(ProgressCallback doneCb) {
        if (!modelsReady) {
            if (doneCb != null) ui.post(() -> doneCb.onProgress("请先导入本地模型包"));
            return;
        }
        ui.removeCallbacks(idleUnloadTick);
        pendingJobs.incrementAndGet();
        serialExec.execute(() -> {
            StringBuilder report = new StringBuilder();
            Bitmap synth = Bitmap.createBitmap(544, 960, Bitmap.Config.ARGB_8888);
            int[] px = new int[544 * 960];
            for (int y = 0; y < 960; y++) {
                for (int x = 0; x < 544; x++) {
                    px[y * 544 + x] = 0xFF000000 | ((x & 0xFF) << 16) | ((y & 0xFF) << 8) | (((x + y) >> 1) & 0xFF);
                }
            }
            synth.setPixels(px, 0, 544, 0, 0, 544, 960);
            try {
                int[][] cases = new int[][]{
                        // {threadPrio, cornerMode(1=turbo,2=burst), rpcPollUs}
                        {android.os.Process.THREAD_PRIORITY_DEFAULT, 1, 0},
                        {android.os.Process.THREAD_PRIORITY_DEFAULT, 2, 0},
                };
                String[] names = new String[]{"Turbo(旧档)", "Burst(v2.4满血)"};
                for (int i = 0; i < cases.length; i++) {
                    android.os.Process.setThreadPriority(cases[i][0]);
                    LocalSrNative.nativeSetProfConfig(cases[i][1], cases[i][2]);
                    final String nm = names[i];
                    activeProgress = "NPU 测速 " + (i + 1) + "/" + cases.length + " (" + nm + ")…";
                    notifyChanged();
                    Log.i("LocalSrProf", "=== BENCH CASE " + nm + " ===");
                    UpscaleResult r = runLocalOnBitmap(synth, 2.0f, true, null);
                    if (r != null) {
                        Bitmap chk = BitmapFactory.decodeByteArray(r.pngBytes, 0, r.pngBytes.length);
                        boolean pngOk = (chk != null && chk.getWidth() == r.outW && chk.getHeight() == r.outH);
                        if (chk != null) chk.recycle();
                        String line = nm + " -> " + lastTimingSummary + (pngOk ? " [PNG OK]" : " [PNG ERR]");
                        Log.i("LocalSrProf", "RESULT " + line);
                        if (report.length() > 0) report.append("\n");
                        report.append(line);
                    }
                }
                // Restore optimal production config (default prio + BURST + interrupt-driven FastRPC)
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                LocalSrNative.nativeSetProfConfig(2, 0);
            } finally {
                synth.recycle();
                int rem = pendingJobs.decrementAndGet();
                if (rem <= 0) {
                    activeProgress = null;
                    synchronized (nativeLock) {
                        if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                            LocalSrNative.nativeSetPerf(false);
                        }
                    }
                    scheduleIdleUnload();
                }
                notifyChanged();
                final String out = report.toString();
                if (doneCb != null) ui.post(() -> doneCb.onProgress(out));
            }
        });
    }

    private void runExpJob(ExpJob job, String serverSrUrl) {
        job.status = ExpJob.STATUS_RUNNING;
        job.progressText = "解码原图…";
        activeProgress = "实验 SR: 解码中…";
        notifyChanged();

        Bitmap srcBmp = decodeUriBitmap(job.srcUri);
        if (srcBmp == null) {
            job.status = ExpJob.STATUS_FAILED;
            job.error = "无法读取所选图片";
            job.progressText = job.error;
            lastError = job.error;
            notifyChanged();
            return;
        }

        Bitmap workBmp = capInputForOutputLimit(srcBmp, job.scale, MAX_OUT_LONG_EDGE);
        if (workBmp != srcBmp) srcBmp.recycle();

        try {
            File srcFile = new File(expDir, "src_" + job.id + ".png");
            saveBitmapPng(workBmp, srcFile);
            job.srcPreviewFile = srcFile;

            UpscaleResult res = null;
            if (job.preferServer && serverSrUrl != null && !serverSrUrl.isEmpty() && Math.abs(job.scale - 2.0f) < 0.05f) {
                job.progressText = "请求 .18 服务端 0.75B 超分…";
                activeProgress = "实验 SR: 请求 .18 服务端…";
                notifyChanged();
                long t0 = System.currentTimeMillis();
                byte[] srvPng = SrClient.upscale2xSync(serverSrUrl, srcFile);
                if (srvPng != null && srvPng.length > 4096) {
                    BitmapFactory.Options bo = new BitmapFactory.Options();
                    bo.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(srvPng, 0, srvPng.length, bo);
                    int dt = (int) (System.currentTimeMillis() - t0);
                    res = new UpscaleResult(srvPng, workBmp.getWidth(), workBmp.getHeight(),
                            bo.outWidth > 0 ? bo.outWidth : workBmp.getWidth() * 2,
                            bo.outHeight > 0 ? bo.outHeight : workBmp.getHeight() * 2,
                            0, 0, 0, 0, dt, ".18 服务端 0.75B");
                }
            }

            if (res == null) {
                res = runLocalOnBitmap(workBmp, job.scale, job.colorFix, p -> {
                    job.progressText = p;
                    activeProgress = "本地 NPU 超分: " + p;
                    notifyChanged();
                });
            }

            if (res == null || res.pngBytes == null) {
                job.status = ExpJob.STATUS_FAILED;
                job.error = lastError != null ? lastError : "超分失败";
                job.progressText = job.error;
                notifyChanged();
                return;
            }

            File outFile = new File(expDir, "sr_" + job.id + ".png");
            FeedStore.writeAtomic(outFile, res.pngBytes);
            job.outPngFile = outFile;
            job.summary = res.summaryLine();
            lastTimingSummary = job.summary;

            if (job.autoSaveGallery) {
                job.savedToGallery = saveExpPngToGallery(appCtx, job.label, res.pngBytes);
            }

            job.status = ExpJob.STATUS_DONE;
            job.progressText = job.savedToGallery ? "完成 · 已存相册" : "完成";
            notifyChanged();
        } catch (Throwable t) {
            job.status = ExpJob.STATUS_FAILED;
            job.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            job.progressText = job.error;
            lastError = job.error;
            notifyChanged();
        } finally {
            workBmp.recycle();
        }
    }

    private UpscaleResult runLocalOnBitmap(Bitmap srcBmp, float scale, boolean colorFix, ProgressCallback progCb) {
        if (!LocalSrNative.isLibraryAvailable()) {
            lastError = "当前设备不支持 libkfsr.so (" + LocalSrNative.getLibraryError() + ")";
            return null;
        }
        synchronized (nativeLock) {
            File enc = new File(modelDir, SLOT_ENC);
            File dit = new File(modelDir, SLOT_DIT);
            File dec = new File(modelDir, SLOT_DEC);
            if (!enc.isFile() || !dit.isFile() || !dec.isFile()) {
                lastError = "请先导入本地 SR 模型包 (.zip / .bin)";
                return null;
            }

            if (!LocalSrNative.nativeIsLoaded()) {
                loading = true;
                String loadMsg = "正在加载本地 QNN 模型到 NPU…";
                activeProgress = loadMsg;
                if (progCb != null) progCb.onProgress(loadMsg);
                notifyChanged();
                try {
                    String libDir = appCtx.getApplicationInfo().nativeLibraryDir;
                    String initErr = LocalSrNative.nativeInit(
                            libDir,
                            enc.getAbsolutePath(),
                            dit.getAbsolutePath(),
                            dec.getAbsolutePath()
                    );
                    if (initErr != null) {
                        lastError = "NPU 初始化失败: " + initErr;
                        return null;
                    }
                } finally {
                    loading = false;
                }
            }

            byte[] outRgb;
            int[] stats = new int[12];
            int sw = srcBmp.getWidth();
            int sh = srcBmp.getHeight();
            int dw = Math.max(64, Math.round(sw * scale));
            int dh = Math.max(64, Math.round(sh * scale));

            long tAll0 = System.nanoTime();
            long tRgbIn0 = System.nanoTime();
            byte[] srcRgb = bitmapToRgbBytes(srcBmp);
            int rgbInMs = (int) ((System.nanoTime() - tRgbIn0) / 1_000_000L);
            outRgb = new byte[dw * dh * 3];

            if (progCb != null) progCb.onProgress("NPU 推理中…");
            activeProgress = "本地 NPU 2×超分中…";
            notifyChanged();

            long tJni0 = System.nanoTime();
            String err = LocalSrNative.nativeUpscaleRgb(
                    srcRgb, sw, sh, scale, colorFix, outRgb, stats,
                    (done, total) -> {
                        String p = "tile " + done + "/" + total;
                        activeProgress = "本地 NPU 超分 (" + p + ")";
                        if (progCb != null) progCb.onProgress(p);
                        notifyChanged();
                    }
            );
            int jniWallMs = (int) ((System.nanoTime() - tJni0) / 1_000_000L);
            if (err != null) {
                lastError = "NPU 推理失败: " + err;
                return null;
            }

            // Fast native RGB24 zlib(level=1) PNG encoding (~100ms vs Skia 1,488ms!)
            if (progCb != null) progCb.onProgress("极速编码 PNG…");
            long tPng0 = System.nanoTime();
            byte[] pngBytes = LocalSrNative.nativeEncodeRgbToPng(outRgb, dw, dh);
            if (pngBytes == null) {
                // Fallback to Skia only if native zlib failed
                Bitmap outBmp = rgbBytesToBitmap(outRgb, dw, dh);
                try {
                    ByteArrayOutputStream bo = new ByteArrayOutputStream(dw * dh / 2);
                    outBmp.compress(Bitmap.CompressFormat.PNG, 100, bo);
                    pngBytes = bo.toByteArray();
                } finally {
                    outBmp.recycle();
                }
            }
            int pngEncMs = (int) ((System.nanoTime() - tPng0) / 1_000_000L);
            int wallTotalMs = (int) ((System.nanoTime() - tAll0) / 1_000_000L);

            Log.i("LocalSrProf", String.format(Locale.US,
                    "JAVA_PROF %dx%d->%dx%d tiles=%d | wall=%dms | rgbIn=%d jni=%d [NPU=%d(e=%d d=%d p=%d) bic=%d io=%d blend=%d cf=%d perfRc=0x%x] fastPng=%d (%dKB)",
                    sw, sh, stats[0], stats[1], stats[2], wallTotalMs,
                    rgbInMs, jniWallMs, (stats[3] + stats[4] + stats[5]),
                    stats[3], stats[4], stats[5], stats[7], stats[8], stats[9], stats[10], stats[11],
                    pngEncMs, pngBytes.length / 1024));

            String profTag = String.format(Locale.US,
                    "本地NPU(jni=%.2fs, NPU=%.2fs, fastPng=%.2fs)",
                    jniWallMs / 1000.0, (stats[3] + stats[4] + stats[5]) / 1000.0, pngEncMs / 1000.0);
            UpscaleResult r = new UpscaleResult(
                    pngBytes, sw, sh, stats[0], stats[1], stats[2],
                    stats[3], stats[4], stats[5], wallTotalMs, profTag);
            lastTimingSummary = String.format(Locale.US,
                    "%d×%d→%d×%d · 总%.2fs | NPU %.2fs (E%.2f+D%.2f+P%.2f) | CPU %.2fs | PNG %.2fs",
                    sw, sh, stats[0], stats[1], wallTotalMs / 1000.0,
                    (stats[3] + stats[4] + stats[5]) / 1000.0,
                    stats[3] / 1000.0, stats[4] / 1000.0, stats[5] / 1000.0,
                    (stats[7] + stats[8] + stats[9] + stats[10] + rgbInMs) / 1000.0,
                    pngEncMs / 1000.0);
            lastError = null;
            return r;
        }
    }

    // --------------------------------------------------------- External Model Storage Helpers
    private void migrateLegacyModelsIfPresent() {
        File encDst = new File(modelDir, SLOT_ENC);
        File ditDst = new File(modelDir, SLOT_DIT);
        File decDst = new File(modelDir, SLOT_DEC);
        if (encDst.isFile() && ditDst.isFile() && decDst.isFile()) return;

        File nbRoot = appCtx.getNoBackupFilesDir();
        String[] legacyDirs = new String[]{"sr_models_025b_k20_v2", "sr_models_034b_v1"};
        for (String ld : legacyDirs) {
            File dir = new File(nbRoot, ld);
            if (!dir.isDirectory()) continue;
            File[] files = dir.listFiles();
            if (files == null) continue;
            boolean movedAny = false;
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".bin")) continue;
                String slot = classifySlot(f.getName(), f.length());
                if (slot == null) continue;
                File dst = new File(modelDir, slot);
                if (!dst.isFile() && f.renameTo(dst)) {
                    recordSlotName(slot, f.getName());
                    movedAny = true;
                }
            }
            deleteRecursive(dir);
            if (movedAny) {
                saveModelMeta();
                break;
            }
        }
    }

    private void copyStreamToSlot(InputStream in, String slot, String origName) throws Exception {
        File dst = new File(modelDir, slot);
        File tmp = new File(modelDir, slot + ".part");
        byte[] buf = new byte[262144];
        long written = 0L;
        long lastReportMb = 0L;
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            int n;
            while ((n = in.read(buf)) > 0) {
                fos.write(buf, 0, n);
                written += n;
                long mb = written / (1024L * 1024L);
                if (mb - lastReportMb >= 32L) {
                    lastReportMb = mb;
                    activeProgress = "导入 " + shortenModelName(origName, slot) + " (" + mb + " MB)…";
                    notifyChanged();
                }
            }
        }
        if (written < 1024L) {
            tmp.delete();
            throw new java.io.IOException("模型文件为空: " + origName);
        }
        if (!tmp.renameTo(dst)) {
            tmp.delete();
            throw new java.io.IOException("写入模型失败: " + slot);
        }
        recordSlotName(slot, origName);
    }

    private void recordSlotName(String slot, String origName) {
        if (SLOT_ENC.equals(slot)) encLabel = origName;
        else if (SLOT_DIT.equals(slot)) ditLabel = origName;
        else if (SLOT_DEC.equals(slot)) decLabel = origName;
    }

    private void saveModelMeta() {
        try {
            JSONObject o = new JSONObject();
            o.put("enc", encLabel);
            o.put("dit", ditLabel);
            o.put("dec", decLabel);
            FeedStore.writeAtomic(new File(modelDir, META_FILE), o.toString().getBytes("UTF-8"));
        } catch (Exception ignored) {
        }
    }

    private void refreshModelMeta() {
        File mf = new File(modelDir, META_FILE);
        if (mf.isFile()) {
            try (FileInputStream in = new FileInputStream(mf)) {
                byte[] b = new byte[(int) Math.min(mf.length(), 16384)];
                int n = in.read(b);
                if (n > 0) {
                    JSONObject o = new JSONObject(new String(b, 0, n, "UTF-8"));
                    encLabel = o.optString("enc", encLabel);
                    ditLabel = o.optString("dit", ditLabel);
                    decLabel = o.optString("dec", decLabel);
                }
            } catch (Exception ignored) {
            }
        }
        File enc = new File(modelDir, SLOT_ENC);
        File dit = new File(modelDir, SLOT_DIT);
        File dec = new File(modelDir, SLOT_DEC);
        modelsReady = enc.isFile() && enc.length() > 1024L
                && dit.isFile() && dit.length() > 1024L
                && dec.isFile() && dec.length() > 1024L;
    }

    private static String classifySlot(String filename, long sizeBytes) {
        String low = filename == null ? "" : filename.toLowerCase(Locale.ROOT);
        if (low.contains("enc")) return SLOT_ENC;
        if (low.contains("dec") || low.contains("pyramid") || low.contains("tae")) return SLOT_DEC;
        if (low.contains("student") || low.contains("dit") || low.contains("unet")
                || low.contains("025b") || low.contains("034b") || low.contains("075b") || low.contains("k20")) {
            return SLOT_DIT;
        }
        if (sizeBytes > 60L * 1024L * 1024L) return SLOT_DIT;
        return null;
    }

    private static String shortenModelName(String name, String fallback) {
        if (name == null || name.isEmpty()) return fallback;
        String s = baseName(name).replace(".bin", "").replace("_576x704", "");
        if (s.contains("025b_k20")) return "0.25B-K20";
        if (s.contains("034b")) return "0.34B-GAN";
        if (s.contains("075b")) return "0.75B";
        if (s.contains("pruned_flux_enc")) return "裁缝Enc";
        if (s.contains("pyramid_tae_dec")) return "金字塔Dec";
        if (s.contains("pruned_flux_dec")) return "裁缝Dec";
        return s.length() > 16 ? s.substring(0, 16) : s;
    }

    private static String baseName(String path) {
        if (path == null) return "";
        int s1 = path.lastIndexOf('/');
        int s2 = path.lastIndexOf('\\');
        int idx = Math.max(s1, s2);
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    private static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {
        }
        String seg = uri.getLastPathSegment();
        return seg != null ? baseName(seg) : "model.bin";
    }

    private static long queryFileSize(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return -1L;
    }

    private static boolean isZipUri(ContentResolver cr, Uri uri, String name) {
        if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".zip")) return true;
        try (InputStream in = cr.openInputStream(uri)) {
            if (in == null) return false;
            byte[] hdr = new byte[4];
            int n = in.read(hdr);
            return n == 4 && hdr[0] == 'P' && hdr[1] == 'K' && hdr[2] == 3 && hdr[3] == 4;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File k : kids) deleteRecursive(k);
        }
        f.delete();
    }

    private void scheduleIdleUnload() {
        ui.removeCallbacks(idleUnloadTick);
        ui.postDelayed(idleUnloadTick, IDLE_UNLOAD_MS);
    }

    private void notifyChanged() {
        ui.post(() -> {
            for (StateListener l : listeners) {
                try { l.onLocalSrStateChanged(); } catch (Throwable ignored) {}
            }
        });
    }

    private Bitmap decodeFileBitmap(File f) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Bitmap decodeUriBitmap(Uri uri) {
        if (uri == null) return null;
        ContentResolver cr = appCtx.getContentResolver();
        try {
            ImageDecoder.Source src = ImageDecoder.createSource(cr, uri);
            return ImageDecoder.decodeBitmap(src, (decoder, info, s) -> {
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setMutableRequired(false);
            });
        } catch (Throwable ignored) {
            try (InputStream in = cr.openInputStream(uri)) {
                if (in == null) return null;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                return BitmapFactory.decodeStream(in, null, opts);
            } catch (Throwable ignored2) {
                return null;
            }
        }
    }

    private static Bitmap capInputForOutputLimit(Bitmap src, float scale, int maxOutLongEdge) {
        int sw = src.getWidth(), sh = src.getHeight();
        int maxIn = Math.max(256, Math.round(maxOutLongEdge / Math.max(1.0f, scale)));
        int longEdge = Math.max(sw, sh);
        if (longEdge <= maxIn) return src;
        float r = (float) maxIn / (float) longEdge;
        int nw = Math.max(64, Math.round(sw * r));
        int nh = Math.max(64, Math.round(sh * r));
        return Bitmap.createScaledBitmap(src, nw, nh, true);
    }

    private static byte[] bitmapToRgbBytes(Bitmap bmp) {
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        byte[] rgb = new byte[w * h * 3];
        for (int i = 0; i < px.length; i++) {
            int c = px[i];
            rgb[i * 3]     = (byte) ((c >> 16) & 0xFF);
            rgb[i * 3 + 1] = (byte) ((c >> 8) & 0xFF);
            rgb[i * 3 + 2] = (byte) (c & 0xFF);
        }
        return rgb;
    }

    private static Bitmap rgbBytesToBitmap(byte[] rgb, int w, int h) {
        int[] px = new int[w * h];
        for (int i = 0; i < px.length; i++) {
            int r = rgb[i * 3] & 0xFF;
            int g = rgb[i * 3 + 1] & 0xFF;
            int b = rgb[i * 3 + 2] & 0xFF;
            px[i] = 0xFF000000 | (r << 16) | (g << 8) | b;
        }
        return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
    }

    private static void saveBitmapPng(Bitmap bmp, File dst) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(256 * 1024);
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bo);
        FeedStore.writeAtomic(dst, bo.toByteArray());
    }

    static boolean saveExpPngToGallery(Context ctx, String label, byte[] pngBytes) {
        if (pngBytes == null || pngBytes.length == 0) return false;
        String safe = (label == null ? "sr" : label).replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 32) safe = safe.substring(0, 32);
        String name = "animit_lab_" + System.currentTimeMillis() + "_" + safe + "_sr2x.png";
        Uri uri = null;
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AnimitRemote");
            cv.put(MediaStore.Images.Media.IS_PENDING, 1);
            uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return false;
            try (OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                if (out == null) throw new java.io.IOException("null OutputStream");
                out.write(pngBytes);
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            ctx.getContentResolver().update(uri, done, null, null);
            return true;
        } catch (Exception e) {
            if (uri != null) {
                try { ctx.getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
            }
            return false;
        }
    }
}
