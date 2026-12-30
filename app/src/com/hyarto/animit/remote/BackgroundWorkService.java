package com.hyarto.animit.remote;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/**
 * Android 10-14+ Foreground Service (type=dataSync) that hosts an ongoing persistent
 * notification while downloading WebPs/HQ PNGs, running 2x SR on Box #5 (.18),
 * or while Battery-Saver Keep-Alive mode is enabled.
 */
public final class BackgroundWorkService extends Service {
    private static final String CHANNEL_ID = "animit_bg_work";
    private static final int NOTIF_ID = 18090;
    private static final String ACTION_SYNC_STATE = "com.hyarto.animit.remote.ACTION_SYNC_STATE";
    private static final String ACTION_STOP = "com.hyarto.animit.remote.ACTION_STOP";
    private static final long KEEPALIVE_POLL_MS = 60_000L;
    private static final long WAKELOCK_TIMEOUT_MS = 15L * 60L * 1000L;

    private static volatile BackgroundWorkService instance;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;

    private final Runnable keepAliveTick = new Runnable() {
        @Override public void run() {
            AnimitApp app = getApp();
            if (app == null || !app.bgKeepAlive) return;
            app.sync.syncNow(false);
            if (app.storyStore != null) app.storyStore.refreshEpisodes();
            if (app.autoSave.isAutoSaveOnMark() && app.store.autoSaveQueueSize() > 0) {
                app.autoSave.triggerQueue(false);
            }
            handler.postDelayed(this, KEEPALIVE_POLL_MS);
        }
    };

    /** Called by AnimitApp whenever sync/auto-save/keep-alive state transitions. */
    static void syncState(Context ctx) {
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext();
        if (!(appCtx instanceof AnimitApp)) return;
        AnimitApp app = (AnimitApp) appCtx;
        boolean needFg = app.hasActiveForegroundWork();

        BackgroundWorkService svc = instance;
        if (svc != null) {
            if (needFg) {
                svc.refreshNotificationAndLocks(app);
            } else {
                svc.stopGracefully();
            }
            return;
        }
        if (!needFg) return;

        Intent i = new Intent(appCtx, BackgroundWorkService.class);
        i.setAction(ACTION_SYNC_STATE);
        try {
            appCtx.startForegroundService(i);
        } catch (Throwable ignored) {
            // Android 12+ may reject starting FGS from deep background if app wasn't foregrounded.
            // Work still runs best-effort and promotes to FGS next time user interacts.
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ensureChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_SYNC_STATE;
        AnimitApp app = getApp();

        // Always promote to foreground immediately inside onStartCommand to satisfy Android 12+ FGS contract.
        startForegroundCompat(buildNotification(app));

        if (ACTION_STOP.equals(action)) {
            if (app != null) app.onStoppedFromNotification();
            stopGracefully();
            return START_NOT_STICKY;
        }

        if (app == null || !app.hasActiveForegroundWork()) {
            stopGracefully();
            return START_NOT_STICKY;
        }

        refreshNotificationAndLocks(app);
        return app.bgKeepAlive ? START_STICKY : START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        handler.removeCallbacks(keepAliveTick);
        releaseWakeLock();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    private AnimitApp getApp() {
        Context a = getApplicationContext();
        return (a instanceof AnimitApp) ? (AnimitApp) a : null;
    }

    private void refreshNotificationAndLocks(AnimitApp app) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(app));
        }

        // Hold partial WakeLock ONLY while actively transferring / SRing so Battery Saver won't stall HTTP
        if (app.isWorkingNow()) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }

        handler.removeCallbacks(keepAliveTick);
        if (app.bgKeepAlive) {
            handler.postDelayed(keepAliveTick, KEEPALIVE_POLL_MS);
        }
    }

    private void stopGracefully() {
        handler.removeCallbacks(keepAliveTick);
        releaseWakeLock();
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    private void startForegroundCompat(Notification n) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID,
                "后台下载与 2×超分",
                NotificationManager.IMPORTANCE_LOW
        );
        ch.setDescription("在省电模式或后台运行同步拉图、HF 高清下载及 2× 超分任务");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(AnimitApp app) {
        boolean working = app != null && app.isWorkingNow();
        String title = working ? "Animit 后台下载 / 2×超分中" : "Animit 后台保活同步中";
        String text = app != null ? app.buildForegroundSummary() : "正在同步…";

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent stopIntent = new Intent(this, BackgroundWorkService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        int icon = working ? android.R.drawable.stat_sys_download : android.R.drawable.ic_popup_sync;
        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(icon)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS);

        if (app != null && app.remoteSyncing && app.sync != null && app.sync.getSyncTotal() > 0) {
            nb.setProgress(app.sync.getSyncTotal(), app.sync.getSyncDone(), false);
        } else if (working) {
            nb.setProgress(0, 0, true);
        }

        if (app != null && app.bgKeepAlive) {
            nb.addAction(new Notification.Action.Builder(
                    null, "关闭保活", stopPi).build());
        } else {
            nb.addAction(new Notification.Action.Builder(
                    null, "隐藏", stopPi).build());
        }

        if (Build.VERSION.SDK_INT >= 31) {
            nb.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return nb.build();
    }

    private synchronized void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnimitRemote:BgWork");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null) {
                wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
            }
        } catch (Throwable ignored) {
        }
    }

    private synchronized void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {
        }
    }
}
