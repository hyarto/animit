package com.hyarto.animit;

/** JNI bridge to libanimit.so (QNN/HTP sampler). */
final class Native {
    static { System.loadLibrary("animit"); }
    private Native() {}
    /** returns handle or 0 (error text in errOut[0]) */
    static native long create(String libDir, String[] errOut);
    /** returns null on success, else an error message */
    static native String load(long h, String ctx, String cond, String vbias, int steps);
    /** out = NHWC latent float[36*24*32]; stats = {npuMs, hostMs, totalMs}; returns null on success */
    static native String generate(long h, long seed, int[] gids, int[] lids, float[] out, double[] stats);
    static native void setPerf(long h, boolean on);
    static native void destroy(long h);
}
