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
 *  The installer only arms the baseline. The new build owns the 60 s
 *  observation window. A timeout is a historical observation, not a
 *  permanent verdict. Android alone binds the accessibility service. */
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
            return root != null && TvAccessibilityService.instance == svc;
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
            TvAccessibilityService bound = TvAccessibilityService.instance;
            boolean usable = bound != null && controlOk();
            boolean same = bound != null && bound == TvAccessibilityService.instance;
            o.put("service_connected", same);
            o.put("control_ok", same && usable);
            o.put("connected_at", TvAccessibilityService.connectedAtMs);
            o.put("checked_at", System.currentTimeMillis());
        } catch (Exception ignored) { }
        return o;
    }

    // ---------- the post-update watch ----------

    private static final long[] CHECK_OFFSETS_MS = {3_000, 10_000, 30_000, 60_000};
    private static final ScheduledExecutorService EXEC = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "a11y-watch");
        t.setDaemon(true);
        return t;
    });
    private static long scheduledStart;

    /** Called by the old build, before the owner confirms the installer. */
    public static void armWatch(Context ctx, int forVersionCode) {
        String pre = snapshot(ctx).toString();
        synchronized (A11yHealth.class) {
            scheduledStart = 0;
            Prefs.saveA11yWatch(ctx, pre, forVersionCode, System.currentTimeMillis());
        }
    }

    /** A sideload can replace us without going through the agent's installer. */
    static synchronized void packageReplaced(Context ctx) {
        if (Prefs.a11yWatchForCode(ctx) < BuildConfig.VERSION_CODE) {
            Prefs.saveA11yWatch(ctx, "", BuildConfig.VERSION_CODE, 0);
        }
        maybeStartWatch(ctx);
    }

    static synchronized long startIfNeeded(Context app, long now) {
        if (Prefs.a11yWatchForCode(app) != BuildConfig.VERSION_CODE
                || Prefs.a11yWatchFinishedAt(app) > 0) return 0;
        long start = Prefs.a11yWatchStartedAt(app);
        if (start == 0) {
            start = now;
            Prefs.startA11yWatch(app, start);
        }
        return start;
    }

    public static synchronized void maybeStartWatch(Context ctx) {
        Context app = ctx.getApplicationContext();
        long now = System.currentTimeMillis();
        long start = startIfNeeded(app, now);
        if (start == 0 || scheduledStart == start) return;
        scheduledStart = start;
        long elapsed = Math.max(0, now - start);
        for (int i = 0; i < CHECK_OFFSETS_MS.length; i++) {
            boolean last = i == CHECK_OFFSETS_MS.length - 1;
            long delay = CHECK_OFFSETS_MS[i] - elapsed;
            if (delay < 0 && !last) continue;
            EXEC.schedule(() -> {
                if (!current(app, start) || Prefs.a11yWatchFinishedAt(app) > 0) return;
                record(app, start, snapshot(app), last);
            }, Math.max(0, delay), TimeUnit.MILLISECONDS);
        }
    }

    private static boolean current(Context app, long start) {
        return start > 0 && Prefs.a11yWatchForCode(app) == BuildConfig.VERSION_CODE
                && Prefs.a11yWatchStartedAt(app) == start;
    }

    /** A late bind may come from Android or from a manual toggle. A callback
     * alone is insufficient: wait for a readable active window off the UI thread. */
    static void onBound(Context ctx) {
        Context app = ctx.getApplicationContext();
        A11yRepair.cancelNotice(app);
        maybeStartWatch(app);
        long start = Prefs.a11yWatchStartedAt(app);
        if (!current(app, start) || "recovered".equals(Prefs.a11yWatchStatus(app))) return;
        for (long delay : new long[]{0, 1000, 3000, 8000}) {
            EXEC.schedule(() -> {
                if (current(app, start) && !"recovered".equals(Prefs.a11yWatchStatus(app))) {
                    observe(app, snapshot(app));
                }
            }, delay, TimeUnit.MILLISECONDS);
        }
    }

    private static boolean usable(JSONObject snap) {
        return snap.optBoolean("service_connected") && snap.optBoolean("control_ok");
    }

    /** Reuse the live sample from device.state or the visible status screen.
     * A window can become readable long after both sets of timed checks. */
    static void observe(Context ctx, JSONObject snap) {
        if (usable(snap) && !"recovered".equals(Prefs.a11yWatchStatus(ctx))) {
            record(ctx, Prefs.a11yWatchStartedAt(ctx), snap, false);
        }
    }

    static synchronized void record(Context app, long start, JSONObject snap, boolean last) {
        if (!current(app, start) || "recovered".equals(Prefs.a11yWatchStatus(app))) return;
        boolean ok = usable(snap);
        if (!ok && Prefs.a11yWatchFinishedAt(app) > 0) return;
        String status;
        if (ok) status = "recovered";
        else if (!last) status = "pending";
        else if (!snap.optBoolean("secure_enabled")) status = "disabled";
        else if (!snap.optBoolean("service_connected")) status = "enabled_not_connected";
        else status = "connected_no_control";
        Prefs.recordA11yCheck(app, snap.toString(), status,
                ok || last ? System.currentTimeMillis() : 0);
        A11yRepair.sample(app,start,snap);
    }

    /** The recovery report for Capabilities / MainActivity, or null
     *  when no watch was ever armed. */
    public static synchronized JSONObject recoveryReport(Context ctx) {
        if (Prefs.a11yWatchForCode(ctx) <= 0) return null;
        JSONObject o = new JSONObject();
        try {
            o.put("for_version_code", Prefs.a11yWatchForCode(ctx));
            o.put("armed_at", Prefs.a11yWatchArmedAt(ctx));
            o.put("status", Prefs.a11yWatchStatus(ctx));
            long started = Prefs.a11yWatchStartedAt(ctx);
            if (started > 0) o.put("started_at", started);
            o.put("repair_settings_opened", A11yRepair.opened(ctx, started));
            o.put("auto_opened_for_code", Prefs.a11yAutoOpenedForCode(ctx));
            long timeout = Prefs.a11yWatchTimeoutAt(ctx);
            if (timeout > 0) {
                o.put("timeout_at", timeout);
                o.put("timeout_status", Prefs.a11yWatchTimeoutStatus(ctx));
            }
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
