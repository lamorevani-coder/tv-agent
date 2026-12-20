package org.tvagent.modules.home;

import android.content.SharedPreferences;

import org.json.JSONArray;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/** A draft is purely local until OK. Package identifiers survive locale and label changes. */
final class HomeOrder {
    static final String PINS = "local_pins", QUICK = "local_quick", APPS = "local_apps";
    final String section, pkg;
    final List<String> draft;
    private final int original;

    HomeOrder(String section, String pkg, Collection<String> current) {
        this.section = section;
        this.pkg = pkg;
        draft = new ArrayList<>(new LinkedHashSet<>(current));
        original = draft.indexOf(pkg);
        if (original < 0) throw new IllegalArgumentException("Missing package");
    }

    static String key(String section) {
        switch (section) {
            case "pins": return PINS;
            case "continue": return QUICK;
            case "apps": return APPS;
            default: return "order." + section;
        }
    }

    static List<String> sorted(Collection<String> installed, String stored) {
        LinkedHashSet<String> rest = new LinkedHashSet<>(installed);
        List<String> out = new ArrayList<>();
        if (stored != null) {
            try {
                JSONArray order = new JSONArray(stored);
                for (int i=0; i<order.length(); i++) {
                    String p = order.optString(i);
                    if (rest.remove(p)) out.add(p);
                }
            } catch (Exception ignored) { }
        }
        out.addAll(rest);
        return out;
    }

    int position() { return draft.indexOf(pkg); }

    boolean shift(int dx, int dy) {
        int i = position();
        int n = draft.size();
        boolean grid = "apps".equals(section);
        int width = grid ? HomeGrid.COLS : n;
        if (dy != 0 && (!grid || (dy < 0 && i < width) ||
                (dy > 0 && (i / width + 1) * width >= n))) return false;
        int target = Math.min(n-1, i + dx + dy*width);
        if (target < 0 || target == i || (dx != 0 && target / width != i / width)) return false;
        draft.add(target, draft.remove(i));
        return true;
    }

    void commit(SharedPreferences prefs) {
        if (position() != original) prefs.edit().putString(key(section), new JSONArray(draft).toString()).apply();
    }
}
