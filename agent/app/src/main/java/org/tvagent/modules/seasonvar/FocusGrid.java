package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.View;
import android.widget.GridLayout;
import android.widget.ScrollView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Grid (and, with columns == item count, shelf row) of TileViews with
 *  deterministic DPAD focus (DESIGN-NEW.md §1.4, §3.2, §5.2).
 *
 *  Focus never wraps: at an edge DPAD does nothing, except DPAD_LEFT in
 *  the first column, which offers the exit to OnExitLeftListener (the
 *  catalog moves focus to the filter panel there). Movement inside the
 *  grid is computed here, not left to Android focus search, so focus
 *  can never escape sideways into an unrelated widget.
 *
 *  The grid remembers the focused index for the life of the screen:
 *  restoreFocus() after returning from details lands on the same tile
 *  and scrolls it back into view. When focus reaches the last row,
 *  OnNearBottomListener fires once per tile count — the host appends
 *  the next page with appendTiles(), which re-arms the signal. */
public class FocusGrid extends ScrollView {

    public interface OnTileClickListener {
        void onTileClick(TileView tile, JSONObject data, int index);
    }

    public interface OnTileLongClickListener {
        /** @return true if consumed (e.g. TileMenu was shown). */
        boolean onTileLongClick(TileView tile, JSONObject data, int index);
    }

    public interface OnExitLeftListener {
        /** DPAD_LEFT pressed in the first column.
         *  @return true if the host took the focus (e.g. filter panel). */
        boolean onExitLeft(TileView tile, int index);
    }

    public interface OnNearBottomListener {
        /** Focus entered the last row; host may appendTiles() the next page. */
        void onNearBottom();
    }

    public interface OnTileFocusListener {
        void onTileFocus(TileView tile, JSONObject data, int index);
    }

    public static final int DEFAULT_COLUMNS = 6;

    private final GridLayout grid;
    private final List<TileView> tiles = new ArrayList<>();
    private int columns;
    private int maxColumns;
    private int tileWdp = TileView.DEFAULT_POSTER_W_DP;
    private int tileHdp = TileView.DEFAULT_POSTER_H_DP;
    private int gapXdp = 12;
    private int gapYdp = 16;

    private int focusedIndex = -1;   // the remembered position (§1.4)
    private int nearBottomFiredForCount = -1;

    private OnTileClickListener clickListener;
    private OnTileLongClickListener longClickListener;
    private OnExitLeftListener exitLeftListener;
    private OnNearBottomListener nearBottomListener;
    private OnTileFocusListener focusListener;
    private Runnable onHidden;

    public FocusGrid(Context ctx) {
        this(ctx, DEFAULT_COLUMNS);
    }

    public FocusGrid(Context ctx, AttributeSet attrs) {
        this(ctx, DEFAULT_COLUMNS);
    }

    public FocusGrid(Context ctx, int columns) {
        super(ctx);
        this.columns = maxColumns = Math.max(1, columns);
        setFillViewport(true);
        setSmoothScrollingEnabled(false);
        setVerticalScrollBarEnabled(false);
        // The viewport clips its content (0.4.4): in 0.4.3 clipping was
        // off here, so scrolled tiles painted outside the grid's own
        // bounds -- over the shell header above and the hint line
        // below on the live TV. The x1.06 focus scale still overflows
        // NEIGHBOURS inside the viewport: the inner GridLayout keeps
        // clipChildren=false below.
        setClipChildren(true);
        setClipToPadding(true);
        setDescendantFocusability(FOCUS_AFTER_DESCENDANTS);
        setFocusable(false);

        grid = new GridLayout(ctx);
        grid.setColumnCount(this.columns);
        grid.setClipChildren(false);
        grid.setClipToPadding(false);
        // Room for the focus scale of the edge tiles.
        grid.setPadding(Theme.dp(ctx, 8), Theme.dp(ctx, 8),
                Theme.dp(ctx, 8), Theme.dp(ctx, 8));
        addView(grid, new LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT));
    }

    // ------------------------------------------------------------------ config
    public int getColumns() { return columns; }

    /** Relayout with a new column count; tile data and focus memory stay. */
    public void setColumns(int value) {
        maxColumns = Math.max(1, value);
        layoutColumns(maxColumns);
    }

    @Override protected void onMeasure(int widthSpec, int heightSpec) {
        // An unbounded grid is a single horizontal shelf. Bounded grids must fit
        // inside their own pane, including the focus margins and every gap.
        int next = maxColumns;
        if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED) {
            int gap = Theme.dp(getContext(), gapXdp);
            int room = MeasureSpec.getSize(widthSpec) - grid.getPaddingLeft() - grid.getPaddingRight();
            next = Math.min(next, Math.max(1, (room + gap) / (Theme.dp(getContext(), tileWdp) + gap)));
        }
        layoutColumns(next);
        super.onMeasure(widthSpec, heightSpec);
    }

    private void layoutColumns(int next) {
        if (next == columns) return;
        // GridLayout checks existing column spans on every count change.
        grid.setColumnCount(GridLayout.UNDEFINED);
        columns = next;
        for (int i = 0; i < tiles.size(); i++) tiles.get(i).setLayoutParams(cellParams(i));
        grid.setColumnCount(columns);
    }

    public void setGapsDp(int gapX, int gapY) {
        gapXdp = Math.max(0, gapX);
        gapYdp = Math.max(0, gapY);
        for (int i = 0; i < tiles.size(); i++)
            tiles.get(i).setLayoutParams(cellParams(i));
        grid.requestLayout();
    }

    // ------------------------------------------------------------------- tiles
    /** Replace all tiles. tileW/tileH are the poster size in dp, passed to
     *  every TileView and remembered for appendTiles(). Focus memory is
     *  reset: new content starts at the first tile (§1.4). */
    public void setTiles(JSONArray data, int tileW, int tileH) {
        if (tileW > 0) tileWdp = tileW;
        if (tileH > 0) tileHdp = tileH;
        tiles.clear();
        grid.removeAllViews();
        focusedIndex = -1;
        nearBottomFiredForCount = -1;
        appendTiles(data);
        scrollTo(0, 0);
    }

    /** Append a page (endless feed, §3.2). Focus and scroll are untouched;
     *  the onNearBottom signal re-arms because the last row moved down. */
    public void appendTiles(JSONArray data) {
        if (data == null) return;
        Context ctx = getContext();
        for (int i = 0; i < data.length(); i++) {
            JSONObject item = data.optJSONObject(i);
            if (item == null) continue;
            // A tile without a title is not drawn at all (§2.2).
            // SeasonvarClient.str, not optString (0.4.9): a JSON null
            // title became the literal string "null" and the tile was
            // drawn (and counted) instead of skipped.
            if (SeasonvarClient.str(item, "title").isEmpty()) continue;
            TileView tile = new TileView(ctx, tileWdp, tileHdp);
            tile.bind(item);
            wireTile(tile);
            grid.addView(tile, cellParams(tiles.size()));
            tiles.add(tile);
        }
        if (focusedIndex >= tiles.size()) focusedIndex = tiles.size() - 1;
    }

    public void clearTiles() {
        tiles.clear();
        grid.removeAllViews();
        focusedIndex = -1;
        nearBottomFiredForCount = -1;
        scrollTo(0, 0);
    }

    public int getTileCount() { return tiles.size(); }

    public TileView getTileAt(int index) {
        return index >= 0 && index < tiles.size() ? tiles.get(index) : null;
    }

    /** Enrich one already-built tile in place (cardmeta), no grid rebuild. */
    public boolean enrichTile(int pageId, JSONObject meta) {
        if (pageId <= 0 || meta == null) return false;
        for (TileView t : tiles) {
            if (t.getPageId() == pageId) {
                t.enrich(meta);
                if (t.hasFocus() && focusListener != null)
                    focusListener.onTileFocus(t, t.getTile(), tiles.indexOf(t));
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------- focus
    /** The tile that holds focus now, or null when focus is elsewhere. */
    public TileView getFocusedTile() {
        View f = findFocus();
        return f instanceof TileView ? (TileView) f : null;
    }

    /** Remembered focus position (-1 = none yet), survives leaving the grid. */
    public int getFocusedIndex() { return focusedIndex; }

    public void setFocusedIndex(int index) {
        focusedIndex = tiles.isEmpty() ? -1
                : Math.max(0, Math.min(index, tiles.size() - 1));
    }

    /** Screens showing remote lists use this for menu changes and card returns.
     *  Do not repeat a search or throw away the pages already loaded. */
    void onHidden(Runnable onHidden) {
        this.onHidden = onHidden;
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (onHidden != null) refreshLocal();
    }

    void refreshLocal() {
        if (tiles.isEmpty()) return;
        JSONArray items = new JSONArray();
        for (TileView tile : tiles) items.put(tile.getTile());
        JSONArray remaining = LocalStore.withoutBlacklisted(getContext(), items);
        if (remaining.length() == items.length()) {
            TileView current = getFocusedTile();
            if (current != null && focusListener != null)
                focusListener.onTileFocus(current, current.getTile(), focusedIndex);
            return;
        }
        int keep = focusedIndex;
        setTiles(remaining, tileWdp, tileHdp);
        setFocusedIndex(keep);
        if (onHidden != null) onHidden.run();
        restoreFocus();
    }

    /** Return to the remembered cell, or to the first one for a new list. */
    public boolean restoreFocus() {
        if (tiles.isEmpty()) return false;
        int target = focusedIndex >= 0 ? Math.min(focusedIndex, tiles.size() - 1) : 0;
        return focusTile(target);
    }

    /** Deterministic entry point: focus the first tile. */
    public boolean focusFirst() {
        return !tiles.isEmpty() && focusTile(0);
    }

    public boolean focusTile(int index) {
        if (index < 0 || index >= tiles.size()) return false;
        final TileView tile = tiles.get(index);
        // Post: right after setTiles the grid may not be laid out yet.
        if (tile.isLaidOut() && tile.isShown()) return tile.requestFocus();
        tile.post(() -> {
            if (tile.isShown() && tiles.contains(tile)) tile.requestFocus();
        });
        return true;
    }

    // --------------------------------------------------------------- listeners
    public void setOnTileClickListener(OnTileClickListener l) { clickListener = l; }

    public void setOnTileClick(OnTileClickListener l) { setOnTileClickListener(l); }

    public void setOnTileLongClickListener(OnTileLongClickListener l) { longClickListener = l; }

    public void setOnTileLongClick(OnTileLongClickListener l) { setOnTileLongClickListener(l); }

    public void setOnExitLeftListener(OnExitLeftListener l) { exitLeftListener = l; }

    public void setOnExitLeft(OnExitLeftListener l) { setOnExitLeftListener(l); }

    public void setOnNearBottomListener(OnNearBottomListener l) { nearBottomListener = l; }

    public void setOnNearBottom(OnNearBottomListener l) { setOnNearBottomListener(l); }

    public void setOnTileFocusListener(OnTileFocusListener l) { focusListener = l; }

    // -------------------------------------------------------------------- keys
    /** All DPAD movement is resolved here against index/columns, before
     *  Android's focus search can wander off. Edge presses are consumed
     *  and do nothing — no wrap, no jump (§1.4). */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && handleDpad(event.getKeyCode()))
            return true;
        return super.dispatchKeyEvent(event);
    }

    private boolean handleDpad(int keyCode) {
        TileView current = getFocusedTile();
        if (current == null) return false;
        int index = tiles.indexOf(current);
        if (index < 0) return false;
        int col = index % columns;
        int lastRowStart = tiles.size() - 1 - ((tiles.size() - 1) % columns);

        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (col == 0) {
                    if (exitLeftListener != null)
                        exitLeftListener.onExitLeft(current, index);
                    return true; // consumed either way: taken, or stay put
                }
                return focusTile(index - 1);
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (col == columns - 1 || index == tiles.size() - 1) return true;
                return focusTile(index + 1);
            case KeyEvent.KEYCODE_DPAD_UP:
                if (index < columns) return true;
                return focusTile(index - columns);
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (index >= lastRowStart) {
                    fireNearBottom();
                    return true;
                }
                // Partial last row: land on the last tile, never past it.
                return focusTile(Math.min(index + columns, tiles.size() - 1));
            default:
                return false;
        }
    }

    // ----------------------------------------------------------------- internals
    private void wireTile(final TileView tile) {
        tile.setOnClickListener(v -> {
            int index = tiles.indexOf(tile);
            if (clickListener != null && index >= 0)
                clickListener.onTileClick(tile, tile.getTile(), index);
        });
        tile.setOnLongClickListener(v -> {
            int index = tiles.indexOf(tile);
            return longClickListener != null && index >= 0
                    && longClickListener.onTileLongClick(tile, tile.getTile(), index);
        });
        tile.setOnFocusChangeListener((v, hasFocus) -> {
            if (!hasFocus) return;
            int index = tiles.indexOf(tile);
            if (index < 0) return;
            focusedIndex = index;
            scrollToTile(tile);
            if (isInLastRow(index)) fireNearBottom();
            if (focusListener != null)
                focusListener.onTileFocus(tile, tile.getTile(), index);
        });
    }

    private boolean isInLastRow(int index) {
        if (tiles.isEmpty()) return false;
        int lastRowStart = tiles.size() - 1 - ((tiles.size() - 1) % columns);
        return index >= lastRowStart;
    }

    private void fireNearBottom() {
        if (nearBottomListener == null) return;
        if (nearBottomFiredForCount == tiles.size()) return; // once per page
        nearBottomFiredForCount = tiles.size();
        nearBottomListener.onNearBottom();
    }

    /** Re-arm the near-bottom signal after a FAILED page load (0.4.7).
     *  Before this, the signal fired once per tile count and the flag
     *  was set before the listener ran: one network error on page N
     *  left the rest of the catalog unreachable until the filters
     *  changed (Kimi audit, found independently twice). Re-arming
     *  cannot loop on its own — the signal refires only on the next
     *  focus move inside the last row or DPAD_DOWN at the last row,
     *  i.e. on a fresh viewer gesture. */
    public void rearmNearBottom() {
        nearBottomFiredForCount = -1;
    }

    private void scrollToTile(TileView tile) {
        int pad = Theme.dp(getContext(), 6);
        if (getHeight() <= 0 || tile.getHeight() == 0) return;
        int top = tile.getTop() - pad;
        int bottom = tile.getBottom() + pad;
        if (top < getScrollY()) scrollTo(0, top);
        else if (bottom > getScrollY() + getHeight()) scrollTo(0, bottom - getHeight());
    }

    private GridLayout.LayoutParams cellParams(int index) {
        Context ctx = getContext();
        GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                GridLayout.spec(index / columns),
                GridLayout.spec(index % columns));
        lp.width = Theme.dp(ctx, tileWdp);
        lp.height = LayoutParams.WRAP_CONTENT;
        // Gaps between tiles only; GridLayout aligns tiles by the poster's
        // top edge because every cell starts at the same row top (§3.0).
        lp.leftMargin = index % columns == 0 ? 0 : Theme.dp(ctx, gapXdp);
        lp.topMargin = index < columns ? 0 : Theme.dp(ctx, gapYdp);
        return lp;
    }
}
