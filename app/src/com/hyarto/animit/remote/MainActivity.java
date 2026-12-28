package com.hyarto.animit.remote;

import android.app.Activity;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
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

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Top-level Activity coordinator for Animit Remote.
 * Delegates UI primitives (UiKit), justified grid layout (JustifiedRowLayout + FeedAdapter),
 * full-screen viewer (ViewerController), settings sheet (SettingsDrawerController),
 * and background HQ/SR gallery exports (AutoSaveManager).
 */
public class MainActivity extends Activity implements SyncManager.Listener {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decodePool = Executors.newFixedThreadPool(4);

    private AppPrefs prefs;
    private FeedStore store;
    private SyncManager sync;
    private HqFetcher hqFetcher;
    private Haptics haptics;
    private UiKit uiKit;
    private AutoSaveManager autoSave;
    private ViewerController viewer;
    private SettingsDrawerController settings;
    private FeedAdapter adapter;

    private List<FeedItem> displayItems = new ArrayList<>();
    private List<JustifiedRowLayout.RowSpec> displayRows = new ArrayList<>();
    private final HashSet<String> displayedIds = new HashSet<>();

    private boolean onlyMarked = false;
    private boolean onlyKeepers = false;
    private boolean shuffled = false;
    private long shuffleSeed = System.currentTimeMillis();
    private int cols = 2;

    private boolean lastModeChipMarked = false, lastKeeperChipOn = false, chipStyleInit = false;
    private volatile int scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private boolean pendingDataRefresh = false;

    private boolean remoteOnline = false, remoteSyncing = false, remoteWorkerRunning = false;
    private String remoteTaskName = "";
    private String syncMsg = null, autoSaveMsg = null, autoSaveDoneMsg = null, batchExportMsg = null;

    private ListView list;
    private TextView statusTv, modeChip, keeperChip, orderChip, layoutBtn;
    private TextView clearSeenChip, exportMarkedChip, retrySaveChip, emptyHint;
    private PulseDot statusDot;
    private ScaleGestureDetector pinch;
    private float pinchAcc = 1f;

    private final Runnable clearDoneStatusTick = () -> {
        autoSaveDoneMsg = null;
        updateStatusLine();
    };

    private final Runnable autoSyncTick = new Runnable() {
        @Override public void run() {
            sync.syncNow(false);
            ui.postDelayed(this, 30000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = new AppPrefs(this);
        cols = prefs.getCols();
        shuffled = prefs.isShuffled();
        onlyKeepers = prefs.isOnlyKeepers();

        store = new FeedStore(this);
        sync = new SyncManager(this, store, prefs.getServerUrl(), this);
        hqFetcher = new HqFetcher(store);
        haptics = new Haptics(this);
        haptics.setLevel(prefs.getHapticLevel());
        uiKit = new UiKit(this, haptics);

        getWindow().setStatusBarColor(UiKit.BG);
        getWindow().setNavigationBarColor(UiKit.BG);

        autoSave = new AutoSaveManager(
                this, store, hqFetcher, sync, ui,
                () -> viewer != null ? viewer.getActiveItemId() : null,
                new AutoSaveManager.Listener() {
                    @Override public void onProgress(String msg) {
                        ui.removeCallbacks(clearDoneStatusTick);
                        autoSaveDoneMsg = null;
                        autoSaveMsg = msg;
                        updateStatusLine();
                    }

                    @Override public void onFinished(String doneMsg) {
                        autoSaveMsg = null;
                        if (doneMsg != null) {
                            autoSaveDoneMsg = doneMsg;
                            ui.removeCallbacks(clearDoneStatusTick);
                            ui.postDelayed(clearDoneStatusTick, 4500);
                        }
                        updateChipLabels();
                        updateStatusLine();
                    }

                    @Override public void onBatchExportState(boolean exporting, String statusMsg, String toastMsg) {
                        batchExportMsg = statusMsg;
                        updateChipLabels();
                        updateStatusLine();
                        if (!exporting && haptics != null) haptics.confirmDone();
                        if (toastMsg != null) {
                            Toast.makeText(MainActivity.this, toastMsg,
                                    exporting ? Toast.LENGTH_SHORT : Toast.LENGTH_LONG).show();
                        }
                    }
                },
                prefs.isAutoSaveOnMark(), prefs.isAutoSrOnMark(), prefs.getSrServerUrl()
        );

        pinch = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                pinchAcc *= d.getScaleFactor();
                if (pinchAcc > 1.25f) { setCols(cols - 1); pinchAcc = 1f; }
                else if (pinchAcc < 0.8f) { setCols(cols + 1); pinchAcc = 1f; }
                return true;
            }
        });

        buildUi();
        rebuildDisplay();
        updateStatusLine();
        sync.registerWifiCallback();
        sync.syncNow(false);
        if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) {
            autoSave.triggerQueue(false);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        ui.removeCallbacks(autoSyncTick);
        ui.postDelayed(autoSyncTick, 30000);
        sync.syncNow(false);
        if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) {
            autoSave.triggerQueue(false);
        }
    }

    @Override protected void onPause() {
        super.onPause();
        ui.removeCallbacks(autoSyncTick);
        store.flushSeen();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        ui.removeCallbacksAndMessages(null);
        sync.unregisterWifiCallback();
        sync.shutdown();
        if (hqFetcher != null) hqFetcher.shutdown();
        if (autoSave != null) autoSave.shutdown();
        if (viewer != null) viewer.shutdown();
        decodePool.shutdownNow();
        store.shutdown();
    }

    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ui.post(this::rebuildRowsAndNotify);
    }

    @Override public void onBackPressed() {
        if (viewer != null && viewer.isVisible()) {
            viewer.close(false);
            return;
        }
        if (settings != null && settings.isVisible()) {
            settings.close();
            return;
        }
        super.onBackPressed();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewer != null && viewer.isVisible()) {
            if (viewer.handleDispatchTouch(ev)) return true;
        } else if (settings == null || !settings.isVisible()) {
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

        FrameLayout feedWrap = new FrameLayout(this);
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

        main.addView(feedWrap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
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

        settings = new SettingsDrawerController(this, uiKit, prefs, store, sync, autoSave, haptics, decodePool, ui,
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
                    @Override public boolean isRemoteWorkerRunning() { return remoteWorkerRunning; }
                });
        rootFrame.addView(settings.buildView(), new FrameLayout.LayoutParams(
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

        TextView syncBtn = uiKit.pill("↻", UiKit.SURFACE2, UiKit.TEXT, () -> sync.syncNow(true));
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
            onlyMarked = !onlyMarked;
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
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
        displayItems = store.listFeed(onlyMarked, onlyKeepers, shuffled, shuffleSeed);
        displayedIds.clear();
        for (FeedItem it : displayItems) displayedIds.add(it.id);
        emptyHint.setVisibility(displayItems.isEmpty() ? View.VISIBLE : View.GONE);
        if (displayItems.isEmpty()) {
            if (onlyMarked) {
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
        modeChip.setText(onlyMarked ? "♥ Marked (" + store.markedCount() + ")" : "Feed (" + store.unseenLocalCount() + ")");
        if (!chipStyleInit || lastModeChipMarked != onlyMarked) {
            modeChip.setBackground(uiKit.ripple(
                    onlyMarked ? uiKit.rounded(0xFFd63384, 20) : uiKit.gradient(20, UiKit.ACCENT, UiKit.ACCENT2), 20));
            lastModeChipMarked = onlyMarked;
        }
        if (keeperChip != null) {
            keeperChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
            keeperChip.setText(onlyKeepers ? "★ 仅精选" : "★ 精选");
            if (!chipStyleInit || lastKeeperChipOn != onlyKeepers) {
                keeperChip.setBackground(uiKit.ripple(
                        onlyKeepers ? uiKit.rounded(0xFFb45309, 20) : uiKit.rounded(UiKit.SURFACE2, 20), 20));
                keeperChip.setTextColor(onlyKeepers ? Color.WHITE : UiKit.TEXT);
                lastKeeperChipOn = onlyKeepers;
            }
        }
        chipStyleInit = true;
        orderChip.setText(shuffled ? "Shuffle" : "Oldest");
        layoutBtn.setText("x" + cols);
        if (clearSeenChip != null) clearSeenChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
        if (exportMarkedChip != null) {
            exportMarkedChip.setVisibility(onlyMarked ? View.VISIBLE : View.GONE);
            exportMarkedChip.setText(autoSave.isBatchExporting() ? "导出中…" : "↓ 导出高清");
        }
        if (retrySaveChip != null) {
            int fc = store.autoSaveFailedCount();
            retrySaveChip.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
            if (fc > 0) retrySaveChip.setText("↻ 重试存图 (" + fc + ")");
        }
    }

    private void updateStatusLine() {
        int n = store.localCount();
        long mb = store.localBytes() / (1024L * 1024L);
        int failCnt = store.autoSaveFailedCount();
        String msg;
        if (batchExportMsg != null) msg = batchExportMsg;
        else if (syncMsg != null) msg = syncMsg;
        else if (autoSaveMsg != null) msg = autoSaveMsg;
        else if (autoSaveDoneMsg != null) msg = autoSaveDoneMsg;
        else if (remoteOnline) {
            msg = "LAN OK · " + n + " imgs · " + mb + " MB / 8 GB"
                    + (failCnt > 0 ? (" · 存图待重试 " + failCnt) : (remoteTaskName.isEmpty() ? "" : " · " + remoteTaskName));
        } else {
            msg = "Offline · " + n + " cached · " + mb + " MB" + (failCnt > 0 ? (" · 存图待重试 " + failCnt) : "");
        }
        statusTv.setText(msg);
        if (remoteSyncing || autoSaveMsg != null || batchExportMsg != null) statusDot.set(UiKit.WARN_AMBER, true, 850);
        else if (failCnt > 0) statusDot.set(UiKit.WARN_ORANGE, true, 1600);
        else if (remoteOnline) statusDot.set(UiKit.OK_GREEN, true, 2200);
        else statusDot.set(UiKit.ERR_RED, false, 1600);
        if (settings != null) settings.refreshUi();
    }

    // --------------------------------------------------------- SyncManager.Listener
    @Override public void onState(boolean online, boolean syncing, String message) {
        ui.post(() -> {
            remoteOnline = online;
            remoteSyncing = syncing;
            syncMsg = message;
            updateStatusLine();
        });
    }

    @Override public void onDataUpdated() {
        ui.post(() -> {
            if (scrollState != AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                pendingDataRefresh = true;
                return;
            }
            applyDataUpdate();
        });
    }

    private void applyDataUpdate() {
        if (onlyMarked || displayItems.isEmpty()) {
            rebuildDisplay();
            updateStatusLine();
            if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) autoSave.triggerQueue(false);
            return;
        }
        final HashSet<String> snapDisplayed = new HashSet<>(displayedIds);
        final boolean keepFilter = onlyKeepers;
        decodePool.execute(() -> {
            final List<FeedItem> incoming = store.listNewUnseenTail(snapDisplayed, keepFilter);
            ui.post(() -> {
                if (onlyMarked || keepFilter != onlyKeepers) return;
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
                if (autoSave.isAutoSaveOnMark() && store.autoSaveQueueSize() > 0) autoSave.triggerQueue(false);
            });
        });
    }

    @Override public void onPingInfo(JSONObject ping) {
        ui.post(() -> {
            if (ping != null) {
                remoteWorkerRunning = ping.optBoolean("running", false);
                remoteTaskName = ping.optString("active_task", "");
            }
            updateStatusLine();
        });
    }
}
