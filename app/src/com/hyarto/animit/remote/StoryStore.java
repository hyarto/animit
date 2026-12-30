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
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Process-wide singleton (owned by AnimitApp) managing Lyra Story Theater episodes,
 * automatic background bundle downloads (WebP + Lyra MP3), watched tracking, and
 * star-protected local cache persistence across MainActivity, StoryTheaterActivity,
 * and StoryReaderActivity.
 */
final class StoryStore {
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
            return "ready".equals(status) && readyPanels > 0;
        }

        boolean isLyraAuthored() {
            return author != null && author.toLowerCase(Locale.US).contains("lyra");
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
    private final LruCache<String, Bitmap> memCache;

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final List<PresetInfo> presets = new ArrayList<>();
    private final List<EpisodeData> episodes = new ArrayList<>();
    private final Set<String> watchedIds = new HashSet<>();
    private final Set<String> clearedWatchedIds = new HashSet<>();
    private final Set<String> starredIds = new HashSet<>();
    private final Set<String> activeDownloads = Collections.synchronizedSet(new HashSet<>());

    private volatile boolean offlineMode = false;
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

        int maxKb = (int) Math.min(32 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 8L);
        this.memCache = new LruCache<String, Bitmap>(Math.max(8 * 1024, maxKb)) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };

        seedDefaultPresets();
        // Seed list immediately from offline bundles so cold start has instant UI
        episodes.addAll(listOfflineBundledEpisodes());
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
        java.util.Collections.sort(out, (a, b) -> {
            int c = Double.compare(b.createdAt, a.createdAt);
            return c != 0 ? c : b.id.compareTo(a.id);
        });
        return out;
    }

    // --------------------------------------------------------- Sync & Auto-Download
    void refreshEpisodes() {
        ioPool.execute(() -> {
            try {
                String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories?limit=200", null, 8000);
                JSONObject root = new JSONObject(json);
                JSONArray epsArr = root.optJSONArray("episodes");
                JSONObject stObj = root.optJSONObject("status");

                List<EpisodeData> parsed = new ArrayList<>();
                if (epsArr != null) {
                    for (int i = 0; i < epsArr.length(); i++) {
                        parsed.add(parseEpisode(epsArr.optJSONObject(i)));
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

                synchronized (this) {
                    offlineMode = false;
                    if (!parsedPresets.isEmpty()) {
                        presets.clear();
                        presets.addAll(parsedPresets);
                    }
                    boolean starChanged = false;
                    for (EpisodeData ep : parsed) {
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
                    episodes.clear();
                    episodes.addAll(parsed);
                }

                enqueueAutoDownloads();
                notifyListeners();
            } catch (Exception e) {
                synchronized (this) {
                    offlineMode = true;
                    if (episodes.isEmpty()) {
                        episodes.addAll(listOfflineBundledEpisodes());
                    }
                }
                notifyListeners();
            }
        });
    }

    void enqueueAutoDownloads() {
        List<EpisodeData> snap = getEpisodesSnapshot();
        for (EpisodeData ep : snap) {
            if (!ep.isReady() || TextUtils.isEmpty(ep.bundleUrl)) continue;
            if (isBundleCached(ep.id)) continue;
            boolean star = isStarred(ep.id);
            if (!star && clearedWatchedIds.contains(ep.id)) continue;
            enqueueBundleDownload(ep.id, ep.bundleUrl, null);
        }
    }

    void forceDownloadBundle(String epId, String bundleUrl, EpisodeCallback cb) {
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
            // Already downloading; if caller wants callback, poll completion lightly on ioPool
            if (cb != null) {
                ioPool.execute(() -> {
                    for (int i = 0; i < 60 && activeDownloads.contains(epId); i++) {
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
            boolean ok = downloadAndUnpackBundleSync(epId, bundleUrl);
            activeDownloads.remove(epId);
            EpisodeData ep = ok ? readBundledEpisode(epId) : null;
            notifyListeners();
            if (cb != null) {
                ui.post(() -> cb.onResult(ep, ok ? null : "bundle download failed"));
            }
        });
    }

    void fetchEpisodeDetailAsync(String epId, EpisodeCallback cb) {
        ioPool.execute(() -> {
            try {
                String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories/" + epId, null, 8000);
                EpisodeData ep = parseEpisode(new JSONObject(json));
                ep.starred = isStarred(ep.id) || ep.starred;
                ui.post(() -> { if (cb != null) cb.onResult(ep, null); });
            } catch (Exception e) {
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
                String resp = httpRequest("POST", prefs.getServerUrl() + "/api/stories/create", req.toString(), 12000);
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

        ioPool.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("starred", starred);
                httpRequest("POST", prefs.getServerUrl() + "/api/stories/" + epId + "/star", req.toString(), 6000);
            } catch (Exception ignored) {
            }
        });
    }

    void deleteEpisodeAsync(String epId, Runnable onOk, EpisodeCallback onErr) {
        ioPool.execute(() -> {
            try {
                httpRequest("DELETE", prefs.getServerUrl() + "/api/stories/" + epId, null, 6000);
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

    private boolean downloadAndUnpackBundleSync(String epId, String bundleUrl) {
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
                return false;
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
                return false;
            }
            return true;
        } catch (Throwable ignored) {
            deleteRecursive(tmpDir);
            return false;
        }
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

    private static String httpRequest(String method, String urlStr, String jsonBody, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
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
