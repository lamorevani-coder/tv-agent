package org.tvagent;

import android.app.ActivityManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Rect;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.WindowManager;
import android.view.WindowMetrics;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.modules.ModuleRegistry;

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
            JSONObject screen = new JSONObject();
            if (wm != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowMetrics metrics = wm.getCurrentWindowMetrics();
                    Rect bounds = metrics.getBounds();
                    dm.densityDpi = ctx.getResources().getConfiguration().densityDpi;
                    screen.put("width", bounds.width());
                    screen.put("height", bounds.height());
                    screen.put("density_dpi", dm.densityDpi);
                } else {
                    wm.getDefaultDisplay().getRealMetrics(dm);
                    screen.put("width", dm.widthPixels);
                    screen.put("height", dm.heightPixels);
                    screen.put("density_dpi", dm.densityDpi);
                }
                Display display = wm.getDefaultDisplay();
                if (display != null) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        Display.HdrCapabilities hdr = display.getHdrCapabilities();
                        if (hdr != null) {
                            JSONArray hdrTypes = new JSONArray();
                            for (int t : hdr.getSupportedHdrTypes()) hdrTypes.put(t);
                            screen.put("hdr_types", hdrTypes);
                        }
                    }
                    JSONArray rates = new JSONArray();
                    for (Display.Mode m : display.getSupportedModes()) {
                        rates.put(Math.round(m.getRefreshRate() * 100.0) / 100.0);
                    }
                    screen.put("refresh_rates", rates);
                }
            }
            caps.put("screen", screen);

            caps.put("capsule_pubkey", CapsuleKeys.publicKeyB64(ctx));
            caps.put("launchable_apps", new JSONArray(launchableApps(ctx)));
            caps.put("module_api", 1);
            caps.put("module_engines", ModuleRegistry.engines());
            caps.put("active_modules", ModuleRegistry.active(ctx));
            JSONObject health = A11yHealth.snapshot(ctx);
            caps.put("accessibility_enabled", health.optBoolean("secure_enabled")
                    || health.optBoolean("service_connected"));
            caps.put("a11y", health);
            caps.put("capabilities_state", capabilitiesState(ctx, health));
            A11yHealth.observe(ctx, health);
            JSONObject recovery = A11yHealth.recoveryReport(ctx);
            if (recovery != null) caps.put("a11y_recovery", recovery);
            caps.put("audio_streams", new JSONArray(audioStreams(ctx)));
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                caps.put("audio_volume_fixed", am.isVolumeFixed());
                JSONArray outputs = new JSONArray();
                for (AudioDeviceInfo dev : am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    outputs.put(dev.getType());
                }
                caps.put("audio_outputs", outputs);
            }
            ActivityManager actm = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            if (actm != null) caps.put("low_ram", actm.isLowRamDevice());
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) caps.put("ignoring_battery_opt", pm.isIgnoringBatteryOptimizations(ctx.getPackageName()));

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

    /** Explicit per-primitive availability (0.3.4), derived from the same
     *  health facts this report already carries, so the server does not
     *  have to infer capability from raw fields: a primitive is
     *  "available" only when it would actually work right now. */
    static JSONObject capabilitiesState(Context ctx, JSONObject health) {
        JSONObject state = new JSONObject();
        try {
            boolean a11y = health.optBoolean("service_connected") && health.optBoolean("control_ok");
            String a11yState = a11y ? "available" : "unavailable";
            state.put("accessibility", a11yState);
            state.put("home_keys", a11yState);
            state.put("navigation", a11yState);
            state.put("screenshot", Build.VERSION.SDK_INT >= 30 ? a11yState : "unavailable");
            boolean media = false;
            JSONArray active = ModuleRegistry.active(ctx);
            for (int i = 0; i < active.length(); i++)
                if ("media".equals(active.optString(i))) media = true;
            state.put("media", media ? "available" : "unavailable");
            state.put("volume", audioStreams(ctx).contains("music") ? "available" : "unavailable");
            state.put("capsule", CapsuleKeys.hasKey(ctx) ? "available" : "unavailable");
        } catch (Exception ignored) { /* partial state is still sent */ }
        return state;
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
