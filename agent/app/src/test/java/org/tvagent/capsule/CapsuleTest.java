package org.tvagent.capsule;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Plain-JVM tests for the capsule contract: round-trip through the
 *  production open() path, every validation gate, and the
 *  cross-implementation fixture (a capsule sealed by an independent
 *  Python implementation of the same contract; the fixture path is
 *  passed with -Dcapsule.fixture=<path>, and the test is skipped
 *  when no fixture is configured). */
public class CapsuleTest {

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static final class MemNonces implements Capsule.NonceStore {
        final List<String> list = new ArrayList<>();
        @Override public List<String> recentNonces() { return new ArrayList<>(list); }
        @Override public void saveRecentNonces(List<String> nonces) {
            list.clear(); list.addAll(nonces);
        }
    }

    // Fixed keys/nonces: deterministic fixtures, not production secrets.
    private static final byte[] TV_PRIV =
            hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
    private static final byte[] TV_PUB = X25519.publicKey(TV_PRIV);
    private static final byte[] EPH_PRIV =
            hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb");
    private static final byte[] AEAD_NONCE = hex("070000004041424344454647");
    private static final long NOW = 1_767_000_000_000L;

    private static String plaintext(String kind, String payloadJson, long created, long expires,
                                    String nonceB64) {
        return "{\"kind\":\"" + kind + "\",\"payload\":" + payloadJson
                + ",\"created_at\":" + created + ",\"expires_at\":" + expires
                + ",\"nonce\":\"" + nonceB64 + "\"}";
    }

    private static String nonceB64(int seed) {
        byte[] n = new byte[16];
        for (int i = 0; i < 16; i++) n[i] = (byte) (seed + i);
        return Base64.getEncoder().encodeToString(n);
    }

    private static String seal(String pt) throws Exception {
        return Capsule.seal(EPH_PRIV, TV_PUB, AEAD_NONCE, pt);
    }

    @Test public void roundTripPlay() throws Exception {
        MemNonces store = new MemNonces();
        String blob = seal(plaintext("play", "{\"url\":\"https://example.com/v.mp4\"}",
                NOW - 1000, NOW + 60_000, nonceB64(1)));
        Capsule.Opened opened = Capsule.open(blob, TV_PRIV, NOW, store);
        assertEquals("play", opened.kind);
        assertEquals("https://example.com/v.mp4", opened.payloadString("url"));
        assertEquals(1, store.list.size());
    }

    @Test public void roundTripAllKinds() throws Exception {
        String[][] cases = {
            {"youtube_search", "{\"query\":\"lofi beats\"}", "query", "lofi beats"},
            {"type_text", "{\"text\":\"hello tv\"}", "text", "hello tv"},
            {"launch", "{\"package\":\"com.example.app\",\"url\":\"https://x.example/\"}",
                    "package", "com.example.app"},
        };
        int seed = 10;
        for (String[] c : cases) {
            MemNonces store = new MemNonces();
            String blob = seal(plaintext(c[0], c[1], NOW - 500, NOW + 30_000, nonceB64(seed++)));
            Capsule.Opened opened = Capsule.open(blob, TV_PRIV, NOW, store);
            assertEquals(c[0], opened.kind);
            assertEquals(c[3], opened.payloadString(c[2]));
        }
    }

    @Test public void rejectsExpiredAndLongWindowAndFuture() throws Exception {
        expectReason("expired", plaintext("play", "{\"url\":\"https://e.com/\"}",
                NOW - 120_000, NOW - 1, nonceB64(21)));
        expectReason("window_too_long", plaintext("play", "{\"url\":\"https://e.com/\"}",
                NOW - 1000, NOW + 400_000, nonceB64(22)));
        expectReason("not_yet_valid", plaintext("play", "{\"url\":\"https://e.com/\"}",
                NOW + 60_000, NOW + 120_000, nonceB64(23)));
    }

    @Test public void rejectsReplayAndDoesNotBurnNonceOnBadCapsule() throws Exception {
        MemNonces store = new MemNonces();
        String blob = seal(plaintext("play", "{\"url\":\"https://e.com/\"}",
                NOW - 1000, NOW + 60_000, nonceB64(31)));
        Capsule.open(blob, TV_PRIV, NOW, store);
        try {
            Capsule.open(blob, TV_PRIV, NOW, store);
            fail("expected nonce_replay");
        } catch (Capsule.CapsuleException e) {
            assertEquals("nonce_replay", e.reason);
        }
        // An expired capsule must NOT record its nonce.
        MemNonces store2 = new MemNonces();
        String expired = seal(plaintext("play", "{\"url\":\"https://e.com/\"}",
                NOW - 120_000, NOW - 1, nonceB64(32)));
        try {
            Capsule.open(expired, TV_PRIV, NOW, store2);
            fail("expected expired");
        } catch (Capsule.CapsuleException e) {
            assertEquals("expired", e.reason);
        }
        assertTrue(store2.list.isEmpty());
    }

    @Test public void rejectsTamperKindAndBadPayload() throws Exception {
        String blob = seal(plaintext("play", "{\"url\":\"https://e.com/\"}",
                NOW - 1000, NOW + 60_000, nonceB64(41)));
        // Flip one byte inside the envelope's ct (re-encoded, so the
        // envelope stays well-formed and only authentication can fail).
        String envelopeJson = new String(Base64.getDecoder().decode(blob),
                StandardCharsets.UTF_8);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> env =
                (java.util.Map<String, Object>) Capsule.MiniJson.parse(envelopeJson);
        byte[] ctBytes = Base64.getDecoder().decode((String) env.get("ct"));
        ctBytes[0] ^= 1;
        String tamperedEnvelope = "{\"v\":1,\"eph\":\"" + env.get("eph")
                + "\",\"nonce\":\"" + env.get("nonce") + "\",\"ct\":\""
                + Base64.getEncoder().encodeToString(ctBytes) + "\"}";
        String tampered = Base64.getEncoder().encodeToString(
                tamperedEnvelope.getBytes(StandardCharsets.UTF_8));
        try {
            Capsule.open(tampered, TV_PRIV, NOW, new MemNonces());
            fail("expected decrypt_failed");
        } catch (Capsule.CapsuleException e) {
            assertEquals("decrypt_failed", e.reason);
        }
        expectReason("kind_not_allowed", plaintext("shell", "{\"cmd\":\"id\"}",
                NOW - 1000, NOW + 60_000, nonceB64(42)));
        expectReason("bad_payload", plaintext("play", "{}",
                NOW - 1000, NOW + 60_000, nonceB64(43)));
        try {
            Capsule.open("!!!not-base64!!!", TV_PRIV, NOW, new MemNonces());
            fail("expected malformed");
        } catch (Capsule.CapsuleException e) {
            assertEquals("malformed", e.reason);
        }
    }

    private static void expectReason(String reason, String pt) throws Exception {
        try {
            Capsule.open(seal(pt), TV_PRIV, NOW, new MemNonces());
            fail("expected " + reason);
        } catch (Capsule.CapsuleException e) {
            assertEquals(reason, e.reason);
        }
    }

    /** Cross-implementation fixture: {tv_priv_b64, tv_pub_b64,
     *  blob_b64, expected_plaintext_json, now_ms (optional)} produced
     *  by an independent Python implementation of the contract. The
     *  production open() must accept the blob and recover exactly the
     *  expected kind/payload. */
    @Test public void crossImplementationFixture() throws Exception {
        String path = System.getProperty("capsule.fixture", "");
        org.junit.Assume.assumeTrue("no capsule.fixture configured",
                path != null && !path.isEmpty() && new File(path).isFile());
        String json = new String(Files.readAllBytes(new File(path).toPath()),
                StandardCharsets.UTF_8);
        String tvPrivB64 = jsonString(json, "tv_priv_b64");
        String blob = jsonString(json, "blob_b64");
        if (blob == null) blob = jsonString(json, "blob");
        String expected = jsonString(json, "expected_plaintext_json");
        if (expected == null) expected = jsonString(json, "expected_plaintext");
        // Fixture timestamps were valid at generation time; run the
        // full open() at a moment inside their window (the parent
        // fixture's note sanctions exactly this) and ALSO verify the
        // raw decryption byte-for-byte below.
        long created = jsonLong(json, "created_at", -1);
        long now = jsonLong(json, "now_ms",
                created > 0 ? created + 1000 : System.currentTimeMillis());
        byte[] priv = Base64.getDecoder().decode(tvPrivB64);
        // Byte-exact cryptographic check: decrypt the envelope with
        // the production primitives and compare to expected_plaintext.
        {
            String envelopeJson = new String(Base64.getDecoder().decode(blob),
                    StandardCharsets.UTF_8);
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> env =
                    (java.util.Map<String, Object>) Capsule.MiniJson.parse(envelopeJson);
            byte[] shared = X25519.x25519(priv,
                    Base64.getDecoder().decode((String) env.get("eph")));
            byte[] pt = ChaCha20Poly1305.decrypt(Capsule.deriveKey(shared),
                    Base64.getDecoder().decode((String) env.get("nonce")),
                    Base64.getDecoder().decode((String) env.get("ct")), Capsule.AAD);
            assertEquals(expected, new String(pt, StandardCharsets.UTF_8));
        }
        // The expected plaintext is itself JSON; pull its fields with
        // the same mini parser the production code uses.
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> exp =
                (java.util.Map<String, Object>) Capsule.MiniJson.parse(expected);
        Capsule.Opened opened = Capsule.open(blob, priv, now, new MemNonces());
        assertEquals(exp.get("kind"), opened.kind);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> expPayload =
                (java.util.Map<String, Object>) exp.get("payload");
        for (java.util.Map.Entry<String, Object> e : expPayload.entrySet()) {
            assertEquals("payload." + e.getKey(), String.valueOf(e.getValue()),
                    String.valueOf(opened.payload.get(e.getKey())));
        }
        assertEquals(((Number) exp.get("created_at")).longValue(), opened.createdAt);
        assertEquals(((Number) exp.get("expires_at")).longValue(), opened.expiresAt);
    }

    private static String jsonString(String json, String key) {
        // Fixture values are base64 or JSON-escaped strings; extract
        // with a minimal scan (fixtures are produced for this test).
        String pat = "\"" + key + "\"";
        int i = json.indexOf(pat);
        if (i < 0) return null;
        int colon = json.indexOf(':', i + pat.length());
        int start = json.indexOf('"', colon);
        StringBuilder sb = new StringBuilder();
        for (int p = start + 1; p < json.length(); p++) {
            char c = json.charAt(p);
            if (c == '\\' && p + 1 < json.length()) {
                char e = json.charAt(++p);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'u':
                        sb.append((char) Integer.parseInt(json.substring(p + 1, p + 5), 16));
                        p += 4;
                        break;
                    default: sb.append(e);
                }
            } else if (c == '"') {
                return sb.toString();
            } else {
                sb.append(c);
            }
        }
        return null;
    }

    private static long jsonLong(String json, String key, long dflt) {
        String pat = "\"" + key + "\"";
        int i = json.indexOf(pat);
        if (i < 0) return dflt;
        int colon = json.indexOf(':', i + pat.length());
        int p = colon + 1;
        while (p < json.length() && Character.isWhitespace(json.charAt(p))) p++;
        int start = p;
        while (p < json.length() && (Character.isDigit(json.charAt(p)) || json.charAt(p) == '-')) p++;
        if (start == p) return dflt;
        return Long.parseLong(json.substring(start, p));
    }
}
