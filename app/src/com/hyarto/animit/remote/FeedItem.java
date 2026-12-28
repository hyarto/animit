package com.hyarto.animit.remote;

import org.json.JSONObject;

import java.util.Iterator;

final class FeedItem {
    final String id;
    final long seq;
    final long createdAtSec;
    final String prompt;
    final String attrsSummary;
    final String aspectRatio;
    final int width;
    final int height;
    final long seed;
    final String model;
    final String webpName;
    final String webpUrl;
    long webpBytes;
    boolean pngAvailable;
    String pngUrl;
    boolean marked;
    String archiveState;
    String hfRepo;
    String hfShard;
    String hfMember;
    float keepScore;
    String criticGrade;
    boolean criticRejected;

    FeedItem(String id, long seq, long createdAtSec, String prompt, String attrsSummary,
             String aspectRatio, int width, int height, long seed, String model,
             String webpName, String webpUrl, long webpBytes, boolean pngAvailable, String pngUrl,
             boolean marked, String archiveState, String hfRepo, String hfShard, String hfMember,
             float keepScore, String criticGrade, boolean criticRejected) {
        this.id = id;
        this.seq = seq;
        this.createdAtSec = createdAtSec;
        this.prompt = prompt;
        this.attrsSummary = attrsSummary;
        this.aspectRatio = aspectRatio;
        this.width = width > 0 ? width : 768;
        this.height = height > 0 ? height : 1024;
        this.seed = seed;
        this.model = model;
        this.webpName = webpName;
        this.webpUrl = webpUrl;
        this.webpBytes = webpBytes;
        this.pngAvailable = pngAvailable;
        this.pngUrl = pngUrl != null ? pngUrl : "";
        this.marked = marked;
        this.archiveState = archiveState != null ? archiveState : "pending";
        this.hfRepo = hfRepo != null ? hfRepo : "";
        this.hfShard = hfShard != null ? hfShard : "";
        this.hfMember = hfMember != null ? hfMember : "";
        this.keepScore = keepScore;
        this.criticGrade = criticGrade != null ? criticGrade : "";
        this.criticRejected = criticRejected;
    }

    boolean isKeeper() {
        return "keeper".equalsIgnoreCase(criticGrade) || (keepScore >= 0.50f && !criticRejected);
    }

    float ratio() {
        return width > 0 ? ((float) height / (float) width) : 1.333f;
    }

    boolean hasHfArchive() {
        return !hfRepo.isEmpty() && !hfShard.isEmpty() && !hfMember.isEmpty();
    }

    String hfPointer() {
        return hasHfArchive() ? (hfRepo + "/" + hfShard + " :: " + hfMember) : "";
    }

    boolean isAlreadySr() {
        if (model != null && (model.contains("kf_sr2x") || model.contains("sr2x"))) return true;
        return width >= 960 || height >= 1600;
    }

    String shortModel() {
        if (model == null || model.isEmpty()) return "SDXL";
        boolean sr = isAlreadySr();
        String base;
        if (model.contains("qwen_image_2_1")) base = "Qwen2.1";
        else if (model.contains("dmd2")) base = "DMD2";
        else if (model.contains("intorealism")) base = "v10";
        else base = model.replace("+kf_sr2x", "");
        return sr ? (base + "·2×SR") : base;
    }

    static FeedItem fromJson(JSONObject o) {
        String attrsSum = o.optString("attrs_summary", "");
        if (attrsSum.isEmpty()) {
            JSONObject attrs = o.optJSONObject("attrs");
            if (attrs != null) {
                StringBuilder sb = new StringBuilder();
                Iterator<String> it = attrs.keys();
                int count = 0;
                while (it.hasNext() && count < 6) {
                    String k = it.next();
                    String v = attrs.optString(k, "").trim();
                    if (v.isEmpty()) continue;
                    if (sb.length() > 0) sb.append(" · ");
                    sb.append(v);
                    count++;
                }
                attrsSum = sb.toString();
            }
        }
        float keepScore = (float) o.optDouble("keep_score", -1.0);
        String criticGrade = o.optString("critic_grade", "");
        boolean criticRejected = o.optBoolean("critic_rejected", false);
        JSONObject cr = o.optJSONObject("critic");
        if (cr != null) {
            if (cr.has("keep_score") && !cr.isNull("keep_score")) {
                keepScore = (float) cr.optDouble("keep_score", -1.0);
            }
            String g = cr.optString("grade", "");
            if (!g.isEmpty()) criticGrade = g;
        }
        return new FeedItem(
                o.optString("id"),
                o.optLong("seq"),
                (long) o.optDouble("created_at", 0),
                o.optString("prompt", ""),
                attrsSum,
                o.optString("aspect_ratio", "3:4"),
                o.optInt("width", 768),
                o.optInt("height", 1024),
                o.optLong("seed", 0),
                o.optString("model", ""),
                o.optString("webp_name", ""),
                o.optString("webp_url", ""),
                o.optLong("webp_bytes", 0),
                o.optBoolean("png_available", false),
                o.optString("png_url", ""),
                o.optBoolean("marked", false),
                o.optString("archive_state", "pending"),
                o.optString("hf_repo", ""),
                o.optString("hf_shard", ""),
                o.optString("hf_member", ""),
                keepScore,
                criticGrade,
                criticRejected
        );
    }

    JSONObject toJson() {
        JSONObject o = new JSONObject();
        try {
            o.put("id", id);
            o.put("seq", seq);
            o.put("created_at", createdAtSec);
            o.put("prompt", prompt);
            o.put("attrs_summary", attrsSummary);
            o.put("aspect_ratio", aspectRatio);
            o.put("width", width);
            o.put("height", height);
            o.put("seed", seed);
            o.put("model", model);
            o.put("webp_name", webpName);
            o.put("webp_url", webpUrl);
            o.put("webp_bytes", webpBytes);
            o.put("png_available", pngAvailable);
            o.put("png_url", pngUrl);
            o.put("marked", marked);
            o.put("archive_state", archiveState);
            o.put("hf_repo", hfRepo);
            o.put("hf_shard", hfShard);
            o.put("hf_member", hfMember);
            o.put("keep_score", keepScore);
            o.put("critic_grade", criticGrade);
            o.put("critic_rejected", criticRejected);
        } catch (Exception ignored) {
        }
        return o;
    }
}
