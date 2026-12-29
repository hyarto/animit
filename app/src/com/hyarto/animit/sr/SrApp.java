package com.hyarto.animit.sr;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;

/**
 * Process-wide Application singleton owning the resident QNN HTP v75 engine so
 * batch local SR queues continue uninterrupted in BackgroundWorkService even
 * under screen-off or Battery Saver.
 */
public final class SrApp extends Application {
    final Handler ui = new Handler(Looper.getMainLooper());
    SrPrefs prefs;
    LocalSrEngine localSr;

    @Override public void onCreate() {
        super.onCreate();
        prefs = new SrPrefs(this);
        localSr = new LocalSrEngine(this, ui);
        localSr.setPowerProfile(prefs.getPowerProfile());
        localSr.addListener(() -> BackgroundWorkService.syncState(SrApp.this));
        localSr.probeDeviceAsync();
        // If bundled models exist in APK assets/sr_models/, extract asynchronously on first launch
        localSr.ensureBundledModelsExtractedAsync();
    }

    boolean isWorkingNow() {
        return localSr != null && localSr.isBusy();
    }

    String buildForegroundSummary() {
        if (localSr == null) return "准备就绪";
        String prog = localSr.getActiveProgress();
        int rem = localSr.getPendingCount();
        if (prog != null && !prog.isEmpty()) {
            return rem > 1 ? (prog + " · 剩余 " + rem + " 张") : prog;
        }
        return "正在运行本地 NPU 超分队列…";
    }
}
