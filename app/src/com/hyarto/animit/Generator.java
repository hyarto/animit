package com.hyarto.animit;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Random;

/** Worker thread that owns the QNN engine (DiT + TAEF2 decoder, both on the Hexagon NPU) and produces feed items on demand. */
final class Generator extends Thread {
    static final class Item {
        long seed; int[] g, l; String caption, info; File file; Bitmap bmp; boolean liked; double genMs;
    }

    interface Listener {
        void onStatus(String s);
        void onItem(Item it);
        void onError(String e);
    }

    private final Context ctx; private final ModelStore.Feed feed; private final ModelStore.Spec spec;
    private final Schema schema; private final Taste taste; private final int style; private final boolean ganVae;
    private final int poseMode; private final LegRig.Spec customPose; private final boolean rounderRig, coherentRecipes;
    private final Listener lis; private final Generator prev;
    private final Object lock = new Object();
    private int wanted = 0, produced = 0; private boolean paused = false, stop = false;

    Generator(Context c, ModelStore.Feed feed, ModelStore.Spec spec, Schema schema, Taste taste, int style, boolean ganVae,
              int poseMode, LegRig.Spec customPose, boolean rounderRig, boolean coherentRecipes, Listener l, Generator prev) {
        super("animit-gen");
        this.ctx = c.getApplicationContext(); this.feed = feed; this.spec = spec;
        this.schema = schema; this.taste = taste; this.style = style; this.ganVae = ganVae;
        this.poseMode = poseMode; this.customPose = customPose; this.rounderRig = rounderRig; this.coherentRecipes = coherentRecipes;
        this.lis = l; this.prev = prev;
    }

    void want(int n) { synchronized (lock) { if (n > wanted) { wanted = n; lock.notifyAll(); } } }
    void pause(boolean p) { synchronized (lock) { paused = p; lock.notifyAll(); } }
    void shutdown() { synchronized (lock) { stop = true; lock.notifyAll(); } }

    @Override public void run() {
        long h = 0; Decoder dec = null;
        try {
            if (prev != null) prev.join();
            lis.onStatus("Starting NPU\u2026");
            String[] err = new String[1];
            h = Native.create(ctx.getApplicationInfo().nativeLibraryDir, err);
            if (h == 0) { lis.onError("QNN init failed: " + err[0]); return; }
            lis.onStatus("Loading " + feed.label + " " + spec.label + "\u2026");
            long t0 = System.nanoTime();
            String e = Native.load(h, ModelStore.file(ctx, spec.ctx).getPath(), ModelStore.file(ctx, spec.cond).getPath(),
                    ModelStore.file(ctx, spec.vbias).getPath(), spec.steps,
                    feed.latH, feed.latW, feed.imgH, feed.imgW, feed.gFields, feed.gPad, feed.lFields, feed.lPad);
            if (e != null) { lis.onError("Model load failed: " + e); return; }
            boolean npuVae = false; String vaeNote;
            try {
                boolean useGan = ganVae && feed.hasGanVae();
                String ve = Native.loadVae(h, ModelStore.vaeCtx(ctx, feed.pickVaeAsset(useGan)).getPath());
                npuVae = ve == null; vaeNote = npuVae ? (useGan ? "GAN VAE on NPU" : "VAE on NPU") : "VAE NPU failed (" + ve + ")";
            } catch (Throwable t) { vaeNote = "VAE NPU failed (" + t + ")"; }
            if (!npuVae) {
                if (feed.cpuVaeFallback) dec = new Decoder(ctx);       // LiteRT CPU fallback (anime only)
                else { lis.onError(vaeNote); return; }
            }
            lis.onStatus(String.format("%s \u00b7 %s ready (%.1fs) \u00b7 %s", feed.label, spec.label, (System.nanoTime() - t0) / 1e9, vaeNote));

            Random rnd = new Random(System.nanoTime());
            float[] lat = new float[feed.latN()]; double[] st = new double[3], vm = new double[1];
            int[] px = new int[feed.imgN()];
            File dir = new File(ctx.getCacheDir(), "feed"); dir.mkdirs();
            String tag = feed.id + "_" + Long.toHexString(System.nanoTime());
            while (true) {
                synchronized (lock) {
                    boolean idled = false;
                    while (!stop && (paused || produced >= wanted)) {
                        if (!idled) { Native.setPerf(h, false); idled = true; }
                        lock.wait();
                    }
                    if (stop) break;
                }
                Item it = new Item();
                it.seed = rnd.nextLong() & 0x7fffffffffffL;
                int[][] gl = taste.sample(rnd, style, coherentRecipes); it.g = gl[0]; it.l = gl[1];
                float[] poseMask = null; boolean poseOn = false;
                if ("legit".equals(feed.id) && poseMode != 2) {
                    int lbIdx = schema.localIndex("leg_build"), stIdx = schema.localIndex("shoe_type"), lpIdx = schema.localIndex("leg_pose");
                    LegRig.Spec ps;
                    if (poseMode == 1 && customPose != null) {
                        ps = customPose.copy(); ps.rounder = rounderRig;
                        poseMask = LegRig.getMask(ps);
                    } else {
                        int bIdx = LegRig.buildIndexOf(schema.localValStr(lbIdx, lbIdx >= 0 ? it.l[lbIdx] : 0));
                        int sIdx = LegRig.shoeIndexOf(schema.localValStr(stIdx, stIdx >= 0 ? it.l[stIdx] : 0));
                        LegRig.Result pr = LegRig.pickRandom(rnd, bIdx, sIdx, rounderRig);
                        ps = pr.spec; poseMask = pr.mask;
                    }
                    if (poseMask != null) {
                        poseOn = true;
                        if (lpIdx >= 0) {
                            int lpId = schema.localValId(lpIdx, LegRig.POSE_LEG_POSE[ps.poseIdx]);
                            if (lpId > 0) it.l[lpIdx] = lpId;
                        }
                    }
                }
                it.caption = schema.caption(it.g, it.l);
                String ge = Native.generate(h, it.seed, it.g, it.l, poseMask, poseOn, lat, st);
                if (ge != null) { lis.onError("Generate failed: " + ge); return; }
                long t1 = System.nanoTime();
                String vae;
                if (npuVae) {
                    String de = Native.decodeLast(h, px, vm);
                    if (de != null) { lis.onError("VAE failed: " + de); return; }
                    it.bmp = Bitmap.createBitmap(px, feed.imgW, feed.imgH, Bitmap.Config.ARGB_8888);
                    vae = String.format("VAE %.1f ms (NPU)", vm[0]);
                } else {
                    it.bmp = dec.decode(lat);
                    vae = String.format("VAE %.0f ms (CPU)", (System.nanoTime() - t1) / 1e6);
                }
                it.genMs = st[2];
                it.file = new File(dir, tag + "_" + produced + ".jpg");
                try (FileOutputStream fo = new FileOutputStream(it.file)) { it.bmp.compress(Bitmap.CompressFormat.JPEG, 95, fo); }
                it.info = String.format("seed %d \u00b7 DiT %.0f ms (NPU %.0f) + %s", it.seed, st[2], st[0], vae);
                synchronized (lock) { produced++; }
                lis.onItem(it);
            }
        } catch (InterruptedException ie) {
            // shutdown
        } catch (Throwable t) {
            lis.onError(t.toString());
        } finally {
            if (dec != null) dec.close();
            if (h != 0) Native.destroy(h);
        }
    }
}
