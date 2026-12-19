package org.tvagent;

import android.accessibilityservice.AccessibilityService;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;

import org.tvagent.modules.ModuleRegistry;

/** Accessibility service: global actions (home/back/lock), foreground-
 *  package tracking, and — since v0.2.6 — the window-content and gesture
 *  surface Navigator drives other apps with (ui.tree / nav.* / ui.type).
 *  Config (res/xml/accessibility_config.xml) grants window content and
 *  gestures; the service instance is the single access point. */
public class TvAccessibilityService extends AccessibilityService {
    public static volatile TvAccessibilityService instance;
    public static volatile String foregroundPackage = null;

    @Override public void onServiceConnected() {
        instance = this;
        // This service may be the first component up in a fresh process;
        // the module registry must not depend on AgentService's timing.
        ModuleRegistry.init(this);
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foregroundPackage = event.getPackageName().toString();
            ModuleRegistry.dispatchWindowForeground(foregroundPackage);
        }
    }
    /** Physical key events (config: canRequestFilterKeyEvents) are
     *  offered to the module registry — the core itself reacts to no
     *  key; a module (e.g. home) decides and may consume the event. */
    @Override protected boolean onKeyEvent(KeyEvent event) {
        if (ModuleRegistry.dispatchKeyEvent(event)) return true;
        return super.onKeyEvent(event);
    }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() { if (instance == this) instance = null; super.onDestroy(); }

    public boolean globalAction(int action) { return performGlobalAction(action); }
}
