package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewParent;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Home screen (DESIGN-NEW.md §3.1): an action-chip row, then poster
 *  shelves — «Продолжить просмотр» and «Мои сериалы» from LocalStore,
 *  «Обновления сегодня» from the relay. The module header (title +
 *  session) belongs to the SeasonvarActivity shell ALONE (0.4.4:
 *  this screen used to draw a second identical header under it).
 *  An empty shelf is not drawn at all; in its place stands one quiet,
 *  unfocusable hint line. Each shelf is a FocusGrid used as a single
 *  horizontal row (columns == tile count, poster 118x177) inside a
 *  HorizontalScrollView: the row scrolls sideways with focus, so
 *  EVERY tile is reachable (0.4.3 cut the row at the screen edge --
 *  a vertical ScrollView cannot move a wide row sideways).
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

    /** Chip strip height: 16 top + chip (16sp text + 9+9 padding
     *  ≈ 38) + 8 bottom, as the row's own padding used to give. */
    private static final int CHIP_STRIP_H_DP = 62;

    private final ScreenHost host;
    private final HorizontalScrollView chipStrip;
    private final ScrollView scroller;
    // Hero «Продолжить» (0.5.0, Qwen wave 1 #2): one wide banner
    // between the chip strip and the shelves, carrying the single
    // best continue candidate. OK deep-links to the exact episode
    // on the card — the same landing every other deep link uses.
    private final LinearLayout hero;
    private final android.widget.ImageView heroPoster;
    private final TextView heroTitle;
    private final TextView heroLine;
    private String heroUrl = "";
    private int heroEpisode = 0;
    private String heroTranslation = "";
    private final LinearLayout continueSection;
    private final LinearLayout updatesSection;
    private final LinearLayout mySection;
    private final LinearLayout wantSection;
    private final List<View> chips = new ArrayList<>();
    private final List<FocusGrid> shelves = new ArrayList<>();
    private final FocusLine focusLine;
    private FocusGrid updatesShelf;
    private FocusGrid continueShelf;
    private FocusGrid myShelf;
    private FocusGrid wantShelf;
    private int lastChip = 0;
    private int updatesGeneration = 0;

    public HomeScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        setBackground(Theme.backgroundGradient());
        // Clipping ON at the root (0.4.8): with it off, shelf content
        // painted across the chip row on the live TV (Vol's photo) --
        // no zone of this screen may draw over another zone.
        setClipChildren(true);
        setClipToPadding(true);

        // ---- action chips (§3.1), in their own horizontal strip
        // (0.4.8): the row used to be a plain LinearLayout whose chips
        // were sized by their text with no overflow protection and no
        // clipping; now the row lives in a fixed-height clipped strip
        // that scrolls sideways with focus, exactly like a shelf, so
        // a chip is never wider than its text, never cut by a
        // neighbour and never overlaps the shelf below.
        chipStrip = new HorizontalScrollView(ctx);
        chipStrip.setHorizontalScrollBarEnabled(false);
        chipStrip.setFocusable(false);
        chipStrip.setClipChildren(true);
        chipStrip.setClipToPadding(true);
        LinearLayout chipRow = new LinearLayout(ctx);
        chipRow.setOrientation(HORIZONTAL);
        chipRow.setGravity(Gravity.CENTER_VERTICAL);
        chipRow.setPadding(Theme.dp(ctx, Theme.OVERSCAN_X_DP), 0,
                Theme.dp(ctx, Theme.OVERSCAN_X_DP), 0);
        chipRow.setClipChildren(true);
        addChip(chipRow, "Каталог", host::goCatalog);
        addChip(chipRow, "Поиск", host::goSearch);
        addChip(chipRow, "Мои сериалы", host::goMySeries);
        addChip(chipRow, "Мои обновления", host::goMyUpdates);
        addChip(chipRow, "Топ", host::goTop);
        addChip(chipRow, "Скоро", host::goSoon);
        addChip(chipRow, "Обновления", this::focusUpdates);
        chipStrip.addView(chipRow, new HorizontalScrollView.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT));
        addView(chipStrip, new LayoutParams(
                LayoutParams.MATCH_PARENT, Theme.dp(ctx, CHIP_STRIP_H_DP)));

        // ---- hero «Продолжить»: built once, filled by refresh(),
        // GONE when there is nothing to continue.
        hero = new LinearLayout(ctx);
        hero.setOrientation(HORIZONTAL);
        hero.setGravity(Gravity.CENTER_VERTICAL);
        hero.setFocusable(true);
        hero.setFocusableInTouchMode(false);
        hero.setClickable(true);
        hero.setClipChildren(true);
        hero.setBackground(Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                Theme.BORDER, Theme.BORDER_DP));
        hero.setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 10),
                Theme.dp(ctx, 18), Theme.dp(ctx, 10));
        heroPoster = new android.widget.ImageView(ctx);
        heroPoster.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        heroPoster.setClickable(false);
        heroPoster.setFocusable(false);
        hero.addView(heroPoster, new LinearLayout.LayoutParams(
                Theme.dp(ctx, 56), Theme.dp(ctx, 84)));
        LinearLayout heroTexts = new LinearLayout(ctx);
        heroTexts.setOrientation(VERTICAL);
        heroTexts.setClickable(false);
        heroTexts.setFocusable(false);
        TextView heroLabel = new TextView(ctx);
        heroLabel.setText("Продолжить");
        Theme.style(heroLabel, Theme.SP_META, Theme.ACCENT, true);
        heroLabel.setClickable(false);
        heroLabel.setFocusable(false);
        heroTexts.addView(heroLabel);
        heroTitle = new TextView(ctx);
        Theme.style(heroTitle, Theme.SP_SHELF_TITLE, Theme.TEXT, true);
        heroTitle.setSingleLine(true);
        heroTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heroTitle.setClickable(false);
        heroTitle.setFocusable(false);
        heroTexts.addView(heroTitle);
        heroLine = new TextView(ctx);
        Theme.applyMeta(heroLine);
        heroLine.setSingleLine(true);
        heroLine.setEllipsize(android.text.TextUtils.TruncateAt.END);
        heroLine.setClickable(false);
        heroLine.setFocusable(false);
        heroTexts.addView(heroLine);
        LinearLayout.LayoutParams heroTextsLp = new LinearLayout.LayoutParams(
                0, LayoutParams.WRAP_CONTENT, 1f);
        heroTextsLp.leftMargin = Theme.dp(ctx, 16);
        hero.addView(heroTexts, heroTextsLp);
        hero.setOnFocusChangeListener((v, hasFocus) -> hero.setBackground(hasFocus
                ? Theme.focusBackground(ctx, Theme.SURFACE_RAISED)
                : Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                        Theme.BORDER, Theme.BORDER_DP)));
        hero.setOnClickListener(v -> {
            if (heroUrl.isEmpty()) return;
            if (heroEpisode > 0)
                host.openSerial(heroUrl, heroEpisode,
                        heroTranslation.isEmpty() ? null : heroTranslation);
            else host.openSerial(heroUrl);
        });
        hero.setVisibility(GONE);
        LayoutParams heroLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        heroLp.leftMargin = Theme.dp(ctx, Theme.OVERSCAN_X_DP);
        heroLp.rightMargin = Theme.dp(ctx, Theme.OVERSCAN_X_DP);
        heroLp.topMargin = Theme.dp(ctx, 4);
        heroLp.bottomMargin = Theme.dp(ctx, 4);
        addView(hero, heroLp);

        // ---- shelves, the whole screen scrolls vertically (§3.1)
        scroller = new ScrollView(ctx);
        scroller.setVerticalScrollBarEnabled(false);
        // The viewport clips (0.4.4): unclipped, the shelves painted
        // past the bottom edge over the shell's fixed hint line.
        scroller.setClipChildren(true);
        scroller.setClipToPadding(true);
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
        wantSection = section(ctx);
        body.addView(continueSection);
        body.addView(updatesSection);
        body.addView(mySection);
        body.addView(wantSection);
        scroller.addView(body, new ScrollView.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        addView(scroller, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        // Focus line (0.4.7): fixed bottom zone under the shelves,
        // summarizing the focused tile from its already-loaded data.
        focusLine = new FocusLine(ctx);
        addView(focusLine);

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
        host.refreshSession(null); // the shell header shows the label

        fillHero();
        shelves.clear();
        updatesShelf = null;
        continueShelf = null;
        myShelf = null;
        wantShelf = null;
        fillShelf(continueSection, "Продолжить просмотр",
                LocalStore.getAllProgress(ctx),
                "Продолжить пока нечего — откройте сериал из каталога.");
        fillShelf(mySection, "Мои сериалы",
                LocalStore.getMySeries(ctx),
                "«Мои сериалы» пусты — удерживайте OK на плитке, чтобы добавить.");
        fillShelf(wantSection, "Хочу посмотреть",
                LocalStore.getWant(ctx),
                "«Хочу посмотреть» пусто — удерживайте OK на плитке, чтобы добавить.");
        loadUpdates();
        post(this::focusEntry);
    }

    /** The hero's candidate (0.5.0): the most recent progress
     *  record (getAllProgress is newest-first). A record left
     *  finished points at the NEXT episode when the season is
     *  known to continue; a mid-episode record points at itself
     *  with its «с M:SS» point. No record — no hero. All fields
     *  are the record's own; the translation label is not stored
     *  locally, so the line names episode and point only. */
    private void fillHero() {
        Context ctx = getContext();
        heroUrl = "";
        heroEpisode = 0;
        heroTranslation = "";
        JSONObject best = null;
        JSONArray all = LocalStore.getAllProgress(ctx);
        for (int i = 0; i < all.length(); i++) {
            JSONObject it = all.optJSONObject(i);
            if (it != null && it.optInt("episode", 0) > 0
                    && !it.optString("url", "").isEmpty()) { best = it; break; }
        }
        if (best == null) {
            hero.setVisibility(GONE);
            return;
        }
        int episode = best.optInt("episode", 0);
        boolean finished = best.optBoolean("position_finished", false);
        int total = best.optInt("episodes_total", 0);
        int target = episode;
        if (finished && (total <= 0 || episode < total)) target = episode + 1;
        heroUrl = best.optString("url", "");
        heroEpisode = target;
        heroTranslation = best.optString("translation", "");
        heroTitle.setText(best.optString("title", ""));
        StringBuilder line = new StringBuilder();
        line.append(target).append(" серия");
        String epTitle = best.optString("episode_title", "");
        if (target == episode && !epTitle.isEmpty())
            line.append(" · ").append(epTitle);
        long pos = best.optLong("position_ms", 0);
        if (target == episode && !finished && pos > 0)
            line.append(" · с ").append(
                    org.tvagent.PlayerActivity.formatTime(pos));
        heroLine.setText(line.toString());
        String poster = best.optString("poster", "");
        PosterLoader.get(ctx).load(heroPoster,
                poster.isEmpty() ? null : poster,
                best.optInt("page_id", 0),
                Theme.dp(ctx, 56), Theme.dp(ctx, 84));
        hero.setVisibility(VISIBLE);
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
                // The updates shelf loads async, after the local
                // shelves registered in refresh(); rebuild the shelf
                // order to the visual one (continue, updates, mine,
                // want) from the per-section fields (0.4.9: 0.4.8
                // assumed exactly one local shelf).
                fillShelf(updatesSection, "Обновления сегодня",
                        LocalStore.withoutBlacklisted(getContext(), result),
                        "Сегодня пока без обновлений.");
                shelves.clear();
                if (continueShelf != null) shelves.add(continueShelf);
                if (updatesShelf != null) shelves.add(updatesShelf);
                if (myShelf != null) shelves.add(myShelf);
                if (wantShelf != null) shelves.add(wantShelf);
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
        // The row lives in a HorizontalScrollView (0.4.4): focus moves
        // tile to tile through the whole list and the strip follows,
        // instead of the row ending at the screen's right edge.
        HorizontalScrollView strip = new HorizontalScrollView(ctx);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setFocusable(false);
        strip.setClipChildren(true);
        strip.setClipToPadding(true);
        wireShelf(shelf, section, strip);
        shelf.setTiles(items, Theme.POSTER_SHELF_W_DP, Theme.POSTER_SHELF_H_DP);
        if (shelf.getTileCount() == 0) { // every item lacked a title (§2.2)
            showShelfHint(section, emptyHint);
            return;
        }
        shelf.setColumns(Math.max(1, shelf.getTileCount()));
        strip.addView(shelf, new HorizontalScrollView.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        section.addView(strip, new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        shelves.add(shelf);
        if (section == updatesSection) updatesShelf = shelf;
        else if (section == continueSection) continueShelf = shelf;
        else if (section == mySection) myShelf = shelf;
        else if (section == wantSection) wantShelf = shelf;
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

    private void wireShelf(FocusGrid shelf, LinearLayout section,
                           HorizontalScrollView strip) {
        shelf.setOnTileClickListener((tile, data, index) -> openTile(data));
        shelf.setOnTileLongClickListener((tile, data, index) -> {
            if (data == null) return false;
            TileMenu.show(getContext(), data, new TileMenu.Listener() {
                @Override public void onOpen(JSONObject t) { openTile(t); }
                @Override public void onContinue(JSONObject t, JSONObject p) {
                    if (p != null && p.optInt("episode", 0) > 0)
                        host.openSerial(t.optString("url", ""), p.optInt("episode"),
                                p.optString("translation", ""));
                    else openTile(t);
                }
                @Override public void onChanged() { refresh(); }
            });
            return true;
        });
        shelf.setOnTileFocusListener((tile, data, index) -> {
            focusLine.show(data);
            scroller.post(() -> scroller.smoothScrollTo(0,
                    Math.max(0, section.getTop() - Theme.dp(getContext(), 8))));
            // Keep the focused tile fully inside the horizontal strip:
            // the tile's left is its offset inside the FocusGrid's
            // single row (the grid sits at the strip's content origin).
            strip.post(() -> {
                int pad = Theme.dp(getContext(), 16);
                int left = tile.getLeft();
                int right = left + tile.getWidth();
                int viewL = strip.getScrollX();
                int viewR = viewL + strip.getWidth();
                int target = viewL;
                if (left < viewL + pad) target = Math.max(0, left - pad);
                else if (right > viewR - pad)
                    target = Math.max(0, right - strip.getWidth() + pad);
                if (target != viewL) strip.smoothScrollTo(target, 0);
            });
        });
    }

    /** Deep links (0.4.7, Kimi wave 1 #3): a «Продолжить» tile (it
     *  carries its own episode+translation) and an «Обновления
     *  сегодня» tile (its feed title names the episode) open the
     *  card ON that episode; anything else opens the serial plainly. */
    private void openTile(JSONObject data) {
        String url = data == null ? "" : data.optString("url", "");
        if (url.isEmpty()) { host.toast("Нет ссылки на сериал"); return; }
        int episode = data.optInt("episode", 0);
        if (episode > 0) {
            String tr = data.optString("translation", "");
            host.openSerial(url, episode, tr.isEmpty() ? null : tr);
            return;
        }
        int fromTitle = MyUpdatesScreen.episodeFromTitle(data.optString("title", ""));
        if (fromTitle > 0) host.openSerial(url, fromTitle, null);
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
            if (hasFocus) {
                lastChip = index;
                // Keep the focused chip fully inside the strip (0.4.8).
                chipStrip.post(() -> chipStrip.requestChildRectangleOnScreen(
                        chip, new android.graphics.Rect(
                                0, 0, chip.getWidth(), chip.getHeight()), false));
            }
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
        if (updatesShelf != null && updatesShelf.restoreFocus()) return;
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
            boolean heroShown = hero.getVisibility() == VISIBLE;
            if (focused == hero) {
                if (key == KeyEvent.KEYCODE_DPAD_UP) return focusChip(lastChip);
                if (key == KeyEvent.KEYCODE_DPAD_DOWN
                        && !shelves.isEmpty() && shelves.get(0).restoreFocus())
                    return true;
                if (key == KeyEvent.KEYCODE_DPAD_DOWN) return true; // nowhere below
            }
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && chips.contains(focused)) {
                if (heroShown) {
                    hero.post(hero::requestFocus);
                    scroller.smoothScrollTo(0, 0);
                    return true;
                }
                if (!shelves.isEmpty() && shelves.get(0).restoreFocus())
                    return true;
            }
            FocusGrid grid = gridOf(focused);
            if (grid != null && (key == KeyEvent.KEYCODE_DPAD_UP
                    || key == KeyEvent.KEYCODE_DPAD_DOWN)) {
                int cols = Math.max(1, grid.getColumns());
                int index = grid.getFocusedIndex();
                int count = grid.getTileCount();
                int pos = shelves.indexOf(grid);
                if (key == KeyEvent.KEYCODE_DPAD_UP && index < cols) {
                    if (pos > 0 && shelves.get(pos - 1).restoreFocus()) return true;
                    if (heroShown) {
                        hero.post(hero::requestFocus);
                        scroller.smoothScrollTo(0, 0);
                        return true;
                    }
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
