package org.tvagent;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.UiModeManager;
import android.content.res.Configuration;
import android.os.Build;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.widget.Toast;

import org.json.JSONObject;
import java.lang.ref.WeakReference;
import java.util.function.BooleanSupplier;

/** Recovery is local, works without the relay or the service, and never writes
 * secure settings. Only an owner action opens the system settings panel. */
public final class A11yRepair {
    static final int NOTICE = 3;
    private static final String CHANNEL = "tvagent_accessibility";
    private static final int REQUEST = 5201, REPAIR_REQUEST = 5202;
    private static final long GRACE = 10_000, WINDOW = 600_000;
    private static final String FILE = "a11y_repair";
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static WeakReference<A11yRepair> panel = new WeakReference<>(null);
    private static long panelGeneration;
    private long settingsUntil;
    private static final class Trip {
        final String route;
        final long requestedAt = System.currentTimeMillis();
        volatile long windowEventAt, returnedAt;
        Trip(boolean root) { route = root ? "settings" : "accessibility"; }
    }
    private static volatile Trip lastTrip;
    private Trip trip;
    private final Activity host;
    private final BooleanSupplier available;
    private final Runnable check = this::offer;
    private AlertDialog prompt;
    private boolean resumed;
    private boolean returnPending;

    public A11yRepair(Activity host) { this(host, () -> true); }

    public A11yRepair(Activity host, BooleanSupplier available) {
        this.host = host;
        this.available = available;
    }

    // Require a known good previous bind. An unconfigured TV, a deliberate
    // opt-out and an old timeout must never start a repair flow.
    static long session(Context ctx, long now) {
        long start = Prefs.a11yWatchStartedAt(ctx);
        if (start <= 0 || now < start || now - start > WINDOW ||
                Prefs.a11yWatchForCode(ctx) != BuildConfig.VERSION_CODE ||
                A11yHealth.serviceConnected()) return 0;
        String status = Prefs.a11yWatchStatus(ctx);
        if (!"pending".equals(status) && !"enabled_not_connected".equals(status)) return 0;
        try {
            JSONObject before = new JSONObject(Prefs.a11yWatchPre(ctx));
            if (!before.optBoolean("secure_enabled") || !before.optBoolean("service_connected")) return 0;
        } catch (Exception unknown) { return 0; }
        return A11yHealth.secureEnabled(ctx) ? start : 0;
    }

    static void sample(Context ctx, long start, JSONObject health) {
        UI.post(() -> {
            if (start != Prefs.a11yWatchStartedAt(ctx)) return;
            if (health.optBoolean("service_connected") || !health.optBoolean("secure_enabled")
                    || A11yHealth.serviceConnected()) {
                cancelNotice(ctx);
                return;
            }
            long now = System.currentTimeMillis();
            if (now-start < GRACE || start != session(ctx, now) || claimed(ctx,start,"shown")
                    || claimed(ctx,start,"notified")) return;
            // Android may decline background activity launches. The notification
            // only brings up the local UI when the user explicitly selects it.
            try {
                NotificationManager nm = ctx.getSystemService(NotificationManager.class);
                if (nm == null || !nm.areNotificationsEnabled()) return;
                nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                        "Подключение TV Agent",NotificationManager.IMPORTANCE_HIGH));
                Intent intent = new Intent(ctx, MainActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                PendingIntent open = PendingIntent.getActivity(ctx,NOTICE,intent,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
                nm.notify(NOTICE,new Notification.Builder(ctx,CHANNEL)
                        .setSmallIcon(android.R.drawable.stat_notify_error)
                        .setContentTitle(ctx.getString(R.string.a11y_repair_title))
                        .setContentText(ctx.getString(R.string.a11y_repair_notice))
                        .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true)
                        .setTimeoutAfter(WINDOW - (now-start)).build());
                mark(ctx,start,"notified");
            } catch (RuntimeException unavailable) { /* foreground offer remains available */ }
        });
    }

    static void cancelNotice(Context ctx) {
        try {
            NotificationManager nm = ctx.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(NOTICE);
        } catch (RuntimeException ignored) { }
    }

    private static void mark(Context ctx, long start, String key) {
        ctx.getSharedPreferences(FILE,Context.MODE_PRIVATE).edit().putLong(key,start).apply();
    }

    private static boolean claimed(Context ctx, long start, String key) {
        return ctx.getSharedPreferences(FILE,Context.MODE_PRIVATE).getLong(key,0) == start;
    }

    public void resume() {
        resumed = true;
        focus(host.hasWindowFocus());
    }

    public void pause() {
        resumed = false;
        UI.removeCallbacks(check);
        if (prompt != null) prompt.dismiss();
    }

    public void focus(boolean focused) {
        UI.removeCallbacks(check);
        if (resumed && (focused || prompt != null)) UI.post(check);
    }

    private void offer() {
        if (!resumed || host.isFinishing() || host.isDestroyed()) return;
        if (prompt != null) {
            if (A11yHealth.serviceConnected()) prompt.dismiss();
            else UI.postDelayed(check,500);
            return;
        }
        if (!host.hasWindowFocus()) return;
        long now = System.currentTimeMillis();
        long start = session(host,now);
        if (start == 0 || claimed(host,start,"shown")) return;
        long delay = GRACE - (now-start);
        if (delay > 0) { UI.postDelayed(check,delay); return; }
        if (!available.getAsBoolean()) { UI.postDelayed(check,1000); return; }
        prompt = new AlertDialog.Builder(host,android.R.style.Theme_Material_Dialog_Alert)
                .setTitle(R.string.a11y_repair_title).setMessage(R.string.a11y_repair_help)
                .setNegativeButton("Позже",null)
                .setPositiveButton(R.string.a11y_settings,(dialog,which) -> {
                    if (!A11yHealth.serviceConnected()) openSettings();
                }).create();
        prompt.setOnDismissListener(d -> { prompt = null; UI.removeCallbacks(check); });
        prompt.show();
        prompt.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
        mark(host,start,"shown");
        cancelNotice(host);
        UI.removeCallbacks(check);
        UI.postDelayed(check,500);
    }

    // On Android 11 TV the accessibility shortcut can silently finish.
    // Use the same entry point as the working Settings tile, even when
    // Accessibility itself is disconnected. No service is toggled by the app.
    static boolean useTvSettings(Context ctx) {
        UiModeManager mode = ctx.getSystemService(UiModeManager.class);
        return Build.VERSION.SDK_INT == Build.VERSION_CODES.R
                && "G05".equalsIgnoreCase(Build.DEVICE) && mode != null
                && mode.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    private boolean launch(boolean root, int request) {
        String action = root ? Settings.ACTION_SETTINGS : Settings.ACTION_ACCESSIBILITY_SETTINGS;
        try {
            host.startActivityForResult(new Intent(action), request);
            return true;
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            return false;
        }
    }

    public void openSettings() {
        long start = session(host,System.currentTimeMillis());
        int request = start == 0 ? REQUEST : REPAIR_REQUEST;
        try {
            boolean root = useTvSettings(host);
            if (!launch(root, request)) {
                root = !root;
                if (!launch(root, request)) {
                    Toast.makeText(host, R.string.a11y_fallback, Toast.LENGTH_LONG).show();
                    return;
                }
            }
            lastTrip = trip = new Trip(root);
            settingsUntil = SystemClock.elapsedRealtime() + WINDOW;
            panel = new WeakReference<>(this);
            panelGeneration++;
            if (root) Toast.makeText(host, R.string.a11y_route, Toast.LENGTH_LONG).show();
            if (start != 0) {
                mark(host,start,"shown");
                mark(host,start,"settings");
                cancelNotice(host);
            }
        } catch (RuntimeException unavailable) {
            Toast.makeText(host, R.string.a11y_fallback, Toast.LENGTH_LONG).show();
        }
    }

    /** A caller can be destroyed without receiving a result. Its old settings
     * intent must not block Home in the next activity. */
    public static boolean settingsPending() {
        A11yRepair owner = panel.get();
        return owner != null && !owner.host.isDestroyed() && !owner.host.isFinishing()
                && SystemClock.elapsedRealtime() < owner.settingsUntil;
    }

    // A window event is separate from the intent and from a successful bind.
    // Do not collect window titles, node text, or activity outside a trip.
    static void settingsEvent(String pkg) {
        A11yRepair owner = panel.get();
        if (owner == null || owner.trip.windowEventAt != 0 || !settingsPending()) return;
        if ("com.android.tv.settings".equals(pkg) || "com.android.settings".equals(pkg)
                || "com.tcl.settings".equals(pkg)) owner.trip.windowEventAt = System.currentTimeMillis();
    }

    static JSONObject tripReport() throws org.json.JSONException {
        Trip trip = lastTrip;
        if (trip == null) return null;
        JSONObject report = new JSONObject().put("route", trip.route)
                .put("requested_at", trip.requestedAt);
        if (trip.windowEventAt > 0) report.put("settings_event_at", trip.windowEventAt);
        if (trip.returnedAt > 0) report.put("returned_at", trip.returnedAt);
        return report;
    }

    public static long settingsGeneration() { return panelGeneration; }

    public void result(int requestCode) {
        if (requestCode != REQUEST && requestCode != REPAIR_REQUEST) return;
        if (panel.get() == this) {
            trip.returnedAt = System.currentTimeMillis();
            panel.clear();
            panelGeneration++;
        }
        // Settings returns no reliable result code. This is only a navigation
        // signal. A11yHealth reports the actual service state separately.
        returnPending = requestCode == REPAIR_REQUEST;
    }

    public boolean takeReturn() {
        if (!resumed || !host.hasWindowFocus() || !returnPending) return false;
        returnPending = false;
        return true;
    }

    static boolean opened(Context ctx, long start) {
        return start > 0 && claimed(ctx,start,"settings");
    }
}
