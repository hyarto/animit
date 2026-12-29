package com.hyarto.animit.sr;

import android.content.Context;
import android.content.SharedPreferences;

/** Persisted user preferences for standalone Animit SR. */
final class SrPrefs {
    private final SharedPreferences sp;

    SrPrefs(Context ctx) {
        this.sp = ctx.getSharedPreferences("animit_sr", Context.MODE_PRIVATE);
    }

    int getPowerProfile() {
        return Math.max(LocalSrEngine.POWER_AUTO,
                Math.min(LocalSrEngine.POWER_BURST, sp.getInt("sr_power_profile", LocalSrEngine.POWER_AUTO)));
    }

    void setPowerProfile(int mode) {
        int safe = Math.max(LocalSrEngine.POWER_AUTO, Math.min(LocalSrEngine.POWER_BURST, mode));
        sp.edit().putInt("sr_power_profile", safe).apply();
    }

    float getScale() {
        float s = sp.getFloat("sr_scale", 2.0f);
        return (s > 1.75f) ? 2.0f : 1.5f;
    }

    void setScale(float s) {
        sp.edit().putFloat("sr_scale", s > 1.75f ? 2.0f : 1.5f).apply();
    }

    boolean isColorFix() {
        return sp.getBoolean("sr_color_fix", true);
    }

    void setColorFix(boolean v) {
        sp.edit().putBoolean("sr_color_fix", v).apply();
    }

    boolean isAutoSaveGallery() {
        return sp.getBoolean("sr_auto_save", true);
    }

    void setAutoSaveGallery(boolean v) {
        sp.edit().putBoolean("sr_auto_save", v).apply();
    }
}
