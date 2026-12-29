package org.tvagent.modules;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Plain-JVM tests for the catalog signature gate. Fixtures were signed
 *  by tools/sign_catalog.py with a throwaway test keypair (seed 01..20),
 *  never with the production key. */
public class CatalogSignatureTest {
    private static final byte[] PUB = CatalogSignature.hex(
            "79b5562e8fe654f94078b112e8a98ba7901f853ae695bed7e0e3910bad049664");
    private static final String KEY_ID = "ed25519-65b60673d6ed884b";
    private static final String BODY =
            "[{\"controls\":true,\"description\":\"Player\",\"engine\":\"media\",\"id\":\"media\",\"name\":\"Player\",\"revision\":1},"
            + "{\"description\":\"Home\",\"engine\":\"home\",\"id\":\"home\",\"labels\":[\"A\",\"B\",\"C\"],\"name\":\"Home\",\"revision\":2}]";
    private static final String BODY_SHA =
            "9e2a86f259301793e89ac488b60016e97e7139d100d2d51a46f01b6a08217271";
    private static final List<String> SIGS_V3 = Arrays.asList(
            "yprTdojML4R2OSKa5tbfl66vWto0+SOVHgqiAN3QTuhvtPr3fDa5U4DxRlzSHvu9z/pO8HaSRiB3mL65NeqZBw==",
            "aZsqiuSX55plDQXJFqXcrSElTSwWBpYyM4CYdgDTI8G/pKza0kGKZe1PtiQY4HlOmQ3LXff9RdZSNQWmeDRLDg==");
    private static final List<String> SIGS_V4 = Arrays.asList(
            "HDmD86+CkCuiHbiEMj5Gh+WqmXJ2JEDDcUTgT+Cyy0JDptNl/BilKVYcmmt4Ov5mcOZTIRdoTnLuT+it+NCCCQ==",
            "30K63HVDIjMuos3Own3hRj71xkVSxeRpKIsS5y6Gdtwlb0XC+bih2qaNabPNAn5Kt+piOGk6Lst7GvdRLRSDDQ==");
    private static final String TAMPERED_BODY =
            "[{\"controls\":true,\"description\":\"Player\",\"engine\":\"media\",\"id\":\"media\",\"name\":\"Player\",\"revision\":1},"
            + "{\"description\":\"Home\",\"engine\":\"home\",\"id\":\"home\",\"labels\":[\"A\",\"B\",\"C\"],\"name\":\"Home\",\"revision\":9}]";
    private static final String TAMPERED_SHA =
            "be4449c65ffd4c8460faae517995c7ca1960924d2381bfc32594692095c8f01c";

    private CatalogSignature.Result check(String body, String sha, int version, String keyId,
                                          List<String> sigs, int acceptedVersion, String acceptedSha) {
        return CatalogSignature.check(PUB, KEY_ID, body, sha, version, keyId, sigs,
                acceptedVersion, acceptedSha);
    }

    @Test public void validSignatureAccepted() {
        assertEquals(CatalogSignature.Result.ACCEPT,
                check(BODY, BODY_SHA, 3, KEY_ID, SIGS_V3, 0, ""));
        assertEquals(CatalogSignature.Result.ACCEPT,
                check(BODY, BODY_SHA, 4, KEY_ID, SIGS_V4, 3, BODY_SHA));
    }

    @Test public void sameVersionSameBodyIsNoop() {
        assertEquals(CatalogSignature.Result.NOOP,
                check(BODY, BODY_SHA, 3, KEY_ID, SIGS_V3, 3, BODY_SHA));
    }

    @Test public void rollbackRejected() {
        assertEquals(CatalogSignature.Result.REJECT,
                check(BODY, BODY_SHA, 3, KEY_ID, SIGS_V3, 4, BODY_SHA));
    }

    @Test public void sameVersionDifferentBodyRejected() {
        assertEquals(CatalogSignature.Result.REJECT,
                check(TAMPERED_BODY, TAMPERED_SHA, 3, KEY_ID, SIGS_V3, 3, BODY_SHA));
    }

    @Test public void tamperedBodyRejected() {
        assertEquals(CatalogSignature.Result.REJECT,
                check(TAMPERED_BODY, TAMPERED_SHA, 4, KEY_ID, SIGS_V4, 0, ""));
    }

    @Test public void wrongKeyAndMissingPiecesRejected() {
        assertEquals(CatalogSignature.Result.REJECT,
                check(BODY, BODY_SHA, 3, "ed25519-0000000000000000", SIGS_V3, 0, ""));
        assertEquals(CatalogSignature.Result.REJECT,
                check(BODY, BODY_SHA, 3, KEY_ID, SIGS_V3.subList(0, 1), 0, ""));
        assertEquals(CatalogSignature.Result.REJECT,
                check(BODY, BODY_SHA, 3, KEY_ID,
                        Arrays.asList("AAAA", SIGS_V3.get(1)), 0, ""));
        assertEquals(CatalogSignature.Result.REJECT,
                check(BODY, "0".repeat(64), 3, KEY_ID, SIGS_V3, 0, ""));
        assertEquals(CatalogSignature.Result.REJECT,
                check(BODY, BODY_SHA, 0, KEY_ID, Collections.emptyList(), 0, ""));
    }

    @Test public void splitKeepsEntryBytesExact() throws Exception {
        List<String> entries = JsonArraySplit.split(BODY);
        assertEquals(2, entries.size());
        assertEquals(BODY, "[" + String.join(",", entries) + "]");
        assertEquals(0, JsonArraySplit.split("[]").size());
        assertEquals(Arrays.asList("{\"a\":\"x,y]}\"}"),
                JsonArraySplit.split("[{\"a\":\"x,y]}\"}]"));
    }
}
