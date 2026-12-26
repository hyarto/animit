package com.hyarto.animit.remote;

import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.provider.MediaStore;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

final class FeedStore {
    static final long MAX_CACHE_BYTES = 8L * 1024 * 1024 * 1024; // 8.0 GiB
    static final long MAX_HQ_CACHE_BYTES = 256L * 1024 * 1024;   // 256 MiB HQ cache

    private final File rootDir;
    private final File webpDir;
    private final File hqDir;
    private final File indexFile;
    private final File pendingMarksFile;
    private final File seenFile;
    private final File exportedFile;
    private final File shardOffsetsFile;
    private final File autoSaveQueueFile;
    private final File autoSaveFailedFile;

    private final HashMap<String, FeedItem> byId = new HashMap<>();
    private final ArrayList<FeedItem> allItems = new ArrayList<>();
    private final HashMap<String, Boolean> pendingMarks = new HashMap<>();
    private final Set<String> seenIds = ConcurrentHashMap.newKeySet();
    private final Set<String> exportedIds = ConcurrentHashMap.newKeySet();
    private final ArrayList<String> autoSaveQueue = new ArrayList<>();
    private final HashMap<String, String> autoSaveFailed = new HashMap<>(); // itemId -> reason
    private final AtomicBoolean seenDirty = new AtomicBoolean(false);
    private final ConcurrentHashMap<String, Long> localFileSizes = new ConcurrentHashMap<>();
    private final AtomicLong localBytesTotal = new AtomicLong(0L);
    private final ExecutorService ioExec = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> bmpCache;

    FeedStore(Context ctx) {
        File ext = ctx.getExternalFilesDir("feed");
        rootDir = ext != null ? ext : new File(ctx.getFilesDir(), "feed");
        webpDir = new File(rootDir, "webp");
        webpDir.mkdirs();
        hqDir = new File(rootDir, "hq");
        hqDir.mkdirs();
        indexFile = new File(rootDir, "index.json");
        pendingMarksFile = new File(rootDir, "pending_marks.json");
        seenFile = new File(rootDir, "seen_ids.json");
        exportedFile = new File(rootDir, "exported_ids.json");
        shardOffsetsFile = new File(rootDir, "shard_offsets.json");
        autoSaveQueueFile = new File(rootDir, "autosave_queue.json");
        autoSaveFailedFile = new File(rootDir, "autosave_failed.json");

        int maxKb = (int) (Runtime.getRuntime().maxMemory() / 1024L);
        int cacheKb = Math.max(24 * 1024, maxKb / 4);
        bmpCache = new LruCache<String, Bitmap>(cacheKb) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return value.getByteCount() / 1024;
            }
        };
        load();
    }

    File fileFor(FeedItem item) {
        if (item == null || item.webpName == null || item.webpName.isEmpty()) return null;
        return new File(webpDir, item.webpName);
    }

    boolean hasLocalFile(FeedItem item) {
        return item != null && item.webpName != null && !item.webpName.isEmpty()
                && localFileSizes.containsKey(item.webpName);
    }

    void registerLocalFile(String webpName, long len) {
        if (webpName == null || webpName.isEmpty() || len <= 0L) return;
        Long prev = localFileSizes.put(webpName, len);
        localBytesTotal.addAndGet(len - (prev != null ? prev : 0L));
    }

    private void unregisterLocalFile(String webpName) {
        if (webpName == null || webpName.isEmpty()) return;
        Long prev = localFileSizes.remove(webpName);
        if (prev != null) localBytesTotal.addAndGet(-prev);
    }

    private synchronized void load() {
        byId.clear();
        allItems.clear();
        pendingMarks.clear();
        seenIds.clear();
        seenDirty.set(false);
        localFileSizes.clear();
        localBytesTotal.set(0L);
        try {
            File[] files = webpDir.listFiles();
            if (files != null) {
                long total = 0L;
                for (File f : files) {
                    if (!f.isFile()) continue;
                    String nm = f.getName();
                    if (nm.endsWith(".part") || nm.endsWith(".tmp")) continue;
                    long len = f.length();
                    if (len > 0L) {
                        localFileSizes.put(nm, len);
                        total += len;
                    }
                }
                localBytesTotal.set(total);
            }
        } catch (Exception ignored) {
        }
        try {
            if (indexFile.isFile()) {
                JSONArray arr = new JSONArray(readAll(indexFile));
                for (int i = 0; i < arr.length(); i++) {
                    FeedItem it = FeedItem.fromJson(arr.getJSONObject(i));
                    if (!it.id.isEmpty()) {
                        byId.put(it.id, it);
                        allItems.add(it);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        try {
            if (pendingMarksFile.isFile()) {
                JSONObject o = new JSONObject(readAll(pendingMarksFile));
                Iterator<String> keys = o.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    pendingMarks.put(k, o.optBoolean(k, false));
                }
            }
        } catch (Exception ignored) {
        }
        try {
            if (seenFile.isFile()) {
                JSONArray sarr = new JSONArray(readAll(seenFile));
                for (int i = 0; i < sarr.length(); i++) {
                    String sid = sarr.optString(i, "");
                    if (!sid.isEmpty()) seenIds.add(sid);
                }
            }
        } catch (Exception ignored) {
        }
        try {
            if (exportedFile.isFile()) {
                JSONArray earr = new JSONArray(readAll(exportedFile));
                for (int i = 0; i < earr.length(); i++) {
                    String eid = earr.optString(i, "");
                    if (!eid.isEmpty()) exportedIds.add(eid);
                }
            }
        } catch (Exception ignored) {
        }
        autoSaveQueue.clear();
        try {
            if (autoSaveQueueFile.isFile()) {
                JSONArray qarr = new JSONArray(readAll(autoSaveQueueFile));
                for (int i = 0; i < qarr.length(); i++) {
                    String qid = qarr.optString(i, "");
                    if (!qid.isEmpty() && !exportedIds.contains(qid) && !autoSaveQueue.contains(qid)) {
                        autoSaveQueue.add(qid);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        autoSaveFailed.clear();
        try {
            if (autoSaveFailedFile.isFile()) {
                JSONObject fo = new JSONObject(readAll(autoSaveFailedFile));
                Iterator<String> fk = fo.keys();
                while (fk.hasNext()) {
                    String k = fk.next();
                    String r = fo.optString(k, "拉取失败");
                    if (!k.isEmpty()) autoSaveFailed.put(k, r);
                }
            }
        } catch (Exception ignored) {
        }
        sortNewestFirst();
    }

    boolean isSeen(String id) {
        return id != null && seenIds.contains(id);
    }

    boolean markSeen(String id) {
        if (id == null || id.isEmpty()) return false;
        if (seenIds.add(id)) {
            seenDirty.set(true);
            return true;
        }
        return false;
    }

    void flushSeenAsync() {
        if (!seenDirty.compareAndSet(true, false)) return;
        final ArrayList<String> snapshot = new ArrayList<>(seenIds);
        try {
            ioExec.execute(() -> {
                try {
                    JSONArray arr = new JSONArray();
                    for (String sid : snapshot) arr.put(sid);
                    writeAtomic(seenFile, arr.toString().getBytes("UTF-8"));
                } catch (Exception ignored) {
                    seenDirty.set(true);
                }
            });
        } catch (Exception ignored) {
            seenDirty.set(true);
        }
    }

    void flushSeen() {
        flushSeenAsync();
    }

    void shutdown() {
        flushSeenAsync();
        ioExec.shutdown();
    }

    void clearSeen() {
        seenIds.clear();
        seenDirty.set(true);
        flushSeenAsync();
    }

    synchronized int unseenLocalCount() {
        int c = 0;
        for (FeedItem it : allItems) {
            if (hasLocalFile(it) && !seenIds.contains(it.id)) c++;
        }
        return c;
    }

    int seenCount() {
        return seenIds.size();
    }

    private void sortNewestFirst() {
        Collections.sort(allItems, (a, b) -> Long.compare(b.seq, a.seq));
    }

    synchronized void saveIndex() {
        try {
            JSONArray arr = new JSONArray();
            for (FeedItem it : allItems) arr.put(it.toJson());
            final byte[] data = arr.toString().getBytes("UTF-8");
            ioExec.execute(() -> {
                try {
                    writeAtomic(indexFile, data);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void savePendingMarks() {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, Boolean> e : pendingMarks.entrySet()) o.put(e.getKey(), e.getValue());
            final byte[] data = o.toString().getBytes("UTF-8");
            ioExec.execute(() -> {
                try {
                    writeAtomic(pendingMarksFile, data);
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    synchronized FeedItem getById(String id) {
        return id != null ? byId.get(id) : null;
    }

    synchronized boolean enqueueAutoSave(String id) {
        return enqueueAutoSave(id, false);
    }

    synchronized boolean enqueueAutoSave(String id, boolean forceRetry) {
        if (id == null || id.isEmpty()) return false;
        if (!forceRetry && exportedIds.contains(id)) return false;
        if (autoSaveQueue.contains(id)) return false;
        autoSaveQueue.add(id);
        persistAutoSaveQueueLocked();
        return true;
    }

    synchronized void removeFromAutoSaveQueue(String id) {
        if (id == null || id.isEmpty()) return;
        if (autoSaveQueue.remove(id)) {
            persistAutoSaveQueueLocked();
        }
    }

    synchronized void recordAutoSaveFailed(String id, String reason) {
        if (id == null || id.isEmpty()) return;
        autoSaveFailed.put(id, reason != null && !reason.isEmpty() ? reason : "拉取失败");
        persistAutoSaveFailedLocked();
    }

    synchronized void clearAutoSaveFailed(String id) {
        if (id == null || id.isEmpty()) return;
        if (autoSaveFailed.remove(id) != null) {
            persistAutoSaveFailedLocked();
        }
    }

    synchronized void clearAllAutoSaveFailed() {
        if (!autoSaveFailed.isEmpty()) {
            autoSaveFailed.clear();
            persistAutoSaveFailedLocked();
        }
    }

    synchronized int autoSaveFailedCount() {
        return autoSaveFailed.size();
    }

    synchronized Map<String, String> snapshotAutoSaveFailed() {
        return new HashMap<>(autoSaveFailed);
    }

    synchronized int retryAllAutoSaveFailed() {
        int added = 0;
        for (String id : new ArrayList<>(autoSaveFailed.keySet())) {
            FeedItem it = byId.get(id);
            if (it == null || !it.marked) {
                autoSaveFailed.remove(id);
                continue;
            }
            if (!autoSaveQueue.contains(id)) {
                autoSaveQueue.add(id);
                added++;
            }
        }
        if (added > 0) persistAutoSaveQueueLocked();
        persistAutoSaveFailedLocked();
        return added;
    }

    private void persistAutoSaveFailedLocked() {
        final HashMap<String, String> snap = new HashMap<>(autoSaveFailed);
        try {
            ioExec.execute(() -> {
                try {
                    JSONObject o = new JSONObject();
                    for (Map.Entry<String, String> e : snap.entrySet()) o.put(e.getKey(), e.getValue());
                    writeAtomic(autoSaveFailedFile, o.toString().getBytes("UTF-8"));
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    synchronized List<String> snapshotAutoSaveQueue() {
        return new ArrayList<>(autoSaveQueue);
    }

    synchronized int autoSaveQueueSize() {
        return autoSaveQueue.size();
    }

    private void persistAutoSaveQueueLocked() {
        final ArrayList<String> snap = new ArrayList<>(autoSaveQueue);
        try {
            ioExec.execute(() -> {
                try {
                    JSONArray arr = new JSONArray();
                    for (String s : snap) arr.put(s);
                    writeAtomic(autoSaveQueueFile, arr.toString().getBytes("UTF-8"));
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    boolean isExported(String id) {
        return id != null && exportedIds.contains(id);
    }

    void markExported(String id) {
        if (id == null || id.isEmpty()) return;
        if (exportedIds.add(id)) {
            final ArrayList<String> snap = new ArrayList<>(exportedIds);
            try {
                ioExec.execute(() -> {
                    try {
                        JSONArray arr = new JSONArray();
                        for (String s : snap) arr.put(s);
                        writeAtomic(exportedFile, arr.toString().getBytes("UTF-8"));
                    } catch (Exception ignored) {
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    synchronized List<FeedItem> listUnexportedMarked() {
        ArrayList<FeedItem> out = new ArrayList<>();
        for (FeedItem it : allItems) {
            if (it.marked && !exportedIds.contains(it.id) && (hasLocalFile(it) || it.hasHfArchive())) {
                out.add(it);
            }
        }
        Collections.sort(out, Comparator.comparingLong(a -> a.seq));
        return out;
    }

    Map<String, Map<String, long[]>> loadShardOffsets() {
        Map<String, Map<String, long[]>> out = new HashMap<>();
        try {
            if (!shardOffsetsFile.isFile()) return out;
            JSONObject root = new JSONObject(readAll(shardOffsetsFile));
            Iterator<String> sk = root.keys();
            while (sk.hasNext()) {
                String shard = sk.next();
                JSONObject members = root.optJSONObject(shard);
                if (members == null) continue;
                Map<String, long[]> map = new HashMap<>();
                Iterator<String> mk = members.keys();
                while (mk.hasNext()) {
                    String m = mk.next();
                    JSONArray a = members.optJSONArray(m);
                    if (a != null && a.length() >= 2) {
                        map.put(m, new long[]{a.optLong(0, 0L), a.optLong(1, 0L)});
                    }
                }
                if (!map.isEmpty()) out.put(shard, map);
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    void saveShardOffsetsAsync(Map<String, Map<String, long[]>> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) return;
        try {
            ioExec.execute(() -> {
                try {
                    JSONObject root = new JSONObject();
                    for (Map.Entry<String, Map<String, long[]>> e : snapshot.entrySet()) {
                        JSONObject mObj = new JSONObject();
                        for (Map.Entry<String, long[]> me : e.getValue().entrySet()) {
                            JSONArray pair = new JSONArray();
                            pair.put(me.getValue()[0]);
                            pair.put(me.getValue()[1]);
                            mObj.put(me.getKey(), pair);
                        }
                        root.put(e.getKey(), mObj);
                    }
                    writeAtomic(shardOffsetsFile, root.toString().getBytes("UTF-8"));
                } catch (Exception ignored) {
                }
            });
        } catch (Exception ignored) {
        }
    }

    synchronized long maxKnownSeq() {
        long mx = 0L;
        for (FeedItem it : allItems) {
            if (it.seq > mx) mx = it.seq;
        }
        return mx;
    }

    synchronized void upsert(FeedItem incoming) {
        FeedItem ex = byId.get(incoming.id);
        if (ex == null) {
            byId.put(incoming.id, incoming);
            allItems.add(incoming);
        } else {
            // Preserve pending local mark if not yet flushed to server
            if (!pendingMarks.containsKey(incoming.id)) {
                ex.marked = incoming.marked;
            }
            ex.archiveState = incoming.archiveState;
            if (!incoming.hfRepo.isEmpty()) ex.hfRepo = incoming.hfRepo;
            if (!incoming.hfShard.isEmpty()) ex.hfShard = incoming.hfShard;
            if (!incoming.hfMember.isEmpty()) ex.hfMember = incoming.hfMember;
            ex.pngAvailable = incoming.pngAvailable;
            if (!incoming.pngUrl.isEmpty()) ex.pngUrl = incoming.pngUrl;
            if (incoming.webpBytes > 0) ex.webpBytes = incoming.webpBytes;
            if (incoming.keepScore >= 0f) ex.keepScore = incoming.keepScore;
            if (!incoming.criticGrade.isEmpty()) ex.criticGrade = incoming.criticGrade;
            ex.criticRejected = incoming.criticRejected;
        }
    }

    synchronized void finalizeSortAndSave() {
        sortNewestFirst();
        saveIndex();
    }

    synchronized void setMarkedLocal(String id, boolean marked, boolean queueSync) {
        FeedItem it = byId.get(id);
        if (it != null) it.marked = marked;
        if (queueSync) {
            pendingMarks.put(id, marked);
            savePendingMarks();
        }
        saveIndex();
    }

    synchronized void clearPendingMark(String id) {
        if (pendingMarks.remove(id) != null) {
            savePendingMarks();
        }
    }

    synchronized Map<String, Boolean> snapshotPendingMarks() {
        return new HashMap<>(pendingMarks);
    }

    synchronized List<FeedItem> listFeed(boolean onlyMarked, boolean onlyKeepers, boolean shuffled, long shuffleSeed) {
        ArrayList<FeedItem> out = new ArrayList<>();
        for (FeedItem it : allItems) {
            if (onlyMarked) {
                if (it.marked && (hasLocalFile(it) || it.hasHfArchive())) out.add(it);
            } else {
                if (!hasLocalFile(it) || seenIds.contains(it.id)) continue;
                if (onlyKeepers && !it.isKeeper()) continue;
                out.add(it);
            }
        }
        if (onlyMarked) {
            Collections.sort(out, (a, b) -> Long.compare(b.seq, a.seq));
        } else {
            Collections.sort(out, Comparator.comparingLong(a -> a.seq));
        }
        if (shuffled && !out.isEmpty()) {
            Collections.shuffle(out, new java.util.Random(shuffleSeed));
        }
        return out;
    }

    synchronized List<FeedItem> listNewUnseenTail(Set<String> alreadyDisplayedIds, boolean onlyKeepers) {
        ArrayList<FeedItem> out = new ArrayList<>();
        for (FeedItem it : allItems) {
            if (hasLocalFile(it) && !seenIds.contains(it.id)
                    && (!onlyKeepers || it.isKeeper())
                    && (alreadyDisplayedIds == null || !alreadyDisplayedIds.contains(it.id))) {
                out.add(it);
            }
        }
        Collections.sort(out, Comparator.comparingLong(a -> a.seq));
        return out;
    }

    int localCount() {
        return localFileSizes.size();
    }

    synchronized int markedCount() {
        int c = 0;
        for (FeedItem it : allItems) if (it.marked) c++;
        return c;
    }

    long localBytes() {
        return Math.max(0L, localBytesTotal.get());
    }

    synchronized int pruneToCap(long maxBytes) {
        long total = localBytes();
        if (total <= maxBytes) return 0;
        // Pass 1: evict seen & unmarked oldest first. Pass 2: evict unseen & unmarked oldest first.
        ArrayList<FeedItem> oldest = new ArrayList<>(allItems);
        Collections.sort(oldest, Comparator.comparingLong(a -> a.seq));
        int removed = 0;
        for (int pass = 0; pass < 2 && total > maxBytes; pass++) {
            boolean onlySeen = (pass == 0);
            for (FeedItem it : oldest) {
                if (total <= maxBytes) break;
                if (it.marked) continue;
                boolean isSeen = seenIds.contains(it.id);
                if (onlySeen && !isSeen) continue;
                if (!onlySeen && isSeen) continue;
                File f = fileFor(it);
                if (f != null && f.isFile()) {
                    long len = f.length();
                    if (f.delete()) {
                        unregisterLocalFile(it.webpName);
                        total -= len;
                        removed++;
                    }
                }
            }
        }
        if (removed > 0) saveIndex();
        return removed;
    }

    synchronized int clearUnmarkedCache() {
        int removed = 0;
        for (FeedItem it : allItems) {
            if (it.marked) continue;
            File f = fileFor(it);
            if (f != null && f.isFile() && f.delete()) {
                unregisterLocalFile(it.webpName);
                removed++;
            }
        }
        bmpCache.evictAll();
        saveIndex();
        return removed;
    }

    Bitmap getCached(String key) {
        return bmpCache.get(key);
    }

    Bitmap decodeThumb(FeedItem item, int targetW) {
        String key = item.id + "@" + targetW;
        Bitmap cached = bmpCache.get(key);
        if (cached != null && !cached.isRecycled()) return cached;
        File f = fileFor(item);
        if (f == null || !f.isFile()) return null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            int srcW = item.width;
            if (srcW <= 0) {
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                srcW = opts.outWidth;
                opts.inJustDecodeBounds = false;
            }
            int sample = 1;
            int minW = Math.max(120, targetW);
            while (srcW / (sample * 2) >= minW) sample *= 2;
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.RGB_565;
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
            if (b != null) bmpCache.put(key, b);
            return b;
        } catch (Throwable ignored) {
            return null;
        }
    }

    File hqFileFor(FeedItem item) {
        if (item == null || item.id == null || item.id.isEmpty()) return null;
        File png = new File(hqDir, item.id + ".png");
        if (png.isFile() && png.length() > 0) return png;
        File webp = new File(hqDir, item.id + ".webp");
        if (webp.isFile() && webp.length() > 0) return webp;
        return null;
    }

    boolean hasHqFile(FeedItem item) {
        return hqFileFor(item) != null;
    }

    File saveHqBytes(FeedItem item, byte[] data) {
        if (item == null || item.id == null || data == null || data.length < 16) return null;
        boolean isPng = (data[0] == (byte) 0x89 && data[1] == 0x50 && data[2] == 0x4E && data[3] == 0x47);
        File dst = new File(hqDir, item.id + (isPng ? ".png" : ".webp"));
        try {
            writeAtomic(dst, data);
            ioExec.execute(this::pruneHqCache);
            return dst;
        } catch (Exception ignored) {
            return null;
        }
    }

    private void pruneHqCache() {
        try {
            File[] files = hqDir.listFiles();
            if (files == null || files.length == 0) return;
            long total = 0;
            ArrayList<File> list = new ArrayList<>();
            for (File f : files) {
                if (f.isFile()) {
                    total += f.length();
                    list.add(f);
                }
            }
            if (total <= MAX_HQ_CACHE_BYTES) return;
            Collections.sort(list, Comparator.comparingLong(File::lastModified));
            for (File f : list) {
                if (total <= MAX_HQ_CACHE_BYTES) break;
                long len = f.length();
                if (f.delete()) total -= len;
            }
        } catch (Exception ignored) {
        }
    }

    Bitmap decodeHq(FeedItem item) {
        File f = hqFileFor(item);
        if (f == null || !f.isFile()) return null;
        try {
            f.setLastModified(System.currentTimeMillis());
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    Bitmap decodeFull(FeedItem item) {
        File f = fileFor(item);
        if (f == null || !f.isFile()) return null;
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String saveToGallery(Context ctx, FeedStore store, FeedItem item) {
        File hq = store.hqFileFor(item);
        File f = (hq != null && hq.isFile()) ? hq : store.fileFor(item);
        if (f == null || !f.isFile()) return null;
        boolean isHq = (f == hq);
        boolean isPng = f.getName().endsWith(".png");
        String ext = isPng ? ".png" : ".webp";
        String mime = isPng ? "image/png" : "image/webp";
        String suffix = isHq ? "_hq" : "";
        try {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Images.Media.DISPLAY_NAME, "animit_" + item.seq + "_" + item.id + suffix + ext);
            cv.put(MediaStore.Images.Media.MIME_TYPE, mime);
            cv.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AnimitRemote");
            Uri uri = ctx.getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) return null;
            try (InputStream in = new FileInputStream(f); OutputStream out = ctx.getContentResolver().openOutputStream(uri)) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            return isHq ? (isPng ? "HQ PNG" : "HQ WebP") : "WebP";
        } catch (Exception e) {
            return null;
        }
    }

    private static String readAll(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f); ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toString("UTF-8");
        }
    }

    static void writeAtomic(File target, byte[] data) throws Exception {
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
        }
        if (!tmp.renameTo(target)) {
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(data);
            }
            tmp.delete();
        }
    }
}
