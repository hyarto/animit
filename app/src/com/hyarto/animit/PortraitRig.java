package com.hyarto.animit;

import android.graphics.Bitmap;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Procedural 3D hairless female upper-body pose rig for Portrait (256x512 -> mask 128x256).
 * Matches the Smooth-SDF 3D mannequin from body3d_mask.py + 2.5px Gaussian feather from prepare_portrait_cache.py.
 * Supports continuous per-image random poses (head yaw/pitch/roll, torso yaw, shoulder tilt, framing, arm poses)
 * as well as interactive Custom editing.
 */
final class PortraitRig {
    static final int MASK_W = 128, MASK_H = 256;
    static final float FEATHER_SIGMA = 2.5f;
    static final String[] ARM_NAMES = {"relaxed", "hand_cheek", "arm_raised", "hands_chest"};

    static final class Spec {
        int headYaw;    // -38..38 deg
        int headPitch;  // -16..16 deg
        int headRoll;   // -16..16 deg
        int torsoYaw;   // -38..38 deg
        int shTilt;     // -10..10 deg
        int armMode;    // 0..3
        boolean mirror;
        float headX;    // 0.40..0.60
        float headY;    // 0.22..0.35
        float scale;    // 0.125..0.178

        Spec(int headYaw, int headPitch, int headRoll, int torsoYaw, int shTilt,
             int armMode, boolean mirror, float headX, float headY, float scale) {
            this.headYaw = headYaw; this.headPitch = headPitch; this.headRoll = headRoll;
            this.torsoYaw = torsoYaw; this.shTilt = shTilt;
            this.armMode = armMode; this.mirror = mirror;
            this.headX = headX; this.headY = headY; this.scale = scale;
        }

        static Spec defaultSpec() { return new Spec(0, 0, 0, 0, 0, 0, false, 0.50f, 0.28f, 0.150f); }
        Spec copy() { return new Spec(headYaw, headPitch, headRoll, torsoYaw, shTilt, armMode, mirror, headX, headY, scale); }
        String key() {
            return headYaw + "|" + headPitch + "|" + headRoll + "|" + torsoYaw + "|" + shTilt + "|"
                    + armMode + "|" + (mirror ? 1 : 0) + "|" + Math.round(headX * 100) + "|"
                    + Math.round(headY * 100) + "|" + Math.round(scale * 1000);
        }
    }

    static final class Result {
        final Spec spec; final float[] mask;
        Result(Spec s, float[] m) { spec = s; mask = m; }
    }

    private static final int CACHE_MAX = 64;
    private static final LinkedHashMap<String, float[]> CACHE = new LinkedHashMap<String, float[]>(CACHE_MAX + 8, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) { return size() > CACHE_MAX; }
    };

    static float[] getMask(Spec s) {
        String k = s.key();
        synchronized (CACHE) { float[] hit = CACHE.get(k); if (hit != null) return hit; }
        float[] m = render(s);
        synchronized (CACHE) { CACHE.put(k, m); }
        return m;
    }

    private static byte[] BANK = null;
    private static int BANK_N = 0;

    static void loadBank(byte[] data) {
        if (data == null || data.length < 18) return;
        int magic = (data[0] & 0xFF) | ((data[1] & 0xFF) << 8) | ((data[2] & 0xFF) << 16) | ((data[3] & 0xFF) << 24);
        int count = (data[4] & 0xFF) | ((data[5] & 0xFF) << 8) | ((data[6] & 0xFF) << 16) | ((data[7] & 0xFF) << 24);
        if (magic != 0x50504F53 || count <= 0 || data.length < 8 + count * 10) return;
        BANK = data;
        BANK_N = count;
    }

    /** Sample from the empirical Japanese-UpperPortrait-400K training pose distribution (with tiny micro-jitter). */
    static Result pickInDistribution(Random rnd) {
        if (BANK == null || BANK_N <= 0) return pickRandom(rnd);
        int idx = rnd.nextInt(BANK_N);
        int off = 8 + idx * 10;
        int hy = BANK[off];
        int hp = BANK[off + 1];
        int hr = BANK[off + 2];
        int ty = BANK[off + 3];
        int st = BANK[off + 4];
        float hx = (BANK[off + 5] & 0xFF) / 255f;
        float hyf = (BANK[off + 6] & 0xFF) / 255f;
        float sc = (BANK[off + 7] & 0xFF) / 1000f;
        int am = BANK[off + 8] & 0xFF;
        boolean mir = (BANK[off + 9] & 0xFF) != 0;
        // 50% symmetric horizontal mirror + tiny continuous micro-jitter
        if (rnd.nextBoolean()) {
            hy = -hy; hr = -hr; ty = -ty; st = -st; hx = 1f - hx; mir = !mir;
        }
        hy = Math.max(-45, Math.min(45, hy + Math.round(u(rnd, -2f, 2f))));
        hp = Math.max(-20, Math.min(20, hp + Math.round(u(rnd, -1.5f, 1.5f))));
        hr = Math.max(-22, Math.min(22, hr + Math.round(u(rnd, -2f, 2f))));
        ty = Math.max(-45, Math.min(45, ty + Math.round(u(rnd, -2f, 2f))));
        st = Math.max(-14, Math.min(14, st + Math.round(u(rnd, -1.5f, 1.5f))));
        hx = Math.max(0.32f, Math.min(0.68f, hx + u(rnd, -0.01f, 0.01f)));
        hyf = Math.max(0.16f, Math.min(0.42f, hyf + u(rnd, -0.01f, 0.01f)));
        sc = Math.max(0.11f, Math.min(0.24f, sc + u(rnd, -0.005f, 0.005f)));
        Spec sp = new Spec(hy, hp, hr, ty, st, Math.min(3, am), mir, hx, hyf, sc);
        return new Result(sp, render(sp));
    }

    /** True continuous random upper-body portrait pose & framing. */
    static Result pickRandom(Random rnd) {
        int hy = Math.round(u(rnd, -34f, 34f));
        int hp = Math.round(u(rnd, -14f, 14f));
        int hr = Math.round(u(rnd, -14f, 14f));
        int ty = Math.round(u(rnd, -36f, 36f));
        int st = Math.round(u(rnd, -8f, 8f));
        float r = rnd.nextFloat();
        int am = r < 0.45f ? 0 : r < 0.67f ? 1 : r < 0.85f ? 2 : 3;
        boolean mirror = rnd.nextBoolean();
        float hx = u(rnd, 0.42f, 0.58f);
        float hyf = u(rnd, 0.23f, 0.34f);
        float sc = u(rnd, 0.128f, 0.174f);
        Spec sp = new Spec(hy, hp, hr, ty, st, am, mirror, hx, hyf, sc);
        return new Result(sp, render(sp));
    }

    static Bitmap toBitmap(float[] mask) {
        int[] px = new int[MASK_W * MASK_H];
        for (int i = 0; i < px.length; i++) {
            int v = Math.max(0, Math.min(255, Math.round(mask[i] * 255f)));
            px[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        return Bitmap.createBitmap(px, MASK_W, MASK_H, Bitmap.Config.ARGB_8888);
    }

    private static float u(Random r, float a, float b) { return a + (b - a) * r.nextFloat(); }

    private static float[][] rotEuler(float yaw, float pitch, float roll) {
        float cy = (float) Math.cos(yaw), sy = (float) Math.sin(yaw);
        float cp = (float) Math.cos(pitch), sp = (float) Math.sin(pitch);
        float cr = (float) Math.cos(roll), sr = (float) Math.sin(roll);
        return new float[][]{
            {cr * cy - sr * sp * sy, -sr * cp, cr * sy + sr * sp * cy},
            {sr * cy + cr * sp * sy,  cr * cp, sr * sy - cr * sp * cy},
            {-cp * sy,                sp,      cp * cy}
        };
    }

    private static float[] cross(float[] a, float[] b) {
        return new float[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
    }

    private static float[] unit(float[] a) {
        float l = (float) Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]);
        return l < 1e-6f ? new float[]{0, 0, 1} : new float[]{a[0] / l, a[1] / l, a[2] / l};
    }

    private static float[] headPt(float[] ch, float[][] rh, float sc, float lx, float ly, float lz) {
        return new float[]{
            ch[0] + sc * (rh[0][0] * lx + rh[0][1] * ly + rh[0][2] * lz),
            ch[1] + sc * (rh[1][0] * lx + rh[1][1] * ly + rh[1][2] * lz),
            ch[2] + sc * (rh[2][0] * lx + rh[2][1] * ly + rh[2][2] * lz)
        };
    }

    private static float[] lin(float[] a, float[] b, float sb) {
        return new float[]{a[0] + b[0] * sb, a[1] + b[1] * sb, a[2] + b[2] * sb};
    }

    private static float[] lin2(float[] a, float[] b, float sb, float[] c, float sc) {
        return new float[]{a[0] + b[0] * sb + c[0] * sc, a[1] + b[1] * sb + c[1] * sc, a[2] + b[2] * sb + c[2] * sc};
    }

    private static float[] lin3(float[] a, float[] b, float sb, float[] c, float sc, float[] d, float sd) {
        return new float[]{a[0] + b[0] * sb + c[0] * sc + d[0] * sd,
                           a[1] + b[1] * sb + c[1] * sc + d[1] * sd,
                           a[2] + b[2] * sb + c[2] * sc + d[2] * sd};
    }

    private static void sminEllip(float[] d, int W, int H, float cx, float cy, float rx, float ry, float ang, float k) {
        float ca = (float) Math.cos(-ang), sa = (float) Math.sin(-ang);
        float invRx = 1f / Math.max(rx, 1e-3f), invRy = 1f / Math.max(ry, 1e-3f);
        float invRx2 = invRx * invRx, invRy2 = invRy * invRy;
        float invK = 1f / k;
        for (int y = 0; y < H; y++) {
            float dy = y + 0.5f - cy;
            int row = y * W;
            for (int x = 0; x < W; x++) {
                float dx = x + 0.5f - cx;
                float lx = dx * ca - dy * sa;
                float ly = dx * sa + dy * ca;
                float nx = lx * invRx, ny = ly * invRy;
                float k0 = (float) Math.sqrt(nx * nx + ny * ny + 1e-8f);
                float nx2 = lx * invRx2, ny2 = ly * invRy2;
                float k1 = (float) Math.sqrt(nx2 * nx2 + ny2 * ny2 + 1e-8f);
                float de = k0 * (k0 - 1f) / k1;
                float da = d[row + x];
                float h = Math.max(k - Math.abs(da - de), 0f) * invK;
                d[row + x] = Math.min(da, de) - h * h * k * 0.25f;
            }
        }
    }

    private static void sminCap(float[] d, int W, int H, float ax, float ay, float bx, float by, float ra, float rb, float k) {
        float bax = bx - ax, bay = by - ay;
        float invBB = 1f / (bax * bax + bay * bay + 1e-6f);
        float dr = rb - ra, invK = 1f / k;
        for (int y = 0; y < H; y++) {
            float pay = y + 0.5f - ay;
            int row = y * W;
            for (int x = 0; x < W; x++) {
                float pax = x + 0.5f - ax;
                float t = (pax * bax + pay * bay) * invBB;
                if (t < 0f) t = 0f; else if (t > 1f) t = 1f;
                float dx = pax - bax * t, dy = pay - bay * t;
                float dc = (float) Math.sqrt(dx * dx + dy * dy + 1e-6f) - (ra + dr * t);
                float da = d[row + x];
                float h = Math.max(k - Math.abs(da - dc), 0f) * invK;
                d[row + x] = Math.min(da, dc) - h * h * k * 0.25f;
            }
        }
    }

    private static float[] gaussianBlur(float[] src, int w, int h, float sigma) {
        int r = (int) Math.ceil(sigma * 3f);
        float[] k = new float[2 * r + 1]; float sum = 0f;
        for (int i = -r; i <= r; i++) { k[i + r] = (float) Math.exp(-(i * i) / (2.0 * sigma * sigma)); sum += k[i + r]; }
        for (int i = 0; i < k.length; i++) k[i] /= sum;
        float[] tmp = new float[w * h], out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float a = 0f;
                for (int i = -r; i <= r; i++) a += src[row + Math.max(0, Math.min(w - 1, x + i))] * k[i + r];
                tmp[row + x] = a;
            }
        }
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float a = 0f;
                for (int i = -r; i <= r; i++) a += tmp[Math.max(0, Math.min(h - 1, y + i)) * w + x] * k[i + r];
                out[row + x] = a;
            }
        }
        return out;
    }

    static float[] render(Spec sp) {
        int W = MASK_W, H = MASK_H;
        float f = 1.8f * H, cx0 = W * 0.5f, cy0 = H * 0.5f;
        float sc = sp.scale * W;
        float ms = sp.mirror ? -1f : 1f;

        float hyRad = (float) Math.toRadians(sp.headYaw);
        float hpRad = (float) Math.toRadians(sp.headPitch);
        float hrRad = (float) Math.toRadians(sp.headRoll);
        float[][] rh = rotEuler(hyRad, hpRad, hrRad);
        float[] ch = {(sp.headX - 0.5f) * W, (sp.headY - 0.5f) * H, f};

        float ty = (float) Math.toRadians(sp.torsoYaw);
        float st = (float) Math.toRadians(sp.shTilt);
        float[] xt = {(float) (Math.cos(ty) * Math.cos(st)), (float) Math.sin(st), (float) (Math.sin(ty) * Math.cos(st))};
        float[] yt = unit(new float[]{(float) (-Math.sin(st) * 0.55), (float) Math.cos(st), 0f});
        float[] zt = unit(cross(xt, yt));
        if (zt[2] < 0f) { zt[0] = -zt[0]; zt[1] = -zt[1]; zt[2] = -zt[2]; }
        xt = unit(cross(yt, zt));

        float[] skullBase = headPt(ch, rh, sc, 0f, 0.92f, 0.18f);
        float[] pNeckTop = headPt(ch, rh, sc, 0f, 0.80f, 0.20f);
        float[] pMidSh = {skullBase[0], skullBase[1] + 1.38f * sc, skullBase[2] + 0.15f * sc};
        float[] pNeckBot = lin(pMidSh, yt, 0.35f * sc);

        float shHalf = 2.18f * sc;
        float[] pLsh = lin2(pMidSh, xt, shHalf, yt, 0.62f * sc);
        float[] pRsh = lin2(pMidSh, xt, -shHalf, yt, 0.62f * sc);

        float[] d = new float[W * H];
        java.util.Arrays.fill(d, 1e6f);
        float ks = 0.72f * sc;

        // 1. Head
        float cyaw = Math.abs((float) Math.cos(hyRad)), syaw = Math.abs((float) Math.sin(hyRad));
        addEllip(d, W, H, f, cx0, cy0, headPt(ch, rh, sc, 0f, -0.34f, 0.16f), (1.12f * cyaw + 1.32f * syaw) * sc, 1.30f * sc, hrRad, ks);
        addEllip(d, W, H, f, cx0, cy0, headPt(ch, rh, sc, 0f, 0.30f, -0.30f), (0.94f * cyaw + 0.90f * syaw) * sc, 0.92f * sc, hrRad, ks);
        addEllip(d, W, H, f, cx0, cy0, headPt(ch, rh, sc, 0f, 0.86f, -0.46f), (0.58f * cyaw + 0.66f * syaw) * sc, 0.60f * sc, hrRad, ks);

        // 2. Neck & trapezius
        addCap(d, W, H, f, cx0, cy0, pNeckTop, pNeckBot, 0.52f * sc, 0.62f * sc, ks);
        float[] pTrap = lin(pNeckTop, yt, 0.55f * sc);
        addCap(d, W, H, f, cx0, cy0, pTrap, pLsh, 0.44f * sc, 0.52f * sc, ks);
        addCap(d, W, H, f, cx0, cy0, pTrap, pRsh, 0.44f * sc, 0.52f * sc, ks);

        // 3. Torso & shoulders
        float tAng = (float) Math.atan2(xt[1], xt[0]);
        float ct = Math.abs((float) Math.cos(ty)), sty = Math.abs((float) Math.sin(ty));
        float chestW = (1.92f * ct + 1.08f * sty) * sc;
        addEllip(d, W, H, f, cx0, cy0, lin(pMidSh, yt, 1.95f * sc), chestW, 1.85f * sc, tAng, ks);
        addEllip(d, W, H, f, cx0, cy0, lin(pMidSh, yt, 4.30f * sc), chestW * 0.86f, 2.35f * sc, tAng, ks);
        addEllip(d, W, H, f, cx0, cy0, lin(pMidSh, yt, 7.10f * sc), chestW * 1.04f, 2.95f * sc, tAng, ks);
        addEllip(d, W, H, f, cx0, cy0, lin(pMidSh, yt, 10.2f * sc), chestW * 1.06f, 3.20f * sc, tAng, ks);
        addEllip(d, W, H, f, cx0, cy0, pLsh, 0.52f * sc, 0.58f * sc, tAng, ks);
        addEllip(d, W, H, f, cx0, cy0, pRsh, 0.52f * sc, 0.58f * sc, tAng, ks);

        // 4. Arms
        for (int s = 0; s < 2; s++) {
            float side = s == 0 ? 1f : -1f;
            float[] pSh = s == 0 ? pLsh : pRsh;
            boolean active = (side * ms > 0f);
            if (sp.armMode == 1 && active) {
                float[] pElb = lin3(pSh, xt, side * 0.85f * sc, yt, 3.1f * sc, zt, -0.5f * sc);
                float[] pWri = headPt(ch, rh, sc, side * 0.85f, 0.72f, -0.55f);
                float[] pCheek = headPt(ch, rh, sc, side * 0.75f, 0.15f, -0.55f);
                float[] pHand = {pWri[0] + (pCheek[0] - pWri[0]) * 0.75f, pWri[1] + (pCheek[1] - pWri[1]) * 0.75f, pWri[2] + (pCheek[2] - pWri[2]) * 0.75f};
                addCap(d, W, H, f, cx0, cy0, pSh, pElb, 0.54f * sc, 0.44f * sc, ks);
                addCap(d, W, H, f, cx0, cy0, pElb, pWri, 0.43f * sc, 0.34f * sc, ks);
                addCap(d, W, H, f, cx0, cy0, pWri, pHand, 0.34f * sc, 0.25f * sc, ks);
            } else if (sp.armMode == 2 && active) {
                float[] pElb = lin3(pSh, xt, side * 1.95f * sc, yt, -0.55f * sc, zt, -0.2f * sc);
                float[] pWri = headPt(ch, rh, sc, side * 1.25f, -0.25f, 0.05f);
                addCap(d, W, H, f, cx0, cy0, pSh, pElb, 0.54f * sc, 0.44f * sc, ks);
                addCap(d, W, H, f, cx0, cy0, pElb, pWri, 0.43f * sc, 0.33f * sc, ks);
            } else if (sp.armMode == 3) {
                float[] pElb = lin3(pSh, xt, side * 0.65f * sc, yt, 3.3f * sc, zt, -0.3f * sc);
                float[] pWri = lin3(pMidSh, xt, side * 0.55f * sc, yt, 2.5f * sc, zt, -0.8f * sc);
                addCap(d, W, H, f, cx0, cy0, pSh, pElb, 0.54f * sc, 0.44f * sc, ks);
                addCap(d, W, H, f, cx0, cy0, pElb, pWri, 0.43f * sc, 0.33f * sc, ks);
            } else {
                float[] out = unit(new float[]{xt[0] * side * 0.22f + yt[0] * 0.97f, xt[1] * side * 0.22f + yt[1] * 0.97f, xt[2] * side * 0.22f + yt[2] * 0.97f});
                float[] pElb = lin(pSh, out, 3.5f * sc);
                float[] pWri = lin2(pElb, xt, side * 0.16f * sc, yt, 3.17f * sc);
                addCap(d, W, H, f, cx0, cy0, pSh, pElb, 0.54f * sc, 0.44f * sc, ks);
                addCap(d, W, H, f, cx0, cy0, pElb, pWri, 0.43f * sc, 0.33f * sc, ks);
            }
        }

        float[] mask = new float[W * H];
        for (int i = 0; i < mask.length; i++) {
            float v = 0.5f - d[i] * 0.85f;
            mask[i] = v < 0f ? 0f : v > 1f ? 1f : v;
        }
        float[] feath = gaussianBlur(mask, W, H, FEATHER_SIGMA);
        for (int i = 0; i < feath.length; i++) {
            float v = feath[i] < 0f ? 0f : feath[i] > 1f ? 1f : feath[i];
            feath[i] = Math.round(v * 255f) / 255f;
        }
        return feath;
    }

    private static void addEllip(float[] d, int W, int H, float f, float cx0, float cy0,
                                 float[] p3, float rx, float ry, float ang, float ks) {
        float s = f / p3[2];
        sminEllip(d, W, H, p3[0] * s + cx0, p3[1] * s + cy0, rx * s, ry * s, ang, ks);
    }

    private static void addCap(float[] d, int W, int H, float f, float cx0, float cy0,
                               float[] p3a, float[] p3b, float ra, float rb, float ks) {
        float sa = f / p3a[2], sb = f / p3b[2];
        sminCap(d, W, H, p3a[0] * sa + cx0, p3a[1] * sa + cy0, p3b[0] * sb + cx0, p3b[1] * sb + cy0, ra * sa, rb * sb, ks);
    }
}
