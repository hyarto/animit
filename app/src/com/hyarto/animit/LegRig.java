package com.hyarto.animit;

import android.graphics.Bitmap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

/**
 * Procedural 3D lower-body leg-and-foot pose rig (Java port of Legit-DiT-LiteRT legrig.ts).
 * Supports both:
 *   - Rounder (v2): anatomical Catmull-Rom profile + morphological closing/rounding + 2px Gaussian feather
 *   - Training rig (v1): direct coverage >= 0.10 silhouette + 2px Gaussian feather (matches Python leg_rig.py)
 */
final class LegRig {
    static final int MASK_W = 96, MASK_H = 144;
    static final float FEATHER_RADIUS = 2.0f;
    private static final float FEMUR = 0.447f, SHIN = 0.415f;
    private static final int N_RING = 28;
    private static final float[] COS_A = new float[N_RING], SIN_A = new float[N_RING];
    static {
        for (int i = 0; i < N_RING; i++) {
            double a = (i * 2.0 * Math.PI) / N_RING;
            COS_A[i] = (float) Math.cos(a);
            SIN_A[i] = (float) Math.sin(a);
        }
    }

    static final String[] POSE_NAMES = {"parallel", "wide", "stagger", "cross", "heel_up", "bent"};
    static final String[] POSE_LEG_POSE = {"feet_together", "feet_apart", "staggered_feet", "ankles_crossed", "weight_shift", "weight_shift"};
    static final String[] BUILDS = {"slim", "athletic", "curvy"};
    static final float[] BUILD_SCALE = {0.86f, 1.0f, 1.16f};
    static final String[] SHOES = {"flat", "sneaker", "heel", "boot"};
    static final int[][] VIEWS = {{0, 0}, {-18, 0}, {18, 0}, {-32, 3}, {32, -3}, {10, 6}};

    static final class Foot {
        float x, y, lift, yaw, pitch, kneeYaw;
        Foot(float x, float y, float lift, float yaw, float pitch, float kneeYaw) {
            this.x = x; this.y = y; this.lift = lift; this.yaw = yaw; this.pitch = pitch; this.kneeYaw = kneeYaw;
        }
    }

    static final class Pose {
        final String name; final Foot left, right;
        float pelvisX, pelvisY, pelvisZ, pelvisYaw;
        Pose(String n, Foot l, Foot r, float px, float py, float pz, float pyaw) {
            name = n; left = l; right = r; pelvisX = px; pelvisY = py; pelvisZ = pz; pelvisYaw = pyaw;
        }
    }

    static final Pose[] PRESETS = {
        new Pose("parallel", new Foot(-0.125f, 0.014f, 0, -8, 0, 0), new Foot(0.126f, 0.0f, 0, 9, 0, 0), 0, 0, 0.962f, 0),
        new Pose("wide",     new Foot(-0.201f, 0.036f, 0, -15, 0, 0), new Foot(0.199f, -0.030f, 0, 15, 0, 0), 0, 0, 0.954f, 0),
        new Pose("stagger",  new Foot(-0.141f, 0.184f, 0, -9, 0, 0), new Foot(0.135f, -0.105f, 0, 14, 0, 0), 0.026f, -0.015f, 0.930f, 9),
        new Pose("cross",    new Foot(0.073f, 0.171f, 0, -13, 0, -17), new Foot(0.141f, -0.078f, 0, 15, 0, 0), 0.025f, 0, 0.927f, -8),
        new Pose("heel_up",  new Foot(-0.154f, 0.070f, 0, -11, 0, 0), new Foot(0.184f, -0.097f, 0, 14, -27, 12), -0.032f, 0, 0.948f, -9),
        new Pose("bent",     new Foot(-0.138f, 0.088f, 0, -11, 0, 0), new Foot(0.146f, -0.250f, 0.15f, 8, -23, 10), -0.042f, 0, 0.957f, -7),
    };

    static final class Spec {
        int poseIdx;   // 0..5
        int buildIdx;  // 0..2
        int shoeIdx;   // 0..3
        int yaw;       // -45..45 deg
        int pitch;     // -8..8 deg
        int jitter;    // 0 = exact preset
        boolean rounder; // true = LiteRT v2 rounder, false = Training rig v1

        Spec(int poseIdx, int buildIdx, int shoeIdx, int yaw, int pitch, int jitter, boolean rounder) {
            this.poseIdx = poseIdx; this.buildIdx = buildIdx; this.shoeIdx = shoeIdx;
            this.yaw = yaw; this.pitch = pitch; this.jitter = jitter; this.rounder = rounder;
        }
        Spec copy() { return new Spec(poseIdx, buildIdx, shoeIdx, yaw, pitch, jitter, rounder); }
        String key() { return poseIdx + "|" + buildIdx + "|" + shoeIdx + "|" + yaw + "|" + pitch + "|" + jitter + "|" + (rounder ? 1 : 0); }
    }

    static final class Result {
        final Spec spec; final float[] mask;
        Result(Spec s, float[] m) { spec = s; mask = m; }
    }

    private static final int CACHE_MAX = 160;
    private static final LinkedHashMap<String, float[]> CACHE = new LinkedHashMap<String, float[]>(CACHE_MAX + 16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, float[]> eldest) { return size() > CACHE_MAX; }
    };

    static int buildIndexOf(String legBuild) {
        if ("slim".equals(legBuild)) return 0;
        if ("thick".equals(legBuild) || "curvy".equals(legBuild)) return 2;
        return 1;
    }

    static int shoeIndexOf(String shoeType) {
        if (shoeType == null) return 0;
        if ("sneaker".equals(shoeType)) return 1;
        if (shoeType.contains("boot")) return 3;
        if ("pump".equals(shoeType) || "slingback".equals(shoeType) || "wedge".equals(shoeType) || "platform".equals(shoeType)) return 2;
        return 0;
    }

    static float[] getMask(Spec s) {
        String k = s.key();
        synchronized (CACHE) { float[] hit = CACHE.get(k); if (hit != null) return hit; }
        float[] m = render(s);
        if (m == null) return null;
        synchronized (CACHE) { CACHE.put(k, m); }
        return m;
    }

    static Result pickRandom(Random rnd, int buildIdx, int shoeIdx, boolean rounder) {
        int total = PRESETS.length * VIEWS.length;
        int start = rnd.nextInt(total);
        for (int n = 0; n < total; n++) {
            int idx = (start + n) % total;
            int pi = idx / VIEWS.length, vi = idx % VIEWS.length;
            int jitter = rnd.nextFloat() < 0.65f ? (1 + rnd.nextInt(5000)) : 0;
            Spec s = new Spec(pi, buildIdx, shoeIdx, VIEWS[vi][0], VIEWS[vi][1], jitter, rounder);
            float[] m = getMask(s);
            if (m != null) return new Result(s, m);
        }
        Spec fb = new Spec(0, 1, 0, 0, 0, 0, rounder);
        float[] m = getMask(fb);
        return new Result(fb, m != null ? m : new float[MASK_W * MASK_H]);
    }

    static Bitmap toBitmap(float[] mask) {
        int[] px = new int[MASK_W * MASK_H];
        for (int i = 0; i < px.length; i++) {
            int v = Math.max(0, Math.min(255, Math.round(mask[i] * 255f)));
            px[i] = 0xFF000000 | (v << 16) | (v << 8) | v;
        }
        return Bitmap.createBitmap(px, MASK_W, MASK_H, Bitmap.Config.ARGB_8888);
    }

    // ------------------------------------------------------------------ 3D math
    private static float[] add(float[] a, float[] b) { return new float[]{a[0] + b[0], a[1] + b[1], a[2] + b[2]}; }
    private static float[] sub(float[] a, float[] b) { return new float[]{a[0] - b[0], a[1] - b[1], a[2] - b[2]}; }
    private static float[] mul(float[] a, float s) { return new float[]{a[0] * s, a[1] * s, a[2] * s}; }
    private static float dot(float[] a, float[] b) { return a[0] * b[0] + a[1] * b[1] + a[2] * b[2]; }
    private static float[] cross(float[] a, float[] b) { return new float[]{a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]}; }
    private static float norm(float[] a) { return (float) Math.sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]); }
    private static float[] unit(float[] a) { float l = norm(a); return l < 1e-8f ? new float[]{0, 0, 1} : mul(a, 1f / l); }
    private static float clip(float x, float a, float b) { return Math.max(a, Math.min(b, x)); }

    private static float[][] rotZ(float deg) {
        float c = (float) Math.cos(Math.toRadians(deg)), s = (float) Math.sin(Math.toRadians(deg));
        return new float[][]{{c, -s, 0}, {s, c, 0}, {0, 0, 1}};
    }
    private static float[][] rotX(float deg) {
        float c = (float) Math.cos(Math.toRadians(deg)), s = (float) Math.sin(Math.toRadians(deg));
        return new float[][]{{1, 0, 0}, {0, c, -s}, {0, s, c}};
    }
    private static float[] apply(float[][] m, float[] v) { return new float[]{dot(m[0], v), dot(m[1], v), dot(m[2], v)}; }
    private static float[][] matmul(float[][] a, float[][] b) {
        float[][] r = new float[3][3];
        for (int i = 0; i < 3; i++) for (int j = 0; j < 3; j++) r[i][j] = a[i][0] * b[0][j] + a[i][1] * b[1][j] + a[i][2] * b[2][j];
        return r;
    }

    private static float[] solveKnee(float[] hip, float[] ankle, float kneeYaw) {
        float[] diff = sub(ankle, hip); float len = norm(diff);
        if (!(Math.abs(FEMUR - SHIN) < len && len < FEMUR + SHIN)) return null;
        float[] down = mul(diff, 1f / len);
        float[] pole = apply(rotZ(kneeYaw), new float[]{0, 1, 0});
        float[] bend = unit(sub(pole, mul(down, dot(pole, down))));
        float along = (FEMUR * FEMUR - SHIN * SHIN + len * len) / (2f * len);
        float h = (float) Math.sqrt(Math.max(0f, FEMUR * FEMUR - along * along));
        float[] knee = add(add(hip, mul(down, along)), mul(bend, h));
        float[] thigh = unit(sub(knee, hip));
        float flex = (float) Math.toDegrees(Math.acos(clip(dot(thigh, unit(sub(ankle, knee))), -1, 1)));
        float hipFwd = (float) Math.toDegrees(Math.atan2(thigh[1], -thigh[2]));
        float hipLat = (float) Math.toDegrees(Math.asin(clip(thigh[0], -1, 1)));
        if (!(flex >= 0 && flex <= 115 && hipFwd >= -28 && hipFwd <= 75 && Math.abs(hipLat) <= 37)) return null;
        return knee;
    }

    private static final class Mesh {
        final float[] v; final int[] f;
        Mesh(float[] v, int[] f) { this.v = v; this.f = f; }
    }

    private static Mesh ringMesh(float[][][] rings) {
        int nr = rings.length, n = N_RING;
        float[] v = new float[nr * n * 3];
        for (int r = 0; r < nr; r++) for (int k = 0; k < n; k++) {
            int o = (r * n + k) * 3;
            v[o] = rings[r][k][0]; v[o + 1] = rings[r][k][1]; v[o + 2] = rings[r][k][2];
        }
        int nTris = (nr - 1) * n * 2 + 2 * (n - 2);
        int[] f = new int[nTris * 3]; int p = 0;
        for (int r = 0; r < nr - 1; r++) for (int k = 0; k < n; k++) {
            int a = r * n + k, b = r * n + ((k + 1) % n);
            f[p++] = a; f[p++] = b; f[p++] = b + n;
            f[p++] = a; f[p++] = b + n; f[p++] = a + n;
        }
        int top = (nr - 1) * n;
        for (int k = 1; k < n - 1; k++) { f[p++] = 0; f[p++] = k + 1; f[p++] = k; }
        for (int k = 1; k < n - 1; k++) { f[p++] = top; f[p++] = top + k; f[p++] = top + k + 1; }
        return new Mesh(v, f);
    }

    private static float[] curve(float[][] keys, float at) {
        int n = keys.length, m = keys[0].length - 1;
        float[] res = new float[m];
        if (at <= keys[0][0]) { System.arraycopy(keys[0], 1, res, 0, m); return res; }
        if (at >= keys[n - 1][0]) { System.arraycopy(keys[n - 1], 1, res, 0, m); return res; }
        int i = 0; while (keys[i + 1][0] < at) i++;
        float[] k0 = keys[Math.max(i - 1, 0)], k1 = keys[i], k2 = keys[i + 1], k3 = keys[Math.min(i + 2, n - 1)];
        float h = k2[0] - k1[0], u = (at - k1[0]) / h, u2 = u * u, u3 = u2 * u;
        for (int c = 0; c < m; c++) {
            float y0 = k0[c + 1], y1 = k1[c + 1], y2 = k2[c + 1], y3 = k3[c + 1];
            float m1 = i == 0 ? (y2 - y1) / h : (y2 - y0) / (k2[0] - k0[0]);
            float m2 = i + 2 >= n ? (y2 - y1) / h : (y3 - y1) / (k3[0] - k1[0]);
            res[c] = (2 * u3 - 3 * u2 + 1) * y1 + (u3 - 2 * u2 + u) * h * m1 + (-2 * u3 + 3 * u2) * y2 + (u3 - u2) * h * m2;
        }
        return res;
    }

    private static float[][] ring(float[] c, float[] right, float[] front, float w, float d) {
        float[][] r = new float[N_RING][3];
        for (int i = 0; i < N_RING; i++) {
            float cw = COS_A[i] * w, sd = SIN_A[i] * d;
            r[i][0] = c[0] + right[0] * cw + front[0] * sd;
            r[i][1] = c[1] + right[1] * cw + front[1] * sd;
            r[i][2] = c[2] + right[2] * cw + front[2] * sd;
        }
        return r;
    }

    private static Mesh limb(float[] hip, float[] knee, float[] ankle, float[] instep, float scale, float yaw, float[] pel, float side, boolean rounder) {
        float L1 = norm(sub(knee, hip)), L2 = norm(sub(ankle, knee)), L3 = norm(sub(instep, ankle));
        if (!rounder) {
            float total = L1 + L2 + L3;
            float[][] keys = {
                {0, .104f, .108f}, {.12f * L1, .103f, .108f}, {.35f * L1, .092f, .098f}, {.62f * L1, .076f, .084f},
                {.85f * L1, .063f, .069f}, {L1, .056f, .062f}, {L1 + .10f * L2, .057f, .064f}, {L1 + .26f * L2, .060f, .069f},
                {L1 + .46f * L2, .053f, .063f}, {L1 + .70f * L2, .040f, .047f}, {L1 + .88f * L2, .033f, .037f},
                {L1 + L2, .031f, .035f}, {total, .028f, .028f}
            };
            int NS = 24; float ds = total / (NS - 1), win = 0.075f;
            float[] tw = new float[7]; float wsum = 0;
            for (int k = -3; k <= 3; k++) { tw[k + 3] = (float) Math.exp(-(k * k) / 4.5); wsum += tw[k + 3]; }
            float[][] centers = new float[NS][3];
            for (int i = 0; i < NS; i++) {
                float s0 = i * ds; float cx = 0, cy = 0, cz = 0;
                for (int k = -3; k <= 3; k++) {
                    float s = clip(s0 + (k * win) / 3f, 0, total);
                    float[] pt = s <= L1 ? add(hip, mul(sub(knee, hip), s / L1))
                            : s <= L1 + L2 ? add(knee, mul(sub(ankle, knee), (s - L1) / L2))
                            : add(ankle, mul(sub(instep, ankle), (s - L1 - L2) / L3));
                    float w = tw[k + 3] / wsum;
                    cx += pt[0] * w; cy += pt[1] * w; cz += pt[2] * w;
                }
                centers[i][0] = cx; centers[i][1] = cy; centers[i][2] = cz;
            }
            centers[0] = hip; centers[NS - 1] = instep;
            float[] across = apply(rotZ(yaw), new float[]{1, 0, 0});
            float[][][] rings = new float[NS][][];
            for (int i = 0; i < NS; i++) {
                float[] wd = curve(keys, i * ds);
                float[] down = unit(sub(centers[Math.min(i + 1, NS - 1)], centers[Math.max(0, i - 1)]));
                float[] right = unit(sub(across, mul(down, dot(across, down))));
                float[] front = cross(right, down);
                rings[i] = ring(centers[i], right, front, wd[0] * scale, wd[1] * scale);
            }
            return ringMesh(rings);
        }
        // Rounder v2: start smoothly inside pelvis (hipTop) so hip-to-thigh junction has no notch or flat cap
        float[][] R = rotZ(yaw);
        float[] hipTop = add(pel, apply(R, new float[]{side * (0.048f + 0.016f * scale), 0f, 0.088f}));
        float L0 = norm(sub(hip, hipTop));
        float total = L0 + L1 + L2 + L3;
        float[][] keys = {
            {0f, .082f, .088f}, {.55f * L0, .098f, .102f}, {L0, .103f, .107f},
            {L0 + .16f * L1, .101f, .106f}, {L0 + .38f * L1, .091f, .097f}, {L0 + .64f * L1, .076f, .083f},
            {L0 + .86f * L1, .063f, .069f}, {L0 + L1, .056f, .062f}, {L0 + L1 + .12f * L2, .057f, .064f},
            {L0 + L1 + .28f * L2, .060f, .069f}, {L0 + L1 + .48f * L2, .053f, .062f}, {L0 + L1 + .72f * L2, .040f, .047f},
            {L0 + L1 + .89f * L2, .033f, .037f}, {L0 + L1 + L2, .031f, .035f}, {total, .028f, .028f}
        };
        int NS = 30; float ds = total / (NS - 1), win = 0.095f;
        float[] tw = new float[9]; float wsum = 0;
        for (int k = -4; k <= 4; k++) { tw[k + 4] = (float) Math.exp(-(k * k) / 5.0); wsum += tw[k + 4]; }
        float[][] centers = new float[NS][3];
        for (int i = 0; i < NS; i++) {
            float s0 = i * ds; float cx = 0, cy = 0, cz = 0;
            for (int k = -4; k <= 4; k++) {
                float s = clip(s0 + (k * win) / 4f, 0, total);
                float[] pt = s <= L0 ? add(hipTop, mul(sub(hip, hipTop), s / L0))
                        : s <= L0 + L1 ? add(hip, mul(sub(knee, hip), (s - L0) / L1))
                        : s <= L0 + L1 + L2 ? add(knee, mul(sub(ankle, knee), (s - L0 - L1) / L2))
                        : add(ankle, mul(sub(instep, ankle), (s - L0 - L1 - L2) / L3));
                float w = tw[k + 4] / wsum;
                cx += pt[0] * w; cy += pt[1] * w; cz += pt[2] * w;
            }
            centers[i][0] = cx; centers[i][1] = cy; centers[i][2] = cz;
        }
        centers[0] = hipTop; centers[NS - 1] = instep;
        float[] across = apply(R, new float[]{1, 0, 0});
        float[][][] rings = new float[NS][][];
        for (int i = 0; i < NS; i++) {
            float[] wd = curve(keys, i * ds);
            float[] down = unit(sub(centers[Math.min(i + 1, NS - 1)], centers[Math.max(0, i - 1)]));
            float[] right = unit(sub(across, mul(down, dot(across, down))));
            float[] front = cross(right, down);
            rings[i] = ring(centers[i], right, front, wd[0] * scale, wd[1] * scale);
        }
        return ringMesh(rings);
    }

    private static float[][] soleSections(int shoeIdx) {
        if (shoeIdx == 2) return new float[][]{{-.063f,.022f,.005f,.067f},{-.045f,.030f,.045f,.082f},{.010f,.035f,.047f,.091f},{.069f,.046f,.012f,.062f},{.132f,.043f,.005f,.044f},{.188f,.009f,.009f,.026f}};
        if (shoeIdx == 3) return new float[][]{{-.072f,.034f,.006f,.103f},{-.042f,.048f,.004f,.125f},{.035f,.051f,.004f,.108f},{.108f,.057f,.004f,.071f},{.174f,.040f,.009f,.054f},{.196f,.012f,.015f,.038f}};
        if (shoeIdx == 1) return new float[][]{{-.068f,.034f,.012f,.077f},{-.043f,.049f,.004f,.094f},{.036f,.050f,.004f,.086f},{.111f,.056f,.005f,.066f},{.174f,.040f,.010f,.053f},{.196f,.013f,.016f,.037f}};
        return new float[][]{{-.061f,.029f,.008f,.057f},{-.037f,.041f,.004f,.070f},{.030f,.043f,.004f,.062f},{.100f,.050f,.005f,.050f},{.151f,.043f,.008f,.045f},{.170f,.014f,.014f,.035f}};
    }

    private static final class FootBuild { float[] ankle, instep; ArrayList<Mesh> meshes = new ArrayList<>(); }

    private static FootBuild footwear(Foot f, int shoeIdx) {
        if (!(f.yaw >= -35 && f.yaw <= 35 && f.pitch >= -30 && f.pitch <= 23 && f.lift >= 0 && f.lift <= .24f && Math.abs(f.kneeYaw) <= 35)) return null;
        float[][] R = matmul(rotZ(f.yaw), rotX(f.pitch));
        float[][] sk = soleSections(shoeIdx);
        int ns = 14; float a0 = sk[0][0], b0 = sk[sk.length - 1][0];
        float[][][] rings = new float[ns][N_RING][3];
        for (int i = 0; i < ns; i++) {
            float y = a0 + (b0 - a0) * i / (ns - 1);
            float[] c = curve(sk, y);
            float width = Math.max(c[0], .004f), sole = Math.max(c[1], .004f), vamp = Math.max(c[2], .004f);
            for (int k = 0; k < N_RING; k++) {
                float sp = SIN_A[k] > 0 ? (float) Math.pow(SIN_A[k], 0.85) : 0f;
                rings[i][k][0] = width * COS_A[k]; rings[i][k][1] = y; rings[i][k][2] = sole + (vamp - sole) * sp;
            }
        }
        Mesh shoe = ringMesh(rings);
        float[] rv = new float[shoe.v.length]; float minZ = 1e9f;
        for (int i = 0; i < shoe.v.length; i += 3) {
            float[] p = apply(R, new float[]{shoe.v[i], shoe.v[i + 1], shoe.v[i + 2]});
            rv[i] = p[0]; rv[i + 1] = p[1]; rv[i + 2] = p[2];
            if (p[2] < minZ) minZ = p[2];
        }
        float[] pos = {f.x, f.y, f.lift - minZ};
        for (int i = 0; i < rv.length; i += 3) { rv[i] += pos[0]; rv[i + 1] += pos[1]; rv[i + 2] += pos[2]; }
        FootBuild fb = new FootBuild();
        fb.meshes.add(new Mesh(rv, shoe.f));
        if (shoeIdx == 3) {
            float[][] ck = {{.04f,.047f,.056f},{.135f,.041f,.044f},{.205f,.047f,.046f}};
            float[][][] cr = new float[3][][];
            for (int i = 0; i < 3; i++) cr[i] = ring(new float[]{0,-.016f,ck[i][0]}, new float[]{1,0,0}, new float[]{0,1,0}, ck[i][1], ck[i][2]);
            Mesh cm = ringMesh(cr);
            float[] cv = new float[cm.v.length];
            for (int i = 0; i < cm.v.length; i += 3) {
                float[] p = add(apply(R, new float[]{cm.v[i], cm.v[i + 1], cm.v[i + 2]}), pos);
                cv[i] = p[0]; cv[i + 1] = p[1]; cv[i + 2] = p[2];
            }
            fb.meshes.add(new Mesh(cv, cm.f));
        }
        float ankleZ = shoeIdx == 2 ? .140f : shoeIdx == 0 ? .104f : .113f;
        float insZ = shoeIdx == 2 ? .071f : shoeIdx == 0 ? .050f : shoeIdx == 1 ? .067f : .083f;
        fb.ankle = add(pos, apply(R, new float[]{0, -.006f, ankleZ}));
        fb.instep = add(pos, apply(R, new float[]{0, .014f, insZ}));
        return fb;
    }

    private static Pose samplePose(int seed, int poseIdx, int buildIdx, int shoeIdx) {
        Random rnd = new Random(seed * 0x9E3779B97F4A7C15L);
        Pose pr = PRESETS[poseIdx];
        for (int n = 0; n < 30; n++) {
            Foot lf = varyFoot(pr.left, rnd), rf = varyFoot(pr.right, rnd);
            Pose p = new Pose(pr.name, lf, rf, pr.pelvisX + u(rnd, -.012f, .012f), pr.pelvisY, pr.pelvisZ + u(rnd, -.014f, .004f), pr.pelvisYaw + u(rnd, -4, 4));
            float scale = BUILD_SCALE[buildIdx];
            float raise = shoeIdx == 0 ? -.009f : shoeIdx == 2 ? .027f : 0f;
            float[] pel = {p.pelvisX, p.pelvisY, p.pelvisZ + raise};
            float[][] R = rotZ(p.pelvisYaw);
            float[] hL = add(pel, apply(R, new float[]{-(.080f + .026f * scale), 0, 0}));
            float[] hR = add(pel, apply(R, new float[]{(.080f + .026f * scale), 0, 0}));
            FootBuild fbL = footwear(lf, shoeIdx), fbR = footwear(rf, shoeIdx);
            if (fbL == null || fbR == null) continue;
            float[] kL = solveKnee(hL, fbL.ankle, lf.kneeYaw), kR = solveKnee(hR, fbR.ankle, rf.kneeYaw);
            if (kL == null || kR == null) continue;
            float minD = 1e9f;
            for (int i = 0; i < 8; i++) {
                float[] a = add(kL, mul(sub(fbL.ankle, kL), i / 7f));
                for (int j = 0; j < 8; j++) {
                    float[] b = add(kR, mul(sub(fbR.ankle, kR), j / 7f));
                    float d = norm(sub(a, b)); if (d < minD) minD = d;
                }
            }
            if (minD >= .066f * scale) return p;
        }
        return pr;
    }

    private static float u(Random r, float a, float b) { return a + (b - a) * r.nextFloat(); }
    private static Foot varyFoot(Foot f, Random r) {
        return new Foot(f.x + u(r, -.012f, .012f), f.y + u(r, -.024f, .024f),
                f.lift != 0 ? Math.max(0, f.lift + u(r, -.025f, .025f)) : 0,
                f.yaw + u(r, -5, 5), f.pitch != 0 ? f.pitch + u(r, -3, 3) : 0, f.kneeYaw + u(r, -5, 5));
    }

    private static ArrayList<Mesh> makeRig(Pose p, int buildIdx, int shoeIdx, boolean rounder) {
        float scale = BUILD_SCALE[buildIdx];
        float raise = shoeIdx == 0 ? -.009f : shoeIdx == 2 ? .027f : 0f;
        float[] pel = {p.pelvisX, p.pelvisY, p.pelvisZ + raise};
        float[][] R = rotZ(p.pelvisYaw);
        float[] rx = {R[0][0], R[1][0], R[2][0]}, ry = {R[0][1], R[1][1], R[2][1]};
        float[][] pkeys = rounder
            ? new float[][]{{-.086f,.042f,.048f},{-.070f,.096f,.076f},{-.042f,.154f,.100f},{-.006f,.196f,.114f},{.042f,.212f,.119f},{.102f,.206f,.115f},{.170f,.180f,.100f},{.285f,.161f,.089f},{.410f,.156f,.088f}}
            : new float[][]{{-.090f,.030f,.040f},{-.080f,.078f,.066f},{-.062f,.124f,.090f},{-.030f,.160f,.103f},{.010f,.194f,.112f},{.092f,.203f,.115f},{.157f,.176f,.097f},{.30f,.160f,.088f},{.41f,.156f,.088f}};
        int np = rounder ? 20 : 16; float[][][] pr = new float[np][][];
        float z0 = pkeys[0][0], z1 = pkeys[pkeys.length - 1][0];
        for (int i = 0; i < np; i++) {
            float z = z0 + (z1 - z0) * i / (np - 1);
            float[] wd = curve(pkeys, z);
            pr[i] = ring(new float[]{pel[0], pel[1], pel[2] + z}, rx, ry, Math.max(wd[0], .004f) * scale, Math.max(wd[1], .004f) * scale);
        }
        ArrayList<Mesh> meshes = new ArrayList<>();
        meshes.add(ringMesh(pr));
        Foot[] feet = {p.left, p.right};
        for (int s = 0; s < 2; s++) {
            float side = s == 0 ? -1f : 1f;
            float[] hip = add(pel, apply(R, new float[]{side * (.080f + .026f * scale), 0, 0}));
            FootBuild fb = footwear(feet[s], shoeIdx);
            if (fb == null) return null;
            float[] knee = solveKnee(hip, fb.ankle, feet[s].kneeYaw);
            if (knee == null) return null;
            meshes.add(limb(hip, knee, fb.ankle, fb.instep, scale, p.pelvisYaw, pel, side, rounder));
            meshes.addAll(fb.meshes);
        }
        return meshes;
    }

    private static float[][] camera(float yawDeg, float pitchDeg) {
        float y = (float) Math.toRadians(yawDeg), p = (float) Math.toRadians(pitchDeg);
        float[] eye = {(float) (Math.sin(y) * Math.cos(p)), (float) (Math.cos(y) * Math.cos(p)), (float) Math.sin(p)};
        float[] right = {(float) Math.cos(y), (float) -Math.sin(y), 0};
        return new float[][]{right, cross(right, eye), eye};
    }

    private static byte[] rasterize(ArrayList<Mesh> meshes, float[][] T, int w, int h) {
        byte[] cov = new byte[w * h];
        for (Mesh m : meshes) {
            int nv = m.v.length / 3;
            float[] px = new float[nv], py = new float[nv];
            for (int i = 0; i < nv; i++) {
                float vx = m.v[3 * i], vy = m.v[3 * i + 1], vz = m.v[3 * i + 2] - .54f;
                float p0 = T[0][0] * vx + T[0][1] * vy + T[0][2] * vz;
                float p1 = T[1][0] * vx + T[1][1] * vy + T[1][2] * vz;
                float p2 = T[2][0] * vx + T[2][1] * vy + T[2][2] * vz;
                float k = (h * .75f) / (1f - .22f * p2);
                px[i] = p0 * k + w * .5f; py[i] = -p1 * k + h * .5f;
            }
            for (int t = 0; t < m.f.length; t += 3) {
                int ia = m.f[t], ib = m.f[t + 1], ic = m.f[t + 2];
                float ax = px[ia], ay = py[ia], bx = px[ib], by = py[ib], cx = px[ic], cy = py[ic];
                int x0 = Math.max(0, (int) Math.floor(Math.min(ax, Math.min(bx, cx))));
                int y0 = Math.max(0, (int) Math.floor(Math.min(ay, Math.min(by, cy))));
                int x1 = Math.min(w, (int) Math.ceil(Math.max(ax, Math.max(bx, cx))) + 1);
                int y1 = Math.min(h, (int) Math.ceil(Math.max(ay, Math.max(by, cy))) + 1);
                if (x1 <= x0 || y1 <= y0) continue;
                float abx = bx - ax, aby = by - ay, acx = cx - ax, acy = cy - ay;
                float area = abx * acy - aby * acx;
                if (Math.abs(area) < 1e-6f) continue;
                float invA = 1f / area;
                for (int y = y0; y < y1; y++) {
                    float dy = y + .5f - ay; int row = y * w;
                    for (int x = x0; x < x1; x++) {
                        float dx = x + .5f - ax;
                        float bu = (dx * acy - dy * acx) * invA, cu = (abx * dy - aby * dx) * invA;
                        if (bu >= -1e-6f && cu >= -1e-6f && bu + cu <= 1f + 1e-6f) cov[row + x] = 1;
                    }
                }
            }
        }
        return cov;
    }

    private static float[] gaussianBlur(float[] src, int w, int h, float sigma) {
        if (sigma <= 0f) return src.clone();
        int r = (int) Math.ceil(sigma * 3f);
        float[] k = new float[2 * r + 1]; float sum = 0;
        for (int i = -r; i <= r; i++) { k[i + r] = (float) Math.exp(-(i * i) / (2.0 * sigma * sigma)); sum += k[i + r]; }
        for (int i = 0; i < k.length; i++) k[i] /= sum;
        float[] tmp = new float[w * h], out = new float[w * h];
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float a = 0;
                for (int i = -r; i <= r; i++) a += src[row + Math.max(0, Math.min(w - 1, x + i))] * k[i + r];
                tmp[row + x] = a;
            }
        }
        for (int y = 0; y < h; y++) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                float a = 0;
                for (int i = -r; i <= r; i++) a += tmp[Math.max(0, Math.min(h - 1, y + i)) * w + x] * k[i + r];
                out[row + x] = a;
            }
        }
        return out;
    }

    private static void fillHoles(float[] bin, int w, int h, int maxArea) {
        byte[] seen = new byte[w * h]; int[] stack = new int[w * h], comp = new int[w * h];
        for (int s = 0; s < bin.length; s++) {
            if (bin[s] > 0.5f || seen[s] != 0) continue;
            int sp = 0, cp = 0; boolean touches = false;
            seen[s] = 1; stack[sp++] = s;
            while (sp > 0) {
                int i = stack[--sp]; comp[cp++] = i;
                int x = i % w, y = i / w;
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) touches = true;
                if (x > 0 && bin[i - 1] <= 0.5f && seen[i - 1] == 0) { seen[i - 1] = 1; stack[sp++] = i - 1; }
                if (x < w - 1 && bin[i + 1] <= 0.5f && seen[i + 1] == 0) { seen[i + 1] = 1; stack[sp++] = i + 1; }
                if (y > 0 && bin[i - w] <= 0.5f && seen[i - w] == 0) { seen[i - w] = 1; stack[sp++] = i - w; }
                if (y < h - 1 && bin[i + w] <= 0.5f && seen[i + w] == 0) { seen[i + w] = 1; stack[sp++] = i + w; }
            }
            if (!touches && cp <= maxArea) for (int k = 0; k < cp; k++) bin[comp[k]] = 1f;
        }
    }

    static float[] render(Spec spec) {
        Pose p = spec.jitter != 0 ? samplePose(spec.jitter, spec.poseIdx, spec.buildIdx, spec.shoeIdx) : PRESETS[spec.poseIdx];
        ArrayList<Mesh> meshes = makeRig(p, spec.buildIdx, spec.shoeIdx, spec.rounder);
        if (meshes == null) return null;
        int W = 192, H = 288;
        byte[] cov = rasterize(meshes, camera(spec.yaw, spec.pitch), W, H);
        boolean topHit = false, botHit = false, sideHit = false;
        for (int x = 0; x < W; x++) { if (cov[x] != 0) topHit = true; if (cov[(H - 1) * W + x] != 0) botHit = true; }
        for (int y = 0; y < H && !sideHit; y++) sideHit = cov[y * W] != 0 || cov[y * W + W - 1] != 0;
        if (!topHit || botHit || sideHit) return null;

        float[] c = new float[W * H];
        for (int i = 0; i < c.length; i++) c[i] = cov[i] != 0 ? 1f : 0f;

        float[] clean;
        if (spec.rounder) {
            // Rounder v2: smooth 3D hip-thigh blend + moderate closing (keeps leg gap) + contour rounding
            float[] dil = gaussianBlur(c, W, H, 2.5f);
            float[] b1 = new float[W * H];
            for (int i = 0; i < b1.length; i++) b1[i] = dil[i] > 0.18f ? 1f : 0f;
            float[] ero = gaussianBlur(b1, W, H, 2.5f);
            float[] closed = new float[W * H];
            for (int i = 0; i < closed.length; i++) closed[i] = (ero[i] > 0.82f && dil[i] > 0.10f) ? 1f : c[i];
            fillHoles(closed, W, H, 1000);
            float[] sm = gaussianBlur(closed, W, H, 2.3f);
            clean = new float[W * H];
            for (int i = 0; i < clean.length; i++) {
                float t = clip((sm[i] - 0.30f) / 0.40f, 0f, 1f);
                clean[i] = t * t * (3f - 2f * t);
            }
        } else {
            // Training rig v1: direct hard silhouette (matches Python leg_rig.py)
            clean = c;
        }

        // Box downsample 192x288 -> 96x144 then 2px Gaussian feather
        float[] small = new float[MASK_W * MASK_H];
        float area = 0;
        for (int y = 0; y < MASK_H; y++) {
            for (int x = 0; x < MASK_W; x++) {
                int i = 2 * y * W + 2 * x;
                float v = (clean[i] + clean[i + 1] + clean[i + W] + clean[i + W + 1]) * 0.25f;
                small[y * MASK_W + x] = v * 255f;
                area += v;
            }
        }
        float frac = area / (MASK_W * MASK_H);
        if (frac < 0.045f || frac > 0.84f) return null;
        float[] f = gaussianBlur(small, MASK_W, MASK_H, FEATHER_RADIUS);
        for (int i = 0; i < f.length; i++) f[i] = Math.round(f[i]) / 255f;
        return f;
    }
}
