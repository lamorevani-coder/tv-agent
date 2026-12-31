package org.tvagent;

import static android.view.KeyEvent.*;
import static org.junit.Assert.*;

import android.view.KeyEvent;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

@RunWith(RobolectricTestRunner.class)
public class PlayerActivityTest extends PlayerHarness {
    @Test public void tickingPauseSeekAndStopSaveTheActiveKeyOnly() throws Exception {
        open(intent(FIRST, A1));
        video.seekTo(17000);
        idle(4999);
        assertNull(PlayerProgressStore.get(app, A1));
        idle(1);
        assertEquals(17000, saved(A1));
        video.seekTo(23000);
        press(KEYCODE_MEDIA_PAUSE);
        assertEquals(23000, saved(A1));
        press(KEYCODE_DPAD_RIGHT);
        assertEquals(33000, saved(A1));
        press(KEYCODE_MEDIA_PLAY);
        video.seekTo(47000);
        press(KEYCODE_MEDIA_STOP);
        assertTrue(player.isFinishing());
        assertEquals(47000, saved(A1));
        assertNull(PlayerProgressStore.get(app, A2));
    }

    @Test public void unconfirmedChoiceSurvivesBackgroundWithoutAnotherRewind() throws Exception {
        PlayerProgressStore.save(app, A1, 62000, 120000);
        open(intent(FIRST, A1));
        assertTrue(visible("choicePanel"));
        assertFalse(video.isPlaying());
        assertEquals(57000, video.getCurrentPosition());
        controller.pause().stop();
        assertEquals(62000, saved(A1));
    }

    @Test public void replacingChoiceDoesNotChangeOtherVoiceAndRestartIsExplicit() throws Exception {
        PlayerProgressStore.save(app, A1, 62000, 120000);
        PlayerProgressStore.save(app, B1, 86000, 120000);
        open(intent(FIRST, A1));
        controller.newIntent(intent(SECOND, B1).putExtra("translation_label", "Voice B"));
        prepared();
        assertEquals(81000, video.getCurrentPosition());
        assertTrue(text("osdMeta").contains("Voice B"));
        press(KEYCODE_DPAD_RIGHT);
        press(KEYCODE_DPAD_CENTER);
        assertEquals(0, saved(B1));
        assertEquals(62000, saved(A1));
        assertTrue(video.isPlaying());
    }

    @Test public void replacementStopsPlayingTargetUntilResumeConfirmed() {
        PlayerProgressStore.save(app, B1, 77000, 120000);
        open(intent(FIRST, A1));
        assertTrue(video.isPlaying());
        controller.newIntent(intent(SECOND, B1));
        prepared();
        assertTrue(visible("choicePanel"));
        assertFalse(video.isPlaying());
        press(KEYCODE_DPAD_CENTER);
        assertTrue(video.isPlaying());
        assertEquals(72000, video.getCurrentPosition());
    }

    @Test public void pausedSeekIntoLastFivePercentThenBackIsNotCompletion() throws Exception {
        open(intent(FIRST, A1));
        video.seekTo(106000);
        press(KEYCODE_MEDIA_PAUSE);
        press(KEYCODE_DPAD_RIGHT);
        assertEquals(116000, saved(A1));
        player.onBackPressed();
        assertFalse(PlayerProgressStore.get(app, A1).getBoolean("finished"));
        assertEquals(116000, saved(A1));
    }

    @Test public void unfinishedSeekBookmarkNearTheEndSurvivesReopening() {
        open(intent(FIRST, A1));
        decoder.setDuration(2400000);
        press(KEYCODE_MEDIA_PAUSE);
        Session.callback.onSeekTo(2350000);
        controller.newIntent(intent(FIRST, A1));
        decoder.getOnPreparedListener().onPrepared(null);
        assertTrue(visible("choicePanel"));
        assertEquals(2345000, video.getCurrentPosition());
    }

    @Test public void manualNextSavesSkippedEpisodeAndResumesQueuedOneWithoutPrompt() throws Exception {
        PlayerProgressStore.save(app, A2, 65000, 120000);
        open(queue(SECOND));
        video.seekTo(18000);
        press(KEYCODE_MEDIA_NEXT);
        assertEquals(18000, saved(A1));
        assertEquals(SECOND, decoder.getVideoURIString());
        prepared();
        assertFalse(visible("choicePanel"));
        assertEquals(60000, video.getCurrentPosition());
        assertTrue(text("osdTitle").contains("Two"));
        assertTrue(text("osdMeta").contains("Субтитры"));
        video.seekTo(70000);
        press(KEYCODE_MEDIA_PAUSE);
        assertEquals(70000, saved(A2));
        assertEquals(18000, saved(A1));
    }

    @Test public void cancelledCountdownStillAllowsManualNext() {
        open(queue(SECOND));
        complete();
        idle(9000);
        press(KEYCODE_DPAD_UP);
        idle(2000);
        assertEquals(FIRST, decoder.getVideoURIString());
        assertTrue(visible("endPanel"));
        press(KEYCODE_DPAD_CENTER);
        assertEquals(SECOND, decoder.getVideoURIString());
    }

    @Test public void sleepDisabledRestoresTenSecondAdvance() {
        open(queue(SECOND));
        press(KEYCODE_MENU);
        assertTrue(text("osdMeta").contains("Стоп после серии"));
        press(KEYCODE_MENU);
        assertFalse(text("osdMeta").contains("Стоп после серии"));
        complete();
        idle(9900);
        assertEquals(FIRST, decoder.getVideoURIString());
        idle(250);
        assertEquals(SECOND, decoder.getVideoURIString());
    }

    @Test public void sleepIgnoresHeldMenuAndStopsInsteadOfAdvancing() throws Exception {
        open(queue(SECOND));
        press(KEYCODE_MENU);
        player.dispatchKeyEvent(new KeyEvent(1, 2, ACTION_DOWN, KEYCODE_MENU, 1));
        assertTrue(text("osdMeta").contains("Стоп после серии"));
        complete();
        assertTrue(PlayerProgressStore.get(app, A1).getBoolean("finished"));
        assertFalse(visible("endPanel"));
        idle(2999);
        assertFalse(player.isFinishing());
        idle(1);
        assertTrue(player.isFinishing());
        assertEquals(FIRST, decoder.getVideoURIString());
        assertNull(PlayerProgressStore.get(app, A2));
    }

    @Test public void sleepNoticeRemainsVisibleWhilePaused() {
        open(queue(SECOND));
        press(KEYCODE_MEDIA_PAUSE);
        press(KEYCODE_MENU);
        idle(500);
        assertTrue(visible("centerBadge"));
        assertTrue(text("centerBadge"), text("centerBadge").contains("Таймер сна"));
        idle(2500);
        assertEquals("❚❚", text("centerBadge"));
    }

    @Test public void replacementCancelsFinishAndDoesNotInheritConsumedTimer() throws Exception {
        open(queue(SECOND));
        press(KEYCODE_MENU);
        complete();
        idle(2000);
        controller.newIntent(intent("https://video.invalid/b", B1)
                .putStringArrayListExtra("next_urls", list(SECOND)));
        prepared();
        idle(1500);
        assertFalse(player.isFinishing());
        assertTrue(PlayerProgressStore.get(app, A1).getBoolean("finished"));
        assertFalse(text("osdMeta").contains("Стоп после серии"));
        complete();
        assertTrue(visible("endPanel"));
    }

    @Test public void remoteAndRelayCancelFinaleAndKeepFinishedOnExit() throws Exception {
        open(intent(FIRST, A1).putExtra("next_season_final", true));
        complete();
        assertTrue(text("centerBadge").contains("сезона"));
        press(KEYCODE_DPAD_DOWN);
        idle(3200);
        assertFalse(player.isFinishing());
        controller.newIntent(intent(SECOND, A2).putExtra("next_final", true));
        prepared();
        complete();
        assertTrue(PlayerActivity.handleCommandKey(KEYCODE_MEDIA_PAUSE));
        idle(3200);
        assertFalse(player.isFinishing());
        PlayerActivity.stopFromCommand();
        assertTrue(PlayerProgressStore.get(app, A1).getBoolean("finished"));
        assertTrue(PlayerProgressStore.get(app, A2).getBoolean("finished"));
    }

    @Test public void mediaSessionReplayAlsoCancelsPendingFinishAndSavesNewPlay() throws Exception {
        open(intent(FIRST, A1).putExtra("next_final", true));
        complete();
        idle(1800);
        assertNotNull(Session.callback);
        Session.callback.onPlay();
        video.seekTo(13000);
        idle(1500);
        assertFalse(player.isFinishing());
        Session.callback.onPause();
        assertEquals(13000, saved(A1));
    }

    @Test public void sessionPauseCancelsAutomaticAdvance() {
        open(queue(SECOND));
        complete();
        assertNotNull(Session.callback);
        Session.callback.onPause();
        idle(11000);
        assertEquals(FIRST, decoder.getVideoURIString());
        assertTrue(visible("endPanel"));
    }

    @Test public void delayedDurationDoesNotTurnTheResumeSeekNegative() {
        PlayerProgressStore.save(app, B1, 77000, 120000);
        open(intent(FIRST, A1));
        controller.newIntent(intent(SECOND, B1));
        decoder.setDuration(-1);
        decoder.getOnPreparedListener().onPrepared(null);
        assertTrue(visible("choicePanel"));
        assertEquals(72000, video.getCurrentPosition());
    }

    @Test public void seekWhilePlayingStillCapturesNewPositionBeforeNextTick() throws Exception {
        open(intent(FIRST, A1));
        video.seekTo(24000);
        press(KEYCODE_DPAD_RIGHT);
        assertEquals(34000, saved(A1));
        video.seekTo(36500);
        press(KEYCODE_MEDIA_PAUSE);
        assertEquals(36500, saved(A1));
    }

    @Test public void nextDuringSleepGraceDoesNotCloseNewEpisode() throws Exception {
        open(queue(SECOND));
        press(KEYCODE_MENU);
        complete();
        idle(2500);
        press(KEYCODE_MEDIA_NEXT);
        prepared();
        idle(1000);
        assertFalse(player.isFinishing());
        assertEquals(SECOND, decoder.getVideoURIString());
        assertTrue(PlayerProgressStore.get(app, A1).getBoolean("finished"));
        assertFalse(text("osdMeta").contains("Стоп после серии"));
    }

    @Test public void mediaSessionSeeksCannotDismissChoiceOrAlterItsBookmark() throws Exception {
        PlayerProgressStore.save(app, A1, 77000, 120000);
        open(intent(FIRST, A1));
        Session.callback.onSeekTo(12000);
        Session.callback.onSkipToPrevious();
        assertTrue(PlayerActivity.handleCommandKey(KEYCODE_MEDIA_PREVIOUS));
        idle(0);
        assertTrue(visible("choicePanel"));
        assertEquals(72000, video.getCurrentPosition());
        press(KEYCODE_BACK);
        assertTrue(player.isFinishing());
        assertEquals(77000, saved(A1));
    }

    @Test public void sessionSeekCancelsCloseAndNeverMarksASeekAsFinished() throws Exception {
        open(intent(FIRST, A1).putExtra("next_final", true));
        complete();
        idle(2700);
        Session.callback.onSeekTo(118000);
        idle(1000);
        assertFalse(player.isFinishing());
        Session.callback.onStop();
        assertEquals(118000, saved(A1));
        assertFalse(PlayerProgressStore.get(app, A1).getBoolean("finished"));
    }

    @Test public void withoutProgressKeyNoBookmarkIsCreated() {
        open(intent(FIRST, ""));
        video.seekTo(30000);
        idle(5500);
        press(KEYCODE_MEDIA_PAUSE);
        complete();
        assertTrue(PlayerProgressStore.store(app).getAll().isEmpty());
    }
}
