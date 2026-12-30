package com.hyarto.animit.remote;

import android.content.Context;
import android.os.Handler;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Offline-first process-wide Wishlist store & pending outbox sync engine.
 * - Persists last known server snapshot in filesDir/wishlist_cache.json so the
 *   full Wishlist is browsable in Airplane Mode.
 * - Persists offline mutations (create_series, add_wish, update_priority, delete_wish)
 *   in filesDir/wishlist_outbox.json and overlays them onto the live UI immediately.
 * - Drains outbox in strict FIFO order whenever Box .16 is reachable, then refreshes
 *   the canonical snapshot so zero offline wishes are ever lost.
 */
public final class WishlistStore {
    interface Listener {
        void onWishlistChanged();
    }

    interface ActionCallback {
        void onDone(boolean syncedOnline, String wishIdOrSeriesId, String message);
    }

    static final class SeriesMeta {
        String id;
        String title;
        String subtitle;
        int total;
        int done;
        int queued;
        boolean pendingLocal;
    }

    static final class WishItem {
        String id;
        String seriesId;
        int season;
        String seasonTitle;
        int epNo;
        String title;
        String germanTerm;
        String angle;
        String visualVibe;
        int priority;
        String status;
        String episodeId;
        String addedAt;
        String doneAt;
        boolean pendingSync;
    }

    static final class Snapshot {
        final List<SeriesMeta> series;
        final List<WishItem> items;
        final int total;
        final int done;
        final int queued;
        final int pendingOutboxCount;
        final boolean offline;
        final String lastError;

        Snapshot(List<SeriesMeta> series, List<WishItem> items,
                 int total, int done, int queued,
                 int pendingOutboxCount, boolean offline, String lastError) {
            this.series = series;
            this.items = items;
            this.total = total;
            this.done = done;
            this.queued = queued;
            this.pendingOutboxCount = pendingOutboxCount;
            this.offline = offline;
            this.lastError = lastError;
        }
    }

    private final Context appCtx;
    private final AppPrefs prefs;
    private final Handler ui;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final AtomicBoolean syncing = new AtomicBoolean(false);

    private final File cacheFile;
    private final File outboxFile;

    private final List<SeriesMeta> serverSeries = new ArrayList<>();
    private final List<WishItem> serverItems = new ArrayList<>();
    private final List<JSONObject> outbox = new ArrayList<>();

    private volatile boolean offline = false;
    private volatile String lastError = null;
    private volatile long lastSyncTryMs = 0L;

    WishlistStore(Context ctx, AppPrefs prefs, Handler ui) {
        this.appCtx = ctx.getApplicationContext();
        this.prefs = prefs;
        this.ui = ui;
        this.cacheFile = new File(appCtx.getFilesDir(), "wishlist_cache.json");
        this.outboxFile = new File(appCtx.getFilesDir(), "wishlist_outbox.json");
        loadFromDisk();
    }

    void addListener(Listener l) {
        if (l != null && !listeners.contains(l)) listeners.add(l);
    }

    void removeListener(Listener l) {
        listeners.remove(l);
    }

    private void notifyListeners() {
        ui.post(() -> {
            for (Listener l : listeners) {
                try { l.onWishlistChanged(); } catch (Throwable ignored) {}
            }
        });
    }

    synchronized int getPendingCount() {
        return outbox.size();
    }

    private String baseUrl() {
        String s = prefs != null ? prefs.getServerUrl() : "http://192.168.124.16:18090";
        if (s == null || s.trim().isEmpty()) return "http://192.168.124.16:18090";
        s = s.trim();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    private static String todayStr() {
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
    }

    private static String makeSeriesSlug(String title) {
        String ascii = title == null ? "" : title.replaceAll("[^a-zA-Z0-9_-]+", "_").replaceAll("^_+|_+$", "").toLowerCase(Locale.US);
        if (!ascii.isEmpty()) {
            if (ascii.length() > 24) ascii = ascii.substring(0, 24);
            return ascii;
        }
        return "series_" + (System.currentTimeMillis() % 1000000L);
    }

    // --------------------------------------------------------- Disk Persistence
    private synchronized void loadFromDisk() {
        serverSeries.clear();
        serverItems.clear();
        outbox.clear();

        if (cacheFile.isFile()) {
            try {
                JSONObject d = new JSONObject(readText(cacheFile));
                parseServerDocLocked(d);
            } catch (Throwable ignored) {}
        }
        if (serverSeries.isEmpty()) {
            seedDefaultSeriesLocked();
        }
        if (outboxFile.isFile()) {
            try {
                JSONArray arr = new JSONArray(readText(outboxFile));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o != null) outbox.add(o);
                }
            } catch (Throwable ignored) {}
        }
    }

    private void seedDefaultSeriesLocked() {
        SeriesMeta h = new SeriesMeta();
        h.id = "heidegger";
        h.title = "莱拉的海德格尔精讲";
        h.subtitle = "6季48讲：从《存在与时间》到技术座架与诗意栖居";
        serverSeries.add(h);

        SeriesMeta inbox = new SeriesMeta();
        inbox.id = "salon_inbox";
        inbox.title = "莱拉沙龙自由愿望箱";
        inbox.subtitle = "随时往里塞任何哲学、文学、科学或电影灵感";
        serverSeries.add(inbox);
    }

    private void parseServerDocLocked(JSONObject d) {
        List<SeriesMeta> sList = new ArrayList<>();
        JSONArray sArr = d.optJSONArray("series");
        if (sArr != null) {
            for (int i = 0; i < sArr.length(); i++) {
                JSONObject o = sArr.optJSONObject(i);
                if (o == null) continue;
                SeriesMeta sm = new SeriesMeta();
                sm.id = o.optString("id", "");
                sm.title = o.optString("title", sm.id);
                sm.subtitle = o.optString("subtitle", "");
                sList.add(sm);
            }
        }
        List<WishItem> iList = new ArrayList<>();
        JSONArray iArr = d.optJSONArray("items");
        if (iArr != null) {
            for (int i = 0; i < iArr.length(); i++) {
                JSONObject o = iArr.optJSONObject(i);
                if (o == null) continue;
                WishItem w = new WishItem();
                w.id = o.optString("id", "");
                w.seriesId = o.optString("series_id", "salon_inbox");
                w.season = o.optInt("season", 0);
                w.seasonTitle = o.optString("season_title", "");
                w.epNo = o.optInt("ep_no", 0);
                w.title = o.optString("title", "");
                w.germanTerm = o.optString("german_term", "");
                w.angle = o.optString("angle", "");
                w.visualVibe = o.optString("visual_vibe", "");
                w.priority = o.optInt("priority", 2);
                w.status = o.optString("status", "queued");
                w.episodeId = o.isNull("episode_id") ? null : o.optString("episode_id", null);
                w.addedAt = o.optString("added_at", "");
                w.doneAt = o.isNull("done_at") ? null : o.optString("done_at", null);
                iList.add(w);
            }
        }
        serverSeries.clear();
        serverSeries.addAll(sList);
        if (serverSeries.isEmpty()) seedDefaultSeriesLocked();
        serverItems.clear();
        serverItems.addAll(iList);
    }

    private void saveCacheAtomic(String rawJson) {
        try {
            writeTextAtomic(cacheFile, rawJson);
        } catch (Throwable ignored) {}
    }

    private synchronized void saveOutboxLocked() {
        try {
            JSONArray arr = new JSONArray();
            for (JSONObject op : outbox) arr.put(op);
            writeTextAtomic(outboxFile, arr.toString());
        } catch (Throwable ignored) {}
    }

    // --------------------------------------------------------- Merged UI Snapshot
    synchronized Snapshot getSnapshot() {
        List<SeriesMeta> mergedSeries = new ArrayList<>();
        Map<String, SeriesMeta> seriesMap = new HashMap<>();
        for (SeriesMeta s : serverSeries) {
            SeriesMeta cp = copySeries(s);
            mergedSeries.add(cp);
            seriesMap.put(cp.id, cp);
        }

        List<WishItem> mergedItems = new ArrayList<>();
        Map<String, WishItem> itemMap = new HashMap<>();
        for (WishItem w : serverItems) {
            WishItem cp = copyWish(w);
            mergedItems.add(cp);
            itemMap.put(cp.id, cp);
        }

        Set<String> deletedIds = new HashSet<>();
        for (JSONObject op : outbox) {
            String type = op.optString("op", "");
            if ("create_series".equals(type)) {
                String sid = op.optString("id", "");
                if (!sid.isEmpty() && !seriesMap.containsKey(sid)) {
                    SeriesMeta sm = new SeriesMeta();
                    sm.id = sid;
                    sm.title = op.optString("title", sid);
                    sm.subtitle = op.optString("subtitle", "");
                    sm.pendingLocal = true;
                    mergedSeries.add(sm);
                    seriesMap.put(sid, sm);
                }
            } else if ("add_wish".equals(type)) {
                String lid = op.optString("local_id", "");
                if (lid.isEmpty() || deletedIds.contains(lid)) continue;
                WishItem w = new WishItem();
                w.id = lid;
                w.seriesId = op.optString("series_id", "salon_inbox");
                w.title = op.optString("title", "");
                w.angle = op.optString("angle", "");
                w.germanTerm = op.optString("german_term", "");
                w.priority = op.optInt("priority", 1);
                w.status = "queued";
                w.addedAt = op.optString("added_at", todayStr());
                w.pendingSync = true;
                mergedItems.add(w);
                itemMap.put(lid, w);
                if (!seriesMap.containsKey(w.seriesId)) {
                    SeriesMeta sm = new SeriesMeta();
                    sm.id = w.seriesId;
                    sm.title = w.seriesId;
                    sm.pendingLocal = true;
                    mergedSeries.add(sm);
                    seriesMap.put(sm.id, sm);
                }
            } else if ("update_priority".equals(type)) {
                String wid = op.optString("wish_id", "");
                WishItem w = itemMap.get(wid);
                if (w != null) {
                    w.priority = op.optInt("priority", w.priority);
                    w.pendingSync = true;
                }
            } else if ("delete_wish".equals(type)) {
                String wid = op.optString("wish_id", "");
                deletedIds.add(wid);
            }
        }

        if (!deletedIds.isEmpty()) {
            Iterator<WishItem> it = mergedItems.iterator();
            while (it.hasNext()) {
                if (deletedIds.contains(it.next().id)) it.remove();
            }
        }

        // Recompute live counts across merged view
        for (SeriesMeta s : mergedSeries) {
            s.total = 0;
            s.done = 0;
            s.queued = 0;
        }
        int done = 0;
        int queued = 0;
        for (WishItem w : mergedItems) {
            boolean isDone = "done".equals(w.status);
            boolean isQueued = "queued".equals(w.status);
            if (isDone) done++;
            else if (isQueued) queued++;
            SeriesMeta sm = seriesMap.get(w.seriesId);
            if (sm != null) {
                sm.total++;
                if (isDone) sm.done++;
                else if (isQueued) sm.queued++;
            }
        }

        return new Snapshot(
                mergedSeries, mergedItems,
                mergedItems.size(), done, queued,
                outbox.size(), offline, lastError
        );
    }

    // --------------------------------------------------------- Offline-First Mutations
    void addWish(String seriesId, String title, String angle, int priority, ActionCallback cb) {
        final String cleanTitle = title == null ? "" : title.trim();
        final String cleanAngle = angle == null ? "" : angle.trim();
        final String sid = TextUtils.isEmpty(seriesId) ? "salon_inbox" : seriesId.trim();
        final String localId = "LOCAL-" + (System.currentTimeMillis() % 100000L);

        synchronized (this) {
            try {
                JSONObject op = new JSONObject();
                op.put("op", "add_wish");
                op.put("local_id", localId);
                op.put("series_id", sid);
                op.put("title", cleanTitle);
                op.put("angle", cleanAngle);
                op.put("priority", priority);
                op.put("added_at", todayStr());
                outbox.add(op);
                saveOutboxLocked();
            } catch (Throwable ignored) {}
        }
        notifyListeners();

        // Try immediate background push; if offline, it safely stays in outbox!
        exec.execute(() -> {
            SyncResult r = syncInternal(localId);
            notifyListeners();
            if (cb != null) {
                String assigned = r.assignedId != null ? r.assignedId : localId;
                String msg = r.online
                        ? ("✨ 许愿成功 [" + assigned + "]，莱拉收到啦！")
                        : ("☁ 已离线保存愿望，连上家里 Wi-Fi 自动同步！");
                ui.post(() -> cb.onDone(r.online, assigned, msg));
            }
        });
    }

    void createSeries(String title, String subtitle, ActionCallback cb) {
        final String cleanTitle = title == null ? "" : title.trim();
        final String cleanSub = subtitle == null ? "" : subtitle.trim();
        final String sid = makeSeriesSlug(cleanTitle);

        synchronized (this) {
            try {
                JSONObject op = new JSONObject();
                op.put("op", "create_series");
                op.put("id", sid);
                op.put("title", cleanTitle);
                op.put("subtitle", cleanSub);
                outbox.add(op);
                saveOutboxLocked();
            } catch (Throwable ignored) {}
        }
        notifyListeners();

        exec.execute(() -> {
            SyncResult r = syncInternal(null);
            notifyListeners();
            if (cb != null) {
                String msg = r.online
                        ? ("已创建系列《" + cleanTitle + "》")
                        : ("☁ 已离线新建系列《" + cleanTitle + "》，联网后自动同步");
                ui.post(() -> cb.onDone(r.online, sid, msg));
            }
        });
    }

    void updatePriority(String wishId, int priority, ActionCallback cb) {
        synchronized (this) {
            boolean updatedLocal = false;
            for (JSONObject op : outbox) {
                if ("add_wish".equals(op.optString("op")) && wishId.equals(op.optString("local_id"))) {
                    try { op.put("priority", priority); } catch (Throwable ignored) {}
                    updatedLocal = true;
                    break;
                }
            }
            if (!updatedLocal) {
                try {
                    JSONObject op = new JSONObject();
                    op.put("op", "update_priority");
                    op.put("wish_id", wishId);
                    op.put("priority", priority);
                    outbox.add(op);
                } catch (Throwable ignored) {}
            }
            saveOutboxLocked();
        }
        notifyListeners();

        exec.execute(() -> {
            SyncResult r = syncInternal(null);
            notifyListeners();
            if (cb != null) {
                String base = priority == 1 ? "🔥 已设为优先排期" : "已恢复常规排期";
                String msg = r.online ? base : (base + "（离线待同步）");
                ui.post(() -> cb.onDone(r.online, wishId, msg));
            }
        });
    }

    void deleteWish(String wishId, ActionCallback cb) {
        boolean removedPendingOnly = false;
        synchronized (this) {
            Iterator<JSONObject> it = outbox.iterator();
            while (it.hasNext()) {
                JSONObject op = it.next();
                if ("add_wish".equals(op.optString("op")) && wishId.equals(op.optString("local_id"))) {
                    it.remove();
                    removedPendingOnly = true;
                } else if ("update_priority".equals(op.optString("op")) && wishId.equals(op.optString("wish_id"))) {
                    it.remove();
                }
            }
            if (!removedPendingOnly && !wishId.startsWith("LOCAL-")) {
                try {
                    JSONObject op = new JSONObject();
                    op.put("op", "delete_wish");
                    op.put("wish_id", wishId);
                    outbox.add(op);
                } catch (Throwable ignored) {}
            }
            saveOutboxLocked();
        }
        notifyListeners();

        final boolean localOnly = removedPendingOnly;
        exec.execute(() -> {
            if (localOnly) {
                if (cb != null) ui.post(() -> cb.onDone(true, wishId, "已移除待同步愿望 [" + wishId + "]"));
                return;
            }
            SyncResult r = syncInternal(null);
            notifyListeners();
            if (cb != null) {
                String msg = r.online
                        ? ("已移除愿望 [" + wishId + "]")
                        : ("已离线移除 [" + wishId + "]，联网后同步删除");
                ui.post(() -> cb.onDone(r.online, wishId, msg));
            }
        });
    }

    void syncAsync(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (now - lastSyncTryMs < 4000L)) return;
        lastSyncTryMs = now;
        if (!syncing.compareAndSet(false, true)) return;
        exec.execute(() -> {
            try {
                syncInternal(null);
            } finally {
                syncing.set(false);
                notifyListeners();
            }
        });
    }

    private static final class SyncResult {
        boolean online;
        String assignedId;
    }

    private SyncResult syncInternal(String trackLocalId) {
        SyncResult result = new SyncResult();
        String base = baseUrl();

        // 1. Drain outbox strictly FIFO
        while (true) {
            JSONObject nextOp;
            synchronized (this) {
                if (outbox.isEmpty()) break;
                nextOp = outbox.get(0);
            }
            String type = nextOp.optString("op", "");
            try {
                if ("create_series".equals(type)) {
                    JSONObject body = new JSONObject();
                    body.put("id", nextOp.optString("id", ""));
                    body.put("title", nextOp.optString("title", ""));
                    body.put("subtitle", nextOp.optString("subtitle", ""));
                    httpRequest("POST", base + "/api/stories/wishlist/series", body.toString());
                } else if ("add_wish".equals(type)) {
                    JSONObject body = new JSONObject();
                    body.put("series_id", nextOp.optString("series_id", "salon_inbox"));
                    body.put("title", nextOp.optString("title", ""));
                    body.put("angle", nextOp.optString("angle", ""));
                    body.put("priority", nextOp.optInt("priority", 1));
                    body.put("source", "phone");
                    String raw = httpRequest("POST", base + "/api/stories/wishlist/add", body.toString());
                    if (trackLocalId != null && trackLocalId.equals(nextOp.optString("local_id"))) {
                        try {
                            JSONObject resp = new JSONObject(raw);
                            JSONObject item = resp.optJSONObject("item");
                            if (item != null) result.assignedId = item.optString("id", null);
                        } catch (Throwable ignored) {}
                    }
                } else if ("update_priority".equals(type)) {
                    String wid = nextOp.optString("wish_id", "");
                    JSONObject body = new JSONObject();
                    body.put("priority", nextOp.optInt("priority", 2));
                    httpRequestAllow404("POST", base + "/api/stories/wishlist/" + wid + "/status", body.toString());
                } else if ("delete_wish".equals(type)) {
                    String wid = nextOp.optString("wish_id", "");
                    httpRequestAllow404("POST", base + "/api/stories/wishlist/" + wid + "/delete", "{}");
                }
                synchronized (this) {
                    if (!outbox.isEmpty() && outbox.get(0) == nextOp) {
                        outbox.remove(0);
                        saveOutboxLocked();
                    }
                }
            } catch (Exception e) {
                offline = true;
                lastError = e.getMessage();
                result.online = false;
                return result;
            }
        }

        // 2. Refresh canonical snapshot from Box .16
        try {
            String raw = httpRequest("GET", base + "/api/stories/wishlist", null);
            JSONObject d = new JSONObject(raw);
            if (!d.optBoolean("ok", false)) {
                throw new RuntimeException(d.optString("error", "API error"));
            }
            synchronized (this) {
                parseServerDocLocked(d);
            }
            saveCacheAtomic(raw);
            offline = false;
            lastError = null;
            result.online = true;
        } catch (Exception e) {
            offline = true;
            lastError = e.getMessage();
            result.online = false;
        }
        return result;
    }

    // --------------------------------------------------------- Helpers
    private static SeriesMeta copySeries(SeriesMeta s) {
        SeriesMeta c = new SeriesMeta();
        c.id = s.id;
        c.title = s.title;
        c.subtitle = s.subtitle;
        c.total = s.total;
        c.done = s.done;
        c.queued = s.queued;
        c.pendingLocal = s.pendingLocal;
        return c;
    }

    private static WishItem copyWish(WishItem w) {
        WishItem c = new WishItem();
        c.id = w.id;
        c.seriesId = w.seriesId;
        c.season = w.season;
        c.seasonTitle = w.seasonTitle;
        c.epNo = w.epNo;
        c.title = w.title;
        c.germanTerm = w.germanTerm;
        c.angle = w.angle;
        c.visualVibe = w.visualVibe;
        c.priority = w.priority;
        c.status = w.status;
        c.episodeId = w.episodeId;
        c.addedAt = w.addedAt;
        c.doneAt = w.doneAt;
        c.pendingSync = w.pendingSync;
        return c;
    }

    private static String readText(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (FileInputStream fis = new FileInputStream(f)) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
        }
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void writeTextAtomic(File dst, String content) throws Exception {
        File tmp = new File(dst.getParentFile(), dst.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
        }
        if (!tmp.renameTo(dst)) {
            dst.delete();
            tmp.renameTo(dst);
        }
    }

    private static String httpRequest(String method, String urlStr, String jsonBody) throws Exception {
        return httpRequestCore(method, urlStr, jsonBody, false);
    }

    private static String httpRequestAllow404(String method, String urlStr, String jsonBody) throws Exception {
        return httpRequestCore(method, urlStr, jsonBody, true);
    }

    private static String httpRequestCore(String method, String urlStr, String jsonBody, boolean allow404) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(2500);
        conn.setReadTimeout(6000);
        conn.setRequestProperty("Accept", "application/json");
        if (jsonBody != null) {
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] out = jsonBody.getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = conn.getOutputStream()) {
                os.write(out);
            }
        }
        try {
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 300) ? conn.getInputStream() : conn.getErrorStream();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            if (is != null) {
                byte[] buf = new byte[4096];
                int n;
                while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
                is.close();
            }
            String text = new String(bos.toByteArray(), StandardCharsets.UTF_8);
            if (allow404 && code == 404) return text;
            if (code < 200 || code >= 300) {
                throw new RuntimeException("HTTP " + code + ": " + text);
            }
            return text;
        } finally {
            conn.disconnect();
        }
    }
}
