package org.tvagent.modules;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.Prefs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** One authenticated catalog feed, independent local choices. Only the local
 * module UI can install a revision. The relay cannot supply classes or actions. */
public final class ModuleCatalog {
    private ModuleCatalog() { }
    private static final int LIMIT = 24;
    private static SharedPreferences store(Context c) {
        return c.getSharedPreferences("module_catalog_v1", Context.MODE_PRIVATE);
    }

    private static String scope(Context ctx) {
        Prefs p = Prefs.load(ctx);
        return p.relayUrl + "\n" + p.deviceId;
    }

    public static String hash(Context ctx) {
        SharedPreferences p = store(ctx);
        return scope(ctx).equals(p.getString("scope", "")) ? p.getString("hash", "") : "";
    }

    /** Highest signed catalog_version accepted for this scope (0 = none).
     *  Anti-rollback anchor for CatalogSignature; scope-bound like the hash. */
    static int acceptedVersion(Context ctx) {
        SharedPreferences p = store(ctx);
        return scope(ctx).equals(p.getString("scope", "")) ? p.getInt("catalog_version", 0) : 0;
    }

    private static String digest(byte[] raw) throws Exception {
        StringBuilder out = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(raw))
            out.append(Integer.toHexString((b & 255) | 256).substring(1));
        return out.toString();
    }

    private static void require(boolean valid) {
        if (!valid) throw new IllegalArgumentException("Invalid module data");
    }

    private static String label(Object value, int limit) {
        require(value instanceof String);
        String s = (String)value;
        require(!s.trim().isEmpty() && s.length() <= limit && !s.matches("(?s).*[\\p{Cc}\\p{Cf}].*"));
        return s;
    }

    static final class Entry {
        final String id, name, description;
        final int revision;
        final JSONObject data;
        Entry(JSONObject obj) throws Exception {
            data = obj;
            id = label(obj.get("id"), 40);
            name = label(obj.get("name"), 44);
            description = label(obj.get("description"), 250);
            require(obj.get("revision") instanceof Integer);
            revision = obj.getInt("revision");
            require(revision > 0);
            String engine = obj.getString("engine");
            if (engine.equals("shelf")) {
                require(id.matches("shelf\\.[a-z][a-z0-9_]{0,31}") && obj.length() == 6);
                JSONArray items = obj.getJSONArray("packages");
                require(items.length() > 0 && items.length() <= 32);
                for (int i = 0; i < items.length(); i++) {
                    require(label(items.get(i), 255).matches("[a-zA-Z0-9_]+(\\.[a-zA-Z0-9_]+)+"));
                }
            } else if (engine.equals("home")) {
                require(id.equals("home") && obj.length() == 6);
                JSONArray items = obj.getJSONArray("labels");
                require(items.length() == 3);
                for (int i = 0; i < 3; i++) label(items.get(i), 32);
            } else if (engine.equals("seasonvar")) {
                require(id.equals("seasonvar") && obj.length() == 6);
                JSONArray items = obj.getJSONArray("labels");
                require(items.length() == 3);
                for (int i = 0; i < 3; i++) label(items.get(i), 32);
            } else {
                require(engine.equals("media") && id.equals("media") && obj.length() == 6);
                require(obj.get("controls") instanceof Boolean);
            }
        }
        boolean shelf() { return id.startsWith("shelf."); }
    }

    private static Map<String, Entry> parse(String json) throws Exception {
        Map<String, Entry> out = new LinkedHashMap<>();
        JSONArray entries = new JSONArray(json);
        require(entries.length() <= LIMIT);
        for (int i = 0; i < entries.length(); i++) {
            Entry item = new Entry(entries.getJSONObject(i));
            require(out.put(item.id, item) == null);
        }
        return out;
    }

    /** Called only for a WSS hello_ok/pong. Checksum covers the original UTF-8 bytes.
     * Reject a bad batch atomically. Never modify installed revisions on receipt.
     *
     * Signature gate (0.3.4): a packet carrying any of catalog_version /
     * key_id / sigs must carry all three and pass CatalogSignature with the
     * embedded public key — the relay is a distributor, not the root of
     * trust. Once a signed catalog was accepted for this scope, unsigned
     * packets are rejected for that scope (no silent downgrade). Packets
     * without signature fields keep the legacy v1 behaviour, so an old
     * relay still works until the first signed catalog lands. */
    public static synchronized boolean receive(Context ctx, JSONObject packet) {
        if (packet == null || !Prefs.load(ctx).relayUrl.startsWith("wss://")) return false;
        try {
            require(Integer.valueOf(1).equals(packet.get("v")));
            String body = packet.getString("body");
            require(body.length() <= 32768);
            byte[] raw = body.getBytes(StandardCharsets.UTF_8);
            require(raw.length <= 32768);
            String sum = digest(raw);
            require(sum.equals(packet.getString("sha256")));
            boolean signed = packet.has("catalog_version") || packet.has("key_id")
                    || packet.has("sigs");
            int version = 0;
            if (signed) {
                require(packet.has("catalog_version") && packet.has("key_id")
                        && packet.has("sigs"));
                version = packet.getInt("catalog_version");
                JSONArray sigArray = packet.getJSONArray("sigs");
                List<String> sigs = new ArrayList<>();
                for (int i = 0; i < sigArray.length(); i++) sigs.add(sigArray.getString(i));
                CatalogSignature.Result gate = CatalogSignature.check(body, sum, version,
                        packet.getString("key_id"), sigs, acceptedVersion(ctx), hash(ctx));
                if (gate == CatalogSignature.Result.REJECT) return false;
                if (gate == CatalogSignature.Result.NOOP) return true;
            } else {
                require(acceptedVersion(ctx) <= 0);
                if (sum.equals(hash(ctx))) return true;
            }
            Map<String, Entry> next = parse(body);
            Map<String, Entry> old = offers(ctx);
            for (Entry e : next.values()) {
                for (Entry prev : Arrays.asList(old.get(e.id), installed(ctx, e.id))) {
                    if (prev != null) require(e.revision > prev.revision ||
                            (e.revision == prev.revision && sameJson(e.data, prev.data)));
                }
            }
            store(ctx).edit().putString("scope", scope(ctx)).putString("hash", sum)
                    .putString("offers", body).putInt("catalog_version", version).apply();
            return true;
        } catch (Exception invalid) { return false; }
    }

    static Map<String, Entry> offers(Context ctx) {
        try {
            if (!hash(ctx).isEmpty()) return parse(store(ctx).getString("offers", "[]"));
        } catch (Exception ignored) { }
        return new LinkedHashMap<>();
    }

    static Entry installed(Context ctx, String id) {
        String json = store(ctx).getString("installed." + id, null);
        if (json != null) {
            try {
                Entry e = new Entry(new JSONObject(json));
                if (e.id.equals(id)) return e;
            } catch (Exception ignored) { }
        }
        return null;
    }

    static Map<String, Entry> installedShelves(Context ctx) {
        Map<String, Entry> result = new TreeMap<>();
        for (String key : store(ctx).getAll().keySet()) {
            if (!key.startsWith("installed.shelf.")) continue;
            Entry e = installed(ctx, key.substring("installed.".length()));
            if (e != null) result.put(e.id, e);
        }
        return result;
    }

    static boolean selected(Context ctx, String id) {
        return store(ctx).getBoolean("selected." + id, false);
    }

    private static boolean sameJson(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof JSONObject && b instanceof JSONObject) {
            JSONObject ja = (JSONObject) a, jb = (JSONObject) b;
            if (ja.length() != jb.length()) return false;
            java.util.Iterator<String> it = ja.keys();
            while (it.hasNext()) {
                String k = it.next();
                if (!jb.has(k) || !sameJson(ja.opt(k), jb.opt(k))) return false;
            }
            return true;
        }
        if (a instanceof JSONArray && b instanceof JSONArray) {
            JSONArray aa = (JSONArray) a, ab = (JSONArray) b;
            if (aa.length() != ab.length()) return false;
            for (int i = 0; i < aa.length(); i++) {
                if (!sameJson(aa.opt(i), ab.opt(i))) return false;
            }
            return true;
        }
        return a.equals(b);
    }

    /** Re-check the exact item displayed. The catalog could have changed since OK. */
    static synchronized void install(Context ctx, Entry shown) {
        Entry current = offers(ctx).get(shown.id);
        require(current != null && sameJson(current.data, shown.data));
        Entry previous = installed(ctx, shown.id);
        require(previous == null || previous.revision < current.revision);
        if (previous == null && current.shelf()) require(installedShelves(ctx).size() < LIMIT);
        SharedPreferences.Editor edit = store(ctx).edit()
                .putString("installed." + shown.id, shown.data.toString());
        if (previous == null && current.shelf()) edit.putBoolean("selected." + shown.id, true);
        edit.apply();
    }

    static void selectShelf(Context ctx, String id, boolean enabled) {
        require(id.startsWith("shelf.") && installed(ctx, id) != null);
        store(ctx).edit().putBoolean("selected." + id, enabled).apply();
    }

    static void remove(Context ctx, String id) {
        store(ctx).edit().remove("installed." + id).remove("selected." + id).apply();
    }

    public static JSONArray homeLabels(Context ctx) {
        Entry e = installed(ctx, "home");
        return e == null ? null : e.data.optJSONArray("labels");
    }

    public static boolean playerControls(Context ctx) {
        Entry e = installed(ctx, "media");
        return e != null && e.data.optBoolean("controls");
    }

    public static List<JSONObject> selectedShelves(Context ctx) {
        List<JSONObject> rows = new ArrayList<>();
        for (Entry item : installedShelves(ctx).values())
            if (selected(ctx, item.id)) rows.add(item.data);
        return rows;
    }
}
