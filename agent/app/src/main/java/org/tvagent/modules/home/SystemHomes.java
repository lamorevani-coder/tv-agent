package org.tvagent.modules.home;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.provider.Settings;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Accessibility reports a package, not the resolved HOME activity. Settings
 * can register a temporary FallbackHome in the same package as every panel. */
public final class SystemHomes {
    final Set<String> settings = new HashSet<>();
    final Set<String> launchers = new HashSet<>();
    final List<ComponentName> components = new ArrayList<>();

    public static boolean isSettingsPackage(Context context, String pkg) {
        if (pkg == null) return false;
        return new SystemHomes(context).settings.contains(pkg);
    }

    SystemHomes(Context context) {
        // A vendor shortcut can forward to a different package. Keep both
        // ends protected even when the intent resolver lists only the shortcut.
        settings.add("com.android.settings");
        settings.add("com.android.tv.settings");
        settings.add("com.tcl.settings");
        PackageManager pm = context.getPackageManager();
        try {
            for (String action : new String[]{Settings.ACTION_SETTINGS, Settings.ACTION_ACCESSIBILITY_SETTINGS}) {
                for (ResolveInfo ri : pm.queryIntentActivities(
                        new Intent(action), PackageManager.MATCH_SYSTEM_ONLY)) {
                    if (ri.activityInfo != null) settings.add(ri.activityInfo.packageName);
                }
            }
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ResolveInfo ri : pm.queryIntentActivities(home, PackageManager.MATCH_SYSTEM_ONLY)) {
                ActivityInfo a = ri.activityInfo;
                if (a == null || !a.exported || a.packageName == null || a.name == null
                        || context.getPackageName().equals(a.packageName)
                        || settings.contains(a.packageName) || a.name.endsWith(".FallbackHome")) continue;
                launchers.add(a.packageName);
                components.add(new ComponentName(a.packageName, a.name));
            }
        } catch (RuntimeException unavailable) {
            // An incomplete package query must not redirect an unrelated app.
            launchers.clear();
            components.clear();
        }
    }
}
