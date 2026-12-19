package org.tvagent;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Accessibility health, measured as three separate facts instead of
 *  one flag (0.2.25, Astra's diagnosis, verified in code):
 *
 *   secure_enabled    — the owner granted the service in Settings
 *                       (Settings.Secure list). The pre-0.2.25 check
 *                       compared the long component name against
 *                       AccessibilityServiceInfo.getId(), which
 *                       Android returns in the SHORT flattened form
 *                       (org.tvagent/.TvAccessibilityService), so the
 *                       comparison failed and the flag silently meant
 *                       something else.
 *   service_connected — the system actually bound our service
 *                       (instance alive, with the bind timestamp).
 *   control_ok        — the bound service can read the active window,
 *                       i.e. control really works.
 *
 *  On this class of failure (TCL after a package replacement) the
 *  first fact stays true while the second dies: the toggle looks on,
 *  the binding is gone, and only the owner's re-toggle revives it.
 *  An app cannot re-bind itself — but it can measure exactly which
 *  fact broke, report it, and walk the owner to the one switch.
 *
 *  Watch: Updater.launchInstaller snapshots the pre-update health and
 *  arms the watch; after MY_PACKAGE_REPLACED the new build re-checks
 *  at +3/+10/+30/+60 s and stores a terminal recovery status that
 *  Capabilities reports to the relay. */
public final class A11yHealth {
    private A11yHealth() { }

    // ---------- the three facts ----------

    public static boolean secureEnabled(Context ctx) {
        String ours = TvAccessibilityService.class.getName();
        String pkg = ctx.getPackageName();
        try {
            String list = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (list != null) {
                for (String flat : list.split(":")) {
                    ComponentName cn = ComponentName.unflattenFromString(flat);
                    if (cn != null && pkg.equals(cn.getPackageName())
                            && ours.equals(cn.getClassName())) return true;
                }
            }
        } catch (Exception ignored) { }
        try {
            AccessibilityManager am = (AccessibilityManager)
                    ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (am != null) {
                for (AccessibilityServiceInfo info : am.getEnabledAccessibilityServiceList(
                        AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                    ComponentName cn = info.getId() != null
                            ? ComponentName.unflattenFromString(info.getId()) : null;
                    if (cn != null && pkg.equals(cn.getPackageName())
                            && ours.equals(cn.getClassName())) return true;
                }
            }
        } catch (Exception ignored) { }
        return false;
    }

    public static boolean serviceConnected() {
        return TvAccessibilityService.instance != null;
    }

    public static boolean controlOk() {
        TvAccessibilityService svc = TvAccessibilityService.instance;
        if (svc == null) return false;
        AccessibilityNodeInfo root = null;
        try {
            root = svc.getRootInActiveWindow();
            return root != null;
        } catch (Exception e) {
            return false;
        } finally {
            if (root != null) root.recycle();
        }
    }

    public static JSONObject snapshot(Context ctx) {
        JSONObject o = new JSONObject();
        try {
            o.put("secure_enabled", secureEnabled(ctx));
            o.put("service_connected", serviceConnected());
            o.put("control_ok", controlOk());
            o.put("connected_at", TvAccessibilityService.connectedAtMs);
            o.put("checked_at", System.currentTimeMillis());
        } catch (Exception ignored) { }
        return o;
    }

    // ---------- the post-update watch ----------

    private static final long[] CHECK_OFFSETS_MS = {3_000, 10_000, 30_000, 60_000};
    private static final AtomicBoolean WATCH_RUNNING = new AtomicBoolean(false);
    private static ScheduledExecutorService exec;

    /** Snapshot the current health as the pre-update baseline and arm
     *  the watch for the given pending version. Called on every
     *  installer raise; re-arming before the install only refreshes
     *  the baseline. */
    public static void armWatch(Context ctx, int forVersionCode) {
        try {
            Prefs.saveA11yWatch(ctx, snapshot(ctx).toString(), forVersionCode,
                    System.currentTimeMillis());
        } catch (Exception ignored) { }
    }

    /** Start the scheduled re-checks when the armed update has
     *  actually landed (installed build >= armed version) and the
     *  watch has not finished. Idempotent across the receiver and
     *  AgentService both calling it. */
    public static void maybeStartWatch(final Context ctx) {
        final Context app = ctx.getApplicationContext();
        if (Prefs.a11yWatchForCode(app) <= 0) return;
        if (BuildConfig.VERSION_CODE < Prefs.a11yWatchForCode(app)) return; // not landed yet
        if (Prefs.a11yWatchFinishedAt(app) > 0) return;
        if (!WATCH_RUNNING.compareAndSet(false, true)) return;
        final long armedAt = Prefs.a11yWatchArmedAt(app);
        if (exec == null) {
            exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "a11y-watch");
                t.setDaemon(true);
                return t;
            });
        }
        long now = System.currentTimeMillis();
        boolean anyScheduled = false;
        for (int i = 0; i < CHECK_OFFSETS_MS.length; i++) {
            final boolean last = i == CHECK_OFFSETS_MS.length - 1;
            long delay = armedAt + CHECK_OFFSETS_MS[i] - now;
            if (delay < 0 && !last) continue;
            if (delay < 0) delay = 0;
            anyScheduled = true;
            exec.schedule(() -> runCheck(app, last), delay, TimeUnit.MILLISECONDS);
        }
        if (!anyScheduled) runCheck(app, true);
    }

    private static void runCheck(Context app, boolean last) {
        try {
            JSONObject snap = snapshot(app);
            String status;
            if (snap.optBoolean("control_ok")) {
                status = "recovered";
            } else if (!last) {
                status = "pending";
            } else if (!snap.optBoolean("secure_enabled")) {
                status = "disabled";
            } else if (!snap.optBoolean("service_connected")) {
                status = "enabled_not_connected";
            } else {
                status = "connected_no_control";
            }
            boolean terminal = !"pending".equals(status);
            Prefs.recordA11yCheck(app, snap.toString(), status,
                    terminal ? System.currentTimeMillis() : 0);
            if (terminal) WATCH_RUNNING.set(false);
        } catch (Exception ignored) { }
    }

    /** The recovery report for Capabilities / MainActivity, or null
     *  when no watch was ever armed. */
    public static JSONObject recoveryReport(Context ctx) {
        if (Prefs.a11yWatchForCode(ctx) <= 0) return null;
        JSONObject o = new JSONObject();
        try {
            o.put("for_version_code", Prefs.a11yWatchForCode(ctx));
            o.put("armed_at", Prefs.a11yWatchArmedAt(ctx));
            o.put("status", Prefs.a11yWatchStatus(ctx));
            String pre = Prefs.a11yWatchPre(ctx);
            if (!pre.isEmpty()) o.put("pre_update", new JSONObject(pre));
            String last = Prefs.a11yWatchLast(ctx);
            if (!last.isEmpty()) o.put("last_check", new JSONObject(last));
            long fin = Prefs.a11yWatchFinishedAt(ctx);
            if (fin > 0) o.put("finished_at", fin);
        } catch (Exception ignored) { }
        return o;
    }
}
