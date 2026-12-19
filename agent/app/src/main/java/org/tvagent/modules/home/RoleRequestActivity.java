package org.tvagent.modules.home;

import android.app.Activity;
import android.app.role.RoleManager;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;

/** Trampoline for the ROLE_HOME system dialog.
 *
 *  The role request only works as startActivityForResult from a real
 *  activity: fired bare from the service in v0.1.2 it vanished without
 *  a dialog (live on tv-1, 2026-12-19). This activity exists for
 *  exactly one purpose — raise the system dialog, record the outcome
 *  in the module's prefs for home.status, and finish. Translucent,
 *  no history, never exported. */
public class RoleRequestActivity extends Activity {

    private static final int REQ_ROLE_HOME = 42;
    static final String KEY_LAST_RESULT = "role_last_result";
    static final String KEY_LAST_RESULT_AT = "role_last_result_at";

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) { finish(); return; }
        RoleManager rm = (RoleManager) getSystemService(Context.ROLE_SERVICE);
        if (rm == null || !rm.isRoleAvailable(RoleManager.ROLE_HOME)
                || rm.isRoleHeld(RoleManager.ROLE_HOME)) {
            finish();
            return;
        }
        startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_HOME), REQ_ROLE_HOME);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ROLE_HOME) {
            getSharedPreferences("module_home", Context.MODE_PRIVATE).edit()
                    .putInt(KEY_LAST_RESULT, resultCode)
                    .putLong(KEY_LAST_RESULT_AT, System.currentTimeMillis())
                    .apply();
        }
        finish();
    }
}
