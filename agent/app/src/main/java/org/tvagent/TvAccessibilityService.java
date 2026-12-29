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
    /** Wall-clock moment the system last bound this service (0 =
     *  never in this process). A11yHealth reports it so the relay can
     *  tell "enabled in Settings" apart from "actually bound". */
    public static volatile long connectedAtMs = 0;

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        connectedAtMs = System.currentTimeMillis();
        instance = this;
        // This service may be the first component up in a fresh process;
        // the module registry must not depend on AgentService's timing.
        ModuleRegistry.init(this);
        A11yHealth.onBound(this);
        ModuleRegistry.dispatchAccessibilityConnected();
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            String pkg = event.getPackageName().toString();
            CharSequence cls = event.getClassName();
            String clsName = cls != null ? cls.toString() : "";
            // Keep foregroundPackage free of transient Toast/IME overlays
            // (agy hardening, merged manually onto 0.3.6); modules still
            // hear about every foreground window.
            if (!"android.widget.Toast".equals(clsName)
                    && !"android.inputmethodservice.SoftInputWindow".equals(clsName)) {
                foregroundPackage = pkg;
            }
            ModuleRegistry.dispatchWindowForeground(pkg);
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
    @Override public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) {
            instance = null;
            connectedAtMs = 0;
        }
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() {
        if (instance == this) {
            instance = null;
            connectedAtMs = 0;
        }
        super.onDestroy();
    }

    public boolean globalAction(int action) { return performGlobalAction(action); }
}
