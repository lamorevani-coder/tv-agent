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

    private static final String PREFS = "module_home";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_LAYOUT = "layout_json";

    private final Context ctx;

    public HomeModule(Context ctx) {
        this.ctx = ctx;
        registerDialogReceiver();
    }

    @Override public String id() { return "home"; }
    @Override public String version() { return "0.1.7"; }

    // Diagnostics (module prefs): which delivery paths actually reach
    // this module on the device — measured, not theorised.
    private static final String KEY_KEYS_SEEN = "diag_keys_seen";
    private static final String KEY_HOME_KEYS = "diag_home_keys";
    private static final String KEY_BOUNCES = "diag_bounces";
    private static final String KEY_LAST_KEY = "diag_last_key";
    private static final String KEY_DIALOG_HOME = "diag_dialog_home";
    private static final String KEY_DIALOG_REG = "diag_dialog_reg";

    /** The system path, not a race: when the user presses Home, the
     *  window manager broadcasts ACTION_CLOSE_SYSTEM_DIALOGS with
     *  reason "homekey" as part of the press handling itself — before
     *  the default home activity is started. A launcher that listens
     *  for it launches from inside the system's own sequence instead
     *  of chasing the system launcher afterwards. This is the
     *  mechanism a working third-party launcher (ATV Launcher Pro,
     *  live-proven on this TV) can use that needs no role, no default
     *  record and no ADB. Runtime-registered: manifest receivers do
     *  not receive this broadcast. Inert while the module is disabled:
     *  the receiver checks enabled() before acting, exactly like the
     *  key filter's diagnostics path. */
    private final BroadcastReceiver dialogReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent intent) {
            if (!Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(intent.getAction())) return;
            if (!"homekey".equals(intent.getStringExtra("reason"))) return;
            if (!enabled()) return;
            bump(KEY_DIALOG_HOME);
            launchHome(ctx);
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
        r.put("diag_keys_seen", dp.getInt(KEY_KEYS_SEEN, 0));
        r.put("diag_home_keys", dp.getInt(KEY_HOME_KEYS, 0));
        r.put("diag_bounces", dp.getInt(KEY_BOUNCES, 0));
        r.put("diag_last_key", dp.getString(KEY_LAST_KEY, ""));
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
                r.put("has_layout", layoutJson() != null);
                return r;
            }
            case "home.request_role": {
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
                prefs().edit().putBoolean(KEY_ENABLED, false).apply();
                return new JSONObject().put("enabled", false);
            }
            case "home.show": {
                if (!enabled()) throw new Exception("module_error: home_disabled");
                launchHome(ctx);
                return new JSONObject().put("shown", true);
            }
            case "home.set_layout": {
                JSONObject layout = args.optJSONObject("layout");
                if (layout == null) throw new Exception("module_error: missing_layout");
                prefs().edit().putString(KEY_LAYOUT, layout.toString()).apply();
                return new JSONObject().put("stored", true)
                        .put("bytes", layout.toString().length());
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
        // Diagnostics first: count every key the filter delivers, so a
        // silent path is distinguishable from a dead one.
        bump(KEY_KEYS_SEEN);
        prefs().edit().putString(KEY_LAST_KEY,
                event.getKeyCode() + "/" + event.getAction()).apply();
        if (!enabled()) return false;
        if (event.getKeyCode() == KeyEvent.KEYCODE_HOME
                && event.getAction() == KeyEvent.ACTION_DOWN
                && event.getRepeatCount() == 0) {
            bump(KEY_HOME_KEYS);
            launchHome(ctx);
            return true;
        }
        return false;
    }

    private Set<String> systemHomePackages;
    private long lastBounceMs = 0;

    /** The reliable path on Google TV (live lesson, 2026-12-19): the
     *  HOME key event itself never reached onKeyEvent on the TCL —
     *  the press landed on the Google TV launcher — while window-state
     *  events reach this service dependably (they drive the core's
     *  foreground tracking). So the module bounces: whenever a system
     *  home package (any MAIN/HOME handler that is not us) becomes
     *  foreground, our home screen takes the foreground instead. This
     *  is almost certainly what ATV Launcher's "redirect" does too.
     *  Debounced, and never triggered by our own package. */
    @Override public boolean onWindowForeground(String pkg) {
        if (!enabled() || pkg == null) return false;
        if (pkg.equals(ctx.getPackageName())) return false;
        if (!systemHomePackages().contains(pkg)) return false;
        // Self-calibration: once the key path has delivered even one
        // real Home press, it is the mechanism — the bounce stands
        // down and the visible switch disappears with it.
        if (prefs().getInt(KEY_HOME_KEYS, 0) > 0) return false;
        long now = System.currentTimeMillis();
        if (now - lastBounceMs < 1500) return false;
        lastBounceMs = now;
        bump(KEY_BOUNCES);
        launchHome(ctx);
        return true;
    }

    private Set<String> systemHomePackages() {
        if (systemHomePackages != null) return systemHomePackages;
        Set<String> out = new HashSet<>();
        try {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory(Intent.CATEGORY_HOME);
            List<ResolveInfo> rs = ctx.getPackageManager()
                    .queryIntentActivities(q, PackageManager.MATCH_ALL);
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
