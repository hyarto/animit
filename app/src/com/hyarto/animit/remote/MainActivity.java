package com.hyarto.animit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.AbsListView;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Top-level Activity coordinator for Animit Remote.
 * Long-lived background singletons (FeedStore, SyncManager, HqFetcher, LocalSrEngine, AutoSaveManager)
 * live in AnimitApp and stay alive under BackgroundWorkService's persistent notification.
 */
public class MainActivity extends Activity implements AnimitApp.UiListener {
    private static final int REQ_POST_NOTIFICATIONS = 101;
    private static final int REQ_PICK_SR_IMAGES = 202;
    private static final int REQ_IMPORT_SR_MODELS = 203;

    static final int TAB_FEED = 0, TAB_MARKED = 1, TAB_THEATER = 2, TAB_LAB = 3, TAB_SETTINGS = 4;
    private static final String STATE_TAB = "tab";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decodePool = Executors.newFixedThreadPool(4);

    private AnimitApp app;
    private AppPrefs prefs;
    private FeedStore store;
    private SyncManager sync;
    private HqFetcher hqFetcher;
    private AutoSaveManager autoSave;
    private Haptics haptics;
    private UiKit uiKit;
    private ViewerController viewer;
    private SettingsPage settingsPage;
    private FilterSheetController filterSheet;
    private FeedAdapter adapter;

    private List<FeedItem> displayItems = new ArrayList<>();
    private List<JustifiedRowLayout.RowSpec> displayRows = new ArrayList<>();
    private final HashSet<String> displayedIds = new HashSet<>();

    private boolean onlyMarked = false;
    private boolean onlyKeepers = false;
    private FeedFilter activeFilter = FeedFilter.NONE;
    private boolean shuffled = false;
    private long shuffleSeed = System.currentTimeMillis();
    private int cols = 2;

    private boolean lastKeeperChipOn = false, lastFilterOn = false, chipStyleInit = false;

    private int tab = TAB_FEED;
    private boolean started = false;
    private BottomNav nav;
    private FrameLayout pageHost;
    private View feedPage;
    private TheaterPage theaterPage;
    private SrLabPage labPage;
    // Feed and 收藏 share one list; each keeps its own scroll position.
    private final int[] savedPos = new int[2], savedTop = new int[2];
    // The unseen feed is kept while 收藏 is open; rebuilding it would drop everything just viewed.
    private List<FeedItem> stashedFeed;
    private String stashKey;
    private volatile int scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private boolean pendingDataRefresh = false;

    private FrameLayout feedWrap;
    private ListView list;
    private TextView statusTv, titleTv, filterChip, clearFilterChip, keeperChip, orderChip, layoutBtn;
    private TextView clearSeenChip, exportMarkedChip, retrySaveChip, emptyHint;
    private PulseDot statusDot;
    private ScaleGestureDetector pinch;
    private float pinchAcc = 1f;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        app = (AnimitApp) getApplication();
        prefs = app.prefs;
        store = app.store;
        sync = app.sync;
        hqFetcher = app.hqFetcher;
        autoSave = app.autoSave;

        cols = prefs.getCols();
        shuffled = prefs.isShuffled();
        onlyKeepers = prefs.isOnlyKeepers();
        activeFilter = prefs.getFeedFilter();

        haptics = new Haptics(this);
        haptics.setLevel(prefs.getHapticLevel());
        uiKit = new UiKit(this, haptics);

        getWindow().setStatusBarColor(UiKit.BG);
        getWindow().setNavigationBarColor(UiKit.SURFACE);

        pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                pinchAcc *= d.getScaleFactor();
                if (pinchAcc > 1.25f) { setCols(cols - 1); pinchAcc = 1f; }
                else if (pinchAcc < 0.8f) { setCols(cols + 1); pinchAcc = 1f; }
                return true;
            }
        });

        buildUi();
        app.setUiListener(this);
        app.setActiveViewerProvider(() -> viewer != null ? viewer.getActiveItemId() : null);
        rebuildDisplay();
        updateStatusLine();
        if (savedInstanceState != null) selectTab(savedInstanceState.getInt(STATE_TAB, TAB_FEED));
        requestNotificationPermissionIfNeeded();
        BackgroundWorkService.syncState(this);
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_POST_NOTIFICATIONS);
        }
    }

    private void launchModelImporter() {
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(intent, "选择 SR 模型包 (.zip) 或 .bin 文件"), REQ_IMPORT_SR_MODELS);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null) return;
        ArrayList<Uri> picked = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                Uri u = clip.getItemAt(i).getUri();
                if (u != null) picked.add(u);
            }
        } else if (data.getData() != null) {
            picked.add(data.getData());
        }
        if (picked.isEmpty()) return;

        if (requestCode == REQ_PICK_SR_IMAGES) {
            if (labPage != null) labPage.onImagesPicked(picked);
        } else if (requestCode == REQ_IMPORT_SR_MODELS) {
            Toast.makeText(this, "正在后台导入本地 SR 模型…", Toast.LENGTH_SHORT).show();
            app.localSr.importFromUrisAsync(picked, (ok, msg) -> {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                if (settingsPage != null) settingsPage.refresh();
                if (labPage != null) labPage.refresh();
                updateStatusLine();
            });
        }
    }

    @Override protected void onStart() {
        super.onStart();
        started = true;
        Page p = currentPage();
        if (p != null) p.setShown(true);
    }

    @Override protected void onStop() {
        super.onStop();
        started = false;
        Page p = currentPage();
        if (p != null) p.setShown(false);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, tab);
    }

    @Override protected void onResume() {
        super.onResume();
        app.setUiListener(this);
        BackgroundWorkService.syncState(this);
        updateChipLabels();
        updateStatusLine();
    }

    @Override protected void onPause() {
        super.onPause();
        store.flushSeen();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        app.setUiListener(null);
        app.setActiveViewerProvider(null);
        if (viewer != null) viewer.shutdown();
        if (theaterPage != null) theaterPage.destroy();
        if (labPage != null) labPage.destroy();
        if (settingsPage != null) settingsPage.destroy();
        decodePool.shutdownNow();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ui.post(this::rebuildRowsAndNotify);
        if (theaterPage != null) theaterPage.onConfigChanged();
    }

    @Override public void onBackPressed() {
        if (viewer != null && viewer.isVisible()) {
            viewer.close(false);
            return;
        }
        if (filterSheet != null && filterSheet.isVisible()) {
            filterSheet.close();
            return;
        }
        if (tab != TAB_FEED) {
            selectTab(TAB_FEED);
            return;
        }
        super.onBackPressed();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewer != null && viewer.isVisible()) {
            if (viewer.handleDispatchTouch(ev)) return true;
        } else if (tab <= TAB_MARKED && (filterSheet == null || !filterSheet.isVisible())) {
            pinch.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    // --------------------------------------------------------- UI Construction
    private void buildUi() {
        Drawable placeholder = uiKit.rounded(UiKit.SURFACE, 0);
        FrameLayout rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(UiKit.BG);

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);
        LinearLayout feedColumn = new LinearLayout(this);
        feedColumn.setOrientation(LinearLayout.VERTICAL);
        feedColumn.addView(buildHeader());
        feedPage = feedColumn;

        FrameLayout bodyStack = new FrameLayout(this);

        feedWrap = new FrameLayout(this);
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(android.R.color.transparent);
        list.setLayoutAnimation(uiKit.staggerIn()); // first layout only

        adapter = new FeedAdapter(this, uiKit, store, decodePool, ui, new FeedAdapter.Callbacks() {
            @Override public void onItemClick(FeedItem item, View cellView) {
                viewer.open(item, cellView);
            }

            @Override public void onItemLongClick(FeedItem item, View cellView) {
                toggleMark(item, cellView);
            }
        });
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {
                scrollState = state;
                adapter.setScrollState(state);
                if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                    store.flushSeenAsync();
                    if (pendingDataRefresh) {
                        pendingDataRefresh = false;
                        applyDataUpdate();
                    } else {
                        updateChipLabels();
                        updateStatusLine();
                    }
                    adapter.prefetchNextRows(view.getLastVisiblePosition());
                }
            }

            @Override public void onScroll(AbsListView view, int firstVisible, int visibleCount, int totalCount) {
                if (onlyMarked || tab != TAB_FEED || !started || visibleCount <= 0 || displayRows.isEmpty()) return;
                int lastRow = Math.min(displayRows.size() - 1, firstVisible + visibleCount - 1);
                for (int r = Math.max(0, firstVisible); r <= lastRow; r++) {
                    JustifiedRowLayout.RowSpec spec = displayRows.get(r);
                    for (int c = 0; c < spec.count; c++) {
                        int idx = spec.startIdx + c;
                        if (idx >= 0 && idx < displayItems.size()) {
                            store.markSeen(displayItems.get(idx));
                        }
                    }
                }
            }
        });
        feedWrap.addView(list, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyHint = uiKit.tv("No synced WebP images yet.\nConnect to LAN Wi-Fi or tap refresh to sync from Box .16.",
                13.5f, UiKit.MUTED);
        emptyHint.setGravity(Gravity.CENTER);
        emptyHint.setPadding(uiKit.dp(28), uiKit.dp(28), uiKit.dp(28), uiKit.dp(28));
        feedWrap.addView(emptyHint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        bodyStack.addView(feedWrap, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));


        feedColumn.addView(bodyStack, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        pageHost = new FrameLayout(this);
        pageHost.addView(feedColumn, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        main.addView(pageHost, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));

        View hairline = new View(this);
        hairline.setBackgroundColor(UiKit.HAIRLINE);
        main.addView(hairline, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(1)));
        nav = new BottomNav(this, uiKit, haptics, this::selectTab);
        nav.add(Icons.FEED, "图流");
        nav.add(Icons.HEART, "收藏");
        nav.add(Icons.THEATER, "沙龙");
        nav.add(Icons.SPARK, "实验室");
        nav.add(Icons.SLIDERS, "设置");
        nav.select(TAB_FEED);
        main.addView(nav);
        // Keep the keyboard from pushing the navigation bar up over form fields.
        rootFrame.getViewTreeObserver().addOnGlobalLayoutListener(() -> {
            if (Build.VERSION.SDK_INT < 30 || rootFrame.getRootWindowInsets() == null) return;
            boolean ime = rootFrame.getRootWindowInsets().isVisible(WindowInsets.Type.ime());
            int want = ime ? View.GONE : View.VISIBLE;
            if (nav.getVisibility() != want) {
                nav.setVisibility(want);
                hairline.setVisibility(want);
            }
        });
        rootFrame.setFocusableInTouchMode(true); // no auto-focused text field on tab switch
        rootFrame.addView(main, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        viewer = new ViewerController(this, uiKit, store, sync, hqFetcher, haptics, ui, placeholder,
                new ViewerController.Host() {
                    @Override public List<FeedItem> getDisplayItems() { return displayItems; }
                    @Override public int getLastTileW() { return adapter.getLastTileW(); }
                    @Override public View findVisibleCellFor(String itemId) {
                        return FeedAdapter.findVisibleCellFor(list, itemId);
                    }
                    @Override public void onToggleMark(FeedItem item) { toggleMark(item, null); }
                    @Override public void onSaveItem(FeedItem item) {
                        autoSave.saveSingleAsync(item, kind ->
                                Toast.makeText(MainActivity.this,
                                        kind != null ? ("Saved " + kind + " to Pictures/AnimitRemote") : "Save failed",
                                        Toast.LENGTH_SHORT).show()
                        );
                    }
                });
        rootFrame.addView(viewer.buildView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));


        filterSheet = new FilterSheetController(this, uiKit, new FilterSheetController.Host() {
            @Override public FeedFilter getCurrentFilter() { return activeFilter; }
            @Override public int countMatches(FeedFilter candidate) {
                return store.countFeedMatches(onlyMarked, onlyKeepers, candidate);
            }
            @Override public void onApplyFilter(FeedFilter filter) {
                activeFilter = filter != null ? filter : FeedFilter.NONE;
                prefs.setFeedFilter(activeFilter);
                rebuildDisplay();
                list.setSelection(0);
                animateListSwap();
                updateStatusLine();
            }
        });
        rootFrame.addView(filterSheet.buildView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(rootFrame);
    }

    private LinearLayout buildHeader() {
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(uiKit.dp(14), uiKit.dp(14), uiKit.dp(14), uiKit.dp(8));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = titleTv = uiKit.title("Animit Remote");
        topRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        View syncBtn = uiKit.iconButton(Icons.REFRESH, "同步", () -> {
            sync.syncNow(true);
            if (app.storyStore != null) app.storyStore.refreshEpisodes();
        });
        topRow.addView(syncBtn);
        header.addView(topRow);

        LinearLayout stRow = new LinearLayout(this);
        stRow.setGravity(Gravity.CENTER_VERTICAL);
        stRow.setPadding(0, uiKit.dp(4), 0, uiKit.dp(8));
        statusDot = new PulseDot(this);
        LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(uiKit.dp(10), uiKit.dp(10));
        dpLp.rightMargin = uiKit.dp(7);
        stRow.addView(statusDot, dpLp);
        statusTv = uiKit.tv("Starting…", 11.5f, UiKit.MUTED);
        stRow.addView(statusTv);
        header.addView(stRow);

        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        uiKit.fadeEdges(hsv);
        LinearLayout chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        chips.setLayoutTransition(new android.animation.LayoutTransition()); // chips glide in/out

        filterChip = uiKit.pill("筛选", UiKit.SURFACE2, UiKit.TEXT, () -> {
            if (filterSheet != null) filterSheet.open();
        });
        clearFilterChip = uiKit.pill("清筛选", UiKit.SURFACE2, UiKit.TEXT, () -> {
            activeFilter = FeedFilter.NONE;
            prefs.setFeedFilter(activeFilter);
            rebuildDisplay();
            list.setSelection(0);
            animateListSwap();
            updateStatusLine();
        });
        keeperChip = uiKit.pill("精选", UiKit.SURFACE2, UiKit.TEXT, () -> {
            onlyKeepers = !onlyKeepers;
            prefs.setOnlyKeepers(onlyKeepers);
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
        });
        orderChip = uiKit.pill(shuffled ? "Shuffle" : "Oldest", UiKit.SURFACE2, UiKit.TEXT, () -> {
            shuffled = !shuffled;
            if (shuffled) shuffleSeed = System.currentTimeMillis();
            prefs.setShuffled(shuffled);
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
        });
        layoutBtn = uiKit.pill("x" + cols, UiKit.SURFACE2, UiKit.TEXT, () -> setCols(cols == 3 ? 1 : cols + 1));
        clearSeenChip = uiKit.pill("清已看", UiKit.SURFACE2, UiKit.TEXT, () -> {
            store.flushSeenAsync();
            rebuildDisplay();
            list.setSelection(0);
            animateListSwap();
            updateStatusLine();
        });
        exportMarkedChip = uiKit.pill("导出高清", UiKit.SURFACE2, UiKit.TEXT, () -> autoSave.startBatchExportMarked());
        retrySaveChip = uiKit.pill("重试存图", UiKit.SURFACE2, UiKit.WARN_AMBER, this::retryFailedAutoSaves);

        uiKit.icon(filterChip, Icons.SEARCH, UiKit.MUTED);
        uiKit.icon(clearFilterChip, Icons.CLOSE, UiKit.ACCENT);
        uiKit.icon(keeperChip, Icons.STAR, UiKit.MUTED);
        uiKit.icon(orderChip, Icons.SORT, UiKit.MUTED);
        uiKit.icon(clearSeenChip, Icons.CHECK, UiKit.MUTED);
        uiKit.icon(exportMarkedChip, Icons.DOWNLOAD, UiKit.MUTED);
        uiKit.icon(retrySaveChip, Icons.REFRESH, UiKit.WARN_AMBER);
        uiKit.addChip(chips, filterChip);
        uiKit.addChip(chips, clearFilterChip);
        uiKit.addChip(chips, keeperChip);
        uiKit.addChip(chips, orderChip);
        uiKit.addChip(chips, layoutBtn);
        uiKit.addChip(chips, clearSeenChip);
        uiKit.addChip(chips, exportMarkedChip);
        uiKit.addChip(chips, retrySaveChip);
        hsv.addView(chips);
        header.addView(hsv);
        return header;
    }

    // --------------------------------------------------------- Tabs
    private Page currentPage() {
        if (tab == TAB_THEATER) return theaterPage;
        if (tab == TAB_LAB) return labPage;
        return tab == TAB_SETTINGS ? settingsPage : null;
    }

    private Page pageFor(int t) {
        if (t == TAB_THEATER) {
            if (theaterPage == null) theaterPage = new TheaterPage(this, uiKit, haptics);
            return theaterPage;
        }
        if (t == TAB_LAB) {
            if (labPage == null) labPage = new SrLabPage(this, uiKit, haptics, new SrTabController.Host() {
                @Override public void onPickImagesRequested() { launchSrImagePicker(); }
                @Override public void onImportModelsRequested() { launchModelImporter(); }
            });
            return labPage;
        }
        if (t == TAB_SETTINGS) {
            if (settingsPage == null) settingsPage = new SettingsPage(this, uiKit, haptics, decodePool,
                    new SettingsPage.Host() {
                        @Override public void onDataChanged() {
                            stashedFeed = null;
                            rebuildDisplay();
                            updateStatusLine();
                        }
                        @Override public void onStatusRefreshNeeded() {
                            updateChipLabels();
                            updateStatusLine();
                        }
                        @Override public void onRetryFailedAutoSaves() { retryFailedAutoSaves(); }
                        @Override public void onImportModelsRequested() { launchModelImporter(); }
                    });
            return settingsPage;
        }
        return null;
    }

    private void selectTab(int t) {
        if (t == tab) {
            if (t <= TAB_MARKED) list.smoothScrollToPosition(0); // re-tap: back to top
            return;
        }
        Page old = currentPage();
        View oldView = old != null ? old.view() : feedPage;
        if (old != null) old.setShown(false);
        if (tab <= TAB_MARKED) {
            savedPos[tab] = list.getFirstVisiblePosition();
            View first = list.getChildAt(0);
            savedTop[tab] = first != null ? first.getTop() : 0;
            if (tab == TAB_FEED) {
                stashedFeed = displayItems;
                stashKey = feedKey();
            }
            store.flushSeenAsync();
        }
        View focus = getCurrentFocus();
        if (focus != null) {
            InputMethodManager imm = (InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
            focus.clearFocus();
        }

        tab = t;
        nav.select(t);
        Page page = pageFor(t);
        View view = feedPage;
        if (page != null) {
            view = page.view();
            if (view.getParent() == null) {
                pageHost.addView(view, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
        }
        if (view != oldView) oldView.setVisibility(View.GONE);
        view.setVisibility(View.VISIBLE);
        if (page != null) {
            page.setShown(started);
        } else {
            boolean wantMarked = t == TAB_MARKED;
            if (!wantMarked && stashedFeed != null && !stashedFeed.isEmpty() && feedKey().equals(stashKey)) {
                onlyMarked = false;
                showItems(stashedFeed);
                applyDataUpdate(); // append whatever arrived meanwhile
            } else if (wantMarked || onlyMarked) {
                onlyMarked = wantMarked;
                rebuildDisplay();
            }
            list.setSelectionFromTop(savedPos[t], savedTop[t]);
            updateStatusLine();
        }
        uiKit.fadeUp(view);
    }

    private void launchSrImagePicker() {
        try {
            Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
            intent.setType("image/*");
            intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            startActivityForResult(Intent.createChooser(intent, "选择要 2× 超分的图片"), REQ_PICK_SR_IMAGES);
        } catch (Exception e) {
            Toast.makeText(this, "无法打开图片选择器", Toast.LENGTH_SHORT).show();
        }
    }

    // --------------------------------------------------------- Feed State & Actions
    private void toggleMark(FeedItem it, View burstAnchor) {
        boolean next = !it.marked;
        if (haptics != null) {
            haptics.markSwitch(burstAnchor != null ? burstAnchor : viewer.getLikeView(), next);
        }
        store.setMarkedLocal(it.id, next, true);
        sync.pushMarkAsync(it.id, next);
        if (next) {
            if (autoSave.isAutoSaveOnMark() && !store.isExported(it.id)) {
                store.enqueueAutoSave(it.id, false);
                autoSave.triggerQueue(false);
            }
        } else {
            store.removeFromAutoSaveQueue(it.id);
            store.clearAutoSaveFailed(it.id);
        }
        updateChipLabels();
        viewer.onMarkChanged(it.id, next);
        if (onlyMarked && !next) rebuildDisplay();
        else adapter.notifyDataSetChanged();
        if (next) popBadgeAfterRebind(it.id);
    }

    private void popBadgeAfterRebind(String id) {
        list.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                list.getViewTreeObserver().removeOnPreDrawListener(this);
                FeedAdapter.popBadge(FeedAdapter.findVisibleCellFor(list, id));
                return true;
            }
        });
    }

    private void retryFailedAutoSaves() {
        int n = store.retryAllAutoSaveFailed();
        updateChipLabels();
        if (settingsPage != null) settingsPage.refresh();
        if (n > 0) autoSave.triggerQueue(true);
    }

    private void setCols(int c) {
        c = Math.max(1, Math.min(3, c));
        if (c == cols) return;
        cols = c;
        prefs.setCols(cols);
        updateChipLabels();
        rebuildRowsAndNotify();
        animateListSwap();
    }

    private void rebuildRowsAndNotify() {
        int screenW = getResources().getDisplayMetrics().widthPixels;
        displayRows = JustifiedRowLayout.buildRows(displayItems, cols, screenW, uiKit);
        if (adapter != null) adapter.setData(displayItems, displayRows);
    }

    private void animateListSwap() {
        if (list == null) return;
        list.animate().cancel();
        list.setAlpha(0f);
        list.setTranslationY(uiKit.dp(14));
        list.animate().alpha(1f).translationY(0f).setDuration(220).setInterpolator(UiKit.EASE_OUT).start();
    }

    private String feedKey() {
        return onlyKeepers + "/" + activeFilter.describeShort() + "/" + shuffled + "/" + shuffleSeed;
    }

    private void rebuildDisplay() {
        showItems(store.listFeed(onlyMarked, onlyKeepers, activeFilter, shuffled, shuffleSeed));
    }

    private void showItems(List<FeedItem> items) {
        displayItems = items;
        displayedIds.clear();
        for (FeedItem it : displayItems) displayedIds.add(it.id);
        if (displayItems.isEmpty() && emptyHint.getVisibility() != View.VISIBLE) uiKit.fadeUp(emptyHint);
        emptyHint.setVisibility(displayItems.isEmpty() ? View.VISIBLE : View.GONE);
        if (displayItems.isEmpty()) {
            if (activeFilter.isActive()) {
                emptyHint.setText("当前筛选条件（" + activeFilter.describeShort() + "）下暂无匹配图片\n可点击上方「清筛选」或调整筛选条件。");
            } else if (onlyMarked) {
                emptyHint.setText("No marked favorites yet.\nLong-press any image or press Mark in the viewer.");
            } else if (onlyKeepers) {
                emptyHint.setText("暂无未看精选图（精选已开启）\n可关闭「精选」查看全部，或等待新图打分。");
            } else if (store.seenCount() > 0) {
                emptyHint.setText("All synced images viewed!\nWaiting for new images from Box .16… (or Reset Seen in 设置)");
            } else {
                emptyHint.setText("No synced WebP images yet.\nConnect to LAN Wi-Fi (" + sync.getServerUrl() + ") or tap refresh.");
            }
        }
        updateChipLabels();
        rebuildRowsAndNotify();
    }

    private void updateChipLabels() {
        if (app.storyStore != null) {
            nav.setBadge(TAB_THEATER, app.storyStore.getUnwatchedReadyCount());
        }
        nav.setBadge(TAB_LAB, app.localSr != null ? app.localSr.getPendingCount() : 0);
        titleTv.setText(onlyMarked ? "收藏 · " + store.markedCount() : "Animit Remote");
        boolean filtOn = activeFilter != null && activeFilter.isActive();
        if (filterChip != null) {
            filterChip.setText(filtOn ? activeFilter.describeShort() : "筛选");
            if (!chipStyleInit || lastFilterOn != filtOn) {
                uiKit.chipState(filterChip, filtOn);
                lastFilterOn = filtOn;
            }
        }
        if (clearFilterChip != null) clearFilterChip.setVisibility(filtOn ? View.VISIBLE : View.GONE);
        if (keeperChip != null) {
            keeperChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
            keeperChip.setText(onlyKeepers ? "仅精选" : "精选");
            if (!chipStyleInit || lastKeeperChipOn != onlyKeepers) {
                uiKit.chipState(keeperChip, onlyKeepers);
                uiKit.icon(keeperChip, Icons.STAR, onlyKeepers ? UiKit.ACCENT : UiKit.MUTED).set(
                        onlyKeepers ? UiKit.ACCENT : UiKit.MUTED, onlyKeepers);
                lastKeeperChipOn = onlyKeepers;
            }
        }
        chipStyleInit = true;
        orderChip.setText(shuffled ? "Shuffle" : "Oldest");
        layoutBtn.setText("x" + cols);
        if (clearSeenChip != null) clearSeenChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
        if (exportMarkedChip != null) {
            exportMarkedChip.setVisibility(onlyMarked ? View.VISIBLE : View.GONE);
            exportMarkedChip.setText(autoSave.isBatchExporting() ? "导出中…" : "导出高清");
        }
        if (retrySaveChip != null) {
            int fc = store.autoSaveFailedCount();
            retrySaveChip.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
            if (fc > 0) retrySaveChip.setText("重试存图 (" + fc + ")");
        }
    }

    private void updateStatusLine() {
        int n = store.localCount();
        long mb = store.localBytes() / (1024L * 1024L);
        int failCnt = store.autoSaveFailedCount();
        String localProg = app.localSr != null ? app.localSr.getActiveProgress() : null;
        String msg;
        if (app.batchExportMsg != null) msg = app.batchExportMsg;
        else if (app.syncMsg != null) msg = app.syncMsg;
        else if (app.autoSaveMsg != null) msg = app.autoSaveMsg;
        else if (localProg != null) msg = localProg;
        else if (app.autoSaveDoneMsg != null) msg = app.autoSaveDoneMsg;
        else if (app.remoteOnline) {
            msg = "LAN OK · " + n + " imgs · " + mb + " MB / " + (FeedStore.MAX_CACHE_BYTES >> 30) + " GB"
                    + (failCnt > 0 ? (" · 存图待重试 " + failCnt)
                    : (app.bgKeepAlive ? " · 后台保活" : (app.remoteTaskName.isEmpty() ? "" : " · " + app.remoteTaskName)));
        } else {
            msg = "Offline · " + n + " cached · " + mb + " MB" + (failCnt > 0 ? (" · 存图待重试 " + failCnt) : "");
        }
        statusTv.setText(msg);
        if (app.remoteSyncing || app.autoSaveMsg != null || app.batchExportMsg != null || localProg != null) {
            statusDot.set(UiKit.WARN_AMBER, true, 850);
        } else if (failCnt > 0) {
            statusDot.set(UiKit.WARN_ORANGE, true, 1600);
        } else if (app.remoteOnline) {
            statusDot.set(UiKit.OK_GREEN, false, 2200);
        } else {
            statusDot.set(UiKit.ERR_RED, false, 1600);
        }
        if (settingsPage != null) settingsPage.refresh();
    }

    // --------------------------------------------------------- AnimitApp.UiListener
    @Override public void onStateChanged() {
        updateChipLabels();
        updateStatusLine();
    }

    @Override public void onDataUpdated() {
        if (scrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
            pendingDataRefresh = true;
            return;
        }
        applyDataUpdate();
    }

    @Override public void onBatchToast(boolean exporting, String toastMsg) {
        if (!exporting && haptics != null) haptics.confirmDone();
        if (toastMsg != null) {
            Toast.makeText(this, toastMsg, exporting ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
        }
    }

    private void applyDataUpdate() {
        if (onlyMarked || displayItems.isEmpty()) {
            rebuildDisplay();
            updateStatusLine();
            return;
        }
        final HashSet<String> snapDisplayed = new HashSet<>(displayedIds);
        final boolean keepFilter = onlyKeepers;
        final FeedFilter snapFilter = activeFilter;
        decodePool.execute(() -> {
            final List<FeedItem> incoming = store.listNewUnseenTail(snapDisplayed, keepFilter, snapFilter);
            ui.post(() -> {
                if (onlyMarked || keepFilter != onlyKeepers || snapFilter != activeFilter) return;
                if (!incoming.isEmpty()) {
                    if (scrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                        pendingDataRefresh = true;
                        return;
                    }
                    boolean addedAny = false;
                    for (FeedItem it : incoming) {
                        if (displayedIds.add(it.id)) {
                            displayItems.add(it);
                            addedAny = true;
                        }
                    }
                    if (addedAny) {
                        emptyHint.setVisibility(View.GONE);
                        rebuildRowsAndNotify();
                    }
                }
                updateChipLabels();
                updateStatusLine();
            });
        });
    }
}
