package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/** Local library, including the path back to a previously hidden show. */
public class MySeriesScreen extends LinearLayout {

    private static final int COLUMNS = 7;   // §3.6

    private final ScreenHost host;
    private final TextView heading;
    private final TextView emptyText;
    private final LinearLayout tabs;
    private int selected;
    private static final String[] LABELS = {"Избранное", "Хочу посмотреть", "История", "Скрытые"};
    private static final String[] EMPTY = {
            "Откройте сериал и выберите «В мои сериалы», чтобы добавить его сюда.",
            "Отмечайте сериалы кнопкой «Хочу посмотреть», чтобы найти их здесь.",
            "Здесь появятся сериалы, которые вы смотрели на этом телевизоре.",
            "Вы пока не скрыли ни одного сериала."
    };
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private final LinearLayout emptyBox;
    private final TextView catalogButton;

    public MySeriesScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        Theme.screenInsets(this);
        setClipChildren(true);
        setClipToPadding(true);

        heading = new TextView(ctx);
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        LinearLayout header = new LinearLayout(ctx);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(heading, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        tabs = new LinearLayout(ctx);
        for (int i = 0; i < LABELS.length; i++) {
            int index = i;
            TextView tab = new TextView(ctx);
            tab.setText(LABELS[index]);
            tab.setFocusable(true);
            Theme.option(tab, index == selected, false);
            tab.setOnFocusChangeListener((v, focused) -> Theme.option(tab, index == selected, focused));
            tab.setOnClickListener(v -> select(index));
            LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 36));
            lp.leftMargin = Theme.dp(ctx, 8);
            tabs.addView(tab, lp);
        }
        header.addView(tabs);
        addView(header);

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
        emptyText = new TextView(ctx);
        emptyText.setGravity(Gravity.CENTER);
        emptyBox.setGravity(Gravity.CENTER);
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
        addView(emptyBox, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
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

    private void select(int index) {
        selected = index;
        for (int i = 0; i < tabs.getChildCount(); i++) {
            TextView tab = (TextView) tabs.getChildAt(i);
            Theme.option(tab, selected == i, tab.hasFocus());
        }
        refreshKeeping(-1);
    }

    private void refreshKeeping(int keepIndex) {
        Context ctx = getContext();
        JSONArray mine = switch (selected) {
            case 1 -> LocalStore.getWant(ctx);
            case 2 -> LocalStore.getAllProgress(ctx);
            case 3 -> LocalStore.getBlacklist(ctx);
            default -> LocalStore.getMySeries(ctx);
        };
        if (selected != 3) mine = LocalStore.withoutBlacklisted(ctx, mine);
        emptyText.setText(EMPTY[selected]);
        grid.setTiles(mine, Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
        heading.setText("Мои сериалы · " + grid.getTileCount());
        boolean empty = grid.getTileCount() == 0;
        focusLine.setVisibility(empty ? GONE : VISIBLE);
        grid.setVisibility(empty ? GONE : VISIBLE);
        emptyBox.setVisibility(empty ? VISIBLE : GONE);
        if (empty) {
            tabs.getChildAt(selected).post(tabs.getChildAt(selected)::requestFocus);
        } else {
            if (keepIndex >= 0)
                grid.setFocusedIndex(Math.min(keepIndex, grid.getTileCount() - 1));
            grid.restoreFocus();
        }
    }

    /** Keep all four tabs reachable even when the current list is empty. */
    public boolean focusEntry() {
        if (grid.getTileCount() > 0) return grid.restoreFocus();
        tabs.getChildAt(selected).post(tabs.getChildAt(selected)::requestFocus);
        return true;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            if (key == KeyEvent.KEYCODE_DPAD_UP && (catalogButton.hasFocus()
                    || grid.hasFocus() && grid.getFocusedIndex() < grid.getColumns()))
                return tabs.getChildAt(selected).requestFocus();
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && tabs.hasFocus())
                return grid.restoreFocus() || catalogButton.requestFocus();
        }
        return super.dispatchKeyEvent(event);
    }

    private void openTile(JSONObject data) {
        String url = data == null ? "" : data.optString("url", "");
        if (url.isEmpty()) host.toast("Нет ссылки на сериал");
        else host.openSerial(url);
    }
}
