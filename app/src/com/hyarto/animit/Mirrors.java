package com.hyarto.animit;

import android.content.SharedPreferences;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * GitHub release download accelerators ("gh-proxy" style: prefix + full github URL).  Setting "mirror" is
 * "auto" (fastest measured, falls back to the others), "direct", or one of LIST.  Speed test = Range request for the first 384 KB
 * of a real model file through every mirror; results are stored in prefs ("mirror_speeds": prefix -> KB/s, 0 = failed).
 */
final class Mirrors {
    static final String DIRECT = "";
    static final String[] LIST = {
            "https://gh-proxy.com/", "https://gh-proxy.org/", "https://ghfast.top/", "https://ghproxy.net/", "https://mirror.ghproxy.com/",
            "https://gh.llkk.cc/", "https://github.moeyy.xyz/", "https://hub.gitmirror.com/", "https://ghproxy.cc/", "https://gh.api.99988866.xyz/"};

    static final class Result { String prefix; long ms; double kbps; String err; }
    interface Listener { void onResult(Result r, int done, int total); }

    static String name(String prefix) { return prefix.isEmpty() ? "github.com (direct)" : prefix.replace("https://", "").replace("/", ""); }

    static String mode(SharedPreferences sp) { return sp.getString("mirror", "auto"); }

    static JSONObject speeds(SharedPreferences sp) {
        try { return new JSONObject(sp.getString("mirror_speeds", "{}")); } catch (Exception e) { return new JSONObject(); }
    }

    static boolean tested(SharedPreferences sp) { return speeds(sp).length() > 0; }

    /** Ordered URL prefixes to try for a download. */
    static List<String> candidates(SharedPreferences sp) {
        String m = mode(sp); List<String> out = new ArrayList<>();
        if (m.equals("direct")) { out.add(DIRECT); return out; }
        if (!m.equals("auto")) out.add(m);
        JSONObject sp2 = speeds(sp);
        List<String> all = new ArrayList<>(); all.add(DIRECT); for (String x : LIST) all.add(x);
        all.sort((a, b) -> Double.compare(sp2.optDouble(b, -1), sp2.optDouble(a, -1)));    // fastest first, untested (-1) last
        for (String x : all) if (!out.contains(x) && (sp2.optDouble(x, -1) != 0 || m.equals("auto") && !tested(sp))) out.add(x);   // skip known-dead
        if (!out.contains(DIRECT)) out.add(DIRECT);
        return out;
    }

    static String label(SharedPreferences sp) {
        String m = mode(sp);
        if (m.equals("direct")) return "Direct (github.com)";
        if (!m.equals("auto")) return name(m);
        List<String> c = candidates(sp);
        return "Auto \u00b7 " + (tested(sp) && !c.isEmpty() ? name(c.get(0)) : "not tested yet");
    }

    /** Blocking; call from a worker thread. Returns results in test order and stores them. */
    static List<Result> test(SharedPreferences sp, String fileUrl, Listener l, AtomicBoolean cancel) {
        List<String> all = new ArrayList<>(); all.add(DIRECT); for (String x : LIST) all.add(x);
        List<Result> res = new ArrayList<>(); JSONObject store = new JSONObject();
        int i = 0;
        for (String p : all) {
            if (cancel != null && cancel.get()) break;
            Result r = probe(p, fileUrl); res.add(r); i++;
            try { store.put(p, r.err == null ? Math.round(r.kbps * 10) / 10.0 : 0); } catch (Exception ignored) { }
            if (l != null) l.onResult(r, i, all.size());
        }
        sp.edit().putString("mirror_speeds", store.toString()).apply();
        return res;
    }

    private static Result probe(String prefix, String fileUrl) {
        Result r = new Result(); r.prefix = prefix; long t0 = System.nanoTime();
        HttpURLConnection con = null;
        try {
            con = (HttpURLConnection) new URL(prefix + fileUrl).openConnection();
            con.setConnectTimeout(4000); con.setReadTimeout(4000);
            con.setRequestProperty("User-Agent", "animit-android"); con.setRequestProperty("Range", "bytes=0-393215");
            int code = con.getResponseCode();
            if (code != 200 && code != 206) throw new Exception("HTTP " + code);
            long limit = 393216, got = 0; byte[] buf = new byte[1 << 15]; boolean first = true;
            try (InputStream is = con.getInputStream()) {
                int n;
                while (got < limit && (n = is.read(buf)) > 0) {
                    if (first) { first = false; if (buf[0] == '<') throw new Exception("not a binary reply"); }
                    got += n;
                    if (System.nanoTime() - t0 > 6_000_000_000L) break;
                }
            }
            if (got < 32768) throw new Exception("only " + got + " bytes");
            double sec = (System.nanoTime() - t0) / 1e9;
            r.ms = (long) (sec * 1000); r.kbps = got / 1024.0 / sec;
        } catch (Exception e) {
            r.err = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage(); r.ms = (System.nanoTime() - t0) / 1_000_000L;
        } finally { if (con != null) con.disconnect(); }
        return r;
    }
}
