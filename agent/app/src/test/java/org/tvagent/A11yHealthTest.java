package org.tvagent;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Intent;
import android.provider.Settings;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, qualifiers="w960dp-h540dp-land-xhdpi")
public class A11yHealthTest {
    private final Application app = RuntimeEnvironment.getApplication();
    private static final long ARMED = 1_000_000L;
    private static final long START = ARMED + 120_000L;

    private JSONObject health(boolean enabled, boolean bound, boolean readable) throws Exception {
        return new JSONObject().put("secure_enabled", enabled).put("service_connected", bound)
                .put("control_ok", readable);
    }

    @Before public void arm() throws Exception {
        Prefs.saveA11yWatch(app, health(true, true, true).toString(), BuildConfig.VERSION_CODE, ARMED);
    }

    @Test public void delayedInstallerDoesNotConsumeWatchAndRestartDoesNotExtendIt() throws Exception {
        assertEquals(START, A11yHealth.startIfNeeded(app, START));
        assertEquals(START, A11yHealth.startIfNeeded(app, START + 9000));
        JSONObject report = A11yHealth.recoveryReport(app);
        assertEquals(ARMED, report.getLong("armed_at"));
        assertEquals(START, report.getLong("started_at"));
        assertEquals("pending", report.getString("status"));
        assertFalse(report.has("finished_at"));
    }

    @Test public void lateControlRepairsTimeoutAndKeepsEvidence() throws Exception {
        A11yHealth.startIfNeeded(app, START);
        JSONObject down = health(true, false, false);
        A11yHealth.record(app, START, down, true);
        assertEquals("enabled_not_connected", Prefs.a11yWatchStatus(app));
        A11yHealth.observe(app, health(true, true, false));
        assertEquals("enabled_not_connected", Prefs.a11yWatchStatus(app));
        A11yHealth.observe(app, health(true, true, true));
        A11yHealth.record(app, START, down, true);
        JSONObject report = A11yHealth.recoveryReport(app);
        assertEquals("recovered", report.getString("status"));
        assertEquals("enabled_not_connected", report.getString("timeout_status"));
        assertTrue(report.getLong("timeout_at") > 0);
        assertTrue(report.getJSONObject("last_check").getBoolean("control_ok"));
        assertTrue(report.getJSONObject("pre_update").getBoolean("service_connected"));
    }

    @Test public void capabilitiesRepairsTimeoutOnlyAfterARealWindowRead() throws Exception {
        A11yHealth.startIfNeeded(app, START);
        A11yHealth.record(app, START, health(true, false, false), true);
        TvAccessibilityService old = TvAccessibilityService.instance;
        boolean[] readable = {false};
        try {
            TvAccessibilityService.instance = new TvAccessibilityService() {
                @Override public AccessibilityNodeInfo getRootInActiveWindow() {
                    return readable[0] ? AccessibilityNodeInfo.obtain() : null;
                }
            };
            JSONObject initial = Capabilities.collect(app);
            assertTrue(initial.getJSONObject("a11y").getBoolean("service_connected"));
            assertFalse(initial.getJSONObject("a11y").getBoolean("control_ok"));
            assertEquals("enabled_not_connected", initial.getJSONObject("a11y_recovery").getString("status"));
            readable[0] = true;
            JSONObject caps = Capabilities.collect(app);
            assertTrue(caps.getJSONObject("a11y").getBoolean("control_ok"));
            assertEquals("recovered", caps.getJSONObject("a11y_recovery").getString("status"));
        } finally {
            TvAccessibilityService.instance = old;
        }
    }

    @Test public void successCannotBeOverwrittenByALaterMissingRoot() throws Exception {
        A11yHealth.startIfNeeded(app, START);
        A11yHealth.record(app, START, health(true, true, true), false);
        A11yHealth.record(app, START, health(true, true, false), false);
        A11yHealth.record(app, START, health(true, false, false), true);
        assertEquals("recovered", Prefs.a11yWatchStatus(app));
        assertEquals(0, Prefs.a11yWatchTimeoutAt(app));
        assertEquals(0, A11yHealth.startIfNeeded(app, START + 2000));
    }

    @Test public void delayedCallbackCannotWriteIntoANewerInstallerSession() throws Exception {
        A11yHealth.startIfNeeded(app, START);
        A11yHealth.armWatch(app, BuildConfig.VERSION_CODE + 1);
        A11yHealth.record(app, START, health(true, true, true), true);
        A11yHealth.observe(app, health(true, true, true));
        assertEquals("armed", Prefs.a11yWatchStatus(app));
        assertEquals(0, A11yHealth.startIfNeeded(app, START + 6000));
        assertEquals(0, Prefs.a11yWatchFinishedAt(app));
        assertEquals(0, Prefs.a11yWatchTimeoutAt(app));
    }

    @Test public void disconnectedDisabledAndTemporarilyUnreadableHaveDifferentAdvice() throws Exception {
        A11yHealth.startIfNeeded(app, START);
        JSONObject report = A11yHealth.recoveryReport(app);
        assertEquals(R.string.a11y_wait, MainActivity.accessibilityHint(
                health(true,false,false), report, START + 100));
        assertEquals(R.string.a11y_reconnect, MainActivity.accessibilityHint(
                health(true,false,false), report, START + 12_000));
        assertEquals(R.string.a11y_enable, MainActivity.accessibilityHint(
                health(false,false,false), report, START + 12_000));
        assertEquals(0, MainActivity.accessibilityHint(health(true,true,false), report, START + 12_000));
        assertEquals(0, MainActivity.accessibilityHint(health(true,true,true), report, START + 12_000));
    }

    @Test public void settingsShortcutIsReachableWithoutServiceAndDoesNotToggleIt() {
        Prefs.save(app, "ws://127.0.0.1:1/ws", "offline", "Test TV", "test-only");
        String services = "org.tvagent/.TvAccessibilityService";
        Settings.Secure.putString(app.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, services);
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            MainActivity a = controller.get();
            View home = a.findViewById(R.id.homeButton);
            View settings = a.findViewById(R.id.a11yButton);
            assertSame(settings, home.focusSearch(View.FOCUS_DOWN));
            assertTrue(a.findViewById(R.id.a11yHint).isShown());
            assertTrue(settings.performClick());
            Intent target = Shadows.shadowOf(a).getNextStartedActivity();
            assertEquals(Settings.ACTION_ACCESSIBILITY_SETTINGS, target.getAction());
            assertEquals(services, Settings.Secure.getString(app.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES));
        }
    }
}
