package com.hyarto.animit.remote;

import android.app.Activity;
import android.animation.ObjectAnimator;
import android.transition.AutoTransition;
import android.transition.TransitionManager;
import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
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

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bottom-nav page for Lyra Thinking Salon & Story Theater shelf.
 * Clean editorial gallery UI with auto-downloaded offline bundles, filter tabs,
 * Hero Spotlight card for the next unwatched episode, and star-protected cache cleanup.
 */
final class TheaterPage extends Page implements StoryStore.Listener {

    private static final int FILTER_ALL = 0;
    private static final int FILTER_UNWATCHED = 1;
    private static final int FILTER_STARRED = 2;
    private static final int FILTER_OFFLINE = 3;

    private final StoryStore storyStore;

    private String selectedPresetId = "lyra_philosophy";
    private int selectedPanels = 5;
    private int activeFilter = FILTER_ALL;
    private String activeSection = "all";
    private String sectionSig = null;
    private boolean composerExpanded = false;
    private boolean creating = false;
    private String shelfSig = null;   // what the hero + grid currently show
    private String shelfView = null;  // filter + sort of that render

    private TextView shelfSubTv;
    private TextView clearCacheBtn;
    private ImageView composeToggleBtn;
    private final TextView[] filterPills = new TextView[4];
    private TextView sortPill;
    private LinearLayout sectionRow;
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

    private final Runnable pollTick = new Runnable() {
        @Override public void run() {
            if (storyStore != null && storyStore.hasActiveEpisode()) {
                storyStore.refreshEpisodes();
                ui.postDelayed(this, 3000);
            }
        }
    };

    TheaterPage(Activity act, UiKit uiKit, Haptics haptics) {
        super(act, uiKit, haptics);
        storyStore = app.storyStore;
    }

    @Override protected View build() {
        View v = buildUi();
        renderAll();
        return v;
    }

    @Override void onShow() {
        storyStore.addListener(this);
        storyStore.refreshEpisodes();
        onStoryStoreChanged();
    }

    @Override void onHide() {
        storyStore.removeListener(this);
        ui.removeCallbacks(pollTick);
    }

    @Override void onConfigChanged() {
        ui.post(this::renderAll); // fold / rotate: card sizes depend on the window width
    }

    @Override public void onStoryStoreChanged() {
        renderAll();
        ui.removeCallbacks(pollTick);
        if (storyStore.hasActiveEpisode()) {
            ui.postDelayed(pollTick, 3000);
        }
    }

    private GradientDrawable glassBox(int fill, int stroke, float rDp) {
        GradientDrawable g = uiKit.rounded(fill, rDp);
        g.setStroke(uiKit.dp(1), stroke);
        return g;
    }

    private View buildUi() {
        FrameLayout root = new FrameLayout(act);
        root.setBackgroundColor(UiKit.BG);

        ScrollView sv = new ScrollView(act);
        sv.setFillViewport(true);
        LinearLayout col = new LinearLayout(act);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(uiKit.dp(14), uiKit.dp(14), uiKit.dp(14), uiKit.dp(36));

        // Editorial top navigation bar (Row 1: Back + Single-line Title + Compact Actions)
        LinearLayout topBar = new LinearLayout(act);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, 0, 0, uiKit.dp(6));

        TextView hdr = uiKit.title("Lyra 思维沙龙");
        LinearLayout.LayoutParams hdrLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        hdrLp.rightMargin = uiKit.dp(6);
        topBar.addView(hdr, hdrLp);

        TextView wishBtn = uiKit.pill("许愿", UiKit.SURFACE2, UiKit.TEXT, () -> WishlistActivity.open(act));
        uiKit.icon(wishBtn, Icons.SPARK, UiKit.ACCENT);
        uiKit.addChip(topBar, wishBtn);

        composeToggleBtn = uiKit.iconButton(Icons.PLUS, "手动开拍", () -> {
            AutoTransition slide = new AutoTransition();
            slide.setDuration(240);
            slide.setInterpolator(UiKit.EASE_OUT);
            TransitionManager.beginDelayedTransition((ViewGroup) composerCard.getParent(), slide);
            setComposerExpanded(!composerExpanded);
        });
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(uiKit.dp(36), uiKit.dp(36));
        ctLp.rightMargin = uiKit.dp(8);
        topBar.addView(composeToggleBtn, ctLp);
        topBar.addView(uiKit.iconButton(Icons.REFRESH, "刷新", () -> storyStore.manualRefreshEpisodes()));
        col.addView(topBar);

        // Row 2: Full-width live status strip + right-aligned Clear Watched pill (zero title crowding)
        LinearLayout subRow = new LinearLayout(act);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        subRow.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(12));

        shelfSubTv = uiKit.tv("新剧自动离线缓存 · Lyra 伴读", 11.5f, UiKit.MUTED);
        shelfSubTv.setSingleLine(true);
        shelfSubTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        subLp.rightMargin = uiKit.dp(8);
        subRow.addView(shelfSubTv, subLp);

        clearCacheBtn = uiKit.pill("清已看", UiKit.SURFACE2, UiKit.TEXT, this::onClearCacheClicked);
        clearCacheBtn.setTextSize(11f);
        clearCacheBtn.setPadding(uiKit.dp(10), uiKit.dp(4), uiKit.dp(10), uiKit.dp(4));
        uiKit.icon(clearCacheBtn, Icons.TRASH, UiKit.MUTED);
        clearCacheBtn.setVisibility(View.GONE);
        subRow.addView(clearCacheBtn);
        col.addView(subRow);

        // Filter pills row
        HorizontalScrollView fScroll = new HorizontalScrollView(act);
        fScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(fScroll);
        LinearLayout filterRow = new LinearLayout(act);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        String[] fLabels = new String[]{"全部", "未看", "珍藏", "离线"};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView fp = uiKit.pill(fLabels[i], UiKit.SURFACE2, UiKit.TEXT, () -> {
                activeFilter = idx;
                renderAll();
            });
            filterPills[i] = fp;
            uiKit.addChip(filterRow, fp);
        }
        sortPill = uiKit.pill("最新", UiKit.SURFACE2, UiKit.TEXT, () -> {
            storyStore.setSortOldestFirst(!storyStore.isSortOldestFirst());
        });
        uiKit.icon(sortPill, Icons.SORT, UiKit.MUTED);
        uiKit.addChip(filterRow, sortPill);
        fScroll.addView(filterRow);
        LinearLayout.LayoutParams fsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fsLp.bottomMargin = uiKit.dp(8);
        col.addView(fScroll, fsLp);

        // Partition / section filter pills row (海德格尔 / 趣味课堂 / 思辨课 / 哲学专题 / 情景剧场)
        HorizontalScrollView secScroll = new HorizontalScrollView(act);
        secScroll.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(secScroll);
        sectionRow = new LinearLayout(act);
        sectionRow.setOrientation(LinearLayout.HORIZONTAL);
        secScroll.addView(sectionRow);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secLp.bottomMargin = uiKit.dp(14);
        col.addView(secScroll, secLp);

        // Collapsible manual composer drawer
        composerCard = buildComposerCard();
        composerCard.setVisibility(View.GONE);
        LinearLayout.LayoutParams compLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        compLp.bottomMargin = uiKit.dp(14);
        col.addView(composerCard, compLp);

        // Hero Spotlight slot
        heroSlot = new FrameLayout(act);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.bottomMargin = uiKit.dp(14);
        col.addView(heroSlot, hLp);

        gridSectionTitle = uiKit.tv("剧场收藏架", 12.5f, UiKit.MUTED);
        gridSectionTitle.setTypeface(Typeface.DEFAULT_BOLD);
        gridSectionTitle.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(9));
        col.addView(gridSectionTitle);

        episodeGrid = new LinearLayout(act);
        episodeGrid.setOrientation(LinearLayout.VERTICAL);
        episodeGrid.setLayoutAnimation(uiKit.staggerIn());
        col.addView(episodeGrid);

        shelfEmptyTv = uiKit.tv("", 13f, UiKit.MUTED);
        shelfEmptyTv.setGravity(Gravity.CENTER);
        shelfEmptyTv.setPadding(uiKit.dp(24), uiKit.dp(40), uiKit.dp(24), uiKit.dp(40));
        col.addView(shelfEmptyTv);

        sv.addView(col);
        root.addView(sv, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return root;
    }

    private LinearLayout buildComposerCard() {
        LinearLayout composer = new LinearLayout(act);
        composer.setOrientation(LinearLayout.VERTICAL);
        composer.setBackground(glassBox(UiKit.SURFACE, UiKit.HAIRLINE, 18));
        composer.setPadding(uiKit.dp(13), uiKit.dp(12), uiKit.dp(13), uiKit.dp(12));

        TextView pLbl = uiKit.tv("手动开拍（备用小模型导演）", 11.5f, UiKit.MUTED);
        pLbl.setPadding(uiKit.dp(2), 0, 0, uiKit.dp(8));
        composer.addView(pLbl);

        HorizontalScrollView pScroll = new HorizontalScrollView(act);
        pScroll.setHorizontalScrollBarEnabled(false);
        presetRow = new LinearLayout(act);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        pScroll.addView(presetRow);
        composer.addView(pScroll);
        rebuildPresetChips();

        themeInput = new EditText(act);
        themeInput.setHint("写一句主题或情景（留空则按预设发挥）");
        themeInput.setHintTextColor(0xFF6e6e85);
        themeInput.setTextColor(UiKit.TEXT);
        themeInput.setTextSize(13f);
        themeInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        themeInput.setMaxLines(3);
        themeInput.setBackground(glassBox(UiKit.SURFACE2, UiKit.HAIRLINE, 12));
        themeInput.setPadding(uiKit.dp(12), uiKit.dp(9), uiKit.dp(12), uiKit.dp(9));
        LinearLayout.LayoutParams inpLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inpLp.topMargin = uiKit.dp(10);
        composer.addView(themeInput, inpLp);

        LinearLayout actRow = new LinearLayout(act);
        actRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        actLp.topMargin = uiKit.dp(10);

        panelCountChip = uiKit.pill(selectedPanels + " 格", UiKit.SURFACE2, UiKit.TEXT, () -> {
            selectedPanels = (selectedPanels == 4) ? 5 : (selectedPanels == 5 ? 6 : 4);
            panelCountChip.setText(selectedPanels + " 格");
        });
        actRow.addView(panelCountChip);
        actRow.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1));

        createBtn = uiKit.primary("开拍一集", this::submitCreateEpisode);
        actRow.addView(createBtn);
        composer.addView(actRow, actLp);
        return composer;
    }

    private void setComposerExpanded(boolean open) {
        composerExpanded = open;
        composerCard.setVisibility(open ? View.VISIBLE : View.GONE);
        composeToggleBtn.setImageDrawable(new Icons(open ? Icons.CLOSE : Icons.PLUS, UiKit.TEXT,
                act.getResources().getDisplayMetrics().density));
    }

    private void rebuildSectionPillsIfNeeded(List<StoryStore.EpisodeData> all) {
        if (sectionRow == null) return;
        Map<String, Integer> counts = new HashMap<>();
        for (StoryStore.EpisodeData ep : all) {
            String sec = StoryStore.sectionOf(ep);
            Integer c = counts.get(sec);
            counts.put(sec, c == null ? 1 : (c + 1));
        }
        if (!"all".equals(activeSection) && !counts.containsKey(activeSection)) {
            activeSection = "all";
        }
        StringBuilder sb = new StringBuilder(activeSection).append(':').append(all.size());
        for (String sec : StoryStore.SECTION_ORDER) {
            Integer c = counts.get(sec);
            if (c != null) sb.append(',').append(sec).append('=').append(c);
        }
        String sig = sb.toString();
        if (sig.equals(sectionSig)) return;
        sectionSig = sig;
        sectionRow.removeAllViews();
        for (String sec : StoryStore.SECTION_ORDER) {
            int cnt = "all".equals(sec) ? all.size() : (counts.containsKey(sec) ? counts.get(sec) : 0);
            if (!"all".equals(sec) && cnt == 0) continue;
            final String key = sec;
            String lbl = "all".equals(sec) ? "全部分区" : (StoryStore.sectionLabel(sec) + " (" + cnt + ")");
            boolean on = key.equals(activeSection);
            TextView chip = uiKit.pill(lbl, UiKit.SURFACE2, UiKit.TEXT, () -> {
                if (key.equals(activeSection)) return;
                activeSection = key;
                renderAll();
            });
            chip.setTextSize(11.5f);
            uiKit.chipState(chip, on);
            uiKit.addChip(sectionRow, chip);
        }
    }

    private void rebuildPresetChips() {
        if (presetRow == null) return;
        presetRow.removeAllViews();
        presetViews.clear();
        for (StoryStore.PresetInfo p : storyStore.getPresetsSnapshot()) {
            boolean sel = p.id.equals(selectedPresetId);
            TextView chip = uiKit.pill(UiKit.plain(p.label), UiKit.SURFACE2, UiKit.TEXT, () -> {
                        selectedPresetId = p.id;
                        updatePresetChipStyles();
                    });
            uiKit.chipState(chip, sel);
            uiKit.addChip(presetRow, chip);
            presetViews.put(p.id, chip);
        }
    }

    private void updatePresetChipStyles() {
        for (Map.Entry<String, TextView> e : presetViews.entrySet()) {
            boolean sel = e.getKey().equals(selectedPresetId);
            TextView v = e.getValue();
            uiKit.chipState(v, sel);
        }
    }

    private void submitCreateEpisode() {
        if (creating) return;
        creating = true;
        createBtn.setText("排期中…");
        try {
            InputMethodManager imm = (InputMethodManager) act.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && themeInput != null) imm.hideSoftInputFromWindow(themeInput.getWindowToken(), 0);
        } catch (Throwable ignored) {}
        String theme = themeInput != null ? themeInput.getText().toString().trim() : "";
        storyStore.createEpisodeAsync(selectedPresetId, theme, selectedPanels, (ep, err) -> {
            creating = false;
            createBtn.setText("开拍一集");
            if (err != null) {
                Toast.makeText(act, "开拍失败: " + err, Toast.LENGTH_LONG).show();
                return;
            }
            if (themeInput != null) themeInput.setText("");
            composerExpanded = false;
            composerCard.setVisibility(View.GONE);
            setComposerExpanded(false);
            haptics.confirmDone();
            Toast.makeText(act, "已开拍，成片后会自动离线下载", Toast.LENGTH_SHORT).show();
        });
    }

    private void renderAll() {
        List<StoryStore.EpisodeData> all = storyStore.getEpisodesSnapshot();
        int total = all.size();
        int unwatched = storyStore.getUnwatchedReadyCount();
        int starred = storyStore.getStarredCount();
        int offline = storyStore.getOfflineCount();
        int dl = storyStore.getDownloadingCount();

        if (presetViews.size() != storyStore.getPresetsSnapshot().size()) {
            rebuildPresetChips();
        }

        // Filter pills
        filterPills[0].setText("全部 (" + total + ")");
        filterPills[1].setText(unwatched > 0 ? ("未看 (" + unwatched + ")") : "未看");
        filterPills[2].setText(starred > 0 ? ("珍藏 (" + starred + ")") : "珍藏");
        filterPills[3].setText(offline > 0 ? ("离线 (" + offline + ")") : "离线");
        for (int i = 0; i < 4; i++) {
            boolean on = (activeFilter == i);
            uiKit.chipState(filterPills[i], on);
        }

        // Subtitle live status
        if (dl > 0) {
            String pfx = storyStore.isHfRemoteMode() ? "HF 流式缓存中 (" : "后台自动缓存新剧中 (";
            shelfSubTv.setText(pfx + dl + " 集排队) · 已离线 " + offline + " 集");
            shelfSubTv.setTextColor(UiKit.WARN_AMBER);
        } else if (storyStore.hasActiveEpisode()) {
            shelfSubTv.setText("正在拍片中 · 已离线 " + offline + " 集");
            shelfSubTv.setTextColor(UiKit.WARN_AMBER);
        } else if (storyStore.isHfRemoteMode()) {
            String host = storyStore.getActiveHfHost();
            int cd = storyStore.getCoolingDownDownloadCount();
            String cdStr = cd > 0
                    ? (" · 暂缓 " + cd + " 集" + (TextUtils.isEmpty(storyStore.getLastDownloadError()) ? "" : (" (" + storyStore.getLastDownloadError() + ")")))
                    : " · 点卡片即拉";
            shelfSubTv.setText("HF 远程 (" + (TextUtils.isEmpty(host) ? "云端" : host)
                    + ") · 离线 " + offline + "/" + total + " 集" + cdStr);
            shelfSubTv.setTextColor(cd > 0 ? UiKit.WARN_AMBER : UiKit.OK_GREEN);
        } else if (storyStore.isOfflineMode()) {
            shelfSubTv.setText("离线模式 · 本地已缓存 " + offline + " 集可直接观看");
            shelfSubTv.setTextColor(UiKit.OK_GREEN);
        } else {
            shelfSubTv.setText("自动下载已开 · 离线 " + offline + " 集 · 珍藏 " + starred + " 集永久保留");
            shelfSubTv.setTextColor(UiKit.MUTED);
        }

        // Clear watched button (starred episodes excluded)
        StoryStore.CacheStats cs = storyStore.inspectCacheStats();
        if (cs.clearableWatchedCount > 0) {
            clearCacheBtn.setVisibility(View.VISIBLE);
            clearCacheBtn.setText(String.format(Locale.US, "清已看 %.1fM", cs.clearableWatchedBytes / 1048576.0));
            clearCacheBtn.setTextColor(UiKit.TEXT);
        } else if (cs.clearableUnstarredBytes > 512 * 1024) {
            clearCacheBtn.setVisibility(View.VISIBLE);
            clearCacheBtn.setText(String.format(Locale.US, "清缓存 %.1fM", cs.clearableUnstarredBytes / 1048576.0));
            clearCacheBtn.setTextColor(UiKit.MUTED);
        } else {
            clearCacheBtn.setVisibility(View.GONE);
        }

        if (sortPill != null) {
            boolean asc = storyStore.isSortOldestFirst();
            sortPill.setText(asc ? "顺看" : "最新");
            uiKit.chipState(sortPill, asc);
        }

        // Rebuild section partition pills only when counts or selection changed
        rebuildSectionPillsIfNeeded(all);

        // Build filtered list (combined section + status filter)
        List<StoryStore.EpisodeData> filtered = new ArrayList<>();
        for (StoryStore.EpisodeData ep : all) {
            if (!"all".equals(activeSection) && !activeSection.equals(StoryStore.sectionOf(ep))) continue;
            switch (activeFilter) {
                case FILTER_UNWATCHED:
                    if (!storyStore.isWatched(ep.id)) filtered.add(ep);
                    break;
                case FILTER_STARRED:
                    if (storyStore.isStarred(ep.id)) filtered.add(ep);
                    break;
                case FILTER_OFFLINE:
                    if (storyStore.isBundleCached(ep.id)) filtered.add(ep);
                    break;
                default:
                    filtered.add(ep);
                    break;
            }
        }

        // Store callbacks arrive often (downloads, polling); only rebuild when something visible changed.
        String viewKey = activeFilter + "/" + activeSection + "/" + storyStore.isSortOldestFirst() + "/" + storyStore.getActiveSource();
        StringBuilder sig = new StringBuilder(viewKey).append(act.getResources().getDisplayMetrics().widthPixels);
        for (StoryStore.EpisodeData ep : filtered) {
            sig.append('|').append(ep.id).append(ep.status).append(ep.title).append(ep.summary)
                    .append(ep.coverUrl).append(ep.author).append(ep.kind)
                    .append(ep.readyPanels).append(ep.panelCount).append(ep.stageDetail).append(ep.hasAudio)
                    .append(ep.bundleBytes).append(storyStore.getBundleBytes(ep.id))
                    .append(storyStore.isWatched(ep.id)).append(storyStore.isStarred(ep.id))
                    .append(storyStore.isBundleCached(ep.id)).append(storyStore.isDownloading(ep.id));
        }
        if (sig.toString().equals(shelfSig)) return;
        shelfSig = sig.toString();
        if (shelfView != null && !shelfView.equals(viewKey)) {
            uiKit.fadeUp(heroSlot);
            uiKit.fadeUp(episodeGrid);
            uiKit.fadeUp(shelfEmptyTv);
        }
        shelfView = viewKey;

        heroSlot.removeAllViews();
        episodeGrid.removeAllViews();
        if (filtered.isEmpty()) {
            heroSlot.setVisibility(View.GONE);
            gridSectionTitle.setVisibility(View.GONE);
            shelfEmptyTv.setVisibility(View.VISIBLE);
            if (activeFilter == FILTER_UNWATCHED) {
                shelfEmptyTv.setText("全部剧集都刷完啦！\n等 Lyra 执导新片后会自动下载到这里");
            } else if (activeFilter == FILTER_STARRED) {
                shelfEmptyTv.setText("还没有珍藏剧集\n看完一集后点「收藏珍藏」就会永久保留在手机本地");
            } else if (activeFilter == FILTER_OFFLINE) {
                shelfEmptyTv.setText("当前没有离线缓存的剧集\n连上局域网会自动打包缓存新剧");
            } else {
                shelfEmptyTv.setText("还没有剧场集数，点右上角 + 或让 Lyra 亲笔开拍吧");
            }
            return;
        }
        shelfEmptyTv.setVisibility(View.GONE);

        if (storyStore.isSortOldestFirst()) {
            java.util.Collections.reverse(filtered);
        }

        // Hero Spotlight card for next unwatched ready episode (respects 顺看 / 最新 order)
        StoryStore.EpisodeData hero = null;
        if (activeFilter == FILTER_ALL || activeFilter == FILTER_UNWATCHED) {
            for (StoryStore.EpisodeData ep : filtered) {
                if (ep.isReady() && !storyStore.isWatched(ep.id)) {
                    hero = ep;
                    break;
                }
            }
        }

        List<StoryStore.EpisodeData> gridList = new ArrayList<>();
        if (hero != null) {
            heroSlot.setVisibility(View.VISIBLE);
            heroSlot.addView(buildHeroCard(hero));
            for (StoryStore.EpisodeData ep : filtered) {
                if (!ep.id.equals(hero.id)) gridList.add(ep);
            }
        } else {
            heroSlot.setVisibility(View.GONE);
            gridList.addAll(filtered);
        }

        if (gridList.isEmpty()) {
            gridSectionTitle.setVisibility(View.GONE);
            return;
        }
        gridSectionTitle.setVisibility(View.VISIBLE);
        String baseSecTitle = "all".equals(activeSection)
                ? (activeFilter == FILTER_STARRED ? "我的珍藏（永久保留本地）"
                        : (activeFilter == FILTER_UNWATCHED ? "待看队列" : "剧场书架"))
                : (StoryStore.sectionLabel(activeSection) + " · " + filtered.size() + " 集");
        gridSectionTitle.setText(baseSecTitle);

        int screenW = act.getResources().getDisplayMetrics().widthPixels;
        int gap = uiKit.dp(11);
        int cardW = (screenW - uiKit.dp(28) - gap) / 2;
        int cardH = Math.round(cardW * 1.54f);

        for (int i = 0; i < gridList.size(); i += 2) {
            LinearLayout row = new LinearLayout(act);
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
                View blank = new View(act);
                LinearLayout.LayoutParams rcp = new LinearLayout.LayoutParams(0, cardH, 1);
                rcp.leftMargin = gap / 2;
                row.addView(blank, rcp);
            }
            episodeGrid.addView(row, rlp);
        }
    }

    private View buildHeroCard(StoryStore.EpisodeData ep) {
        int heroH = uiKit.dp(198);
        FrameLayout card = new FrameLayout(act);
        card.setBackgroundColor(UiKit.SURFACE);
        uiKit.roundClip(card, UiKit.CARD_RADIUS);
        uiKit.pressable(card);

        ImageView bg = new ImageView(act);
        bg.setScaleType(ImageView.ScaleType.CENTER_CROP);
        bg.setBackgroundColor(0xFF171724);
        card.addView(bg, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH));
        bindCoverImage(ep, bg, 720);

        View scrimH = new View(act);
        scrimH.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xEC090910, 0xBF0d0d18, 0x330d0d18}));
        card.addView(scrimH, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        View scrimV = new View(act);
        scrimV.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x22090910, 0x00090910, 0xE8090910}));
        card.addView(scrimV, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        View border = new View(act);
        border.setBackground(glassBox(Color.TRANSPARENT, UiKit.HAIRLINE, UiKit.CARD_RADIUS));
        card.addView(border, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        LinearLayout content = new LinearLayout(act);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(uiKit.dp(16), uiKit.dp(14), uiKit.dp(16), uiKit.dp(14));

        LinearLayout topRow = new LinearLayout(act);
        topRow.setGravity(Gravity.CENTER_VERTICAL);
        boolean cached = storyStore.isBundleCached(ep.id);
        boolean dl = storyStore.isDownloading(ep.id);

        TextView upNext = uiKit.tv(ep.isLyraAuthored() ? "Lyra 亲笔 · 最新未看" : "最新未看", 10.5f, UiKit.ON_ACCENT);
        upNext.setTypeface(Typeface.DEFAULT_BOLD);
        upNext.setPadding(uiKit.dp(9), uiKit.dp(3), uiKit.dp(9), uiKit.dp(3));
        upNext.setBackground(uiKit.rounded(UiKit.ACCENT, 12));
        topRow.addView(upNext);

        topRow.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1));

        String stateTxt = dl ? "流式拉取中…" : (cached ? "离线秒开" : (ep.isRemoteHfOnly() ? "HF 云端拉取" : "点击播放"));
        TextView stPill = uiKit.tv(stateTxt, 10.5f, cached ? UiKit.OK_GREEN : (dl ? UiKit.WARN_AMBER : Color.WHITE));
        stPill.setPadding(uiKit.dp(8), uiKit.dp(3), uiKit.dp(8), uiKit.dp(3));
        stPill.setBackground(glassBox(0xAA10101a, UiKit.HAIRLINE, 12));
        topRow.addView(stPill);
        content.addView(topRow);

        content.addView(new View(act), new LinearLayout.LayoutParams(1, 0, 1));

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

        LinearLayout ctaRow = new LinearLayout(act);
        ctaRow.setGravity(Gravity.CENTER_VERTICAL);
        ctaRow.setPadding(0, uiKit.dp(10), 0, 0);

        TextView playBtn = uiKit.tv("进入剧场", 12.5f, UiKit.ON_ACCENT);
        uiKit.icon(playBtn, Icons.PLAY, UiKit.ON_ACCENT);
        playBtn.setTypeface(Typeface.DEFAULT_BOLD);
        playBtn.setPadding(uiKit.dp(14), uiKit.dp(7), uiKit.dp(14), uiKit.dp(7));
        playBtn.setBackground(uiKit.rounded(UiKit.ACCENT, 18));
        ctaRow.addView(playBtn);

        String infoTxt = "  " + ep.readyPanels + " 格 2×超分"
                + (ep.hasAudio ? " · 英文伴读" : "")
                + (ep.bundleBytes > 0 ? String.format(Locale.US, " · %.1fM", ep.bundleBytes / 1048576.0) : "");
        TextView meta = uiKit.tv(infoTxt, 11f, 0xFFc8c6dc);
        meta.setMaxLines(1);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        ctaRow.addView(meta);
        content.addView(ctaRow);

        card.addView(content, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, heroH));

        card.setOnClickListener(v -> {
            haptics.tick(v);
            StoryReaderActivity.open(act, ep.id);
        });
        card.setOnLongClickListener(v -> {
            haptics.tick(v);
            showEpisodeActionMenu(ep);
            return true;
        });
        return card;
    }

    private View buildEpisodeCard(StoryStore.EpisodeData ep, int cardW, int cardH) {
        FrameLayout card = new FrameLayout(act);
        card.setBackgroundColor(UiKit.SURFACE);
        uiKit.roundClip(card, UiKit.CARD_RADIUS);
        uiKit.pressable(card);

        ImageView cover = new ImageView(act);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        cover.setBackgroundColor(0xFF171724);
        card.addView(cover, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        if (!bindCoverImage(ep, cover, Math.max(360, cardW))) {
            TextView wait = uiKit.tv(ep.isActive() ? "拍摄中…" : ("error".equals(ep.status) ? "出错" : (ep.isRemoteHfOnly() ? "HF 云端待下" : "暂无封面")),
                    13.5f, UiKit.MUTED);
            wait.setGravity(Gravity.CENTER);
            card.addView(wait, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        View scrim = new View(act);
        scrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x00000000, 0x44090910, 0xCC090910, 0xF5090910}));
        card.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, (int) (cardH * 0.62f), Gravity.BOTTOM));

        boolean starred = storyStore.isStarred(ep.id);
        View border = new View(act);
        border.setBackground(glassBox(Color.TRANSPARENT, starred ? UiKit.ACCENT : UiKit.HAIRLINE, UiKit.CARD_RADIUS));
        card.addView(border, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout topBadges = new LinearLayout(act);
        topBadges.setOrientation(LinearLayout.HORIZONTAL);
        topBadges.setGravity(Gravity.CENTER_VERTICAL);
        topBadges.setPadding(uiKit.dp(8), uiKit.dp(8), uiKit.dp(8), 0);

        String leftTxt = ep.isLyraAuthored() ? "Lyra"
                : ("essay".equals(ep.kind) ? "沙龙" : "剧场");
        TextView kindBadge = uiKit.tv(leftTxt, 10f, ep.isLyraAuthored() ? UiKit.ACCENT : Color.WHITE);
        kindBadge.setTypeface(Typeface.DEFAULT_BOLD);
        kindBadge.setPadding(uiKit.dp(7), uiKit.dp(3), uiKit.dp(7), uiKit.dp(3));
        kindBadge.setBackground(glassBox(0xCC141422, UiKit.HAIRLINE, 10));
        topBadges.addView(kindBadge);

        topBadges.addView(new View(act), new LinearLayout.LayoutParams(0, 1, 1));

        boolean cached = storyStore.isBundleCached(ep.id);
        boolean watched = storyStore.isWatched(ep.id);
        boolean dl = storyStore.isDownloading(ep.id);
        if (ep.isActive()) {
            TextView st = uiKit.tv(ep.readyPanels + "/" + ep.panelCount, 10f, 0xFF111118);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(uiKit.rounded(UiKit.WARN_AMBER, 10));
            topBadges.addView(st);
        } else if (starred) {
            TextView st = uiKit.tv("珍藏", 10f, UiKit.ACCENT);
            uiKit.icon(st, Icons.STAR, UiKit.ACCENT).set(UiKit.ACCENT, true);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(7), uiKit.dp(3), uiKit.dp(7), uiKit.dp(3));
            st.setBackground(glassBox(0xCC141422, UiKit.HAIRLINE, 10));
            topBadges.addView(st);
        } else if (dl) {
            TextView st = uiKit.tv("缓存中", 9.5f, UiKit.WARN_AMBER);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(glassBox(0xCC12121c, UiKit.HAIRLINE, 10));
            topBadges.addView(st);
        } else if (!watched && ep.isReady()) {
            TextView st = uiKit.tv(cached ? "● 未看" : "未看", 9.5f, UiKit.ON_ACCENT);
            st.setTypeface(Typeface.DEFAULT_BOLD);
            st.setPadding(uiKit.dp(7), uiKit.dp(2), uiKit.dp(7), uiKit.dp(2));
            st.setBackground(uiKit.rounded(UiKit.ACCENT, 10));
            topBadges.addView(st);
        } else if (watched) {
            TextView st = uiKit.tv("已看", 9.5f, 0xFFa8a8be);
            st.setPadding(uiKit.dp(6), uiKit.dp(2), uiKit.dp(6), uiKit.dp(2));
            st.setBackground(glassBox(0xB012121c, UiKit.HAIRLINE, 10));
            topBadges.addView(st);
        }
        card.addView(topBadges, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        LinearLayout info = new LinearLayout(act);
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
            sub = !TextUtils.isEmpty(ep.error) ? ep.error : "生成失败";
        } else {
            long bsz = storyStore.getBundleBytes(ep.id);
            int pCnt = ep.readyPanels > 0 ? ep.readyPanels : ep.panelCount;
            sub = pCnt + "格"
                    + (ep.hasAudio ? " · 伴读" : "")
                    + (cached ? String.format(Locale.US, " · 离线 %.1fM", bsz / 1048576.0)
                            : (ep.isRemoteHfOnly() ? " · HF 云端" : ""));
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
            haptics.tick(v);
            StoryReaderActivity.open(act, ep.id);
        });
        card.setOnLongClickListener(v -> {
            haptics.tick(v);
            showEpisodeActionMenu(ep);
            return true;
        });
        return card;
    }

    private boolean bindCoverImage(StoryStore.EpisodeData ep, ImageView iv, int targetW) {
        File localCover = new File(storyStore.bundleDirFor(ep.id), "panel_01.webp");
        final boolean[] immediate = {true}; // memory-cache hits call back synchronously: no fade
        StoryStore.BitmapCallback show = bmp -> {
            if (act.isDestroyed() || bmp == null) return;
            iv.setImageBitmap(bmp);
            if (!immediate[0]) {
                iv.setImageAlpha(0);
                ObjectAnimator.ofInt(iv, "imageAlpha", 0, 255).setDuration(240).start();
            }
        };
        if (localCover.isFile()) {
            storyStore.loadLocalBitmapAsync(localCover, targetW, show);
        } else if (!TextUtils.isEmpty(ep.coverUrl)) {
            storyStore.loadRemoteImageAsync(ep.coverUrl, targetW, show);
        } else {
            return false;
        }
        immediate[0] = false;
        return true;
    }

    private void onClearCacheClicked() {
        StoryStore.CacheStats cs = storyStore.inspectCacheStats();
        if (cs.clearableWatchedCount > 0) {
            StoryStore.ClearResult r = storyStore.clearWatchedNonStarred();
            haptics.confirmDone();
            String starNote = r.protectedStarCount > 0 ? (" · 已保护 " + r.protectedStarCount + " 集珍藏") : "";
            Toast.makeText(act, String.format(Locale.US, "已清理 %d 集已看缓存 (释放 %.1f MB)%s",
                    r.clearedCount, r.freedBytes / 1048576.0, starNote), Toast.LENGTH_LONG).show();
            return;
        }
        if (cs.clearableUnstarredCount == 0) {
            Toast.makeText(act, cs.protectedStarCount > 0
                    ? ("暂无可清理的非收藏缓存（" + cs.protectedStarCount + " 集珍藏已受保护）")
                    : "手机本地暂无待清理缓存", Toast.LENGTH_SHORT).show();
            return;
        }
        String msg = String.format(Locale.US,
                "当前暂无已看非收藏缓存；是否清理其余 %d 集未看缓存（共 %.1f MB）？%s",
                cs.clearableUnstarredCount, cs.clearableUnstarredBytes / 1048576.0,
                cs.protectedStarCount > 0 ? ("\n\n已收藏的 " + cs.protectedStarCount + " 集珍藏剧集将继续永久保留在本地。") : "");
        new AlertDialog.Builder(act)
                .setTitle("清理非收藏剧场缓存")
                .setMessage(msg)
                .setPositiveButton("清理非收藏", (dlg, w) -> {
                    storyStore.clearAllNonStarred();
                    haptics.confirmDone();
                    Toast.makeText(act, "已清理非收藏缓存", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showEpisodeActionMenu(StoryStore.EpisodeData ep) {
        boolean cached = storyStore.isBundleCached(ep.id);
        boolean starred = storyStore.isStarred(ep.id);
        ActionSheet menu = new ActionSheet(act, uiKit, ep.title, null);

        menu.add(Icons.STAR, starred ? "取消珍藏（允许参与缓存清理）" : "收藏珍藏（永久保留本地缓存）", () -> {
            haptics.markSwitch(null, !starred);
            storyStore.toggleStar(ep, !starred);
            Toast.makeText(act, !starred ? "已收藏珍藏 · 本地缓存将永久保留" : "已取消收藏", Toast.LENGTH_SHORT).show();
        });

        if (cached && !starred) {
            long sz = storyStore.getBundleBytes(ep.id);
            menu.add(Icons.TRASH, String.format(Locale.US, "清理本集本地缓存 (%.1f MB)", sz / 1048576.0), () -> {
                storyStore.clearSingleNonStarred(ep.id);
                haptics.confirmDone();
                Toast.makeText(act, "已清理本集手机缓存", Toast.LENGTH_SHORT).show();
            });
        } else if (!cached && !ep.isActive() && !TextUtils.isEmpty(ep.bundleUrl)) {
            String dlLbl = ep.isRemoteHfOnly() ? "从 HF 流式下载本集（仅下音图）" : "立即下载离线 Bundle";
            menu.add(Icons.DOWNLOAD, dlLbl, () -> {
                storyStore.forceDownloadBundle(ep.id, ep.bundleUrl, null);
                Toast.makeText(act, "已加入后台离线下载队列", Toast.LENGTH_SHORT).show();
            });
        }

        if (storyStore.isWatched(ep.id)) {
            menu.add(Icons.REFRESH, "标为未看", () -> storyStore.markUnwatched(ep.id));
        }

        if (storyStore.getActiveSource() == StoryStore.ACTIVE_SOURCE_LAN) {
            menu.addDestructive(Icons.TRASH, "从服务器彻底删除", () -> storyStore.deleteEpisodeAsync(ep.id,
                    () -> Toast.makeText(act, "已删除剧集", Toast.LENGTH_SHORT).show(),
                    (x, err) -> Toast.makeText(act, "删除失败: " + err, Toast.LENGTH_SHORT).show()));
        }
        menu.show();
    }
}
