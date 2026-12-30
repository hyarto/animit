package com.hyarto.animit.remote;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Handler;
import android.text.InputType;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Modern Editorial Story Theater & Lyra Thinking Salon (v2.8.0).
 * - Automatically downloads new ready episode bundles (images + Lyra MP3 voice) in background for instant binge-watching.
 * - Clean finale experience: Favorite (permanently recorded + protected from cache clear) or Exit (no sequel choice buttons).
 * - Elevated editorial cinema UI: spotlight hero card, filter tabs (All / Unwatched / Starred / Offline), frosted floating dock.
 */
final class StoryTabController {
    interface Host {
        void onStoryStateChanged();
    }

    private static final int BG_DEEP = 0xFF09090f;
    private static final int CARD_GLASS = 0xFF13131d;
    private static final int CARD_GLASS2 = 0xFF1b1b29;
    private static final int BORDER_SUBTLE = 0x24FFFFFF;
    private static final int BORDER_BRIGHT = 0x42FFFFFF;
    private static final int GOLD = 0xFFF6C177;
    private static final int GOLD_DEEP = 0xFFD97706;
    private static final int LAVENDER = 0xFFC4B5FD;

    private static final int FILTER_ALL = 0;
    private static final int FILTER_UNWATCHED = 1;
    private static final int FILTER_STARRED = 2;
    private static final int FILTER_OFFLINE = 3;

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

    private final Context ctx;
    private final AppPrefs prefs;
    private final UiKit uiKit;
    private final Haptics haptics;
    private final Handler ui;
    private final Host host;
    private final SharedPreferences storySp;
    private final ExecutorService ioPool = Executors.newFixedThreadPool(3);
    private final ExecutorService bundlePool = Executors.newSingleThreadExecutor();
    private final File mediaCacheDir;
    private final File bundlesDir;
    private final LruCache<String, Bitmap> memCache;

    private final List<PresetInfo> presets = new ArrayList<>();
    private final List<EpisodeData> episodes = new ArrayList<>();
    private final Set<String> watchedIds = new HashSet<>();
    private final Set<String> clearedWatchedIds = new HashSet<>();
    private final Set<String> starredIds = new HashSet<>();
    private final Set<String> activeDownloads = Collections.synchronizedSet(new HashSet<>());

    private String selectedPresetId = "lyra_philosophy";
    private int selectedPanels = 5;
    private int activeFilter = FILTER_ALL;
    private boolean composerExpanded = false;
    private boolean shelfVisible = false;
    private boolean readerVisible = false;
    private boolean cleanView = false;
    private boolean audioAutoPlay = true;
    private boolean creating = false;
    private boolean destroyed = false;

    private EpisodeData currentEp = null;
    private int currentPanelIdx = 0;
    private String currentReaderImageKey = "";
    private String currentAudioKey = "";
    private MediaPlayer mediaPlayer = null;

    // Shelf UI
    private FrameLayout shelfRoot;
    private TextView shelfSubTv;
    private TextView clearCacheBtn;
    private TextView composeToggleBtn;
    private LinearLayout filterRow;
    private final TextView[] filterPills = new TextView[4];
    private LinearLayout composerCard;
    private LinearLayout presetRow;
    private EditText themeInput;
    private TextView panelCountChip;
    private TextView createBtn;
    private FrameLayout heroSlot;
    private TextView gridSectionTitle;
    private LinearLayout episodeGrid;
    private TextView shelfEmptyTv;
    private final Map<String, TextView> presetViews = new HashMap<>();

    // Full-screen Immersive Reader Overlay UI
    private FrameLayout readerRoot;
    private ImageView readerImage;
    private TextView readerImagePlaceholder;
    private LinearLayout topHud;
    private LinearLayout segBarRow;
    private TextView readerTitleTv;
    private TextView readerMetaTv;
    private TextView readerAuthorBadge;
    private TextView readerAudioBtn;
    private TextView readerStarBtn;
    private LinearLayout bottomDock;
    private TextView speakerBadge;
    private TextView moodBadge;
    private TextView pageBadge;
    private TextView dialogueTv;
    private TextView speechTv;
    private LinearLayout takeawayBox;
    private TextView takeawayTv;
    private LinearLayout finaleBar;
    private TextView finaleStarBtn;
    private TextView finaleExitBtn;
    private LinearLayout navStrip;
    private TextView cleanHintTv;

    // Reader swipe/tap tracking
    private float touchDownX, touchDownY;
    private long touchDownTs;
    private boolean touchMoved;

    private final Runnable pollTick = new Runnable() {
        @Override public void run() {
            if (destroyed) return;
            if (readerVisible && currentEp != null && currentEp.isActive()) {
                loadEpisodeDetailAsync(currentEp.id, false);
            }
            if (shelfVisible || hasActiveEpisode()) {
                refreshEpisodes(true);
            }
        }
    };

    StoryTabController(Context ctx, AppPrefs prefs, UiKit uiKit, Haptics haptics, Handler ui, Host host) {
        this.ctx = ctx;
        this.prefs = prefs;
        this.uiKit = uiKit;
        this.haptics = haptics;
        this.ui = ui;
        this.host = host;
        this.storySp = ctx.getSharedPreferences("animit_story_theater", Context.MODE_PRIVATE);
        this.audioAutoPlay = storySp.getBoolean("audio_autoplay", true);
        Set<String> savedWatched = storySp.getStringSet("watched_ids", null);
        if (savedWatched != null) watchedIds.addAll(savedWatched);
        Set<String> savedCleared = storySp.getStringSet("cleared_watched_ids", null);
        if (savedCleared != null) clearedWatchedIds.addAll(savedCleared);
        Set<String> savedStarred = storySp.getStringSet("starred_ids", null);
        if (savedStarred != null) starredIds.addAll(savedStarred);

        this.mediaCacheDir = new File(ctx.getCacheDir(), "story_media");
        if (!mediaCacheDir.exists()) mediaCacheDir.mkdirs();
        this.bundlesDir = new File(ctx.getFilesDir(), "story_bundles");
        if (!bundlesDir.exists()) bundlesDir.mkdirs();

        int maxKb = (int) Math.min(30 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 8L);
        this.memCache = new LruCache<String, Bitmap>(Math.max(8 * 1024, maxKb)) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };

        seedDefaultPresets();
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

    int getEpisodeCount() {
        return episodes.size();
    }

    int getUnwatchedReadyCount() {
        int c = 0;
        for (EpisodeData ep : episodes) {
            if (ep.isReady() && !watchedIds.contains(ep.id)) c++;
        }
        return c;
    }

    int getDownloadingCount() {
        return activeDownloads.size();
    }

    boolean hasActiveEpisode() {
        for (EpisodeData ep : episodes) {
            if (ep.isActive()) return true;
        }
        return false;
    }

    boolean isOverlayVisible() {
        return readerVisible;
    }

    void setVisible(boolean visible) {
        shelfVisible = visible;
        if (shelfRoot != null) shelfRoot.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) {
            updateHeaderAndFilters();
            refreshEpisodes(false);
        } else {
            ui.removeCallbacks(pollTick);
        }
    }

    void onPause() {
        stopAudio();
    }

    void shutdown() {
        destroyed = true;
        stopAudio();
        ui.removeCallbacks(pollTick);
        ioPool.shutdownNow();
        bundlePool.shutdownNow();
        memCache.evictAll();
    }

    // --------------------------------------------------------- Star / Watch / Cache State
    private boolean isEpisodeStarred(String epId) {
        if (TextUtils.isEmpty(epId)) return false;
        if (starredIds.contains(epId)) return true;
        for (EpisodeData e : episodes) {
            if (epId.equals(e.id) && e.starred) return true;
        }
        return false;
    }

    private void persistStarLocal(EpisodeData ep, boolean starred) {
        if (ep == null || TextUtils.isEmpty(ep.id)) return;
        if (starred) {
            starredIds.add(ep.id);
            clearedWatchedIds.remove(ep.id);
            recordFavoriteJournal(ep);
        } else {
            starredIds.remove(ep.id);
        }
        storySp.edit()
                .putStringSet("starred_ids", new HashSet<>(starredIds))
                .putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds))
                .apply();
    }

    private void recordFavoriteJournal(EpisodeData ep) {
        try {
            String raw = storySp.getString("starred_journal_json", "{}");
            JSONObject map = new JSONObject(raw);
            JSONObject rec = new JSONObject();
            rec.put("id", ep.id);
            rec.put("title", ep.title);
            rec.put("author", ep.author);
            rec.put("summary", ep.summary);
            rec.put("takeaway", ep.takeaway);
            rec.put("starred_at", System.currentTimeMillis());
            map.put(ep.id, rec);
            storySp.edit().putString("starred_journal_json", map.toString()).apply();
        } catch (Throwable ignored) {
        }
    }

    private File bundleDirFor(String epId) {
        return new File(bundlesDir, epId);
    }

    private boolean isBundleCached(String epId) {
        if (TextUtils.isEmpty(epId)) return false;
        File dir = bundleDirFor(epId);
        return new File(dir, ".ready").isFile() && new File(dir, "episode.json").isFile();
    }

    private long bundleDirBytes(File dir) {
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

    private void markWatched(String epId) {
        if (TextUtils.isEmpty(epId)) return;
        if (watchedIds.add(epId)) {
            storySp.edit().putStringSet("watched_ids", new HashSet<>(watchedIds)).apply();
            updateHeaderAndFilters();
            if (host != null) host.onStoryStateChanged();
        }
    }

    private boolean clearSingleBundle(String epId, boolean allowStarred) {
        if (TextUtils.isEmpty(epId)) return false;
        if (!allowStarred && isEpisodeStarred(epId)) return false;
        File dir = bundleDirFor(epId);
        long freed = bundleDirBytes(dir);
        deleteRecursive(dir);
        if (watchedIds.contains(epId)) {
            clearedWatchedIds.add(epId);
            storySp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
        }
        memCache.evictAll();
        updateHeaderAndFilters();
        rebuildShelfContent();
        return freed > 0;
    }

    private void onClearCacheClicked() {
        File[] dirs = bundlesDir.listFiles();
        List<File> clearableWatched = new ArrayList<>();
        List<File> clearableUnstarred = new ArrayList<>();
        int protectedStarCount = 0;
        long watchedBytes = 0;
        long unstarredBytes = 0;

        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                String eid = d.getName();
                long sz = bundleDirBytes(d);
                if (isEpisodeStarred(eid)) {
                    protectedStarCount++;
                    continue;
                }
                clearableUnstarred.add(d);
                unstarredBytes += sz;
                if (watchedIds.contains(eid)) {
                    clearableWatched.add(d);
                    watchedBytes += sz;
                }
            }
        }

        if (!clearableWatched.isEmpty()) {
            for (File d : clearableWatched) {
                deleteRecursive(d);
                clearedWatchedIds.add(d.getName());
            }
            storySp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
            memCache.evictAll();
            if (haptics != null) haptics.confirmDone();
            String starNote = protectedStarCount > 0 ? (" · 已保护 " + protectedStarCount + " 集★珍藏") : "";
            Toast.makeText(ctx, String.format(Locale.US, "已清理 %d 集已看缓存 (释放 %.1f MB)%s",
                    clearableWatched.size(), watchedBytes / 1048576.0, starNote), Toast.LENGTH_LONG).show();
            updateHeaderAndFilters();
            rebuildShelfContent();
            return;
        }

        if (clearableUnstarred.isEmpty()) {
            Toast.makeText(ctx, protectedStarCount > 0
                    ? ("暂无可清理的非收藏缓存（" + protectedStarCount + " 集★珍藏已受保护）")
                    : "手机本地暂无待清理缓存", Toast.LENGTH_SHORT).show();
            return;
        }

        String msg = String.format(Locale.US,
                "当前暂无已看非收藏缓存；是否清理其余 %d 集未看缓存（共 %.1f MB）？%s",
                clearableUnstarred.size(), unstarredBytes / 1048576.0,
                protectedStarCount > 0 ? ("\n\n★ 已收藏的 " + protectedStarCount + " 集珍藏剧集将继续永久保留在本地。") : "");
        new AlertDialog.Builder(ctx)
                .setTitle("清理非收藏剧场缓存")
                .setMessage(msg)
                .setPositiveButton("清理非收藏", (dlg, w) -> {
                    for (File d : clearableUnstarred) {
                        deleteRecursive(d);
                        clearedWatchedIds.add(d.getName());
                    }
                    storySp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
                    deleteRecursive(mediaCacheDir);
                    mediaCacheDir.mkdirs();
                    memCache.evictAll();
                    if (haptics != null) haptics.confirmDone();
                    Toast.makeText(ctx, "已清理非收藏缓存", Toast.LENGTH_SHORT).show();
                    updateHeaderAndFilters();
                    rebuildShelfContent();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** Background auto-downloader: fetches every newly ready unwatched (or starred) episode bundle automatically! */
    private void enqueueAutoDownloads() {
        if (destroyed) return;
        for (EpisodeData ep : episodes) {
            if (!ep.isReady() || TextUtils.isEmpty(ep.bundleUrl)) continue;
            if (isBundleCached(ep.id)) continue;
            boolean star = isEpisodeStarred(ep.id);
            // Skip episodes that user already watched and manually cleared (unless starred!)
            if (!star && clearedWatchedIds.contains(ep.id)) continue;
            if (!activeDownloads.add(ep.id)) continue;
            final String eid = ep.id;
            final String burl = ep.bundleUrl;
            bundlePool.execute(() -> {
                boolean ok = downloadAndUnpackBundleSync(eid, burl);
                activeDownloads.remove(eid);
                ui.post(() -> {
                    if (destroyed) return;
                    if (ok && readerVisible && currentEp != null && eid.equals(currentEp.id)) {
                        EpisodeData unpacked = readBundledEpisode(eid);
                        if (unpacked != null) {
                            unpacked.starred = isEpisodeStarred(eid);
                            currentEp = unpacked;
                            renderCurrentPanel(false);
                        }
                    }
                    updateHeaderAndFilters();
                    rebuildShelfContent();
                    if (host != null) host.onStoryStateChanged();
                });
            });
        }
        updateHeaderAndFilters();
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

    // --------------------------------------------------------- Audio Playback
    private void stopAudio() {
        currentAudioKey = "";
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
            } catch (Throwable ignored) {
            }
            try {
                mediaPlayer.release();
            } catch (Throwable ignored) {
            }
            mediaPlayer = null;
        }
    }

    private void playAudioFile(File file, String key) {
        if (destroyed || !readerVisible || file == null || !file.isFile() || file.length() < 128) return;
        stopAudio();
        currentAudioKey = key;
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
            mp.setDataSource(file.getAbsolutePath());
            mp.setOnCompletionListener(m -> {
                if (mediaPlayer == m) {
                    try { m.release(); } catch (Throwable ignored) {}
                    mediaPlayer = null;
                }
            });
            mp.setOnErrorListener((m, what, extra) -> {
                if (mediaPlayer == m) {
                    try { m.release(); } catch (Throwable ignored) {}
                    mediaPlayer = null;
                }
                return true;
            });
            mp.prepare();
            mp.start();
            mediaPlayer = mp;
        } catch (Throwable ignored) {
            stopAudio();
        }
    }

    private void maybePlayPanelAudio(EpisodeData ep, PanelData p, boolean forcePlay) {
        if (ep == null || p == null) {
            stopAudio();
            return;
        }
        if (!forcePlay && !audioAutoPlay) {
            stopAudio();
            return;
        }
        File localAudio = resolveLocalPanelAudio(ep.id, p);
        String key = ep.id + ":" + p.idx + ":" + (!TextUtils.isEmpty(p.audioFile) ? p.audioFile : p.audioUrl);
        if (!forcePlay && key.equals(currentAudioKey)) return;

        if (localAudio != null && localAudio.isFile() && localAudio.length() >= 128) {
            playAudioFile(localAudio, key);
            return;
        }
        if (TextUtils.isEmpty(p.audioUrl)) {
            stopAudio();
            return;
        }
        final String url = p.audioUrl;
        final String epId = ep.id;
        final int pIdx = p.idx;
        ioPool.execute(() -> {
            try {
                File f = cacheFileFor(url);
                if (!f.isFile() || f.length() < 128) {
                    String full = url.startsWith("http") ? url : (prefs.getServerUrl() + url);
                    byte[] raw = httpGetBytes(full, 15000);
                    if (raw != null && raw.length >= 128) {
                        File tmp = new File(mediaCacheDir, f.getName() + ".tmp");
                        try (FileOutputStream fos = new FileOutputStream(tmp)) {
                            fos.write(raw);
                        }
                        tmp.renameTo(f);
                    }
                }
                if (f.isFile() && f.length() >= 128) {
                    ui.post(() -> {
                        if (!destroyed && readerVisible && currentEp != null
                                && epId.equals(currentEp.id)
                                && currentPanelIdx < currentEp.panels.size()
                                && currentEp.panels.get(currentPanelIdx).idx == pIdx
                                && (forcePlay || audioAutoPlay)) {
                            playAudioFile(f, key);
                        }
                    });
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private File resolveLocalPanelImage(String epId, PanelData p) {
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

    private File resolveLocalPanelAudio(String epId, PanelData p) {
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

    // --------------------------------------------------------- Modern Editorial Shelf View
    private GradientDrawable glassBox(int fill, int stroke, float rDp) {
        GradientDrawable g = uiKit.rounded(fill, rDp);
        g.setStroke(uiKit.dp(1), stroke);
        return g;
    }

    private TextView glassIconBtn(String txt, int fill, int fg, Runnable onClick) {
        TextView tv = uiKit.tv(txt, 12f, fg);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(uiKit.dp(11), uiKit.dp(7), uiKit.dp(11), uiKit.dp(7));
        tv.setBackground(uiKit.ripple(glassBox(fill, BORDER_SUBTLE, 20), 20));
        if (onClick != null) {
            tv.setOnClickListener(v -> {
                if (haptics != null) haptics.tick(v);
                onClick.run();
            });
        }
        uiKit.pressable(tv);
        return tv;
    }

    View buildShelfView() {
        shelfRoot = new FrameLayout(ctx);
        shelfRoot.setBackgroundColor(BG_DEEP);
        shelfRoot.setVisibility(View.GONE);

        ScrollView sv = new ScrollView(ctx);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(uiKit.dp(14), uiKit.dp(4), uiKit.dp(14), uiKit.dp(32));

        // Editorial header row
        LinearLayout topBar = new LinearLayout(ctx);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(uiKit.dp(2), uiKit.dp(2), uiKit.dp(2), uiKit.dp(10));

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView hdr = uiKit.tv("Lyra 思维沙龙", 19f, Color.WHITE);
        hdr.setTypeface(Typeface.DEFAULT_BOLD);
        hdr.setLetterSpacing(0.02f);
        titleCol.addView(hdr);

        shelfSubTv = uiKit.tv("新剧自动离线缓存 · 🎙 Lyra 伴读", 11.5f, UiKit.MUTED);
        shelfSubTv.setPadding(0, uiKit.dp(2), 0, 0);
        titleCol.addView(shelfSubTv);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        clearCacheBtn = glassIconBtn("🧹 清已看", 0xFF2a1814, 0xFFfde68a, this::onClearCacheClicked);
        clearCacheBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ccLp.rightMargin = uiKit.dp(6);
        topBar.addView(clearCacheBtn, ccLp);

        composeToggleBtn = glassIconBtn("＋", CARD_GLASS2, UiKit.TEXT, () -> {
            composerExpanded = !composerExpanded;
            if (composerCard != null) {
                composerCard.setVisibility(composerExpanded ? View.VISIBLE : View.GONE);
            }
            composeToggleBtn.setText(composerExpanded ? "✕" : "＋");
        });
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ctLp.rightMargin = uiKit.dp(6);
        topBar.addView(composeToggleBtn, ctLp);

        topBar.addView(glassIconBtn("↻", CARD_GLASS2, UiKit.TEXT, () -> refreshEpisodes(false)));
        col.addView(topBar);

        // Modern Filter Tabs Row
        HorizontalScrollView fScroll = new HorizontalScrollView(ctx);
        fScroll.setHorizontalScrollBarEnabled(false);
        filterRow = new LinearLayout(ctx);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] fLabels = new String[]{"全部", "未看", "★ 珍藏", "离线就绪"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView fp = uiKit.pill(fLabels[i], CARD_GLASS2, UiKit.TEXT, () -> {
                activeFilter = idx;
                updateHeaderAndFilters();
                rebuildShelfContent();
            });
            fp.setTextSize(12f);
            filterPills[i] = fp;
            uiKit.addChip(filterRow, fp);
        }
        fScroll.addView(filterRow);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fsLp.bottomMargin = uiKit.dp(12);
        col.addView(fScroll, fsLp);

        // Collapsible manual composer drawer (hidden by default for clean gallery feel)
        composerCard = buildComposerCard();
        composerCard.setVisibility(View.GONE);
        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        compLp.bottomMargin = uiKit.dp(14);
        col.addView(composerCard, compLp);

        // Hero Spotlight slot (latest unwatched episode!)
        heroSlot = new FrameLayout(ctx);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = uiKit.dp(14);
        col.addView(heroSlot, hLp);

        // Magazine Grid Section
        gridSectionTitle = uiKit.tv("剧场收藏架", 12.5f, UiKit.MUTED);
        gridSectionTitle.setTypeface(Typeface.DEFAULT_BOLD);
        gridSectionTitle.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        col.addView(gridSectionTitle);

        episodeGrid = new LinearLayout(ctx);
        episodeGrid.setOrientation(LinearLayout.VERTICAL);
        col.addView(episodeGrid);

        shelfEmptyTv = uiKit.tv("这里暂时空空如也 · 等 Lyra 拍新片时会自动离线缓存到这里", 13f, UiKit.MUTED);
        shelfEmptyTv.setGravity(Gravity.CENTER);
        shelfEmptyTv.setPadding(uiKit.dp(24), uiKit.dp(36), uiKit.dp(24), uiKit.dp(36));
        col.addView(shelfEmptyTv);

        sv.addView(col);
        shelfRoot.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        updateHeaderAndFilters();
        return shelfRoot;
    }

    private LinearLayout buildComposerCard() {
        LinearLayout composer = new LinearLayout(ctx);
        composer.setOrientation(LinearLayout.VERTICAL);
        composer.setBackground(glassBox(CARD_GLASS, BORDER_SUBTLE, 18));
        composer.setPadding(uiKit.dp(13), uiKit.dp(12), uiKit.dp(13), uiKit.dp(12));

        TextView pLbl = uiKit.tv("手动开拍（备用小模型导演）", 11.5f, UiKit.MUTED);
        pLbl.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        composer.addView(pLbl);

        HorizontalScrollView pScroll = new HorizontalScrollView(ctx);
        pScroll.setHorizontalScrollBarEnabled(false);
        presetRow = new LinearLayout(ctx);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        pScroll.addView(presetRow);
        composer.addView(pScroll);
        rebuildPresetChips();

        themeInput = new EditText(ctx);
        themeInput.setHint("写一句主题或情景（留空则按预设发挥）");
        themeInput.setHintTextColor(0xFF6e6e85);
        themeInput.setTextColor(UiKit.TEXT);
        themeInput.setTextSize(13f);
        themeInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        themeInput.setMaxLines(3);
        themeInput.setBackground(glassBox(CARD_GLASS2, BORDER_SUBTLE, 12));
        themeInput.setPadding(uiKit.dp(12), uiKit.dp(9), uiKit.dp(12), uiKit.dp(9));
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inpLp.topMargin = uiKit.dp(10);
        composer.addView(themeInput, inpLp);

        LinearLayout actRow = new LinearLayout(ctx);
        actRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = uiKit.dp(10);

        panelCountChip = glassIconBtn("🎞 " + selectedPanels + " 格", CARD_GLASS2, UiKit.TEXT, () -> {
            selectedPanels = (selectedPanels == 4) ? 5 : (selectedPanels == 5 ? 6 : 4);
            panelCountChip.setText("🎞 " + selectedPanels + " 格");
        });
        actRow.addView(panelCountChip);
        actRow.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));

        createBtn = uiKit.pill("✨ 开拍一集", UiKit.ACCENT, Color.WHITE, this::createNewEpisode);
        createBtn.setTypeface(Typeface.DEFAULT_BOLD);
        actRow.addView(createBtn);
        composer.addView(actRow, actLp);
        return composer;
    }

    private void rebuildPresetChips() {
        if (presetRow == null) return;
        presetRow.removeAllViews();
        presetViews.clear();
        for (PresetInfo p : presets) {
            boolean sel = p.id.equals(selectedPresetId);
            TextView chip = uiKit.pill(p.label, sel ? UiKit.ACCENT : CARD_GLASS2,
                    sel ? Color.WHITE : UiKit.TEXT, () -> {
                        selectedPresetId = p.id;
                        updatePresetChipStyles();
                    });
            chip.setTextSize(11.5f);
            uiKit.addChip(presetRow, chip);
            presetViews.put(p.id, chip);
        }
    }

    private void updatePresetChipStyles() {
        for (Map.Entry<String, TextView> e : presetViews.entrySet()) {
            boolean sel = e.getKey().equals(selectedPresetId);
            TextView v = e.getValue();
            v.setBackground(uiKit.ripple(
                    sel ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2) : uiKit.rounded(CARD_GLASS2, 20), 20));
            v.setTextColor(sel ? Color.WHITE : UiKit.TEXT);
        }
    }

    private void updateHeaderAndFilters() {
        int total = episodes.size();
        int unwatched = 0;
        int starred = 0;
        int offline = 0;
        for (EpisodeData ep : episodes) {
            if (ep.isReady() && !watchedIds.contains(ep.id)) unwatched++;
            if (isEpisodeStarred(ep.id)) starred++;
            if (isBundleCached(ep.id)) offline++;
        }

        if (filterPills[0] != null) {
            filterPills[0].setText("全部 (" + total + ")");
            filterPills[1].setText(unwatched > 0 ? ("未看 (" + unwatched + ")") : "未看");
            filterPills[2].setText(starred > 0 ? ("★ 珍藏 (" + starred + ")") : "★ 珍藏");
            filterPills[3].setText(offline > 0 ? ("离线 (" + offline + ")") : "离线");
            for (int i = 0; i < 4; i++) {
                boolean on = (activeFilter == i);
                if (on) {
                    int c1 = (i == FILTER_STARRED) ? GOLD_DEEP : UiKit.ACCENT;
                    int c2 = (i == FILTER_STARRED) ? GOLD : UiKit.ACCENT2;
                    filterPills[i].setBackground(uiKit.ripple(uiKit.gradient(20, c1, c2), 20));
                    filterPills[i].setTextColor(i == FILTER_STARRED ? 0xFF14100a : Color.WHITE);
                    filterPills[i].setTypeface(Typeface.DEFAULT_BOLD);
                } else {
                    filterPills[i].setBackground(uiKit.ripple(glassBox(CARD_GLASS2, BORDER_SUBTLE, 20), 20));
                    filterPills[i].setTextColor(UiKit.MUTED);
                    filterPills[i].setTypeface(Typeface.DEFAULT);
                }
            }
        }

        // Subtitle live status
        if (shelfSubTv != null) {
            int dl = activeDownloads.size();
            if (dl > 0) {
                shelfSubTv.setText("⬇ 后台自动缓存新剧中 (" + dl + " 集排队) · 已离线 " + offline + " 集");
                shelfSubTv.setTextColor(UiKit.WARN_AMBER);
            } else if (hasActiveEpisode()) {
                shelfSubTv.setText("🎬 正在拍片中 · 已离线 " + offline + " 集");
                shelfSubTv.setTextColor(UiKit.WARN_AMBER);
            } else {
                shelfSubTv.setText("自动下载已开 · 离线 " + offline + " 集 · 珍藏 " + starred + " 集永久保留");
                shelfSubTv.setTextColor(UiKit.MUTED);
            }
        }

        // Clear Watched button (never counts starred episodes!)
        if (clearCacheBtn != null) {
            File[] dirs = bundlesDir.listFiles();
            int clearableWatched = 0;
            long clearableWatchedBytes = 0;
            long clearableAllBytes = 0;
            if (dirs != null) {
                for (File d : dirs) {
                    if (!d.isDirectory()) continue;
                    String eid = d.getName();
                    if (isEpisodeStarred(eid)) continue;
                    long sz = bundleDirBytes(d);
                    clearableAllBytes += sz;
                    if (watchedIds.contains(eid)) {
                        clearableWatched++;
                        clearableWatchedBytes += sz;
                    }
                }
            }
            if (clearableWatched > 0) {
                clearCacheBtn.setVisibility(View.VISIBLE);
                clearCacheBtn.setText(String.format(Locale.US, "🧹 清已看 %.1fM", clearableWatchedBytes / 1048576.0));
                clearCacheBtn.setBackground(uiKit.ripple(glassBox(0xFF3a1a12, 0x55fb923c, 20), 20));
                clearCacheBtn.setTextColor(0xFFfde68a);
            } else if (clearableAllBytes > 512 * 1024) {
                clearCacheBtn.setVisibility(View.VISIBLE);
                clearCacheBtn.setText(String.format(Locale.US, "🧹 %.1fM", clearableAllBytes / 1048576.0));
                clearCacheBtn.setBackground(uiKit.ripple(glassBox(CARD_GLASS2, BORDER_SUBTLE, 20), 20));
                clearCacheBtn.setTextColor(UiKit.MUTED);
            } else {
                clearCacheBtn.setVisibility(View.GONE);
            }
        }
    }

    private List<EpisodeData> getFilteredEpisodes() {
        List<EpisodeData> out = new ArrayList<>();
        for (EpisodeData ep : episodes) {
            switch (activeFilter) {
                case FILTER_UNWATCHED:
                    if (!watchedIds.contains(ep.id)) out.add(ep);
                    break;
                case FILTER_STARRED:
                    if (isEpisodeStarred(ep.id)) out.add(ep);
                    break;
                case FILTER_OFFLINE:
                    if (isBundleCached(ep.id)) out.add(ep);
                    break;
                default:
                    out.add(ep);
                    break;
            }
        }
        return out;
    }

    private void rebuildShelfContent() {
        if (episodeGrid == null || heroSlot == null) return;
        heroSlot.removeAllViews();
        episodeGrid.removeAllViews();

        List<EpisodeData> list = getFilteredEpisodes();
        if (list.isEmpty()) {
            heroSlot.setVisibility(View.GONE);
            gridSectionTitle.setVisibility(View.GONE);
            shelfEmptyTv.setVisibility(View.VISIBLE);
            if (activeFilter == FILTER_UNWATCHED) {
                shelfEmptyTv.setText("全部剧集都刷完啦！✨\n等 Lyra 执导新片后会自动下载到这里");
            } else if (activeFilter == FILTER_STARRED) {
                shelfEmptyTv.setText("还没有 ★ 珍藏剧集\n看完一集后点「★ 收藏珍藏」就会永久保留在手机本地");
            } else if (activeFilter == FILTER_OFFLINE) {
                shelfEmptyTv.setText("当前没有离线缓存的剧集\n点任意剧集或连上局域网会自动打包缓存");
            } else {
                shelfEmptyTv.setText("还没有剧场集数，点右上角「＋」或让 Lyra 亲笔开拍吧");
            }
            return;
        }
        shelfEmptyTv.setVisibility(View.GONE);

        // Spotlight Hero Card for newest unwatched ready episode in ALL / UNWATCHED view
        EpisodeData hero = null;
        if (activeFilter == FILTER_ALL || activeFilter == FILTER_UNWATCHED) {
            for (EpisodeData ep : list) {
                if (ep.isReady() && !watchedIds.contains(ep.id)) {
                    hero = ep;
                    break;
                }
            }
        }

        List<EpisodeData> gridList = new ArrayList<>();
        if (hero != null) {
            heroSlot.setVisibility(View.VISIBLE);
            heroSlot.addView(buildHeroCard(hero));
            for (EpisodeData ep : list) {
                if (!ep.id.equals(hero.id)) gridList.add(ep);
            }
        } else {
            heroSlot.setVisibility(View.GONE);
            gridList.addAll(list);
        }

        if (gridList.isEmpty()) {
            gridSectionTitle.setVisibility(View.GONE);
            return;
        }
        gridSectionTitle.setVisibility(View.VISIBLE);
        gridSectionTitle.setText(activeFilter == FILTER_STARRED ? "★ 我的珍藏（永久保留本地）"
                : (activeFilter == FILTER_UNWATCHED ? "待看队列" : "剧场书架"));

        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int gap = uiKit.dp(11);
        int cardW = (screenW - uiKit.dp(28) - gap) / 2;
        int cardH = Math.round(cardW * 1.54f);

        for (int i = 0; i < gridList.size(); i += 2) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = gap;

            View left = buildEpisodeCard(gridList.get(i), cardW, cardH);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, cardH, 1);
            llp.rightMargin = gap / 2;
            row.addView(left, llp);

            if (i + 1 < gridList.size()) {
                View right = buildEpisodeCard(gridList.get(i + 1), cardW, cardH);
                LinearLayout.LayoutParams rcp = new LinearLayout.LayoutParams(0, cardH, 1);
                rcp.leftMargin = gap / 2;
                row.addView(right, rcp);
            } else {
                View blank = new View(ctx);
                LinearLayout.LayoutParams rcp = new LinearLayout.LayoutParams(0, cardH, 1);
                rcp.leftMargin = gap / 2;
                row.addView(blank, rcp);
            }
            episodeGrid.addView(row, rlp);
        }
    }

    private View buildHeroCard(EpisodeData ep) {
        int heroH = uiKit.dp(198);
        FrameLayout card = new FrameLayout(ctx);
        card.setBackgroundColor(CARD_GLASS);
        uiKit.roundClip(card, 20);
        uiKit.pressable(card);

        ImageView bg = new ImageView(ctx);
        bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bg.setBackgroundColor(0xFF171724);
        card.addView(bg, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heroH));
        bindCoverImage(ep, bg, 720);

        // Rich editorial dual scrim (left-to-right + bottom-to-top)
        View scrimH = new View(ctx);
        scrimH.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xEC090910, 0xBF0d0d18, 0x330d0d18}));
        card.addView(scrimH, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        View scrimV = new View(ctx);
        scrimV.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x22090910, 0x00090910, 0xE8090910}));
        card.addView(scrimV, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        // Subtle luminous border frame overlay
        View border = new View(ctx);
        border.setBackground(glassBox(Color.TRANSPARENT, BORDER_BRIGHT, 20));
        card.addView(border, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(uiKit.dp(16), uiKit.dp(14), uiKit.dp(16), uiKit.dp(14));

        // Top tags
        LinearLayout topRow = new LinearLayout(ctx);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        boolean cached = isBundleCached(ep.id);
        boolean dl = activeDownloads.contains(ep.id);

        TextView upNext = uiKit.tv(ep.isLyraAuthored() ? "✨ Lyra 亲笔 · 最新未看" : "✨ 最新未看", 10.5f, 0xFF14100a);
        upNext.setTypeface(Typeface.DEFAULT_BOLD);
        upNext.setPadding(uiKit.dp(9), uiKit.dp(3), uiKit.dp(9), uiKit.dp(3));
        upNext.setBackground(uiKit.gradient(12, GOLD, 0xFFf472b6));
        topRow.addView(upNext);

        topRow.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));

        String stateTxt = dl ? "⬇ 缓存中…" : (cached ? "✓ 离线秒开" : "☁ 点击播放");
        TextView stPill = uiKit.tv(stateTxt, 10.5f, cached ? UiKit.OK_GREEN : (dl ? UiKit.WARN_AMBER : Color.WHITE));
        stPill.setPadding(uiKit.dp(8), uiKit.dp(3), uiKit.dp(8), uiKit.dp(3));
        stPill.setBackground(glassBox(0xAA10101a, BORDER_SUBTLE, 12));
        topRow.addView(stPill);
        content.addView(topRow);

        content.addView(new View(ctx), new LinearLayout.LayoutParams(1, 0, 1));

        TextView titleTv = uiKit.tv(ep.title, 18.5f, Color.WHITE);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        content.addView(titleTv);

        if (!TextUtils.isEmpty(ep.summary)) {
            TextView sumTv = uiKit.tv(ep.summary, 12f, 0xFFd4d2e8);
            sumTv.setMaxLines(2);
            sumTv.setEllipsize(TextUtils.TruncateAt.END);
            sumTv.setLineSpacing(uiKit.dp(2), 1.0f);
            sumTv.setPadding(0, uiKit.dp(4), uiKit.dp(28), 0);
            content.addView(sumTv);
        }

        LinearLayout ctaRow = new LinearLayout(ctx);
        ctaRow.setGravity(Gravity.CENTER_VERTICAL);
        ctaRow.setPadding(0, uiKit.dp(10), 0, 0);

        TextView playBtn = uiKit.tv("▶  进入剧场", 12.5f, Color.WHITE);
        playBtn.setTypeface(Typeface.DEFAULT_BOLD);
        playBtn.setPadding(uiKit.dp(14), uiKit.dp(7), uiKit.dp(14), uiKit.dp(7));
        playBtn.setBackground(uiKit.gradient(18, UiKit.ACCENT, UiKit.ACCENT2));
        ctaRow.addView(playBtn);

        String infoTxt = "  " + ep.readyPanels + " 格 2×超分"
                + (ep.hasAudio ? " · 🎙 英文伴读" : "")
                + (ep.bundleBytes > 0 ? String.format(Locale.US, " · %.1fM", ep.bundleBytes / 1048576.0) : "");
        TextView meta = uiKit.tv(infoTxt, 11f, 0xFFc8c6dc);
        meta.setMaxLines(1);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        ctaRow.addView(meta);
        content.addView(ctaRow);

        card.addView(content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        card.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            openReaderWithBundle(ep);
        });
        card.setOnLongClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            showEpisodeActionMenu(ep);
            return true;
        });
        return card;
    }

    private View buildEpisodeCard(EpisodeData ep, int cardW, int cardH) {
        FrameLayout card = new FrameLayout(ctx);
        card.setBackgroundColor(CARD_GLASS);
        uiKit.roundClip(card, 18);
        uiKit.pressable(card);

        ImageView cover = new ImageView(ctx);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackgroundColor(0xFF171724);
        card.addView(cover, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (!bindCoverImage(ep, cover, Math.max(360, cardW))) {
            TextView wait = uiKit.tv(ep.isActive() ? "✨ 拍摄中…" : ("error".equals(ep.status) ? "⚠ 出错" : "🎬"),
                    13.5f, UiKit.MUTED);
            wait.setGravity(Gravity.CENTER);
            card.addView(wait, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // Smooth multi-stop bottom scrim
        View scrim = new View(ctx);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0x44090910, 0xCC090910, 0xF5090910}));
        card.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (cardH * 0.62f), Gravity.BOTTOM));

        // Hairline card border overlay
        boolean starred = isEpisodeStarred(ep.id);
        View border = new View(ctx);
        border.setBackground(glassBox(Color.TRANSPARENT, starred ? 0x66F6C177 : BORDER_SUBTLE, 18));
        card.addView(border, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top badges row
        LinearLayout topBadges = new LinearLayout(ctx);
        topBadges.setOrientation(LinearLayout.HORIZONTAL);
        topBadges.setGravity(Gravity.CENTER_VERTICAL);
        topBadges.setPadding(uiKit.dp(8), uiKit.dp(8), uiKit.dp(8), 0);

        String leftTxt = ep.isLyraAuthored() ? "✨ Lyra"
                : ("essay".equals(ep.kind) ? "💡 沙龙" : "🎬 剧场");
        TextView kindBadge = uiKit.tv(leftTxt, 10f, ep.isLyraAuthored() ? 0xFF14100a : Color.WHITE);
        kindBadge.setTypeface(Typeface.DEFAULT_BOLD);
        kindBadge.setPadding(uiKit.dp(7), uiKit.dp(3), uiKit.dp(7), uiKit.dp(3));
        kindBadge.setBackground(ep.isLyraAuthored()
                ? uiKit.gradient(10, GOLD, 0xFFf472b6)
                : glassBox(0xB8141422, BORDER_SUBTLE, 10));
        topBadges.addView(kindBadge);

        topBadges.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));

        boolean cached = isBundleCached(ep.id);
        boolean watched = watchedIds.contains(ep.id);
        boolean dl = activeDownloads.contains(ep.id);
        if (ep.isActive()) {
            TextView st = uiKit.tv(ep.readyPanels + "/" + ep.panelCount, 10f, 0xFF111118);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(uiKit.rounded(UiKit.WARN_AMBER, 10));
            topBadges.addView(st);
        } else if (starred) {
            TextView st = uiKit.tv("★ 珍藏", 10f, GOLD);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(7), uiKit.dp(3), uiKit.dp(7), uiKit.dp(3));
            st.setBackground(glassBox(0xCC1a1408, 0x66F6C177, 10));
            topBadges.addView(st);
        } else if (dl) {
            TextView st = uiKit.tv("⬇ 缓存中", 9.5f, UiKit.WARN_AMBER);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(glassBox(0xCC12121c, BORDER_SUBTLE, 10));
            topBadges.addView(st);
        } else if (!watched && ep.isReady()) {
            TextView st = uiKit.tv(cached ? "● 未看" : "未看", 9.5f, Color.WHITE);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(7), uiKit.dp(2), uiKit.dp(7), uiKit.dp(2));
            st.setBackground(uiKit.gradient(10, UiKit.ACCENT, UiKit.ACCENT2));
            topBadges.addView(st);
        } else if (watched) {
            TextView st = uiKit.tv("✓ 已看", 9.5f, 0xFFa8a8be);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(glassBox(0xB012121c, BORDER_SUBTLE, 10));
            topBadges.addView(st);
        }
        card.addView(topBadges, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Bottom text block
        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(uiKit.dp(11), uiKit.dp(6), uiKit.dp(11), uiKit.dp(11));

        TextView titleTv = uiKit.tv(ep.title, 13.5f, Color.WHITE);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleTv.setLineSpacing(uiKit.dp(1), 1.0f);
        info.addView(titleTv);

        String sub;
        if (ep.isActive()) {
            sub = !TextUtils.isEmpty(ep.stageDetail) ? ep.stageDetail : ("制作中 · " + ep.status);
        } else if ("error".equals(ep.status)) {
            sub = "⚠ " + (!TextUtils.isEmpty(ep.error) ? ep.error : "生成失败");
        } else {
            sub = ep.readyPanels + "格"
                    + (ep.hasAudio ? " · 🎙" : "")
                    + (cached ? String.format(Locale.US, " · 离线 %.1fM", bundleDirBytes(bundleDirFor(ep.id)) / 1048576.0) : "");
        }
        TextView metaTv = uiKit.tv(sub, 10.5f, ep.isActive() ? UiKit.WARN_AMBER : (cached ? UiKit.OK_GREEN : 0xFFbdbcd4));
        metaTv.setMaxLines(1);
        metaTv.setEllipsize(TextUtils.TruncateAt.END);
        metaTv.setPadding(0, uiKit.dp(3), 0, 0);
        info.addView(metaTv);

        if (!TextUtils.isEmpty(ep.summary) && !ep.isActive()) {
            TextView sumTv = uiKit.tv(ep.summary, 10.5f, 0xFF9f9fb8);
            sumTv.setMaxLines(2);
            sumTv.setEllipsize(TextUtils.TruncateAt.END);
            sumTv.setPadding(0, uiKit.dp(3), 0, 0);
            info.addView(sumTv);
        }

        card.addView(info, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        card.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            openReaderWithBundle(ep);
        });
        card.setOnLongClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            showEpisodeActionMenu(ep);
            return true;
        });
        return card;
    }

    private boolean bindCoverImage(EpisodeData ep, ImageView iv, int targetW) {
        File localCover = new File(bundleDirFor(ep.id), "panel_01.webp");
        if (localCover.isFile()) {
            loadLocalBitmapAsync(localCover, targetW, bmp -> {
                if (bmp != null) iv.setImageBitmap(bmp);
            });
            return true;
        }
        if (!TextUtils.isEmpty(ep.coverUrl)) {
            loadStoryImageAsync(ep.coverUrl, targetW, bmp -> {
                if (bmp != null) iv.setImageBitmap(bmp);
            });
            return true;
        }
        return false;
    }

    private void showEpisodeActionMenu(EpisodeData ep) {
        boolean cached = isBundleCached(ep.id);
        boolean starred = isEpisodeStarred(ep.id);
        List<String> opts = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();

        opts.add(starred ? "☆ 取消珍藏（允许参与缓存清理）" : "★ 收藏珍藏（永久保留本地缓存）");
        acts.add(() -> toggleEpisodeStar(ep, !starred, null));

        if (cached && !starred) {
            long sz = bundleDirBytes(bundleDirFor(ep.id));
            opts.add(String.format(Locale.US, "🧹 清理本集本地缓存 (%.1f MB)", sz / 1048576.0));
            acts.add(() -> {
                clearSingleBundle(ep.id, false);
                if (haptics != null) haptics.confirmDone();
                Toast.makeText(ctx, "已清理本集手机缓存", Toast.LENGTH_SHORT).show();
            });
        } else if (!cached && !ep.isActive() && !TextUtils.isEmpty(ep.bundleUrl)) {
            opts.add("⬇ 立即下载离线 Bundle");
            acts.add(() -> {
                clearedWatchedIds.remove(ep.id);
                storySp.edit().putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds)).apply();
                enqueueAutoDownloads();
                Toast.makeText(ctx, "已加入后台离线下载队列", Toast.LENGTH_SHORT).show();
            });
        }

        if (watchedIds.contains(ep.id)) {
            opts.add("○ 标为未看");
            acts.add(() -> {
                watchedIds.remove(ep.id);
                clearedWatchedIds.remove(ep.id);
                storySp.edit()
                        .putStringSet("watched_ids", new HashSet<>(watchedIds))
                        .putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds))
                        .apply();
                updateHeaderAndFilters();
                rebuildShelfContent();
                if (host != null) host.onStoryStateChanged();
            });
        }

        opts.add("🗑 从服务器彻底删除");
        acts.add(() -> deleteEpisodeAsync(ep.id));

        new AlertDialog.Builder(ctx)
                .setTitle(ep.title)
                .setItems(opts.toArray(new String[0]), (d, which) -> acts.get(which).run())
                .show();
    }

    // --------------------------------------------------------- Modern Cinema Reader Overlay
    View buildOverlayView() {
        readerRoot = new FrameLayout(ctx);
        readerRoot.setBackgroundColor(0xFF040408);
        readerRoot.setVisibility(View.GONE);
        readerRoot.setClickable(true);

        // Edge-to-edge panel image stage
        readerImage = new ImageView(ctx);
        readerImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        readerImage.setBackgroundColor(0xFF040408);
        readerRoot.addView(readerImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        readerImagePlaceholder = uiKit.tv("加载高清画幅…", 13.5f, UiKit.MUTED);
        readerImagePlaceholder.setGravity(Gravity.CENTER);
        readerRoot.addView(readerImagePlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Gesture capture layer
        View gestureLayer = new View(ctx);
        gestureLayer.setOnTouchListener((v, ev) -> handleStageTouch(ev));
        readerRoot.addView(gestureLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Sleek minimal Top HUD
        topHud = new LinearLayout(ctx);
        topHud.setOrientation(LinearLayout.VERTICAL);
        topHud.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xD8040408, 0x77040408, 0x00040408}));
        topHud.setPadding(uiKit.dp(14), uiKit.dp(12), uiKit.dp(14), uiKit.dp(20));

        segBarRow = new LinearLayout(ctx);
        segBarRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(3));
        segLp.bottomMargin = uiKit.dp(12);
        topHud.addView(segBarRow, segLp);

        LinearLayout hdrRow = new LinearLayout(ctx);
        hdrRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView backBtn = glassIconBtn("‹", 0x9912121e, Color.WHITE, this::closeReader);
        backBtn.setTextSize(17f);
        backBtn.setPadding(uiKit.dp(13), uiKit.dp(4), uiKit.dp(13), uiKit.dp(5));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.rightMargin = uiKit.dp(10);
        hdrRow.addView(backBtn, blp);

        LinearLayout titleWrap = new LinearLayout(ctx);
        titleWrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleLine = new LinearLayout(ctx);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        readerTitleTv = uiKit.tv("", 15f, Color.WHITE);
        readerTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        readerTitleTv.setMaxLines(1);
        readerTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(readerTitleTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        readerAuthorBadge = uiKit.tv("✨ Lyra", 9.5f, 0xFF14100a);
        readerAuthorBadge.setTypeface(Typeface.DEFAULT_BOLD);
        readerAuthorBadge.setPadding(uiKit.dp(7), uiKit.dp(2), uiKit.dp(7), uiKit.dp(2));
        readerAuthorBadge.setBackground(uiKit.gradient(10, GOLD, 0xFFf472b6));
        readerAuthorBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ablp.leftMargin = uiKit.dp(6);
        titleLine.addView(readerAuthorBadge, ablp);
        titleWrap.addView(titleLine);

        readerMetaTv = uiKit.tv("", 10.5f, 0xFFb8b6cc);
        readerMetaTv.setMaxLines(1);
        titleWrap.addView(readerMetaTv);
        hdrRow.addView(titleWrap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        readerAudioBtn = glassIconBtn(audioAutoPlay ? "🔊" : "🔇", 0x9912121e, Color.WHITE, () -> {
            audioAutoPlay = !audioAutoPlay;
            storySp.edit().putBoolean("audio_autoplay", audioAutoPlay).apply();
            readerAudioBtn.setText(audioAutoPlay ? "🔊" : "🔇");
            if (!audioAutoPlay) {
                stopAudio();
            } else if (currentEp != null && currentPanelIdx < currentEp.panels.size()) {
                maybePlayPanelAudio(currentEp, currentEp.panels.get(currentPanelIdx), true);
            }
        });
        LinearLayout.LayoutParams auLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        auLp.leftMargin = uiKit.dp(7);
        hdrRow.addView(readerAudioBtn, auLp);

        readerStarBtn = glassIconBtn("☆", 0x9912121e, Color.WHITE, () -> {
            if (currentEp != null) {
                toggleEpisodeStar(currentEp, !isEpisodeStarred(currentEp.id), readerStarBtn);
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.leftMargin = uiKit.dp(7);
        hdrRow.addView(readerStarBtn, stLp);
        topHud.addView(hdrRow);

        readerRoot.addView(topHud, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Clean-view hint
        cleanHintTv = uiKit.tv("轻点画幅恢复字幕 · 左右翻格 · 下滑退出", 11f, 0xCCffffff);
        cleanHintTv.setPadding(uiKit.dp(13), uiKit.dp(6), uiKit.dp(13), uiKit.dp(6));
        cleanHintTv.setBackground(glassBox(0x77040408, BORDER_SUBTLE, 18));
        cleanHintTv.setVisibility(View.GONE);
        FrameLayout.LayoutParams chLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        chLp.bottomMargin = uiKit.dp(20);
        readerRoot.addView(cleanHintTv, chLp);

        // Floating frosted glass bottom editorial dock
        bottomDock = new LinearLayout(ctx);
        bottomDock.setOrientation(LinearLayout.VERTICAL);
        bottomDock.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00040408, 0x88040408, 0xDD040408}));
        bottomDock.setPadding(uiKit.dp(12), uiKit.dp(28), uiKit.dp(12), uiKit.dp(16));

        LinearLayout subCard = new LinearLayout(ctx);
        subCard.setOrientation(LinearLayout.VERTICAL);
        subCard.setBackground(glassBox(0xD610101a, 0x33FFFFFF, 22));
        subCard.setPadding(uiKit.dp(16), uiKit.dp(14), uiKit.dp(16), uiKit.dp(14));

        // Speaker + mood + page fraction row
        LinearLayout spRow = new LinearLayout(ctx);
        spRow.setGravity(Gravity.CENTER_VERTICAL);
        spRow.setPadding(0, 0, 0, uiKit.dp(9));

        speakerBadge = uiKit.tv("Lyra 🔊", 11.5f, Color.WHITE);
        speakerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        speakerBadge.setPadding(uiKit.dp(10), uiKit.dp(4), uiKit.dp(10), uiKit.dp(4));
        speakerBadge.setBackground(uiKit.ripple(uiKit.gradient(14, UiKit.ACCENT, UiKit.ACCENT2), 14));
        speakerBadge.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            if (currentEp != null && currentPanelIdx < currentEp.panels.size()) {
                maybePlayPanelAudio(currentEp, currentEp.panels.get(currentPanelIdx), true);
            }
        });
        uiKit.pressable(speakerBadge);
        spRow.addView(speakerBadge);

        moodBadge = uiKit.tv("温柔", 10.5f, 0xFFd8d6f0);
        moodBadge.setPadding(uiKit.dp(8), uiKit.dp(3), uiKit.dp(8), uiKit.dp(3));
        moodBadge.setBackground(glassBox(0xFF1f1f30, BORDER_SUBTLE, 12));
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mbLp.leftMargin = uiKit.dp(7);
        spRow.addView(moodBadge, mbLp);

        spRow.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));

        pageBadge = uiKit.tv("1 / 5", 11f, UiKit.MUTED);
        pageBadge.setTypeface(Typeface.DEFAULT_BOLD);
        spRow.addView(pageBadge);
        subCard.addView(spRow);

        dialogueTv = uiKit.tv("", 15.5f, 0xFFF8F7FC);
        dialogueTv.setLineSpacing(uiKit.dp(4.5f), 1.0f);
        subCard.addView(dialogueTv);

        speechTv = uiKit.tv("", 11.5f, LAVENDER);
        speechTv.setTypeface(null, Typeface.ITALIC);
        speechTv.setLineSpacing(uiKit.dp(2.5f), 1.0f);
        speechTv.setPadding(0, uiKit.dp(6), 0, 0);
        speechTv.setVisibility(View.GONE);
        subCard.addView(speechTv);

        // Golden Takeaway card (final panel)
        takeawayBox = new LinearLayout(ctx);
        takeawayBox.setOrientation(LinearLayout.VERTICAL);
        takeawayBox.setBackground(glassBox(0x22F6C177, 0x55F6C177, 14));
        takeawayBox.setPadding(uiKit.dp(12), uiKit.dp(10), uiKit.dp(12), uiKit.dp(10));
        takeawayBox.setVisibility(View.GONE);
        TextView tkHdr = uiKit.tv("💡 今日一念", 11.5f, GOLD);
        tkHdr.setTypeface(Typeface.DEFAULT_BOLD);
        takeawayBox.addView(tkHdr);
        takeawayTv = uiKit.tv("", 13f, 0xFFfef3c7);
        takeawayTv.setLineSpacing(uiKit.dp(3.5f), 1.0f);
        takeawayTv.setPadding(0, uiKit.dp(4), 0, 0);
        takeawayBox.addView(takeawayTv);
        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tkLp.topMargin = uiKit.dp(11);
        subCard.addView(takeawayBox, tkLp);

        // Clean 2-Button Finale Bar (ONLY Favorite or Exit — no sequel choices!)
        finaleBar = new LinearLayout(ctx);
        finaleBar.setOrientation(LinearLayout.HORIZONTAL);
        finaleBar.setGravity(Gravity.CENTER_VERTICAL);
        finaleBar.setVisibility(View.GONE);

        finaleStarBtn = uiKit.tv("☆ 收藏珍藏", 13.5f, Color.WHITE);
        finaleStarBtn.setTypeface(Typeface.DEFAULT_BOLD);
        finaleStarBtn.setGravity(Gravity.CENTER);
        finaleStarBtn.setPadding(uiKit.dp(12), uiKit.dp(11), uiKit.dp(12), uiKit.dp(11));
        finaleStarBtn.setOnClickListener(v -> {
            if (currentEp != null) {
                toggleEpisodeStar(currentEp, !isEpisodeStarred(currentEp.id), finaleStarBtn);
            }
        });
        uiKit.pressable(finaleStarBtn);

        finaleExitBtn = uiKit.tv("退出剧场", 13.5f, Color.WHITE);
        finaleExitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        finaleExitBtn.setGravity(Gravity.CENTER);
        finaleExitBtn.setPadding(uiKit.dp(12), uiKit.dp(11), uiKit.dp(12), uiKit.dp(11));
        finaleExitBtn.setBackground(uiKit.ripple(glassBox(0xFF232334, BORDER_BRIGHT, 16), 16));
        finaleExitBtn.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            closeReader();
        });
        uiKit.pressable(finaleExitBtn);

        LinearLayout.LayoutParams fsBtnLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.35f);
        fsBtnLp.rightMargin = uiKit.dp(9);
        finaleBar.addView(finaleStarBtn, fsBtnLp);
        finaleBar.addView(finaleExitBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout.LayoutParams finLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        finLp.topMargin = uiKit.dp(12);
        subCard.addView(finaleBar, finLp);

        // Minimal airy bottom nav strip (shown on non-final panels)
        navStrip = new LinearLayout(ctx);
        navStrip.setGravity(Gravity.CENTER_VERTICAL);
        navStrip.setPadding(0, uiKit.dp(11), 0, 0);

        TextView prevBtn = glassIconBtn("‹ 上一格", 0xFF1d1d2c, UiKit.TEXT, () -> stepPanel(-1));
        prevBtn.setTextSize(11.5f);
        TextView cleanHint = uiKit.tv("轻点画幅隐藏字幕", 10.5f, 0x88c4c4d8);
        cleanHint.setGravity(Gravity.CENTER);
        cleanHint.setOnClickListener(v -> setCleanView(true));
        TextView nextBtn = uiKit.pill("下一格 ›", UiKit.ACCENT, Color.WHITE, () -> stepPanel(1));
        nextBtn.setTextSize(11.5f);
        nextBtn.setTypeface(Typeface.DEFAULT_BOLD);

        navStrip.addView(prevBtn);
        navStrip.addView(cleanHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        navStrip.addView(nextBtn);
        subCard.addView(navStrip);

        bottomDock.addView(subCard);
        readerRoot.addView(bottomDock, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        return readerRoot;
    }

    private boolean handleStageTouch(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touchDownX = ev.getX();
                touchDownY = ev.getY();
                touchDownTs = System.currentTimeMillis();
                touchMoved = false;
                return true;
            case MotionEvent.ACTION_MOVE:
                float mdx = Math.abs(ev.getX() - touchDownX);
                float mdy = Math.abs(ev.getY() - touchDownY);
                if (mdx > uiKit.dp(12) || mdy > uiKit.dp(12)) touchMoved = true;
                return true;
            case MotionEvent.ACTION_UP:
                float dx = ev.getX() - touchDownX;
                float dy = ev.getY() - touchDownY;
                long dt = System.currentTimeMillis() - touchDownTs;
                int swipeX = uiKit.dp(44);
                int swipeY = uiKit.dp(88);
                if (touchMoved) {
                    if (dy > swipeY && dy > Math.abs(dx) * 1.35f) {
                        if (haptics != null) haptics.paperDismiss();
                        closeReader();
                        return true;
                    }
                    if (Math.abs(dx) > swipeX && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        stepPanel(dx < 0 ? 1 : -1);
                        return true;
                    }
                }
                if (dt < 380) {
                    int w = Math.max(1, readerRoot.getWidth());
                    float frac = ev.getX() / w;
                    if (frac < 0.25f) {
                        stepPanel(-1);
                    } else if (frac > 0.75f) {
                        stepPanel(1);
                    } else {
                        setCleanView(!cleanView);
                    }
                }
                return true;
            default:
                return false;
        }
    }

    private void setCleanView(boolean clean) {
        cleanView = clean;
        if (haptics != null) haptics.tick(readerRoot);
        if (topHud != null) {
            topHud.animate().cancel();
            if (clean) {
                topHud.animate().alpha(0f).setDuration(170).withEndAction(() -> {
                    if (cleanView) topHud.setVisibility(View.GONE);
                }).start();
            } else {
                topHud.setVisibility(View.VISIBLE);
                topHud.animate().alpha(1f).setDuration(170).start();
            }
        }
        if (bottomDock != null) {
            bottomDock.animate().cancel();
            if (clean) {
                bottomDock.animate().alpha(0f).setDuration(170).withEndAction(() -> {
                    if (cleanView) bottomDock.setVisibility(View.GONE);
                }).start();
            } else {
                bottomDock.setVisibility(View.VISIBLE);
                bottomDock.animate().alpha(1f).setDuration(170).start();
            }
        }
        if (cleanHintTv != null) {
            cleanHintTv.setVisibility(clean ? View.VISIBLE : View.GONE);
        }
    }

    private void openReaderWithBundle(EpisodeData epSummary) {
        if (epSummary == null) return;
        readerVisible = true;
        cleanView = false;
        currentPanelIdx = 0;
        currentReaderImageKey = "";
        stopAudio();

        if (topHud != null) {
            topHud.setVisibility(View.VISIBLE);
            topHud.setAlpha(1f);
        }
        if (bottomDock != null) {
            bottomDock.setVisibility(View.VISIBLE);
            bottomDock.setAlpha(1f);
        }
        if (cleanHintTv != null) cleanHintTv.setVisibility(View.GONE);

        currentEp = epSummary;
        if (readerRoot != null) {
            readerRoot.setAlpha(0f);
            readerRoot.setVisibility(View.VISIBLE);
            readerRoot.animate().alpha(1f).setDuration(200).setInterpolator(UiKit.EASE_OUT).start();
        }

        if (isBundleCached(epSummary.id)) {
            EpisodeData localEp = readBundledEpisode(epSummary.id);
            if (localEp != null && !localEp.panels.isEmpty()) {
                localEp.starred = isEpisodeStarred(epSummary.id);
                currentEp = localEp;
                renderCurrentPanel(false);
                return;
            }
        }

        if (epSummary.isActive() || TextUtils.isEmpty(epSummary.bundleUrl)) {
            renderCurrentPanel(false);
            loadEpisodeDetailAsync(epSummary.id, true);
            return;
        }

        // Download bundle on demand if not auto-downloaded yet
        clearedWatchedIds.remove(epSummary.id);
        renderCurrentPanel(false);
        if (readerImagePlaceholder != null) {
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            readerImagePlaceholder.setText("⬇ 正在打包下载整集 Bundle（高清图 + Lyra 语音）…");
        }
        final String eid = epSummary.id;
        final String burl = epSummary.bundleUrl;
        ioPool.execute(() -> {
            boolean ok = downloadAndUnpackBundleSync(eid, burl);
            ui.post(() -> {
                if (destroyed) return;
                updateHeaderAndFilters();
                rebuildShelfContent();
                if (!readerVisible || currentEp == null || !eid.equals(currentEp.id)) return;
                if (ok) {
                    EpisodeData unpacked = readBundledEpisode(eid);
                    if (unpacked != null) {
                        unpacked.starred = isEpisodeStarred(eid);
                        currentEp = unpacked;
                        renderCurrentPanel(false);
                        return;
                    }
                }
                loadEpisodeDetailAsync(eid, true);
            });
        });
    }

    private EpisodeData readBundledEpisode(String epId) {
        try {
            File mf = new File(bundleDirFor(epId), "episode.json");
            if (!mf.isFile()) return null;
            byte[] raw = readFileBytes(mf);
            return parseEpisode(new JSONObject(new String(raw, StandardCharsets.UTF_8)));
        } catch (Throwable ignored) {
            return null;
        }
    }

    void closeReader() {
        if (!readerVisible) return;
        readerVisible = false;
        stopAudio();
        if (readerRoot != null) {
            readerRoot.animate().cancel();
            readerRoot.animate().alpha(0f).setDuration(160).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> {
                        if (!readerVisible) readerRoot.setVisibility(View.GONE);
                    }).start();
        }
        updateHeaderAndFilters();
        rebuildShelfContent();
    }

    private void stepPanel(int delta) {
        if (currentEp == null || currentEp.panels.isEmpty()) return;
        int next = currentPanelIdx + delta;
        if (next < 0) {
            if (haptics != null) haptics.paperSnapBack();
            return;
        }
        if (next >= currentEp.panels.size()) {
            if (haptics != null) haptics.paperSnapBack();
            return;
        }
        currentPanelIdx = next;
        if (haptics != null) haptics.pageFlip();
        renderCurrentPanel(true);
    }

    private void updateFinaleStarStyle(boolean starred) {
        if (finaleStarBtn == null) return;
        if (starred) {
            finaleStarBtn.setText("★ 已珍藏 · 永久保留");
            finaleStarBtn.setBackground(uiKit.ripple(uiKit.gradient(16, GOLD_DEEP, GOLD), 16));
            finaleStarBtn.setTextColor(0xFF14100a);
        } else {
            finaleStarBtn.setText("☆ 收藏珍藏");
            finaleStarBtn.setBackground(uiKit.ripple(uiKit.gradient(16, UiKit.ACCENT, UiKit.ACCENT2), 16));
            finaleStarBtn.setTextColor(Color.WHITE);
        }
    }

    private void renderCurrentPanel(boolean animate) {
        if (currentEp == null || readerRoot == null) return;
        EpisodeData ep = currentEp;
        boolean starred = isEpisodeStarred(ep.id);

        readerTitleTv.setText(ep.title);
        readerAuthorBadge.setVisibility(ep.isLyraAuthored() ? View.VISIBLE : View.GONE);
        readerAudioBtn.setText(audioAutoPlay ? "🔊" : "🔇");
        readerStarBtn.setText(starred ? "★" : "☆");
        readerStarBtn.setTextColor(starred ? GOLD : Color.WHITE);
        updateFinaleStarStyle(starred);

        int total = Math.max(ep.panels.size(), ep.panelCount);
        segBarRow.removeAllViews();
        for (int i = 0; i < total; i++) {
            View seg = new View(ctx);
            int c = (i < currentPanelIdx) ? GOLD
                    : (i == currentPanelIdx ? Color.WHITE : 0x38ffffff);
            seg.setBackground(uiKit.rounded(c, 2));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
            if (i + 1 < total) slp.rightMargin = uiKit.dp(4);
            segBarRow.addView(seg, slp);
        }

        if (ep.panels.isEmpty()) {
            readerMetaTv.setText(ep.isActive()
                    ? (!TextUtils.isEmpty(ep.stageDetail) ? ep.stageDetail : "剧本与画面制作中…")
                    : ("error".equals(ep.status) ? ("出错: " + ep.error) : "正在准备整集资源…"));
            readerImage.setImageDrawable(null);
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            speakerBadge.setText("Lyra");
            moodBadge.setText(ep.status);
            pageBadge.setText("—");
            dialogueTv.setText(!TextUtils.isEmpty(ep.summary) ? ep.summary : "请稍候…");
            speechTv.setVisibility(View.GONE);
            takeawayBox.setVisibility(View.GONE);
            finaleBar.setVisibility(View.GONE);
            navStrip.setVisibility(View.GONE);
            return;
        }

        if (currentPanelIdx >= ep.panels.size()) currentPanelIdx = ep.panels.size() - 1;
        PanelData p = ep.panels.get(currentPanelIdx);
        boolean isLast = (currentPanelIdx == ep.panels.size() - 1);
        if (isLast && !ep.isActive()) {
            markWatched(ep.id);
        }

        boolean localBundled = isBundleCached(ep.id);
        String srTag = p.srApplied
                ? ("0.75B SR" + (p.width > 0 ? (" · " + p.width + "×" + p.height) : ""))
                : ("ready".equals(p.status) ? (p.width + "×" + p.height) : "冲印中…");
        readerMetaTv.setText(srTag + (localBundled ? " · 离线包" : "") + (starred ? " · ★ 永久保留" : ""));

        boolean hasPanelAudio = !TextUtils.isEmpty(p.audioUrl) || !TextUtils.isEmpty(p.audioFile);
        speakerBadge.setText((!TextUtils.isEmpty(p.speaker) ? p.speaker : "Lyra") + (hasPanelAudio ? " 🔊" : ""));
        moodBadge.setText(moodLabel(p.mood));
        pageBadge.setText((currentPanelIdx + 1) + " / " + ep.panels.size());
        dialogueTv.setText(!TextUtils.isEmpty(p.dialogue) ? p.dialogue : "……");

        if (!TextUtils.isEmpty(p.speech)) {
            speechTv.setText(p.speech);
            speechTv.setVisibility(View.VISIBLE);
        } else {
            speechTv.setVisibility(View.GONE);
        }

        if (isLast && !TextUtils.isEmpty(ep.takeaway)) {
            takeawayBox.setVisibility(View.VISIBLE);
            takeawayTv.setText(ep.takeaway);
        } else {
            takeawayBox.setVisibility(View.GONE);
        }

        // On final panel: ONLY Favorite or Exit! On earlier panels: airy nav strip.
        if (isLast && !ep.isActive()) {
            finaleBar.setVisibility(View.VISIBLE);
            navStrip.setVisibility(View.GONE);
        } else {
            finaleBar.setVisibility(View.GONE);
            navStrip.setVisibility(View.VISIBLE);
        }

        // Load panel image (prefer offline bundle file first!)
        File localImg = resolveLocalPanelImage(ep.id, p);
        if (localImg != null) {
            final String imgKey = localImg.getAbsolutePath();
            if (!imgKey.equals(currentReaderImageKey)) {
                currentReaderImageKey = imgKey;
                Bitmap hit = memCache.get(imgKey);
                if (hit != null) {
                    readerImagePlaceholder.setVisibility(View.GONE);
                    showReaderBitmap(hit, animate);
                } else {
                    loadLocalBitmapAsync(localImg, 0, bmp -> {
                        if (!readerVisible || !imgKey.equals(currentReaderImageKey)) return;
                        if (bmp != null) {
                            readerImagePlaceholder.setVisibility(View.GONE);
                            showReaderBitmap(bmp, true);
                        }
                    });
                }
            }
        } else if (!TextUtils.isEmpty(p.imageUrl)) {
            final String imgKey = p.imageUrl;
            if (!imgKey.equals(currentReaderImageKey)) {
                currentReaderImageKey = imgKey;
                Bitmap cached = memCache.get(cacheKey(imgKey, 0));
                if (cached != null) {
                    readerImagePlaceholder.setVisibility(View.GONE);
                    showReaderBitmap(cached, animate);
                } else {
                    readerImagePlaceholder.setVisibility(View.VISIBLE);
                    readerImagePlaceholder.setText("加载高清画幅…");
                    loadStoryImageAsync(imgKey, 0, bmp -> {
                        if (!readerVisible || !imgKey.equals(currentReaderImageKey)) return;
                        if (bmp != null) {
                            readerImagePlaceholder.setVisibility(View.GONE);
                            showReaderBitmap(bmp, true);
                        } else {
                            readerImagePlaceholder.setText("画面加载失败，请检查局域网连接");
                        }
                    });
                }
            }
        } else {
            currentReaderImageKey = "";
            readerImage.setImageDrawable(null);
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            readerImagePlaceholder.setText("✨ 本格正在 0.75B NPU 超分冲印中…");
        }

        // Play Lyra's voice
        maybePlayPanelAudio(ep, p, false);

        // Prefetch next panel bitmap
        if (currentPanelIdx + 1 < ep.panels.size()) {
            PanelData np = ep.panels.get(currentPanelIdx + 1);
            File nImg = resolveLocalPanelImage(ep.id, np);
            if (nImg != null) loadLocalBitmapAsync(nImg, 0, null);
            else if (!TextUtils.isEmpty(np.imageUrl)) loadStoryImageAsync(np.imageUrl, 0, null);
        }
    }

    private void showReaderBitmap(Bitmap bmp, boolean animate) {
        readerImage.animate().cancel();
        readerImage.setImageBitmap(bmp);
        if (animate) {
            readerImage.setAlpha(0.58f);
            readerImage.setScaleX(0.985f);
            readerImage.setScaleY(0.985f);
            readerImage.animate().alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(210).setInterpolator(UiKit.EASE_OUT).start();
        } else {
            readerImage.setAlpha(1f);
            readerImage.setScaleX(1f);
            readerImage.setScaleY(1f);
        }
    }

    private static String moodLabel(String mood) {
        if (mood == null) return "温柔";
        switch (mood.toLowerCase(Locale.US)) {
            case "playful": return "轻快";
            case "tender": return "轻声";
            case "dry": return "毒舌";
            case "firm": return "笃定";
            default: return "温柔";
        }
    }

    // --------------------------------------------------------- Network & Sync
    void refreshEpisodes(boolean silent) {
        if (destroyed) return;
        ioPool.execute(() -> {
            try {
                String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories?limit=80", null, 8000);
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

                ui.post(() -> {
                    if (destroyed) return;
                    if (!parsedPresets.isEmpty() && parsedPresets.size() != presets.size()) {
                        presets.clear();
                        presets.addAll(parsedPresets);
                        rebuildPresetChips();
                    }
                    // Merge server starred flags into local protected starredIds set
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
                        storySp.edit().putStringSet("starred_ids", new HashSet<>(starredIds)).apply();
                    }

                    episodes.clear();
                    episodes.addAll(parsed);
                    enqueueAutoDownloads();
                    updateHeaderAndFilters();
                    rebuildShelfContent();
                    if (host != null) host.onStoryStateChanged();
                    schedulePollIfNeeded();
                });
            } catch (Exception e) {
                List<EpisodeData> offline = listOfflineBundledEpisodes();
                ui.post(() -> {
                    if (destroyed) return;
                    if (episodes.isEmpty() && !offline.isEmpty()) {
                        episodes.addAll(offline);
                        updateHeaderAndFilters();
                        rebuildShelfContent();
                    }
                    if (!silent && shelfSubTv != null) {
                        shelfSubTv.setText(offline.isEmpty()
                                ? ("离线 · 无法连接 " + prefs.getServerUrl())
                                : ("离线模式 · 本地已缓存 " + offline.size() + " 集可直接观看"));
                    }
                });
            }
        });
    }

    private List<EpisodeData> listOfflineBundledEpisodes() {
        List<EpisodeData> out = new ArrayList<>();
        File[] dirs = bundlesDir.listFiles();
        if (dirs == null) return out;
        for (File d : dirs) {
            if (d.isDirectory() && isBundleCached(d.getName())) {
                EpisodeData ep = readBundledEpisode(d.getName());
                if (ep != null) {
                    ep.starred = isEpisodeStarred(ep.id);
                    out.add(ep);
                }
            }
        }
        return out;
    }

    private void loadEpisodeDetailAsync(String epId, boolean showErrorToast) {
        if (destroyed || TextUtils.isEmpty(epId)) return;
        ioPool.execute(() -> {
            try {
                String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories/" + epId, null, 8000);
                EpisodeData full = parseEpisode(new JSONObject(json));
                ui.post(() -> {
                    if (destroyed) return;
                    if (currentEp != null && epId.equals(currentEp.id)) {
                        full.starred = isEpisodeStarred(epId) || full.starred;
                        currentEp = full;
                        renderCurrentPanel(false);
                    }
                    if (full.isActive()) schedulePollIfNeeded();
                });
            } catch (Exception e) {
                if (showErrorToast) {
                    ui.post(() -> Toast.makeText(ctx, "读取分镜失败: " + e.getMessage(), Toast.LENGTH_SHORT).show());
                }
            }
        });
    }

    private void createNewEpisode() {
        if (creating) return;
        creating = true;
        if (createBtn != null) createBtn.setText("排期中…");
        hideKeyboard();

        final String preset = selectedPresetId;
        final String theme = themeInput != null ? themeInput.getText().toString().trim() : "";
        final int panels = selectedPanels;

        ioPool.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("preset", preset);
                req.put("panels", panels);
                if (!TextUtils.isEmpty(theme)) req.put("theme", theme);
                String resp = httpRequest("POST", prefs.getServerUrl() + "/api/stories/create", req.toString(), 12000);
                EpisodeData created = parseEpisode(new JSONObject(resp));
                ui.post(() -> {
                    creating = false;
                    if (createBtn != null) createBtn.setText("✨ 开拍一集");
                    if (themeInput != null) themeInput.setText("");
                    composerExpanded = false;
                    if (composerCard != null) composerCard.setVisibility(View.GONE);
                    if (composeToggleBtn != null) composeToggleBtn.setText("＋");
                    if (haptics != null) haptics.confirmDone();
                    Toast.makeText(ctx, "🎬 已开拍，成片后会自动离线下载", Toast.LENGTH_SHORT).show();
                    episodes.add(0, created);
                    updateHeaderAndFilters();
                    rebuildShelfContent();
                    refreshEpisodes(true);
                });
            } catch (Exception e) {
                ui.post(() -> {
                    creating = false;
                    if (createBtn != null) createBtn.setText("✨ 开拍一集");
                    Toast.makeText(ctx, "开拍失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        });
    }

    private void toggleEpisodeStar(EpisodeData ep, boolean starred, View hapticAnchor) {
        if (ep == null) return;
        final String epId = ep.id;
        if (haptics != null) haptics.markSwitch(hapticAnchor, starred);
        persistStarLocal(ep, starred);
        for (EpisodeData e : episodes) {
            if (epId.equals(e.id)) e.starred = starred;
        }
        if (currentEp != null && epId.equals(currentEp.id)) {
            currentEp.starred = starred;
            renderCurrentPanel(false);
        }
        updateHeaderAndFilters();
        rebuildShelfContent();
        if (starred) {
            enqueueAutoDownloads();
            Toast.makeText(ctx, "★ 已收藏珍藏 · 本地缓存将永久保留", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(ctx, "已取消收藏", Toast.LENGTH_SHORT).show();
        }

        ioPool.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("starred", starred);
                httpRequest("POST", prefs.getServerUrl() + "/api/stories/" + epId + "/star", req.toString(), 6000);
            } catch (Exception ignored) {
            }
        });
    }

    private void deleteEpisodeAsync(String epId) {
        ioPool.execute(() -> {
            try {
                httpRequest("DELETE", prefs.getServerUrl() + "/api/stories/" + epId, null, 6000);
                deleteRecursive(bundleDirFor(epId));
                ui.post(() -> {
                    starredIds.remove(epId);
                    watchedIds.remove(epId);
                    clearedWatchedIds.remove(epId);
                    storySp.edit()
                            .putStringSet("starred_ids", new HashSet<>(starredIds))
                            .putStringSet("watched_ids", new HashSet<>(watchedIds))
                            .putStringSet("cleared_watched_ids", new HashSet<>(clearedWatchedIds))
                            .apply();
                    for (int i = episodes.size() - 1; i >= 0; i--) {
                        if (epId.equals(episodes.get(i).id)) episodes.remove(i);
                    }
                    if (currentEp != null && epId.equals(currentEp.id)) closeReader();
                    updateHeaderAndFilters();
                    rebuildShelfContent();
                    if (host != null) host.onStoryStateChanged();
                    Toast.makeText(ctx, "已删除剧集", Toast.LENGTH_SHORT).show();
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(ctx, "删除失败: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void schedulePollIfNeeded() {
        ui.removeCallbacks(pollTick);
        if (destroyed) return;
        if (hasActiveEpisode() || (readerVisible && currentEp != null && currentEp.isActive())) {
            ui.postDelayed(pollTick, 2800);
        }
    }

    private void hideKeyboard() {
        if (themeInput == null) return;
        try {
            InputMethodManager imm = (InputMethodManager) ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(themeInput.getWindowToken(), 0);
        } catch (Throwable ignored) {
        }
    }

    private static String cacheKey(String imageUrl, int maxW) {
        return imageUrl + "@" + maxW;
    }

    private File cacheFileFor(String imageUrl) {
        String safe = imageUrl.replaceAll("[^a-zA-Z0-9._-]", "_");
        if (safe.length() > 96) safe = safe.substring(safe.length() - 96);
        return new File(mediaCacheDir, safe);
    }

    interface BitmapCallback {
        void onBitmap(Bitmap bmp);
    }

    private void loadLocalBitmapAsync(File file, int maxWidthPx, BitmapCallback cb) {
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
            if (cb != null) {
                ui.post(() -> {
                    if (!destroyed) cb.onBitmap(out);
                });
            }
        });
    }

    private void loadStoryImageAsync(String imageUrl, int maxWidthPx, BitmapCallback cb) {
        final String key = cacheKey(imageUrl, maxWidthPx);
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
            if (cb != null) {
                ui.post(() -> {
                    if (!destroyed) cb.onBitmap(out);
                });
            }
        });
    }

    private static Bitmap decodeFileScaled(File f, int maxWidthPx) {
        if (maxWidthPx <= 0) {
            return BitmapFactory.decodeFile(f.getAbsolutePath());
        }
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(f.getAbsolutePath(), o);
        int sample = 1;
        while (o.outWidth > 0 && (o.outWidth / sample) > maxWidthPx * 2) {
            sample *= 2;
        }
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

    private static EpisodeData parseEpisode(JSONObject o) {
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

