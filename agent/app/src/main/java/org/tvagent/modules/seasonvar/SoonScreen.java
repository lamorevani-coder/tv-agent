package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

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
        setBackground(Theme.backgroundGradient());
        setPadding(Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, Theme.OVERSCAN_Y_DP),
                Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, Theme.OVERSCAN_Y_DP));
        // Clipping ON at the root (0.4.8): no zone paints over another.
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
                    if (p != null && p.optInt("episode", 0) > 0)
                        host.openSerial(t.optString("url", ""), p.optInt("episode"),
                                p.optString("translation", ""));
                    else openTile(t);
                }
                @Override public void onChanged() { load(); }
            });
            return true;
        });
        grid.setOnTileFocusListener((tile, data, index) -> focusLine.show(data));
        LayoutParams gridLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Theme.dp(ctx, 16);
        addView(grid, gridLp);

        addView(focusLine);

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
                    status.setText("Список не загрузился. Проверьте соединение и попробуйте ещё раз.");
                    status.setVisibility(VISIBLE);
                    return;
                }
                grid.setTiles(LocalStore.withoutBlacklisted(getContext(), result),
                        Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
                if (grid.getTileCount() == 0) {
                    status.setText("Сайт пока ничего не анонсировал.");
                    status.setVisibility(VISIBLE);
                    grid.setVisibility(GONE);
                } else {
                    status.setVisibility(GONE);
                    grid.setVisibility(VISIBLE);
                    grid.focusFirst();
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
