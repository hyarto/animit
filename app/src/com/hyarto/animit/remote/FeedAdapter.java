package com.hyarto.animit.remote;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;

/** Justified multi-aspect Feed grid adapter with async thumbnail decoding and prefetch. */
final class FeedAdapter extends BaseAdapter {
    interface Callbacks {
        void onItemClick(FeedItem item, View cellView);
        void onItemLongClick(FeedItem item, View cellView);
    }

    static final class CellHolder {
        ImageView iv;
        Drawable shimmer;
        ImageView heart;
        FeedItem item;
        int itemIndex = -1;
    }

    private final Context ctx;
    private final UiKit uiKit;
    private final FeedStore store;
    private final ExecutorService decodePool;
    private final Handler ui;
    private final Callbacks callbacks;

    private List<FeedItem> items = new ArrayList<>();
    private List<JustifiedRowLayout.RowSpec> rows = new ArrayList<>();
    private volatile int scrollState = AbsListView.OnScrollListener.SCROLL_STATE_IDLE;
    private int lastTileW = 360;

    FeedAdapter(Context ctx, UiKit uiKit, FeedStore store, ExecutorService decodePool,
                Handler ui, Callbacks callbacks) {
        this.ctx = ctx;
        this.uiKit = uiKit;
        this.store = store;
        this.decodePool = decodePool;
        this.ui = ui;
        this.callbacks = callbacks;
    }

    void setData(List<FeedItem> items, List<JustifiedRowLayout.RowSpec> rows) {
        this.items = items;
        this.rows = rows;
        notifyDataSetChanged();
    }

    void setScrollState(int state) {
        this.scrollState = state;
    }

    int getLastTileW() {
        return lastTileW;
    }

    void prefetchNextRows(int lastVisibleRow) {
        if (rows.isEmpty() || lastVisibleRow < 0) return;
        int endRow = Math.min(rows.size() - 1, lastVisibleRow + 2);
        for (int r = lastVisibleRow + 1; r <= endRow; r++) {
            JustifiedRowLayout.RowSpec spec = rows.get(r);
            for (int c = 0; c < spec.count; c++) {
                int idx = spec.startIdx + c;
                if (idx >= items.size()) continue;
                final FeedItem it = items.get(idx);
                final int tw = JustifiedRowLayout.quantizeWidth(spec.widthsPx[c]);
                final String key = it.id + "@" + tw;
                if (store.getCached(key) == null && store.hasLocalFile(it)) {
                    decodePool.execute(() -> store.decodeThumb(it, tw));
                }
            }
        }
    }

    /** Locate the currently visible cell View matching targetId (uses .id equality, not ref identity). */
    static View findVisibleCellFor(ListView list, String targetId) {
        if (list == null || targetId == null || targetId.isEmpty()) return null;
        int n = list.getChildCount();
        for (int i = 0; i < n; i++) {
            View row = list.getChildAt(i);
            if (!(row instanceof LinearLayout)) continue;
            LinearLayout ll = (LinearLayout) row;
            for (int c = 0; c < ll.getChildCount(); c++) {
                View cell = ll.getChildAt(c);
                if (cell.getTag() instanceof CellHolder) {
                    FeedItem cur = ((CellHolder) cell.getTag()).item;
                    if (cur != null && targetId.equals(cur.id)) {
                        return cell;
                    }
                }
            }
        }
        return null;
    }

    /** Freshly marked: only the corner badge settles in; the photo stays unobstructed. */
    static void popBadge(View cell) {
        if (cell == null || !(cell.getTag() instanceof CellHolder)) return;
        View badge = ((CellHolder) cell.getTag()).heart;
        badge.setScaleX(0.5f);
        badge.setScaleY(0.5f);
        badge.setAlpha(0f);
        badge.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(240)
                .setInterpolator(UiKit.SPRING_POP).start();
    }

    @Override public int getCount() { return rows.size(); }
    @Override public Object getItem(int pos) { return rows.get(pos); }
    @Override public long getItemId(int pos) { return pos; }
    @Override public int getViewTypeCount() { return 3; }

    @Override public int getItemViewType(int pos) {
        return Math.max(0, Math.min(2, rows.get(pos).count - 1));
    }

    @Override public View getView(int rowIdx, View convertView, ViewGroup parent) {
        JustifiedRowLayout.RowSpec spec = rows.get(rowIdx);
        int cnt = spec.count;
        LinearLayout row;
        if (convertView instanceof LinearLayout && Integer.valueOf(cnt).equals(convertView.getTag())) {
            row = (LinearLayout) convertView;
        } else {
            row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(uiKit.dp(8), uiKit.dp(4), uiKit.dp(8), uiKit.dp(4));
            row.setTag(cnt);
            for (int c = 0; c < cnt; c++) {
                FrameLayout cell = new FrameLayout(ctx);
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(uiKit.dp(120), uiKit.dp(160));
                if (c > 0) lp.leftMargin = uiKit.dp(8);

                ImageView iv = new ImageView(ctx);
                iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
                cell.addView(iv, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

                ImageView heart = new ImageView(ctx);
                Icons glyph = new Icons(Icons.HEART, UiKit.ACCENT, ctx.getResources().getDisplayMetrics().density);
                glyph.set(UiKit.ACCENT, true);
                heart.setImageDrawable(glyph);
                heart.setScaleType(ImageView.ScaleType.FIT_CENTER);
                heart.setPadding(uiKit.dp(5), uiKit.dp(5), uiKit.dp(5), uiKit.dp(5));
                heart.setBackground(uiKit.rounded(0x990C0C11, 12));
                FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
                        uiKit.dp(24), uiKit.dp(24), Gravity.TOP | Gravity.END);
                hp.topMargin = uiKit.dp(6);
                hp.rightMargin = uiKit.dp(6);
                cell.addView(heart, hp);
                uiKit.roundClip(cell, 10);

                CellHolder holder = new CellHolder();
                holder.iv = iv;
                holder.shimmer = new ShimmerDrawable();
                holder.heart = heart;
                cell.setTag(holder);
                uiKit.pressable(cell);
                cell.setOnClickListener(v -> {
                    FeedItem cur = holder.item;
                    if (cur != null && callbacks != null) callbacks.onItemClick(cur, cell);
                });
                cell.setOnLongClickListener(v -> {
                    FeedItem cur = holder.item;
                    if (cur != null && callbacks != null) {
                        callbacks.onItemLongClick(cur, cell);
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
            ImageView heart = holder.heart;
            int idx = spec.startIdx + c;
            if (idx >= items.size()) {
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

            FeedItem it = items.get(idx);
            holder.item = it;
            holder.itemIndex = idx;
            heart.animate().cancel();
            heart.setScaleX(1f);
            heart.setScaleY(1f);
            heart.setAlpha(1f);
            heart.setVisibility(it.marked ? View.VISIBLE : View.GONE);

            int tileW = JustifiedRowLayout.quantizeWidth(wPx);
            lastTileW = tileW;
            String bindKey = it.id + "@" + tileW;
            if (!bindKey.equals(iv.getTag())) {
                iv.setTag(bindKey);
                iv.animate().cancel();
                Bitmap cached = store.getCached(bindKey);
                if (cached != null && !cached.isRecycled()) {
                    iv.setImageBitmap(cached);
                    iv.setAlpha(1f);
                } else if (store.hasLocalFile(it)) {
                    iv.setImageDrawable(holder.shimmer);
                    iv.setAlpha(1f);
                    decodePool.execute(() -> {
                        if (!bindKey.equals(iv.getTag())) return;
                        Bitmap bmp = store.decodeThumb(it, tileW);
                        ui.post(() -> {
                            if (!bindKey.equals(iv.getTag())) return;
                            if (bmp == null) {
                                iv.setTag(null); // decode failed: retry on the next bind
                                return;
                            }
                            iv.animate().cancel();
                            iv.setImageBitmap(bmp);
                            if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_FLING) {
                                iv.setAlpha(1f);
                            } else {
                                iv.setAlpha(0f);
                                iv.animate().alpha(1f).setDuration(180).setInterpolator(UiKit.EASE_OUT).start();
                            }
                        });
                    });
                } else {
                    iv.setImageDrawable(holder.shimmer);
                    iv.setAlpha(1f);
                    iv.setTag(null); // file not here yet: retry on the next bind
                }
            }
        }
        return row;
    }
}
