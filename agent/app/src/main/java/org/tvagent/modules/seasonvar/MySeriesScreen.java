package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/** «Мои сериалы» (DESIGN-NEW.md §3.6): the on-device favorites from
 *  LocalStore as a full-width FocusGrid of 104x156 tiles, newest first
 *  (LocalStore inserts at the head). Everything here is local — the
 *  screen works fully offline; a long-press opens TileMenu, whose
 *  «Убрать из моих сериалов» removes the tile instantly and the grid
 *  is rebuilt with focus on the neighbouring tile. */
public class MySeriesScreen extends LinearLayout {

    private static final int COLUMNS = 7;   // §3.6

    private final ScreenHost host;
    private final TextView heading;
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private final LinearLayout emptyBox;
    private final TextView catalogButton;

    public MySeriesScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        setBackground(Theme.backgroundGradient());
        setPadding(Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, Theme.OVERSCAN_Y_DP),
                Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, Theme.OVERSCAN_Y_DP));
        // Clipping ON at the root (0.4.8): no zone of this screen
        // may paint over another zone (see FocusLine's note).
        setClipChildren(true);
        setClipToPadding(true);

        heading = new TextView(ctx);
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        addView(heading);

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
                // Removal is instant and unconfirmed (§3.6): rebuild and
                // land on the neighbour, not back at the first tile.
                @Override public void onChanged() { refreshKeeping(index); }
            });
            return true;
        });
        focusLine = new FocusLine(ctx);
        grid.setOnTileFocusListener((tile, data, index) -> focusLine.show(data));
        LayoutParams gridLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Theme.dp(ctx, 16);
        addView(grid, gridLp);
        addView(focusLine);

        // ---- empty state (§3.6): how to add, plus the way into the catalog
        emptyBox = new LinearLayout(ctx);
        emptyBox.setOrientation(VERTICAL);
        TextView emptyText = new TextView(ctx);
        emptyText.setText("Здесь будут ваши сериалы. Добавить можно кнопкой "
                + "«В мои сериалы» в карточке или долгим OK на плитке каталога.");
        Theme.applyBody(emptyText);
        emptyText.setFocusable(false);
        emptyBox.addView(emptyText, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        catalogButton = new TextView(ctx);
        catalogButton.setText("В каталог");
        Theme.style(catalogButton, Theme.SP_BODY, Theme.TEXT, false);
        catalogButton.setGravity(Gravity.CENTER);
        catalogButton.setBackground(Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                Theme.BORDER, Theme.BORDER_DP));
        catalogButton.setFocusable(true);
        catalogButton.setFocusableInTouchMode(false);
        catalogButton.setClickable(true);
        catalogButton.setOnFocusChangeListener((v, hasFocus) -> {
            catalogButton.setBackground(hasFocus
                    ? Theme.accentBackground(ctx)
                    : Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                            Theme.BORDER, Theme.BORDER_DP));
            catalogButton.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
        });
        catalogButton.setOnClickListener(v -> host.goCatalog());
        LayoutParams catalogLp = new LayoutParams(
                Theme.dp(ctx, 180), Theme.dp(ctx, 44));
        catalogLp.topMargin = Theme.dp(ctx, 18);
        emptyBox.addView(catalogButton, catalogLp);
        LayoutParams emptyLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        emptyLp.topMargin = Theme.dp(ctx, 16);
        addView(emptyBox, emptyLp);

        TextView hint = new TextView(ctx);
        hint.setText("OK — открыть · долгое OK — меню (убрать из моих сериалов)");
        Theme.applyHint(hint);
        hint.setFocusable(false);
        addView(hint);

        refresh();
    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new MySeriesScreen(host.ctx(), host);
    }

    /** Re-read LocalStore (screen re-entry; favorites may have changed). */
    public void refresh() {
        refreshKeeping(grid.getFocusedIndex());
    }

    private void refreshKeeping(int keepIndex) {
        JSONArray mine = LocalStore.getMySeries(getContext());
        grid.setTiles(mine, Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
        heading.setText("Мои сериалы · " + grid.getTileCount());
        boolean empty = grid.getTileCount() == 0;
        grid.setVisibility(empty ? GONE : VISIBLE);
        emptyBox.setVisibility(empty ? VISIBLE : GONE);
        if (empty) {
            catalogButton.post(catalogButton::requestFocus);
        } else {
            if (keepIndex >= 0)
                grid.setFocusedIndex(Math.min(keepIndex, grid.getTileCount() - 1));
            grid.restoreFocus();
        }
    }

    /** Entry focus (§3.6): first tile, or «В каталог» when empty. */
    public boolean focusEntry() {
        if (grid.getTileCount() > 0) return grid.restoreFocus();
        catalogButton.post(catalogButton::requestFocus);
        return true;
    }

    private void openTile(JSONObject data) {
        String url = data == null ? "" : data.optString("url", "");
        if (url.isEmpty()) host.toast("Нет ссылки на сериал");
        else host.openSerial(url);
    }
}
