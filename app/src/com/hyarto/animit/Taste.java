package com.hyarto.animit;

import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Random;

/**
 * Learns what the user likes per feed: every liked image adds +1 to the score of each attribute value it was generated with
 * (older likes decay 3 % per new like). New images are sampled with probability ~ exp(0.9 * score) per field, keeping 25 %
 * pure exploration. Persisted per feed in SharedPreferences.
 */
final class Taste {
    private final Schema s; private final SharedPreferences sp; private final String key;
    private float[][] g, l; private float[] lp; private float mass; private int likes; private boolean enabled;

    Taste(Schema s, SharedPreferences sp, String feedId) {
        this.s = s; this.sp = sp;
        this.key = "anime".equals(feedId) ? "taste" : "taste_" + feedId;
        enabled = sp.getBoolean("taste_on", true);
        alloc(); load();
    }

    private void alloc() {
        g = new float[s.gFields.length][]; l = new float[s.lFields.length][];
        for (int i = 0; i < g.length; i++) g[i] = new float[s.gVals[i].length];
        for (int i = 0; i < l.length; i++) l[i] = new float[s.lVals[i].length];
        lp = new float[l.length]; mass = 0; likes = 0;
    }

    private void load() {
        try {
            String js = sp.getString(key, null); if (js == null) return;
            JSONObject o = new JSONObject(js);
            JSONArray ga = o.getJSONArray("g"), la = o.getJSONArray("l"), pa = o.getJSONArray("lp");
            if (ga.length() != g.length || la.length() != l.length) return;
            for (int i = 0; i < g.length; i++) { JSONArray a = ga.getJSONArray(i); if (a.length() != g[i].length) { alloc(); return; } for (int j = 0; j < a.length(); j++) g[i][j] = (float) a.getDouble(j); }
            for (int i = 0; i < l.length; i++) { JSONArray a = la.getJSONArray(i); if (a.length() != l[i].length) { alloc(); return; } for (int j = 0; j < a.length(); j++) l[i][j] = (float) a.getDouble(j); }
            for (int i = 0; i < lp.length; i++) lp[i] = (float) pa.getDouble(i);
            mass = (float) o.getDouble("mass"); likes = o.getInt("likes");
        } catch (Exception e) { alloc(); }
    }

    private void save() {
        try {
            JSONObject o = new JSONObject();
            JSONArray ga = new JSONArray(), la = new JSONArray(), pa = new JSONArray();
            for (float[] f : g) { JSONArray a = new JSONArray(); for (float v : f) a.put(Math.round(v * 1000) / 1000.0); ga.put(a); }
            for (float[] f : l) { JSONArray a = new JSONArray(); for (float v : f) a.put(Math.round(v * 1000) / 1000.0); la.put(a); }
            for (float v : lp) pa.put(Math.round(v * 1000) / 1000.0);
            o.put("g", ga).put("l", la).put("lp", pa).put("mass", mass).put("likes", likes);
            sp.edit().putString(key, o.toString()).apply();
        } catch (Exception ignored) { }
    }

    synchronized boolean enabled() { return enabled; }
    synchronized void setEnabled(boolean b) { enabled = b; sp.edit().putBoolean("taste_on", b).apply(); }
    synchronized int likes() { return likes; }
    synchronized boolean active() { return enabled && likes >= 2; }

    synchronized void clear() { alloc(); sp.edit().remove(key).apply(); }

    /** add = true: the user liked this item; false: un-like (undo). */
    synchronized void like(int[] gi, int[] li, boolean add) {
        float sgn = add ? 1f : -1f;
        if (add) {
            for (float[] f : g) for (int j = 0; j < f.length; j++) f[j] *= 0.97f;
            for (float[] f : l) for (int j = 0; j < f.length; j++) f[j] *= 0.97f;
            for (int i = 0; i < lp.length; i++) lp[i] *= 0.97f;
            mass = mass * 0.97f + 1f;
        } else mass = Math.max(0f, mass - 1f);
        for (int i = 0; i < g.length; i++) if (!"domain".equals(s.gFields[i]) && gi[i] > 0) g[i][gi[i] - 1] = Math.max(-3f, g[i][gi[i] - 1] + sgn);
        for (int i = 0; i < l.length; i++) if (li[i] > 0) { l[i][li[i] - 1] = Math.max(-3f, l[i][li[i] - 1] + sgn); lp[i] = Math.max(0f, lp[i] + sgn); }
        likes = Math.max(0, likes + (add ? 1 : -1));
        save();
    }

    private static int pick(float[] sc, Random r) {
        double[] w = new double[sc.length]; double sum = 0;
        for (int j = 0; j < sc.length; j++) { w[j] = Math.exp(Math.max(-2f, Math.min(4f, sc[j])) * 0.9); sum += w[j]; }
        double x = r.nextDouble() * sum;
        for (int j = 0; j < w.length; j++) { x -= w[j]; if (x <= 0) return j; }
        return w.length - 1;
    }

    synchronized int[] randomGlobal(Random r, int style) {
        int[] a = s.randomGlobal(r, style);
        if (!active()) return a;
        for (int i = 0; i < a.length; i++) {
            String f = s.gFields[i];
            if (f.equals("domain") || (s.styleField != null && f.equals(s.styleField) && style > 0) || r.nextFloat() < 0.25f) continue;
            a[i] = 1 + pick(g[i], r);
        }
        return a;
    }

    synchronized int[] randomLocal(Random r) {
        int[] a = s.randomLocal(r);
        if (!active()) return a;
        for (int i = 0; i < a.length; i++) {
            String f = s.lFields[i]; boolean explore = r.nextFloat() < 0.25f;
            boolean set;
            if (Schema.always(f)) set = true;
            else { float base = Schema.baseP(f), rate = Math.min(1f, lp[i] / Math.max(1f, mass)); set = r.nextFloat() < (explore ? base : 0.5f * base + 0.5f * rate); }
            if (!set) { a[i] = 0; continue; }
            a[i] = explore ? 1 + r.nextInt(s.lVals[i].length) : 1 + pick(l[i], r);
        }
        return s.sanitizeLocal(a);
    }

    synchronized int[][] sample(Random r, int style, boolean useRecipes) {
        if (!useRecipes || !s.hasRecipes()) return new int[][]{randomGlobal(r, style), randomLocal(r)};
        int si = s.styleField == null ? -1 : s.globalIndex(s.styleField);
        int n = s.recG.length;
        boolean filterStyle = style > 0 && si >= 0;
        if (!active() || r.nextFloat() < 0.25f) {
            for (int tries = 0; tries < 256; tries++) {
                int idx = r.nextInt(n);
                if (!filterStyle || s.recG[idx][si] == style) return new int[][]{s.recG[idx].clone(), s.recL[idx].clone()};
            }
            for (int idx = 0; idx < n; idx++) if (!filterStyle || s.recG[idx][si] == style) return new int[][]{s.recG[idx].clone(), s.recL[idx].clone()};
            int idx = r.nextInt(n); return new int[][]{s.recG[idx].clone(), s.recL[idx].clone()};
        }
        int K = 192; int[] cand = new int[K]; double[] w = new double[K]; double sum = 0; int cnt = 0;
        for (int tries = 0; tries < 1024 && cnt < K; tries++) {
            int idx = r.nextInt(n);
            if (filterStyle && s.recG[idx][si] != style) continue;
            float sc = 0f;
            int[] rg = s.recG[idx], rl = s.recL[idx];
            for (int i = 0; i < rg.length; i++) if (!"domain".equals(s.gFields[i]) && rg[i] > 0) sc += g[i][rg[i] - 1];
            for (int i = 0; i < rl.length; i++) if (rl[i] > 0) sc += l[i][rl[i] - 1];
            double wt = Math.exp(Math.max(-3.0, Math.min(6.0, sc * 0.45)));
            cand[cnt] = idx; w[cnt] = wt; sum += wt; cnt++;
        }
        if (cnt == 0) { int idx = r.nextInt(n); return new int[][]{s.recG[idx].clone(), s.recL[idx].clone()}; }
        double x = r.nextDouble() * sum;
        int pickIdx = cand[cnt - 1];
        for (int j = 0; j < cnt; j++) { x -= w[j]; if (x <= 0) { pickIdx = cand[j]; break; } }
        return new int[][]{s.recG[pickIdx].clone(), s.recL[pickIdx].clone()};
    }

    /** Human readable top liked attribute values. */
    synchronized String summary(int max) {
        class E { String n; float v; }
        ArrayList<E> all = new ArrayList<>();
        for (int i = 0; i < g.length; i++) { if (s.gFields[i].equals("domain")) continue; for (int j = 0; j < g[i].length; j++) if (g[i][j] >= 0.6f) { E e = new E(); e.n = s.gVals[i][j].replace('_', ' '); e.v = g[i][j]; all.add(e); } }
        for (int i = 0; i < l.length; i++) for (int j = 0; j < l[i].length; j++) if (l[i][j] >= 0.6f) { E e = new E(); e.n = s.lVals[i][j].replace('_', ' '); e.v = l[i][j]; all.add(e); }
        Collections.sort(all, (a, b) -> Float.compare(b.v, a.v));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < Math.min(max, all.size()); i++) { if (i > 0) sb.append("  \u00b7  "); sb.append(all.get(i).n); }
        return sb.toString();
    }
}
