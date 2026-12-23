package org.tvagent;

import static org.junit.Assert.*;

import android.app.Activity;
import android.app.UiModeManager;
import android.content.res.Configuration;
import org.robolectric.shadows.ShadowBuild;
import android.app.AlertDialog;
import android.app.Application;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.os.Looper;
import android.provider.Settings;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowAlertDialog;
import org.robolectric.util.ReflectionHelpers;
import org.tvagent.modules.ModuleRegistry;
import org.tvagent.modules.home.HomeActivity;

import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, qualifiers="w960dp-h540dp-land-xhdpi")
public class A11yRepairTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private static final String ENABLED = "org.tvagent/.TvAccessibilityService";
    private long start;
    private JSONObject lost;

    @Before public void init() throws Exception {
        java.util.List<?> modules = ReflectionHelpers.getStaticField(ModuleRegistry.class,"MODULES");
        modules.clear();
        ReflectionHelpers.setStaticField(ModuleRegistry.class,"initialised",false);
        ReflectionHelpers.setStaticField(ModuleRegistry.class,"appContext",null);
        Prefs.save(app,"ws://127.0.0.1:1/ws","test","Test","offline");
        permission(ENABLED);
        lost = new JSONObject().put("service_connected",false).put("secure_enabled",true);
        arm(12_000);
    }

    private void arm(long age) throws Exception {
        start = System.currentTimeMillis()-age;
        JSONObject pre = new JSONObject().put("service_connected",true).put("secure_enabled",true);
        Prefs.saveA11yWatch(app,pre.toString(),BuildConfig.VERSION_CODE,start-5000);
        A11yHealth.startIfNeeded(app,start);
    }

    private void permission(String value) {
        Settings.Secure.putString(app.getContentResolver(),Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,value);
    }

    private void enableHome() {
        app.getSharedPreferences("module_home",Context.MODE_PRIVATE).edit().putBoolean("enabled",true).commit();
    }

    private static void idle(long ms) {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(ms,TimeUnit.MILLISECONDS);
    }

    @After public void close() {
        TvAccessibilityService.instance = null;
    }

    @Test public void noticesAreLocalOnceAndCancelOnBind() throws Exception {
        var notices = Shadows.shadowOf(app.getSystemService(NotificationManager.class));
        arm(3_000);
        A11yHealth.record(app,start,lost,false);
        idle(1);
        assertNull(notices.getNotification(A11yRepair.NOTICE));
        arm(12_000);
        A11yHealth.record(app,start,lost,false);
        idle(1);
        assertNotNull(notices.getNotification(A11yRepair.NOTICE).contentIntent);
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        A11yRepair.cancelNotice(app);
        A11yHealth.record(app,start,lost,true);
        idle(1);
        assertNull(notices.getNotification(A11yRepair.NOTICE));
        arm(22_000);
        A11yHealth.record(app,start,lost,false);
        idle(1);
        assertNotNull(notices.getNotification(A11yRepair.NOTICE));
        TvAccessibilityService.instance = new TvAccessibilityService();
        A11yHealth.onBound(app);
        idle(1);
        assertNull(notices.getNotification(A11yRepair.NOTICE));
    }

    @Test public void optOutOldTimeoutMissingBaselineAndRebindAreSilent() throws Exception {
        assertEquals(start,A11yRepair.session(app,System.currentTimeMillis()));
        assertEquals(0,A11yRepair.session(app,start+600_001));
        permission("org.example/.Other");
        assertEquals(0,A11yRepair.session(app,System.currentTimeMillis()));
        permission(ENABLED);
        TvAccessibilityService.instance = new TvAccessibilityService();
        assertEquals(0,A11yRepair.session(app,System.currentTimeMillis()));
        TvAccessibilityService.instance = null;
        Prefs.saveA11yWatch(app,"",BuildConfig.VERSION_CODE,0);
        A11yHealth.startIfNeeded(app,start);
        assertEquals(0,A11yRepair.session(app,System.currentTimeMillis()));
    }

    @Test public void promptDismissesWhenServiceConnectsWhileReadingIt() {
        enableHome();
        try (var c=Robolectric.buildActivity(HomeActivity.class).setup()) {
            c.windowFocusChanged(true);
            idle(10);
            AlertDialog d=ShadowAlertDialog.getLatestAlertDialog();
            assertNotNull(d);
            assertTrue(d.isShowing());
            assertTrue(d.getButton(AlertDialog.BUTTON_POSITIVE).isFocused());
            TvAccessibilityService.instance = new TvAccessibilityService();
            idle(600);
            assertFalse(d.isShowing());
            assertNull(Shadows.shadowOf(c.get()).getNextStartedActivity());
        }
    }

    @Test public void repairTripReturnsToEnabledHomeEvenBeforeServiceBinds() throws Exception {
        enableHome();
        A11yHealth.record(app,start,lost,true);
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = c.get();
            c.windowFocusChanged(true);
            idle(10);
            AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
            assertTrue(d.isShowing());
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            d.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            idle(5);
            ShadowActivity.IntentForResult target = Shadows.shadowOf(a).getNextStartedActivityForResult();
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS,target.intent.getAction());
            // Robolectric also enqueues this launch in the generic intent history.
            assertEquals(target.intent,Shadows.shadowOf(a).getNextStartedActivity());
            assertEquals(0,target.intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
            assertTrue(A11yRepair.settingsPending());
            assertTrue(A11yHealth.recoveryReport(app).getBoolean("repair_settings_opened"));
            c.windowFocusChanged(false);
            c.pause();
            a.onActivityResult(target.requestCode,Activity.RESULT_CANCELED,null);
            assertFalse(A11yRepair.settingsPending());
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            c.resume();
            c.windowFocusChanged(true);
            idle(10);
            Intent home=Shadows.shadowOf(a).getNextStartedActivity();
            assertEquals(HomeActivity.class.getName(),home.getComponent().getClassName());
            c.windowFocusChanged(false);
            c.windowFocusChanged(true);
            idle(10);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertFalse(d.isShowing());
            assertNull(TvAccessibilityService.instance);
            assertEquals(ENABLED,Settings.Secure.getString(app.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        }
    }

    @Test public void settingsReturnDoesNotActivateAnUnselectedLauncher() {
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = c.get();
            a.findViewById(R.id.a11yButton).performClick();
            ShadowActivity.IntentForResult target = Shadows.shadowOf(a).getNextStartedActivityForResult();
            assertEquals(target.intent,Shadows.shadowOf(a).getNextStartedActivity());
            c.pause();
            a.onActivityResult(target.requestCode,Activity.RESULT_CANCELED,null);
            c.resume();
            c.windowFocusChanged(true);
            idle(10);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertFalse(app.getSharedPreferences("module_home",Context.MODE_PRIVATE).getBoolean("enabled",false));
        }
    }

    @Test public void destroyedCallerCannotLeaveTheNextHomeWaitingForSettings() {
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            c.get().findViewById(R.id.a11yButton).performClick();
            assertTrue(A11yRepair.settingsPending());
        }
        assertFalse(A11yRepair.settingsPending());
    }

    @Test public void ordinaryVisitFromAgentStaysInAgentEvenWhenHomeEnabled() throws Exception {
        enableHome();
        arm(620_000);
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = c.get();
            a.findViewById(R.id.a11yButton).performClick();
            ShadowActivity.IntentForResult target = Shadows.shadowOf(a).getNextStartedActivityForResult();
            assertEquals(target.intent,Shadows.shadowOf(a).getNextStartedActivity());
            c.pause();
            a.onActivityResult(target.requestCode,Activity.RESULT_CANCELED,null);
            c.resume();
            c.windowFocusChanged(true);
            idle(10);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertFalse(A11yHealth.recoveryReport(app).getBoolean("repair_settings_opened"));
        }
    }

    private void television(String device) {
        ShadowBuild.setDevice(device);
        Shadows.shadowOf(app.getSystemService(UiModeManager.class))
                .setCurrentModeType(Configuration.UI_MODE_TYPE_TELEVISION);
    }

    @Test public void g05RepairUsesSystemPanelAndReturnsOnceAfterFocus() throws Exception {
        television("G05");
        enableHome();
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = c.get();
            c.windowFocusChanged(true);
            idle(10);
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            idle(5);
            var target = Shadows.shadowOf(a).getNextStartedActivityForResult();
            assertEquals(Settings.ACTION_SETTINGS,target.intent.getAction());
            assertEquals(0,target.intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
            assertEquals(target.intent,Shadows.shadowOf(a).getNextStartedActivity());
            assertEquals("settings",A11yRepair.tripReport().getString("route"));
            assertFalse(A11yRepair.tripReport().has("settings_event_at"));
            c.windowFocusChanged(false);
            c.pause();
            A11yRepair.settingsEvent("com.google.android.apps.tv.launcherx");
            assertFalse(A11yRepair.tripReport().has("settings_event_at"));
            A11yRepair.settingsEvent("com.android.tv.settings");
            assertTrue(A11yRepair.tripReport().has("settings_event_at"));
            assertFalse(A11yHealth.serviceConnected());
            a.onActivityResult(target.requestCode,Activity.RESULT_CANCELED,null);
            assertTrue(A11yRepair.tripReport().has("returned_at"));
            assertFalse(A11yRepair.settingsPending());
            c.resume();
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            c.windowFocusChanged(true);
            idle(10);
            assertEquals(HomeActivity.class.getName(),
                    Shadows.shadowOf(a).getNextStartedActivity().getComponent().getClassName());
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertEquals(ENABLED,Settings.Secure.getString(app.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        }
    }

    @Test public void g05OrdinaryTripWithNoWindowEventIsNotARepair() throws Exception {
        television("G05");
        enableHome();
        arm(620_000);
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a=c.get();
            a.findViewById(R.id.a11yButton).performClick();
            var target=Shadows.shadowOf(a).getNextStartedActivityForResult();
            assertEquals(Settings.ACTION_SETTINGS,target.intent.getAction());
            assertEquals(target.intent,Shadows.shadowOf(a).getNextStartedActivity());
            a.onActivityResult(target.requestCode,Activity.RESULT_CANCELED,null);
            A11yRepair.settingsEvent("com.android.tv.settings");
            assertFalse(A11yRepair.tripReport().has("settings_event_at"));
            assertFalse(A11yHealth.recoveryReport(app).getBoolean("repair_settings_opened"));
            c.windowFocusChanged(true);
            idle(10);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
        }
    }

    @Test public void otherTvKeepsTheDirectShortcut() {
        television("other");
        try (var c=Robolectric.buildActivity(MainActivity.class).setup()) {
            c.get().findViewById(R.id.a11yButton).performClick();
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS,
                    Shadows.shadowOf(c.get()).getNextStartedActivity().getAction());
        }
    }

    @Test public void g05HomeUsesTheSameSettingsRouteWithoutNewTask() throws Exception {
        television("G05");
        enableHome();
        arm(620_000);
        try (var c=Robolectric.buildActivity(HomeActivity.class).setup()) {
            A11yRepair repair=ReflectionHelpers.getField(c.get(),"repair");
            repair.openSettings();
            var target=Shadows.shadowOf(c.get()).getNextStartedActivityForResult();
            assertEquals(Settings.ACTION_SETTINGS,target.intent.getAction());
            assertEquals(0,target.intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK);
            repair.result(target.requestCode);
            assertFalse(A11yRepair.settingsPending());
        }
    }
}
