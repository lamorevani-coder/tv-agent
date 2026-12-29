package org.tvagent.capsule;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Plain-JVM tests: the RFC 7748 test vectors, by name.
 *  Section 5.2 gives two X25519(scalar, u) vectors; section 6.1 gives
 *  the full Alice/Bob Diffie-Hellman example. */
public class X25519Test {

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    @Test public void rfc7748Section52Vector1() {
        byte[] out = X25519.x25519(
                hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"));
        assertTrue("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552"
                .equals(hex(out)));
    }

    @Test public void rfc7748Section52Vector2() {
        byte[] out = X25519.x25519(
                hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
                hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"));
        assertTrue("95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957"
                .equals(hex(out)));
    }

    @Test public void rfc7748Section61AliceBob() {
        byte[] alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a");
        byte[] bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb");
        byte[] alicePub = X25519.publicKey(alicePriv);
        byte[] bobPub = X25519.publicKey(bobPriv);
        assertTrue("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"
                .equals(hex(alicePub)));
        assertTrue("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"
                .equals(hex(bobPub)));
        byte[] sharedA = X25519.x25519(alicePriv, bobPub);
        byte[] sharedB = X25519.x25519(bobPriv, alicePub);
        assertArrayEquals(sharedA, sharedB);
        assertTrue("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"
                .equals(hex(sharedA)));
        assertFalse(X25519.isAllZero(sharedA));
        assertTrue(X25519.isAllZero(new byte[32]));
    }
}
