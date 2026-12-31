package org.tvagent.modules.seasonvar;

import android.content.Context;

import org.json.JSONObject;
import org.tvagent.Prefs;
import org.tvagent.Updater;

import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Data door for the SeasonVar module: the module talks ONLY to its own
 *  relay (/agent/seasonvar/*, device-token auth — the same pattern as
 *  /agent/update.json). The relay proxies to the server-side SeasonVar
 *  catalog service, which holds the seasonvar.ru session. The TV never
 *  contacts the site and never sees credentials or cookies. */
public final class SeasonvarClient {
    private SeasonvarClient() { }

    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build();

    // The play door can spend 45 s resolving a file, including the
    // initial card request. Keep the shorter timeout for browsing.
    private static final OkHttpClient PLAY_HTTP = HTTP.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(50, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build();

    /** String field that treats an explicit JSON null as absent.
     *  Android's org.json optString returns the literal string "null"
     *  for a JSON null value; in 0.4.3 that leaked onto the details
     *  screen as a translation chip reading «null» and turned a null
     *  poster into the unusable URL "null", defeating the page-id
     *  fallback. Every user-visible string from a payload goes
     *  through here. */
    public static String str(JSONObject o, String key) {
        if (o == null) return "";
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        String s = v.toString().trim();
        return "null".equals(s) ? "" : s;
    }

    public static JSONObject get(Context ctx, String kind, String query) throws Exception {
        Prefs prefs = Prefs.load(ctx);
        String base = Updater.httpBase(prefs.relayUrl);
        if (base.isEmpty()) throw new Exception("module_error: relay_not_configured");
        String url = base + "/agent/seasonvar/" + kind + (query == null ? "" : query);
        Request req = new Request.Builder().url(url)
                .header("X-Device-Token", prefs.token).build();
        OkHttpClient client = "play".equals(kind) ? PLAY_HTTP : HTTP;
        try (Response resp = client.newCall(req).execute()) {
            String body = resp.body() == null ? "" : resp.body().string();
            if (!resp.isSuccessful()) throw new Exception("module_error: seasonvar_http_" + resp.code());
            JSONObject out = new JSONObject(body);
            if (!out.optBoolean("ok", false))
                throw new Exception("module_error: " + out.optString("error", "seasonvar_error"));
            return out;
        }
    }

    public static JSONObject status(Context ctx) throws Exception {
        return get(ctx, "status", null);
    }

    public static JSONObject updates(Context ctx) throws Exception {
        return get(ctx, "updates", null);
    }

    public static JSONObject search(Context ctx, String q) throws Exception {
        return get(ctx, "search", "?q=" + java.net.URLEncoder.encode(q, "UTF-8"));
    }

    public static JSONObject serial(Context ctx, String serialUrl) throws Exception {
        return get(ctx, "serial", "?url=" + java.net.URLEncoder.encode(serialUrl, "UTF-8"));
    }

    /** Full serial card (DESIGN-NEW.md §2.3, §4.3): everything serial()
     *  returns plus the honest meta block. Addressed by the season page
     *  url and/or by page_id; both parameters are passed through as-is,
     *  each only when actually given. */
    public static JSONObject card(Context ctx, String serialUrl, int pageId) throws Exception {
        StringBuilder q = new StringBuilder();
        if (serialUrl != null && !serialUrl.isEmpty())
            q.append(q.length() == 0 ? "?" : "&").append("url=").append(enc(serialUrl));
        if (pageId > 0)
            q.append(q.length() == 0 ? "?" : "&").append("page_id=").append(pageId);
        return get(ctx, "card", q.length() == 0 ? null : q.toString());
    }

    /** Batch tile enrichment (DESIGN-NEW.md §2.4, §4.3): a map
     *  page_id -> meta block, served only from the service's ready
     *  cache; ids without a cached record are simply absent from the
     *  map. Never called with an empty list. */
    public static JSONObject cardmeta(Context ctx, int[] ids) throws Exception {
        if (ids == null || ids.length == 0)
            return new JSONObject().put("ok", true).put("cardmeta", new JSONObject());
        StringBuilder q = new StringBuilder("?ids=");
        boolean first = true;
        for (int id : ids) {
            if (id <= 0) continue;
            if (!first) q.append(',');
            q.append(id);
            first = false;
        }
        if (first)
            return new JSONObject().put("ok", true).put("cardmeta", new JSONObject());
        return get(ctx, "cardmeta", q.toString());
    }

    /** Account lists (/resume on the site) via the relay door. Fails
     *  with session_required while the service runs as guest. */
    public static JSONObject resume(Context ctx) throws Exception {
        return get(ctx, "resume", null);
    }

    /** The site's top for a period (0.4.7): "day" | "week" | "month"
     *  -> {"items": [...]} in the site's own order, same item shape
     *  as search. */
    public static JSONObject top(Context ctx, String period) throws Exception {
        return top(ctx, period, null);
    }

    /** Top with a quality cut (0.4.9): quality "fhd" | "hd" | "subs"
     *  (the site's own top checkboxes) or null for the full list. */
    public static JSONObject top(Context ctx, String period, String quality)
            throws Exception {
        String q = "?period=" + enc(period == null ? "day" : period);
        if (quality != null && !quality.isEmpty())
            q += "&quality=" + enc(quality);
        return get(ctx, "top", q);
    }

    /** «Скоро на сайте» (0.4.9): the site's upcoming list with its own
     *  approximate dates -> {"items": [...]}. */
    public static JSONObject soon(Context ctx) throws Exception {
        return get(ctx, "soon", null);
    }

    /** Full relay URL of the play door for ONE episode (0.4.7): the
     *  player GETs it at next-episode transition time to resolve the
     *  file fresh (secureMark rotates; a URL resolved when the
     *  current episode started is dead by then). "" when the relay
     *  base is not configured — the caller then simply passes no
     *  resolve URL and the player uses its baked fallback. */
    public static String playUrl(Context ctx, String serialUrl, String translation,
                                 int episode) {
        try {
            Prefs prefs = Prefs.load(ctx);
            String base = Updater.httpBase(prefs.relayUrl);
            if (base.isEmpty()) return "";
            return base + "/agent/seasonvar/play?url=" + enc(serialUrl)
                    + "&translation=" + enc(translation == null ? "0" : translation)
                    + "&episode=" + episode;
        } catch (Exception e) {
            return "";
        }
    }

    /** Filter dictionaries of the site's own catalog filter (genres,
     *  countries, years, sorts, origins) for the catalog screen. */
    public static JSONObject filters(Context ctx) throws Exception {
        return get(ctx, "filters", null);
    }

    /** One page of the filtered catalog. Null/empty parameters are
     *  omitted; the service applies the site's own filter endpoint and
     *  paginates the full list it returns. */
    public static JSONObject catalog(Context ctx, String origin, String country,
                                     Integer genre, Integer year, String sort,
                                     int page) throws Exception {
        return catalog(ctx, origin, country, genre, year, sort, page,
                false, false, false);
    }

    /** Catalog with the site's quality checkboxes (0.4.9): FullHD,
     *  HD, subtitles — the home filter's own filter[fhd]/filter[hd]/
     *  filter[sub] fields, applied server-side by the service. */
    public static JSONObject catalog(Context ctx, String origin, String country,
                                     Integer genre, Integer year, String sort,
                                     int page, boolean fhd, boolean hd,
                                     boolean subs) throws Exception {
        StringBuilder q = new StringBuilder("?");
        if (origin != null && !origin.isEmpty()) q.append("origin=").append(enc(origin)).append("&");
        if (country != null && !country.isEmpty()) q.append("country=").append(enc(country)).append("&");
        if (genre != null) q.append("genre=").append(genre).append("&");
        if (year != null) q.append("year=").append(year).append("&");
        if (sort != null && !sort.isEmpty()) q.append("sort=").append(enc(sort)).append("&");
        if (fhd) q.append("fhd=1&");
        if (hd) q.append("hd=1&");
        if (subs) q.append("subs=1&");
        q.append("page=").append(page);
        return get(ctx, "catalog", q.toString());
    }

    private static String enc(String s) throws Exception {
        return java.net.URLEncoder.encode(s, "UTF-8");
    }
}
