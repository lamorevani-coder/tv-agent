package org.tvagent.modules.home;

import java.util.ArrayList;
import java.util.List;

/** Focus model independent of View IDs, animation and Android's geometric search.
 * Horizontal strips scroll one cell at a time. Vertical moves project the preferred
 * screen position onto the next row without losing it in a short last row. */
final class HomeGrid {
    static final int COLS = 5, WIDE = 3, VISIBLE_ROWS = 2;
    static final class Row {
        final int count, slots;
        int offset;
        Row(int count, int slots) {
            if (count < 1 || slots < 1) throw new IllegalArgumentException();
            this.count = count;
            this.slots = slots;
        }
    }

    private final List<Row> rows = new ArrayList<>();
    int row, col, first;
    private double anchor;

    void add(int count, int slots) { rows.add(new Row(count, slots)); }
    int start(int r) { return rows.get(r).offset; }
    int end(int r) { return Math.min(rows.get(r).count, start(r) + rows.get(r).slots); }

    void select(int r, int c) {
        Row line = rows.get(r);
        row = r;
        col = Math.max(0, Math.min(c, line.count - 1));
        line.offset = Math.max(col - line.slots + 1, Math.min(col, line.offset));
        first = Math.max(row - VISIBLE_ROWS + 1, Math.min(row, first));
        anchor = (col - line.offset + .5) / line.slots;
    }

    boolean horizontal(int delta) {
        int old = col;
        select(row, col + delta);
        return old != col;
    }

    boolean vertical(int delta) {
        int next = row + delta;
        if (next < 0 || next >= rows.size()) return false;
        Row line = rows.get(next);
        double keep = anchor;
        select(next, line.offset + (int)(keep * line.slots));
        anchor = keep;
        return true;
    }

    // Shared rounded boundaries spread residual pixels without losing the right gutter.
    static int edge(int span, int index, int slots) {
        return Math.round((float)span * index / slots);
    }
}
