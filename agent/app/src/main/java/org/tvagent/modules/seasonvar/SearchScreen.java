package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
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

    private static final int COLUMNS = 3;        // §3.3
    private static final int KEY_DP = 44;        // §3.3
    private static final int KEY_GAP_DP = 5;     // §3.3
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
    private final LinearLayout historyRow;
    private final ScrollView historyScroll;
    private final TextView resultsTitle;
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
        setOrientation(HORIZONTAL);
        Theme.screenInsets(this);
        setClipChildren(true);
        setClipToPadding(true);

        LinearLayout input = new LinearLayout(ctx);
        input.setOrientation(VERTICAL);
        addView(input, new LayoutParams(0, LayoutParams.MATCH_PARENT, 57f));
        LinearLayout matches = new LinearLayout(ctx);
        matches.setOrientation(VERTICAL);
        LayoutParams right = new LayoutParams(0, LayoutParams.MATCH_PARENT, 43f);
        right.leftMargin = Theme.dp(ctx, 22);
        addView(matches, right);

        TextView heading = new TextView(ctx);
        heading.setText("Поиск");
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        input.addView(heading);

        // ---- query line (§3.3)
        queryView = new TextView(ctx);
        Theme.style(queryView, Theme.SP_SEARCH_QUERY, Theme.TEXT, false);
        queryView.setBackground(Theme.cardBackground(ctx, Theme.SURFACE,
                Theme.BORDER, Theme.BORDER_DP));
        queryView.setPadding(Theme.dp(ctx, 16), 0, Theme.dp(ctx, 16), 0);
        queryView.setGravity(Gravity.CENTER_VERTICAL);
        queryView.setSingleLine(true);
        queryView.setEllipsize(android.text.TextUtils.TruncateAt.START);
        queryView.setFocusable(false);
        LayoutParams queryLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, QUERY_H_DP));
        queryLp.topMargin = Theme.dp(ctx, 16);
        input.addView(queryView, queryLp);
        keyboard = new LinearLayout(ctx);
        keyboard.setOrientation(VERTICAL);
        LayoutParams kbLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        kbLp.topMargin = Theme.dp(ctx, 15);
        input.addView(keyboard, kbLp);
        resultsTitle = new TextView(ctx);
        Theme.applyShelfTitle(resultsTitle);
        resultsTitle.setPadding(Theme.dp(ctx, 8), Theme.dp(ctx, 5), 0, Theme.dp(ctx, 12));
        matches.addView(resultsTitle);
        historyScroll = new ScrollView(ctx);
        historyScroll.setFocusable(false);
        historyScroll.setSmoothScrollingEnabled(false);
        historyRow = new LinearLayout(ctx);
        historyRow.setOrientation(VERTICAL);
        historyScroll.addView(historyRow);
        matches.addView(historyScroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        status = new TextView(ctx);
        Theme.applyMeta(status);
        status.setFocusable(false);
        status.setVisibility(GONE);
        LayoutParams statusLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        statusLp.topMargin = Theme.dp(ctx, 14);
        matches.addView(status, statusLp);

        retryButton = makeButton("Повторить", v -> runSearch());
        retryButton.setVisibility(GONE);
        LayoutParams retryLp = new LayoutParams(
                LayoutParams.WRAP_CONTENT, Theme.dp(ctx, KEY_DP));
        retryLp.topMargin = Theme.dp(ctx, 10);
        retryButton.setPadding(Theme.dp(ctx, 18), 0, Theme.dp(ctx, 18), 0);
        matches.addView(retryButton, retryLp);

        grid = new FocusGrid(ctx, COLUMNS);
        grid.setGapsDp(12, 14);
        grid.setOnExitLeftListener((tile, index) -> focusKeyboard());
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
        focusLine = new FocusLine(ctx);
        grid.setOnTileFocusListener((tile, data, index) -> focusLine.show(data));
        LayoutParams gridLp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
        gridLp.topMargin = Theme.dp(ctx, 8);
        matches.addView(grid, gridLp);
        matches.addView(focusLine);
        grid.onHidden(() -> {
            resultsTitle.setText("Найдено   " + grid.getTileCount());
            if (grid.getTileCount() == 0) {
                focusLine.setVisibility(GONE);
                status.setText("Все найденные сериалы скрыты. Вернуть их можно в разделе «Мои сериалы».");
                status.setVisibility(VISIBLE);
                focusKeyboard();
            }
        });
        buildKeyboard();
        buildHistory();
        updateQueryView();

    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new SearchScreen(host.ctx(), host);
    }

    /** Re-entry: history may have changed; query and results stay (§3.3). */
    public void refresh() {
        if (grid.getTileCount() == 0 && !searching) buildHistory();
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
        if (target.isLaidOut()) return target.requestFocus();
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
            specialKeys.get(0).requestFocus();
        });
        addSpecial(special, "Пробел", 140, v -> appendLetter(" "));
        addSpecial(special, "⌫", 56, v -> backspace()).setContentDescription("Стереть букву");
        addSpecial(special, "Очистить", 110, v -> {
            query.setLength(0);
            updateQueryView();
        });
        keyboard.addView(special, rowLp(true));
        TextView submit = makeButton("Найти", v -> runSearch());
        submit.setOnFocusChangeListener((v, focused) -> Theme.option(submit, true, focused));
        Theme.option(submit, true, false);
        findKey = submit;
        keyboard.addView(submit, rowLp(true));
    }

    private TextView addSpecial(LinearLayout line, String label, int widthDp,
                                OnClickListener action) {
        TextView key = makeButton(label, action);
        specialKeys.add(key);
        line.addView(key, keyLp(widthDp, line.getChildCount() > 0));
        return key;
    }

    private LayoutParams keyLp(int widthDp, boolean gapBefore) {
        LayoutParams lp = new LayoutParams(0, LayoutParams.MATCH_PARENT, widthDp);
        if (gapBefore) lp.leftMargin = Theme.dp(getContext(), KEY_GAP_DP);
        return lp;
    }

    private LayoutParams rowLp(boolean gapBefore) {
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f);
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
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setEllipsize(android.text.TextUtils.TruncateAt.END);
            chip.setFocusable(true);
            chip.setFocusableInTouchMode(false);
            chip.setClickable(true);
            chip.setLongClickable(true);
            chip.setOnFocusChangeListener((v, hasFocus) -> {
                if (hasFocus) Theme.reveal(chip);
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
            LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, Theme.dp(ctx, 39));
            lp.leftMargin = Theme.dp(ctx, 8);
            lp.bottomMargin = Theme.dp(ctx, 6);
            historyRow.addView(chip, lp);
        }
        showHistory();
    }

    private void showHistory() {
        boolean recent = historyRow.getChildCount() != 0;
        resultsTitle.setText(recent ? "Недавние запросы" : "Результаты");
        historyScroll.setVisibility(recent ? VISIBLE : GONE);
        grid.setVisibility(GONE);
        focusLine.show(null);
        focusLine.setVisibility(GONE);
        retryButton.setVisibility(GONE);
        status.setVisibility(recent ? GONE : VISIBLE);
        status.setText("Введите название и нажмите «Найти»");
    }

    private void appendLetter(String letter) {
        if (letter.equals(" ") && (query.length() == 0 || query.charAt(query.length() - 1) == ' ')) return;
        query.append(letter);
        updateQueryView();
    }

    private void backspace() {
        if (query.length() > 0) query.setLength(query.offsetByCodePoints(query.length(), -1));
        updateQueryView();
    }

    private void updateQueryView() {
        // Editing also invalidates a request that has not returned yet.
        generation++;
        searching = false;
        grid.clearTiles();
        showHistory();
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
        resultsTitle.setText("Результаты");
        historyScroll.setVisibility(GONE);
        grid.clearTiles();
        retryButton.setVisibility(GONE);
        status.setText("Идёт поиск…");
        findKey.requestFocus();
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
                if (gen != generation || !isAttachedToWindow()) return; // a newer search won
                searching = false;
                if (!success || result == null) {
                    // Offline (§3.3): keyboard/history keep working, the
                    // query is preserved, «Повторить» re-runs the search.
                    grid.clearTiles();
                    status.setText("Не удалось загрузить результаты. Проверьте подключение.");
                    status.setVisibility(VISIBLE);
                    retryButton.setVisibility(VISIBLE);
                    if (findKey.hasFocus()) retryButton.post(retryButton::requestFocus);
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
                    if (findKey.hasFocus()) focusKeyboard();
                } else {
                    status.setVisibility(GONE);
                    resultsTitle.setText("Найдено   " + grid.getTileCount());
                    grid.setVisibility(VISIBLE);
                    focusLine.setVisibility(VISIBLE);
                    if (findKey.hasFocus()) grid.focusFirst();
                    enrichResults(shown);
                }
            });
        });
    }

    /** Background cardmeta for the shown tiles (§2.4), as in the catalog:
     *  ready meta is merged in place, unknown ids stay plain. */
    private void enrichResults(JSONArray items) {
        final int request = generation;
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

    // -------------------------------------------------------------------- keys
    /** FocusGrid swallows DPAD at its edges (§1.4), so leaving the result
     *  grid upwards and entering it from the special-key row is resolved
     *  here, like the cross-zone moves on the home screen. */
    String hint(View focus) {
        if (historyRow.hasFocus()) return "OK   Повторить поиск       Удерживать OK   Удалить из истории";
        if (focus == findKey) return "OK   Найти";
        if (focus == retryButton) return "OK   Повторить поиск";
        return historyScroll.isShown() || grid.isShown() || retryButton.isShown()
                ? "OK   Ввести       ▶   Перейти к списку" : "OK   Ввести";
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            if (key == KeyEvent.KEYCODE_DEL) {
                if (!keyboard.hasFocus()) focusKeyboard();
                backspace();
                return true;
            }
            if (key == KeyEvent.KEYCODE_SEARCH || key == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                runSearch();
                return true;
            }
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && (historyRow.hasFocus() || retryButton.hasFocus()))
                return focusKeyboard();
            if (key == KeyEvent.KEYCODE_DPAD_RIGHT && keyboard.hasFocus()) {
                View current = findFocus();
                ViewGroup row = (ViewGroup) current.getParent();
                if (current == findKey || row.getChildAt(row.getChildCount() - 1) == current) {
                    if (grid.getVisibility() == VISIBLE && grid.restoreFocus()) return true;
                    if (retryButton.isShown()) return retryButton.requestFocus();
                    if (historyScroll.isShown()) return historyRow.getChildAt(0).requestFocus();
                    return true;
                }
            }
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && specialKeys.contains(findFocus()))
                return findKey.requestFocus();
            if (key == KeyEvent.KEYCODE_DPAD_UP && grid.getFocusedTile() != null
                    && grid.getFocusedIndex() < grid.getColumns()) return focusKeyboard();
            int symbol = event.getUnicodeChar();
            if (symbol > 0 && !Character.isISOControl(symbol) && !event.isCtrlPressed()
                    && (symbol & android.view.KeyCharacterMap.COMBINING_ACCENT) == 0) {
                if (!keyboard.hasFocus()) focusKeyboard();
                appendLetter(new String(Character.toChars(symbol)));
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }
}

