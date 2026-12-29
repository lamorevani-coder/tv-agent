package org.tvagent;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Self-update from the relay (PROTOCOL.md, "Self-update").
 *
 *  Flow: GET {http-base}/agent/update.json with the device token ->
 *  if the manifest's versionCode is newer, download the APK to the app
 *  cache, verify size + sha256, then offer it to the owner. Android's
 *  honest platform boundary: a normal app cannot install an APK
 *  silently — the owner confirms once in the system installer dialog
 *  with the remote. We do not try to bypass that (no root, no
 *  device-owner tricks).
 *
 *  The relay chooses WHEN an update is delivered: the agent checks on
 *  connect, then every ~6 hours, and immediately when the relay sends
 *  the update.check command. Progress is reported back to the relay as
 *  WS events: update_available / update_offered / update_failed /
 *  update_blocked (install permission missing — reported honestly
 *  instead of a false "offered") / update_notified.
 *
 *  Raising the installer (the 0.2.4 fix). Live diagnosis on a TCL,
 *  Android 11, confirmed three times: a background startActivity of
 *  the installer from the service is silently suppressed by the
 *  system, and 0.2.3's in-process "already offered" state meant the
 *  dialog never came back. The only raise that worked was from a
 *  fresh process with the agent UI on screen. So now:
 *   - the downloaded + verified update is stored as a PENDING update
 *     in SharedPreferences (Prefs) and survives process restarts;
 *     a check whose manifest matches the pending update does not
 *     download it again;
 *   - EVERY check with a pending update raises it again: if
 *     MainActivity is in the foreground the installer is shown at
 *     once; otherwise a high-importance notification
 *     (channel tvagent_updates) opens MainActivity, where a visible
 *     "Install update X.Y.Z" button calls offerInstallFromUi() —
 *     an Activity-context startActivity, which the system does not
 *     suppress;
 *   - once the installed build catches up with the pending version,
 *     the pending state is swept (Updater.sweepPending, also called
 *     from PackageReplacedReceiver). */
public class Updater {
    public interface Listener {
        void onEvent(String name, JSONObject data);
    }

    public static final String UPDATE_CHANNEL = "tvagent_updates";
    private static final int UPDATE_NOTIFICATION_ID = 2;
    private static final long MAX_APK_BYTES = 64L * 1024 * 1024;

    private final Context ctx;
    private final OkHttpClient client;
    private final Prefs prefs;
    private final Listener listener;
    private volatile boolean checking = false;

    public Updater(Context ctx, OkHttpClient client, Prefs prefs, Listener listener) {
        this.ctx = ctx;
        this.client = client.newBuilder().followRedirects(false).followSslRedirects(false).build();
        this.prefs = prefs;
        this.listener = listener;
        sweepPending(ctx);
    }

    /** Drop the stored pending update once the installed build has
     *  caught up with it (the replacement actually went through), and
     *  cancel a possibly still-showing update notification. */
    public static void sweepPending(Context ctx) {
        int pending = Prefs.pendingUpdateCode(ctx);
        if (pending > 0 && pending <= BuildConfig.VERSION_CODE) {
            Prefs.clearPendingUpdate(ctx);
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(UPDATE_NOTIFICATION_ID);
        }
    }

    /** ws(s)://host[:port]/ws -> http(s)://host[:port] */
    public static String httpBase(String relayUrl) {
        String u = relayUrl == null ? "" : relayUrl.trim();
        if (u.startsWith("wss://")) u = "https://" + u.substring(6);
        else if (u.startsWith("ws://")) u = "http://" + u.substring(5);
        int schemeEnd = u.indexOf("://");
        int slash = schemeEnd >= 0 ? u.indexOf('/', schemeEnd + 3) : -1;
        if (slash >= 0) u = u.substring(0, slash);
        return u;
    }

    /** Full check (manifest -> download -> verify -> raise).
     *  Blocking network work: call from a background thread only.
     *  Returns a result object also used as the update.check reply. */
    public JSONObject checkNow(String source) {
        JSONObject result = new JSONObject();
        try { result.put("installed_version_code", BuildConfig.VERSION_CODE); } catch (Exception ignored) {}
        if (prefs.token == null || prefs.token.trim().isEmpty()) {
            try { result.put("checked", false); result.put("reason", "not_paired"); } catch (Exception ignored) {}
            return result;
        }
        if (checking) {
            try { result.put("checked", false); result.put("reason", "check_in_progress"); } catch (Exception ignored) {}
            return result;
        }
        checking = true;
        try {
            String base = httpBase(prefs.relayUrl);
            JSONObject manifest;
            Request req = new Request.Builder().url(base + "/agent/update.json")
                    .header("X-Device-Token", prefs.token).build();
            try (Response resp = client.newCall(req).execute()) {
                if (resp.code() == 404) {
                    result.put("checked", true);
                    result.put("update_available", false);
                    result.put("reason", "no_update_published");
                    return result;
                }
                if (!resp.isSuccessful() || resp.body() == null) {
                    return fail(result, source, "manifest_http_" + resp.code(), 0);
                }
                manifest = new JSONObject(resp.body().string());
            }
            int remote = manifest.optInt("versionCode", 0);
            result.put("checked", true);
            result.put("remote_version_code", remote);
            if (remote <= BuildConfig.VERSION_CODE) {
                sweepPending(ctx);
                result.put("update_available", false);
                return result;
            }
            String remoteName = manifest.optString("versionName", "");
            String remoteSha = manifest.optString("sha256", "");
            JSONObject ev = new JSONObject();
            ev.put("from_version_code", BuildConfig.VERSION_CODE);
            ev.put("to_version_code", remote);
            ev.put("version_name", remoteName);
            ev.put("source", source);
            listener.onEvent("update_available", ev);

            File out = new File(ctx.getCacheDir(), UpdateProvider.APK_NAME);
            // Pending state survives process restarts: if this exact
            // build (same versionCode + sha256) is already downloaded
            // and verified, do not download it again — go straight to
            // raising it.
            boolean havePending = Prefs.pendingUpdateCode(ctx) == remote
                    && remoteSha.equalsIgnoreCase(Prefs.pendingUpdateSha(ctx))
                    && out.exists() && out.length() > 0;
            if (!havePending) {
                String apkUrl = manifest.optString("apk_url", "/agent/app.apk");
                if (!apkUrl.startsWith("http://") && !apkUrl.startsWith("https://")) {
                    if (!apkUrl.startsWith("/")) apkUrl = "/" + apkUrl;
                    apkUrl = base + apkUrl;
                } else {
                    // Never send X-Device-Token to a different origin than the configured relay.
                    Uri baseUri = Uri.parse(base);
                    Uri targetUri = Uri.parse(apkUrl);
                    String bs = baseUri.getScheme() == null ? "" : baseUri.getScheme();
                    String bh = baseUri.getHost() == null ? "" : baseUri.getHost();
                    int bp = baseUri.getPort();
                    String ts = targetUri.getScheme() == null ? "" : targetUri.getScheme();
                    String th = targetUri.getHost() == null ? "" : targetUri.getHost();
                    int tp = targetUri.getPort();
                    if (!bs.equalsIgnoreCase(ts) || !bh.equalsIgnoreCase(th) || bp != tp) {
                        return fail(result, source, "apk_url_origin_mismatch", remote);
                    }
                }
                long expectedSize = manifest.optLong("size", -1);
                if (expectedSize > MAX_APK_BYTES) {
                    return fail(result, source, "apk_too_large", remote);
                }
                File tmp = new File(ctx.getCacheDir(), UpdateProvider.APK_NAME + ".tmp");
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                long total = 0;
                Request dreq = new Request.Builder().url(apkUrl)
                        .header("X-Device-Token", prefs.token).build();
                try (Response resp = client.newCall(dreq).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) {
                        return fail(result, source, "download_http_" + resp.code(), remote);
                    }
                    try (InputStream in = resp.body().byteStream();
                         FileOutputStream fos = new FileOutputStream(tmp)) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            total += n;
                            if (total > MAX_APK_BYTES) {
                                tmp.delete();
                                return fail(result, source, "apk_too_large", remote);
                            }
                            fos.write(buf, 0, n);
                            md.update(buf, 0, n);
                        }
                        fos.flush();
                        fos.getFD().sync();
                    }
                }
                if (expectedSize >= 0 && total != expectedSize) {
                    tmp.delete();
                    return fail(result, source, "size_mismatch", remote);
                }
                String hex = toHex(md.digest());
                if (!hex.equalsIgnoreCase(remoteSha)) {
                    tmp.delete();
                    return fail(result, source, "sha256_mismatch", remote);
                }
                if (!tmp.renameTo(out)) {
                    tmp.delete();
                    return fail(result, source, "rename_failed", remote);
                }
                Prefs.savePendingUpdate(ctx, remote, remoteName, out.getAbsolutePath(), remoteSha);
            }
            // Honest gate: without the per-app "install unknown apps"
            // permission the installer intent silently dies on the TV —
            // the relay was told "offered" while the owner saw nothing
            // (live case, 2026-12-18). Check BEFORE raising and report
            // the block truthfully instead of a false success. The
            // pending update stays stored: once the owner grants the
            // permission, the UI button / next check can still use it.
            if (!ctx.getPackageManager().canRequestPackageInstalls()) {
                JSONObject blockedEv = new JSONObject();
                blockedEv.put("reason", "install_permission_missing");
                blockedEv.put("version_code", remote);
                blockedEv.put("version_name", remoteName);
                blockedEv.put("source", source);
                listener.onEvent("update_blocked", blockedEv);
                result.put("update_available", true);
                result.put("offered", false);
                result.put("blocked", "install_permission_missing");
                result.put("version_code", remote);
                return result;
            }
            boolean launched = raisePending(source);
            result.put("update_available", true);
            result.put("offered", launched);
            result.put("notified", !launched);
            result.put("version_code", remote);
            return result;
        } catch (Exception e) {
            return fail(result, source, "exception: " + e.getMessage(), 0);
        } finally {
            checking = false;
        }
    }

    /** Raise the pending update to the owner — called on EVERY check
     *  while a pending update exists; there is deliberately no
     *  "already offered" latch. If the agent UI is on screen, the
     *  installer is shown immediately (event update_offered);
     *  otherwise a high-importance notification is posted (event
     *  update_notified) that opens MainActivity with its install
     *  button. Returns true if the installer was shown now. */
    private boolean raisePending(String source) {
        int code = Prefs.pendingUpdateCode(ctx);
        String name = Prefs.pendingUpdateName(ctx);
        MainActivity live = MainActivity.liveInstance.get();
        if (MainActivity.inForeground && live != null && !live.isFinishing() && !live.isDestroyed()
                && launchInstaller(live)) {
            try {
                JSONObject ev = new JSONObject();
                ev.put("version_code", code);
                ev.put("version_name", name);
                ev.put("source", source);
                listener.onEvent("update_offered", ev);
            } catch (Exception ignored) {}
            return true;
        }
        postUpdateNotification(code, name);
        try {
            JSONObject ev = new JSONObject();
            ev.put("version_code", code);
            ev.put("version_name", name);
            ev.put("source", source);
            listener.onEvent("update_notified", ev);
        } catch (Exception ignored) {}
        return false;
    }

    /** Show the installer for the pending update from the UI: called
     *  by the MainActivity "Install update" button with the Activity
     *  as context — an Activity-context startActivity is the one
     *  raise path Android does not suppress. Reports update_offered
     *  with source "ui". */
    public boolean offerInstallFromUi(Activity activity) {
        int code = Prefs.pendingUpdateCode(ctx);
        if (code <= BuildConfig.VERSION_CODE) return false;
        if (!new File(ctx.getCacheDir(), UpdateProvider.APK_NAME).exists()) return false;
        if (!launchInstaller(activity)) return false;
        try {
            JSONObject ev = new JSONObject();
            ev.put("version_code", code);
            ev.put("version_name", Prefs.pendingUpdateName(ctx));
            ev.put("source", "ui");
            listener.onEvent("update_offered", ev);
        } catch (Exception ignored) {}
        return true;
    }

    /** Hand the verified APK in the app cache to the system package
     *  installer. The owner confirms with one remote click — that
     *  confirmation is the platform's rule, not something this app
     *  may or should bypass. */
    public static boolean launchInstaller(Context from) {
        try {
            // The install kills this process: snapshot the a11y health
            // NOW and arm the post-update watch, so the new build can
            // measure what the replacement did to the binding (0.2.25).
            int pending = Prefs.pendingUpdateCode(from);
            if (pending > BuildConfig.VERSION_CODE) A11yHealth.armWatch(from, pending);
            Uri uri = Uri.parse("content://" + UpdateProvider.AUTHORITY + "/" + UpdateProvider.APK_NAME);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            from.startActivity(i);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void postUpdateNotification(int code, String name) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(new NotificationChannel(UPDATE_CHANNEL,
                    "Обновления TV Agent", NotificationManager.IMPORTANCE_HIGH));
        }
        Intent open = new Intent(ctx, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(ctx, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, UPDATE_CHANNEL) : new Notification.Builder(ctx);
        b.setContentTitle("Доступно обновление TV Agent" + (name.isEmpty() ? "" : " " + name))
                .setContentText("Открыть TV Agent и установить обновление")
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentIntent(pi)
                .setAutoCancel(true);
        nm.notify(UPDATE_NOTIFICATION_ID, b.build());
    }

    private JSONObject fail(JSONObject result, String source, String reason, int remote) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("reason", reason);
            ev.put("source", source);
            if (remote > 0) ev.put("version_code", remote);
            listener.onEvent("update_failed", ev);
            result.put("checked", true);
            result.put("update_available", remote > BuildConfig.VERSION_CODE);
            result.put("offered", false);
            result.put("error", reason);
        } catch (Exception ignored) {}
        return result;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
