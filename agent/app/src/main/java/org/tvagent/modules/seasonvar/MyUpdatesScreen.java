package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** «Мои обновления» (0.4.7, Kimi proposal wave 1 #2): the shared
 *  /api/updates feed filtered ON THE DEVICE to the viewer's own
 *  serials — favorites («Мои сериалы») plus everything with a local
 *  progress record. The service keeps serving one common feed; whose
 *  serials are "mine" never leaves the TV. Entries are grouped per
 *  serial with a local counter of new episodes in the feed; opening
 *  a group deep-links to the exact latest episode (wave 1 #3).
 *
 *  Honest empty states: no own serials yet, or own serials without
 *  updates in today's feed — two different texts, neither invents
 *  content. */
public class MyUpdatesScreen extends LinearLayout {

    private static final int COLUMNS = 7;

    private static final Pattern SEASON_RE = Pattern.compile("\\((\\d+)\\s*сезон");
    private static final Pattern EPISODE_RE =
            Pattern.compile(",\\s*(\\d+)(?:\\s*[-–]\\s*\\d+)?\\s*сери");

    /** One serial's updates in the feed, newest entry first. */
    private static final class Group {
        JSONObject tile;          // {url, page_id, title} for the grid
        int count;
        int latestSeason;
        int latestEpisode;
        /** Day of the newest entry, from the feed's own pubDate
         *  (0.5.0): «Сегодня» / «Вчера» / «30 декабря», or null when
         *  the date did not parse — never guessed. */
        String dayLabel;
    }

    private final ScreenHost host;
    private final TextView heading;
    private final TextView status;
    private final TextView browse;
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private final List<Group> groups = new ArrayList<>();
    private int generation = 0;

    public MyUpdatesScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        Theme.screenInsets(this);
        setClipChildren(true);
        setClipToPadding(true);

        heading = new TextView(ctx);
        heading.setText("Мои обновления");
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        addView(heading);

        status = new TextView(ctx);
        Theme.applyBody(status);
        status.setFocusable(false);
        LayoutParams statusLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = Theme.dp(ctx, 16);
        addView(status, statusLp);
        browse = new TextView(ctx);
        browse.setText("В каталог");
        browse.setFocusable(true);
        browse.setOnClickListener(v -> host.goCatalog());
        browse.setOnFocusChangeListener((v, focused) -> Theme.option(browse, false, focused));
        Theme.option(browse, false, false);
        LayoutParams button = new LayoutParams(LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 40));
        button.topMargin = Theme.dp(ctx, 18);
        addView(browse, button);

        focusLine = new FocusLine(ctx);
        grid = new FocusGrid(ctx, COLUMNS);
        grid.setGapsDp(16, 16);
        grid.setOnTileClickListener((tile, data, index) -> openGroup(index));
        grid.setOnTileFocusListener((tile, data, index) -> {
            Group g = index >= 0 && index < groups.size() ? groups.get(index) : null;
            focusLine.show(data, g == null ? null : groupContext(g));
        });
        LayoutParams gridLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Theme.dp(ctx, 16);
        addView(grid, gridLp);

        addView(focusLine);

        refresh();
    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new MyUpdatesScreen(host.ctx(), host);
    }

    /** Reload the feed and re-filter locally (screen re-entry). */
    public void refresh() {
        Theme.resetMessage(status);
        browse.setVisibility(GONE);
        focusLine.show(null);
        focusLine.setVisibility(GONE);
        status.setText("Загрузка обновлений…");
        status.setVisibility(VISIBLE);
        grid.setVisibility(GONE);
        final int gen = ++generation;
        host.io().execute(() -> {
            JSONArray items = null;
            try {
                items = SeasonvarClient.updates(getContext()).optJSONArray("items");
            } catch (Exception e) {
                items = null;
            }
            final JSONArray feed = items;
            host.post(() -> {
                if (gen != generation) return;
                if (feed == null) {
                    groups.clear();
                    grid.clearTiles();
                    heading.setText("Мои обновления");
                    Theme.offerRetry(status, "Обновления не загрузились", this::refresh);
                    return;
                }
                status.setFocusable(false);
                render(feed);
            });
        });
    }

    private void render(JSONArray feed) {
        Context ctx = getContext();
        // Whose serials are "mine": favorites + progress, by page_id
        // and by url (older records may carry only one of them).
        Set<Integer> myIds = new HashSet<>();
        Set<String> myUrls = new HashSet<>();
        JSONArray mine = LocalStore.getMySeries(ctx);
        for (int i = 0; i < mine.length(); i++) {
            JSONObject it = mine.optJSONObject(i);
            if (it == null) continue;
            if (it.optInt("page_id", 0) > 0) myIds.add(it.optInt("page_id"));
            if (!it.optString("url", "").isEmpty()) myUrls.add(it.optString("url"));
        }
        JSONArray progress = LocalStore.getAllProgress(ctx);
        for (int i = 0; i < progress.length(); i++) {
            JSONObject it = progress.optJSONObject(i);
            if (it == null) continue;
            if (it.optInt("page_id", 0) > 0) myIds.add(it.optInt("page_id"));
            if (!it.optString("url", "").isEmpty()) myUrls.add(it.optString("url"));
        }
        boolean hasOwn = !myIds.isEmpty() || !myUrls.isEmpty();

        Map<String, Group> byKey = new LinkedHashMap<>();
        groups.clear();
        for (int i = 0; i < feed.length(); i++) {
            JSONObject item = feed.optJSONObject(i);
            if (item == null) continue;
            int pid = item.optInt("page_id", 0);
            String url = item.optString("url", "");
            if (!((pid > 0 && myIds.contains(pid)) || myUrls.contains(url))) continue;
            if (LocalStore.isBlacklisted(ctx, url)) continue; // 0.4.9
            String key = pid > 0 ? "id:" + pid : "url:" + url;
            Group g = byKey.get(key);
            if (g == null) {
                g = new Group();
                g.tile = new JSONObject();
                try {
                    g.tile.put("url", url);
                    String image = SeasonvarClient.str(item, "poster");
                    if (!image.isEmpty()) g.tile.put("poster", image);
                    if (pid > 0) g.tile.put("page_id", pid);
                    g.tile.put("title", serialTitleFromUpdate(item.optString("title", "")));
                } catch (Exception ignored) { }
                g.latestSeason = seasonFromTitle(item.optString("title", ""));
                g.latestEpisode = episodeFromTitle(item.optString("title", ""));
                g.dayLabel = dayLabel(item.optString("date", ""));
                byKey.put(key, g);
                groups.add(g);
            } else {
                // The feed is newest-first, so the first entry names
                // the latest episode; only fill gaps from later
                // entries when the first one named nothing (0.4.9).
                if (g.latestEpisode <= 0)
                    g.latestEpisode = episodeFromTitle(item.optString("title", ""));
                if (g.latestSeason <= 0)
                    g.latestSeason = seasonFromTitle(item.optString("title", ""));
            }
            g.count++;
        }

        // Index alignment (0.4.9, DeepSeek finding): FocusGrid drops
        // tiles whose title is empty, so a group with an empty tile
        // title must leave `groups` too — otherwise grid indices and
        // groups[] shift apart and a click/focus line opens the
        // WRONG serial.
        groups.removeIf(g -> SeasonvarClient.str(g.tile, "title").isEmpty());

        JSONArray tiles = new JSONArray();
        for (Group g : groups) {
            // The «+N» count rides on the tile itself (0.5.0, Qwen
            // wave 1): TileView renders it as the meta line. It is
            // the group's own feed-entry count, the same number the
            // focus line spells out.
            try { g.tile.put("new_count", g.count); } catch (Exception ignored) { }
            tiles.put(g.tile);
        }
        int keep = grid.getFocusedIndex();
        grid.setTiles(tiles, Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
        grid.setFocusedIndex(keep);
        heading.setText("Мои обновления · " + groups.size());

        if (groups.isEmpty()) {
            grid.setVisibility(GONE);
            status.setText(!hasOwn
                    ? "Здесь появятся обновления сериалов, которые вы смотрите или добавили в избранное."
                    : "У ваших сериалов в сегодняшней ленте пока нет обновлений.");
            status.setVisibility(VISIBLE);
            browse.setVisibility(VISIBLE);
            browse.post(browse::requestFocus);
        } else {
            status.setVisibility(GONE);
            grid.setVisibility(VISIBLE);
            focusLine.setVisibility(VISIBLE);
            grid.restoreFocus();
        }
    }

    private void openGroup(int index) {
        if (index < 0 || index >= groups.size()) return;
        Group g = groups.get(index);
        String url = g.tile.optString("url", "");
        if (url.isEmpty()) { host.toast("Нет ссылки на сериал"); return; }
        // First unwatched episode (0.5.0, Qwen wave 1): when a local
        // progress record exists for this season page, OK lands on
        // the episode the viewer has NOT seen yet — the record's own
        // episode when it was left unfinished, the next one when it
        // was finished — instead of always jumping to the feed's
        // latest. The record is keyed by this very page URL, so its
        // season is this group's season. Anything unclear (no
        // record, record past the feed's latest) falls back to the
        // 0.4.7 behaviour: the exact latest episode.
        JSONObject p = LocalStore.getProgress(getContext(), url);
        if (p != null && p.optInt("episode", 0) > 0) {
            int target = p.optBoolean("position_finished", false)
                    ? p.optInt("episode") + 1 : p.optInt("episode");
            if (target > 0 && (g.latestEpisode <= 0 || target <= g.latestEpisode)) {
                String tr = p.optString("translation", "");
                host.openSerial(url, target, tr.isEmpty() ? null : tr);
                return;
            }
        }
        // Deep link (wave 1 #3): the exact latest episode, not the
        // serial in general, when the feed title named it.
        if (g.latestEpisode > 0) host.openSerial(url, g.latestEpisode, null);
        else host.openSerial(url);
    }

    /** Entry focus: first tile when there is anything to show. */
    public boolean focusEntry() {
        return grid.getTileCount() > 0 && grid.restoreFocus();
    }

    /** Day label for a feed pubDate (RFC-822, the site's own RSS
     *  format): «Сегодня» / «Вчера» in the device's timezone, else
     *  «30 декабря». Null when the date does not parse — the label
     *  is simply absent then, never approximated. */
    private static String dayLabel(String pubDate) {
        if (pubDate == null || pubDate.isEmpty()) return null;
        java.util.Date when;
        try {
            when = new java.text.SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss Z", java.util.Locale.US)
                    .parse(pubDate.trim());
        } catch (Exception e) {
            return null;
        }
        if (when == null) return null;
        java.util.Calendar day = java.util.Calendar.getInstance();
        day.setTime(when);
        java.util.Calendar today = java.util.Calendar.getInstance();
        if (sameDay(day, today)) return "Сегодня";
        today.add(java.util.Calendar.DAY_OF_YEAR, -1);
        if (sameDay(day, today)) return "Вчера";
        return new java.text.SimpleDateFormat("d MMMM",
                new java.util.Locale("ru")).format(when);
    }

    private static boolean sameDay(java.util.Calendar a, java.util.Calendar b) {
        return a.get(java.util.Calendar.YEAR) == b.get(java.util.Calendar.YEAR)
                && a.get(java.util.Calendar.DAY_OF_YEAR)
                        == b.get(java.util.Calendar.DAY_OF_YEAR);
    }

    private static String groupContext(Group g) {
        StringBuilder sb = new StringBuilder();
        if (g.dayLabel != null) sb.append(g.dayLabel).append(" · ");
        sb.append(g.count).append(' ').append(newEpisodesWord(g.count));
        if (g.latestEpisode > 0) {
            sb.append(" · последняя: ").append(g.latestEpisode).append(" серия");
            if (g.latestSeason > 0)
                sb.append(" ").append(g.latestSeason).append(" сезона");
        }
        return sb.toString();
    }

    private static String newEpisodesWord(int n) {
        int mod100 = n % 100, mod10 = n % 10;
        if (mod100 >= 11 && mod100 <= 14) return "новых серий";
        if (mod10 == 1) return "новая серия";
        if (mod10 >= 2 && mod10 <= 4) return "новые серии";
        return "новых серий";
    }

    // ------------------------------------------------- RSS title parsing
    /** Season number from a feed title («...(5 сезон), 3-4 серия»),
     *  0 when the title does not name one. */
    public static int seasonFromTitle(String title) {
        if (title == null) return 0;
        Matcher m = SEASON_RE.matcher(title);
        if (!m.find()) return 0;
        try { return Integer.parseInt(m.group(1)); } catch (Exception e) { return 0; }
    }

    /** First episode number from a feed title («..., 3-4 серия» -> 3,
     *  «..., 6 серия» -> 6), 0 when unnamed. */
    public static int episodeFromTitle(String title) {
        if (title == null) return 0;
        Matcher m = EPISODE_RE.matcher(title);
        if (!m.find()) return 0;
        try { return Integer.parseInt(m.group(1)); } catch (Exception e) { return 0; }
    }

    /** The serial's own title: the feed title without its
     *  «(N сезон), M серия (Студия)» tail. Conservative: only the two
     *  known tail shapes are cut; anything else stays whole. */
    public static String serialTitleFromUpdate(String title) {
        if (title == null) return "";
        String t = title.trim();
        Matcher sm = SEASON_RE.matcher(t);
        if (sm.find()) return t.substring(0, sm.start()).trim();
        Matcher em = EPISODE_RE.matcher(t);
        if (em.find()) return t.substring(0, em.start()).trim();
        return t;
    }
}
