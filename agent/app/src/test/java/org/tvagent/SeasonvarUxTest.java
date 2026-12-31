package org.tvagent;

import static android.view.KeyEvent.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
import static org.robolectric.util.ReflectionHelpers.getField;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.LooperMode;
import org.tvagent.modules.seasonvar.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 30, qualifiers = "w960dp-h540dp-land-xhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
public class SeasonvarUxTest {
    private static final String SHOW = "/show/1";
    private static final String[] TITLES = {"Северный экспресс", "Маяк у фьорда", "Зимний Киото",
            "Долина рассвета", "Хрустальный грот", "Праздничная площадь", "Дом над облаками",
            "Озеро тишины", "Полярная станция", "Янтарный лес", "Сказочный замок", "Арктическая ночь"};
    private Context app;
    private PlaybackRelay relay;
    private ActivityController<SeasonvarActivity> controller;
    private SeasonvarActivity activity;
    private ViewGroup root;
    private String response;

    @Before public void fixture() throws Exception {
        app = RuntimeEnvironment.getApplication();
        // Keyboard layout is session-scoped, but tests must also work in any order.
        org.robolectric.util.ReflectionHelpers.setStaticField(SearchScreen.class, "russianLayout", true);
        LocalStore.store(app).edit().clear().commit();
        JSONArray items = new JSONArray();
        for (int i = 1; i < TITLES.length; i++) {
            items.put(new JSONObject().put("title", TITLES[i]).put("url", "/show/" + (i + 1))
                    .put("year", 2026 - i % 4).put("genres", new JSONArray().put("Драма"))
                    .put("kinopoisk", 7 + (i * 3 % 16) / 10.0).put("imdb", 8.2));
        }
        JSONArray episodes = new JSONArray();
        for (int i = 1; i <= 16; i++) episodes.put(new JSONObject().put("title", "Серия " + i));
        JSONObject card = new JSONObject("{title:'Северный экспресс',title_en:'Northern Express',"
                + "year:2026,country:'Норвегия',genres:['Драма','Детектив'],kinopoisk:8.6,imdb:8.4,"
                + "age_limit:'16+',season_number:2,season_pages:[{season:1,url:'/show/0',page_id:101},"
                + "{season:2,url:'/show/1',page_id:102},{season:3,url:'/show/2',page_id:103}],"
                + "description:'Ночной поезд уходит на север. На последней станции перед перевалом "
                + "проводница обнаруживает в пустом купе чемодан с письмами из будущего. "
                + "За окном начинается метель, и связь с большой землёй обрывается.',"
                + "director:'Анна Берг',actors:['Эрик Даль','Марта Вест','Томас Винтер']}");
        card.put("translations", new JSONArray()
                .put(new JSONObject("{key:'a',label:'Студия Север'}").put("episodes", episodes))
                .put(new JSONObject("{key:'b',label:'Дубляж'}").put("episodes", episodes))
                .put(new JSONObject("{key:'c',label:'Оригинал с субтитрами'}").put("episodes", episodes)));
        response = new JSONObject().put("ok", true).put("session", "account")
                .put("items", items).put("card", card)
                .put("catalog", new JSONObject().put("items", items).put("total", items.length())
                        .put("pages", 1).put("page", 1)).toString();
    }

    private void seed() {
        LocalStore.saveProgress(app, SHOW, TITLES[0], 0, null, "a", 3, "Серия 3", 16, 0);
        LocalStore.updatePosition(app, SHOW, "a", 3, 1104000, 2640000, false);
        for (String title : TITLES) LocalStore.addSearchQuery(app, title);
    }

    private void start() throws Exception {
        String[] bodies = new String[30];
        Arrays.fill(bodies, response);
        relay = new PlaybackRelay(false, bodies);
        Prefs.save(app, relay.address(), "fixture", "Test", "test-token");
        controller = Robolectric.buildActivity(SeasonvarActivity.class).setup();
        activity = controller.get();
        root = activity.findViewById(android.R.id.content);
        root.requestFocusFromTouch();
        // Android TV starts in key navigation mode. Robolectric starts in touch mode.
        ((HomeScreen) screen()).focusEntry();
        settle();
    }

    private void settle() {
        shadowOf(Looper.getMainLooper()).idleFor(420, TimeUnit.MILLISECONDS);
    }

    private void until(BooleanSupplier ready) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!ready.getAsBoolean() && System.nanoTime() < end) {
            Thread.sleep(10);
            settle();
        }
        assertTrue("missing view after " + relay.path, ready.getAsBoolean());
        settle();
    }

    @After public void close() throws Exception {
        if (controller != null) controller.close();
        if (relay != null) relay.close();
    }

    private View screen() {
        return ((ViewGroup) getField(activity, "container")).getChildAt(0);
    }

    private void key(int code) {
        boolean handled = activity.dispatchKeyEvent(new KeyEvent(ACTION_DOWN, code));
        // A ViewRootImpl normally runs FocusFinder for unconsumed direction keys.
        if (!handled && root.findFocus() != null) {
            int dir = switch (code) {
                case KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT;
                case KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT;
                case KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN;
                case KEYCODE_DPAD_UP -> View.FOCUS_UP;
                default -> 0;
            };
            if (dir != 0) {
                View next = root.findFocus().focusSearch(dir);
                if (next != null) next.requestFocus(dir);
            }
        }
        activity.dispatchKeyEvent(new KeyEvent(ACTION_UP, code));
        settle();
    }

    private TextView textView(String label) {
        java.util.ArrayList<View> found = new java.util.ArrayList<>();
        root.findViewsWithText(found, label, View.FIND_VIEWS_WITH_TEXT);
        for (View v : found) if (v instanceof TextView && ((TextView) v).getText().toString().equals(label))
            return (TextView) v;
        return null;
    }

    private int artwork;
    private void pictures(View view) {
        if (view instanceof ImageView) {
            int number = 1 + artwork++ % 20;
            if (view.getParent() instanceof View frame && frame.getParent() instanceof View column
                    && column.getParent() instanceof TileView item) {
                for (int i = 0; i < TITLES.length; i++)
                    if (TITLES[i].equals(item.getTile().optString("title"))) number = i + 1;
            }
            File image = new File(System.getProperty("tvagent.winterDir"),
                    String.format(Locale.US, "snow_%02d.webp", number));
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = artwork == 1 ? 1 : 4;
            ((ImageView) view).setImageBitmap(BitmapFactory.decodeFile(image.getPath(), options));
        } else if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) pictures(group.getChildAt(i));
        }
    }

    // Optional real Android view captures. Demo posters come from the repo, never the CDN.
    private void invalidateTree(View view) {
        view.forceLayout();
        view.invalidate();
        if (view instanceof ViewGroup group)
            for (int i = 0; i < group.getChildCount(); i++) invalidateTree(group.getChildAt(i));
    }

    private void capture(String name, int firstPoster) throws Exception {
        String dir = System.getenv("SHOTS");
        if (dir == null || dir.isEmpty()) return;
        artwork = firstPoster - 1;
        pictures(screen());
        settle();
        System.out.println(name + " size " + root.getWidth() + "x" + root.getHeight());
        Bitmap frame = Bitmap.createBitmap(root.getWidth(), root.getHeight(), Bitmap.Config.ARGB_8888);
        invalidateTree(root);
        // Software view snapshots cannot reuse display lists from a previous frame.
        root.forceLayout();
        root.measure(View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
        root.draw(new Canvas(frame));
        try (FileOutputStream stream = new FileOutputStream(new File(dir, name + ".jpg"))) {
            assertTrue(frame.compress(Bitmap.CompressFormat.JPEG, 95, stream));
        }
        frame.recycle();
    }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void tvScreens() throws Exception {
        seed();
        start();
        until(() -> textView(TITLES[1]) != null);
        assertEquals(1920, root.getWidth());
        assertEquals(1080, root.getHeight());
        capture("home", 1);
        activity.goSearch();
        settle();
        capture("search", 2);
        textView(TITLES[11]).performClick();
        until(() -> ((FocusGrid) getField(screen(), "grid")).getTileCount() > 0);
        capture("results", 2);
        activity.goCatalog();
        until(() -> textView(TITLES[1]) != null);
        capture("catalog", 2);
        activity.openSerial(SHOW);
        until(() -> textView("Дубляж") != null);
        capture("card", 1);
        key(KEYCODE_DPAD_DOWN);
        key(KEYCODE_DPAD_DOWN);
        key(KEYCODE_DPAD_DOWN);
        capture("episode", 1);
        for (int i = 1; i < 9; i++)
            LocalStore.addToMySeries(app, "/show/" + (i + 1), TITLES[i]);
        activity.goMySeries();
        settle();
        capture("library", 2);
        activity.goMyUpdates();
        until(() -> grid().getTileCount() > 0);
        capture("updates", 2);
        activity.goTop();
        until(() -> grid().getTileCount() > 0);
        capture("top", 2);
        activity.goSoon();
        until(() -> grid().getTileCount() > 0);
        capture("soon", 2);
    }

    private void visible(View view) {
        assertNotNull(view);
        Rect rect = new Rect();
        String label = view instanceof TextView ? ((TextView) view).getText().toString() : String.valueOf(view);
        assertTrue(label, view.getGlobalVisibleRect(rect));
        assertTrue(label + " width " + rect, rect.width() + 1 >= view.getWidth());
        assertTrue(label + " height " + rect, rect.height() + 1 >= view.getHeight());
        if (view instanceof TextView) {
            TextView button = (TextView) view;
            assertTrue(label, button.getLayout().getHeight() <= view.getHeight()
                    - button.getPaddingBottom() - button.getPaddingTop() + 1);
        }
    }

    private FocusGrid grid() { return getField(screen(), "grid"); }

    private void focused(View view) {
        visible(view);
        assertSame("focus after D-pad input", view, root.findFocus());
    }

    @Test public void resumeOpensExactEpisodeAndBackRestoresHero() throws Exception {
        seed();
        start();
        until(() -> textView(TITLES[1]) != null);
        assertEquals(2, relay.calls.get());
        View feature = getField(screen(), "hero");
        focused(feature);
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Дубляж") != null);
        ViewGroup episodes = getField(screen(), "episodesGrid");
        focused(episodes.getChildAt(2));
        activity.onBackPressed();
        settle();
        focused(feature);
        assertEquals(3, relay.calls.get());
    }

    @Test public void shelfReturnsToSameShowAfterLocalChangesAndRapidKeys() throws Exception {
        seed();
        start();
        until(() -> textView(TITLES[1]) != null);
        key(KEYCODE_DPAD_DOWN);
        for (int i = 0; i < 9; i++)
            activity.dispatchKeyEvent(new KeyEvent(ACTION_DOWN, KEYCODE_DPAD_RIGHT));
        settle();
        TileView last = (TileView) root.findFocus();
        visible(last);
        assertEquals("/show/11", last.getUrl());
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Дубляж") != null);
        ((View) getField(screen(), "favoriteButton")).performClick();
        activity.onBackPressed();
        settle();
        assertEquals(last.getUrl(), ((TileView) root.findFocus()).getUrl());
        visible(root.findFocus());
        key(KEYCODE_DPAD_UP);
        focused(getField(screen(), "hero"));
    }

    @Test public void keyboardHistoryAndResultsCoexistWithLongQueries() throws Exception {
        seed();
        LocalStore.addSearchQuery(app, "Очень длинное название сериала для проверки границ колонки поиска");
        start();
        activity.goSearch();
        settle();
        visible(textView("Найти"));
        visible(textView("Очистить"));
        visible(textView("0"));
        visible(textView("Ъ"));
        assertEquals(8, ((ViewGroup) getField(screen(), "historyRow")).getChildCount());
        textView("Й").performClick();
        textView("Найти").performClick();
        until(() -> grid().getTileCount() == 11);
        focused(grid().getTileAt(0));
        key(KEYCODE_DPAD_RIGHT);
        key(KEYCODE_DPAD_DOWN);
        int index = grid().getFocusedIndex();
        assertEquals(4, index);
        focused(grid().getTileAt(index));
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Дубляж") != null);
        int calls = relay.calls.get();
        activity.onBackPressed();
        settle();
        focused(grid().getTileAt(index));
        assertEquals("Й", ((TextView) getField(screen(), "queryView")).getText().toString());
        assertEquals(calls, relay.calls.get());
        key(KEYCODE_DPAD_LEFT);
        key(KEYCODE_DPAD_LEFT);
        focused(textView("Найти"));
        textView("Очистить").performClick();
        settle();
        assertEquals(0, grid().getTileCount());
        visible(textView("Найти"));
    }

    @Test public void delayedSearchCannotStealFocusAfterEdit() throws Exception {
        seed();
        start();
        activity.goSearch();
        settle();
        until(() -> relay.calls.get() >= 2);
        try (PlaybackRelay late = new PlaybackRelay(true, "{ok:true,items:[]}")) {
            Prefs.save(app, late.address(), "fixture", "Test", "test-token");
            textView("Й").performClick();
            textView("Найти").performClick();
            assertTrue(late.arrived.await(5, TimeUnit.SECONDS));
            textView("Ц").requestFocus();
            textView("Ц").performClick();
            settle();
            focused(textView("Ц"));
            assertEquals(0, grid().getTileCount());
            Prefs.save(app, relay.address(), "fixture", "Test", "test-token");
            textView("Найти").performClick();
            until(() -> grid().getTileCount() == 11);
            assertTrue(relay.path, relay.path.contains("%D0%99%D0%A6"));
            key(KEYCODE_DPAD_RIGHT);
            late.release.countDown();
            // Drain the late HTTP callback before checking that it had no effect.
            activity.io().shutdown();
            assertTrue(activity.io().awaitTermination(6, TimeUnit.SECONDS));
            settle();
            assertEquals(11, grid().getTileCount());
            focused(grid().getTileAt(1));
        }
    }

    @Test public void retrySearchAfterHttpErrorKeepsQueryAndReturnsToResults() throws Exception {
        start();
        activity.goSearch();
        settle();
        until(() -> relay.calls.get() >= 2);
        try (PlaybackRelay failed = new PlaybackRelay(false, (String) null)) {
            Prefs.save(app, failed.address(), "fixture", "Test", "test-token");
            textView("М").performClick();
            textView("Найти").performClick();
            until(() -> textView("Повторить") != null);
            focused(textView("Повторить"));
            Prefs.save(app, relay.address(), "fixture", "Test", "test-token");
            key(KEYCODE_DPAD_CENTER);
            until(() -> grid().getTileCount() == 11);
            assertEquals("М", ((TextView) getField(screen(), "queryView")).getText().toString());
            focused(grid().getTileAt(0));
        }
    }

    @Test public void updatesRetryAndEmptyLibraryProvideActions() throws Exception {
        start();
        until(() -> relay.calls.get() >= 2);
        try (PlaybackRelay failed = new PlaybackRelay(false, (String) null)) {
            Prefs.save(app, failed.address(), "fixture", "Test", "test-token");
            activity.goMyUpdates();
            TextView status = getField(screen(), "status");
            until(() -> status.isClickable() && status.hasFocus());
            visible(status);
            Prefs.save(app, relay.address(), "fixture", "Test", "test-token");
            key(KEYCODE_DPAD_CENTER);
            until(() -> !status.getText().toString().contains("Загрузка") && !status.isClickable());
            assertEquals(0, grid().getTileCount());
            assertTrue(status.getText().toString().contains("обновления"));
            focused(textView("В каталог"));
        }
    }

    @Test public void noProgressShowsLatestReleaseAndCanReachItsShelf() throws Exception {
        start();
        until(() -> textView(TITLES[2]) != null);
        assertNull(LocalStore.resumeState(app));
        assertNull(textView("▶   Продолжить"));
        focused(textView("Поиск"));
        key(KEYCODE_DPAD_DOWN);
        focused(getField(screen(), "hero"));
        key(KEYCODE_DPAD_DOWN);
        assertTrue(root.findFocus() instanceof TileView);
        visible(root.findFocus());
    }

    @Test public void longPressDeletesJustOneQueryAndDoesNotRunSearch() throws Exception {
        seed();
        start();
        activity.goSearch();
        settle();
        until(() -> relay.calls.get() >= 2);
        TextView recent = textView(TITLES[11]);
        assertTrue(recent.performLongClick());
        settle();
        assertFalse(LocalStore.getSearchHistory(app).contains(TITLES[11]));
        assertEquals(7, LocalStore.getSearchHistory(app).size());
        assertEquals(2, relay.calls.get());
        focused(textView("Й"));
    }

    @Test public void cardActionsStayVisibleAndOnlyCompletedEpisodesAreChecked() throws Exception {
        seed();
        PlayerProgressStore.save(app, PlayerProgressStore.seasonvarKey(SHOW, "a", 1), 96000, 100000);
        start();
        activity.openSerial(SHOW);
        until(() -> textView("Дубляж") != null);
        TextView watch = getField(screen(), "watchButton");
        focused(watch);
        assertTrue(watch.getText().toString().contains("18:24"));
        for (String id : new String[]{"favoriteButton", "wantButton", "blacklistButton"})
            visible(getField(screen(), id));
        ViewGroup episodes = getField(screen(), "episodesGrid");
        assertTrue(((TextView) episodes.getChildAt(0)).getText().toString().startsWith("✓"));
        assertEquals("Серия 2", ((TextView) episodes.getChildAt(1)).getText().toString());
        assertTrue(((TextView) episodes.getChildAt(2)).getText().toString().startsWith("▶"));
        key(KEYCODE_DPAD_LEFT);
        focused(getField(screen(), "favoriteButton"));
        key(KEYCODE_DPAD_RIGHT);
        focused(watch);
        key(KEYCODE_DPAD_DOWN);
        focused(textView("Сезон 2"));
        key(KEYCODE_DPAD_DOWN);
        focused(textView("Студия Север"));
        key(KEYCODE_DPAD_DOWN);
        focused(episodes.getChildAt(2));
        for (int i = 0; i < 3; i++) key(KEYCODE_DPAD_DOWN);
        focused(episodes.getChildAt(14));
        ((CardScreen) screen()).onReturnFromPlayer();
        settle();
        focused(episodes.getChildAt(14));
        for (int i = 0; i < 4; i++) key(KEYCODE_DPAD_UP);
        focused(textView("Студия Север"));
        key(KEYCODE_DPAD_RIGHT);
        key(KEYCODE_DPAD_CENTER);
        focused(textView("Дубляж"));
        assertTrue(textView("Дубляж").isSelected());
        assertEquals("Серия 1", ((TextView) episodes.getChildAt(0)).getText().toString());
    }

    @Test public void finishedEpisodeAdvancesAndFinishedSeasonLeavesContinue() throws Exception {
        seed();
        LocalStore.updatePosition(app, SHOW, "a", 3, 0, 100000, true);
        start();
        View feature = getField(screen(), "hero");
        assertNotNull("Resume target must be announced", feature.getContentDescription());
        assertTrue(feature.getContentDescription().toString().contains("Серия 4 из 16"));
        LocalStore.saveProgress(app, SHOW, TITLES[0], 0, null, "a", 16, "Финал", 16, 0);
        LocalStore.updatePosition(app, SHOW, "a", 16, 0, 100000, true);
        ((HomeScreen) screen()).refresh();
        settle();
        assertFalse(feature.isShown() && feature.getContentDescription().toString().contains("Продолжить"));
        assertNotNull(LocalStore.getProgress(app, SHOW));
    }

    @Test public void catalogLastPartialRowIsVisibleAndRestoresAfterCard() throws Exception {
        start();
        activity.goCatalog();
        until(() -> grid().getTileCount() == 11);
        focused(grid().getTileAt(0));
        for (int i = 0; i < 4; i++) key(KEYCODE_DPAD_RIGHT);
        focused(grid().getTileAt(4));
        key(KEYCODE_DPAD_DOWN);
        key(KEYCODE_DPAD_DOWN);
        focused(grid().getTileAt(10));
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Дубляж") != null);
        activity.onBackPressed();
        settle();
        focused(grid().getTileAt(10));
    }

    @Test public void hiddenShowCanBeRestoredFromLibrary() throws Exception {
        seed();
        JSONObject show = new JSONObject().put("url", SHOW).put("title", TITLES[0]);
        LocalStore.addToMySeries(app, show);
        LocalStore.addToBlacklist(app, show);
        start();
        activity.goMySeries();
        settle();
        assertEquals(0, grid().getTileCount());
        focused(textView("Избранное"));
        for (int i = 0; i < 3; i++) key(KEYCODE_DPAD_RIGHT);
        focused(textView("Скрытые"));
        key(KEYCODE_DPAD_CENTER);
        focused(grid().getTileAt(0));
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Вернуть в списки") != null);
        textView("Вернуть в списки").performClick();
        activity.onBackPressed();
        settle();
        assertFalse(LocalStore.isBlacklisted(app, SHOW));
        assertEquals(0, grid().getTileCount());
        focused(textView("Скрытые"));
        textView("Избранное").performClick();
        settle();
        assertEquals(SHOW, grid().getTileAt(0).getUrl());
    }

    @Test public void filterChangeKeepsPanelUntilRightAndLeftRestoresSameFilter() throws Exception {
        start();
        activity.goCatalog();
        until(() -> grid().getTileCount() == 11);
        key(KEYCODE_DPAD_LEFT);
        for (int i = 0; i < 7; i++) key(KEYCODE_DPAD_DOWN);
        focused(textView("Субтитры: нет"));
        key(KEYCODE_DPAD_CENTER);
        until(() -> grid().getTileCount() == 11);
        focused(textView("Субтитры: да"));
        key(KEYCODE_DPAD_RIGHT);
        focused(grid().getTileAt(0));
        key(KEYCODE_DPAD_LEFT);
        focused(textView("Субтитры: да"));
        key(KEYCODE_DPAD_DOWN);
        focused(textView("Сбросить фильтры"));
    }

    @Test public void emptySearchAndLanguageSwitchKeepKeyboardUsable() throws Exception {
        start();
        activity.goSearch();
        settle();
        until(() -> relay.calls.get() >= 2);
        int opened = relay.calls.get();
        textView("Найти").performClick();
        settle();
        focused(textView("Найти"));
        assertEquals(opened, relay.calls.get());
        textView("EN").performClick();
        settle();
        focused(textView("RU"));
        textView("Q").performClick();
        key(KEYCODE_DEL);
        assertEquals("Название сериала…", ((TextView) getField(screen(), "queryView")).getText().toString());
        textView("RU").performClick();
        settle();
        focused(textView("EN"));
    }

    @Test @Config(qualifiers = "w800dp-h450dp-land-xhdpi")
    public void narrowCatalogFitsTheLastColumn() throws Exception {
        start();
        activity.goCatalog();
        until(() -> grid().getTileCount() == 11);
        assertTrue(grid().getColumns() < 5);
        for (int i = 1; i < grid().getColumns(); i++) key(KEYCODE_DPAD_RIGHT);
        focused(grid().getTileAt(grid().getColumns() - 1));
    }

    @Test public void seasonSwitchKeepsNewSelectionAndBackExitsTheWholeCard() throws Exception {
        start();
        activity.openSerial(SHOW);
        until(() -> textView("Дубляж") != null);
        key(KEYCODE_DPAD_DOWN);
        focused(textView("Сезон 2"));
        key(KEYCODE_DPAD_RIGHT);
        focused(textView("Сезон 3"));
        assertTrue(textView("Сезон 2").isSelected());
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Сезон 3") != null && textView("Сезон 3").isSelected());
        focused(textView("Сезон 3"));
        assertEquals("/show/2", (String) getField(screen(), "url"));
        activity.onBackPressed();
        settle();
        assertTrue(screen() instanceof HomeScreen);
    }

    @Test public void hideFromCardRemovesOnlyThatResultWithoutReloadingTheCatalog() throws Exception {
        start();
        activity.goCatalog();
        until(() -> grid().getTileCount() == 11);
        key(KEYCODE_DPAD_RIGHT);
        String url = grid().getTileAt(1).getUrl();
        key(KEYCODE_DPAD_CENTER);
        until(() -> textView("Дубляж") != null);
        ((View) getField(screen(), "blacklistButton")).performClick();
        assertTrue(LocalStore.isBlacklisted(app, url));
        int calls = relay.calls.get();
        activity.onBackPressed();
        settle();
        assertEquals(10, grid().getTileCount());
        assertEquals(calls, relay.calls.get());
        assertEquals("/show/4", grid().getTileAt(1).getUrl());
        focused(grid().getTileAt(1));
    }

    @Test public void topGridCanReturnToSelectedQualityAndPeriod() throws Exception {
        start();
        activity.goTop();
        until(() -> grid().getTileCount() > 0);
        focused(grid().getTileAt(0));
        key(KEYCODE_DPAD_UP);
        View quality = root.findFocus();
        visible(quality);
        assertTrue(quality.isSelected());
        key(KEYCODE_DPAD_UP);
        assertNotSame(quality, root.findFocus());
        assertTrue(root.findFocus().isSelected());
        key(KEYCODE_DPAD_DOWN);
        focused(quality);
        key(KEYCODE_DPAD_DOWN);
        focused(grid().getTileAt(0));
    }
}
