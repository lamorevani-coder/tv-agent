package org.tvagent.capsule;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.nio.charset.StandardCharsets;

/** Plain-JVM tests: the RFC 8439 section A.5 AEAD test vector (the
 *  inputs are shared with the section 2.8.2 worked example), plus
 *  authentication-failure cases. */
public class ChaCha20Poly1305Test {

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    private static final byte[] KEY =
            hex("808182838485868788898a8b8c8d8e8f909192939495969798999a9b9c9d9e9f");
    private static final byte[] NONCE = hex("070000004041424344454647");
    private static final byte[] AAD = hex("50515253c0c1c2c3c4c5c6c7");
    private static final byte[] PLAINTEXT = ("Ladies and Gentlemen of the class of '99: "
            + "If I could offer you only one tip for the future, sunscreen would be it.")
            .getBytes(StandardCharsets.US_ASCII);
    // RFC 8439 section A.5 ciphertext for these inputs, followed by
    // the section A.5 / 2.8.2 tag 1ae10b594f09e26a7e902ecbd0600691.
    private static final byte[] CT_AND_TAG = hex(
            "d31a8d34648e60db7b86afbc53ef7ec2a4aded51296e08fea9e2b5a736ee62d6"
            + "3dbea45e8ca9671282fafb69da92728b1a71de0a9e060b2905d6a5b67ecd3b36"
            + "92ddbd7f2d778b8c9803aee328091b58fab324e4fad675945585808b4831d7bc"
            + "3ff4def08e4b7a9de576d26586cec64b61161ae10b594f09e26a7e902ecbd060"
            + "0691");

    @Test public void rfc8439SectionA5AeadVector() throws Exception {
        byte[] sealed = ChaCha20Poly1305.encrypt(KEY, NONCE, PLAINTEXT, AAD);
        assertArrayEquals(CT_AND_TAG, sealed);
        byte[] opened = ChaCha20Poly1305.decrypt(KEY, NONCE, CT_AND_TAG, AAD);
        assertArrayEquals(PLAINTEXT, opened);
    }

    @Test public void rejectsTamperedCiphertextTagAndAad() throws Exception {
        byte[] badCt = CT_AND_TAG.clone();
        badCt[0] ^= 1;
        expectAuthFail(badCt, AAD);
        byte[] badTag = CT_AND_TAG.clone();
        badTag[badTag.length - 1] ^= 1;
        expectAuthFail(badTag, AAD);
        byte[] badAad = AAD.clone();
        badAad[0] ^= 1;
        expectAuthFail(CT_AND_TAG, badAad);
        expectAuthFail(new byte[8], AAD);
    }

    private static void expectAuthFail(byte[] ct, byte[] aad) throws Exception {
        try {
            ChaCha20Poly1305.decrypt(KEY, NONCE, ct, aad);
            fail("expected AuthException");
        } catch (ChaCha20Poly1305.AuthException expected) { }
    }

    @Test public void roundTripEmptyAndOddLengths() throws Exception {
        byte[] key = hex("000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f");
        byte[] nonce = hex("000000000000004a00000000");
        for (int len : new int[]{0, 1, 15, 16, 17, 63, 64, 65, 200}) {
            byte[] pt = new byte[len];
            for (int i = 0; i < len; i++) pt[i] = (byte) (i * 7 + 1);
            byte[] sealed = ChaCha20Poly1305.encrypt(key, nonce, pt, new byte[0]);
            assertArrayEquals(pt, ChaCha20Poly1305.decrypt(key, nonce, sealed, new byte[0]));
        }
    }
}
