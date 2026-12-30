package org.tvagent.modules.seasonvar;

import android.app.Activity;
import android.content.Context;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** SeasonVar module screen shell and navigator (DESIGN-NEW.md §5.1):
 *  the slimmed-down replacement for the old all-in-one Activity. It
 *  owns only the frame — the Theme gradient, the header with the
 *  module title and the session status, the screen container, the
 *  navigation stack and the remote-hint line — and implements
 *  ScreenHost for the screen classes (HomeScreen, CatalogScreen,
 *  SearchScreen, MySeriesScreen, CardScreen), which do all rendering.
 *
 *  Navigation is a stack home -> catalog/search/myseries -> card.
 *  A pushed screen stays alive (only detached from the container), so
 *  Back re-attaches the same instance and puts focus back on the view
 *  that held it when the screen was left (§1.4); Back on home exits.
 *
 *  Entry point is unchanged: the same Activity name the manifest
 *  already registers (not exported), started with no extras by
 *  EnterCord Home and by the seasonvar.open command. Data comes only
 *  through SeasonvarClient, as before; the Activity itself reads
 *  nothing but the service status for the header. */
public final class SeasonvarActivity extends Activity implements ScreenHost {

    private enum Kind { HOME, CATALOG, SEARCH, MY_SERIES, MY_UPDATES, TOP, SOON, CARD }

    private static final class Entry {
        final Kind kind;
        final View screen;
        /** View that held focus when this screen was covered. */
        View lastFocus;

        Entry(Kind kind, View screen) {
            this.kind = kind;
            this.screen = screen;
        }
    }

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Deque<Entry> stack = new ArrayDeque<>();

    private FrameLayout container;
    private TextView sessionView;
    /** Raw session value of the service status: guest/account/premium. */
    private String session = "guest";
    /** premium_until of the status, only when the service sent it. */
    private String premiumUntil;

    // ------------------------------------------------------------ lifecycle
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(Theme.backgroundGradient());
        // Header and hint line are FIXED zones (0.4.4): the shell clips
        // at its own bounds and at the container's, so a screen can
        // never paint over them (0.4.3 screens did, live on TV). The
        // focus-scale overflow lives deeper, inside each grid.
        root.setClipChildren(true);
        root.setClipToPadding(true);

        // ---- header: module title left, session status right (§3.1)
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setPadding(Theme.dp(this, Theme.OVERSCAN_X_DP),
                Theme.dp(this, Theme.OVERSCAN_Y_DP),
                Theme.dp(this, Theme.OVERSCAN_X_DP), Theme.dp(this, 6));
        TextView title = new TextView(this);
        title.setText("SeasonVar — сериалы");
        Theme.applyScreenTitle(title);
        title.setFocusable(false);
        header.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        sessionView = new TextView(this);
        Theme.applyMeta(sessionView);
        sessionView.setFocusable(false);
        sessionView.setText(sessionLabel());
        header.addView(sessionView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(header);

        // ---- screen container
        container = new FrameLayout(this);
        container.setClipChildren(true);
        container.setClipToPadding(true);
        root.addView(container, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // ---- remote-hint line: never focusable, never steals focus (§3.0)
        TextView hints = new TextView(this);
        hints.setText("OK — открыть · Back — назад · Удержание OK — меню");
        Theme.applyHint(hints);
        hints.setFocusable(false);
        hints.setPadding(Theme.dp(this, Theme.OVERSCAN_X_DP), Theme.dp(this, 6),
                Theme.dp(this, Theme.OVERSCAN_X_DP),
                Theme.dp(this, Theme.OVERSCAN_Y_DP));
        root.addView(hints);

        setContentView(root);

        // Home first; its constructor already asks for a session
        // refresh, but the header must not depend on one screen.
        goHome();
        refreshSession(null);
    }

    @Override public void onBackPressed() {
        if (stack.size() > 1) {
            stack.pop();
            showTop(true);
        } else {
            super.onBackPressed(); // on home: exit the module (§3.1)
        }
    }

    /** Return from the player activity (0.4.6): the player is a
     *  separate activity on top of this one, so coming back lands
     *  here, not in the back-stack logic. The card folds the position
     *  the player recorded (in 0.4.5 nothing re-read it on this path
     *  and «Продолжить» stayed stale — resume looked dead); home
     *  re-reads its local shelves so «Продолжить просмотр» is honest
     *  too. */
    @Override protected void onResume() {
        super.onResume();
        Entry top = stack.peek();
        if (top == null) return;
        if (top.screen instanceof CardScreen)
            ((CardScreen) top.screen).onReturnFromPlayer();
        else if (top.screen instanceof HomeScreen)
            ((HomeScreen) top.screen).refresh();
        else if (top.screen instanceof MyUpdatesScreen)
            ((MyUpdatesScreen) top.screen).refresh();
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    // ------------------------------------------------------------- ScreenHost
    @Override public Context ctx() { return this; }

    @Override public ExecutorService io() { return io; }

    @Override public void post(Runnable r) { runOnUiThread(r); }

    @Override public void openSerial(String url) {
        if (url == null || url.isEmpty()) { toast("Нет ссылки на сериал"); return; }
        push(Kind.CARD, new CardScreen(this, this, url));
    }

    /** Deep link (0.4.7): the card lands on the exact episode. */
    @Override public void openSerial(String url, int episode, String translationKey) {
        if (url == null || url.isEmpty()) { toast("Нет ссылки на сериал"); return; }
        push(Kind.CARD, new CardScreen(this, this, url, episode, translationKey));
    }

    @Override public void goHome() {
        if (!popTo(Kind.HOME))
            push(Kind.HOME, new HomeScreen(this, this));
    }

    @Override public void goCatalog() {
        if (!popTo(Kind.CATALOG))
            push(Kind.CATALOG, new CatalogScreen(this, this));
    }

    @Override public void goSearch() {
        if (!popTo(Kind.SEARCH))
            push(Kind.SEARCH, new SearchScreen(this, this));
    }

    @Override public void goMySeries() {
        if (!popTo(Kind.MY_SERIES))
            push(Kind.MY_SERIES, new MySeriesScreen(this, this));
    }

    @Override public void goMyUpdates() {
        if (!popTo(Kind.MY_UPDATES))
            push(Kind.MY_UPDATES, new MyUpdatesScreen(this, this));
    }

    @Override public void goTop() {
        if (!popTo(Kind.TOP))
            push(Kind.TOP, new TopScreen(this, this));
    }

    @Override public void goSoon() {
        if (!popTo(Kind.SOON))
            push(Kind.SOON, new SoonScreen(this, this));
    }

    @Override public void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    /** «Гость» / «Аккаунт» / «Premium до …» — exactly the session (and,
     *  when present, premium_until) values of the service status. */
    @Override public String sessionLabel() {
        if ("premium".equals(session))
            return premiumUntil == null || premiumUntil.isEmpty()
                    ? "Premium" : "Premium до " + premiumUntil;
        if ("account".equals(session)) return "Аккаунт";
        return "Гость";
    }

    @Override public void refreshSession(Runnable done) {
        io.execute(() -> {
            String s = session;
            String until = premiumUntil;
            try {
                JSONObject status = SeasonvarClient.status(this);
                s = status.optString("session", "guest");
                until = status.has("premium_until") && !status.isNull("premium_until")
                        ? status.optString("premium_until", "") : null;
                if (until != null && until.isEmpty()) until = null;
            } catch (Exception ignored) {
                // Keep the last known session; screens show their own
                // offline state, the header never invents one.
            }
            final String fs = s;
            final String funtil = until;
            runOnUiThread(() -> {
                session = fs;
                premiumUntil = funtil;
                sessionView.setText(sessionLabel());
                if (done != null) done.run();
            });
        });
    }

    // ------------------------------------------------------------ navigation
    /** Cover the current screen with a new one, remembering its focus. */
    private void push(Kind kind, View screen) {
        Entry top = stack.peek();
        if (top != null) top.lastFocus = getCurrentFocus();
        stack.push(new Entry(kind, screen));
        showTop(false);
    }

    /** Unwind to an already-stacked screen of this kind, if there is one. */
    private boolean popTo(Kind kind) {
        boolean found = false;
        for (Entry e : stack)
            if (e.kind == kind) { found = true; break; }
        if (!found) return false;
        while (stack.peek() != null && stack.peek().kind != kind) stack.pop();
        showTop(true);
        return true;
    }

    private void showTop(boolean returning) {
        Entry top = stack.peek();
        if (top == null) return;
        container.removeAllViews();
        container.addView(top.screen, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        if (returning) restoreFocus(top);
        else top.screen.post(() -> focusEntry(top.screen));
    }

    /** Back-return focus (§1.4): the same view that held focus when the
     *  screen was left. «Мои сериалы» and search first re-read their
     *  local data — their refresh() restores the remembered tile
     *  itself; home, catalog and card come back untouched, so their
     *  focus position and scroll survive as they were. */
    private void restoreFocus(Entry entry) {
        View screen = entry.screen;
        if (screen instanceof CardScreen) {
            // Fold any player record before focus returns (0.4.6).
            ((CardScreen) screen).onReturnFromPlayer();
        }
        if (screen instanceof MySeriesScreen) {
            ((MySeriesScreen) screen).refresh();
            return;
        }
        if (screen instanceof SearchScreen) {
            ((SearchScreen) screen).refresh();
            return;
        }
        if (screen instanceof MyUpdatesScreen) {
            ((MyUpdatesScreen) screen).refresh();
            return;
        }
        final View last = entry.lastFocus;
        screen.post(() -> {
            if (last == null || !last.requestFocus()) focusEntry(screen);
        });
    }

    /** Deterministic entry focus, per screen (§1.4). */
    private void focusEntry(View screen) {
        if (screen instanceof HomeScreen) ((HomeScreen) screen).focusEntry();
        else if (screen instanceof CatalogScreen) ((CatalogScreen) screen).focusEntry();
        else if (screen instanceof SearchScreen) ((SearchScreen) screen).focusEntry();
        else if (screen instanceof MySeriesScreen) ((MySeriesScreen) screen).focusEntry();
        else if (screen instanceof MyUpdatesScreen) ((MyUpdatesScreen) screen).focusEntry();
        else if (screen instanceof TopScreen) ((TopScreen) screen).focusEntry();
        else if (screen instanceof SoonScreen) ((SoonScreen) screen).focusEntry();
        else if (screen instanceof CardScreen) ((CardScreen) screen).focusEntry();
    }
}
