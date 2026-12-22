package com.hyarto.animit;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Random;

/** Worker thread that owns the QNN engine (DiT + TAEF2 + optional Portrait 2x SR v1/v2 on Hexagon NPU). */
final class Generator extends Thread {
    static final class Item {
        long seed; int[] g, l; float[] lat; String caption, info; File file; Bitmap bmp, hdBmp; boolean liked; double genMs, hdMs;
        int rev = 0;
    }

    interface Listener {
        void onStatus(String s);
        void onItem(Item it);
        void onError(String e);
    }

    interface ReposeCallback {
        void onReposed(Item it);
    }

    private final Context ctx; private final ModelStore.Feed feed; private final ModelStore.Spec spec;
    private final Schema schema; private final Taste taste; private final int style; private final boolean ganVae;
    private final int poseMode; private final LegRig.Spec customPose; private final boolean rounderRig, coherentRecipes;
    private final int portraitPoseMode; private final PortraitRig.Spec customPortraitPose;
    private volatile boolean portraitInDistRepose;
    private final int portraitSrMode; // 0 = Pixel SR v1, 1 = Latent+Pixel SR v2, 2 = Off
    private final Listener lis; private final Generator prev;
    private final Object lock = new Object();
    private int wanted = 0, produced = 0; private boolean paused = false, stop = false;
    private Item reposeItem = null; private ReposeCallback reposeCb = null;
    private Item upscaleItem = null; private ReposeCallback upscaleCb = null;

    Generator(Context c, ModelStore.Feed feed, ModelStore.Spec spec, Schema schema, Taste taste, int style, boolean ganVae,
              int poseMode, LegRig.Spec customPose, boolean rounderRig, boolean coherentRecipes,
              int portraitPoseMode, PortraitRig.Spec customPortraitPose, boolean portraitInDistRepose, int portraitSrMode,
              Listener l, Generator prev) {
        super("animit-gen");
        this.ctx = c.getApplicationContext(); this.feed = feed; this.spec = spec;
        this.schema = schema; this.taste = taste; this.style = style; this.ganVae = ganVae;
        this.poseMode = poseMode; this.customPose = customPose; this.rounderRig = rounderRig; this.coherentRecipes = coherentRecipes;
        this.portraitPoseMode = portraitPoseMode; this.customPortraitPose = customPortraitPose;
        this.portraitInDistRepose = portraitInDistRepose; this.portraitSrMode = portraitSrMode;
        this.lis = l; this.prev = prev;
    }

    void setPortraitInDistRepose(boolean on) { this.portraitInDistRepose = on; }
    void want(int n) { synchronized (lock) { if (n > wanted) { wanted = n; lock.notifyAll(); } } }
    void pause(boolean p) { synchronized (lock) { paused = p; lock.notifyAll(); } }
    void shutdown() { synchronized (lock) { stop = true; lock.notifyAll(); } }
    void repose(Item it, ReposeCallback cb) {
        synchronized (lock) { reposeItem = it; reposeCb = cb; lock.notifyAll(); }
    }
    void upscale(Item it, ReposeCallback cb) {
        synchronized (lock) { upscaleItem = it; upscaleCb = cb; lock.notifyAll(); }
    }

    private float[] buildPoseMask(Random rnd, int[] l, boolean forceRandom) {
        if ("legit".equals(feed.id)) {
            if (!forceRandom && poseMode == 2) return null;
            int lbIdx = schema.localIndex("leg_build"), stIdx = schema.localIndex("shoe_type"), lpIdx = schema.localIndex("leg_pose");
            LegRig.Spec ps; float[] mask;
            if (!forceRandom && poseMode == 1 && customPose != null) {
                ps = customPose.copy(); ps.rounder = rounderRig;
                mask = LegRig.getMask(ps);
            } else {
                int bIdx = LegRig.buildIndexOf(schema.localValStr(lbIdx, lbIdx >= 0 ? l[lbIdx] : 0));
                int sIdx = LegRig.shoeIndexOf(schema.localValStr(stIdx, stIdx >= 0 ? l[stIdx] : 0));
                LegRig.Result pr = LegRig.pickRandom(rnd, bIdx, sIdx, rounderRig);
                ps = pr.spec; mask = pr.mask;
            }
            if (mask != null && lpIdx >= 0) {
                int lpId = schema.localValId(lpIdx, LegRig.POSE_LEG_POSE[ps.poseIdx]);
                if (lpId > 0) l[lpIdx] = lpId;
            }
            return mask;
        }
        if ("portrait".equals(feed.id)) {
            if (!forceRandom && portraitPoseMode == 2) return null;
            if (!forceRandom && portraitPoseMode == 1 && customPortraitPose != null) {
                return PortraitRig.getMask(customPortraitPose);
            }
            if (forceRandom && portraitInDistRepose) {
                return PortraitRig.pickInDistribution(rnd).mask;
            }
            return PortraitRig.pickRandom(rnd).mask;
        }
        return null;
    }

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
                if (feed.cpuVaeFallback) dec = new Decoder(ctx);
                else { lis.onError(vaeNote); return; }
            }
            boolean srReady = false;
            if ("portrait".equals(feed.id) && portraitSrMode != 2) {
                String srAsset = portraitSrMode == 1 ? "portrait_latent_sr2x_v75.ctx.bin" : "portrait_sr2x_v75.ctx.bin";
                try {
                    String se = Native.loadSr(h, ModelStore.vaeCtx(ctx, srAsset).getPath());
                    srReady = se == null;
                    if (srReady) vaeNote += (portraitSrMode == 1 ? " + Latent SR v2" : " + Pixel SR v1");
                } catch (Throwable ignored) {}
            }
            lis.onStatus(String.format("%s \u00b7 %s ready (%.1fs) \u00b7 %s", feed.label, spec.label, (System.nanoTime() - t0) / 1e9, vaeNote));

            Random rnd = new Random(System.nanoTime());
            float[] lat = new float[feed.latN()]; double[] st = new double[3], vm = new double[1], sm = new double[1];
            int[] px = new int[feed.imgN()];
            int[] srOut = srReady ? new int[feed.imgN() * 4] : null;
            File dir = new File(ctx.getCacheDir(), "feed"); dir.mkdirs();
            String tag = feed.id + "_" + Long.toHexString(System.nanoTime());
            while (true) {
                Item rpTarget = null; ReposeCallback rpCb = null;
                Item upTarget = null; ReposeCallback upCb = null;
                synchronized (lock) {
                    boolean idled = false;
                    while (!stop && reposeItem == null && upscaleItem == null && (paused || produced >= wanted)) {
                        if (!idled) { Native.setPerf(h, false); idled = true; }
                        lock.wait();
                    }
                    if (stop) break;
                    if (reposeItem != null) {
                        rpTarget = reposeItem; rpCb = reposeCb;
                        reposeItem = null; reposeCb = null;
                    } else if (upscaleItem != null) {
                        upTarget = upscaleItem; upCb = upscaleCb;
                        upscaleItem = null; upscaleCb = null;
                    }
                }
                if (upTarget != null) {
                    if (srReady && upTarget.hdBmp == null) {
                        Bitmap src = upTarget.bmp;
                        if (src == null && upTarget.file != null) src = BitmapFactory.decodeFile(upTarget.file.getPath());
                        if (src != null && src.getWidth() == feed.imgW && src.getHeight() == feed.imgH) {
                            src.getPixels(px, 0, feed.imgW, 0, 0, feed.imgW, feed.imgH);
                            String se = Native.runSr(h, px, upTarget.lat, srOut, sm);
                            if (se == null) {
                                upTarget.hdBmp = Bitmap.createBitmap(srOut, feed.imgW * 2, feed.imgH * 2, Bitmap.Config.ARGB_8888);
                                upTarget.hdMs = sm[0];
                                if (upTarget.file != null) {
                                    try (FileOutputStream fo = new FileOutputStream(upTarget.file)) {
                                        upTarget.hdBmp.compress(Bitmap.CompressFormat.JPEG, 95, fo);
                                    }
                                }
                            }
                        }
                    }
                    if (upCb != null) upCb.onReposed(upTarget);
                    continue;
                }
                boolean isRepose = rpTarget != null;
                Item it = isRepose ? rpTarget : new Item();
                if (!isRepose) {
                    it.seed = rnd.nextLong() & 0x7fffffffffffL;
                    int[][] gl = taste.sample(rnd, style, coherentRecipes); it.g = gl[0]; it.l = gl[1];
                } else {
                    it.hdBmp = null; it.hdMs = 0;
                }
                float[] poseMask = buildPoseMask(rnd, it.l, isRepose);
                boolean poseOn = poseMask != null;
                it.caption = schema.caption(it.g, it.l);
                String ge = Native.generate(h, it.seed, it.g, it.l, poseMask, poseOn, lat, st);
                if (ge != null) { lis.onError("Generate failed: " + ge); return; }
                if ("portrait".equals(feed.id) && portraitSrMode == 1) it.lat = lat.clone();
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
                if (!isRepose || it.file == null) it.file = new File(dir, tag + "_" + produced + ".jpg");
                try (FileOutputStream fo = new FileOutputStream(it.file)) { it.bmp.compress(Bitmap.CompressFormat.JPEG, 95, fo); }
                it.info = String.format("seed %d \u00b7 DiT %.0f ms (NPU %.0f) + %s", it.seed, st[2], st[0], vae);
                if (isRepose) {
                    it.rev++;
                    if (rpCb != null) rpCb.onReposed(it);
                } else {
                    synchronized (lock) { produced++; }
                    lis.onItem(it);
                }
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
