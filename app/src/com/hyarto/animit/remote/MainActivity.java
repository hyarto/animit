package com.hyarto.animit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Shader;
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
    private SettingsDrawerController settings;
    private FilterSheetController filterSheet;
    private SrTabController srTab;
    private StoryTabController storyTab;
    private FeedAdapter adapter;

    private List<FeedItem> displayItems = new ArrayList<>();
    private List<JustifiedRowLayout.RowSpec> displayRows = new ArrayList<>();
    private final HashSet<String> displayedIds = new HashSet<>();

    private boolean onlyMarked = false;
    private boolean srTabMode = false;
    private boolean storyTabMode = false;
    private boolean onlyKeepers = false;
    private FeedFilter activeFilter = FeedFilter.NONE;
    private boolean shuffled = false;
    private long shuffleSeed = System.currentTimeMillis();
    private int cols = 2;

    private boolean lastModeChipMarked = false, lastKeeperChipOn = false, lastSrTabOn = false, lastStoryTabOn = false, lastFilterOn = false, chipStyleInit = false;
    private volatile int scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private boolean pendingDataRefresh = false;

    private FrameLayout feedWrap;
    private ListView list;
    private TextView statusTv, modeChip, storyTabChip, srTabChip, filterChip, clearFilterChip, keeperChip, orderChip, layoutBtn;
    private TextView clearSeenChip, exportMarkedChip, retrySaveChip, emptyHint;
    private PulseDot statusDot;
    private ScaleGestureDetector pinch;
    private float pinchAcc = 1f;

    private final Runnable autoSyncTick = new Runnable() {
        @Override public void run() {
            sync.syncNow(false);
            if (storyTab != null) storyTab.refreshEpisodes(true);
            ui.postDelayed(this, 30000);
        }
    };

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
        getWindow().setNavigationBarColor(UiKit.BG);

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
        srTab.attach();
        rebuildDisplay();
        updateStatusLine();
        requestNotificationPermissionIfNeeded();
        BackgroundWorkService.syncState(this);
        sync.syncNow(false);
        if (storyTab != null) storyTab.refreshEpisodes(true);
        if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) {
            autoSave.triggerQueue(false);
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_POST_NOTIFICATIONS);
        }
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

        if (requestCode == REQ_PICK_SR_IMAGES && srTab != null) {
            srTab.onImagesPicked(picked);
        } else if (requestCode == REQ_IMPORT_SR_MODELS) {
            Toast.makeText(this, "正在后台导入本地 SR 模型…", Toast.LENGTH_SHORT).show();
            app.localSr.importFromUrisAsync(picked, (ok, msg) -> {
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
                if (srTab != null) srTab.refresh();
                if (settings != null) settings.refreshUi();
                updateStatusLine();
            });
        }
    }

    @Override protected void onResume() {
        super.onResume();
        app.setUiListener(this);
        ui.removeCallbacks(autoSyncTick);
        ui.postDelayed(autoSyncTick, 30000);
        BackgroundWorkService.syncState(this);
        sync.syncNow(false);
        if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) {
            autoSave.triggerQueue(false);
        }
        updateChipLabels();
        updateStatusLine();
        if (srTab != null && srTabMode) srTab.refresh();
        if (storyTab != null) storyTab.refreshEpisodes(true);
    }

    @Override protected void onPause() {
        super.onPause();
        ui.removeCallbacks(autoSyncTick);
        if (storyTab != null) storyTab.onPause();
        store.flushSeen();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        app.setUiListener(null);
        app.setActiveViewerProvider(null);
        if (srTab != null) srTab.detach();
        if (storyTab != null) storyTab.shutdown();
        if (viewer != null) viewer.shutdown();
        decodePool.shutdownNow();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ui.post(this::rebuildRowsAndNotify);
    }

    @Override public void onBackPressed() {
        if (storyTab != null && storyTab.isOverlayVisible()) {
            storyTab.closeReader();
            return;
        }
        if (viewer != null && viewer.isVisible()) {
            viewer.close(false);
            return;
        }
        if (filterSheet != null && filterSheet.isVisible()) {
            filterSheet.close();
            return;
        }
        if (settings != null && settings.isVisible()) {
            settings.close();
            return;
        }
        if (storyTabMode) {
            setStoryTabMode(false);
            return;
        }
        if (srTabMode) {
            setSrTabMode(false);
            return;
        }
        super.onBackPressed();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewer != null && viewer.isVisible()) {
            if (viewer.handleDispatchTouch(ev)) return true;
        } else if (!srTabMode && !storyTabMode
                && (storyTab == null || !storyTab.isOverlayVisible())
                && (settings == null || !settings.isVisible())
                && (filterSheet == null || !filterSheet.isVisible())) {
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
        main.addView(buildHeader());

        FrameLayout bodyStack = new FrameLayout(this);

        feedWrap = new FrameLayout(this);
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(android.R.color.transparent);

        adapter = new FeedAdapter(this, uiKit, store, decodePool, ui, placeholder, new FeedAdapter.Callbacks() {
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
                if (onlyMarked || visibleCount <= 0 || displayRows.isEmpty()) return;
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

        emptyHint = uiKit.tv("No synced WebP images yet.\nConnect to LAN Wi-Fi or tap ↻ to sync from Box .16.",
                13.5f, UiKit.MUTED);
        emptyHint.setGravity(Gravity.CENTER);
        emptyHint.setPadding(uiKit.dp(28), uiKit.dp(28), uiKit.dp(28), uiKit.dp(28));
        feedWrap.addView(emptyHint, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        bodyStack.addView(feedWrap, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        srTab = new SrTabController(this, app, uiKit, app.localSr, decodePool, ui, new SrTabController.Host() {
            @Override public void onPickImagesRequested() { launchSrImagePicker(); }
            @Override public void onImportModelsRequested() { launchModelImporter(); }
        });
        bodyStack.addView(srTab.buildView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        storyTab = new StoryTabController(this, prefs, uiKit, haptics, ui, this::updateChipLabels);
        bodyStack.addView(storyTab.buildShelfView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        main.addView(bodyStack, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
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

        rootFrame.addView(storyTab.buildOverlayView(), new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        settings = new SettingsDrawerController(this, app, uiKit, prefs, store, sync, autoSave, haptics, decodePool, ui,
                new SettingsDrawerController.Host() {
                    @Override public void onDataChanged() {
                        rebuildDisplay();
                        updateStatusLine();
                    }
                    @Override public void onStatusRefreshNeeded() {
                        updateChipLabels();
                        updateStatusLine();
                    }
                    @Override public void onRetryFailedAutoSaves() { retryFailedAutoSaves(); }
                    @Override public void onImportModelsRequested() { launchModelImporter(); }
                    @Override public boolean isRemoteWorkerRunning() { return app.remoteWorkerRunning; }
                });
        rootFrame.addView(settings.buildView(), new FrameLayout.LayoutParams(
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

        TextView title = uiKit.tv("Animit Remote", 20, UiKit.TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.post(() -> {
            Shader s = new LinearGradient(0, 0, Math.max(1, title.getWidth()), 0,
                    new int[]{UiKit.ACCENT, UiKit.ACCENT2}, null, Shader.TileMode.CLAMP);
            title.getPaint().setShader(s);
            title.invalidate();
        });
        topRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView syncBtn = uiKit.pill("↻", UiKit.SURFACE2, UiKit.TEXT, () -> {
            if (storyTabMode && storyTab != null) storyTab.refreshEpisodes(false);
            else sync.syncNow(true);
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.rightMargin = uiKit.dp(6);
        topRow.addView(syncBtn, sp);
        topRow.addView(uiKit.pill("⚙", UiKit.SURFACE2, UiKit.TEXT, () -> settings.open()));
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
        LinearLayout chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER_VERTICAL);

        modeChip = uiKit.pill("Feed", UiKit.ACCENT, Color.WHITE, () -> {
            if (srTabMode || storyTabMode) {
                setActiveSubTab(0);
                return;
            }
            onlyMarked = !onlyMarked;
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
        });
        storyTabChip = uiKit.pill("🎬 小剧场", UiKit.SURFACE2, UiKit.TEXT, () -> setStoryTabMode(!storyTabMode));
        srTabChip = uiKit.pill("✦ 实验 SR", UiKit.SURFACE2, UiKit.TEXT, () -> setSrTabMode(!srTabMode));
        filterChip = uiKit.pill("🔍 筛选", UiKit.SURFACE2, UiKit.TEXT, () -> {
            if (filterSheet != null) filterSheet.open();
        });
        clearFilterChip = uiKit.pill("✕ 清筛选", 0xFF7c2d12, 0xFFfde68a, () -> {
            activeFilter = FeedFilter.NONE;
            prefs.setFeedFilter(activeFilter);
            rebuildDisplay();
            list.setSelection(0);
            animateListSwap();
            updateStatusLine();
        });
        keeperChip = uiKit.pill("★ 精选", UiKit.SURFACE2, UiKit.TEXT, () -> {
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
        clearSeenChip = uiKit.pill("✓ 清已看", UiKit.SURFACE2, UiKit.TEXT, () -> {
            store.flushSeenAsync();
            rebuildDisplay();
            list.setSelection(0);
            animateListSwap();
            updateStatusLine();
        });
        exportMarkedChip = uiKit.pill("↓ 导出高清", UiKit.SURFACE2, UiKit.OK_GREEN, () -> autoSave.startBatchExportMarked());
        retrySaveChip = uiKit.pill("↻ 重试存图", 0xFF7c2d12, 0xFFfde68a, this::retryFailedAutoSaves);

        uiKit.addChip(chips, modeChip);
        uiKit.addChip(chips, storyTabChip);
        uiKit.addChip(chips, srTabChip);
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

    private void setSrTabMode(boolean on) {
        setActiveSubTab(on ? 1 : 0);
    }

    private void setStoryTabMode(boolean on) {
        setActiveSubTab(on ? 2 : 0);
    }

    /** 0 = Feed, 1 = SR Tab, 2 = Story Theater Tab */
    private void setActiveSubTab(int tab) {
        boolean nextSr = (tab == 1);
        boolean nextStory = (tab == 2);
        if (srTabMode == nextSr && storyTabMode == nextStory) return;
        srTabMode = nextSr;
        storyTabMode = nextStory;
        boolean inFeed = (!srTabMode && !storyTabMode);
        if (feedWrap != null) feedWrap.setVisibility(inFeed ? View.VISIBLE : View.GONE);
        if (srTab != null) srTab.setVisible(srTabMode);
        if (storyTab != null) storyTab.setVisible(storyTabMode);
        updateChipLabels();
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
        if (burstAnchor instanceof FrameLayout && next) {
            FrameLayout fl = (FrameLayout) burstAnchor;
            TextView pop = uiKit.tv("♥", 36, UiKit.ACCENT);
            fl.addView(pop, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            pop.setScaleX(0.4f);
            pop.setScaleY(0.4f);
            pop.animate().scaleX(1.25f).scaleY(1.25f).alpha(0f).setDuration(260)
                    .setInterpolator(UiKit.SPRING_POP)
                    .withEndAction(() -> fl.removeView(pop)).start();
        }
        updateChipLabels();
        viewer.onMarkChanged(it.id, next);
        if (onlyMarked && !next) rebuildDisplay();
        else adapter.notifyDataSetChanged();
    }

    private void retryFailedAutoSaves() {
        int n = store.retryAllAutoSaveFailed();
        updateChipLabels();
        if (settings != null) settings.refreshUi();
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
        list.setAlpha(0.75f);
        list.setTranslationY(uiKit.dp(6));
        list.animate().alpha(1f).translationY(0f).setDuration(110).setInterpolator(UiKit.EASE_OUT).start();
    }

    private void rebuildDisplay() {
        displayItems = store.listFeed(onlyMarked, onlyKeepers, activeFilter, shuffled, shuffleSeed);
        displayedIds.clear();
        for (FeedItem it : displayItems) displayedIds.add(it.id);
        emptyHint.setVisibility(displayItems.isEmpty() ? View.VISIBLE : View.GONE);
        if (displayItems.isEmpty()) {
            if (activeFilter.isActive()) {
                emptyHint.setText("当前筛选条件（" + activeFilter.describeShort() + "）下暂无匹配图片\n可点击上方「✕ 清筛选」或调整筛选条件。");
            } else if (onlyMarked) {
                emptyHint.setText("No marked favorites yet.\nLong-press any image or press ♥ Mark in the viewer.");
            } else if (onlyKeepers) {
                emptyHint.setText("暂无未看精选图（★ 精选已开启）\n可关闭 ★ 精选查看全部，或等待新图打分。");
            } else if (store.seenCount() > 0) {
                emptyHint.setText("All synced images viewed!\nWaiting for new images from Box .16… (or Reset Seen in ⚙)");
            } else {
                emptyHint.setText("No synced WebP images yet.\nConnect to LAN Wi-Fi (" + sync.getServerUrl() + ") or tap ↻.");
            }
        }
        updateChipLabels();
        rebuildRowsAndNotify();
    }

    private void updateChipLabels() {
        boolean inSubTab = srTabMode || storyTabMode;
        modeChip.setText(onlyMarked ? "♥ Marked (" + store.markedCount() + ")" : "Feed (" + store.unseenLocalCount() + ")");
        if (!chipStyleInit || lastModeChipMarked != onlyMarked || lastSrTabOn != srTabMode || lastStoryTabOn != storyTabMode) {
            if (inSubTab) {
                modeChip.setBackground(uiKit.ripple(uiKit.rounded(UiKit.SURFACE2, 20), 20));
                modeChip.setTextColor(UiKit.TEXT);
            } else {
                modeChip.setBackground(uiKit.ripple(
                        onlyMarked ? uiKit.rounded(0xFFd63384, 20) : uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2), 20));
                modeChip.setTextColor(Color.WHITE);
            }
            if (storyTabChip != null) {
                storyTabChip.setBackground(uiKit.ripple(
                        storyTabMode ? uiKit.gradient(20, 0xFFf59e0b, UiKit.ACCENT) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
                storyTabChip.setTextColor(storyTabMode ? Color.WHITE : UiKit.TEXT);
            }
            if (srTabChip != null) {
                srTabChip.setBackground(uiKit.ripple(
                        srTabMode ? uiKit.gradient(20, UiKit.ACCENT2, UiKit.ACCENT) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
                srTabChip.setTextColor(srTabMode ? Color.WHITE : UiKit.TEXT);
            }
            lastModeChipMarked = onlyMarked;
            lastSrTabOn = srTabMode;
            lastStoryTabOn = storyTabMode;
        }
        if (storyTabChip != null && storyTab != null) {
            int dl = storyTab.getDownloadingCount();
            int unw = storyTab.getUnwatchedReadyCount();
            if (storyTab.hasActiveEpisode()) {
                storyTabChip.setText("🎬 小剧场 · 拍片中");
            } else if (dl > 0) {
                storyTabChip.setText("🎬 小剧场 · ⬇ " + dl);
            } else if (unw > 0) {
                storyTabChip.setText("🎬 小剧场 · " + unw + " 未看");
            } else if (storyTab.getEpisodeCount() > 0) {
                storyTabChip.setText("🎬 小剧场 (" + storyTab.getEpisodeCount() + ")");
            } else {
                storyTabChip.setText("🎬 小剧场");
            }
        }
        if (srTabChip != null) {
            int p = app.localSr != null ? app.localSr.getPendingCount() : 0;
            srTabChip.setText(p > 0 ? ("✦ 实验 SR (" + p + ")") : "✦ 实验 SR");
        }
        boolean filtOn = activeFilter != null && activeFilter.isActive();
        if (filterChip != null) {
            filterChip.setVisibility(inSubTab ? View.GONE : View.VISIBLE);
            filterChip.setText(filtOn ? ("🔍 " + activeFilter.describeShort()) : "🔍 筛选");
            if (!chipStyleInit || lastFilterOn != filtOn) {
                filterChip.setBackground(uiKit.ripple(
                        filtOn ? uiKit.rounded(0xFF0284c7, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
                filterChip.setTextColor(filtOn ? Color.WHITE : UiKit.TEXT);
                lastFilterOn = filtOn;
            }
        }
        if (clearFilterChip != null) {
            clearFilterChip.setVisibility((!inSubTab && filtOn) ? View.VISIBLE : View.GONE);
        }
        if (keeperChip != null) {
            keeperChip.setVisibility((inSubTab || onlyMarked) ? View.GONE : View.VISIBLE);
            keeperChip.setText(onlyKeepers ? "★ 仅精选" : "★ 精选");
            if (!chipStyleInit || lastKeeperChipOn != onlyKeepers) {
                keeperChip.setBackground(uiKit.ripple(
                        onlyKeepers ? uiKit.rounded(0xFFb45309, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
                keeperChip.setTextColor(onlyKeepers ? Color.WHITE : UiKit.TEXT);
                lastKeeperChipOn = onlyKeepers;
            }
        }
        chipStyleInit = true;
        orderChip.setVisibility(inSubTab ? View.GONE : View.VISIBLE);
        orderChip.setText(shuffled ? "Shuffle" : "Oldest");
        layoutBtn.setVisibility(inSubTab ? View.GONE : View.VISIBLE);
        layoutBtn.setText("x" + cols);
        if (clearSeenChip != null) clearSeenChip.setVisibility((inSubTab || onlyMarked) ? View.GONE : View.VISIBLE);
        if (exportMarkedChip != null) {
            exportMarkedChip.setVisibility((!inSubTab && onlyMarked) ? View.VISIBLE : View.GONE);
            exportMarkedChip.setText(autoSave.isBatchExporting() ? "导出中…" : "↓ 导出高清");
        }
        if (retrySaveChip != null) {
            int fc = store.autoSaveFailedCount();
            retrySaveChip.setVisibility((!inSubTab && fc > 0) ? View.VISIBLE : View.GONE);
            if (fc > 0) retrySaveChip.setText("↻ 重试存图 (" + fc + ")");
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
            msg = "LAN OK · " + n + " imgs · " + mb + " MB / 8 GB"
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
            statusDot.set(UiKit.OK_GREEN, true, 2200);
        } else {
            statusDot.set(UiKit.ERR_RED, false, 1600);
        }
        if (settings != null) settings.refreshUi();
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
