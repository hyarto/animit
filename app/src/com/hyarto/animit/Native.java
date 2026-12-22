package com.hyarto.animit;

/** JNI bridge to libanimit.so (QNN/HTP sampler). */
final class Native {
    static { System.loadLibrary("animit"); }
    private Native() {}
    /** returns handle or 0 (error text in errOut[0]) */
    static native long create(String libDir, String[] errOut);
    /** returns null on success, else an error message */
    static native String load(long h, String ctx, String cond, String vbias, int steps,
                              int latH, int latW, int imgH, int imgW, int gFields, int gPad, int lFields, int lPad);
    /** out = NHWC latent float[latH*latW*32]; stats = {npuMs, hostMs, totalMs}; returns null on success */
    static native String generate(long h, long seed, int[] gids, int[] lids, float[] poseMask, boolean posePresent, float[] out, double[] stats);
    /** TAEF2 decoder context (QNN); null on success */
    static native String loadVae(long h, String ctx);
    /** decode the latent of the last generate() call -> out = ARGB int[imgH*imgW]; ms = {npuMs}; null on success */
    static native String decodeLast(long h, int[] out, double[] ms);
    static native String loadSr(long h, String ctx);
    static native String runSr(long h, int[] inArgb, float[] latNHWC, int[] outArgb, double[] ms);
    static native void setPerf(long h, boolean on);
    static native void destroy(long h);
}
