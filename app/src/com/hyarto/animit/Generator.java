package com.hyarto.animit;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Random;

/** Worker thread that owns the QNN engine + TAEF2 decoder and produces feed items on demand (stays a few items ahead). */
final class Generator extends Thread {
    static final class Item {
        long seed; int[] g, l; String caption, info; File file; Bitmap bmp;
    }

    interface Listener {
        void onStatus(String s);
        void onItem(Item it);
        void onError(String e);
    }

    private final Context ctx; private final ModelStore.Spec spec; private final Schema schema; private final int style;
    private final Listener lis; private final Generator prev;
    private final Object lock = new Object();
    private int wanted = 0, produced = 0; private boolean paused = false, stop = false;

    Generator(Context c, ModelStore.Spec spec, Schema schema, int style, Listener l, Generator prev) {
        super("animit-gen");
        this.ctx = c.getApplicationContext(); this.spec = spec; this.schema = schema; this.style = style; this.lis = l; this.prev = prev;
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
            lis.onStatus("Loading " + spec.label + "\u2026");
            long t0 = System.nanoTime();
            String e = Native.load(h, ModelStore.file(ctx, spec.ctx).getPath(), ModelStore.file(ctx, spec.cond).getPath(),
                    ModelStore.file(ctx, spec.vbias).getPath(), spec.steps);
            if (e != null) { lis.onError("Model load failed: " + e); return; }
            dec = new Decoder(ctx);
            lis.onStatus(String.format("%s ready (%.1fs)", spec.label, (System.nanoTime() - t0) / 1e9));

            Random rnd = new Random(System.nanoTime());
            float[] lat = new float[36 * 24 * 32]; double[] st = new double[3];
            File dir = new File(ctx.getCacheDir(), "feed"); dir.mkdirs();
            String tag = Long.toHexString(System.nanoTime());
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
                it.g = schema.randomGlobal(rnd, style); it.l = schema.randomLocal(rnd);
                it.caption = schema.caption(it.g, it.l);
                String ge = Native.generate(h, it.seed, it.g, it.l, lat, st);
                if (ge != null) { lis.onError("Generate failed: " + ge); return; }
                long t1 = System.nanoTime();
                it.bmp = dec.decode(lat);
                double vaeMs = (System.nanoTime() - t1) / 1e6;
                it.file = new File(dir, tag + "_" + produced + ".jpg");
                try (FileOutputStream fo = new FileOutputStream(it.file)) { it.bmp.compress(Bitmap.CompressFormat.JPEG, 95, fo); }
                it.info = String.format("seed %d \u00b7 DiT %.0f ms (NPU %.0f) + VAE %.0f ms", it.seed, st[2], st[0], vaeMs);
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
