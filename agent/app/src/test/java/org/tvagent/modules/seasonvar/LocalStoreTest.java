package org.tvagent.modules.seasonvar;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.tvagent.PlayerProgressStore;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30)
public class LocalStoreTest {
    private static final String URL = "/serial-7";
    private final Context app = RuntimeEnvironment.getApplication();

    @Before public void clear() {
        LocalStore.store(app).edit().clear().commit();
        PlayerProgressStore.store(app).edit().clear().commit();
    }

    private void seed(boolean finished) {
        LocalStore.saveProgress(app, URL, "Show", 7, "poster", "A", 2, "Two", 8, -1);
        LocalStore.updatePosition(app, URL, "A", 2, 41000, 120000, finished);
    }

    private void checkMetadata(JSONObject p) throws Exception {
        assertEquals(7, p.getInt("page_id"));
        assertEquals("poster", p.getString("poster"));
        assertEquals(8, p.getInt("episodes_total"));
    }

    @Test public void shortSaveMergesTheSameEpisodeIncludingDurationAndLastKeys() throws Exception {
        seed(false);
        SeasonvarModule.saveResume(app, URL, "Show", "Two", 2, "A");
        JSONObject p = LocalStore.getProgress(app, URL);
        checkMetadata(p);
        assertEquals(120000, p.getLong("duration_ms"));
        assertFalse(p.getBoolean("position_finished"));
        assertEquals(41000, LocalStore.getResumePositionMs(app, URL, "A", 2));
        assertEquals(1, LocalStore.getAllProgress(app).length());
        JSONObject last = LocalStore.resumeState(app);
        for (String k : new String[]{"url", "title", "episode", "episode_title", "translation"})
            assertEquals(k, p.get(k), last.get(k));
    }

    @Test public void finishedSurvivesUnknownPositionButExplicitZeroRestarts() throws Exception {
        seed(true);
        LocalStore.saveProgress(app, URL, "Show", "A", 2, "Two");
        assertTrue(LocalStore.isProgressFinished(app, URL));
        assertEquals(0, LocalStore.getResumePositionMs(app, URL, "A", 2));
        LocalStore.saveProgress(app, URL, "Show", 0, null, "A", 2, "Two", 0, 0);
        assertFalse(LocalStore.isProgressFinished(app, URL));
        assertEquals(0, LocalStore.getProgress(app, URL).getLong("position_ms"));
    }

    @Test public void changingEpisodeOrVoiceCannotInheritOrReceiveLatePosition() throws Exception {
        seed(false);
        LocalStore.saveProgress(app, URL, "Show", "A", 3, "Three");
        LocalStore.updatePosition(app, URL, "A", 2, 90000, 120000, true);
        JSONObject p = LocalStore.getProgress(app, URL);
        checkMetadata(p);
        assertFalse(p.has("position_ms"));
        assertFalse(p.has("duration_ms"));
        LocalStore.updatePosition(app, URL, "A", 3, 56000, 120000, true);
        LocalStore.saveProgress(app, URL, "Show", "B", 3, "Three");
        LocalStore.updatePosition(app, URL, "A", 3, 99000, 120000, false);
        p = LocalStore.getProgress(app, URL);
        checkMetadata(p);
        assertFalse(p.has("position_ms"));
        assertFalse(p.has("duration_ms"));
        assertFalse(p.has("position_finished"));
        assertEquals("B", LocalStore.resumeState(app).getString("translation"));
        assertEquals(3, LocalStore.resumeState(app).getInt("episode"));
    }

    @Test public void defaultVoiceAndExplicitRewindUseTheSameKey() {
        LocalStore.saveProgress(app, URL, "Show", null, 2, "Two");
        LocalStore.updatePosition(app, URL, "0", 2, 51000, 210000, false);
        assertEquals(51000, LocalStore.getResumePositionMs(app, URL, null, 2));
        LocalStore.saveProgress(app, URL, "Show", 0, null, "0", 2, "Two", 0, 0);
        assertEquals(0, LocalStore.getResumePositionMs(app, URL, null, 2));
    }

    @Test public void unreadableProgressDoesNotMoveLegacyResumeOrReplaceTheList() {
        seed(false);
        SharedPreferences p = LocalStore.store(app);
        String before = LocalStore.resumeState(app).toString();
        String truncated = "[{\"url\":\"/other\"},";
        p.edit().putString(LocalStore.KEY_PROGRESS, truncated).commit();
        assertEquals(0, LocalStore.getAllProgress(app).length());
        LocalStore.saveProgress(app, "/new", "Other", "B", 4, "Four");
        assertEquals(truncated, p.getString(LocalStore.KEY_PROGRESS, ""));
        assertEquals(before, LocalStore.resumeState(app).toString());
    }

    @Test public void historyIsBoundedUniqueAndRemovalClearsLegacyResume() throws Exception {
        for (int i = 0; i <= LocalStore.MAX_PROGRESS; ++i)
            LocalStore.saveProgress(app, "/s" + i, "Show", "A", 1, "One");
        LocalStore.saveProgress(app, "/s1", "Show", "B", 3, "Three");
        JSONArray all = LocalStore.getAllProgress(app);
        assertEquals(LocalStore.MAX_PROGRESS, all.length());
        assertNull(LocalStore.getProgress(app, "/s0"));
        assertEquals("/s1", all.getJSONObject(0).getString("url"));
        LocalStore.removeProgress(app, "/s1");
        assertNull(LocalStore.resumeState(app));
        assertNull(LocalStore.getProgress(app, "/s1"));
        assertEquals(LocalStore.MAX_PROGRESS - 1, LocalStore.getAllProgress(app).length());
    }

    @Test public void foldedPlayerPositionIsStillAvailableAndFreshSaveReopensFold() throws Exception {
        String key = PlayerProgressStore.seasonvarKey(URL, "B", 2);
        PlayerProgressStore.save(app, key, 51000, 120000);
        PlayerProgressStore.markFolded(app, key);
        JSONObject record = PlayerProgressStore.get(app, key);
        assertFalse(PlayerProgressStore.foldNeeded(record));
        assertEquals(51000, record.getLong("position_ms"));
        PlayerProgressStore.save(app, key, 114000, 120000);
        record = PlayerProgressStore.get(app, key);
        assertTrue(PlayerProgressStore.foldNeeded(record));
        assertTrue(record.getBoolean("finished"));
        assertEquals(0, record.getLong("position_ms"));
        PlayerProgressStore.saveSeek(app, key, 115000, 120000);
        assertFalse(PlayerProgressStore.get(app, key).getBoolean("finished"));
    }
}
