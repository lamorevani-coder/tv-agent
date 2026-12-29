package org.tvagent.modules.home;

import android.app.KeyguardManager;
import android.app.role.RoleManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;
import org.tvagent.TvAccessibilityService;
import org.tvagent.modules.TvModule;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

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
    private final HomeRecovery recovery;
    private final SharedPreferences.OnSharedPreferenceChangeListener enabledListener =
            (p, key) -> {
                if (KEY_ENABLED.equals(key) && !enabled()) resetInput();
            };

    public HomeModule(Context ctx) {
        this.ctx = ctx;
        recovery = new HomeRecovery(this);
        prefs().registerOnSharedPreferenceChangeListener(enabledListener);
        registerDialogReceiver();
        observeDisplay();
        // BootReceiver starts the agent, but SCREEN_ON may have happened
        // before this process existed. Wait for a readable window locally.
        if (enabled()) recovery.powerOn("startup");
    }

    @Override public String id() { return "home"; }
    @Override public String version() { return org.tvagent.BuildConfig.VERSION_NAME; }

    @Override public void onAccessibilityConnected() {
        if (enabled()) recovery.powerOn("accessibility_connected");
    }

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
            if (!enabled()) return;
            String action = intent.getAction();
            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                resetInput();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                recovery.powerOn("screen_on");
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                recovery.powerOn("user_present");
            } else if (Intent.ACTION_DREAMING_STARTED.equals(action)) {
                recovery.dreamStarted();
            } else if (Intent.ACTION_DREAMING_STOPPED.equals(action)) {
                recovery.dreamStopped();
            } else if (Intent.ACTION_CLOSE_SYSTEM_DIALOGS.equals(action)
                    && "homekey".equals(intent.getStringExtra("reason"))) {
                bump(KEY_DIALOG_HOME);
                recovery.dialogHome();
            }
        }
    };
    private boolean dialogRegistered = false;

    private synchronized void registerDialogReceiver() {
        if (dialogRegistered) return;
        try {
            IntentFilter filter = new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
            filter.addAction(Intent.ACTION_DREAMING_STARTED);
            filter.addAction(Intent.ACTION_DREAMING_STOPPED);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                ctx.registerReceiver(dialogReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                ctx.registerReceiver(dialogReceiver, filter);
            }
            dialogRegistered = true;
            prefs().edit().putInt(KEY_DIALOG_REG, 1).apply();
        } catch (Exception e) {
            prefs().edit().putInt(KEY_DIALOG_REG, -1).apply();
        }
    }

    // The panel can wake without a change in Android's interactive state.
    // Only watch OFF/doze -> ON edges, never refresh-rate or HDR changes.
    private boolean panelAsleep;

    private void observeDisplay() {
        DisplayManager manager = ctx.getSystemService(DisplayManager.class);
        if (manager == null) return;
        try {
            Display panel = manager.getDisplay(Display.DEFAULT_DISPLAY);
            if (panel != null) displayState(panel.getState());
            manager.registerDisplayListener(new DisplayManager.DisplayListener() {
                @Override public void onDisplayChanged(int id) {
                    if (id != Display.DEFAULT_DISPLAY) return;
                    Display current = manager.getDisplay(id);
                    if (current != null) displayState(current.getState());
                }
                @Override public void onDisplayAdded(int id) { onDisplayChanged(id); }
                @Override public void onDisplayRemoved(int id) {
                    if (id == Display.DEFAULT_DISPLAY) displayState(Display.STATE_OFF);
                }
            }, new Handler(Looper.getMainLooper()));
        } catch (RuntimeException unavailable) {
            panelAsleep = false; // broadcasts still work
        }
    }

    void displayState(int state) {
        if (state == Display.STATE_UNKNOWN) return;
        boolean asleep = state != Display.STATE_ON && state != Display.STATE_VR;
        if (asleep == panelAsleep) return;
        panelAsleep = asleep;
        if (asleep) resetInput();
        else if (enabled()) recovery.powerOn("display_on");
    }

    private void bump(String key) {
        SharedPreferences p = prefs();
        p.edit().putInt(key, p.getInt(key, 0) + 1).apply();
    }

    /** The role, actual HOME resolver and focused window can disagree on TCL. */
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

    @Override public boolean enabled() { return prefs().getBoolean(KEY_ENABLED, false); }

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
                r.put("focused", HomeActivity.focused());
                recovery.describe(r);
                r.put("local_pins", prefs().contains("local_pins"));
                r.put("has_layout", layoutJson() != null);
                r.put("homekey_broadcast_supported", Build.VERSION.SDK_INT < Build.VERSION_CODES.S);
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
                resetInput();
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
            consumedHome = recovery.physicalHome();
            if (!consumedHome) return false;
            bump(KEY_HOME_KEYS);
        } else if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled()
                && !consumedHome && recovery.wakeRelease()) {
            bump(KEY_HOME_KEYS);
            return true;
        }
        boolean consumed = consumedHome;
        if (event.getAction() == KeyEvent.ACTION_UP) consumedHome = false;
        return consumed;
    }

    private boolean consumedHome;

    private void resetInput() {
        consumedHome = false;
        recovery.reset();
    }

    boolean canShow() {
        PowerManager power = ctx.getSystemService(PowerManager.class);
        KeyguardManager lock = ctx.getSystemService(KeyguardManager.class);
        return enabled() && !panelAsleep && power != null && power.isInteractive()
                && (lock == null || !lock.isKeyguardLocked());
    }

    boolean showNow() {
        if (!canShow()) return false;
        try {
            launchHome(ctx);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    private SystemHomes targets;
    private long cachedAt;

    // Only redirect system launchers. Never treat a third-party HOME
    // candidate as a factory surface or consume events when disabled.
    @Override public boolean onWindowForeground(String pkg) {
        if (!enabled() || pkg == null) return false;
        if (isSettings(pkg)) {
            // Drop old wake requests too, even if a dream-stop broadcast or
            // an accessibility read is still in flight. Physical Home stays live.
            recovery.settingsWindow();
            return false;
        }
        if (!isSystemHome(pkg)) {
            recovery.otherWindow(pkg.equals(ctx.getPackageName()), isTransientWindow(pkg));
            return false;
        }
        if (!recovery.systemHome()) return false;
        bump(KEY_BOUNCES);
        return true;
    }

    boolean isSystemHome(String pkg) {
        return pkg != null && targets().launchers.contains(pkg);
    }

    boolean isSettings(String pkg) {
        return pkg != null && targets().settings.contains(pkg);
    }

    boolean canInspectWindow() { return TvAccessibilityService.instance != null; }

    static boolean isTransientWindow(String pkg) {
        return "android".equals(pkg) || "com.android.systemui".equals(pkg);
    }

    // Read only the active root's package, never its text or subtree. Keep
    // accessibility IPC off the main/key thread, especially during wake.
    private final ExecutorService reader = Executors.newSingleThreadExecutor();
    void inspectWindow(Consumer<String> result) {
        reader.execute(() -> {
            TvAccessibilityService service = TvAccessibilityService.instance;
            String pkg = null;
            if (service != null) {
                try {
                    AccessibilityNodeInfo node = service.getRootInActiveWindow();
                    if (node != null) {
                        try {
                            CharSequence name = node.getPackageName();
                            if (name != null) pkg = name.toString();
                        } finally { node.recycle(); }
                    }
                } catch (RuntimeException unavailable) { /* service rebound */ }
            }
            result.accept(service == TvAccessibilityService.instance ? pkg : null);
        });
    }

    private SystemHomes targets() {
        long now = SystemClock.elapsedRealtime();
        // PackageManager can still be populating the HOME list at boot.
        if (targets == null || now - cachedAt >= (targets.launchers.isEmpty() ? 1000 : 60000)) {
            targets = new SystemHomes(ctx);
            cachedAt = now;
        }
        return targets;
    }

    @Override public JSONObject describe() throws Exception {
        JSONObject d = TvModule.super.describe();
        d.put("has_layout", layoutJson() != null);
        return d;
    }
}
