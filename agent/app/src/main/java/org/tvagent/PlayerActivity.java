package org.tvagent;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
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
 *  0.4.6 — why 0.4.5's pause/resume failed live, and what changed:
 *   - Pause "not found": the player registered NO media session, so
 *     the remote's media keys (routed by the system to the active
 *     media session, not to the foreground activity) never arrived;
 *     the relay's media.play_pause (AudioManager.dispatchMediaKeyEvent)
 *     died the same way — verified live 2026-12-30: position kept
 *     advancing after the command. The player now owns an active
 *     MediaSession whose callback drives transport, publishes its
 *     PlaybackState, and AgentService routes media.* key commands to
 *     the open player directly. A large centre "❚❚ Пауза" indicator
 *     makes the paused state unmissable.
 *   - Resume lost on two of three roads: the relay's seasonvar.play
 *     sent media.play with ONLY the file url (no progress_key, no
 *     start position), so the player recorded nothing; and the UI
 *     road folded the player's record into the module store only in
 *     CardScreen.load(), which never re-runs when the viewer returns
 *     from the player to the same card. The player now ALSO resumes
 *     itself: with a progress_key and no explicit start position it
 *     reads its own PlayerProgressStore record (saved − 5 s). The
 *     module additionally folds on every return (SeasonvarActivity
 *     .onResume).
 *   - Resume choice: when the effective start point is over 30 s the
 *     player first shows «Продолжить с M:SS» / «Начать сначала»
 *     (choice defaults to continue) and starts only on confirmation.
 *   - Next episode: callers pass a queue of following episodes
 *     ("next_urls"/"next_titles"/"next_keys" string lists, plus
 *     "next_final" — true when the last queued episode is the
 *     serial's final one, or, with an empty queue, when the current
 *     episode is final). On completion a panel offers the next
 *     episode with a 10 s auto-advance countdown (any key cancels
 *     the countdown; OK goes now; Back leaves). Media Next skips
 *     immediately; with no next episode the player says so honestly
 *     («Это последняя серия») instead of inventing one.
 *
 *  0.4.7 — what the Kimi audit proved against 0.4.6, and the fixes:
 *   - Next-episode URLs were resolved when the CURRENT episode
 *     started and went stale during it (the site's secureMark
 *     rotates; the service itself resolves play fresh for this
 *     reason). Callers may now pass a parallel "next_resolve_urls"
 *     list: at transition time the player GETs that URL (device
 *     token header, one retry) and plays the file from the JSON
 *     answer ("play.file" or "file"); the baked next_urls entry is
 *     only the fallback when the resolve fails, and with neither the
 *     end panel stays open with an honest error and an OK retry —
 *     the player no longer closes on a dead next link.
 *   - play() no longer calls video.start() up front: VideoView
 *     remembered the PLAYING target state, so under the resume
 *     choice panel the video was already running while the viewer
 *     read it. Playback now starts only in onPrepared (no-choice
 *     branch) or from confirmResumeChoice().
 *   - Discrete MEDIA_PLAY / MEDIA_PAUSE are idempotent (they were
 *     folded into the toggle: PLAY on a playing video paused it);
 *     only PLAY_PAUSE, OK, Enter and Space toggle. Session seek
 *     callbacks respect the choice/end panels like key events do.
 *   - A seek no longer marks the play finished via the 95% rule
 *     (PlayerProgressStore.saveSeek): a stray rewind into the last
 *     5% used to wipe the resume point as "watched".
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
    /** A saved point above this asks «Продолжить / Сначала» first. */
    private static final long RESUME_CHOICE_MIN_MS = 30_000;
    private static final long NEXT_COUNTDOWN_S = 10;

    private VideoView video;
    private ProgressBar spinner;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private String currentUrl = "";

    // 0.4.5: OSD + resume state.
    private LinearLayout osd;
    private TextView osdTitle;
    private TextView osdMeta;
    private TextView osdState;
    private TextView osdTime;
    private ProgressBar osdBar;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean prepared;
    private String title = "";
    private String progressKey = "";
    private long startPositionMs;
    private boolean progressSavedOnExit;
    // While paused, an asynchronous seek is a bookmark, not watched time.
    private boolean pausedSeek;
    private long seekTargetMs = -1;

    // 0.4.6: media session, resume choice, next-episode queue/panels.
    private MediaSession session;
    private TextView centerBadge;
    private LinearLayout choicePanel;
    private TextView choiceContinue;
    private TextView choiceRestart;
    private boolean choosing;
    private boolean choiceOnContinue = true;
    private LinearLayout endPanel;
    private TextView endText;
    private TextView endHint;
    private boolean endPanelActive;
    private long countdownLeftS;
    private boolean countdownCancelled;
    /** One queued next episode (0.4.7): a fresh-resolve URL to GET at
     *  transition time and/or a baked direct file URL as fallback. */
    private static final class NextItem {
        final String resolveUrl;
        final String bakedUrl;
        final String title;
        final String key;
        /** The episode's subtitle track reference, when the source
         *  named one (0.4.9, for the OSD indicator). */
        final String subtitle;

        NextItem(String resolveUrl, String bakedUrl, String title, String key) {
            this(resolveUrl, bakedUrl, title, key, "");
        }

        NextItem(String resolveUrl, String bakedUrl, String title, String key,
                 String subtitle) {
            this.resolveUrl = resolveUrl == null ? "" : resolveUrl;
            this.bakedUrl = bakedUrl == null ? "" : bakedUrl;
            this.title = title == null ? "" : title;
            this.key = key == null ? "" : key;
            this.subtitle = subtitle == null ? "" : subtitle;
        }
    }

    private final java.util.ArrayDeque<NextItem> nextQueue = new java.util.ArrayDeque<>();
    /** The item whose transition is being resolved / failed (0.4.7). */
    private NextItem pendingNext;
    private boolean resolvingNext;
    private boolean resolveError;
    /** The last queued episode is the serial's final one; with an
     *  empty queue, the current episode is final. */
    private boolean nextFinal;
    /** The queue ends at a SEASON finale only (0.4.9): the end panel
     *  says «последняя серия сезона», never «последняя серия». */
    private boolean nextSeasonFinal;
    /** Generation of the current play() (0.4.9): a resolveNext reply
     *  that lands after a newer play()/startNext() is stale and must
     *  not start an episode over the newer intent — 0.4.8 checked
     *  only isFinishing(), so a late resolve could hijack the video
     *  the viewer had just replaced. */
    private int playGeneration;
    /** OSD facts (0.4.9): voice label and subtitle presence for the
     *  CURRENT episode, from the play intent / queue item. */
    private String voiceLabel = "";
    private String subtitleRef = "";
    /** The resume-choice panel is offered only for the play() that
     *  came from an intent, never for in-player next-episode switches. */
    private boolean initialPlay = true;

    private final Runnable countdownTick = new Runnable() {
        @Override public void run() {
            if (!endPanelActive || countdownCancelled || isFinishing()) return;
            countdownLeftS--;
            if (countdownLeftS <= 0) {
                goNext();
                return;
            }
            updateEndPanel();
            ui.postDelayed(this, 1000);
        }
    };

    /** Delayed close after a finale badge (0.5.0, Qwen audit #5):
     *  before this, the completion listener posted two anonymous
     *  lambdas nothing could cancel — if a new play() started inside
     *  the 3 s window (a relay command, a quick card re-entry), the
     *  stale lambda finished the NEW playback. One named Runnable,
     *  cancelled by resetOverlays (every play), by startNext, by any
     *  key press, and in onDestroy. */
    private final Runnable delayedFinish = () -> {
        if (!isFinishing()) finish();
    };

    private void scheduleDelayedFinish() {
        ui.removeCallbacks(delayedFinish);
        ui.postDelayed(delayedFinish, 3000);
    }

    private void cancelDelayedFinish() {
        ui.removeCallbacks(delayedFinish);
    }

    /** Sleep timer (0.5.0, Qwen wave 2 #12): «стоп после этой серии».
     *  Toggled with the remote's MENU key; while on, the OSD meta
     *  line carries the state, and completion closes the player
     *  instead of offering or auto-playing the next episode. The
     *  flag is consumed on completion and cleared when switching streams. */
    private boolean sleepAfterEpisode;
    private boolean noticeVisible;
    private final Runnable dismissNotice = () -> {
        noticeVisible = false;
        if (centerBadge != null) centerBadge.setVisibility(View.GONE);
        if (isPausedNow()) updateOsd();
    };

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
            if (prepared && video != null && video.isPlaying() && !choosing && !resolvingNext) {
                saveProgress();
            }
            ui.postDelayed(this, PROGRESS_TICK_MS);
        }
    };

    private final AudioManager.OnAudioFocusChangeListener focusListener = change -> {
        if (video == null) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            // Audio-focus changes are not viewer commands. In particular,
            // losing focus at the end must not cancel the sleep timer.
            try {
                if (video.isPlaying()) {
                    video.pause();
                    saveProgress();
                    publishState();
                }
            } catch (IllegalStateException ignored) { }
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
        buildOverlays(root);
        setContentView(root);
        setupSession();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);

        video.setOnPreparedListener(mp -> {
            if (isFinishing() || isDestroyed()) return;
            prepared = true;
            if (spinner != null) spinner.setVisibility(View.GONE);
            requestFocus();
            publishState();
            // Legacy callers may supply a near-end position for a finished
            // episode. A deliberately saved, unfinished seek is different.
            long dur = 0;
            try { dur = video.getDuration(); } catch (Exception ignored) { }
            if (startPositionMs > 0 && dur > 0
                    && startPositionMs >= (long) (dur * PlayerProgressStore.FINISH_FRACTION)) {
                JSONObject bookmark = PlayerProgressStore.get(this, progressKey);
                long saved = bookmark == null ? 0 : bookmark.optLong("position_ms");
                if (bookmark == null || bookmark.optBoolean("finished") || saved >= dur
                        || startPositionMs != saved - 5000) startPositionMs = 0;
            }
            if (initialPlay && startPositionMs > RESUME_CHOICE_MIN_MS) {
                // Choice first (0.4.6): park on the resume frame,
                // paused, and let the viewer decide. Playback starts
                // only from confirmResumeChoice().
                try { video.seekTo(resumeTarget(dur)); }
                catch (Exception ignored) { }
                enterChoiceMode();
            } else {
                if (startPositionMs > 0) {
                    try { video.seekTo(resumeTarget(dur)); }
                    catch (Exception ignored) { }
                }
                video.start();
            }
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
            if (!prepared || resolvingNext || isFinishing() || isDestroyed()) return;
            // Record completion as a finished play (position resets).
            if (!progressKey.isEmpty()) {
                long dur = 0;
                try { dur = video.getDuration(); } catch (Exception ignored) { }
                recordPosition(Math.max(dur, 1), Math.max(dur, 1), false);
                progressSavedOnExit = true;
            }
            try {
                JSONObject d = new JSONObject();
                d.put("reason", "completed");
                emit("media_stopped", d);
            } catch (Exception ignored) { }
            publishState();
            // Sleep timer (0.5.0): the viewer asked to stop after
            // this episode — no end panel, no auto-advance; the
            // finished position was already saved above, and the
            // close itself is the cancellable delayed finish (any
            // key press inside the window keeps the player open).
            if (sleepAfterEpisode) {
                sleepAfterEpisode = false;
                flashBadge("Таймер сна: стоп после этой серии");
                scheduleDelayedFinish();
                return;
            }
            // Next episode (0.4.6): offer it with an auto-advance
            // countdown instead of dropping the viewer on the card.
            if (!nextQueue.isEmpty()) {
                enterEndPanel();
            } else if (nextFinal) {
                flashBadge("Это последняя серия");
                scheduleDelayedFinish();
            } else if (nextSeasonFinal) {
                flashBadge("Это последняя серия сезона");
                scheduleDelayedFinish();
            } else {
                finish();
            }
        });

        play(getIntent());
    }

    private int resumeTarget(long duration) {
        long limit = duration > 0 ? Math.max(0, duration - 1000) : Integer.MAX_VALUE;
        return (int) Math.min(startPositionMs, limit);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (!currentUrl.isEmpty()) {
            saveProgress();
            // setVideoURI alone can keep VideoView's previous PLAYING target.
            // A replacement may need to wait for the resume choice.
            prepared = false;
            try { video.stopPlayback(); } catch (IllegalStateException ignored) { }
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
        playGeneration++;
        currentUrl = url;
        title = intent.getStringExtra("title");
        if (title == null) title = "";
        progressKey = intent.getStringExtra("progress_key");
        if (progressKey == null) progressKey = "";
        voiceLabel = intent.getStringExtra("translation_label");
        if (voiceLabel == null) voiceLabel = "";
        subtitleRef = intent.getStringExtra("subtitle");
        if (subtitleRef == null) subtitleRef = "";
        startPositionMs = intent.getLongExtra("start_position_ms", 0);
        if (startPositionMs < 0) startPositionMs = 0;
        // Next-episode queue (0.4.6; resolve URLs added 0.4.7). The
        // queue is the union of both lists: an entry exists when it
        // has a baked URL or a resolve URL at its index.
        nextQueue.clear();
        pendingNext = null;
        resolvingNext = false;
        resolveError = false;
        nextFinal = intent.getBooleanExtra("next_final", false);
        nextSeasonFinal = intent.getBooleanExtra("next_season_final", false);
        java.util.ArrayList<String> qUrls = intent.getStringArrayListExtra("next_urls");
        java.util.ArrayList<String> qTitles = intent.getStringArrayListExtra("next_titles");
        java.util.ArrayList<String> qKeys = intent.getStringArrayListExtra("next_keys");
        java.util.ArrayList<String> qResolve = intent.getStringArrayListExtra("next_resolve_urls");
        java.util.ArrayList<String> qSubs = intent.getStringArrayListExtra("next_subtitles");
        int qn = 0;
        if (qUrls != null) qn = Math.max(qn, qUrls.size());
        if (qResolve != null) qn = Math.max(qn, qResolve.size());
        for (int i = 0; i < qn; i++) {
            String baked = qUrls != null && i < qUrls.size() ? qUrls.get(i) : null;
            String resolve = qResolve != null && i < qResolve.size() ? qResolve.get(i) : null;
            if ((baked == null || baked.isEmpty()) && (resolve == null || resolve.isEmpty()))
                continue;
            nextQueue.add(new NextItem(resolve, baked,
                    qTitles != null && i < qTitles.size() ? qTitles.get(i) : null,
                    qKeys != null && i < qKeys.size() ? qKeys.get(i) : null,
                    qSubs != null && i < qSubs.size() ? qSubs.get(i) : null));
        }
        // Self-resume (0.4.6): a caller that passes only a
        // progress_key (the relay's seasonvar.play did exactly that)
        // gets the stored point from the player's own record —
        // saved minus the same 5 s rewind the UI road applies.
        if (startPositionMs == 0 && !progressKey.isEmpty()) {
            JSONObject rec = PlayerProgressStore.get(this, progressKey);
            if (rec != null && !rec.optBoolean("finished", false)) {
                long saved = rec.optLong("position_ms", 0);
                if (saved > 0) startPositionMs = Math.max(0, saved - 5000);
            }
        }
        initialPlay = true;
        prepared = false;
        progressSavedOnExit = false;
        choosing = false;
        endPanelActive = false;
        resetOverlays();
        if (spinner != null) spinner.setVisibility(View.VISIBLE);
        setOsdVisible(false);
        requestFocus();
        video.setVideoURI(Uri.parse(url));
        // No video.start() here (0.4.7): VideoView would remember the
        // PLAYING target state and already be running under the
        // resume-choice panel. onPrepared decides: choice first, or
        // start — never both.
    }

    /** Hide every overlay and stop the countdown (0.4.7): a fresh
     *  play() (onNewIntent over an open panel) must not leave the old
     *  panel visible with its state flags already reset — in 0.4.6
     *  the flags went false while the views stayed VISIBLE. */
    private void resetOverlays() {
        ui.removeCallbacks(countdownTick);
        ui.removeCallbacks(dismissNotice);
        cancelDelayedFinish();
        noticeVisible = false;
        sleepAfterEpisode = false;
        pausedSeek = false;
        seekTargetMs = -1;
        countdownCancelled = false;
        if (choicePanel != null) choicePanel.setVisibility(View.GONE);
        if (endPanel != null) endPanel.setVisibility(View.GONE);
        if (centerBadge != null) centerBadge.setVisibility(View.GONE);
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
        // Voice / subtitles line (0.4.9): shown only when the source
        // actually named them — an unnamed voice stays unlabelled,
        // never guessed.
        osdMeta = new TextView(this);
        osdMeta.setTextColor(0xFF9FB2CC);
        osdMeta.setTextSize(15);
        osdMeta.setSingleLine(true);
        osdMeta.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams metaLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        metaLp.topMargin = dp(3);
        osd.addView(osdMeta, metaLp);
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

    // --------------------------------------- 0.4.6 overlays/session
    /** Centre badge (big pause glyph / short notices), the resume
     *  choice panel and the next-episode panel. All three are plain
     *  views over the video; the activity's key handling drives them,
     *  nothing here is focusable. */
    private void buildOverlays(FrameLayout root) {
        centerBadge = new TextView(this);
        centerBadge.setTextColor(0xFFFFFFFF);
        centerBadge.setTextSize(54);
        centerBadge.setGravity(Gravity.CENTER);
        centerBadge.setBackgroundColor(0x66000000);
        centerBadge.setPadding(dp(36), dp(18), dp(36), dp(18));
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        blp.gravity = Gravity.CENTER;
        root.addView(centerBadge, blp);
        centerBadge.setVisibility(View.GONE);

        choicePanel = panelBox();
        TextView choiceTitle = panelText("Продолжить просмотр?", 24, 0xFFFFFFFF);
        choicePanel.addView(choiceTitle);
        LinearLayout choiceRow = new LinearLayout(this);
        choiceRow.setOrientation(LinearLayout.HORIZONTAL);
        choiceRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        crLp.topMargin = dp(16);
        choiceContinue = panelButton();
        choiceRestart = panelButton();
        choiceRow.addView(choiceContinue);
        LinearLayout.LayoutParams rbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        rbLp.leftMargin = dp(16);
        choiceRow.addView(choiceRestart, rbLp);
        choicePanel.addView(choiceRow, crLp);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.CENTER;
        root.addView(choicePanel, clp);
        choicePanel.setVisibility(View.GONE);

        endPanel = panelBox();
        endText = panelText("", 26, 0xFFFFFFFF);
        endPanel.addView(endText);
        endHint = panelText("", 18, 0xFFD6DEEA);
        LinearLayout.LayoutParams ehLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ehLp.topMargin = dp(10);
        endPanel.addView(endHint, ehLp);
        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        elp.gravity = Gravity.CENTER;
        root.addView(endPanel, elp);
        endPanel.setVisibility(View.GONE);
    }

    private LinearLayout panelBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(0xE60D1220);
        box.setPadding(dp(36), dp(24), dp(36), dp(24));
        return box;
    }

    private TextView panelText(String text, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setFocusable(false);
        return t;
    }

    private TextView panelButton() {
        TextView b = new TextView(this);
        b.setTextSize(20);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(22), dp(12), dp(22), dp(12));
        b.setFocusable(false);
        return b;
    }

    private void styleChoiceButtons() {
        styleChoiceButton(choiceContinue, choiceOnContinue);
        styleChoiceButton(choiceRestart, !choiceOnContinue);
    }

    private void styleChoiceButton(TextView b, boolean selected) {
        b.setBackgroundColor(selected ? 0xFFF5A623 : 0xFF26314A);
        b.setTextColor(selected ? 0xFF17181D : 0xFFFFFFFF);
    }

    /** Media session: the system routes the remote's media keys to
     *  the active session — without one they never reached the player
     *  (the 0.4.5 live finding). The callback mirrors the on-screen
     *  transport keys exactly. */
    private void setupSession() {
        try {
            session = new MediaSession(this, "tvagent-player");
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { resumePlayback(); }
                @Override public void onPause() { pausePlayback(); }
                @Override public boolean onMediaButtonEvent(Intent mediaButtonIntent) {
                    KeyEvent ke = mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                    if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN)
                        cancelDelayedFinish();
                    if (ke != null && ke.getAction() == KeyEvent.ACTION_DOWN
                            && ke.getKeyCode() == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
                        togglePlayPause();
                        return true;
                    }
                    return super.onMediaButtonEvent(mediaButtonIntent);
                }
                @Override public void onStop() {
                    saveProgress();
                    progressSavedOnExit = true;
                    finish();
                }
                @Override public void onFastForward() { sessionSeek(SEEK_MEDIA_KEY_MS); }
                @Override public void onRewind() { sessionSeek(-SEEK_MEDIA_KEY_MS); }
                @Override public void onSeekTo(long pos) {
                    // Session seeks go through the same panel gate as
                    // key events (0.4.7): while choosing they are
                    // dropped; over the end panel they only cancel the
                    // countdown — 0.4.6 let them seek a finished video
                    // under a still-running countdown.
                    cancelDelayedFinish();
                    if (choosing || resolvingNext || !prepared) return;
                    if (endPanelActive) { cancelCountdown(); return; }
                    try {
                        long duration = video.getDuration();
                        long limit = duration > 0 ? duration : Integer.MAX_VALUE;
                        long target = Math.max(0, Math.min(pos, limit));
                        video.seekTo((int) target);
                        saveSeekPosition(target);
                    } catch (IllegalStateException e) { return; }
                    showOsd();
                    publishState();
                }
                @Override public void onSkipToNext() { skipToNext(); }
                @Override public void onSkipToPrevious() { sessionSeek(-SEEK_MEDIA_KEY_MS); }
            }, ui);
            // 0.4.9: declare the standard handler flags instead of 0
            // (the session claimed no capabilities while its callback
            // handled them). The direct AgentService key path does not
            // depend on these flags and is untouched.
            session.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS
                    | MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS);
            session.setActive(true);
            publishState();
        } catch (Exception ignored) {
            session = null; // transport keys still work via dispatchKeyEvent
        }
    }

    private void publishState() {
        if (session == null) return;
        try {
            long pos = 0;
            boolean playing = false;
            if (video != null && prepared) {
                try {
                    pos = video.getCurrentPosition();
                    playing = video.isPlaying();
                } catch (IllegalStateException ignored) { }
            }
            int state = !prepared ? PlaybackState.STATE_BUFFERING
                    : playing ? PlaybackState.STATE_PLAYING
                    : choosing || endPanelActive ? PlaybackState.STATE_PAUSED
                    : PlaybackState.STATE_PAUSED;
            session.setPlaybackState(new PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                            | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SEEK_TO
                            | PlaybackState.ACTION_FAST_FORWARD | PlaybackState.ACTION_REWIND
                            | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_STOP)
                    .setState(state, Math.max(0, pos), playing ? 1f : 0f)
                    .build());
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .build());
        } catch (Exception ignored) { }
    }

    /** Session-path seek with the panel gate applied (0.4.7). */
    private void sessionSeek(long deltaMs) {
        cancelDelayedFinish();
        if (choosing || resolvingNext || !prepared) return;
        if (endPanelActive) { cancelCountdown(); return; }
        seekBy(deltaMs);
    }

    /** Cancel the end-panel countdown from any input path (0.4.7). */
    private void cancelCountdown() {
        if (!endPanelActive || countdownCancelled) return;
        countdownCancelled = true;
        ui.removeCallbacks(countdownTick);
        if (!resolveError) updateEndPanel();
    }

    private void resumePlayback() {
        cancelDelayedFinish();
        if (!prepared || resolvingNext) return;
        if (choosing) { choiceOnContinue = true; confirmResumeChoice(); return; }
        if (endPanelActive) {
            if (resolveError) retryPendingNext();
            else goNext();
            return;
        }
        try {
            video.start();
            progressSavedOnExit = false;
            pausedSeek = false;
        } catch (IllegalStateException ignored) { }
        showOsd();
        publishState();
    }

    private void pausePlayback() {
        cancelDelayedFinish();
        if (endPanelActive) { cancelCountdown(); return; }
        if (!prepared || choosing || resolvingNext) return;
        try {
            if (video.isPlaying()) {
                video.pause();
                saveProgress();
            }
        } catch (IllegalStateException ignored) { }
        showOsd();
        publishState();
    }

    // ------------------------------------------------ resume choice
    private void enterChoiceMode() {
        choosing = true;
        choiceOnContinue = true;
        choiceContinue.setText("▶ Продолжить с " + formatTime(startPositionMs));
        choiceRestart.setText("↺ Начать сначала");
        styleChoiceButtons();
        choicePanel.setVisibility(View.VISIBLE);
        publishState();
    }

    private void confirmResumeChoice() {
        if (!choosing) return;
        choosing = false;
        choicePanel.setVisibility(View.GONE);
        if (!choiceOnContinue) {
            // Restart: wipe the stored point (a zero record, so the
            // module's fold also clears its resume label) and rewind.
            if (!progressKey.isEmpty())
                PlayerProgressStore.save(this, progressKey, 0, 0);
            startPositionMs = 0;
            try { video.seekTo(0); } catch (Exception ignored) { }
        }
        try { video.start(); } catch (IllegalStateException ignored) { }
        showOsd();
        publishState();
    }

    // ------------------------------------------------- next episode
    private void enterEndPanel() {
        endPanelActive = true;
        countdownCancelled = false;
        countdownLeftS = NEXT_COUNTDOWN_S;
        endPanel.setVisibility(View.VISIBLE);
        updateEndPanel();
        ui.removeCallbacks(countdownTick);
        ui.postDelayed(countdownTick, 1000);
        publishState();
    }

    private void updateEndPanel() {
        NextItem next = nextQueue.peek();
        String nextTitle = next == null ? "" : next.title;
        endText.setText("Следующая серия" + (nextTitle == null || nextTitle.isEmpty()
                ? "" : ":\n" + nextTitle));
        endHint.setText(countdownCancelled
                ? "OK — включить · Back — выйти"
                : "OK — сейчас · Back — выйти · авто через 0:"
                        + String.format(java.util.Locale.US, "%02d", Math.max(0, countdownLeftS)));
    }

    /** Switch to the queued next episode in place. The finished /
     *  skipped episode's record was already written by the caller of
     *  this method (completion handler or saveProgress). With a
     *  resolve URL the file is fetched FRESH first (0.4.7); the baked
     *  URL is only the fallback when the resolve fails twice. */
    private void goNext() {
        if (nextQueue.isEmpty() || resolvingNext) return;
        ui.removeCallbacks(countdownTick);
        endPanelActive = false;
        endPanel.setVisibility(View.GONE);
        startTransition(nextQueue.poll());
    }

    private void startTransition(NextItem item) {
        pendingNext = item;
        if (!item.resolveUrl.isEmpty()) {
            resolvingNext = true;
            if (spinner != null) spinner.setVisibility(View.VISIBLE);
            try { if (video.isPlaying()) video.pause(); }
            catch (IllegalStateException ignored) { }
            resolveNext(item, 1);
        } else {
            startNext(item, item.bakedUrl);
        }
    }

    /** One fresh-resolve attempt; on failure exactly one retry, then
     *  the baked URL, then the honest error panel (0.4.7). The reply
     *  is generation-checked (0.4.9): a resolve that lands after the
     *  viewer already replaced the video must not hijack it. */
    private void resolveNext(final NextItem item, final int attempt) {
        final int gen = playGeneration;
        new Thread(() -> {
            final String file = fetchResolve(item.resolveUrl);
            ui.post(() -> {
                if (isFinishing() || isDestroyed() || gen != playGeneration
                        || pendingNext != item || !resolvingNext) return;
                if (file != null && !file.isEmpty()) {
                    resolvingNext = false;
                    startNext(item, file);
                } else if (attempt < 2) {
                    // Two attempts total (0.5.0): the read budget per
                    // attempt now covers the whole relay+service
                    // chain (see fetchResolve), so the old third try
                    // would only stretch a dead transition further.
                    resolveNext(item, attempt + 1);
                } else if (!item.bakedUrl.isEmpty()) {
                    resolvingNext = false;
                    startNext(item, item.bakedUrl);
                } else {
                    resolvingNext = false;
                    if (spinner != null) spinner.setVisibility(View.GONE);
                    enterResolveErrorPanel(item);
                }
            });
        }, "player-next-resolve").start();
    }

    /** GET a caller-supplied resolve URL and return the fresh file
     *  URL from its JSON ("play.file" or "file"), or null. The device
     *  token rides along: the relay's device doors require it. */
    private String fetchResolve(String resolveUrl) {
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection)
                    new java.net.URL(resolveUrl).openConnection();
            // End-to-end budget aligned (0.5.0, Qwen audit #4): the
            // chain behind this GET is relay (45 s door) -> service
            // (two fetches of 15 s + a possible 6 s probe). The old
            // 8+10 s gave up long before the service could answer,
            // so slow-but-healthy resolves read as dead links. The
            // player now out-waits the whole chain.
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(50000);
            conn.setRequestMethod("GET");
            try {
                String token = Prefs.load(this).token;
                if (token != null && !token.isEmpty())
                    conn.setRequestProperty("X-Device-Token", token);
            } catch (Exception ignored) { }
            if (conn.getResponseCode() != 200) return null;
            java.io.InputStream in = conn.getInputStream();
            java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            JSONObject data = new JSONObject(buf.toString("UTF-8"));
            if (!data.optBoolean("ok", true)) return null;
            JSONObject play = data.optJSONObject("play");
            Object value = play == null ? null : play.opt("file");
            if (!(value instanceof String)) value = data.opt("file");
            if (!(value instanceof String)) return null;
            String file = ((String) value).trim();
            if (file.startsWith("//")) file = "https:" + file;
            Uri uri = Uri.parse(file);
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && !uri.getHost().isEmpty() ? file : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /** The resolve failed and no baked URL exists: keep the end panel
     *  open with the honest error; OK retries the resolve, Back
     *  leaves (0.4.7 — 0.4.6 just closed the player on a dead link). */
    private void enterResolveErrorPanel(NextItem item) {
        pendingNext = item;
        resolveError = true;
        endPanelActive = true;
        countdownCancelled = true;
        endText.setText("Не удалось получить следующую серию");
        endHint.setText("OK — попробовать снова · Back — выйти");
        endPanel.setVisibility(View.VISIBLE);
        publishState();
    }

    /** OK on the resolve-error panel: run the same transition again. */
    private void retryPendingNext() {
        if (pendingNext == null) return;
        resolveError = false;
        endPanelActive = false;
        endPanel.setVisibility(View.GONE);
        startTransition(pendingNext);
    }

    /** Actually switch the video to the (fresh or baked) next file. */
    private void startNext(NextItem item, String fileUrl) {
        resetOverlays();
        playGeneration++;
        pendingNext = null;
        currentUrl = fileUrl;
        title = item.title;
        progressKey = item.key;
        subtitleRef = item.subtitle;
        startPositionMs = 0;
        // The next episode may have its own saved point: apply it
        // silently (no choice panel mid-binge).
        if (!progressKey.isEmpty()) {
            JSONObject rec = PlayerProgressStore.get(this, progressKey);
            if (rec != null && !rec.optBoolean("finished", false)) {
                long saved = rec.optLong("position_ms", 0);
                if (saved > 0) startPositionMs = Math.max(0, saved - 5000);
            }
        }
        initialPlay = false;
        prepared = false;
        progressSavedOnExit = false;
        if (spinner != null) spinner.setVisibility(View.VISIBLE);
        setOsdVisible(false);
        video.setVideoURI(Uri.parse(fileUrl));
        publishState();
    }

    /** Media Next / OSD next: immediate switch, or an honest notice
     *  when there is no next episode. */
    private void skipToNext() {
        cancelDelayedFinish();
        if (!prepared || choosing || resolvingNext) return;
        if (endPanelActive) {
            if (resolveError) retryPendingNext();
            else goNext();
            return;
        }
        if (!nextQueue.isEmpty()) {
            saveProgress();
            goNext();
        } else if (nextFinal) {
            flashBadge("Это последняя серия");
        } else if (nextSeasonFinal) {
            flashBadge("Это последняя серия сезона");
        } else {
            flashBadge("Следующая серия не подготовлена");
        }
    }

    private void flashBadge(String text) {
        if (centerBadge == null) return;
        ui.removeCallbacks(dismissNotice);
        noticeVisible = true;
        centerBadge.setTextSize(30);
        centerBadge.setText(text);
        centerBadge.setVisibility(View.VISIBLE);
        ui.postDelayed(dismissNotice, 2500);
    }

    private boolean isPausedNow() {
        try { return prepared && video != null && !video.isPlaying(); }
        catch (Exception e) { return false; }
    }

    /** Relay media.* key commands (AgentService.mediaKey): when the
     *  player is open they land here directly — the AudioManager
     *  dispatch they used before goes to the media-session stack and
     *  demonstrably never paused this player. @return true when the
     *  player took the key. */
    public static boolean handleCommandKey(int keycode) {
        PlayerActivity a = instance;
        if (a == null || a.isFinishing() || a.video == null) return false;
        a.ui.post(() -> {
            // A command key is activity too (0.5.0): it must not be
            // overruled by a stale delayed finish from a finale.
            if (keycode != KeyEvent.KEYCODE_MEDIA_STOP) a.cancelDelayedFinish();
            switch (keycode) {
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    a.togglePlayPause();
                    break;
                // Idempotent discrete keys (0.4.7), as in the key path.
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                    a.resumePlayback();
                    break;
                case KeyEvent.KEYCODE_MEDIA_PAUSE:
                    a.pausePlayback();
                    break;
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                    a.skipToNext();
                    break;
                case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                    a.sessionSeek(-SEEK_MEDIA_KEY_MS);
                    break;
                case KeyEvent.KEYCODE_MEDIA_STOP:
                    a.saveProgress();
                    a.progressSavedOnExit = true;
                    a.finish();
                    break;
                default:
                    break;
            }
        });
        return true;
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
        if (osdMeta != null) {
            StringBuilder mb = new StringBuilder();
            if (!voiceLabel.isEmpty()) mb.append("Озвучка: ").append(voiceLabel);
            if (!subtitleRef.isEmpty()) {
                if (mb.length() > 0) mb.append(" · ");
                mb.append("Субтитры: есть");
            }
            if (sleepAfterEpisode) {
                if (mb.length() > 0) mb.append(" · ");
                mb.append("Стоп после серии");
            }
            osdMeta.setText(mb.toString());
            osdMeta.setVisibility(mb.length() == 0 ? View.GONE : View.VISIBLE);
        }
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
        // Big centre pause badge (0.4.6): the paused state must be
        // visible from the sofa, not only as small OSD text. Notices
        // (flashBadge) share the badge — don't fight them.
        if (centerBadge != null && !noticeVisible && !choosing && !endPanelActive) {
            if (!playing && prepared) {
                centerBadge.setTextSize(54);
                centerBadge.setText("❚❚");
                centerBadge.setVisibility(View.VISIBLE);
            } else if ("❚❚".equals(centerBadge.getText().toString())) {
                centerBadge.setVisibility(View.GONE);
            }
        }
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
        // Any key press is viewer activity (0.5.0): a pending delayed
        // finish belongs to the previous episode's finale, never to
        // whatever the viewer is doing now.
        if (event.getAction() == KeyEvent.ACTION_DOWN) cancelDelayedFinish();
        if (video != null && prepared && handleTransportKey(event)) return true;
        return super.dispatchKeyEvent(event);
    }

    /** @return true when the key was consumed as a transport command. */
    private boolean handleTransportKey(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        // Volume keys are never transport (0.4.9): the panel branches
        // below swallow EVERY key, so the remote's volume rocker died
        // while a panel was up — they must fall through to the system
        // handler in every player state.
        if (code == KeyEvent.KEYCODE_VOLUME_UP
                || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return false;
        }
        // Resume choice (0.4.6): the panel owns the keys until the
        // viewer decides; Back leaves without touching the record.
        if (choosing) {
            if (!down || event.getRepeatCount() > 0) return true;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    choiceOnContinue = true;
                    styleChoiceButtons();
                    return true;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    choiceOnContinue = false;
                    styleChoiceButtons();
                    return true;
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                    confirmResumeChoice();
                    return true;
                case KeyEvent.KEYCODE_BACK:
                    // "Without touching the record" is literal (0.4.9):
                    // onDestroy saves whenever progressSavedOnExit is
                    // false, and the choice panel is up precisely
                    // because a record exists — a plain finish() here
                    // overwrote it with the unstarted position.
                    progressSavedOnExit = true;
                    finish();
                    return true;
                default:
                    return true; // swallow everything while choosing
            }
        }
        // Next-episode panel (0.4.6): OK goes now, Back leaves, any
        // other key cancels the auto-advance countdown only. On the
        // resolve-error panel (0.4.7) OK retries the resolve instead.
        if (endPanelActive) {
            if (!down || event.getRepeatCount() > 0) return true;
            switch (code) {
                case KeyEvent.KEYCODE_DPAD_CENTER:
                case KeyEvent.KEYCODE_ENTER:
                case KeyEvent.KEYCODE_NUMPAD_ENTER:
                case KeyEvent.KEYCODE_MEDIA_PLAY:
                case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
                case KeyEvent.KEYCODE_MEDIA_NEXT:
                    if (resolveError) retryPendingNext();
                    else goNext();
                    return true;
                case KeyEvent.KEYCODE_BACK:
                    ui.removeCallbacks(countdownTick);
                    endPanelActive = false;
                    resolveError = false;
                    endPanel.setVisibility(View.GONE);
                    finish();
                    return true;
                default:
                    if (!countdownCancelled) {
                        countdownCancelled = true;
                        ui.removeCallbacks(countdownTick);
                        updateEndPanel();
                    }
                    return true;
            }
        }
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_SPACE:
                if (down && event.getRepeatCount() == 0) togglePlayPause();
                return true;
            // Discrete PLAY/PAUSE are idempotent (0.4.7): PLAY on a
            // playing video must not pause it, PAUSE on a paused one
            // must not start it — the toggle folding did both.
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (down && event.getRepeatCount() == 0) resumePlayback();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (down && event.getRepeatCount() == 0) pausePlayback();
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
            case KeyEvent.KEYCODE_MENU:
                // Sleep timer toggle (0.5.0): MENU is not transport
                // anywhere else in this player, and the state is
                // announced both as a badge and in the OSD meta line.
                if (down && event.getRepeatCount() == 0) {
                    sleepAfterEpisode = !sleepAfterEpisode;
                    flashBadge(sleepAfterEpisode
                            ? "Таймер сна: стоп после этой серии"
                            : "Таймер сна: выключен");
                    showOsd();
                }
                return true;
            case KeyEvent.KEYCODE_MEDIA_NEXT:
                if (down && event.getRepeatCount() == 0) skipToNext();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PREVIOUS:
                if (down) seekBy(-SEEK_MEDIA_KEY_MS);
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
        cancelDelayedFinish();
        if (!prepared || resolvingNext) return;
        if (choosing) { confirmResumeChoice(); return; }
        if (endPanelActive || isPausedNow()) resumePlayback();
        else pausePlayback();
    }

    private void seekBy(long deltaMs) {
        if (!prepared || resolvingNext) return;
        try {
            long dur = video.getDuration();
            long pos = video.getCurrentPosition();
            if (dur <= 0) return;
            long target = Math.max(0, Math.min(dur - 500, pos + deltaMs));
            video.seekTo((int) target);
            saveSeekPosition(target);
        } catch (IllegalStateException ignored) { }
        showOsd();
        publishState();
    }

    private void recordPosition(long position, long duration, boolean seek) {
        String root = initialPlay ? null : getIntent().getStringExtra("progress_key");
        PlayerProgressStore.record(this, progressKey, position, duration, seek, root, title);
    }

    /** Persist the current position under progress_key (no-op without
     *  one). PlayerProgressStore applies the 95% finished rule. */
    private void saveProgress() {
        // An unconfirmed preview is rewound by 5 s. A completed decoder can
        // report zero. Neither is a new viewing position on exit/replacement.
        if (progressKey.isEmpty() || video == null || !prepared || choosing
                || resolvingNext || progressSavedOnExit || pausedSeek) return;
        try {
            long position = video.getCurrentPosition();
            if (position == seekTargetMs) return;
            seekTargetMs = -1;
            recordPosition(position, video.getDuration(), false);
        } catch (IllegalStateException ignored) { }
    }

    /** A seek alone never finishes a play, even in the last 5%. */
    private void saveSeekPosition(long target) {
        if (progressKey.isEmpty() || video == null || !prepared) return;
        try {
            // getCurrentPosition can still point at the previous frame.
            pausedSeek = !video.isPlaying();
            seekTargetMs = target;
            progressSavedOnExit = false;
            recordPosition(target, video.getDuration(), true);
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
        playGeneration++;
        ui.removeCallbacksAndMessages(null);
        if (session != null) {
            try {
                session.setActive(false);
                session.release();
            } catch (Exception ignored) { }
            session = null;
        }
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
