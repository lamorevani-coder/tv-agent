package org.tvagent.modules.home;

import static org.junit.Assert.*;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;

@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner.class)
@Config(sdk=30,qualifiers="w960dp-h540dp-land-xhdpi")
public class WinterAlbumTest {
    private final Context app = RuntimeEnvironment.getApplication();
    private final SharedPreferences p = app.getSharedPreferences(HomeModule.PREFS,0);
    private byte[] resource(String name,int max) throws IOException {
        byte[] raw=Files.readAllBytes(new File(System.getProperty("tvagent.winterDir"),name).toPath());
        assertTrue(raw.length<=max);
        return raw;
    }

    @Test public void brokenImageIsRejectedAndRetryReusesVerifiedFiles() throws Exception {
        p.edit().clear().commit();
        AtomicInteger last = new AtomicInteger();
        assertThrows(IOException.class, () -> WinterAlbum.install(app,p,(name,max) -> {
            byte[] data=resource(name,max);
            if ("snow_03.webp".equals(name)) data[16]^=1;
            return data;
        },last::set));
        assertNull(WinterAlbum.local(app,p));
        assertEquals(2,last.get());
        AtomicInteger requests = new AtomicInteger();
        WinterAlbum album=WinterAlbum.install(app,p,(name,max) -> {
            requests.incrementAndGet();
            return resource(name,max);
        },last::set);
        assertEquals(19,requests.get());
        assertEquals(20,last.get());
        assertEquals("Северный экспресс",album.title(1));
        assertEquals("Обсерватория",WinterAlbum.local(app,p).title(20));
        assertEquals(20,WinterGallery.wrap(0,-1));
        assertEquals(0,WinterGallery.wrap(20,1));
        assertThrows(Exception.class,() -> WinterAlbum.install(app,p,(n,m)->new byte[0],last::set));
        assertEquals(album.title(10),WinterAlbum.local(app,p).title(10));
    }

    @Test public void timerStopsDuringPauseAndPreviewAndBackRestoresChoice() throws Exception {
        WinterAlbum.install(app,p,this::resource,n -> {});
        p.edit().putBoolean(HomeModule.KEY_ENABLED,true).putInt(WinterGallery.MODE,Snowfall.STILL)
                .putInt(WinterGallery.INDEX,20).putInt(WinterGallery.INTERVAL,1).commit();
        try (var c=Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a=c.get();
            WinterGallery gallery=ReflectionHelpers.getField(a,"gallery");
            c.windowFocusChanged(true);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(61,TimeUnit.SECONDS);
            assertEquals(0,p.getInt(WinterGallery.INDEX,-1));
            c.pause();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(125,TimeUnit.SECONDS);
            assertEquals(0,p.getInt(WinterGallery.INDEX,-1));
            c.resume();
            c.windowFocusChanged(true);
            gallery.menu();
            ShadowAlertDialog.getLatestAlertDialog().getListView().performItemClick(null,0,0);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(gallery.browsing());
            press(a,KeyEvent.KEYCODE_MENU);
            press(a,KeyEvent.KEYCODE_1);
            assertTrue((boolean)ReflectionHelpers.getField(a,"ambient"));
            assertTrue(gallery.browsing());
            press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(61,TimeUnit.SECONDS);
            assertEquals(0,p.getInt(WinterGallery.INDEX,-1));
            press(a,KeyEvent.KEYCODE_BACK);
            assertFalse(gallery.browsing());
            assertEquals(0,p.getInt(WinterGallery.INDEX,-1));
            gallery.menu();
            ShadowAlertDialog.getLatestAlertDialog().getListView().performItemClick(null,0,0);
            press(a,KeyEvent.KEYCODE_DPAD_LEFT);
            press(a,KeyEvent.KEYCODE_DPAD_CENTER);
            assertEquals(20,p.getInt(WinterGallery.INDEX,-1));
            assertEquals(0,p.getInt(WinterGallery.INTERVAL,-1));
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
        }
    }

    private void press(HomeActivity a, int key) {
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,key));
        a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,key));
    }
}
