package com.hyarto.animit.remote;

import android.content.Context;
import android.content.SharedPreferences;

/** Typed persistence wrapper around SharedPreferences for Animit Remote settings. */
final class AppPrefs {
    static final String DEFAULT_SERVER_URL = "http://192.168.124.16:18090";

    static final int STORY_SOURCE_AUTO = 0; // LAN first, fallback to HF remote
    static final int STORY_SOURCE_LAN = 1;  // LAN only
    static final int STORY_SOURCE_HF = 2;   // Force HF remote

    static final String DEFAULT_HF_ENDPOINT = "https://huggingface.co";
    static final String FALLBACK_HF_ENDPOINT = "https://hf-mirror.com";
    static final String DEFAULT_HF_REPO = "kelinslovk/lyra-salon-archive";

    static final int[] HF_AUTO_PULL_LIMITS = new int[]{0, 3, 10, -1};

    private final SharedPreferences sp;

    AppPrefs(Context ctx) {
        this.sp = ctx.getSharedPreferences("animit_remote", Context.MODE_PRIVATE);
    }

    String getServerUrl() {
        return sp.getString("server_url", DEFAULT_SERVER_URL);
    }

    void setServerUrl(String url) {
        sp.edit().putString("server_url", SyncManager.normUrl(url)).apply();
    }

    int getStorySourceMode() {
        return Math.max(STORY_SOURCE_AUTO, Math.min(STORY_SOURCE_HF,
                sp.getInt("story_source_mode", STORY_SOURCE_AUTO)));
    }

    void setStorySourceMode(int mode) {
        int safe = Math.max(STORY_SOURCE_AUTO, Math.min(STORY_SOURCE_HF, mode));
        sp.edit().putInt("story_source_mode", safe).apply();
    }

    static String normHfEndpoint(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return DEFAULT_HF_ENDPOINT;
        if (!s.startsWith("http://") && !s.startsWith("https://")) {
            s = "https://" + s;
        }
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s.isEmpty() ? DEFAULT_HF_ENDPOINT : s;
    }

    String getHfEndpoint() {
        return normHfEndpoint(sp.getString("story_hf_endpoint", DEFAULT_HF_ENDPOINT));
    }

    void setHfEndpoint(String url) {
        sp.edit().putString("story_hf_endpoint", normHfEndpoint(url)).apply();
    }

    String getHfRepoId() {
        String r = sp.getString("story_hf_repo", DEFAULT_HF_REPO);
        r = r == null ? "" : r.trim();
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        return r.isEmpty() ? DEFAULT_HF_REPO : r;
    }

    void setHfRepoId(String repo) {
        String r = repo == null ? "" : repo.trim();
        while (r.startsWith("/")) r = r.substring(1);
        while (r.endsWith("/")) r = r.substring(0, r.length() - 1);
        sp.edit().putString("story_hf_repo", r.isEmpty() ? DEFAULT_HF_REPO : r).apply();
    }

    int getHfAutoPullIndex() {
        return Math.max(0, Math.min(HF_AUTO_PULL_LIMITS.length - 1,
                sp.getInt("story_hf_autopull_idx", 1))); // default: 3 newest episodes
    }

    void setHfAutoPullIndex(int idx) {
        int safe = Math.max(0, Math.min(HF_AUTO_PULL_LIMITS.length - 1, idx));
        sp.edit().putInt("story_hf_autopull_idx", safe).apply();
    }

    int getHfAutoPullLimit() {
        return HF_AUTO_PULL_LIMITS[getHfAutoPullIndex()];
    }

    String getSrServerUrl() {
        return SrClient.normUrl(sp.getString("sr_server_url", SrClient.DEFAULT_SR_URL));
    }

    void setSrServerUrl(String url) {
        sp.edit().putString("sr_server_url", SrClient.normUrl(url)).apply();
    }

    int getCols() {
        return Math.max(1, Math.min(3, sp.getInt("cols", 2)));
    }

    void setCols(int cols) {
        sp.edit().putInt("cols", Math.max(1, Math.min(3, cols))).apply();
    }

    boolean isShuffled() {
        return sp.getBoolean("shuffled", false);
    }

    void setShuffled(boolean v) {
        sp.edit().putBoolean("shuffled", v).apply();
    }

    boolean isOnlyKeepers() {
        return sp.getBoolean("only_keepers", false);
    }

    void setOnlyKeepers(boolean v) {
        sp.edit().putBoolean("only_keepers", v).apply();
    }

    boolean isAutoSaveOnMark() {
        return sp.getBoolean("auto_save_on_mark", true);
    }

    void setAutoSaveOnMark(boolean v) {
        sp.edit().putBoolean("auto_save_on_mark", v).apply();
    }

    boolean isAutoSrOnMark() {
        return sp.getBoolean("auto_sr_on_mark", true);
    }

    void setAutoSrOnMark(boolean v) {
        sp.edit().putBoolean("auto_sr_on_mark", v).apply();
    }

    int getHapticLevel() {
        return Math.max(0, Math.min(2, sp.getInt("haptic_level", 1)));
    }

    void setHapticLevel(int lvl) {
        sp.edit().putInt("haptic_level", Math.max(0, Math.min(2, lvl))).apply();
    }

    boolean isBgKeepAlive() {
        return sp.getBoolean("bg_keep_alive", false);
    }

    void setBgKeepAlive(boolean v) {
        sp.edit().putBoolean("bg_keep_alive", v).apply();
    }

    boolean isLocalSrFallback() {
        return sp.getBoolean("local_sr_fallback", true);
    }

    void setLocalSrFallback(boolean v) {
        sp.edit().putBoolean("local_sr_fallback", v).apply();
    }

    boolean isPreferLocalSr() {
        return sp.getBoolean("prefer_local_sr", false);
    }

    void setPreferLocalSr(boolean v) {
        sp.edit().putBoolean("prefer_local_sr", v).apply();
    }

    int getSrPowerProfile() {
        return Math.max(LocalSrEngine.POWER_AUTO,
                Math.min(LocalSrEngine.POWER_BURST, sp.getInt("sr_power_profile", LocalSrEngine.POWER_AUTO)));
    }

    void setSrPowerProfile(int profile) {
        int safe = Math.max(LocalSrEngine.POWER_AUTO, Math.min(LocalSrEngine.POWER_BURST, profile));
        sp.edit().putInt("sr_power_profile", safe).apply();
    }

    FeedFilter getFeedFilter() {
        return new FeedFilter(
                sp.getInt("filter_sr_mode", FeedFilter.SR_ALL),
                sp.getInt("filter_res_mode", FeedFilter.RES_ALL),
                sp.getString("filter_keyword", "")
        );
    }

    void setFeedFilter(FeedFilter f) {
        FeedFilter safe = f != null ? f : FeedFilter.NONE;
        sp.edit()
                .putInt("filter_sr_mode", safe.srMode)
                .putInt("filter_res_mode", safe.resMode)
                .putString("filter_keyword", safe.keyword)
                .apply();
    }
}
