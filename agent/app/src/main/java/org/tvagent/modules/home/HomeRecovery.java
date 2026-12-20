package org.tvagent.modules.home;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;
import org.tvagent.A11yRepair;

/** Main-looper state for one Home transition. A successful startActivity()
 * only queues an intent. It does not mean that our window won focus. */
final class HomeRecovery {
    private static final long DUPLICATE_DIALOG_MS = 450;
    private static final long WATCH_MS = 1300;
    private static final int MAX_CORRECTIONS = 3;
    private static final int[] WAKE_CHECKS = {0, 180, 550, 1200, 2500, 5000, 9000};
    private static final int[] BOOT_CHECKS = {0, 180, 550, 1200, 2500, 5000, 9000, 15000, 23000};
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable check = this::probe;
    private final HomeModule module;
    private boolean dreaming, homeUnderDream, stockUnderDream;
    private long lastRequest = -1, deadline, lastCorrection = -1, wokeAt = -1;
    private int generation, corrections, wakes, retries;
    private int inspecting = -1;
    private long lastStockEvent = -1, powerAt = -1;
    private boolean waitingForUnlock;
    private long verifyUntil;
    private boolean settingsVisible;
    private int wakeChecks, wakeLaunches;
    private String lastWake = "none";

    HomeRecovery(HomeModule module) { this.module = module; }

    void reset() {
        verifyUntil = 0;
        settingsVisible = false;
        dreaming = homeUnderDream = stockUnderDream = false;
        lastRequest = wokeAt = -1;
        cancel();
    }

    void settingsWindow() {
        reset();
        // Android can replay a window event for the launcher below a panel.
        // A subsequent bind or wake must not forget which surface we left.
        settingsVisible = true;
    }

    private boolean verifyStock() {
        return settingsVisible || now() < verifyUntil || A11yRepair.settingsPending();
    }

    /** Power events are only requests to look. They never authorize a launch
     * over an application. A cold process may precede the accessibility bind. */
    void powerOn(String source) {
        long t = now();
        if (dreaming || !module.enabled()) return;
        // A binder may deliver old window events even after a fresh probe
        // has seen the panel and cancelled the boot checks.
        if ("accessibility_connected".equals(source)) verifyUntil = t + WATCH_MS;
        if (powerAt >= 0 && t < deadline) {
            // Screen, panel and unlock overlap. An unlock can arrive after
            // the final scheduled check was blocked by the keyguard.
            if ("accessibility_connected".equals(source)) {
                // Invalidate any answer from the previous service. The new
                // one may bind after our last probe but before the deadline.
                // Keep the correction budget and any longer boot window.
                generation++;
                if (t + WAKE_CHECKS[WAKE_CHECKS.length - 1] + WATCH_MS >= deadline) {
                    main.removeCallbacks(check);
                    schedule(t, WAKE_CHECKS);
                } else probe();
            } else if (waitingForUnlock) probe();
            return;
        }
        cancel();
        powerAt = wokeAt = t;
        lastWake = source;
        schedule(t, "startup".equals(source) ? BOOT_CHECKS : WAKE_CHECKS);
    }

    private void schedule(long t, int[] checks) {
        deadline = t + checks[checks.length - 1] + WATCH_MS;
        for (int delay : checks) main.postDelayed(check, delay);
    }

    void dreamStarted() {
        if (dreaming) return;
        reset();
        dreaming = true;
        homeUnderDream = HomeActivity.visible();
    }

    void dreamStopped() {
        // A trailing dream broadcast must not undo the screen-on check.
        if (!dreaming && powerAt >= 0 && now() < deadline) {
            wakes++;
            return;
        }
        // A dream over a movie, input or settings is not a request for Home.
        boolean explicit = lastRequest >= 0 && now() - lastRequest < WATCH_MS;
        boolean verifyNow = stockUnderDream || (homeUnderDream && !HomeActivity.visible());
        boolean restore = explicit || verifyNow || HomeActivity.visible();
        reset();
        wokeAt = now();
        wakes++;
        if (!restore || !module.canShow()) return;
        // Bring the existing task up before waiting for a launcher window event.
        // An implicit wake may only resume our own still-active surface.
        if (!HomeActivity.focused() && (explicit || HomeActivity.visible())) request();
        watch();
        // The OEM may have switched tasks under the dream already. That
        // window event alone is stale now. Verify the current root first.
        if (verifyNow && lastRequest < 0 && !HomeActivity.focused()) probe();
    }

    // Some remotes lose DOWN to the wake-up path. Only accept an unpaired
    // UP at the dream boundary and never duplicate a recent launch.
    boolean wakeRelease() {
        return (dreaming || (wokeAt >= 0 && now() - wokeAt < DUPLICATE_DIALOG_MS))
                && (lastRequest < 0 || now() - lastRequest >= DUPLICATE_DIALOG_MS)
                && physicalHome();
    }

    boolean physicalHome() {
        // Never deduplicate a new physical press against an earlier signal.
        if (!request()) return false;
        verifyUntil = 0;
        settingsVisible = false;
        watch();
        return true;
    }

    void dialogHome() {
        if (lastRequest >= 0 && now() - lastRequest < DUPLICATE_DIALOG_MS) return;
        if (verifyStock() && module.canInspectWindow()) {
            // A close-dialog broadcast is weaker than an actual key. Re-read
            // the active root before acting on it over a settings panel.
            if (deadline == 0 || now() >= deadline) watch();
            probe();
            return;
        }
        // While Android has not bound the service, reason=homekey can be
        // the only signal the TV sends for a deliberate Home press.
        if (request()) watch();
    }

    private boolean request() {
        if (!module.showNow()) return false;
        lastRequest = now();
        return true;
    }

    void otherWindow(boolean ownPackage, boolean transientWindow) {
        if (!transientWindow && settingsVisible) {
            settingsVisible = false;
            verifyUntil = now() + WATCH_MS;
        }
        if (powerAt >= 0 && (transientWindow || ownPackage)) {
            generation++; // discard a read started underneath a newer window
            return;
        }
        if (!ownPackage || HomeActivity.focused()) cancel();
    }

    boolean systemHome() {
        if (dreaming) {
            stockUnderDream = true;
            return false;
        }
        if (!module.canShow()) return false;
        // A burst of repeated events must never renew its own attempt budget.
        // After a quiet gap, a fresh event must not inherit an exhausted one.
        long t = now();
        boolean fresh = lastStockEvent < 0 || t - lastStockEvent >= WATCH_MS;
        if (deadline == 0 || (t >= deadline && (fresh || corrections == 0))) watch();
        lastStockEvent = t;
        if (powerAt >= 0 || verifyStock()) {
            // Window events can be stale during boot. Check the real active
            // root even if the package in this event looked like Google TV.
            if (fresh) probe();
            return false;
        }
        if (HomeActivity.focused()) return false;
        return correct();
    }

    private boolean correct() {
        long t = now();
        long gap = powerAt < 0 ? 100 : (corrections == 1 ? 450 : 1800);
        if (t >= deadline || corrections >= MAX_CORRECTIONS
                || (lastCorrection >= 0 && t - lastCorrection < gap)) return false;
        corrections++;
        lastCorrection = t;
        if (!module.showNow()) return false;
        if (powerAt >= 0) wakeLaunches++;
        retries++;
        return true;
    }

    private void cancel() {
        generation++;
        // Late accessibility replies are invalidated with their generation.
        main.removeCallbacks(check);
        corrections = 0;
        waitingForUnlock = false;
        powerAt = lastStockEvent = lastCorrection = -1;
        deadline = 0;
    }

    private void watch() {
        cancel();
        if (dreaming) return; // resume the request when Android ends the dream
        deadline = now() + WATCH_MS;
        // Some firmwares drop the window event or deliver it while the old
        // window still reports focus. No polling beyond this one transition.
        main.postDelayed(check, 120);
        main.postDelayed(check, 420);
        main.postDelayed(check, 950);
    }

    private void probe() {
        if (HomeActivity.focused()) {
            // During wake an old focus report can outlive the sleeping task.
            if (powerAt < 0 || now() - powerAt >= 1200) cancel();
            return;
        }
        if (inspecting == generation || now() >= deadline || corrections >= MAX_CORRECTIONS) return;
        waitingForUnlock = !module.canShow();
        if (waitingForUnlock) return;
        int ticket = generation;
        long panel = A11yRepair.settingsGeneration();
        inspecting = ticket;
        if (powerAt >= 0) wakeChecks++;
        module.inspectWindow(pkg -> main.post(() -> {
            if (inspecting == ticket) inspecting = -1;
            if (ticket != generation || panel != A11yRepair.settingsGeneration()
                    || now() >= deadline || HomeActivity.focused()
                    || !module.canShow()) return;
            if (module.isSystemHome(pkg)) {
                if (correct()) settingsVisible = false;
            }
            else if (module.isSettings(pkg)) settingsWindow();
            else if (pkg != null && !(powerAt >= 0 && HomeModule.isTransientWindow(pkg))) cancel();
        }));
    }

    void describe(JSONObject out) throws JSONException {
        out.put("dreaming", dreaming);
        out.put("diag_dream_stops", wakes);
        out.put("diag_home_corrections", retries);
        out.put("diag_last_wake", lastWake);
        out.put("diag_wake_checks", wakeChecks);
        out.put("diag_wake_launches", wakeLaunches);
    }

    private static long now() { return SystemClock.elapsedRealtime(); }
}
