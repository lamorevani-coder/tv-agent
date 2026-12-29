package org.tvagent.modules;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Plain-JVM tests (no Android, no Robolectric): RFC 8032 vectors plus
 *  tamper cases. Fixtures for the catalog-shaped message were produced
 *  by tools/sign_catalog.py, itself validated against RFC 8032. */
public class Ed25519VerifyTest {

    private static byte[] hex(String s) {
        byte[] out = new byte[s.length() / 2];
        for (int i = 0; i < out.length; i++)
            out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
        return out;
    }

    @Test public void rfc8032Vector1EmptyMessage() {
        byte[] pub = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        byte[] sig = hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
                + "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
        assertTrue(Ed25519Verify.verify(pub, new byte[0], sig));
        assertFalse(Ed25519Verify.verify(pub, new byte[]{42}, sig));
    }

    @Test public void crossCheckWithPythonReference() {
        // Signed by tools/sign_catalog.py (RFC 8032 reference implementation,
        // itself validated against RFC vector 1 above) with the RFC's second
        // test seed; message is 0xaf82. Guards Java/Python interop.
        byte[] pub = hex("3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c");
        byte[] sig = hex("ab13db465cd6652625c5a4d91d05a28b2981e90a7042ccac1d33d161831be561"
                + "e7af3691f8448e90765acab905474bf6b0d0aa68432aee2c68b56378c50d7e06");
        assertTrue(Ed25519Verify.verify(pub, new byte[]{(byte) 0xaf, (byte) 0x82}, sig));
        assertFalse(Ed25519Verify.verify(pub, new byte[]{(byte) 0xaf}, sig));
    }

    @Test public void rejectsTamperedSignatureAndKey() {
        byte[] pub = hex("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a");
        byte[] sig = hex("e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155"
                + "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b");
        byte[] badSig = sig.clone();
        badSig[10] ^= 1;
        assertFalse(Ed25519Verify.verify(pub, new byte[0], badSig));
        byte[] badPub = pub.clone();
        badPub[3] ^= 1;
        assertFalse(Ed25519Verify.verify(badPub, new byte[0], sig));
        assertFalse(Ed25519Verify.verify(pub, new byte[0], new byte[63]));
        assertFalse(Ed25519Verify.verify(new byte[31], new byte[0], sig));
        assertFalse(Ed25519Verify.verify(null, new byte[0], sig));
    }
}
