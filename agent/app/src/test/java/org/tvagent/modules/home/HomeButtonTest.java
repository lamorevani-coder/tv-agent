package org.tvagent.modules.home;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.util.ReflectionHelpers;
import org.tvagent.MainActivity;
import org.tvagent.Prefs;
import org.tvagent.R;
import org.tvagent.modules.ModuleRegistry;

import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, qualifiers="w960dp-h540dp-land-xhdpi", application=HomeButtonTest.TestApp.class)
public class HomeButtonTest {
    public static class TestApp extends Application {
        boolean reject;
        @Override public void startActivity(Intent intent) {
            if (reject && intent.getComponent() != null
                    && HomeActivity.class.getName().equals(intent.getComponent().getClassName()))
                throw new ActivityNotFoundException();
            super.startActivity(intent);
        }
    }

    private final TestApp app = (TestApp) RuntimeEnvironment.getApplication();
    private SharedPreferences prefs;

    @Before public void setUp() {
        // Robolectric replaces the application between cases while keeping
        // the process-wide module registry. Don't reuse another TV's prefs.
        java.util.List<?> modules = ReflectionHelpers.getStaticField(ModuleRegistry.class, "MODULES");
        modules.clear();
        ReflectionHelpers.setStaticField(ModuleRegistry.class, "initialised", false);
        ReflectionHelpers.setStaticField(ModuleRegistry.class, "appContext", null);
        // The relay is unreachable. The OS service is not bound in this test.
        Prefs.save(app, "ws://127.0.0.1:1/ws", "offline", "Test TV", "test-only");
        prefs = app.getSharedPreferences(HomeModule.PREFS, Context.MODE_PRIVATE);
        prefs.edit().clear().putString("local_pins", "['test.app']").commit();
    }

    private static void press(MainActivity activity, int key) {
        activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        activity.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private void assertOneHomeIntent() {
        Intent started = Shadows.shadowOf(app).getNextStartedActivity();
        assertNotNull(started);
        assertEquals(HomeActivity.class.getName(), started.getComponent().getClassName());
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
    }

    @Test public void firstOkEnablesAndOpensHomeOffline() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            HomeButton button = a.findViewById(R.id.homeButton);
            assertTrue(button.isShown());
            assertEquals("Включить EnterCord Home", button.getText().toString());
            assertTrue(button.isFocused());
            assertSame(button, a.findViewById(android.R.id.content).findFocus());
            assertFalse(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
            assertNull(Shadows.shadowOf(app).getNextStartedActivity());
            press(a, KeyEvent.KEYCODE_DPAD_CENTER);
            assertTrue(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
            assertOneHomeIntent();
            assertEquals("Открыть EnterCord Home", button.getText().toString());
            assertEquals("['test.app']", prefs.getString("local_pins", ""));
            assertEquals("test-only", Prefs.load(app).token);
        }
    }

    @Test public void alreadyEnabledOpensWithoutDisablingAndTracksChanges() throws Exception {
        ModuleRegistry.handle(app, "home.enable", new JSONObject());
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            HomeButton button = a.findViewById(R.id.homeButton);
            assertEquals("Открыть EnterCord Home", button.getText().toString());
            press(a, KeyEvent.KEYCODE_DPAD_CENTER);
            assertOneHomeIntent();
            assertTrue(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
            controller.pause();
            ModuleRegistry.handle(app, "home.disable", new JSONObject());
            controller.resume();
            assertEquals("Включить EnterCord Home", button.getText().toString());
            assertFalse(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
        }
    }

    @Test public void dpadCanLeaveButtonAndReturnWithoutTriggeringIt() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            HomeButton button = a.findViewById(R.id.homeButton);
            assertTrue(button.isFocused());
            assertSame(button, a.findViewById(android.R.id.content).findFocus());
            View next = button.focusSearch(View.FOCUS_DOWN);
            assertNotNull(next);
            assertTrue(next.requestFocus());
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(1100, TimeUnit.MILLISECONDS);
            assertSame(next, a.findViewById(android.R.id.content).findFocus());
            assertSame(button, next.focusSearch(View.FOCUS_UP));
            assertFalse(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
            assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        }
    }

    @Test public void failedOpenRestoresPreviousHomeSetting() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            HomeButton button = controller.get().findViewById(R.id.homeButton);
            app.reject = true;
            button.performClick();
            assertFalse(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
            assertEquals("Включить EnterCord Home", button.getText().toString());
            assertEquals(app.getString(R.string.home_open_failed), ShadowToast.getTextOfLatestToast());
            prefs.edit().putBoolean(HomeModule.KEY_ENABLED, true).commit();
            button.performClick();
            assertTrue(prefs.getBoolean(HomeModule.KEY_ENABLED, false));
            assertEquals("Открыть EnterCord Home", button.getText().toString());
        }
    }
}
