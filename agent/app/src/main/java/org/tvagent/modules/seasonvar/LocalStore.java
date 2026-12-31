package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerProgressStore;

import java.util.ArrayList;
import java.util.List;

/** All local state of the SeasonVar module (DESIGN-NEW.md §3.5, §3.6,
 *  §5.2): the only class that touches SharedPreferences. Everything
 *  lives in the module's own "module_seasonvar" file and never leaves
 *  the device — favorites, progress and preferences have no service
 *  endpoints and are never merged with the site account's lists.
 *
 *  Compatibility with module 0.4.x is contractual:
 *   - favorites stay in "my_series": a JSONArray of {url, title}
 *     objects, extended with poster/page_id only when known at add
 *     time; old {url, title} records remain valid;
 *   - the single-slot resume keys last_url/last_title/last_episode/
 *     last_episode_title/last_translation keep being written exactly
 *     as SeasonvarModule.saveResume did, because the relay command
 *     seasonvar.resume reads them. The per-series progress list is an
 *     additional key, written in the same edit.
 *
 *  Static API, Context passed in (module style); every read tolerates
 *  a missing or corrupt value by returning an empty result. */
public final class LocalStore {
    private LocalStore() { }

    public static final String PREFS = "module_seasonvar";

    static final String KEY_MY_SERIES = "my_series";
    static final String KEY_WANT = "want_list";
    static final String KEY_BLACKLIST = "blacklist";
    static final String KEY_PROGRESS = "watch_progress";
    static final String KEY_TRANSLATION_PREFS = "translation_prefs";
    static final String KEY_SEARCH_HISTORY = "search_history";
    static final String KEY_SEASON_PREFS = "season_prefs";

    public static final int MAX_PROGRESS = 24;       // §3.5
    public static final int MAX_SEARCH_HISTORY = 8;  // §3.3

    public static SharedPreferences store(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------ my series (§3.6)
    public static synchronized JSONArray getMySeries(Context ctx) {
        return readArray(store(ctx), KEY_MY_SERIES);
    }

    public static synchronized boolean isFavorite(Context ctx, String url) {
        if (url == null || url.isEmpty()) return false;
        JSONArray mine = getMySeries(ctx);
        for (int i = 0; i < mine.length(); i++) {
            JSONObject it = mine.optJSONObject(i);
            if (it != null && url.equals(it.optString("url"))) return true;
        }
        return false;
    }

    public static synchronized void addToMySeries(Context ctx, String url, String title) {
        addToMySeries(ctx, url, title, null, 0);
    }

    /** New favorites go first: the screen shows newest first (§3.6) and
     *  insertion order is the only timestamp old records have. Unknown
     *  poster/page_id are omitted, never stored as placeholders. */
    public static synchronized void addToMySeries(Context ctx, String url, String title,
                                                  String poster, int pageId) {
        if (url == null || url.isEmpty()) return;
        JSONArray next = new JSONArray();
        boolean built = false;
        try {
            JSONObject entry = new JSONObject()
                    .put("url", url)
                    .put("title", title == null ? "" : title);
            if (poster != null && !poster.isEmpty()) entry.put("poster", poster);
            if (pageId > 0) entry.put("page_id", pageId);
            next.put(entry);
            JSONArray mine = getMySeries(ctx);
            for (int i = 0; i < mine.length(); i++) {
                JSONObject it = mine.optJSONObject(i);
                if (it != null && !url.equals(it.optString("url"))) next.put(it);
            }
            built = true;
        } catch (Exception ignored) { }
        // Publish only a fully built array (0.5.0, Qwen audit #1):
        // before this, a failure mid-build still wrote the partial
        // `next` — one new entry and every older record lost.
        if (built)
            store(ctx).edit().putString(KEY_MY_SERIES, next.toString()).apply();
    }

    /** Add from a tile/serial JSONObject (url, title, poster, page_id). */
    public static synchronized void addToMySeries(Context ctx, JSONObject serial) {
        if (serial == null) return;
        String poster = serial.optString("poster", "");
        addToMySeries(ctx, serial.optString("url", ""), serial.optString("title", ""),
                poster.isEmpty() ? null : poster, serial.optInt("page_id", 0));
    }

    public static synchronized void removeFromMySeries(Context ctx, String url) {
        if (url == null || url.isEmpty()) return;
        JSONArray next = new JSONArray();
        JSONArray mine = getMySeries(ctx);
        for (int i = 0; i < mine.length(); i++) {
            JSONObject it = mine.optJSONObject(i);
            if (it != null && !url.equals(it.optString("url"))) next.put(it);
        }
        store(ctx).edit().putString(KEY_MY_SERIES, next.toString()).apply();
    }

    /** @return the favorite state after the toggle. */
    public static synchronized boolean toggleFavorite(Context ctx, String url, String title,
                                                      String poster, int pageId) {
        if (isFavorite(ctx, url)) {
            removeFromMySeries(ctx, url);
            return false;
        }
        addToMySeries(ctx, url, title, poster, pageId);
        return true;
    }

    // ------------------------------------- want / blacklist (0.4.9)
    /** Local-only lists (never leave the device): «Хочу посмотреть»
     *  is a plain bookmark shelf like My Series but without progress
     *  semantics; «Чёрный список» hides a serial from every list
     *  screen. Same entry shape as my_series: {url, title, poster?,
     *  page_id?}, newest first. */
    public static synchronized JSONArray getWant(Context ctx) {
        return readArray(store(ctx), KEY_WANT);
    }

    public static synchronized JSONArray getBlacklist(Context ctx) {
        return readArray(store(ctx), KEY_BLACKLIST);
    }

    private static boolean listHas(JSONArray list, String url) {
        if (url == null || url.isEmpty()) return false;
        for (int i = 0; i < list.length(); i++) {
            JSONObject it = list.optJSONObject(i);
            if (it != null && url.equals(it.optString("url"))) return true;
        }
        return false;
    }

    private static void listAdd(Context ctx, String key, JSONObject serial) {
        if (serial == null) return;
        String url = serial.optString("url", "");
        if (url.isEmpty()) return;
        JSONArray next = new JSONArray();
        boolean built = false;
        try {
            JSONObject entry = new JSONObject()
                    .put("url", url)
                    .put("title", serial.optString("title", ""));
            String poster = serial.optString("poster", "");
            if (!poster.isEmpty()) entry.put("poster", poster);
            int pageId = serial.optInt("page_id", 0);
            if (pageId > 0) entry.put("page_id", pageId);
            next.put(entry);
            JSONArray cur = readArray(store(ctx), key);
            for (int i = 0; i < cur.length(); i++) {
                JSONObject it = cur.optJSONObject(i);
                if (it != null && !url.equals(it.optString("url"))) next.put(it);
            }
            built = true;
        } catch (Exception ignored) { }
        // Fully built or not written at all (0.5.0, Qwen audit #1).
        if (built)
            store(ctx).edit().putString(key, next.toString()).apply();
    }

    private static void listRemove(Context ctx, String key, String url) {
        if (url == null || url.isEmpty()) return;
        JSONArray next = new JSONArray();
        JSONArray cur = readArray(store(ctx), key);
        for (int i = 0; i < cur.length(); i++) {
            JSONObject it = cur.optJSONObject(i);
            if (it != null && !url.equals(it.optString("url"))) next.put(it);
        }
        store(ctx).edit().putString(key, next.toString()).apply();
    }

    public static synchronized boolean isWanted(Context ctx, String url) {
        return listHas(getWant(ctx), url);
    }

    public static synchronized void addToWant(Context ctx, JSONObject serial) {
        listAdd(ctx, KEY_WANT, serial);
    }

    public static synchronized void removeFromWant(Context ctx, String url) {
        listRemove(ctx, KEY_WANT, url);
    }

    public static synchronized boolean isBlacklisted(Context ctx, String url) {
        return listHas(getBlacklist(ctx), url);
    }

    public static synchronized void addToBlacklist(Context ctx, JSONObject serial) {
        listAdd(ctx, KEY_BLACKLIST, serial);
    }

    public static synchronized void removeFromBlacklist(Context ctx, String url) {
        listRemove(ctx, KEY_BLACKLIST, url);
    }

    /** Items minus the blacklisted ones, order preserved. Screens
     *  filter their DATA with this before handing tiles to the grid,
     *  so grid indices and focus bookkeeping stay consistent. */
    public static synchronized JSONArray withoutBlacklisted(Context ctx, JSONArray items) {
        if (items == null) return new JSONArray();
        JSONArray blocked = getBlacklist(ctx);
        if (blocked.length() == 0) return items;
        java.util.HashSet<String> urls = new java.util.HashSet<>();
        for (int i = 0; i < blocked.length(); i++) {
            JSONObject it = blocked.optJSONObject(i);
            if (it != null) urls.add(it.optString("url"));
        }
        JSONArray out = new JSONArray();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            if (it != null && urls.contains(it.optString("url"))) continue;
            out.put(it);
        }
        return out;
    }

    // ------------------------------------------------- watch progress (§3.5)
    /** All progress records, most recently watched first. Each record:
     *  url, title, translation, episode (1-based), episode_title,
     *  updated_at; page_id/poster/episodes_total/position_ms only when
     *  known. Position is stored when a caller honestly has one; the
     *  module never invents it (§3.5). */
    public static synchronized JSONArray getAllProgress(Context ctx) {
        return readArray(store(ctx), KEY_PROGRESS);
    }

    /** One-based resume target for shortcuts. Zero means no known next episode. */
    static int nextEpisode(JSONObject progress) {
        if (progress == null) return 0;
        int episode = progress.optInt("episode", 0);
        if (episode <= 0) return 0;
        if (!progress.optBoolean("position_finished", false)) return episode;
        return episode < progress.optInt("episodes_total", 0) ? episode + 1 : 0;
    }

    public static synchronized JSONObject getProgress(Context ctx, String url) {
        if (url == null || url.isEmpty()) return null;
        JSONArray all = getAllProgress(ctx);
        for (int i = 0; i < all.length(); i++) {
            JSONObject it = all.optJSONObject(i);
            if (it != null && url.equals(it.optString("url"))) return it;
        }
        return null;
    }

    public static synchronized void saveProgress(Context ctx, String url, String title,
                                                 String translation, int episode,
                                                 String episodeTitle) {
        saveProgress(ctx, url, title, 0, null, translation, episode, episodeTitle, 0, -1);
    }

    /** Record that an episode was started. Also writes the legacy
     *  last_* keys in the same edit: seasonvar.resume depends on them. */
    public static synchronized void saveProgress(Context ctx, String url, String title,
                                                 int pageId, String poster, String translation,
                                                 int episode, String episodeTitle,
                                                 int episodesTotal, long positionMs) {
        if (url == null || url.isEmpty()) return;
        String tr = translation == null ? "0" : translation;
        JSONArray next = new JSONArray();
        boolean built = false;
        try {
            // Merge, not replace (0.5.0, Qwen audit #2): the short
            // overload SeasonvarModule.saveResume calls arrives with
            // pageId=0, poster=null, positionMs=-1 — "unknown", not
            // "erase". Before this fix those unknowns overwrote the
            // stored page_id, poster, episodes_total and resume
            // position of the existing record at the very moment a
            // relay play started the episode.
            // Tolerant reads are for display. A failed parse during a write
            // must not be mistaken for an empty history and move last_*.
            JSONArray all = new JSONArray(store(ctx).getString(KEY_PROGRESS, "[]"));
            JSONObject old = null;
            for (int i = 0; i < all.length(); i++) {
                JSONObject it = all.getJSONObject(i);
                if (url.equals(it.getString("url"))) old = it;
            }
            JSONObject entry = new JSONObject()
                    .put("url", url)
                    .put("title", title == null ? "" : title)
                    .put("translation", tr)
                    .put("episode", episode)
                    .put("episode_title", episodeTitle == null ? "" : episodeTitle)
                    .put("updated_at", System.currentTimeMillis());
            int keepPageId = pageId > 0 ? pageId
                    : (old == null ? 0 : old.optInt("page_id", 0));
            if (keepPageId > 0) entry.put("page_id", keepPageId);
            String keepPoster = poster != null && !poster.isEmpty() ? poster
                    : (old == null ? null : old.optString("poster", ""));
            if (keepPoster != null && !keepPoster.isEmpty())
                entry.put("poster", keepPoster);
            int keepTotal = episodesTotal > 0 ? episodesTotal
                    : (old == null ? 0 : old.optInt("episodes_total", 0));
            if (keepTotal > 0) entry.put("episodes_total", keepTotal);
            if (positionMs >= 0) {
                entry.put("position_ms", positionMs);
            } else if (old != null
                    && tr.equals(old.optString("translation", ""))
                    && episode == old.optInt("episode", 0)
                    && old.has("position_ms")) {
                // The saved position belongs to this very episode and
                // translation; a start record for another episode or
                // voice must not inherit it.
                entry.put("position_ms", old.optLong("position_ms", 0));
                if (old.has("duration_ms"))
                    entry.put("duration_ms", old.optLong("duration_ms", 0));
                if (old.has("position_finished"))
                    entry.put("position_finished",
                            old.optBoolean("position_finished", false));
            }
            next.put(entry);
            for (int i = 0; i < all.length() && next.length() < MAX_PROGRESS; i++) {
                JSONObject it = all.optJSONObject(i);
                if (it != null && !url.equals(it.optString("url"))) next.put(it);
            }
            built = true;
        } catch (Exception ignored) { }
        // One edit, only for a fully built array (0.5.0, Qwen
        // audit #1): before this, a mid-build failure still wrote
        // the partial list AND moved the last_* resume keys.
        String encoded = built ? next.toString() : null;
        if (encoded != null)
            store(ctx).edit()
                    .putString(KEY_PROGRESS, encoded)
                    .putString("last_url", url)
                    .putString("last_title", title == null ? "" : title)
                    .putString("last_episode_title", episodeTitle == null ? "" : episodeTitle)
                    .putInt("last_episode", episode)
                    .putString("last_translation", tr)
                    .apply();
    }

    /** Merge only a matching position or a confirmed continuation of
     *  that exact queue. SharedPreferences iteration order is unspecified.
     *  Never mark another voice or an unapplied record as folded. */
    static synchronized void foldPlayerProgress(Context ctx, String url) {
        JSONObject current = getProgress(ctx, url);
        if (current == null) return;
        String voice = current.optString("translation", "0");
        int from = current.optInt("episode", 0);
        String root = PlayerProgressStore.seasonvarKey(url, voice, from);
        String prefix = "sv|" + url + "|" + voice + "|";
        long newest = current.optLong("updated_at", 0);
        int episode = from;
        String selected = null;
        JSONObject best = null;
        for (String key : PlayerProgressStore.keysWithPrefix(ctx, prefix)) {
            JSONObject rec = PlayerProgressStore.get(ctx, key);
            if (!PlayerProgressStore.foldNeeded(rec)) continue;
            int number;
            try { number = Integer.parseInt(key.substring(prefix.length())); }
            catch (NumberFormatException ignored) { continue; }
            if (!root.equals(key) && (number <= from || !root.equals(rec.optString("queue_root"))))
                continue;
            long time = rec.optLong("updated_at", 0);
            if (time < newest || (time == newest && number < episode)) continue;
            newest = time;
            selected = key;
            episode = number;
            best = rec;
        }
        if (best == null) return;
        String label = best.optString("queue_title", "");
        String show = current.optString("title", "") + " — ";
        if (label.startsWith(show)) label = label.substring(show.length());
        if (applyPosition(ctx, url, voice, from, episode, label, best.optLong("position_ms"),
                best.optLong("duration_ms"), best.optBoolean("finished")))
            PlayerProgressStore.markFolded(ctx, selected);
    }

    /** A bare update never moves the current episode or changes voice. */
    public static synchronized void updatePosition(Context ctx, String url,
                                                   String translation, int episode,
                                                   long positionMs, long durationMs,
                                                   boolean finished) {
        applyPosition(ctx, url, translation == null ? "0" : translation, episode, episode,
                "", positionMs, durationMs, finished);
    }

    private static boolean applyPosition(Context ctx, String url, String tr, int from,
                                         int episode, String label, long positionMs,
                                         long durationMs, boolean finished) {
        if (url == null || url.isEmpty()) return false;
        SharedPreferences prefs = store(ctx);
        JSONArray all = getAllProgress(ctx);
        try {
            for (int i = 0; i < all.length(); i++) {
                JSONObject it = all.optJSONObject(i);
                if (it == null || !url.equals(it.optString("url"))
                        || !tr.equals(it.optString("translation", ""))
                        || from != it.optInt("episode", 0)) continue;
                SharedPreferences.Editor edit = prefs.edit();
                if (from != episode) {
                    it.put("episode", episode).put("episode_title", label);
                    it.remove("duration_ms");
                    if (url.equals(prefs.getString("last_url", "")))
                        edit.putInt("last_episode", episode).putString("last_episode_title", label);
                }
                it.put("position_ms", finished ? 0 : Math.max(0, positionMs));
                if (durationMs > 0) it.put("duration_ms", durationMs);
                it.put("position_finished", finished);
                it.put("updated_at", System.currentTimeMillis());
                String encoded = all.toString();
                if (encoded == null) return false;
                edit.putString(KEY_PROGRESS, encoded).apply();
                return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    /** Saved in-episode resume position for exactly this
     *  serial+translation+episode, or 0 when there is none, the record
     *  is for another episode/translation, or the play was finished. */
    public static synchronized long getResumePositionMs(Context ctx, String url,
                                                        String translation, int episode) {
        JSONObject p = getProgress(ctx, url);
        if (p == null) return 0;
        String tr = translation == null ? "0" : translation;
        if (!tr.equals(p.optString("translation", ""))) return 0;
        if (episode != p.optInt("episode", 0)) return 0;
        if (p.optBoolean("position_finished", false)) return 0;
        return Math.max(0, p.optLong("position_ms", 0));
    }

    /** True when the progress record's episode was watched to the end. */
    public static synchronized boolean isProgressFinished(Context ctx, String url) {
        JSONObject p = getProgress(ctx, url);
        return p != null && p.optBoolean("position_finished", false);
    }

    public static synchronized void removeProgress(Context ctx, String url) {
        if (url == null || url.isEmpty()) return;
        JSONArray next = new JSONArray();
        JSONArray all = getAllProgress(ctx);
        for (int i = 0; i < all.length(); i++) {
            JSONObject it = all.optJSONObject(i);
            if (it != null && !url.equals(it.optString("url"))) next.put(it);
        }
        SharedPreferences.Editor e = store(ctx).edit()
                .putString(KEY_PROGRESS, next.toString());
        // Keep last_* honest too: a removed "continue" must not resurface
        // through seasonvar.resume.
        if (url.equals(store(ctx).getString("last_url", "")))
            e.remove("last_url").remove("last_title").remove("last_episode")
                    .remove("last_episode_title").remove("last_translation");
        e.apply();
    }

    /** Legacy single-slot resume for seasonvar.resume, byte-compatible
     *  with SeasonvarModule.resumeState; null when nothing was watched. */
    public static synchronized JSONObject resumeState(Context ctx) {
        SharedPreferences p = store(ctx);
        String url = p.getString("last_url", "");
        if (url == null || url.isEmpty()) return null;
        try {
            return new JSONObject()
                    .put("url", url)
                    .put("title", p.getString("last_title", ""))
                    .put("episode_title", p.getString("last_episode_title", ""))
                    .put("episode", p.getInt("last_episode", 0))
                    .put("translation", p.getString("last_translation", "0"));
        } catch (Exception e) {
            return null;
        }
    }

    // ----------------------------------------- preferred translation (§3.4)
    /** @return the stored translation key for this serial, or null. */
    public static synchronized String getPreferredTranslation(Context ctx, String url) {
        if (url == null || url.isEmpty()) return null;
        JSONObject map = readObject(store(ctx), KEY_TRANSLATION_PREFS);
        String value = map.optString(url, "");
        return value.isEmpty() ? null : value;
    }

    public static synchronized void setPreferredTranslation(Context ctx, String url,
                                                            String translation) {
        if (url == null || url.isEmpty() || translation == null) return;
        JSONObject map = readObject(store(ctx), KEY_TRANSLATION_PREFS);
        try { map.put(url, translation); } catch (Exception ignored) { }
        store(ctx).edit().putString(KEY_TRANSLATION_PREFS, map.toString()).apply();
    }

    public static synchronized void clearPreferredTranslation(Context ctx, String url) {
        if (url == null || url.isEmpty()) return;
        JSONObject map = readObject(store(ctx), KEY_TRANSLATION_PREFS);
        map.remove(url);
        store(ctx).edit().putString(KEY_TRANSLATION_PREFS, map.toString()).apply();
    }

    // --------------------------------------- last chosen season (0.4.8)
    /** The season page the viewer last chose for a serial, keyed by
     *  the site's serial_id (stable across the serial's season
     *  pages, unlike the per-season URLs everything else keys on).
     *  The card opens on the remembered season when it is opened
     *  without a deep link: the catalog/search tiles point at the
     *  LATEST season's page, and a viewer who switched to season 3
     *  yesterday should not have to switch again today. */
    public static synchronized String getLastSeasonUrl(Context ctx, int serialId) {
        if (serialId <= 0) return null;
        JSONObject map = readObject(store(ctx), KEY_SEASON_PREFS);
        String value = map.optString(String.valueOf(serialId), "");
        return value.isEmpty() ? null : value;
    }

    public static synchronized void setLastSeasonUrl(Context ctx, int serialId,
                                                     String seasonUrl) {
        if (serialId <= 0 || seasonUrl == null || seasonUrl.isEmpty()) return;
        JSONObject map = readObject(store(ctx), KEY_SEASON_PREFS);
        try { map.put(String.valueOf(serialId), seasonUrl); }
        catch (Exception ignored) { }
        store(ctx).edit().putString(KEY_SEASON_PREFS, map.toString()).apply();
    }

    // ------------------------------------------------ search history (§3.3)
    /** Recent queries, newest first, at most MAX_SEARCH_HISTORY. */
    public static synchronized List<String> getSearchHistory(Context ctx) {
        List<String> out = new ArrayList<>();
        JSONArray arr = readArray(store(ctx), KEY_SEARCH_HISTORY);
        for (int i = 0; i < arr.length(); i++) {
            String q = arr.optString(i, "");
            if (!q.isEmpty()) out.add(q);
        }
        return out;
    }

    public static synchronized void addSearchQuery(Context ctx, String query) {
        if (query == null) return;
        String q = query.trim();
        if (q.isEmpty()) return;
        JSONArray next = new JSONArray();
        next.put(q);
        for (String old : getSearchHistory(ctx)) {
            if (next.length() >= MAX_SEARCH_HISTORY) break;
            if (!old.equalsIgnoreCase(q)) next.put(old);
        }
        store(ctx).edit().putString(KEY_SEARCH_HISTORY, next.toString()).apply();
    }

    public static synchronized void removeSearchQuery(Context ctx, String query) {
        if (query == null) return;
        JSONArray next = new JSONArray();
        for (String old : getSearchHistory(ctx))
            if (!old.equalsIgnoreCase(query.trim())) next.put(old);
        store(ctx).edit().putString(KEY_SEARCH_HISTORY, next.toString()).apply();
    }

    public static synchronized void clearSearchHistory(Context ctx) {
        store(ctx).edit().remove(KEY_SEARCH_HISTORY).apply();
    }

    // ------------------------------------------------------------- helpers
    private static JSONArray readArray(SharedPreferences p, String key) {
        try {
            return new JSONArray(p.getString(key, "[]"));
        } catch (Exception e) {
            return new JSONArray();
        }
    }

    private static JSONObject readObject(SharedPreferences p, String key) {
        try {
            return new JSONObject(p.getString(key, "{}"));
        } catch (Exception e) {
            return new JSONObject();
        }
    }
}
