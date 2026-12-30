package org.tvagent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.VideoView;

import org.json.JSONObject;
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
 *  Fullscreen, black. The stream URL arrives as the intent extra "url"
 *  (command media.play in AgentService). singleTop: a repeated
 *  media.play while the player is open lands in onNewIntent and
 *  switches the stream in place.
 *
 *  Remote control (0.4.5): until 0.4.4 this activity handled NO keys
 *  at all — the only transport UI was Android's stock MediaController,
 *  attached only when the installed module catalog allowed it, and on
 *  a TV that touch-oriented widget (shows on touch, hides in 3 s,
 *  needs the VideoView to hold DPAD focus) left the viewer with no
 *  working remote control; media keys went to the system media
 *  session, which this app never registers. The player now handles
 *  transport keys itself in dispatchKeyEvent and draws its own OSD
 *  (title, pause state, position/duration, progress bar):
 *   - Play/Pause media keys, OK/Enter, Space: play/pause toggle;
 *   - Left/Right: seek -/+ 10 s; holding grows the step by +10 s per
 *     key repeat, capped at 60 s; Media Rewind/FF: -/+ 30 s;
 *   - Media Stop: save progress and close; Back: same via onBackPressed;
 *   - Up/Down: just show the OSD. Volume keys are never intercepted.
 *  The OSD stays pinned while paused and auto-hides 3.5 s after the
 *  last key while playing.
 *
 *  Resume (0.4.5): optional extras "title", "start_position_ms" and
 *  "progress_key". With a progress_key the player records position
 *  (PlayerProgressStore) every 5 s, on pause, on seek and on exit;
 *  the owning module folds the record into its own store and passes
 *  the saved position back as start_position_ms on the next play.
 *
 *  Playback outcomes are reported to the relay as WS events through
 *  the static bridge to AgentService (same pattern as
 *  AgentService.updaterInstance): media_started (scheme+host only —
 *  the full URL with its unguessable path never leaves the device in
 *  an event), media_stopped {reason}, media_error {what, extra}. */
public class PlayerActivity extends Activity {
    /** The open player, if any — AgentService's media.stop finishes it. */
    public static volatile PlayerActivity instance;

    private static final long OSD_HIDE_MS = 3500;
    private static final long PROGRESS_TICK_MS = 5000;
    private static final long SEEK_STEP_MS = 10_000;
    private static final long SEEK_MAX_STEP_MS = 60_000;
    private static final long SEEK_MEDIA_KEY_MS = 30_000;

    private VideoView video;
    private ProgressBar spinner;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private String currentUrl = "";

    // 0.4.5: OSD + resume state.
    private LinearLayout osd;
    private TextView osdTitle;
    private TextView osdState;
    private TextView osdTime;
    private ProgressBar osdBar;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean prepared;
    private String title = "";
    private String progressKey = "";
    private long startPositionMs;
    private boolean progressSavedOnExit;

    private final Runnable hideOsd = () -> {
        if (video != null && video.isPlaying()) setOsdVisible(false);
    };
    private final Runnable osdTick = new Runnable() {
        @Override public void run() {
            if (isFinishing()) return;
            if (osd != null && osd.getVisibility() == View.VISIBLE) updateOsd();
            ui.postDelayed(this, 500);
        }
    };
    private final Runnable progressTick = new Runnable() {
        @Override public void run() {
            if (isFinishing()) return;
            if (prepared && video != null && video.isPlaying()) saveProgress();
            ui.postDelayed(this, PROGRESS_TICK_MS);
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (video == null) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            try { if (video.isPlaying()) video.pause(); } catch (IllegalStateException ignored) { }
        }
    };

    /** Playback status of the built-in player, for the media.status command.
     *  Reports only this player's own state; third-party players are read
     *  through the UI (tree/shot), not from here. */
    public static JSONObject statusJson() {
        JSONObject st = new JSONObject();
        try {
            PlayerActivity p = instance;
            boolean active = p != null && p.video != null && !p.isFinishing();
            st.put("active", active);
            if (active) {
                try {
                    st.put("playing", p.video.isPlaying());
                    st.put("position_ms", p.video.getCurrentPosition());
                    st.put("duration_ms", p.video.getDuration());
                } catch (IllegalStateException notPrepared) {
                    st.put("playing", false);
                    st.put("position_ms", 0);
                    st.put("duration_ms", -1);
                }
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
        spinner = new ProgressBar(this);
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        sp.gravity = Gravity.CENTER;
        root.addView(spinner, sp);
        buildOsd(root);
        setContentView(root);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        video.setOnPreparedListener(mp -> {
            prepared = true;
            if (spinner != null) spinner.setVisibility(View.GONE);
            requestFocus();
            // Resume: jump to the caller's saved position before start.
            // A position in the last 5% is a finished play: start over.
            long dur = 0;
            try { dur = video.getDuration(); } catch (Exception ignored) { }
            if (startPositionMs > 0 && dur > 0
                    && startPositionMs < (long) (dur * PlayerProgressStore.FINISH_FRACTION)) {
                try { video.seekTo((int) Math.min(startPositionMs, dur - 1000)); }
                catch (Exception ignored) { }
            }
            video.start();
            showOsd();
            ui.removeCallbacks(progressTick);
            ui.postDelayed(progressTick, PROGRESS_TICK_MS);
            try {
                JSONObject d = new JSONObject();
                d.put("url", schemeHost(currentUrl));
                emit("media_started", d);
            } catch (Exception ignored) { }
        });
        video.setOnErrorListener((mp, what, extra) -> {
            if (spinner != null) spinner.setVisibility(View.GONE);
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
            // Record completion as a finished play (position resets).
            if (!progressKey.isEmpty()) {
                long dur = 0;
                try { dur = video.getDuration(); } catch (Exception ignored) { }
                PlayerProgressStore.save(this, progressKey, Math.max(dur, 1), Math.max(dur, 1));
                progressSavedOnExit = true;
            }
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
        if (!currentUrl.isEmpty()) {
            saveProgress();
            try {
                emit("media_stopped", new JSONObject().put("reason", "replaced"));
            } catch (Exception ignored) { }
        }
        play(intent);
    }

    private void play(Intent intent) {
        if (!MediaModule.canPlay(this)) { finish(); return; }
        String url = intent != null ? intent.getStringExtra("url") : null;
        if (url == null || url.isEmpty()) { finish(); return; }
        currentUrl = url;
        title = intent.getStringExtra("title");
        if (title == null) title = "";
        progressKey = intent.getStringExtra("progress_key");
        if (progressKey == null) progressKey = "";
        startPositionMs = intent.getLongExtra("start_position_ms", 0);
        if (startPositionMs < 0) startPositionMs = 0;
        prepared = false;
        progressSavedOnExit = false;
        if (spinner != null) spinner.setVisibility(View.VISIBLE);
        setOsdVisible(false);
        requestFocus();
        video.setVideoURI(Uri.parse(url));
        video.start();
    }

    // ------------------------------------------------------------ OSD
    private void buildOsd(FrameLayout root) {
        osd = new LinearLayout(this);
        osd.setOrientation(LinearLayout.VERTICAL);
        osd.setBackgroundColor(0xCC0D1220);
        int padH = dp(28), padV = dp(14);
        osd.setPadding(padH, padV, padH, padV);
        osdTitle = new TextView(this);
        osdTitle.setTextColor(0xFFFFFFFF);
        osdTitle.setTextSize(20);
        osdTitle.setSingleLine(true);
        osdTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        osd.addView(osdTitle);
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(6);
        osdState = new TextView(this);
        osdState.setTextColor(0xFFF5A623);
        osdState.setTextSize(18);
        row.addView(osdState);
        osdTime = new TextView(this);
        osdTime.setTextColor(0xFFD6DEEA);
        osdTime.setTextSize(18);
        LinearLayout.LayoutParams timeLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        timeLp.leftMargin = dp(16);
        row.addView(osdTime, timeLp);
        osd.addView(row, rowLp);
        osdBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        osdBar.setMax(1000);
        osdBar.setProgressTintList(ColorStateList.valueOf(0xFFF5A623));
        osdBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF3A4358));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(6));
        barLp.topMargin = dp(10);
        osd.addView(osdBar, barLp);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        root.addView(osd, lp);
        osd.setVisibility(View.GONE);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void setOsdVisible(boolean visible) {
        if (osd == null) return;
        osd.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (visible) updateOsd();
    }

    /** Show the OSD; while playing it hides again after OSD_HIDE_MS,
     *  while paused it stays pinned. */
    private void showOsd() {
        setOsdVisible(true);
        ui.removeCallbacks(hideOsd);
        ui.removeCallbacks(osdTick);
        ui.post(osdTick);
        if (video != null && video.isPlaying())
            ui.postDelayed(hideOsd, OSD_HIDE_MS);
    }

    private void updateOsd() {
        if (video == null || osdTitle == null) return;
        osdTitle.setText(title);
        osdTitle.setVisibility(title.isEmpty() ? View.GONE : View.VISIBLE);
        boolean playing = false;
        long pos = 0, dur = -1;
        try {
            playing = video.isPlaying();
            pos = video.getCurrentPosition();
            dur = video.getDuration();
        } catch (IllegalStateException ignored) { }
        osdState.setText(playing ? "▶" : "❚❚ Пауза");
        osdTime.setText(formatTime(pos) + " / " + (dur > 0 ? formatTime(dur) : "—"));
        osdBar.setProgress(dur > 0 ? (int) (1000 * Math.max(0, pos) / dur) : 0);
    }

    public static String formatTime(long ms) {
        if (ms < 0) ms = 0;
        long s = ms / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0
                ? String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
                : String.format(java.util.Locale.US, "%d:%02d", m, sec);
    }

    // ------------------------------------------------------------ keys
    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (video != null && prepared && handleTransportKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    /** @return true when the key was consumed as a transport command. */
    private boolean handleTransportKey(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_MEDIA_PLAY:
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
                if (down && event.getRepeatCount() == 0) togglePlayPause();
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT: {
                if (down) {
                    long step = Math.min(SEEK_MAX_STEP_MS,
                            SEEK_STEP_MS + (long) event.getRepeatCount() * SEEK_STEP_MS);
                    seekBy(-step);
                }
                return true;
            }
            case KeyEvent.KEYCODE_DPAD_RIGHT: {
                if (down) {
                    long step = Math.min(SEEK_MAX_STEP_MS,
                            SEEK_STEP_MS + (long) event.getRepeatCount() * SEEK_STEP_MS);
                    seekBy(step);
                }
                return true;
            }
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (down) seekBy(-SEEK_MEDIA_KEY_MS);
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (down) seekBy(SEEK_MEDIA_KEY_MS);
                return true;
            case KeyEvent.KEYCODE_MEDIA_STOP:
                if (down && event.getRepeatCount() == 0) {
                    saveProgress();
                    progressSavedOnExit = true;
                    try {
                        emit("media_stopped", new JSONObject().put("reason", "media_stop_key"));
                    } catch (Exception ignored) { }
                    finish();
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) showOsd();
                return true;
            default:
                return false;
        }
    }

    private void togglePlayPause() {
        try {
            if (video.isPlaying()) {
                video.pause();
                saveProgress();
            } else {
                video.start();
            }
        } catch (IllegalStateException ignored) { }
        showOsd();
    }

    private void seekBy(long deltaMs) {
        try {
            long dur = video.getDuration();
            long pos = video.getCurrentPosition();
            if (dur <= 0) return;
            long target = Math.max(0, Math.min(dur - 500, pos + deltaMs));
            video.seekTo((int) target);
            saveProgress();
        } catch (IllegalStateException ignored) { }
        showOsd();
    }

    /** Persist the current position under progress_key (no-op without
     *  one). PlayerProgressStore applies the 95% finished rule. */
    private void saveProgress() {
        if (progressKey.isEmpty() || video == null || !prepared) return;
        try {
            PlayerProgressStore.save(this, progressKey,
                    video.getCurrentPosition(), video.getDuration());
        } catch (IllegalStateException ignored) { }
    }

    private void requestFocus() {
        if (audioManager == null) return;
        if (focusRequest == null) {
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
                    .setOnAudioFocusChangeListener(focusListener)
                    .build();
        }
        audioManager.requestAudioFocus(focusRequest);
    }

    private void abandonFocus() {
        if (audioManager != null && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        }
    }

    @Override protected void onStop() {
        if (!isFinishing()) {
            saveProgress();
            progressSavedOnExit = true;
            try {
                emit("media_stopped", new JSONObject().put("reason", "background"));
            } catch (Exception ignored) { }
            finish();
        }
        super.onStop();
    }

    /** Back leaves the player; the position is saved first so the
     *  module can offer resume where the viewer stopped. */
    @Override public void onBackPressed() {
        saveProgress();
        progressSavedOnExit = true;
        try {
            JSONObject d = new JSONObject();
            d.put("reason", "back");
            try { d.put("position_ms", video != null ? video.getCurrentPosition() : 0); }
            catch (Exception ignored) { }
            emit("media_stopped", d);
        } catch (Exception ignored) { }
        super.onBackPressed();
    }

    /** media.stop command path: report and close. Returns false when
     *  no player is open, so the command can answer honestly. */
    public static boolean stopFromCommand() {
        PlayerActivity a = instance;
        if (a == null || a.isFinishing()) return false;
        a.saveProgress();
        a.progressSavedOnExit = true;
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
        ui.removeCallbacks(hideOsd);
        ui.removeCallbacks(osdTick);
        ui.removeCallbacks(progressTick);
        if (!progressSavedOnExit) saveProgress();
        abandonFocus();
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
