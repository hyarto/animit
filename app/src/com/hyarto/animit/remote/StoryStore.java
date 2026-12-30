package com.hyarto.animit.remote;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.text.TextUtils;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Process-wide singleton (owned by AnimitApp) managing Lyra Story Theater episodes,
 * automatic LAN / HuggingFace remote catalog sync with ETag + (created_at, ep_id) cursor,
 * streaming tar downloads that early-abort before heavy raw/ PNGs, watched/panel tracking,
 * and star-protected local cache persistence.
 */
final class StoryStore {
    static final int ACTIVE_SOURCE_OFFLINE = 0;
    static final int ACTIVE_SOURCE_LAN = 1;
    static final int ACTIVE_SOURCE_HF = 2;

    static final String HF_SCHEME = "hf://";

    interface Listener {
        void onStoryStoreChanged();
    }

    interface BitmapCallback {
        void onBitmap(Bitmap bmp);
    }

    interface EpisodeCallback {
        void onResult(EpisodeData ep, String error);
    }

    interface FileCallback {
        void onFile(File file);
    }

    static final class PresetInfo {
        final String id;
        final String label;
        final String kind;
        final String theme;

        PresetInfo(String id, String label, String kind, String theme) {
            this.id = id;
            this.label = label;
            this.kind = kind;
            this.theme = theme;
        }
    }

    static final class PanelData {
        int idx;
        String framing = "";
        String speaker = "Lyra";
        String dialogue = "";
        String speech = "";
        String mood = "warm";
        String status = "pending";
        String imageUrl = "";
        String imageFile = "";
        String audioUrl = "";
        String audioFile = "";
        int width;
        int height;
        boolean srApplied;
        String srNpuMs = "";
        double audioDurS;
    }

    static final class EpisodeData {
        String id = "";
        String title = "";
        String preset = "lyra_philosophy";
        String kind = "essay";
        String author = "";
        String theme = "";
        String summary = "";
        String takeaway = "";
        String status = "queued";
        String stageDetail = "";
        String error = "";
        int panelCount = 4;
        int readyPanels = 0;
        int srPanels = 0;
        int audioPanels = 0;
        boolean hasAudio = false;
        String coverUrl = "";
        String bundleUrl = "";
        long bundleBytes = 0;
        boolean hfArchived = false;
        String hfPath = "";
        int episodeNum = 1;
        boolean starred = false;
        String backend = "";
        String llmModel = "";
        double createdAt = 0.0;
        final List<PanelData> panels = new ArrayList<>();

        boolean isActive() {
            return "queued".equals(status) || "scripting".equals(status)
                    || "encoding".equals(status) || "rendering".equals(status)
                    || "sr".equals(status);
        }

        boolean isReady() {
            return "ready".equals(status) && (readyPanels > 0 || panelCount > 0);
        }

        boolean isLyraAuthored() {
            return author != null && author.toLowerCase(Locale.US).contains("lyra");
        }

        boolean isRemoteHfOnly() {
            return bundleUrl != null && bundleUrl.startsWith(HF_SCHEME);
        }
    }

    static final class CacheStats {
        int clearableWatchedCount;
        long clearableWatchedBytes;
        int clearableUnstarredCount;
        long clearableUnstarredBytes;
        int protectedStarCount;
        int totalOfflineCount;
    }

    static final class ClearResult {
        int clearedCount;
        long freedBytes;
        int protectedStarCount;
    }

    private final Context appCtx;
    private final AppPrefs prefs;
    private final Handler ui;
    private final SharedPreferences sp;
    private final ExecutorService ioPool = Executors.newFixedThreadPool(3);
    private final ExecutorService bundlePool = Executors.newSingleThreadExecutor();
    private final File mediaCacheDir;
    private final File bundlesDir;
    private final File hfIndexCacheFile;
    private final LruCache<String, Bitmap> memCache;

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<PresetInfo> presets = new ArrayList<>();
    private final List<EpisodeData> episodes = new ArrayList<>();
    private final Set<String> watchedIds = new HashSet<>();
    private final Set<String> clearedWatchedIds = new HashSet<>();
    private final Set<String> starredIds = new HashSet<>();
    private final Set<String> activeDownloads = Collections.synchronizedSet(new HashSet<>());
    private final Map<String, Long> downloadRetryAfterMs = Collections.synchronizedMap(new HashMap<>());
    private final Map<String, Integer> downloadFailCounts = Collections.synchronizedMap(new HashMap<>());

    private volatile boolean offlineMode = false;
    private volatile int activeSource = ACTIVE_SOURCE_OFFLINE;
    private volatile String activeHfHost = "";
    private volatile boolean lastHfNotModified = false;
    private volatile int lastHfNewCount = 0;
    private volatile String lastSyncError = "";
    private volatile String lastDownloadError = "";

    private static final class DownloadOutcome {
        final boolean ok;
        final boolean notFound;
        final String error;
        DownloadOutcome(boolean ok, boolean notFound, String error) {
            this.ok = ok;
            this.notFound = notFound;
            this.error = error == null ? "" : error;
        }
    }
    private volatile boolean audioAutoPlay = true;
    private volatile boolean sortOldestFirst = false;

    StoryStore(Context appCtx, AppPrefs prefs, Handler ui) {
        this.appCtx = appCtx.getApplicationContext();
        this.prefs = prefs;
        this.ui = ui;
        this.sp = this.appCtx.getSharedPreferences("animit_story_theater", Context.MODE_PRIVATE);
        this.audioAutoPlay = sp.getBoolean("audio_autoplay", true);
        this.sortOldestFirst = sp.getBoolean("story_oldest_first", false);

        Set<String> sw = sp.getStringSet("watched_ids", null);
        if (sw != null) watchedIds.addAll(sw);
        Set<String> sc = sp.getStringSet("cleared_watched_ids", null);
        if (sc != null) clearedWatchedIds.addAll(sc);
        Set<String> ss = sp.getStringSet("starred_ids", null);
        if (ss != null) starredIds.addAll(ss);

        this.mediaCacheDir = new File(this.appCtx.getCacheDir(), "story_media");
        if (!mediaCacheDir.exists()) mediaCacheDir.mkdirs();
        this.bundlesDir = new File(this.appCtx.getFilesDir(), "story_bundles");
        if (!bundlesDir.exists()) bundlesDir.mkdirs();
        this.hfIndexCacheFile = new File(this.appCtx.getFilesDir(), "story_hf_index.jsonl");

        int maxKb = (int) Math.min(32 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 8L);
        this.memCache = new LruCache<String, Bitmap>(Math.max(8 * 1024, maxKb)) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };

        seedDefaultPresets();
        // Seed list immediately from offline bundles + cached HF catalog so cold start has instant UI
        episodes.addAll(buildOfflineUnion(readCachedHfCatalog()));
    }

    private void seedDefaultPresets() {
        presets.clear();
        presets.add(new PresetInfo("lyra_philosophy", "🏛️ 哲学随想", "essay", ""));
        presets.add(new PresetInfo("lyra_literature", "📖 文学切片", "essay", ""));
        presets.add(new PresetInfo("lyra_curiosity", "🔬 硬核冷知识", "essay", ""));
        presets.add(new PresetInfo("lyra_cinema", "🎞️ 电影与美学", "essay", ""));
        presets.add(new PresetInfo("lyra_cozy", "🌙 星夜书房", "story", ""));
        presets.add(new PresetInfo("lyra_jirai", "🎀 地雷系约会", "story", ""));
        presets.add(new PresetInfo("lyra_sunlit", "☀️ 阳光衣橱", "story", ""));
        presets.add(new PresetInfo("lyra_random", "🎲 思想盲盒", "essay", ""));
    }

    void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        ui.post(() -> {
            for (Listener l : listeners) {
                try { l.onStoryStoreChanged(); } catch (Throwable ignored) {}
            }
        });
    }

    // --------------------------------------------------------- Accessors
    boolean isAudioAutoPlay() { return audioAutoPlay; }

    boolean isSortOldestFirst() { return sortOldestFirst; }

    void setSortOldestFirst(boolean oldestFirst) {
        this.sortOldestFirst = oldestFirst;
        sp.edit().putBoolean("story_oldest_first", oldestFirst).apply();
        notifyListeners();
    }

    void setAudioAutoPlay(boolean on) {
        audioAutoPlay = on;
        sp.edit().putBoolean("audio_autoplay", on).apply();
    }

    boolean isOfflineMode() { return offlineMode; }

    int getActiveSource() { return activeSource; }

    boolean isHfRemoteMode() { return activeSource == ACTIVE_SOURCE_HF; }

    String getActiveHfHost() { return activeHfHost; }

    boolean isLastHfNotModified() { return lastHfNotModified; }

    int getLastHfNewCount() { return lastHfNewCount; }

    double getHfCursorTs() {
        return Double.longBitsToDouble(sp.getLong("hf_cursor_ts_bits", 0L));
    }

    private void updateHfCursorTs(double maxCreatedAt) {
        if (maxCreatedAt <= 0.0) return;
        double cur = getHfCursorTs();
        if (maxCreatedAt > cur) {
            sp.edit().putLong("hf_cursor_ts_bits", Double.doubleToRawLongBits(maxCreatedAt)).apply();
        }
    }

    void clearDownloadBackoff() {
        downloadRetryAfterMs.clear();
        downloadFailCounts.clear();
        lastDownloadError = "";
    }

    int getCoolingDownDownloadCount() {
        long now = System.currentTimeMillis();
        int c = 0;
        synchronized (downloadRetryAfterMs) {
            for (Long until : downloadRetryAfterMs.values()) {
                if (until != null && now < until) c++;
            }
        }
        return c;
    }

    String getLastDownloadError() {
        return lastDownloadError;
    }

    void manualRefreshEpisodes() {
        clearDownloadBackoff();
        refreshEpisodes();
    }

    void resetHfCursorAndRefresh() {
        clearDownloadBackoff();
        sp.edit()
                .remove("hf_index_etag")
                .remove("hf_index_repo")
                .remove("hf_cursor_ts_bits")
                .apply();
        refreshEpisodes();
    }

    String getStatusSummaryLine() {
        int total = getEpisodeCount();
        int offline = getOfflineCount();
        int cd = getCoolingDownDownloadCount();
        String cdNote = cd > 0
                ? (" · 暂缓 " + cd + " 集" + (TextUtils.isEmpty(lastDownloadError) ? "" : (" (" + lastDownloadError + ")")))
                : "";
        if (activeSource == ACTIVE_SOURCE_LAN) {
            return "局域网直连 · 共 " + total + " 集 · 本地离线 " + offline + " 集" + cdNote;
        }
        if (activeSource == ACTIVE_SOURCE_HF) {
            String host = TextUtils.isEmpty(activeHfHost) ? "HF" : activeHfHost;
            String etagNote = lastHfNotModified ? "ETag 命中 0B"
                    : (lastHfNewCount > 0 ? ("新发现 " + lastHfNewCount + " 集") : "目录已同步");
            return "HF 远程 (" + host + ") · " + etagNote + " · 离线 " + offline + "/" + total + cdNote;
        }
        if (!TextUtils.isEmpty(lastSyncError)) {
            return "离线模式 · 本地 " + offline + " 集 · " + lastSyncError;
        }
        return "离线模式 · 本地已缓存 " + offline + " 集";
    }

    int getSavedPanelIdx(String epId) {
        if (TextUtils.isEmpty(epId)) return 0;
        return Math.max(0, sp.getInt("panel_pos_" + epId, 0));
    }

    void savePanelIdx(String epId, int idx) {
        if (TextUtils.isEmpty(epId)) return;
        if (idx <= 0) {
            sp.edit().remove("panel_pos_" + epId).apply();
        } else {
            sp.edit().putInt("panel_pos_" + epId, idx).apply();
        }
    }

    synchronized List<PresetInfo> getPresetsSnapshot() {
        return new ArrayList<>(presets);
    }

    synchronized List<EpisodeData> getEpisodesSnapshot() {
        return new ArrayList<>(episodes);
    }

    synchronized EpisodeData findEpisode(String epId) {
        if (TextUtils.isEmpty(epId)) return null;
        for (EpisodeData e : episodes) {
            if (epId.equals(e.id)) return e;
        }
        return null;
    }

    synchronized int getEpisodeCount() {
        return episodes.size();
    }

    synchronized int getUnwatchedReadyCount() {
        int c = 0;
        for (EpisodeData ep : episodes) {
            if (ep.isReady() && !watchedIds.contains(ep.id)) c++;
        }
        return c;
    }

    synchronized int getStarredCount() {
        int c = 0;
        for (EpisodeData ep : episodes) {
            if (isStarred(ep.id)) c++;
        }
        return c;
    }

    synchronized int getOfflineCount() {
        int c = 0;
        for (EpisodeData ep : episodes) {
            if (isBundleCached(ep.id)) c++;
        }
        return c;
    }

    synchronized boolean hasActiveEpisode() {
        for (EpisodeData ep : episodes) {
            if (ep.isActive()) return true;
        }
        return false;
    }

    int getDownloadingCount() {
        return activeDownloads.size();
    }

    boolean isDownloading(String epId) {
        return !TextUtils.isEmpty(epId) && activeDownloads.contains(epId);
    }

    synchronized boolean isWatched(String epId) {
        return !TextUtils.isEmpty(epId) && watchedIds.contains(epId);
    }

    synchronized boolean isStarred(String epId) {
        if (TextUtils.isEmpty(epId)) return false;
        if (starredIds.contains(epId)) return true;
        for (EpisodeData e : episodes) {
            if (epId.equals(e.id) && e.starred) return true;
        }
        return false;
    }

    synchronized void markWatched(String epId) {
        if (TextUtils.isEmpty(epId)) return;
        if (watchedIds.add(epId)) {
            sp.edit().putStringSet("watched_ids", new HashSet<>(watchedIds)).apply();
            notifyListeners();
        }
    }

    synchronized void markUnwatched(String epId) {
        if (TextUtils.isEmpty(epId)) return;
        watchedIds.remove(epId);
        clearedWatchedIds.remove(epId);
        sp.edit()
                .putStringSet("watched_ids", new HashSet<>(watchedIds))
                .putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds))
                .apply();
        notifyListeners();
    }

    // --------------------------------------------------------- Bundle Storage & Cache Stats
    File bundleDirFor(String epId) {
        return new File(bundlesDir, epId);
    }

    boolean isBundleCached(String epId) {
        if (TextUtils.isEmpty(epId)) return false;
        File dir = bundleDirFor(epId);
        return new File(dir, ".ready").isFile() && new File(dir, "episode.json").isFile();
    }

    long bundleDirBytes(File dir) {
        if (dir == null || !dir.exists()) return 0;
        long total = 0;
        File[] files = dir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f.isDirectory()) total += bundleDirBytes(f);
                else total += f.length();
            }
        }
        return total;
    }

    long getBundleBytes(String epId) {
        return isBundleCached(epId) ? bundleDirBytes(bundleDirFor(epId)) : 0;
    }

    File resolveLocalPanelImage(String epId, PanelData p) {
        if (TextUtils.isEmpty(epId) || p == null) return null;
        File dir = bundleDirFor(epId);
        if (!TextUtils.isEmpty(p.imageFile)) {
            File f = new File(dir, p.imageFile);
            if (f.isFile()) return f;
        }
        if (!TextUtils.isEmpty(p.imageUrl)) {
            String base = p.imageUrl.substring(p.imageUrl.lastIndexOf('/') + 1);
            File f = new File(dir, base);
            if (f.isFile()) return f;
        }
        if (p.idx > 0) {
            File f = new File(dir, String.format(Locale.US, "panel_%02d.webp", p.idx));
            if (f.isFile()) return f;
        }
        return null;
    }

    File resolveLocalPanelAudio(String epId, PanelData p) {
        if (TextUtils.isEmpty(epId) || p == null) return null;
        File dir = bundleDirFor(epId);
        if (!TextUtils.isEmpty(p.audioFile)) {
            File f = new File(dir, p.audioFile);
            if (f.isFile()) return f;
        }
        if (!TextUtils.isEmpty(p.audioUrl)) {
            String base = p.audioUrl.substring(p.audioUrl.lastIndexOf('/') + 1);
            File f = new File(dir, base);
            if (f.isFile()) return f;
        }
        if (p.idx > 0) {
            File f = new File(dir, String.format(Locale.US, "panel_%02d.mp3", p.idx));
            if (f.isFile()) return f;
        }
        return null;
    }

    synchronized CacheStats inspectCacheStats() {
        CacheStats cs = new CacheStats();
        File[] dirs = bundlesDir.listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                String eid = d.getName();
                long sz = bundleDirBytes(d);
                cs.totalOfflineCount++;
                if (isStarred(eid)) {
                    cs.protectedStarCount++;
                    continue;
                }
                cs.clearableUnstarredCount++;
                cs.clearableUnstarredBytes += sz;
                if (watchedIds.contains(eid)) {
                    cs.clearableWatchedCount++;
                    cs.clearableWatchedBytes += sz;
                }
            }
        }
        return cs;
    }

    synchronized ClearResult clearWatchedNonStarred() {
        ClearResult res = new ClearResult();
        File[] dirs = bundlesDir.listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                String eid = d.getName();
                if (isStarred(eid)) {
                    res.protectedStarCount++;
                    continue;
                }
                if (watchedIds.contains(eid)) {
                    res.freedBytes += bundleDirBytes(d);
                    deleteRecursive(d);
                    clearedWatchedIds.add(eid);
                    res.clearedCount++;
                }
            }
        }
        sp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
        memCache.evictAll();
        notifyListeners();
        return res;
    }

    synchronized ClearResult clearAllNonStarred() {
        ClearResult res = new ClearResult();
        File[] dirs = bundlesDir.listFiles();
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                String eid = d.getName();
                if (isStarred(eid)) {
                    res.protectedStarCount++;
                    continue;
                }
                res.freedBytes += bundleDirBytes(d);
                deleteRecursive(d);
                clearedWatchedIds.add(eid);
                res.clearedCount++;
            }
        }
        deleteRecursive(mediaCacheDir);
        mediaCacheDir.mkdirs();
        sp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
        memCache.evictAll();
        notifyListeners();
        return res;
    }

    synchronized boolean clearSingleNonStarred(String epId) {
        if (TextUtils.isEmpty(epId) || isStarred(epId)) return false;
        File dir = bundleDirFor(epId);
        long sz = bundleDirBytes(dir);
        deleteRecursive(dir);
        if (watchedIds.contains(epId)) {
            clearedWatchedIds.add(epId);
            sp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
        }
        memCache.evictAll();
        notifyListeners();
        return sz > 0;
    }

    EpisodeData readBundledEpisode(String epId) {
        try {
            File mf = new File(bundleDirFor(epId), "episode.json");
            if (!mf.isFile()) return null;
            byte[] raw = readFileBytes(mf);
            EpisodeData ep = parseEpisode(new JSONObject(new String(raw, StandardCharsets.UTF_8)));
            ep.starred = isStarred(ep.id);
            if (ep.readyPanels <= 0 && !ep.panels.isEmpty()) {
                ep.readyPanels = ep.panels.size();
            }
            if (!"ready".equals(ep.status) && !ep.panels.isEmpty()) {
                ep.status = "ready";
            }
            return ep;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private List<EpisodeData> listOfflineBundledEpisodes() {
        List<EpisodeData> out = new ArrayList<>();
        File[] dirs = bundlesDir.listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            if (d.isDirectory() && isBundleCached(d.getName())) {
                EpisodeData ep = readBundledEpisode(d.getName());
                if (ep != null) out.add(ep);
            }
        }
        sortEpisodesDesc(out);
        return out;
    }

    private static void sortEpisodesDesc(List<EpisodeData> list) {
        Collections.sort(list, (a, b) -> {
            int c = Double.compare(b.createdAt, a.createdAt);
            return c != 0 ? c : b.id.compareTo(a.id);
        });
    }

    private List<EpisodeData> buildOfflineUnion(List<EpisodeData> remoteCatalog) {
        Map<String, EpisodeData> byId = new LinkedHashMap<>();
        // Remote catalog provides full shelf + hfPath/bundleUrl for uncached episodes
        if (remoteCatalog != null) {
            for (EpisodeData ep : remoteCatalog) {
                if (!TextUtils.isEmpty(ep.id)) byId.put(ep.id, ep);
            }
        }
        // Local offline bundles always win on local readiness/bytes while preserving remote hfPath/bundleUrl
        for (EpisodeData loc : listOfflineBundledEpisodes()) {
            EpisodeData rem = byId.get(loc.id);
            if (rem != null) {
                if (TextUtils.isEmpty(loc.hfPath) && !TextUtils.isEmpty(rem.hfPath)) loc.hfPath = rem.hfPath;
                if (TextUtils.isEmpty(loc.bundleUrl) && !TextUtils.isEmpty(rem.bundleUrl)) loc.bundleUrl = rem.bundleUrl;
                if (rem.hfArchived) loc.hfArchived = true;
            }
            byId.put(loc.id, loc);
        }
        List<EpisodeData> merged = new ArrayList<>(byId.values());
        sortEpisodesDesc(merged);
        return merged;
    }

    private List<EpisodeData> readCachedHfCatalog() {
        try {
            if (!hfIndexCacheFile.isFile() || hfIndexCacheFile.length() < 4) return Collections.emptyList();
            String raw = new String(readFileBytes(hfIndexCacheFile), StandardCharsets.UTF_8);
            return parseHfIndexJsonl(raw);
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    // --------------------------------------------------------- Sync & Auto-Download (LAN <-> HF)
    void refreshEpisodes() {
        ioPool.execute(() -> {
            int mode = prefs.getStorySourceMode();
            Exception lanErr = null;

            // 1) Try LAN Box .16 first unless user forced HF remote mode
            if (mode != AppPrefs.STORY_SOURCE_HF) {
                try {
                    String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories?limit=500", null, 4500, 8000);
                    JSONObject root = new JSONObject(json);
                    JSONArray epsArr = root.optJSONArray("episodes");
                    JSONObject stObj = root.optJSONObject("status");

                    List<EpisodeData> parsed = new ArrayList<>();
                    double maxTs = 0.0;
                    if (epsArr != null) {
                        for (int i = 0; i < epsArr.length(); i++) {
                            EpisodeData ep = parseEpisode(epsArr.optJSONObject(i));
                            parsed.add(ep);
                            if (ep.createdAt > maxTs) maxTs = ep.createdAt;
                        }
                    }
                    List<PresetInfo> parsedPresets = new ArrayList<>();
                    if (stObj != null) {
                        JSONArray pArr = stObj.optJSONArray("presets");
                        if (pArr != null && pArr.length() > 0) {
                            for (int i = 0; i < pArr.length(); i++) {
                                JSONObject po = pArr.optJSONObject(i);
                                if (po != null) {
                                    parsedPresets.add(new PresetInfo(
                                            po.optString("id", ""),
                                            po.optString("label", ""),
                                            po.optString("kind", "story"),
                                            po.optString("theme", "")
                                    ));
                                }
                            }
                        }
                    }

                    // Preserve any local-only offline bundles so nothing disappears on LAN switch
                    Set<String> lanIds = new HashSet<>();
                    for (EpisodeData e : parsed) lanIds.add(e.id);
                    for (EpisodeData loc : listOfflineBundledEpisodes()) {
                        if (!lanIds.contains(loc.id)) parsed.add(loc);
                    }
                    sortEpisodesDesc(parsed);

                    synchronized (this) {
                        offlineMode = false;
                        activeSource = ACTIVE_SOURCE_LAN;
                        lastSyncError = "";
                        if (!parsedPresets.isEmpty()) {
                            presets.clear();
                            presets.addAll(parsedPresets);
                        }
                        applyStarMergeLocked(parsed);
                        episodes.clear();
                        episodes.addAll(parsed);
                    }
                    updateHfCursorTs(maxTs);
                    enqueueAutoDownloads();
                    notifyListeners();
                    return;
                } catch (Exception e) {
                    lanErr = e;
                }
            }

            // 2) Fallback to HF remote catalog (in AUTO mode) or direct HF mode
            if (mode == AppPrefs.STORY_SOURCE_AUTO || mode == AppPrefs.STORY_SOURCE_HF) {
                try {
                    refreshFromHfSync();
                    return;
                } catch (Exception hfErr) {
                    lastSyncError = "HF 不可达";
                }
            } else if (lanErr != null) {
                lastSyncError = "局域网未连接";
            }

            // 3) Pure offline fallback: keep local bundles + cached HF catalog
            synchronized (this) {
                offlineMode = true;
                activeSource = ACTIVE_SOURCE_OFFLINE;
                if (episodes.isEmpty()) {
                    List<EpisodeData> fallback = buildOfflineUnion(readCachedHfCatalog());
                    applyStarMergeLocked(fallback);
                    episodes.addAll(fallback);
                }
            }
            notifyListeners();
        });
    }

    private void applyStarMergeLocked(List<EpisodeData> list) {
        boolean starChanged = false;
        for (EpisodeData ep : list) {
            if (ep.starred && starredIds.add(ep.id)) {
                recordFavoriteJournal(ep);
                starChanged = true;
            } else if (starredIds.contains(ep.id)) {
                ep.starred = true;
            }
        }
        if (starChanged) {
            sp.edit().putStringSet("starred_ids", new HashSet<>(starredIds)).apply();
        }
    }

    private List<String> hfCandidateEndpoints() {
        String primary = prefs.getHfEndpoint();
        List<String> list = new ArrayList<>();
        list.add(primary);
        String alt = primary.contains("hf-mirror.com")
                ? AppPrefs.DEFAULT_HF_ENDPOINT
                : AppPrefs.FALLBACK_HF_ENDPOINT;
        if (!alt.equalsIgnoreCase(primary)) list.add(alt);
        return list;
    }

    private void refreshFromHfSync() throws Exception {
        String repo = prefs.getHfRepoId();
        String savedRepo = sp.getString("hf_index_repo", "");
        String savedEtag = repo.equals(savedRepo) && hfIndexCacheFile.isFile()
                ? sp.getString("hf_index_etag", "")
                : "";

        Exception lastErr = null;
        String jsonlText = null;
        String usedHost = "";
        boolean notModified = false;

        for (String base : hfCandidateEndpoints()) {
            String url = base + "/datasets/" + repo + "/resolve/main/episodes_index.jsonl";
            HttpURLConnection conn = null;
            try {
                Map<String, String> hdrs = new HashMap<>();
                hdrs.put("Accept", "text/plain, application/json, */*");
                if (!TextUtils.isEmpty(savedEtag)) {
                    hdrs.put("If-None-Match", savedEtag);
                }
                conn = openHttpFollowRedirects(url, hdrs, 8000, 15000);
                int code = conn.getResponseCode();
                usedHost = extractHost(base);
                if (code == 304 && hfIndexCacheFile.isFile()) {
                    jsonlText = new String(readFileBytes(hfIndexCacheFile), StandardCharsets.UTF_8);
                    notModified = true;
                    break;
                }
                if (code >= 200 && code < 300) {
                    byte[] body = readStreamBytes(conn.getInputStream());
                    jsonlText = new String(body, StandardCharsets.UTF_8);
                    String newEtag = conn.getHeaderField("ETag");
                    File tmp = new File(appCtx.getFilesDir(), "story_hf_index.jsonl.tmp");
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(body);
                    }
                    tmp.renameTo(hfIndexCacheFile);
                    SharedPreferences.Editor ed = sp.edit().putString("hf_index_repo", repo);
                    if (!TextUtils.isEmpty(newEtag)) ed.putString("hf_index_etag", newEtag);
                    ed.apply();
                    notModified = false;
                    break;
                }
                lastErr = new IOException("HTTP " + code + " from " + usedHost);
            } catch (Exception e) {
                lastErr = e;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }

        if (jsonlText == null) {
            throw lastErr != null ? lastErr : new IOException("HF catalog unavailable");
        }

        List<EpisodeData> hfCatalog = parseHfIndexJsonl(jsonlText);
        double prevCursor = getHfCursorTs();
        double maxTs = prevCursor;
        int newCnt = 0;
        for (EpisodeData ep : hfCatalog) {
            if (ep.createdAt > maxTs) maxTs = ep.createdAt;
            if (prevCursor > 0.0 && ep.createdAt > prevCursor && !isBundleCached(ep.id)) {
                newCnt++;
            }
        }
        List<EpisodeData> merged = buildOfflineUnion(hfCatalog);

        synchronized (this) {
            offlineMode = false;
            activeSource = ACTIVE_SOURCE_HF;
            activeHfHost = usedHost;
            lastHfNotModified = notModified;
            lastHfNewCount = newCnt;
            lastSyncError = "";
            applyStarMergeLocked(merged);
            episodes.clear();
            episodes.addAll(merged);
        }
        updateHfCursorTs(maxTs);
        enqueueAutoDownloads();
        notifyListeners();
    }

    static List<EpisodeData> parseHfIndexJsonl(String raw) {
        List<EpisodeData> out = new ArrayList<>();
        if (TextUtils.isEmpty(raw)) return out;
        String[] lines = raw.split("\n");
        for (String line : lines) {
            String s = line.trim();
            if (s.isEmpty() || !s.startsWith("{")) continue;
            try {
                JSONObject o = new JSONObject(s);
                EpisodeData ep = new EpisodeData();
                ep.id = o.optString("id", "");
                if (TextUtils.isEmpty(ep.id)) continue;
                ep.title = o.optString("title", "未命名剧场");
                ep.preset = o.optString("preset", "lyra_philosophy");
                ep.kind = o.optString("kind", "essay");
                ep.author = o.optString("author", "Lyra 亲笔");
                ep.theme = o.optString("theme", "");
                ep.summary = o.optString("summary", "");
                ep.takeaway = o.optString("takeaway", "");
                ep.panelCount = Math.max(1, o.optInt("panel_count", 5));
                ep.readyPanels = ep.panelCount;
                ep.hasAudio = o.optBoolean("has_audio", true);
                ep.audioPanels = ep.hasAudio ? ep.panelCount : 0;
                ep.status = "ready";
                ep.hfArchived = true;
                ep.createdAt = o.optDouble("created_at", 0.0);
                String hp = o.optString("hf_path", "").trim();
                if (hp.isEmpty()) {
                    // Episode has not been uploaded to HF yet; skip so we never loop on phantom 404s
                    continue;
                }
                ep.hfPath = hp;
                ep.bundleUrl = HF_SCHEME + hp;
                out.add(ep);
            } catch (Throwable ignored) {
            }
        }
        sortEpisodesDesc(out);
        return out;
    }

    private static String deriveHfTarPath(String epId, double createdAtSec) {
        long ms = createdAtSec > 1000000000.0 ? (long) (createdAtSec * 1000.0) : System.currentTimeMillis();
        SimpleDateFormat sdf = new SimpleDateFormat("yyyy-MM", Locale.US);
        sdf.setTimeZone(TimeZone.getTimeZone("UTC"));
        return "stories/" + sdf.format(new Date(ms)) + "/" + epId + ".tar";
    }

    private static String extractHost(String urlStr) {
        try {
            String h = new URL(urlStr).getHost();
            return TextUtils.isEmpty(h) ? urlStr : h;
        } catch (Throwable ignored) {
            return urlStr;
        }
    }

    void enqueueAutoDownloads() {
        List<EpisodeData> snap = getEpisodesSnapshot();
        boolean hfMode = (activeSource == ACTIVE_SOURCE_HF);
        int hfLimit = hfMode ? prefs.getHfAutoPullLimit() : -1;
        int hfQueued = 0;

        long now = System.currentTimeMillis();
        for (EpisodeData ep : snap) {
            if (!ep.isReady() || TextUtils.isEmpty(ep.bundleUrl)) continue;
            if (isBundleCached(ep.id)) continue;
            Long retryAfter = downloadRetryAfterMs.get(ep.id);
            if (retryAfter != null && now < retryAfter) continue;
            boolean star = isStarred(ep.id);
            if (!star && clearedWatchedIds.contains(ep.id)) continue;

            if (hfMode && !star) {
                if (hfLimit == 0) continue; // Manual-only in HF mode
                if (isWatched(ep.id)) continue; // Don't auto-re-download watched eps over HF
                if (hfLimit > 0 && hfQueued >= hfLimit) continue;
                hfQueued++;
            }
            enqueueBundleDownload(ep.id, ep.bundleUrl, null);
        }
    }

    void forceDownloadBundle(String epId, String bundleUrl, EpisodeCallback cb) {
        downloadRetryAfterMs.remove(epId);
        downloadFailCounts.remove(epId);
        synchronized (this) {
            clearedWatchedIds.remove(epId);
            sp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
        }
        enqueueBundleDownload(epId, bundleUrl, cb);
    }

    private void enqueueBundleDownload(String epId, String bundleUrl, EpisodeCallback cb) {
        if (TextUtils.isEmpty(epId) || TextUtils.isEmpty(bundleUrl)) {
            if (cb != null) ui.post(() -> cb.onResult(null, "invalid bundle url"));
            return;
        }
        if (!activeDownloads.add(epId)) {
            if (cb != null) {
                ioPool.execute(() -> {
                    for (int i = 0; i < 120 && activeDownloads.contains(epId); i++) {
                        try { Thread.sleep(250); } catch (InterruptedException ignored) { break; }
                    }
                    EpisodeData ep = readBundledEpisode(epId);
                    ui.post(() -> cb.onResult(ep, ep == null ? "download failed" : null));
                });
            }
            return;
        }
        notifyListeners();
        bundlePool.execute(() -> {
            DownloadOutcome res = downloadAndUnpackBundleSync(epId, bundleUrl);
            activeDownloads.remove(epId);
            EpisodeData ep = res.ok ? readBundledEpisode(epId) : null;
            if (res.ok && ep != null) {
                downloadRetryAfterMs.remove(epId);
                downloadFailCounts.remove(epId);
                lastDownloadError = "";
                synchronized (StoryStore.this) {
                    for (int i = 0; i < episodes.size(); i++) {
                        EpisodeData cur = episodes.get(i);
                        if (epId.equals(cur.id)) {
                            ep.hfPath = !TextUtils.isEmpty(cur.hfPath) ? cur.hfPath : ep.hfPath;
                            ep.bundleUrl = !TextUtils.isEmpty(cur.bundleUrl) ? cur.bundleUrl : ep.bundleUrl;
                            ep.starred = isStarred(epId);
                            episodes.set(i, ep);
                            break;
                        }
                    }
                }
            } else {
                int fails = (downloadFailCounts.containsKey(epId) ? downloadFailCounts.get(epId) : 0) + 1;
                downloadFailCounts.put(epId, fails);
                long delayMs;
                if (res.notFound) {
                    delayMs = 600_000L; // 10 min cooldown on 404
                } else if (fails == 1) {
                    delayMs = 30_000L;
                } else if (fails == 2) {
                    delayMs = 120_000L;
                } else if (fails == 3) {
                    delayMs = 300_000L;
                } else {
                    delayMs = 900_000L;
                }
                downloadRetryAfterMs.put(epId, System.currentTimeMillis() + delayMs);
                if (!TextUtils.isEmpty(res.error)) lastDownloadError = res.error;
            }
            notifyListeners();
            if (cb != null) {
                String errMsg = res.ok ? null : (TextUtils.isEmpty(res.error) ? "bundle download failed" : res.error);
                ui.post(() -> cb.onResult(ep, errMsg));
            }
        });
    }

    void fetchEpisodeDetailAsync(String epId, EpisodeCallback cb) {
        EpisodeData existing = findEpisode(epId);
        if (existing != null && existing.isRemoteHfOnly()) {
            forceDownloadBundle(epId, existing.bundleUrl, cb);
            return;
        }
        ioPool.execute(() -> {
            try {
                String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories/" + epId, null, 5000, 8000);
                EpisodeData ep = parseEpisode(new JSONObject(json));
                ep.starred = isStarred(ep.id) || ep.starred;
                ui.post(() -> { if (cb != null) cb.onResult(ep, null); });
            } catch (Exception e) {
                EpisodeData fallback = findEpisode(epId);
                if (fallback != null && !TextUtils.isEmpty(fallback.hfPath)) {
                    forceDownloadBundle(epId, HF_SCHEME + fallback.hfPath, cb);
                    return;
                }
                ui.post(() -> { if (cb != null) cb.onResult(null, e.getMessage()); });
            }
        });
    }

    void createEpisodeAsync(String preset, String theme, int panels, EpisodeCallback cb) {
        ioPool.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("preset", preset);
                req.put("panels", panels);
                if (!TextUtils.isEmpty(theme)) req.put("theme", theme);
                String resp = httpRequest("POST", prefs.getServerUrl() + "/api/stories/create", req.toString(), 6000, 12000);
                EpisodeData created = parseEpisode(new JSONObject(resp));
                synchronized (this) {
                    episodes.add(0, created);
                }
                notifyListeners();
                ui.post(() -> { if (cb != null) cb.onResult(created, null); });
                refreshEpisodes();
            } catch (Exception e) {
                ui.post(() -> { if (cb != null) cb.onResult(null, e.getMessage()); });
            }
        });
    }

    void toggleStar(EpisodeData ep, boolean starred) {
        if (ep == null || TextUtils.isEmpty(ep.id)) return;
        final String epId = ep.id;
        synchronized (this) {
            if (starred) {
                starredIds.add(epId);
                clearedWatchedIds.remove(epId);
                recordFavoriteJournal(ep);
            } else {
                starredIds.remove(epId);
            }
            sp.edit()
                    .putStringSet("starred_ids", new HashSet<>(starredIds))
                    .putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds))
                    .apply();
            for (EpisodeData e : episodes) {
                if (epId.equals(e.id)) e.starred = starred;
            }
            ep.starred = starred;
        }
        if (starred) enqueueAutoDownloads();
        notifyListeners();

        if (activeSource == ACTIVE_SOURCE_LAN) {
            ioPool.execute(() -> {
                try {
                    JSONObject req = new JSONObject();
                    req.put("starred", starred);
                    httpRequest("POST", prefs.getServerUrl() + "/api/stories/" + epId + "/star", req.toString(), 4000, 6000);
                } catch (Exception ignored) {
                }
            });
        }
    }

    void deleteEpisodeAsync(String epId, Runnable onOk, EpisodeCallback onErr) {
        ioPool.execute(() -> {
            try {
                httpRequest("DELETE", prefs.getServerUrl() + "/api/stories/" + epId, null, 4000, 6000);
                deleteRecursive(bundleDirFor(epId));
                synchronized (this) {
                    starredIds.remove(epId);
                    watchedIds.remove(epId);
                    clearedWatchedIds.remove(epId);
                    sp.edit()
                            .putStringSet("starred_ids", new HashSet<>(starredIds))
                            .putStringSet("watched_ids", new HashSet<>(watchedIds))
                            .putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds))
                            .apply();
                    for (int i = episodes.size() - 1; i >= 0; i--) {
                        if (epId.equals(episodes.get(i).id)) episodes.remove(i);
                    }
                }
                notifyListeners();
                if (onOk != null) ui.post(onOk);
            } catch (Exception e) {
                if (onErr != null) ui.post(() -> onErr.onResult(null, e.getMessage()));
            }
        });
    }

    private void recordFavoriteJournal(EpisodeData ep) {
        try {
            String raw = sp.getString("starred_journal_json", "{}");
            JSONObject map = new JSONObject(raw);
            JSONObject rec = new JSONObject();
            rec.put("id", ep.id);
            rec.put("title", ep.title);
            rec.put("author", ep.author);
            rec.put("summary", ep.summary);
            rec.put("takeaway", ep.takeaway);
            rec.put("starred_at", System.currentTimeMillis());
            map.put(ep.id, rec);
            sp.edit().putString("starred_journal_json", map.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    // --------------------------------------------------------- Media Loading
    Bitmap getCachedBitmap(String key) {
        return memCache.get(key);
    }

    void loadLocalBitmapAsync(File file, int maxWidthPx, BitmapCallback cb) {
        final String key = file.getAbsolutePath() + "@" + maxWidthPx;
        Bitmap hit = memCache.get(key);
        if (hit != null) {
            if (cb != null) cb.onBitmap(hit);
            return;
        }
        ioPool.execute(() -> {
            Bitmap bmp = null;
            try {
                if (file.isFile() && file.length() >= 64) {
                    bmp = decodeFileScaled(file, maxWidthPx);
                    if (bmp != null) memCache.put(key, bmp);
                }
            } catch (Throwable ignored) {
            }
            final Bitmap out = bmp;
            if (cb != null) ui.post(() -> cb.onBitmap(out));
        });
    }

    void loadRemoteImageAsync(String imageUrl, int maxWidthPx, BitmapCallback cb) {
        final String key = imageUrl + "@" + maxWidthPx;
        Bitmap hit = memCache.get(key);
        if (hit != null) {
            if (cb != null) cb.onBitmap(hit);
            return;
        }
        ioPool.execute(() -> {
            Bitmap bmp = null;
            try {
                File f = cacheFileFor(imageUrl);
                if (!f.isFile() || f.length() < 64) {
                    String fullUrl = imageUrl.startsWith("http") ? imageUrl : (prefs.getServerUrl() + imageUrl);
                    byte[] raw = httpGetBytes(fullUrl, 12000);
                    if (raw != null && raw.length >= 64) {
                        File tmp = new File(mediaCacheDir, f.getName() + ".tmp");
                        try (FileOutputStream fos = new FileOutputStream(tmp)) {
                            fos.write(raw);
                        }
                        tmp.renameTo(f);
                    }
                }
                if (f.isFile() && f.length() >= 64) {
                    bmp = decodeFileScaled(f, maxWidthPx);
                    if (bmp != null) memCache.put(key, bmp);
                }
            } catch (Throwable ignored) {
            }
            final Bitmap out = bmp;
            if (cb != null) ui.post(() -> cb.onBitmap(out));
        });
    }

    void loadRemoteAudioAsync(String audioUrl, FileCallback cb) {
        ioPool.execute(() -> {
            File out = null;
            try {
                File f = cacheFileFor(audioUrl);
                if (!f.isFile() || f.length() < 128) {
                    String full = audioUrl.startsWith("http") ? audioUrl : (prefs.getServerUrl() + audioUrl);
                    byte[] raw = httpGetBytes(full, 15000);
                    if (raw != null && raw.length >= 128) {
                        File tmp = new File(mediaCacheDir, f.getName() + ".tmp");
                        try (FileOutputStream fos = new FileOutputStream(tmp)) {
                            fos.write(raw);
                        }
                        tmp.renameTo(f);
                    }
                }
                if (f.isFile() && f.length() >= 128) out = f;
            } catch (Throwable ignored) {
            }
            final File res = out;
            if (cb != null) ui.post(() -> cb.onFile(res));
        });
    }

    private File cacheFileFor(String url) {
        String safe = url.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 96) safe = safe.substring(safe.length() - 96);
        return new File(mediaCacheDir, safe);
    }

    // --------------------------------------------------------- Bundle & Streaming HF Tar Unpacke
    private DownloadOutcome downloadAndUnpackBundleSync(String epId, String bundleUrl) {
        if (bundleUrl.startsWith(HF_SCHEME)) {
            return downloadAndUnpackHfTarSync(epId, bundleUrl.substring(HF_SCHEME.length()));
        }
        File tmpDir = new File(bundlesDir, epId + ".tmp");
        File dstDir = bundleDirFor(epId);
        try {
            deleteRecursive(tmpDir);
            tmpDir.mkdirs();
            String fullUrl = bundleUrl.startsWith("http") ? bundleUrl : (prefs.getServerUrl() + bundleUrl);
            HttpURLConnection conn = (HttpURLConnection) new URL(fullUrl).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                conn.disconnect();
                deleteRecursive(tmpDir);
                return new DownloadOutcome(false, code == 404, "LAN HTTP " + code);
            }
            try (ZipInputStream zis = new ZipInputStream(new BufferedInputStream(conn.getInputStream()))) {
                ZipEntry entry;
                byte[] buf = new byte[16384];
                while ((entry = zis.getNextEntry()) != null) {
                    String name = new File(entry.getName()).getName();
                    if (name.isEmpty() || name.startsWith(".")) {
                        zis.closeEntry();
                        continue;
                    }
                    File out = new File(tmpDir, name);
                    try (FileOutputStream fos = new FileOutputStream(out)) {
                        int r;
                        while ((r = zis.read(buf)) != -1) fos.write(buf, 0, r);
                    }
                    zis.closeEntry();
                }
            }
            conn.disconnect();
            new File(tmpDir, ".ready").createNewFile();
            deleteRecursive(dstDir);
            if (!tmpDir.renameTo(dstDir)) {
                deleteRecursive(tmpDir);
                return new DownloadOutcome(false, false, "写入本地缓存失败");
            }
            return new DownloadOutcome(true, false, "");
        } catch (Throwable e) {
            deleteRecursive(tmpDir);
            return new DownloadOutcome(false, false, shortErr(e));
        }
    }

    /**
     * Streams a HuggingFace episode tarball (stories/YYYY-MM/ep_xxx.tar) and aborts the TCP
     * stream immediately upon reaching trailing `raw/` PNG entries, downloading only ~2-5 MB
     * (episode.json + WebP panels + Lyra MP3s) instead of 25-40 MB.
     */
    private DownloadOutcome downloadAndUnpackHfTarSync(String epId, String repoPath) {
        String repo = prefs.getHfRepoId();
        File tmpDir = new File(bundlesDir, epId + ".tmp");
        File dstDir = bundleDirFor(epId);
        boolean saw404 = false;
        String lastErr = "HF 下载失败";

        Map<String, String> tarHdrs = new HashMap<>();
        tarHdrs.put("Accept-Encoding", "identity");

        for (String base : hfCandidateEndpoints()) {
            String fullUrl = base + "/datasets/" + repo + "/resolve/main/" + repoPath;
            HttpURLConnection conn = null;
            try {
                deleteRecursive(tmpDir);
                tmpDir.mkdirs();
                conn = openHttpFollowRedirects(fullUrl, tarHdrs, 12000, 45000);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    if (code == 404) {
                        saw404 = true;
                        lastErr = "尚未归档 (404)";
                    } else {
                        lastErr = extractHost(base) + " HTTP " + code;
                    }
                    conn.disconnect();
                    continue;
                }
                int extractedFiles = extractTarUntilRaw(new BufferedInputStream(conn.getInputStream(), 32768), tmpDir);
                try { conn.disconnect(); } catch (Throwable ignored) {}

                File metaFile = new File(tmpDir, "episode.json");
                if (extractedFiles <= 0 || !metaFile.isFile()) {
                    deleteRecursive(tmpDir);
                    lastErr = "归档不完整";
                    continue;
                }
                normalizeRestoredEpisodeJson(metaFile, tmpDir, epId, repoPath);
                new File(tmpDir, ".ready").createNewFile();
                deleteRecursive(dstDir);
                if (!tmpDir.renameTo(dstDir)) {
                    deleteRecursive(tmpDir);
                    lastErr = "写入本地失败";
                    continue;
                }
                return new DownloadOutcome(true, false, "");
            } catch (Throwable e) {
                deleteRecursive(tmpDir);
                lastErr = shortErr(e);
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored2) {}
                }
            }
        }
        return new DownloadOutcome(false, saw404, lastErr);
    }

    private static String shortErr(Throwable e) {
        if (e == null) return "网络异常";
        String cls = e.getClass().getSimpleName();
        if (cls.contains("Timeout")) return "连接超时";
        if (cls.contains("SSL") || cls.contains("Cert")) return "SSL 异常";
        if (cls.contains("UnknownHost") || cls.contains("Connect")) return "无法连接";
        String m = e.getMessage();
        if (!TextUtils.isEmpty(m)) return m.length() > 28 ? m.substring(0, 28) : m;
        return cls;
    }

    static int extractTarUntilRaw(InputStream in, File dstDir) throws IOException {
        byte[] hdr = new byte[512];
        byte[] buf = new byte[16384];
        int extracted = 0;
        String pendingLongName = null;

        while (true) {
            int got = readFullyOrEof(in, hdr, 0, 512);
            if (got < 512 || isAllZero(hdr)) break;

            String name = parseTarString(hdr, 0, 100);
            String prefix = parseTarString(hdr, 345, 155);
            if (!prefix.isEmpty()) name = prefix + "/" + name;
            if (pendingLongName != null) {
                name = pendingLongName;
                pendingLongName = null;
            }

            long size = parseTarSize(hdr, 124, 12);
            byte typeFlag = hdr[156];
            long pad = (512L - (size % 512L)) % 512L;

            // GNU long filename ('L') or PAX extended header ('x'/'g')
            if (typeFlag == 'L') {
                byte[] nb = new byte[(int) Math.min(size, 4096)];
                readFullyExact(in, nb, 0, nb.length);
                if (size > nb.length) skipFullyExact(in, size - nb.length);
                skipFullyExact(in, pad);
                pendingLongName = parseTarString(nb, 0, nb.length);
                continue;
            }
            if (typeFlag == 'x' || typeFlag == 'g') {
                skipFullyExact(in, size + pad);
                continue;
            }

            String clean = name;
            while (clean.startsWith("./")) clean = clean.substring(2);
            while (clean.startsWith("/")) clean = clean.substring(1);

            // Stop streaming immediately as soon as we reach the trailing lossless raw/ directory!
            if (clean.startsWith("raw/") || "raw".equals(clean)) {
                break;
            }

            boolean isRegular = (typeFlag == 0 || typeFlag == '0');
            if (isRegular && !clean.isEmpty() && !clean.contains("/") && !clean.startsWith(".")) {
                File out = new File(dstDir, clean);
                long rem = size;
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    while (rem > 0) {
                        int want = (int) Math.min(buf.length, rem);
                        int r = in.read(buf, 0, want);
                        if (r < 0) throw new EOFException("Truncated tar entry: " + clean);
                        fos.write(buf, 0, r);
                        rem -= r;
                    }
                }
                skipFullyExact(in, pad);
                extracted++;
            } else {
                skipFullyExact(in, size + pad);
            }
        }
        return extracted;
    }

    private void normalizeRestoredEpisodeJson(File metaFile, File dir, String epId, String repoPath) throws Exception {
        JSONObject root = new JSONObject(new String(readFileBytes(metaFile), StandardCharsets.UTF_8));
        JSONArray panels = root.optJSONArray("panels");
        int readyImg = 0;
        int readyAud = 0;
        if (panels != null) {
            for (int i = 0; i < panels.length(); i++) {
                JSONObject po = panels.optJSONObject(i);
                if (po == null) continue;
                int idx = po.optInt("idx", i + 1);
                String wfn = String.format(Locale.US, "panel_%02d.webp", idx);
                if (new File(dir, wfn).isFile()) {
                    po.put("image_file", wfn);
                    po.put("status", "ready");
                    readyImg++;
                }
                String afn = String.format(Locale.US, "panel_%02d.mp3", idx);
                if (new File(dir, afn).isFile()) {
                    po.put("audio_file", afn);
                    po.put("audio_status", "ready");
                    readyAud++;
                }
            }
            root.put("panel_count", panels.length());
        }
        root.put("status", "ready");
        root.put("error", "");
        root.put("ready_panels", readyImg);
        root.put("audio_panels", readyAud);
        root.put("has_audio", readyAud > 0);
        root.put("hf_archived", true);
        root.put("hf_path", repoPath);
        root.put("bundle_url", HF_SCHEME + repoPath);
        root.put("bundle_bytes", bundleDirBytes(dir));
        try (FileOutputStream fos = new FileOutputStream(metaFile)) {
            fos.write(root.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    private static int readFullyOrEof(InputStream in, byte[] b, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int r = in.read(b, off + total, len - total);
            if (r < 0) break;
            total += r;
        }
        return total;
    }

    private static void readFullyExact(InputStream in, byte[] b, int off, int len) throws IOException {
        int got = readFullyOrEof(in, b, off, len);
        if (got < len) throw new EOFException("Unexpected EOF reading tar stream");
    }

    private static void skipFullyExact(InputStream in, long n) throws IOException {
        byte[] junk = null;
        long rem = n;
        while (rem > 0) {
            long s = in.skip(rem);
            if (s > 0) {
                rem -= s;
            } else {
                if (junk == null) junk = new byte[4096];
                int r = in.read(junk, 0, (int) Math.min(junk.length, rem));
                if (r < 0) throw new EOFException("Unexpected EOF skipping tar padding");
                rem -= r;
            }
        }
    }

    private static boolean isAllZero(byte[] buf) {
        for (byte b : buf) {
            if (b != 0) return false;
        }
        return true;
    }

    private static String parseTarString(byte[] buf, int off, int len) {
        int end = off;
        int lim = Math.min(buf.length, off + len);
        while (end < lim && buf[end] != 0) end++;
        return new String(buf, off, end - off, StandardCharsets.UTF_8).trim();
    }

    private static long parseTarSize(byte[] buf, int off, int len) {
        if ((buf[off] & 0x80) != 0) {
            long v = 0;
            for (int i = 1; i < len; i++) {
                v = (v << 8) | (buf[off + i] & 0xFFL);
            }
            return v;
        }
        String s = parseTarString(buf, off, len);
        if (s.isEmpty()) return 0L;
        return Long.parseLong(s, 8);
    }

    static HttpURLConnection openHttpFollowRedirects(
            String urlStr, Map<String, String> headers, int connectTimeoutMs, int readTimeoutMs) throws IOException {
        String cur = urlStr;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(cur).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", "AnimitRemote/2.14");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (hop == 0 || "Accept-Encoding".equalsIgnoreCase(e.getKey())) {
                        conn.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }
            int code = conn.getResponseCode();
            if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (TextUtils.isEmpty(loc)) {
                    throw new IOException("Redirect without Location from " + cur);
                }
                cur = new URL(new URL(cur), loc).toString();
                continue;
            }
            return conn;
        }
        throw new IOException("Too many redirects for " + urlStr);
    }

    private static byte[] readStreamBytes(InputStream is) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream in = is) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = in.read(buf)) != -1) bos.write(buf, 0, r);
        }
        return bos.toByteArray();
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) deleteRecursive(c);
            }
        }
        f.delete();
    }

    private static Bitmap decodeFileScaled(File f, int maxWidthPx) {
        if (maxWidthPx <= 0) return BitmapFactory.decodeFile(f.getAbsolutePath());
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int sample = 1;
        while (o.outWidth > 0 && (o.outWidth / sample) > maxWidthPx * 2) sample *= 2;
        BitmapFactory.Options o2 = new BitmapFactory.Options();
        o2.inSampleSize = sample;
        return BitmapFactory.decodeFile(f.getAbsolutePath(), o2);
    }

    private static byte[] readFileBytes(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = fis.read(buf)) != -1) bos.write(buf, 0, r);
        }
        return bos.toByteArray();
    }

    static final String[] SECTION_ORDER = new String[]{"all", "heidegger", "fun", "debate", "special", "story"};

    static String sectionOf(EpisodeData ep) {
        if (ep == null) return "special";
        String t = ep.title != null ? ep.title : "";
        if (t.contains("海德格尔")) return "heidegger";
        if (t.contains("趣味课堂") || "lyra_curiosity".equals(ep.preset)) return "fun";
        if (t.contains("思辨课")) return "debate";
        if ("story".equals(ep.kind)) return "story";
        return "special";
    }

    static String sectionLabel(String sec) {
        if ("heidegger".equals(sec)) return "海德格尔";
        if ("fun".equals(sec)) return "趣味课堂";
        if ("debate".equals(sec)) return "思辨课";
        if ("special".equals(sec)) return "哲学专题";
        if ("story".equals(sec)) return "情景剧场";
        return "全部分区";
    }

    static EpisodeData parseEpisode(JSONObject o) {
        EpisodeData ep = new EpisodeData();
        if (o == null) return ep;
        ep.id = o.optString("id", "");
        ep.title = o.optString("title", "未命名剧场");
        ep.preset = o.optString("preset", "lyra_philosophy");
        ep.kind = o.optString("kind", "essay");
        ep.author = o.optString("author", "");
        ep.theme = o.optString("theme", "");
        ep.summary = o.optString("summary", "");
        ep.takeaway = o.optString("takeaway", "");
        ep.status = o.optString("status", "queued");
        ep.stageDetail = o.optString("stage_detail", "");
        ep.error = o.optString("error", "");
        ep.panelCount = o.optInt("panel_count", 4);
        ep.readyPanels = o.optInt("ready_panels", 0);
        ep.srPanels = o.optInt("sr_panels", 0);
        ep.audioPanels = o.optInt("audio_panels", 0);
        ep.hasAudio = o.optBoolean("has_audio", ep.audioPanels > 0);
        ep.coverUrl = o.optString("cover_url", "");
        ep.bundleUrl = o.optString("bundle_url", "");
        ep.bundleBytes = o.optLong("bundle_bytes", 0);
        ep.hfArchived = o.optBoolean("hf_archived", false);
        ep.hfPath = o.optString("hf_path", "");
        ep.episodeNum = o.optInt("episode_num", 1);
        ep.starred = o.optBoolean("starred", false);
        ep.backend = o.optString("backend", "");
        ep.createdAt = o.optDouble("created_at", 0.0);
        ep.llmModel = o.optString("llm_model", "");

        JSONArray pa = o.optJSONArray("panels");
        if (pa != null) {
            for (int i = 0; i < pa.length(); i++) {
                JSONObject po = pa.optJSONObject(i);
                if (po == null) continue;
                PanelData p = new PanelData();
                p.idx = po.optInt("idx", i + 1);
                p.framing = po.optString("framing", "");
                p.speaker = po.optString("speaker", "Lyra");
                p.dialogue = po.optString("dialogue", "");
                p.speech = po.optString("speech", "");
                p.mood = po.optString("mood", "warm");
                p.status = po.optString("status", "pending");
                p.imageUrl = po.optString("image_url", "");
                p.imageFile = po.optString("image_file", "");
                p.audioUrl = po.optString("audio_url", "");
                p.audioFile = po.optString("audio_file", "");
                p.width = po.optInt("width", 0);
                p.height = po.optInt("height", 0);
                p.srApplied = po.optBoolean("sr_applied", false);
                p.srNpuMs = po.optString("sr_npu_ms", "");
                p.audioDurS = po.optDouble("audio_dur_s", 0.0);
                ep.panels.add(p);
            }
        }
        return ep;
    }

    private static String httpRequest(String method, String urlStr, String jsonBody,
            int connectTimeoutMs, int readTimeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(connectTimeoutMs);
        conn.setReadTimeout(readTimeoutMs);
        conn.setRequestProperty("Accept", "application/json");
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] payload = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.setFixedLengthStreamingMode(payload.length);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(payload);
            }
        }
        int code = conn.getResponseCode();
        InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        if (is != null) {
            byte[] buf = new byte[8192];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
            is.close();
        }
        conn.disconnect();
        String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
        if (code < 200 || code >= 300) {
            throw new RuntimeException("HTTP " + code + ": " + text);
        }
        return text;
    }

    private static byte[] httpGetBytes(String urlStr, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            conn.disconnect();
            return null;
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (InputStream is = conn.getInputStream()) {
            byte[] buf = new byte[16384];
            int r;
            while ((r = is.read(buf)) != -1) bos.write(buf, 0, r);
        }
        conn.disconnect();
        return bos.toByteArray();
    }
}
