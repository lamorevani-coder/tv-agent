package org.tvagent.modules;

import android.view.KeyEvent;

import org.json.JSONObject;

/** A TV Agent module. Modules are the ONLY way the agent grows: the core
 *  (relay client, accessibility service, command router) stays frozen and
 *  generic, and every product surface — player, home screen, future
 *  modules — lives behind this contract.
 *
 *  A module owns:
 *   - one action namespace: its actions are "<id>.*" (e.g. home.show);
 *   - its own persisted state (own SharedPreferences / files — the core
 *     never reads or writes module state);
 *   - optionally, physical key events (onKeyEvent), delivered by the
 *     core accessibility service, first consumer wins.
 *
 *  A module receives DATA from the server (layout / config JSON), never
 *  code. The owner may refuse or disable any module at any time; a
 *  disabled module must be inert: no actions, no key interception. */
public interface TvModule {

    /** Module id, also its action namespace prefix ("home" -> home.*). */
    String id();

    /** Module version, reported in device.state next to the agent's. */
    String version();

    /** A local selection. Availability from the relay never implies consent. */
    boolean enabled();

    /** Handle one action in this module's namespace. Returns the result
     *  object for the reply; throw Exception with a "module_error: ..."
     *  message for an honest error. Returning null means "not mine". */
    JSONObject handle(String action, JSONObject args) throws Exception;

    /** Physical key event from the accessibility service. Return true to
     *  consume it. Default: ignore everything. */
    default boolean onKeyEvent(KeyEvent event) { return false; }

    /** Android has (re)bound the service. A readable window may follow later. */
    default void onAccessibilityConnected() { }

    /** A different package just became the foreground window
     *  (TYPE_WINDOW_STATE_CHANGED, tracked by the core service).
     *  Modules that guard a surface — e.g. home watching for the
     *  system launcher — react here. Return value is informational. */
    default boolean onWindowForeground(String packageName) { return false; }

    /** One-line status for device.state / diagnostics. */
    default JSONObject describe() throws Exception {
        JSONObject d = new JSONObject();
        d.put("id", id());
        d.put("version", version());
        d.put("enabled", enabled());
        return d;
    }
}
