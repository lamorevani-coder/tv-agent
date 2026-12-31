package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** «Скоро на сайте» (0.4.9): the site's own upcoming list
 *  (/?mode=soon) — serials announced but not yet released, each with
 *  the site's own «Ориентировочная дата выхода» line, shown on the
 *  tile's focus line and never rewritten into a promise. Same
 *  tiles/grid/card as the catalog and top. */
public class SoonScreen extends LinearLayout {

    private static final int COLUMNS = 7;

    private final ScreenHost host;
    private final TextView status;
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private int generation = 0;

    public SoonScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        Theme.screenInsets(this);
        setClipChildren(true);
        setClipToPadding(true);

        TextView heading = new TextView(ctx);
        heading.setText("Скоро на сайте");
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

        focusLine = new FocusLine(ctx);
        grid = new FocusGrid(ctx, COLUMNS);
        grid.setGapsDp(16, 16);
        grid.setOnTileClickListener((tile, data, index) -> openTile(data));
        grid.setOnTileLongClickListener((tile, data, index) -> {
            if (data == null) return false;
            TileMenu.show(getContext(), data, new TileMenu.Listener() {
                @Override public void onOpen(JSONObject t) { openTile(t); }
                @Override public void onContinue(JSONObject t, JSONObject p) {
                    if (p != null && LocalStore.nextEpisode(p) > 0)
                        host.openSerial(t.optString("url", ""), LocalStore.nextEpisode(p),
                                p.optString("translation", ""));
                    else openTile(t);
                }
                @Override public void onChanged() { grid.refreshLocal(); }
            });
            return true;
        });
        grid.setOnTileFocusListener((tile, data, index) -> focusLine.show(data));
        LayoutParams gridLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Theme.dp(ctx, 16);
        addView(grid, gridLp);

        addView(focusLine);
        grid.onHidden(() -> {
            if (grid.getTileCount() == 0) {
                grid.setVisibility(GONE);
                focusLine.setVisibility(GONE);
                status.setVisibility(VISIBLE);
                Theme.offerRetry(status, "Все сериалы в списке скрыты", this::load);
            }
        });

        load();
    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new SoonScreen(host.ctx(), host);
    }

    /** Entry focus: first tile. */
    public boolean focusEntry() {
        return grid.getTileCount() > 0 && grid.restoreFocus();
    }

    private void load() {
        Theme.resetMessage(status);
        focusLine.show(null);
        focusLine.setVisibility(GONE);
        status.setText("Загрузка…");
        status.setVisibility(VISIBLE);
        grid.setVisibility(GONE);
        final int gen = ++generation;
        host.io().execute(() -> {
            JSONArray items = null;
            try {
                items = SeasonvarClient.soon(getContext()).optJSONArray("items");
            } catch (Exception e) {
                items = null;
            }
            final JSONArray result = items;
            host.post(() -> {
                if (gen != generation) return;
                if (result == null) {
                    grid.clearTiles();
                    Theme.offerRetry(status, "Список не загрузился", this::load);
                    return;
                }
                status.setFocusable(false);
                JSONArray visible = LocalStore.withoutBlacklisted(getContext(), result);
                grid.setTiles(visible,
                        Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
                if (grid.getTileCount() == 0) {
                    status.setText("Сайт пока ничего не анонсировал.");
                    status.setVisibility(VISIBLE);
                    grid.setVisibility(GONE);
                } else {
                    status.setVisibility(GONE);
                    grid.setVisibility(VISIBLE);
                    focusLine.setVisibility(VISIBLE);
                    grid.focusFirst();
                    enrichTiles(visible);
                }
            });
        });
    }

    /** Cardmeta enrichment, the catalog's mechanism (0.5.0): same
     *  reasoning as TopScreen — tiles must not depend on the
     *  service meta cache's warmth at load time. */
    private void enrichTiles(JSONArray items) {
        final int request = generation;
        if (items == null || items.length() == 0) return;
        List<Integer> ids = new ArrayList<>();
        for (int i = 0; i < items.length(); i++) {
            JSONObject it = items.optJSONObject(i);
            int id = it == null ? 0 : it.optInt("page_id", 0);
            if (id > 0) ids.add(id);
        }
        if (ids.isEmpty()) return;
        final int[] pageIds = new int[ids.size()];
        for (int i = 0; i < ids.size(); i++) pageIds[i] = ids.get(i);
        host.io().execute(() -> {
            JSONObject map = null;
            try {
                JSONObject resp = SeasonvarClient.cardmeta(getContext(), pageIds);
                map = resp.optJSONObject("cardmeta");
                if (map == null) map = resp;
            } catch (Exception ignored) {
                return;
            }
            final JSONObject meta = map;
            host.post(() -> {
                if (request != generation) return;
                Iterator<String> keys = meta.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    JSONObject block = meta.optJSONObject(key);
                    if (block == null) continue;
                    try {
                        grid.enrichTile(Integer.parseInt(key), block);
                    } catch (NumberFormatException ignored) {
                        // Envelope keys ("ok", ...) are not page_ids.
                    }
                }
            });
        });
    }

    private void openTile(JSONObject data) {
        String url = data == null ? "" : data.optString("url", "");
        if (url.isEmpty()) host.toast("Нет ссылки на сериал");
        else host.openSerial(url);
    }
}
