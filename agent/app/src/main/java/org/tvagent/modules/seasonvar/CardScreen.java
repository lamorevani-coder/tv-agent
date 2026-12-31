package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.content.Intent;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerActivity;
import org.tvagent.PlayerProgressStore;
import org.tvagent.modules.media.MediaModule;

import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The poster and list controls stay put. Play, seasons, voices and episodes
 *  share one scrollable column.
 *
 *  Data comes from SeasonvarClient.card(url, pageId); when the card
 *  endpoint is unavailable or errors, the screen falls back to
 *  SeasonvarClient.serial(url) and simply shows its poorer field set.
 *  Playback is the current client's playEpisode mechanics, unchanged:
 *  the file is resolved fresh at press time through the relay «play»
 *  door (the card's own episode file is the fallback, exactly what
 *  playEpisode used), the player-module gate is MediaModule.canPlay,
 *  progress is recorded in LocalStore (which also writes the legacy
 *  last_* resume keys SeasonvarModule.saveResume maintained), and the
 *  video itself starts as PlayerActivity with a "url" extra. */
public class CardScreen extends LinearLayout {

    private static final int EPISODE_COLUMNS = 4;
    private static final int EPISODE_H_DP = 44;
    private static final int ACTION_H_DP = 38;
    private static final int CHIP_H_DP = 36;
    private static final Pattern PAGE_ID =
            Pattern.compile("/serial-(\\d+)-");

    private final ScreenHost host;
    /** Current season page; the season selector (0.4.8) re-points it
     *  in place, so it is not final. */
    private String url;
    private int pageIdHint;

    private final TextView status;
    private final TextView retryButton;
    private final LinearLayout content;
    private final ImageView posterView;
    private final TextView watchButton;
    private final TextView favoriteButton;
    private final TextView wantButton;
    private final TextView blacklistButton;
    private final ScrollView rightScroll;
    private final TextView titleView;
    private final TextView originalView;
    private final TextView metaView;
    private final LinearLayout ratingsRow;
    private final TextView descriptionView;
    private final TextView aboutButton;
    private int lastEpisode = -1;
    private final HorizontalScrollView seasonsScroll;
    private final LinearLayout seasonsRow;
    private final LinearLayout translationsRow;
    private final TextView episodesHeading;
    private final GridLayout episodesGrid;
    private final TextView noTranslations;

    private JSONObject card;
    private String serialTitle = "";
    private String posterUrl;
    private int pageId;
    private int serialId;
    /** Season selector (0.4.8): the card's season_pages from the
     *  service, the index of THIS page's season in it, and the chips. */
    private JSONArray seasonPages;
    private int seasonIndex = -1;
    private final List<TextView> seasonChips = new ArrayList<>();
    /** True between a season switch arming focus and render()'s post
     *  honouring it (focus lands on the selected season chip). */
    private boolean seasonFocusArmed;
    /** The remembered-season redirect may fire at most once per card
     *  instance, and only on a plain (non-deep-linked) open. */
    private boolean seasonRedirectDone;
    private int translationIndex = -1;
    private final List<TextView> translationChips = new ArrayList<>();
    private int generation = 0;
    private int playRequest;

    @Override protected void onDetachedFromWindow() {
        playRequest++;
        super.onDetachedFromWindow();
    }
    /** Deep link (0.4.7): 1-based episode to land on, 0 = none; the
     *  translation key to preselect, null = the stored preference. */
    private int deepEpisode = 0;
    private String deepTranslationKey;
    private View openingEpisode;

    public CardScreen(Context ctx, ScreenHost host, String url) {
        this(ctx, host, url, pageIdFromUrl(url));
    }

    /** Deep-linked card (0.4.7): after the data lands, the given
     *  translation is preselected and focus lands on the episode. */
    public CardScreen(Context ctx, ScreenHost host, String url,
                      int deepEpisode, String deepTranslationKey) {
        this(ctx, host, url, pageIdFromUrl(url));
        this.deepEpisode = Math.max(0, deepEpisode);
        this.deepTranslationKey = deepTranslationKey;
    }

    public CardScreen(Context ctx, ScreenHost host, String url, int pageId) {
        super(ctx);
        this.host = host;
        this.url = url == null ? "" : url;
        this.pageIdHint = pageId > 0 ? pageId : pageIdFromUrl(this.url);
        setOrientation(VERTICAL);
        Theme.screenInsets(this);
        setClipChildren(true);
        setClipToPadding(true);

        // ---- loading / error state, replaced by content once data lands
        status = new TextView(ctx);
        Theme.applyMeta(status);
        status.setFocusable(false);
        addView(status);
        retryButton = actionButton("Повторить", v -> load());
        retryButton.setVisibility(GONE);
        LayoutParams retryLp = new LayoutParams(Theme.dp(ctx, 180), Theme.dp(ctx, ACTION_H_DP));
        retryLp.topMargin = Theme.dp(ctx, 14);
        addView(retryButton, retryLp);

        content = new LinearLayout(ctx);
        content.setOrientation(HORIZONTAL);
        content.setClipChildren(true);
        content.setClipToPadding(true);
        content.setVisibility(GONE);
        addView(content, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout left = new LinearLayout(ctx);
        left.setOrientation(VERTICAL);
        posterView = new ImageView(ctx);
        posterView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        posterView.setBackground(Theme.cardBackground(ctx));
        posterView.setClipToOutline(true);
        // Let the art shrink before a single remote action can be clipped.
        left.addView(posterView, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        favoriteButton = actionButton("В мои сериалы", v -> toggleFavorite());
        wantButton = actionButton("Хочу посмотреть", v -> toggleWant());
        blacklistButton = actionButton("Скрыть из списков", v -> toggleBlacklist());
        for (TextView button : new TextView[]{favoriteButton, wantButton, blacklistButton}) {
            LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, Theme.dp(ctx, ACTION_H_DP));
            lp.topMargin = Theme.dp(ctx, 8);
            left.addView(button, lp);
        }
        content.addView(left, new LayoutParams(Theme.dp(ctx, Theme.POSTER_DETAIL_W_DP),
                LayoutParams.MATCH_PARENT));

        // ---- right zone: scrollable, fields only when present (§3.4)
        rightScroll = new ScrollView(ctx);
        rightScroll.setVerticalScrollBarEnabled(false);
        rightScroll.setSmoothScrollingEnabled(false);
        // The scroll viewport MUST clip (0.4.4): with clipping off, the
        // episode rows painted past the bottom edge over the shell's
        // fixed hint line on the live TV (0.4.3).
        rightScroll.setClipChildren(true);
        rightScroll.setClipToPadding(true);
        rightScroll.setFocusable(false);
        LinearLayout right = new LinearLayout(ctx);
        right.setOrientation(VERTICAL);
        right.setClipChildren(true);
        right.setClipToPadding(true);
        rightScroll.addView(right, new ScrollView.LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        LayoutParams rightLp = new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f);
        rightLp.leftMargin = Theme.dp(ctx, 32);
        content.addView(rightScroll, rightLp);

        titleView = new TextView(ctx);
        Theme.applyDetailTitle(titleView);
        titleView.setEllipsize(TextUtils.TruncateAt.END);   // 34sp, up to 2 lines
        titleView.setFocusable(false);
        right.addView(titleView, rightRowLp(ctx, 0));

        originalView = new TextView(ctx);
        Theme.applyMeta(originalView);
        originalView.setSingleLine(true);
        originalView.setEllipsize(TextUtils.TruncateAt.END);
        right.addView(originalView, rightRowLp(ctx, 3));

        LinearLayout facts = new LinearLayout(ctx);
        facts.setGravity(Gravity.CENTER_VERTICAL);
        ratingsRow = new LinearLayout(ctx);
        ratingsRow.setGravity(Gravity.CENTER_VERTICAL);
        facts.addView(ratingsRow);
        metaView = new TextView(ctx);
        Theme.applyMeta(metaView);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        facts.addView(metaView, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
        right.addView(facts, rightRowLp(ctx, 8));

        descriptionView = new TextView(ctx);
        Theme.style(descriptionView, 15, Theme.TEXT_SECONDARY, false);
        descriptionView.setMaxLines(2);
        descriptionView.setEllipsize(TextUtils.TruncateAt.END);
        descriptionView.setLineSpacing(0, 1.15f);
        right.addView(descriptionView, rightRowLp(ctx, 9));
        LinearLayout actions = new LinearLayout(ctx);
        watchButton = actionButton("▶   Смотреть", v -> watch());
        actions.addView(watchButton, new LayoutParams(LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 40)));
        aboutButton = actionButton("О сериале", v -> showAbout());
        LayoutParams about = new LayoutParams(LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 40));
        about.leftMargin = Theme.dp(ctx, 10);
        actions.addView(aboutButton, about);
        right.addView(actions, rightRowLp(ctx, 12));

        // Season selector (0.4.8): a chip row in the same flow as the
        // translation chips, directly above them; built by
        // buildSeasons() and visible only when the service named more
        // than one season page for this serial.
        seasonsScroll = new HorizontalScrollView(ctx);
        seasonsScroll.setHorizontalScrollBarEnabled(false);
        seasonsScroll.setSmoothScrollingEnabled(false);
        seasonsScroll.setFocusable(false);
        seasonsScroll.setVisibility(GONE);
        seasonsRow = new LinearLayout(ctx);
        seasonsRow.setOrientation(HORIZONTAL);
        seasonsScroll.addView(seasonsRow, new HorizontalScrollView.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        right.addView(seasonsScroll, rightRowLp(ctx, 14));

        HorizontalScrollView chipsScroll = new HorizontalScrollView(ctx);
        chipsScroll.setHorizontalScrollBarEnabled(false);
        chipsScroll.setSmoothScrollingEnabled(false);
        chipsScroll.setFocusable(false);
        translationsRow = new LinearLayout(ctx);
        translationsRow.setOrientation(HORIZONTAL);
        chipsScroll.addView(translationsRow, new HorizontalScrollView.LayoutParams(
                LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        right.addView(chipsScroll, rightRowLp(ctx, 9));

        episodesHeading = new TextView(ctx);
        Theme.style(episodesHeading, 17, Theme.TEXT, true);
        episodesHeading.setSingleLine(true);
        episodesHeading.setEllipsize(TextUtils.TruncateAt.END);
        episodesHeading.setFocusable(false);
        right.addView(episodesHeading, rightRowLp(ctx, 11));

        episodesGrid = new GridLayout(ctx);
        episodesGrid.setColumnCount(EPISODE_COLUMNS);
        episodesGrid.setClipChildren(false);
        episodesGrid.setClipToPadding(false);
        right.addView(episodesGrid, rightRowLp(ctx, 8));

        noTranslations = new TextView(ctx);
        noTranslations.setText("Серии пока недоступны. Выберите другой сезон или озвучку.");
        Theme.applyMeta(noTranslations);
        noTranslations.setFocusable(false);
        noTranslations.setVisibility(GONE);
        right.addView(noTranslations, rightRowLp(ctx, 18));

        load();
    }

    /** Convenience factories with the same result as the constructors. */
    public static View build(ScreenHost host, String url) {
        return new CardScreen(host.ctx(), host, url);
    }

    public static View build(ScreenHost host, String url, int pageId) {
        return new CardScreen(host.ctx(), host, url, pageId);
    }

    /** Reload the card (screen re-entry after playback/favorite changes). */
    public void refresh() {
        load();
    }

    /** Return from the player (0.4.6): fold the position the player
     *  recorded and redraw the episode marks and the «Продолжить»
     *  label WITHOUT a network reload. In 0.4.5 the fold ran only in
     *  load(), and SeasonvarActivity deliberately returns to the card
     *  untouched — so after watching, the same card kept offering a
     *  from-the-start play and resume looked dead (Vol's live report).
     *  SeasonvarActivity.onResume calls this on every return. */
    public void onReturnFromPlayer() {
        foldPlayerProgress();
        if (card == null) return;
        boolean restoreEpisode = episodesGrid.hasFocus();
        buildEpisodes();
        updateWatchLabel();
        if (restoreEpisode) focusEpisode(lastEpisode);
    }

    /** Entry focus (§3.4): «Продолжить»/«Смотреть», else the favorite
     *  button, else «Повторить» of the error state. */
    public boolean focusEntry() {
        if (content.getVisibility() == VISIBLE) {
            View target = watchButton.getVisibility() == VISIBLE
                    ? watchButton : favoriteButton;
            target.post(target::requestFocus);
            return true;
        }
        if (retryButton.getVisibility() == VISIBLE) {
            retryButton.post(retryButton::requestFocus);
            return true;
        }
        return false;
    }

    private static int pageIdFromUrl(String serialUrl) {
        if (serialUrl == null) return 0;
        Matcher m = PAGE_ID.matcher(serialUrl);
        if (!m.find()) return 0;
        try {
            return Integer.parseInt(m.group(1));
        } catch (Exception e) {
            return 0;
        }
    }

    private void foldPlayerProgress() {
        LocalStore.foldPlayerProgress(getContext(), url);
    }

    // ------------------------------------------------------------------- data
    private void load() {
        playRequest++;
        foldPlayerProgress();
        if (url.isEmpty()) {
            showError("Нет ссылки на сериал");
            return;
        }
        content.setVisibility(GONE);
        retryButton.setVisibility(GONE);
        status.setText("Загружаю карточку…");
        status.setVisibility(VISIBLE);
        final int gen = ++generation;
        host.io().execute(() -> {
            JSONObject data = fetchCard();
            host.post(() -> {
                if (gen != generation) return; // a newer load won
                if (data == null) {
                    showError("Карточка не загрузилась.");
                    host.toast("SeasonVar недоступен");
                    return;
                }
                render(data);
            });
        });
    }

    /** card() first; any failure or an unusable payload falls back to
     *  serial() — the screen then simply lacks the meta fields (§3.4). */
    private JSONObject fetchCard() {
        try {
            JSONObject resp = SeasonvarClient.card(getContext(), url, pageIdHint);
            JSONObject data = resp.optJSONObject("card");
            if (data == null && usable(resp)) data = resp;
            if (usable(data)) return data;
        } catch (Exception ignored) {
            // card endpoint unavailable: the serial() fallback below.
        }
        try {
            JSONObject resp = SeasonvarClient.serial(getContext(), url);
            JSONObject data = resp.optJSONObject("serial");
            if (data == null && usable(resp)) data = resp;
            if (usable(data)) return data;
        } catch (Exception ignored) {
            // Both doors failed: the caller shows the error state.
        }
        return null;
    }

    /** A card without a title is not rendered at all (§2.2). */
    private static boolean usable(JSONObject data) {
        return data != null && !SeasonvarClient.str(data, "title").isEmpty();
    }

    private void showError(String text) {
        content.setVisibility(GONE);
        status.setText(text);
        status.setVisibility(VISIBLE);
        retryButton.setVisibility(VISIBLE);
        retryButton.post(retryButton::requestFocus);
    }

    // ----------------------------------------------------------------- render
    private void render(JSONObject data) {
        card = data;
        serialTitle = SeasonvarClient.str(data, "title");
        if (serialTitle.isEmpty()) serialTitle = url;
        posterUrl = emptyToNull(SeasonvarClient.str(data, "poster"));
        pageId = data.optInt("page_id", 0);
        if (pageId <= 0) pageId = pageIdHint;

        PosterLoader.get(getContext()).load(posterView, posterUrl, pageId,
                Theme.dp(getContext(), Theme.POSTER_DETAIL_W_DP),
                Theme.dp(getContext(), Theme.POSTER_DETAIL_H_DP));

        titleView.setText(serialTitle);
        String original = SeasonvarClient.str(data, "title_en");
        originalView.setText(original);
        originalView.setVisibility(original.isEmpty() ? GONE : VISIBLE);

        String metaLine = buildMetaLine(data);
        metaView.setText(metaLine);
        metaView.setVisibility(metaLine.isEmpty() ? GONE : VISIBLE);

        buildRatings(data);

        String description = SeasonvarClient.str(data, "description");
        descriptionView.setText(description);
        descriptionView.setVisibility(description.isEmpty() ? GONE : VISIBLE);

        metaView.setPadding(ratingsRow.getChildCount() == 0 ? 0 : Theme.dp(getContext(), 14), 0, 0, 0);
        aboutButton.setVisibility(description.isEmpty() && SeasonvarClient.str(data, "director").isEmpty()
                && actorsString(data.opt("actors")).isEmpty() && metaLine.isEmpty() ? GONE : VISIBLE);

        favoriteButton.setText(LocalStore.isFavorite(getContext(), url)
                ? "✓ В моих сериалах" : "В мои сериалы");
        wantButton.setText(LocalStore.isWanted(getContext(), url)
                ? "✓ Хочу посмотреть" : "Хочу посмотреть");
        blacklistButton.setText(LocalStore.isBlacklisted(getContext(), url)
                ? "Вернуть в списки" : "Скрыть из списков");

        serialId = data.optInt("serial_id", 0);
        buildSeasons(data);
        if (handleSeasonMemory()) return; // remembered season loading

        buildTranslations();
        status.setVisibility(GONE);
        retryButton.setVisibility(GONE);
        content.setVisibility(VISIBLE);
        final int request = generation;
        final View landing = openingEpisode;
        openingEpisode = null;
        post(() -> {
            if (request != generation || !isShown()) return;
            if (landing != null && landing.isShown() && landing.requestFocus()) {
                scrollToChild(landing);
                return;
            }
            if (seasonFocusArmed) {
                seasonFocusArmed = false;
                focusSelectedSeasonChip();
                return;
            }
            focusEntry();
        });
    }

    /** Season memory (0.4.8): on a plain open (no deep link — a deep
     *  link names its season page exactly and always wins), if the
     *  viewer last chose a DIFFERENT season of this serial and that
     *  season is in the card's own season list, go there instead of
     *  landing on whatever season page the tile pointed at. Fires at
     *  most once per card instance. Otherwise records the opened
     *  season as the serial's last one. @return true when a redirect
     *  load was started and render must stop here. */
    private boolean handleSeasonMemory() {
        if (serialId <= 0) return false;
        if (!seasonRedirectDone) {
            seasonRedirectDone = true;
            if (deepEpisode <= 0 && deepTranslationKey == null) {
                String remembered = LocalStore.getLastSeasonUrl(getContext(), serialId);
                if (remembered != null && !remembered.equals(url)
                        && seasonPageUrl(remembered) != null) {
                    switchSeason(remembered);
                    return true;
                }
            }
        }
        LocalStore.setLastSeasonUrl(getContext(), serialId, url);
        return false;
    }

    /** The season_pages entry for a URL, or null when not listed. */
    private JSONObject seasonPageUrl(String seasonUrl) {
        if (seasonPages == null || seasonUrl == null) return null;
        for (int i = 0; i < seasonPages.length(); i++) {
            JSONObject sp = seasonPages.optJSONObject(i);
            if (sp != null && seasonUrl.equals(sp.optString("url", ""))) return sp;
        }
        return null;
    }

    /** Meta line "год · страна · жанры" from present fields only — no
     *  empty separators, no row at all when nothing came (§3.4, §2.2). */
    private static String buildMetaLine(JSONObject d) {
        StringBuilder sb = new StringBuilder();
        appendPart(sb, yearString(d));
        appendPart(sb, SeasonvarClient.str(d, "country"));
        appendPart(sb, genresString(d.opt("genres")));
        return sb.toString();
    }

    private static void appendPart(StringBuilder sb, String part) {
        if (part == null || part.isEmpty()) return;
        if (sb.length() > 0) sb.append(" · ");
        sb.append(part);
    }

    private static String yearString(JSONObject d) {
        Object y = d.opt("year");
        if (y == null || y == JSONObject.NULL) return "";
        if (y instanceof Number) {
            int v = ((Number) y).intValue();
            return v > 0 ? String.valueOf(v) : "";
        }
        return y.toString().trim();
    }

    private static String genresString(Object genres) {
        if (genres == null || genres == JSONObject.NULL) return "";
        if (genres instanceof JSONArray) {
            JSONArray a = (JSONArray) genres;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                String g = a.optString(i, "").trim();
                if (g.isEmpty()) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(g);
            }
            return sb.toString();
        }
        return genres.toString().trim();
    }

    /** Rating chips: each only when its field came (§2.2); a votes count
     *  rides next to its digit only when present with the rating. The
     *  age limit (0.4.7) rides as a plain chip at the end of the row
     *  when the season page named one («Ограничение: 18+»). */
    private void buildRatings(JSONObject data) {
        ratingsRow.removeAllViews();
        addRating(data, true, "kinopoisk", "kinopoisk_votes");
        addRating(data, false, "imdb", "imdb_votes");
        String age = SeasonvarClient.str(data, "age_limit");
        if (!age.isEmpty()) {
            Context ctx = getContext();
            TextView chip = new TextView(ctx);
            chip.setText(age);
            Theme.applyVotes(chip);
            chip.setFocusable(false);
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            if (ratingsRow.getChildCount() > 0) lp.leftMargin = Theme.dp(ctx, 10);
            ratingsRow.addView(chip, lp);
        }
        ratingsRow.setVisibility(ratingsRow.getChildCount() > 0 ? VISIBLE : GONE);
    }

    private void showAbout() {
        if (card == null) return;
        StringBuilder text = new StringBuilder();
        String director = SeasonvarClient.str(card, "director");
        String cast = actorsString(card.opt("actors"));
        for (String part : new String[]{SeasonvarClient.str(card, "title_en"), buildMetaLine(card),
                SeasonvarClient.str(card, "description"), director.isEmpty() ? "" : "Режиссёр  " + director,
                cast.isEmpty() ? "" : "В ролях  " + cast}) {
            if (part.isEmpty()) continue;
            if (text.length() > 0) text.append("\n\n");
            text.append(part);
        }
        new android.app.AlertDialog.Builder(getContext()).setTitle(serialTitle).setMessage(text)
                .setPositiveButton("Закрыть", null).show();
    }

    private static String actorsString(Object actors) {
        if (actors == null || actors == JSONObject.NULL) return "";
        if (actors instanceof JSONArray) {
            JSONArray a = (JSONArray) actors;
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < a.length(); i++) {
                String name = a.optString(i, "").trim();
                if (name.isEmpty()) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(name);
            }
            return sb.toString();
        }
        return actors.toString().trim();
    }

    private void addRating(JSONObject data, boolean kinopoisk,
                           String ratingKey, String votesKey) {
        Context ctx = getContext();
        TextView chip = Theme.ratingChip(ctx, kinopoisk, rawValue(data, ratingKey));
        if (chip == null) return; // no field, no chip
        chip.setFocusable(false);
        if (ratingsRow.getChildCount() > 0) {
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            lp.leftMargin = Theme.dp(ctx, 10);
            ratingsRow.addView(chip, lp);
        } else {
            ratingsRow.addView(chip);
        }
        String votes = rawValue(data, votesKey);
        if (!votes.isEmpty()) {
            TextView v = new TextView(ctx);
            v.setText(votes);
            Theme.applyVotes(v);
            v.setFocusable(false);
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            lp.leftMargin = Theme.dp(ctx, 6);
            ratingsRow.addView(v, lp);
        }
    }

    /** Raw JSON value as the string Theme.formatRating expects. */
    private static String rawValue(JSONObject d, String key) {
        Object v = d.opt(key);
        if (v == null || v == JSONObject.NULL) return "";
        return v.toString().trim();
    }

    // ------------------------------------------------------------- seasons
    /** Season chips from the card's season_pages (service 0.4.8: the
     *  season page's own switcher block, parsed server-side). The row
     *  exists only when the serial has more than one season page; the
     *  selected chip is THIS page's season — matched by page_id, then
     *  by URL, then by the service's season_number. Switching reloads
     *  the card in place on the chosen season's page: its
     *  translations and episodes are that season's own, the «N серий»
     *  heading counts that season, and progress / «Продолжить» key on
     *  the season page URL exactly as everywhere else in the module —
     *  so a deep link or a continue-tile, which already carry the
     *  season page URL, land on the right season with the right chip
     *  selected and need no translation. */
    private void buildSeasons(JSONObject data) {
        seasonPages = data.optJSONArray("season_pages");
        seasonsRow.removeAllViews();
        seasonChips.clear();
        seasonIndex = -1;
        if (seasonPages == null || seasonPages.length() <= 1) {
            seasonsScroll.setVisibility(GONE);
            return;
        }
        Context ctx = getContext();
        int byNumber = data.optInt("season_number", 0);
        for (int i = 0; i < seasonPages.length(); i++) {
            JSONObject sp = seasonPages.optJSONObject(i);
            if (sp != null && ((pageId > 0 && sp.optInt("page_id", 0) == pageId)
                    || url.equals(sp.optString("url", ""))))
                seasonIndex = i;
        }
        if (seasonIndex < 0 && byNumber > 0) {
            for (int i = 0; i < seasonPages.length(); i++) {
                JSONObject sp = seasonPages.optJSONObject(i);
                if (sp != null && sp.optInt("season", 0) == byNumber) {
                    seasonIndex = i;
                    break;
                }
            }
        }
        for (int i = 0; i < seasonPages.length(); i++) {
            JSONObject sp = seasonPages.optJSONObject(i);
            if (sp == null) continue;
            int season = sp.optInt("season", 0);
            if (season <= 0) continue;
            final int index = i;
            final String seasonUrl = sp.optString("url", "");
            TextView chip = new TextView(ctx);
            chip.setText("Сезон " + season);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setFocusable(true);
            chip.setFocusableInTouchMode(false);
            chip.setClickable(true);
            chip.setOnClickListener(v -> {
                if (index != seasonIndex && !seasonUrl.isEmpty())
                    switchSeason(seasonUrl);
            });
            chip.setOnFocusChangeListener((v, hasFocus) -> {
                styleSeasonChip(chip, index, hasFocus);
                if (hasFocus) scrollToChild(chip);
            });
            chip.setTag(index);
            seasonChips.add(chip);
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, Theme.dp(ctx, CHIP_H_DP));
            if (seasonsRow.getChildCount() > 0)
                lp.leftMargin = Theme.dp(ctx, 10);
            seasonsRow.addView(chip, lp);
        }
        if (seasonChips.isEmpty()) {
            seasonsScroll.setVisibility(GONE);
            seasonIndex = -1;
            return;
        }
        seasonsScroll.setVisibility(VISIBLE);
        refreshSeasonChips();
    }

    private void refreshSeasonChips() {
        for (TextView chip : seasonChips) {
            Object tag = chip.getTag();
            styleSeasonChip(chip, tag instanceof Integer ? (Integer) tag : -1,
                    chip.hasFocus());
        }
    }

    private void styleSeasonChip(TextView chip, int index, boolean focused) {
        Theme.option(chip, index == seasonIndex, focused);
    }

    /** Reload this card on another season's page, in place: the back
     *  stack keeps ONE card for the serial, and focus lands on the
     *  newly selected season chip so the viewer sees where they
     *  arrived. Deep-link state is cleared — a season switch is a
     *  fresh plain open of that season. */
    private void switchSeason(String seasonUrl) {
        if (seasonUrl == null || seasonUrl.isEmpty() || seasonUrl.equals(url))
            return;
        url = seasonUrl;
        pageIdHint = pageIdFromUrl(seasonUrl);
        pageId = 0;
        card = null;
        lastEpisode = -1;
        translationIndex = -1;
        deepEpisode = 0;
        deepTranslationKey = null;
        seasonFocusArmed = true;
        load();
    }

    private void focusSelectedSeasonChip() {
        for (TextView chip : seasonChips) {
            Object tag = chip.getTag();
            if (tag instanceof Integer && (Integer) tag == seasonIndex) {
                chip.post(() -> {
                    chip.requestFocus();
                    scrollToChild(chip);
                });
                return;
            }
        }
        focusEntry();
    }

    // ----------------------------------------------------- translations/episodes
    private JSONArray translations() {
        return card == null ? null : card.optJSONArray("translations");
    }

    private JSONObject translationAt(int index) {
        JSONArray trs = translations();
        return trs == null || index < 0 || index >= trs.length()
                ? null : trs.optJSONObject(index);
    }

    private JSONObject selectedTranslation() {
        return translationAt(translationIndex);
    }

    /** Chips from translations[]; the initially chosen one is the stored
     *  per-serial preference, else the progress record's translation,
     *  else the first. A null label shows as «Озвучка N» (§2.2). */
    private void buildTranslations() {
        translationsRow.removeAllViews();
        translationChips.clear();
        JSONArray trs = translations();
        Context ctx = getContext();
        if (trs == null || trs.length() == 0) {
            translationIndex = -1;
            watchButton.setVisibility(GONE); // nothing to play: not drawn (§3.4)
            episodesHeading.setVisibility(GONE);
            episodesGrid.removeAllViews();
            episodesGrid.setVisibility(GONE);
            noTranslations.setVisibility(VISIBLE);
            return;
        }
        noTranslations.setVisibility(GONE);
        translationIndex = -1;
        // A deep link's translation outranks the stored preference
        // (0.4.7): the viewer came for THAT voice's episode.
        String preferred = deepTranslationKey;
        if (preferred == null) preferred = LocalStore.getPreferredTranslation(ctx, url);
        JSONObject progress = LocalStore.getProgress(ctx, url);
        if (preferred == null && progress != null)
            preferred = progress.optString("translation", "");
        for (int t = 0; t < trs.length(); t++) {
            JSONObject tr = trs.optJSONObject(t);
            if (tr != null && translationIndex < 0) translationIndex = t;
            if (tr != null && preferred != null
                    && preferred.equals(tr.optString("key", "")))
                translationIndex = t;
        }
        for (int t = 0; t < trs.length(); t++) {
            JSONObject tr = trs.optJSONObject(t);
            if (tr == null) continue;
            String label = SeasonvarClient.str(tr, "label");
            if (label.isEmpty()) label = "Озвучка " + (t + 1);
            final int index = t;
            TextView chip = new TextView(ctx);
            chip.setText(label);
            chip.setMaxWidth(Theme.dp(ctx, 320));
            chip.setContentDescription("Озвучка. " + label);
            chip.setGravity(Gravity.CENTER);
            chip.setSingleLine(true);
            chip.setEllipsize(TextUtils.TruncateAt.END);
            chip.setFocusable(true);
            chip.setFocusableInTouchMode(false);
            chip.setClickable(true);
            chip.setOnClickListener(v -> selectTranslation(index));
            chip.setOnFocusChangeListener((v, hasFocus) -> {
                styleChip(chip, index, hasFocus);
                if (hasFocus) scrollToChild(chip);
            });
            chip.setTag(index);
            translationChips.add(chip);
            LayoutParams lp = new LayoutParams(
                    LayoutParams.WRAP_CONTENT, Theme.dp(ctx, CHIP_H_DP));
            if (translationsRow.getChildCount() > 0)
                lp.leftMargin = Theme.dp(ctx, 10);
            translationsRow.addView(chip, lp);
        }
        refreshChips();
        buildEpisodes();
        updateWatchLabel();
    }

    private void selectTranslation(int index) {
        JSONObject tr = translationAt(index);
        if (tr == null) return;
        if (index != translationIndex) playRequest++;
        translationIndex = index;
        LocalStore.setPreferredTranslation(getContext(), url, tr.optString("key", "0"));
        refreshChips();
        buildEpisodes();
        updateWatchLabel();
    }

    private void refreshChips() {
        for (TextView chip : translationChips) {
            Object tag = chip.getTag();
            styleChip(chip, tag instanceof Integer ? (Integer) tag : -1, chip.hasFocus());
        }
    }

    private void styleChip(TextView chip, int index, boolean focused) {
        Theme.option(chip, index == translationIndex, focused);
    }

    /** Checkmarks mean confirmed completion for this voice, never inferred history. */
    private void buildEpisodes() {
        episodesGrid.removeAllViews();
        JSONObject tr = selectedTranslation();
        JSONArray episodes = tr == null ? null : tr.optJSONArray("episodes");
        Context ctx = getContext();
        noTranslations.setVisibility(episodes == null || episodes.length() == 0 ? VISIBLE : GONE);
        if (episodes == null || episodes.length() == 0) {
            episodesHeading.setVisibility(GONE);
            episodesGrid.setVisibility(GONE);
            watchButton.setVisibility(GONE);
            return;
        }
        episodesGrid.setVisibility(VISIBLE);
        episodesHeading.setText(episodes.length() + " " + episodesWord(episodes.length()));
        episodesHeading.setVisibility(VISIBLE);
        JSONObject progress = LocalStore.getProgress(ctx, url);
        String voice = tr.optString("key", "0");
        int current = progress != null && voice.equals(progress.optString("translation", ""))
                ? progress.optInt("episode", 0) : 0;
        openingEpisode = null;
        for (int e = 0; e < episodes.length(); e++) {
            JSONObject ep = episodes.optJSONObject(e);
            if (ep == null) continue;
            String epTitle = SeasonvarClient.str(ep, "title");
            if (epTitle.isEmpty()) epTitle = "Серия " + (e + 1);
            JSONObject record = PlayerProgressStore.get(ctx, PlayerProgressStore.seasonvarKey(url, voice, e + 1));
            boolean finished = record != null ? record.optBoolean("finished")
                    : current == e + 1 && progress.optBoolean("position_finished");
            boolean resume = !finished && current == e + 1;
            if (finished) epTitle = "✓  " + epTitle;
            else if (resume) epTitle = "▶  " + epTitle;
            final int index = e;
            final JSONObject episode = ep;
            TextView tile = new TextView(ctx);
            tile.setText(epTitle);
            tile.setTag(index);
            tile.setContentDescription((finished ? "Просмотрено. " : resume ? "Продолжить. " : "")
                    + "Серия " + (index + 1) + ". " + SeasonvarClient.str(ep, "title"));
            Theme.style(tile, Theme.SP_META, Theme.TEXT, false);
            tile.setGravity(Gravity.CENTER);
            tile.setMaxLines(2);
            tile.setEllipsize(TextUtils.TruncateAt.END);
            tile.setFocusable(true);
            tile.setClickable(true);
            Theme.option(tile, resume, false);
            tile.setOnFocusChangeListener((v, hasFocus) -> {
                Theme.option(tile, resume, hasFocus);
                if (hasFocus) {
                    lastEpisode = index;
                    scrollToChild(tile);
                }
                String heading = episodes.length() + " " + episodesWord(episodes.length());
                if (hasFocus && tile.getLayout() != null && tile.getLineCount() > 0
                        && tile.getLayout().getEllipsisCount(tile.getLineCount() - 1) > 0)
                    heading += "     ·     " + tile.getText();
                episodesHeading.setText(heading);
            });
            tile.setOnClickListener(v -> playEpisode(tr, index, episode, tile));
            if (e + 1 == deepEpisode) openingEpisode = tile;
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams(
                    GridLayout.spec(e / EPISODE_COLUMNS),
                    GridLayout.spec(e % EPISODE_COLUMNS, 1f));
            lp.width = 0;
            lp.height = Theme.dp(ctx, EPISODE_H_DP);
            if (e % EPISODE_COLUMNS > 0) lp.leftMargin = Theme.dp(ctx, 8);
            if (e >= EPISODE_COLUMNS) lp.topMargin = Theme.dp(ctx, 8);
            episodesGrid.addView(tile, lp);
        }
        deepEpisode = 0;
    }

    private void scrollToChild(View child) {
        child.post(() -> {
            if (child.hasFocus()) Theme.reveal(child);
        });
    }

    private boolean focusEpisode(int index) {
        int count = episodesGrid.getChildCount();
        if (count == 0) return false;
        int target = index < 0 ? Math.max(0, continueEpisode(selectedTranslation())) : index;
        View tile = episodesGrid.findViewWithTag(target);
        if (tile == null) tile = episodesGrid.getChildAt(Math.min(target, count - 1));
        if (tile.isLaidOut()) return tile.requestFocus();
        tile.post(tile::requestFocus);
        return true;
    }

    private boolean focusOption(List<TextView> options) {
        for (TextView option : options) if (option.isSelected()) return option.requestFocus();
        return !options.isEmpty() && options.get(0).requestFocus();
    }

    private boolean focusAction() {
        if (watchButton.isShown()) return watchButton.requestFocus();
        return aboutButton.isShown() ? aboutButton.requestFocus() : favoriteButton.requestFocus();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && content.isShown()) {
            int key = event.getKeyCode();
            boolean action = watchButton.hasFocus() || aboutButton.hasFocus();
            if (key == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (action && focusOption(seasonChips)) return true;
                if ((action || seasonsRow.hasFocus()) && focusOption(translationChips)) return true;
                if (translationsRow.hasFocus()) return focusEpisode(lastEpisode);
            }
            if (key == KeyEvent.KEYCODE_DPAD_UP) {
                if (episodesGrid.hasFocus() && lastEpisode < EPISODE_COLUMNS)
                    return focusOption(translationChips);
                if (translationsRow.hasFocus() && focusOption(seasonChips)) return true;
                if (seasonsRow.hasFocus() || translationsRow.hasFocus()) return focusAction();
            }
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && (watchButton.hasFocus()
                    || (aboutButton.hasFocus() && !watchButton.isShown())))
                return favoriteButton.requestFocus();
            if (key == KeyEvent.KEYCODE_DPAD_RIGHT && (favoriteButton.hasFocus()
                    || blacklistButton.hasFocus() || wantButton.hasFocus())) {
                if (watchButton.isShown() || aboutButton.isShown()) return focusAction();
                return focusOption(seasonChips) || focusOption(translationChips);
            }
        }
        return super.dispatchKeyEvent(event);
    }

    static String episodesWord(int n) {
        int mod100 = n % 100, mod10 = n % 10;
        if (mod100 >= 11 && mod100 <= 14) return "серий";
        if (mod10 == 1) return "серия";
        if (mod10 >= 2 && mod10 <= 4) return "серии";
        return "серий";
    }

    // ----------------------------------------------------------------- actions
    /** Episode the «Смотреть» button plays: the progress record's episode
     *  when it belongs to the selected translation, else the first. */
    private int continueEpisode(JSONObject tr) {
        if (tr == null) return -1;
        JSONArray episodes = tr.optJSONArray("episodes");
        if (episodes == null || episodes.length() == 0) return -1;
        JSONObject progress = LocalStore.getProgress(getContext(), url);
        if (progress != null
                && tr.optString("key", "0").equals(progress.optString("translation", ""))) {
            int ep = progress.optInt("episode", 0);
            // Watched to the end (0.4.5): continue at the NEXT episode.
            if (progress.optBoolean("position_finished", false)) {
                if (ep >= 1 && ep < episodes.length()) return ep; // 0-based next
                return -1; // season finished: start over at episode 1
            }
            if (ep >= 1 && ep <= episodes.length()) return ep - 1;
        }
        return -1; // no progress for this translation: start at episode 1
    }

    private void updateWatchLabel() {
        JSONObject tr = selectedTranslation();
        if (tr == null) return;
        int cont = continueEpisode(tr);
        String label = cont >= 0
                ? "▶   Продолжить · серия " + (cont + 1)
                : "▶   Смотреть";
        // Always show the exact saved position here.
        if (cont >= 0) {
            long pos = LocalStore.getResumePositionMs(getContext(), url,
                    tr.optString("key", "0"), cont + 1);
            if (pos > 0) label += " · " + PlayerActivity.formatTime(pos);
        }
        watchButton.setText(label);
        if (episodesGrid.getVisibility() == VISIBLE)
            watchButton.setVisibility(VISIBLE);
    }

    private void watch() {
        JSONObject tr = selectedTranslation();
        if (tr == null) return;
        JSONArray episodes = tr.optJSONArray("episodes");
        if (episodes == null || episodes.length() == 0) return;
        int index = continueEpisode(tr);
        if (index < 0) index = 0; // first episode of the selected translation
        JSONObject ep = episodes.optJSONObject(index);
        if (ep != null) playEpisode(tr, index, ep, watchButton);
    }

    private void toggleFavorite() {
        boolean now = LocalStore.toggleFavorite(getContext(), url, serialTitle,
                posterUrl, pageId);
        favoriteButton.setText(now ? "✓ В моих сериалах" : "В мои сериалы");
    }

    /** This card as a LocalStore list entry (url/title/poster/page_id). */
    private JSONObject asListEntry() {
        JSONObject o = new JSONObject();
        try {
            o.put("url", url);
            o.put("title", serialTitle);
            if (posterUrl != null) o.put("poster", posterUrl);
            if (pageId > 0) o.put("page_id", pageId);
        } catch (Exception ignored) { }
        return o;
    }

    private void toggleWant() {
        if (LocalStore.isWanted(getContext(), url)) {
            LocalStore.removeFromWant(getContext(), url);
            wantButton.setText("Хочу посмотреть");
        } else {
            LocalStore.addToWant(getContext(), asListEntry());
            wantButton.setText("✓ Хочу посмотреть");
        }
    }

    private void toggleBlacklist() {
        if (LocalStore.isBlacklisted(getContext(), url)) {
            LocalStore.removeFromBlacklist(getContext(), url);
            blacklistButton.setText("Скрыть из списков");
        } else {
            LocalStore.addToBlacklist(getContext(), asListEntry());
            blacklistButton.setText("Вернуть в списки");
            host.toast("Сериал скрыт из списков");
        }
    }

    /** The current client's playEpisode (SeasonvarActivity), mechanics
     *  unchanged: MediaModule.canPlay gate with the same honest toast,
     *  progress written before the start, PlayerActivity launched with
     *  a "url" extra. The file is resolved FRESH at press time through
     *  the relay «play» door (secureMark rotates per visit, §2.3); if
     *  that resolve fails, the card's own episode file is used — exactly
     *  what the old playEpisode played from the freshly fetched card.
     *  While resolving, the pressed button shows "…" (§3.4). */
    private void playEpisode(JSONObject tr, int index, JSONObject ep, TextView source) {
        if (!MediaModule.canPlay(getContext())) {
            host.toast("Включите модуль «Плеер» в списке модулей");
            return;
        }
        final int request = ++playRequest;
        final String requestedUrl = url;
        final String translationKey = tr.optString("key", "0");
        final String episodeTitle = ep.optString("title", "");
        JSONArray all = tr.optJSONArray("episodes");
        final int episodesTotal = all == null ? 0 : all.length();
        final String restoreText = source.getText().toString();
        source.setEnabled(false);
        source.setText("Загрузка…");
        host.io().execute(() -> {
            String file = "";
            String playLabel = "";
            String playSub = "";
            try {
                JSONObject resp = SeasonvarClient.get(getContext(), "play",
                        "?url=" + URLEncoder.encode(requestedUrl, "UTF-8")
                                + "&translation=" + URLEncoder.encode(translationKey, "UTF-8")
                                + "&episode=" + (index + 1));
                JSONObject play = resp.optJSONObject("play");
                if (play != null) {
                    // str(), not optString (0.5.0): a JSON null «file»
                    // became the literal string "null" here and the
                    // player was handed a stream URL of "null" — the
                    // same trap 0.4.9 closed for the other fields.
                    file = SeasonvarClient.str(play, "file");
                    playLabel = SeasonvarClient.str(play, "translation_label");
                    playSub = SeasonvarClient.str(play, "subtitle");
                }
                if (file.isEmpty()) file = SeasonvarClient.str(resp, "file");
            } catch (Exception ignored) {
                // No fresh resolve: fall through to the card's own file.
            }
            if (file.isEmpty()) file = SeasonvarClient.str(ep, "file");
            final String resolved = file;
            // OSD facts (0.4.9): the resolve reply wins; the card's
            // own translation label / episode subtitle are the
            // fallback — via str(), never optString (JSON null trap).
            final String voiceLabel = !playLabel.isEmpty() ? playLabel
                    : SeasonvarClient.str(tr, "label");
            final String subtitleRef = !playSub.isEmpty() ? playSub
                    : SeasonvarClient.str(ep, "subtitle");
            host.post(() -> {
                source.setEnabled(true);
                // The user can change voice, episode, season or screen during
                // the request. Never commit progress or launch a stale choice.
                if (request != playRequest || !isAttachedToWindow()) {
                    if (source == watchButton) updateWatchLabel();
                    else source.setText(restoreText);
                    return;
                }
                source.setText(restoreText);
                if (resolved.isEmpty()) {
                    host.toast("Ссылка на серию не разрешилась");
                    return;
                }
                // Resume (0.4.5): read the saved in-episode position
                // BEFORE saveProgress rewrites the record; the restart
                // begins 5 s before the stop point, and the player
                // records the new position under progress_key.
                long saved = LocalStore.getResumePositionMs(getContext(), url,
                        translationKey, index + 1);
                long startPos = saved > 0 ? Math.max(0, saved - 5000) : 0;
                LocalStore.saveProgress(getContext(), url, serialTitle, pageId, posterUrl,
                        translationKey, index + 1, episodeTitle, episodesTotal, -1);
                LocalStore.setPreferredTranslation(getContext(), url, translationKey);
                buildEpisodes(); // the started episode earns its ✓
                Intent playIntent = new Intent(getContext(), PlayerActivity.class)
                        .putExtra("url", resolved)
                        .putExtra("title", serialTitle + " — " + episodeTitle)
                        .putExtra("translation_label", voiceLabel)
                        .putExtra("subtitle", subtitleRef)
                        .putExtra("start_position_ms", startPos)
                        .putExtra("progress_key", PlayerProgressStore.seasonvarKey(
                                url, translationKey, index + 1))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                // Next-episode queue (0.4.6, reworked 0.4.7): EVERY
                // following episode of the season, each with a fresh
                // resolve URL the player GETs at transition time
                // (Kimi audit #4: a file resolved at start is dead by
                // transition — secureMark rotates). The card's own
                // episode file rides along as the baked fallback for
                // when the resolve fails twice. An episode enters the
                // queue only if it has a resolve URL or a baked file;
                // the three lists stay index-aligned ("" = absent).
                java.util.ArrayList<String> nUrls = new java.util.ArrayList<>();
                java.util.ArrayList<String> nResolve = new java.util.ArrayList<>();
                java.util.ArrayList<String> nTitles = new java.util.ArrayList<>();
                java.util.ArrayList<String> nKeys = new java.util.ArrayList<>();
                java.util.ArrayList<String> nSubs = new java.util.ArrayList<>();
                if (all != null) {
                    for (int j = index + 1; j < all.length(); j++) {
                        JSONObject nep = all.optJSONObject(j);
                        String nf = nep == null ? "" : SeasonvarClient.str(nep, "file");
                        String ru = SeasonvarClient.playUrl(getContext(), url,
                                translationKey, j + 1);
                        if (nf.isEmpty() && ru.isEmpty()) break;
                        nUrls.add(nf);
                        nResolve.add(ru);
                        nTitles.add(serialTitle + " — "
                                + (nep == null ? "" : nep.optString("title", "")));
                        nKeys.add(PlayerProgressStore.seasonvarKey(
                                url, translationKey, j + 1));
                        nSubs.add(nep == null ? ""
                                : SeasonvarClient.str(nep, "subtitle"));
                    }
                }
                boolean reachesLast = all != null
                        && index + 1 + nUrls.size() == all.length();
                if (!nUrls.isEmpty()) {
                    playIntent.putStringArrayListExtra("next_urls", nUrls);
                    playIntent.putStringArrayListExtra("next_resolve_urls", nResolve);
                    playIntent.putStringArrayListExtra("next_titles", nTitles);
                    playIntent.putStringArrayListExtra("next_keys", nKeys);
                    playIntent.putStringArrayListExtra("next_subtitles", nSubs);
                }
                // Finale honesty (0.4.9): reaching the season's last
                // episode is a SERIES finale only on the serial's
                // last season page (or when there is just one).
                boolean lastSeasonPage = seasonPages == null
                        || seasonPages.length() <= 1
                        || seasonIndex == seasonPages.length() - 1;
                playIntent.putExtra("next_final", reachesLast && lastSeasonPage);
                playIntent.putExtra("next_season_final",
                        reachesLast && !lastSeasonPage);
                getContext().startActivity(playIntent);
            });
        });
    }

    // ------------------------------------------------------------------ pieces
    /** Action button: raised idle, amber with dark text in focus (§1.4). */
    private TextView actionButton(String label, OnClickListener action) {
        Context ctx = getContext();
        TextView button = new TextView(ctx);
        button.setText(label);
        Theme.style(button, 15, Theme.TEXT, true);
        button.setSingleLine(true);
        button.setEllipsize(TextUtils.TruncateAt.END);
        button.setGravity(Gravity.CENTER);
        button.setBackground(Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                Theme.BORDER, Theme.BORDER_DP));
        button.setPadding(Theme.dp(ctx, 14), 0, Theme.dp(ctx, 14), 0);
        button.setFocusable(true);
        button.setFocusableInTouchMode(false);
        button.setClickable(true);
        button.setOnFocusChangeListener((v, hasFocus) -> {
            button.setBackground(hasFocus
                    ? Theme.accentBackground(ctx)
                    : Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                            Theme.BORDER, Theme.BORDER_DP));
            button.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
            if (hasFocus && rightScroll != null) rightScroll.scrollTo(0, 0);
        });
        button.setOnClickListener(action);
        return button;
    }

    private LayoutParams rightRowLp(Context ctx, int topMarginDp) {
        LayoutParams lp = new LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = Theme.dp(ctx, topMarginDp);
        return lp;
    }

    private static String emptyToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }
}

