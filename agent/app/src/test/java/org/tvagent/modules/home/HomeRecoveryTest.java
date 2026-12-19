package org.tvagent.modules.home;

import static org.junit.Assert.*;

import android.app.Application;
import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Looper;
import android.view.KeyEvent;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, manifest=Config.NONE, qualifiers="w960dp-h540dp-land-xhdpi")
public class HomeRecoveryTest {
    private static final String STOCK = "com.google.android.apps.tv.launcherx";
    private final Application app = RuntimeEnvironment.getApplication();
    private HomeModule module;
    private String root;
    private boolean delay;
    private Consumer<String> response;
    private int reads;

    @Before public void init() throws Exception {
        module = new HomeModule(app) {
            @Override boolean isSystemHome(String pkg) { return STOCK.equals(pkg); }
            @Override void inspectWindow(Consumer<String> result) {
                reads++;
                if (delay) response = result;
                else result.accept(root);
            }
        };
        module.handle("home.enable", new JSONObject());
        idle(1);
        assertTrue(module.canShow());
    }

    private static void idle(long ms) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS);
    }

    private void send(String action) {
        app.sendBroadcast(new Intent(action).putExtra("reason", "homekey"));
        idle(1);
    }

    private boolean key(int action) {
        return module.onKeyEvent(new KeyEvent(action, KeyEvent.KEYCODE_HOME));
    }

    private void launched() {
        Intent started = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(HomeActivity.class.getName(), started.getComponent().getClassName());
        assertTrue((started.getFlags() & Intent.FLAG_ACTIVITY_NO_ANIMATION) != 0);
    }

    private void quiet() { assertNull(Shadows.shadowOf(app).getNextStartedActivity()); }

    @Test public void factoryWindowIsNotADuplicateOfFirstHome() {
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        send(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        assertTrue(key(KeyEvent.ACTION_UP));
        quiet();
        idle(35);
        assertTrue(module.onWindowForeground(STOCK));
        launched();
        assertFalse(module.onWindowForeground(STOCK));
        quiet();
    }

    @Test public void bareBroadcastThenFactoryWindowStillRecovers() {
        send(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        launched();
        assertTrue(module.onWindowForeground(STOCK));
        launched();
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        assertTrue(key(KeyEvent.ACTION_UP));
        quiet();
    }

    @Test public void dreamOverHomeResumesWithoutASecondKey() throws Exception {
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            controller.windowFocusChanged(false);
            assertTrue(HomeActivity.visible());
            assertFalse(HomeActivity.focused());
            send(Intent.ACTION_DREAMING_STARTED);
            assertTrue(module.handle("home.status", new JSONObject()).getBoolean("dreaming"));
            assertFalse(module.onWindowForeground(STOCK));
            quiet();
            send(Intent.ACTION_DREAMING_STOPPED);
            launched();
            controller.windowFocusChanged(true);
            assertTrue(module.handle("home.status", new JSONObject()).getBoolean("focused"));
            root = STOCK; // stale root may outlive the transition
            idle(1600);
            quiet();
            assertEquals(0, reads);
        }
    }

    @Test public void pressInsideDreamRetriedOnlyAfterDismissal() {
        send(Intent.ACTION_DREAMING_STARTED);
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        root = STOCK;
        idle(200);
        quiet();
        send(Intent.ACTION_DREAMING_STOPPED);
        launched();
        assertTrue(key(KeyEvent.ACTION_UP));
        quiet();
        module.onWindowForeground("video.player");
        idle(2000);
        quiet();
    }

    @Test public void launcherBehindDreamIsVerifiedAtExitEvenIfHomeAlreadyPaused() {
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            send(Intent.ACTION_DREAMING_STARTED);
            controller.pause();
            assertFalse(module.onWindowForeground(STOCK));
            root = STOCK;
            quiet();
            send(Intent.ACTION_DREAMING_STOPPED);
            assertEquals(1, reads);
            launched();
            quiet();
        }
    }

    @Test public void staleLauncherBehindDreamDoesNotOverrideCurrentApp() {
        send(Intent.ACTION_DREAMING_STARTED);
        assertFalse(module.onWindowForeground(STOCK));
        root = "com.android.tv.settings";
        send(Intent.ACTION_DREAMING_STOPPED);
        idle(1500);
        assertEquals(1, reads);
        quiet();
    }

    @Test public void dialogOrKeyCannotBringALockedDeviceToHome() {
        send(Intent.ACTION_DREAMING_STARTED);
        send(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        launched();
        Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        send(Intent.ACTION_DREAMING_STOPPED);
        assertFalse(key(KeyEvent.ACTION_UP));
        idle(1500);
        quiet();
    }

    @Test public void lostDownCanRecoverAtWakeOnly() {
        assertFalse(key(KeyEvent.ACTION_UP));
        send(Intent.ACTION_DREAMING_STARTED);
        send(Intent.ACTION_DREAMING_STOPPED);
        assertTrue(key(KeyEvent.ACTION_UP));
        launched();
        idle(500);
        assertFalse(key(KeyEvent.ACTION_UP));
        quiet();
    }

    @Test public void wakingMovieOrSettingsDoesNotLaunchHome() {
        send(Intent.ACTION_DREAMING_STARTED);
        root = "video.player";
        send(Intent.ACTION_DREAMING_STOPPED);
        idle(1500);
        assertEquals(0, reads);
        assertFalse(module.onWindowForeground("com.android.tv.settings"));
        assertFalse(module.onWindowForeground("third.party.launcher"));
        quiet();
        root = "com.android.tv.settings";
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        idle(1500);
        assertEquals(1, reads);
        quiet();
    }

    @Test public void missingWindowEventRecoversOnlyOnVerifiedStockAndStops() throws Exception {
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        idle(175); // no root is not permission to relaunch
        quiet();
        root = STOCK;
        idle(300);
        launched();
        idle(5000);
        launched();
        quiet();
        assertEquals(3, reads);
        assertEquals(2, module.handle("home.status",new JSONObject()).getInt("diag_home_corrections"));
    }

    @Test public void repeatedStockEventsCannotLoop() {
        for (int i=0; i<30; i++) {
            module.onWindowForeground(STOCK);
            idle(110);
        }
        launched(); launched(); launched(); quiet();
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
    }

    @Test public void staleProbeCannotStealFocusAndNextProbeStillWorks() {
        delay = true;
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        idle(150);
        response.accept(STOCK);
        module.onWindowForeground("video.player");
        idle(1500);
        quiet();
        root = STOCK;
        delay = false;
        assertTrue(key(KeyEvent.ACTION_DOWN));
        launched();
        idle(150);
        launched();
    }

    @Test public void disableAndScreenOffCancelPendingRecovery() throws Exception {
        root = STOCK;
        send(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        launched();
        send(Intent.ACTION_SCREEN_OFF);
        idle(1400);
        quiet();
        send(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        launched();
        module.handle("home.disable",new JSONObject());
        idle(1500);
        assertFalse(key(KeyEvent.ACTION_DOWN));
        assertFalse(module.onWindowForeground(STOCK));
        quiet();
        assertEquals(0, reads);
    }

    @Test public void lockedScreenNeverConsumesHome() {
        Shadows.shadowOf(app.getSystemService(KeyguardManager.class)).setKeyguardLocked(true);
        assertFalse(key(KeyEvent.ACTION_DOWN));
        assertFalse(key(KeyEvent.ACTION_UP));
        assertFalse(module.onWindowForeground(STOCK));
        send(Intent.ACTION_CLOSE_SYSTEM_DIALOGS);
        quiet();
    }
}
