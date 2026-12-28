package com.hyarto.animit.remote;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

final class SyncManager {
    interface Listener {
        void onState(boolean online, boolean syncing, String message);
        void onDataUpdated();
        void onPingInfo(JSONObject ping);
    }

    private final Context ctx;
    private final FeedStore store;
    private final Listener listener;
    private final ExecutorService syncExec = Executors.newSingleThreadExecutor();
    private final ExecutorService dlPool = Executors.newFixedThreadPool(3);
    private final AtomicBoolean syncing = new AtomicBoolean(false);
    private volatile int syncDoneCount = 0;
    private volatile int syncTotalCount = 0;
    private volatile String serverUrl;
    private ConnectivityManager.NetworkCallback netCb;

    SyncManager(Context ctx, FeedStore store, String initialUrl, Listener listener) {
        this.ctx = ctx.getApplicationContext();
        this.store = store;
        this.serverUrl = normUrl(initialUrl);
        this.listener = listener;
    }

    static String normUrl(String u) {
        String s = u == null ? "" : u.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        if (!s.isEmpty() && !s.startsWith("http://") && !s.startsWith("https://")) {
            s = "http://" + s;
        }
        return s;
    }

    void setServerUrl(String u) {
        this.serverUrl = normUrl(u);
    }

    String getServerUrl() {
        return serverUrl;
    }

    int getSyncDone() {
        return syncDoneCount;
    }

    int getSyncTotal() {
        return syncTotalCount;
    }

    void registerWifiCallback() {
        try {
            ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            NetworkRequest req = new NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build();
            netCb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    syncNow(false);
                }
            };
            cm.registerNetworkCallback(req, netCb);
        } catch (Exception ignored) {
        }
    }

    void unregisterWifiCallback() {
        try {
            if (netCb != null) {
                ConnectivityManager cm = (ConnectivityManager) ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) cm.unregisterNetworkCallback(netCb);
                netCb = null;
            }
        } catch (Exception ignored) {
        }
    }

    void shutdown() {
        unregisterWifiCallback();
        syncExec.shutdownNow();
        dlPool.shutdownNow();
    }

    void pushMarkAsync(String id, boolean marked) {
        syncExec.execute(() -> {
            try {
                postJson(serverUrl + "/api/items/" + id + "/mark", new JSONObject().put("marked", marked), 4000);
                store.clearPendingMark(id);
            } catch (Exception ignored) {
                // Remains queued in pending_marks.json until reconnect
            }
        });
    }

    void toggleWorkerAsync(boolean start, Runnable done) {
        syncExec.execute(() -> {
            try {
                postJson(serverUrl + (start ? "/api/worker/start" : "/api/worker/stop"), new JSONObject(), 5000);
                JSONObject ping = getJson(serverUrl + "/api/ping", 3000);
                if (listener != null) listener.onPingInfo(ping);
            } catch (Exception e) {
                if (listener != null) listener.onState(false, false, "Control failed: " + e.getMessage());
            }
            if (done != null) done.run();
        });
    }

    interface PrefCallback {
        void onResult(boolean ok, boolean enabled, String summary);
    }

    private volatile long lastBackfillMs = 0L;

    void fetchPreferenceAsync(PrefCallback cb) {
        if (serverUrl.isEmpty() || cb == null) return;
        syncExec.execute(() -> {
            try {
                JSONObject cfg = getJson(serverUrl + "/api/config", 4000);
                JSONObject pr = cfg.optJSONObject("preference");
                boolean en = pr != null && pr.optBoolean("enabled", false);
                cb.onResult(true, en, en ? "80% 偏好 + 20% 探索" : "均匀随机 (默认)");
            } catch (Exception e) {
                cb.onResult(false, false, "未连接");
            }
        });
    }

    void setPreferenceEnabledAsync(boolean enabled, PrefCallback cb) {
        if (serverUrl.isEmpty()) return;
        syncExec.execute(() -> {
            try {
                JSONObject body = new JSONObject().put("preference", new JSONObject().put("enabled", enabled));
                JSONObject resp = putJson(serverUrl + "/api/config", body, 5000);
                JSONObject pr = resp.optJSONObject("preference");
                boolean en = pr != null ? pr.optBoolean("enabled", enabled) : enabled;
                if (cb != null) cb.onResult(true, en, en ? "80% 偏好 + 20% 探索" : "均匀随机 (默认)");
            } catch (Exception e) {
                if (cb != null) cb.onResult(false, !enabled, "设置失败: " + e.getMessage());
            }
        });
    }

    void syncNow(boolean manual) {
        if (serverUrl.isEmpty()) return;
        if (!syncing.compareAndSet(false, true)) return;
        syncExec.execute(() -> {
            try {
                if (manual && listener != null) listener.onState(true, true, "Connecting to " + serverUrl + "…");
                JSONObject ping = getJson(serverUrl + "/api/ping", 2500);
                if (listener != null) listener.onPingInfo(ping);

                // 1. Flush pending offline marks
                Map<String, Boolean> pending = store.snapshotPendingMarks();
                for (Map.Entry<String, Boolean> e : pending.entrySet()) {
                    try {
                        postJson(serverUrl + "/api/items/" + e.getKey() + "/mark", new JSONObject().put("marked", e.getValue()), 4000);
                        store.clearPendingMark(e.getKey());
                    } catch (Exception ignored) {
                    }
                }

                // 2. Incremental manifest fetch (after_seq) + periodic metadata backfill for hf_shard/critic
                long localMaxSeq = store.maxKnownSeq();
                long nowMs = System.currentTimeMillis();
                boolean doBackfill = manual || localMaxSeq == 0L || (nowMs - lastBackfillMs > 600_000L);
                ArrayList<FeedItem> merged = new ArrayList<>();

                if (localMaxSeq > 0L) {
                    // Ultra-fast incremental tail pull (<50ms)
                    JSONObject inc = getJson(serverUrl + "/api/feed/manifest?after_seq=" + localMaxSeq + "&limit=1500&order=asc&all_grades=1", 10000);
                    JSONArray incArr = inc.optJSONArray("items");
                    if (incArr != null) {
                        for (int i = 0; i < incArr.length(); i++) {
                            merged.add(FeedItem.fromJson(incArr.getJSONObject(i)));
                        }
                    }
                }
                if (doBackfill) {
                    long sinceSeq = localMaxSeq > 2000L ? (localMaxSeq - 2000L) : 0L;
                    int lim = localMaxSeq == 0L ? 5000 : 2000;
                    JSONObject mf = getJson(serverUrl + "/api/feed/manifest?after_seq=" + sinceSeq + "&limit=" + lim + "&order=desc&all_grades=1", 12000);
                    JSONArray items = mf.optJSONArray("items");
                    if (items != null) {
                        for (int i = 0; i < items.length(); i++) {
                            merged.add(FeedItem.fromJson(items.getJSONObject(i)));
                        }
                    }
                    lastBackfillMs = nowMs;
                }

                ArrayList<FeedItem> toDownload = new ArrayList<>();
                java.util.HashSet<String> dlIds = new java.util.HashSet<>();
                long budgetBytes = 0;
                for (FeedItem it : merged) {
                    store.upsert(it);
                    if (it.webpName.isEmpty() || it.webpUrl.isEmpty()) continue;
                    if (store.isSeen(it.id) && !it.marked) continue;
                    if (budgetBytes + it.webpBytes > FeedStore.MAX_CACHE_BYTES && !it.marked) continue;
                    budgetBytes += it.webpBytes;
                    if (!store.hasLocalFile(it) && dlIds.add(it.id)) {
                        toDownload.add(it);
                    }
                }
                // Sort oldest-unseen-first so earliest new items appear at the top immediately
                Collections.sort(toDownload, java.util.Comparator.comparingLong(a -> a.seq));
                store.finalizeSortAndSave();
                if (listener != null) listener.onDataUpdated();

                if (toDownload.isEmpty()) {
                    store.pruneToCap(FeedStore.MAX_CACHE_BYTES);
                    if (listener != null) listener.onState(true, false, null);
                    return;
                }

                AtomicInteger done = new AtomicInteger(0);
                AtomicLong lastNotifyMs = new AtomicLong(0L);
                int total = toDownload.size();
                syncDoneCount = 0;
                syncTotalCount = total;
                if (listener != null) listener.onState(true, true, "Syncing 0/" + total);

                List<Future<?>> futs = new ArrayList<>();
                for (FeedItem it : toDownload) {
                    futs.add(dlPool.submit(() -> {
                        File dst = store.fileFor(it);
                        if (dst == null) return;
                        File tmp = new File(dst.getParentFile(), dst.getName() + ".part");
                        try {
                            downloadFile(serverUrl + it.webpUrl, tmp, 15000);
                            if (tmp.length() > 0 && tmp.renameTo(dst)) {
                                store.registerLocalFile(it.webpName, dst.length());
                            } else {
                                tmp.delete();
                            }
                        } catch (Exception ignored) {
                            tmp.delete();
                        }
                        int d = done.incrementAndGet();
                        syncDoneCount = d;
                        if (listener != null) {
                            if (d == total) {
                                listener.onState(true, true, "Syncing " + d + "/" + total);
                                listener.onDataUpdated();
                            } else if (d % 20 == 0) {
                                long now = System.currentTimeMillis();
                                long prev = lastNotifyMs.get();
                                if (now - prev >= 1500L && lastNotifyMs.compareAndSet(prev, now)) {
                                    listener.onState(true, true, "Syncing " + d + "/" + total);
                                    listener.onDataUpdated();
                                }
                            }
                        }
                    }));
                }
                for (Future<?> f : futs) {
                    try { f.get(); } catch (Exception ignored) {}
                }

                store.pruneToCap(FeedStore.MAX_CACHE_BYTES);
                store.finalizeSortAndSave();
                if (listener != null) {
                    listener.onDataUpdated();
                    listener.onState(true, false, null);
                }
            } catch (Exception e) {
                if (listener != null) {
                    listener.onState(false, false, manual ? ("Offline (" + e.getClass().getSimpleName() + ")") : null);
                }
            } finally {
                syncDoneCount = 0;
                syncTotalCount = 0;
                syncing.set(false);
            }
        });
    }

    private static JSONObject getJson(String url, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("GET");
        try {
            int code = conn.getResponseCode();
            if (code != 200) throw new RuntimeException("HTTP " + code);
            try (InputStream in = conn.getInputStream()) {
                return new JSONObject(readStream(in));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static JSONObject postJson(String url, JSONObject body, int timeoutMs) throws Exception {
        return sendJson("POST", url, body, timeoutMs);
    }

    private static JSONObject putJson(String url, JSONObject body, int timeoutMs) throws Exception {
        return sendJson("PUT", url, body, timeoutMs);
    }

    private static JSONObject sendJson(String method, String url, JSONObject body, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod(method);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        try {
            byte[] data = body.toString().getBytes("UTF-8");
            try (OutputStream out = conn.getOutputStream()) {
                out.write(data);
            }
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) throw new RuntimeException("HTTP " + code);
            try (InputStream in = conn.getInputStream()) {
                return new JSONObject(readStream(in));
            }
        } finally {
            conn.disconnect();
        }
    }

    private static void downloadFile(String url, File dst, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        try {
            int code = conn.getResponseCode();
            if (code != 200) throw new RuntimeException("HTTP " + code);
            try (InputStream in = conn.getInputStream(); FileOutputStream out = new FileOutputStream(dst)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static String readStream(InputStream in) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
        return bo.toString("UTF-8");
    }
}
