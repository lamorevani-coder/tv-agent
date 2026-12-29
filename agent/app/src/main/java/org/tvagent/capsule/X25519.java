package org.tvagent.capsule;

import java.math.BigInteger;
import java.util.Arrays;

/** Pure-Java X25519 key agreement (RFC 7748), no dependencies.
 *
 *  Source: written from RFC 7748 sections 5 and 6.1 (the Montgomery
 *  ladder over Curve25519, p = 2^255 - 19, a24 = 121665). The RFC text
 *  is freely redistributable (IETF Trust Legal Provisions); this
 *  implementation is original code following that specification.
 *
 *  Why vendored: the target device runs Android 11 (API 30), where
 *  java.security has no X25519 provider this project can rely on, and
 *  the project takes no third-party crypto libraries. BigInteger
 *  arithmetic is used for clarity; speed is irrelevant here (one key
 *  agreement per capsule). Not constant-time — acceptable for this
 *  use: the private key never leaves the device, capsules are
 *  short-lived, and no signing oracle is exposed.
 *
 *  Validated against the RFC 7748 section 5.2 and 6.1 test vectors
 *  in X25519Test. */
public final class X25519 {
    private X25519() { }

    private static final BigInteger P =
            BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger A24 = BigInteger.valueOf(121665);
    private static final BigInteger ZERO = BigInteger.ZERO;
    private static final BigInteger ONE = BigInteger.ONE;

    /** The Curve25519 base point u = 9, little-endian encoded. */
    public static final byte[] BASE_POINT = encode(BigInteger.valueOf(9));

    private static BigInteger decodeLE(byte[] bytes) {
        byte[] reversed = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) reversed[i] = bytes[bytes.length - 1 - i];
        return new BigInteger(1, reversed);
    }

    private static byte[] encode(BigInteger v) {
        byte[] be = v.mod(P).toByteArray();
        byte[] out = new byte[32];
        for (int i = 0; i < be.length && i < 32; i++) out[i] = be[be.length - 1 - i];
        return out;
    }

    /** RFC 7748 section 5 scalar clamping, applied to a copy. */
    private static byte[] clamp(byte[] scalar) {
        byte[] k = scalar.clone();
        k[0] &= 248;
        k[31] &= 127;
        k[31] |= 64;
        return k;
    }

    /** Conditional swap of two field elements (value swap; see the
     *  class comment on timing). */
    private static BigInteger[] cswap(boolean swap, BigInteger a, BigInteger b) {
        return swap ? new BigInteger[]{b, a} : new BigInteger[]{a, b};
    }

    /** X25519(scalar, uCoordinate) per RFC 7748 section 5: the
     *  Montgomery ladder. Both inputs are 32-byte little-endian
     *  strings; the result is the 32-byte little-endian u-coordinate
     *  of the result point. For the received u-coordinate the most
     *  significant bit is masked, as the RFC requires for X25519. */
    public static byte[] x25519(byte[] scalar, byte[] uCoordinate) {
        if (scalar == null || scalar.length != 32
                || uCoordinate == null || uCoordinate.length != 32) {
            throw new IllegalArgumentException("x25519 inputs must be 32 bytes");
        }
        byte[] uBytes = uCoordinate.clone();
        uBytes[31] &= 127; // mask the top bit of the received u-coordinate
        BigInteger x1 = decodeLE(uBytes);
        BigInteger x2 = ONE, z2 = ZERO, x3 = x1, z3 = ONE;
        byte[] kBytes = clamp(scalar);
        // Scalar as bits t=254..0 (RFC 7748 decodeScalar25519 + ladder).
        BigInteger k = decodeLE(kBytes);
        boolean swap = false;
        for (int t = 254; t >= 0; t--) {
            boolean kt = k.testBit(t);
            swap ^= kt;
            BigInteger[] s;
            s = cswap(swap, x2, x3); x2 = s[0]; x3 = s[1];
            s = cswap(swap, z2, z3); z2 = s[0]; z3 = s[1];
            swap = kt;

            BigInteger a = x2.add(z2).mod(P);
            BigInteger aa = a.multiply(a).mod(P);
            BigInteger b = x2.subtract(z2).mod(P);
            BigInteger bb = b.multiply(b).mod(P);
            BigInteger e = aa.subtract(bb).mod(P);
            BigInteger c = x3.add(z3).mod(P);
            BigInteger d = x3.subtract(z3).mod(P);
            BigInteger da = d.multiply(a).mod(P);
            BigInteger cb = c.multiply(b).mod(P);
            BigInteger daPlusCb = da.add(cb).mod(P);
            BigInteger daMinusCb = da.subtract(cb).mod(P);
            x3 = daPlusCb.multiply(daPlusCb).mod(P);
            z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(P)).mod(P);
            x2 = aa.multiply(bb).mod(P);
            z2 = e.multiply(aa.add(A24.multiply(e)).mod(P)).mod(P);
        }
        BigInteger[] s;
        s = cswap(swap, x2, x3); x2 = s[0];
        s = cswap(swap, z2, z3); z2 = s[0];
        BigInteger result = x2.multiply(z2.modPow(P.subtract(BigInteger.valueOf(2)), P)).mod(P);
        return encode(result);
    }

    /** Convenience: the public key for a 32-byte private key. */
    public static byte[] publicKey(byte[] privateKey) {
        return x25519(privateKey, BASE_POINT);
    }

    /** True when a shared secret is all zero (a contributory-behaviour
     *  failure the peer could force with a low-order point). */
    public static boolean isAllZero(byte[] secret) {
        if (secret == null) return true;
        for (byte b : secret) if (b != 0) return false;
        return true;
    }

    static byte[] copy(byte[] in) { return in == null ? null : Arrays.copyOf(in, in.length); }
}
