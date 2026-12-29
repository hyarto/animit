package com.hyarto.animit.remote;

import android.content.Context;
import android.content.SharedPreferences;

/** Typed persistence wrapper around SharedPreferences for Animit Remote settings. */
final class AppPrefs {
    static final String DEFAULT_SERVER_URL = "http://192.168.124.16:18090";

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
