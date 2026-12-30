package org.tvagent.modules.media;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;

import org.json.JSONObject;
import org.tvagent.PlayerActivity;
import org.tvagent.modules.TvModule;

/** Owns the agent player only. Transport keys still target the system media session. */
public final class MediaModule implements TvModule {
    private final Context app;
    private final SharedPreferences prefs;

    public MediaModule(Context context) {
        app = context.getApplicationContext();
        prefs = store(app);
        if (!prefs.contains("enabled")) {
            // Before module selection the built-in player was always available.
            // Preserve it on upgrade only. A fresh install starts with no selection.
            boolean upgrade = false;
            try {
                PackageInfo info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
                upgrade = info.lastUpdateTime > info.firstInstallTime;
            } catch (Exception ignored) { }
            prefs.edit().putBoolean("enabled", upgrade).apply();
        }
    }

    private static SharedPreferences store(Context ctx) {
        return ctx.getSharedPreferences("module_media", Context.MODE_PRIVATE);
    }

    /** JSONArray arg as a string list; absent/not-an-array → empty. */
    private static java.util.ArrayList<String> stringList(JSONObject args, String key) {
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        org.json.JSONArray a = args == null ? null : args.optJSONArray(key);
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                String s = a.optString(i, "");
                if (!s.isEmpty()) out.add(s);
            }
        }
        return out;
    }

    public static boolean canPlay(Context ctx) { return store(ctx).getBoolean("enabled", false); }
    @Override public String id() { return "media"; }
    @Override public String version() { return "1.0.0"; }
    @Override public boolean enabled() { return canPlay(app); }

    @Override public JSONObject handle(String action, JSONObject args) throws Exception {
        switch (action) {
            case "media.status":
                return PlayerActivity.statusJson().put("enabled", enabled());
            case "media.enable":
            case "media.disable":
                boolean on = "media.enable".equals(action);
                prefs.edit().putBoolean("enabled", on).apply();
                if (!on) PlayerActivity.stopFromCommand();
                return new JSONObject().put("enabled", on);
            case "media.play":
                if (!enabled()) throw new Exception("module_error: media_disabled");
                String url = args.optString("url", "");
                if (url.isEmpty()) throw new Exception("missing_url");
                Intent play = new Intent(app, PlayerActivity.class)
                        .putExtra("url", url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // Optional player extras (0.4.5): OSD title, resume
                // start position and progress key, when the caller
                // supplies them; absent extras keep the old behaviour.
                String pTitle = args.optString("title", "");
                if (!pTitle.isEmpty()) play.putExtra("title", pTitle);
                long pStart = args.optLong("start_position_ms", 0);
                if (pStart > 0) play.putExtra("start_position_ms", pStart);
                String pKey = args.optString("progress_key", "");
                if (!pKey.isEmpty()) play.putExtra("progress_key", pKey);
                // Next-episode queue (0.4.6), same optional pattern:
                // string lists of following episodes plus next_final.
                java.util.ArrayList<String> nUrls = stringList(args, "next_urls");
                if (!nUrls.isEmpty()) {
                    play.putStringArrayListExtra("next_urls", nUrls);
                    play.putStringArrayListExtra("next_titles", stringList(args, "next_titles"));
                    play.putStringArrayListExtra("next_keys", stringList(args, "next_keys"));
                }
                // Fresh-resolve URLs for the queue (0.4.7): parallel to
                // next_urls/next_keys; the player GETs the entry at
                // transition time instead of trusting a URL resolved
                // when the current episode started (secureMark rotates).
                java.util.ArrayList<String> nResolve = stringList(args, "next_resolve_urls");
                if (!nResolve.isEmpty())
                    play.putStringArrayListExtra("next_resolve_urls", nResolve);
                if (args.has("next_final"))
                    play.putExtra("next_final", args.optBoolean("next_final", false));
                app.startActivity(play);
                return new JSONObject().put("playing", true);
            case "media.stop":
                if (!enabled()) throw new Exception("module_error: media_disabled");
                return new JSONObject().put("stopped", PlayerActivity.stopFromCommand());
            default:
                return null;
        }
    }
}
