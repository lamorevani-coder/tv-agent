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
 *  record into its own store when its screens are shown again — since
 *  0.4.7 it MARKS the record folded (markFolded) instead of clearing
 *  it: this store is the single source of truth for resume, and the
 *  relay road's seasonvar.play relies on the player's self-resume
 *  reading the record long after any fold (the 0.4.6 fold-and-clear
 *  silently killed relay resume, Kimi audit). A fresh save() replaces
 *  the record wholesale, dropping the folded mark. Plays without a
 *  progress_key record nothing. */
public final class PlayerProgressStore {
    private PlayerProgressStore() { }

    public static final String PREFS = "player_progress";
    /** At/above this share of the duration a play counts as finished. */
    public static final double FINISH_FRACTION = 0.95;

    public static SharedPreferences store(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static void save(Context ctx, String key, long positionMs, long durationMs) {
        record(ctx, key, positionMs, durationMs, false, null, null);
    }

    /** The root key connects a queued item to the exact play the caller
     *  started. A late save from some other queue cannot advance it. */
    static void record(Context ctx, String key, long positionMs, long durationMs,
                       boolean seek, String queueRoot, String title) {
        if (ctx == null || key == null || key.isEmpty()) return;
        boolean finished = !seek && durationMs > 0 && positionMs >= 0
                && positionMs >= (long) (durationMs * FINISH_FRACTION);
        try {
            JSONObject rec = new JSONObject()
                    .put("position_ms", finished ? 0 : Math.max(0, positionMs))
                    .put("duration_ms", Math.max(0, durationMs))
                    .put("finished", finished)
                    .put("updated_at", System.currentTimeMillis());
            if (queueRoot != null && !queueRoot.isEmpty()) {
                rec.put("queue_root", queueRoot);
                rec.put("queue_title", title);
            }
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

    /** Position save after a SEEK (0.4.7): a seek alone never marks a
     *  play finished — the 95% rule in save() turned a stray rewind
     *  into the last 5% into a "watched" record and wiped the resume
     *  point (Kimi audit). finished is stored false; a record that was
     *  finished and is seeked back into the middle honestly un-finishes. */
    public static void saveSeek(Context ctx, String key, long positionMs, long durationMs) {
        record(ctx, key, positionMs, durationMs, true, null, null);
    }

    /** Mark a record as folded into the module store at its current
     *  updated_at (0.4.7). The record itself — position included —
     *  STAYS: the player's self-resume (the relay road) reads it.
     *  foldNeeded() is false until the player saves again. */
    public static void markFolded(Context ctx, String key) {
        JSONObject rec = get(ctx, key);
        if (rec == null) return;
        try {
            rec.put("folded_at", rec.optLong("updated_at", 0));
            store(ctx).edit().putString(key, rec.toString()).apply();
        } catch (Exception ignored) { }
    }

    /** True when the record holds data the module has not folded yet. */
    public static boolean foldNeeded(JSONObject rec) {
        if (rec == null) return false;
        return rec.optLong("folded_at", -1) != rec.optLong("updated_at", -2);
    }

    /** All stored keys with this prefix (0.4.7): the module fold walks
     *  every episode record of one serial, not only the episode its
     *  own store currently points at — a relay-road play of another
     *  episode must fold too. */
    public static java.util.List<String> keysWithPrefix(Context ctx, String prefix) {
        java.util.List<String> out = new java.util.ArrayList<>();
        if (ctx == null || prefix == null) return out;
        try {
            for (String k : store(ctx).getAll().keySet())
                if (k != null && k.startsWith(prefix)) out.add(k);
        } catch (Exception ignored) { }
        return out;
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
