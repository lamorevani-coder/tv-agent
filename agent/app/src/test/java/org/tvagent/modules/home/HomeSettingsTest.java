package org.tvagent.modules.home;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;

import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;

import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Reproduce a system package that hosts both Settings and a fallback HOME
 * activity. Exercise the real package classifier, including delayed probes. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, manifest=Config.NONE)
public class HomeSettingsTest {
    private static final String STOCK = "com.google.android.apps.tv.launcherx";
    private static final String SETTINGS = "com.android.tv.settings";
    private final Application app = RuntimeEnvironment.getApplication();
    private HomeModule module;
    private String root;

    private void register(String pkg, boolean settings, int priority) {
        ShadowPackageManager pm = Shadows.shadowOf(app.getPackageManager());
        PackageInfo info = new PackageInfo();
        info.packageName = pkg;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = pkg;
        info.applicationInfo.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
        info.applicationInfo.enabled = true;
        ActivityInfo activity = new ActivityInfo();
        activity.packageName = pkg;
        activity.applicationInfo = info.applicationInfo;
        activity.enabled = activity.exported = true;
        activity.name = pkg + (settings ? ".FallbackHome" : ".Main");
        ActivityInfo panel = new ActivityInfo(activity);
        panel.name = pkg + ".Settings";
        info.activities = new ActivityInfo[]{activity, panel};
        pm.installPackage(info);
        ResolveInfo home = new ResolveInfo();
        home.activityInfo = activity;
        home.priority = priority;
        home.filter = new IntentFilter(Intent.ACTION_MAIN);
        home.filter.addCategory(Intent.CATEGORY_HOME);
        pm.addResolveInfoForIntent(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), home);
        if (settings) {
            ResolveInfo target = new ResolveInfo();
            target.activityInfo = panel;
            target.filter = new IntentFilter(Settings.ACTION_SETTINGS);
            pm.addResolveInfoForIntent(new Intent(Settings.ACTION_SETTINGS), target);
        }
    }

    @Before public void init() throws Exception {
        register(SETTINGS, true, -1000);
        register("vendor.control.panel", true, 0);
        register("com.tcl.settings", false, 0);
        register(STOCK, false, 0);
        module = new HomeModule(app) {
            @Override void inspectWindow(Consumer<String> result) { result.accept(root); }
            @Override boolean canInspectWindow() { return root != null; }
        };
        module.handle("home.enable", new JSONObject());
    }

    private Intent next() { return Shadows.shadowOf(app).getNextStartedActivity(); }

    @Test public void settingsWindowsNeverCountAsHomeEvenWhenListedAsHome() throws Exception {
        assertTrue(module.isSystemHome(STOCK));
        for (String pkg : new String[]{SETTINGS, "vendor.control.panel", "com.tcl.settings"}) {
            assertFalse(pkg, module.onWindowForeground(pkg));
            assertFalse(pkg, module.isSystemHome(pkg));
        }
        assertEquals(0, module.handle("home.status", new JSONObject()).getInt("diag_bounces"));
        assertNull(next());
        root = STOCK;
        assertFalse(module.onWindowForeground(STOCK));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(HomeActivity.class.getName(), next().getComponent().getClassName());
    }

    @Test public void delayedStockOrDialogEventsDuringManualRebindRespectSettings() {
        root = SETTINGS;
        module.onWindowForeground(SETTINGS);
        module.onAccessibilityConnected();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertFalse(module.onWindowForeground(STOCK));
        app.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).putExtra("reason","homekey"));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS);
        assertNull(next());
        root = STOCK;
        module.onWindowForeground(STOCK);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(HomeActivity.class.getName(), next().getComponent().getClassName());
        assertNull(next());
    }

    @Test public void whileUnboundAnExplicitHomeSignalStillWorksButASpuriousWindowCannotLaunch() {
        module.onWindowForeground(SETTINGS);
        root = null;
        module.onWindowForeground(STOCK);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS);
        assertNull(next());
        app.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).putExtra("reason","recentapps"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertNull(next());
        app.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).putExtra("reason","homekey"));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(HomeActivity.class.getName(), next().getComponent().getClassName());
        assertNull(next());
    }

    @Test public void accessibilitySettingsOnlyPackageIsNotALauncher() {
        String vendor = "vendor.special.panel";
        register(vendor,false,0);
        ResolveInfo target = new ResolveInfo();
        Intent settings = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        target.activityInfo = new ActivityInfo();
        target.activityInfo.packageName = vendor;
        target.activityInfo.name = vendor + ".Special";
        target.activityInfo.applicationInfo = new ApplicationInfo();
        target.activityInfo.applicationInfo.packageName = vendor;
        target.activityInfo.applicationInfo.flags = ApplicationInfo.FLAG_SYSTEM | ApplicationInfo.FLAG_INSTALLED;
        target.activityInfo.enabled = target.activityInfo.exported = true;
        target.filter = new IntentFilter(settings.getAction());
        Shadows.shadowOf(app.getPackageManager()).addResolveInfoForIntent(settings,target);
        assertTrue(module.isSettings(vendor));
        assertFalse(module.isSystemHome(vendor));
        assertFalse(module.onWindowForeground(vendor));
        assertNull(next());
    }

    @Test public void delayedCheckCannotKickUserOutOfSettings() {
        root = SETTINGS;
        assertTrue(module.onKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME)));
        assertNotNull(next());
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS);
        assertNull(next());
    }

    @Test public void settingsCancelPendingWakeButRealHomeStillWorks() {
        app.sendBroadcast(new Intent(Intent.ACTION_DREAMING_STARTED));
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(module.onKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME)));
        assertNotNull(next());
        assertTrue(module.onKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HOME)));
        assertFalse(module.onWindowForeground(SETTINGS));
        app.sendBroadcast(new Intent(Intent.ACTION_DREAMING_STOPPED));
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(2, TimeUnit.SECONDS);
        assertNull(next());
        assertTrue(module.onKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME)));
        assertEquals(HomeActivity.class.getName(), next().getComponent().getClassName());
    }
}
