package org.tvagent.modules;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.tvagent.Prefs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Receive-level signature gate (0.3.4). The cryptographic gate itself is
 *  covered by the plain-JVM CatalogSignatureTest; here we only check the
 *  wiring: a packet with signature fields that do not verify is rejected
 *  atomically, partial signature fields are rejected, and the legacy
 *  unsigned path still works before any signed catalog was accepted. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class ModuleCatalogSignedTest {
    private final Application ctx = RuntimeEnvironment.getApplication();
    private static final String URL = "wss://example.test/ws";

    @Before public void reset() {
        for (String file : new String[]{"module_catalog_v1", "module_home", "module_media"})
            ctx.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit();
        Prefs.save(ctx, URL, "test", "TV", "dummy");
    }

    private JSONObject packet(JSONArray entries, boolean signed) throws Exception {
        String body = entries.toString();
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sum = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(raw))
            sum.append(String.format(java.util.Locale.ROOT, "%02x", b));
        JSONObject p = new JSONObject().put("v", 1).put("body", body).put("sha256", sum.toString());
        if (signed) {
            JSONArray sigs = new JSONArray();
            for (int i = 0; i < entries.length(); i++) sigs.put("AAAA");
            p.put("catalog_version", 1)
             .put("key_id", CatalogSignature.KEY_ID)
             .put("sigs", sigs);
        }
        return p;
    }

    private JSONArray homeEntry() throws Exception {
        return new JSONArray().put(new JSONObject()
                .put("id", "home").put("engine", "home").put("revision", 1)
                .put("name", "Home").put("description", "Home screen")
                .put("labels", new JSONArray().put("A").put("B").put("C")));
    }

    @Test public void bogusSignatureRejectedAtomically() throws Exception {
        assertFalse(ModuleCatalog.receive(ctx, packet(homeEntry(), true)));
        assertTrue(ModuleCatalog.offers(ctx).isEmpty());
        assertEquals(0, ModuleCatalog.acceptedVersion(ctx));
    }

    @Test public void partialSignatureFieldsRejected() throws Exception {
        JSONObject p = packet(homeEntry(), false);
        p.put("catalog_version", 1);
        assertFalse(ModuleCatalog.receive(ctx, p));
        assertTrue(ModuleCatalog.offers(ctx).isEmpty());
    }

    @Test public void unsignedStillWorksBeforeAnySignedCatalog() throws Exception {
        assertTrue(ModuleCatalog.receive(ctx, packet(homeEntry(), false)));
        assertTrue(ModuleCatalog.offers(ctx).containsKey("home"));
        assertEquals(0, ModuleCatalog.acceptedVersion(ctx));
    }
}
