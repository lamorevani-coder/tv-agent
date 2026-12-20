package org.tvagent.modules;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;
import org.tvagent.R;
import org.tvagent.AgentService;
import org.tvagent.modules.ModuleCatalog.Entry;

import java.util.LinkedHashMap;
import java.util.Map;

/** Private, remote-first module chooser. No separate app, tasks or permissions. */
public final class ModuleActivity extends Activity {
    private final Map<String, TvModule> nativeModules = new LinkedHashMap<>();
    private Map<String, Entry> available;
    private LinearLayout list, detail;
    private Button current;
    private String selected = "home";
    private String hash;
    private final Runnable check = new Runnable() {
        public void run() {
            if (!ModuleCatalog.hash(ModuleActivity.this).equals(hash)
                    && list.hasFocus()) render();
            list.postDelayed(this, 1500);
        }
    };

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }
    private void label(LinearLayout parent, String text, int sp, int color, int margin) {
        TextView v = new TextView(this);
        v.setTextSize(sp);
        v.setTextColor(color);
        v.setText(text);
        v.setPadding(0, 0, 0, dp(margin));
        parent.addView(v);
    }

    private Button button(LinearLayout parent, String value) {
        Button b = new Button(this);
        b.setBackgroundResource(R.drawable.home_button);
        b.setBackgroundTintList(null);
        b.setTextColor(getColorStateList(R.color.home_button_text));
        b.setTextSize(17);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(dp(20), dp(10), dp(20), dp(10));
        b.setMinHeight(dp(50));
        b.setText(value);
        b.setAllCaps(false);
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        parent.addView(b, lp);
        return b;
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        for (TvModule m : ModuleRegistry.local(this)) nativeModules.put(m.id(), m);
        LinearLayout pane = column();
        pane.setBackground(new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{0xff142e50, 0xff091526, 0xff071322}));
        pane.setPadding(dp(42), dp(25), dp(42), dp(18));
        label(pane, "TV Agent     /     Модули", 26, Color.WHITE, 20);
        LinearLayout body = new LinearLayout(this);
        pane.addView(body, new LinearLayout.LayoutParams(-1, 0, 1));
        list = column();
        detail = column();
        detail.setPadding(dp(36), 0, dp(12), 0);
        for (LinearLayout col : new LinearLayout[]{list, detail}) {
            ScrollView scroll = new ScrollView(this);
            scroll.setFocusable(false);
            scroll.addView(col);
            body.addView(scroll, new LinearLayout.LayoutParams(0, -1, col == list ? 4 : 5));
        }
        label(pane, "↑ ↓   Выбор        ОК   Действия        Назад   Вернуться", 15, 0xffb1d1ef, 0);
        setContentView(pane);
    }

    @Override protected void onResume() {
        super.onResume();
        render();
        AgentService.refreshModules();
        list.postDelayed(check, 1500);
    }
    @Override protected void onPause() {
        list.removeCallbacks(check);
        super.onPause();
    }

    private void render() {
        hash = ModuleCatalog.hash(this);
        available = ModuleCatalog.offers(this);
        Map<String, Entry> items = new LinkedHashMap<>();
        for (String id : nativeModules.keySet()) items.put(id, ModuleCatalog.installed(this, id));
        items.putAll(ModuleCatalog.installedShelves(this));
        for (String id : available.keySet()) if (!items.containsKey(id)) items.put(id, null);
        String target = items.containsKey(selected) ? selected : "home";
        list.removeAllViews();
        for (String id : items.keySet()) {
            TvModule engine = nativeModules.get(id);
            Entry local = items.get(id), offer = available.get(id);
            Entry card = local != null ? local : offer;
            boolean enabled = engine == null ? ModuleCatalog.selected(this, id) : engine.enabled();
            boolean fresh = offer != null && (local == null || offer.revision > local.revision);
            boolean waiting = engine == null && enabled && !nativeModules.get("home").enabled();
            String name = card != null ? card.name : ("home".equals(id) ? "EnterCord Home" : "Плеер");
            String status = engine == null && local == null ? "Доступен"
                    : waiting ? "Ждёт включения Home" : enabled ? "Включён" : "Выключен";
            if (fresh && local != null) status += "   ·   Есть обновление";
            Button b = button(list, name + "\n" + status);
            b.setTag(id);
            b.setOnFocusChangeListener((v, focus) -> {
                if (!focus) return;
                current = b;
                selected = id;
                detail.removeAllViews();
                label(detail, name, 25, Color.WHITE, 8);
                String sub = engine == null ? "Ряд EnterCord Home" : "Встроенный модуль";
                if (local != null) sub += "   ·   Редакция " + local.revision;
                label(detail, sub, 15, 0xff80d2ff, 12);
                String fallback = "home".equals(id) ? "Домашний экран и управление кнопкой Home."
                        : "Воспроизведение видео в TV Agent.";
                label(detail, card == null ? fallback : card.description, 17, 0xffdcefff, 14);
                if (waiting || (engine == null && !nativeModules.get("home").enabled()))
                    label(detail, "Этот ряд появится, когда вы включите EnterCord Home.", 15, 0xffffdc92, 12);
                if (engine != null || local != null) {
                    action(enabled ? "Выключить" : "Включить", () -> {
                        if (engine == null) ModuleCatalog.selectShelf(this, id, !enabled);
                        else engine.handle(id + (enabled ? ".disable" : ".enable"), new JSONObject());
                    });
                }
                if (fresh) {
                    String op = local != null ? "Обновить" : engine == null ? "Добавить" : "Применить настройки";
                    action(op + "  ·  " + offer.revision, () -> ModuleCatalog.install(this, offer));
                }
                if (local != null) {
                    Button remove = button(detail, engine == null ? "Удалить модуль" : "Вернуть базовые настройки");
                    remove.setOnClickListener(t -> new AlertDialog.Builder(this)
                            .setTitle(remove.getText() + "?").setMessage(name)
                            .setNegativeButton("Отмена", null)
                            .setPositiveButton("Подтвердить", (d, w) -> {
                                ModuleCatalog.remove(this, id);
                                render();
                            }).show());
                }
            });
            b.setOnClickListener(v -> {
                if (!b.isFocused()) b.requestFocus();
                for (int i = 0; i < detail.getChildCount(); i++)
                    if (detail.getChildAt(i) instanceof Button && detail.getChildAt(i).requestFocus()) break;
            });
        }
        current = list.findViewWithTag(target);
        current.requestFocus();
    }

    private interface Change { void apply() throws Exception; }
    private void action(String name, Change change) {
        button(detail, name).setOnClickListener(v -> {
            try { change.apply(); }
            catch (Exception e) {
                Toast.makeText(this, "Не удалось применить изменение. Проверьте каталог.", Toast.LENGTH_SHORT).show();
            }
            render();
        });
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int key = e.getKeyCode();
        if (e.getAction() == KeyEvent.ACTION_DOWN
                && (key == KeyEvent.KEYCODE_DPAD_DOWN || key == KeyEvent.KEYCODE_DPAD_UP)) {
            LinearLayout col = detail.hasFocus() ? detail : list;
            int step = key == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : -1;
            for (int i = col.indexOfChild(col.findFocus()) + step;
                    i >= 0 && i < col.getChildCount(); i += step) {
                if (col.getChildAt(i) instanceof Button && col.getChildAt(i).requestFocus()) break;
            }
            return true;
        }
        if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
            if (detail.hasFocus() && (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_BACK))
                return current.requestFocus();
            if (list.hasFocus() && key == KeyEvent.KEYCODE_DPAD_RIGHT) return current.performClick();
        }
        return super.dispatchKeyEvent(e);
    }
}
