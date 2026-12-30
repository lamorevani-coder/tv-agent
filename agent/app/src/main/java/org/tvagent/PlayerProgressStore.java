package org.tvagent;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/** Playback progress written by PlayerActivity (agent 0.4.5).
 *
 *  The player is a generic surface: it knows nothing about modules.
 *  A caller that wants resume passes a "progress_key" intent extra;
 *  the player then records {position_ms, duration_ms, finished,
 *  updated_at} under that key in its own "player_progress" prefs on
 *  every pause, seek, periodic tick (5 s) and exit, and marks the
 *  record finished instead of storing a position once playback passes
 *  95% of the duration. The caller (the SeasonVar module) folds the
 *  record into its own store when its screens are shown again and
 *  clears it here. Plays without a progress_key record nothing. */
public final class PlayerProgressStore {
    private PlayerProgressStore() { }

    public static final String PREFS = "player_progress";
    /** At/above this share of the duration a play counts as finished. */
    public static final double FINISH_FRACTION = 0.95;

    public static SharedPreferences store(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void save(Context ctx, String key, long positionMs, long durationMs) {
        if (ctx == null || key == null || key.isEmpty()) return;
        boolean finished = durationMs > 0 && positionMs >= 0
                && positionMs >= (long) (durationMs * FINISH_FRACTION);
        try {
            JSONObject rec = new JSONObject()
                    .put("position_ms", finished ? 0 : Math.max(0, positionMs))
                    .put("duration_ms", Math.max(0, durationMs))
                    .put("finished", finished)
                    .put("updated_at", System.currentTimeMillis());
            store(ctx).edit().putString(key, rec.toString()).apply();
        } catch (Exception ignored) { }
    }

    /** The stored record for key, or null. */
    public static JSONObject get(Context ctx, String key) {
        if (ctx == null || key == null || key.isEmpty()) return null;
        String raw = store(ctx).getString(key, "");
        if (raw == null || raw.isEmpty()) return null;
        try {
            return new JSONObject(raw);
        } catch (Exception e) {
            return null;
        }
    }

    public static void clear(Context ctx, String key) {
        if (ctx == null || key == null || key.isEmpty()) return;
        store(ctx).edit().remove(key).apply();
    }

    /** Shared progress-key shape for module plays:
     *  "sv|<serial url>|<translation>|<episode>". The player treats it
     *  as opaque; the module composes and parses it. */
    public static String seasonvarKey(String serialUrl, String translation, int episode) {
        return "sv|" + (serialUrl == null ? "" : serialUrl)
                + "|" + (translation == null ? "0" : translation)
                + "|" + episode;
    }
}
