package org.tvagent.modules.home;

import android.app.role.RoleManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.view.KeyEvent;

import org.json.JSONObject;
import org.tvagent.modules.TvModule;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Module "home" — EnterCord Home, the agent's own launcher surface.
 *
 *  Module #2 of the TV Agent (the built-in player is #1). It owns:
 *   - HomeActivity, a MAIN/HOME activity: the screen itself;
 *   - physical Home-key interception through the core accessibility
 *     service (proven on the TCL 85C735 / Google TV: an accessibility
 *     service CAN take the physical Home press; the system's default
 *     home role and the factory firmware stay untouched);
 *   - its own state: an "enabled" flag and the current layout JSON.
 *
 *  The layout is server DATA (title, hint, continue-watching items),
 *  pushed with home.set_layout and rendered by HomeActivity; without a
 *  pushed layout the activity falls back to a built-in default. The
 *  module ships DISABLED: the owner (or the server, on the owner's
 *  word) turns it on with home.enable. Disabled = fully inert: the
 *  Home key is never intercepted and home.show is refused. */
public class HomeModule implements TvModule {

    static final String PREFS = "module_home";
    static final String KEY_ENABLED = "enabled";
    static final String KEY_LAYOUT = "layout_json";

    private final Context ctx;

    public HomeModule(Context ctx) {
        this.ctx = ctx;
        registerDialogReceiver();
    }

    @Override public String id() { return "home"; }
    @Override public String version() { return "0.2.1"; }

    // Diagnostics (module prefs): which delivery paths actually reach
    // this module on the device — measured, not theorised.
    private static final String KEY_HOME_KEYS = "diag_home_keys";
    private static final String KEY_BOUNCES = "diag_bounces";
    private final java.util.concurrent.atomic.AtomicInteger seen = new java.util.concurrent.atomic.AtomicInteger();
    private static final String KEY_DIALOG_HOME = "diag_dialog_home";
    private static final String KEY_DIALOG_REG = "diag_dialog_reg";

    // Some firmware sends reason=homekey without delivering a key event.
    // This is a best-effort signal, not proof of a physical button press.
    private final BroadcastReceiver dialogReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (!Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(intent.getAction())) return;
            if (!"homekey".equals(intent.getStringExtra("reason"))) return;
            if (!enabled()) return;
            bump(KEY_DIALOG_HOME);
            redirect();
        }
    };
    private boolean dialogRegistered = false;

    private synchronized void registerDialogReceiver() {
        if (dialogRegistered) return;
        try {
            ctx.registerReceiver(dialogReceiver,
                    new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
            dialogRegistered = true;
            prefs().edit().putInt(KEY_DIALOG_REG, 1).apply();
        } catch (Exception e) {
            prefs().edit().putInt(KEY_DIALOG_REG, -1).apply();
        }
    }

    private void bump(String key) {
        SharedPreferences p = prefs();
        p.edit().putInt(key, p.getInt(key, 0) + 1).apply();
    }

    /** ROLE_HOME state (Android 10+): the clean takeover — if the
     *  system lets the owner grant this app the home role, the Home
     *  press resolves straight to HomeActivity with no intermediate
     *  system-launcher frame at all. Whether Google TV builds offer
     *  the role to a third-party app is a device fact, not a given:
     *  home.request_role exists to ask the device, live. */
    private JSONObject roleState() throws Exception {
        JSONObject r = new JSONObject();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            r.put("role_home_supported", false);
            return r;
        }
        SharedPreferences dp = prefs();
        r.put("diag_keys_seen", seen.get());
        r.put("diag_home_keys", dp.getInt(KEY_HOME_KEYS, 0));
        r.put("diag_bounces", dp.getInt(KEY_BOUNCES, 0));
        r.put("diag_last_key", "");
        r.put("diag_dialog_home", dp.getInt(KEY_DIALOG_HOME, 0));
        r.put("diag_dialog_reg", dp.getInt(KEY_DIALOG_REG, 0));
        RoleManager rm = (RoleManager) ctx.getSystemService(Context.ROLE_SERVICE);
        r.put("role_home_supported", true);
        r.put("role_home_available", rm != null && rm.isRoleAvailable(RoleManager.ROLE_HOME));
        r.put("role_home_held", rm != null && rm.isRoleHeld(RoleManager.ROLE_HOME));
        SharedPreferences p = prefs();
        if (p.contains(RoleRequestActivity.KEY_LAST_RESULT)) {
            r.put("role_last_result", p.getInt(RoleRequestActivity.KEY_LAST_RESULT, 0));
            r.put("role_last_result_at", p.getLong(RoleRequestActivity.KEY_LAST_RESULT_AT, 0));
        }
        return r;
    }

    private SharedPreferences prefs() {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean enabled() { return prefs().getBoolean(KEY_ENABLED, false); }

    /** The stored layout JSON, or null when the server never pushed one. */
    public String layoutJson() { return prefs().getString(KEY_LAYOUT, null); }

    static void launchHome(Context ctx) {
        Intent i = new Intent(ctx, HomeActivity.class);
        // No transition animation: when this launch replaces the system
        // launcher's frame, the switch must read as a cut, not a fade.
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION);
        ctx.startActivity(i);
    }

    @Override public JSONObject handle(String action, JSONObject args) throws Exception {
        switch (action) {
            case "home.status": {
                JSONObject r = roleState();
                r.put("enabled", enabled());
                r.put("foreground", HomeActivity.visible());
                r.put("local_pins", prefs().contains("local_pins"));
                r.put("has_layout", layoutJson() != null);
                return r;
            }
            case "home.request_role": {
                if (!enabled()) throw new Exception("module_error: home_disabled");
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q)
                    throw new Exception("module_error: role_unsupported_android");
                RoleManager rm = (RoleManager) ctx.getSystemService(Context.ROLE_SERVICE);
                if (rm == null || !rm.isRoleAvailable(RoleManager.ROLE_HOME))
                    throw new Exception("module_error: role_home_unavailable_on_device");
                if (rm.isRoleHeld(RoleManager.ROLE_HOME))
                    return new JSONObject().put("held", true).put("requested", false);
                // The dialog only survives when raised by an activity
                // via startActivityForResult — the module's trampoline
                // activity does that and records the outcome.
                Intent ti = new Intent(ctx, RoleRequestActivity.class);
                ti.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(ti);
                return new JSONObject().put("held", false).put("requested", true);
            }
            case "home.enable": {
                prefs().edit().putBoolean(KEY_ENABLED, true).apply();
                return new JSONObject().put("enabled", true);
            }
            case "home.disable": {
                consumedHome = false;
                lastRedirect = -1;
                prefs().edit().putBoolean(KEY_ENABLED, false).apply();
                return new JSONObject().put("enabled", false);
            }
            case "home.move": {
                if (!enabled()) throw new Exception("module_error: home_disabled");
                return HomeActivity.move(args.optString("direction", ""));
            }
            case "home.show": {
                if (!enabled()) throw new Exception("module_error: home_disabled");
                launchHome(ctx);
                return new JSONObject().put("shown", true);
            }
            case "home.set_layout": {
                JSONObject layout = args.optJSONObject("layout");
                if (layout == null) throw new Exception("module_error: missing_layout");
                int bytes = HomeLayout.validate(layout);
                prefs().edit().putString(KEY_LAYOUT, layout.toString()).apply();
                return new JSONObject().put("stored", true)
                        .put("bytes", bytes);
            }
            case "home.get_layout": {
                String s = layoutJson();
                JSONObject r = new JSONObject();
                r.put("has_layout", s != null);
                if (s != null) r.put("layout", new JSONObject(s));
                return r;
            }
            default:
                throw new Exception("module_error: unknown_home_action");
        }
    }

    /** Physical Home press -> our home screen. Consumed only when the
     *  module is enabled; the core's synthetic key.home (a global
     *  action) never reaches this path, exactly as measured live with
     *  ATV Launcher's redirect on 2026-12-19. */
    @Override public boolean onKeyEvent(KeyEvent event) {
        if (!enabled()) { consumedHome = false; return false; }
        seen.incrementAndGet();
        if (event.getKeyCode() != KeyEvent.KEYCODE_HOME) return false;
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            if (!redirect()) return false;
            bump(KEY_HOME_KEYS);
            consumedHome = true;
        }
        boolean consumed = consumedHome;
        if (event.getAction() == KeyEvent.ACTION_UP) consumedHome = false;
        return consumed;
    }

    private boolean consumedHome;
    private static final long COALESCE_MS = 450;
    private long lastRedirect = -1;
    // A single press can arrive through the key filter, a system broadcast
    // and a foreground change. Suppress only near-simultaneous duplicates.
    private boolean redirect() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (lastRedirect >= 0 && now - lastRedirect < COALESCE_MS) return true;
        try {
            launchHome(ctx);
            lastRedirect = now;
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private Set<String> systemHomePackages;
    private long cachedAt;

    // Only redirect system launchers. Never treat a third-party HOME
    // candidate as a factory surface or consume events when disabled.
    @Override public boolean onWindowForeground(String pkg) {
        if (!enabled() || pkg == null) return false;
        if (pkg.equals(ctx.getPackageName())) return false;
        if (!systemHomePackages().contains(pkg)) return false;
        if (lastRedirect >= 0 && android.os.SystemClock.elapsedRealtime() - lastRedirect < COALESCE_MS) return false;
        if (!redirect()) return false;
        bump(KEY_BOUNCES);
        return true;
    }

    private Set<String> systemHomePackages() {
        long now = android.os.SystemClock.elapsedRealtime();
        if (systemHomePackages != null && now - cachedAt < 60000) return systemHomePackages;
        cachedAt = now;
        Set<String> out = new HashSet<>();
        try {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> rs = ctx.getPackageManager()
                    .queryIntentActivities(q, PackageManager.MATCH_SYSTEM_ONLY);
            for (ResolveInfo ri : rs) {
                if (ri.activityInfo != null) out.add(ri.activityInfo.packageName);
            }
        } catch (Exception ignored) { }
        out.remove(ctx.getPackageName());
        systemHomePackages = out;
        return out;
    }

    @Override public JSONObject describe() throws Exception {
        JSONObject d = TvModule.super.describe();
        d.put("enabled", enabled());
        d.put("has_layout", layoutJson() != null);
        return d;
    }
}
