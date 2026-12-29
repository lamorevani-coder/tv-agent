package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerActivity;
import org.tvagent.modules.TvModule;
import org.tvagent.modules.media.MediaModule;

/** Module "seasonvar" (agent 0.4.1): SeasonVar series catalog on the TV.
 *
 *  Native module like home/media: screens live in the APK, all catalog
 *  DATA comes from the server-side SeasonVar service through the relay
 *  (see SeasonvarClient). The site session (guest or the owner's Premium
 *  account) exists only on the server; this module never sees the site,
 *  its cookies or any credentials.
 *
 *  Own state (SharedPreferences "module_seasonvar"), per the module
 *  contract: enabled flag (owner-only, like every module), "my series"
 *  list, preferred translation per serial, and the last watched episode
 *  for seasonvar.resume. Nothing of it leaves the TV.
 *
 *  Remote seasonvar.updates/search/card are normally answered relay-side
 *  by the service; the handlers below are the same data through the
 *  device-token door, so the namespace works end-to-end even if a future
 *  relay forwards them. seasonvar.play is likewise resolved relay-side
 *  (fresh playlist at press time); the local fallback plays the file
 *  from a freshly fetched card through the existing player. */
public final class SeasonvarModule implements TvModule {
    static final String PREFS = "module_seasonvar";

    private final Context app;
    private final SharedPreferences prefs;

    public SeasonvarModule(Context context) {
        app = context.getApplicationContext();
        prefs = store(app);
        if (!prefs.contains("enabled")) {
            // New module: starts unselected. Only the owner enables it
            // locally (ModuleActivity / Home), never the relay.
            prefs.edit().putBoolean("enabled", false).apply();
        }
    }

    static SharedPreferences store(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context ctx) {
        return store(ctx).getBoolean("enabled", false);
    }

    @Override public String id() { return "seasonvar"; }
    @Override public String version() { return "1.0.0"; }
    @Override public boolean enabled() { return isEnabled(app); }

    @Override public JSONObject describe() throws Exception {
        JSONObject d = TvModule.super.describe();
        JSONObject resume = resumeState();
        if (resume != null) d.put("resume", resume);
        return d;
    }

    /** Last watched episode, or null. Stored by the module UI and by
     *  seasonvar.play fallbacks; read by seasonvar.resume. */
    static JSONObject resumeState(SharedPreferences p) {
        String url = p.getString("last_url", "");
        if (url.isEmpty()) return null;
        try {
            return new JSONObject()
                    .put("url", url)
                    .put("title", p.getString("last_title", ""))
                    .put("episode_title", p.getString("last_episode_title", ""))
                    .put("episode", p.getInt("last_episode", 0))
                    .put("translation", p.getString("last_translation", "0"));
        } catch (Exception e) { return null; }
    }

    private JSONObject resumeState() { return resumeState(prefs); }

    static void saveResume(SharedPreferences p, String url, String title,
                           String episodeTitle, int episode, String translation) {
        p.edit().putString("last_url", url).putString("last_title", title)
                .putString("last_episode_title", episodeTitle)
                .putInt("last_episode", episode)
                .putString("last_translation", translation == null ? "0" : translation)
                .apply();
    }

    @Override public JSONObject handle(String action, JSONObject args) throws Exception {
        switch (action) {
            case "seasonvar.enable":
            case "seasonvar.disable": {
                boolean on = "seasonvar.enable".equals(action);
                prefs.edit().putBoolean("enabled", on).apply();
                return new JSONObject().put("enabled", on);
            }
            case "seasonvar.status": {
                JSONObject out = new JSONObject().put("enabled", enabled());
                try {
                    JSONObject svc = SeasonvarClient.status(app);
                    out.put("session", svc.optString("session", "guest"));
                    out.put("service", "up");
                } catch (Exception e) {
                    out.put("service", "down");
                }
                JSONObject resume = resumeState();
                if (resume != null) out.put("resume", resume);
                return out;
            }
            case "seasonvar.open": {
                if (!enabled()) throw new Exception("module_error: seasonvar_disabled");
                app.startActivity(new Intent(app, SeasonvarActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return new JSONObject().put("opened", true);
            }
            case "seasonvar.resume": {
                JSONObject resume = resumeState();
                if (resume == null) return new JSONObject().put("empty", true);
                return resume;
            }
            case "seasonvar.updates": {
                JSONObject svc = SeasonvarClient.updates(app);
                return new JSONObject().put("items", svc.optJSONArray("items"));
            }
            case "seasonvar.search": {
                String q = args.optString("q", "").trim();
                if (q.isEmpty()) throw new Exception("module_error: q_required");
                JSONObject svc = SeasonvarClient.search(app, q);
                return new JSONObject().put("items", svc.optJSONArray("items"));
            }
            case "seasonvar.card": {
                String url = args.optString("url", "");
                if (url.isEmpty()) throw new Exception("module_error: url_required");
                JSONObject svc = SeasonvarClient.serial(app, url);
                return new JSONObject().put("serial", svc.optJSONObject("serial"));
            }
            case "seasonvar.play": {
                // Fallback path (the relay normally resolves fresh and
                // issues media.play itself): play from a fresh card.
                if (!enabled()) throw new Exception("module_error: seasonvar_disabled");
                String url = args.optString("url", "");
                if (url.isEmpty()) throw new Exception("module_error: url_required");
                String wantTr = args.optString("translation", "");
                int wantEp = args.optInt("episode", 1);
                JSONObject svc = SeasonvarClient.serial(app, url);
                JSONObject serial = svc.optJSONObject("serial");
                JSONArray translations = serial == null ? null : serial.optJSONArray("translations");
                if (translations == null || translations.length() == 0)
                    throw new Exception("module_error: no_translations");
                JSONObject tr = translations.getJSONObject(0);
                for (int i = 0; i < translations.length(); i++) {
                    JSONObject cand = translations.getJSONObject(i);
                    if (!wantTr.isEmpty() && wantTr.equals(cand.optString("key"))) { tr = cand; break; }
                }
                JSONArray episodes = tr.optJSONArray("episodes");
                if (episodes == null || episodes.length() == 0)
                    throw new Exception("module_error: no_episodes");
                int idx = Math.min(Math.max(wantEp, 1), episodes.length()) - 1;
                JSONObject ep = episodes.getJSONObject(idx);
                String file = ep.optString("file", "");
                if (file.isEmpty()) throw new Exception("module_error: episode_file_unresolved");
                if (!MediaModule.canPlay(app)) throw new Exception("module_error: media_disabled");
                saveResume(prefs, url, serial.optString("title", ""),
                        ep.optString("title", ""), idx + 1, tr.optString("key", "0"));
                app.startActivity(new Intent(app, PlayerActivity.class)
                        .putExtra("url", file).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return new JSONObject().put("playing", true)
                        .put("episode", idx + 1)
                        .put("translation", tr.optString("key", "0"));
            }
            default:
                return null;
        }
    }
}
