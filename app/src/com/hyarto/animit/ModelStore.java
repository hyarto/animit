package com.hyarto.animit;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;

/** Model files (QNN V75 context + host cond weights + velocity bias) living in getExternalFilesDir/models. */
final class ModelStore {
    static final String BASE = "https://github.com/hyarto/Legit-DiT-LiteRT/releases/download/v0.1.0-pre/";

    static final class File3 {
        final String name; final long size; final String sha;
        File3(String n, long s, String h) { name = n; size = s; sha = h; }
    }

    static final class Spec {
        final String label; final int steps; final File3 ctx, cond, vbias;
        Spec(String l, int s, File3 c, File3 d, File3 v) { label = l; steps = s; ctx = c; cond = d; vbias = v; }
        File3[] files() { return new File3[]{vbias, cond, ctx}; }
        long totalBytes() { return ctx.size + cond.size + vbias.size; }
    }

    static final Spec CFG6 = new Spec("cfg6 \u00b7 6 steps (fast)", 6,
            new File3("legit-dit-anime-vinca-cfg6.v75.ctx.bin", 366145536L, "0a17cbe48ab082e76e38a4e56b8ac8f46b08ad03b3844e0463b146eb586c75a7"),
            new File3("legit-dit-anime-vinca-cfg6.v75.cond.bin", 5711360L, "f925e852ff0122203677cb168949ec31cda596c4957757f1ec58f540902c51ba"),
            new File3("legit-dit-anime-vinca-cfg6.v75.vbias.bin", 110592L, "f3fc4677f6894221f533229cc8ada5aff41e65abf3d98f6e97b61277357259da"));
    static final Spec CFG12 = new Spec("cfg12 \u00b7 12 steps (quality)", 12,
            new File3("legit-dit-anime-vinca-cfg12.v75.ctx.bin", 366145536L, "93fbdac7a11623f8e0910014789ab940a1445719565cb3886821525a09935c0b"),
            new File3("legit-dit-anime-vinca-cfg12.v75.cond.bin", 5711360L, "3f8dc878d3f4d0b3f3891235f5bd5a1db7f4d476f2f9004a7ad990fb6eac5a5c"),
            new File3("legit-dit-anime-vinca-cfg12.v75.vbias.bin", 110592L, "fb88281286d0da84fb6266ae3b37c1428c687ad60887eeb7955a33c69336e5f4"));
    static final Spec[] ALL = {CFG6, CFG12};

    interface Progress { void onProgress(long done, long total); }

    static File dir(Context c) {
        File base = c.getExternalFilesDir(null);
        if (base == null) base = c.getFilesDir();
        File d = new File(base, "models");
        d.mkdirs();
        return d;
    }

    static File file(Context c, File3 f) { return new File(dir(c), f.name); }

    static boolean ready(Context c, Spec s) {
        for (File3 f : s.files()) { File x = file(c, f); if (!x.isFile() || x.length() != f.size) return false; }
        return true;
    }

    /** Downloads (resumable) + verifies sha256. Blocks; call from a worker thread. */
    static void download(Context c, Spec s, java.util.List<String> prefixes, Progress p, java.util.concurrent.atomic.AtomicBoolean cancel) throws IOException {
        long total = s.totalBytes(), base = 0;
        for (File3 f : s.files()) {
            File dst = file(c, f);
            if (dst.isFile() && dst.length() == f.size) { base += f.size; p.onProgress(base, total); continue; }
            File part = new File(dst.getPath() + ".part");
            long have = part.isFile() ? part.length() : 0;
            if (have > f.size) { part.delete(); have = 0; }
            if (have < f.size) {
                IOException last = null;
                for (String pre : prefixes) {
                    try { fetch(pre + BASE + f.name, part, f, base, total, p, cancel); last = null; break; }
                    catch (IOException e) { last = e; if (cancel.get()) throw e; }
                }
                if (last != null) throw last;
            }
            if (part.length() != f.size) throw new IOException(f.name + ": size " + part.length() + " != " + f.size + " (retry to resume)");
            if (!sha256(part).equalsIgnoreCase(f.sha)) { part.delete(); throw new IOException(f.name + ": sha256 mismatch, deleted"); }
            if (!part.renameTo(dst)) throw new IOException("rename failed " + dst);
            base += f.size; p.onProgress(base, total);
        }
    }

    /** one (resumable) HTTP attempt appending to part */
    private static void fetch(String url, File part, File3 f, long base, long total, Progress p, java.util.concurrent.atomic.AtomicBoolean cancel) throws IOException {
        long have = part.isFile() ? part.length() : 0;
        if (have > f.size) { part.delete(); have = 0; }
        HttpURLConnection con = (HttpURLConnection) new URL(url).openConnection();
        con.setConnectTimeout(8000); con.setReadTimeout(15000);
        con.setRequestProperty("User-Agent", "animit-android");
        if (have > 0) con.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            int code = con.getResponseCode();
            if (code == 200 && have > 0) { have = 0; part.delete(); }       // server ignored Range
            else if (code != 200 && code != 206) throw new IOException("HTTP " + code + " for " + url);
            try (InputStream is = con.getInputStream(); FileOutputStream os = new FileOutputStream(part, have > 0)) {
                byte[] buf = new byte[1 << 17]; int n; long last = 0;
                while ((n = is.read(buf)) > 0) {
                    if (cancel.get()) throw new IOException("cancelled");
                    os.write(buf, 0, n); have += n;
                    long now = System.nanoTime();
                    if (now - last > 150_000_000L) { last = now; p.onProgress(base + have, total); }
                }
            }
        } finally { con.disconnect(); }
    }

    /** the TAEF2 decoder QNN context ships inside the APK; copy it to files/ once (QNN loads it from a path) */
    static File vaeCtx(Context c) throws IOException {
        File out = new File(c.getFilesDir(), "taef2_v75.ctx.bin");
        long upd = 0;
        try { upd = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).lastUpdateTime; } catch (Exception ignored) { }
        if (out.isFile() && out.length() > 0 && out.lastModified() >= upd) return out;
        try (java.io.InputStream is = c.getAssets().open("taef2_v75.ctx.bin")) {
            File tmp = new File(out.getPath() + ".tmp");
            try (FileOutputStream os = new FileOutputStream(tmp)) { byte[] b = new byte[1 << 16]; int n; while ((n = is.read(b)) > 0) os.write(b, 0, n); }
            out.delete();
            if (!tmp.renameTo(out)) throw new IOException("rename failed");
        }
        return out;
    }

    static String sha256(File f) throws IOException {
        try (InputStream is = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[1 << 18]; int n;
            while ((n = is.read(b)) > 0) md.update(b, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte x : md.digest()) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }
}
