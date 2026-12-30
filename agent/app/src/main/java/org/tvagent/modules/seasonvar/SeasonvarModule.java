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
 *  Own state lives in LocalStore (DESIGN-NEW.md §5.1-5.2), the only
 *  class that touches the module's "module_seasonvar"
 *  SharedPreferences: enabled flag (owner-only, like every module),
 *  "my series" list, preferred translation per serial, and the last
 *  watched episode for seasonvar.resume. saveResume/resumeState below
 *  are thin wrappers over LocalStore; the storage keys and the shape
 *  of every seasonvar.* answer are unchanged from module 0.4.x
 *  (favorites stay in "my_series" as a JSONArray of {url, title},
 *  resume keeps the legacy last_* keys). Nothing of it leaves the TV.
 *
 *  Remote seasonvar.updates/search/card are normally answered relay-side
 *  by the service; the handlers below are the same data through the
 *  device-token door, so the namespace works end-to-end even if a future
 *  relay forwards them. seasonvar.play is likewise resolved relay-side
 *  (fresh playlist at press time); the local fallback plays the file
 *  from a freshly fetched card through the existing player. */
public final class SeasonvarModule implements TvModule {
    static final String PREFS = LocalStore.PREFS;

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
        return LocalStore.store(ctx);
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
     *  seasonvar.play fallbacks (LocalStore.saveProgress writes the
     *  legacy last_* keys this reads, via LocalStore.resumeState);
     *  read by seasonvar.resume. Same {url, title, episode_title,
     *  episode, translation} shape as module 0.4.x. */
    static JSONObject resumeState(Context ctx) {
        return LocalStore.resumeState(ctx);
    }

    private JSONObject resumeState() { return resumeState(app); }

    static void saveResume(Context ctx, String url, String title,
                           String episodeTitle, int episode, String translation) {
        LocalStore.saveProgress(ctx, url, title, translation, episode, episodeTitle);
    }

    /** "My series" favorites (the "my_series" key), via LocalStore. */
    static JSONArray mySeries(Context ctx) {
        return LocalStore.getMySeries(ctx);
    }

    static void addToMySeries(Context ctx, String url, String title) {
        LocalStore.addToMySeries(ctx, url, title);
    }

    static void removeFromMySeries(Context ctx, String url) {
        LocalStore.removeFromMySeries(ctx, url);
    }

    /** True when this season page is the serial's LAST season (or
     *  the serial has no season list at all — a single-season page):
     *  only then is the season's last episode also the series finale.
     *  Reads the season_pages/season_number the service puts on the
     *  serial card (0.4.8). */
    private static boolean isLastSeasonPage(JSONObject serial) {
        if (serial == null) return true;
        JSONArray pages = serial.optJSONArray("season_pages");
        if (pages == null || pages.length() <= 1) return true;
        int number = serial.optInt("season_number", 0);
        if (number <= 0) return false; // unknown page: do not claim finale
        int max = 0;
        for (int i = 0; i < pages.length(); i++) {
            JSONObject p = pages.optJSONObject(i);
            if (p != null) max = Math.max(max, p.optInt("season", 0));
        }
        return max > 0 && number >= max;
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
            case "seasonvar.soon": {
                JSONObject svc = SeasonvarClient.soon(app);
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
                // Payload strings go through SeasonvarClient.str
                // (0.4.9, DeepSeek audit #1): a direct optString turns
                // a JSON null into the literal string "null", which
                // passed the isEmpty() check below and reached the
                // player as the stream URL.
                String file = SeasonvarClient.str(ep, "file");
                if (file.isEmpty()) throw new Exception("module_error: episode_file_unresolved");
                if (!MediaModule.canPlay(app)) throw new Exception("module_error: media_disabled");
                String trKey = tr.optString("key", "0");
                // Resume (0.4.5), same contract as the UI play path:
                // saved position minus 5 s, player records progress.
                long saved = LocalStore.getResumePositionMs(app, url, trKey, idx + 1);
                long startPos = saved > 0 ? Math.max(0, saved - 5000) : 0;
                saveResume(app, url, SeasonvarClient.str(serial, "title"),
                        SeasonvarClient.str(ep, "title"), idx + 1, trKey);
                Intent playIntent = new Intent(app, PlayerActivity.class)
                        .putExtra("url", file)
                        .putExtra("title", SeasonvarClient.str(serial, "title")
                                + " — " + SeasonvarClient.str(ep, "title"))
                        .putExtra("translation_label", SeasonvarClient.str(tr, "label"))
                        .putExtra("subtitle", SeasonvarClient.str(ep, "subtitle"))
                        .putExtra("start_position_ms", startPos)
                        .putExtra("progress_key", org.tvagent.PlayerProgressStore
                                .seasonvarKey(url, trKey, idx + 1))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // Next-episode queue (0.4.6), same shape as the UI path.
                java.util.ArrayList<String> nUrls = new java.util.ArrayList<>();
                java.util.ArrayList<String> nTitles = new java.util.ArrayList<>();
                java.util.ArrayList<String> nKeys = new java.util.ArrayList<>();
                java.util.ArrayList<String> nSubs = new java.util.ArrayList<>();
                for (int j = idx + 1; j < episodes.length(); j++) {
                    JSONObject nep = episodes.optJSONObject(j);
                    String nf = nep == null ? "" : SeasonvarClient.str(nep, "file");
                    if (nf.isEmpty()) break;
                    nUrls.add(nf);
                    nTitles.add(SeasonvarClient.str(serial, "title") + " — "
                            + SeasonvarClient.str(nep, "title"));
                    nKeys.add(org.tvagent.PlayerProgressStore
                            .seasonvarKey(url, trKey, j + 1));
                    nSubs.add(nep == null ? "" : SeasonvarClient.str(nep, "subtitle"));
                }
                if (!nUrls.isEmpty()) {
                    playIntent.putStringArrayListExtra("next_urls", nUrls);
                    playIntent.putStringArrayListExtra("next_titles", nTitles);
                    playIntent.putStringArrayListExtra("next_keys", nKeys);
                    playIntent.putStringArrayListExtra("next_subtitles", nSubs);
                }
                // Season vs series finale (0.4.9, DeepSeek audit #7):
                // exhausting THIS season's page is only the season
                // finale; "next_final" is reserved for the serial's
                // own last episode (this page is the last season).
                boolean seasonFinal = idx + 1 + nUrls.size() == episodes.length();
                boolean seriesFinal = seasonFinal && isLastSeasonPage(serial);
                playIntent.putExtra("next_final", seriesFinal);
                playIntent.putExtra("next_season_final", seasonFinal && !seriesFinal);
                app.startActivity(playIntent);
                return new JSONObject().put("playing", true)
                        .put("episode", idx + 1)
                        .put("translation", tr.optString("key", "0"));
            }
            default:
                return null;
        }
    }
}
