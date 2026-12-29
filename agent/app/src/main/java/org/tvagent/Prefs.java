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

    // ---- capsule key pair + replay window (0.3.5) ----
    // Dedicated X25519 pair for encrypted capsules (CapsuleKeys).
    // The private key lives only here, in the app's private
    // SharedPreferences; it is never sent anywhere. Recent nonces are
    // the anti-replay window, stored as a JSON array string.
    private static final String K_CAPSULE_PRIV   = "capsule_priv_key";
    private static final String K_CAPSULE_PUB    = "capsule_pub_key";
    private static final String K_CAPSULE_NONCES = "capsule_recent_nonces";

    public static void saveCapsuleKey(Context ctx, String privB64, String pubB64) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_CAPSULE_PRIV, privB64 == null ? "" : privB64)
            .putString(K_CAPSULE_PUB, pubB64 == null ? "" : pubB64)
            .apply();
    }

    public static String capsulePrivKey(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_CAPSULE_PRIV, "");
    }

    public static String capsulePubKey(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_CAPSULE_PUB, "");
    }

    public static java.util.List<String> capsuleRecentNonces(Context ctx) {
        java.util.List<String> out = new java.util.ArrayList<>();
        String raw = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
                .getString(K_CAPSULE_NONCES, "");
        if (raw == null || raw.isEmpty()) return out;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i));
        } catch (Exception ignored) { /* a corrupt window restarts empty */ }
        return out;
    }

    public static void saveCapsuleRecentNonces(Context ctx, java.util.List<String> nonces) {
        org.json.JSONArray arr = new org.json.JSONArray();
        if (nonces != null) for (String n : nonces) arr.put(n);
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_CAPSULE_NONCES, arr.toString()).apply();
    }

    // ---- accessibility post-update watch (0.2.25) ----
    // Baseline health snapshot taken when the installer is raised,
    // plus the watch's progress, so the NEW build can measure and
    // report how accessibility survived its own replacement.
    private static final String K_A11Y_PRE      = "a11y_watch_pre";
    private static final String K_A11Y_FOR      = "a11y_watch_for_code";
    private static final String K_A11Y_ARMED    = "a11y_watch_armed_at";
    private static final String K_A11Y_STARTED  = "a11y_watch_started_at";
    private static final String K_A11Y_TIMEOUT  = "a11y_watch_timeout_status";
    private static final String K_A11Y_TIMEOUT_AT = "a11y_watch_timeout_at";
    private static final String K_A11Y_LAST     = "a11y_watch_last";
    private static final String K_A11Y_STATUS   = "a11y_watch_status";
    private static final String K_A11Y_FINISHED = "a11y_watch_finished_at";
    private static final String K_A11Y_AUTO     = "a11y_auto_opened_for_code";

    public static void saveA11yWatch(Context ctx, String preJson, int forCode, long armedAt) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_A11Y_PRE, preJson == null ? "" : preJson)
            .putInt(K_A11Y_FOR, forCode)
            .putLong(K_A11Y_ARMED, armedAt)
            .remove(K_A11Y_STARTED)
            .remove(K_A11Y_TIMEOUT)
            .remove(K_A11Y_TIMEOUT_AT)
            .putString(K_A11Y_LAST, "")
            .putString(K_A11Y_STATUS, "armed")
            .putLong(K_A11Y_FINISHED, 0)
            .apply();
    }

    public static void recordA11yCheck(Context ctx, String lastJson, String status, long finishedAt) {
        SharedPreferences sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE);
        SharedPreferences.Editor edit = sp.edit()
            .putString(K_A11Y_LAST, lastJson == null ? "" : lastJson)
            .putString(K_A11Y_STATUS, status == null ? "" : status)
            .putLong(K_A11Y_FINISHED, finishedAt);
        if (finishedAt > 0 && !"recovered".equals(status) && !sp.contains(K_A11Y_TIMEOUT_AT)) {
            edit.putString(K_A11Y_TIMEOUT, status).putLong(K_A11Y_TIMEOUT_AT, finishedAt);
        }
        edit.apply();
    }

    static void startA11yWatch(Context ctx, long startedAt) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putLong(K_A11Y_STARTED, startedAt).putString(K_A11Y_STATUS, "pending").apply();
    }

    static long a11yWatchStartedAt(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getLong(K_A11Y_STARTED, 0);
    }

    static String a11yWatchTimeoutStatus(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_A11Y_TIMEOUT, "");
    }

    static long a11yWatchTimeoutAt(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getLong(K_A11Y_TIMEOUT_AT, 0);
    }

    public static String a11yWatchPre(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_A11Y_PRE, "");
    }

    public static int a11yWatchForCode(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(K_A11Y_FOR, 0);
    }

    public static long a11yWatchArmedAt(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getLong(K_A11Y_ARMED, 0);
    }

    public static String a11yWatchLast(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_A11Y_LAST, "");
    }

    public static String a11yWatchStatus(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(K_A11Y_STATUS, "");
    }

    public static long a11yWatchFinishedAt(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getLong(K_A11Y_FINISHED, 0);
    }

    // ---- settings auto-open (0.3.6): once per build, see A11yAutoOpen ----

    public static int a11yAutoOpenedForCode(Context ctx) {
        return ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).getInt(K_A11Y_AUTO, 0);
    }

    public static void markA11yAutoOpened(Context ctx, int forCode) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putInt(K_A11Y_AUTO, forCode).apply();
    }
}
