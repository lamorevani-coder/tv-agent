package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerActivity;

import java.util.ArrayList;
import java.util.List;

/** A single vertical viewport. The header stays put, the feature scrolls with the shelves. */
public class HomeScreen extends LinearLayout {
    private final ScreenHost host;
    private final LinearLayout nav;
    private final TextView session;
    private final ScrollView scroll;
    private final LinearLayout body;
    private final List<View> rows = new ArrayList<>();
    private boolean featuredUpdate;
    private final LinearLayout feed;
    private final TextView retry;
    private final FrameLayout hero;
    private JSONArray updates;
    private String localSnapshot;
    private int generation;
    private int navIndex;
    private boolean loading;

    public HomeScreen(Context ctx, ScreenHost host) {
        super(ctx);
        this.host = host;
        setOrientation(VERTICAL);
        session = new TextView(ctx);
        session.setText(host.sessionLabel());
        nav = new LinearLayout(ctx);
        nav.setGravity(Gravity.CENTER);
        addLink("Поиск", host::goSearch);
        addLink("Каталог", host::goCatalog);
        addLink("Мои сериалы", host::goMySeries);
        addLink("Мои обновления", host::goMyUpdates);
        addLink("Топ", host::goTop);
        addLink("Скоро", host::goSoon);
        HorizontalScrollView links = new HorizontalScrollView(ctx);
        links.setFillViewport(true);
        links.setFocusable(false);
        links.setHorizontalScrollBarEnabled(false);
        links.addView(nav);
        addView(Theme.header(ctx, links, session));

        scroll = new ScrollView(ctx);
        scroll.setFocusable(false);
        scroll.setSmoothScrollingEnabled(false);
        scroll.setVerticalScrollBarEnabled(false);
        body = new LinearLayout(ctx);
        body.setOrientation(VERTICAL);
        int edge = dp(Theme.OVERSCAN_X_DP - 8);
        body.setPadding(edge, dp(6), edge, 0);
        scroll.addView(body, new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));
        addView(scroll, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
        hero = new FrameLayout(ctx);
        hero.setFocusable(true);
        hero.setClipToOutline(true);
        hero.setBackground(Theme.cardBackground(ctx));
        feed = new LinearLayout(ctx);
        feed.setOrientation(VERTICAL);
        retry = new TextView(ctx);
        retry.setFocusable(true);
        retry.setText("Повторить");
        retry.setOnClickListener(v -> loadUpdates());
        retry.setOnFocusChangeListener((v, focused) -> Theme.option(retry, false, focused));
        Theme.option(retry, false, false);
        refresh();
    }

    public static View build(ScreenHost host) { return new HomeScreen(host.ctx(), host); }

    private int dp(int value) { return Theme.dp(getContext(), value); }

    private void addLink(String label, Runnable action) {
        TextView link = new TextView(getContext());
        link.setText(label);
        link.setSingleLine(true);
        link.setGravity(Gravity.CENTER);
        link.setFocusable(true);
        link.setPadding(dp(13), 0, dp(13), 0);
        Theme.style(link, 15, Theme.TEXT_SECONDARY, true);
        int index = nav.getChildCount();
        link.setOnClickListener(v -> action.run());
        link.setOnFocusChangeListener((v, focused) -> {
            link.setTextColor(focused ? Theme.ON_ACCENT : Theme.TEXT_SECONDARY);
            link.setBackground(focused ? Theme.accentBackground(getContext()) : null);
            if (focused) {
                navIndex = index;
                Theme.reveal(link);
                scroll.scrollTo(0, 0);
            }
        });
        nav.addView(link, new LayoutParams(LayoutParams.WRAP_CONTENT, dp(36)));
    }

    public void refresh() {
        host.refreshSession(() -> session.setText(host.sessionLabel()));
        restore(findFocus());
        loadUpdates();
    }

    /** Reconcile local changes without re-fetching or jumping to the first tile. */
    void restore(View last) {
        Context ctx = getContext();
        JSONArray progress = LocalStore.getAllProgress(ctx);
        JSONArray mine = LocalStore.getMySeries(ctx);
        JSONArray want = LocalStore.getWant(ctx);
        String snapshot = progress.toString() + mine + want + LocalStore.getBlacklist(ctx);
        if (!snapshot.equals(localSnapshot)) {
            localSnapshot = snapshot;
            body.removeAllViews();
            rows.clear();
            featuredUpdate = false;
            hero.removeAllViews();
            JSONArray more = new JSONArray();
            JSONArray visible = LocalStore.withoutBlacklisted(ctx, progress);
            for (int i = 0; i < visible.length(); i++) {
                JSONObject item = visible.optJSONObject(i);
                if (LocalStore.nextEpisode(item) == 0 || SeasonvarClient.str(item, "url").isEmpty()
                        || SeasonvarClient.str(item, "title").isEmpty()) continue;
                if (hero.getChildCount() == 0) feature(item);
                else more.put(item);
            }
            shelf(body, "Продолжить просмотр", more);
            body.addView(feed);
            renderUpdates();
            shelf(body, "Мои сериалы", mine);
            shelf(body, "Хочу посмотреть", want);
        }
        if (last == null) return;
        post(() -> {
            if (!isShown()) return;
            if (last.isShown() && last.requestFocus()) return;
            if (last instanceof TileView) {
                TileView old = (TileView) last;
                for (View target : rows) {
                    if (!(target instanceof FocusGrid)) continue;
                    FocusGrid row = (FocusGrid) target;
                    if (!row.getTag().equals(old.getTag())) continue;
                    for (int i = 0; i < row.getTileCount(); i++)
                        if (row.getTileAt(i).getUrl().equals(old.getUrl()) && row.focusTile(i)) return;
                    if (row.focusFirst()) return;
                }
            }
            focusEntry();
        });
    }

    private void feature(JSONObject item) {
        Context ctx = getContext();
        LayoutParams heroLp = new LayoutParams(LayoutParams.MATCH_PARENT, dp(166));
        heroLp.leftMargin = heroLp.rightMargin = dp(8);
        body.addView(hero, 0, heroLp);
        ImageView art = new ImageView(ctx);
        art.setScaleType(ImageView.ScaleType.CENTER_CROP);
        hero.addView(art, new FrameLayout.LayoutParams(dp(515), LayoutParams.MATCH_PARENT, Gravity.END));
        PosterLoader.get(ctx).load(art, SeasonvarClient.str(item, "poster"),
                item.optInt("page_id", 0), dp(515), dp(166));
        View shade = new View(ctx);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0xff1a283c, 0xff1a283c, 0xec1a283c, 0x32132135, 0x00132135}));
        hero.addView(shade);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(VERTICAL);
        info.setGravity(Gravity.CENTER_VERTICAL);
        info.setPadding(dp(25), 0, 0, 0);
        hero.addView(info, new FrameLayout.LayoutParams(dp(465), LayoutParams.MATCH_PARENT));
        String title = SeasonvarClient.str(item, "title");
        String display = featuredUpdate ? MyUpdatesScreen.serialTitleFromUpdate(title) : title;
        TextView heading = line(display.isEmpty() ? title : display, 30, Theme.TEXT, true);
        info.addView(heading);
        int total = item.optInt("episodes_total");
        int episode = LocalStore.nextEpisode(item);
        long position = item.optBoolean("position_finished") ? 0 : item.optLong("position_ms");
        long length = item.optLong("duration_ms");
        String meta = "Серия " + episode + (total >= episode ? " из " + total : "");
        if (position > 0) meta += "    ·    " + PlayerActivity.formatTime(position)
                + (length > position ? "  /  " + PlayerActivity.formatTime(length) : "");
        if (featuredUpdate) {
            int season = MyUpdatesScreen.seasonFromTitle(title);
            int number = MyUpdatesScreen.episodeFromTitle(title);
            meta = "Новое на SeasonVar" + (season > 0 ? "    ·    Сезон " + season : "")
                    + (number > 0 ? "    ·    Серия " + number : "");
        }
        TextView detail = line(meta, 15, Theme.TEXT_SECONDARY, false);
        detail.setPadding(0, dp(5), 0, 0);
        info.addView(detail);
        if (length > 0 && position > 0) {
            FrameLayout track = new FrameLayout(ctx);
            track.setBackground(Theme.cardBackground(ctx, 0x44ffffff, 0, 0));
            View played = new View(ctx);
            played.setBackground(Theme.cardBackground(ctx, Theme.ACCENT, 0, 0));
            played.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            track.addView(played, new FrameLayout.LayoutParams(
                    Math.max(1, (int) (dp(260) * Math.min(1d, (double) position / length))), dp(4)));
            LayoutParams lp = new LayoutParams(dp(260), dp(4));
            lp.topMargin = dp(11);
            info.addView(track, lp);
        }
        String label = featuredUpdate ? "Открыть сериал" : "Продолжить";
        TextView action = line("▶   " + label, 15, Theme.TEXT, true);
        LayoutParams actionLp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(37));
        actionLp.topMargin = dp(15);
        info.addView(action, actionLp);
        hero.setContentDescription(label + ". " + title + ". " + meta);
        hero.setOnClickListener(v -> openTile(item));
        hero.setOnLongClickListener(v -> menu(item));
        hero.setOnFocusChangeListener((v, focused) -> {
            styleFeature(action, focused);
            if (focused) scroll.scrollTo(0, 0);
        });
        styleFeature(action, hero.hasFocus());
    }

    private void styleFeature(TextView action, boolean focused) {
        action.setBackground(focused ? Theme.accentBackground(getContext())
                : Theme.cardBackground(getContext(), 0x33ffffff, 0, 0));
        action.setPadding(dp(18), 0, dp(18), 0);
        action.setGravity(Gravity.CENTER);
        action.setTextColor(focused ? Theme.ON_ACCENT : Theme.TEXT);
        hero.setForeground(focused ? Theme.cardBackground(getContext(), 0, Theme.ACCENT, 2) : null);
    }

    private TextView line(String text, int sp, int color, boolean bold) {
        TextView line = new TextView(getContext());
        Theme.style(line, sp, color, bold);
        line.setText(text);
        line.setSingleLine(true);
        line.setEllipsize(TextUtils.TruncateAt.END);
        return line;
    }

    private void loadUpdates() {
        if (loading) return;
        loading = true;
        if (updates == null) renderUpdates();
        final int request = ++generation;
        host.io().execute(() -> {
            JSONArray items = null;
            try { items = SeasonvarClient.updates(getContext()).optJSONArray("items"); }
            catch (Exception ignored) { }
            final JSONArray result = items;
            host.post(() -> {
                if (request != generation) return;
                loading = false;
                View old = feed.findFocus();
                updates = result;
                renderUpdates();
                if (old != null && isShown()) restore(old);
            });
        });
    }

    private void renderUpdates() {
        // The feed may finish after other shelves. Insert it between history and favorites.
        int position = 0;
        for (int i = 0; i < body.indexOfChild(feed); i++)
            if (body.getChildAt(i) instanceof HorizontalScrollView) position++;
        rows.removeIf(row -> row == retry || row.getParent() != null && row.getParent().getParent() == feed);
        if (featuredUpdate) {
            body.removeView(hero);
            hero.removeAllViews();
            featuredUpdate = false;
        }
        feed.removeAllViews();
        if (updates != null) {
            JSONArray fresh = LocalStore.withoutBlacklisted(getContext(), updates);
            if (hero.getParent() == null && fresh.length() > 1) {
                JSONObject first = fresh.optJSONObject(0);
                if (!SeasonvarClient.str(first, "title").isEmpty() && !SeasonvarClient.str(first, "url").isEmpty()) {
                    featuredUpdate = true;
                    feature(first);
                    JSONArray rest = new JSONArray();
                    for (int i = 1; i < fresh.length(); i++) rest.put(fresh.opt(i));
                    fresh = rest;
                }
            }
            if (shelf(feed, "Новые серии", fresh, position)) {
                return;
            }
        }
        TextView message = line(loading ? "Загружаем новые серии…"
                : updates == null ? "Не удалось загрузить новые серии" : "Свежих серий пока нет",
                16, Theme.TEXT_SECONDARY, false);
        message.setPadding(dp(8), dp(18), 0, dp(10));
        feed.addView(message);
        if (!loading && updates == null) {
            LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(38));
            lp.leftMargin = dp(8);
            feed.addView(retry, lp);
            rows.add(position, retry);
        }
    }

    private void shelf(LinearLayout section, String name, JSONArray source) {
        shelf(section, name, LocalStore.withoutBlacklisted(getContext(), source), rows.size());
    }

    private boolean shelf(LinearLayout section, String name, JSONArray items, int position) {
        Context ctx = getContext();
        if (items.length() == 0) return false;
        FocusGrid row = new FocusGrid(ctx, items.length());
        row.setTag(name);
        row.setGapsDp(15, 0);
        row.setTiles(items, Theme.POSTER_SHELF_W_DP, Theme.POSTER_SHELF_H_DP);
        if (row.getTileCount() == 0) return false;
        for (int i = 0; i < row.getTileCount(); i++) row.getTileAt(i).setTag(name);
        TextView label = line(name, 19, Theme.TEXT, true);
        label.setPadding(dp(8), dp(11), 0, 0);
        section.addView(label);
        HorizontalScrollView strip = new HorizontalScrollView(ctx);
        strip.setHorizontalScrollBarEnabled(false);
        strip.setSmoothScrollingEnabled(false);
        strip.setFocusable(false);
        strip.addView(row, new FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT));
        section.addView(strip);
        row.setOnTileClickListener((tile, data, index) -> openTile(data));
        row.setOnTileLongClickListener((tile, data, index) -> menu(data));
        row.setOnTileFocusListener((tile, data, index) -> tile.post(() -> {
            if (!tile.isFocused()) return;
            int x = tile.getLeft() - dp(7);
            int right = tile.getRight() + dp(7);
            if (x < strip.getScrollX()) strip.scrollTo(x, 0);
            else if (right > strip.getScrollX() + strip.getWidth())
                strip.scrollTo(right - strip.getWidth(), 0);
            int offset = section == body ? 0 : section.getTop();
            int y = label.getTop() + offset;
            int bottom = strip.getBottom() + offset;
            if (y < scroll.getScrollY()) scroll.scrollTo(0, y);
            else if (bottom > scroll.getScrollY() + scroll.getHeight())
                scroll.scrollTo(0, bottom - scroll.getHeight());
        }));
        rows.add(position, row);
        return true;
    }

    private void openTile(JSONObject item) {
        String url = SeasonvarClient.str(item, "url");
        int episode = LocalStore.nextEpisode(item);
        String voice = SeasonvarClient.str(item, "translation");
        if (episode == 0) episode = MyUpdatesScreen.episodeFromTitle(SeasonvarClient.str(item, "title"));
        if (episode > 0) host.openSerial(url, episode, voice.isEmpty() ? null : voice);
        else host.openSerial(url);
    }

    private boolean menu(JSONObject item) {
        View focus = findFocus();
        TileMenu.show(getContext(), item, new TileMenu.Listener() {
            @Override public void onOpen(JSONObject t) { openTile(t); }
            @Override public void onContinue(JSONObject t, JSONObject progress) { openTile(progress); }
            @Override public void onChanged() { restore(focus); }
        });
        return true;
    }

    boolean onHero() { return hero.hasFocus(); }

    public boolean focusEntry() {
        // A feed response must not decide where OK will take a new viewer.
        if (!featuredUpdate && hero.getParent() != null) return hero.requestFocus();
        return nav.getChildAt(navIndex).requestFocus();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event);
        int key = event.getKeyCode();
        if (nav.hasFocus()) {
            if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT) {
                int next = navIndex + (key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
                if (next >= 0 && next < nav.getChildCount()) nav.getChildAt(next).requestFocus();
                return true;
            }
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && hero.getParent() != null) return hero.requestFocus();
        }
        if (key == KeyEvent.KEYCODE_DPAD_UP && onHero()) return nav.getChildAt(navIndex).requestFocus();
        if (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_UP) {
            int index = -1;
            for (int i = 0; i < rows.size(); i++) if (rows.get(i).hasFocus()) index = i;
            int next = index + (key == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1);
            if (next < 0 && index >= 0)
                return hero.getParent() != null ? hero.requestFocus() : nav.getChildAt(navIndex).requestFocus();
            if (next >= 0 && next < rows.size()) {
                View target = rows.get(next);
                if (target == retry) return retry.requestFocus();
                return ((FocusGrid) target).restoreFocus();
            }
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
