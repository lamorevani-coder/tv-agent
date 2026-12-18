package org.tvagent;

import android.accessibilityservice.AccessibilityService;
import android.view.accessibility.AccessibilityEvent;

/** Accessibility service: global actions (home/back/lock), foreground-
 *  package tracking, and — since v0.2.6 — the window-content and gesture
 *  surface Navigator drives other apps with (ui.tree / nav.* / ui.type).
 *  Config (res/xml/accessibility_config.xml) grants window content and
 *  gestures; the service instance is the single access point. */
public class TvAccessibilityService extends AccessibilityService {
    public static volatile TvAccessibilityService instance;
    public static volatile String foregroundPackage = null;

    @Override public void onServiceConnected() { instance = this; }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event != null && event.getPackageName() != null
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            foregroundPackage = event.getPackageName().toString();
        }
    }
    @Override public void onInterrupt() { }
    @Override public void onDestroy() { if (instance == this) instance = null; super.onDestroy(); }

    public boolean globalAction(int action) { return performGlobalAction(action); }
}
