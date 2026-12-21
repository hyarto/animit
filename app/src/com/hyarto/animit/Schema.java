package com.hyarto.animit;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/** Attribute vocabulary (attributes-*.json): fields sorted alphabetically, values numbered from 1, 0 = not set. */
final class Schema {
    final String[] gFields, lFields;
    final String[][] gVals, lVals;
    final String styleField;
    int[][] recG, recL;

    Schema(String json, String styleField) throws JSONException {
        this.styleField = styleField;
        JSONObject root = new JSONObject(json);
        JSONObject g = root.getJSONObject("global"), l = root.getJSONObject("local");
        gFields = sortedKeys(g); lFields = sortedKeys(l);
        gVals = values(g, gFields); lVals = values(l, lFields);
    }

    private static String[] sortedKeys(JSONObject o) {
        List<String> k = new ArrayList<>();
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) k.add(it.next());
        Collections.sort(k);
        return k.toArray(new String[0]);
    }

    private static String[][] values(JSONObject o, String[] fields) throws JSONException {
        String[][] r = new String[fields.length][];
        for (int i = 0; i < fields.length; i++) {
            JSONArray a = o.getJSONArray(fields[i]);
            r[i] = new String[a.length()];
            for (int j = 0; j < a.length(); j++) r[i][j] = a.getString(j);
        }
        return r;
    }

    int globalIndex(String field) { for (int i = 0; i < gFields.length; i++) if (gFields[i].equals(field)) return i; return -1; }
    int localIndex(String field) { for (int i = 0; i < lFields.length; i++) if (lFields[i].equals(field)) return i; return -1; }
    int localValId(int fi, String val) { if (fi < 0 || val == null) return 0; for (int j = 0; j < lVals[fi].length; j++) if (lVals[fi][j].equals(val)) return j + 1; return 0; }
    String localValStr(int fi, int id) { return (fi >= 0 && id > 0 && id <= lVals[fi].length) ? lVals[fi][id - 1] : null; }

    boolean hasStyles() { return styleField != null && globalIndex(styleField) >= 0; }
    String[] styles() { int i = styleField == null ? -1 : globalIndex(styleField); return i >= 0 ? gVals[i] : new String[0]; }

    /** style: 0 = random, else 1-based vocabulary id */
    int[] randomGlobal(Random r, int style) {
        int[] g = new int[gFields.length];
        for (int i = 0; i < g.length; i++) {
            String f = gFields[i];
            if (f.equals("domain")) g[i] = 1;
            else if (styleField != null && f.equals(styleField) && style > 0) g[i] = style;
            else g[i] = 1 + r.nextInt(gVals[i].length);
        }
        return g;
    }

    static float baseP(String f) {
        if (f.equals("anime_eyewear") || f.equals("garment_pattern") || f.equals("hosiery_pattern")) return 0.15f;
        if (f.equals("garment_gloss") || f.equals("shoe_gloss")) return 0.35f;
        return 0.55f;
    }

    static boolean always(String f) {
        if (f.equals("garment_pattern") || f.equals("hosiery_pattern") || f.equals("garment_gloss") || f.equals("shoe_gloss")) return false;
        if (!f.startsWith("anime_")) return true;
        switch (f) {
            case "anime_hair_color": case "anime_hair_style": case "anime_eye_color": case "anime_expression":
            case "anime_view": case "anime_outfit_color": case "anime_skin_tone": return true;
            default: return false;
        }
    }

    int[] randomLocal(Random r) {
        int[] l = new int[lFields.length];
        for (int i = 0; i < l.length; i++) {
            float p = always(lFields[i]) ? 1f : baseP(lFields[i]);
            l[i] = r.nextFloat() < p ? 1 + r.nextInt(lVals[i].length) : 0;
        }
        return sanitizeLocal(l);
    }

    int[] sanitizeLocal(int[] l) {
        int sp = localIndex("shoe_presence");
        if (sp >= 0 && l[sp] > 0 && "absent".equals(lVals[sp][l[sp] - 1])) {
            for (int i = 0; i < lFields.length; i++) if (lFields[i].startsWith("shoe_") && i != sp) l[i] = 0;
        }
        int hp = localIndex("hosiery_presence");
        if (hp >= 0 && l[hp] > 0 && "absent".equals(lVals[hp][l[hp] - 1])) {
            for (int i = 0; i < lFields.length; i++) if (lFields[i].startsWith("hosiery_") && i != hp) l[i] = 0;
        }
        return l;
    }

    private static String pretty(String s) { return s.replace('_', ' '); }

    String caption(int[] g, int[] l) {
        StringBuilder sb = new StringBuilder();
        int si = globalIndex("anime_style"), oi = globalIndex("anime_outfit");
        if (si >= 0 && oi >= 0) {
            sb.append(pretty(gVals[si][g[si] - 1])).append(" \u00b7 ").append(pretty(gVals[oi][g[oi] - 1])).append('\n');
        } else {
            boolean firstG = true;
            for (int i = 0; i < gFields.length; i++) {
                if ("domain".equals(gFields[i]) || g[i] <= 0) continue;
                if (!firstG) sb.append(" \u00b7 ");
                sb.append(pretty(gVals[i][g[i] - 1])); firstG = false;
            }
            if (!firstG) sb.append('\n');
        }
        boolean first = true;
        for (int i = 0; i < lFields.length; i++) {
            if (l[i] == 0) continue;
            if (!first) sb.append(" \u00b7 ");
            sb.append(pretty(lVals[i][l[i] - 1])); first = false;
        }
        return sb.toString();
    }

    boolean hasRecipes() { return recG != null && recG.length > 0; }

    void loadRecipes(byte[] data) {
        if (data == null || data.length < 8) return;
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        int n = bb.getInt(), gf = bb.getShort() & 0xFFFF, lf = bb.getShort() & 0xFFFF;
        if (gf != gFields.length || lf != lFields.length || data.length < 8 + n * (gf + lf) * 2) return;
        recG = new int[n][gf]; recL = new int[n][lf];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < gf; j++) recG[i][j] = bb.getShort() & 0xFFFF;
            for (int j = 0; j < lf; j++) recL[i][j] = bb.getShort() & 0xFFFF;
        }
    }
}
