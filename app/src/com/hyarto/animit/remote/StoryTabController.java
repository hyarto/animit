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
 * Native Immersive Story Theater & Lyra Thinking Salon (v2.7.0).
 * - Downloads self-contained episode bundles (/api/stories/<id>/bundle.zip: episode.json + WebP + Lyra MP3).
 * - Auto-plays Lyra's expressive English voice per panel via MediaPlayer (with mute/replay toggle).
 * - Tracks watched episodes and supports 1-tap cleanup of watched/single local bundles after reading.
 */
final class StoryTabController {
    interface Host {
        void onStoryStateChanged();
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
        final List<String> choices = new ArrayList<>();
        final List<PanelData> panels = new ArrayList<>();

        boolean isActive() {
            return "queued".equals(status) || "scripting".equals(status)
                    || "encoding".equals(status) || "rendering".equals(status)
                    || "sr".equals(status);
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
    private final File mediaCacheDir;
    private final File bundlesDir;
    private final LruCache<String, Bitmap> memCache;

    private final List<PresetInfo> presets = new ArrayList<>();
    private final List<EpisodeData> episodes = new ArrayList<>();
    private final Set<String> watchedIds = new HashSet<>();
    private String selectedPresetId = "lyra_philosophy";
    private int selectedPanels = 4;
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
    private LinearLayout presetRow;
    private EditText themeInput;
    private TextView panelCountChip;
    private TextView createBtn;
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
    private TextView framingTv;
    private TextView dialogueTv;
    private TextView speechTv;
    private LinearLayout takeawayBox;
    private TextView takeawayTv;
    private LinearLayout choicesBox;
    private TextView choiceBtn1;
    private TextView choiceBtn2;
    private TextView clearThisBundleBtn;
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

        this.mediaCacheDir = new File(ctx.getCacheDir(), "story_media");
        if (!mediaCacheDir.exists()) mediaCacheDir.mkdirs();
        this.bundlesDir = new File(ctx.getFilesDir(), "story_bundles");
        if (!bundlesDir.exists()) bundlesDir.mkdirs();

        int maxKb = (int) Math.min(28 * 1024L, Runtime.getRuntime().maxMemory() / 1024L / 8L);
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
            updateClearCacheButton();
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
        memCache.evictAll();
    }

    // --------------------------------------------------------- Bundle Storage Helpers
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

    private long totalCachedBundleBytes() {
        return bundleDirBytes(bundlesDir) + bundleDirBytes(mediaCacheDir);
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
            updateClearCacheButton();
        }
    }

    private boolean clearSingleBundle(String epId) {
        if (TextUtils.isEmpty(epId)) return false;
        File dir = bundleDirFor(epId);
        long freed = bundleDirBytes(dir);
        deleteRecursive(dir);
        memCache.evictAll();
        updateClearCacheButton();
        rebuildEpisodeGrid();
        return freed > 0;
    }

    private void onClearCacheClicked() {
        File[] dirs = bundlesDir.listFiles();
        List<File> watchedBundles = new ArrayList<>();
        List<File> allBundles = new ArrayList<>();
        long watchedBytes = 0;
        long allBytes = 0;
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                long sz = bundleDirBytes(d);
                allBundles.add(d);
                allBytes += sz;
                if (watchedIds.contains(d.getName())) {
                    watchedBundles.add(d);
                    watchedBytes += sz;
                }
            }
        }
        long coverBytes = bundleDirBytes(mediaCacheDir);
        if (!watchedBundles.isEmpty()) {
            for (File d : watchedBundles) deleteRecursive(d);
            memCache.evictAll();
            if (haptics != null) haptics.confirmDone();
            Toast.makeText(ctx, String.format(Locale.US, "已清理 %d 集已看缓存（释放 %.1f MB）",
                    watchedBundles.size(), watchedBytes / 1048576.0), Toast.LENGTH_SHORT).show();
            updateClearCacheButton();
            rebuildEpisodeGrid();
            return;
        }
        if (allBytes + coverBytes <= 0) {
            Toast.makeText(ctx, "手机本地暂无剧场缓存", Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(ctx)
                .setTitle("清理全部小剧场本地缓存？")
                .setMessage(String.format(Locale.US, "当前已缓存 %d 集（共 %.1f MB）。清理后仅删除手机副本，盒子与 HF 归档不受影响。",
                        allBundles.size(), (allBytes + coverBytes) / 1048576.0))
                .setPositiveButton("全部清理", (dlg, w) -> {
                    for (File d : allBundles) deleteRecursive(d);
                    deleteRecursive(mediaCacheDir);
                    mediaCacheDir.mkdirs();
                    memCache.evictAll();
                    if (haptics != null) haptics.confirmDone();
                    Toast.makeText(ctx, "已清空全部本地剧场缓存", Toast.LENGTH_SHORT).show();
                    updateClearCacheButton();
                    rebuildEpisodeGrid();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void updateClearCacheButton() {
        if (clearCacheBtn == null) return;
        File[] dirs = bundlesDir.listFiles();
        int watchedCnt = 0;
        long watchedBytes = 0;
        long totalBytes = bundleDirBytes(mediaCacheDir);
        if (dirs != null) {
            for (File d : dirs) {
                if (!d.isDirectory()) continue;
                long sz = bundleDirBytes(d);
                totalBytes += sz;
                if (watchedIds.contains(d.getName())) {
                    watchedCnt++;
                    watchedBytes += sz;
                }
            }
        }
        if (watchedCnt > 0) {
            clearCacheBtn.setVisibility(View.VISIBLE);
            clearCacheBtn.setText(String.format(Locale.US, "🧹 清已看 (%.1fM)", watchedBytes / 1048576.0));
            clearCacheBtn.setBackground(uiKit.ripple(uiKit.rounded(0xFF7c2d12, 20), 20));
            clearCacheBtn.setTextColor(0xFFfde68a);
        } else if (totalBytes > 256 * 1024) {
            clearCacheBtn.setVisibility(View.VISIBLE);
            clearCacheBtn.setText(String.format(Locale.US, "🧹 缓存 %.1fM", totalBytes / 1048576.0));
            clearCacheBtn.setBackground(uiKit.ripple(uiKit.rounded(UiKit.SURFACE2, 20), 20));
            clearCacheBtn.setTextColor(UiKit.MUTED);
        } else {
            clearCacheBtn.setVisibility(View.GONE);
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
        // Fallback: fetch single audio file to cache if not bundled yet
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

    // --------------------------------------------------------- Shelf View
    View buildShelfView() {
        shelfRoot = new FrameLayout(ctx);
        shelfRoot.setBackgroundColor(UiKit.BG);
        shelfRoot.setVisibility(View.GONE);

        ScrollView sv = new ScrollView(ctx);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(ctx);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(uiKit.dp(14), uiKit.dp(6), uiKit.dp(14), uiKit.dp(28));

        // Top info bar
        LinearLayout topBar = new LinearLayout(ctx);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, uiKit.dp(2), 0, uiKit.dp(10));

        LinearLayout titleCol = new LinearLayout(ctx);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        TextView hdr = uiKit.tv("Lyra 思维沙龙 & 情景小剧场", 16.5f, UiKit.TEXT);
        hdr.setTypeface(Typeface.DEFAULT_BOLD);
        titleCol.addView(hdr);
        shelfSubTv = uiKit.tv("哲学 · 文学 · 冷知识 · Lyra 语音伴读（整集打包离线看）", 11.5f, UiKit.MUTED);
        titleCol.addView(shelfSubTv);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        clearCacheBtn = uiKit.pill("🧹 清已看", UiKit.SURFACE2, UiKit.MUTED, this::onClearCacheClicked);
        clearCacheBtn.setTextSize(11.5f);
        clearCacheBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams ccLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ccLp.rightMargin = uiKit.dp(6);
        topBar.addView(clearCacheBtn, ccLp);

        TextView refBtn = uiKit.pill("↻", UiKit.SURFACE2, UiKit.TEXT, () -> refreshEpisodes(false));
        topBar.addView(refBtn);
        col.addView(topBar);

        // Composer card
        LinearLayout composer = new LinearLayout(ctx);
        composer.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable compBg = uiKit.rounded(UiKit.SURFACE, 16);
        compBg.setStroke(uiKit.dp(1), 0xFF2a2a3a);
        composer.setBackground(compBg);
        composer.setPadding(uiKit.dp(12), uiKit.dp(12), uiKit.dp(12), uiKit.dp(12));

        TextView pLbl = uiKit.tv("选择沙龙主题 / 剧场风格", 12f, UiKit.MUTED);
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
        themeInput.setHint("想聊的哲学/文学/冷知识，或自定义情景（可留空直接开演）");
        themeInput.setHintTextColor(0xFF6e6e85);
        themeInput.setTextColor(UiKit.TEXT);
        themeInput.setTextSize(13f);
        themeInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        themeInput.setMaxLines(3);
        themeInput.setBackground(uiKit.rounded(UiKit.SURFACE2, 12));
        themeInput.setPadding(uiKit.dp(12), uiKit.dp(10), uiKit.dp(12), uiKit.dp(10));
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inpLp.topMargin = uiKit.dp(10);
        composer.addView(themeInput, inpLp);

        LinearLayout actRow = new LinearLayout(ctx);
        actRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = uiKit.dp(10);

        panelCountChip = uiKit.pill("🎞 4 格", UiKit.SURFACE2, UiKit.TEXT, () -> {
            selectedPanels = (selectedPanels == 4) ? 5 : (selectedPanels == 5 ? 6 : 4);
            panelCountChip.setText("🎞 " + selectedPanels + " 格");
        });
        actRow.addView(panelCountChip);

        View spacer = new View(ctx);
        actRow.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1));

        createBtn = uiKit.pill("✨ 开拍一集", UiKit.ACCENT, Color.WHITE, () -> createNewEpisode(null, null));
        createBtn.setTypeface(Typeface.DEFAULT_BOLD);
        actRow.addView(createBtn);
        composer.addView(actRow, actLp);

        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        compLp.bottomMargin = uiKit.dp(14);
        col.addView(composer, compLp);

        // Shelf section header
        TextView listHdr = uiKit.tv("剧场架 · 点击下载整集 Bundle 并沉浸观看（长按清缓存/收藏/删除）", 11.5f, UiKit.MUTED);
        listHdr.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        col.addView(listHdr);

        episodeGrid = new LinearLayout(ctx);
        episodeGrid.setOrientation(LinearLayout.VERTICAL);
        col.addView(episodeGrid);

        shelfEmptyTv = uiKit.tv("还没有剧场集数，点上方「✨ 开拍一集」让 Lyra 给你演第一话吧。", 13f, UiKit.MUTED);
        shelfEmptyTv.setGravity(Gravity.CENTER);
        shelfEmptyTv.setPadding(uiKit.dp(20), uiKit.dp(32), uiKit.dp(20), uiKit.dp(32));
        col.addView(shelfEmptyTv);

        sv.addView(col);
        shelfRoot.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return shelfRoot;
    }

    private void rebuildPresetChips() {
        if (presetRow == null) return;
        presetRow.removeAllViews();
        presetViews.clear();
        for (PresetInfo p : presets) {
            boolean sel = p.id.equals(selectedPresetId);
            TextView chip = uiKit.pill(p.label, sel ? UiKit.ACCENT : UiKit.SURFACE2,
                    sel ? Color.WHITE : UiKit.TEXT, () -> {
                        selectedPresetId = p.id;
                        updatePresetChipStyles();
                    });
            chip.setTextSize(12f);
            uiKit.addChip(presetRow, chip);
            presetViews.put(p.id, chip);
        }
    }

    private void updatePresetChipStyles() {
        for (Map.Entry<String, TextView> e : presetViews.entrySet()) {
            boolean sel = e.getKey().equals(selectedPresetId);
            TextView v = e.getValue();
            v.setBackground(uiKit.ripple(
                    sel ? uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
            v.setTextColor(sel ? Color.WHITE : UiKit.TEXT);
        }
    }

    private void rebuildEpisodeGrid() {
        if (episodeGrid == null) return;
        episodeGrid.removeAllViews();
        shelfEmptyTv.setVisibility(episodes.isEmpty() ? View.VISIBLE : View.GONE);
        if (episodes.isEmpty()) return;

        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int gap = uiKit.dp(10);
        int cardW = (screenW - uiKit.dp(28) - gap) / 2;
        int cardH = Math.round(cardW * 1.48f);

        for (int i = 0; i < episodes.size(); i += 2) {
            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = gap;

            View left = buildEpisodeCard(episodes.get(i), cardW, cardH);
            LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(0, cardH, 1);
            llp.rightMargin = gap / 2;
            row.addView(left, llp);

            if (i + 1 < episodes.size()) {
                View right = buildEpisodeCard(episodes.get(i + 1), cardW, cardH);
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

    private View buildEpisodeCard(EpisodeData ep, int cardW, int cardH) {
        FrameLayout card = new FrameLayout(ctx);
        card.setBackgroundColor(UiKit.SURFACE);
        uiKit.roundClip(card, 14);
        uiKit.pressable(card);

        ImageView cover = new ImageView(ctx);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackgroundColor(0xFF191926);
        card.addView(cover, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Prefer local bundle cover if cached
        File localCover = new File(bundleDirFor(ep.id), "panel_01.webp");
        if (localCover.isFile()) {
            loadLocalBitmapAsync(localCover, Math.max(360, cardW), bmp -> {
                if (bmp != null) cover.setImageBitmap(bmp);
            });
        } else if (!TextUtils.isEmpty(ep.coverUrl)) {
            loadStoryImageAsync(ep.coverUrl, Math.max(360, cardW), bmp -> {
                if (bmp != null) cover.setImageBitmap(bmp);
            });
        } else {
            TextView wait = uiKit.tv(ep.isActive() ? "✨ 拍摄中…" : ("error".equals(ep.status) ? "⚠ 出错" : "🎬"),
                    14f, UiKit.MUTED);
            wait.setGravity(Gravity.CENTER);
            card.addView(wait, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        // Bottom dark scrim
        View scrim = new View(ctx);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0x77090910, 0xEE090910}));
        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (cardH * 0.58f), Gravity.BOTTOM);
        card.addView(scrim, slp);

        // Top badges row
        LinearLayout topBadges = new LinearLayout(ctx);
        topBadges.setOrientation(LinearLayout.HORIZONTAL);
        topBadges.setGravity(Gravity.CENTER_VERTICAL);
        topBadges.setPadding(uiKit.dp(8), uiKit.dp(8), uiKit.dp(8), 0);

        String badgeTxt = ep.isLyraAuthored() ? "✨ Lyra 亲笔"
                : ("essay".equals(ep.kind) ? "💡 沙龙" : "🎬 剧场");
        TextView kindBadge = uiKit.tv(badgeTxt, 10f, Color.WHITE);
        kindBadge.setTypeface(Typeface.DEFAULT_BOLD);
        kindBadge.setPadding(uiKit.dp(7), uiKit.dp(3), uiKit.dp(7), uiKit.dp(3));
        kindBadge.setBackground(ep.isLyraAuthored()
                ? uiKit.gradient(10, 0xFFf59e0b, 0xFFec4899)
                : uiKit.rounded(0xBB161622, 10));
        topBadges.addView(kindBadge);

        topBadges.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));

        boolean cached = isBundleCached(ep.id);
        boolean watched = watchedIds.contains(ep.id);
        if (ep.isActive()) {
            TextView st = uiKit.tv(ep.readyPanels + "/" + ep.panelCount, 10f, 0xFF111118);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(uiKit.rounded(UiKit.WARN_AMBER, 10));
            topBadges.addView(st);
        } else {
            StringBuilder rb = new StringBuilder();
            if (ep.hasAudio) rb.append("🎙");
            if (cached) rb.append(rb.length() > 0 ? " ⬇" : "⬇");
            if (watched) rb.append(rb.length() > 0 ? " ✓" : "✓");
            if (ep.starred) rb.append(rb.length() > 0 ? " ★" : "★");
            if (rb.length() > 0) {
                TextView st = uiKit.tv(rb.toString(), 10f, ep.starred ? UiKit.WARN_AMBER : UiKit.OK_GREEN);
                st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
                st.setBackground(uiKit.rounded(0xBB101018, 10));
                topBadges.addView(st);
            }
        }
        card.addView(topBadges, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Bottom text block
        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        info.setPadding(uiKit.dp(10), uiKit.dp(6), uiKit.dp(10), uiKit.dp(10));

        TextView titleTv = uiKit.tv(ep.title, 13.5f, Color.WHITE);
        titleTv.setTypeface(Typeface.DEFAULT_BOLD);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(titleTv);

        String sub;
        if (ep.isActive()) {
            sub = !TextUtils.isEmpty(ep.stageDetail) ? ep.stageDetail : ("制作中 · " + ep.status);
        } else if ("error".equals(ep.status)) {
            sub = "⚠ " + (!TextUtils.isEmpty(ep.error) ? ep.error : "生成失败");
        } else {
            String szTag = cached
                    ? String.format(Locale.US, " · 离线 %.1fM", bundleDirBytes(bundleDirFor(ep.id)) / 1048576.0)
                    : (ep.bundleBytes > 0 ? String.format(Locale.US, " · %.1fM", ep.bundleBytes / 1048576.0) : "");
            sub = ep.readyPanels + "格"
                    + (ep.hasAudio ? " · 有声" : "")
                    + (ep.hfArchived ? " · ☁" : "")
                    + szTag;
        }
        TextView metaTv = uiKit.tv(sub, 10.5f, ep.isActive() ? UiKit.WARN_AMBER : (cached ? UiKit.OK_GREEN : 0xFFc4c4d8));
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

    private void showEpisodeActionMenu(EpisodeData ep) {
        boolean cached = isBundleCached(ep.id);
        List<String> opts = new ArrayList<>();
        List<Runnable> acts = new ArrayList<>();

        if (cached) {
            long sz = bundleDirBytes(bundleDirFor(ep.id));
            opts.add(String.format(Locale.US, "🧹 清理本集本地缓存 (%.1f MB)", sz / 1048576.0));
            acts.add(() -> {
                clearSingleBundle(ep.id);
                if (haptics != null) haptics.confirmDone();
                Toast.makeText(ctx, "已清理本集手机缓存（盒子/HF 完好保留）", Toast.LENGTH_SHORT).show();
            });
            opts.add("↻ 重新下载整集 Bundle");
            acts.add(() -> {
                clearSingleBundle(ep.id);
                openReaderWithBundle(ep);
            });
        } else if (!ep.isActive() && !TextUtils.isEmpty(ep.bundleUrl)) {
            opts.add("⬇ 下载整集 Bundle 离线看");
            acts.add(() -> openReaderWithBundle(ep));
        }

        opts.add(ep.starred ? "☆ 取消收藏" : "★ 收藏这集");
        acts.add(() -> toggleEpisodeStar(ep.id, !ep.starred, null));

        opts.add("🗑 从服务器彻底删除");
        acts.add(() -> deleteEpisodeAsync(ep.id));

        new AlertDialog.Builder(ctx)
                .setTitle(ep.title)
                .setItems(opts.toArray(new String[0]), (d, which) -> acts.get(which).run())
                .show();
    }

    // --------------------------------------------------------- Full-Screen Immersive Reader
    View buildOverlayView() {
        readerRoot = new FrameLayout(ctx);
        readerRoot.setBackgroundColor(0xFF050509);
        readerRoot.setVisibility(View.GONE);
        readerRoot.setClickable(true);

        // Full-bleed panel image stage
        readerImage = new ImageView(ctx);
        readerImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        readerImage.setBackgroundColor(0xFF050509);
        readerRoot.addView(readerImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        readerImagePlaceholder = uiKit.tv("加载画面中…", 14f, UiKit.MUTED);
        readerImagePlaceholder.setGravity(Gravity.CENTER);
        readerRoot.addView(readerImagePlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Gesture capture layer directly over image (below topHud and bottomDock interactive buttons)
        View gestureLayer = new View(ctx);
        gestureLayer.setOnTouchListener((v, ev) -> handleStageTouch(ev));
        readerRoot.addView(gestureLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top HUD (progress bar + title + controls)
        topHud = new LinearLayout(ctx);
        topHud.setOrientation(LinearLayout.VERTICAL);
        topHud.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xDD050509, 0x88050509, 0x00050509}));
        topHud.setPadding(uiKit.dp(12), uiKit.dp(14), uiKit.dp(12), uiKit.dp(18));

        segBarRow = new LinearLayout(ctx);
        segBarRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(4));
        segLp.bottomMargin = uiKit.dp(10);
        topHud.addView(segBarRow, segLp);

        LinearLayout hdrRow = new LinearLayout(ctx);
        hdrRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView backBtn = uiKit.pill("← 返回", 0x99181826, Color.WHITE, this::closeReader);
        backBtn.setTextSize(12f);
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

        readerAuthorBadge = uiKit.tv("✨ Lyra 亲笔", 10f, Color.WHITE);
        readerAuthorBadge.setTypeface(Typeface.DEFAULT_BOLD);
        readerAuthorBadge.setPadding(uiKit.dp(7), uiKit.dp(2), uiKit.dp(7), uiKit.dp(2));
        readerAuthorBadge.setBackground(uiKit.gradient(10, 0xFFf59e0b, 0xFFec4899));
        readerAuthorBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams ablp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ablp.leftMargin = uiKit.dp(6);
        titleLine.addView(readerAuthorBadge, ablp);
        titleWrap.addView(titleLine);

        readerMetaTv = uiKit.tv("", 11f, 0xFFc4c4d8);
        readerMetaTv.setMaxLines(1);
        titleWrap.addView(readerMetaTv);
        hdrRow.addView(titleWrap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        readerAudioBtn = uiKit.pill(audioAutoPlay ? "🔊" : "🔇", 0x99181826, Color.WHITE, () -> {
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
        auLp.leftMargin = uiKit.dp(6);
        hdrRow.addView(readerAudioBtn, auLp);

        readerStarBtn = uiKit.pill("☆", 0x99181826, Color.WHITE, () -> {
            if (currentEp != null) {
                toggleEpisodeStar(currentEp.id, !currentEp.starred, readerStarBtn);
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.leftMargin = uiKit.dp(6);
        hdrRow.addView(readerStarBtn, stLp);
        topHud.addView(hdrRow);

        readerRoot.addView(topHud, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // Subtle clean-view hint pill (visible only when HUD is hidden)
        cleanHintTv = uiKit.tv("轻点屏幕恢复字幕 · 左右滑动翻格 · 下滑返回", 11f, 0xBBffffff);
        cleanHintTv.setPadding(uiKit.dp(12), uiKit.dp(6), uiKit.dp(12), uiKit.dp(6));
        cleanHintTv.setBackground(uiKit.rounded(0x66000000, 16));
        cleanHintTv.setVisibility(View.GONE);
        FrameLayout.LayoutParams chLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        chLp.bottomMargin = uiKit.dp(18);
        readerRoot.addView(cleanHintTv, chLp);

        // Bottom cinema frosted subtitle + speech + takeaway + choices + clear dock
        bottomDock = new LinearLayout(ctx);
        bottomDock.setOrientation(LinearLayout.VERTICAL);
        bottomDock.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00050509, 0xB807070d, 0xF207070d}));
        bottomDock.setPadding(uiKit.dp(14), uiKit.dp(24), uiKit.dp(14), uiKit.dp(18));

        LinearLayout subCard = new LinearLayout(ctx);
        subCard.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cardBg = uiKit.rounded(0xD814141f, 18);
        cardBg.setStroke(uiKit.dp(1), 0x44ffffff);
        subCard.setBackground(cardBg);
        subCard.setPadding(uiKit.dp(15), uiKit.dp(13), uiKit.dp(15), uiKit.dp(14));

        // Speaker + mood + framing row (tap speaker badge to replay voice!)
        LinearLayout spRow = new LinearLayout(ctx);
        spRow.setGravity(Gravity.CENTER_VERTICAL);
        spRow.setPadding(0, 0, 0, uiKit.dp(8));

        speakerBadge = uiKit.tv("Lyra 🔊", 12f, Color.WHITE);
        speakerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        speakerBadge.setPadding(uiKit.dp(10), uiKit.dp(3), uiKit.dp(10), uiKit.dp(3));
        speakerBadge.setBackground(uiKit.ripple(uiKit.gradient(12, UiKit.ACCENT, UiKit.ACCENT2), 12));
        speakerBadge.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            if (currentEp != null && currentPanelIdx < currentEp.panels.size()) {
                maybePlayPanelAudio(currentEp, currentEp.panels.get(currentPanelIdx), true);
            }
        });
        spRow.addView(speakerBadge);

        moodBadge = uiKit.tv("温柔", 10.5f, 0xFFd8d6f0);
        moodBadge.setPadding(uiKit.dp(8), uiKit.dp(3), uiKit.dp(8), uiKit.dp(3));
        moodBadge.setBackground(uiKit.rounded(0xFF262638, 10));
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mbLp.leftMargin = uiKit.dp(7);
        spRow.addView(moodBadge, mbLp);

        framingTv = uiKit.tv("", 10.5f, UiKit.MUTED);
        framingTv.setGravity(Gravity.END);
        framingTv.setMaxLines(1);
        framingTv.setEllipsize(TextUtils.TruncateAt.END);
        spRow.addView(framingTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        subCard.addView(spRow);

        dialogueTv = uiKit.tv("", 15.5f, 0xFFF6F5FC);
        dialogueTv.setLineSpacing(uiKit.dp(4), 1.0f);
        subCard.addView(dialogueTv);

        speechTv = uiKit.tv("", 11.5f, 0xFFc4b5fd);
        speechTv.setTypeface(null, Typeface.ITALIC);
        speechTv.setLineSpacing(uiKit.dp(2), 1.0f);
        speechTv.setPadding(0, uiKit.dp(5), 0, 0);
        speechTv.setVisibility(View.GONE);
        subCard.addView(speechTv);

        // Takeaway card ("💡 今日一念", shown on final panel)
        takeawayBox = new LinearLayout(ctx);
        takeawayBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable tkBg = uiKit.rounded(0x28ffc14d, 12);
        tkBg.setStroke(uiKit.dp(1), 0x66ffc14d);
        takeawayBox.setBackground(tkBg);
        takeawayBox.setPadding(uiKit.dp(11), uiKit.dp(9), uiKit.dp(11), uiKit.dp(9));
        takeawayBox.setVisibility(View.GONE);
        TextView tkHdr = uiKit.tv("💡 今日一念 · 延伸思考", 11.5f, UiKit.WARN_AMBER);
        tkHdr.setTypeface(Typeface.DEFAULT_BOLD);
        takeawayBox.addView(tkHdr);
        takeawayTv = uiKit.tv("", 13f, 0xFFfef3c7);
        takeawayTv.setLineSpacing(uiKit.dp(3), 1.0f);
        takeawayTv.setPadding(0, uiKit.dp(4), 0, 0);
        takeawayBox.addView(takeawayTv);
        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tkLp.topMargin = uiKit.dp(10);
        subCard.addView(takeawayBox, tkLp);

        // Sequel branch choices + clear bundle button (shown on final panel)
        choicesBox = new LinearLayout(ctx);
        choicesBox.setOrientation(LinearLayout.VERTICAL);
        choicesBox.setVisibility(View.GONE);
        TextView chHdr = uiKit.tv("下一话分支 · 点选续拍", 11f, UiKit.MUTED);
        chHdr.setPadding(0, uiKit.dp(10), 0, uiKit.dp(6));
        choicesBox.addView(chHdr);

        choiceBtn1 = buildChoiceButton();
        choiceBtn2 = buildChoiceButton();
        LinearLayout.LayoutParams c1Lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        c1Lp.bottomMargin = uiKit.dp(6);
        choicesBox.addView(choiceBtn1, c1Lp);
        choicesBox.addView(choiceBtn2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        clearThisBundleBtn = uiKit.pill("🧹 看完清理本集手机缓存", 0xFF3b1d14, 0xFFfde68a, () -> {
            if (currentEp == null) return;
            String eid = currentEp.id;
            closeReader();
            clearSingleBundle(eid);
            if (haptics != null) haptics.confirmDone();
            Toast.makeText(ctx, "已清理本集本地缓存，盒子与 HF 归档仍完整保留", Toast.LENGTH_SHORT).show();
        });
        clearThisBundleBtn.setTextSize(12f);
        clearThisBundleBtn.setVisibility(View.GONE);
        LinearLayout.LayoutParams clbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clbLp.topMargin = uiKit.dp(8);
        choicesBox.addView(clearThisBundleBtn, clbLp);
        subCard.addView(choicesBox);

        // Navigation strip at bottom of dock
        LinearLayout navStrip = new LinearLayout(ctx);
        navStrip.setGravity(Gravity.CENTER_VERTICAL);
        navStrip.setPadding(0, uiKit.dp(10), 0, 0);
        TextView prevBtn = uiKit.pill("‹ 上一格", 0xFF232334, UiKit.TEXT, () -> stepPanel(-1));
        prevBtn.setTextSize(11.5f);
        TextView cleanBtn = uiKit.pill("👁 纯净看图", 0xFF232334, UiKit.MUTED, () -> setCleanView(!cleanView));
        cleanBtn.setTextSize(11.5f);
        TextView nextBtn = uiKit.pill("下一格 ›", UiKit.ACCENT, Color.WHITE, () -> stepPanel(1));
        nextBtn.setTextSize(11.5f);

        navStrip.addView(prevBtn);
        navStrip.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));
        navStrip.addView(cleanBtn);
        navStrip.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1));
        navStrip.addView(nextBtn);
        subCard.addView(navStrip);

        bottomDock.addView(subCard);
        readerRoot.addView(bottomDock, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        return readerRoot;
    }

    private TextView buildChoiceButton() {
        TextView tv = uiKit.tv("", 12.5f, Color.WHITE);
        tv.setPadding(uiKit.dp(12), uiKit.dp(8), uiKit.dp(12), uiKit.dp(8));
        GradientDrawable bg = uiKit.rounded(0xFF242438, 12);
        bg.setStroke(uiKit.dp(1), 0x558f7bff);
        tv.setBackground(uiKit.ripple(bg, 12));
        uiKit.pressable(tv);
        return tv;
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
                topHud.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                    if (cleanView) topHud.setVisibility(View.GONE);
                }).start();
            } else {
                topHud.setVisibility(View.VISIBLE);
                topHud.animate().alpha(1f).setDuration(160).start();
            }
        }
        if (bottomDock != null) {
            bottomDock.animate().cancel();
            if (clean) {
                bottomDock.animate().alpha(0f).setDuration(160).withEndAction(() -> {
                    if (cleanView) bottomDock.setVisibility(View.GONE);
                }).start();
            } else {
                bottomDock.setVisibility(View.VISIBLE);
                bottomDock.animate().alpha(1f).setDuration(160).start();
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
            readerRoot.animate().alpha(1f).setDuration(180).setInterpolator(UiKit.EASE_OUT).start();
        }

        // Case 1: Already cached as offline bundle -> instant open!
        if (isBundleCached(epSummary.id)) {
            EpisodeData localEp = readBundledEpisode(epSummary.id);
            if (localEp != null && !localEp.panels.isEmpty()) {
                // Keep latest starred status from server list if newer
                localEp.starred = epSummary.starred;
                currentEp = localEp;
                renderCurrentPanel(false);
                return;
            }
        }

        // Case 2: Still generating on server -> open live progress view
        if (epSummary.isActive() || TextUtils.isEmpty(epSummary.bundleUrl)) {
            renderCurrentPanel(false);
            loadEpisodeDetailAsync(epSummary.id, true);
            return;
        }

        // Case 3: Ready episode -> download 1-shot bundle.zip (~1.2MB) and unpack locally!
        renderCurrentPanel(false);
        if (readerImagePlaceholder != null) {
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            readerImagePlaceholder.setText("⬇ 正在打包下载整集 Bundle（高清图 + Lyra 语音）…");
        }
        downloadAndUnpackBundleAsync(epSummary.id, epSummary.bundleUrl);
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

    private void downloadAndUnpackBundleAsync(String epId, String bundleUrl) {
        ioPool.execute(() -> {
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
                    throw new RuntimeException("Bundle HTTP " + code);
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
                    throw new RuntimeException("rename bundle dir failed");
                }
                EpisodeData unpacked = readBundledEpisode(epId);
                ui.post(() -> {
                    if (destroyed) return;
                    updateClearCacheButton();
                    rebuildEpisodeGrid();
                    if (readerVisible && currentEp != null && epId.equals(currentEp.id) && unpacked != null) {
                        unpacked.starred = currentEp.starred;
                        currentEp = unpacked;
                        renderCurrentPanel(false);
                    }
                });
            } catch (Exception e) {
                deleteRecursive(tmpDir);
                // Graceful fallback to streaming detail if bundle endpoint failed
                ui.post(() -> {
                    if (!destroyed && readerVisible && currentEp != null && epId.equals(currentEp.id)) {
                        loadEpisodeDetailAsync(epId, true);
                    }
                });
            }
        });
    }

    void closeReader() {
        if (!readerVisible) return;
        readerVisible = false;
        stopAudio();
        if (readerRoot != null) {
            readerRoot.animate().cancel();
            readerRoot.animate().alpha(0f).setDuration(150).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> {
                        if (!readerVisible) readerRoot.setVisibility(View.GONE);
                    }).start();
        }
        updateClearCacheButton();
        rebuildEpisodeGrid();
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
            Toast.makeText(ctx, "已经是本集最后一格啦 · 可选下方分支或清理本集缓存", Toast.LENGTH_SHORT).show();
            return;
        }
        currentPanelIdx = next;
        if (haptics != null) haptics.pageFlip();
        renderCurrentPanel(true);
    }

    private void renderCurrentPanel(boolean animate) {
        if (currentEp == null || readerRoot == null) return;
        EpisodeData ep = currentEp;

        readerTitleTv.setText(ep.title);
        readerAuthorBadge.setVisibility(ep.isLyraAuthored() ? View.VISIBLE : View.GONE);
        readerAudioBtn.setText(audioAutoPlay ? "🔊" : "🔇");
        readerStarBtn.setText(ep.starred ? "★" : "☆");
        readerStarBtn.setTextColor(ep.starred ? UiKit.WARN_AMBER : Color.WHITE);

        int total = Math.max(ep.panels.size(), ep.panelCount);
        segBarRow.removeAllViews();
        for (int i = 0; i < total; i++) {
            View seg = new View(ctx);
            int c = (i < currentPanelIdx) ? UiKit.ACCENT
                    : (i == currentPanelIdx ? Color.WHITE : 0x44ffffff);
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
            framingTv.setText("");
            dialogueTv.setText(!TextUtils.isEmpty(ep.summary) ? ep.summary : "请稍候…");
            speechTv.setVisibility(View.GONE);
            takeawayBox.setVisibility(View.GONE);
            choicesBox.setVisibility(View.GONE);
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
        String bundleTag = localBundled ? " · 离线包" : "";
        readerMetaTv.setText("第 " + (currentPanelIdx + 1) + "/" + ep.panels.size() + " 格 · " + srTag + bundleTag);

        boolean hasPanelAudio = !TextUtils.isEmpty(p.audioUrl) || !TextUtils.isEmpty(p.audioFile);
        speakerBadge.setText((!TextUtils.isEmpty(p.speaker) ? p.speaker : "Lyra") + (hasPanelAudio ? " 🔊" : ""));
        moodBadge.setText(moodLabel(p.mood));
        framingTv.setText(p.framing);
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

        if (isLast && !ep.isActive()) {
            choicesBox.setVisibility(View.VISIBLE);
            if (!ep.choices.isEmpty()) {
                String c1 = ep.choices.get(0);
                choiceBtn1.setText("① " + c1);
                choiceBtn1.setVisibility(View.VISIBLE);
                choiceBtn1.setOnClickListener(v -> {
                    if (haptics != null) haptics.tick(v);
                    closeReader();
                    createNewEpisode(ep.id, c1);
                });
            } else {
                choiceBtn1.setVisibility(View.GONE);
            }
            if (ep.choices.size() > 1) {
                String c2 = ep.choices.get(1);
                choiceBtn2.setText("② " + c2);
                choiceBtn2.setVisibility(View.VISIBLE);
                choiceBtn2.setOnClickListener(v -> {
                    if (haptics != null) haptics.tick(v);
                    closeReader();
                    createNewEpisode(ep.id, c2);
                });
            } else {
                choiceBtn2.setVisibility(View.GONE);
            }
            if (localBundled) {
                long sz = bundleDirBytes(bundleDirFor(ep.id));
                clearThisBundleBtn.setText(String.format(Locale.US, "🧹 看完清理本集手机缓存 (%.1f MB)", sz / 1048576.0));
                clearThisBundleBtn.setVisibility(View.VISIBLE);
            } else {
                clearThisBundleBtn.setVisibility(View.GONE);
            }
        } else {
            choicesBox.setVisibility(View.GONE);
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

        // Play Lyra's voice for this panel
        maybePlayPanelAudio(ep, p, false);

        // Prefetch next panel bitmap into RAM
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
            readerImage.setAlpha(0.55f);
            readerImage.animate().alpha(1f).setDuration(170).setInterpolator(UiKit.EASE_OUT).start();
        } else {
            readerImage.setAlpha(1f);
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

    // --------------------------------------------------------- Network & Caching
    void refreshEpisodes(boolean silent) {
        if (destroyed) return;
        ioPool.execute(() -> {
            try {
                String json = httpRequest("GET", prefs.getServerUrl() + "/api/stories?limit=60", null, 8000);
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
                final String llmModel = stObj != null ? stObj.optString("effective_llm_model", "") : "";
                final boolean ttsOn = stObj != null && stObj.optBoolean("tts_enabled", true);

                ui.post(() -> {
                    if (destroyed) return;
                    if (!parsedPresets.isEmpty() && parsedPresets.size() != presets.size()) {
                        presets.clear();
                        presets.addAll(parsedPresets);
                        rebuildPresetChips();
                    }
                    episodes.clear();
                    episodes.addAll(parsed);
                    updateClearCacheButton();
                    rebuildEpisodeGrid();
                    if (shelfSubTv != null) {
                        String activeTxt = hasActiveEpisode() ? " · 🎬 拍摄中" : "";
                        shelfSubTv.setText(episodes.size() + " 集"
                                + (ttsOn ? " · 🎙 Lyra 配音" : "")
                                + (!TextUtils.isEmpty(llmModel) ? (" · " + llmModel) : "") + activeTxt);
                    }
                    if (host != null) host.onStoryStateChanged();
                    schedulePollIfNeeded();
                });
            } catch (Exception e) {
                // Offline resilience: still list locally cached bundles so user can read offline!
                List<EpisodeData> offline = listOfflineBundledEpisodes();
                ui.post(() -> {
                    if (destroyed) return;
                    if (episodes.isEmpty() && !offline.isEmpty()) {
                        episodes.addAll(offline);
                        rebuildEpisodeGrid();
                    }
                    updateClearCacheButton();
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
                if (ep != null) out.add(ep);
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

    private void createNewEpisode(String continueFromId, String choiceText) {
        if (creating) return;
        creating = true;
        if (createBtn != null) createBtn.setText("排期中…");
        hideKeyboard();

        final String preset = selectedPresetId;
        final String theme = (continueFromId == null && themeInput != null)
                ? themeInput.getText().toString().trim() : "";
        final int panels = selectedPanels;

        ioPool.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("preset", preset);
                req.put("panels", panels);
                if (!TextUtils.isEmpty(theme)) req.put("theme", theme);
                if (!TextUtils.isEmpty(continueFromId)) {
                    req.put("continue_from", continueFromId);
                    if (!TextUtils.isEmpty(choiceText)) req.put("choice_text", choiceText);
                }
                String resp = httpRequest("POST", prefs.getServerUrl() + "/api/stories/create", req.toString(), 12000);
                EpisodeData created = parseEpisode(new JSONObject(resp));
                ui.post(() -> {
                    creating = false;
                    if (createBtn != null) createBtn.setText("✨ 开拍一集");
                    if (themeInput != null && continueFromId == null) themeInput.setText("");
                    if (haptics != null) haptics.confirmDone();
                    Toast.makeText(ctx, continueFromId != null
                            ? ("🎬 续集已入列：" + choiceText)
                            : ("🎬 已开拍（" + panels + " 格 · VIP 超分 + Lyra 配音）"), Toast.LENGTH_SHORT).show();
                    episodes.add(0, created);
                    rebuildEpisodeGrid();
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

    private void toggleEpisodeStar(String epId, boolean starred, View hapticAnchor) {
        if (haptics != null) haptics.markSwitch(hapticAnchor, starred);
        ioPool.execute(() -> {
            try {
                JSONObject req = new JSONObject();
                req.put("starred", starred);
                httpRequest("POST", prefs.getServerUrl() + "/api/stories/" + epId + "/star", req.toString(), 6000);
                ui.post(() -> {
                    for (EpisodeData e : episodes) {
                        if (epId.equals(e.id)) e.starred = starred;
                    }
                    if (currentEp != null && epId.equals(currentEp.id)) {
                        currentEp.starred = starred;
                        renderCurrentPanel(false);
                    }
                    rebuildEpisodeGrid();
                });
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(ctx, "收藏操作失败", Toast.LENGTH_SHORT).show());
            }
        });
    }

    private void deleteEpisodeAsync(String epId) {
        ioPool.execute(() -> {
            try {
                httpRequest("DELETE", prefs.getServerUrl() + "/api/stories/" + epId, null, 6000);
                deleteRecursive(bundleDirFor(epId));
                ui.post(() -> {
                    for (int i = episodes.size() - 1; i >= 0; i--) {
                        if (epId.equals(episodes.get(i).id)) episodes.remove(i);
                    }
                    if (currentEp != null && epId.equals(currentEp.id)) closeReader();
                    updateClearCacheButton();
                    rebuildEpisodeGrid();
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
            ui.postDelayed(pollTick, 2600);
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

        JSONArray ch = o.optJSONArray("choices");
        if (ch != null) {
            for (int i = 0; i < ch.length(); i++) {
                String c = ch.optString(i, "").trim();
                if (!c.isEmpty()) ep.choices.add(c);
            }
        }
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

