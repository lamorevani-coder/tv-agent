package org.tvagent;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/** Self-recovery after a self-update.
 *
 * Installing a replacement package kills the agent process, and Android
 * does not restart it on its own: without this receiver a self-updated
 * agent would stay dead until someone opened the app or rebooted the TV.
 * MY_PACKAGE_REPLACED is delivered by the system to the replaced app
 * itself once the new version is in place, so the agent brings itself
 * back exactly the same way BootReceiver does after a reboot.
 *
 * Settings survive the replacement: they live in SharedPreferences
 * (see Prefs), which Android keeps across package updates — only the
 * process was killed, never the data. */
public class PackageReplacedReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            // The pending update this replacement just installed is
            // done: clear its stored state (this receiver already runs
            // the NEW build's code, so BuildConfig is the new version).
            Updater.sweepPending(context);
            A11yHealth.packageReplaced(context);
            try {
                Intent svc = new Intent(context, AgentService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(svc);
                else context.startService(svc);
            } catch (RuntimeException unavailable) {
                // Service will start on next app launch if blocked by OS.
            }
        }
    }
}
