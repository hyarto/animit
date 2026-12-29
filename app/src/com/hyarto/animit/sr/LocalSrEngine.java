package com.hyarto.animit.sr;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.res.AssetManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.SystemClock;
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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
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
 * Standalone 100% offline Snapdragon 8 Gen 3 QNN HTP v75 Mini-SR engine.
 *
 * Supports both packaging variants seamlessly:
 *  - Bundled APK (~319 MB): auto-extracts assets/sr_models/*.bin on first launch (also allows hot-swapping via SAF).
 *  - Slim APK (~23.5 MB): imports external .zip model pack or individual .bin files via SAF.
 *
 * Keeps all 3 QNN graphs resident in HTP memory across batched images (zero reload overhead)
 * and runs a 1-minute sliding-window + queue-depth Auto PowerProfile governor.
 */
final class LocalSrEngine {
    static final String MODEL_RELEASE_URL = "https://github.com/hyarto/animit/releases/tag/sr-models-025b-k20-gan-v2";

    static final int POWER_AUTO   = 0; // <=4 imgs in last 60s & low backlog -> Turbo; heavier queue -> Normal (NOM)
    static final int POWER_NORMAL = 1; // Always Normal (DCVS_VOLTAGE_VCORNER_NOM + hardware DCVS + DSP sleep)
    static final int POWER_TURBO  = 2; // Always Turbo (DCVS_VOLTAGE_VCORNER_TURBO + DSP sleep)
    static final int POWER_BURST  = 3; // Always Burst (MAX_VOLTAGE_CORNER, short peak speed)

    private static final long AUTO_WINDOW_MS = 60_000L;
    private static final int AUTO_NORMAL_RECENT_THRESHOLD = 4;  // 5th+ image within 60s -> Normal
    private static final int AUTO_NORMAL_BACKLOG_THRESHOLD = 4; // >=4 more queued ahead -> Normal

    private static final String BUNDLED_ASSET_DIR = "sr_models";
    private static final String EXT_MODEL_DIR = "sr_models_ext";
    private static final String SLOT_ENC = "enc.bin";
    private static final String SLOT_DIT = "dit.bin";
    private static final String SLOT_DEC = "dec.bin";
    private static final String META_FILE = "models_meta.json";
    private static final long IDLE_UNLOAD_MS = 120_000L;
    private static final int MAX_OUT_LONG_EDGE = 2560;
    private static final int MAX_HISTORY_JOBS = 48;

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
        final String cornerTag;

        UpscaleResult(byte[] pngBytes, int inW, int inH, int outW, int outH, int tiles,
                      int encMs, int ditMs, int decMs, int totalMs, String cornerTag) {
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
            this.cornerTag = cornerTag;
        }

        String summaryLine() {
            return String.format(Locale.US,
                    "[%s] %d×%d → %d×%d · %d tiles · %.2fs (NPU %.2fs)",
                    cornerTag, inW, inH, outW, outH, tiles,
                    totalMs / 1000.0, (encMs + ditMs + decMs) / 1000.0);
        }
    }

    static final class SrJob {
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

        volatile int status = STATUS_QUEUED;
        volatile String progressText = "排队中…";
        volatile String summary = "";
        volatile String error = null;
        volatile File srcPreviewFile;
        volatile File outPngFile;
        volatile boolean savedToGallery = false;

        SrJob(Uri srcUri, String label, float scale, boolean colorFix, boolean autoSaveGallery) {
            this.srcUri = srcUri;
            this.label = label != null && !label.isEmpty() ? label : ("img_" + id);
            this.scale = scale;
            this.colorFix = colorFix;
            this.autoSaveGallery = autoSaveGallery;
        }
    }

    private final Context appCtx;
    private final Handler ui;
    private final File workDir;
    private final File modelDir;
    private final boolean bundledVariant;
    private final String[] bundledAssetFiles;
    private final String bundledSig;

    private final ExecutorService serialExec = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
        r.run();
    }, "AnimitSrWorker"));

    private final Object nativeLock = new Object();
    private final Object powerLock = new Object();
    private final AtomicInteger pendingJobs = new AtomicInteger(0);
    private final CopyOnWriteArrayList<StateListener> listeners = new CopyOnWriteArrayList<>();
    private final ArrayList<SrJob> jobs = new ArrayList<>();
    private final ArrayDeque<Long> recentSrWindowMs = new ArrayDeque<>();

    private volatile int powerProfile = POWER_AUTO;
    private volatile boolean importing = false;
    private volatile boolean loading = false;
    private volatile String activeProgress = null;
    private volatile String lastError = null;
    private volatile String lastTimingSummary = "";

    private volatile String encLabel = "";
    private volatile String ditLabel = "";
    private volatile String decLabel = "";
    private volatile String modelArch = "";
    private volatile String savedBundledSig = "";
    private volatile boolean customOverride = false;
    private volatile boolean modelsReady = false;

    // Hardware probe telemetry (auto-detected on startup via QnnDevice_getPlatformInfo)
    private volatile boolean deviceProbed = false;
    private volatile String deviceArch = "";      // "v73", "v75", "v79", "v81", ...
    private volatile int deviceVtcmMb = 0;
    private volatile int deviceSocId = 0;
    private volatile String deviceProbeErr = null;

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
        this.workDir = new File(appCtx.getCacheDir(), "sr_jobs");
        this.workDir.mkdirs();
        this.modelDir = new File(appCtx.getNoBackupFilesDir(), EXT_MODEL_DIR);
        this.modelDir.mkdirs();
        this.bundledAssetFiles = listBundledModelAssets();
        this.bundledVariant = (bundledAssetFiles.length >= 3);
        this.bundledSig = String.join("|", bundledAssetFiles);
        refreshModelMeta();
    }

    void addListener(StateListener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(StateListener l) {
        listeners.remove(l);
    }

    boolean isBundledVariant() {
        return bundledVariant;
    }

    boolean isCustomOverride() {
        return customOverride;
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

    // --------------------------------------------------------- Hardware Probe (v73/v75/v79/v81)
    void probeDeviceAsync() {
        serialExec.execute(() -> {
            if (!LocalSrNative.isLibraryAvailable()) {
                deviceProbeErr = "libkfsr 不可用";
                deviceProbed = true;
                notifyChanged();
                return;
            }
            try {
                String libDir = appCtx.getApplicationInfo().nativeLibraryDir;
                String res = LocalSrNative.nativeProbeDevice(libDir);
                if (res != null && res.startsWith("v")) {
                    String[] parts = res.split("\\|");
                    deviceArch = parts.length > 0 ? parts[0].trim().toLowerCase(Locale.ROOT) : "";
                    deviceVtcmMb = parts.length > 1 ? parseIntSafe(parts[1]) : 0;
                    deviceSocId = parts.length > 2 ? parseIntSafe(parts[2]) : 0;
                    deviceProbeErr = null;
                } else {
                    deviceProbeErr = res != null ? res : "err:unknown";
                }
            } catch (Throwable t) {
                deviceProbeErr = "err:" + t.getClass().getSimpleName();
            } finally {
                deviceProbed = true;
                notifyChanged();
            }
        });
    }

    String getDeviceArch() {
        return deviceArch;
    }

    String getModelArch() {
        return modelArch;
    }

    boolean isModelArchMismatch() {
        return modelsReady && !deviceArch.isEmpty() && !modelArch.isEmpty() && !deviceArch.equalsIgnoreCase(modelArch);
    }

    String getDeviceChipDisplay() {
        String socProp = (Build.VERSION.SDK_INT >= 31 && Build.SOC_MODEL != null && !Build.SOC_MODEL.isEmpty())
                ? Build.SOC_MODEL : "";
        String friendly = friendlyChipName(deviceArch, deviceSocId, socProp);
        if (!deviceProbed) return "正在探测本机芯片与 Hexagon HTP 版本…";
        if (deviceArch.isEmpty()) {
            return "芯片: " + (!socProp.isEmpty() ? socProp : Build.HARDWARE)
                    + " · 未检测到高通 Hexagon HTP NPU（不支持 QNN 加速）";
        }
        String vtcmStr = deviceVtcmMb > 0 ? (" · " + deviceVtcmMb + "MB VTCM") : "";
        String vtcmWarn = (deviceVtcmMb > 0 && deviceVtcmMb < 8) ? " (VTCM<8MB可能受限)" : "";
        String packHint = modelsReady ? "" : (" → 请导入 " + deviceArch + " 模型包");
        return "本机: " + friendly + " · HTP " + deviceArch.toUpperCase(Locale.ROOT) + vtcmStr + vtcmWarn + packHint;
    }

    private static String friendlyChipName(String arch, int socId, String socModel) {
        if (socId == 43 || "SM8550".equalsIgnoreCase(socModel)) return "骁龙 8 Gen 2 (SM8550)";
        if (socId == 68 || "SM8635".equalsIgnoreCase(socModel)) return "骁龙 8s Gen 3 (SM8635)";
        if (socId == 57 || "SM8650".equalsIgnoreCase(socModel)) return "骁龙 8 Gen 3 (SM8650)";
        if (socId == 69 || "SM8750".equalsIgnoreCase(socModel)) return "骁龙 8 Elite (SM8750)";
        if (socId == 87 || "SM8850".equalsIgnoreCase(socModel)) return "骁龙 8 Elite Gen 5 (SM8850)";
        if (!socModel.isEmpty()) return socModel;
        if ("v73".equals(arch)) return "骁龙 8 Gen 2 系";
        if ("v75".equals(arch)) return "骁龙 8 Gen 3 系";
        if ("v79".equals(arch)) return "骁龙 8 Elite 系";
        if ("v81".equals(arch)) return "骁龙 8 Elite Gen 5 系";
        return "Snapdragon";
    }

    private static int parseIntSafe(String s) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return 0; }
    }

    private static String inferArchFromName(String name) {
        if (name == null) return "";
        String low = name.toLowerCase(Locale.ROOT);
        for (String a : new String[]{"v85", "v81", "v79", "v75", "v73", "v69", "v68"}) {
            if (low.contains("_" + a) || low.contains("-" + a) || low.endsWith(a + ".bin") || low.contains(a + "_")) {
                return a;
            }
        }
        return "";
    }

    // --------------------------------------------------------- PowerProfile & Auto Governor
    int getPowerProfile() {
        return powerProfile;
    }

    void setPowerProfile(int mode) {
        this.powerProfile = Math.max(POWER_AUTO, Math.min(POWER_BURST, mode));
        notifyChanged();
    }

    int getRecent1mCount() {
        synchronized (powerLock) {
            pruneRecentWindowLocked(SystemClock.elapsedRealtime());
            return recentSrWindowMs.size();
        }
    }

    int peekEffectiveCorner() {
        int mode = this.powerProfile;
        if (mode == POWER_NORMAL) return 0;
        if (mode == POWER_TURBO) return 1;
        if (mode == POWER_BURST) return 2;
        synchronized (powerLock) {
            pruneRecentWindowLocked(SystemClock.elapsedRealtime());
            int recent = recentSrWindowMs.size();
            int backlog = Math.max(0, pendingJobs.get() - 1);
            return (recent >= AUTO_NORMAL_RECENT_THRESHOLD || backlog >= AUTO_NORMAL_BACKLOG_THRESHOLD) ? 0 : 1;
        }
    }

    private int resolveEffectiveCornerForRun() {
        int mode = this.powerProfile;
        long now = SystemClock.elapsedRealtime();
        int recent;
        int backlog = Math.max(0, pendingJobs.get() - 1);
        int corner;
        synchronized (powerLock) {
            pruneRecentWindowLocked(now);
            recent = recentSrWindowMs.size();
            if (mode == POWER_NORMAL) corner = 0;
            else if (mode == POWER_TURBO) corner = 1;
            else if (mode == POWER_BURST) corner = 2;
            else corner = (recent >= AUTO_NORMAL_RECENT_THRESHOLD || backlog >= AUTO_NORMAL_BACKLOG_THRESHOLD) ? 0 : 1;
            recentSrWindowMs.addLast(now);
        }
        Log.i("LocalSrProf", String.format(Locale.US,
                "POWER_DECISION profile=%s -> corner=%s (recent1m=%d backlog=%d)",
                powerProfileName(mode), cornerShortName(corner), recent, backlog));
        return corner;
    }

    private void pruneRecentWindowLocked(long nowMs) {
        long cutoff = nowMs - AUTO_WINDOW_MS;
        while (!recentSrWindowMs.isEmpty() && recentSrWindowMs.peekFirst() < cutoff) {
            recentSrWindowMs.removeFirst();
        }
    }

    static String powerProfileName(int mode) {
        switch (mode) {
            case POWER_NORMAL: return "平衡";
            case POWER_TURBO:  return "Turbo";
            case POWER_BURST:  return "Burst";
            default:           return "自动";
        }
    }

    static String cornerShortName(int corner) {
        if (corner == 0) return "平衡";
        if (corner == 2) return "Burst";
        return "Turbo";
    }

    String getPowerChipText() {
        int mode = this.powerProfile;
        if (mode == POWER_AUTO) {
            return "功耗: 自动(" + cornerShortName(peekEffectiveCorner()) + ")";
        }
        return "功耗: " + powerProfileName(mode);
    }

    String getPowerDetailLine() {
        int mode = this.powerProfile;
        int recent = getRecent1mCount();
        int backlog = Math.max(0, pendingJobs.get() - 1);
        if (mode == POWER_AUTO) {
            int eff = peekEffectiveCorner();
            if (eff == 0) {
                return "功耗策略: 自动 → 平衡 NOM（近1分 " + recent + " 张 / 待处理 " + backlog + "，低温省电）";
            }
            return "功耗策略: 自动 → Turbo（近1分 " + recent + " 张，≥5张自动降平衡）";
        } else if (mode == POWER_NORMAL) {
            return "功耗策略: 固定平衡 NOM（温控优先，允许 DSP 间隙休眠）";
        } else if (mode == POWER_TURBO) {
            return "功耗策略: 固定 Turbo（~2.5s，快且温和）";
        }
        return "功耗策略: 固定 Burst 满血（~2.3s 极限速度，高负载发热较高）";
    }

    String getModelStatusLine() {
        File enc = new File(modelDir, SLOT_ENC);
        File dit = new File(modelDir, SLOT_DIT);
        File dec = new File(modelDir, SLOT_DEC);
        if (enc.isFile() && dit.isFile() && dec.isFile()) {
            long totalMb = (enc.length() + dit.length() + dec.length()) / (1024L * 1024L);
            String archTag = !modelArch.isEmpty() ? ("[" + modelArch.toUpperCase(Locale.ROOT) + "] ") : "";
            String srcTag = (bundledVariant && !customOverride) ? "内置已就绪" : "已导入";
            String base = srcTag + " " + archTag + "(" + totalMb + " MB): " + shortenModelName(ditLabel, "DiT")
                    + " + " + shortenModelName(encLabel, "Enc")
                    + " + " + shortenModelName(decLabel, "Dec");
            if (isModelArchMismatch()) {
                return "⚠️ 模型架构不匹配！已导入 " + modelArch + "，但本机为 " + deviceArch + "（请导入 " + deviceArch + " 模型包）";
            }
            return base;
        }
        if (bundledVariant) {
            return "正在准备内置 NPU 模型（首次启动自动解压）…";
        }
        String rec = !deviceArch.isEmpty() ? ("（本机请导入 " + deviceArch + " 模型包 .zip）") : "（点下方「导入模型」载入 .zip / .bin）";
        StringBuilder miss = new StringBuilder("未就绪 · 缺少: ");
        boolean first = true;
        if (!enc.isFile()) { miss.append("Enc"); first = false; }
        if (!dit.isFile()) { if (!first) miss.append("/"); miss.append("DiT"); first = false; }
        if (!dec.isFile()) { if (!first) miss.append("/"); miss.append("Dec"); }
        return miss.append(rec).toString();
    }

    // --------------------------------------------------------- Bundled & External Model Management
    /** Auto-extracts APK-bundled QNN .bin models on first launch (no-op on slim APK or if already extracted). */
    void ensureBundledModelsExtractedAsync() {
        if (!bundledVariant) return;
        boolean needExtract = !modelsReady || (!customOverride && !bundledSig.equals(savedBundledSig));
        if (!needExtract) return;
        restoreBundledModelsAsync(null);
    }

    void restoreBundledModelsAsync(ImportCallback cb) {
        if (!bundledVariant) {
            if (cb != null) ui.post(() -> cb.onResult(false, "当前为轻量外置版 APK，无内置模型"));
            return;
        }
        ui.removeCallbacks(idleUnloadTick);
        pendingJobs.incrementAndGet();
        importing = true;
        activeProgress = "正在解压内置 NPU 模型…";
        notifyChanged();

        serialExec.execute(() -> {
            String errMsg = null;
            int extracted = 0;
            try {
                synchronized (nativeLock) {
                    if (LocalSrNative.isLibraryAvailable() && LocalSrNative.nativeIsLoaded()) {
                        LocalSrNative.nativeRelease();
                    }
                    AssetManager am = appCtx.getAssets();
                    String detectedArch = "";
                    for (int i = 0; i < bundledAssetFiles.length; i++) {
                        String fname = bundledAssetFiles[i];
                        String a = inferArchFromName(fname);
                        if (!a.isEmpty()) detectedArch = a;
                        String slot = classifySlot(fname, -1L);
                        if (slot == null) continue;
                        activeProgress = "解压内置模型 (" + (extracted + 1) + "/3): " + shortenModelName(fname, slot) + "…";
                        notifyChanged();
                        try (InputStream in = am.open(BUNDLED_ASSET_DIR + "/" + fname)) {
                            copyStreamToSlot(in, slot, fname);
                            extracted++;
                        }
                    }
                    modelArch = !detectedArch.isEmpty() ? detectedArch : "v75";
                    customOverride = false;
                    savedBundledSig = bundledSig;
                    saveModelMeta();
                    refreshModelMeta();
                }
            } catch (Throwable t) {
                errMsg = "内置模型解压失败: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
                lastError = errMsg;
            } finally {
                importing = false;
                activeProgress = null;
                pendingJobs.decrementAndGet();
                notifyChanged();
            }
            final boolean ok = modelsReady && errMsg == null;
            final String msg = ok ? ("内置 NPU 模型已就绪 (" + extracted + " 段)") : (errMsg != null ? errMsg : "内置模型不完整");
            if (cb != null) ui.post(() -> cb.onResult(ok, msg));
        });
    }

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
                    String detectedArch = "";
                    for (Uri uri : uris) {
                        String name = queryDisplayName(cr, uri);
                        String aFromUri = inferArchFromName(name);
                        if (!aFromUri.isEmpty()) detectedArch = aFromUri;
                        boolean isZip = isZipUri(cr, uri, name);
                        if (isZip) {
                            try (InputStream rawIn = cr.openInputStream(uri);
                                 ZipInputStream zin = new ZipInputStream(new BufferedInputStream(rawIn, 262144))) {
                                ZipEntry ze;
                                while ((ze = zin.getNextEntry()) != null) {
                                    if (ze.isDirectory()) continue;
                                    String ename = baseName(ze.getName());
                                    if ("pack_manifest.json".equalsIgnoreCase(ename)) {
                                        try {
                                            ByteArrayOutputStream mbo = new ByteArrayOutputStream();
                                            byte[] mb = new byte[4096];
                                            int mn;
                                            while ((mn = zin.read(mb)) > 0) mbo.write(mb, 0, mn);
                                            JSONObject mo = new JSONObject(mbo.toString("UTF-8"));
                                            String ma = mo.optString("arch", "").trim().toLowerCase(Locale.ROOT);
                                            if (!ma.isEmpty()) detectedArch = ma;
                                        } catch (Exception ignored) {
                                        }
                                        continue;
                                    }
                                    if (!ename.toLowerCase(Locale.ROOT).endsWith(".bin")) continue;
                                    String aFromBin = inferArchFromName(ename);
                                    if (!aFromBin.isEmpty()) detectedArch = aFromBin;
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
                    if (importedCount > 0) {
                        modelArch = !detectedArch.isEmpty() ? detectedArch : "v75";
                        customOverride = true;
                        saveModelMeta();
                    }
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
                if (isModelArchMismatch()) {
                    msg = "⚠️ 已导入 " + modelArch + " 模型，但本机为 HTP " + deviceArch + "！请下载 " + deviceArch + " 模型包";
                } else {
                    msg = "已导入 " + importedCount + " 个 " + modelArch.toUpperCase(Locale.ROOT)
                            + " 模型 (" + String.join("/", importedSlots) + ")"
                            + (modelsReady ? " · 本地 NPU 已就绪！" : " · 还差其余分段");
                }
            } else {
                msg = errMsg != null ? errMsg : "未在所选文件中找到有效 .bin 模型";
            }
            if (cb != null) ui.post(() -> cb.onResult(ok, msg));
        });
    }

    // --------------------------------------------------------- Batch Job Queue
    synchronized List<SrJob> getJobsSnapshot() {
        return new ArrayList<>(jobs);
    }

    synchronized int countUnsavedDoneJobs() {
        int c = 0;
        for (SrJob j : jobs) {
            if (j.status == SrJob.STATUS_DONE && !j.savedToGallery && j.outPngFile != null && j.outPngFile.isFile()) {
                c++;
            }
        }
        return c;
    }

    synchronized void clearFinishedJobs() {
        for (int i = jobs.size() - 1; i >= 0; i--) {
            int st = jobs.get(i).status;
            if (st == SrJob.STATUS_DONE || st == SrJob.STATUS_FAILED) {
                SrJob j = jobs.remove(i);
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

    /** Enqueues a local image into the hot resident NPU queue (models stay loaded across entire batch). */
    SrJob enqueueImage(Uri uri, String displayName, float scale, boolean colorFix, boolean autoSaveGallery) {
        SrJob job = new SrJob(uri, displayName, scale, colorFix, autoSaveGallery);
        synchronized (this) {
            jobs.add(0, job);
            while (jobs.size() > MAX_HISTORY_JOBS) {
                SrJob old = jobs.remove(jobs.size() - 1);
                if (old.srcPreviewFile != null) old.srcPreviewFile.delete();
                if (old.outPngFile != null) old.outPngFile.delete();
            }
        }
        ui.removeCallbacks(idleUnloadTick);
        pendingJobs.incrementAndGet();
        notifyChanged();

        serialExec.execute(() -> {
            try {
                runJob(job);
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

    void saveAllUnsavedToGalleryAsync(ImportCallback cb) {
        final List<SrJob> snap = getJobsSnapshot();
        Executors.newSingleThreadExecutor().execute(() -> {
            int saved = 0;
            for (SrJob j : snap) {
                if (j.status == SrJob.STATUS_DONE && !j.savedToGallery && j.outPngFile != null && j.outPngFile.isFile()) {
                    try {
                        byte[] bytes = readAllBytes(j.outPngFile);
                        if (savePngToGallery(appCtx, j.label, bytes)) {
                            j.savedToGallery = true;
                            j.progressText = "完成 · 已存相册";
                            saved++;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
            notifyChanged();
            final int totalSaved = saved;
            if (cb != null) {
                ui.post(() -> cb.onResult(totalSaved > 0,
                        totalSaved > 0 ? ("已批量保存 " + totalSaved + " 张到 Pictures/AnimitSR") : "没有待保存的完成项"));
            }
        });
    }

    /** 3-corner NPU benchmark (Normal / Turbo / Burst, 544x960->1088x1920) + lossless PNG decode check. */
    void runBenchmarkAsync(ProgressCallback doneCb) {
        if (!modelsReady && !bundledVariant) {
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
                int[] corners = new int[]{0, 1, 2};
                String[] names = new String[]{"平衡(NOM)", "Turbo", "Burst(满血)"};
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DEFAULT);
                for (int i = 0; i < corners.length; i++) {
                    final String nm = names[i];
                    activeProgress = "NPU 测速 " + (i + 1) + "/" + corners.length + " (" + nm + ")…";
                    notifyChanged();
                    Log.i("LocalSrProf", "=== BENCH CASE " + nm + " ===");
                    UpscaleResult r = runLocalOnBitmapWithCorner(synth, 2.0f, true, null, corners[i]);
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
                LocalSrNative.nativeSetProfConfig(peekEffectiveCorner(), 0);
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

    private void runJob(SrJob job) {
        job.status = SrJob.STATUS_RUNNING;
        job.progressText = "解码原图…";
        activeProgress = "解码 " + job.label + "…";
        notifyChanged();

        Bitmap srcBmp = decodeUriBitmap(job.srcUri);
        if (srcBmp == null) {
            job.status = SrJob.STATUS_FAILED;
            job.error = "无法读取图片";
            job.progressText = job.error;
            lastError = job.error;
            notifyChanged();
            return;
        }

        Bitmap workBmp = capInputForOutputLimit(srcBmp, job.scale, MAX_OUT_LONG_EDGE);
        if (workBmp != srcBmp) srcBmp.recycle();

        try {
            // Save lightweight JPEG/PNG preview for instant Before/After toggle
            File srcFile = new File(workDir, "src_" + job.id + ".jpg");
            saveBitmapJpeg(workBmp, srcFile);
            job.srcPreviewFile = srcFile;

            int corner = resolveEffectiveCornerForRun();
            UpscaleResult res = runLocalOnBitmapWithCorner(workBmp, job.scale, job.colorFix, p -> {
                job.progressText = p;
                activeProgress = p;
                notifyChanged();
            }, corner);

            if (res == null || res.pngBytes == null) {
                job.status = SrJob.STATUS_FAILED;
                job.error = lastError != null ? lastError : "NPU 超分失败";
                job.progressText = job.error;
                notifyChanged();
                return;
            }

            File outFile = new File(workDir, "sr_" + job.id + ".png");
            writeAtomic(outFile, res.pngBytes);
            job.outPngFile = outFile;
            job.summary = res.summaryLine();

            if (job.autoSaveGallery) {
                job.savedToGallery = savePngToGallery(appCtx, job.label, res.pngBytes);
            }

            job.status = SrJob.STATUS_DONE;
            job.progressText = job.savedToGallery ? "完成 · 已存相册" : "完成";
            notifyChanged();
        } catch (Throwable t) {
            job.status = SrJob.STATUS_FAILED;
            job.error = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
            job.progressText = job.error;
            lastError = job.error;
            notifyChanged();
        } finally {
            workBmp.recycle();
        }
    }

    private UpscaleResult runLocalOnBitmapWithCorner(
            Bitmap srcBmp, float scale, boolean colorFix, ProgressCallback progCb, int cornerMode) {
        if (!LocalSrNative.isLibraryAvailable()) {
            lastError = "当前设备不支持 libkfsr.so (" + LocalSrNative.getLibraryError() + ")";
            return null;
        }
        synchronized (nativeLock) {
            File enc = new File(modelDir, SLOT_ENC);
            File dit = new File(modelDir, SLOT_DIT);
            File dec = new File(modelDir, SLOT_DEC);
            if (!enc.isFile() || !dit.isFile() || !dec.isFile()) {
                lastError = bundledVariant ? "内置模型尚未解压完成，请稍候" : "请先导入本地 SR 模型包 (.zip / .bin)";
                return null;
            }
            if (isModelArchMismatch()) {
                lastError = "模型架构不匹配：当前模型为 " + modelArch + "，本机是 HTP " + deviceArch + "，请导入 " + deviceArch + " 模型包";
                return null;
            }

            LocalSrNative.nativeSetProfConfig(cornerMode, 0);
            String cornerTag = cornerShortName(cornerMode);

            if (!LocalSrNative.nativeIsLoaded()) {
                loading = true;
                String loadMsg = "正在加载 QNN 模型到 NPU…";
                activeProgress = loadMsg;
                if (progCb != null) progCb.onProgress(loadMsg);
                notifyChanged();
                try {
                    String libDir = appCtx.getApplicationInfo().nativeLibraryDir;
                    String initErr = LocalSrNative.nativeInit(
                            libDir, enc.getAbsolutePath(), dit.getAbsolutePath(), dec.getAbsolutePath());
                    if (initErr != null) {
                        lastError = "NPU 初始化失败: " + initErr;
                        return null;
                    }
                } finally {
                    loading = false;
                }
            }

            int sw = srcBmp.getWidth();
            int sh = srcBmp.getHeight();
            int dw = Math.max(64, Math.round(sw * scale));
            int dh = Math.max(64, Math.round(sh * scale));
            int[] stats = new int[12];

            long tAll0 = System.nanoTime();
            long tRgbIn0 = System.nanoTime();
            byte[] srcRgb = bitmapToRgbBytes(srcBmp);
            int rgbInMs = (int) ((System.nanoTime() - tRgbIn0) / 1_000_000L);
            byte[] outRgb = new byte[dw * dh * 3];

            if (progCb != null) progCb.onProgress("NPU[" + cornerTag + "] 推理中…");
            activeProgress = "NPU[" + cornerTag + "] 超分中…";
            notifyChanged();

            long tJni0 = System.nanoTime();
            String err = LocalSrNative.nativeUpscaleRgb(
                    srcRgb, sw, sh, scale, colorFix, outRgb, stats,
                    (done, total) -> {
                        String p = cornerTag + " tile " + done + "/" + total;
                        activeProgress = "NPU 超分 (" + p + ")";
                        if (progCb != null) progCb.onProgress(p);
                        notifyChanged();
                    }
            );
            int jniWallMs = (int) ((System.nanoTime() - tJni0) / 1_000_000L);
            if (err != null) {
                lastError = "NPU 推理失败: " + err;
                return null;
            }

            if (progCb != null) progCb.onProgress("极速编码 PNG…");
            long tPng0 = System.nanoTime();
            byte[] pngBytes = LocalSrNative.nativeEncodeRgbToPng(outRgb, dw, dh);
            if (pngBytes == null) {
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
                    "JAVA_PROF [%s] %dx%d->%dx%d tiles=%d | wall=%dms | rgbIn=%d jni=%d [NPU=%d(e=%d d=%d p=%d) bic=%d io=%d blend=%d cf=%d perfRc=0x%x] fastPng=%d (%dKB)",
                    cornerTag, sw, sh, stats[0], stats[1], stats[2], wallTotalMs,
                    rgbInMs, jniWallMs, (stats[3] + stats[4] + stats[5]),
                    stats[3], stats[4], stats[5], stats[7], stats[8], stats[9], stats[10], stats[11],
                    pngEncMs, pngBytes.length / 1024));

            lastTimingSummary = String.format(Locale.US,
                    "[%s] %d×%d→%d×%d · 总%.2fs | NPU %.2fs | PNG %.2fs",
                    cornerTag, sw, sh, stats[0], stats[1], wallTotalMs / 1000.0,
                    (stats[3] + stats[4] + stats[5]) / 1000.0, pngEncMs / 1000.0);
            lastError = null;
            return new UpscaleResult(
                    pngBytes, sw, sh, stats[0], stats[1], stats[2],
                    stats[3], stats[4], stats[5], wallTotalMs, cornerTag);
        }
    }

    // --------------------------------------------------------- File & Asset Helpers
    private String[] listBundledModelAssets() {
        try {
            String[] raw = appCtx.getAssets().list(BUNDLED_ASSET_DIR);
            if (raw == null || raw.length == 0) return new String[0];
            ArrayList<String> bins = new ArrayList<>();
            for (String s : raw) {
                if (s != null && s.toLowerCase(Locale.ROOT).endsWith(".bin")) bins.add(s);
            }
            String[] arr = bins.toArray(new String[0]);
            Arrays.sort(arr);
            return arr;
        } catch (Throwable ignored) {
            return new String[0];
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
                if (mb - lastReportMb >= 48L) {
                    lastReportMb = mb;
                    activeProgress = "写入 " + shortenModelName(origName, slot) + " (" + mb + " MB)…";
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
            o.put("model_arch", modelArch);
            o.put("bundled_sig", savedBundledSig);
            o.put("custom_override", customOverride);
            writeAtomic(new File(modelDir, META_FILE), o.toString().getBytes("UTF-8"));
        } catch (Exception ignored) {
        }
    }

    private void refreshModelMeta() {
        File mf = new File(modelDir, META_FILE);
        if (mf.isFile()) {
            try {
                byte[] b = readAllBytes(mf);
                JSONObject o = new JSONObject(new String(b, "UTF-8"));
                encLabel = o.optString("enc", encLabel);
                ditLabel = o.optString("dit", ditLabel);
                decLabel = o.optString("dec", decLabel);
                modelArch = o.optString("model_arch", modelArch);
                savedBundledSig = o.optString("bundled_sig", savedBundledSig);
                customOverride = o.optBoolean("custom_override", customOverride);
            } catch (Exception ignored) {
            }
        }
        File enc = new File(modelDir, SLOT_ENC);
        File dit = new File(modelDir, SLOT_DIT);
        File dec = new File(modelDir, SLOT_DEC);
        modelsReady = enc.isFile() && enc.length() > 1024L
                && dit.isFile() && dit.length() > 1024L
                && dec.isFile() && dec.length() > 1024L;
        if (modelsReady && modelArch.isEmpty()) {
            String inferred = inferArchFromName(ditLabel);
            modelArch = !inferred.isEmpty() ? inferred : "v75";
        }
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
        if (s.contains("025b_k20_gan")) return "0.25B-K20-GAN";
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
        int idx = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
        return idx >= 0 ? path.substring(idx + 1) : path;
    }

    static String queryDisplayName(ContentResolver cr, Uri uri) {
        try (Cursor c = cr.query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.isEmpty()) return n;
            }
        } catch (Exception ignored) {
        }
        String seg = uri != null ? uri.getLastPathSegment() : null;
        return seg != null ? baseName(seg) : "image";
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

    private static void saveBitmapJpeg(Bitmap bmp, File dst) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream(128 * 1024);
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, bo);
        writeAtomic(dst, bo.toByteArray());
    }

    static byte[] readAllBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.min(f.length(), 16 * 1024 * 1024))) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    static void writeAtomic(File target, byte[] data) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(data);
            }
            tmp.delete();
        }
    }

    static boolean savePngToGallery(Context ctx, String label, byte[] pngBytes) {
        if (pngBytes == null || pngBytes.length == 0) return false;
        String safe = (label == null ? "sr" : label).replaceAll("[^a-zA-Z0-9._-]", "_");
        int dot = safe.lastIndexOf('.');
        if (dot > 0) safe = safe.substring(0, dot);
        if (safe.length() > 32) safe = safe.substring(0, 32);
        String name = "animit_sr_" + System.currentTimeMillis() + "_" + safe + "_2x.png";
        Uri uri = null;
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, name);
            cv.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AnimitSR");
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
