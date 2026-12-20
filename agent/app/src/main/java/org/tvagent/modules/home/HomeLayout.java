package org.tvagent.modules.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Only display data and installed package names cross the Home boundary. */
final class HomeLayout {
    static final int LIMIT = 32;
    final String title, hint;
    final Set<String> pins = new LinkedHashSet<>();
    final Map<String,String> shortcuts = new LinkedHashMap<>();

    private static String label(Object value, int max) {
        if (!(value instanceof String)) return "";
        String s = ((String)value).replaceAll("[\\p{Cc}\\p{Cf}]+", " ").trim();
        return s.codePointCount(0, s.length()) <= max ? s : s.substring(0, s.offsetByCodePoints(0, max));
    }

    private static String pkg(Object value) {
        return value instanceof String && ((String)value).matches("[a-zA-Z0-9_][a-zA-Z0-9_.]{0,254}")
                ? (String)value : "";
    }

    static int validate(JSONObject data) throws Exception {
        int bytes = data.toString().getBytes(StandardCharsets.UTF_8).length;
        if (bytes > 32768) throw new Exception("module_error: layout_too_large");
        for (String key : new String[]{"pins","continue"}) {
            if (!data.has(key)) continue;
            JSONArray list = data.optJSONArray(key);
            if (list == null || list.length() > LIMIT)
                throw new Exception("module_error: invalid_" + key);
            for (int i = 0; i < list.length(); i++) {
                Object p = list.opt(i);
                if ("continue".equals(key)) {
                    JSONObject item = list.optJSONObject(i);
                    p = item == null ? null : item.opt("package");
                }
                if (pkg(p).isEmpty()) throw new Exception("module_error: invalid_package");
            }
        }
        return bytes;
    }

    HomeLayout(String json, String localPins) {
        this(json,localPins,null);
    }

    HomeLayout(String json, String localPins, String localQuick) {
        JSONObject data;
        try { data = new JSONObject(json); } catch (Exception e) { data = new JSONObject(); }
        String name = label(data.opt("title"), 42);
        title = name.isEmpty() ? "EnterCord Home" : name;
        hint = label(data.opt("hint"), 100);
        JSONArray p = data.optJSONArray("pins");
        if (localPins != null) {
            try { p = new JSONArray(localPins); } catch (Exception ignored) { }
        }
        for (int i = 0; p != null && i < Math.min(p.length(), LIMIT); i++) {
            String id = pkg(p.opt(i));
            if (!id.isEmpty()) pins.add(id);
        }
        JSONArray list = data.optJSONArray("continue");
        for (int i = 0; list != null && i < Math.min(list.length(), LIMIT); i++) {
            JSONObject item = list.optJSONObject(i);
            if (item == null) continue;
            String id = pkg(item.opt("package"));
            if (!id.isEmpty()) shortcuts.putIfAbsent(id, label(item.opt("title"), 90));
        }
        if (localQuick != null) {
            try {
                JSONArray selected = new JSONArray(localQuick);
                Map<String,String> next = new LinkedHashMap<>();
                for (int i=0; i<Math.min(selected.length(),LIMIT); i++) {
                    String id = pkg(selected.opt(i));
                    if (!id.isEmpty()) next.put(id, shortcuts.getOrDefault(id, ""));
                }
                shortcuts.clear();
                shortcuts.putAll(next);
            } catch (Exception ignored) { }
        }
    }

    static String normalized(String s) {
        return s.toLowerCase(Locale.ROOT).replace('ё','е').trim();
    }

    static final class Entry {
        final String pkg, name, search;
        Entry(String id, String text) {
            pkg = id;
            String safe = label(text, 120);
            name = safe.isEmpty() ? id : safe;
            search = normalized(name);
        }
    }

    static final class Shelf {
        final String id, title;
        final int slots;
        final List<Entry> items = new ArrayList<>();
        Shelf(String id, String title, int slots) {
            this.id = id;
            this.title = title;
            this.slots = slots;
        }
    }

    List<Shelf> shelves(Map<String,Entry> apps, String query) {
        return shelves(apps, query, null, java.util.Collections.emptyList(),false);
    }

    List<Shelf> shelves(Map<String,Entry> apps, String query, JSONArray labels,
                        List<JSONObject> modules, boolean drawer) {
        List<Shelf> result = new ArrayList<>();
        String filter = normalized(query);
        if (filter.isEmpty() && !drawer) {
            Shelf favorites = new Shelf("pins", labels == null ? "Избранное" : labels.optString(0), HomeGrid.COLS);
            for (String id : pins) if (apps.containsKey(id)) favorites.items.add(apps.get(id));
            if (!favorites.items.isEmpty()) result.add(favorites);
            // The v1 contract only launches the app. No claim to resume a specific film.
            Shelf quick = new Shelf("continue", labels == null ? "Быстрый доступ" : labels.optString(1), HomeGrid.WIDE);
            for (String id : shortcuts.keySet()) {
                Entry e = apps.get(id);
                if (e != null) quick.items.add(new Entry(id,
                        shortcuts.get(id).isEmpty() ? e.name : shortcuts.get(id)));
            }
            if (!quick.items.isEmpty()) result.add(quick);
            for (JSONObject module : modules) {
                Shelf row = new Shelf(module.optString("id"), module.optString("name"), HomeGrid.COLS);
                JSONArray packages = module.optJSONArray("packages");
                Set<String> seen = new LinkedHashSet<>();
                for (int i = 0; packages != null && i < packages.length(); i++) {
                    String id = packages.optString(i);
                    if (apps.containsKey(id) && seen.add(id)) row.items.add(apps.get(id));
                }
                if (!row.items.isEmpty()) result.add(row);
            }
            return result;
        }
        String all = labels == null ? "Все приложения" : labels.optString(2);
        Shelf grid = null;
        for (Entry app : apps.values()) {
            if (!app.search.contains(filter)) continue;
            if (grid == null || grid.items.size() == HomeGrid.COLS) {
                grid = new Shelf("apps", filter.isEmpty() ? all : "Результаты", HomeGrid.COLS);
                result.add(grid);
            }
            grid.items.add(app);
        }
        return result;
    }
}
