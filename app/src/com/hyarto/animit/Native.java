package com.hyarto.animit;

/** JNI bridge to libanimit.so (QNN/HTP sampler). */
final class Native {
    static { System.loadLibrary("animit"); }
    static final int IMG_H = 288, IMG_W = 192;
    private Native() {}
    /** returns handle or 0 (error text in errOut[0]) */
    static native long create(String libDir, String[] errOut);
    /** returns null on success, else an error message */
    static native String load(long h, String ctx, String cond, String vbias, int steps);
    /** out = NHWC latent float[36*24*32]; stats = {npuMs, hostMs, totalMs}; returns null on success */
    static native String generate(long h, long seed, int[] gids, int[] lids, float[] out, double[] stats);
    /** TAEF2 decoder context (QNN); null on success */
    static native String loadVae(long h, String ctx);
    /** decode the latent of the last generate() call -> out = ARGB int[288*192]; ms = {npuMs}; null on success */
    static native String decodeLast(long h, int[] out, double[] ms);
    static native void setPerf(long h, boolean on);
    static native void destroy(long h);
}
