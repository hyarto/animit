package com.hyarto.animit.remote;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity implements SyncManager.Listener {
    private static final String DEFAULT_SERVER_URL = "http://192.168.124.16:18090";
    private static final int BG = 0xFF0c0c11, SURFACE = 0xFF16161e, SURFACE2 = 0xFF22222d;
    private static final int ACCENT = 0xFFff6fa5, ACCENT2 = 0xFF8f7bff, TEXT = 0xFFeeedf6, MUTED = 0xFF8b8ba3;
    private static final PathInterpolator EASE_OUT = new PathInterpolator(0.2f, 1f, 0.32f, 1f);
    private static final PathInterpolator EASE_IN = new PathInterpolator(0.4f, 0f, 1f, 1f);
    private static final OvershootInterpolator SPRING_POP = new OvershootInterpolator(1.7f);

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decodePool = Executors.newFixedThreadPool(4);
    private final ExecutorService viewerDecodeExec = Executors.newSingleThreadExecutor();
    private final ExecutorService autoSaveExec = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean autoSaveRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private boolean lastModeChipMarked = false, lastKeeperChipOn = false, chipStyleInit = false;
    private volatile int scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private boolean pendingDataRefresh = false;
    private Drawable tilePlaceholder;
    private SharedPreferences prefs;
    private FeedStore store;
    private SyncManager sync;
    private HqFetcher hqFetcher;
    private Haptics haptics;

    private List<FeedItem> displayItems = new ArrayList<>();
    private final ArrayList<RowSpec> displayRows = new ArrayList<>();
    private final HashSet<String> displayedIds = new HashSet<>();
    private boolean onlyMarked = false, onlyKeepers = false, shuffled = false;

    private static final class RowSpec {
        final int startIdx;
        final int count;
        final int heightPx;
        final int[] widthsPx;

        RowSpec(int startIdx, int count, int heightPx, int[] widthsPx) {
            this.startIdx = startIdx;
            this.count = count;
            this.heightPx = heightPx;
            this.widthsPx = widthsPx;
        }
    }
    private long shuffleSeed = System.currentTimeMillis();
    private int cols = 2;
    private boolean remoteOnline = false, remoteSyncing = false, remoteWorkerRunning = false;
    private boolean remotePrefEnabled = false;
    private boolean autoSaveOnMark = true; // default ON
    private boolean autoSrOnMark = true; // default ON (PiSA-SR 2x via Box #5 .18)
    private String srServerUrl = SrClient.DEFAULT_SR_URL;
    private boolean batchExporting = false;
    private String remoteTaskName = "", syncMsg = null, autoSaveMsg = null;

    private FrameLayout rootFrame, settingsLayer, viewerLayer;
    private View viewerScrim;
    private LinearLayout settingsSheet, viewerTopBar, viewerBottomArea;
    private View viewerSourceCell;
    private int viewerIndex = -1;
    private boolean viewerClosing = false, viewerChromeHidden = false;
    private ListView list;
    private FeedAdapter adapter;
    private TextView statusTv, modeChip, keeperChip, orderChip, layoutBtn, clearSeenChip, exportMarkedChip, retrySaveChip, emptyHint;
    private PulseDot statusDot;
    private LinearLayout settingsBody, viewerBox;
    private ZoomImageView viewerImg;
    private TextView viewerCap, viewerMeta, viewerLike, viewerHf, viewerQuality;
    private FeedItem viewerItem;
    private GradientBar cacheBar;
    private TextView cacheLabel, workerBtn, prefBtn, autoSaveBtn, autoSrBtn, autoSaveInfoTv, autoSaveFailedListTv, retryFailedBtn, clearFailedBtn;
    private final Runnable clearDoneStatusTick = () -> {
        autoSaveDoneMsg = null;
        updateStatusLine();
    };
    private String autoSaveDoneMsg = null;
    private TextView[] hapticBtns;
    private float dragX0, dragY0, lastPaperTickY, lastPaperTickX;
    private long lastPaperTickMs;
    private int dragMode = 0; // 0=none, 1=vertical dismiss, 2=horizontal page swipe
    private boolean dragging, dragActive, passedDismissThreshold;
    private int lastTileW = 360;
    private ScaleGestureDetector pinch;
    private float pinchAcc = 1f;
    private float dp;

    private final Runnable autoSyncTick = new Runnable() {
        @Override public void run() {
            sync.syncNow(false);
            ui.postDelayed(this, 30000);
        }
    };

    private int dp(float v) { return Math.round(v * dp); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        dp = getResources().getDisplayMetrics().density;
        prefs = getSharedPreferences("animit_remote", MODE_PRIVATE);
        cols = Math.max(1, Math.min(3, prefs.getInt("cols", 2)));
        shuffled = prefs.getBoolean("shuffled", false);
        onlyKeepers = prefs.getBoolean("only_keepers", false); // default OFF
        autoSaveOnMark = prefs.getBoolean("auto_save_on_mark", true); // default ON
        autoSrOnMark = prefs.getBoolean("auto_sr_on_mark", true); // default ON
        srServerUrl = SrClient.normUrl(prefs.getString("sr_server_url", SrClient.DEFAULT_SR_URL));
        String url = prefs.getString("server_url", DEFAULT_SERVER_URL);

        store = new FeedStore(this);
        sync = new SyncManager(this, store, url, this);
        hqFetcher = new HqFetcher(store);
        haptics = new Haptics(this);
        haptics.setLevel(prefs.getInt("haptic_level", 1));

        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);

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
        if (autoSaveOnMark && store.autoSaveQueueSize() > 0) {
            triggerAutoSaveQueue();
        }
    }

    @Override protected void onResume() {
        super.onResume();
        ui.removeCallbacks(autoSyncTick);
        ui.postDelayed(autoSyncTick, 30000);
        sync.syncNow(false);
        if (autoSaveOnMark && store.autoSaveQueueSize() > 0) {
            triggerAutoSaveQueue();
        }
    }

    @Override protected void onPause() {
        super.onPause();
        ui.removeCallbacks(autoSyncTick);
        store.flushSeen();
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        sync.unregisterWifiCallback();
        if (hqFetcher != null) hqFetcher.shutdown();
        autoSaveExec.shutdownNow();
        viewerDecodeExec.shutdownNow();
        decodePool.shutdownNow();
        store.shutdown();
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        ui.post(() -> {
            rebuildRows();
            if (adapter != null) adapter.notifyDataSetChanged();
        });
    }

    @Override public void onBackPressed() {
        if (viewerLayer != null && viewerLayer.getVisibility() == View.VISIBLE) {
            closeViewer();
            return;
        }
        if (settingsLayer != null && settingsLayer.getVisibility() == View.VISIBLE) {
            closeSettings();
            return;
        }
        super.onBackPressed();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewerLayer.getVisibility() == View.VISIBLE) {
            if (viewerClosing) return true;
            if (ev.getPointerCount() > 1 || (viewerImg != null && viewerImg.isZoomed())) {
                if (dragActive) {
                    resetViewerDragTransform(false);
                }
                dragging = false;
                dragActive = false;
            } else if (viewerDrag(ev)) {
                return true;
            }
        } else if (settingsLayer.getVisibility() != View.VISIBLE) {
            pinch.onTouchEvent(ev);
        }
        return super.dispatchTouchEvent(ev);
    }

    private GradientDrawable rounded(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    private GradientDrawable gradient(float r, int... colors) {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors);
        g.setCornerRadius(dp(r));
        return g;
    }

    private Drawable ripple(Drawable bg, float r) {
        return new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, rounded(Color.WHITE, r));
    }

    private TextView tv(String t, float sp, int color) {
        TextView x = new TextView(this);
        x.setText(t);
        x.setTextSize(sp);
        x.setTextColor(color);
        return x;
    }

    private void pressable(View v) {
        v.setOnTouchListener((x, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    x.animate().cancel();
                    x.animate().scaleX(0.95f).scaleY(0.95f).setDuration(60).setInterpolator(EASE_OUT).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    x.animate().cancel();
                    x.animate().scaleX(1f).scaleY(1f).setDuration(145).setInterpolator(SPRING_POP).start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    private TextView pill(String t, int bg, int fg, Runnable r) {
        TextView x = tv(t, 12.5f, fg);
        x.setGravity(Gravity.CENTER);
        Drawable d = bg == ACCENT ? gradient(20, ACCENT, ACCENT2) : rounded(bg, 20);
        x.setBackground(ripple(d, 20));
        x.setPadding(dp(13), dp(7), dp(13), dp(7));
        if (r != null) x.setOnClickListener(v -> {
            if (haptics != null) haptics.tick(v);
            r.run();
        });
        pressable(x);
        return x;
    }

    private void roundClip(View v, float r) {
        v.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View x, Outline o) {
                o.setRoundRect(0, 0, x.getWidth(), x.getHeight(), dp(r));
            }
        });
        v.setClipToOutline(true);
    }

    private void buildUi() {
        tilePlaceholder = rounded(SURFACE, 0);
        rootFrame = new FrameLayout(this);
        rootFrame.setBackgroundColor(BG);

        LinearLayout main = new LinearLayout(this);
        main.setOrientation(LinearLayout.VERTICAL);

        // Header
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setPadding(dp(14), dp(14), dp(14), dp(8));

        LinearLayout topRow = new LinearLayout(this);
        topRow.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = tv("Animit Remote", 20, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.post(() -> {
            Shader s = new LinearGradient(0, 0, Math.max(1, title.getWidth()), 0,
                    new int[]{ACCENT, ACCENT2}, null, Shader.TileMode.CLAMP);
            title.getPaint().setShader(s);
            title.invalidate();
        });
        topRow.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));

        TextView syncBtn = pill("↻", SURFACE2, TEXT, () -> sync.syncNow(true));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.rightMargin = dp(6);
        topRow.addView(syncBtn, sp);

        TextView gearBtn = pill("⚙", SURFACE2, TEXT, this::openSettings);
        topRow.addView(gearBtn);
        header.addView(topRow);

        // Status row
        LinearLayout stRow = new LinearLayout(this);
        stRow.setGravity(Gravity.CENTER_VERTICAL);
        stRow.setPadding(0, dp(4), 0, dp(8));
        statusDot = new PulseDot(this);
        LinearLayout.LayoutParams dpLp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dpLp.rightMargin = dp(7);
        stRow.addView(statusDot, dpLp);
        statusTv = tv("Starting…", 11.5f, MUTED);
        stRow.addView(statusTv);
        header.addView(stRow);

        // Chips row
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        LinearLayout chips = new LinearLayout(this);
        chips.setGravity(Gravity.CENTER_VERTICAL);

        modeChip = pill("Feed", ACCENT, Color.WHITE, () -> {
            onlyMarked = !onlyMarked;
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
        });
        keeperChip = pill("★ 精选", SURFACE2, TEXT, () -> {
            onlyKeepers = !onlyKeepers;
            prefs.edit().putBoolean("only_keepers", onlyKeepers).apply();
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
        });
        orderChip = pill(shuffled ? "Shuffle" : "Oldest", SURFACE2, TEXT, () -> {
            shuffled = !shuffled;
            if (shuffled) shuffleSeed = System.currentTimeMillis();
            prefs.edit().putBoolean("shuffled", shuffled).apply();
            updateChipLabels();
            rebuildDisplay();
            animateListSwap();
        });
        layoutBtn = pill("x" + cols, SURFACE2, TEXT, () -> setCols(cols == 3 ? 1 : cols + 1));
        clearSeenChip = pill("✓ 清已看", SURFACE2, TEXT, () -> {
            store.flushSeenAsync();
            rebuildDisplay();
            list.setSelection(0);
            animateListSwap();
            updateStatusLine();
        });
        exportMarkedChip = pill("↓ 导出高清", SURFACE2, 0xFF5be3a0, this::startBatchExportMarked);
        retrySaveChip = pill("↻ 重试存图", 0xFF7c2d12, 0xFFfde68a, this::retryFailedAutoSaves);

        addChip(chips, modeChip);
        addChip(chips, keeperChip);
        addChip(chips, orderChip);
        addChip(chips, layoutBtn);
        addChip(chips, clearSeenChip);
        addChip(chips, exportMarkedChip);
        addChip(chips, retrySaveChip);
        hsv.addView(chips);
        header.addView(hsv);
        main.addView(header);

        // Feed body
        FrameLayout feedWrap = new FrameLayout(this);
        list = new ListView(this);
        list.setDivider(null);
        list.setDividerHeight(0);
        list.setSelector(android.R.color.transparent);
        adapter = new FeedAdapter();
        list.setAdapter(adapter);
        list.setOnScrollListener(new AbsListView.OnScrollListener() {
            @Override public void onScrollStateChanged(AbsListView view, int state) {
                scrollState = state;
                if (state == AbsListView.OnScrollListener.SCROLL_STATE_IDLE) {
                    store.flushSeenAsync();
                    if (pendingDataRefresh) {
                        pendingDataRefresh = false;
                        applyDataUpdate();
                    } else {
                        updateChipLabels();
                        updateStatusLine();
                    }
                    prefetchNextRows(view.getLastVisiblePosition());
                }
            }
            @Override public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {
                if (onlyMarked || visibleItemCount <= 0 || displayRows.isEmpty()) return;
                int lastRow = Math.min(displayRows.size() - 1, firstVisibleItem + visibleItemCount - 1);
                for (int r = Math.max(0, firstVisibleItem); r <= lastRow; r++) {
                    RowSpec spec = displayRows.get(r);
                    for (int c = 0; c < spec.count; c++) {
                        int idx = spec.startIdx + c;
                        if (idx >= 0 && idx < displayItems.size()) {
                            store.markSeen(displayItems.get(idx).id);
                        }
                    }
                }
            }
        });
        feedWrap.addView(list, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        emptyHint = tv("No synced WebP images yet.\nConnect to LAN Wi-Fi or tap ↻ to sync from Box .16.", 13.5f, MUTED);
        emptyHint.setGravity(Gravity.CENTER);
        emptyHint.setPadding(dp(28), dp(28), dp(28), dp(28));
        feedWrap.addView(emptyHint, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        main.addView(feedWrap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        rootFrame.addView(main, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        buildViewer();
        buildSettings();
        setContentView(rootFrame);
    }

    private void addChip(LinearLayout parent, View chip) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        parent.addView(chip, lp);
    }

    private void updateChipLabels() {
        modeChip.setText(onlyMarked ? "♥ Marked (" + store.markedCount() + ")" : "Feed (" + store.unseenLocalCount() + ")");
        if (!chipStyleInit || lastModeChipMarked != onlyMarked) {
            modeChip.setBackground(ripple(onlyMarked ? rounded(0xFFd63384, 20) : gradient(20, ACCENT, ACCENT2), 20));
            lastModeChipMarked = onlyMarked;
        }
        if (keeperChip != null) {
            keeperChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
            keeperChip.setText(onlyKeepers ? "★ 仅精选" : "★ 精选");
            if (!chipStyleInit || lastKeeperChipOn != onlyKeepers) {
                keeperChip.setBackground(ripple(onlyKeepers ? rounded(0xFFb45309, 20) : rounded(SURFACE2, 20), 20));
                keeperChip.setTextColor(onlyKeepers ? Color.WHITE : TEXT);
                lastKeeperChipOn = onlyKeepers;
            }
        }
        chipStyleInit = true;
        orderChip.setText(shuffled ? "Shuffle" : "Oldest");
        layoutBtn.setText("x" + cols);
        if (clearSeenChip != null) {
            clearSeenChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
        }
        if (exportMarkedChip != null) {
            exportMarkedChip.setVisibility(onlyMarked ? View.VISIBLE : View.GONE);
            exportMarkedChip.setText(batchExporting ? "导出中…" : "↓ 导出高清");
        }
        if (retrySaveChip != null) {
            int fc = store.autoSaveFailedCount();
            retrySaveChip.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
            if (fc > 0) retrySaveChip.setText("↻ 重试存图 (" + fc + ")");
        }
    }

    private void retryFailedAutoSaves() {
        int n = store.retryAllAutoSaveFailed();
        updateChipLabels();
        updateAutoSaveUi();
        if (n > 0) {
            triggerAutoSaveQueue(true);
        }
    }

    private void startBatchExportMarked() {
        if (batchExporting) return;
        List<FeedItem> todo = store.listUnexportedMarked();
        if (todo.isEmpty()) {
            Toast.makeText(this, "所有已 Mark 图片均已导出过", Toast.LENGTH_SHORT).show();
            return;
        }
        batchExporting = true;
        updateChipLabels();
        final int total = todo.size();
        Toast.makeText(this, "开始批量拉取并导出 " + total + " 张高清图…", Toast.LENGTH_SHORT).show();
        decodePool.execute(() -> {
            int ok = 0;
            int hqCount = 0;
            for (int i = 0; i < total; i++) {
                final int idx = i + 1;
                FeedItem it = todo.get(i);
                ui.post(() -> {
                    syncMsg = "Exporting HQ " + idx + "/" + total + "…";
                    updateStatusLine();
                });
                hqFetcher.ensureHqSync(it, sync.getServerUrl());
                String savedKind = FeedStore.saveToGallery(MainActivity.this, store, it);
                if (savedKind != null) {
                    ok++;
                    if (savedKind.startsWith("HQ")) hqCount++;
                    store.markExported(it.id);
                }
            }
            final int fOk = ok, fHq = hqCount;
            ui.post(() -> {
                batchExporting = false;
                syncMsg = null;
                updateChipLabels();
                updateStatusLine();
                if (haptics != null) haptics.confirmDone();
                Toast.makeText(MainActivity.this, "已导出 " + fOk + "/" + total + " 张（高清 " + fHq + " 张）到相册", Toast.LENGTH_LONG).show();
            });
        });
    }

    private void setCols(int c) {
        c = Math.max(1, Math.min(3, c));
        if (c == cols) return;
        cols = c;
        prefs.edit().putInt("cols", cols).apply();
        updateChipLabels();
        rebuildRows();
        adapter.notifyDataSetChanged();
        animateListSwap();
    }

    /**
     * Google Photos / Flickr-style Justified Row Layout:
     * Balances mixed portrait (9:16, 3:4), square (1:1), and landscape (4:3, 16:9) images
     * so every row has uniform height, exact natural aspect ratios, and zero empty gaps.
     */
    private void rebuildRows() {
        displayRows.clear();
        int n = displayItems.size();
        if (n == 0) return;

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int padH = dp(16);
        int gap = dp(8);
        int contentW = Math.max(dp(240), screenW - padH);

        int idx = 0;
        while (idx < n) {
            if (cols == 1) {
                float ar = safeAr(displayItems.get(idx));
                int h = Math.round(clampF(contentW / ar, contentW * 0.45f, contentW * 1.65f));
                displayRows.add(new RowSpec(idx, 1, h, new int[]{contentW}));
                idx += 1;
                continue;
            }

            int maxPerRow = cols; // 2 or 3
            int start = idx;
            float sumAr = 0f;
            int cnt = 0;

            while (idx < n && cnt < maxPerRow) {
                float ar = safeAr(displayItems.get(idx));
                if (cnt == 0) {
                    sumAr = ar;
                    cnt = 1;
                    idx++;
                    // In x2 mode, let a very wide landscape stand alone unless paired with a portrait
                    if (cols == 2 && ar >= 1.50f && idx < n && safeAr(displayItems.get(idx)) >= 1.05f) {
                        break;
                    }
                    // In x3 mode, let ultra-wide landscape pair with at most 1 portrait (or stand alone if next is also wide)
                    if (cols == 3 && ar >= 1.60f && idx < n && safeAr(displayItems.get(idx)) >= 1.25f) {
                        break;
                    }
                } else {
                    float nextSum = sumAr + ar;
                    float maxSumAr = (cols == 2) ? 2.55f : 2.75f;
                    // Stop before cramming too many wide items into a tiny strip
                    if (nextSum > maxSumAr) {
                        break;
                    }
                    sumAr = nextSum;
                    cnt++;
                    idx++;
                    // In x3 mode, if 2 items already fill a wide balanced row (e.g. 16:9 + 9:16 = 2.34, or 4:3 + 1:1 = 2.33), close row
                    if (cols == 3 && cnt == 2 && sumAr >= 1.95f) {
                        break;
                    }
                }
            }

            int availW = Math.max(dp(120), contentW - gap * (cnt - 1));
            boolean isIncompleteTail = (idx >= n && cnt < maxPerRow && sumAr < (cols == 2 ? 0.95f : 1.40f));
            float rawH = availW / Math.max(0.35f, sumAr);
            float minH = contentW * (cols == 2 ? 0.34f : 0.28f);
            float maxH = contentW * (cols == 2 ? 0.96f : 0.66f);
            int rowH;
            int[] widths = new int[cnt];

            if (isIncompleteTail) {
                // Keep trailing incomplete row at natural proportion instead of stretching giant
                float targetArSum = cols * 0.62f;
                rowH = Math.round(clampF(availW / targetArSum, minH, maxH));
                for (int c = 0; c < cnt; c++) {
                    float ar = safeAr(displayItems.get(start + c));
                    widths[c] = Math.max(dp(64), Math.min(availW, Math.round(rowH * ar)));
                }
            } else {
                rowH = Math.round(clampF(rawH, minH, maxH));
                int used = 0;
                for (int c = 0; c < cnt; c++) {
                    if (c == cnt - 1) {
                        widths[c] = Math.max(dp(48), availW - used);
                    } else {
                        float ar = safeAr(displayItems.get(start + c));
                        int w = Math.max(dp(48), Math.round(availW * (ar / sumAr)));
                        widths[c] = w;
                        used += w;
                    }
                }
            }
            displayRows.add(new RowSpec(start, cnt, rowH, widths));
        }
    }

    private static float safeAr(FeedItem it) {
        if (it == null || it.width <= 0 || it.height <= 0) return 0.75f;
        return clampF((float) it.width / (float) it.height, 0.48f, 2.25f);
    }

    private static float clampF(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static int quantizeWidth(int px) {
        return Math.max(128, ((px + 63) / 64) * 64);
    }

    private void animateListSwap() {
        if (list == null) return;
        list.animate().cancel();
        list.setAlpha(0.75f);
        list.setTranslationY(dp(6));
        list.animate().alpha(1f).translationY(0f).setDuration(110).setInterpolator(EASE_OUT).start();
    }

    private void prefetchNextRows(int lastVisibleRow) {
        if (displayRows.isEmpty() || lastVisibleRow < 0) return;
        int endRow = Math.min(displayRows.size() - 1, lastVisibleRow + 2);
        for (int r = lastVisibleRow + 1; r <= endRow; r++) {
            RowSpec spec = displayRows.get(r);
            for (int c = 0; c < spec.count; c++) {
                int idx = spec.startIdx + c;
                if (idx >= displayItems.size()) continue;
                final FeedItem it = displayItems.get(idx);
                final int tw = quantizeWidth(spec.widthsPx[c]);
                final String key = it.id + "@" + tw;
                if (store.getCached(key) == null && store.hasLocalFile(it)) {
                    decodePool.execute(() -> store.decodeThumb(it, tw));
                }
            }
        }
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
        rebuildRows();
        adapter.notifyDataSetChanged();
    }

    private void updateStatusLine() {
        int n = store.localCount();
        long mb = store.localBytes() / (1024L * 1024L);
        int failCnt = store.autoSaveFailedCount();
        String msg;
        if (syncMsg != null) {
            msg = syncMsg;
        } else if (autoSaveMsg != null) {
            msg = autoSaveMsg;
        } else if (autoSaveDoneMsg != null) {
            msg = autoSaveDoneMsg;
        } else if (remoteOnline) {
            msg = "LAN OK · " + n + " imgs · " + mb + " MB / 8 GB"
                    + (failCnt > 0 ? (" · 存图待重试 " + failCnt) : (remoteTaskName.isEmpty() ? "" : " · " + remoteTaskName));
        } else {
            msg = "Offline · " + n + " cached · " + mb + " MB" + (failCnt > 0 ? (" · 存图待重试 " + failCnt) : "");
        }
        statusTv.setText(msg);
        if (remoteSyncing || autoSaveMsg != null) statusDot.set(0xFFffc14d, true, 850);
        else if (failCnt > 0) statusDot.set(0xFFfb923c, true, 1600);
        else if (remoteOnline) statusDot.set(0xFF5be3a0, true, 2200);
        else statusDot.set(0xFFff5c5c, false, 1600);
        if (cacheBar != null) {
            cacheBar.setProgress(Math.min(1f, store.localBytes() / (float) FeedStore.MAX_CACHE_BYTES));
            cacheLabel.setText(mb + " MB / 8192 MB (" + n + " cached, " + store.unseenLocalCount() + " unseen, " + store.seenCount() + " seen, " + store.markedCount() + " marked)");
        }
        if (workerBtn != null) {
            workerBtn.setText(remoteWorkerRunning ? "Stop .16 Worker" : "Start .16 Worker");
        }
        updateAutoSaveUi();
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
            if (autoSaveOnMark && store.autoSaveQueueSize() > 0) triggerAutoSaveQueue();
            return;
        }
        // Compute unseen tail off the UI thread so large item lists never stall scrolling!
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
                        rebuildRows();
                        adapter.notifyDataSetChanged();
                    }
                }
                updateChipLabels();
                updateStatusLine();
                if (autoSaveOnMark && store.autoSaveQueueSize() > 0) triggerAutoSaveQueue();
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

    // --------------------------------------------------------- Feed Adapter (Justified Multi-Aspect Rows)
    private static final class CellHolder {
        ImageView iv;
        TextView heart;
        FeedItem item;
        int itemIndex = -1;
    }

    private final class FeedAdapter extends BaseAdapter {
        @Override public int getCount() {
            return displayRows.size();
        }
        @Override public Object getItem(int pos) { return displayRows.get(pos); }
        @Override public long getItemId(int pos) { return pos; }
        @Override public int getViewTypeCount() { return 3; }
        @Override public int getItemViewType(int pos) {
            return Math.max(0, Math.min(2, displayRows.get(pos).count - 1));
        }

        @Override public View getView(int rowIdx, View convertView, ViewGroup parent) {
            RowSpec spec = displayRows.get(rowIdx);
            int cnt = spec.count;
            LinearLayout row;
            if (convertView instanceof LinearLayout && Integer.valueOf(cnt).equals(convertView.getTag())) {
                row = (LinearLayout) convertView;
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(dp(8), dp(4), dp(8), dp(4));
                row.setTag(cnt);
                for (int c = 0; c < cnt; c++) {
                    FrameLayout cell = new FrameLayout(MainActivity.this);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(120), dp(160));
                    if (c > 0) lp.leftMargin = dp(8);
                    ImageView iv = new ImageView(MainActivity.this);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    cell.addView(iv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                    TextView heart = tv("♥", cnt == 1 ? 18 : 13, ACCENT);
                    heart.setPadding(dp(6), dp(2), dp(6), dp(2));
                    heart.setBackground(rounded(0xAA0C0C11, 10));
                    FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END);
                    hp.topMargin = dp(6);
                    hp.rightMargin = dp(6);
                    cell.addView(heart, hp);
                    roundClip(cell, 10);

                    CellHolder holder = new CellHolder();
                    holder.iv = iv;
                    holder.heart = heart;
                    cell.setTag(holder);
                    pressable(cell);
                    cell.setOnClickListener(v -> {
                        FeedItem cur = holder.item;
                        if (cur != null) openViewer(cur, cell);
                    });
                    cell.setOnLongClickListener(v -> {
                        FeedItem cur = holder.item;
                        if (cur != null) {
                            toggleMark(cur, cell);
                            return true;
                        }
                        return false;
                    });
                    row.addView(cell, lp);
                }
            }

            for (int c = 0; c < cnt; c++) {
                FrameLayout cell = (FrameLayout) row.getChildAt(c);
                CellHolder holder = (CellHolder) cell.getTag();
                ImageView iv = holder.iv;
                TextView heart = holder.heart;
                int idx = spec.startIdx + c;
                if (idx >= displayItems.size()) {
                    cell.setVisibility(View.INVISIBLE);
                    holder.item = null;
                    iv.setTag(null);
                    continue;
                }
                cell.setVisibility(View.VISIBLE);
                int wPx = spec.widthsPx[c];
                int hPx = spec.heightPx;
                LinearLayout.LayoutParams clp = (LinearLayout.LayoutParams) cell.getLayoutParams();
                if (clp.width != wPx || clp.height != hPx) {
                    clp.width = wPx;
                    clp.height = hPx;
                    cell.setLayoutParams(clp);
                }

                FeedItem it = displayItems.get(idx);
                holder.item = it;
                holder.itemIndex = idx;
                heart.setVisibility(it.marked ? View.VISIBLE : View.GONE);

                int tileW = quantizeWidth(wPx);
                lastTileW = tileW;
                String bindKey = it.id + "@" + tileW;
                if (!bindKey.equals(iv.getTag())) {
                    iv.setTag(bindKey);
                    iv.animate().cancel();
                    Bitmap cached = store.getCached(bindKey);
                    if (cached != null && !cached.isRecycled()) {
                        iv.setImageBitmap(cached);
                        iv.setAlpha(1f);
                        iv.setScaleX(1f);
                        iv.setScaleY(1f);
                    } else if (store.hasLocalFile(it)) {
                        iv.setImageDrawable(tilePlaceholder);
                        iv.setAlpha(1f);
                        iv.setScaleX(1f);
                        iv.setScaleY(1f);
                        decodePool.execute(() -> {
                            if (!bindKey.equals(iv.getTag())) return;
                            Bitmap bmp = store.decodeThumb(it, tileW);
                            if (bmp == null || !bindKey.equals(iv.getTag())) return;
                            ui.post(() -> {
                                if (bindKey.equals(iv.getTag())) {
                                    iv.animate().cancel();
                                    iv.setImageBitmap(bmp);
                                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_FLING) {
                                        iv.setAlpha(1f);
                                        iv.setScaleX(1f);
                                        iv.setScaleY(1f);
                                    } else {
                                        iv.setAlpha(0f);
                                        iv.setScaleX(0.97f);
                                        iv.setScaleY(0.97f);
                                        iv.animate().alpha(1f).scaleX(1f).scaleY(1f)
                                                .setDuration(85).setInterpolator(EASE_OUT).start();
                                    }
                                }
                            });
                        });
                    } else {
                        iv.setImageDrawable(tilePlaceholder);
                        iv.setAlpha(1f);
                    }
                }
            }
            return row;
        }
    }

    private void toggleMark(FeedItem it, View burstAnchor) {
        boolean next = !it.marked;
        // Fire crisp mechanical toggle switch haptic immediately on press (0ms latency)
        if (haptics != null) haptics.markSwitch(burstAnchor != null ? burstAnchor : viewerLike, next);
        store.setMarkedLocal(it.id, next, true);
        sync.pushMarkAsync(it.id, next);
        if (next) {
            if (autoSaveOnMark && !store.isExported(it.id)) {
                store.enqueueAutoSave(it.id, false);
                triggerAutoSaveQueue(false);
            }
        } else {
            store.removeFromAutoSaveQueue(it.id);
            store.clearAutoSaveFailed(it.id);
        }
        if (burstAnchor instanceof FrameLayout && next) {
            FrameLayout fl = (FrameLayout) burstAnchor;
            TextView pop = tv("♥", 36, ACCENT);
            fl.addView(pop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            pop.setScaleX(0.4f);
            pop.setScaleY(0.4f);
            pop.animate().scaleX(1.25f).scaleY(1.25f).alpha(0f).setDuration(260)
                    .setInterpolator(SPRING_POP)
                    .withEndAction(() -> fl.removeView(pop)).start();
        }
        updateChipLabels();
        if (viewerItem != null && viewerItem.id.equals(it.id)) {
            styleViewerLike(next);
            viewerLike.animate().cancel();
            viewerLike.setScaleX(0.95f);
            viewerLike.setScaleY(0.95f);
            viewerLike.animate().scaleX(1f).scaleY(1f).setDuration(140).setInterpolator(SPRING_POP).start();
        }
        if (onlyMarked && !next) rebuildDisplay();
        else adapter.notifyDataSetChanged();
    }

    private void styleViewerLike(boolean marked) {
        viewerLike.setText(marked ? "♥  Marked" : "♡  Mark");
        Drawable bg = marked ? gradient(26, ACCENT, ACCENT2) : rounded(SURFACE2, 26);
        viewerLike.setBackground(ripple(bg, 26));
        viewerLike.setTextColor(Color.WHITE);
    }

    // --------------------------------------------------------- Full-screen Viewer (Shared-Element Hero Transition)
    private void buildViewer() {
        viewerLayer = new FrameLayout(this);
        viewerLayer.setVisibility(View.GONE);

        viewerScrim = new View(this);
        viewerScrim.setBackgroundColor(0xF507070b);
        viewerScrim.setOnClickListener(v -> closeViewer());
        viewerLayer.addView(viewerScrim, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        viewerBox = new LinearLayout(this);
        viewerBox.setOrientation(LinearLayout.VERTICAL);
        viewerBox.setPadding(dp(14), dp(14), dp(14), dp(18));
        viewerBox.setGravity(Gravity.CENTER_HORIZONTAL);
        viewerBox.setClipChildren(false);
        viewerBox.setClipToPadding(false);
        viewerBox.setOnClickListener(v -> {});

        // Top bar: quality badge on left, Save + Close on top-right
        viewerTopBar = new LinearLayout(this);
        viewerTopBar.setGravity(Gravity.CENTER_VERTICAL);
        viewerTopBar.setPadding(0, 0, 0, dp(10));

        viewerQuality = tv("本地 WebP", 11.5f, MUTED);
        viewerQuality.setBackground(rounded(SURFACE, 14));
        viewerQuality.setPadding(dp(10), dp(5), dp(10), dp(5));
        viewerTopBar.addView(viewerQuality, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View spacer = new View(this);
        viewerTopBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView saveBtn = pill("Save", SURFACE2, TEXT, () -> {
            if (viewerItem != null) {
                String kind = FeedStore.saveToGallery(this, store, viewerItem);
                Toast.makeText(this, kind != null ? ("Saved " + kind + " to Pictures/AnimitRemote") : "Save failed", Toast.LENGTH_SHORT).show();
            }
        });
        TextView closeBtn = pill("✕ Close", SURFACE2, TEXT, this::closeViewer);
        addChip(viewerTopBar, saveBtn);
        viewerTopBar.addView(closeBtn);
        viewerBox.addView(viewerTopBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Center: Pinch-to-zoom & pan ImageView (hero animated + single-tap immersive toggle)
        viewerImg = new ZoomImageView(this);
        viewerImg.setOnZoomHaptic(() -> {
            if (haptics != null) haptics.tick(viewerImg);
        });
        viewerImg.setOnSingleTap(this::toggleViewerChrome);
        roundClip(viewerImg, 12);
        viewerBox.addView(viewerImg, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom metadata + big thumb-friendly Mark button
        viewerBottomArea = new LinearLayout(this);
        viewerBottomArea.setOrientation(LinearLayout.VERTICAL);

        viewerMeta = tv("", 11f, MUTED);
        viewerMeta.setPadding(dp(2), dp(8), dp(2), dp(2));
        viewerBottomArea.addView(viewerMeta, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerCap = tv("", 12f, TEXT);
        viewerCap.setMaxLines(2);
        viewerCap.setPadding(dp(2), 0, dp(2), 0);
        viewerBottomArea.addView(viewerCap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerHf = tv("", 11f, ACCENT2);
        viewerHf.setMaxLines(1);
        viewerHf.setPadding(dp(2), dp(4), dp(2), dp(10));
        viewerHf.setOnClickListener(v -> {
            if (viewerItem != null && viewerItem.hasHfArchive()) {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("hf_shard", viewerItem.hfPointer()));
                Toast.makeText(this, "Copied HF shard pointer", Toast.LENGTH_SHORT).show();
            }
        });
        viewerBottomArea.addView(viewerHf, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerLike = tv("♡  Mark", 16f, Color.WHITE);
        viewerLike.setTypeface(Typeface.DEFAULT_BOLD);
        viewerLike.setGravity(Gravity.CENTER);
        viewerLike.setPadding(dp(20), dp(14), dp(20), dp(14));
        viewerLike.setOnClickListener(v -> {
            if (viewerItem != null) toggleMark(viewerItem, null);
        });
        pressable(viewerLike);
        styleViewerLike(false);
        LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        markLp.topMargin = dp(2);
        viewerBottomArea.addView(viewerLike, markLp);

        viewerBox.addView(viewerBottomArea, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerLayer.addView(viewerBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootFrame.addView(viewerLayer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private Bitmap extractThumbBitmap(FeedItem it, View srcCell) {
        if (srcCell != null && srcCell.getTag() instanceof CellHolder) {
            Drawable d = ((CellHolder) srcCell.getTag()).iv.getDrawable();
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled()) return b;
            }
        }
        Bitmap c = store.getCached(it.id + "@" + lastTileW);
        return (c != null && !c.isRecycled()) ? c : null;
    }

    private void toggleViewerChrome() {
        if (viewerClosing || viewerLayer.getVisibility() != View.VISIBLE) return;
        viewerChromeHidden = !viewerChromeHidden;
        if (haptics != null) haptics.tick(viewerImg);
        viewerTopBar.animate().cancel();
        viewerBottomArea.animate().cancel();
        if (viewerChromeHidden) {
            viewerTopBar.animate().alpha(0f).translationY(-dp(16)).setDuration(135).setInterpolator(EASE_IN)
                    .withEndAction(() -> viewerTopBar.setVisibility(View.INVISIBLE)).start();
            viewerBottomArea.animate().alpha(0f).translationY(dp(20)).setDuration(135).setInterpolator(EASE_IN)
                    .withEndAction(() -> viewerBottomArea.setVisibility(View.INVISIBLE)).start();
        } else {
            viewerTopBar.setVisibility(View.VISIBLE);
            viewerBottomArea.setVisibility(View.VISIBLE);
            viewerTopBar.animate().alpha(1f).translationY(0f).setDuration(145).setInterpolator(EASE_OUT).start();
            viewerBottomArea.animate().alpha(1f).translationY(0f).setDuration(145).setInterpolator(EASE_OUT).start();
        }
    }

    private View findVisibleCellFor(FeedItem target) {
        if (list == null || target == null) return null;
        int n = list.getChildCount();
        for (int i = 0; i < n; i++) {
            View row = list.getChildAt(i);
            if (!(row instanceof LinearLayout)) continue;
            LinearLayout ll = (LinearLayout) row;
            for (int c = 0; c < ll.getChildCount(); c++) {
                View cell = ll.getChildAt(c);
                if (cell.getTag() instanceof CellHolder && ((CellHolder) cell.getTag()).item == target) {
                    return cell;
                }
            }
        }
        return null;
    }

    private void bindViewerMetadataAndFetch(FeedItem it, View srcCell) {
        store.markSeen(it.id);
        store.flushSeenAsync();
        viewerItem = it;
        if (srcCell != null && srcCell.getTag() instanceof CellHolder && ((CellHolder) srcCell.getTag()).item == it) {
            viewerIndex = ((CellHolder) srcCell.getTag()).itemIndex;
        } else if (viewerIndex < 0 || viewerIndex >= displayItems.size() || displayItems.get(viewerIndex) != it) {
            viewerIndex = displayItems.indexOf(it);
        }

        Bitmap instantBmp = extractThumbBitmap(it, srcCell);
        if (instantBmp != null) {
            viewerImg.setBitmapReset(instantBmp);
        } else {
            viewerImg.resetZoom();
            viewerImg.setImageDrawable(tilePlaceholder);
        }

        String posTag = (viewerIndex >= 0 ? ((viewerIndex + 1) + "/" + displayItems.size() + " · ") : "");
        String criticTag = it.keepScore >= 0f
                ? String.format(java.util.Locale.US, " · ★ %.2f", it.keepScore)
                : "";
        viewerMeta.setText(posTag + "#" + it.seq + " · " + it.width + "×" + it.height + " · " + it.shortModel() + criticTag + " · 左右滑切图");
        viewerCap.setText(it.attrsSummary.isEmpty() ? it.prompt : it.attrsSummary);
        viewerHf.setText(it.hasHfArchive() ? ("HF: " + it.hfPointer()) : ("Archive: " + it.archiveState));
        viewerHf.setVisibility(View.VISIBLE);

        boolean hqReady = store.hasHqFile(it);
        viewerQuality.setText(hqReady ? "HQ 缓存加载中…" : (it.hasHfArchive() ? "HF 高清拉取中…" : (it.pngAvailable ? "原图拉取中…" : "本地 WebP")));
        viewerQuality.setTextColor(MUTED);
        styleViewerLike(it.marked);

        // 1. Upgrade to full local WebP on dedicated viewer thread (never blocked by grid prefetch!)
        if (!hqReady && store.hasLocalFile(it)) {
            viewerDecodeExec.execute(() -> {
                if (viewerItem != it) return;
                Bitmap full = store.decodeFull(it);
                if (full != null) ui.post(() -> {
                    if (viewerItem == it && !store.hasHqFile(it)) {
                        viewerImg.setBitmapKeepZoom(full);
                    }
                });
            });
        }

        // 2. Fetch HQ original from HF (or cache / LAN .16 PNG) and prefetch next photo in background
        final int curIdx = viewerIndex;
        hqFetcher.fetchAsync(it, sync.getServerUrl(), new HqFetcher.Callback() {
            @Override public void onStatus(String itemId, String statusText) {
                ui.post(() -> {
                    if (viewerItem != null && viewerItem.id.equals(itemId)) {
                        viewerQuality.setText(statusText);
                        viewerQuality.setTextColor(0xFFffc14d);
                    }
                });
            }

            @Override public void onLoaded(String itemId, Bitmap bitmap, String badgeText) {
                ui.post(() -> {
                    if (viewerItem != null && viewerItem.id.equals(itemId)) {
                        viewerImg.setBitmapKeepZoom(bitmap);
                        viewerQuality.setText("✓ " + badgeText);
                        viewerQuality.setTextColor(0xFF5be3a0);
                        viewerQuality.animate().cancel();
                        viewerQuality.setScaleX(0.92f);
                        viewerQuality.setScaleY(0.92f);
                        viewerQuality.animate().scaleX(1f).scaleY(1f).setDuration(140).setInterpolator(SPRING_POP).start();
                        // Preload next photo's HF HQ silently so swiping left is instant!
                        if (curIdx >= 0 && curIdx + 1 < displayItems.size()) {
                            hqFetcher.prefetchAsync(displayItems.get(curIdx + 1), sync.getServerUrl());
                        }
                    }
                });
            }

            @Override public void onFailed(String itemId, String reasonText) {
                ui.post(() -> {
                    if (viewerItem != null && viewerItem.id.equals(itemId)) {
                        viewerQuality.setText(reasonText);
                        viewerQuality.setTextColor(MUTED);
                        if (curIdx >= 0 && curIdx + 1 < displayItems.size()) {
                            hqFetcher.prefetchAsync(displayItems.get(curIdx + 1), sync.getServerUrl());
                        }
                    }
                });
            }
        });
    }

    private void stepViewer(int delta) {
        if (viewerClosing || viewerIndex < 0) return;
        int nextIdx = viewerIndex + delta;
        if (nextIdx < 0 || nextIdx >= displayItems.size()) {
            if (haptics != null) haptics.paperSnapBack();
            resetViewerDragTransform(true);
            return;
        }
        final FeedItem nextIt = displayItems.get(nextIdx);
        final float w = Math.max(dp(260), viewerImg.getWidth());
        final float exitX = delta > 0 ? -w * 0.92f : w * 0.92f;
        final float enterX = delta > 0 ? w * 0.38f : -w * 0.38f;

        if (haptics != null) haptics.pageFlip();
        hqFetcher.cancelAll();
        viewerImg.animate().cancel();
        viewerImg.animate()
                .translationX(exitX).scaleX(0.92f).scaleY(0.92f).alpha(0.15f)
                .setDuration(95).setInterpolator(EASE_IN).withLayer()
                .withEndAction(() -> {
                    if (viewerClosing || viewerLayer.getVisibility() != View.VISIBLE) return;
                    View cell = findVisibleCellFor(nextIt);
                    viewerSourceCell = cell;
                    bindViewerMetadataAndFetch(nextIt, cell);
                    viewerImg.setTranslationX(enterX);
                    viewerImg.setTranslationY(0f);
                    viewerImg.setScaleX(0.95f);
                    viewerImg.setScaleY(0.95f);
                    viewerImg.setAlpha(0.25f);
                    viewerImg.animate()
                            .translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(145).setInterpolator(EASE_OUT).withLayer().start();
                }).start();
    }

    private void openViewer(FeedItem it, View srcCell) {
        viewerClosing = false;
        viewerChromeHidden = false;
        viewerSourceCell = srcCell;
        if (haptics != null) haptics.openDetail(srcCell);

        viewerImg.animate().cancel();
        viewerScrim.animate().cancel();
        viewerTopBar.animate().cancel();
        viewerBottomArea.animate().cancel();
        viewerImg.setAlpha(1f);
        viewerTopBar.setVisibility(View.VISIBLE);
        viewerBottomArea.setVisibility(View.VISIBLE);

        bindViewerMetadataAndFetch(it, srcCell);

        final int[] srcLoc = new int[2];
        final int srcW, srcH;
        final boolean hasHero = (srcCell != null && srcCell.getWidth() > 0 && srcCell.getHeight() > 0);
        if (hasHero) {
            srcCell.getLocationInWindow(srcLoc);
            srcW = srcCell.getWidth();
            srcH = srcCell.getHeight();
        } else {
            srcW = 0;
            srcH = 0;
        }

        viewerLayer.setAlpha(1f);
        viewerLayer.setVisibility(View.VISIBLE);
        viewerScrim.setAlpha(0f);
        viewerTopBar.setAlpha(0f);
        viewerTopBar.setTranslationY(-dp(14));
        viewerBottomArea.setAlpha(0f);
        viewerBottomArea.setTranslationY(dp(20));

        viewerImg.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                viewerImg.getViewTreeObserver().removeOnPreDrawListener(this);
                int dstW = viewerImg.getWidth();
                int dstH = viewerImg.getHeight();
                if (hasHero && dstW > 0 && dstH > 0) {
                    int[] dstLoc = new int[2];
                    viewerImg.getLocationInWindow(dstLoc);
                    float ratio = Math.min(2.0f, Math.max(0.5f, it.ratio()));
                    float fitW = dstW, fitH = dstW * ratio;
                    if (fitH > dstH) {
                        fitH = dstH;
                        fitW = dstH / ratio;
                    }
                    float scale = Math.max(0.15f, Math.min(1f, Math.min(srcW / Math.max(1f, fitW), srcH / Math.max(1f, fitH))));
                    float srcCx = srcLoc[0] + srcW * 0.5f;
                    float srcCy = srcLoc[1] + srcH * 0.5f;
                    float dstCx = dstLoc[0] + dstW * 0.5f;
                    float dstCy = dstLoc[1] + dstH * 0.5f;

                    viewerImg.setPivotX(dstW * 0.5f);
                    viewerImg.setPivotY(dstH * 0.5f);
                    viewerImg.setScaleX(scale);
                    viewerImg.setScaleY(scale);
                    viewerImg.setTranslationX(srcCx - dstCx);
                    viewerImg.setTranslationY(srcCy - dstCy);
                } else {
                    viewerImg.setScaleX(0.9f);
                    viewerImg.setScaleY(0.9f);
                    viewerImg.setTranslationX(0f);
                    viewerImg.setTranslationY(dp(16));
                    viewerImg.setAlpha(0f);
                }

                viewerScrim.animate().alpha(1f).setDuration(175).setInterpolator(EASE_OUT).start();
                viewerImg.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).alpha(1f)
                        .setDuration(195).setInterpolator(EASE_OUT).withLayer().start();
                viewerTopBar.animate().alpha(1f).translationY(0f)
                        .setDuration(155).setStartDelay(25).setInterpolator(EASE_OUT).start();
                viewerBottomArea.animate().alpha(1f).translationY(0f)
                        .setDuration(165).setStartDelay(25).setInterpolator(EASE_OUT).start();
                return true;
            }
        });
    }

    private void closeViewer() {
        closeViewer(false);
    }

    private void closeViewer(boolean fromDrag) {
        if (viewerClosing || viewerLayer.getVisibility() != View.VISIBLE) return;
        viewerClosing = true;
        if (haptics != null) haptics.paperDismiss();
        if (hqFetcher != null) hqFetcher.cancelAll();
        viewerImg.resetZoom();

        viewerTopBar.animate().cancel();
        viewerBottomArea.animate().cancel();
        viewerScrim.animate().cancel();
        viewerImg.animate().cancel();

        viewerTopBar.animate().alpha(0f).translationY(-dp(10)).setDuration(105).setInterpolator(EASE_IN).start();
        viewerBottomArea.animate().alpha(0f).translationY(dp(14)).setDuration(105).setInterpolator(EASE_IN).start();
        viewerScrim.animate().alpha(0f).setDuration(145).setInterpolator(EASE_IN).start();

        boolean heroBack = false;
        View sc = viewerSourceCell;
        if (sc != null && sc.isAttachedToWindow() && sc.getWidth() > 0 && sc.getTag() instanceof CellHolder
                && ((CellHolder) sc.getTag()).item == viewerItem && viewerImg.getWidth() > 0 && viewerImg.getHeight() > 0) {
            int[] srcLoc = new int[2];
            int[] dstLoc = new int[2];
            sc.getLocationInWindow(srcLoc);
            viewerImg.getLocationInWindow(dstLoc);
            // Undo current translation to get resting center of viewerImg
            float restCx = dstLoc[0] - viewerImg.getTranslationX() + viewerImg.getWidth() * 0.5f;
            float restCy = dstLoc[1] - viewerImg.getTranslationY() + viewerImg.getHeight() * 0.5f;
            float srcCx = srcLoc[0] + sc.getWidth() * 0.5f;
            float srcCy = srcLoc[1] + sc.getHeight() * 0.5f;

            float ratio = viewerItem != null ? Math.min(2.0f, Math.max(0.5f, viewerItem.ratio())) : 1.33f;
            float fitW = viewerImg.getWidth(), fitH = fitW * ratio;
            if (fitH > viewerImg.getHeight()) {
                fitH = viewerImg.getHeight();
                fitW = fitH / ratio;
            }
            float targetScale = Math.max(0.15f, Math.min(1f, Math.min(sc.getWidth() / Math.max(1f, fitW), sc.getHeight() / Math.max(1f, fitH))));
            viewerImg.setPivotX(viewerImg.getWidth() * 0.5f);
            viewerImg.setPivotY(viewerImg.getHeight() * 0.5f);
            viewerImg.animate()
                    .translationX(srcCx - restCx)
                    .translationY(srcCy - restCy)
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .alpha(0.15f)
                    .setDuration(155)
                    .setInterpolator(EASE_IN)
                    .withLayer()
                    .withEndAction(this::finishCloseViewer)
                    .start();
            heroBack = true;
        }
        if (!heroBack) {
            viewerImg.animate()
                    .scaleX(0.88f).scaleY(0.88f)
                    .translationY(viewerImg.getTranslationY() + dp(28))
                    .alpha(0f)
                    .setDuration(135)
                    .setInterpolator(EASE_IN)
                    .withLayer()
                    .withEndAction(this::finishCloseViewer)
                    .start();
        }
    }

    private void finishCloseViewer() {
        viewerLayer.setVisibility(View.GONE);
        viewerImg.setTranslationX(0f);
        viewerImg.setTranslationY(0f);
        viewerImg.setScaleX(1f);
        viewerImg.setScaleY(1f);
        viewerImg.setAlpha(1f);
        viewerImg.resetZoom();
        viewerItem = null;
        viewerSourceCell = null;
        viewerClosing = false;
    }

    private void resetViewerDragTransform(boolean animate) {
        if (animate) {
            viewerImg.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f)
                    .setDuration(140).setInterpolator(EASE_OUT).start();
            viewerScrim.animate().alpha(1f).setDuration(140).setInterpolator(EASE_OUT).start();
            if (!viewerChromeHidden) {
                viewerTopBar.animate().alpha(1f).setDuration(130).setInterpolator(EASE_OUT).start();
                viewerBottomArea.animate().alpha(1f).setDuration(130).setInterpolator(EASE_OUT).start();
            }
        } else {
            viewerImg.setTranslationX(0f);
            viewerImg.setTranslationY(0f);
            viewerImg.setScaleX(1f);
            viewerImg.setScaleY(1f);
            viewerScrim.setAlpha(1f);
            if (!viewerChromeHidden) {
                viewerTopBar.setAlpha(1f);
                viewerBottomArea.setAlpha(1f);
            }
        }
    }

    private boolean viewerDrag(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragX0 = ev.getRawX();
                dragY0 = ev.getRawY();
                lastPaperTickY = dragY0;
                lastPaperTickX = dragX0;
                lastPaperTickMs = 0L;
                dragMode = 0;
                dragging = true;
                dragActive = false;
                passedDismissThreshold = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) break;
                float dx = ev.getRawX() - dragX0;
                float dy = ev.getRawY() - dragY0;
                if (dragMode == 0) {
                    if (dy > dp(16) && dy > Math.abs(dx) * 1.15f) {
                        dragMode = 1;
                        dragActive = true;
                        lastPaperTickY = ev.getRawY();
                        lastPaperTickMs = System.currentTimeMillis();
                        if (haptics != null) haptics.paperFriction(0f);
                    } else if (Math.abs(dx) > dp(16) && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        dragMode = 2;
                        dragActive = true;
                        lastPaperTickX = ev.getRawX();
                        lastPaperTickMs = System.currentTimeMillis();
                    }
                }
                if (dragMode == 1) {
                    float posDy = Math.max(0f, dy);
                    float prog = Math.min(1f, posDy / dp(320));
                    float sc = 1f - prog * 0.22f;
                    viewerImg.setTranslationX(dx * 0.45f);
                    viewerImg.setTranslationY(posDy);
                    viewerImg.setScaleX(sc);
                    viewerImg.setScaleY(sc);
                    viewerScrim.setAlpha(Math.max(0.12f, 1f - prog * 0.85f));
                    if (!viewerChromeHidden) {
                        float chromeAlpha = Math.max(0f, 1f - posDy / dp(110));
                        viewerTopBar.setAlpha(chromeAlpha);
                        viewerBottomArea.setAlpha(chromeAlpha);
                    }
                    boolean over = posDy > dp(90);
                    long now = System.currentTimeMillis();
                    if (over != passedDismissThreshold) {
                        passedDismissThreshold = over;
                        lastPaperTickY = ev.getRawY();
                        lastPaperTickMs = now;
                        if (haptics != null) haptics.paperDetent();
                    } else if (Math.abs(ev.getRawY() - lastPaperTickY) >= dp(20) && (now - lastPaperTickMs) >= 26L) {
                        lastPaperTickY = ev.getRawY();
                        lastPaperTickMs = now;
                        if (haptics != null) haptics.paperFriction(prog);
                    }
                    return true;
                } else if (dragMode == 2) {
                    boolean atStart = (viewerIndex <= 0 && dx > 0);
                    boolean atEnd = (viewerIndex >= displayItems.size() - 1 && dx < 0);
                    float effDx = (atStart || atEnd) ? (dx * 0.26f) : dx;
                    float prog = Math.min(1f, Math.abs(effDx) / dp(280));
                    viewerImg.setTranslationX(effDx);
                    viewerImg.setScaleX(1f - prog * 0.06f);
                    viewerImg.setScaleY(1f - prog * 0.06f);
                    long now = System.currentTimeMillis();
                    if (!atStart && !atEnd && Math.abs(ev.getRawX() - lastPaperTickX) >= dp(28) && (now - lastPaperTickMs) >= 32L) {
                        lastPaperTickX = ev.getRawX();
                        lastPaperTickMs = now;
                        if (haptics != null) haptics.paperFriction(prog);
                    }
                    return true;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragActive) {
                    int mode = dragMode;
                    float dxEnd = ev.getRawX() - dragX0;
                    float dyEnd = ev.getRawY() - dragY0;
                    dragging = false;
                    dragActive = false;
                    dragMode = 0;
                    passedDismissThreshold = false;
                    if (mode == 1) {
                        if (dyEnd > dp(90)) closeViewer(true);
                        else {
                            if (haptics != null) haptics.paperSnapBack();
                            resetViewerDragTransform(true);
                        }
                    } else if (mode == 2) {
                        if (dxEnd < -dp(72)) stepViewer(+1);
                        else if (dxEnd > dp(72)) stepViewer(-1);
                        else {
                            if (haptics != null) haptics.paperSnapBack();
                            resetViewerDragTransform(true);
                        }
                    }
                    return true;
                }
                dragging = false;
                dragMode = 0;
                break;
        }
        return false;
    }

    // --------------------------------------------------------- Settings Drawer
    private void buildSettings() {
        settingsLayer = new FrameLayout(this);
        settingsLayer.setBackgroundColor(0xBB000000);
        settingsLayer.setVisibility(View.GONE);
        settingsLayer.setOnClickListener(v -> closeSettings());

        LinearLayout sheet = new LinearLayout(this);
        settingsSheet = sheet;
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(rounded(SURFACE, 18));
        sheet.setPadding(dp(18), dp(16), dp(18), dp(22));
        sheet.setOnClickListener(v -> {});

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView stTitle = tv("Settings & Sync", 17, TEXT);
        stTitle.setTypeface(Typeface.DEFAULT_BOLD);
        top.addView(stTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(pill("Done", SURFACE2, TEXT, this::closeSettings));
        sheet.addView(top);

        ScrollView scroll = new ScrollView(this);
        settingsBody = new LinearLayout(this);
        settingsBody.setOrientation(LinearLayout.VERTICAL);
        settingsBody.setPadding(0, dp(12), 0, 0);

        // Server URL
        settingsBody.addView(tv("Feed Server URL (Box .16)", 12, MUTED));
        EditText urlIn = new EditText(this);
        urlIn.setText(sync.getServerUrl());
        urlIn.setTextColor(TEXT);
        urlIn.setBackground(rounded(SURFACE2, 10));
        urlIn.setPadding(dp(12), dp(10), dp(12), dp(10));
        LinearLayout.LayoutParams ulp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ulp.topMargin = dp(6);
        ulp.bottomMargin = dp(10);
        settingsBody.addView(urlIn, ulp);

        LinearLayout btnRow1 = new LinearLayout(this);
        TextView testSyncBtn = pill("Save & Sync Now", ACCENT, Color.WHITE, () -> {
            String nu = SyncManager.normUrl(urlIn.getText().toString());
            prefs.edit().putString("server_url", nu).apply();
            sync.setServerUrl(nu);
            sync.syncNow(true);
            Toast.makeText(this, "Syncing from " + nu, Toast.LENGTH_SHORT).show();
        });
        TextView webBtn = pill("Open Web Studio", SURFACE2, TEXT, () -> {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(sync.getServerUrl() + "/")));
            } catch (Exception e) {
                Toast.makeText(this, "Cannot open browser", Toast.LENGTH_SHORT).show();
            }
        });
        addChip(btnRow1, testSyncBtn);
        btnRow1.addView(webBtn);
        settingsBody.addView(btnRow1);

        // Cache usage
        TextView ch = tv("Local Rolling WebP Cache (8 GB max)", 12, MUTED);
        ch.setPadding(0, dp(18), 0, dp(4));
        settingsBody.addView(ch);
        cacheLabel = tv("", 12.5f, TEXT);
        settingsBody.addView(cacheLabel);
        cacheBar = new GradientBar(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(8));
        blp.topMargin = dp(6);
        blp.bottomMargin = dp(10);
        settingsBody.addView(cacheBar, blp);

        LinearLayout cacheBtns = new LinearLayout(this);
        TextView clearBtn = pill("Clear Non-Marked Cache", SURFACE2, 0xFFfca5a5, () -> {
            int rem = store.clearUnmarkedCache();
            Toast.makeText(this, "Removed " + rem + " cached images", Toast.LENGTH_SHORT).show();
            rebuildDisplay();
            updateStatusLine();
        });
        TextView resetSeenBtn = pill("Reset Seen History", SURFACE2, TEXT, () -> {
            store.clearSeen();
            rebuildDisplay();
            updateStatusLine();
            Toast.makeText(this, "Seen history cleared", Toast.LENGTH_SHORT).show();
        });
        addChip(cacheBtns, clearBtn);
        cacheBtns.addView(resetSeenBtn);
        settingsBody.addView(cacheBtns, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Auto-save HQ on Mark (default ON, persistent FIFO queue + failed retry log)
        TextView ash = tv("Mark 后自动超分 & 存相册（优先 HF 高清 → Box #5 2×超分，失败可一键重试）", 12, MUTED);
        ash.setPadding(0, dp(16), 0, dp(6));
        settingsBody.addView(ash);
        LinearLayout asRow = new LinearLayout(this);
        asRow.setGravity(Gravity.CENTER_VERTICAL);
        autoSaveBtn = pill("自动存图: 开", SURFACE2, Color.WHITE, () -> {
            autoSaveOnMark = !autoSaveOnMark;
            prefs.edit().putBoolean("auto_save_on_mark", autoSaveOnMark).apply();
            updateAutoSaveUi();
            if (autoSaveOnMark && store.autoSaveQueueSize() > 0) {
                triggerAutoSaveQueue(false);
            }
        });
        autoSrBtn = pill("自动 2×超分: 开", SURFACE2, Color.WHITE, () -> {
            autoSrOnMark = !autoSrOnMark;
            prefs.edit().putBoolean("auto_sr_on_mark", autoSrOnMark).apply();
            updateAutoSaveUi();
        });
        addChip(asRow, autoSaveBtn);
        asRow.addView(autoSrBtn);
        settingsBody.addView(asRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        autoSaveInfoTv = tv("", 11.5f, MUTED);
        autoSaveInfoTv.setPadding(dp(2), dp(5), dp(2), dp(2));
        settingsBody.addView(autoSaveInfoTv);

        // SR Server URL (Box #5 .18 PiSA-SR)
        TextView srh = tv("SR 超分服务地址 (Box #5 .18)", 11.5f, MUTED);
        srh.setPadding(0, dp(8), 0, dp(4));
        settingsBody.addView(srh);
        LinearLayout srUrlRow = new LinearLayout(this);
        srUrlRow.setGravity(Gravity.CENTER_VERTICAL);
        EditText srUrlIn = new EditText(this);
        srUrlIn.setText(srServerUrl);
        srUrlIn.setTextColor(TEXT);
        srUrlIn.setTextSize(13f);
        srUrlIn.setSingleLine(true);
        srUrlIn.setBackground(rounded(SURFACE2, 10));
        srUrlIn.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams srlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        srlp.rightMargin = dp(8);
        srUrlRow.addView(srUrlIn, srlp);
        TextView srSaveBtn = pill("保存/测速", SURFACE2, TEXT, () -> {
            srServerUrl = SrClient.normUrl(srUrlIn.getText().toString());
            srUrlIn.setText(srServerUrl);
            prefs.edit().putString("sr_server_url", srServerUrl).apply();
            SrClient.checkHealthAsync(srServerUrl, (ok, msg) -> ui.post(() ->
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show()
            ));
        });
        srUrlRow.addView(srSaveBtn);
        settingsBody.addView(srUrlRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout failBtns = new LinearLayout(this);
        failBtns.setPadding(0, dp(6), 0, 0);
        retryFailedBtn = pill("↻ 一键重试失败项", 0xFF7c2d12, 0xFFfde68a, this::retryFailedAutoSaves);
        clearFailedBtn = pill("清空失败记录", SURFACE2, MUTED, () -> {
            store.clearAllAutoSaveFailed();
            updateChipLabels();
            updateStatusLine();
        });
        addChip(failBtns, retryFailedBtn);
        failBtns.addView(clearFailedBtn);
        settingsBody.addView(failBtns, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        autoSaveFailedListTv = tv("", 11f, 0xFFfca5a5);
        autoSaveFailedListTv.setPadding(dp(2), dp(6), dp(2), 0);
        autoSaveFailedListTv.setMaxLines(6);
        settingsBody.addView(autoSaveFailedListTv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        updateAutoSaveUi();

        // Haptic strength level (LRA)
        TextView hh = tv("线性马达触感强度", 12, MUTED);
        hh.setPadding(0, dp(16), 0, dp(6));
        settingsBody.addView(hh);
        LinearLayout hapRow = new LinearLayout(this);
        String[] hLabels = new String[]{"轻", "标准", "强"};
        hapticBtns = new TextView[3];
        for (int i = 0; i < 3; i++) {
            final int lvl = i;
            TextView hb = pill(hLabels[i], SURFACE2, TEXT, () -> {
                prefs.edit().putInt("haptic_level", lvl).apply();
                if (haptics != null) {
                    haptics.setLevel(lvl);
                    haptics.markSwitch(null, true);
                }
                updateHapticButtons();
            });
            hapticBtns[i] = hb;
            addChip(hapRow, hb);
        }
        updateHapticButtons();
        settingsBody.addView(hapRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Remote worker & Preference-weighted sampling control (.16)
        TextView rh = tv("Remote 24h Worker & 偏好加权 (.16)", 12, MUTED);
        rh.setPadding(0, dp(18), 0, dp(6));
        settingsBody.addView(rh);
        LinearLayout remRow = new LinearLayout(this);
        workerBtn = pill(remoteWorkerRunning ? "Stop .16 Worker" : "Start .16 Worker", SURFACE2, TEXT, () -> {
            sync.toggleWorkerAsync(!remoteWorkerRunning, () -> ui.post(this::updateStatusLine));
        });
        prefBtn = pill("偏好加权: 关", SURFACE2, TEXT, () -> {
            boolean next = !remotePrefEnabled;
            sync.setPreferenceEnabledAsync(next, (ok, en, sum) -> ui.post(() -> {
                remotePrefEnabled = en;
                updatePrefButton();
                Toast.makeText(MainActivity.this, ok ? ("偏好加权已" + (en ? "开启：" : "关闭：") + sum) : sum, Toast.LENGTH_SHORT).show();
            }));
        });
        addChip(remRow, workerBtn);
        remRow.addView(prefBtn);
        settingsBody.addView(remRow, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(settingsBody);
        sheet.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        slp.leftMargin = dp(8);
        slp.rightMargin = dp(8);
        slp.bottomMargin = dp(8);
        settingsLayer.addView(sheet, slp);
        rootFrame.addView(settingsLayer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void updateAutoSaveUi() {
        int q = store.autoSaveQueueSize();
        int fc = store.autoSaveFailedCount();
        if (autoSaveBtn != null) {
            autoSaveBtn.setText(autoSaveOnMark ? "自动存图: 开" : "自动存图: 关");
            autoSaveBtn.setBackground(ripple(autoSaveOnMark ? rounded(0xFF059669, 20) : rounded(SURFACE2, 20), 20));
            autoSaveBtn.setTextColor(autoSaveOnMark ? Color.WHITE : TEXT);
        }
        if (autoSrBtn != null) {
            autoSrBtn.setText(autoSrOnMark ? "自动 2×超分: 开" : "自动 2×超分: 关");
            autoSrBtn.setBackground(ripple(autoSrOnMark ? gradient(20, ACCENT, ACCENT2) : rounded(SURFACE2, 20), 20));
            autoSrBtn.setTextColor(autoSrOnMark ? Color.WHITE : TEXT);
        }
        if (autoSaveInfoTv != null) {
            if (q > 0 && fc > 0) autoSaveInfoTv.setText("队列 " + q + " · 失败 " + fc);
            else if (q > 0) autoSaveInfoTv.setText("队列待存 " + q + " 张");
            else if (fc > 0) autoSaveInfoTv.setText("失败待重试 " + fc + " 张");
            else autoSaveInfoTv.setText("队列空闲");
        }
        if (retryFailedBtn != null) {
            retryFailedBtn.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
            retryFailedBtn.setText("↻ 一键重试 (" + fc + ")");
        }
        if (clearFailedBtn != null) {
            clearFailedBtn.setVisibility(fc > 0 ? View.VISIBLE : View.GONE);
        }
        if (autoSaveFailedListTv != null && settingsLayer != null && settingsLayer.getVisibility() == View.VISIBLE) {
            if (fc == 0) {
                autoSaveFailedListTv.setVisibility(View.GONE);
            } else {
                java.util.Map<String, String> failed = store.snapshotAutoSaveFailed();
                StringBuilder sb = new StringBuilder();
                int shown = 0;
                for (java.util.Map.Entry<String, String> e : failed.entrySet()) {
                    if (shown >= 6) {
                        sb.append("\n… 还有 ").append(failed.size() - shown).append(" 条");
                        break;
                    }
                    if (shown > 0) sb.append("\n");
                    FeedItem it = store.getById(e.getKey());
                    String label = it != null ? ("#" + it.seq) : e.getKey();
                    sb.append("• ").append(label).append(" · ").append(e.getValue());
                    shown++;
                }
                autoSaveFailedListTv.setText(sb.toString());
                autoSaveFailedListTv.setVisibility(View.VISIBLE);
            }
        }
    }

    private void triggerAutoSaveQueue() {
        triggerAutoSaveQueue(false);
    }

    private void triggerAutoSaveQueue(boolean allowRetryWhenOff) {
        if (!autoSaveOnMark && !allowRetryWhenOff) return;
        if (!autoSaveRunning.compareAndSet(false, true)) return;
        autoSaveExec.execute(() -> {
            int savedSr = 0;
            int savedHq = 0;
            int savedFallback = 0;
            int failedCount = 0;
            try {
                while (autoSaveOnMark || allowRetryWhenOff) {
                    List<String> snap = store.snapshotAutoSaveQueue();
                    if (snap.isEmpty()) break;
                    boolean madeProgress = false;
                    for (int i = 0; i < snap.size() && (autoSaveOnMark || allowRetryWhenOff); i++) {
                        String id = snap.get(i);
                        FeedItem it = store.getById(id);
                        if (it == null || !it.marked) {
                            store.removeFromAutoSaveQueue(id);
                            store.clearAutoSaveFailed(id);
                            madeProgress = true;
                            continue;
                        }
                        boolean isRetryItem = store.snapshotAutoSaveFailed().containsKey(id);
                        if (!isRetryItem && store.isExported(id)) {
                            store.removeFromAutoSaveQueue(id);
                            madeProgress = true;
                            continue;
                        }
                        int remaining = store.autoSaveQueueSize();
                        final String progressStr = "后台存原图 (队列 " + remaining + ")…";
                        ui.post(() -> {
                            ui.removeCallbacks(clearDoneStatusTick);
                            autoSaveDoneMsg = null;
                            autoSaveMsg = progressStr;
                            updateStatusLine();
                        });

                        // Reuse active viewer HF fetch if currently open
                        if (viewerItem != null && id.equals(viewerItem.id) && !store.hasHqFile(it)) {
                            for (int w = 0; w < 6 && !store.hasHqFile(it); w++) {
                                try { Thread.sleep(250); } catch (InterruptedException ie) { return; }
                            }
                        }

                        // 1. Attempt HQ fetch (HF Range or LAN .16 PNG)
                        boolean hadHq = store.hasHqFile(it);
                        if (!hadHq) {
                            hadHq = hqFetcher.ensureHqSync(it, sync.getServerUrl());
                        }

                        // 2. If Auto-SR is ON, send best source (HQ PNG or cached WebP) to Box #5 (.18) PiSA-SR 2x and save PNG to Gallery
                        if (autoSrOnMark) {
                            java.io.File srcFile = hadHq ? store.hqFileFor(it) : store.fileFor(it);
                            if (srcFile != null && srcFile.isFile()) {
                                final String srProg = "后台 2×超分 (队列 " + remaining + ")…";
                                ui.post(() -> {
                                    autoSaveMsg = srProg;
                                    updateStatusLine();
                                });
                                byte[] srPng = SrClient.upscale2xSync(srServerUrl, srcFile);
                                if (srPng != null) {
                                    String srSaved = FeedStore.saveBytesToGallery(MainActivity.this, it, srPng, "_sr2x", ".png", "image/png");
                                    if (srSaved != null) {
                                        store.markExported(it.id);
                                        store.clearAutoSaveFailed(id);
                                        store.removeFromAutoSaveQueue(id);
                                        savedSr++;
                                        madeProgress = true;
                                        continue;
                                    } else {
                                        store.recordAutoSaveFailed(id, "超分图写入相册失败");
                                        store.removeFromAutoSaveQueue(id);
                                        failedCount++;
                                        madeProgress = true;
                                        continue;
                                    }
                                } else {
                                    boolean alreadyExportedFallback = store.isExported(id);
                                    if (!alreadyExportedFallback) {
                                        String fbKind = FeedStore.saveToGallery(MainActivity.this, store, it);
                                        if (fbKind != null) {
                                            store.markExported(it.id);
                                            savedFallback++;
                                        }
                                    }
                                    store.recordAutoSaveFailed(id, hadHq ? "2×超分未连上(已先存原图)" : "2×超分未连上(已先存缓存)");
                                    store.removeFromAutoSaveQueue(id);
                                    failedCount++;
                                    madeProgress = true;
                                    continue;
                                }
                            } else {
                                store.recordAutoSaveFailed(id, "原图与缓存均不可用");
                                store.removeFromAutoSaveQueue(id);
                                failedCount++;
                                madeProgress = true;
                                continue;
                            }
                        }

                        // 3. Non-SR mode: save HQ if obtained, else fall back to cached WebP (and log for HQ retry)
                        if (hadHq) {
                            String savedKind = FeedStore.saveToGallery(MainActivity.this, store, it);
                            if (savedKind != null) {
                                store.markExported(it.id);
                                store.clearAutoSaveFailed(id);
                                store.removeFromAutoSaveQueue(id);
                                savedHq++;
                                madeProgress = true;
                            } else {
                                store.recordAutoSaveFailed(id, "相册写入失败");
                                store.removeFromAutoSaveQueue(id);
                                failedCount++;
                                madeProgress = true;
                            }
                        } else {
                            boolean alreadyExportedFallback = store.isExported(id);
                            String fbKind = alreadyExportedFallback ? "WebP" : FeedStore.saveToGallery(MainActivity.this, store, it);
                            if (fbKind != null) {
                                store.markExported(it.id);
                                String reason = it.hasHfArchive() ? "HF 高清未拉到(已先存缓存)" : "待归档 HF(已先存缓存)";
                                store.recordAutoSaveFailed(id, reason);
                                store.removeFromAutoSaveQueue(id);
                                savedFallback++;
                                failedCount++;
                                madeProgress = true;
                            } else {
                                store.recordAutoSaveFailed(id, "原图与缓存均不可用");
                                store.removeFromAutoSaveQueue(id);
                                failedCount++;
                                madeProgress = true;
                            }
                        }
                    }
                    if (!madeProgress) break;
                }
            } finally {
                autoSaveRunning.set(false);
                final int fSr = savedSr, fHq = savedHq, fFb = savedFallback, fFail = failedCount;
                ui.post(() -> {
                    autoSaveMsg = null;
                    if (fSr > 0 || fHq > 0 || fFb > 0 || fFail > 0) {
                        if (fFail == 0) {
                            autoSaveDoneMsg = fSr > 0 ? ("✓ 已 2×超分存图 " + fSr + " 张") : ("✓ 已自动存高清 " + fHq + " 张");
                        } else if (fSr > 0) {
                            autoSaveDoneMsg = "已超分 " + fSr + " · 待重试 " + store.autoSaveFailedCount();
                        } else if (fHq > 0) {
                            autoSaveDoneMsg = "已存高清 " + fHq + " · 待重试 " + store.autoSaveFailedCount();
                        } else {
                            autoSaveDoneMsg = "已先存底图 " + fFb + " · 待重试 " + store.autoSaveFailedCount();
                        }
                        ui.removeCallbacks(clearDoneStatusTick);
                        ui.postDelayed(clearDoneStatusTick, 4500);
                    }
                    updateChipLabels();
                    updateStatusLine();
                });
                if (autoSaveOnMark && store.autoSaveQueueSize() > 0 && (savedSr + savedHq + savedFallback + failedCount) > 0) {
                    triggerAutoSaveQueue(false);
                }
            }
        });
    }

    private void updateHapticButtons() {
        if (hapticBtns == null || haptics == null) return;
        int cur = haptics.getLevel();
        for (int i = 0; i < hapticBtns.length; i++) {
            boolean on = (i == cur);
            hapticBtns[i].setBackground(ripple(on ? gradient(20, ACCENT, ACCENT2) : rounded(SURFACE2, 20), 20));
            hapticBtns[i].setTextColor(on ? Color.WHITE : TEXT);
        }
    }

    private void updatePrefButton() {
        if (prefBtn == null) return;
        prefBtn.setText(remotePrefEnabled ? "偏好加权: 开" : "偏好加权: 关");
        prefBtn.setBackground(ripple(remotePrefEnabled ? rounded(0xFF059669, 20) : rounded(SURFACE2, 20), 20));
        prefBtn.setTextColor(remotePrefEnabled ? Color.WHITE : TEXT);
    }

    private void openSettings() {
        settingsLayer.animate().cancel();
        settingsSheet.animate().cancel();
        settingsLayer.setAlpha(0f);
        settingsLayer.setVisibility(View.VISIBLE);
        updateStatusLine();
        updateHapticButtons();
        updatePrefButton();
        sync.fetchPreferenceAsync((ok, en, sum) -> ui.post(() -> {
            if (ok) {
                remotePrefEnabled = en;
                updatePrefButton();
            }
        }));
        settingsSheet.setTranslationY(dp(44));
        settingsSheet.setAlpha(0.6f);
        settingsLayer.animate().alpha(1f).setDuration(140).setInterpolator(EASE_OUT).start();
        settingsSheet.animate().translationY(0f).alpha(1f).setDuration(165).setInterpolator(EASE_OUT).withLayer().start();
    }

    private void closeSettings() {
        settingsLayer.animate().cancel();
        settingsSheet.animate().cancel();
        settingsSheet.animate().translationY(dp(36)).alpha(0f).setDuration(125).setInterpolator(EASE_IN).withLayer().start();
        settingsLayer.animate().alpha(0f).setDuration(135).setInterpolator(EASE_IN)
                .withEndAction(() -> settingsLayer.setVisibility(View.GONE)).start();
    }
}
