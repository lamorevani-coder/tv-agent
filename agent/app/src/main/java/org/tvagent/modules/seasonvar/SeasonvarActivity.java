package org.tvagent.modules.seasonvar;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.PlayerActivity;
import org.tvagent.R;
import org.tvagent.modules.media.MediaModule;

import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** SeasonVar module screen: catalog, search, series card, episode choice.
 *
 *  Renders ONLY relay data (SeasonvarClient); the activity never contacts
 *  seasonvar.ru and knows nothing about accounts or credentials. Episode
 *  buttons show the site's own episode titles verbatim — quality is
 *  labelled per episode there ("1 серия SD/FullHD …"), there is no
 *  separate quality picker because the site itself has none.
 *
 *  Playback uses the file URL from the freshly fetched card (the card is
 *  loaded at screen-open, so its playlist is fresh) and the existing
 *  player (PlayerActivity) — the player is not modified. The relay-side
 *  seasonvar.play command performs the same resolution server-side at
 *  press time for agent-driven playback. */
public final class SeasonvarActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final OkHttpClient http = new OkHttpClient();
    private LinearLayout content;
    private TextView status;
    private SharedPreferences prefs;
    private String session = "guest";
    private boolean inCard = false;
    private boolean inFilters = false;
    private boolean inResults = false;
    // Catalog filter state (mirrors the site's own filter axes).
    private String catOrigin = "all";
    private String catCountry = null;
    private Integer catGenre = null;
    private String catGenreName = null;
    private Integer catYear = null;
    private String catSort = "added";
    private JSONObject filtersCache = null;

    private interface Picker { void pick(int i); }

    private static String originLabel(String key) {
        switch (key) {
            case "russian": return "Российские";
            case "foreign": return "Зарубежные";
            default: return "Все сериалы";
        }
    }

    private static String sortLabel(String key) {
        switch (key) {
            case "popularity": return "По популярности";
            case "kinopoisk": return "По Кинопоиску";
            case "imdb": return "По IMDb";
            case "year": return "По году";
            case "title": return "По названию";
            default: return "По добавлению";
        }
    }

    private int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    private void label(String text, int sp, int color) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setPadding(0, dp(6), 0, dp(6));
        content.addView(v);
    }

    private Button button(String text, Runnable action) {
        Button b = new Button(this);
        b.setBackgroundResource(R.drawable.home_button);
        b.setBackgroundTintList(null);
        b.setTextColor(getColorStateList(R.color.home_button_text));
        b.setTextSize(17);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(dp(20), dp(10), dp(20), dp(10));
        b.setMinHeight(dp(50));
        b.setText(text);
        b.setAllCaps(false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        b.setOnClickListener(v -> action.run());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        content.addView(b, lp);
        return b;
    }

    private void toast(String text) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show();
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = SeasonvarModule.store(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff142e50, 0xff091526, 0xff071322}));
        root.setPadding(dp(36), dp(24), dp(36), dp(24));
        TextView title = new TextView(this);
        title.setText("SeasonVar — сериалы");
        title.setTextSize(26);
        title.setTextColor(0xffffffff);
        root.addView(title);
        status = new TextView(this);
        status.setTextSize(14);
        status.setTextColor(0xffcbd6ee);
        status.setText("Загрузка…");
        root.addView(status);
        ScrollView scroll = new ScrollView(this);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, -1));
        setContentView(root);
        showHome();
        io.execute(() -> {
            String s = "guest";
            try { s = SeasonvarClient.status(this).optString("session", "guest"); }
            catch (Exception ignored) { }
            final String fs = s;
            runOnUiThread(() -> {
                session = fs;
                status.setText("account".equals(fs) || "premium".equals(fs)
                        ? "Сессия: аккаунт" + ("premium".equals(fs) ? " (Premium)" : "")
                        : "Сессия: гость (без входа в аккаунт)");
                showHome();
            });
        });
    }

    @Override public void onBackPressed() {
        if (inCard) { inCard = false; showHome(); }
        else if (inResults) { inResults = false; showCatalogFilters(); }
        else if (inFilters) { inFilters = false; showHome(); }
        else super.onBackPressed();
    }

    private void clear() { content.removeAllViews(); }

    private void showHome() {
        inCard = false;
        inFilters = false;
        inResults = false;
        clear();
        button("Обновления сегодня", this::showUpdates);
        button("Каталог сериалов", this::showCatalogFilters);
        button("Поиск сериала", this::showSearchDialog);
        button("Мои сериалы", this::showMySeries);
        JSONObject resume = SeasonvarModule.resumeState(prefs);
        if (resume != null) {
            button("Продолжить: " + resume.optString("title", "") + " — "
                    + resume.optString("episode_title", ""), () ->
                    openSerial(resume.optString("url", "")));
        }
        if (!"guest".equals(session)) {
            button("Списки аккаунта (Хочу посмотреть / история)", this::showAccountLists);
        }
        if (content.getChildCount() > 0) content.getChildAt(0).requestFocus();
    }

    private void busy(String text) {
        clear();
        label(text, 16, 0xffcbd6ee);
    }

    private void showUpdates() {
        busy("Загружаю обновления…");
        io.execute(() -> {
            try {
                JSONArray items = SeasonvarClient.updates(this).optJSONArray("items");
                runOnUiThread(() -> {
                    clear();
                    label("Обновления сегодня", 20, 0xffffffff);
                    if (items == null || items.length() == 0) {
                        label("Пока пусто.", 15, 0xffcbd6ee);
                        return;
                    }
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        String url = it.optString("url", "");
                        button(it.optString("title", url), () -> openSerial(url));
                    }
                    if (content.getChildCount() > 1) content.getChildAt(1).requestFocus();
                });
            } catch (Exception e) {
                runOnUiThread(() -> { busy("Не удалось загрузить обновления."); toast("SeasonVar недоступен"); });
            }
        });
    }

    private void showSearchDialog() {
        EditText input = new EditText(this);
        input.setHint("Название сериала");
        input.setSingleLine(true);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Поиск сериала")
                .setView(input)
                .setPositiveButton("Найти", (d, w) -> runSearch(input.getText().toString().trim()))
                .setNegativeButton("Отмена", null)
                .create();
        dialog.show();
    }

    private void runSearch(String q) {
        if (q.isEmpty()) { toast("Введите название"); return; }
        busy("Ищу «" + q + "»…");
        io.execute(() -> {
            try {
                JSONArray items = SeasonvarClient.search(this, q).optJSONArray("items");
                runOnUiThread(() -> {
                    clear();
                    label("Результаты: " + q, 20, 0xffffffff);
                    if (items == null || items.length() == 0) {
                        label("Ничего не нашлось.", 15, 0xffcbd6ee);
                        return;
                    }
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        String name = it.optString("title", "");
                        String en = it.optString("title_en", "");
                        if (!en.isEmpty() && !en.equals(name)) name += " / " + en;
                        if (it.has("seasons") && !it.isNull("seasons"))
                            name += "  ·  сезонов: " + it.optInt("seasons");
                        String url = it.optString("url", "");
                        button(name, () -> openSerial(url));
                    }
                    if (content.getChildCount() > 1) content.getChildAt(1).requestFocus();
                });
            } catch (Exception e) {
                runOnUiThread(() -> { busy("Поиск не удался."); toast("SeasonVar недоступен"); });
            }
        });
    }

    // ------------------------------------------------------------ catalog
    private void pickDialog(String title, String[] labels, Picker onPick) {
        new AlertDialog.Builder(this)
                .setTitle(title)
                .setItems(labels, (d, w) -> onPick.pick(w))
                .setNegativeButton("Отмена", null)
                .show();
    }

    /** Genre list fallback: mirrors the site's genre select, used only
     *  when the service's /api/filters cannot be reached. */
    private JSONArray fallbackGenres() {
        Object[][] g = {
                {19, "Discovery&BBC"}, {1, "анимационные"}, {18, "аниме"},
                {5, "боевики"}, {6, "детективы"}, {13, "документальные"},
                {8, "драмы"}, {14, "исторические"}, {17, "комедия"},
                {9, "криминальные"}, {4, "мелодрамы"}, {15, "мистические"},
                {10, "отечественные"}, {11, "приключения"}, {20, "реалити-шоу"},
                {12, "семейные"}, {21, "театр"}, {16, "триллеры"},
                {7, "ужасы"}, {2, "фантастические"}, {3, "фэнтези"}};
        JSONArray out = new JSONArray();
        try {
            for (Object[] row : g)
                out.put(new JSONObject().put("id", row[0]).put("name", row[1]));
        } catch (Exception ignored) { }
        return out;
    }

    private void ensureFilters(Runnable ready) {
        if (filtersCache != null) { ready.run(); return; }
        io.execute(() -> {
            JSONObject f = null;
            try { f = SeasonvarClient.filters(this).optJSONObject("filters"); }
            catch (Exception ignored) { }
            final JSONObject ff = f;
            runOnUiThread(() -> { filtersCache = ff; ready.run(); });
        });
    }

    private void showCatalogFilters() {
        inFilters = true;
        inResults = false;
        inCard = false;
        clear();
        label("Каталог — фильтры", 20, 0xffffffff);
        button("Происхождение: " + originLabel(catOrigin), () ->
                pickDialog("Происхождение",
                        new String[]{"Все сериалы", "Российские", "Зарубежные"},
                        i -> {
                            catOrigin = new String[]{"all", "russian", "foreign"}[i];
                            if ("russian".equals(catOrigin)) catCountry = null;
                            showCatalogFilters();
                        }));
        button("Жанр: " + (catGenreName == null ? "Любой" : catGenreName), () ->
                ensureFilters(() -> {
                    JSONArray genres = filtersCache != null
                            ? filtersCache.optJSONArray("genres") : null;
                    if (genres == null) genres = fallbackGenres();
                    String[] labels = new String[genres.length() + 1];
                    labels[0] = "Любой жанр";
                    for (int i = 0; i < genres.length(); i++)
                        labels[i + 1] = genres.optJSONObject(i) == null ? ""
                                : genres.optJSONObject(i).optString("name", "");
                    final JSONArray fg = genres;
                    pickDialog("Жанр", labels, i -> {
                        if (i == 0) { catGenre = null; catGenreName = null; }
                        else {
                            JSONObject g = fg.optJSONObject(i - 1);
                            catGenre = g == null ? null : g.optInt("id");
                            catGenreName = g == null ? null : g.optString("name", null);
                        }
                        showCatalogFilters();
                    });
                }));
        button("Год: " + (catYear == null ? "Любой" : String.valueOf(catYear)), () -> {
            java.util.List<String> ys = new java.util.ArrayList<>();
            ys.add("Любой год");
            for (int y = 2027; y >= 1949; y--) ys.add(String.valueOf(y));
            pickDialog("Год", ys.toArray(new String[0]), i -> {
                catYear = i == 0 ? null : Integer.valueOf(ys.get(i));
                showCatalogFilters();
            });
        });
        if (!"russian".equals(catOrigin)) {
            button("Страна: " + (catCountry == null ? "Любая" : catCountry), () ->
                    ensureFilters(() -> {
                        JSONArray countries = filtersCache != null
                                ? filtersCache.optJSONArray("countries") : null;
                        if (countries == null) {
                            toast("Справочник стран недоступен");
                            return;
                        }
                        String[] labels = new String[countries.length() + 1];
                        labels[0] = "Любая страна";
                        for (int i = 0; i < countries.length(); i++)
                            labels[i + 1] = countries.optString(i, "");
                        final JSONArray fc = countries;
                        pickDialog("Страна", labels, i -> {
                            catCountry = i == 0 ? null : fc.optString(i - 1, null);
                            showCatalogFilters();
                        });
                    }));
        }
        button("Сортировка: " + sortLabel(catSort), () ->
                pickDialog("Сортировка",
                        new String[]{"По добавлению", "По популярности", "По Кинопоиску",
                                "По IMDb", "По году", "По названию"},
                        i -> {
                            catSort = new String[]{"added", "popularity", "kinopoisk",
                                    "imdb", "year", "title"}[i];
                            showCatalogFilters();
                        }));
        button("Показать", () -> runCatalog(1));
        if (content.getChildCount() > 1) content.getChildAt(1).requestFocus();
    }

    private String catalogSummary() {
        StringBuilder s = new StringBuilder(originLabel(catOrigin));
        if (catGenreName != null) s.append(" · ").append(catGenreName);
        if (catYear != null) s.append(" · ").append(catYear);
        if (catCountry != null) s.append(" · ").append(catCountry);
        s.append(" · ").append(sortLabel(catSort));
        return s.toString();
    }

    private void runCatalog(int page) {
        busy("Загружаю каталог…");
        final String origin = catOrigin, country = catCountry, sort = catSort;
        final Integer genre = catGenre, year = catYear;
        io.execute(() -> {
            try {
                JSONObject cat = SeasonvarClient.catalog(
                        this, origin, country, genre, year, sort, page)
                        .optJSONObject("catalog");
                if (cat == null) throw new Exception("empty");
                runOnUiThread(() -> showCatalogResults(cat));
            } catch (Exception e) {
                runOnUiThread(() -> { busy("Каталог не загрузился."); toast("SeasonVar недоступен"); });
            }
        });
    }

    private void showCatalogResults(JSONObject cat) {
        inResults = true;
        inFilters = false;
        clear();
        int total = cat.optInt("total", 0);
        int page = cat.optInt("page", 1);
        int pages = cat.optInt("pages", 1);
        label("Каталог: " + catalogSummary(), 19, 0xffffffff);
        label("Всего: " + total + " · страница " + page + " из " + pages, 14, 0xffcbd6ee);
        JSONArray items = cat.optJSONArray("items");
        Button firstItem = null;
        if (items == null || items.length() == 0) {
            label("По этим фильтрам ничего нет.", 15, 0xffcbd6ee);
        } else {
            for (int i = 0; i < items.length(); i++) {
                JSONObject it = items.optJSONObject(i);
                if (it == null) continue;
                String url = it.optString("url", "");
                Button b = button(it.optString("title", url), () -> openSerial(url));
                if (firstItem == null) firstItem = b;
            }
        }
        if (page > 1) button("← Предыдущая страница", () -> runCatalog(page - 1));
        if (page < pages) button("Следующая страница →", () -> runCatalog(page + 1));
        button("Изменить фильтры", this::showCatalogFilters);
        if (firstItem != null) firstItem.requestFocus();
        else if (content.getChildCount() > 0) content.getChildAt(0).requestFocus();
    }

    private JSONArray mySeries() {
        try { return new JSONArray(prefs.getString("my_series", "[]")); }
        catch (Exception e) { return new JSONArray(); }
    }

    private void showMySeries() {
        clear();
        label("Мои сериалы", 20, 0xffffffff);
        JSONArray mine = mySeries();
        if (mine.length() == 0) {
            label("Пока пусто. Откройте карточку сериала и нажмите «В мои сериалы».", 15, 0xffcbd6ee);
            return;
        }
        for (int i = 0; i < mine.length(); i++) {
            JSONObject it = mine.optJSONObject(i);
            if (it == null) continue;
            String url = it.optString("url", "");
            button(it.optString("title", url), () -> openSerial(url));
        }
        if (content.getChildCount() > 1) content.getChildAt(1).requestFocus();
    }

    private void showAccountLists() {
        busy("Загружаю списки аккаунта…");
        io.execute(() -> {
            try {
                JSONObject resume = SeasonvarClient.resume(this).optJSONObject("resume");
                JSONArray items = resume == null ? null : resume.optJSONArray("items");
                runOnUiThread(() -> {
                    clear();
                    label("Списки аккаунта", 20, 0xffffffff);
                    if (items == null || items.length() == 0) {
                        label("Списки пусты или сайт не отдал их сервису.", 15, 0xffcbd6ee);
                        return;
                    }
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject it = items.optJSONObject(i);
                        if (it == null) continue;
                        String url = it.optString("url", "");
                        button(it.optString("title", url), () -> openSerial(url));
                    }
                    if (content.getChildCount() > 1) content.getChildAt(1).requestFocus();
                });
            } catch (Exception e) {
                runOnUiThread(() -> { busy("Списки недоступны (нужна сессия аккаунта на сервере)."); });
            }
        });
    }

    private void openSerial(String url) {
        if (url == null || url.isEmpty()) { toast("Нет ссылки на сериал"); return; }
        busy("Загружаю карточку…");
        io.execute(() -> {
            try {
                JSONObject serial = SeasonvarClient.serial(this, url).optJSONObject("serial");
                if (serial == null) throw new Exception("empty");
                runOnUiThread(() -> showCard(url, serial));
            } catch (Exception e) {
                runOnUiThread(() -> { busy("Карточка не загрузилась."); toast("SeasonVar недоступен"); });
            }
        });
    }

    private void showCard(String url, JSONObject serial) {
        inCard = true;
        clear();
        String title = serial.optString("title", url);
        label(title, 21, 0xffffffff);
        String poster = serial.optString("poster", "");
        if (!poster.isEmpty()) {
            ImageView img = new ImageView(this);
            img.setAdjustViewBounds(true);
            content.addView(img, new LinearLayout.LayoutParams(dp(150), dp(210)));
            io.execute(() -> {
                try {
                    Request req = new Request.Builder().url(poster).build();
                    try (Response resp = http.newCall(req).execute()) {
                        InputStream in = resp.body() == null ? null : resp.body().byteStream();
                        Bitmap bmp = in == null ? null : BitmapFactory.decodeStream(in);
                        if (bmp != null) runOnUiThread(() -> img.setImageBitmap(bmp));
                    }
                } catch (Exception ignored) { }
            });
        }
        boolean mine = false;
        JSONArray arr = mySeries();
        for (int i = 0; i < arr.length(); i++)
            if (url.equals(arr.optJSONObject(i) == null ? "" : arr.optJSONObject(i).optString("url"))) mine = true;
        final boolean isMine = mine;
        button(isMine ? "Убрать из моих сериалов" : "В мои сериалы", () -> {
            JSONArray next = new JSONArray();
            try {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject it = arr.optJSONObject(i);
                    if (it != null && !url.equals(it.optString("url"))) next.put(it);
                }
                if (!isMine) next.put(new JSONObject().put("url", url).put("title", title));
            } catch (Exception ignored) { }
            prefs.edit().putString("my_series", next.toString()).apply();
            showCard(url, serial);
        });
        JSONArray translations = serial.optJSONArray("translations");
        if (translations == null || translations.length() == 0) {
            label("Серии не нашлись.", 15, 0xffcbd6ee);
            return;
        }
        for (int t = 0; t < translations.length(); t++) {
            JSONObject tr = translations.optJSONObject(t);
            if (tr == null) continue;
            String trLabel = tr.optString("label", "");
            if (trLabel.isEmpty()) trLabel = "Озвучка " + (t + 1);
            label(trLabel, 18, 0xff97e8ff);
            JSONArray episodes = tr.optJSONArray("episodes");
            if (episodes == null) continue;
            for (int e = 0; e < episodes.length(); e++) {
                JSONObject ep = episodes.optJSONObject(e);
                if (ep == null) continue;
                // Episode title verbatim: it carries the site's own
                // per-episode quality label ("1 серия SD/FullHD …").
                String epTitle = ep.optString("title", "Серия " + (e + 1));
                final int idx = e;
                button(epTitle, () -> playEpisode(url, title, tr, idx, ep));
            }
        }
    }

    private void playEpisode(String url, String serialTitle, JSONObject tr, int idx, JSONObject ep) {
        String file = ep.optString("file", "");
        if (file.isEmpty()) { toast("Ссылка на серию не разрешилась"); return; }
        if (!MediaModule.canPlay(this)) {
            toast("Включите модуль «Плеер» в списке модулей");
            return;
        }
        SeasonvarModule.saveResume(prefs, url, serialTitle,
                ep.optString("title", ""), idx + 1, tr.optString("key", "0"));
        startActivity(new Intent(this, PlayerActivity.class)
                .putExtra("url", file).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }
}
