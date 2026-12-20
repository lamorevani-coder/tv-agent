package org.tvagent.modules.home;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ResolveInfo;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=30, manifest=Config.NONE, qualifiers="w960dp-h540dp-land-xhdpi")
public class HomeActivityTest {
    private static void seed(Context context) {
        ShadowPackageManager pm = Shadows.shadowOf(context.getPackageManager());
        for (int i=0; i<18; i++) {
            PackageInfo p = new PackageInfo();
            p.packageName = "demo.app"+i;
            ApplicationInfo app = new ApplicationInfo();
            app.packageName = p.packageName;
            app.flags = ApplicationInfo.FLAG_INSTALLED;
            app.enabled = true;
            p.applicationInfo = app;
            ActivityInfo info = new ActivityInfo();
            info.packageName = app.packageName;
            info.applicationInfo = app;
            info.name = "Main";
            info.exported = true;
            info.enabled = true;
            info.nonLocalizedLabel = "App " + (100+i);
            p.activities = new ActivityInfo[]{info};
            pm.installPackage(p);
            ResolveInfo ri = new ResolveInfo();
            ri.activityInfo = info;
            ri.nonLocalizedLabel = info.nonLocalizedLabel;
            ri.filter = new IntentFilter(Intent.ACTION_MAIN);
            ri.filter.addCategory(Intent.CATEGORY_LAUNCHER);
            Intent launch = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
            pm.addResolveInfoForIntent(launch,ri);
            // Launch resolves the same category constrained to one package.
            pm.addResolveInfoForIntent(new Intent(launch).setPackage(p.packageName),ri);
        }
        context.getSharedPreferences(HomeModule.PREFS,0).edit().clear()
                .putBoolean(HomeModule.KEY_ENABLED,true)
                .putString(HomeModule.KEY_LAYOUT, "{pins:['demo.app0','demo.app1','demo.app2','demo.app3','demo.app4']}")
                .commit();
    }

    private static void press(HomeActivity a, int code) {
        assertTrue(a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,code)));
        assertTrue(a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,code)));
    }

    private static View ready(HomeActivity a) throws Exception {
        View root = a.findViewById(android.R.id.content);
        for (int i=0; i<100; i++) {
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(30,TimeUnit.MILLISECONDS);
            if (root.findFocus()!=null && root.findFocus().getTag()!=null) return root;
            Thread.sleep(15);
        }
        throw new AssertionError("no focused card");
    }

    @Test public void physicalNavigationAndResume() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            View root = ready(a);
            assertEquals("0:0",root.findFocus().getTag());
            for (int i=0; i<7; i++) press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            assertEquals("0:4",root.findFocus().getTag());
            for (int i=0; i<5; i++) press(a,KeyEvent.KEYCODE_DPAD_DOWN);
            assertEquals("0:4",root.findFocus().getTag());
            press(a,KeyEvent.KEYCODE_DPAD_UP);
            press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            assertEquals("Приложения",((TextView)root.findFocus()).getText().toString());
            root.findFocus().performClick();
            assertEquals("0:0",root.findFocus().getTag());
            for (int i=0;i<4;i++) press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            for (int i=0;i<5;i++) press(a,KeyEvent.KEYCODE_DPAD_DOWN);
            assertEquals("3:2",root.findFocus().getTag());
            press(a,KeyEvent.KEYCODE_DPAD_UP);
            assertEquals("2:4",root.findFocus().getTag());
            controller.pause().resume();
            assertEquals("2:4",ready(a).findFocus().getTag());
            a.onBackPressed();
            assertEquals("0:4",root.findFocus().getTag());
            root.findFocus().performLongClick();
            assertTrue(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog().isShowing());
        }
    }

    @Test public void settingsButtonLaunchesTheSystemSettingsIntent() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            View root = ready(a);
            press(a, KeyEvent.KEYCODE_DPAD_UP);
            press(a, KeyEvent.KEYCODE_DPAD_RIGHT);
            assertEquals("Настройки", ((TextView)root.findFocus()).getText().toString());
            assertTrue(root.findFocus().performClick());
            Intent target = Shadows.shadowOf(a).getNextStartedActivity();
            assertNotNull(target);
            assertEquals(android.provider.Settings.ACTION_SETTINGS, target.getAction());
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
        }
    }

    @Test public void disabledDoesNotRender() {
        RuntimeEnvironment.getApplication().getSharedPreferences(HomeModule.PREFS,0)
                .edit().putBoolean(HomeModule.KEY_ENABLED,false).commit();
        try (var controller = Robolectric.buildActivity(HomeActivity.class).create()) {
            assertTrue(controller.get().isFinishing());
        }
    }

    @Test public void searchAndClearReturnsToSelection() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            View root = ready(a);
            press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            press(a,KeyEvent.KEYCODE_DPAD_UP);
            root.findFocus().performClick();
            android.app.AlertDialog dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            android.view.View field = dialog.getCurrentFocus();
            assertTrue(field instanceof android.widget.EditText);
            ((android.widget.EditText)field).setText("117");
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("App 117",root.findFocus().getContentDescription());
            a.onBackPressed();
            assertEquals("0:1",root.findFocus().getTag());
        }
    }

    @Test public void pinEditLiveLayoutAndExit() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            View root = ready(a);
            press(a,KeyEvent.KEYCODE_MENU);
            android.app.AlertDialog menu = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            menu.getListView().performItemClick(null,0,0);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("0:0",root.findFocus().getTag());
            assertTrue(root.findFocus().getContentDescription().toString().startsWith("App 101"));
            var p = a.getSharedPreferences(HomeModule.PREFS,0);
            assertFalse(p.getString("local_pins","").contains("demo.app0"));
            p.edit().putString(HomeModule.KEY_LAYOUT, "{continue:[{package:'demo.app1'}]}").commit();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("0:0",root.findFocus().getTag());
            assertTrue(HomeActivity.visible());
            p.edit().putBoolean(HomeModule.KEY_ENABLED,false).commit();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue(a.isFinishing());
            assertFalse(HomeActivity.visible());
        }
    }

    private static android.view.ViewGroup layers(View root) {
        return (android.view.ViewGroup)((android.view.ViewGroup)root).getChildAt(0);
    }

    @Test public void ambientEatsWakePressAndPreservesFocusedApp() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            View root = ready(a);
            View panel = layers(root).getChildAt(3);
            press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            press(a,KeyEvent.KEYCODE_0);
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                    panel.getImportantForAccessibility());
            press(a,KeyEvent.KEYCODE_DPAD_CENTER);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertEquals("0:1",root.findFocus().getTag());
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_AUTO,panel.getImportantForAccessibility());
            press(a,KeyEvent.KEYCODE_DPAD_UP);
            press(a,KeyEvent.KEYCODE_DPAD_UP);
            press(a,KeyEvent.KEYCODE_3);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertEquals("Поиск", ((TextView)root.findFocus()).getText().toString());
            press(a,KeyEvent.KEYCODE_DPAD_DOWN);
            assertEquals("0:1",root.findFocus().getTag());
        }
    }

    @Test public void snowStopsOnPauseAndUnderDialogs() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            Snowfall snow = (Snowfall)layers(ready(controller.get())).getChildAt(2);
            snow.onVisibilityAggregated(true);
            snow.onWindowFocusChanged(true);
            assertTrue(snow.animating());
            snow.onWindowFocusChanged(false);
            assertFalse(snow.animating());
            snow.onWindowFocusChanged(true);
            snow.setMode(Snowfall.STILL);
            assertFalse(snow.animating());
            snow.setMode(Snowfall.HEAVY);
            assertTrue(snow.animating());
            controller.pause();
            assertFalse(snow.animating());
        }
    }

    @Test public void wallpaperChoicePersists() throws Exception {
        seed(RuntimeEnvironment.getApplication());
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            View root = ready(a);
            press(a,KeyEvent.KEYCODE_DPAD_UP);
            for (int i=0;i<4;i++) press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            assertEquals("Обои",((TextView)root.findFocus()).getText().toString());
            root.findFocus().performClick();
            option(2);
            var dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
            dialog.getListView().performItemClick(null, Snowfall.DUSK, 3);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals(Snowfall.DUSK,a.getSharedPreferences(HomeModule.PREFS,0).getInt("wallpaper",-1));
            assertEquals(View.VISIBLE,layers(root).getChildAt(0).getVisibility());
            assertEquals(View.GONE,layers(root).getChildAt(1).getVisibility());
            controller.recreate();
            assertEquals(View.VISIBLE,layers(ready(controller.get())).getChildAt(0).getVisibility());
        }
    }

    @Test public void digitUsesVisibleFavoriteOrderWithoutRepeating() throws Exception {
        Context c = RuntimeEnvironment.getApplication();
        seed(c);
        c.getSharedPreferences(HomeModule.PREFS,0).edit()
                .putString("local_pins","['demo.app3','demo.app1']").commit();
        try (var controller = Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a = controller.get();
            ready(a);
            assertNotNull("Fixture must be launchable by package",
                    a.getPackageManager().getLaunchIntentForPackage("demo.app3"));
            press(a,KeyEvent.KEYCODE_9);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_1));
            a.dispatchKeyEvent(new KeyEvent(1,2,KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_1,1));
            a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_1));
            Intent start = Shadows.shadowOf(a).getNextStartedActivity();
            assertNotNull(start);
            assertEquals("demo.app3",start.getComponent().getPackageName());
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
        }
    }

    private static void option(int i) {
        android.app.AlertDialog menu=org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(menu.isShowing());
        menu.getListView().performItemClick(null,i,i);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
    }

    private static void drawer(HomeActivity a, View root) {
        press(a,KeyEvent.KEYCODE_DPAD_UP);
        press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
        press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
        assertEquals("Приложения",((TextView)root.findFocus()).getText().toString());
        root.findFocus().performClick();
    }

    @Test public void holdingOkNeverLaunchesAndMovesBetweenRows() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        seed(ctx);
        try (var controller=Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a=controller.get();
            View root=ready(a);
            a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_CENTER));
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(600,TimeUnit.MILLISECONDS);
            a.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_DPAD_CENTER));
            option(1);
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            assertEquals("1:0",root.findFocus().getTag());
            assertEquals("App 100",root.findFocus().getContentDescription());
            var p=ctx.getSharedPreferences(HomeModule.PREFS,0);
            assertEquals("[\"demo.app0\"]",p.getString(HomeOrder.QUICK,""));
            assertFalse(p.getString(HomeOrder.PINS,"").contains("demo.app0"));
            press(a,KeyEvent.KEYCODE_MENU);
            option(0);
            assertEquals("0:4",root.findFocus().getTag());
            assertEquals("[]",p.getString(HomeOrder.QUICK,""));
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            press(a,KeyEvent.KEYCODE_DPAD_CENTER);
            assertEquals("demo.app0",Shadows.shadowOf(a).getNextStartedActivity().getComponent().getPackageName());
        }
    }

    @Test public void dragCancelAndCommitInFavoritesAndCatalog() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        seed(ctx);
        var p=ctx.getSharedPreferences(HomeModule.PREFS,0);
        try (var controller=Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a=controller.get();
            View root=ready(a);
            for (int end : new int[]{KeyEvent.KEYCODE_BACK,KeyEvent.KEYCODE_DPAD_CENTER}) {
                press(a,KeyEvent.KEYCODE_MENU);
                option(2);
                press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
                assertEquals("0:1",root.findFocus().getTag());
                press(a,end);
                if (end==KeyEvent.KEYCODE_BACK) {
                    assertFalse(p.contains(HomeOrder.PINS));
                    assertEquals("0:0",root.findFocus().getTag());
                }
            }
            assertEquals("demo.app0",new org.json.JSONArray(p.getString(HomeOrder.PINS,"")).getString(1));
            drawer(a,root);
            press(a,KeyEvent.KEYCODE_MENU);
            option(2);
            press(a,KeyEvent.KEYCODE_DPAD_DOWN);
            press(a,KeyEvent.KEYCODE_DPAD_RIGHT);
            press(a,KeyEvent.KEYCODE_DPAD_CENTER);
            assertEquals("1:1",root.findFocus().getTag());
            assertEquals("demo.app0",new org.json.JSONArray(p.getString(HomeOrder.APPS,"")).getString(6));
            assertNull(Shadows.shadowOf(a).getNextStartedActivity());
            a.onBackPressed();
            assertEquals("0:1",root.findFocus().getTag());
        }
    }

    @Test public void emptyHomeStillOffersAnAppPicker() throws Exception {
        Context ctx=RuntimeEnvironment.getApplication();
        seed(ctx);
        ctx.getSharedPreferences(HomeModule.PREFS,0).edit().putString("local_pins","[]").commit();
        try (var controller=Robolectric.buildActivity(HomeActivity.class).setup()) {
            HomeActivity a=controller.get();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(600,TimeUnit.MILLISECONDS);
            View root=a.findViewById(android.R.id.content);
            for (int n=0;n<100;n++) {
                if (root.findFocus() instanceof TextView &&
                        "Приложения".equals(((TextView)root.findFocus()).getText().toString())) break;
                Thread.sleep(10);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
            }
            assertEquals("Приложения",((TextView)root.findFocus()).getText().toString());
            root.findFocus().performClick();
            ready(a);
            press(a,KeyEvent.KEYCODE_MENU);
            option(0);
            a.onBackPressed();
            assertEquals("0:0",root.findFocus().getTag());
        }
    }
}
