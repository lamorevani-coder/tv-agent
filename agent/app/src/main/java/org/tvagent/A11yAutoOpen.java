package org.tvagent;

/** Pure decision behind the 0.3.6 settings auto-open (no Android
 *  dependencies, unit-tested on the JVM).
 *
 *  Why this exists: the 0.3.2 repair flow only offers its dialog inside
 *  a 10-minute window after the post-update watch starts
 *  (A11yRepair.session). An owner who opens TV Agent later — the common
 *  case — never sees the offer, although the service is still unbound.
 *  Android never lets an app enable its own accessibility service, but
 *  a foreground activity may open the system accessibility settings
 *  itself. So: when the owner opens TV Agent and the service needs
 *  attention, open Settings.ACTION_ACCESSIBILITY_SETTINGS once per
 *  build instead of waiting for a dialog click inside a window that
 *  has usually already closed.
 *
 *  Fires only when ALL of these hold:
 *   - the service is not connected right now;
 *   - this build has not auto-opened settings yet (once per version);
 *   - the owner has not already visited settings inside the current
 *     post-update watch (no nagging after a manual repair trip);
 *   - and either the permission is still granted but the system did
 *     not rebind (secureEnabled — the post-update unbind), or there is
 *     no configuration history at all (first launch after a fresh
 *     install, service never set up). A build that was configured
 *     before and later had its permission revoked by the owner does
 *     NOT auto-open: that state has history and no grant, and stays
 *     with the manual button and the one-line hint. */
public final class A11yAutoOpen {
    private A11yAutoOpen() { }

    public static boolean decide(boolean secureEnabled, boolean serviceConnected,
                                 boolean hasHistory, boolean settingsOpenedForWatch,
                                 int autoOpenedForCode, int currentCode) {
        if (serviceConnected) return false;
        if (autoOpenedForCode >= currentCode) return false;
        if (settingsOpenedForWatch) return false;
        if (secureEnabled) return true;
        return !hasHistory;
    }
}
