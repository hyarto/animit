package com.hyarto.animit.remote;

/** Thin JNI binding to libkfsr.so (QNN HTP v75 resident 3-stage Mini-SR engine). */
final class LocalSrNative {
    interface TileProgressCallback {
        void onTile(int done, int total);
    }

    private static volatile boolean libLoaded = false;
    private static volatile String loadErr = null;

    static {
        try {
            System.loadLibrary("kfsr");
            libLoaded = true;
        } catch (Throwable t) {
            libLoaded = false;
            loadErr = t.getMessage();
        }
    }

    private LocalSrNative() {}

    static boolean isLibraryAvailable() {
        return libLoaded;
    }

    static String getLibraryError() {
        return loadErr;
    }

    static native boolean nativeIsLoaded();

    static native String nativeInit(String libDir, String encPath, String ditPath, String decPath);

    static native void nativeSetPerf(boolean burst);

    static native void nativeSetProfConfig(int cornerMode, int rpcPollUs);

    static native void nativeRelease();

    static native String nativeUpscaleRgb(
            byte[] srcRgb, int sw, int sh, float scale, boolean colorFix,
            byte[] outRgb, int[] statsOut, TileProgressCallback progressCb);

    static native byte[] nativeEncodeRgbToPng(byte[] rgb, int w, int h);
}
