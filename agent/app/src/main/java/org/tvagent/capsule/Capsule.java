package org.tvagent.capsule;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Encrypted command capsules (agent 0.3.5): the fixed wire contract.
 *
 *  Blob for the relay = base64( UTF-8 JSON
 *    {"v":1, "eph": b64(32B X25519 ephemeral public key of the sender),
 *     "nonce": b64(12B), "ct": b64(ChaCha20-Poly1305 ciphertext+tag)} ).
 *
 *  Key: shared = X25519(my_priv, peer_pub);
 *       key = SHA-256(shared_bytes || ASCII "tv-agent-capsule-v1").
 *  AEAD AAD = ASCII "tv-agent-capsule-v1".
 *
 *  Plaintext = JSON {"kind": "play"|"youtube_search"|"type_text"|"launch",
 *    "payload": {...}, "created_at": epoch_ms, "expires_at": epoch_ms,
 *    "nonce": "<b64 16B>"}.
 *
 *  This class is pure Java (no Android API, no org.json) so the whole
 *  open-and-validate path is exercised by plain-JVM tests, including
 *  the cross-implementation fixture test. JSON handling is a small
 *  self-contained parser covering exactly what the contract uses.
 *
 *  Validation failures raise CapsuleException whose reason is the
 *  suffix of the protocol error "capsule_<reason>"; nothing is
 *  executed by this class — it only opens and validates. */
public final class Capsule {
    private Capsule() { }

    public static final String DOMAIN = "tv-agent-capsule-v1";
    public static final byte[] AAD = DOMAIN.getBytes(StandardCharsets.US_ASCII);
    public static final long MAX_WINDOW_MS = 300_000L;
    public static final long MAX_FUTURE_SKEW_MS = 30_000L;
    public static final int MAX_RECENT_NONCES = 64;

    public static final String[] KINDS = {"play", "youtube_search", "type_text", "launch"};

    /** A validation failure; reason is the protocol error suffix. */
    public static class CapsuleException extends Exception {
        public final String reason;
        CapsuleException(String reason) { super(reason); this.reason = reason; }
    }

    /** An opened, validated capsule. payloadJson is the raw JSON text
     *  of the payload object, payload the parsed map. */
    public static final class Opened {
        public final String kind;
        public final String payloadJson;
        public final Map<String, Object> payload;
        public final long createdAt;
        public final long expiresAt;
        public final String nonceB64;
        Opened(String kind, String payloadJson, Map<String, Object> payload,
               long createdAt, long expiresAt, String nonceB64) {
            this.kind = kind; this.payloadJson = payloadJson; this.payload = payload;
            this.createdAt = createdAt; this.expiresAt = expiresAt; this.nonceB64 = nonceB64;
        }
        public String payloadString(String key) {
            Object v = payload.get(key);
            return v instanceof String ? (String) v : null;
        }
    }

    /** Recent-nonce store contract: the Android side persists it in
     *  SharedPreferences; tests keep it in memory. Order matters —
     *  implementations keep insertion order, oldest first. */
    public interface NonceStore {
        List<String> recentNonces();
        void saveRecentNonces(List<String> nonces);
    }

    // ---------------- key derivation ----------------

    public static byte[] deriveKey(byte[] sharedSecret) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        sha.update(sharedSecret);
        sha.update(AAD);
        return sha.digest();
    }

    // ---------------- seal (sender side; used by tests/fixtures) ----------------

    /** Seal a plaintext JSON string into a blob (base64 envelope JSON)
     *  for the holder of peerPublic. ephemeralPrivate must be a fresh
     *  32-byte X25519 private key and aeadNonce a fresh 12-byte nonce;
     *  both are parameters (not generated here) so tests and fixture
     *  generators are deterministic. */
    public static String seal(byte[] ephemeralPrivate, byte[] peerPublic,
                              byte[] aeadNonce, String plaintextJson) throws Exception {
        byte[] ephPub = X25519.publicKey(ephemeralPrivate);
        byte[] shared = X25519.x25519(ephemeralPrivate, peerPublic);
        if (X25519.isAllZero(shared)) throw new CapsuleException("bad_peer_key");
        byte[] key = deriveKey(shared);
        byte[] ct = ChaCha20Poly1305.encrypt(key, aeadNonce,
                plaintextJson.getBytes(StandardCharsets.UTF_8), AAD);
        Base64.Encoder b64 = Base64.getEncoder();
        String envelope = "{\"v\":1,\"eph\":\"" + b64.encodeToString(ephPub)
                + "\",\"nonce\":\"" + b64.encodeToString(aeadNonce)
                + "\",\"ct\":\"" + b64.encodeToString(ct) + "\"}";
        return b64.encodeToString(envelope.getBytes(StandardCharsets.UTF_8));
    }

    // ---------------- open + validate ----------------

    /** Open a blob and run every check that does not depend on the
     *  device's live capabilities, in contract order:
     *  envelope shape -> AEAD authentication -> time window -> nonce
     *  replay (the nonce is recorded only after authentication and
     *  the time window have passed) -> kind whitelist -> payload
     *  shape for the kind. Capability gating and execution are the
     *  caller's job. */
    public static Opened open(String blobB64, byte[] myPrivate, long nowMs, NonceStore nonces)
            throws Exception {
        if (blobB64 == null) throw new CapsuleException("malformed");
        byte[] envelopeBytes;
        try {
            envelopeBytes = Base64.getDecoder().decode(blobB64.trim());
        } catch (IllegalArgumentException e) {
            throw new CapsuleException("malformed");
        }
        Object parsed;
        try {
            parsed = MiniJson.parse(new String(envelopeBytes, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new CapsuleException("malformed");
        }
        if (!(parsed instanceof Map)) throw new CapsuleException("malformed");
        Map<String, Object> env = castMap(parsed);
        Object v = env.get("v");
        if (!(v instanceof Number) || ((Number) v).longValue() != 1L) {
            throw new CapsuleException("malformed");
        }
        byte[] eph = b64Field(env, "eph", 32);
        byte[] aeadNonce = b64Field(env, "nonce", ChaCha20Poly1305.NONCE_BYTES);
        byte[] ct = b64FieldAny(env, "ct");
        if (eph == null || aeadNonce == null || ct == null) {
            throw new CapsuleException("malformed");
        }

        byte[] shared = X25519.x25519(myPrivate, eph);
        if (X25519.isAllZero(shared)) throw new CapsuleException("decrypt_failed");
        byte[] plaintext;
        try {
            plaintext = ChaCha20Poly1305.decrypt(deriveKey(shared), aeadNonce, ct, AAD);
        } catch (ChaCha20Poly1305.AuthException e) {
            throw new CapsuleException("decrypt_failed");
        }

        Object plainParsed;
        try {
            plainParsed = MiniJson.parse(new String(plaintext, StandardCharsets.UTF_8));
        } catch (RuntimeException e) {
            throw new CapsuleException("bad_payload");
        }
        if (!(plainParsed instanceof Map)) throw new CapsuleException("bad_payload");
        Map<String, Object> plain = castMap(plainParsed);
        String kind = plain.get("kind") instanceof String ? (String) plain.get("kind") : null;
        Object payloadObj = plain.get("payload");
        Long createdAt = asLong(plain.get("created_at"));
        Long expiresAt = asLong(plain.get("expires_at"));
        String nonceB64 = plain.get("nonce") instanceof String ? (String) plain.get("nonce") : null;
        if (kind == null || !(payloadObj instanceof Map) || createdAt == null
                || expiresAt == null || nonceB64 == null) {
            throw new CapsuleException("bad_payload");
        }
        byte[] nonceBytes;
        try {
            nonceBytes = Base64.getDecoder().decode(nonceB64);
        } catch (IllegalArgumentException e) {
            throw new CapsuleException("bad_payload");
        }
        if (nonceBytes.length != 16) throw new CapsuleException("bad_payload");

        // Time window: not expired, lifetime <= 5 min, created_at not
        // more than 30 s in the future.
        if (nowMs > expiresAt) throw new CapsuleException("expired");
        if (expiresAt - createdAt > MAX_WINDOW_MS || expiresAt < createdAt) {
            throw new CapsuleException("window_too_long");
        }
        if (createdAt - nowMs > MAX_FUTURE_SKEW_MS) throw new CapsuleException("not_yet_valid");

        // Replay: reject a seen nonce; record this one only now that
        // authentication and the time window have both passed.
        List<String> recent = new ArrayList<>(nonces.recentNonces());
        if (recent.contains(nonceB64)) throw new CapsuleException("nonce_replay");
        recent.add(nonceB64);
        while (recent.size() > MAX_RECENT_NONCES) recent.remove(0);
        nonces.saveRecentNonces(recent);

        // Kind whitelist + per-kind required payload fields.
        boolean known = false;
        for (String k : KINDS) if (k.equals(kind)) { known = true; break; }
        if (!known) throw new CapsuleException("kind_not_allowed");
        Map<String, Object> payload = castMap(payloadObj);
        String required;
        switch (kind) {
            case "play": required = "url"; break;
            case "youtube_search": required = "query"; break;
            case "type_text": required = "text"; break;
            default: required = "package"; break; // launch
        }
        Object req = payload.get(required);
        if (!(req instanceof String) || ((String) req).isEmpty()) {
            throw new CapsuleException("bad_payload");
        }
        if ("launch".equals(kind)) {
            Object url = payload.get("url");
            if (url != null && !(url instanceof String)) throw new CapsuleException("bad_payload");
        }
        String payloadJson = MiniJson.rawOf(new String(plaintext, StandardCharsets.UTF_8), "payload");
        if (payloadJson == null) throw new CapsuleException("bad_payload");
        return new Opened(kind, payloadJson, payload, createdAt, expiresAt, nonceB64);
    }

    private static Long asLong(Object v) {
        return v instanceof Number ? ((Number) v).longValue() : null;
    }

    private static byte[] b64Field(Map<String, Object> map, String key, int len) {
        byte[] raw = b64FieldAny(map, key);
        return raw != null && raw.length == len ? raw : null;
    }

    private static byte[] b64FieldAny(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (!(v instanceof String)) return null;
        try {
            return Base64.getDecoder().decode((String) v);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object o) { return (Map<String, Object>) o; }

    // ---------------- minimal JSON (contract shapes only) ----------------

    /** A small JSON parser producing Map/List/String/Long/Double/
     *  Boolean/null, plus rawOf() to recover the exact source text of
     *  one top-level object member (used to hand the payload to the
     *  Android side's org.json without re-serialising). */
    static final class MiniJson {
        private final String s;
        private int pos;
        private MiniJson(String s) { this.s = s; }

        static Object parse(String text) {
            MiniJson p = new MiniJson(text);
            p.ws();
            Object v = p.value();
            p.ws();
            if (p.pos != p.s.length()) throw new IllegalArgumentException("trailing data");
            return v;
        }

        static String rawOf(String objectText, String key) {
            MiniJson p = new MiniJson(objectText);
            p.ws();
            if (!p.consume('{')) return null;
            p.ws();
            if (p.consume('}')) return null;
            while (true) {
                p.ws();
                String k = p.string();
                p.ws();
                if (!p.consume(':')) return null;
                p.ws();
                int start = p.pos;
                p.value();
                int end = p.pos;
                if (key.equals(k)) return objectText.substring(start, end);
                p.ws();
                if (p.consume(',')) continue;
                if (p.consume('}')) return null;
                return null;
            }
        }

        private void ws() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++; else break;
            }
        }

        private boolean consume(char c) {
            if (pos < s.length() && s.charAt(pos) == c) { pos++; return true; }
            return false;
        }

        private Object value() {
            if (pos >= s.length()) throw new IllegalArgumentException("eof");
            char c = s.charAt(pos);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { expect("true"); return Boolean.TRUE; }
            if (c == 'f') { expect("false"); return Boolean.FALSE; }
            if (c == 'n') { expect("null"); return null; }
            return number();
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException("bad literal");
            pos += lit.length();
        }

        private Map<String, Object> object() {
            Map<String, Object> out = new LinkedHashMap<>();
            pos++; // {
            ws();
            if (consume('}')) return out;
            while (true) {
                ws();
                String k = string();
                ws();
                if (!consume(':')) throw new IllegalArgumentException("expected :");
                ws();
                out.put(k, value());
                ws();
                if (consume(',')) continue;
                if (consume('}')) return out;
                throw new IllegalArgumentException("expected , or }");
            }
        }

        private List<Object> array() {
            List<Object> out = new ArrayList<>();
            pos++; // [
            ws();
            if (consume(']')) return out;
            while (true) {
                ws();
                out.add(value());
                ws();
                if (consume(',')) continue;
                if (consume(']')) return out;
                throw new IllegalArgumentException("expected , or ]");
            }
        }

        private String string() {
            if (!consume('"')) throw new IllegalArgumentException("expected string");
            StringBuilder sb = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= s.length()) break;
                    char e = s.charAt(pos++);
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > s.length()) throw new IllegalArgumentException("bad \\u");
                            sb.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                            pos += 4;
                            break;
                        default: throw new IllegalArgumentException("bad escape");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Object number() {
            int start = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
            if (start == pos) throw new IllegalArgumentException("bad value");
            String text = s.substring(start, pos);
            try {
                if (text.contains(".") || text.contains("e") || text.contains("E")) {
                    return Double.parseDouble(text);
                }
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("bad number");
            }
        }
    }
}
