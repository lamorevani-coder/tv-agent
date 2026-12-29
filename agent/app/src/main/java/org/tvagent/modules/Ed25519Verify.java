package org.tvagent.modules;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.util.Arrays;

/** Pure-Java Ed25519 signature verification (RFC 8032), no dependencies.
 *
 *  Why vendored: the target device runs Android 11 (API 30), where
 *  java.security has no Ed25519 provider, and this project takes no
 *  third-party crypto libraries. Verification only (no signing), written
 *  from RFC 8032 section 5.1 using extended twisted-Edwards coordinates
 *  (Hisil et al. addition/doubling formulas for a = -1) over BigInteger.
 *  Validated against the RFC 8032 test vectors in Ed25519VerifyTest.
 *  Speed is irrelevant here: one catalog carries a handful of entries. */
public final class Ed25519Verify {
    private Ed25519Verify() { }

    private static final BigInteger Q =
            BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19));
    private static final BigInteger L = BigInteger.ONE.shiftLeft(252)
            .add(new BigInteger("27742317777372353535851937790883648493"));
    private static final BigInteger D = new BigInteger(
            "37095705934669439343138083508754565189542113879843219016388785533085940283555");
    private static final BigInteger I = new BigInteger(
            "19681161376707505956807079304988542015446066515923890162744021073123829784752");
    private static final BigInteger BX = new BigInteger(
            "15112221349535400772501151409588531511454012693041857206046113283949847762202");
    private static final BigInteger BY = new BigInteger(
            "46316835694926478169428394003475163141307993866256225615783033603165251855960");
    private static final BigInteger TWO = BigInteger.valueOf(2);

    /** Extended point {X, Y, Z, T} with x = X/Z, y = Y/Z, T = XY/Z. */
    private static BigInteger[] point(BigInteger x, BigInteger y) {
        return new BigInteger[]{x, y, BigInteger.ONE, x.multiply(y).mod(Q)};
    }

    private static BigInteger[] identity() {
        return new BigInteger[]{BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO};
    }

    private static BigInteger[] add(BigInteger[] p, BigInteger[] q) {
        BigInteger a = p[1].subtract(p[0]).multiply(q[1].subtract(q[0])).mod(Q);
        BigInteger b = p[1].add(p[0]).multiply(q[1].add(q[0])).mod(Q);
        BigInteger c = TWO.multiply(D).multiply(p[3]).multiply(q[3]).mod(Q);
        BigInteger d2 = TWO.multiply(p[2]).multiply(q[2]).mod(Q);
        BigInteger e = b.subtract(a);
        BigInteger f = d2.subtract(c);
        BigInteger g = d2.add(c);
        BigInteger h = b.add(a);
        return new BigInteger[]{e.multiply(f).mod(Q), g.multiply(h).mod(Q),
                f.multiply(g).mod(Q), e.multiply(h).mod(Q)};
    }

    private static BigInteger[] dbl(BigInteger[] p) {
        BigInteger a = p[0].multiply(p[0]).mod(Q);
        BigInteger b = p[1].multiply(p[1]).mod(Q);
        BigInteger c = TWO.multiply(p[2]).multiply(p[2]).mod(Q);
        BigInteger d = a.negate();
        BigInteger e = p[0].add(p[1]).multiply(p[0].add(p[1])).subtract(a).subtract(b).mod(Q);
        BigInteger g = d.add(b);
        BigInteger f = g.subtract(c);
        BigInteger h = d.subtract(b);
        return new BigInteger[]{e.multiply(f).mod(Q), g.multiply(h).mod(Q),
                f.multiply(g).mod(Q), e.multiply(h).mod(Q)};
    }

    private static BigInteger[] scalarmult(BigInteger[] p, BigInteger e) {
        BigInteger[] result = identity();
        BigInteger[] base = p;
        for (int i = 0; i < e.bitLength(); i++) {
            if (e.testBit(i)) result = add(result, base);
            base = dbl(base);
        }
        return result;
    }

    private static BigInteger decodeLE(byte[] bytes) {
        byte[] reversed = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) reversed[i] = bytes[bytes.length - 1 - i];
        return new BigInteger(1, reversed);
    }

    /** Recover x for a y with the requested sign bit; null when no root. */
    private static BigInteger xRecover(BigInteger y, boolean sign) {
        BigInteger y2 = y.multiply(y).mod(Q);
        BigInteger xx = y2.subtract(BigInteger.ONE)
                .multiply(y2.multiply(D).add(BigInteger.ONE).mod(Q).modInverse(Q)).mod(Q);
        BigInteger x = xx.modPow(Q.add(BigInteger.valueOf(3)).shiftRight(3), Q);
        if (!x.multiply(x).mod(Q).equals(xx)) {
            x = x.multiply(I).mod(Q);
            if (!x.multiply(x).mod(Q).equals(xx)) return null;
        }
        if (x.testBit(0) != sign) x = Q.subtract(x);
        return x;
    }

    private static BigInteger[] decodePoint(byte[] encoded) {
        if (encoded.length != 32) return null;
        boolean sign = (encoded[31] & 0x80) != 0;
        byte[] yBytes = encoded.clone();
        yBytes[31] &= 0x7f;
        // yBytes are little-endian; decodeLE expects the raw little-endian order.
        BigInteger y = decodeLE(yBytes);
        if (y.compareTo(Q) >= 0) return null;
        BigInteger x = xRecover(y, sign);
        if (x == null) return null;
        // On-curve check: -x^2 + y^2 == 1 + d x^2 y^2 (mod q).
        BigInteger x2 = x.multiply(x).mod(Q);
        BigInteger y2 = y.multiply(y).mod(Q);
        if (!y2.subtract(x2).subtract(BigInteger.ONE)
                .subtract(D.multiply(x2).multiply(y2)).mod(Q).equals(BigInteger.ZERO)) return null;
        return point(x, y);
    }

    private static boolean sameProjective(BigInteger[] p, BigInteger[] q) {
        return p[0].multiply(q[2]).mod(Q).equals(q[0].multiply(p[2]).mod(Q))
                && p[1].multiply(q[2]).mod(Q).equals(q[1].multiply(p[2]).mod(Q));
    }

    /** RFC 8032 verification: [S]B == R + [H(R,A,M)]A, cofactored-less
     *  (the strong equation used by the RFC reference verifier). */
    public static boolean verify(byte[] publicKey, byte[] message, byte[] signature) {
        try {
            if (publicKey == null || publicKey.length != 32
                    || signature == null || signature.length != 64 || message == null) return false;
            byte[] rEncoded = Arrays.copyOfRange(signature, 0, 32);
            BigInteger[] rPoint = decodePoint(rEncoded);
            BigInteger[] aPoint = decodePoint(publicKey);
            if (rPoint == null || aPoint == null) return false;
            BigInteger s = decodeLE(Arrays.copyOfRange(signature, 32, 64));
            if (s.compareTo(L) >= 0) return false;
            MessageDigest sha = MessageDigest.getInstance("SHA-512");
            sha.update(rEncoded);
            sha.update(publicKey);
            BigInteger k = decodeLE(sha.digest(message));
            BigInteger[] left = scalarmult(point(BX, BY), s);
            BigInteger[] right = add(rPoint, scalarmult(aPoint, k));
            return sameProjective(left, right);
        } catch (Exception e) {
            return false;
        }
    }
}
