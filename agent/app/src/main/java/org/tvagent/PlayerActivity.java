package org.tvagent;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.MediaController;
import android.widget.VideoView;

import org.json.JSONObject;
import org.tvagent.modules.ModuleCatalog;
import org.tvagent.modules.media.MediaModule;

/** Built-in stream player (v0.2.5): renders an HLS/HTTP stream INSIDE
 *  the thin client instead of handing the URL to a third-party player.
 *
 *  Live diagnosis: external players (MX Player Pro, TCL Media Center)
 *  silently reject a foreign VIEW intent carrying an HLS URL — the
 *  contract cannot be guessed from outside. The owner's decision:
 *  render in the client itself. Android's MediaPlayer (behind
 *  VideoView) plays HLS natively, so no external contract is needed.
 *
 *  Fullscreen, black, no chrome. The stream URL arrives as the intent
 *  extra "url" (command media.play in AgentService). singleTop: a
 *  repeated media.play while the player is open lands in onNewIntent
 *  and switches the stream in place.
 *
 *  Playback outcomes are reported to the relay as WS events through
 *  the static bridge to AgentService (same pattern as
 *  AgentService.updaterInstance): media_started (scheme+host only —
 *  the full URL with its unguessable path never leaves the device in
 *  an event), media_stopped {reason}, media_error {what, extra}. */
public class PlayerActivity extends Activity {
    /** The open player, if any — AgentService's media.stop finishes it. */
    public static volatile PlayerActivity instance;

    private VideoView video;
    private String currentUrl = "";

    /** Playback status of the built-in player, for the media.status command.
     *  Reports only this player's own state; third-party players are read
     *  through the UI (tree/shot), not from here. */
    public static JSONObject statusJson() {
        JSONObject st = new JSONObject();
        try {
            PlayerActivity p = instance;
            boolean active = p != null && p.video != null;
            st.put("active", active);
            if (active) {
                st.put("playing", p.video.isPlaying());
                st.put("position_ms", p.video.getCurrentPosition());
                st.put("duration_ms", p.video.getDuration());
                st.put("url", schemeHost(p.currentUrl));
            }
        } catch (Exception ignored) { }
        return st;
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!MediaModule.canPlay(this)) { finish(); return; }
        instance = this;
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFF000000);
        video = new VideoView(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
        lp.gravity = Gravity.CENTER;
        root.addView(video, lp);
        setContentView(root);
        if (ModuleCatalog.playerControls(this)) {
            MediaController controls = new MediaController(this);
            controls.setAnchorView(video);
            video.setMediaController(controls);
        }
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        video.setOnPreparedListener(mp -> {
            video.start();
            try {
                JSONObject d = new JSONObject();
                d.put("url", schemeHost(currentUrl));
                emit("media_started", d);
            } catch (Exception ignored) { }
        });
        video.setOnErrorListener((mp, what, extra) -> {
            try {
                JSONObject d = new JSONObject();
                d.put("what", what);
                d.put("extra", extra);
                emit("media_error", d);
            } catch (Exception ignored) { }
            finish();
            return true;
        });
        video.setOnCompletionListener(mp -> {
            try {
                JSONObject d = new JSONObject();
                d.put("reason", "completed");
                emit("media_stopped", d);
            } catch (Exception ignored) { }
            finish();
        });

        play(getIntent());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        play(intent);
    }

    private void play(Intent intent) {
        if (!MediaModule.canPlay(this)) { finish(); return; }
        String url = intent != null ? intent.getStringExtra("url") : null;
        if (url == null || url.isEmpty()) { finish(); return; }
        currentUrl = url;
        video.setVideoURI(Uri.parse(url));
        video.start();
    }

    /** Back leaves the player (standard behaviour); the relay is told. */
    @Override public void onBackPressed() {
        try {
            JSONObject d = new JSONObject();
            d.put("reason", "back");
            emit("media_stopped", d);
        } catch (Exception ignored) { }
        super.onBackPressed();
    }

    /** media.stop command path: report and close. Returns false when
     *  no player is open, so the command can answer honestly. */
    public static boolean stopFromCommand() {
        PlayerActivity a = instance;
        if (a == null || a.isFinishing()) return false;
        try {
            JSONObject d = new JSONObject();
            d.put("reason", "command");
            a.emit("media_stopped", d);
        } catch (Exception ignored) { }
        a.finish();
        return true;
    }

    @Override protected void onDestroy() {
        if (instance == this) instance = null;
        try { if (video != null) video.stopPlayback(); } catch (Exception ignored) { }
        super.onDestroy();
    }

    private void emit(String name, JSONObject data) {
        AgentService.sendModuleEvent(name, data);
    }

    /** scheme://host of a URL — never the path: the stream address
     *  carries an unguessable slug that must not leak into events. */
    private static String schemeHost(String url) {
        try {
            Uri u = Uri.parse(url);
            String scheme = u.getScheme();
            String host = u.getHost();
            if (scheme == null || host == null) return "";
            return scheme + "://" + host;
        } catch (Exception e) {
            return "";
        }
    }
}
