package com.hyarto.animit.remote;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure stateless Google Photos / Flickr-style Justified Row Layout calculator.
 * Balances mixed portrait, square, and landscape aspect ratios with uniform row height
 * and zero empty gaps.
 */
final class JustifiedRowLayout {
    static final class RowSpec {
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

    private JustifiedRowLayout() {}

    static List<RowSpec> buildRows(List<FeedItem> items, int cols, int screenW, UiKit uiKit) {
        ArrayList<RowSpec> rows = new ArrayList<>();
        if (items == null || items.isEmpty()) return rows;

        int n = items.size();
        int padH = uiKit.dp(16);
        int gap = uiKit.dp(8);
        int contentW = Math.max(uiKit.dp(240), screenW - padH);
        int minCellW = uiKit.dp(48);
        int minTailW = uiKit.dp(64);

        int idx = 0;
        while (idx < n) {
            if (cols == 1) {
                float ar = safeAr(items.get(idx));
                int h = Math.round(clampF(contentW / ar, contentW * 0.45f, contentW * 1.65f));
                rows.add(new RowSpec(idx, 1, h, new int[]{contentW}));
                idx += 1;
                continue;
            }

            int start = idx;
            float sumAr = 0f;
            int cnt = 0;

            while (idx < n && cnt < cols) {
                float ar = safeAr(items.get(idx));
                if (cnt == 0) {
                    sumAr = ar;
                    cnt = 1;
                    idx++;
                    if (cols == 2 && ar >= 1.50f && idx < n && safeAr(items.get(idx)) >= 1.05f) {
                        break;
                    }
                    if (cols == 3 && ar >= 1.60f && idx < n && safeAr(items.get(idx)) >= 1.25f) {
                        break;
                    }
                } else {
                    float nextSum = sumAr + ar;
                    float maxSumAr = (cols == 2) ? 2.55f : 2.75f;
                    if (nextSum > maxSumAr) {
                        break;
                    }
                    sumAr = nextSum;
                    cnt++;
                    idx++;
                    if (cols == 3 && cnt == 2 && sumAr >= 1.95f) {
                        break;
                    }
                }
            }

            int availW = Math.max(uiKit.dp(120), contentW - gap * (cnt - 1));
            boolean isIncompleteTail = (idx >= n && cnt < cols && sumAr < (cols == 2 ? 0.95f : 1.40f));
            float rawH = availW / Math.max(0.35f, sumAr);
            float minH = contentW * (cols == 2 ? 0.34f : 0.28f);
            float maxH = contentW * (cols == 2 ? 0.96f : 0.66f);
            int rowH;
            int[] widths = new int[cnt];

            if (isIncompleteTail) {
                float targetArSum = cols * 0.62f;
                rowH = Math.round(clampF(availW / targetArSum, minH, maxH));
                for (int c = 0; c < cnt; c++) {
                    float ar = safeAr(items.get(start + c));
                    widths[c] = Math.max(minTailW, Math.min(availW, Math.round(rowH * ar)));
                }
            } else {
                rowH = Math.round(clampF(rawH, minH, maxH));
                int used = 0;
                for (int c = 0; c < cnt; c++) {
                    if (c == cnt - 1) {
                        widths[c] = Math.max(minCellW, availW - used);
                    } else {
                        float ar = safeAr(items.get(start + c));
                        int w = Math.max(minCellW, Math.round(availW * (ar / sumAr)));
                        widths[c] = w;
                        used += w;
                    }
                }
            }
            rows.add(new RowSpec(start, cnt, rowH, widths));
        }
        return rows;
    }

    static float safeAr(FeedItem it) {
        if (it == null || it.width <= 0 || it.height <= 0) return 0.75f;
        return clampF((float) it.width / (float) it.height, 0.48f, 2.25f);
    }

    static int quantizeWidth(int px) {
        return Math.max(128, ((px + 63) / 64) * 64);
    }

    private static float clampF(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
