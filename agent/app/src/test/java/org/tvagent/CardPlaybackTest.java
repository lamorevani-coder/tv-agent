package org.tvagent;

import static android.view.KeyEvent.*;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.getField;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.view.ViewGroup;
import android.widget.TextView;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.tvagent.modules.seasonvar.CardScreen;
import org.tvagent.modules.seasonvar.LocalStore;
import org.tvagent.modules.seasonvar.ScreenHost;

/** The real card and its HTTP client. Deliver UI callbacks in a controlled order. */
@RunWith(RobolectricTestRunner.class)
public class CardPlaybackTest extends PlayerHarness implements ScreenHost {
    private static final String CARD = "{ok:true,card:{title:'Show',translations:["
            + "{key:'A',label:'Voice A',episodes:[{title:'One',file:'" + FIRST
            + "'},{title:'Two',file:'" + SECOND + "'}]},"
            + "{key:'B',label:'Voice B',episodes:[{title:'One B',file:'https://video.invalid/b'}]}]}}";
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final BlockingQueue<Runnable> replies = new LinkedBlockingQueue<>();
    private ActivityController<Activity> screen;
    private PlaybackRelay relay;
    private CardScreen card;
    private ViewGroup episodes;
    private ViewGroup voices;

    @Before public void showCard() throws Exception {
        relay = new PlaybackRelay(false, CARD, "{ok:true,play:{file:'" + FIRST + "'}}",
                "{ok:true,play:{file:null}}");
        Prefs.save(app, relay.address(), "fixture", "Test", "test-token");
        screen = Robolectric.buildActivity(Activity.class).setup();
        card = new CardScreen(ctx(), this, SHOW);
        screen.get().setContentView(card);
        deliver();
        episodes = getField(card, "episodesGrid");
        voices = getField(card, "translationsRow");
        assertEquals(2, episodes.getChildCount());
        assertEquals(2, voices.getChildCount());
    }

    private Runnable reply() throws Exception {
        Runnable result = replies.poll(8, TimeUnit.SECONDS);
        assertNotNull("missing card response", result);
        return result;
    }

    private void deliver() throws Exception { reply().run(); }

    @After public void closeCard() throws Exception {
        io.shutdownNow();
        if (relay != null) relay.close();
        if (screen != null) screen.close();
    }

    @Test public void previousVoiceReplyCannotUndoTheNewChoice() throws Exception {
        episodes.getChildAt(0).performClick();
        Runnable late = reply();
        voices.getChildAt(1).performClick();
        late.run();
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        assertNull(LocalStore.resumeState(app));
        assertEquals("B", LocalStore.getPreferredTranslation(app, SHOW));
        assertEquals(1, episodes.getChildCount());
        episodes.getChildAt(0).performClick();
        deliver();
        Intent chosen = Shadows.shadowOf(app).getNextStartedActivity();
        assertEquals(B1, chosen.getStringExtra("progress_key"));
        assertEquals("https://video.invalid/b", chosen.getStringExtra("url"));
        assertTrue(relay.path.contains("translation=B"));
        assertEquals("Voice B", chosen.getStringExtra("translation_label"));
    }

    @Test public void onlyLastEpisodeClickCanLaunchOrCommitProgress() throws Exception {
        episodes.getChildAt(0).performClick();
        Runnable first = reply();
        episodes.getChildAt(1).performClick();
        first.run();
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        assertNull(LocalStore.getProgress(app, SHOW));
        deliver();
        Intent chosen = Shadows.shadowOf(app).getNextStartedActivity();
        assertEquals(A2, chosen.getStringExtra("progress_key"));
        assertEquals(SECOND, chosen.getStringExtra("url"));
        assertEquals(2, LocalStore.resumeState(app).getInt("episode"));
    }

    @Test public void detachedCardCannotLaunchPlayer() throws Exception {
        episodes.getChildAt(0).performClick();
        Runnable late = reply();
        screen.get().setContentView(new TextView(ctx()));
        late.run();
        assertNull(Shadows.shadowOf(app).getNextStartedActivity());
        assertNull(LocalStore.resumeState(app));
    }

    @Test public void returningFromQueuedEpisodeAdvancesCardAndLegacyResumeTogether() throws Exception {
        episodes.getChildAt(0).performClick();
        deliver();
        Intent play = Shadows.shadowOf(app).getNextStartedActivity();
        // Direct queue path. Resolve-only transitions are covered by PlayerNetworkTest.
        play.removeExtra("next_resolve_urls");
        open(play);
        video.seekTo(24000);
        press(KEYCODE_MEDIA_NEXT);
        prepared();
        video.seekTo(63000);
        press(KEYCODE_MEDIA_STOP);
        assertEquals(63000, saved(A2));
        card.onReturnFromPlayer();
        JSONObject last = LocalStore.resumeState(app);
        assertEquals(2, last.getInt("episode"));
        assertEquals("Two", last.getString("episode_title"));
        assertEquals(63000, LocalStore.getResumePositionMs(app, SHOW, "A", 2));
        assertEquals(24000, saved(A1));
        assertFalse(PlayerProgressStore.foldNeeded(PlayerProgressStore.get(app, A2)));
        TextView watch = getField(card, "watchButton");
        assertTrue(watch.getText().toString(), watch.getText().toString().contains("1:03"));
        card.onReturnFromPlayer();
        assertEquals(2, LocalStore.resumeState(app).getInt("episode"));
    }

    @Test public void staleQueueFromAnotherVoiceCannotClobberNewPlayback() throws Exception {
        open(queue(SECOND));
        press(KEYCODE_MEDIA_NEXT);
        prepared();
        video.seekTo(51000);
        press(KEYCODE_MEDIA_STOP);
        LocalStore.saveProgress(app, SHOW, "Show", "B", 1, "One B");
        LocalStore.updatePosition(app, SHOW, "B", 1, 19000, 120000, false);
        card.onReturnFromPlayer();
        assertEquals(19000, LocalStore.getResumePositionMs(app, SHOW, "B", 1));
        assertEquals(51000, saved(A2));
    }

    @Test public void staleSameVoiceQueueCannotAdvanceANewerExplicitSelection() throws Exception {
        open(queue(SECOND));
        press(KEYCODE_MEDIA_NEXT);
        prepared();
        video.seekTo(51000);
        press(KEYCODE_MEDIA_STOP);
        idle(1000);
        LocalStore.saveProgress(app, SHOW, "Show", "A", 1, "One");
        LocalStore.updatePosition(app, SHOW, "A", 1, 30000, 120000, false);
        card.onReturnFromPlayer();
        assertEquals(30000, LocalStore.getResumePositionMs(app, SHOW, "A", 1));
        assertEquals(1, LocalStore.resumeState(app).getInt("episode"));
    }

    @Test public void completedQueueRecordIsNotOverwrittenByOlderEpisodeOnSecondReturn() throws Exception {
        LocalStore.saveProgress(app, SHOW, "Show", 7, "poster", "A", 1, "One", 2, -1);
        open(queue(SECOND).putExtra("next_final", true));
        complete();
        press(KEYCODE_DPAD_CENTER);
        prepared();
        complete();
        card.onReturnFromPlayer();
        card.onReturnFromPlayer();
        JSONObject p = LocalStore.getProgress(app, SHOW);
        assertEquals(2, p.getInt("episode"));
        assertEquals(7, p.getInt("page_id"));
        assertEquals("poster", p.getString("poster"));
        assertEquals(2, p.getInt("episodes_total"));
        assertTrue(p.getBoolean("position_finished"));
        assertEquals(0, p.getLong("position_ms"));
        assertEquals(2, LocalStore.resumeState(app).getInt("episode"));
    }

    @Override public Context ctx() { return screen.get(); }
    @Override public ExecutorService io() { return io; }
    @Override public void post(Runnable r) { replies.add(r); }
    @Override public void toast(String text) { fail(text); }
    @Override public void openSerial(String url) { fail(); }
    @Override public void openSerial(String url, int ep, String voice) { fail(); }
    @Override public void goHome() { fail(); }
    @Override public void goCatalog() { fail(); }
    @Override public void goSearch() { fail(); }
    @Override public void goMySeries() { fail(); }
    @Override public void goMyUpdates() { fail(); }
    @Override public void goTop() { fail(); }
    @Override public void goSoon() { fail(); }
    @Override public String sessionLabel() { return "Test"; }
    @Override public void refreshSession(Runnable done) { fail(); }
}
