package org.tvagent.modules.home;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.AttributeSet;
import android.widget.Button;
import android.widget.Toast;

import org.json.JSONObject;
import org.tvagent.R;
import org.tvagent.modules.ModuleRegistry;

/** Local entry point on the TV Agent screen, including when Home is disabled. */
public final class HomeButton extends Button implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final SharedPreferences prefs;

    public HomeButton(Context context, AttributeSet attrs) {
        super(context, attrs);
        prefs = context.getSharedPreferences(HomeModule.PREFS, Context.MODE_PRIVATE);
        setOnClickListener(v -> openHome());
        updateLabel();
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        prefs.registerOnSharedPreferenceChangeListener(this);
        updateLabel();
    }

    @Override protected void onDetachedFromWindow() {
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        super.onDetachedFromWindow();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (key == null || HomeModule.KEY_ENABLED.equals(key)) updateLabel();
    }

    private boolean enabledInPrefs() {
        return prefs.getBoolean(HomeModule.KEY_ENABLED, false);
    }

    private void updateLabel() {
        setText(enabledInPrefs() ? R.string.home_open : R.string.home_enable);
    }

    /** A settings return is never consent to enable the launcher. */
    public void returnIfEnabled() {
        if (enabledInPrefs()) openHome();
    }

    private void openHome() {
        // Same main-thread handlers as the relay, with no network or role request.
        boolean newlyEnabled = false;
        try {
            if (!enabledInPrefs()) {
                JSONObject result = ModuleRegistry.handle(getContext(), "home.enable", new JSONObject());
                if (result == null || !result.optBoolean("enabled")) throw new IllegalStateException();
                newlyEnabled = true;
            }
            JSONObject result = ModuleRegistry.handle(getContext(), "home.show", new JSONObject());
            if (result == null || !result.optBoolean("shown")) throw new IllegalStateException();
        } catch (Exception unavailable) {
            // A failed first start must not leave the remote's Home key intercepted.
            if (newlyEnabled) prefs.edit().putBoolean(HomeModule.KEY_ENABLED, false).apply();
            Toast.makeText(getContext(), R.string.home_open_failed, Toast.LENGTH_LONG).show();
        }
    }
}
