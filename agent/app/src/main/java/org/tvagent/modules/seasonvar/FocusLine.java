package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerActivity;

/** Stable two-line summary with a separate, optional local viewing status. */
public class FocusLine extends LinearLayout {
    public static final int FIXED_HEIGHT_DP = 74;
    private static final int TITLE_H_DP = 25;
    private static final int LINE_H_DP = 18;

    private final TextView titleView;
    private final TextView metaView;
    private final TextView contextView;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Runnable pending;

    public FocusLine(Context ctx) {
        super(ctx);
        setOrientation(VERTICAL);
        setFocusable(false);
        setBackgroundColor(Theme.BG_DEEP);
        setClipChildren(true);
        setClipToPadding(true);
        setPadding(Theme.dp(ctx, 8), 0, Theme.dp(ctx, 8), 0);
        View divider = new View(ctx);
        divider.setBackgroundColor(Theme.BORDER);
        divider.setFocusable(false);
        addView(divider, new LayoutParams(LayoutParams.MATCH_PARENT,
                Math.max(1, Theme.dp(ctx, 1))));

        titleView = new TextView(ctx);
        Theme.style(titleView, 19, Theme.TEXT, true);
        titleView.setSingleLine(true);
        titleView.setGravity(android.view.Gravity.BOTTOM);
        titleView.setEllipsize(TextUtils.TruncateAt.END);
        titleView.setFocusable(false);
        addView(titleView, new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, TITLE_H_DP)));

        metaView = new TextView(ctx);
        Theme.applyMeta(metaView);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        metaView.setFocusable(false);
        LayoutParams metaLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, LINE_H_DP));
        metaLp.topMargin = Theme.dp(ctx, 3);
        addView(metaView, metaLp);

        contextView = new TextView(ctx);
        Theme.style(contextView, Theme.SP_META, Theme.ACCENT, false);
        contextView.setSingleLine(true);
        contextView.setEllipsize(TextUtils.TruncateAt.END);
        contextView.setFocusable(false);
        LayoutParams ctxLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, LINE_H_DP));
        ctxLp.topMargin = Theme.dp(ctx, 2);
        addView(contextView, ctxLp);

        render(null, null);
    }

    /** The zone never negotiates its height: exactly FIXED_HEIGHT_DP
     *  whatever the parent offers and whatever text is inside. */
    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(
                Theme.dp(getContext(), FIXED_HEIGHT_DP), MeasureSpec.EXACTLY));
    }

    /** Show this tile (coalesced); null clears the line. */
    public void show(JSONObject tile) {
        show(tile, null);
    }

    /** Show this tile with an explicit context line (may be null). */
    public void show(JSONObject tile, String contextOverride) {
        if (pending != null) ui.removeCallbacks(pending);
        if (tile == null) {
            render(null, null);
            return;
        }
        final JSONObject t = tile;
        final String c = contextOverride;
        pending = () -> render(t, c);
        ui.postDelayed(pending, 120);
    }

    @Override protected void onDetachedFromWindow() {
        if (pending != null) ui.removeCallbacks(pending);
        super.onDetachedFromWindow();
    }

    private void render(JSONObject tile, String contextOverride) {
        if (tile == null) {
            titleView.setText("");
            metaView.setText("");
            contextView.setText("");
            return;
        }
        Context ctx = getContext();
        titleView.setText(SeasonvarClient.str(tile, "title"));

        StringBuilder meta = new StringBuilder();
        appendPart(meta, yearString(tile));
        appendPart(meta, SeasonvarClient.str(tile, "country"));
        appendPart(meta, genresString(tile.opt("genres")));
        // «Скоро на сайте» tiles carry the site's own date line
        // instead of year/genres (0.4.9).
        appendPart(meta, SeasonvarClient.str(tile, "date"));
        String kp = ratingText("КП", tile, "kinopoisk");
        appendPart(meta, kp);
        String im = ratingText("IMDb", tile, "imdb");
        appendPart(meta, im);
        int seasons = tile.optInt("seasons", 0);
        if (seasons > 0) appendPart(meta, seasons + " " + TileView.seasonsWord(seasons));
        appendPart(meta, SeasonvarClient.str(tile, "studio"));
        if (tile.optBoolean("subs") || !SeasonvarClient.str(tile, "subtitle").isEmpty())
            appendPart(meta, "Субтитры");
        appendPart(meta, SeasonvarClient.str(tile, "title_en"));
        metaView.setText(meta.toString());
        metaView.setVisibility(meta.length() == 0 ? GONE : VISIBLE);

        contextView.setText(contextOverride != null
                ? contextOverride : localContext(ctx, tile));
    }

    /** «Продолжить: N серия · с M:SS» from the progress record, plus
     *  «В моих сериалах» for a favorite — only what LocalStore knows. */
    private static String localContext(Context ctx, JSONObject tile) {
        String url = tile.optString("url", "");
        if (url.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        JSONObject p = LocalStore.getProgress(ctx, url);
        int episode = LocalStore.nextEpisode(p);
        if (episode > 0) {
            sb.append("Продолжить с серии ").append(episode);
            long pos = p.optBoolean("position_finished", false)
                    ? 0 : p.optLong("position_ms", 0);
            if (pos > 0) sb.append(" · с ").append(PlayerActivity.formatTime(pos));
        }
        if (LocalStore.isFavorite(ctx, url)) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append("В моих сериалах");
        }
        return sb.toString();
    }

    private static String ratingText(String label, JSONObject d, String key) {
        Object v = d.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        String f = Theme.formatRating(v.toString().trim());
        return f.isEmpty() ? "" : label + " " + f;
    }

    private static void appendPart(StringBuilder sb, String part) {
        if (part == null || part.isEmpty()) return;
        if (sb.length() > 0) sb.append(" · ");
        sb.append(part);
    }

    private static String yearString(JSONObject d) {
        Object y = d.opt("year");
        if (y == null || y == JSONObject.NULL) return "";
        if (y instanceof Number) {
            int v = ((Number) y).intValue();
            return v > 0 ? String.valueOf(v) : "";
        }
        return y.toString().trim();
    }

    private static String genresString(Object genres) {
        if (genres == null || genres == JSONObject.NULL) return "";
        if (genres instanceof JSONArray) {
            JSONArray a = (JSONArray) genres;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                String g = a.optString(i, "").trim();
                if (g.isEmpty()) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(g);
            }
            return sb.toString();
        }
        return genres.toString().trim();
    }
}
