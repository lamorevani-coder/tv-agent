package org.tvagent.modules;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;
import org.tvagent.PlayerActivity;
import org.tvagent.Prefs;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, qualifiers="w960dp-h540dp-land-xhdpi")
public class ModuleCatalogTest {
    private final Application ctx = RuntimeEnvironment.getApplication();
    private static final String ID = "shelf.sports";
    private static final String URL = "wss://example.test/ws";

    private void resetProcess() {
        List<?> modules = ReflectionHelpers.getStaticField(ModuleRegistry.class, "MODULES");
        modules.clear();
        ReflectionHelpers.setStaticField(ModuleRegistry.class, "initialised", false);
        ReflectionHelpers.setStaticField(ModuleRegistry.class, "appContext", null);
    }

    @Before public void reset() {
        resetProcess();
        for (String file : new String[]{"module_catalog_v1","module_home","module_media","module_seasonvar"})
            ctx.getSharedPreferences(file, Context.MODE_PRIVATE).edit().clear().commit();
        Prefs.save(ctx, URL, "test", "TV", "dummy");
    }

    private JSONObject row(int revision) throws Exception {
        return new JSONObject().put("id", ID).put("engine","shelf").put("revision",revision)
                .put("name","Спорт").put("description","Спортивные приложения")
                .put("packages",new JSONArray().put("org.example.player"));
    }

    private JSONObject packet(JSONObject... entries) throws Exception {
        JSONArray array = new JSONArray();
        for (JSONObject e : entries) array.put(e);
        String body = array.toString();
        byte[] raw = body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sum = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(raw))
            sum.append(String.format(java.util.Locale.ROOT,"%02x",b));
        return new JSONObject().put("v",1).put("body",body).put("sha256",sum.toString());
    }

    private void install(String id) { ModuleCatalog.install(ctx, ModuleCatalog.offers(ctx).get(id)); }

    @Test public void newServerIdNeedsLocalConsentAndSurvivesOffline() throws Exception {
        assertTrue(ModuleCatalog.receive(ctx, packet(row(1))));
        assertTrue(ModuleCatalog.selectedShelves(ctx).isEmpty());
        install(ID);
        assertEquals(1, ModuleCatalog.selectedShelves(ctx).size());
        assertFalse(ModuleRegistry.active(ctx).toString().contains(ID));
        ModuleRegistry.handle(ctx,"home.enable",new JSONObject());
        resetProcess();
        assertTrue(ModuleRegistry.active(ctx).toString().contains(ID));
        assertTrue(ModuleCatalog.receive(ctx, packet()));
        assertEquals(1, ModuleCatalog.selectedShelves(ctx).size());
        ModuleRegistry.handle(ctx, "home.disable", new JSONObject());
        assertFalse(ModuleRegistry.active(ctx).toString().contains(ID));
        ModuleCatalog.remove(ctx, ID);
        assertTrue(ModuleCatalog.installedShelves(ctx).isEmpty());
    }

    @Test public void updatesDoNotReactivateOrReplaceWithoutApproval() throws Exception {
        assertTrue(ModuleCatalog.receive(ctx, packet(row(1))));
        install(ID);
        ModuleCatalog.selectShelf(ctx, ID, false);
        assertTrue(ModuleCatalog.receive(ctx, packet(row(2))));
        assertEquals(1, ModuleCatalog.installed(ctx, ID).revision);
        install(ID);
        assertEquals(2, ModuleCatalog.installed(ctx, ID).revision);
        assertFalse(ModuleCatalog.selected(ctx, ID));
        assertFalse(ModuleCatalog.receive(ctx, packet(row(1))));
        assertFalse(ModuleCatalog.receive(ctx, packet(row(2).put("name", "Другое"))));
        assertEquals(2, ModuleCatalog.offers(ctx).get(ID).revision);
    }

    @Test public void invalidBatchesCannotReplaceCachedData() throws Exception {
        assertTrue(ModuleCatalog.receive(ctx, packet(row(1))));
        String good = ModuleCatalog.hash(ctx);
        for (JSONObject bad : new JSONObject[]{
                packet(row(2)).put("sha256","bad"), packet(row(2)).put("v",2),
                packet(row(2), row(2)), packet(row(2).put("enabled",true)),
                packet(row(2).put("engine","script")), packet(row(2).put("id","home")),
                packet(row(2).put("packages", new JSONArray().put("file:///data/local"))),
                packet(row(2).put("name","x".repeat(33000)))}) {
            assertFalse(ModuleCatalog.receive(ctx,bad));
            assertEquals(good,ModuleCatalog.hash(ctx));
        }
    }

    @Test public void newRelayCannotReuseOldOfferOrInstallWithoutWss() throws Exception {
        assertTrue(ModuleCatalog.receive(ctx, packet(row(1))));
        ModuleCatalog.Entry stale = ModuleCatalog.offers(ctx).get(ID);
        assertTrue(ModuleCatalog.receive(ctx, packet(row(2))));
        assertThrows(IllegalArgumentException.class, () -> ModuleCatalog.install(ctx, stale));
        Prefs.save(ctx, "ws://localhost/ws","test","TV","dummy");
        assertTrue(ModuleCatalog.offers(ctx).isEmpty());
        assertFalse(ModuleCatalog.receive(ctx,packet(row(3))));
        Prefs.save(ctx,URL,"another","TV","dummy");
        assertTrue(ModuleCatalog.offers(ctx).isEmpty());
    }

    @Test public void homeVersionChangesLabelsOnlyAfterApprovalAndKeepsFavorites() throws Exception {
        ctx.getSharedPreferences("module_home",0).edit().putString("local_pins","['my.app']").commit();
        JSONObject home = new JSONObject().put("id","home").put("engine","home").put("revision",3)
                .put("name","EnterCord Home").put("description","Описание")
                .put("labels",new JSONArray("['Любимые','Недавние','Приложения']"));
        assertTrue(ModuleCatalog.receive(ctx,packet(home)));
        assertNull(ModuleCatalog.homeLabels(ctx));
        install("home");
        assertEquals("Любимые",ModuleCatalog.homeLabels(ctx).getString(0));
        assertFalse(ModuleRegistry.active(ctx).toString().contains("home"));
        ModuleCatalog.remove(ctx,"home");
        assertNull(ModuleCatalog.homeLabels(ctx));
        assertEquals("['my.app']",ctx.getSharedPreferences("module_home",0).getString("local_pins",""));
    }

    @Test public void playerControlsAreIndependentOfPlaybackConsent() throws Exception {
        JSONObject player = new JSONObject().put("id","media").put("engine","media").put("revision",1)
                .put("name","Плеер").put("description","Управление с пульта").put("controls",true);
        assertTrue(ModuleCatalog.receive(ctx,packet(player)));
        assertFalse(ModuleCatalog.playerControls(ctx));
        install("media");
        assertTrue(ModuleCatalog.playerControls(ctx));
        assertFalse(ModuleRegistry.remote(ctx,"media.status", new JSONObject()).getBoolean("enabled"));
        ModuleCatalog.remove(ctx,"media");
        assertFalse(ModuleCatalog.playerControls(ctx));
    }

    @Test public void relayCannotActivateModulesOrBypassDisabledPlayer() throws Exception {
        for (String action : new String[]{"home.enable","home.show","media.enable","media.play",
                "seasonvar.enable","seasonvar.play"}) {
            assertThrows(Exception.class, () -> ModuleRegistry.remote(ctx,action,new JSONObject().put("url","test")));
        }
        assertNull(Shadows.shadowOf(ctx).getNextStartedActivity());
        JSONArray modules = ModuleRegistry.describe();
        assertEquals(3,modules.length());
        assertEquals("seasonvar",modules.getJSONObject(2).getString("id"));
        assertFalse(modules.getJSONObject(2).getBoolean("enabled"));
        ModuleRegistry.handle(ctx, "media.enable", new JSONObject());
        assertTrue(ModuleRegistry.remote(ctx,"media.play", new JSONObject().put("url","https://example.test/a"))
                .getBoolean("playing"));
        Intent i = Shadows.shadowOf(ctx).getNextStartedActivity();
        assertEquals(PlayerActivity.class.getName(),i.getComponent().getClassName());
        ModuleRegistry.handle(ctx,"media.disable",new JSONObject());
        resetProcess();
        assertFalse(ModuleRegistry.remote(ctx,"media.status", new JSONObject()).getBoolean("enabled"));
        try (var player = Robolectric.buildActivity(PlayerActivity.class, i).create()) {
            assertTrue(player.get().isFinishing());
        }
    }

    private void key(ModuleActivity a, int code) {
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code));
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    @Test public void remoteControlInstallsAndDisablesOnlySelectedRow() throws Exception {
        assertTrue(ModuleCatalog.receive(ctx, packet(row(1))));
        try (var c = Robolectric.buildActivity(ModuleActivity.class).setup()) {
            ModuleActivity a = c.get();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            View root = a.findViewById(android.R.id.content);
            LinearLayout list = ReflectionHelpers.getField(a,"list");
            assertEquals(4,list.getChildCount());
            assertEquals("home",root.findFocus().getTag());
            key(a, KeyEvent.KEYCODE_DPAD_DOWN);
            key(a, KeyEvent.KEYCODE_DPAD_DOWN);
            assertEquals("seasonvar",root.findFocus().getTag());
            key(a, KeyEvent.KEYCODE_DPAD_DOWN);
            assertEquals(ID,root.findFocus().getTag());
            key(a, KeyEvent.KEYCODE_DPAD_CENTER);
            assertTrue(((Button)root.findFocus()).getText().toString().contains("Добавить"));
            key(a, KeyEvent.KEYCODE_DPAD_CENTER);
            assertTrue(ModuleCatalog.selected(ctx,ID));
            assertEquals(ID,root.findFocus().getTag());
            key(a, KeyEvent.KEYCODE_DPAD_RIGHT);
            key(a, KeyEvent.KEYCODE_DPAD_CENTER);
            assertFalse(ModuleCatalog.selected(ctx,ID));
            assertFalse(ModuleRegistry.active(ctx).toString().contains("home"));
            assertNull(Shadows.shadowOf(ctx).getNextStartedActivity());
        }
    }
}
