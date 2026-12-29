package org.tvagent.modules;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.List;

/** Signature gate for module catalog packets (0.3.4, protocol v2 signing).
 *
 *  The relay distributes the catalog but is NOT the root of trust: every
 *  entry was signed locally by tools/sign_catalog.py with an Ed25519 key
 *  whose private half never leaves the owner's build machine. This class
 *  holds the embedded public key and decides, for one packet:
 *
 *    ACCEPT — signatures valid and catalog_version is newer than stored
 *    NOOP   — same version and same body hash as already accepted
 *    REJECT — anything else: bad/missing signature, wrong key, a version
 *             below the stored one (rollback), or the same version with
 *             different content.
 *
 *  Signed payload per entry (UTF-8), identical to the signing tool:
 *      "tv-agent-catalog-v2\n" + <version decimal> + "\n" + <entry bytes>
 *  where the entry bytes are the exact top-level element strings of the
 *  packet body (see JsonArraySplit). Pure Java (no Android APIs) so the
 *  gate is unit-testable on a plain JVM. */
public final class CatalogSignature {
    private CatalogSignature() { }

    public enum Result { ACCEPT, NOOP, REJECT }

    /** Embedded catalog-signing public key (ed25519-9620e88016cb1398).
     *  The private key lives only in ~/.tv-agent-signing/ on the owner's
     *  build machine — never on the relay, never in this repository. */
    public static final String KEY_ID = "ed25519-9620e88016cb1398";
    public static final byte[] PUBLIC_KEY = hex(
            "0c4503f60e5c68573933f0de3537959de1dde9455aec7c405b5dcee7f88f01b3");

    private static final byte[] HEADER = "tv-agent-catalog-v2\n".getBytes(StandardCharsets.UTF_8);

    static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    public static String sha256Hex(byte[] raw) throws Exception {
        StringBuilder out = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(raw))
            out.append(Integer.toHexString((b & 255) | 256).substring(1));
        return out.toString();
    }

    static byte[] payload(int version, byte[] entryBytes) {
        byte[] v = Integer.toString(version).getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[HEADER.length + v.length + 1 + entryBytes.length];
        System.arraycopy(HEADER, 0, out, 0, HEADER.length);
        System.arraycopy(v, 0, out, HEADER.length, v.length);
        out[HEADER.length + v.length] = '\n';
        System.arraycopy(entryBytes, 0, out, HEADER.length + v.length + 1, entryBytes.length);
        return out;
    }

    /** Gate using the embedded production key. */
    public static Result check(String body, String sha256Hex, int version, String packetKeyId,
                               List<String> sigsBase64, int acceptedVersion, String acceptedSha256) {
        return check(PUBLIC_KEY, KEY_ID, body, sha256Hex, version, packetKeyId,
                sigsBase64, acceptedVersion, acceptedSha256);
    }

    /** Full gate with explicit key material (tests use their own keypair). */
    public static Result check(byte[] publicKey, String keyId, String body, String sha256Hex,
                               int version, String packetKeyId, List<String> sigsBase64,
                               int acceptedVersion, String acceptedSha256) {
        try {
            if (body == null || sha256Hex == null || packetKeyId == null || sigsBase64 == null)
                return Result.REJECT;
            if (version <= 0 || !keyId.equals(packetKeyId)) return Result.REJECT;
            if (!sha256Hex.equals(sha256Hex(body.getBytes(StandardCharsets.UTF_8))))
                return Result.REJECT;
            if (version < acceptedVersion) return Result.REJECT;
            if (version == acceptedVersion)
                return sha256Hex.equals(acceptedSha256) ? Result.NOOP : Result.REJECT;
            List<String> entries = JsonArraySplit.split(body);
            if (entries.size() != sigsBase64.size()) return Result.REJECT;
            for (int i = 0; i < entries.size(); i++) {
                byte[] sig;
                try {
                    sig = Base64.getDecoder().decode(sigsBase64.get(i));
                } catch (IllegalArgumentException bad) {
                    return Result.REJECT;
                }
                byte[] entryBytes = entries.get(i).getBytes(StandardCharsets.UTF_8);
                if (!Ed25519Verify.verify(publicKey, payload(version, entryBytes), sig))
                    return Result.REJECT;
            }
            return Result.ACCEPT;
        } catch (Exception e) {
            return Result.REJECT;
        }
    }
}
