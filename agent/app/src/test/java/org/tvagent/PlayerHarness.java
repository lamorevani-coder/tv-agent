package org.tvagent;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.getField;

import android.app.Application;
import android.content.Intent;
import android.media.session.MediaSession;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.widget.TextView;
import android.widget.VideoView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.robolectric.Robolectric;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowMediaSession;
import org.robolectric.shadows.ShadowVideoView;
import org.tvagent.modules.seasonvar.LocalStore;

/** Run the actual activity, keys and Handler. Supply decoder callbacks explicitly. */
@Config(sdk = 30, shadows = PlayerHarness.Session.class)
@LooperMode(LooperMode.Mode.PAUSED)
public abstract class PlayerHarness {
    @Implements(MediaSession.class)
    public static class Session extends ShadowMediaSession {
        static MediaSession.Callback callback;
        @Implementation protected void setCallback(MediaSession.Callback c, Handler h) {
            callback = c;
        }
    }

    static final String SHOW = "/serial-7";
    static final String FIRST = "https://video.invalid/one";
    static final String SECOND = "https://video.invalid/two";
    static final String A1 = PlayerProgressStore.seasonvarKey(SHOW, "A", 1);
    static final String A2 = PlayerProgressStore.seasonvarKey(SHOW, "A", 2);
    static final String B1 = PlayerProgressStore.seasonvarKey(SHOW, "B", 1);
    final Application app = RuntimeEnvironment.getApplication();
    ActivityController<PlayerActivity> controller;
    PlayerActivity player;
    VideoView video;
    ShadowVideoView decoder;

    @Before public void init() {
        app.getSharedPreferences("module_media", 0).edit().putBoolean("enabled", true).commit();
        PlayerProgressStore.store(app).edit().clear().commit();
        LocalStore.store(app).edit().clear().commit();
        Prefs.save(app, "ws://127.0.0.1:1/ws", "fixture", "Test", "test-token");
    }

    @After public void closePlayer() {
        if (controller != null) controller.close();
        Session.callback = null;
    }

    Intent intent(String file, String key) {
        return new Intent(app, PlayerActivity.class)
                .putExtra("url", file).putExtra("progress_key", key);
    }

    static ArrayList<String> list(String... s) {
        return new ArrayList<>(Arrays.asList(s));
    }

    Intent queue(String baked) {
        return intent(FIRST, A1).putExtra("translation_label", "Voice A")
                .putStringArrayListExtra("next_urls", list(baked))
                .putStringArrayListExtra("next_keys", list(A2))
                .putStringArrayListExtra("next_titles", list("Show — Two"))
                .putStringArrayListExtra("next_subtitles", list("subs"));
    }

    void open(Intent intent) {
        controller = Robolectric.buildActivity(PlayerActivity.class, intent).setup();
        player = controller.get();
        assertFalse(player.isFinishing());
        video = getField(player, "video");
        decoder = shadowOf(video);
        prepared();
    }

    void prepared() {
        decoder.setDuration(120000);
        decoder.getOnPreparedListener().onPrepared(null);
    }

    void complete() {
        video.pause();
        // Completion can race a decoder reset. Its last position is not reliable.
        video.seekTo(0);
        decoder.getOnCompletionListener().onCompletion(null);
    }

    void press(int code) {
        assertTrue(player.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, code)));
        player.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, code));
    }

    static void idle(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS);
    }

    boolean visible(String field) {
        View view = getField(player, field);
        return view.getVisibility() == View.VISIBLE;
    }

    String text(String field) {
        TextView view = getField(player, field);
        return view.getText().toString();
    }

    long saved(String key) throws Exception {
        assertNotNull(key, PlayerProgressStore.get(app, key));
        return PlayerProgressStore.get(app, key).getLong("position_ms");
    }
}
