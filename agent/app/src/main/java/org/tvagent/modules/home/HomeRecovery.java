package org.tvagent.modules.home;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

/** Main-looper state for one Home transition. A successful startActivity()
 * only queues an intent. It does not mean that our window won focus. */
final class HomeRecovery {
    private static final long DUPLICATE_DIALOG_MS = 450;
    private static final long WATCH_MS = 1300;
    private static final int MAX_CORRECTIONS = 3;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable check = this::probe;
    private final HomeModule module;
    private boolean dreaming, homeUnderDream, stockUnderDream;
    private long lastRequest = -1, deadline, lastCorrection = -1, wokeAt = -1;
    private int generation, corrections, wakes, retries;
    private boolean inspecting;

    HomeRecovery(HomeModule module) { this.module = module; }

    void reset() {
        dreaming = homeUnderDream = stockUnderDream = false;
        lastRequest = wokeAt = -1;
        cancel();
    }

    void dreamStarted() {
        if (dreaming) return;
        reset();
        dreaming = true;
        homeUnderDream = HomeActivity.visible();
    }

    void dreamStopped() {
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
        watch();
        return true;
    }

    void dialogHome() {
        if (lastRequest >= 0 && now() - lastRequest < DUPLICATE_DIALOG_MS) return;
        if (request()) watch();
    }

    private boolean request() {
        if (!module.showNow()) return false;
        lastRequest = now();
        return true;
    }

    void otherWindow(boolean ownPackage) {
        if (!ownPackage || HomeActivity.focused()) cancel();
    }

    boolean systemHome() {
        if (dreaming) {
            stockUnderDream = true;
            return false;
        }
        if (!module.canShow()) return false;
        // A factory-window event is evidence of a lost race, not a duplicate
        // of a HOME key or homekey broadcast. Handle the first one immediately.
        if (deadline == 0 || (now() >= deadline && corrections == 0)) watch();
        if (HomeActivity.focused()) return false;
        return correct();
    }

    private boolean correct() {
        long t = now();
        if (t >= deadline || corrections >= MAX_CORRECTIONS
                || (lastCorrection >= 0 && t - lastCorrection < 100)) return false;
        corrections++;
        lastCorrection = t;
        if (!module.showNow()) return false;
        retries++;
        return true;
    }

    private void cancel() {
        generation++;
        // Leave the in-flight IPC completion queued so it can clear inspecting.
        main.removeCallbacks(check);
        corrections = 0;
        lastCorrection = -1;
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
        if (HomeActivity.focused()) { cancel(); return; }
        if (inspecting || now() >= deadline
                || corrections >= MAX_CORRECTIONS || !module.canShow()) return;
        int ticket = generation;
        inspecting = true;
        module.inspectWindow(pkg -> main.post(() -> {
            inspecting = false;
            if (ticket != generation || now() >= deadline || HomeActivity.focused()
                    || !module.canShow()) return;
            if (module.isSystemHome(pkg)) correct();
            else if (pkg != null) cancel();
        }));
    }

    void describe(JSONObject out) throws JSONException {
        out.put("dreaming", dreaming);
        out.put("diag_dream_stops", wakes);
        out.put("diag_home_corrections", retries);
    }

    private static long now() { return SystemClock.elapsedRealtime(); }
}
