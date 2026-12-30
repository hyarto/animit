package com.hyarto.animit.remote;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native Immersive Story Theater & Lyra Thinking Salon (情景小剧场 & 思维沙龙) tab + full-screen reader.
 * Talks directly to Box .16 Feed Studio (/api/stories, /api/stories/create, /api/stories/<id>, /star, DELETE)
 * and caches story WebP panels on disk + memory LRU for instant swipe flipping and offline re-reading.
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
        String mood = "warm";
        String status = "pending";
        String imageUrl = "";
        int width;
        int height;
        boolean srApplied;
        String srNpuMs = "";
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
        String coverUrl = "";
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
    private final ExecutorService ioPool = Executors.newFixedThreadPool(3);
    private final File mediaCacheDir;
    private final LruCache<String, Bitmap> memCache;

    private final List<PresetInfo> presets = new ArrayList<>();
    private final List<EpisodeData> episodes = new ArrayList<>();
    private String selectedPresetId = "lyra_philosophy";
    private int selectedPanels = 4;
    private boolean shelfVisible = false;
    private boolean readerVisible = false;
    private boolean cleanView = false;
    private boolean creating = false;
    private boolean destroyed = false;

    private EpisodeData currentEp = null;
    private int currentPanelIdx = 0;
    private String currentReaderImageKey = "";

    // Shelf UI
    private FrameLayout shelfRoot;
    private TextView shelfSubTv;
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
    private TextView readerStarBtn;
    private LinearLayout bottomDock;
    private TextView speakerBadge;
    private TextView moodBadge;
    private TextView framingTv;
    private TextView dialogueTv;
    private LinearLayout takeawayBox;
    private TextView takeawayTv;
    private LinearLayout choicesBox;
    private TextView choiceBtn1;
    private TextView choiceBtn2;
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
        this.mediaCacheDir = new File(ctx.getCacheDir(), "story_media");
        if (!mediaCacheDir.exists()) mediaCacheDir.mkdirs();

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
            refreshEpisodes(false);
        } else {
            ui.removeCallbacks(pollTick);
        }
    }

    void shutdown() {
        destroyed = true;
        ui.removeCallbacks(pollTick);
        ioPool.shutdownNow();
        memCache.evictAll();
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
        shelfSubTv = uiKit.tv("哲学 · 文学 · 冷知识 · 视觉微剧场（VIP 0.75B 超分直出）", 11.5f, UiKit.MUTED);
        titleCol.addView(shelfSubTv);
        topBar.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView refBtn = uiKit.pill("↻ 刷新", UiKit.SURFACE2, UiKit.TEXT, () -> refreshEpisodes(false));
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
        TextView listHdr = uiKit.tv("剧场架 · 点击进入全屏沉浸阅读（长按收藏/删除）", 12f, UiKit.MUTED);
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

        if (!TextUtils.isEmpty(ep.coverUrl)) {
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
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (cardH * 0.56f), Gravity.BOTTOM);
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

        if (ep.isActive()) {
            TextView st = uiKit.tv(ep.readyPanels + "/" + ep.panelCount, 10f, 0xFF111118);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(uiKit.rounded(UiKit.WARN_AMBER, 10));
            topBadges.addView(st);
        } else if (ep.starred) {
            TextView st = uiKit.tv("★", 12f, UiKit.WARN_AMBER);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(uiKit.rounded(0xAA101018, 10));
            topBadges.addView(st);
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
            sub = (ep.episodeNum > 1 ? ("第" + ep.episodeNum + "话 · ") : "")
                    + ep.readyPanels + "格"
                    + (ep.srPanels > 0 ? " · 0.75B SR" : "");
        }
        TextView metaTv = uiKit.tv(sub, 10.5f, ep.isActive() ? UiKit.WARN_AMBER : 0xFFc4c4d8);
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
            openReader(ep.id);
        });
        card.setOnLongClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            showEpisodeActionMenu(ep);
            return true;
        });
        return card;
    }

    private void showEpisodeActionMenu(EpisodeData ep) {
        String starLabel = ep.starred ? "☆ 取消收藏" : "★ 收藏这集";
        String[] items = new String[]{starLabel, "🗑 删除这集"};
        new AlertDialog.Builder(ctx)
                .setTitle(ep.title)
                .setItems(items, (d, which) -> {
                    if (which == 0) {
                        toggleEpisodeStar(ep.id, !ep.starred, null);
                    } else if (which == 1) {
                        deleteEpisodeAsync(ep.id);
                    }
                })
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

        readerStarBtn = uiKit.pill("☆", 0x99181826, Color.WHITE, () -> {
            if (currentEp != null) {
                toggleEpisodeStar(currentEp.id, !currentEp.starred, readerStarBtn);
            }
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.leftMargin = uiKit.dp(8);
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

        // Bottom cinema frosted subtitle + takeaway + choices dock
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

        // Speaker + mood + framing row
        LinearLayout spRow = new LinearLayout(ctx);
        spRow.setGravity(Gravity.CENTER_VERTICAL);
        spRow.setPadding(0, 0, 0, uiKit.dp(8));

        speakerBadge = uiKit.tv("Lyra", 12f, Color.WHITE);
        speakerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        speakerBadge.setPadding(uiKit.dp(10), uiKit.dp(3), uiKit.dp(10), uiKit.dp(3));
        speakerBadge.setBackground(uiKit.gradient(12, UiKit.ACCENT, UiKit.ACCENT2));
        spRow.addView(speakerBadge);

        moodBadge = uiKit.tv("warm", 10.5f, 0xFFd8d6f0);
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
        tkLp.topMargin = uiKit.dp(11);
        subCard.addView(takeawayBox, tkLp);

        // Sequel branch choices (shown on final panel)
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
        c1Lp.bottomMargin = uiKit.dp(7);
        choicesBox.addView(choiceBtn1, c1Lp);
        choicesBox.addView(choiceBtn2, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        subCard.addView(choicesBox);

        // Navigation hint strip at bottom of dock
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
        TextView tv = uiKit.tv("", 13f, Color.WHITE);
        tv.setPadding(uiKit.dp(12), uiKit.dp(9), uiKit.dp(12), uiKit.dp(9));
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

    void openReader(String epId) {
        readerVisible = true;
        cleanView = false;
        currentPanelIdx = 0;
        currentReaderImageKey = "";
        if (topHud != null) {
            topHud.setVisibility(View.VISIBLE);
            topHud.setAlpha(1f);
        }
        if (bottomDock != null) {
            bottomDock.setVisibility(View.VISIBLE);
            bottomDock.setAlpha(1f);
        }
        if (cleanHintTv != null) cleanHintTv.setVisibility(View.GONE);

        // Pre-populate header from summary list immediately
        for (EpisodeData e : episodes) {
            if (e.id.equals(epId)) {
                currentEp = e;
                break;
            }
        }
        if (readerRoot != null) {
            readerRoot.setAlpha(0f);
            readerRoot.setVisibility(View.VISIBLE);
            readerRoot.animate().alpha(1f).setDuration(180).setInterpolator(UiKit.EASE_OUT).start();
        }
        renderCurrentPanel(false);
        loadEpisodeDetailAsync(epId, true);
    }

    void closeReader() {
        if (!readerVisible) return;
        readerVisible = false;
        if (readerRoot != null) {
            readerRoot.animate().cancel();
            readerRoot.animate().alpha(0f).setDuration(150).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> {
                        if (!readerVisible) readerRoot.setVisibility(View.GONE);
                    }).start();
        }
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
            Toast.makeText(ctx, "已经是本集最后一格啦 · 可选下方分支续拍", Toast.LENGTH_SHORT).show();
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
                    : ("error".equals(ep.status) ? ("出错: " + ep.error) : "正在拉取分镜…"));
            readerImage.setImageDrawable(null);
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            readerImagePlaceholder.setText(ep.isActive() ? "✨ " + ep.stageDetail : "正在读取分镜数据…");
            speakerBadge.setText("Lyra");
            moodBadge.setText(ep.status);
            framingTv.setText("");
            dialogueTv.setText(!TextUtils.isEmpty(ep.summary) ? ep.summary : "请稍候，画面正在 0.75B NPU 超分通道冲印中…");
            takeawayBox.setVisibility(View.GONE);
            choicesBox.setVisibility(View.GONE);
            return;
        }

        if (currentPanelIdx >= ep.panels.size()) currentPanelIdx = ep.panels.size() - 1;
        PanelData p = ep.panels.get(currentPanelIdx);

        String srTag = p.srApplied
                ? ("VIP 0.75B SR" + (p.width > 0 ? (" · " + p.width + "×" + p.height) : ""))
                : ("ready".equals(p.status) ? (p.width + "×" + p.height) : "冲印中…");
        String authorTag = (!TextUtils.isEmpty(ep.author) && !ep.isLyraAuthored()) ? (" · " + ep.author) : "";
        readerMetaTv.setText("第 " + (currentPanelIdx + 1) + " / " + ep.panels.size() + " 格 · " + srTag + authorTag);

        speakerBadge.setText(!TextUtils.isEmpty(p.speaker) ? p.speaker : "Lyra");
        moodBadge.setText(moodLabel(p.mood));
        framingTv.setText(p.framing);
        dialogueTv.setText(!TextUtils.isEmpty(p.dialogue) ? p.dialogue : "……");

        boolean isLast = (currentPanelIdx == ep.panels.size() - 1);
        if (isLast && !TextUtils.isEmpty(ep.takeaway)) {
            takeawayBox.setVisibility(View.VISIBLE);
            takeawayTv.setText(ep.takeaway);
        } else {
            takeawayBox.setVisibility(View.GONE);
        }

        if (isLast && !ep.choices.isEmpty() && !ep.isActive()) {
            choicesBox.setVisibility(View.VISIBLE);
            String c1 = ep.choices.get(0);
            choiceBtn1.setText("① " + c1);
            choiceBtn1.setVisibility(View.VISIBLE);
            choiceBtn1.setOnClickListener(v -> {
                if (haptics != null) haptics.tick(v);
                closeReader();
                createNewEpisode(ep.id, c1);
            });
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
        } else {
            choicesBox.setVisibility(View.GONE);
        }

        // Load panel image
        if (!TextUtils.isEmpty(p.imageUrl)) {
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

        // Prefetch adjacent panels silently
        if (currentPanelIdx + 1 < ep.panels.size()) {
            String nextUrl = ep.panels.get(currentPanelIdx + 1).imageUrl;
            if (!TextUtils.isEmpty(nextUrl)) loadStoryImageAsync(nextUrl, 0, null);
        }
        if (currentPanelIdx - 1 >= 0) {
            String prevUrl = ep.panels.get(currentPanelIdx - 1).imageUrl;
            if (!TextUtils.isEmpty(prevUrl)) loadStoryImageAsync(prevUrl, 0, null);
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
                final int srPriDone = stObj != null ? stObj.optInt("sr_priority_completed", 0) : 0;

                ui.post(() -> {
                    if (destroyed) return;
                    if (!parsedPresets.isEmpty() && parsedPresets.size() != presets.size()) {
                        presets.clear();
                        presets.addAll(parsedPresets);
                        rebuildPresetChips();
                    }
                    episodes.clear();
                    episodes.addAll(parsed);
                    rebuildEpisodeGrid();
                    if (shelfSubTv != null) {
                        String activeTxt = hasActiveEpisode() ? " · 🎬 正在拍摄" : "";
                        shelfSubTv.setText(episodes.size() + " 集 · VIP SR 已冲印 " + srPriDone + " 格"
                                + (!TextUtils.isEmpty(llmModel) ? (" · " + llmModel) : "") + activeTxt);
                    }
                    if (host != null) host.onStoryStateChanged();
                    schedulePollIfNeeded();
                });
            } catch (Exception e) {
                if (!silent) {
                    ui.post(() -> {
                        if (shelfSubTv != null) {
                            shelfSubTv.setText("无法连接小剧场服务（" + prefs.getServerUrl() + "）");
                        }
                    });
                }
            }
        });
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
                            : ("🎬 已开拍（" + panels + " 格 · VIP 0.75B SR）"), Toast.LENGTH_SHORT).show();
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
                ui.post(() -> {
                    for (int i = episodes.size() - 1; i >= 0; i--) {
                        if (epId.equals(episodes.get(i).id)) episodes.remove(i);
                    }
                    if (currentEp != null && epId.equals(currentEp.id)) closeReader();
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
        ep.coverUrl = o.optString("cover_url", "");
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
                p.mood = po.optString("mood", "warm");
                p.status = po.optString("status", "pending");
                p.imageUrl = po.optString("image_url", "");
                p.width = po.optInt("width", 0);
                p.height = po.optInt("height", 0);
                p.srApplied = po.optBoolean("sr_applied", false);
                p.srNpuMs = po.optString("sr_npu_ms", "");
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

