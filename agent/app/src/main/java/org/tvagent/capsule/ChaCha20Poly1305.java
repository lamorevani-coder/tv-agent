package org.tvagent.capsule;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Pure-Java ChaCha20-Poly1305 AEAD (RFC 8439), no dependencies.
 *
 *  Source: written from RFC 8439 — ChaCha20 block function (section
 *  2.3), the ChaCha20 encryption algorithm (section 2.4), Poly1305
 *  one-time authentication (section 2.5) and the AEAD construction
 *  (section 2.8). The RFC text is freely redistributable (IETF Trust
 *  Legal Provisions); this implementation is original code following
 *  that specification.
 *
 *  Why vendored: Android 11 (API 30) does ship a ChaCha20Poly1305
 *  Cipher, but keeping the capsule cryptography in one audited,
 *  JVM-testable place (no Android API) lets the exact code that runs
 *  on the TV be verified against the RFC vectors on a plain JVM —
 *  the same pattern as Ed25519Verify in org.tvagent.modules.
 *  Poly1305 uses BigInteger modulo 2^130 - 5 for clarity; message
 *  sizes here are a few hundred bytes, so speed is irrelevant.
 *
 *  Validated against the RFC 8439 section A.5 AEAD test vector (and
 *  the section 2.8.2 example, which shares its inputs) in
 *  ChaCha20Poly1305Test. */
public final class ChaCha20Poly1305 {
    private ChaCha20Poly1305() { }

    public static final int KEY_BYTES = 32;
    public static final int NONCE_BYTES = 12;
    public static final int TAG_BYTES = 16;

    /** Thrown when AEAD decryption fails authentication. */
    public static class AuthException extends Exception {
        AuthException(String msg) { super(msg); }
    }

    // ---------------- ChaCha20 (RFC 8439 sections 2.3-2.4) ----------------

    private static int rotl(int v, int n) { return (v << n) | (v >>> (32 - n)); }

    private static void quarterRound(int[] s, int a, int b, int c, int d) {
        s[a] += s[b]; s[d] = rotl(s[d] ^ s[a], 16);
        s[c] += s[d]; s[b] = rotl(s[b] ^ s[c], 12);
        s[a] += s[b]; s[d] = rotl(s[d] ^ s[a], 8);
        s[c] += s[d]; s[b] = rotl(s[b] ^ s[c], 7);
    }

    private static int le32(byte[] in, int off) {
        return (in[off] & 0xff) | ((in[off + 1] & 0xff) << 8)
                | ((in[off + 2] & 0xff) << 16) | ((in[off + 3] & 0xff) << 24);
    }

    private static void storeLe32(byte[] out, int off, int v) {
        out[off] = (byte) v;
        out[off + 1] = (byte) (v >>> 8);
        out[off + 2] = (byte) (v >>> 16);
        out[off + 3] = (byte) (v >>> 24);
    }

    /** The 64-byte ChaCha20 block for (key, nonce, counter). */
    static byte[] block(byte[] key, byte[] nonce, int counter) {
        int[] state = new int[16];
        // "expand 32-byte k"
        byte[] sigma = "expand 32-byte k".getBytes(StandardCharsets.US_ASCII);
        for (int i = 0; i < 4; i++) state[i] = le32(sigma, 4 * i);
        for (int i = 0; i < 8; i++) state[4 + i] = le32(key, 4 * i);
        state[12] = counter;
        for (int i = 0; i < 3; i++) state[13 + i] = le32(nonce, 4 * i);
        int[] work = state.clone();
        for (int round = 0; round < 10; round++) {
            quarterRound(work, 0, 4, 8, 12);
            quarterRound(work, 1, 5, 9, 13);
            quarterRound(work, 2, 6, 10, 14);
            quarterRound(work, 3, 7, 11, 15);
            quarterRound(work, 0, 5, 10, 15);
            quarterRound(work, 1, 6, 11, 12);
            quarterRound(work, 2, 7, 8, 13);
            quarterRound(work, 3, 4, 9, 14);
        }
        byte[] out = new byte[64];
        for (int i = 0; i < 16; i++) storeLe32(out, 4 * i, work[i] + state[i]);
        return out;
    }

    /** ChaCha20 encryption/decryption (identical operation) starting
     *  at the given block counter. */
    static byte[] chacha20(byte[] key, byte[] nonce, int counter, byte[] data) {
        byte[] out = new byte[data.length];
        int offset = 0;
        int ctr = counter;
        while (offset < data.length) {
            byte[] keystream = block(key, nonce, ctr++);
            int n = Math.min(64, data.length - offset);
            for (int i = 0; i < n; i++) out[offset + i] = (byte) (data[offset + i] ^ keystream[i]);
            offset += n;
        }
        return out;
    }

    // ---------------- Poly1305 (RFC 8439 section 2.5) ----------------

    private static final BigInteger POLY_P =
            BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5));
    private static final BigInteger TWO_128 = BigInteger.ONE.shiftLeft(128);

    private static BigInteger decodeLEBig(byte[] bytes) {
        byte[] reversed = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) reversed[i] = bytes[bytes.length - 1 - i];
        return new BigInteger(1, reversed);
    }

    private static byte[] encodeLE(BigInteger v, int len) {
        byte[] be = v.toByteArray();
        byte[] out = new byte[len];
        for (int i = 0; i < be.length && i < len; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    /** Poly1305 one-time authenticator over msg with the 32-byte
     *  one-time key (r || s), r clamped as the RFC requires. */
    static byte[] poly1305Mac(byte[] msg, byte[] oneTimeKey) {
        byte[] rBytes = Arrays.copyOfRange(oneTimeKey, 0, 16);
        rBytes[3] &= 15;
        rBytes[7] &= 15;
        rBytes[11] &= 15;
        rBytes[15] &= 15;
        rBytes[4] &= 252;
        rBytes[8] &= 252;
        rBytes[12] &= 252;
        BigInteger r = decodeLEBig(rBytes);
        BigInteger s = decodeLEBig(Arrays.copyOfRange(oneTimeKey, 16, 32));
        BigInteger acc = BigInteger.ZERO;
        int offset = 0;
        while (offset < msg.length) {
            int n = Math.min(16, msg.length - offset);
            byte[] blockBytes = Arrays.copyOfRange(msg, offset, offset + n);
            // Append the 1 byte at position n (the 2^(8n) term).
            BigInteger value = decodeLEBig(blockBytes).add(BigInteger.ONE.shiftLeft(8 * n));
            acc = acc.add(value).multiply(r).mod(POLY_P);
            offset += n;
        }
        BigInteger tag = acc.add(s).mod(TWO_128);
        return encodeLE(tag, 16);
    }

    // ---------------- AEAD (RFC 8439 section 2.8) ----------------

    private static byte[] pad16(int len) {
        int rem = len % 16;
        return rem == 0 ? new byte[0] : new byte[16 - rem];
    }

    private static byte[] storeLe64(long v) {
        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) out[i] = (byte) (v >>> (8 * i));
        return out;
    }

    private static byte[] macData(byte[] aad, byte[] ciphertext) {
        byte[] aadPad = pad16(aad.length);
        byte[] ctPad = pad16(ciphertext.length);
        byte[] out = new byte[aad.length + aadPad.length + ciphertext.length + ctPad.length + 16];
        int pos = 0;
        System.arraycopy(aad, 0, out, pos, aad.length); pos += aad.length;
        System.arraycopy(aadPad, 0, out, pos, aadPad.length); pos += aadPad.length;
        System.arraycopy(ciphertext, 0, out, pos, ciphertext.length); pos += ciphertext.length;
        System.arraycopy(ctPad, 0, out, pos, ctPad.length); pos += ctPad.length;
        System.arraycopy(storeLe64(aad.length), 0, out, pos, 8); pos += 8;
        System.arraycopy(storeLe64(ciphertext.length), 0, out, pos, 8);
        return out;
    }

    /** AEAD encrypt: returns ciphertext || 16-byte tag. */
    public static byte[] encrypt(byte[] key, byte[] nonce, byte[] plaintext, byte[] aad) {
        checkKeyNonce(key, nonce);
        if (plaintext == null) plaintext = new byte[0];
        if (aad == null) aad = new byte[0];
        byte[] otk = Arrays.copyOfRange(block(key, nonce, 0), 0, 32);
        byte[] ciphertext = chacha20(key, nonce, 1, plaintext);
        byte[] tag = poly1305Mac(macData(aad, ciphertext), otk);
        byte[] out = Arrays.copyOf(ciphertext, ciphertext.length + TAG_BYTES);
        System.arraycopy(tag, 0, out, ciphertext.length, TAG_BYTES);
        return out;
    }

    /** AEAD decrypt of ciphertext || tag; throws AuthException when
     *  the tag does not verify (compared in full before any plaintext
     *  is released). */
    public static byte[] decrypt(byte[] key, byte[] nonce, byte[] ciphertextAndTag, byte[] aad)
            throws AuthException {
        checkKeyNonce(key, nonce);
        if (ciphertextAndTag == null || ciphertextAndTag.length < TAG_BYTES) {
            throw new AuthException("ciphertext too short");
        }
        if (aad == null) aad = new byte[0];
        int ctLen = ciphertextAndTag.length - TAG_BYTES;
        byte[] ciphertext = Arrays.copyOfRange(ciphertextAndTag, 0, ctLen);
        byte[] givenTag = Arrays.copyOfRange(ciphertextAndTag, ctLen, ciphertextAndTag.length);
        byte[] otk = Arrays.copyOfRange(block(key, nonce, 0), 0, 32);
        byte[] expectedTag = poly1305Mac(macData(aad, ciphertext), otk);
        if (!constantTimeEquals(expectedTag, givenTag)) {
            throw new AuthException("poly1305 tag mismatch");
        }
        return chacha20(key, nonce, 1, ciphertext);
    }

    private static void checkKeyNonce(byte[] key, byte[] nonce) {
        if (key == null || key.length != KEY_BYTES) {
            throw new IllegalArgumentException("key must be 32 bytes");
        }
        if (nonce == null || nonce.length != NONCE_BYTES) {
            throw new IllegalArgumentException("nonce must be 12 bytes");
        }
    }

    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a.length != b.length) return false;
        int diff = 0;
        for (int i = 0; i < a.length; i++) diff |= a[i] ^ b[i];
        return diff == 0;
    }
}
