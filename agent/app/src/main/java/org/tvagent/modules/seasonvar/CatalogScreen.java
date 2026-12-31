package org.tvagent.modules.seasonvar;

import android.app.AlertDialog;
import android.content.Context;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Catalog screen (DESIGN-NEW.md §3.2): filter panel on the left,
 *  FocusGrid of 104x156 tiles on the right. Filter behaviour is the
 *  current client's, unchanged: the same five axes (origin / genre /
 *  year / country / sort), chosen with the same list dialogs, country
 *  hidden for «Российские», dictionaries from SeasonvarClient.filters()
 *  with the same built-in fallbackGenres(), and page data from
 *  SeasonvarClient.catalog(...) with its total/page/pages summary.
 *
 *  Changing any filter reloads page 1 immediately; reaching the last
 *  row appends the next page (FocusGrid.onNearBottom). After a page
 *  lands, its page_ids go to a background cardmeta call and whatever
 *  the service has ready is merged into the already-shown tiles
 *  (FocusGrid.enrichTile -> TileView.enrich): no grid rebuild, focus
 *  untouched. Tiles the cache knows nothing about simply stay plain. */
public class CatalogScreen extends LinearLayout {

    private static final int PANEL_W_DP = 240;   // §3.2
    private static final int COLUMNS = 5;        // §3.2

    private final ScreenHost host;
    private final LinearLayout panel;
    private final android.widget.ScrollView panelScroll;
    private final TextView summary;
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private final TextView endLabel;
    private final List<View> panelRows = new ArrayList<>();
    /** Index (not the View) of the row last changed: buildPanel()
     *  recreates every row on each change, so a remembered View is
     *  always detached and indexOf() on it always missed (the row
     *  the empty state should refocus was never found). */
    private int lastChangedIndex;
    private int lastFilter;
    private boolean keepFilters;
    private int pickerRequest;

    // Catalog filter state (mirrors the site's own filter axes).
    private String catOrigin = "all";
    private String catCountry = null;
    private Integer catGenre = null;
    private String catGenreName = null;
    private Integer catYear = null;
    private String catSort = "added";
    // Quality toggles (0.4.9): the site filter's own checkboxes.
    private boolean catFhd = false;
    private boolean catHd = false;
    private boolean catSubs = false;
    private JSONObject filtersCache = null;

    private int page = 0;
    private int pages = 1;
    private int total = 0;
    private boolean loading = false;
    private int generation = 0;   // filter changes supersede in-flight loads

    private interface Picker { void pick(int i); }

    public CatalogScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(HORIZONTAL);
        Theme.screenInsets(this);
        setClipChildren(true);
        setClipToPadding(true);

        // ---- filter panel (left, §3.2)
        LinearLayout panelColumn = new LinearLayout(ctx);
        panelColumn.setOrientation(VERTICAL);
        TextView heading = new TextView(ctx);
        heading.setText("Каталог");
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        panelColumn.addView(heading);
        panel = new LinearLayout(ctx);
        panel.setOrientation(VERTICAL);
        // The rows live in their own ScrollView (0.5.0, Vol's live
        // photo of 0.4.9): the column used to lay nine fixed rows
        // into the space the shell leaves after header and hint —
        // the rows past the seventh were clipped by the column edge,
        // the HD row landed exactly on the clip line and rendered
        // as an empty chip, and «Субтитры» / «Сбросить фильтры»
        // were unreachable. The panelScroll field existed since
        // 0.4.x but was never wired. Rows are tighter now and the
        // summary stays pinned under the scroller, always visible.
        panelScroll = new android.widget.ScrollView(ctx);
        panelScroll.setVerticalScrollBarEnabled(false);
        panelScroll.setSmoothScrollingEnabled(false);
        panelScroll.setFocusable(false);
        panelScroll.setClipChildren(true);
        panelScroll.setClipToPadding(true);
        panelScroll.addView(panel, new android.widget.FrameLayout.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        LayoutParams panelLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f);
        panelLp.topMargin = Theme.dp(ctx, 8);
        panelColumn.addView(panelScroll, panelLp);
        summary = new TextView(ctx);
        Theme.applyHint(summary);
        summary.setFocusable(false);
        LayoutParams summaryLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        summaryLp.topMargin = Theme.dp(ctx, 6);
        panelColumn.addView(summary, summaryLp);
        addView(panelColumn, new LayoutParams(Theme.dp(ctx, PANEL_W_DP),
                LayoutParams.MATCH_PARENT));

        // ---- tile grid (right, §3.2)
        LinearLayout gridColumn = new LinearLayout(ctx);
        gridColumn.setOrientation(VERTICAL);
        gridColumn.setClipChildren(true);
        gridColumn.setClipToPadding(true);
        grid = new FocusGrid(ctx, COLUMNS);
        grid.setGapsDp(14, 18);
        grid.setOnTileClickListener((tile, data, index) -> openTile(data));
        grid.setOnTileLongClickListener((tile, data, index) -> {
            if (data == null) return false;
            TileMenu.show(getContext(), data, new TileMenu.Listener() {
                @Override public void onOpen(JSONObject t) { openTile(t); }
                @Override public void onContinue(JSONObject t, JSONObject p) {
                    // «Продолжить» deep-links to the exact episode (0.4.7).
                    if (p != null && LocalStore.nextEpisode(p) > 0)
                        host.openSerial(t.optString("url", ""), LocalStore.nextEpisode(p),
                                p.optString("translation", ""));
                    else openTile(t);
                }
                @Override public void onChanged() { grid.refreshLocal(); }
            });
            return true;
        });
        grid.setOnExitLeftListener((tile, index) -> focusPanelRow(lastFilter));
        grid.setOnNearBottomListener(this::loadNextPage);
        focusLine = new FocusLine(ctx);
        grid.setOnTileFocusListener((tile, data, index) -> focusLine.show(data));
        gridColumn.addView(grid, new LayoutParams(
                LayoutParams.MATCH_PARENT, 0, 1f));
        gridColumn.addView(focusLine);
        endLabel = new TextView(ctx);
        Theme.applyHint(endLabel);
        endLabel.setFocusable(false);
        endLabel.setVisibility(GONE);
        gridColumn.addView(endLabel);
        LayoutParams gridLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
        gridLp.leftMargin = Theme.dp(ctx, 24);
        addView(gridColumn, gridLp);

        grid.onHidden(() -> {
            if (grid.getTileCount() == 0) {
                focusLine.show(null);
                focusPanelRow(lastFilter);
                if (page < pages) loadNextPage();
                else {
                    endLabel.setText("Все найденные сериалы скрыты.");
                    endLabel.setVisibility(VISIBLE);
                }
            }
        });
        buildPanel();
        loadFirstPage();
    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new CatalogScreen(host.ctx(), host);
    }

    /** Reload page 1 with the current filters (screen re-entry). */
    public void refresh() {
        grid.onHidden(() -> {
            if (grid.getTileCount() == 0) {
                focusLine.show(null);
                focusPanelRow(lastFilter);
                if (page < pages) loadNextPage();
                else {
                    endLabel.setText("Все найденные сериалы скрыты.");
                    endLabel.setVisibility(VISIBLE);
                }
            }
        });
        buildPanel();
        loadFirstPage();
    }

    /** Entry focus (§3.2): first tile, or the panel while it is empty. */
    public boolean focusEntry() {
        return grid.restoreFocus() || focusPanelRow(0);
    }

    // ------------------------------------------------------------------- panel
    /** Rebuilt on every change: rows show current values, and the
     *  country row exists only outside «Российские» (current client). */
    private void buildPanel() {
        panel.removeAllViews();
        panelRows.clear();

        addPanelRow("Происхождение: " + originLabel(catOrigin), row ->
                pickDialog("Происхождение",
                        new String[]{"Все сериалы", "Российские", "Зарубежные"},
                        i -> {
                            catOrigin = new String[]{"all", "russian", "foreign"}[i];
                            if ("russian".equals(catOrigin)) catCountry = null;
                            filtersChanged(row);
                        }));
        addPanelRow("Жанр: " + (catGenreName == null ? "Любой" : catGenreName), row ->
                ensureFilters(() -> {
                    JSONArray genres = filtersCache != null
                            ? filtersCache.optJSONArray("genres") : null;
                    if (genres == null) genres = fallbackGenres();
                    String[] labels = new String[genres.length() + 1];
                    labels[0] = "Любой жанр";
                    for (int i = 0; i < genres.length(); i++)
                        labels[i + 1] = genres.optJSONObject(i) == null ? ""
                                : genres.optJSONObject(i).optString("name", "");
                    final JSONArray fg = genres;
                    pickDialog("Жанр", labels, i -> {
                        if (i == 0) { catGenre = null; catGenreName = null; }
                        else {
                            JSONObject g = fg.optJSONObject(i - 1);
                            catGenre = g == null ? null : g.optInt("id");
                            catGenreName = g == null ? null : g.optString("name", null);
                        }
                        filtersChanged(row);
                    });
                }));
        addPanelRow("Год: " + (catYear == null ? "Любой" : String.valueOf(catYear)), row -> {
            List<String> ys = new ArrayList<>();
            ys.add("Любой год");
            for (int y = 2027; y >= 1949; y--) ys.add(String.valueOf(y));
            pickDialog("Год", ys.toArray(new String[0]), i -> {
                catYear = i == 0 ? null : Integer.valueOf(ys.get(i));
                filtersChanged(row);
            });
        });
        if (!"russian".equals(catOrigin)) {
            addPanelRow("Страна: " + (catCountry == null ? "Любая" : catCountry), row ->
                    ensureFilters(() -> {
                        JSONArray countries = filtersCache != null
                                ? filtersCache.optJSONArray("countries") : null;
                        if (countries == null) {
                            host.toast("Справочник стран недоступен");
                            return;
                        }
                        String[] labels = new String[countries.length() + 1];
                        labels[0] = "Любая страна";
                        for (int i = 0; i < countries.length(); i++)
                            labels[i + 1] = countries.optString(i, "");
                        final JSONArray fc = countries;
                        pickDialog("Страна", labels, i -> {
                            catCountry = i == 0 ? null : fc.optString(i - 1, null);
                            filtersChanged(row);
                        });
                    }));
        }
        addPanelRow("Сортировка: " + sortLabel(catSort), row ->
                pickDialog("Сортировка",
                        new String[]{"По добавлению", "По популярности", "По Кинопоиску",
                                "По IMDb", "По году", "По названию"},
                        i -> {
                            catSort = new String[]{"added", "popularity", "kinopoisk",
                                    "imdb", "year", "title"}[i];
                            filtersChanged(row);
                        }));
        // Quality toggles (0.4.9): the site filter's own checkboxes
        // (filter[fhd] / filter[hd] / filter[sub]), one row each.
        addPanelRow("FullHD: " + (catFhd ? "да" : "нет"), row -> {
            catFhd = !catFhd;
            filtersChanged(row);
        });
        addPanelRow("HD: " + (catHd ? "да" : "нет"), row -> {
            catHd = !catHd;
            filtersChanged(row);
        });
        addPanelRow("Субтитры: " + (catSubs ? "да" : "нет"), row -> {
            catSubs = !catSubs;
            filtersChanged(row);
        });
        addPanelRow("Сбросить фильтры", row -> {
            catOrigin = "all";
            catCountry = null;
            catGenre = null;
            catGenreName = null;
            catYear = null;
            catSort = "added";
            catFhd = false;
            catHd = false;
            catSubs = false;
            filtersChanged(row);
        });
    }

    private interface RowAction { void run(View row); }

    private void addPanelRow(String label, RowAction action) {
        Context ctx = getContext();
        TextView row = new TextView(ctx);
        // A row never renders label-less (0.5.0): every caller passes
        // a composed "Name: value" string; if a future caller hands
        // an empty one, the row shows its placeholder instead of
        // the empty chip Vol photographed on 0.4.9.
        row.setText(label == null || label.isEmpty() ? "Фильтр" : label);
        row.setSingleLine(true);
        row.setEllipsize(android.text.TextUtils.TruncateAt.END);
        Theme.style(row, Theme.SP_META, Theme.TEXT, false);
        row.setBackground(Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                Theme.BORDER, Theme.BORDER_DP));
        row.setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 8),
                Theme.dp(ctx, 14), Theme.dp(ctx, 8));
        row.setFocusable(true);
        row.setFocusableInTouchMode(false);
        row.setClickable(true);
        row.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                lastFilter = panelRows.indexOf(row);
                Theme.reveal(row);
            }
            row.setBackground(hasFocus
                    ? Theme.accentBackground(ctx)
                    : Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                            Theme.BORDER, Theme.BORDER_DP));
            row.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
        });
        row.setOnClickListener(v -> action.run(row));
        panelRows.add(row);
        LayoutParams lp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        if (panel.getChildCount() > 0) lp.topMargin = Theme.dp(ctx, 6);
        panel.addView(row, lp);
    }

    private boolean focusPanelRow(int index) {
        if (panelRows.isEmpty()) return false;
        View row = panelRows.get(Math.max(0, Math.min(index, panelRows.size() - 1)));
        if (row.isLaidOut() && row.isShown()) return row.requestFocus();
        row.post(() -> {
            if (row.isShown() && panelRows.contains(row)) row.requestFocus();
        });
        return true;
    }

    private void filtersChanged(View changedRow) {
        // Resolve the index BEFORE buildPanel() recreates the rows:
        // the remembered View itself is detached by the rebuild and
        // indexOf() on it can never match again (0.5.0).
        int idx = panelRows.indexOf(changedRow);
        if (idx >= 0) lastChangedIndex = idx;
        keepFilters = true;
        buildPanel();
        focusPanelRow(lastChangedIndex);
        loadFirstPage();   // no «Показать» button (§3.2)
    }

    // ------------------------------------------------------------------- data
    private void loadFirstPage() {
        loadPage(1, false);
    }

    private void loadNextPage() {
        // FocusGrid fires this once per tile count; guards keep it honest
        // when the catalog is exhausted or a load is already running.
        if (loading || page < 1 || page >= pages) return;
        loadPage(page + 1, true);
    }

    private void loadPage(int targetPage, boolean append) {
        if (loading && append) return;
        loading = true;
        final int gen = append ? generation : ++generation;
        final String origin = catOrigin, country = catCountry, sort = catSort;
        final Integer genre = catGenre, year = catYear;
        final boolean fhd = catFhd, hd = catHd, subs = catSubs;
        if (!append) {
            Theme.resetMessage(endLabel);
            summary.setText("Загрузка…");
            grid.clearTiles();
            focusLine.show(null);
            endLabel.setVisibility(GONE);
        }
        host.io().execute(() -> {
            JSONObject cat = null;
            try {
                cat = SeasonvarClient.catalog(getContext(), origin, country,
                        genre, year, sort, targetPage, fhd, hd, subs)
                        .optJSONObject("catalog");
                if (cat == null) throw new Exception("empty");
            } catch (Exception e) {
                cat = null;
            }
            final JSONObject result = cat;
            host.post(() -> {
                if (gen != generation) return; // filters changed meanwhile
                loading = false;
                if (result == null) {
                    if (!append) {
                        grid.clearTiles();
                        summary.setText("Нет соединения");
                        endLabel.setVisibility(VISIBLE);
                        Theme.offerRetry(endLabel, "Каталог не загрузился", this::loadFirstPage);
                    } else {
                        // Re-arm the near-bottom trigger (0.4.7, Kimi
                        // audit #2): the signal already fired for this
                        // tile count, and before the fix the rest of
                        // the catalog stayed unreachable until the
                        // filters changed. The next focus move at the
                        // bottom retries the page — a viewer gesture,
                        // so no request loop.
                        summary.setText("↓   Повторить загрузку страницы");
                        grid.rearmNearBottom();
                    }
                    return;
                }
                showPage(result, append);
            });
        });
    }

    private void showPage(JSONObject cat, boolean append) {
        total = cat.optInt("total", 0);
        page = cat.optInt("page", append ? page + 1 : 1);
        pages = cat.optInt("pages", 1);
        summary.setText("Всего " + total + " · страница " + page + " из " + pages);
        // Blacklist (0.4.9): hidden serials leave the data before
        // the grid sees the page (indices stay consistent).
        JSONArray rawItems = cat.optJSONArray("items");
        JSONArray items = LocalStore.withoutBlacklisted(getContext(), rawItems);

        if (!append) {
            grid.setTiles(items, Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
            if (grid.getTileCount() == 0) {
                if (page < pages) {
                    // A whole first page hidden by the blacklist is
                    // not an empty catalog (0.5.0, Qwen audit #3):
                    // walk on to the next page instead of declaring
                    // «ничего нет» while pages remain.
                    endLabel.setVisibility(GONE);
                    loadNextPage();
                    enrichPage(items);
                    return;
                }
                endLabel.setText(rawItems != null && rawItems.length() > 0
                        && total > 0
                        ? "Всё по этим фильтрам — в вашем чёрном списке."
                        : "По этим фильтрам ничего нет.");
                endLabel.setVisibility(VISIBLE);
                // Empty result: focus returns to the panel (§3.2),
                // to the row that was actually changed (0.5.0).
                focusPanelRow(lastChangedIndex);
            } else {
                endLabel.setVisibility(GONE);
                if (!keepFilters) grid.focusFirst();
            }
        } else {
            int before = grid.getTileCount();
            grid.appendTiles(items); // focus and scroll untouched (§3.2)
            if (grid.getTileCount() == before && page < pages) {
                // The page contributed nothing visible — every item
                // was blacklisted (0.5.0, Qwen audit #3). Before this
                // fix the near-bottom trigger never re-armed here
                // (the tile count did not change, and only the error
                // branch re-armed), so the rest of the catalog was
                // unreachable. Re-arm and walk on to the next page;
                // the walk is bounded by `pages` and by each page
                // being a separate service reply.
                grid.rearmNearBottom();
                loadNextPage();
                enrichPage(items);
                return;
            }
        }
        if (append && grid.getTileCount() == 0 && page >= pages) {
            endLabel.setText("По этим фильтрам нет доступных сериалов.");
            endLabel.setVisibility(VISIBLE);
        }
        enrichPage(items);
    }

    /** Background cardmeta for this page's page_ids (§2.4): whatever
     *  meta the service already has is merged into the shown tiles;
     *  unknown ids are absent from the map and their tiles stay plain.
     *  A failed call changes nothing on screen. */
    private void enrichPage(JSONArray items) {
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
                // The map travels under "cardmeta"; tolerate it at the root.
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

    // ------------------------------------------------------- filter dictionaries
    private void pickDialog(String title, String[] labels, Picker onPick) {
        new AlertDialog.Builder(getContext())
                .setTitle(title)
                .setItems(labels, (d, w) -> onPick.pick(w))
                .setNegativeButton("Отмена", null)
                .show();
    }

    private void ensureFilters(Runnable ready) {
        if (filtersCache != null) { ready.run(); return; }
        int request = ++pickerRequest;
        View source = findFocus();
        host.io().execute(() -> {
            JSONObject f = null;
            try { f = SeasonvarClient.filters(getContext()).optJSONObject("filters"); }
            catch (Exception ignored) { }
            final JSONObject ff = f;
            host.post(() -> {
                if (request != pickerRequest || !isShown() || findFocus() != source) return;
                filtersCache = ff;
                ready.run();
            });
        });
    }

    /** Genre list fallback: mirrors the site's genre select, used only
     *  when the service's /api/filters cannot be reached. */
    private JSONArray fallbackGenres() {
        Object[][] g = {
                {19, "Discovery&BBC"}, {1, "анимационные"}, {18, "аниме"},
                {5, "боевики"}, {6, "детективы"}, {13, "документальные"},
                {8, "драмы"}, {14, "исторические"}, {17, "комедия"},
                {9, "криминальные"}, {4, "мелодрамы"}, {15, "мистические"},
                {10, "отечественные"}, {11, "приключения"}, {20, "реалити-шоу"},
                {12, "семейные"}, {21, "театр"}, {16, "триллеры"},
                {7, "ужасы"}, {2, "фантастические"}, {3, "фэнтези"}};
        JSONArray out = new JSONArray();
        try {
            for (Object[] row : g)
                out.put(new JSONObject().put("id", row[0]).put("name", row[1]));
        } catch (Exception ignored) { }
        return out;
    }

    private static String originLabel(String key) {
        switch (key) {
            case "russian": return "Российские";
            case "foreign": return "Зарубежные";
            default: return "Все сериалы";
        }
    }

    private static String sortLabel(String key) {
        switch (key) {
            case "popularity": return "По популярности";
            case "kinopoisk": return "По Кинопоиску";
            case "imdb": return "По IMDb";
            case "year": return "По году";
            case "title": return "По названию";
            default: return "По добавлению";
        }
    }

    // -------------------------------------------------------------------- keys
    /** Right from the panel returns to the grid's remembered tile
     *  (§3.2); left from the grid's first column is FocusGrid's
     *  onExitLeft, wired above. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            if (panelRows.contains(findFocus())) {
                if (key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (endLabel.isShown() && endLabel.isFocusable()) return endLabel.requestFocus();
                    if (grid.restoreFocus()) keepFilters = false;
                    return true;
                }
                if (key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN) {
                    keepFilters = true;
                    return focusPanelRow(panelRows.indexOf(findFocus())
                            + (key == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1));
                }
            }
            if (endLabel.hasFocus() && key == KeyEvent.KEYCODE_DPAD_LEFT)
                return focusPanelRow(lastFilter);
        }
        return super.dispatchKeyEvent(event);
    }
}
