package com.blockblast.bot;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * Persists per-resolution/orientation DeviceCalibration profiles in SharedPreferences.
 */
public final class CalibrationStore {

    private static final String PREF_NAME = "bb_device_calibration_v4";

    private CalibrationStore() {}

    public static DeviceCalibration load(Context ctx, int screenW, int screenH) {
        if (ctx == null) return null;
        String key = "cal_" + screenW + "x" + screenH + "_" + (screenH > screenW ? "P" : "L");
        SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String raw = prefs.getString(key, null);
        return DeviceCalibration.deserialize(raw);
    }

    public static void save(Context ctx, DeviceCalibration cal) {
        if (ctx == null || cal == null) return;
        SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit().putString(cal.profileKey(), cal.serialize()).apply();
    }

    public static void clearAll(Context ctx) {
        if (ctx == null) return;
        SharedPreferences prefs = ctx.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        prefs.edit().clear().apply();
    }
}
