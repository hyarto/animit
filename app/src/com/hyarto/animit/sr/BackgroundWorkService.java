package com.hyarto.animit.sr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Lightweight Foreground Service (type=dataSync) keeping batch local NPU SR queues
 * alive in the background / screen-off / Battery Saver, and stopping cleanly once idle.
 */
public final class BackgroundWorkService extends Service {
    private static final String CHANNEL_ID = "animit_sr_bg";
    private static final int NOTIF_ID = 18095;
    private static final String ACTION_SYNC_STATE = "com.hyarto.animit.sr.ACTION_SYNC_STATE";
    private static final String ACTION_HIDE = "com.hyarto.animit.sr.ACTION_HIDE";
    private static final long WAKELOCK_TIMEOUT_MS = 20L * 60L * 1000L;

    private static volatile BackgroundWorkService instance;
    private PowerManager.WakeLock wakeLock;

    static void syncState(Context ctx) {
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext();
        if (!(appCtx instanceof SrApp)) return;
        SrApp app = (SrApp) appCtx;
        boolean needFg = app.isWorkingNow();

        BackgroundWorkService svc = instance;
        if (svc != null) {
            if (needFg) svc.refresh(app);
            else svc.stopGracefully();
            return;
        }
        if (!needFg) return;

        Intent i = new Intent(appCtx, BackgroundWorkService.class);
        i.setAction(ACTION_SYNC_STATE);
        try {
            appCtx.startForegroundService(i);
        } catch (Throwable ignored) {
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ensureChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : ACTION_SYNC_STATE;
        SrApp app = getApp();
        startForegroundCompat(buildNotification(app));

        if (ACTION_HIDE.equals(action) || app == null || !app.isWorkingNow()) {
            stopGracefully();
            return START_NOT_STICKY;
        }
        refresh(app);
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        releaseWakeLock();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) {
        return null;
    }

    private SrApp getApp() {
        Context a = getApplicationContext();
        return (a instanceof SrApp) ? (SrApp) a : null;
    }

    private void refresh(SrApp app) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) nm.notify(NOTIF_ID, buildNotification(app));
        if (app.isWorkingNow()) acquireWakeLock();
        else releaseWakeLock();
    }

    private void stopGracefully() {
        releaseWakeLock();
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {}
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
                CHANNEL_ID, "本地 NPU 批量超分", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("批量本地 2× 超分运行时保持后台不被系统挂起");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(SrApp app) {
        String text = app != null ? app.buildForegroundSummary() : "本地 NPU 超分中…";
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Intent hideIntent = new Intent(this, BackgroundWorkService.class);
        hideIntent.setAction(ACTION_HIDE);
        PendingIntent hidePi = PendingIntent.getService(
                this, 1, hideIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_menu_gallery)
                .setContentTitle("Animit SR 本地 NPU 超分中")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setContentIntent(contentPi)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(0, 0, true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .addAction(new Notification.Action.Builder(null, "隐藏", hidePi).build());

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
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AnimitSR:BgWork");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null) wakeLock.acquire(WAKELOCK_TIMEOUT_MS);
        } catch (Throwable ignored) {
        }
    }

    private synchronized void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
    }
}
