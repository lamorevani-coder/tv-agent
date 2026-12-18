package org.tvagent;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.media.AudioManager;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Self-inventory of the device. Brand-neutral: everything comes from Build,
 *  DisplayMetrics, PackageManager, AccessibilityManager and AudioManager —
 *  no branching on manufacturer anywhere in this project. */
public final class Capabilities {

    public static JSONObject collect(Context ctx) {
        JSONObject caps = new JSONObject();
        try {
            caps.put("manufacturer", Build.MANUFACTURER);
            caps.put("model", Build.MODEL);
            caps.put("device", Build.DEVICE);
            caps.put("android_version", Build.VERSION.RELEASE);
            caps.put("api_level", Build.VERSION.SDK_INT);

            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = new DisplayMetrics();
            if (wm != null) wm.getDefaultDisplay().getRealMetrics(dm);
            JSONObject screen = new JSONObject();
            screen.put("width", dm.widthPixels);
            screen.put("height", dm.heightPixels);
            screen.put("density_dpi", dm.densityDpi);
            caps.put("screen", screen);

            caps.put("launchable_apps", new JSONArray(launchableApps(ctx)));
            caps.put("accessibility_enabled", isOurAccessibilityEnabled(ctx));
            caps.put("audio_streams", new JSONArray(audioStreams(ctx)));

            // Raw facts only (processor / shell / interface) — interpretation is the server's job.
            JSONArray abis = new JSONArray();
            for (String abi : Build.SUPPORTED_ABIS) abis.put(abi);
            caps.put("abis", abis);
            caps.put("hardware", Build.HARDWARE);
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            ResolveInfo homeRi = ctx.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            caps.put("default_launcher", homeRi != null && homeRi.activityInfo != null
                    ? homeRi.activityInfo.packageName : JSONObject.NULL);
            android.app.UiModeManager uim = (android.app.UiModeManager) ctx.getSystemService(Context.UI_MODE_SERVICE);
            caps.put("ui_mode", uim != null && uim.getCurrentModeType()
                    == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ? "television" : "other");
        } catch (Exception ignored) { /* partial inventory is still sent */ }
        return caps;
    }

    /** Launchable apps with human labels, for the device.apps command. */
    static JSONArray appsWithLabels(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        JSONArray out = new JSONArray();
        for (String pkg : launchableApps(ctx)) {
            JSONObject o = new JSONObject();
            try {
                o.put("package", pkg);
                CharSequence label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0));
                o.put("label", label != null ? label.toString() : "");
            } catch (Exception ignored) { }
            out.put(o);
        }
        return out;
    }

    static List<String> launchableApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        List<String> out = new ArrayList<>();
        for (String cat : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(cat);
            List<ResolveInfo> list = pm.queryIntentActivities(i, 0);
            for (ResolveInfo ri : list) {
                String pkg = ri.activityInfo.packageName;
                if (!out.contains(pkg)) out.add(pkg);
            }
        }
        Collections.sort(out);
        return out;
    }

    static boolean isOurAccessibilityEnabled(Context ctx) {
        AccessibilityManager am = (AccessibilityManager) ctx.getSystemService(Context.ACCESSIBILITY_SERVICE);
        if (am == null) return false;
        String ours = ctx.getPackageName() + "/" + TvAccessibilityService.class.getName();
        for (AccessibilityServiceInfo info : am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if (info.getId() != null && info.getId().equals(ours)) return true;
        }
        return TvAccessibilityService.instance != null;
    }

    static List<String> audioStreams(Context ctx) {
        List<String> out = new ArrayList<>();
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return out;
        int[][] streams = {
            {AudioManager.STREAM_MUSIC, 0}, {AudioManager.STREAM_ALARM, 0},
            {AudioManager.STREAM_NOTIFICATION, 0}, {AudioManager.STREAM_SYSTEM, 0},
            {AudioManager.STREAM_RING, 0}, {AudioManager.STREAM_DTMF, 0}};
        String[] names = {"music", "alarm", "notification", "system", "ring", "dtmf"};
        for (int i = 0; i < streams.length; i++) {
            try { am.getStreamVolume(streams[i][0]); out.add(names[i]); }
            catch (Exception ignored) { /* stream not supported on this device */ }
        }
        return out;
    }
}
