package org.tvagent.modules;

import android.content.Context;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.modules.home.HomeModule;

import java.util.ArrayList;
import java.util.List;

/** The module loader: the core's single door to every module.
 *
 *  Registration is explicit and static on purpose — the set of modules
 *  in a build is part of the build, auditable in one place. Adding a
 *  module = one line here plus its own package; the core never changes.
 *
 *  Dispatch order: modules are asked in registration order; the first
 *  one whose namespace matches the action (or that consumes a key
 *  event) wins. */
public final class ModuleRegistry {

    private static final List<TvModule> MODULES = new ArrayList<>();
    private static boolean initialised = false;
    private static Context appContext = null;

    private ModuleRegistry() { }

    public static synchronized void init(Context ctx) {
        if (ctx != null) appContext = ctx.getApplicationContext();
        if (initialised) return;
        initialised = true;
        MODULES.add(new HomeModule(appContext));
        // Future modules register here, one line each.
    }

    /** Dispatch paths (key events, window events) can fire in a fresh
     *  process where only the accessibility service has bound and
     *  AgentService.onCreate has not run yet — the registry must be
     *  able to initialise itself from any entry point, or those events
     *  are silently dropped (live bug, 2026-12-19: bounce stopped
     *  firing after a process restart for exactly this reason). */
    private static synchronized void ensureInit() {
        if (!initialised && appContext != null) init(appContext);
    }

    /** Route a command to its module. Returns the module's result, or
     *  null when no module owns this action (caller answers
     *  unknown_action). */
    public static JSONObject handle(Context ctx, String action, JSONObject args) throws Exception {
        init(ctx);
        for (TvModule m : MODULES) {
            if (action.startsWith(m.id() + ".")) {
                return m.handle(action, args);
            }
        }
        return null;
    }

    /** Offer a physical key event to every module. */
    public static boolean dispatchKeyEvent(KeyEvent event) {
        ensureInit();
        for (TvModule m : MODULES) {
            try {
                if (m.onKeyEvent(event)) return true;
            } catch (Exception ignored) { }
        }
        return false;
    }

    /** A service can bind long after process creation and screen-on. */
    public static void dispatchAccessibilityConnected() {
        ensureInit();
        for (TvModule m : MODULES) {
            try { m.onAccessibilityConnected(); } catch (Exception ignored) { }
        }
    }

    /** Notify modules that a package became the foreground window. */
    public static void dispatchWindowForeground(String packageName) {
        ensureInit();
        for (TvModule m : MODULES) {
            try { m.onWindowForeground(packageName); } catch (Exception ignored) { }
        }
    }

    /** Module inventory for device.state: [{id, version, ...status}]. */
    public static JSONArray describe() {
        JSONArray out = new JSONArray();
        for (TvModule m : MODULES) {
            try { out.put(m.describe()); } catch (Exception ignored) { }
        }
        return out;
    }
}
