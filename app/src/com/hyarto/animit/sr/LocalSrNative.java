package com.hyarto.animit.sr;

/** JNI bridge to libkfsr.so (Resident 3-stage QNN HTP v75 Kandinsky-Flash Mini-SR). */
final class LocalSrNative {
    interface TileProgress {
        void onTile(int done, int total);
    }

    private static volatile boolean libLoaded = false;
    private static volatile String loadError = null;

    static {
        try {
            System.loadLibrary("kfsr");
            libLoaded = true;
        } catch (Throwable t) {
            libLoaded = false;
            loadError = t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
        }
    }

    static boolean isLibraryAvailable() {
        return libLoaded;
    }

    static String getLibraryError() {
        return loadError;
    }

    static native boolean nativeIsLoaded();
    static native String nativeProbeDevice(String libDir);
    static native String nativeInit(String libDir, String encBin, String ditBin, String decBin);
    static native void nativeSetPerf(boolean burst);
    static native void nativeSetProfConfig(int cornerMode, int rpcPollUs);
    static native void nativeRelease();
    static native String nativeUpscaleRgb(
            byte[] srcRgb, int sw, int sh, float scale, boolean colorFix,
            byte[] outRgb, int[] statsOut, TileProgress progress);
    static native byte[] nativeEncodeRgbToPng(byte[] rgb, int w, int h);
}
