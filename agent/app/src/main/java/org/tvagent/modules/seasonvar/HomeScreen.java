package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Home screen (DESIGN-NEW.md §3.1): header with the session label, an
 *  action-chip row, then poster shelves — «Продолжить просмотр» and
 *  «Мои сериалы» from LocalStore, «Обновления сегодня» from the relay.
 *  An empty shelf is not drawn at all; in its place stands one quiet,
 *  unfocusable hint line. Each shelf is a FocusGrid used as a single
 *  horizontal row (columns == tile count, poster 118x177).
 *
 *  Updates tiles may have no poster: TileView/PosterLoader derive it
 *  from page_id (cdn.svstat.net/oblojka/<id>.jpg) and otherwise draw a
 *  plain surface tile — no substitute artwork (§2.2).
 *
 *  DPAD between zones is resolved in dispatchKeyEvent, because a
 *  FocusGrid deliberately consumes presses at its own edges (§1.4):
 *  up from a shelf's first row goes to the previous shelf or the chip
 *  row, down from its last row to the next shelf. */
public class HomeScreen extends LinearLayout {

    private final ScreenHost host;
    private final TextView sessionView;
    private final ScrollView scroller;
    private final LinearLayout continueSection;
    private final LinearLayout updatesSection;
    private final LinearLayout mySection;
    private final List<View> chips = new ArrayList<>();
    private final List<FocusGrid> shelves = new ArrayList<>();
    private int lastChip = 0;
    private int updatesGeneration = 0;

    public HomeScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        setBackground(Theme.backgroundGradient());
        setClipChildren(false);
        setClipToPadding(false);

        // ---- header: title left, session right (§3.1)
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(HORIZONTAL);
        header.setPadding(Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, Theme.OVERSCAN_Y_DP),
                Theme.dp(ctx, Theme.OVERSCAN_X_DP), 0);
        TextView title = new TextView(ctx);
        title.setText("SeasonVar — сериалы");
        Theme.applyScreenTitle(title);
        title.setFocusable(false);
        header.addView(title, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        sessionView = new TextView(ctx);
        Theme.applyMeta(sessionView);
        sessionView.setFocusable(false);
        header.addView(sessionView, new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        addView(header);

        // ---- action chips (§3.1)
        LinearLayout chipRow = new LinearLayout(ctx);
        chipRow.setOrientation(HORIZONTAL);
        chipRow.setPadding(Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, 16),
                Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, 8));
        chipRow.setClipChildren(false);
        addChip(chipRow, "Каталог", host::goCatalog);
        addChip(chipRow, "Поиск", host::goSearch);
        addChip(chipRow, "Мои сериалы", host::goMySeries);
        addChip(chipRow, "Обновления", this::focusUpdates);
        addView(chipRow);

        // ---- shelves, the whole screen scrolls vertically (§3.1)
        scroller = new ScrollView(ctx);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setClipChildren(false);
        scroller.setClipToPadding(false);
        scroller.setFocusable(false);
        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(VERTICAL);
        body.setPadding(Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, 8),
                Theme.dp(ctx, Theme.OVERSCAN_X_DP), Theme.dp(ctx, Theme.OVERSCAN_Y_DP));
        body.setClipChildren(false);
        body.setClipToPadding(false);
        continueSection = section(ctx);
        updatesSection = section(ctx);
        mySection = section(ctx);
        body.addView(continueSection);
        body.addView(updatesSection);
        body.addView(mySection);
        scroller.addView(body, new ScrollView.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addView(scroller, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        refresh();
    }

    /** Convenience factory with the same result as the constructor. */
    public static View build(ScreenHost host) {
        return new HomeScreen(host.ctx(), host);
    }

    // ------------------------------------------------------------------ data
    /** Re-read LocalStore shelves and reload updates; the session label
     *  is re-read through the host. Safe to call on every re-entry. */
    public void refresh() {
        Context ctx = getContext();
        sessionView.setText(host.sessionLabel());
        host.refreshSession(() -> sessionView.setText(host.sessionLabel()));

        shelves.clear();
        fillShelf(continueSection, "Продолжить просмотр",
                LocalStore.getAllProgress(ctx),
                "Продолжить пока нечего — откройте сериал из каталога.");
        fillShelf(mySection, "Мои сериалы",
                LocalStore.getMySeries(ctx),
                "«Мои сериалы» пусты — удерживайте OK на плитке, чтобы добавить.");
        loadUpdates();
        post(this::focusEntry);
    }

    private void loadUpdates() {
        showShelfHint(updatesSection, "Загрузка обновлений…");
        final int generation = ++updatesGeneration;
        host.io().execute(() -> {
            JSONArray items = null;
            boolean ok = true;
            try {
                items = SeasonvarClient.updates(getContext()).optJSONArray("items");
            } catch (Exception e) {
                ok = false;
            }
            final JSONArray result = items;
            final boolean success = ok;
            host.post(() -> {
                if (generation != updatesGeneration) return; // a newer refresh won
                if (!success) {
                    showShelfHint(updatesSection, "Обновления не загрузились.");
                    return;
                }
                // Local shelves were registered in refresh(); updates sit
                // between them, so rebuild order: continue, updates, mine.
                FocusGrid mine = shelves.isEmpty() ? null : shelves.get(shelves.size() - 1);
                boolean hadMine = mine != null && mySection.getChildCount() > 1;
                if (hadMine) shelves.remove(shelves.size() - 1);
                fillShelf(updatesSection, "Обновления сегодня", result,
                        "Сегодня пока без обновлений.");
                if (hadMine) shelves.add(mine);
            });
        });
    }

    // ---------------------------------------------------------------- shelves
    private LinearLayout section(Context ctx) {
        LinearLayout s = new LinearLayout(ctx);
        s.setOrientation(VERTICAL);
        s.setClipChildren(false);
        s.setClipToPadding(false);
        return s;
    }

    /** Empty data draws no shelf — one hint line instead (§3.1). */
    private void fillShelf(LinearLayout section, String title, JSONArray items,
                           String emptyHint) {
        section.removeAllViews();
        if (items == null || items.length() == 0) {
            showShelfHint(section, emptyHint);
            return;
        }
        Context ctx = getContext();
        TextView heading = new TextView(ctx);
        heading.setText(title);
        Theme.applyShelfTitle(heading);
        heading.setFocusable(false);
        LayoutParams headingLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, 28));
        headingLp.topMargin = Theme.dp(ctx, 16);
        section.addView(heading, headingLp);

        FocusGrid shelf = new FocusGrid(ctx, Math.max(1, items.length()));
        shelf.setGapsDp(16, 0);
        shelf.setVerticalScrollBarEnabled(false);
        wireShelf(shelf, section);
        shelf.setTiles(items, Theme.POSTER_SHELF_W_DP, Theme.POSTER_SHELF_H_DP);
        if (shelf.getTileCount() == 0) { // every item lacked a title (§2.2)
            showShelfHint(section, emptyHint);
            return;
        }
        shelf.setColumns(Math.max(1, shelf.getTileCount()));
        section.addView(shelf, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        shelves.add(shelf);
    }

    private void showShelfHint(LinearLayout section, String text) {
        section.removeAllViews();
        if (text == null || text.isEmpty()) return;
        TextView hint = new TextView(section.getContext());
        hint.setText(text);
        Theme.applyHint(hint);
        hint.setFocusable(false);
        LayoutParams lp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = Theme.dp(section.getContext(), 18);
        section.addView(hint, lp);
    }

    private void wireShelf(FocusGrid shelf, LinearLayout section) {
        shelf.setOnTileClickListener((tile, data, index) -> openTile(data));
        shelf.setOnTileLongClickListener((tile, data, index) -> {
            if (data == null) return false;
            TileMenu.show(getContext(), data, new TileMenu.Listener() {
                @Override public void onOpen(JSONObject t) { openTile(t); }
                @Override public void onContinue(JSONObject t, JSONObject p) { openTile(t); }
                @Override public void onChanged() { refresh(); }
            });
            return true;
        });
        shelf.setOnTileFocusListener((tile, data, index) ->
                scroller.post(() -> scroller.smoothScrollTo(0,
                        Math.max(0, section.getTop() - Theme.dp(getContext(), 8)))));
    }

    private void openTile(JSONObject data) {
        String url = data == null ? "" : data.optString("url", "");
        if (url.isEmpty()) host.toast("Нет ссылки на сериал");
        else host.openSerial(url);
    }

    // -------------------------------------------------------------------- chips
    private void addChip(LinearLayout row, String label, Runnable action) {
        Context ctx = getContext();
        TextView chip = new TextView(ctx);
        chip.setText(label);
        Theme.style(chip, Theme.SP_BODY, Theme.TEXT, false);
        chip.setBackground(Theme.chipBackground(ctx, false));
        chip.setPadding(Theme.dp(ctx, 18), Theme.dp(ctx, 9),
                Theme.dp(ctx, 18), Theme.dp(ctx, 9));
        chip.setFocusable(true);
        chip.setFocusableInTouchMode(false);
        chip.setClickable(true);
        final int index = chips.size();
        chip.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) lastChip = index;
            chip.setBackground(hasFocus
                    ? Theme.accentBackground(ctx) : Theme.chipBackground(ctx, false));
            chip.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
        });
        chip.setOnClickListener(v -> action.run());
        chips.add(chip);
        LayoutParams lp = new LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        if (index > 0) lp.leftMargin = Theme.dp(ctx, 12);
        row.addView(chip, lp);
    }

    private void focusUpdates() {
        // «Обновления» chip: jump to today's shelf, or toast its hint state.
        for (FocusGrid shelf : shelves) {
            if (shelf.getParent() == updatesSection) {
                shelf.restoreFocus();
                return;
            }
        }
        host.toast("Сегодня пока без обновлений");
    }

    // -------------------------------------------------------------------- focus
    /** Entry focus (§3.1): first tile of the first shelf, else «Каталог». */
    public boolean focusEntry() {
        for (FocusGrid shelf : shelves)
            if (shelf.restoreFocus()) return true;
        return focusChip(lastChip);
    }

    private boolean focusChip(int index) {
        if (chips.isEmpty()) return false;
        View chip = chips.get(Math.max(0, Math.min(index, chips.size() - 1)));
        chip.post(chip::requestFocus);
        scroller.smoothScrollTo(0, 0);
        return true;
    }

    /** Cross-zone DPAD the grids themselves swallow at their edges. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            View focused = findFocus();
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && chips.contains(focused)
                    && !shelves.isEmpty() && shelves.get(0).restoreFocus())
                return true;
            FocusGrid grid = gridOf(focused);
            if (grid != null && (key == KeyEvent.KEYCODE_DPAD_UP
                    || key == KeyEvent.KEYCODE_DPAD_DOWN)) {
                int cols = Math.max(1, grid.getColumns());
                int index = grid.getFocusedIndex();
                int count = grid.getTileCount();
                int pos = shelves.indexOf(grid);
                if (key == KeyEvent.KEYCODE_DPAD_UP && index < cols) {
                    if (pos > 0 && shelves.get(pos - 1).restoreFocus()) return true;
                    return focusChip(lastChip);
                }
                if (key == KeyEvent.KEYCODE_DPAD_DOWN && count > 0
                        && index >= count - 1 - ((count - 1) % cols)
                        && pos >= 0 && pos + 1 < shelves.size()
                        && shelves.get(pos + 1).restoreFocus())
                    return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private static FocusGrid gridOf(View focused) {
        ViewParent p = focused == null ? null : focused.getParent();
        while (p != null) {
            if (p instanceof FocusGrid) return (FocusGrid) p;
            p = p.getParent();
        }
        return null;
    }
}
