package com.hyarto.animit.remote;

import java.util.ArrayList;
import java.util.Locale;

/**
 * Immutable Feed filter specification supporting:
 *  - Pre-SR status (All / Already Pre-SR'd / Raw Un-SR'd)
 *  - Resolution tier (All / >=2MP / 1MP / <=0.5MP)
 *  - Keyword search across prompt, attrsSummary, and model (space-separated AND, `-term` NOT)
 */
final class FeedFilter {
    static final int SR_ALL = 0;
    static final int SR_ONLY_PRE = 1;
    static final int SR_ONLY_RAW = 2;

    static final int RES_ALL = 0;
    static final int RES_2MP = 1;   // min(w,h) >= 960 or max(w,h) >= 1600
    static final int RES_1MP = 2;   // 700 <= min(w,h) < 960
    static final int RES_05MP = 3;  // min(w,h) < 700 (e.g. 512x896, 544x960)

    static final FeedFilter NONE = new FeedFilter(SR_ALL, RES_ALL, "");

    final int srMode;
    final int resMode;
    final String keyword;
    private final String[] mustInclude;
    private final String[] mustExclude;

    FeedFilter(int srMode, int resMode, String keyword) {
        this.srMode = (srMode >= SR_ALL && srMode <= SR_ONLY_RAW) ? srMode : SR_ALL;
        this.resMode = (resMode >= RES_ALL && resMode <= RES_05MP) ? resMode : RES_ALL;
        this.keyword = keyword != null ? keyword.trim() : "";

        ArrayList<String> inc = new ArrayList<>();
        ArrayList<String> exc = new ArrayList<>();
        if (!this.keyword.isEmpty()) {
            String[] parts = this.keyword.toLowerCase(Locale.ROOT).split("[\\s,，]+");
            for (String p : parts) {
                if (p.isEmpty()) continue;
                if (p.startsWith("-") && p.length() > 1) {
                    exc.add(p.substring(1));
                } else if (!p.equals("-")) {
                    inc.add(p);
                }
            }
        }
        this.mustInclude = inc.toArray(new String[0]);
        this.mustExclude = exc.toArray(new String[0]);
    }

    boolean isActive() {
        return srMode != SR_ALL || resMode != RES_ALL || mustInclude.length > 0 || mustExclude.length > 0;
    }

    int activeCount() {
        int c = 0;
        if (srMode != SR_ALL) c++;
        if (resMode != RES_ALL) c++;
        if (mustInclude.length > 0 || mustExclude.length > 0) c++;
        return c;
    }

    boolean matches(FeedItem it) {
        if (it == null) return false;
        if (srMode == SR_ONLY_PRE && !it.isAlreadySr()) return false;
        if (srMode == SR_ONLY_RAW && it.isAlreadySr()) return false;

        if (resMode != RES_ALL) {
            int shortEdge = Math.min(it.width, it.height);
            int longEdge = Math.max(it.width, it.height);
            boolean is2mp = (shortEdge >= 960 || longEdge >= 1600);
            boolean is1mp = (!is2mp && shortEdge >= 700);
            boolean is05mp = (shortEdge < 700);
            if (resMode == RES_2MP && !is2mp) return false;
            if (resMode == RES_1MP && !is1mp) return false;
            if (resMode == RES_05MP && !is05mp) return false;
        }

        if (mustInclude.length > 0 || mustExclude.length > 0) {
            String hay = buildHaystack(it);
            for (String term : mustInclude) {
                if (!hay.contains(term)) return false;
            }
            for (String term : mustExclude) {
                if (hay.contains(term)) return false;
            }
        }
        return true;
    }

    private static String buildHaystack(FeedItem it) {
        StringBuilder sb = new StringBuilder(256);
        if (it.prompt != null) sb.append(it.prompt).append(' ');
        if (it.attrsSummary != null) sb.append(it.attrsSummary).append(' ');
        if (it.model != null) sb.append(it.model).append(' ');
        sb.append(it.width).append('x').append(it.height);
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    String describeShort() {
        StringBuilder sb = new StringBuilder();
        if (srMode == SR_ONLY_PRE) sb.append("已SR");
        else if (srMode == SR_ONLY_RAW) sb.append("未SR");
        if (resMode == RES_2MP) {
            if (sb.length() > 0) sb.append("·");
            sb.append("2MP+");
        } else if (resMode == RES_1MP) {
            if (sb.length() > 0) sb.append("·");
            sb.append("1MP");
        } else if (resMode == RES_05MP) {
            if (sb.length() > 0) sb.append("·");
            sb.append("0.5MP");
        }
        if (!keyword.isEmpty()) {
            if (sb.length() > 0) sb.append("·");
            sb.append(keyword.length() > 8 ? (keyword.substring(0, 8) + "…") : keyword);
        }
        return sb.toString();
    }
}
