package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/** «Топ» (0.4.7, Kimi proposal wave 2): the site's own top lists
 *  /?mode=top for a day, a week and a month, in the site's order,
 *  rendered with the same tiles/grid/card as the catalog. The
 *  periods are plain GETs on the site (period=1|7|31, day is the
 *  default); the service parses the same .pgs-search-wrap blocks as
 *  search.
 *
 *  Honest note: the «1080 / HD / CC» marks on the site's top page
 *  are FILTER toggles, not per-card badges — no badges are drawn.
 *  The toggles themselves are wired since 0.4.9 as the quality row:
 *  the top page's HTML carries no per-item quality data, so the
 *  service intersects the top list with the catalog filter's id
 *  set for the chosen flag (its own site data, nothing invented). */
public class TopScreen extends LinearLayout {

    private static final int COLUMNS = 7;
    private static final String[] PERIOD_KEYS = {"day", "week", "month"};
    private static final String[] PERIOD_LABELS = {"День", "Неделя", "Месяц"};
    /** Quality cuts (0.4.9): the site top page's own fhdTop/hdTop/
     *  subTop checkboxes; null = the full list. */
    private static final String[] QUALITY_KEYS = {null, "fhd", "hd", "subs"};
    private static final String[] QUALITY_LABELS = {"Всё", "FullHD", "HD", "Субтитры"};

    private final ScreenHost host;
    private final TextView status;
    private final List<TextView> periodChips = new ArrayList<>();
    private final List<TextView> qualityChips = new ArrayList<>();
    private final FocusGrid grid;
    private final FocusLine focusLine;
    private int periodIndex = 0;
    private int qualityIndex = 0;
    private int generation = 0;

    public TopScreen(Context ctx, ScreenHost host) {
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

        LinearLayout headRow = new LinearLayout(ctx);
        headRow.setOrientation(HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = new TextView(ctx);
        heading.setText("Топ сериалов");
        Theme.applyScreenTitle(heading);
        heading.setFocusable(false);
        headRow.addView(heading, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        for (int i = 0; i < PERIOD_LABELS.length; i++) {
            final int index = i;
            TextView chip = new TextView(ctx);
            chip.setText(PERIOD_LABELS[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setFocusable(true);
            chip.setFocusableInTouchMode(false);
            chip.setClickable(true);
            chip.setOnClickListener(v -> selectPeriod(index));
            chip.setOnFocusChangeListener((v, hasFocus) -> styleChip(chip, index, hasFocus));
            chip.setTag(index);
            periodChips.add(chip);
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 36));
            if (i > 0) lp.leftMargin = Theme.dp(ctx, 10);
            headRow.addView(chip, lp);
        }
        addView(headRow);
        refreshChips();

        // Quality row (0.4.9): same chip language as the periods.
        LinearLayout qualityRow = new LinearLayout(ctx);
        qualityRow.setOrientation(HORIZONTAL);
        qualityRow.setGravity(Gravity.CENTER_VERTICAL);
        LayoutParams qualityRowLp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        qualityRowLp.topMargin = Theme.dp(ctx, 10);
        for (int i = 0; i < QUALITY_LABELS.length; i++) {
            final int index = i;
            TextView chip = new TextView(ctx);
            chip.setText(QUALITY_LABELS[i]);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setFocusable(true);
            chip.setFocusableInTouchMode(false);
            chip.setClickable(true);
            chip.setOnClickListener(v -> selectQuality(index));
            chip.setOnFocusChangeListener((v, hasFocus) -> styleQualityChip(chip, index, hasFocus));
            chip.setTag(index);
            qualityChips.add(chip);
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 36));
            if (i > 0) lp.leftMargin = Theme.dp(ctx, 10);
            qualityRow.addView(chip, lp);
        }
        addView(qualityRow, qualityRowLp);
        refreshQualityChips();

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
        return new TopScreen(host.ctx(), host);
    }

    /** Entry focus: first tile, else the period chips. */
    public boolean focusEntry() {
        if (grid.getTileCount() > 0) return grid.restoreFocus();
        if (!periodChips.isEmpty()) {
            periodChips.get(periodIndex).post(periodChips.get(periodIndex)::requestFocus);
            return true;
        }
        return false;
    }

    private void selectPeriod(int index) {
        if (index == periodIndex && grid.getTileCount() > 0) return;
        periodIndex = index;
        refreshChips();
        load();
    }

    private void selectQuality(int index) {
        if (index == qualityIndex && grid.getTileCount() > 0) return;
        qualityIndex = index;
        refreshQualityChips();
        load();
    }

    private void refreshQualityChips() {
        for (TextView chip : qualityChips) {
            Object tag = chip.getTag();
            styleQualityChip(chip, tag instanceof Integer ? (Integer) tag : -1, chip.hasFocus());
        }
    }

    private void styleQualityChip(TextView chip, int index, boolean focused) {
        Context ctx = getContext();
        boolean active = index == qualityIndex;
        Theme.applyChipText(chip, active);
        chip.setBackground(focused && !active
                ? Theme.focusBackground(ctx, Theme.SURFACE_RAISED)
                : Theme.chipBackground(ctx, active));
        if (focused && !active) chip.setTextColor(Theme.TEXT);
        chip.setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 6),
                Theme.dp(ctx, 16), Theme.dp(ctx, 6));
    }

    private void refreshChips() {
        for (TextView chip : periodChips) {
            Object tag = chip.getTag();
            styleChip(chip, tag instanceof Integer ? (Integer) tag : -1, chip.hasFocus());
        }
    }

    /** Selected chip is amber; a focused unselected chip gets the
     *  amber frame (same language as the card's translation chips). */
    private void styleChip(TextView chip, int index, boolean focused) {
        Context ctx = getContext();
        boolean active = index == periodIndex;
        Theme.applyChipText(chip, active);
        chip.setBackground(focused && !active
                ? Theme.focusBackground(ctx, Theme.SURFACE_RAISED)
                : Theme.chipBackground(ctx, active));
        if (focused && !active) chip.setTextColor(Theme.TEXT);
        chip.setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 6),
                Theme.dp(ctx, 16), Theme.dp(ctx, 6));
    }

    private void load() {
        status.setText("Загрузка топа…");
        status.setVisibility(VISIBLE);
        grid.setVisibility(GONE);
        final int gen = ++generation;
        final String period = PERIOD_KEYS[periodIndex];
        final String quality = QUALITY_KEYS[qualityIndex];
        host.io().execute(() -> {
            JSONArray items = null;
            try {
                items = SeasonvarClient.top(getContext(), period, quality)
                        .optJSONArray("items");
            } catch (Exception e) {
                items = null;
            }
            final JSONArray result = items;
            host.post(() -> {
                if (gen != generation) return;
                if (result == null) {
                    grid.clearTiles();
                    status.setText("Топ не загрузился. Проверьте соединение и попробуйте ещё раз.");
                    status.setVisibility(VISIBLE);
                    // The status is the only thing on screen: keep
                    // it focusable so the remote is never dead here
                    // (0.5.0, Qwen wave 2 #13's reachable part).
                    status.setFocusable(true);
                    status.post(status::requestFocus);
                    return;
                }
                status.setFocusable(false);
                JSONArray visible = LocalStore.withoutBlacklisted(getContext(), result);
                grid.setTiles(visible,
                        Theme.POSTER_GRID_W_DP, Theme.POSTER_GRID_H_DP);
                if (grid.getTileCount() == 0) {
                    status.setText("Сайт не отдал топ за этот период.");
                    status.setVisibility(VISIBLE);
                    grid.setVisibility(GONE);
                } else {
                    status.setVisibility(GONE);
                    grid.setVisibility(VISIBLE);
                    grid.focusFirst();
                    enrichTiles(visible);
                }
            });
        });
    }

    /** Cardmeta enrichment, the catalog's own mechanism (0.5.0,
     *  Vol's live photos of 0.4.9): the top feed's tiles used to
     *  carry only whatever the service's meta cache happened to
     *  hold at that moment — one load showed year/country/ratings,
     *  the next load of the same list showed bare titles. The
     *  catalog asks cardmeta for every page and merges what the
     *  service has ready; the top now does exactly the same, so
     *  its tiles converge to the catalog's form (full two-line
     *  title, original title, meta line, rating chips) instead of
     *  depending on cache warmth. */
    private void enrichTiles(JSONArray items) {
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

    /** Chip rows sit ABOVE the grid, and FocusGrid consumes DPAD_UP
     *  at its first row by design (§1.4) — without this routing the
     *  period and quality chips were unreachable from the grid
     *  (0.5.0, Qwen audit #8). Up from the first row lands on the
     *  quality row, up again on the period row; down walks back. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            int key = event.getKeyCode();
            View focused = findFocus();
            boolean inGrid = focused instanceof TileView;
            boolean onQuality = qualityChips.contains(focused);
            boolean onPeriod = periodChips.contains(focused);
            if (key == KeyEvent.KEYCODE_DPAD_UP) {
                if (inGrid && grid.getFocusedIndex() < COLUMNS
                        && !qualityChips.isEmpty()) {
                    TextView chip = qualityChips.get(qualityIndex);
                    chip.post(chip::requestFocus);
                    return true;
                }
                if (onQuality && !periodChips.isEmpty()) {
                    TextView chip = periodChips.get(periodIndex);
                    chip.post(chip::requestFocus);
                    return true;
                }
            } else if (key == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (onPeriod && !qualityChips.isEmpty()) {
                    TextView chip = qualityChips.get(qualityIndex);
                    chip.post(chip::requestFocus);
                    return true;
                }
                if (onQuality && grid.restoreFocus()) return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    private void openTile(JSONObject data) {
        String url = data == null ? "" : data.optString("url", "");
        if (url.isEmpty()) host.toast("Нет ссылки на сериал");
        else host.openSerial(url);
    }
}
