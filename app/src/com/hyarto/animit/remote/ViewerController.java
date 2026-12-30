package com.hyarto.animit.remote;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.text.SpannableString;
import android.text.style.ImageSpan;
import android.os.Handler;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Encapsulates the full-screen photo viewer:
 * - Shared-element Hero open/close transitions (matched by item.id, immune to list refreshes)
 * - Horizontal page-swipe + vertical drag-to-dismiss with LRA paper haptics
 * - Single-tap immersive chrome toggle
 * - Dedicated full-WebP decode + progressive HqFetcher upgrade + next-photo prefetch
 */
final class ViewerController {
    interface Host {
        List<FeedItem> getDisplayItems();
        int getLastTileW();
        View findVisibleCellFor(String itemId);
        void onToggleMark(FeedItem item);
        void onSaveItem(FeedItem item);
    }

    private final Context ctx;
    private final UiKit uiKit;
    private final FeedStore store;
    private final SyncManager sync;
    private final HqFetcher hqFetcher;
    private final Haptics haptics;
    private final Handler ui;
    private final Drawable placeholder;
    private final Host host;
    private final ExecutorService viewerDecodeExec = Executors.newSingleThreadExecutor();

    private FrameLayout viewerLayer;
    private View viewerScrim;
    private LinearLayout viewerTopBar, viewerBottomArea;
    private ZoomImageView viewerImg;
    private TextView viewerCap, viewerMeta, viewerLike, viewerHf, viewerQuality;

    private Icons likeIcon;
    private volatile FeedItem viewerItem;
    private View viewerSourceCell;
    private int viewerIndex = -1;
    private boolean viewerClosing = false;
    private boolean viewerChromeHidden = false;

    // Drag gesture state
    private float dragX0, dragY0, lastPaperTickY, lastPaperTickX;
    private long lastPaperTickMs;
    private int dragMode = 0; // 0=none, 1=vertical dismiss, 2=horizontal page swipe
    private boolean dragging, dragActive, passedDismissThreshold, swallowGesture;
    private VelocityTracker velocity;
    private Runnable pendingStep;    // page change waiting for the exit animation
    private View hiddenCell;         // grid cell hidden while the hero image stands in for it

    ViewerController(Context ctx, UiKit uiKit, FeedStore store, SyncManager sync,
                     HqFetcher hqFetcher, Haptics haptics, Handler ui,
                     Drawable placeholder, Host host) {
        this.ctx = ctx;
        this.uiKit = uiKit;
        this.store = store;
        this.sync = sync;
        this.hqFetcher = hqFetcher;
        this.haptics = haptics;
        this.ui = ui;
        this.placeholder = placeholder;
        this.host = host;
    }

    View buildView() {
        viewerLayer = new FrameLayout(ctx);
        viewerLayer.setVisibility(View.GONE);

        viewerScrim = new View(ctx);
        viewerScrim.setBackgroundColor(0xFA07070b);
        viewerScrim.setOnClickListener(v -> close(false));
        viewerLayer.addView(viewerScrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout viewerBox = new LinearLayout(ctx);
        viewerBox.setOrientation(LinearLayout.VERTICAL);
        viewerBox.setPadding(uiKit.dp(14), uiKit.dp(14), uiKit.dp(14), uiKit.dp(18));
        viewerBox.setGravity(Gravity.CENTER_HORIZONTAL);
        viewerBox.setClipChildren(false);
        viewerBox.setClipToPadding(false);
        viewerBox.setOnClickListener(v -> {});

        // Top bar: quality badge on left, Save + Close on top-right
        viewerTopBar = new LinearLayout(ctx);
        viewerTopBar.setGravity(Gravity.CENTER_VERTICAL);
        viewerTopBar.setPadding(0, 0, 0, uiKit.dp(10));

        viewerQuality = uiKit.tv("本地 WebP", 11.5f, UiKit.MUTED);
        viewerQuality.setBackground(uiKit.rounded(UiKit.SURFACE, 14));
        viewerQuality.setPadding(uiKit.dp(10), uiKit.dp(5), uiKit.dp(10), uiKit.dp(5));
        viewerTopBar.addView(viewerQuality, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerTopBar.addView(new View(ctx), new LinearLayout.LayoutParams(0, 1, 1f));

        TextView saveBtn = uiKit.pill("Save", UiKit.SURFACE2, UiKit.TEXT, () -> {
            FeedItem cur = viewerItem;
            if (cur != null && host != null) host.onSaveItem(cur);
        });
        TextView closeBtn = uiKit.pill("Close", UiKit.SURFACE2, UiKit.TEXT, () -> close(false));
        uiKit.icon(saveBtn, Icons.DOWNLOAD, UiKit.TEXT);
        uiKit.icon(closeBtn, Icons.CLOSE, UiKit.TEXT);
        uiKit.addChip(viewerTopBar, saveBtn);
        viewerTopBar.addView(closeBtn);
        viewerBox.addView(viewerTopBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Center: Pinch-to-zoom & pan ImageView
        viewerImg = new ZoomImageView(ctx);
        viewerImg.setOnZoomHaptic(() -> {
            if (haptics != null) haptics.tick(viewerImg);
        });
        viewerImg.setOnSingleTap(this::toggleChrome);
        uiKit.roundClip(viewerImg, 12);
        viewerBox.addView(viewerImg, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom metadata + big thumb-friendly Mark button
        viewerBottomArea = new LinearLayout(ctx);
        viewerBottomArea.setOrientation(LinearLayout.VERTICAL);

        viewerMeta = uiKit.tv("", 11f, UiKit.MUTED);
        viewerMeta.setPadding(uiKit.dp(2), uiKit.dp(8), uiKit.dp(2), uiKit.dp(2));
        viewerBottomArea.addView(viewerMeta, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerCap = uiKit.tv("", 12f, UiKit.TEXT);
        viewerCap.setMaxLines(2);
        viewerCap.setPadding(uiKit.dp(2), 0, uiKit.dp(2), 0);
        viewerBottomArea.addView(viewerCap, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerHf = uiKit.tv("", 11f, UiKit.MUTED);
        viewerHf.setMaxLines(1);
        viewerHf.setPadding(uiKit.dp(2), uiKit.dp(4), uiKit.dp(2), uiKit.dp(10));
        viewerHf.setOnClickListener(v -> {
            FeedItem cur = viewerItem;
            if (cur != null && cur.hasHfArchive()) {
                ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("hf_shard", cur.hfPointer()));
                Toast.makeText(ctx, "Copied HF shard pointer", Toast.LENGTH_SHORT).show();
            }
        });
        viewerBottomArea.addView(viewerHf, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerLike = uiKit.tv("Mark", 16f, UiKit.TEXT);
        viewerLike.setTypeface(Typeface.DEFAULT_BOLD);
        viewerLike.setGravity(Gravity.CENTER);
        viewerLike.setPadding(uiKit.dp(20), uiKit.dp(14), uiKit.dp(20), uiKit.dp(14));
        viewerLike.setOnClickListener(v -> {
            FeedItem cur = viewerItem;
            if (cur != null && host != null) host.onToggleMark(cur);
        });
        uiKit.pressable(viewerLike);
        styleLike(false);
        LinearLayout.LayoutParams markLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, uiKit.dp(52));
        markLp.topMargin = uiKit.dp(2);
        viewerBottomArea.addView(viewerLike, markLp);

        viewerBox.addView(viewerBottomArea, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        viewerLayer.addView(viewerBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        return viewerLayer;
    }

    boolean isVisible() {
        return viewerLayer != null && viewerLayer.getVisibility() == View.VISIBLE;
    }

    String getActiveItemId() {
        FeedItem cur = viewerItem;
        return cur != null ? cur.id : null;
    }

    View getLikeView() {
        return viewerLike;
    }

    void onMarkChanged(String itemId, boolean marked) {
        FeedItem cur = viewerItem;
        if (cur != null && cur.id.equals(itemId)) {
            styleLike(marked);
            if (marked && likeIcon != null) likeIcon.pop(viewerLike);
        }
    }

    /** Intercepts viewer gestures when open; returns true if event consumed. */
    boolean handleDispatchTouch(MotionEvent ev) {
        if (!isVisible()) return false;
        if (viewerClosing) return true;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            swallowGesture = false;
            flushPendingStep(); // a new touch must never strand a half-finished page turn
        }
        if (swallowGesture) return true;
        if (ev.getPointerCount() > 1 || (viewerImg != null && viewerImg.isZoomed())) {
            boolean wasDragging = dragActive;
            dragging = false;
            dragActive = false;
            dragMode = 0;
            if (wasDragging) {
                // Children were already cancelled, so the rest of this gesture has no owner.
                swallowGesture = true;
                resetDragTransform(true);
                return true;
            }
            return false;
        }
        return handleDrag(ev);
    }

    /** Once a drag takes over, release whatever child was pressed / tracking the finger. */
    private void cancelChildTouches(MotionEvent ev) {
        MotionEvent cancel = MotionEvent.obtain(ev);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        viewerLayer.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    private void flushPendingStep() {
        Runnable r = pendingStep;
        if (r == null) return;
        pendingStep = null;
        viewerImg.animate().cancel();
        r.run();
    }

    private void hideCell(View cell) {
        restoreCell();
        if (cell == null) return;
        hiddenCell = cell;
        cell.setAlpha(0f);
    }

    private void restoreCell() {
        if (hiddenCell != null) hiddenCell.setAlpha(1f);
        hiddenCell = null;
    }

    /** Window position of the image's centre ignoring any translation / scale applied by gestures. */
    private float[] restCenter() {
        int[] loc = new int[2];
        ((View) viewerImg.getParent()).getLocationInWindow(loc);
        return new float[]{loc[0] + viewerImg.getLeft() + viewerImg.getWidth() * 0.5f,
                loc[1] + viewerImg.getTop() + viewerImg.getHeight() * 0.5f};
    }

    void open(FeedItem it, View srcCell) {
        viewerClosing = false;
        viewerChromeHidden = false;
        pendingStep = null;
        restoreCell();
        viewerSourceCell = srcCell;
        if (haptics != null) haptics.openDetail(srcCell);

        viewerImg.animate().cancel();
        viewerScrim.animate().cancel();
        viewerTopBar.animate().cancel();
        viewerBottomArea.animate().cancel();
        viewerImg.setAlpha(1f);
        viewerTopBar.setVisibility(View.VISIBLE);
        viewerBottomArea.setVisibility(View.VISIBLE);

        bindMetadataAndFetch(it, srcCell);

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
        viewerTopBar.setTranslationY(-uiKit.dp(14));
        viewerBottomArea.setAlpha(0f);
        viewerBottomArea.setTranslationY(uiKit.dp(20));

        viewerImg.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override public boolean onPreDraw() {
                viewerImg.getViewTreeObserver().removeOnPreDrawListener(this);
                int dstW = viewerImg.getWidth();
                int dstH = viewerImg.getHeight();
                if (hasHero && dstW > 0 && dstH > 0) {
                    float ratio = Math.min(2.0f, Math.max(0.5f, it.ratio()));
                    float fitW = dstW, fitH = dstW * ratio;
                    if (fitH > dstH) {
                        fitH = dstH;
                        fitW = dstH / ratio;
                    }
                    float scale = Math.max(0.15f, Math.min(1f,
                            Math.min(srcW / Math.max(1f, fitW), srcH / Math.max(1f, fitH))));
                    float srcCx = srcLoc[0] + srcW * 0.5f;
                    float srcCy = srcLoc[1] + srcH * 0.5f;
                    float[] rest = restCenter();
                    float dstCx = rest[0];
                    float dstCy = rest[1];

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
                    viewerImg.setTranslationY(uiKit.dp(16));
                    viewerImg.setAlpha(0f);
                }

                if (hasHero) hideCell(srcCell);
                viewerScrim.animate().alpha(1f).setDuration(240).setInterpolator(UiKit.EASE_OUT)
                        .withEndAction(ViewerController.this::restoreCell).start();
                viewerImg.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f).alpha(1f)
                        .setDuration(300).setInterpolator(UiKit.EASE_OUT).withLayer().start();
                viewerTopBar.animate().alpha(1f).translationY(0f)
                        .setDuration(220).setStartDelay(60).setInterpolator(UiKit.EASE_OUT).start();
                viewerBottomArea.animate().alpha(1f).translationY(0f)
                        .setDuration(260).setStartDelay(60).setInterpolator(UiKit.EASE_OUT).start();
                return true;
            }
        });
    }

    void close(boolean fromDrag) {
        if (viewerClosing || !isVisible()) return;
        viewerClosing = true;
        pendingStep = null;
        restoreCell();
        if (haptics != null) haptics.paperDismiss();
        if (hqFetcher != null) hqFetcher.cancelAll();
        viewerImg.resetZoom();

        viewerTopBar.animate().cancel();
        viewerBottomArea.animate().cancel();
        viewerScrim.animate().cancel();
        viewerImg.animate().cancel();

        viewerTopBar.animate().setStartDelay(0).alpha(0f).translationY(-uiKit.dp(10)).setDuration(105).setInterpolator(UiKit.EASE_IN).start();
        viewerBottomArea.animate().setStartDelay(0).alpha(0f).translationY(uiKit.dp(14)).setDuration(105).setInterpolator(UiKit.EASE_IN).start();
        viewerScrim.animate().alpha(0f).setDuration(220).setInterpolator(UiKit.EASE_IN).start();

        boolean heroBack = false;
        FeedItem cur = viewerItem;
        View sc = viewerSourceCell;
        if ((sc == null || !sc.isAttachedToWindow()) && cur != null && host != null) {
            sc = host.findVisibleCellFor(cur.id);
        }
        if (sc != null && sc.isAttachedToWindow() && sc.getWidth() > 0 && cur != null
                && sc.getTag() instanceof FeedAdapter.CellHolder
                && ((FeedAdapter.CellHolder) sc.getTag()).item != null
                && cur.id.equals(((FeedAdapter.CellHolder) sc.getTag()).item.id)
                && viewerImg.getWidth() > 0 && viewerImg.getHeight() > 0) {
            int[] srcLoc = new int[2];
            sc.getLocationInWindow(srcLoc);
            float[] rest = restCenter();
            float restCx = rest[0];
            float restCy = rest[1];
            float srcCx = srcLoc[0] + sc.getWidth() * 0.5f;
            float srcCy = srcLoc[1] + sc.getHeight() * 0.5f;

            float ratio = Math.min(2.0f, Math.max(0.5f, cur.ratio()));
            float fitW = viewerImg.getWidth(), fitH = fitW * ratio;
            if (fitH > viewerImg.getHeight()) {
                fitH = viewerImg.getHeight();
                fitW = fitH / ratio;
            }
            float targetScale = Math.max(0.15f, Math.min(1f,
                    Math.min(sc.getWidth() / Math.max(1f, fitW), sc.getHeight() / Math.max(1f, fitH))));
            viewerImg.setPivotX(viewerImg.getWidth() * 0.5f);
            viewerImg.setPivotY(viewerImg.getHeight() * 0.5f);
            viewerImg.animate()
                    .translationX(srcCx - restCx)
                    .translationY(srcCy - restCy)
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .alpha(0.85f)
                    .setDuration(240)
                    .setInterpolator(UiKit.EASE_OUT)
                    .withLayer()
                    .withEndAction(this::finishClose)
                    .start();
            hideCell(sc);
            heroBack = true;
        }
        if (!heroBack) {
            viewerImg.animate()
                    .scaleX(0.88f).scaleY(0.88f)
                    .translationY(viewerImg.getTranslationY() + uiKit.dp(28))
                    .alpha(0f)
                    .setDuration(135)
                    .setInterpolator(UiKit.EASE_IN)
                    .withLayer()
                    .withEndAction(this::finishClose)
                    .start();
        }
    }

    void shutdown() {
        viewerDecodeExec.shutdownNow();
    }

    private void finishClose() {
        viewerLayer.setVisibility(View.GONE);
        restoreCell();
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

    private void styleLike(boolean marked) {
        viewerLike.setText(marked ? "Marked" : "Mark");
        uiKit.chipState(viewerLike, marked); // same selected look as every chip
        if (likeIcon == null) {
            likeIcon = new Icons(Icons.HEART, UiKit.TEXT, ctx.getResources().getDisplayMetrics().density);
            likeIcon.setBounds(0, 0, uiKit.dp(20), uiKit.dp(20));
        }
        likeIcon.set(marked ? UiKit.ACCENT : UiKit.TEXT, marked);
        // icon sits next to the centred label
        viewerLikeLabel();
    }

    private void viewerLikeLabel() {
        SpannableString s = new SpannableString("   " + viewerLike.getText());
        s.setSpan(new ImageSpan(likeIcon, ImageSpan.ALIGN_CENTER), 0, 1, 0);
        viewerLike.setText(s);
    }

    private Bitmap extractThumbBitmap(FeedItem it, View srcCell) {
        if (srcCell != null && srcCell.getTag() instanceof FeedAdapter.CellHolder) {
            Drawable d = ((FeedAdapter.CellHolder) srcCell.getTag()).iv.getDrawable();
            if (d instanceof BitmapDrawable) {
                Bitmap b = ((BitmapDrawable) d).getBitmap();
                if (b != null && !b.isRecycled()) return b;
            }
        }
        int tw = host != null ? host.getLastTileW() : 360;
        Bitmap c = store.getCached(it.id + "@" + tw);
        return (c != null && !c.isRecycled()) ? c : null;
    }

    private void toggleChrome() {
        if (viewerClosing || !isVisible()) return;
        viewerChromeHidden = !viewerChromeHidden;
        if (haptics != null) haptics.tick(viewerImg);
        viewerTopBar.animate().cancel();
        viewerBottomArea.animate().cancel();
        if (viewerChromeHidden) {
            viewerTopBar.animate().setStartDelay(0).alpha(0f).translationY(-uiKit.dp(16)).setDuration(135).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> viewerTopBar.setVisibility(View.INVISIBLE)).start();
            viewerBottomArea.animate().setStartDelay(0).alpha(0f).translationY(uiKit.dp(20)).setDuration(135).setInterpolator(UiKit.EASE_IN)
                    .withEndAction(() -> viewerBottomArea.setVisibility(View.INVISIBLE)).start();
        } else {
            viewerTopBar.setVisibility(View.VISIBLE);
            viewerBottomArea.setVisibility(View.VISIBLE);
            viewerTopBar.animate().setStartDelay(0).alpha(1f).translationY(0f).setDuration(145).setInterpolator(UiKit.EASE_OUT).start();
            viewerBottomArea.animate().setStartDelay(0).alpha(1f).translationY(0f).setDuration(145).setInterpolator(UiKit.EASE_OUT).start();
        }
    }

    private void bindMetadataAndFetch(FeedItem it, View srcCell) {
        store.markSeen(it);
        store.flushSeenAsync();
        viewerItem = it;
        List<FeedItem> items = host.getDisplayItems();

        if (srcCell != null && srcCell.getTag() instanceof FeedAdapter.CellHolder
                && ((FeedAdapter.CellHolder) srcCell.getTag()).item != null
                && it.id.equals(((FeedAdapter.CellHolder) srcCell.getTag()).item.id)) {
            viewerIndex = ((FeedAdapter.CellHolder) srcCell.getTag()).itemIndex;
        } else if (viewerIndex < 0 || viewerIndex >= items.size() || !it.id.equals(items.get(viewerIndex).id)) {
            viewerIndex = -1;
            for (int i = 0; i < items.size(); i++) {
                if (it.id.equals(items.get(i).id)) {
                    viewerIndex = i;
                    break;
                }
            }
        }

        Bitmap instantBmp = extractThumbBitmap(it, srcCell);
        if (instantBmp != null) {
            viewerImg.setBitmapReset(instantBmp);
        } else {
            viewerImg.resetZoom();
            viewerImg.setImageDrawable(placeholder);
        }

        String posTag = (viewerIndex >= 0 ? ((viewerIndex + 1) + "/" + items.size() + " · ") : "");
        String criticTag = it.keepScore >= 0f
                ? String.format(Locale.US, " · 评分 %.2f", it.keepScore)
                : "";
        viewerMeta.setText(posTag + "#" + it.seq + " · " + it.width + "×" + it.height + " · " + it.shortModel() + criticTag + " · 左右滑切图");
        viewerCap.setText(it.attrsSummary.isEmpty() ? it.prompt : it.attrsSummary);
        viewerHf.setText(it.hasHfArchive() ? ("HF: " + it.hfPointer()) : ("Archive: " + it.archiveState));
        viewerHf.setVisibility(View.VISIBLE);

        boolean hqReady = store.hasHqFile(it);
        viewerQuality.setText(hqReady ? "HQ 缓存加载中…" : (it.hasHfArchive() ? "HF 高清拉取中…" : (it.pngAvailable ? "原图拉取中…" : "本地 WebP")));
        viewerQuality.setTextColor(UiKit.MUTED);
        styleLike(it.marked);

        final String targetId = it.id;
        if (!hqReady && store.hasLocalFile(it)) {
            viewerDecodeExec.execute(() -> {
                FeedItem cur = viewerItem;
                if (cur == null || !targetId.equals(cur.id)) return;
                Bitmap full = store.decodeFull(it);
                if (full != null) {
                    ui.post(() -> {
                        FeedItem latest = viewerItem;
                        if (latest != null && targetId.equals(latest.id) && !store.hasHqFile(it)) {
                            viewerImg.setBitmapKeepZoom(full);
                        }
                    });
                }
            });
        }

        final int curIdx = viewerIndex;
        hqFetcher.fetchAsync(it, sync.getServerUrl(), new HqFetcher.Callback() {
            @Override public void onStatus(String itemId, String statusText) {
                ui.post(() -> {
                    FeedItem cur = viewerItem;
                    if (cur != null && cur.id.equals(itemId)) {
                        viewerQuality.setText(statusText);
                        viewerQuality.setTextColor(UiKit.WARN_AMBER);
                    }
                });
            }

            @Override public void onLoaded(String itemId, Bitmap bitmap, String badgeText) {
                ui.post(() -> {
                    FeedItem cur = viewerItem;
                    if (cur != null && cur.id.equals(itemId)) {
                        viewerImg.setBitmapKeepZoom(bitmap);
                        viewerQuality.setText(badgeText);
                        viewerQuality.setTextColor(UiKit.OK_GREEN);
                        viewerQuality.animate().cancel();
                        viewerQuality.setScaleX(0.92f);
                        viewerQuality.setScaleY(0.92f);
                        viewerQuality.animate().scaleX(1f).scaleY(1f).setDuration(140)
                                .setInterpolator(UiKit.SPRING_POP).start();
                        prefetchNext(curIdx);
                    }
                });
            }

            @Override public void onFailed(String itemId, String reasonText) {
                ui.post(() -> {
                    FeedItem cur = viewerItem;
                    if (cur != null && cur.id.equals(itemId)) {
                        viewerQuality.setText(reasonText);
                        viewerQuality.setTextColor(UiKit.MUTED);
                        prefetchNext(curIdx);
                    }
                });
            }
        });
    }

    private void prefetchNext(int curIdx) {
        List<FeedItem> items = host.getDisplayItems();
        if (curIdx >= 0 && curIdx + 1 < items.size()) {
            hqFetcher.prefetchAsync(items.get(curIdx + 1), sync.getServerUrl());
        }
    }

    private void step(int delta) {
        if (viewerClosing || viewerIndex < 0) return;
        List<FeedItem> items = host.getDisplayItems();
        FeedItem shownItem = viewerItem;
        boolean removedFromList = shownItem != null && (viewerIndex >= items.size()
                || !shownItem.id.equals(items.get(viewerIndex).id));
        // Unmarked while browsing "Marked": the following item has already slid into this index.
        final int nextIdx = removedFromList && delta > 0 ? viewerIndex : viewerIndex + delta;
        if (nextIdx < 0 || nextIdx >= items.size()) {
            if (haptics != null) haptics.paperSnapBack();
            resetDragTransform(true);
            return;
        }
        final FeedItem nextIt = items.get(nextIdx);
        final float w = Math.max(uiKit.dp(260), viewerImg.getWidth());
        final float exitX = delta > 0 ? -w * 0.92f : w * 0.92f;
        final float enterX = delta > 0 ? w * 0.38f : -w * 0.38f;

        if (haptics != null) haptics.pageFlip();
        hqFetcher.cancelAll();
        viewerImg.animate().cancel();
        pendingStep = () -> {
            if (viewerClosing || !isVisible()) return;
            View cell = host.findVisibleCellFor(nextIt.id);
            viewerSourceCell = cell;
            viewerIndex = nextIdx;
            bindMetadataAndFetch(nextIt, cell);
            viewerImg.setTranslationX(enterX);
            viewerImg.setTranslationY(0f);
            viewerImg.setScaleX(0.95f);
            viewerImg.setScaleY(0.95f);
            viewerImg.setAlpha(0.25f);
            viewerImg.animate()
                    .translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(240).setInterpolator(UiKit.EASE_OUT).withLayer().start();
        };
        viewerImg.animate()
                .translationX(exitX).scaleX(0.92f).scaleY(0.92f).alpha(0.15f)
                .setDuration(110).setInterpolator(UiKit.EASE_IN).withLayer()
                .withEndAction(this::flushPendingStep).start();
    }

    private void resetDragTransform(boolean animate) {
        if (animate) {
            viewerImg.animate().translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).alpha(1f)
                    .setDuration(260).setInterpolator(UiKit.EASE_OUT).start();
            viewerScrim.animate().alpha(1f).setDuration(140).setInterpolator(UiKit.EASE_OUT).start();
            if (!viewerChromeHidden) {
                viewerTopBar.animate().setStartDelay(0).alpha(1f).translationY(0f).setDuration(130).setInterpolator(UiKit.EASE_OUT).start();
                viewerBottomArea.animate().setStartDelay(0).alpha(1f).translationY(0f).setDuration(130).setInterpolator(UiKit.EASE_OUT).start();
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

    private boolean handleDrag(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
            if (velocity == null) velocity = VelocityTracker.obtain();
            else velocity.clear();
        }
        if (velocity != null) {
            MotionEvent raw = MotionEvent.obtain(ev);
            raw.setLocation(ev.getRawX(), ev.getRawY());
            velocity.addMovement(raw);
            raw.recycle();
        }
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
                    if (dy > uiKit.dp(16) && dy > Math.abs(dx) * 1.15f) {
                        dragMode = 1;
                        dragActive = true;
                        lastPaperTickY = ev.getRawY();
                        lastPaperTickMs = System.currentTimeMillis();
                        if (haptics != null) haptics.paperFriction(0f);
                        viewerImg.animate().cancel();
                        cancelChildTouches(ev);
                    } else if (Math.abs(dx) > uiKit.dp(16) && Math.abs(dx) > Math.abs(dy) * 1.15f) {
                        dragMode = 2;
                        dragActive = true;
                        lastPaperTickX = ev.getRawX();
                        lastPaperTickMs = System.currentTimeMillis();
                        viewerImg.animate().cancel();
                        viewerImg.setAlpha(1f);
                        cancelChildTouches(ev);
                    }
                }
                if (dragMode == 1) {
                    float posDy = Math.max(0f, dy);
                    float prog = Math.min(1f, posDy / uiKit.dp(320));
                    float sc = 1f - prog * 0.22f;
                    viewerImg.setTranslationX(dx * 0.45f);
                    viewerImg.setTranslationY(posDy);
                    viewerImg.setScaleX(sc);
                    viewerImg.setScaleY(sc);
                    viewerScrim.setAlpha(Math.max(0.12f, 1f - prog * 0.85f));
                    if (!viewerChromeHidden) {
                        float chromeAlpha = Math.max(0f, 1f - posDy / uiKit.dp(110));
                        viewerTopBar.setAlpha(chromeAlpha);
                        viewerBottomArea.setAlpha(chromeAlpha);
                    }
                    boolean over = posDy > uiKit.dp(90);
                    long now = System.currentTimeMillis();
                    if (over != passedDismissThreshold) {
                        passedDismissThreshold = over;
                        lastPaperTickY = ev.getRawY();
                        lastPaperTickMs = now;
                        if (haptics != null) haptics.paperDetent();
                    } else if (Math.abs(ev.getRawY() - lastPaperTickY) >= uiKit.dp(20) && (now - lastPaperTickMs) >= 26L) {
                        lastPaperTickY = ev.getRawY();
                        lastPaperTickMs = now;
                        if (haptics != null) haptics.paperFriction(prog);
                    }
                    return true;
                } else if (dragMode == 2) {
                    int total = host.getDisplayItems().size();
                    boolean atStart = (viewerIndex <= 0 && dx > 0);
                    boolean atEnd = (viewerIndex >= total - 1 && dx < 0);
                    float effDx = (atStart || atEnd) ? (dx * 0.26f) : dx;
                    float prog = Math.min(1f, Math.abs(effDx) / uiKit.dp(280));
                    viewerImg.setTranslationX(effDx);
                    viewerImg.setScaleX(1f - prog * 0.06f);
                    viewerImg.setScaleY(1f - prog * 0.06f);
                    long now = System.currentTimeMillis();
                    if (!atStart && !atEnd && Math.abs(ev.getRawX() - lastPaperTickX) >= uiKit.dp(28)
                            && (now - lastPaperTickMs) >= 32L) {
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
                    float vx = 0f, vy = 0f;
                    if (velocity != null) {
                        velocity.computeCurrentVelocity(1000);
                        vx = velocity.getXVelocity();
                        vy = velocity.getYVelocity();
                    }
                    boolean released = ev.getActionMasked() == MotionEvent.ACTION_UP;
                    float flick = uiKit.dp(600), minTravel = uiKit.dp(24);
                    int page = 0;
                    boolean dismiss = false;
                    if (released && mode == 1) {
                        // Flicking back up cancels even past the distance threshold.
                        dismiss = vy > -flick && (dyEnd > uiKit.dp(90) || (vy > flick && dyEnd > minTravel));
                    } else if (released && mode == 2) {
                        boolean flung = Math.abs(vx) > flick && Math.abs(dxEnd) > minTravel && vx * dxEnd > 0;
                        boolean reversed = Math.abs(vx) > flick && vx * dxEnd < 0;
                        if (!reversed && (flung || Math.abs(dxEnd) > uiKit.dp(72))) page = dxEnd < 0 ? 1 : -1;
                    }
                    if (dismiss) close(true);
                    else if (page != 0) step(page);
                    else {
                        if (haptics != null) haptics.paperSnapBack();
                        resetDragTransform(true);
                    }
                    return true;
                }
                dragging = false;
                dragMode = 0;
                break;
        }
        return false;
    }
}
