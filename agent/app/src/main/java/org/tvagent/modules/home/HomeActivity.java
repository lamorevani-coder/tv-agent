package org.tvagent.modules.home;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.Collator;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** EnterCord Home — the launcher screen of module "home".
 *
 *  A thin renderer, per the thin-client doctrine: everything on this
 *  screen is either (a) DATA pushed by the server as layout JSON
 *  (title, hint, continue-watching items, pinned packages) or (b)
 *  facts of the device itself (clock, installed apps and their
 *  icons). No catalogue and no intelligence live here — the server
 *  composes, this screen displays and executes.
 *
 *  UX (v0.1.6): a TV-first launcher surface — header with a live
 *  clock, a "continue" row of wide cards, a pinned row, and the full
 *  app catalogue as a grid of icon tiles. Every card carries a clear
 *  focus state (accent frame, lift + scale, brightened label): on a
 *  TV the focus IS the cursor, so it must be unmissable. OK opens,
 *  long-press opens the app's system details page. The last focused
 *  package is remembered and restored on resume.
 *
 *  v0.1.7 navigation fix: DPAD left/right died inside the nested
 *  scroll containers (geometric focus search is unreliable there),
 *  so every card gets explicit nextFocus neighbours wired from the
 *  row/column it was built in; the focus lift uses translationZ,
 *  never bringToFront (which reorders a LinearLayout's children). */
public class HomeActivity extends Activity {

    // Palette: deep blue-black surfaces, one electric accent.
    private static final int BG_TOP = Color.rgb(13, 18, 32);
    private static final int BG_BOTTOM = Color.rgb(4, 6, 12);
    private static final int CARD_BG = Color.rgb(22, 29, 48);
    private static final int CARD_STROKE = Color.rgb(43, 54, 84);
    private static final int CARD_BG_FOCUSED = Color.rgb(38, 50, 82);
    private static final int ACCENT = Color.rgb(96, 180, 255);
    private static final int TEXT_MAIN = Color.WHITE;
    private static final int TEXT_MUTED = Color.rgb(158, 170, 196);
    private static final int TEXT_FAINT = Color.rgb(110, 122, 148);

    private static final int GRID_COLUMNS = 6;
    private static final String KEY_LAST_FOCUS = "ui_last_focus_pkg";

    private TextView clockView;
    private TextView dateView;
    private String firstFocusPkg;
    /** Every focusable row in build order, for explicit DPAD wiring. */
    private final List<List<View>> navRows = new ArrayList<>();
    private final Handler tick = new Handler(Looper.getMainLooper());
    private final Runnable tickRun = new Runnable() {
        @Override public void run() { updateClock(); tick.postDelayed(this, 15000); }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        overridePendingTransition(0, 0);
        getWindow().setBackgroundDrawable(bgGradient());
        buildUi();
    }

    @Override protected void onResume() {
        super.onResume();
        updateClock();
        tick.removeCallbacks(tickRun);
        tick.postDelayed(tickRun, 15000);
        restoreFocus();
    }

    @Override protected void onPause() {
        super.onPause();
        tick.removeCallbacks(tickRun);
        rememberFocus();
    }

    // ---------- data ----------

    private JSONObject layout() {
        SharedPreferences p = prefs();
        String s = p.getString("layout_json", null);
        if (s != null) {
            try { return new JSONObject(s); } catch (Exception ignored) { }
        }
        return new JSONObject();
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("module_home", Context.MODE_PRIVATE);
    }

    private void updateClock() {
        if (clockView == null) return;
        clockView.setText(new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date()));
        dateView.setText(new SimpleDateFormat("EEEE, d MMMM", new Locale("ru")).format(new Date()));
    }

    private static final class AppEntry {
        final String pkg; final String label;
        AppEntry(String pkg, String label) { this.pkg = pkg; this.label = label; }
    }

    /** All launchable TV apps except ourselves, sorted by label. */
    private List<AppEntry> launchableApps() {
        PackageManager pm = getPackageManager();
        List<AppEntry> out = new ArrayList<>();
        List<ResolveInfo> all = new ArrayList<>();
        for (String cat : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent q = new Intent(Intent.ACTION_MAIN);
            q.addCategory(cat);
            all.addAll(pm.queryIntentActivities(q, 0));
        }
        for (ResolveInfo ri : all) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg.equals(getPackageName())) continue;
            boolean dup = false;
            for (AppEntry e : out) if (e.pkg.equals(pkg)) { dup = true; break; }
            if (!dup) out.add(new AppEntry(pkg, ri.loadLabel(pm).toString()));
        }
        final Collator col = Collator.getInstance(new Locale("ru"));
        Collections.sort(out, new Comparator<AppEntry>() {
            @Override public int compare(AppEntry a, AppEntry b) {
                return col.compare(a.label, b.label);
            }
        });
        return out;
    }

    private Drawable appIcon(String pkg) {
        try {
            return getPackageManager().getApplicationIcon(pkg);
        } catch (Exception e) {
            GradientDrawable g = new GradientDrawable();
            g.setShape(GradientDrawable.OVAL);
            g.setColor(CARD_STROKE);
            return g;
        }
    }

    private void launch(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) return;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
    }

    private void openAppDetails(String pkg) {
        try {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + pkg));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception ignored) { }
    }

    // ---------- UI ----------

    private void buildUi() {
        JSONObject layout = layout();
        String title = layout.optString("title", "EnterCord Home");
        String hint = layout.optString("hint",
                "Выберите приложение — или попросите агента найти и включить.");

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(bgGradient());
        root.setClipChildren(false);
        root.setPadding(dp(56), dp(34), dp(56), dp(28));

        // Header: clock + date on the left, product title on the right.
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.BOTTOM);
        LinearLayout clockBox = new LinearLayout(this);
        clockBox.setOrientation(LinearLayout.VERTICAL);
        clockView = text("", 52, TEXT_MAIN);
        clockView.setTypeface(Typeface.DEFAULT_BOLD);
        dateView = text("", 19, TEXT_MUTED);
        clockBox.addView(clockView);
        clockBox.addView(dateView);
        header.addView(clockBox, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView titleView = text(title, 26, TEXT_MAIN);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.RIGHT);
        header.addView(titleView);
        root.addView(header);

        TextView hintView = text(hint, 18, TEXT_FAINT);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(6);
        root.addView(hintView, hp);

        // Content scrolls under the fixed header.
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setClipChildren(false);

        JSONArray cont = layout.optJSONArray("continue");
        if (cont != null && cont.length() > 0) {
            content.addView(sectionLabel("ПРОДОЛЖИТЬ"));
            LinearLayout row = rowBox();
            List<View> navRow = new ArrayList<>();
            for (int i = 0; i < cont.length(); i++) {
                JSONObject item = cont.optJSONObject(i);
                if (item == null) continue;
                final String pkg = item.optString("package", "");
                String label = item.optString("title", pkg);
                if (pkg.isEmpty()) continue;
                View card = continueCard(pkg, label);
                row.addView(card);
                navRow.add(card);
                if (firstFocusPkg == null) firstFocusPkg = pkg;
            }
            if (!navRow.isEmpty()) navRows.add(navRow);
            content.addView(scrollRow(row));
        }

        List<AppEntry> apps = launchableApps();

        JSONArray pins = layout.optJSONArray("pins");
        if (pins != null && pins.length() > 0) {
            content.addView(sectionLabel("ИЗБРАННОЕ"));
            LinearLayout row = rowBox();
            List<View> navRow = new ArrayList<>();
            for (int i = 0; i < pins.length(); i++) {
                String pkg = pins.optString(i, "");
                AppEntry e = findApp(apps, pkg);
                if (e == null) continue;
                View tile = appTile(e);
                row.addView(tile);
                navRow.add(tile);
                if (firstFocusPkg == null) firstFocusPkg = e.pkg;
            }
            if (!navRow.isEmpty()) navRows.add(navRow);
            content.addView(scrollRow(row));
        }

        content.addView(sectionLabel("ПРИЛОЖЕНИЯ"));
        for (int start = 0; start < apps.size(); start += GRID_COLUMNS) {
            LinearLayout row = rowBox();
            List<View> navRow = new ArrayList<>();
            int end = Math.min(start + GRID_COLUMNS, apps.size());
            for (int i = start; i < end; i++) {
                View tile = appTile(apps.get(i));
                row.addView(tile);
                navRow.add(tile);
                if (firstFocusPkg == null) firstFocusPkg = apps.get(i).pkg;
            }
            if (!navRow.isEmpty()) navRows.add(navRow);
            content.addView(row);
        }

        TextView footer = text("OK — открыть   ·   долгое нажатие — сведения о приложении", 15, TEXT_FAINT);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        fp.topMargin = dp(22);
        content.addView(footer, fp);

        ScrollView sv = new ScrollView(this);
        sv.setFillViewport(true);
        sv.addView(content);
        LinearLayout.LayoutParams svp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        svp.topMargin = dp(8);
        root.addView(sv, svp);

        setContentView(root);
        wireNavigation();
        updateClock();
    }

    /** Explicit DPAD graph: left/right within a row, up/down to the
     *  same column (clamped) in the neighbouring row. Geometric focus
     *  search inside nested ScrollViews proved unreliable for
     *  left/right on the live TV, so the graph is stated, not hoped
     *  for. Edge cells keep the default search as a fallback. */
    private void wireNavigation() {
        for (int r = 0; r < navRows.size(); r++) {
            List<View> row = navRows.get(r);
            for (int c = 0; c < row.size(); c++) {
                View v = row.get(c);
                if (v.getId() == View.NO_ID) v.setId(View.generateViewId());
                if (c > 0) v.setNextFocusLeftId(row.get(c - 1).getId());
                if (c < row.size() - 1) v.setNextFocusRightId(row.get(c + 1).getId());
                if (r > 0) {
                    List<View> up = navRows.get(r - 1);
                    v.setNextFocusUpId(up.get(Math.min(c, up.size() - 1)).getId());
                }
                if (r < navRows.size() - 1) {
                    List<View> down = navRows.get(r + 1);
                    v.setNextFocusDownId(down.get(Math.min(c, down.size() - 1)).getId());
                }
            }
        }
    }

    private AppEntry findApp(List<AppEntry> apps, String pkg) {
        for (AppEntry e : apps) if (e.pkg.equals(pkg)) return e;
        return null;
    }

    private LinearLayout rowBox() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setClipChildren(false);
        // Vertical breathing room so a scaled focused card is not clipped.
        row.setPadding(0, dp(8), 0, dp(8));
        return row;
    }

    private HorizontalScrollView scrollRow(LinearLayout row) {
        HorizontalScrollView hsv = new HorizontalScrollView(this);
        hsv.setHorizontalScrollBarEnabled(false);
        hsv.setClipChildren(false);
        hsv.addView(row);
        return hsv;
    }

    /** Wide card for the continue row: app icon + title. */
    private View continueCard(final String pkg, String label) {
        LinearLayout card = cardBase(dp(272), dp(86));
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(appIcon(pkg));
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(dp(52), dp(52));
        ip.rightMargin = dp(14);
        card.addView(icon, ip);
        TextView t = text(label, 19, TEXT_MAIN);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        card.addView(t, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        wireCard(card, pkg, t, true);
        return card;
    }

    /** Square icon tile for pins and the app grid. */
    private View appTile(final AppEntry e) {
        LinearLayout card = cardBase(dp(124), dp(124));
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(appIcon(e.pkg));
        card.addView(icon, new LinearLayout.LayoutParams(dp(56), dp(56)));
        TextView t = text(e.label, 14, TEXT_MUTED);
        t.setGravity(Gravity.CENTER);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = dp(8);
        tp.leftMargin = dp(6);
        tp.rightMargin = dp(6);
        card.addView(t, tp);
        wireCard(card, e.pkg, t, false);
        return card;
    }

    private LinearLayout cardBase(int w, int h) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(16), dp(10), dp(16), dp(10));
        card.setBackground(cardDrawable(false));
        card.setFocusable(true);
        card.setFocusableInTouchMode(false);
        card.setClickable(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(w, h);
        lp.rightMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    /** Click / long-press behaviour + the focus highlight that makes
     *  the current card unmissable: accent frame, brighter fill, a
     *  lift (scale) and a brightened label. */
    private void wireCard(final LinearLayout card, final String pkg,
                          final TextView label, final boolean labelAlwaysMain) {
        card.setTag(pkg);
        card.setOnClickListener(v -> launch(pkg));
        card.setOnLongClickListener(v -> { openAppDetails(pkg); return true; });
        card.setOnFocusChangeListener((v, hasFocus) -> {
            card.setBackground(cardDrawable(hasFocus));
            if (!labelAlwaysMain) label.setTextColor(hasFocus ? TEXT_MAIN : TEXT_MUTED);
            card.animate().scaleX(hasFocus ? 1.09f : 1f).scaleY(hasFocus ? 1.09f : 1f)
                    .setDuration(130).start();
            // Lift on the Z axis only. bringToFront() here would move
            // the card to the end of its LinearLayout row — reordering
            // the visual sequence on every focus change.
            card.setTranslationZ(hasFocus ? dp(10) : 0f);
            if (hasFocus) {
                prefs().edit().putString(KEY_LAST_FOCUS, pkg).apply();
            }
        });
    }

    private GradientDrawable cardDrawable(boolean focused) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(16));
        if (focused) {
            g.setColor(CARD_BG_FOCUSED);
            g.setStroke(dp(3), ACCENT);
        } else {
            g.setColor(CARD_BG);
            g.setStroke(dp(1), CARD_STROKE);
        }
        return g;
    }

    private GradientDrawable bgGradient() {
        return new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{BG_TOP, BG_BOTTOM});
    }

    private void restoreFocus() {
        String pkg = prefs().getString(KEY_LAST_FOCUS, null);
        View target = findCard(pkg != null ? pkg : firstFocusPkg);
        if (target != null) target.requestFocus();
    }

    private void rememberFocus() {
        View f = getCurrentFocus();
        if (f != null && f.getTag() instanceof String) {
            prefs().edit().putString(KEY_LAST_FOCUS, (String) f.getTag()).apply();
        }
    }

    private View findCard(String pkg) {
        if (pkg == null) return null;
        View root = findViewById(android.R.id.content);
        return findCardIn(root, pkg);
    }

    private View findCardIn(View v, String pkg) {
        if (v == null) return null;
        if (pkg.equals(v.getTag())) return v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                View r = findCardIn(g.getChildAt(i), pkg);
                if (r != null) return r;
            }
        }
        return null;
    }

    // ---------- small helpers ----------

    private int dp(int v) { return (int) (v * getResources().getDisplayMetrics().density); }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private TextView sectionLabel(String s) {
        TextView t = text(s, 16, ACCENT);
        t.setLetterSpacing(0.18f);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(24);
        lp.bottomMargin = dp(4);
        t.setLayoutParams(lp);
        return t;
    }
}
