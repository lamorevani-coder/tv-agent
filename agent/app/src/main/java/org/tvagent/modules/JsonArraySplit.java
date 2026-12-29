package org.tvagent.modules;

import java.util.ArrayList;
import java.util.List;

/** Splits a JSON array string into its raw top-level element strings.
 *  Needed because catalog signatures cover the exact bytes of each entry
 *  as the relay serialized them; re-serializing a parsed JSONObject
 *  could not reproduce those bytes (key order, escaping). Pure string
 *  scanner: tracks object/array depth, string state and escapes.
 *  Throws IllegalArgumentException on malformed input. */
public final class JsonArraySplit {
    private JsonArraySplit() { }

    public static List<String> split(String body) {
        if (body == null) throw new IllegalArgumentException("null body");
        String s = body.trim();
        if (s.length() < 2 || s.charAt(0) != '[' || s.charAt(s.length() - 1) != ']')
            throw new IllegalArgumentException("not a JSON array");
        List<String> out = new ArrayList<>();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        int start = -1;
        for (int i = 1; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            switch (c) {
                case '"':
                    inString = true;
                    if (start < 0) start = i;
                    break;
                case '{': case '[':
                    depth++;
                    if (start < 0) start = i;
                    break;
                case '}': case ']':
                    depth--;
                    if (depth < 0) throw new IllegalArgumentException("unbalanced");
                    break;
                case ',':
                    if (depth == 0) {
                        if (start < 0) throw new IllegalArgumentException("empty element");
                        out.add(s.substring(start, i).trim());
                        start = -1;
                    }
                    break;
                default:
                    if (start < 0 && !Character.isWhitespace(c)) start = i;
                    break;
            }
        }
        if (inString || depth != 0) throw new IllegalArgumentException("unterminated");
        if (start >= 0) out.add(s.substring(start, s.length() - 1).trim());
        return out;
    }
}
