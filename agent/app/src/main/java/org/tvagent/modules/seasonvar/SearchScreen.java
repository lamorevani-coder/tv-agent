package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.GridLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** Search screen (DESIGN-NEW.md §3.3): query line, recent queries from
 *  LocalStore (up to 8, long-press removes one), the module's own
 *  on-screen keyboard (RU/EN layouts, one toggle key, layout remembered
 *  for the session; no per-letter autosearch — one «Найти» press is one
 *  SeasonvarClient.search call), and the results in the same 104x156
 *  FocusGrid tile as everywhere else. No system IME: its focus behaviour
 *  on TV firmware is unpredictable, the module needs it deterministic. */
public class SearchScreen extends LinearLayout {

    private static final int COLUMNS = 7;        // §3.3
    private static final int KEY_DP = 44;        // §3.3
    private static final int KEY_GAP_DP = 6;     // §3.3
    private static final int QUERY_H_DP = 48;    // §3.3

    private static final String[][] RU_ROWS = {
            {"Й", "Ц", "У", "К", "Е", "Н", "Г", "Ш", "Щ", "З", "Х", "Ъ"},
            {"Ф", "Ы", "В", "А", "П", "Р", "О", "Л", "Д", "Ж", "Э"},
            {"Я", "Ч", "С", "М", "И", "Т", "Ь", "Б", "Ю", "Ё"},
            {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"}};
    private static final String[][] EN_ROWS = {
            {"Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"},
            {"A", "S", "D", "F", "G", "H", "J", "K", "L"},
            {"Z", "X", "C", "V", "B", "N", "M"},
            {"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"}};

    /** Session-scoped layout memory (§3.3), deliberately not persisted. */
    private static boolean russianLayout = true;

    private final ScreenHost host;
    private final StringBuilder query = new StringBuilder();
    private final TextView queryView;
    private final GridLayout historyRow;
    private final LinearLayout keyboard;
    private final TextView status;
    private final TextView retryButton;
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private final List<View> specialKeys = new ArrayList<>();
    private View firstKey;
    private View findKey;
    private boolean searching = false;
    private int generation = 0;

    public SearchScreen(Context ctx, ScreenHost host) {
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

        TextView heading = new TextView(ctx);
        heading.setText("Поиск");
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        addView(heading);

        // ---- query line (§3.3)
        queryView = new TextView(ctx);
        Theme.style(queryView, Theme.SP_SEARCH_QUERY, Theme.TEXT, false);
        queryView.setBackground(Theme.cardBackground(ctx, Theme.SURFACE,
                Theme.BORDER, Theme.BORDER_DP));
        queryView.setPadding(Theme.dp(ctx, 16), 0, Theme.dp(ctx, 16), 0);
        queryView.setGravity(Gravity.CENTER_VERTICAL);
        queryView.setSingleLine(true);
        queryView.setFocusable(false);
        LayoutParams queryLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, QUERY_H_DP));
        queryLp.topMargin = Theme.dp(ctx, 16);
        addView(queryView, queryLp);

        // ---- history: newest first, up to LocalStore.MAX_SEARCH_HISTORY
        historyRow = new GridLayout(ctx);
        historyRow.setColumnCount(4);
        LayoutParams historyLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        historyLp.topMargin = Theme.dp(ctx, 10);
        addView(historyRow, historyLp);

        // ---- own keyboard (§3.3)
        keyboard = new LinearLayout(ctx);
        keyboard.setOrientation(VERTICAL);
        LayoutParams kbLp = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        kbLp.topMargin = Theme.dp(ctx, 12);
        addView(keyboard, kbLp);

        // ---- status / retry / results
        status = new TextView(ctx);
        Theme.applyMeta(status);
        status.setFocusable(false);
        status.setVisibility(GONE);
        LayoutParams statusLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = Theme.dp(ctx, 14);
        addView(status, statusLp);

        retryButton = makeButton("Повторить", v -> runSearch());
        retryButton.setVisibility(GONE);
        LayoutParams retryLp = new LayoutParams(
                LayoutParams.WRAP_CONTENT, Theme.dp(ctx, KEY_DP));
        retryLp.topMargin = Theme.dp(ctx, 10);
        addView(retryButton, retryLp);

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
                @Override public void onChanged() { runSearch(); }
            });
            return true;
        });
        focusLine = new FocusLine(ctx);
        grid.setOnTileFocusListener((tile, data, index) -> focusLine.show(data));
        LayoutParams gridLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Theme.dp(ctx, 8);
        addView(grid, gridLp);
        addView(focusLine);

        TextView hint = new TextView(ctx);
        hint.setText("OK — ввести букву · «Найти» — поиск · долгое OK на плитке — меню");
        Theme.applyHint(hint);
        hint.setFocusable(false);
        addView(hint);

        buildKeyboard();
        buildHistory();
        updateQueryView();
        post(this::focusEntry);
    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new SearchScreen(host.ctx(), host);
    }

    /** Re-entry: history may have changed; query and results stay (§3.3). */
    public void refresh() {
        buildHistory();
        post(this::focusEntry);
    }

    /** Entry focus (§3.3): «Найти» when the query is non-empty, otherwise
     *  the first letter key; results keep their remembered tile. */
    public boolean focusEntry() {
        if (grid.getTileCount() > 0 && grid.getFocusedIndex() >= 0 && grid.restoreFocus())
            return true;
        return focusKeyboard();
    }

    private boolean focusKeyboard() {
        View target = query.toString().trim().isEmpty() ? firstKey : findKey;
        if (target == null) target = findKey != null ? findKey : firstKey;
        if (target == null) return false;
        final View t = target;
        t.post(t::requestFocus);
        return true;
    }

    // --------------------------------------------------------------- keyboard
    private void buildKeyboard() {
        keyboard.removeAllViews();
        specialKeys.clear();
        firstKey = null;
        Context ctx = getContext();
        String[][] rows = russianLayout ? RU_ROWS : EN_ROWS;
        for (String[] row : rows) {
            LinearLayout line = new LinearLayout(ctx);
            line.setOrientation(HORIZONTAL);
            for (String letter : row) {
                TextView key = makeButton(letter, v -> appendLetter(letter));
                if (firstKey == null) firstKey = key;
                line.addView(key, keyLp(KEY_DP, line.getChildCount() > 0));
            }
            keyboard.addView(line, rowLp(keyboard.getChildCount() > 0));
        }
        LinearLayout special = new LinearLayout(ctx);
        special.setOrientation(HORIZONTAL);
        addSpecial(special, russianLayout ? "EN" : "RU", 56, v -> {
            russianLayout = !russianLayout;
            buildKeyboard();
            focusKeyboard();
        });
        addSpecial(special, "Пробел", 140, v -> appendLetter(" "));
        addSpecial(special, "⌫", 56, v -> backspace());
        addSpecial(special, "Очистить", 110, v -> {
            query.setLength(0);
            updateQueryView();
        });
        findKey = addSpecial(special, "Найти", 110, v -> runSearch());
        keyboard.addView(special, rowLp(true));
    }

    private TextView addSpecial(LinearLayout line, String label, int widthDp,
                                OnClickListener action) {
        TextView key = makeButton(label, action);
        specialKeys.add(key);
        line.addView(key, keyLp(widthDp, line.getChildCount() > 0));
        return key;
    }

    private LayoutParams keyLp(int widthDp, boolean gapBefore) {
        LayoutParams lp = new LayoutParams(
                Theme.dp(getContext(), widthDp), Theme.dp(getContext(), KEY_DP));
        if (gapBefore) lp.leftMargin = Theme.dp(getContext(), KEY_GAP_DP);
        return lp;
    }

    private LayoutParams rowLp(boolean gapBefore) {
        LayoutParams lp = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        if (gapBefore) lp.topMargin = Theme.dp(getContext(), KEY_GAP_DP);
        return lp;
    }

    /** A keyboard key / action button: raised idle, amber in focus (§1.4). */
    private TextView makeButton(String label, OnClickListener action) {
        Context ctx = getContext();
        TextView key = new TextView(ctx);
        key.setText(label);
        Theme.style(key, Theme.SP_BODY, Theme.TEXT, false);
        key.setGravity(Gravity.CENTER);
        key.setBackground(Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                Theme.BORDER, Theme.BORDER_DP));
        key.setFocusable(true);
        key.setFocusableInTouchMode(false);
        key.setClickable(true);
        key.setOnFocusChangeListener((v, hasFocus) -> {
            key.setBackground(hasFocus
                    ? Theme.accentBackground(ctx)
                    : Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                            Theme.BORDER, Theme.BORDER_DP));
            key.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
        });
        key.setOnClickListener(action);
        return key;
    }

    // ---------------------------------------------------------------- history
    private void buildHistory() {
        historyRow.removeAllViews();
        Context ctx = getContext();
        for (String past : LocalStore.getSearchHistory(ctx)) {
            TextView chip = new TextView(ctx);
            chip.setText(past);
            Theme.applyChipText(chip, false);
            chip.setBackground(Theme.chipBackground(ctx, false));
            chip.setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 7),
                    Theme.dp(ctx, 14), Theme.dp(ctx, 7));
            chip.setSingleLine(true);
            chip.setFocusable(true);
            chip.setFocusableInTouchMode(false);
            chip.setClickable(true);
            chip.setLongClickable(true);
            chip.setOnFocusChangeListener((v, hasFocus) -> {
                chip.setBackground(hasFocus
                        ? Theme.accentBackground(ctx) : Theme.chipBackground(ctx, false));
                chip.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
            });
            chip.setOnClickListener(v -> {
                query.setLength(0);
                query.append(past);
                updateQueryView();
                runSearch();
            });
            // Long-press on a history row removes that query (§3.3).
            chip.setOnLongClickListener(v -> {
                LocalStore.removeSearchQuery(getContext(), past);
                buildHistory();
                focusKeyboard();
                return true;
            });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.rightMargin = Theme.dp(ctx, 10);
            lp.bottomMargin = Theme.dp(ctx, 8);
            historyRow.addView(chip, lp);
        }
        historyRow.setVisibility(historyRow.getChildCount() > 0 ? VISIBLE : GONE);
    }

    // ------------------------------------------------------------------ query
    private void appendLetter(String letter) {
        query.append(letter);
        updateQueryView();
    }

    private void backspace() {
        if (query.length() > 0) query.setLength(query.length() - 1);
        updateQueryView();
    }

    private void updateQueryView() {
        // Any edit clears the empty-query highlight (§3.3).
        queryView.setBackground(Theme.cardBackground(getContext(), Theme.SURFACE,
                Theme.BORDER, Theme.BORDER_DP));
        if (query.length() == 0) {
            queryView.setText("Название сериала…");
            queryView.setTextColor(Theme.TEXT_QUIET);
        } else {
            queryView.setText(query.toString());
            queryView.setTextColor(Theme.TEXT);
        }
    }

    private void highlightEmptyQuery() {
        queryView.setBackground(Theme.cardBackground(getContext(), Theme.SURFACE,
                Theme.ERROR, 2));
    }

    // ----------------------------------------------------------------- search
    /** The only path to the service from this screen: «Найти» (or a
     *  history row). Letters never trigger a request (§3.3). */
    private void runSearch() {
        final String q = query.toString().trim();
        if (q.isEmpty()) {
            highlightEmptyQuery(); // a highlighted line, not a toast (§3.3)
            if (findKey != null) findKey.requestFocus();
            return;
        }
        if (searching) return;
        searching = true;
        LocalStore.addSearchQuery(getContext(), q);
        buildHistory();
        retryButton.setVisibility(GONE);
        status.setText("Ищу «" + q + "»…");
        status.setVisibility(VISIBLE);
        final int gen = ++generation;
        host.io().execute(() -> {
            JSONArray items = null;
            boolean ok = true;
            try {
                items = SeasonvarClient.search(getContext(), q).optJSONArray("items");
            } catch (Exception e) {
                ok = false;
            }
            final JSONArray result = items;
            final boolean success = ok;
            host.post(() -> {
                if (gen != generation) return; // a newer search won
                searching = false;
                if (!success) {
                    // Offline (§3.3): keyboard/history keep working, the
                    // query is preserved, «Повторить» re-runs the search.
                    grid.clearTiles();
                    status.setText("Поиск недоступен — проверьте связь с реле.");
                    status.setVisibility(VISIBLE);
                    retryButton.setVisibility(VISIBLE);
                    retryButton.post(retryButton::requestFocus);
                    return;
                }
                // Blacklist (0.4.9): filtered from the data before
                // the grid; enrichment uses the same filtered list.
                final JSONArray shown = LocalStore.withoutBlacklisted(
                        getContext(), result);
                grid.setTiles(shown, Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
                if (grid.getTileCount() == 0) {
                    status.setText("Ничего не нашлось по запросу «" + q + "»");
                    status.setVisibility(VISIBLE);
                    focusKeyboard(); // back on «Найти», query kept for editing
                } else {
                    status.setVisibility(GONE);
                    grid.focusFirst();
                    enrichResults(shown);
                }
            });
        });
    }

    /** Background cardmeta for the shown tiles (§2.4), as in the catalog:
     *  ready meta is merged in place, unknown ids stay plain. */
    private void enrichResults(JSONArray items) {
        if (items == null) return;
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
            JSONObject map;
            try {
                JSONObject resp = SeasonvarClient.cardmeta(getContext(), pageIds);
                map = resp.optJSONObject("cardmeta");
                if (map == null) map = resp;
            } catch (Exception ignored) {
                return;
            }
            final JSONObject meta = map;
            host.post(() -> {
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

    // -------------------------------------------------------------------- keys
    /** FocusGrid swallows DPAD at its edges (§1.4), so leaving the result
     *  grid upwards and entering it from the special-key row is resolved
     *  here, like the cross-zone moves on the home screen. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            View focused = findFocus();
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && specialKeys.contains(focused)
                    && grid.restoreFocus())
                return true;
            if (key == KeyEvent.KEYCODE_DPAD_UP && grid.getFocusedTile() != null
                    && grid.getFocusedIndex() < COLUMNS && focusKeyboard())
                return true;
        }
        return super.dispatchKeyEvent(event);
    }
}

