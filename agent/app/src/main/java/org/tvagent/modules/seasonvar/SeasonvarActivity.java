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
        else super.onBackPressed();
    }

    private void clear() { content.removeAllViews(); }

    private void showHome() {
        inCard = false;
        clear();
        button("Обновления сегодня", this::showUpdates);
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
