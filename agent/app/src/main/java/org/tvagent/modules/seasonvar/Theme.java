package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.widget.TextView;

import java.util.Locale;

/** Visual theme of the SeasonVar module (DESIGN-NEW.md §1.2-1.4):
 *  palette, type scale, dp conversion and drawable/text factories.
 *  One source of truth instead of color/size literals spread over the
 *  screens. No custom fonts: the system sans-serif is used, so Cyrillic
 *  is guaranteed on any TV firmware. */
public final class Theme {
    private Theme() { }

    // ------------------------------------------------------- palette (§1.2)
    public static final int BG_DEEP = 0xff080b12;          // bottom of the screen gradient
    public static final int BG = 0xff111925;               // top of the gradient, behind shelves
    public static final int SURFACE = 0xff192231;          // poster-less tile, panels, dialogs
    public static final int SURFACE_RAISED = 0xff222e40;   // menus, filter chips
    public static final int BORDER = 0xff334155;           // quiet 1dp card outline
    public static final int ACCENT = 0xffffc058;           // amber: focus, OK actions, progress
    public static final int ACCENT_SOFT = 0xffffd28f;      // glow/underlines only, never text on amber
    public static final int ON_ACCENT = 0xff17181d;        // dark text on an amber button (§1.4)
    public static final int TEXT = 0xfff2f5fa;             // titles, headings
    public static final int TEXT_SECONDARY = 0xffbcc9dc;   // original title, meta lines
    public static final int TEXT_QUIET = 0xff9aacc3;       // captions, counters, remote hints
    public static final int RATING_KINOPOISK = 0xffff7a1a; // KP rating digit/marker only
    public static final int RATING_IMDB = 0xfff5c518;      // IMDb rating digit/marker only
    public static final int SUCCESS = 0xff3ddc84;          // "new episode" badge, account session
    public static final int ERROR = 0xffff6b6b;            // honest offline/error banners only

    // ---------------------------------------------------- type scale (§1.3)
    public static final int SP_SCREEN_TITLE = 25;
    public static final int SP_DETAIL_TITLE = 29;
    public static final int SP_SHELF_TITLE = 20;
    public static final int SP_CARD_TITLE = 15;
    public static final int SP_META = 14;
    public static final int SP_RATING = 15;
    public static final int SP_VOTES = 12;
    public static final int SP_BODY = 16;
    public static final int SP_HINT = 13;
    public static final int SP_ORIGINAL_TITLE = 18;   // details screen (§3.4)
    public static final int SP_SEARCH_QUERY = 20;     // search screen (§3.3)

    public static final float BODY_LINE_SPACING = 1.35f;

    // ----------------------------------------------------------- focus (§1.4)
    public static final float FOCUS_SCALE = 1.025f;
    public static final int FOCUS_ANIM_MS = 120;
    public static final int FOCUS_BORDER_DP = 3;
    public static final int BORDER_DP = 1;

    // ------------------------------------------------------ geometry (§3.0)
    public static final int OVERSCAN_X_DP = 48;
    public static final int OVERSCAN_Y_DP = 27;
    public static final int CARD_RADIUS_DP = 9;
    public static final int POSTER_SHELF_W_DP = 110;    // home shelves / continue (§3.1, §3.5)
    public static final int POSTER_SHELF_H_DP = 158;
    public static final int POSTER_CATALOG_W_DP = 92;   // catalog grid (§3.2)
    public static final int POSTER_CATALOG_H_DP = 138;
    public static final int POSTER_GRID_W_DP = 104;     // search / my series (§3.3, §3.6)
    public static final int POSTER_GRID_H_DP = 156;
    public static final int POSTER_DETAIL_W_DP = 200;   // details (§3.4)
    public static final int POSTER_DETAIL_H_DP = 300;

    // ------------------------------------------------------------------ dp
    public static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    public static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    // ------------------------------------------------------------ drawables
    /** Vertical screen background: always BG -> BG_DEEP (§1.2). */
    public static GradientDrawable backgroundGradient() {
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG, BG_DEEP});
    }

    /** Card/panel fill with a quiet 1dp outline. */
    public static GradientDrawable cardBackground(Context ctx) {
        return cardBackground(ctx, SURFACE, BORDER, BORDER_DP);
    }

    public static GradientDrawable cardBackground(Context ctx, int fill, int stroke, int strokeDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(ctx, CARD_RADIUS_DP));
        if (strokeDp > 0) d.setStroke(dp(ctx, strokeDp), stroke);
        return d;
    }

    /** Focused card: same fill, amber 3dp frame (§1.4). The caller also
     *  scales the view to FOCUS_SCALE; the frame alone must stay visible
     *  even where scaling is not applied. */
    public static GradientDrawable focusBackground(Context ctx) {
        return cardBackground(ctx, SURFACE, ACCENT, FOCUS_BORDER_DP);
    }

    public static GradientDrawable focusBackground(Context ctx, int fill) {
        return cardBackground(ctx, fill, ACCENT, FOCUS_BORDER_DP);
    }

    /** Amber fill for a focused button; pair with ON_ACCENT text (§1.4). */
    public static GradientDrawable accentBackground(Context ctx) {
        return cardBackground(ctx, ACCENT, ACCENT, 0);
    }

    /** Raised pill behind a chip (filters, translations, ratings). */
    public static GradientDrawable chipBackground(Context ctx, boolean active) {
        GradientDrawable d = cardBackground(ctx, active ? ACCENT : SURFACE_RAISED,
                active ? ACCENT : BORDER, BORDER_DP);
        d.setCornerRadius(dp(ctx, 18));
        return d;
    }

    // --------------------------------------------------------- rating chips
    /** Rating colors are reserved for ratings and nothing else (§1.2). */
    /** The shell owns the top and bottom safe areas. */
    static void screenInsets(android.view.View view) {
        Context ctx = view.getContext();
        int side = dp(ctx, OVERSCAN_X_DP);
        view.setPadding(side, dp(ctx, 10), side, 0);
    }

    /** A selection persists when the user moves away. Only focus is solid amber. */
    static void option(TextView view, boolean selected, boolean focused) {
        Context ctx = view.getContext();
        view.setSelected(selected);
        style(view, SP_META, focused ? ON_ACCENT : selected ? ACCENT_SOFT : TEXT, true);
        view.setBackground(focused ? accentBackground(ctx) : cardBackground(ctx,
                selected ? 0xff382e22 : SURFACE_RAISED, selected ? ACCENT : BORDER,
                selected ? 1 : 0));
        view.setPadding(dp(ctx, 14), 0, dp(ctx, 14), 0);
        view.setGravity(android.view.Gravity.CENTER);
        view.setMinHeight(dp(ctx, 34));
    }

    static void reveal(android.view.View view) {
        // Translate the rectangle through *each* ancestor, including nested scrollers.
        view.requestRectangleOnScreen(new android.graphics.Rect(0, 0,
                view.getWidth(), view.getHeight()), true);
    }

    static android.widget.LinearLayout header(Context ctx, android.view.View middle, TextView session) {
        android.widget.LinearLayout bar = new android.widget.LinearLayout(ctx);
        bar.setGravity(android.view.Gravity.CENTER_VERTICAL);
        int edge = dp(ctx, OVERSCAN_X_DP);
        bar.setPadding(edge, dp(ctx, 22), edge, dp(ctx, 6));
        TextView logo = new TextView(ctx);
        style(logo, 20, TEXT, true);
        android.text.SpannableString name = new android.text.SpannableString("▶  SeasonVar");
        name.setSpan(new android.text.style.ForegroundColorSpan(ACCENT), 0, 1, 0);
        logo.setText(name);
        logo.setLetterSpacing(-0.02f);
        logo.setContentDescription("SeasonVar");
        bar.addView(logo);
        bar.addView(middle, new android.widget.LinearLayout.LayoutParams(0, dp(ctx, 36), 1f));
        applyHint(session);
        session.setSingleLine(true);
        session.setMaxWidth(dp(ctx, 130));
        session.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(session);
        return bar;
    }

    static void offerRetry(TextView message, String text, Runnable action) {
        message.setText(text + "     ·     OK   Повторить");
        message.setFocusable(true);
        message.setOnClickListener(v -> action.run());
        message.setOnFocusChangeListener((v, focused) -> option(message, false, focused));
        option(message, false, message.hasFocus());
        message.post(() -> {
            if (message.isShown() && message.isClickable()) message.requestFocus();
        });
    }

    static void resetMessage(TextView message) {
        message.setOnClickListener(null);
        message.setOnFocusChangeListener(null);
        message.setClickable(false);
        message.setFocusable(false);
        message.setBackground(null);
        message.setPadding(0, 0, 0, 0);
        message.setGravity(android.view.Gravity.START);
        applyMeta(message);
    }

    public static int ratingColor(boolean kinopoisk) {
        return kinopoisk ? RATING_KINOPOISK : RATING_IMDB;
    }

    /** Display form of a raw site rating: "8.30" -> "8.3" (§1.3). The raw
     *  value in the data is never changed; unparseable input yields ""
     *  so the caller can simply not draw the chip. */
    public static String formatRating(String raw) {
        if (raw == null) return "";
        try {
            return formatRating(Double.parseDouble(raw.trim().replace(',', '.')));
        } catch (Exception e) {
            return "";
        }
    }

    public static String formatRating(double value) {
        if (value <= 0) return "";
        return String.format(Locale.US, "%.1f", value);
    }

    /** Ready-made rating chip ("KP 8.3" / "IMDb 8.1"). Returns null when
     *  the value is absent/unparseable: no field, no chip (§2.2). */
    public static TextView ratingChip(Context ctx, boolean kinopoisk, String rawValue) {
        String value = formatRating(rawValue);
        if (value.isEmpty()) return null;
        TextView v = new TextView(ctx);
        v.setText((kinopoisk ? "КП " : "IMDb ") + value);
        // One component, one line (0.5.0, Vol's live photo of 0.4.9):
        // without singleLine the second chip in a 104dp tile row was
        // squeezed by its sibling and wrapped into a vertical pill
        // («IM/Db/7.6» in three lines). A chip never wraps; if the
        // pair does not fit, TileView shrinks both chips instead.
        v.setSingleLine(true);
        v.setEllipsize(null);
        applyRating(v, kinopoisk);
        v.setBackground(chipBackground(ctx, false));
        v.setPadding(dp(ctx, 8), dp(ctx, 3), dp(ctx, 8), dp(ctx, 3));
        return v;
    }

    // ------------------------------------------------------------ text styles
    private static Typeface semibold() {
        // Closest system face to the "полужирный" of §1.3 on API 26+.
        Typeface t = Typeface.create("sans-serif-medium", Typeface.NORMAL);
        return t != null ? t : Typeface.DEFAULT_BOLD;
    }

    public static void style(TextView v, int sp, int color, boolean semibold) {
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        v.setTextColor(color);
        v.setTypeface(semibold ? semibold() : Typeface.create("sans-serif", Typeface.NORMAL));
        v.setIncludeFontPadding(false);
    }

    public static void applyScreenTitle(TextView v) { style(v, SP_SCREEN_TITLE, TEXT, true); }

    public static void applyDetailTitle(TextView v) {
        style(v, SP_DETAIL_TITLE, TEXT, true);
        v.setMaxLines(2);
    }

    public static void applyShelfTitle(TextView v) { style(v, SP_SHELF_TITLE, TEXT, true); }

    public static void applyCardTitle(TextView v) {
        style(v, SP_CARD_TITLE, TEXT, false);
        v.setMaxLines(2);
        v.setEllipsize(android.text.TextUtils.TruncateAt.END);
    }

    public static void applyOriginalTitle(TextView v) {
        style(v, SP_ORIGINAL_TITLE, TEXT_SECONDARY, false);
    }

    public static void applyMeta(TextView v) { style(v, SP_META, TEXT_SECONDARY, false); }

    public static void applyBody(TextView v) {
        style(v, SP_BODY, TEXT, false);
        v.setLineSpacing(0, BODY_LINE_SPACING);
    }

    public static void applyHint(TextView v) { style(v, SP_HINT, TEXT_QUIET, false); }

    public static void applyRating(TextView v, boolean kinopoisk) {
        style(v, SP_RATING, ratingColor(kinopoisk), true);
    }

    public static void applyVotes(TextView v) { style(v, SP_VOTES, TEXT_QUIET, false); }

    public static void applyChipText(TextView v, boolean active) {
        style(v, SP_META, active ? ON_ACCENT : TEXT, active);
    }
}
