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
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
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

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final ExecutorService decodePool = Executors.newFixedThreadPool(4);
    private volatile int scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private boolean pendingDataRefresh = false;
    private Drawable tilePlaceholder;
    private SharedPreferences prefs;
    private FeedStore store;
    private SyncManager sync;
    private HqFetcher hqFetcher;

    private List<FeedItem> displayItems = new ArrayList<>();
    private final HashSet<String> displayedIds = new HashSet<>();
    private boolean onlyMarked = false, shuffled = false;
    private long shuffleSeed = System.currentTimeMillis();
    private int cols = 2;
    private boolean remoteOnline = false, remoteSyncing = false, remoteWorkerRunning = false;
    private String remoteTaskName = "", syncMsg = null;

    private FrameLayout rootFrame, settingsLayer, viewerLayer;
    private ListView list;
    private FeedAdapter adapter;
    private TextView statusTv, modeChip, orderChip, layoutBtn, clearSeenChip, emptyHint;
    private PulseDot statusDot;
    private LinearLayout settingsBody, viewerBox;
    private ZoomImageView viewerImg;
    private TextView viewerCap, viewerMeta, viewerLike, viewerHf, viewerQuality;
    private FeedItem viewerItem;
    private GradientBar cacheBar;
    private TextView cacheLabel, workerBtn;
    private float dragY0;
    private boolean dragging, dragActive;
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
        String url = prefs.getString("server_url", DEFAULT_SERVER_URL);

        store = new FeedStore(this);
        sync = new SyncManager(this, store, url, this);
        hqFetcher = new HqFetcher(store);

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
    }

    @Override protected void onResume() {
        super.onResume();
        ui.removeCallbacks(autoSyncTick);
        ui.postDelayed(autoSyncTick, 30000);
        sync.syncNow(false);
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
        decodePool.shutdownNow();
        store.shutdown();
    }

    @Override public boolean dispatchTouchEvent(MotionEvent ev) {
        if (viewerLayer.getVisibility() == View.VISIBLE) {
            if (ev.getPointerCount() > 1 || (viewerImg != null && viewerImg.isZoomed())) {
                if (dragActive) {
                    viewerBox.setTranslationY(0f);
                    viewerLayer.setAlpha(1f);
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
                    x.animate().scaleX(0.93f).scaleY(0.93f).setDuration(90).setInterpolator(new DecelerateInterpolator()).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    x.animate().cancel();
                    x.animate().scaleX(1f).scaleY(1f).setDuration(240).setInterpolator(new OvershootInterpolator(2.6f)).start();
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
        if (r != null) x.setOnClickListener(v -> r.run());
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
        });
        orderChip = pill(shuffled ? "Shuffle" : "Oldest", SURFACE2, TEXT, () -> {
            shuffled = !shuffled;
            if (shuffled) shuffleSeed = System.currentTimeMillis();
            prefs.edit().putBoolean("shuffled", shuffled).apply();
            updateChipLabels();
            rebuildDisplay();
        });
        layoutBtn = pill("x" + cols, SURFACE2, TEXT, () -> setCols(cols == 3 ? 1 : cols + 1));
        clearSeenChip = pill("✓ 清已看", SURFACE2, TEXT, () -> {
            store.flushSeen();
            rebuildDisplay();
            list.setSelection(0);
            updateStatusLine();
        });

        addChip(chips, modeChip);
        addChip(chips, orderChip);
        addChip(chips, layoutBtn);
        addChip(chips, clearSeenChip);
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
                }
            }
            @Override public void onScroll(AbsListView view, int firstVisibleItem, int visibleItemCount, int totalItemCount) {
                if (onlyMarked || visibleItemCount <= 0 || displayItems.isEmpty()) return;
                int lastRow = Math.min(totalItemCount - 1, firstVisibleItem + visibleItemCount - 1);
                for (int r = Math.max(0, firstVisibleItem); r <= lastRow; r++) {
                    for (int c = 0; c < cols; c++) {
                        int idx = r * cols + c;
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
        modeChip.setBackground(ripple(onlyMarked ? rounded(0xFFd63384, 20) : gradient(20, ACCENT, ACCENT2), 20));
        orderChip.setText(shuffled ? "Shuffle" : "Oldest");
        layoutBtn.setText("x" + cols);
        if (clearSeenChip != null) {
            clearSeenChip.setVisibility(onlyMarked ? View.GONE : View.VISIBLE);
        }
    }

    private void setCols(int c) {
        c = Math.max(1, Math.min(3, c));
        if (c == cols) return;
        cols = c;
        prefs.edit().putInt("cols", cols).apply();
        updateChipLabels();
        adapter.notifyDataSetChanged();
    }

    private void rebuildDisplay() {
        displayItems = store.listFeed(onlyMarked, shuffled, shuffleSeed);
        displayedIds.clear();
        for (FeedItem it : displayItems) displayedIds.add(it.id);
        emptyHint.setVisibility(displayItems.isEmpty() ? View.VISIBLE : View.GONE);
        if (displayItems.isEmpty()) {
            if (onlyMarked) {
                emptyHint.setText("No marked favorites yet.\nDouble-tap any image or press ♥ in the viewer.");
            } else if (store.seenCount() > 0) {
                emptyHint.setText("All synced images viewed!\nWaiting for new images from Box .16… (or Reset Seen in ⚙)");
            } else {
                emptyHint.setText("No synced WebP images yet.\nConnect to LAN Wi-Fi (" + sync.getServerUrl() + ") or tap ↻.");
            }
        }
        updateChipLabels();
        adapter.notifyDataSetChanged();
    }

    private void updateStatusLine() {
        int n = store.localCount();
        long mb = store.localBytes() / (1024L * 1024L);
        String msg;
        if (syncMsg != null) {
            msg = syncMsg;
        } else if (remoteOnline) {
            msg = "LAN OK · " + n + " imgs · " + mb + " MB / 8 GB" + (remoteTaskName.isEmpty() ? "" : " · " + remoteTaskName);
        } else {
            msg = "Offline · " + n + " cached · " + mb + " MB";
        }
        statusTv.setText(msg);
        if (remoteSyncing) statusDot.set(0xFFffc14d, true, 850);
        else if (remoteOnline) statusDot.set(0xFF5be3a0, true, 2200);
        else statusDot.set(0xFFff5c5c, false, 1600);
        if (cacheBar != null) {
            cacheBar.setProgress(Math.min(1f, store.localBytes() / (float) FeedStore.MAX_CACHE_BYTES));
            cacheLabel.setText(mb + " MB / 8192 MB (" + n + " cached, " + store.unseenLocalCount() + " unseen, " + store.seenCount() + " seen, " + store.markedCount() + " marked)");
        }
        if (workerBtn != null) {
            workerBtn.setText(remoteWorkerRunning ? "Stop .16 Worker" : "Start .16 Worker");
        }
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
        } else {
            List<FeedItem> incoming = store.listNewUnseenTail(displayedIds);
            if (!incoming.isEmpty()) {
                for (FeedItem it : incoming) {
                    displayItems.add(it);
                    displayedIds.add(it.id);
                }
                emptyHint.setVisibility(View.GONE);
                adapter.notifyDataSetChanged();
            }
            updateChipLabels();
        }
        updateStatusLine();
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

    // --------------------------------------------------------- Feed Adapter
    private static final class CellHolder {
        AspectImageView iv;
        TextView heart;
        FeedItem item;
        float lastRatio = -1f;
        long lastTap = 0L;
    }

    private final class FeedAdapter extends BaseAdapter {
        @Override public int getCount() {
            return (displayItems.size() + cols - 1) / cols;
        }
        @Override public Object getItem(int pos) { return pos; }
        @Override public long getItemId(int pos) { return pos; }

        @Override public View getView(int rowIdx, View convertView, ViewGroup parent) {
            LinearLayout row;
            if (convertView instanceof LinearLayout && Integer.valueOf(cols).equals(convertView.getTag())) {
                row = (LinearLayout) convertView;
            } else {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setPadding(dp(8), dp(4), dp(8), dp(4));
                row.setTag(cols);
                for (int c = 0; c < cols; c++) {
                    FrameLayout cell = new FrameLayout(MainActivity.this);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                    lp.leftMargin = dp(4);
                    lp.rightMargin = dp(4);
                    AspectImageView iv = new AspectImageView(MainActivity.this);
                    iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                    cell.addView(iv, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                    TextView heart = tv("♥", cols == 1 ? 18 : 13, ACCENT);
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
                    cell.setOnClickListener(v -> {
                        FeedItem cur = holder.item;
                        if (cur == null) return;
                        long now = System.currentTimeMillis();
                        if (now - holder.lastTap < 280) {
                            holder.lastTap = 0;
                            toggleMark(cur, cell);
                        } else {
                            holder.lastTap = now;
                            ui.postDelayed(() -> {
                                if (holder.lastTap == now && holder.item == cur) openViewer(cur);
                            }, 290);
                        }
                    });
                    row.addView(cell, lp);
                }
            }

            int screenW = getResources().getDisplayMetrics().widthPixels;
            int tileW = Math.max(120, (screenW - dp(16) - dp(8 * cols)) / cols);

            for (int c = 0; c < cols; c++) {
                FrameLayout cell = (FrameLayout) row.getChildAt(c);
                CellHolder holder = (CellHolder) cell.getTag();
                AspectImageView iv = holder.iv;
                TextView heart = holder.heart;
                int idx = rowIdx * cols + c;
                if (idx >= displayItems.size()) {
                    cell.setVisibility(View.INVISIBLE);
                    holder.item = null;
                    iv.setTag(null);
                    continue;
                }
                cell.setVisibility(View.VISIBLE);
                FeedItem it = displayItems.get(idx);
                holder.item = it;
                float r = Math.min(2.0f, Math.max(0.5f, it.ratio()));
                if (Math.abs(r - holder.lastRatio) > 0.005f) {
                    holder.lastRatio = r;
                    iv.setRatio(r);
                }
                heart.setVisibility(it.marked ? View.VISIBLE : View.GONE);

                String bindKey = it.id + "@" + tileW;
                if (!bindKey.equals(iv.getTag())) {
                    iv.setTag(bindKey);
                    iv.animate().cancel();
                    Bitmap cached = store.getCached(bindKey);
                    if (cached != null && !cached.isRecycled()) {
                        iv.setImageBitmap(cached);
                        iv.setAlpha(1f);
                    } else if (store.hasLocalFile(it)) {
                        iv.setImageDrawable(tilePlaceholder);
                        iv.setAlpha(1f);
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
                                    } else {
                                        iv.setAlpha(0f);
                                        iv.animate().alpha(1f).setDuration(110).start();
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
        store.setMarkedLocal(it.id, next, true);
        sync.pushMarkAsync(it.id, next);
        if (burstAnchor instanceof FrameLayout && next) {
            FrameLayout fl = (FrameLayout) burstAnchor;
            TextView pop = tv("♥", 36, ACCENT);
            fl.addView(pop, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            pop.setScaleX(0.3f);
            pop.setScaleY(0.3f);
            pop.animate().scaleX(1.3f).scaleY(1.3f).alpha(0f).setDuration(420)
                    .setInterpolator(new OvershootInterpolator(2.2f))
                    .withEndAction(() -> fl.removeView(pop)).start();
        }
        updateChipLabels();
        if (viewerItem != null && viewerItem.id.equals(it.id)) {
            styleViewerLike(next);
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

    // --------------------------------------------------------- Full-screen Viewer
    private void buildViewer() {
        viewerLayer = new FrameLayout(this);
        viewerLayer.setBackgroundColor(0xF207070b);
        viewerLayer.setVisibility(View.GONE);
        viewerLayer.setOnClickListener(v -> closeViewer());

        viewerBox = new LinearLayout(this);
        viewerBox.setOrientation(LinearLayout.VERTICAL);
        viewerBox.setPadding(dp(14), dp(14), dp(14), dp(18));
        viewerBox.setGravity(Gravity.CENTER_HORIZONTAL);
        viewerBox.setOnClickListener(v -> {}); // keep open on card tap

        // Top bar: quality badge on left, Save + Close on top-right
        LinearLayout topBar = new LinearLayout(this);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(0, 0, 0, dp(10));

        viewerQuality = tv("本地 WebP", 11.5f, MUTED);
        viewerQuality.setBackground(rounded(SURFACE, 14));
        viewerQuality.setPadding(dp(10), dp(5), dp(10), dp(5));
        topBar.addView(viewerQuality, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        View spacer = new View(this);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        TextView saveBtn = pill("Save", SURFACE2, TEXT, () -> {
            if (viewerItem != null) {
                String kind = FeedStore.saveToGallery(this, store, viewerItem);
                Toast.makeText(this, kind != null ? ("Saved " + kind + " to Pictures/AnimitRemote") : "Save failed", Toast.LENGTH_SHORT).show();
            }
        });
        TextView closeBtn = pill("✕ Close", SURFACE2, TEXT, this::closeViewer);
        addChip(topBar, saveBtn);
        topBar.addView(closeBtn);
        viewerBox.addView(topBar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Center: Pinch-to-zoom & pan ImageView
        viewerImg = new ZoomImageView(this);
        roundClip(viewerImg, 12);
        viewerBox.addView(viewerImg, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        viewerMeta = tv("", 11f, MUTED);
        viewerMeta.setPadding(dp(2), dp(8), dp(2), dp(2));
        viewerBox.addView(viewerMeta, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerCap = tv("", 12f, TEXT);
        viewerCap.setMaxLines(2);
        viewerCap.setPadding(dp(2), 0, dp(2), 0);
        viewerBox.addView(viewerCap, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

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
        viewerBox.addView(viewerHf, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Bottom: One large, thumb-friendly Mark button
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
        viewerBox.addView(viewerLike, markLp);

        viewerLayer.addView(viewerBox, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        rootFrame.addView(viewerLayer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void openViewer(FeedItem it) {
        store.markSeen(it.id);
        store.flushSeenAsync();
        viewerItem = it;
        viewerImg.resetZoom();
        viewerImg.setImageDrawable(tilePlaceholder);
        viewerMeta.setText("#" + it.seq + " · " + it.width + "×" + it.height + " (" + it.aspectRatio + ") · " + it.shortModel() + " · seed " + it.seed + " · 双指/双击缩放");
        viewerCap.setText(it.attrsSummary.isEmpty() ? it.prompt : it.attrsSummary);
        if (it.hasHfArchive()) {
            viewerHf.setText("HF: " + it.hfPointer());
            viewerHf.setVisibility(View.VISIBLE);
        } else {
            viewerHf.setText("Archive: " + it.archiveState);
            viewerHf.setVisibility(View.VISIBLE);
        }
        viewerQuality.setText(it.hasHfArchive() ? "HF 高清拉取中…" : (it.pngAvailable ? "原图拉取中…" : "本地 WebP"));
        viewerQuality.setTextColor(MUTED);
        styleViewerLike(it.marked);
        viewerBox.setTranslationY(0f);
        viewerLayer.setAlpha(0f);
        viewerLayer.setVisibility(View.VISIBLE);
        viewerLayer.animate().alpha(1f).setDuration(180).start();

        // 1. Show local WebP immediately so viewer opens with 0ms latency
        if (store.hasLocalFile(it)) {
            decodePool.execute(() -> {
                Bitmap full = store.decodeFull(it);
                if (full != null) ui.post(() -> {
                    if (viewerItem == it && !store.hasHqFile(it)) {
                        viewerImg.setBitmapKeepZoom(full);
                    }
                });
            });
        }

        // 2. Automatically fetch HQ original from HuggingFace (or LAN .16 PNG if unarchived)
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
                    }
                });
            }

            @Override public void onFailed(String itemId, String reasonText) {
                ui.post(() -> {
                    if (viewerItem != null && viewerItem.id.equals(itemId)) {
                        viewerQuality.setText(reasonText);
                        viewerQuality.setTextColor(MUTED);
                    }
                });
            }
        });
    }

    private void closeViewer() {
        if (hqFetcher != null) hqFetcher.cancelAll();
        viewerLayer.animate().alpha(0f).setDuration(160).withEndAction(() -> {
            viewerLayer.setVisibility(View.GONE);
            viewerImg.resetZoom();
            viewerItem = null;
        }).start();
    }

    private boolean viewerDrag(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                dragY0 = ev.getRawY();
                dragging = true;
                dragActive = false;
                break;
            case MotionEvent.ACTION_MOVE:
                if (!dragging) break;
                float dy = ev.getRawY() - dragY0;
                if (dy > dp(24)) dragActive = true;
                if (dragActive) {
                    viewerBox.setTranslationY(Math.max(0f, dy));
                    viewerLayer.setAlpha(Math.max(0.25f, 1f - Math.max(0f, dy) / dp(420)));
                    return true;
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragActive) {
                    float dyEnd = ev.getRawY() - dragY0;
                    if (dyEnd > dp(120)) closeViewer();
                    else {
                        viewerBox.animate().translationY(0f).setDuration(200).start();
                        viewerLayer.animate().alpha(1f).setDuration(200).start();
                    }
                    dragging = false;
                    dragActive = false;
                    return true;
                }
                dragging = false;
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

        // Remote worker control
        TextView rh = tv("Remote 24h Worker (.16)", 12, MUTED);
        rh.setPadding(0, dp(18), 0, dp(6));
        settingsBody.addView(rh);
        workerBtn = pill(remoteWorkerRunning ? "Stop .16 Worker" : "Start .16 Worker", SURFACE2, TEXT, () -> {
            sync.toggleWorkerAsync(!remoteWorkerRunning, () -> ui.post(this::updateStatusLine));
        });
        settingsBody.addView(workerBtn, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        scroll.addView(settingsBody);
        sheet.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout.LayoutParams slp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        slp.leftMargin = dp(8);
        slp.rightMargin = dp(8);
        slp.bottomMargin = dp(8);
        settingsLayer.addView(sheet, slp);
        rootFrame.addView(settingsLayer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    private void openSettings() {
        updateStatusLine();
        settingsLayer.setAlpha(0f);
        settingsLayer.setVisibility(View.VISIBLE);
        settingsLayer.animate().alpha(1f).setDuration(180).start();
    }

    private void closeSettings() {
        settingsLayer.animate().alpha(0f).setDuration(160).withEndAction(() -> settingsLayer.setVisibility(View.GONE)).start();
    }
}
