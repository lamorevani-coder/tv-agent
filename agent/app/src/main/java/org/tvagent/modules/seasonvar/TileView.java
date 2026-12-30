package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.text.TextUtils;
import android.util.AttributeSet;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerActivity;

import java.util.Iterator;

/** Serial tile (DESIGN-NEW.md §3.0, §1.4): poster 2:3, RU title below
 *  (16sp, 2 lines), then only the optional lines that are really present
 *  in the tile JSONObject — original title, meta line (year · country ·
 *  genres), rating chips, "N сезонов" badge. No field, no row, no empty
 *  space reserved for it (§2.2).
 *
 *  Tile fields: title, poster, url, page_id, optionally title_en,
 *  seasons, kinopoisk, imdb, year, country, genres (String or JSONArray).
 *  Rating values may be numbers or strings; they are shown through
 *  Theme.formatRating and a value that does not parse draws no chip.
 *
 *  Focus (§1.4): scale x1.06 in 120ms, amber 3dp frame around the
 *  poster, title in the main text color; unfocused — quiet 1dp frame
 *  and secondary title. Scaling never shifts neighbours. Click and
 *  long-click are the host's: children are neither clickable nor
 *  focusable, so listeners set on the tile itself receive everything
 *  (long-press OK is delivered as a long-click). */
public class TileView extends FrameLayout {

    /** Base catalog/grid card size in dp (task spec; Theme.POSTER_GRID_*). */
    public static final int DEFAULT_POSTER_W_DP = Theme.POSTER_GRID_W_DP; // 104
    public static final int DEFAULT_POSTER_H_DP = Theme.POSTER_GRID_H_DP; // 156

    private final FrameLayout posterFrame;
    private final ImageView poster;
    private final TextView seasonsBadge;
    private final TextView marksBadge;
    private final TextView title;
    private final TextView titleEn;
    private final TextView meta;
    private final LinearLayout chips;
    private final int posterWdp;
    private final int posterHdp;

    private JSONObject tile;
    private OnFocusChangeListener hostFocusListener;

    public TileView(Context ctx) {
        this(ctx, DEFAULT_POSTER_W_DP, DEFAULT_POSTER_H_DP);
    }

    public TileView(Context ctx, AttributeSet attrs) {
        this(ctx, DEFAULT_POSTER_W_DP, DEFAULT_POSTER_H_DP);
    }

    /** @param posterWdp poster width in dp; the text block takes the same width.
     *  @param posterHdp poster height in dp (104x156 for the base card). */
    public TileView(Context ctx, int posterWdp, int posterHdp) {
        super(ctx);
        this.posterWdp = posterWdp > 0 ? posterWdp : DEFAULT_POSTER_W_DP;
        this.posterHdp = posterHdp > 0 ? posterHdp : DEFAULT_POSTER_H_DP;
        int w = Theme.dp(ctx, this.posterWdp);
        int h = Theme.dp(ctx, this.posterHdp);

        setFocusable(true);
        setFocusableInTouchMode(false);
        setClickable(true);
        setLongClickable(true);
        setClipChildren(false);
        setClipToPadding(false);

        LinearLayout column = new LinearLayout(ctx);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClickable(false);
        column.setFocusable(false);
        addView(column, new LayoutParams(w, LayoutParams.WRAP_CONTENT));

        // ---- poster with badge overlay
        posterFrame = new FrameLayout(ctx);
        posterFrame.setBackground(Theme.cardBackground(ctx));
        posterFrame.setClickable(false);
        posterFrame.setFocusable(false);
        // Padding = the quiet frame, so the poster never jumps when the
        // 3dp focus frame replaces the 1dp one.
        posterFrame.setPadding(Theme.dp(ctx, Theme.FOCUS_BORDER_DP),
                Theme.dp(ctx, Theme.FOCUS_BORDER_DP),
                Theme.dp(ctx, Theme.FOCUS_BORDER_DP),
                Theme.dp(ctx, Theme.FOCUS_BORDER_DP));
        column.addView(posterFrame, new LinearLayout.LayoutParams(w, h));

        poster = new ImageView(ctx);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        poster.setClickable(false);
        poster.setFocusable(false);
        posterFrame.addView(poster, new FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        seasonsBadge = new TextView(ctx);
        Theme.style(seasonsBadge, Theme.SP_VOTES, Theme.TEXT, true);
        seasonsBadge.setBackground(Theme.chipBackground(ctx, false));
        seasonsBadge.setPadding(Theme.dp(ctx, 7), Theme.dp(ctx, 2),
                Theme.dp(ctx, 7), Theme.dp(ctx, 2));
        seasonsBadge.setClickable(false);
        seasonsBadge.setFocusable(false);
        seasonsBadge.setVisibility(GONE);
        FrameLayout.LayoutParams badgeLp = new FrameLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.END);
        badgeLp.setMargins(0, Theme.dp(ctx, 6), Theme.dp(ctx, 6), 0);
        posterFrame.addView(seasonsBadge, badgeLp);

        // Marks badge (0.4.9, wave 2): voice studio and/or a CC mark
        // at the poster's top-left — ONLY from fields the feed really
        // carries (studio is parsed by the service out of update
        // titles; a tile without the field draws no badge, nothing is
        // inferred from the title or guessed).
        marksBadge = new TextView(ctx);
        Theme.style(marksBadge, Theme.SP_VOTES, Theme.TEXT, true);
        marksBadge.setBackground(Theme.chipBackground(ctx, false));
        marksBadge.setPadding(Theme.dp(ctx, 7), Theme.dp(ctx, 2),
                Theme.dp(ctx, 7), Theme.dp(ctx, 2));
        marksBadge.setMaxLines(1);
        marksBadge.setEllipsize(TextUtils.TruncateAt.END);
        marksBadge.setClickable(false);
        marksBadge.setFocusable(false);
        marksBadge.setVisibility(GONE);
        FrameLayout.LayoutParams marksLp = new FrameLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.START);
        marksLp.setMargins(Theme.dp(ctx, 6), Theme.dp(ctx, 6), 0, 0);
        posterFrame.addView(marksBadge, marksLp);

        // ---- text block: only rows backed by data are visible
        title = new TextView(ctx);
        Theme.applyCardTitle(title);       // 16sp, 2 lines, ellipsis
        title.setTextColor(Theme.TEXT_SECONDARY); // main color only in focus (§1.4)
        title.setClickable(false);
        title.setFocusable(false);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                w, LayoutParams.WRAP_CONTENT);
        titleLp.topMargin = Theme.dp(ctx, 6);
        column.addView(title, titleLp);

        titleEn = new TextView(ctx);
        Theme.applyMeta(titleEn);
        titleEn.setMaxLines(1);
        titleEn.setEllipsize(TextUtils.TruncateAt.END);
        titleEn.setClickable(false);
        titleEn.setFocusable(false);
        titleEn.setVisibility(GONE);
        LinearLayout.LayoutParams enLp = new LinearLayout.LayoutParams(
                w, LayoutParams.WRAP_CONTENT);
        enLp.topMargin = Theme.dp(ctx, 2);
        column.addView(titleEn, enLp);

        meta = new TextView(ctx);
        Theme.applyMeta(meta);             // 14sp, secondary
        meta.setMaxLines(1);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        meta.setClickable(false);
        meta.setFocusable(false);
        meta.setVisibility(GONE);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                w, LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = Theme.dp(ctx, 2);
        column.addView(meta, metaLp);

        chips = new LinearLayout(ctx);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setClickable(false);
        chips.setFocusable(false);
        chips.setVisibility(GONE);
        LinearLayout.LayoutParams chipsLp = new LinearLayout.LayoutParams(
                w, LayoutParams.WRAP_CONTENT);
        chipsLp.topMargin = Theme.dp(ctx, 5);
        column.addView(chips, chipsLp);

        super.setOnFocusChangeListener((v, hasFocus) -> {
            applyFocusLook(hasFocus);
            if (hostFocusListener != null) hostFocusListener.onFocusChange(v, hasFocus);
        });
    }

    /** The host may still observe focus; the internal §1.4 look always runs. */
    @Override
    public void setOnFocusChangeListener(OnFocusChangeListener l) {
        hostFocusListener = l;
    }

    // ------------------------------------------------------------------ data
    /** Bind a tile JSONObject. Safe to call again on a recycled tile:
     *  PosterLoader tags the ImageView, a stale load never lands. */
    public void bind(JSONObject data) {
        tile = data;
        if (data == null) {
            PosterLoader.get(getContext()).clear(poster);
            title.setText("");
            refreshOptionalRows();
            return;
        }
        PosterLoader.get(getContext()).load(poster,
                emptyToNull(SeasonvarClient.str(data, "poster")),
                data.optInt("page_id", 0),
                Theme.dp(getContext(), posterWdp),
                Theme.dp(getContext(), posterHdp));
        title.setText(SeasonvarClient.str(data, "title"));
        refreshOptionalRows();
    }

    /** Merge enrichment fields (cardmeta: ratings, year, country, genres,
     *  seasons, title_en, ...) into the bound tile and refresh only the
     *  optional rows — no view recreation, no poster reload, focus and
     *  grid position untouched. A null JSONObject value removes the row. */
    public void enrich(JSONObject metaData) {
        if (metaData == null) return;
        if (tile == null) tile = new JSONObject();
        Iterator<String> keys = metaData.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            Object value = metaData.opt(key);
            try {
                if (value == null || value == JSONObject.NULL) tile.remove(key);
                else tile.put(key, value);
            } catch (Exception ignored) { }
        }
        if (metaData.has("title")) title.setText(SeasonvarClient.str(tile, "title"));
        refreshOptionalRows();
    }

    public JSONObject getTile() { return tile; }

    public int getPageId() { return tile == null ? 0 : tile.optInt("page_id", 0); }

    public String getUrl() { return tile == null ? "" : tile.optString("url", ""); }

    public int getPosterWidthDp() { return posterWdp; }

    public int getPosterHeightDp() { return posterHdp; }

    // --------------------------------------------------------------- rendering
    private void refreshOptionalRows() {
        JSONObject d = tile;
        Context ctx = getContext();

        String en = d == null ? "" : SeasonvarClient.str(d, "title_en");
        titleEn.setText(en);
        titleEn.setVisibility(en.isEmpty() ? GONE : VISIBLE);

        String metaLine = buildMetaLine(d);
        meta.setText(metaLine);
        meta.setVisibility(metaLine.isEmpty() ? GONE : VISIBLE);

        int seasons = d == null ? 0 : optIntFlexible(d, "seasons");
        if (seasons > 0) {
            seasonsBadge.setText(seasons + " " + seasonsWord(seasons));
            seasonsBadge.setVisibility(VISIBLE);
        } else {
            seasonsBadge.setVisibility(GONE);
        }

        String marks = d == null ? "" : buildMarks(d);
        marksBadge.setText(marks);
        marksBadge.setVisibility(marks.isEmpty() ? GONE : VISIBLE);

        chips.removeAllViews();
        if (d != null) {
            addRatingChip(ctx, true, rawRating(d, "kinopoisk"));
            addRatingChip(ctx, false, rawRating(d, "imdb"));
        }
        if (chips.getChildCount() == 2) {
            // Both ratings on one narrow tile (0.5.0): at the base
            // 15sp the pair («КП 7.5» + «IMDb 7.6» + paddings +
            // margin) is wider than a 104dp tile, and the second
            // chip used to be crushed into a vertical pill on the
            // live TV. Shrink the PAIR together — same size, same
            // padding — so both stay one-line components.
            for (int i = 0; i < 2; i++) {
                TextView chip = (TextView) chips.getChildAt(i);
                chip.setTextSize(12.5f);
                chip.setPadding(Theme.dp(ctx, 6), Theme.dp(ctx, 3),
                        Theme.dp(ctx, 6), Theme.dp(ctx, 3));
            }
        }
        chips.setVisibility(chips.getChildCount() > 0 ? VISIBLE : GONE);
    }

    private void addRatingChip(Context ctx, boolean kinopoisk, String raw) {
        TextView chip = Theme.ratingChip(ctx, kinopoisk, raw); // null = no field, no chip
        if (chip == null) return;
        chip.setClickable(false);
        chip.setFocusable(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        if (chips.getChildCount() > 0) lp.leftMargin = Theme.dp(ctx, 6);
        chips.addView(chip, lp);
    }

    private void applyFocusLook(boolean focused) {
        animate().cancel();
        animate().scaleX(focused ? Theme.FOCUS_SCALE : 1f)
                .scaleY(focused ? Theme.FOCUS_SCALE : 1f)
                .setDuration(Theme.FOCUS_ANIM_MS)
                .start();
        posterFrame.setBackground(focused
                ? Theme.focusBackground(getContext())
                : Theme.cardBackground(getContext()));
        title.setTextColor(focused ? Theme.TEXT : Theme.TEXT_SECONDARY);
        setElevation(focused ? Theme.dp(getContext(), 8) : 0f);
        if (focused) bringToFront(); // scaled tile must draw over neighbours
    }

    // ---------------------------------------------------------------- helpers
    /** Studio / subtitle marks for the poster badge, from fields the
     *  item actually carries; "" when it carries neither. */
    private static String buildMarks(JSONObject d) {
        StringBuilder sb = new StringBuilder();
        appendPart(sb, SeasonvarClient.str(d, "studio"));
        boolean subs = d.optBoolean("subs", false)
                || !SeasonvarClient.str(d, "subtitle").isEmpty();
        if (subs) appendPart(sb, "CC");
        return sb.toString();
    }

    private static String buildMetaLine(JSONObject d) {
        if (d == null) return "";
        StringBuilder sb = new StringBuilder();
        appendPart(sb, yearString(d));
        appendPart(sb, SeasonvarClient.str(d, "country"));
        appendPart(sb, genresString(d.opt("genres")));
        if (sb.length() == 0) {
            // «Мои обновления» group tile (0.5.0, Qwen wave 1): the
            // tile carries the group's new-entry count as its own
            // field — the meta line states it plainly («+N» as a
            // number of new episodes, from the feed count itself).
            int fresh = d.optInt("new_count", 0);
            if (fresh > 0) {
                sb.append("+").append(fresh).append(" ")
                        .append(newWord(fresh));
                return sb.toString();
            }
            // Resume-point caption (0.4.9, Kimi proposal #1's new
            // part): a «Продолжить просмотр» tile is a progress
            // record, not a catalog item — it has no year/country,
            // so its meta line names the episode and the point to
            // resume from, from the record's own fields.
            int episode = d.optInt("episode", 0);
            if (episode > 0) {
                sb.append("Серия ").append(episode);
                long pos = d.optLong("position_ms", 0);
                if (pos > 0 && !d.optBoolean("position_finished", false))
                    sb.append(" · с ").append(PlayerActivity.formatTime(pos));
            }
        }
        return sb.toString();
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

    /** Rating as the raw string Theme.formatRating expects, from a JSON
     *  number or string; "" when absent (a real 0 is dropped by Theme too). */
    private static String rawRating(JSONObject d, String key) {
        Object v = d.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        return v.toString().trim();
    }

    private static int optIntFlexible(JSONObject d, String key) {
        Object v = d.opt(key);
        if (v instanceof Number) return ((Number) v).intValue();
        if (v instanceof String) {
            try { return Integer.parseInt(((String) v).trim()); }
            catch (Exception e) { return 0; }
        }
        return 0;
    }

    static String newWord(int n) {
        int mod100 = n % 100, mod10 = n % 10;
        if (mod100 >= 11 && mod100 <= 14) return "новых серий";
        if (mod10 == 1) return "новая серия";
        if (mod10 >= 2 && mod10 <= 4) return "новые серии";
        return "новых серий";
    }

    static String seasonsWord(int n) {
        int mod100 = n % 100, mod10 = n % 10;
        if (mod100 >= 11 && mod100 <= 14) return "сезонов";
        if (mod10 == 1) return "сезон";
        if (mod10 >= 2 && mod10 <= 4) return "сезона";
        return "сезонов";
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}
