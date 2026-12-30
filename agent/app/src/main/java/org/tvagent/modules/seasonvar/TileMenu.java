package org.tvagent.modules.seasonvar;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.View;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONObject;

/** Tile context menu (long-press OK, DESIGN-NEW.md §1.4, §5.2): a Dialog
 *  rendered in the module's Theme colors — Surface panel, raised rows,
 *  focused row amber with dark text — never the system AlertDialog look.
 *
 *  Items depend on LocalStore state, read at show time:
 *   - «Открыть» — always;
 *   - «В мои сериалы» / «Убрать из моих сериалов» — toggles LocalStore
 *     (only when the tile has a url: favorites are keyed by it);
 *   - «Продолжить: серия N» — only when LocalStore has progress for
 *     this url (N is the episode that was started, §3.5).
 *
 *  The menu itself only owns the favorite toggle. Opening a card or
 *  resuming playback belongs to the host screen, so the full form takes
 *  a Listener; the short form show(ctx, tile, onChanged) reports every
 *  chosen action through onChanged after dismissal, which is enough
 *  for hosts that just re-read LocalStore / rebuild their shelves. */
public final class TileMenu {
    private TileMenu() { }

    public interface Listener {
        /** «Открыть» chosen. */
        void onOpen(JSONObject tile);
        /** «Продолжить» chosen; progress is the LocalStore record. */
        void onContinue(JSONObject tile, JSONObject progress);
        /** Favorite state changed in LocalStore. */
        void onChanged();
    }

    /** Short form: favorite toggles apply immediately; any chosen action
     *  runs onChanged (may be null) once, after the dialog dismisses. */
    public static void show(Context ctx, JSONObject tile, Runnable onChanged) {
        show(ctx, tile, new Listener() {
            @Override public void onOpen(JSONObject t) { run(onChanged); }
            @Override public void onContinue(JSONObject t, JSONObject p) { run(onChanged); }
            @Override public void onChanged() { run(onChanged); }
        });
    }

    public static void show(Context ctx, JSONObject tile, Listener listener) {
        if (ctx == null || tile == null) return;
        final String url = tile.optString("url", "");
        final boolean favorite = !url.isEmpty() && LocalStore.isFavorite(ctx, url);
        final JSONObject progress = url.isEmpty() ? null : LocalStore.getProgress(ctx, url);
        final int episode = progress == null ? 0 : progress.optInt("episode", 0);

        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackground(Theme.cardBackground(ctx, Theme.SURFACE,
                Theme.BORDER, Theme.BORDER_DP));
        int pad = Theme.dp(ctx, 20);
        panel.setPadding(pad, Theme.dp(ctx, 16), pad, Theme.dp(ctx, 16));

        TextView heading = new TextView(ctx);
        heading.setText(tile.optString("title", ""));
        Theme.style(heading, Theme.SP_SHELF_TITLE, Theme.TEXT, true);
        heading.setMaxLines(2);
        heading.setEllipsize(TextUtils.TruncateAt.END);
        heading.setFocusable(false);
        panel.addView(heading, rowLp(ctx, 0));

        String en = tile.optString("title_en", "");
        if (!en.isEmpty()) {
            TextView sub = new TextView(ctx);
            sub.setText(en);
            Theme.applyMeta(sub);
            sub.setMaxLines(1);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setFocusable(false);
            panel.addView(sub, rowLp(ctx, 4));
        }

        View first = null;

        TextView open = item(ctx, "Открыть");
        open.setOnClickListener(v -> {
            dialog.dismiss();
            if (listener != null) listener.onOpen(tile);
        });
        panel.addView(open, rowLp(ctx, 14));
        first = open;

        if (progress != null && episode > 0) {
            TextView cont = item(ctx, "Продолжить: серия " + episode);
            cont.setOnClickListener(v -> {
                dialog.dismiss();
                if (listener != null) listener.onContinue(tile, progress);
            });
            panel.addView(cont, rowLp(ctx, 8));
        }

        if (!url.isEmpty()) {
            TextView fav = item(ctx, favorite
                    ? "Убрать из моих сериалов" : "В мои сериалы");
            fav.setOnClickListener(v -> {
                if (favorite) LocalStore.removeFromMySeries(ctx, url);
                else LocalStore.addToMySeries(ctx, tile);
                dialog.dismiss();
                if (listener != null) listener.onChanged();
            });
            panel.addView(fav, rowLp(ctx, 8));
        }

        TextView hint = new TextView(ctx);
        hint.setText("OK — выбрать · Back — закрыть");
        Theme.applyHint(hint);
        hint.setFocusable(false);
        panel.addView(hint, rowLp(ctx, 14));

        dialog.setContentView(panel, new LinearLayout.LayoutParams(
                Theme.dp(ctx, 380), LinearLayout.LayoutParams.WRAP_CONTENT));
        Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            window.setDimAmount(0.6f);
        }
        dialog.show();
        // Focus is deterministic (§1.4): first item, not "wherever Android puts it".
        final View toFocus = first;
        if (toFocus != null) toFocus.post(toFocus::requestFocus);
    }

    // ------------------------------------------------------------------ pieces
    /** A menu row: raised surface idle, amber with dark text in focus (§1.4). */
    private static TextView item(Context ctx, String label) {
        TextView v = new TextView(ctx);
        v.setText(label);
        Theme.style(v, Theme.SP_BODY, Theme.TEXT, false);
        v.setBackground(Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                Theme.BORDER, Theme.BORDER_DP));
        v.setPadding(Theme.dp(ctx, 14), Theme.dp(ctx, 10),
                Theme.dp(ctx, 14), Theme.dp(ctx, 10));
        v.setFocusable(true);
        v.setFocusableInTouchMode(false);
        v.setClickable(true);
        v.setOnFocusChangeListener((view, hasFocus) -> {
            v.setBackground(hasFocus
                    ? Theme.accentBackground(ctx)
                    : Theme.cardBackground(ctx, Theme.SURFACE_RAISED,
                            Theme.BORDER, Theme.BORDER_DP));
            v.setTextColor(hasFocus ? Theme.ON_ACCENT : Theme.TEXT);
        });
        return v;
    }

    private static LinearLayout.LayoutParams rowLp(Context ctx, int topMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = Theme.dp(ctx, topMarginDp);
        return lp;
    }

    private static void run(Runnable r) {
        if (r != null) r.run();
    }
}
