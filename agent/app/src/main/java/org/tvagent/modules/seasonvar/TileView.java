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

import org.json.JSONObject;

import java.util.Iterator;

/** Fixed poster and two title lines. Loading metadata never moves another tile. */
public class TileView extends FrameLayout {

    /** Base catalog/grid card size in dp (task spec; Theme.POSTER_GRID_*). */
    public static final int DEFAULT_POSTER_W_DP = Theme.POSTER_GRID_W_DP; // 104
    public static final int DEFAULT_POSTER_H_DP = Theme.POSTER_GRID_H_DP; // 156

    private final FrameLayout posterFrame;
    private final ImageView poster;
    private final TextView badge;
    private final TextView title;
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

        posterFrame = new FrameLayout(ctx);
        posterFrame.setBackground(Theme.cardBackground(ctx));
        posterFrame.setClipToOutline(true);
        poster = new ImageView(ctx);
        poster.setScaleType(ImageView.ScaleType.CENTER_CROP);
        posterFrame.addView(poster, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        badge = new TextView(ctx);
        Theme.style(badge, 12, Theme.TEXT, true);
        badge.setSingleLine(true);
        badge.setEllipsize(TextUtils.TruncateAt.END);
        badge.setBackground(Theme.cardBackground(ctx, 0xe509101b, 0, 0));
        badge.setPadding(Theme.dp(ctx, 6), Theme.dp(ctx, 3), Theme.dp(ctx, 6), Theme.dp(ctx, 3));
        LayoutParams overlay = new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        int margin = Theme.dp(ctx, 7);
        overlay.setMargins(margin, margin, margin, 0);
        posterFrame.addView(badge, overlay);
        column.addView(posterFrame, new LinearLayout.LayoutParams(w, h));
        title = new TextView(ctx);
        Theme.applyCardTitle(title);
        title.setLines(2);
        title.setPadding(0, Theme.dp(ctx, 6), 0, 0);
        column.addView(title, new LinearLayout.LayoutParams(w, LayoutParams.WRAP_CONTENT));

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
        String name = SeasonvarClient.str(data, "title");
        String shortName = MyUpdatesScreen.episodeFromTitle(name) > 0
                ? MyUpdatesScreen.serialTitleFromUpdate(name) : "";
        title.setText(shortName.isEmpty() ? name : shortName);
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
        String text = "";
        if (tile != null) {
            int fresh = tile.optInt("new_count");
            int episode = LocalStore.nextEpisode(tile);
            String name = SeasonvarClient.str(tile, "title");
            int feedEpisode = MyUpdatesScreen.episodeFromTitle(name);
            int season = MyUpdatesScreen.seasonFromTitle(name);
            String date = SeasonvarClient.str(tile, "date");
            String kp = Theme.formatRating(SeasonvarClient.str(tile, "kinopoisk"));
            String imdb = Theme.formatRating(SeasonvarClient.str(tile, "imdb"));
            if (fresh > 0) text = "+" + fresh;
            else if (episode > 0) text = "Серия " + episode;
            else if (feedEpisode > 0) text = season > 0
                    ? "С" + season + "   ·   Э" + feedEpisode : "Серия " + feedEpisode;
            else if (!date.isEmpty() && date.length() <= 14) text = date;
            else if (!kp.isEmpty()) text = "КП " + kp;
            else if (!imdb.isEmpty()) text = "IMDb " + imdb;
            else if (tile.optInt("seasons") > 0)
                text = tile.optInt("seasons") + " " + seasonsWord(tile.optInt("seasons"));
            else text = SeasonvarClient.str(tile, "studio");
            badge.setTextColor(fresh > 0 ? Theme.SUCCESS : Theme.TEXT);
        }
        badge.setText(text);
        badge.setVisibility(text.isEmpty() ? GONE : VISIBLE);
        setContentDescription(title.getText() + (text.isEmpty() ? "" : ". " + text));
    }

    private void applyFocusLook(boolean focused) {
        animate().scaleX(focused ? Theme.FOCUS_SCALE : 1f)
                .scaleY(focused ? Theme.FOCUS_SCALE : 1f)
                .setDuration(Theme.FOCUS_ANIM_MS)
                .start();
        posterFrame.setForeground(focused
                ? Theme.cardBackground(getContext(), 0, Theme.ACCENT, Theme.FOCUS_BORDER_DP) : null);
        title.setTextColor(focused ? Theme.ACCENT : Theme.TEXT);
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
