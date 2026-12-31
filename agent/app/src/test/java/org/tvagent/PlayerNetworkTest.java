package org.tvagent;

import static android.view.KeyEvent.*;
import static org.junit.Assert.*;
import static org.robolectric.util.ReflectionHelpers.getField;

import android.content.Intent;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.tvagent.modules.media.MediaModule;
import org.tvagent.modules.seasonvar.SeasonvarClient;

@RunWith(RobolectricTestRunner.class)
public class PlayerNetworkTest extends PlayerHarness {
    private static final String FRESH = "{play:{file:'//video.invalid/fresh'}}";
    private static final String RESOLVED = "https://video.invalid/fresh";
    private PlaybackRelay server;

    private String relay(boolean hold, String... responses) throws Exception {
        server = new PlaybackRelay(hold, responses);
        Prefs.save(app, server.address(), "fixture", "Test", "test-token");
        return SeasonvarClient.playUrl(app, SHOW, "A", 2);
    }

    @After public void closeRelay() throws Exception {
        if (server != null) server.close();
    }

    private void waitFor(BooleanSupplier done) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (!done.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(5);
            idle(0);
        }
        assertTrue("resolver did not finish, requests=" + server.calls.get(), done.getAsBoolean());
    }

    private boolean resolved() {
        return !(boolean) getField(player, "resolvingNext");
    }

    private void next(String url, String fallback) {
        open(queue(fallback).putStringArrayListExtra("next_resolve_urls", list(url)));
        press(KEYCODE_MEDIA_NEXT);
    }

    @Test public void transientFailureRetriesBeforeUsingBakedFile() throws Exception {
        next(relay(false, null, FRESH), SECOND);
        waitFor(this::resolved);
        assertEquals(2, server.calls.get());
        assertEquals("test-token", server.token);
        assertEquals(RESOLVED, decoder.getVideoURIString());
    }

    @Test public void nullFileAndMalformedBodyFallBackExactlyAfterTwoAttempts() throws Exception {
        next(relay(false, "{play:{file:null}}", "broken"), SECOND);
        waitFor(this::resolved);
        assertEquals(SECOND, decoder.getVideoURIString());
        assertEquals(2, server.calls.get());
        assertFalse(visible("endPanel"));
    }

    @Test public void noFallbackShowsErrorAndPlayPauseRetriesSameEpisode() throws Exception {
        next(relay(false, "{ok:false}", "{file:null}", "{file:'//video.invalid/fresh'}"), "");
        waitFor(this::resolved);
        assertTrue(visible("endPanel"));
        assertTrue(text("endHint").contains("снова"));
        assertEquals(2, server.calls.get());
        idle(11000);
        assertFalse(player.isFinishing());
        assertEquals(2, server.calls.get());
        assertTrue(PlayerActivity.handleCommandKey(KEYCODE_MEDIA_PLAY_PAUSE));
        idle(0);
        waitFor(this::resolved);
        assertEquals(3, server.calls.get());
        assertEquals(RESOLVED, decoder.getVideoURIString());
        prepared();
        video.seekTo(39000);
        press(KEYCODE_MEDIA_PAUSE);
        assertEquals(39000, saved(A2));
    }

    @Test public void slowBodyDoesNotRestartOldEpisodeOrConsumeTwoQueueItems() throws Exception {
        next(relay(true, FRESH), SECOND);
        assertTrue(server.arrived.await(5, TimeUnit.SECONDS));
        press(KEYCODE_MEDIA_NEXT);
        press(KEYCODE_MEDIA_PLAY);
        idle(5500);
        assertFalse(video.isPlaying());
        assertFalse(player.isFinishing());
        assertTrue(visible("spinner"));
        server.release.countDown();
        waitFor(this::resolved);
        assertEquals(RESOLVED, decoder.getVideoURIString());
        assertEquals(1, server.calls.get());
    }

    private Thread pendingRequest() {
        // The relay is holding this request. Join its producer before
        // draining the main looper so a stale callback cannot pass by luck.
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("player-next-resolve") && t.isAlive())
                .findFirst().orElseThrow(AssertionError::new);
    }

    @Test public void failedResponseAfterExitDoesNotRetryOrLaunchBakedFile() throws Exception {
        next(relay(true, "{ok:false}", FRESH), SECOND);
        assertTrue(server.arrived.await(5, TimeUnit.SECONDS));
        Thread worker = pendingRequest();
        press(KEYCODE_MEDIA_STOP);
        controller.close();
        controller = null;
        server.release.countDown();
        worker.join(5000);
        assertFalse(worker.isAlive());
        idle(0);
        assertNull(PlayerActivity.instance);
        assertEquals(1, server.calls.get());
        assertEquals(FIRST, decoder.getVideoURIString());
        assertNull(PlayerProgressStore.get(app, A2));
    }

    @Test public void lateReplyCannotReplaceNewIntentOrStartAnotherAttempt() throws Exception {
        next(relay(true, FRESH), SECOND);
        assertTrue(server.arrived.await(5, TimeUnit.SECONDS));
        Thread worker = pendingRequest();
        controller.newIntent(intent("https://video.invalid/replaced", B1));
        prepared();
        server.release.countDown();
        worker.join(5000);
        assertFalse("worker did not post its reply", worker.isAlive());
        idle(0);
        assertEquals("https://video.invalid/replaced", decoder.getVideoURIString());
        assertEquals(1, server.calls.get());
        assertNull(PlayerProgressStore.get(app, A2));
    }

    @Test public void relayResolveOnlyQueueKeepsTitleKeyVoiceAndSeasonFinale() throws Exception {
        new MediaModule(app).handle("media.play", new JSONObject()
                .put("url", FIRST).put("progress_key", A1)
                .put("translation_label", "Voice A")
                .put("next_resolve_urls", new JSONArray().put(relay(false, FRESH)))
                .put("next_keys", new JSONArray().put(A2))
                .put("next_titles", new JSONArray().put("Show — Two"))
                .put("next_season_final", true));
        open(Shadows.shadowOf(app).getNextStartedActivity());
        press(KEYCODE_MEDIA_NEXT);
        waitFor(this::resolved);
        prepared();
        video.seekTo(21000);
        press(KEYCODE_MEDIA_PAUSE);
        assertEquals(21000, saved(A2));
        assertTrue(text("osdTitle").contains("Two"));
        assertTrue(text("osdMeta").contains("Voice A"));
        complete();
        assertTrue(text("centerBadge").contains("сезона"));
    }

    @Test public void relayKeepsHolesInParallelArrays() throws Exception {
        new MediaModule(app).handle("media.play", new JSONObject()
                .put("url", FIRST)
                .put("next_urls", new JSONArray().put(JSONObject.NULL).put(SECOND))
                .put("next_resolve_urls", new JSONArray().put("resolve").put(""))
                .put("next_keys", new JSONArray().put("").put(A2))
                .put("next_subtitles", new JSONArray().put("").put("sub")));
        Intent play = Shadows.shadowOf(app).getNextStartedActivity();
        assertEquals(list("", SECOND), play.getStringArrayListExtra("next_urls"));
        assertEquals(list("resolve", ""), play.getStringArrayListExtra("next_resolve_urls"));
        assertEquals(list("", A2), play.getStringArrayListExtra("next_keys"));
        assertEquals(list("", "sub"), play.getStringArrayListExtra("next_subtitles"));
    }

    @Test public void initialCardPlayAcceptsDelayedBody() throws Exception {
        relay(true, "{ok:true,play:{file:'https://video.invalid/fresh'}}");
        FutureTask<JSONObject> response = new FutureTask<>(
                () -> SeasonvarClient.get(app, "play", "?episode=1"));
        new Thread(response, "test-card-request").start();
        try {
            assertTrue(server.arrived.await(5, TimeUnit.SECONDS));
            // Set TVAGENT_TEST_DELAY_MS=21000 to exercise the old 20 s read timeout.
            String delay = System.getenv("TVAGENT_TEST_DELAY_MS");
            if (delay != null) Thread.sleep(Long.parseLong(delay));
            if (response.isDone()) response.get(); // propagate an early timeout
            assertFalse(response.isDone());
        } finally {
            server.release.countDown();
        }
        assertEquals(RESOLVED, response.get(8, TimeUnit.SECONDS)
                .getJSONObject("play").getString("file"));
    }
}
