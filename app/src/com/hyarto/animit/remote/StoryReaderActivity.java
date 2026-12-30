package com.hyarto.animit.remote;

import android.app.Activity;
import android.transition.ChangeBounds;
import android.transition.TransitionManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.Locale;

/**
 * Dedicated full-screen immersive Cinema Reader Activity for a single Story Theater episode.
 * Owns its own MediaPlayer lifecycle, edge-to-edge art stage, swipe/tap gestures,
 * floating frosted subtitle dock, golden Takeaway card, and clean Finale Bar (Favorite | Exit).
 */
public final class StoryReaderActivity extends Activity implements StoryStore.Listener {
    static final String EXTRA_EPISODE_ID = "episode_id";


    static void open(Context ctx, String episodeId) {
        Intent it = new Intent(ctx, StoryReaderActivity.class);
        it.putExtra(EXTRA_EPISODE_ID, episodeId);
        ctx.startActivity(it);
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private AnimitApp app;
    private StoryStore storyStore;
    private Haptics haptics;
    private UiKit uiKit;

    private String epId = "";
    private StoryStore.EpisodeData currentEp = null;
    private int currentPanelIdx = 0;
    private boolean cleanView = false;
    private String currentReaderImageKey = "";
    private String currentAudioKey = "";
    private MediaPlayer mediaPlayer = null;

    private FrameLayout root;
    private ImageView readerImage;
    private TextView readerImagePlaceholder;
    private LinearLayout topHud;
    private LinearLayout segBarRow;
    private TextView readerTitleTv;
    private TextView readerMetaTv;
    private TextView readerAuthorBadge;
    private ImageView readerAudioBtn;
    private ImageView readerStarBtn;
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
    private LinearLayout navStrip;
    private TextView cleanHintTv;

    private float touchDownX, touchDownY;
    private long touchDownTs;
    private boolean touchMoved;
    private int panelDir = 0;          // direction of the last page turn: -1, 0 or +1
    private int lastSegIdx = -1;

    private final Runnable livePollTick = new Runnable() {
        @Override public void run() {
            if (isFinishing() || currentEp == null || !currentEp.isActive()) return;
            storyStore.fetchEpisodeDetailAsync(epId, (ep, err) -> {
                if (isFinishing() || ep == null) return;
                currentEp = ep;
                renderCurrentPanel(false);
                if (ep.isActive()) ui.postDelayed(livePollTick, 2600);
            });
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (AnimitApp) getApplication();
        storyStore = app.storyStore;
        haptics = new Haptics(this);
        haptics.setLevel(app.prefs.getHapticLevel());
        uiKit = new UiKit(this, haptics);

        getWindow().setStatusBarColor(0xFF040408);
        getWindow().setNavigationBarColor(0xFF040408);

        epId = getIntent() != null ? getIntent().getStringExtra(EXTRA_EPISODE_ID) : "";
        if (TextUtils.isEmpty(epId)) {
            finish();
            return;
        }
        currentPanelIdx = storyStore.getSavedPanelIdx(epId);

        setContentView(buildUi());
        loadEpisode();
    }

    @Override protected void onStart() {
        super.onStart();
        storyStore.addListener(this);
    }

    @Override protected void onPause() {
        super.onPause();
        stopAudio();
    }

    @Override protected void onStop() {
        super.onStop();
        storyStore.removeListener(this);
        ui.removeCallbacks(livePollTick);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        stopAudio();
        ui.removeCallbacksAndMessages(null);
    }

    @Override public void onStoryStoreChanged() {
        if (isFinishing() || TextUtils.isEmpty(epId)) return;
        if ((currentEp == null || currentEp.panels.isEmpty()) && storyStore.isBundleCached(epId)) {
            StoryStore.EpisodeData local = storyStore.readBundledEpisode(epId);
            if (local != null && !local.panels.isEmpty()) {
                currentEp = local;
                renderCurrentPanel(false);
                return;
            }
        }
        if (currentEp != null) {
            currentEp.starred = storyStore.isStarred(epId);
            renderStarUi(currentEp.starred);
        }
    }

    private void loadEpisode() {
        // 1) Instant open if offline bundle is already cached
        if (storyStore.isBundleCached(epId)) {
            StoryStore.EpisodeData local = storyStore.readBundledEpisode(epId);
            if (local != null && !local.panels.isEmpty()) {
                currentEp = local;
                renderCurrentPanel(false);
                return;
            }
        }

        // 2) Pre-populate header from store summary while fetching bundle/detail
        StoryStore.EpisodeData sum = storyStore.findEpisode(epId);
        currentEp = sum;
        renderCurrentPanel(false);

        if (sum != null && !sum.isActive() && !TextUtils.isEmpty(sum.bundleUrl)) {
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            readerImagePlaceholder.setText(sum.isRemoteHfOnly()
                    ? "正在从 HF 流式拉取本集（仅下音图，跳过无损原图）…"
                    : "正在打包下载整集 Bundle（高清图 + Lyra 语音）…");
            storyStore.forceDownloadBundle(epId, sum.bundleUrl, (unpacked, err) -> {
                if (isFinishing()) return;
                if (unpacked != null && !unpacked.panels.isEmpty()) {
                    currentEp = unpacked;
                    renderCurrentPanel(false);
                } else {
                    fetchDetailFallback();
                }
            });
        } else {
            fetchDetailFallback();
        }
    }

    private void fetchDetailFallback() {
        storyStore.fetchEpisodeDetailAsync(epId, (ep, err) -> {
            if (isFinishing()) return;
            if (ep == null) {
                Toast.makeText(this, "读取分镜失败: " + err, Toast.LENGTH_SHORT).show();
                return;
            }
            currentEp = ep;
            renderCurrentPanel(false);
            if (ep.isActive()) {
                ui.removeCallbacks(livePollTick);
                ui.postDelayed(livePollTick, 2600);
            }
        });
    }

    // --------------------------------------------------------- UI Construction
    private GradientDrawable glassBox(int fill, int stroke, float rDp) {
        GradientDrawable g = uiKit.rounded(fill, rDp);
        g.setStroke(uiKit.dp(1), stroke);
        return g;
    }

    private TextView glassIconBtn(String txt, int fill, int fg, Runnable onClick) {
        TextView tv = uiKit.tv(txt, 12f, fg);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(uiKit.dp(11), uiKit.dp(7), uiKit.dp(11), uiKit.dp(7));
        tv.setBackground(uiKit.ripple(glassBox(fill, UiKit.HAIRLINE, 20), 20));
        if (onClick != null) {
            tv.setOnClickListener(v -> {
                haptics.tick(v);
                onClick.run();
            });
        }
        uiKit.pressable(tv);
        return tv;
    }

    private View buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xFF040408);

        readerImage = new ImageView(this);
        readerImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        readerImage.setBackgroundColor(0xFF040408);
        root.addView(readerImage, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        readerImagePlaceholder = uiKit.tv("加载高清画幅…", 13.5f, UiKit.MUTED);
        readerImagePlaceholder.setGravity(Gravity.CENTER);
        root.addView(readerImagePlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        View gestureLayer = new View(this);
        gestureLayer.setOnTouchListener((v, ev) -> handleStageTouch(ev));
        root.addView(gestureLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top HUD
        topHud = new LinearLayout(this);
        topHud.setOrientation(LinearLayout.VERTICAL);
        topHud.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xD8040408, 0x77040408, 0x00040408}));
        topHud.setPadding(uiKit.dp(14), uiKit.dp(12), uiKit.dp(14), uiKit.dp(20));

        segBarRow = new LinearLayout(this);
        segBarRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(3));
        segLp.bottomMargin = uiKit.dp(12);
        topHud.addView(segBarRow, segLp);

        LinearLayout hdrRow = new LinearLayout(this);
        hdrRow.setGravity(Gravity.CENTER_VERTICAL);

        ImageView backBtn = uiKit.iconButton(Icons.BACK, "返回", this::finish);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(uiKit.dp(36), uiKit.dp(36));
        blp.rightMargin = uiKit.dp(10);
        hdrRow.addView(backBtn, blp);

        LinearLayout titleWrap = new LinearLayout(this);
        titleWrap.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleLine = new LinearLayout(this);
        titleLine.setGravity(Gravity.CENTER_VERTICAL);
        readerTitleTv = uiKit.tv("", 15f, Color.WHITE);
        readerTitleTv.setTypeface(Typeface.DEFAULT_BOLD);
        readerTitleTv.setMaxLines(1);
        readerTitleTv.setEllipsize(TextUtils.TruncateAt.END);
        titleLine.addView(readerTitleTv, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        readerAuthorBadge = uiKit.tv("Lyra", 9.5f, UiKit.ON_ACCENT);
        readerAuthorBadge.setTypeface(Typeface.DEFAULT_BOLD);
        readerAuthorBadge.setPadding(uiKit.dp(7), uiKit.dp(2), uiKit.dp(7), uiKit.dp(2));
        readerAuthorBadge.setBackground(uiKit.rounded(UiKit.ACCENT, 10));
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

        readerAudioBtn = uiKit.iconButton(Icons.SOUND, "伴读开关", () -> {
            boolean next = !storyStore.isAudioAutoPlay();
            storyStore.setAudioAutoPlay(next);
            renderAudioUi();
            if (!next) {
                stopAudio();
            } else if (currentEp != null && currentPanelIdx < currentEp.panels.size()) {
                maybePlayPanelAudio(currentEp, currentEp.panels.get(currentPanelIdx), true);
            }
        });
        LinearLayout.LayoutParams auLp = new LinearLayout.LayoutParams(uiKit.dp(36), uiKit.dp(36));
        auLp.leftMargin = uiKit.dp(7);
        hdrRow.addView(readerAudioBtn, auLp);
        renderAudioUi();

        readerStarBtn = uiKit.iconButton(Icons.STAR, "收藏珍藏", this::onToggleStarClicked);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(uiKit.dp(36), uiKit.dp(36));
        stLp.leftMargin = uiKit.dp(7);
        hdrRow.addView(readerStarBtn, stLp);
        topHud.addView(hdrRow);

        root.addView(topHud, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        cleanHintTv = uiKit.tv("轻点画幅恢复字幕 · 左右翻格 · 下滑退出", 11f, 0xCCffffff);
        cleanHintTv.setPadding(uiKit.dp(13), uiKit.dp(6), uiKit.dp(13), uiKit.dp(6));
        cleanHintTv.setBackground(glassBox(0x77040408, UiKit.HAIRLINE, 18));
        cleanHintTv.setVisibility(View.GONE);
        FrameLayout.LayoutParams chLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        chLp.bottomMargin = uiKit.dp(20);
        root.addView(cleanHintTv, chLp);

        // Floating frosted glass bottom editorial dock
        bottomDock = new LinearLayout(this);
        bottomDock.setOrientation(LinearLayout.VERTICAL);
        bottomDock.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00040408, 0x88040408, 0xDD040408}));
        bottomDock.setPadding(uiKit.dp(12), uiKit.dp(28), uiKit.dp(12), uiKit.dp(16));

        LinearLayout subCard = new LinearLayout(this);
        subCard.setOrientation(LinearLayout.VERTICAL);
        subCard.setBackground(glassBox(0xD610101a, 0x33FFFFFF, 22));
        subCard.setPadding(uiKit.dp(16), uiKit.dp(14), uiKit.dp(16), uiKit.dp(14));

        LinearLayout spRow = new LinearLayout(this);
        spRow.setGravity(Gravity.CENTER_VERTICAL);
        spRow.setPadding(0, 0, 0, uiKit.dp(9));

        speakerBadge = uiKit.tv("Lyra", 11.5f, UiKit.ON_ACCENT);
        speakerBadge.setTypeface(Typeface.DEFAULT_BOLD);
        speakerBadge.setPadding(uiKit.dp(10), uiKit.dp(4), uiKit.dp(10), uiKit.dp(4));
        speakerBadge.setBackground(uiKit.ripple(uiKit.rounded(UiKit.ACCENT, 14), 14));
        speakerBadge.setOnClickListener(v -> {
            haptics.tick(v);
            if (currentEp != null && currentPanelIdx < currentEp.panels.size()) {
                maybePlayPanelAudio(currentEp, currentEp.panels.get(currentPanelIdx), true);
            }
        });
        uiKit.pressable(speakerBadge);
        spRow.addView(speakerBadge);

        moodBadge = uiKit.tv("温柔", 10.5f, 0xFFd8d6f0);
        moodBadge.setPadding(uiKit.dp(8), uiKit.dp(3), uiKit.dp(8), uiKit.dp(3));
        moodBadge.setBackground(glassBox(0xFF1f1f30, UiKit.HAIRLINE, 12));
        LinearLayout.LayoutParams mbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mbLp.leftMargin = uiKit.dp(7);
        spRow.addView(moodBadge, mbLp);

        spRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));

        pageBadge = uiKit.tv("1 / 5", 11f, UiKit.MUTED);
        pageBadge.setTypeface(Typeface.DEFAULT_BOLD);
        spRow.addView(pageBadge);
        subCard.addView(spRow);

        dialogueTv = uiKit.tv("", 15.5f, 0xFFF8F7FC);
        dialogueTv.setLineSpacing(uiKit.dp(4.5f), 1.0f);
        subCard.addView(dialogueTv);

        speechTv = uiKit.tv("", 11.5f, UiKit.MUTED);
        speechTv.setTypeface(null, Typeface.ITALIC);
        speechTv.setLineSpacing(uiKit.dp(2.5f), 1.0f);
        speechTv.setPadding(0, uiKit.dp(6), 0, 0);
        speechTv.setVisibility(View.GONE);
        subCard.addView(speechTv);

        // Golden Takeaway card (final panel)
        takeawayBox = new LinearLayout(this);
        takeawayBox.setOrientation(LinearLayout.VERTICAL);
        takeawayBox.setBackground(glassBox(0x14FFFFFF, UiKit.HAIRLINE, 14));
        takeawayBox.setPadding(uiKit.dp(12), uiKit.dp(10), uiKit.dp(12), uiKit.dp(10));
        takeawayBox.setVisibility(View.GONE);
        TextView tkHdr = uiKit.tv("今日一念", 11.5f, UiKit.ACCENT);
        tkHdr.setTypeface(Typeface.DEFAULT_BOLD);
        takeawayBox.addView(tkHdr);
        takeawayTv = uiKit.tv("", 13f, UiKit.TEXT);
        takeawayTv.setLineSpacing(uiKit.dp(3.5f), 1.0f);
        takeawayTv.setPadding(0, uiKit.dp(4), 0, 0);
        takeawayBox.addView(takeawayTv);
        LinearLayout.LayoutParams tkLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tkLp.topMargin = uiKit.dp(11);
        subCard.addView(takeawayBox, tkLp);

        // Clean 3-Button Finale Bar (Favorite | Wish | Exit — zero sequel choices)
        finaleBar = new LinearLayout(this);
        finaleBar.setOrientation(LinearLayout.HORIZONTAL);
        finaleBar.setGravity(Gravity.CENTER_VERTICAL);
        finaleBar.setVisibility(View.GONE);

        finaleStarBtn = uiKit.tv("收藏珍藏", 13f, UiKit.ON_ACCENT);
        finaleStarBtn.setTypeface(Typeface.DEFAULT_BOLD);
        finaleStarBtn.setGravity(Gravity.CENTER);
        finaleStarBtn.setSingleLine(true);
        finaleStarBtn.setPadding(uiKit.dp(10), uiKit.dp(11), uiKit.dp(10), uiKit.dp(11));
        finaleStarBtn.setOnClickListener(v -> onToggleStarClicked());
        uiKit.pressable(finaleStarBtn);

        TextView finaleWishBtn = uiKit.tv("许个愿", 13f, Color.WHITE);
        finaleWishBtn.setTypeface(Typeface.DEFAULT_BOLD);
        finaleWishBtn.setGravity(Gravity.CENTER);
        finaleWishBtn.setSingleLine(true);
        finaleWishBtn.setPadding(uiKit.dp(10), uiKit.dp(11), uiKit.dp(10), uiKit.dp(11));
        finaleWishBtn.setBackground(uiKit.ripple(glassBox(UiKit.SURFACE2, UiKit.HAIRLINE, 20), 20));
        uiKit.icon(finaleWishBtn, Icons.SPARK, UiKit.ACCENT);
        finaleWishBtn.setContentDescription("许个愿");
        finaleWishBtn.setOnClickListener(v -> {
            haptics.tick(v);
            WishlistActivity.openFromEpisode(StoryReaderActivity.this, currentEp != null ? currentEp.title : null);
        });
        uiKit.pressable(finaleWishBtn);

        TextView finaleExitBtn = uiKit.tv("退出", 13f, Color.WHITE);
        finaleExitBtn.setTypeface(Typeface.DEFAULT_BOLD);
        finaleExitBtn.setGravity(Gravity.CENTER);
        finaleExitBtn.setSingleLine(true);
        finaleExitBtn.setPadding(uiKit.dp(10), uiKit.dp(11), uiKit.dp(10), uiKit.dp(11));
        finaleExitBtn.setBackground(uiKit.ripple(uiKit.rounded(UiKit.SURFACE2, 20), 20));
        finaleExitBtn.setContentDescription("退出剧场");
        finaleExitBtn.setOnClickListener(v -> {
            haptics.tick(v);
            finish();
        });
        uiKit.pressable(finaleExitBtn);

        LinearLayout.LayoutParams fsBtnLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f);
        fsBtnLp.rightMargin = uiKit.dp(7);
        LinearLayout.LayoutParams fwBtnLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f);
        fwBtnLp.rightMargin = uiKit.dp(7);
        finaleBar.addView(finaleStarBtn, fsBtnLp);
        finaleBar.addView(finaleWishBtn, fwBtnLp);
        finaleBar.addView(finaleExitBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.85f));

        LinearLayout.LayoutParams finLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        finLp.topMargin = uiKit.dp(12);
        subCard.addView(finaleBar, finLp);

        // Airy bottom navigation strip (non-final panels)
        navStrip = new LinearLayout(this);
        navStrip.setGravity(Gravity.CENTER_VERTICAL);
        navStrip.setPadding(0, uiKit.dp(11), 0, 0);

        TextView prevBtn = glassIconBtn("上一格", UiKit.SURFACE2, UiKit.TEXT, () -> stepPanel(-1));
        prevBtn.setTextSize(12f);
        uiKit.icon(prevBtn, Icons.BACK, UiKit.TEXT);
        TextView cleanHint = uiKit.tv("轻点画幅隐藏字幕", 10.5f, 0x88c4c4d8);
        cleanHint.setGravity(Gravity.CENTER);
        cleanHint.setOnClickListener(v -> setCleanView(true));
        TextView nextBtn = uiKit.primary("下一格", () -> stepPanel(1));
        nextBtn.setTextSize(12f);

        navStrip.addView(prevBtn);
        navStrip.addView(cleanHint, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        navStrip.addView(nextBtn);
        subCard.addView(navStrip);

        bottomDock.addView(subCard);
        root.addView(bottomDock, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));

        return root;
    }

    private void onToggleStarClicked() {
        if (currentEp == null) return;
        boolean next = !storyStore.isStarred(currentEp.id);
        haptics.markSwitch(finaleStarBtn, next);
        storyStore.toggleStar(currentEp, next);
        currentEp.starred = next;
        renderStarUi(next);
        if (next) ((Icons) readerStarBtn.getDrawable()).pop(readerStarBtn); // quiet: the button, not the art
        Toast.makeText(this, next ? "已收藏珍藏 · 本地缓存将永久保留" : "已取消收藏", Toast.LENGTH_SHORT).show();
    }

    private void renderStarUi(boolean starred) {
        ((Icons) readerStarBtn.getDrawable()).set(starred ? UiKit.ACCENT : UiKit.TEXT, starred);
        finaleStarBtn.setText(starred ? "已珍藏" : "收藏珍藏");
        if (starred) {
            uiKit.chipState(finaleStarBtn, true);
        } else {
            finaleStarBtn.setBackground(uiKit.ripple(uiKit.rounded(UiKit.ACCENT, 20), 20));
            finaleStarBtn.setTextColor(UiKit.ON_ACCENT);
        }
    }

    private void renderAudioUi() {
        readerAudioBtn.setImageDrawable(new Icons(storyStore.isAudioAutoPlay() ? Icons.SOUND : Icons.MUTE,
                UiKit.TEXT, getResources().getDisplayMetrics().density));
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
                if (touchMoved) {
                    float fx = ev.getX() - touchDownX, fy = ev.getY() - touchDownY;
                    readerImage.animate().cancel();
                    readerImage.setAlpha(1f);
                    if (fy > Math.abs(fx)) { // pulling down to leave
                        float k = 1f - Math.min(1f, fy / uiKit.dp(500)) * 0.18f;
                        readerImage.setTranslationX(0f);
                        readerImage.setTranslationY(fy * 0.55f);
                        readerImage.setScaleX(k);
                        readerImage.setScaleY(k);
                    } else {
                        readerImage.setTranslationX(fx * 0.35f);
                        readerImage.setTranslationY(0f);
                        readerImage.setScaleX(1f);
                        readerImage.setScaleY(1f);
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
                float dx = ev.getX() - touchDownX;
                float dy = ev.getY() - touchDownY;
                long dt = System.currentTimeMillis() - touchDownTs;
                int swipeX = uiKit.dp(44);
                int swipeY = uiKit.dp(88);
                if (touchMoved) {
                    if (dy > swipeY && dy > Math.abs(dx) * 1.35f) {
                        haptics.paperDismiss();
                        finish();
                        return true;
                    }
                    if (Math.abs(dx) > swipeX && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        settleImage();
                        stepPanel(dx < 0 ? 1 : -1);
                        return true;
                    }
                    settleImage();
                    return true; // a drag that fell short is not a tap
                }
                if (dt < 380) {
                    int w = Math.max(1, root.getWidth());
                    float frac = ev.getX() / w;
                    if (frac < 0.25f) stepPanel(-1);
                    else if (frac > 0.75f) stepPanel(1);
                    else setCleanView(!cleanView);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                settleImage();
                return true;
            default:
                return false;
        }
    }

    private void setCleanView(boolean clean) {
        cleanView = clean;
        haptics.tick(root);
        topHud.animate().cancel();
        bottomDock.animate().cancel();
        if (clean) {
            topHud.animate().alpha(0f).translationY(-uiKit.dp(24)).setDuration(200).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> {
                        if (cleanView) topHud.setVisibility(View.GONE);
                    }).start();
            bottomDock.animate().alpha(0f).translationY(uiKit.dp(36)).setDuration(200).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> {
                        if (cleanView) bottomDock.setVisibility(View.GONE);
                    }).start();
        } else {
            topHud.setVisibility(View.VISIBLE);
            topHud.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(UiKit.EASE_OUT).start();
            bottomDock.setVisibility(View.VISIBLE);
            bottomDock.animate().alpha(1f).translationY(0f).setDuration(260).setInterpolator(UiKit.EASE_OUT).start();
        }
        cleanHintTv.setVisibility(clean ? View.VISIBLE : View.GONE);
    }

    /** Story-style progress segments; the current one fills in when the panel changes. */
    private void renderSegments(int total) {
        if (segBarRow.getChildCount() != total) {
            segBarRow.removeAllViews();
            lastSegIdx = -1;
            for (int i = 0; i < total; i++) {
                FrameLayout track = new FrameLayout(this);
                track.setBackground(uiKit.rounded(0x38ffffff, 2));
                track.addView(new View(this), new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.MATCH_PARENT, 1);
                if (i + 1 < total) slp.rightMargin = uiKit.dp(4);
                segBarRow.addView(track, slp);
            }
        }
        if (lastSegIdx == currentPanelIdx) return;
        lastSegIdx = currentPanelIdx;
        for (int i = 0; i < total; i++) {
            View fill = ((FrameLayout) segBarRow.getChildAt(i)).getChildAt(0);
            fill.animate().cancel();
            fill.setBackground(uiKit.rounded(i < currentPanelIdx ? UiKit.ACCENT : Color.WHITE, 2));
            fill.setPivotX(0f);
            if (i == currentPanelIdx) {
                fill.setScaleX(0f);
                fill.animate().scaleX(1f).setDuration(380).setInterpolator(UiKit.EASE_OUT).start();
            } else {
                fill.setScaleX(i < currentPanelIdx ? 1f : 0f);
            }
        }
    }

    private void stepPanel(int delta) {
        if (currentEp == null || currentEp.panels.isEmpty()) return;
        int next = currentPanelIdx + delta;
        if (next < 0 || next >= currentEp.panels.size()) {
            haptics.paperSnapBack();
            return;
        }
        currentPanelIdx = next;
        panelDir = delta;
        haptics.pageFlip();
        // Let the subtitle card grow / shrink smoothly, then bring the new lines in.
        ChangeBounds resize = new ChangeBounds();
        resize.setDuration(220);
        resize.setInterpolator(UiKit.EASE_OUT);
        TransitionManager.beginDelayedTransition(root, resize);
        renderCurrentPanel(true);
        for (View line : new View[]{dialogueTv, speechTv, takeawayBox, finaleBar}) {
            line.animate().cancel();
            line.setAlpha(0f);
            line.setTranslationX(delta * uiKit.dp(14));
            line.animate().alpha(1f).translationX(0f).setDuration(260).setInterpolator(UiKit.EASE_OUT).start();
        }
    }

    private void renderCurrentPanel(boolean animate) {
        if (currentEp == null) return;
        StoryStore.EpisodeData ep = currentEp;
        boolean starred = storyStore.isStarred(ep.id);

        readerTitleTv.setText(ep.title);
        readerAuthorBadge.setVisibility(ep.isLyraAuthored() ? View.VISIBLE : View.GONE);
        renderAudioUi();
        renderStarUi(starred);

        renderSegments(Math.max(ep.panels.size(), ep.panelCount));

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
        StoryStore.PanelData p = ep.panels.get(currentPanelIdx);
        boolean isLast = (currentPanelIdx == ep.panels.size() - 1);
        if (isLast && !ep.isActive()) {
            storyStore.markWatched(ep.id);
            storyStore.savePanelIdx(ep.id, 0);
        } else if (!ep.isActive()) {
            storyStore.savePanelIdx(ep.id, currentPanelIdx);
        }

        boolean localBundled = storyStore.isBundleCached(ep.id);
        String srTag = p.srApplied
                ? ("0.75B SR" + (p.width > 0 ? (" · " + p.width + "×" + p.height) : ""))
                : ("ready".equals(p.status) ? (p.width + "×" + p.height) : "冲印中…");
        readerMetaTv.setText(srTag + (localBundled ? " · 离线包" : "") + (starred ? " · 永久保留" : ""));

        boolean hasPanelAudio = !TextUtils.isEmpty(p.audioUrl) || !TextUtils.isEmpty(p.audioFile);
        speakerBadge.setText((!TextUtils.isEmpty(p.speaker) ? p.speaker : "Lyra") + (hasPanelAudio ? " · 点击重听" : ""));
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

        if (isLast && !ep.isActive()) {
            finaleBar.setVisibility(View.VISIBLE);
            navStrip.setVisibility(View.GONE);
        } else {
            finaleBar.setVisibility(View.GONE);
            navStrip.setVisibility(View.VISIBLE);
        }

        // Load panel image
        File localImg = storyStore.resolveLocalPanelImage(ep.id, p);
        if (localImg != null) {
            final String imgKey = localImg.getAbsolutePath() + "@0";
            if (!imgKey.equals(currentReaderImageKey)) {
                currentReaderImageKey = imgKey;
                Bitmap hit = storyStore.getCachedBitmap(imgKey);
                if (hit != null) {
                    readerImagePlaceholder.setVisibility(View.GONE);
                    showReaderBitmap(hit, animate);
                } else {
                    storyStore.loadLocalBitmapAsync(localImg, 0, bmp -> {
                        if (isFinishing() || !imgKey.equals(currentReaderImageKey)) return;
                        if (bmp != null) {
                            readerImagePlaceholder.setVisibility(View.GONE);
                            showReaderBitmap(bmp, true);
                        } else {
                            currentReaderImageKey = ""; // allow a retry on the next render
                        }
                    });
                }
            }
        } else if (!TextUtils.isEmpty(p.imageUrl)) {
            final String imgKey = p.imageUrl + "@0";
            if (!imgKey.equals(currentReaderImageKey)) {
                currentReaderImageKey = imgKey;
                Bitmap hit = storyStore.getCachedBitmap(imgKey);
                if (hit != null) {
                    readerImagePlaceholder.setVisibility(View.GONE);
                    showReaderBitmap(hit, animate);
                } else {
                    readerImagePlaceholder.setVisibility(View.VISIBLE);
                    readerImagePlaceholder.setText("加载高清画幅…");
                    storyStore.loadRemoteImageAsync(p.imageUrl, 0, bmp -> {
                        if (isFinishing() || !imgKey.equals(currentReaderImageKey)) return;
                        if (bmp != null) {
                            readerImagePlaceholder.setVisibility(View.GONE);
                            showReaderBitmap(bmp, true);
                        } else {
                            currentReaderImageKey = "";
                            readerImagePlaceholder.setText("画面加载失败，请检查局域网连接");
                        }
                    });
                }
            }
        } else {
            currentReaderImageKey = "";
            readerImage.setImageDrawable(null);
            readerImagePlaceholder.setVisibility(View.VISIBLE);
            readerImagePlaceholder.setText("本格正在 0.75B NPU 超分冲印中…");
        }

        maybePlayPanelAudio(ep, p, false);

        // Prefetch next panel bitmap into RAM
        if (currentPanelIdx + 1 < ep.panels.size()) {
            StoryStore.PanelData np = ep.panels.get(currentPanelIdx + 1);
            File nImg = storyStore.resolveLocalPanelImage(ep.id, np);
            if (nImg != null) storyStore.loadLocalBitmapAsync(nImg, 0, null);
            else if (!TextUtils.isEmpty(np.imageUrl)) storyStore.loadRemoteImageAsync(np.imageUrl, 0, null);
        }
    }

    private void showReaderBitmap(Bitmap bmp, boolean animate) {
        readerImage.animate().cancel();
        readerImage.setImageBitmap(bmp);
        readerImage.setScaleX(1f);
        readerImage.setScaleY(1f);
        readerImage.setTranslationY(0f);
        if (animate) {
            readerImage.setAlpha(0.25f);
            readerImage.setTranslationX(panelDir * uiKit.dp(36));
            readerImage.animate().alpha(1f).translationX(0f)
                    .setDuration(280).setInterpolator(UiKit.EASE_OUT).start();
        } else {
            readerImage.setAlpha(1f);
            readerImage.setTranslationX(0f);
        }
    }

    private void settleImage() {
        readerImage.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(240).setInterpolator(UiKit.EASE_OUT).start();
    }

    // --------------------------------------------------------- Audio
    private void stopAudio() {
        currentAudioKey = "";
        if (mediaPlayer != null) {
            try { if (mediaPlayer.isPlaying()) mediaPlayer.stop(); } catch (Throwable ignored) {}
            try { mediaPlayer.release(); } catch (Throwable ignored) {}
            mediaPlayer = null;
        }
    }

    private void playAudioFile(File file, String key) {
        if (isFinishing() || file == null || !file.isFile() || file.length() < 128) return;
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

    private void maybePlayPanelAudio(StoryStore.EpisodeData ep, StoryStore.PanelData p, boolean forcePlay) {
        if (ep == null || p == null) { stopAudio(); return; }
        if (!forcePlay && !storyStore.isAudioAutoPlay()) { stopAudio(); return; }
        String key = ep.id + ":" + p.idx + ":" + (!TextUtils.isEmpty(p.audioFile) ? p.audioFile : p.audioUrl);
        if (!forcePlay && key.equals(currentAudioKey)) return;

        File localAudio = storyStore.resolveLocalPanelAudio(ep.id, p);
        if (localAudio != null && localAudio.isFile() && localAudio.length() >= 128) {
            playAudioFile(localAudio, key);
            return;
        }
        if (TextUtils.isEmpty(p.audioUrl)) { stopAudio(); return; }

        final int pIdx = p.idx;
        storyStore.loadRemoteAudioAsync(p.audioUrl, f -> {
            if (!isFinishing() && f != null && currentEp != null
                    && currentPanelIdx < currentEp.panels.size()
                    && currentEp.panels.get(currentPanelIdx).idx == pIdx
                    && (forcePlay || storyStore.isAudioAutoPlay())) {
                playAudioFile(f, key);
            }
        });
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
}
