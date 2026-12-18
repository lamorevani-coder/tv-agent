package org.tvagent;

import android.content.Context;
import android.content.SharedPreferences;

/** Relay settings, edited on the TV in MainActivity and kept in SharedPreferences. */
public final class Prefs {
    private static final String FILE = "tvagent";
    public final String relayUrl, deviceId, deviceName, token;

    private Prefs(String relayUrl, String deviceId, String deviceName, String token) {
        this.relayUrl = relayUrl; this.deviceId = deviceId;
        this.deviceName = deviceName; this.token = token;
    }

    public static Prefs load(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        return new Prefs(
            sp.getString("relay_url", BuildConfig.DEFAULT_RELAY_URL),
            sp.getString("device_id", BuildConfig.DEFAULT_DEVICE_ID),
            sp.getString("device_name", BuildConfig.DEFAULT_DEVICE_NAME),
            sp.getString("token", BuildConfig.DEFAULT_TOKEN));
    }

    public static void save(Context ctx, String relayUrl, String deviceId, String deviceName, String token) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("relay_url", relayUrl).putString("device_id", deviceId)
            .putString("device_name", deviceName).putString("token", token).apply();
    }

    // ---- pending self-update ----
    // A downloaded + sha256-verified update waiting for the owner's
    // install confirmation. Stored in SharedPreferences (not in process
    // memory) so it survives the agent process being killed/restarted:
    // 0.2.3 kept the "offered" state in a process field, and one
    // background installer raise suppressed by Android was lost forever.
    private static final String K_PENDING_CODE = "pending_update_code";
    private static final String K_PENDING_NAME = "pending_update_name";
    private static final String K_PENDING_APK  = "pending_update_apk";
    private static final String K_PENDING_SHA  = "pending_update_sha256";

    public static void savePendingUpdate(Context ctx, int code, String name, String apkPath, String sha256) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(K_PENDING_CODE, code)
            .putString(K_PENDING_NAME, name == null ? "" : name)
            .putString(K_PENDING_APK, apkPath == null ? "" : apkPath)
            .putString(K_PENDING_SHA, sha256 == null ? "" : sha256)
            .apply();
    }

    public static int pendingUpdateCode(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(K_PENDING_CODE, 0);
    }

    public static String pendingUpdateName(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_PENDING_NAME, "");
    }

    public static String pendingUpdateApk(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_PENDING_APK, "");
    }

    public static String pendingUpdateSha(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_PENDING_SHA, "");
    }

    public static void clearPendingUpdate(Context ctx) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .remove(K_PENDING_CODE).remove(K_PENDING_NAME)
            .remove(K_PENDING_APK).remove(K_PENDING_SHA)
            .apply();
    }
}
