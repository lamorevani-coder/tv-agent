package org.tvagent.modules;

import android.content.Context;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.modules.home.HomeModule;
import org.tvagent.modules.media.MediaModule;
import org.tvagent.modules.seasonvar.SeasonvarModule;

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
        MODULES.add(new MediaModule(appContext));
        MODULES.add(new SeasonvarModule(appContext));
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

    /** Owner switches are local. A command may query the state but cannot opt the TV in. */
    public static JSONObject remote(Context ctx, String action, JSONObject args) throws Exception {
        init(ctx);
        for (TvModule m : MODULES) {
            if (action.equals(m.id() + ".enable") || action.equals(m.id() + ".disable"))
                throw new Exception("module_error: owner_choice_required");
            if (action.startsWith(m.id() + ".") && !m.enabled() && !action.equals(m.id() + ".status"))
                throw new Exception("module_error: " + m.id() + "_disabled");
        }
        return handle(ctx, action, args);
    }

    static List<TvModule> local(Context ctx) {
        init(ctx);
        return new ArrayList<>(MODULES);
    }

    public static JSONArray engines() {
        return new JSONArray().put("home").put("media").put("shelf").put("seasonvar");
    }

    public static JSONArray active(Context ctx) {
        JSONArray out = new JSONArray();
        for (TvModule m : local(ctx)) {
            if (!m.enabled()) continue;
            out.put(m.id());
            if ("home".equals(m.id())) {
                for (JSONObject e : ModuleCatalog.selectedShelves(ctx)) out.put(e.optString("id"));
            }
        }
        return out;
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
        boolean home = false;
        for (TvModule m : MODULES) {
            if ("home".equals(m.id())) home = m.enabled();
            try {
                ModuleCatalog.Entry item = ModuleCatalog.installed(appContext, m.id());
                out.put(m.describe().put("revision", item == null ? 0 : item.revision));
            } catch (Exception ignored) { }
        }
        if (appContext != null) {
            for (ModuleCatalog.Entry e : ModuleCatalog.installedShelves(appContext).values()) {
                boolean selected = ModuleCatalog.selected(appContext, e.id);
                try {
                    out.put(new JSONObject().put("id", e.id).put("revision", e.revision)
                            .put("selected", selected).put("enabled", selected && home));
                } catch (Exception ignored) { }
            }
        }
        return out;
    }
}
