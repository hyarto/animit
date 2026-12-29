package com.hyarto.animit.remote;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * High-speed on-demand HQ image loader (single-image HTTP 206 Range out of HF .tar shards,
 * NEVER downloads the full 250 MB shard).
 *
 * v2.3.0 Network Optimizations:
 *  1. LAN-first fast path when on Wi-Fi and .16 still holds lossless PNG (~50ms, 1.2s fast-fail).
 *  2. Neighbor-offset bracketing: uses ALL persisted offsets in the same shard to narrow [lo, hi]
 *     5-10x before the very first probe.
 *  3. Sticky fast mirror (huggingface.co vs hf-mirror.com) + 4.5s connect timeout so flaky hosts
 *     don't stall 15s on every shard.
 *  4. Per-shard single-flight CDN resolution + 15-min TTL with automatic 401/403 re-resolve.
 *  5. Right-sized probe windows (512 KB PNG / 256 KB WebP) to minimize wasted bytes on slow links.
 */
final class HqFetcher {
    interface Callback {
        void onStatus(String itemId, String statusText);
        void onLoaded(String itemId, Bitmap bitmap, String badgeText);
        void onFailed(String itemId, String reasonText);
    }

    private static final Pattern SHARD_RANGE_RE = Pattern.compile("_(\\d{6,10})-(\\d{6,10})");
    private static final Pattern MEMBER_SEQ_RE = Pattern.compile("^(\\d+)_");
    private static final long CDN_TTL_MS = 15L * 60L * 1000L;
    private static final String MIRROR_HF = "https://huggingface.co";
    private static final String MIRROR_CN = "https://hf-mirror.com";

    private static final class ShardMeta {
        final String cdnUrl;
        final long totalSize;
        final long resolvedAt;
        final ConcurrentHashMap<String, long[]> offsets = new ConcurrentHashMap<>(); // name -> [dataOff, size]

        ShardMeta(String cdnUrl, long totalSize) {
            this.cdnUrl = cdnUrl;
            this.totalSize = totalSize;
            this.resolvedAt = System.currentTimeMillis();
        }
    }

    private static final class TarEntry {
        final long hdrOff;
        final String name;
        final long size;
        final byte typeFlag;
        final long seq;

        TarEntry(long hdrOff, String name, long size, byte typeFlag, long seq) {
            this.hdrOff = hdrOff;
            this.name = name;
            this.size = size;
            this.typeFlag = typeFlag;
            this.seq = seq;
        }

        long dataOff() { return hdrOff + 512L; }
        long nextHdrOff() { return hdrOff + 512L + ((size + 511L) / 512L) * 512L; }
        boolean isPax() { return typeFlag == 'x' || typeFlag == 'g' || name.contains("@PaxHeader"); }
    }

    private final FeedStore store;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final ExecutorService prefetchPool = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<String, ShardMeta> shardCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> shardResolveLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<String, long[]>> persistedOffsets = new ConcurrentHashMap<>();
    private final AtomicBoolean offsetsDirty = new AtomicBoolean(false);
    private volatile long lastOffsetsSaveMs = 0L;
    private volatile String activeItemId = "";
    private volatile String preferredMirror = MIRROR_HF;
    private volatile boolean lanHintOnline = true;

    HqFetcher(FeedStore store) {
        this.store = store;
        if (store != null) {
            Map<String, Map<String, long[]>> loaded = store.loadShardOffsets();
            for (Map.Entry<String, Map<String, long[]>> e : loaded.entrySet()) {
                persistedOffsets.put(e.getKey(), new ConcurrentHashMap<>(e.getValue()));
            }
        }
    }

    void setLanOnlineHint(boolean online) {
        this.lanHintOnline = online;
    }

    void cancelAll() {
        activeItemId = "";
    }

    void shutdown() {
        activeItemId = "";
        flushOffsetsIfDirty(true);
        pool.shutdownNow();
        prefetchPool.shutdownNow();
    }

    private void recordOffset(String shardKey, String member, long dataOff, long size) {
        ConcurrentHashMap<String, long[]> map = persistedOffsets.get(shardKey);
        if (map == null) {
            map = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, long[]> prev = persistedOffsets.putIfAbsent(shardKey, map);
            if (prev != null) map = prev;
        }
        if (map.putIfAbsent(member, new long[]{dataOff, size}) == null) {
            offsetsDirty.set(true);
        }
    }

    private void flushOffsetsIfDirty(boolean force) {
        if (store == null) return;
        long now = System.currentTimeMillis();
        if (!force && (now - lastOffsetsSaveMs) < 3500L) return;
        if (!offsetsDirty.compareAndSet(true, false)) return;
        lastOffsetsSaveMs = now;
        Map<String, Map<String, long[]>> snap = new HashMap<>();
        for (Map.Entry<String, ConcurrentHashMap<String, long[]>> e : persistedOffsets.entrySet()) {
            snap.put(e.getKey(), new HashMap<>(e.getValue()));
        }
        store.saveShardOffsetsAsync(snap);
    }

    /** Background low-priority preload of the next photo's HQ file into hq/ cache. */
    void prefetchAsync(FeedItem nextItem, String lanServerUrl) {
        if (nextItem == null || store == null || store.hasHqFile(nextItem)) return;
        prefetchPool.execute(() -> {
            try {
                if (store.hasHqFile(nextItem)) return;
                ensureHqSync(nextItem, lanServerUrl);
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * Synchronous fetch-and-cache of single HQ image (thread-safe for parallel pipeline workers).
     * Order: Local HQ cache -> Fast LAN .16 PNG (when on LAN) -> HF 206 Range (neighbor-bracketed).
     */
    boolean ensureHqSync(FeedItem it, String lanServerUrl) {
        if (it == null || store == null) return false;
        if (store.hasHqFile(it)) return true;

        // 1. Fast LAN .16 PNG (~50ms on Wi-Fi; skipped immediately when offline, 1.2s connect timeout)
        if (lanHintOnline && it.pngAvailable && it.pngUrl != null && !it.pngUrl.isEmpty()
                && lanServerUrl != null && !lanServerUrl.isEmpty()) {
            try {
                byte[] raw = getBytes(lanServerUrl + it.pngUrl, null, 1200, 10000);
                if (raw != null && raw.length > 64) {
                    store.saveHqBytes(it, raw);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        // 2. HuggingFace single-member HTTP 206 Range (only fetches this image, NOT the full shard!)
        if (it.hasHfArchive()) {
            try {
                byte[] raw = fetchFromHfTar(it, false);
                if (raw != null && raw.length > 64) {
                    store.saveHqBytes(it, raw);
                    flushOffsetsIfDirty(false);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }

        // 3. Final LAN retry if lanHintOnline was stale
        if (!lanHintOnline && it.pngAvailable && it.pngUrl != null && !it.pngUrl.isEmpty()
                && lanServerUrl != null && !lanServerUrl.isEmpty()) {
            try {
                byte[] raw = getBytes(lanServerUrl + it.pngUrl, null, 1500, 10000);
                if (raw != null && raw.length > 64) {
                    store.saveHqBytes(it, raw);
                    return true;
                }
            } catch (Exception ignored) {
            }
        }
        return false;
    }

    void fetchAsync(FeedItem it, String lanServerUrl, Callback cb) {
        if (it == null) return;
        final String id = it.id;
        activeItemId = id;

        pool.execute(() -> {
            if (!id.equals(activeItemId)) return;

            // 1. Local HQ cache hit (instant)
            File cachedHq = store.hqFileFor(it);
            if (cachedHq != null) {
                Bitmap bmp = store.decodeHq(it);
                if (bmp != null && id.equals(activeItemId)) {
                    String fmt = cachedHq.getName().endsWith(".png") ? "HQ PNG" : "HQ WebP";
                    cb.onLoaded(id, bmp, fmt + " · " + fmtSize(cachedHq.length()));
                    return;
                }
            }

            // 2. Fast LAN .16 PNG first when on LAN (~50ms vs multi-second WAN)
            if (lanHintOnline && it.pngAvailable && it.pngUrl != null && !it.pngUrl.isEmpty()
                    && lanServerUrl != null && !lanServerUrl.isEmpty()) {
                cb.onStatus(id, "LAN 原图拉取中…");
                try {
                    byte[] raw = getBytes(lanServerUrl + it.pngUrl, null, 1200, 10000);
                    if (!id.equals(activeItemId)) return;
                    if (raw != null && raw.length > 64) {
                        Bitmap bmp = decodeBytes(raw);
                        if (bmp != null) {
                            store.saveHqBytes(it, raw);
                            if (id.equals(activeItemId)) {
                                cb.onLoaded(id, bmp, "LAN PNG · " + fmtSize(raw.length));
                            }
                            return;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            if (!id.equals(activeItemId)) return;

            // 3. HuggingFace single-member HTTP 206 Range
            if (it.hasHfArchive()) {
                cb.onStatus(id, "HF 高清拉取中…");
                try {
                    byte[] raw = fetchFromHfTar(it, true);
                    flushOffsetsIfDirty(false);
                    if (!id.equals(activeItemId)) return;
                    if (raw != null && raw.length > 64) {
                        Bitmap bmp = decodeBytes(raw);
                        if (bmp != null) {
                            store.saveHqBytes(it, raw);
                            if (id.equals(activeItemId)) {
                                boolean isPng = isPngBytes(raw);
                                cb.onLoaded(id, bmp, (isPng ? "HF PNG" : "HF HQ") + " · " + fmtSize(raw.length));
                            }
                            return;
                        }
                    }
                } catch (Exception ignored) {
                }
            }

            if (id.equals(activeItemId)) {
                cb.onFailed(id, it.hasHfArchive() ? "本地 WebP (HF 未命中)" : "本地 WebP");
            }
        });
    }

    private ShardMeta getOrResolveShard(FeedItem it, boolean forceRefresh) {
        String key = it.hfRepo + "/" + it.hfShard;
        ShardMeta existing = shardCache.get(key);
        if (!forceRefresh && existing != null && (System.currentTimeMillis() - existing.resolvedAt) <= CDN_TTL_MS) {
            return existing;
        }
        Object lock = shardResolveLocks.computeIfAbsent(key, k -> new Object());
        synchronized (lock) {
            existing = shardCache.get(key);
            if (!forceRefresh && existing != null && (System.currentTimeMillis() - existing.resolvedAt) <= CDN_TTL_MS) {
                return existing;
            }
            String first = preferredMirror;
            String second = MIRROR_HF.equals(first) ? MIRROR_CN : MIRROR_HF;
            String[] bases = new String[]{first, second};
            ShardMeta resolved = null;
            for (String base : bases) {
                try {
                    resolved = resolveShard(key, base + "/datasets/" + it.hfRepo + "/resolve/main/" + it.hfShard);
                    if (resolved != null) {
                        preferredMirror = base; // Sticky fast mirror!
                        break;
                    }
                } catch (Exception ignored) {
                }
            }
            if (resolved == null) return null;
            ConcurrentHashMap<String, long[]> saved = persistedOffsets.get(key);
            if (saved != null) resolved.offsets.putAll(saved);
            shardCache.put(key, resolved);
            return resolved;
        }
    }

    private byte[] fetchFromHfTar(FeedItem it, boolean checkActive) throws Exception {
        String key = it.hfRepo + "/" + it.hfShard;
        ShardMeta meta = getOrResolveShard(it, false);
        if (meta == null) return null;

        // Fast path 1: exact offset already memoized (single Range request -> instant!)
        long[] known = meta.offsets.get(it.hfMember);
        if (known != null) {
            byte[] direct = fetchRange(meta.cdnUrl, known[0], known[1], 18000);
            if (direct != null && direct.length == known[1]) return direct;
            // Cached CDN URL may have expired (401/403) -> force re-resolve once
            meta = getOrResolveShard(it, true);
            if (meta == null) return null;
            return fetchRange(meta.cdnUrl, known[0], known[1], 20000);
        }

        long targetSeq = parseSeq(it.hfMember);
        if (targetSeq < 0) targetSeq = it.seq;
        long[] bounds = parseShardSeqRange(it.hfShard, targetSeq);
        long loSeq = bounds[0], hiSeq = bounds[1];
        long lo = 0L, hi = meta.totalSize;

        // Fast path 2: Neighbor-offset bracketing using ALL known offsets in this shard!
        // Dramatically shrinks [lo, hi] (often 5-20x) so we hit in 1 probe instead of 4-6!
        for (Map.Entry<String, long[]> e : meta.offsets.entrySet()) {
            long s = parseSeq(e.getKey());
            if (s < 0) continue;
            long[] offLen = e.getValue();
            long hdrOff = Math.max(0L, offLen[0] - 512L);
            long nextOff = offLen[0] + ((offLen[1] + 511L) / 512L) * 512L;
            if (s < targetSeq && s >= loSeq && nextOff > lo && nextOff < hi) {
                loSeq = s;
                lo = nextOff;
            } else if (s > targetSeq && s <= hiSeq && hdrOff < hi && hdrOff > lo) {
                hiSeq = s;
                hi = hdrOff;
            }
        }

        boolean isPng = it.hfMember.toLowerCase().endsWith(".png");
        // Right-sized probe windows for mediocre networks (saves 50% wasted probe bandwidth!)
        int baseProbe = isPng ? (512 * 1024) : (256 * 1024);
        long closeWin = isPng ? (1536L * 1024L) : (640L * 1024L);

        // If neighbor bracketing already narrowed [lo, hi] smaller than closeWin, grab it in 1 shot!
        if (hi > lo && (hi - lo) <= closeWin) {
            byte[] wBuf = fetchRange(meta.cdnUrl, lo, hi - lo, 20000);
            if (wBuf != null) {
                for (TarEntry e : scanHeaders(key, wBuf, lo, meta)) {
                    if (e.name.equals(it.hfMember)) {
                        return extractOrFetch(meta.cdnUrl, wBuf, lo, e.dataOff(), e.size);
                    }
                }
            }
        }

        for (int iter = 0; iter < 8; iter++) {
            if (checkActive && !it.id.equals(activeItemId)) return null;
            if (hi - lo <= 0) break;

            double frac;
            if (hiSeq > loSeq) {
                frac = (targetSeq - loSeq) / (double) (hiSeq - loSeq);
                frac = Math.max(0.02, Math.min(0.98, frac));
            } else {
                frac = 0.5;
            }
            long est = ((lo + (long) ((hi - lo) * frac)) / 512L) * 512L;
            est = Math.max(lo, Math.min(Math.max(lo, hi - 512L), est));

            byte[] buf = null;
            long bufStart = est;
            List<TarEntry> found = new ArrayList<>();
            int curProbe = baseProbe;

            while (found.isEmpty() && curProbe <= 2 * 1024 * 1024) {
                if (checkActive && !it.id.equals(activeItemId)) return null;
                bufStart = Math.max(0L, (est / 512L) * 512L);
                long pLen = Math.min((long) curProbe, meta.totalSize - bufStart);
                if (pLen < 512L) break;
                buf = fetchRange(meta.cdnUrl, bufStart, pLen, 20000);
                if (buf == null || buf.length < 512) break;
                found = scanHeaders(key, buf, bufStart, meta);
                if (found.isEmpty()) {
                    curProbe *= 2;
                    est = Math.max(0L, est - curProbe / 2L);
                }
            }
            if (found.isEmpty() || buf == null) break;

            for (TarEntry e : found) {
                if (e.name.equals(it.hfMember)) {
                    return extractOrFetch(meta.cdnUrl, buf, bufStart, e.dataOff(), e.size);
                }
            }

            List<TarEntry> real = new ArrayList<>();
            for (TarEntry e : found) {
                if (!e.isPax() && e.seq >= 0) real.add(e);
            }
            if (real.isEmpty()) {
                TarEntry last = found.get(found.size() - 1);
                lo = last.nextHdrOff();
                continue;
            }

            TarEntry first = real.get(0);
            TarEntry last = real.get(real.size() - 1);

            if (targetSeq <= first.seq) {
                hi = first.hdrOff;
                hiSeq = first.seq;
                if (first.seq - targetSeq <= 4 && first.hdrOff > 0) {
                    long wStart = Math.max(0L, ((first.hdrOff - closeWin) / 512L) * 512L);
                    byte[] wBuf = fetchRange(meta.cdnUrl, wStart, first.hdrOff - wStart, 20000);
                    if (wBuf != null) {
                        for (TarEntry e : scanHeaders(key, wBuf, wStart, meta)) {
                            if (e.name.equals(it.hfMember)) {
                                return extractOrFetch(meta.cdnUrl, wBuf, wStart, e.dataOff(), e.size);
                            }
                        }
                    }
                    break;
                }
            } else if (targetSeq > last.seq) {
                lo = last.nextHdrOff();
                loSeq = last.seq;
                if (targetSeq - last.seq <= 5 && lo < meta.totalSize) {
                    long winLen = Math.min(closeWin, meta.totalSize - lo);
                    byte[] wBuf = fetchRange(meta.cdnUrl, lo, winLen, 20000);
                    if (wBuf != null) {
                        for (TarEntry e : scanHeaders(key, wBuf, lo, meta)) {
                            if (e.name.equals(it.hfMember)) {
                                return extractOrFetch(meta.cdnUrl, wBuf, lo, e.dataOff(), e.size);
                            }
                        }
                    }
                    break;
                }
            } else {
                TarEntry prev = first;
                for (TarEntry e : real) {
                    if (e.seq < targetSeq) prev = e;
                }
                long wStart = prev.hdrOff;
                long winLen = Math.min(closeWin, meta.totalSize - wStart);
                if (winLen >= 512L) {
                    byte[] wBuf = fetchRange(meta.cdnUrl, wStart, winLen, 20000);
                    if (wBuf != null) {
                        for (TarEntry e : scanHeaders(key, wBuf, wStart, meta)) {
                            if (e.name.equals(it.hfMember)) {
                                return extractOrFetch(meta.cdnUrl, wBuf, wStart, e.dataOff(), e.size);
                            }
                        }
                    }
                }
                break;
            }
        }
        return null;
    }

    private byte[] extractOrFetch(String cdnUrl, byte[] buf, long bufStart, long dataOff, long size) throws Exception {
        if (size <= 0 || size > 25L * 1024L * 1024L) return null;
        if (dataOff >= bufStart && (dataOff + size) <= (bufStart + buf.length)) {
            int rel = (int) (dataOff - bufStart);
            byte[] out = new byte[(int) size];
            System.arraycopy(buf, rel, out, 0, (int) size);
            return out;
        }
        return fetchRange(cdnUrl, dataOff, size, 25000);
    }

    private ShardMeta resolveShard(String shardKey, String startUrl) throws Exception {
        String curUrl = startUrl;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(curUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(8000);
            conn.setRequestProperty("User-Agent", "animit-remote/2.3");
            conn.setRequestProperty("Range", "bytes=0-2047");
            try {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) return null;
                    curUrl = new URL(new URL(curUrl), loc).toString();
                    continue;
                }
                if (code != 206 && code != 200) return null;
                long total = -1L;
                String cr = conn.getHeaderField("Content-Range");
                if (cr != null && cr.contains("/")) {
                    try { total = Long.parseLong(cr.substring(cr.lastIndexOf('/') + 1).trim()); } catch (Exception ignored) {}
                }
                if (total <= 0) total = conn.getContentLengthLong();
                if (total <= 0) return null;
                byte[] head = readStreamBytes(conn.getInputStream());
                ShardMeta meta = new ShardMeta(curUrl, total);
                scanHeaders(shardKey, head, 0L, meta);
                return meta;
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    private byte[] fetchRange(String cdnUrl, long start, long length, int readTimeoutMs) throws Exception {
        if (length <= 0) return null;
        String rangeHdr = "bytes=" + start + "-" + (start + length - 1L);
        return getBytes(cdnUrl, rangeHdr, 5000, readTimeoutMs);
    }

    private byte[] getBytes(String startUrl, String rangeHdr, int connectTimeoutMs, int readTimeoutMs) throws Exception {
        String curUrl = startUrl;
        for (int hops = 0; hops < 6; hops++) {
            HttpURLConnection conn = (HttpURLConnection) new URL(curUrl).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setRequestProperty("User-Agent", "animit-remote/2.3");
            conn.setRequestProperty("Connection", "keep-alive");
            if (rangeHdr != null) conn.setRequestProperty("Range", rangeHdr);
            try {
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.isEmpty()) return null;
                    curUrl = new URL(new URL(curUrl), loc).toString();
                    continue;
                }
                if (code != 200 && code != 206) return null;
                return readStreamBytes(conn.getInputStream());
            } finally {
                conn.disconnect();
            }
        }
        return null;
    }

    private List<TarEntry> scanHeaders(String shardKey, byte[] buf, long bufStart, ShardMeta meta) {
        List<TarEntry> out = new ArrayList<>();
        int off = 0;
        while (off + 512 <= buf.length) {
            TarEntry e = parseTarHeader(buf, off, bufStart + off);
            if (e != null) {
                out.add(e);
                if (!e.isPax() && e.size > 0 && !e.name.isEmpty()) {
                    meta.offsets.put(e.name, new long[]{e.dataOff(), e.size});
                    recordOffset(shardKey, e.name, e.dataOff(), e.size);
                }
                long skip = 512L + ((e.size + 511L) / 512L) * 512L;
                if (skip >= 512L && skip < Integer.MAX_VALUE) {
                    off += (int) skip;
                    continue;
                }
            }
            off += 512;
        }
        return out;
    }

    private static TarEntry parseTarHeader(byte[] buf, int off, long absHdrOff) {
        if (off + 512 > buf.length) return null;
        if (buf[off + 257] != 'u' || buf[off + 258] != 's' || buf[off + 259] != 't'
                || buf[off + 260] != 'a' || buf[off + 261] != 'r') {
            return null;
        }
        long stored = parseOctal(buf, off + 148, 8);
        if (stored < 0) return null;
        long calc = 0;
        for (int i = 0; i < 512; i++) {
            int b = (i >= 148 && i < 156) ? 32 : (buf[off + i] & 0xFF);
            calc += b;
        }
        if (calc != stored) return null;

        int nameEnd = 0;
        while (nameEnd < 100 && buf[off + nameEnd] != 0) nameEnd++;
        String name = new String(buf, off, nameEnd, StandardCharsets.UTF_8);
        long size = Math.max(0L, parseOctal(buf, off + 124, 12));
        byte typeFlag = buf[off + 156];
        long seq = parseSeq(name);
        return new TarEntry(absHdrOff, name, size, typeFlag, seq);
    }

    private static long parseOctal(byte[] buf, int off, int len) {
        long val = 0;
        boolean seen = false;
        for (int i = 0; i < len; i++) {
            byte b = buf[off + i];
            if (b == 0 || b == ' ') {
                if (seen) break;
                continue;
            }
            if (b < '0' || b > '7') return -1L;
            seen = true;
            val = (val << 3) + (b - '0');
        }
        return seen ? val : 0L;
    }

    private static long parseSeq(String name) {
        if (name == null) return -1L;
        Matcher m = MEMBER_SEQ_RE.matcher(name);
        if (m.find()) {
            try { return Long.parseLong(m.group(1)); } catch (Exception ignored) {}
        }
        return -1L;
    }

    private static long[] parseShardSeqRange(String shard, long fallbackSeq) {
        Matcher m = SHARD_RANGE_RE.matcher(shard != null ? shard : "");
        if (m.find()) {
            try {
                long a = Long.parseLong(m.group(1));
                long b = Long.parseLong(m.group(2));
                if (b >= a) return new long[]{a, b};
            } catch (Exception ignored) {}
        }
        return new long[]{Math.max(1L, fallbackSeq - 300L), fallbackSeq + 300L};
    }

    private static Bitmap decodeBytes(byte[] raw) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isPngBytes(byte[] d) {
        return d.length >= 4 && d[0] == (byte) 0x89 && d[1] == 0x50 && d[2] == 0x4E && d[3] == 0x47;
    }

    private static String fmtSize(long bytes) {
        if (bytes >= 1024L * 1024L) return String.format(java.util.Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0));
        return String.format(java.util.Locale.US, "%d KB", Math.max(1L, bytes / 1024L));
    }

    private static byte[] readStreamBytes(InputStream in) throws Exception {
        try (InputStream s = in; ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            byte[] b = new byte[16384];
            int n;
            while ((n = s.read(b)) > 0) bo.write(b, 0, n);
            return bo.toByteArray();
        }
    }
}
