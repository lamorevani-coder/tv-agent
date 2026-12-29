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

    public static JSONObject get(Context ctx, String kind, String query) throws Exception {
        Prefs prefs = Prefs.load(ctx);
        String base = Updater.httpBase(prefs.relayUrl);
        if (base.isEmpty()) throw new Exception("module_error: relay_not_configured");
        String url = base + "/agent/seasonvar/" + kind + (query == null ? "" : query);
        Request req = new Request.Builder().url(url)
                .header("X-Device-Token", prefs.token).build();
        try (Response resp = HTTP.newCall(req).execute()) {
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

    /** Account lists (/resume on the site) via the relay door. Fails
     *  with session_required while the service runs as guest. */
    public static JSONObject resume(Context ctx) throws Exception {
        return get(ctx, "resume", null);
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
        StringBuilder q = new StringBuilder("?");
        if (origin != null && !origin.isEmpty()) q.append("origin=").append(enc(origin)).append("&");
        if (country != null && !country.isEmpty()) q.append("country=").append(enc(country)).append("&");
        if (genre != null) q.append("genre=").append(genre).append("&");
        if (year != null) q.append("year=").append(year).append("&");
        if (sort != null && !sort.isEmpty()) q.append("sort=").append(enc(sort)).append("&");
        q.append("page=").append(page);
        return get(ctx, "catalog", q.toString());
    }

    private static String enc(String s) throws Exception {
        return java.net.URLEncoder.encode(s, "UTF-8");
    }
}
