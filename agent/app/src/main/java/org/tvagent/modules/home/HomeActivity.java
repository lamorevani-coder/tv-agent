package org.tvagent.modules.home;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import org.tvagent.R;
import org.tvagent.A11yRepair;
import org.tvagent.modules.ModuleActivity;
import org.tvagent.modules.ModuleCatalog;
import org.tvagent.modules.seasonvar.SeasonvarActivity;
import org.tvagent.modules.seasonvar.SeasonvarModule;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextClock;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.lang.ref.WeakReference;
import org.tvagent.modules.home.HomeLayout.Entry;
import org.tvagent.modules.home.HomeLayout.Shelf;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Two visible shelves. Server data specifies shortcuts, the owner controls favorites. */
public class HomeActivity extends Activity implements SharedPreferences.OnSharedPreferenceChangeListener {
    private static final String PINS = HomeOrder.PINS, FOCUS = "ui_last_focus_pkg", SECTION = "ui_section";
    private static final int WHITE = Color.WHITE, SOFT = 0xffcbd6ee, SKY = 0xff97e8ff;
    private static final int LEFT = 48, SPAN = 864, GAP = 16;
    private static final int MATCH = -1;
    private static WeakReference<HomeActivity> foreground = new WeakReference<>(null);
    private SharedPreferences prefs;
    private HomeApps source;
    private HomeLayout layout;
    private Map<String,Entry> apps = new LinkedHashMap<>();
    private List<Shelf> rows = new ArrayList<>();
    private HomeGrid grid = new HomeGrid();
    private final List<TextView> tools = new ArrayList<>();
    private final List<View> cells = new ArrayList<>();
    private WinterGallery gallery;
    private FrameLayout root, stage, shelves;
    private Snowfall snow;
    private ImageView landscape;
    private Horizon dusk;
    private boolean ambient;
    private int wakeKey = KeyEvent.KEYCODE_UNKNOWN;
    private TextView brand, title, subtitle, guide;
    private String filter = "", wanted, section, beforeSearch, beforeSection;
    private static final int APPS = 2;
    private boolean drawer;
    private String homePkg, homeSection, lastApp = "";
    private HomeOrder moving;
    private int heldKey;
    private String heldPackage;
    private final Runnable hold = () -> {
        String id = heldPackage;
        heldPackage = null;
        if (id != null && this.active && !this.onTools && id.equals(wanted)) menu(id);
    };
    private int scan, tool;
    private volatile int rendering;
    private boolean active, onTools, loaded, updating;
    private float sx, sy, unit;
    AlertDialog popup;
    private final A11yRepair repair = new A11yRepair(this, () ->
            !ambient && moving == null && heldKey == KeyEvent.KEYCODE_UNKNOWN
                    && (popup == null || !popup.isShowing()));

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences(HomeModule.PREFS, MODE_PRIVATE);
        if (!enabled()) { exitToSystem(); return; }
        source = new HomeApps(this);
        wanted = prefs.getString(FOCUS, "");
        section = prefs.getString(SECTION, "");
        getWindow().setBackgroundDrawableResource(android.R.color.black);
        root = frame();
        root.setBackgroundColor(0xff08152b);
        dusk = new Horizon(this);
        landscape = new ImageView(this);
        landscape.setScaleType(ImageView.ScaleType.CENTER_CROP);
        landscape.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        snow = new Snowfall(this);
        stage = frame();
        root.addView(dusk,MATCH,MATCH);
        root.addView(landscape,MATCH,MATCH);
        root.addView(snow,MATCH,MATCH);
        root.addView(stage,MATCH,MATCH);
        gallery = new WinterGallery(this,prefs,landscape,dusk,snow,root);
        // Lay out a usable first frame immediately. Adjust for actual insets on resize.
        android.util.DisplayMetrics metrics = getResources().getDisplayMetrics();
        resize(metrics.widthPixels, metrics.heightPixels);
        setContentView(root);
        stage.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
            if (r-l != Math.round(sx*960) || b-t != Math.round(sy*540))
                stage.post(() -> {
                    if (!isDestroyed()) resize(stage.getWidth(), stage.getHeight());
                });
        });
    }

    private void resize(int w, int h) {
        if (w <= 0 || h <= 0 || (w == Math.round(sx*960) && h == Math.round(sy*540))) return;
        sx = w / 960f;
        sy = h / 540f;
        unit = Math.min(sx, sy);
        build();
    }

    private boolean enabled() { return prefs.getBoolean(HomeModule.KEY_ENABLED, false); }

    @Override protected void onResume() {
        super.onResume();
        if (source == null) return;
        if (!enabled()) { exitToSystem(); return; }
        active = true;
        gallery.resume(true);
        repair.resume();
        foreground = new WeakReference<>(this);
        prefs.registerOnSharedPreferenceChangeListener(this);
        if (sx > 0 && loaded) refresh();
        scanApps();
    }

    private void scanApps() {
        int request = ++scan;
        source.worker.execute(() -> {
            try {
                Map<String,Entry> list = source.query();
                runOnUiThread(() -> {
                    if (request != scan || !active) return;
                    apps = list;
                    loaded = true;
                    if (sx > 0 && loaded) refresh();
                });
            } catch (RuntimeException error) {
                runOnUiThread(() -> {
                    if (active && scan == request) {
                        loaded = true;
                        if (sx > 0) refresh();
                        message("Не удалось загрузить список приложений");
                    }
                });
            }
        });
    }

    @Override protected void onPause() {
        active = false;
        repair.pause();
        cancelHold();
        moving = null;
        if (gallery != null) gallery.resume(false);
        if (ambient) setAmbient(false);
        wakeKey = KeyEvent.KEYCODE_UNKNOWN;
        if (foreground.get() == this) foreground.clear();
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        if (wanted != null && filter.isEmpty() && !drawer && loaded)
            prefs.edit().putString(FOCUS, wanted).putString(SECTION, section).apply();
        super.onPause();
    }

    @Override protected void onDestroy() {
        if (gallery != null) gallery.destroy();
        if (popup != null) popup.dismiss();
        rendering++;
        if (source != null) source.worker.shutdownNow();
        super.onDestroy();
    }

    @Override public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (!active) return;
        if (!enabled()) { exitToSystem(); return; }
        if (HomeModule.KEY_LAYOUT.equals(key) && sx > 0) { moving = null; refresh(); }
    }

    private int px(float n) { return Math.round(n * unit); }

    private FrameLayout frame() {
        FrameLayout f = new FrameLayout(this);
        f.setClipChildren(false);
        f.setClipToPadding(false);
        return f;
    }

    private void put(FrameLayout f, View v, int x, int y, int w, int h) {
        int left = Math.round(sx*x), top = Math.round(sy*y);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.round(sx*(x+w))-left, Math.round(sy*(y+h))-top, Gravity.TOP|Gravity.LEFT);
        lp.leftMargin = left;
        lp.topMargin = top;
        f.addView(v, lp);
    }

    private TextView text(String s, int size, int color, boolean medium) {
        TextView t = new TextView(this);
        style(t, size, color, medium);
        t.setText(s);
        return t;
    }

    private void style(TextView t, int size, int color, boolean medium) {
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px(size));
        t.setTextColor(color);
        t.setTypeface(Typeface.create(medium ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        t.setSingleLine();
        t.setIncludeFontPadding(false);
        t.setEllipsize(TextUtils.TruncateAt.END);
    }

    private GradientDrawable surface(int from, int to, int radius, boolean selected) {
        GradientDrawable shape = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{from,to});
        shape.setCornerRadius(px(radius));
        shape.setStroke(Math.max(1,px(selected ? 2.6f : .65f)), selected ? WHITE : 0x28ffffff);
        return shape;
    }

    private void build() {
        updating = true;
        stage.removeAllViews();
        tools.clear();
        // Darken only behind controls. The snow and artwork remain independent.
        View veil = new View(this);
        veil.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0x74020d20,0x16081021,0x32031329,0x6a061228,0x9804091c}));
        stage.addView(veil,MATCH,MATCH);
        View shade = new View(this);
        shade.setBackground(new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{0x8c030b1d,0x4106172f,0x0004142d}));
        put(stage,shade,0,0,590,540);
        // Three strokes of the EnterCord monogram.
        for (int i=0; i<3; i++) {
            View bar = new View(this);
            bar.setBackground(surface(SKY, 0xff729aff, 3, false));
            put(stage,bar,LEFT,30+8*i,i == 1 ? 15 : 22,5);
        }
        brand = text("",19,WHITE,true);
        put(stage,brand,81,20,196,40);
        addTool("Поиск", 278, 78, this::search);
        addTool("Настройки", 364, 111, () -> open(new Intent(Settings.ACTION_SETTINGS)));
        addTool("Приложения", 483, 127, this::toggleDrawer);
        addTool("Система", 618, 95, this::systemMenu);
        addTool("Обои", 721, 72, this::wallpapers);
        TextClock clock = new TextClock(this);
        style(clock,23,WHITE,true);
        clock.setShadowLayer(px(4),0,px(1),0xff000513);
        clock.setFormat12Hour("h:mm a");
        clock.setFormat24Hour("HH:mm");
        clock.setGravity(Gravity.CENTER_VERTICAL | Gravity.RIGHT);
        put(stage,clock,798,20,114,40);
        TextView date = text("",15,SKY,true);
        java.text.SimpleDateFormat format = new java.text.SimpleDateFormat("EEEE, d MMMM", new Locale("ru"));
        Runnable updateDate = () -> {
            format.setTimeZone(java.util.TimeZone.getDefault());
            date.setText(format.format(new java.util.Date()));
        };
        updateDate.run();
        clock.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) { }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { }
            @Override public void afterTextChanged(android.text.Editable s) { updateDate.run(); }
        });
        put(stage,date,LEFT,83,400,24);
        title = text("",44,WHITE,true);
        title.setAutoSizeTextTypeUniformWithConfiguration(Math.max(1,px(24)),Math.max(2,px(44)),Math.max(1,px(1)),
                TypedValue.COMPLEX_UNIT_PX);
        put(stage,title,LEFT,108,486,58);
        subtitle = text("",16,SOFT,false);
        subtitle.setShadowLayer(px(2),0,px(1),0xff000413);
        put(stage,subtitle,LEFT,168,470,27);
        shelves = frame();
        stage.addView(shelves,MATCH,MATCH);
        guide = text("",14,SOFT,false);
        put(stage,guide,LEFT,488,SPAN,32);
        refresh();
    }

    private void addTool(String name, int x, int w, Runnable action) {
        TextView v = text(name,15,WHITE,true);
        v.setGravity(Gravity.CENTER);
        v.setFocusable(true);
        v.setFocusableInTouchMode(true);
        v.setBackground(surface(0x59202b45,0x68141e38,20,false));
        int index = tools.size();
        v.setOnClickListener(t -> action.run());
        v.setOnFocusChangeListener((t, focus) -> {
            int color = focus ? WHITE : 0x60141e38;
            v.setBackground(surface(color,color,20,focus));
            v.setTextColor(focus ? 0xff101832 : WHITE);
            if (focus && loaded && !updating) { tool = index; onTools = true; updateHero(); }
        });
        tools.add(v);
        put(stage,v,x,22,w,36);
    }

    private void toggleDrawer() {
        if (!filter.isEmpty()) clearSearch();
        if (drawer) {
            lastApp = wanted;
            wanted = homePkg;
            section = homeSection;
        } else {
            homePkg = wanted;
            homeSection = section;
            wanted = lastApp;
            section = "apps";
        }
        drawer = !drawer;
        tool = APPS;
        onTools = false;
        refresh();
    }

    private String order(String id) {
        return moving != null && moving.section.equals(id)
                ? new JSONArray(moving.draft).toString() : prefs.getString(HomeOrder.key(id),null);
    }

    private void refresh() {
        layout = new HomeLayout(prefs.getString(HomeModule.KEY_LAYOUT,"{}"), order("pins"),order("continue"));
        brand.setText(layout.title);
        tools.get(0).setText(filter.isEmpty() ? "Поиск" : "Сброс");
        tools.get(APPS).setText(drawer ? "На главную" : "Приложения");
        Map<String,Entry> ordered = new LinkedHashMap<>();
        for (String id : HomeOrder.sorted(apps.keySet(),order("apps"))) ordered.put(id,apps.get(id));
        rows = layout.shelves(ordered, filter, ModuleCatalog.homeLabels(this),
                ModuleCatalog.selectedShelves(this),drawer);
        for (Shelf shelf : rows) if (shelf.id.startsWith("shelf.")) {
            Map<String,Entry> members = new LinkedHashMap<>();
            for (Entry e : shelf.items) members.put(e.pkg,e);
            shelf.items.clear();
            for (String id : HomeOrder.sorted(members.keySet(),order(shelf.id))) shelf.items.add(members.get(id));
        }
        // Module cards (agent 0.4.1): an enabled native module adds its
        // own card to the home grid — SeasonVar first. The card is a
        // pseudo-entry, not an installed app; launch()/tile() special-
        // case its id. Owner choice only: no card while disabled.
        if (filter.isEmpty() && !drawer && SeasonvarModule.isEnabled(this)) {
            Entry sv = new Entry("module:seasonvar", "SeasonVar — сериалы");
            if (!rows.isEmpty() && "pins".equals(rows.get(0).id)) {
                rows.get(0).items.add(0, sv);
            } else {
                Shelf modules = new Shelf("modules", "Модули", HomeGrid.COLS);
                modules.items.add(sv);
                rows.add(0, modules);
            }
        }
        if (loaded && rows.isEmpty() && !onTools) tool = filter.isEmpty() ? APPS : 0;
        grid = new HomeGrid();
        int row = 0, col = 0;
        for (int i=0; i<rows.size(); i++) {
            Shelf shelf = rows.get(i);
            grid.add(shelf.items.size(), shelf.slots);
            if (shelf.id.equals(section)) {
                for (int j=0; j<shelf.items.size(); j++) if (shelf.items.get(j).pkg.equals(wanted)) {
                    row = i;
                    col = j;
                }
            }
        }
        if (!rows.isEmpty()) grid.select(row,col);
        drawShelves();
    }

    private void drawShelves() {
        updating = true;
        int generation = ++rendering;
        cells.clear();
        shelves.removeAllViews();
        if (rows.isEmpty()) {
            if (loaded) {
                onTools = true;
            }
            put(shelves,text(!loaded ? "Загрузка приложений…" :
                    (!filter.isEmpty() ? "Ничего не найдено. Назад — сбросить поиск" :
                     drawer ? "Нет доступных приложений" : "Откройте «Приложения» и удерживайте OK, чтобы добавить карточку"),
                    18,SOFT,false),LEFT,245,SPAN,42);
        }
        for (int r=grid.first; r<Math.min(rows.size(),grid.first+HomeGrid.VISIBLE_ROWS); r++) {
            Shelf shelf = rows.get(r);
            int y = 206 + (r-grid.first)*141;
            boolean catalog = "apps".equals(shelf.id);
            int base = 0;
            if (catalog) {
                for (int i=r-1; i>=0 && rows.get(i).id.equals(shelf.id); i--) base += rows.get(i).items.size();
            }
            boolean first = r==grid.first || !rows.get(r-1).id.equals(shelf.id);
            if (first) {
                String heading = filter.isEmpty() ? shelf.title : "Поиск  ·  " + filter;
                put(shelves,text(heading,18,WHITE,true),LEFT,y,670,30);
                int total = shelf.items.size();
                if (catalog) {
                    total = base;
                    for (int i=r; i<rows.size(); i++) total += rows.get(i).items.size();
                }
                int last = base + grid.end(r);
                if (catalog && r==grid.first && r+1<rows.size()) last += rows.get(r+1).items.size();
                TextView count = text(last == total && base + grid.start(r)==0 ? ""+total :
                        (base + grid.start(r)+1)+"–"+last+"  /  "+total,14,SOFT,true);
                count.setGravity(Gravity.CENTER);
                count.setBackground(surface(0xa907182e,0xbe0a152a,11,false));
                int badgeWidth = Math.max(34, 20 + (int)Math.ceil(count.getPaint().measureText(
                        count.getText().toString()) / sx));
                put(shelves,count,LEFT+SPAN-badgeWidth,y+3,badgeWidth,24);
            }
            for (int j=grid.start(r); j<grid.end(r); j++) {
                int slot = j-grid.start(r);
                int x = HomeGrid.edge(SPAN+GAP,slot,shelf.slots);
                int width = HomeGrid.edge(SPAN+GAP,slot+1,shelf.slots)-GAP-x;
                int top = first ? y+40 : y+26;
                tile(r,j,LEFT+x,top,width,generation);
            }
        }
        updating = false;
        focus();
        updateHero();
    }

    private void focus() {
        if (onTools || rows.isEmpty()) {
            if (loaded || onTools) tools.get(tool).requestFocus();
            return;
        }
        for (View v:cells) if (v.getTag().equals(grid.row+":"+grid.col)) {
            v.requestFocus();
            onTools = false;
            return;
        }
    }

    private void updateHero() {
        if (title == null || layout == null) return;
        if (onTools || rows.isEmpty()) {
            title.setText(tools.get(tool).getText());
            subtitle.setText(tool==0 ? (filter.isEmpty() ? "Найти приложение на телевизоре" : "Закрыть поиск")
                    : tool==1 ? "Открыть настройки телевизора"
                    : tool==APPS ? (drawer ? "Вернуться к избранному" : "Все приложения телевизора")
                    : tool==3 ? "Управление главным экраном и модулями" : "Пейзажи, снег и автоматическая смена");
            guide.setText("OK   Выбрать          ↓   К карточкам          ↑   Пейзаж на весь экран");
            return;
        }
        Shelf line = rows.get(grid.row);
        Entry e = line.items.get(grid.col);
        Entry appEntry = apps.get(e.pkg);
        String name = appEntry == null ? e.name : appEntry.name;
        if (moving != null) {
            title.setText(e.name);
            subtitle.setText("Перемещение   ·   "+(moving.position()+1)+" из "+moving.draft.size());
            guide.setText("Стрелки   Переместить          OK   Сохранить          Назад   Отменить");
        } else {
            wanted = e.pkg;
            section = line.id;
            title.setText(e.name);
            subtitle.setText(!name.equals(e.name) ? "Открыть в приложении «"+name+"»" :
                    !layout.hint.isEmpty() ? layout.hint :
                    layout.pins.contains(e.pkg) ? "В избранном" :
                    layout.shortcuts.containsKey(e.pkg) ? "В быстром доступе" : "Удерживайте OK, чтобы открыть меню");
            guide.setText("OK   Открыть        Удерживать OK   Меню        Назад   "+
                    (!filter.isEmpty() ? "Сбросить поиск" : drawer ? "На главную" : grid.row > 0 || grid.col > 0 ? "К началу" : "К панели")+
                    "        0   Пейзаж");
        }
    }

    private void tile(int r, int col, int x, int y, int width, int generation) {
        Entry e = rows.get(r).items.get(col);
        FrameLayout card = frame();
        card.setTag(r+":"+col);
        card.setFocusable(true);
        card.setFocusableInTouchMode(true);
        card.setContentDescription(e.name + (layout.pins.contains(e.pkg) ? ", в избранном" : ""));
        card.setOnClickListener(v -> {
            if (moving != null) finishMove(true); else launch(e.pkg);
        });
        card.setOnLongClickListener(v -> {
            if (moving == null && !"module:seasonvar".equals(e.pkg)) {
                grid.select(r,col);
                onTools = false;
                updateHero();
                menu(e.pkg);
            }
            return true;
        });
        TextView caption = text(e.name,15,WHITE,true);
        caption.setGravity(Gravity.CENTER);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        ImageView icon = new ImageView(this);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        put(card,icon,(width-48)/2,11,48,48);
        put(card,caption,7,63,width-14,24);
        if ("pins".equals(rows.get(r).id) && col < 9) {
            TextView key = text(String.valueOf(col+1),12,0xfff1f5ff,true);
            key.setGravity(Gravity.CENTER);
            key.setBackground(surface(0x60405672,0x6b09182b,10,false));
            key.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            card.setContentDescription(e.name + ", избранное, кнопка " + (col+1));
            put(card,key,9,8,20,20);
        }
        if (layout.pins.contains(e.pkg) && !"pins".equals(rows.get(r).id)) {
            TextView star = text("★",14,0xffffdf93,true);
            star.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            put(card,star,width-24,4,22,22);
        }
        card.setOnFocusChangeListener((v, focused) -> {
            paintCard(card, source.cache.get(e.pkg));
            card.animate().cancel();
            float scale = focused ? 1.055f : 1;
            card.animate().scaleX(scale).scaleY(scale).translationY(focused ? -px(2) : 0)
                    .setDuration(focused ? 145 : 95).setInterpolator(new DecelerateInterpolator()).start();
            card.setTranslationZ(focused ? px(7) : 0);
            if (focused && !updating && generation == rendering) {
                if (r != grid.row || col != grid.col) grid.select(r,col);
                onTools = false;
                updateHero();
            }
        });
        cells.add(card);
        put(shelves, card, x, y, width, 92);
        HomeApps.Art art = source.cache.get(e.pkg);
        paintCard(card,art);
        icon.setImageResource(android.R.drawable.sym_def_app_icon);
        if ("module:seasonvar".equals(e.pkg)) {
            icon.setImageResource(R.drawable.seasonvar_icon);
        } else if (art != null) {
            if (art.icon != null) icon.setImageBitmap(art.icon);
        } else {
            source.worker.execute(() -> {
                if (generation != rendering) return;
                HomeApps.Art loadedArt = source.load(e.pkg);
                runOnUiThread(() -> {
                    if (generation != rendering || isDestroyed()) return;
                    if (loadedArt.icon != null) icon.setImageBitmap(loadedArt.icon);
                    paintCard(card,loadedArt);
                });
            });
        }
    }

    private void paintCard(FrameLayout card, HomeApps.Art art) {
        boolean focus = card.isFocused();
        int rgb = art == null ? 0xff374867 : art.tint;
        float gain = focus ? 1f : .69f;
        int from = Color.rgb((int)(Color.red(rgb)*gain), (int)(Color.green(rgb)*gain),
                (int)(Color.blue(rgb)*gain));
        // Preserve the artwork through the top of each tile. A denser bottom
        // protects white text even above the bright tree reflection.
        int glass = (from & 0x00ffffff) | (focus ? 0xa9000000 : 0x72000000);
        GradientDrawable panel = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{glass, focus ? 0x82203d59 : 0x590e1c33, focus ? 0xdb10243c : 0xcc07142b});
        panel.setCornerRadius(px(15));
        panel.setStroke(Math.max(1,px(focus ? 2.4f : .8f)),focus ? (moving == null ? 0xffffefc7 : 0xff72f1ed) : 0x5ca6c8ed);
        card.setBackground(panel);
    }

    static boolean visible() {
        HomeActivity a = foreground.get();
        return a != null && a.active && a.enabled() && !a.isFinishing();
    }

    // A resumed activity can still be covered by the system dream.
    static boolean focused() {
        HomeActivity a = foreground.get();
        return a != null && visible() && a.hasWindowFocus();
    }

    /** AgentService already routes module calls on the main looper. No synthetic
     * key injection into other apps. Both input paths use the same local cursor. */
    static JSONObject move(String direction) throws Exception {
        HomeActivity a = foreground.get();
        if (a == null || !visible() || a.ambient || !a.loaded || !a.hasWindowFocus()
                || (a.popup != null && a.popup.isShowing()))
            throw new Exception("module_error: home_not_focused");
        int key;
        switch (direction) {
            case "left":  key = KeyEvent.KEYCODE_DPAD_LEFT;  break;
            case "right": key = KeyEvent.KEYCODE_DPAD_RIGHT; break;
            case "up":    key = KeyEvent.KEYCODE_DPAD_UP;    break;
            case "down":  key = KeyEvent.KEYCODE_DPAD_DOWN;  break;
            default: throw new Exception("module_error: invalid_direction");
        }
        View old = a.stage.findFocus();
        a.navigate(key);
        return new JSONObject().put("moved", old != a.stage.findFocus())
                .put("row", a.onTools ? -1 : a.grid.row)
                .put("column", a.onTools ? a.tool : a.grid.col);
    }

    private void cancelHold() {
        if (stage != null) stage.removeCallbacks(hold);
        heldKey = 0;
        heldPackage = null;
    }

    static boolean okKey(int key) {
        return key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER ||
                key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_BUTTON_A;
    }

    @Override public boolean dispatchKeyEvent(KeyEvent e) {
        int key = e.getKeyCode();
        if (stage == null || tools.isEmpty()) return super.dispatchKeyEvent(e);
        if (wakeKey != KeyEvent.KEYCODE_UNKNOWN && key == wakeKey) {
            if (e.getAction() == KeyEvent.ACTION_UP) wakeKey = KeyEvent.KEYCODE_UNKNOWN;
            if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() > 0) return true;
            wakeKey = KeyEvent.KEYCODE_UNKNOWN;
        }
        if (ambient && (KeyEvent.isGamepadButton(key) || key == KeyEvent.KEYCODE_BACK ||
                key == KeyEvent.KEYCODE_MENU || okKey(key) ||
                (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_CENTER) ||
                (key >= KeyEvent.KEYCODE_0 && key <= KeyEvent.KEYCODE_9))) {
            if (gallery.browsing()) {
                gallery.key(e);
                if (!gallery.browsing()) wakeKey = key;
                return true;
            }
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                wakeKey = key;
                setAmbient(false);
            }
            return true;
        }
        if (moving != null) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
                if (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_RIGHT) navigate(key);
                else if (e.getRepeatCount() == 0) {
                    if (okKey(key)) { finishMove(true); wakeKey = key; }
                    else if (key == KeyEvent.KEYCODE_BACK) { finishMove(false); wakeKey = key; }
                }
            }
            if (okKey(key) || key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_MENU ||
                    (key >= KeyEvent.KEYCODE_DPAD_UP && key <= KeyEvent.KEYCODE_DPAD_RIGHT) ||
                    (key >= KeyEvent.KEYCODE_0 && key <= KeyEvent.KEYCODE_9)) return true;
            return super.dispatchKeyEvent(e);
        }
        // Some TV remotes never send FLAG_LONG_PRESS. Arm once and launch only on release.
        if (okKey(key) && (key == heldKey || (loaded && !onTools && !rows.isEmpty()))) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount()==0) {
                cancelHold();
                heldKey = key;
                heldPackage = rows.get(grid.row).items.get(grid.col).pkg;
                stage.postDelayed(hold, 520);
            } else if (e.getAction() == KeyEvent.ACTION_UP && key == heldKey) {
                String id = heldPackage;
                cancelHold();
                if (id != null && id.equals(wanted) && !e.isCanceled() && active) launch(id);
            }
            return true;
        }
        if (e.getAction()==KeyEvent.ACTION_DOWN && heldKey!=0) cancelHold();
        if (key >= KeyEvent.KEYCODE_0 && key <= KeyEvent.KEYCODE_9) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) {
                int number = key-KeyEvent.KEYCODE_0;
                if (number == 0) setAmbient(true);
                else if (drawer && filter.isEmpty()) {
                    int slot = 0;
                    for (String id : layout.pins) if (apps.containsKey(id) && ++slot == number) {
                        launch(id);
                        return true;
                    }
                    message("Эта кнопка не назначена");
                } else if (loaded && filter.isEmpty() && !rows.isEmpty() && "pins".equals(rows.get(0).id)
                        && number <= rows.get(0).items.size()) {
                    onTools = false;
                    grid.select(0,number-1);
                    drawShelves();
                    launch(rows.get(0).items.get(number-1).pkg);
                } else if (filter.isEmpty()) message("Добавьте приложение в избранное, удерживая OK");
                else message("Сначала закройте поиск");
            }
            return true;
        }
        if (key == KeyEvent.KEYCODE_MENU && loaded && !onTools && !rows.isEmpty()) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0)
                menu(rows.get(grid.row).items.get(grid.col).pkg);
            return true;
        }
        if (key < KeyEvent.KEYCODE_DPAD_UP || key > KeyEvent.KEYCODE_DPAD_RIGHT)
            return super.dispatchKeyEvent(e);
        if (e.getAction() == KeyEvent.ACTION_DOWN &&
                !(onTools && key == KeyEvent.KEYCODE_DPAD_UP && e.getRepeatCount() > 0)) navigate(key);
        return true;
    }

    private void navigate(int key) {
        if (key == KeyEvent.KEYCODE_DPAD_LEFT || key == KeyEvent.KEYCODE_DPAD_RIGHT)
            snow.gust(key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : 1);
        if (moving != null) {
            int dx = key == KeyEvent.KEYCODE_DPAD_LEFT ? -1 : key == KeyEvent.KEYCODE_DPAD_RIGHT ? 1 : 0;
            int dy = key == KeyEvent.KEYCODE_DPAD_UP ? -1 : key == KeyEvent.KEYCODE_DPAD_DOWN ? 1 : 0;
            if (moving.shift(dx,dy)) refresh();
            return;
        }
        if (onTools || rows.isEmpty()) {
            if (key == KeyEvent.KEYCODE_DPAD_UP) { setAmbient(true); return; }
            if (key == KeyEvent.KEYCODE_DPAD_DOWN && !rows.isEmpty()) onTools = false;
            if (key == KeyEvent.KEYCODE_DPAD_LEFT) tool = Math.max(0, tool-1);
            if (key == KeyEvent.KEYCODE_DPAD_RIGHT) tool = Math.min(tools.size()-1,tool+1);
            focus();
            return;
        }
        int first = grid.first, row = grid.row, offset = grid.start(row);
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP:
                if (!grid.vertical(-1)) { onTools = true; tool = drawer && filter.isEmpty() ? APPS : 0; }
                break;
            case KeyEvent.KEYCODE_DPAD_DOWN: grid.vertical(1); break;
            case KeyEvent.KEYCODE_DPAD_LEFT: grid.horizontal(-1); break;
            case KeyEvent.KEYCODE_DPAD_RIGHT: grid.horizontal(1); break;
            default: break;
        }
        if (first != grid.first || offset != grid.start(row)) drawShelves();
        else focus();
    }

    @Override public void onBackPressed() {
        if (ambient) { setAmbient(false); return; }
        if (stage == null || tools.isEmpty()) { super.onBackPressed(); return; }
        if (moving != null) { finishMove(false); return; }
        if (!filter.isEmpty()) { clearSearch(); return; }
        if (drawer) { toggleDrawer(); return; }
        if (onTools && !rows.isEmpty()) { onTools = false; focus(); return; }
        if (rows.isEmpty() || (grid.row==0 && grid.col==0)) {
            tool = rows.isEmpty() ? APPS : 0;
            onTools = true;
            focus();
        } else {
            grid.select(0,0);
            drawShelves();
        }
    }

    private void clearSearch() {
        wanted = beforeSearch;
        section = beforeSection;
        filter = "";
        onTools = false;
        refresh();
    }

    private void search() {
        if (!filter.isEmpty()) { clearSearch(); return; }
        EditText input = new EditText(this);
        input.setSingleLine();
        input.setHint("Название приложения");
        input.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(64)});
        input.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        popup = dialog().setTitle("Поиск приложений").setView(input)
                .setPositiveButton("Найти",(d,which) -> {
                    String q = input.getText().toString().trim();
                    if (q.isEmpty()) return;
                    beforeSearch = wanted;
                    beforeSection = section;
                    wanted = section = "";
                    filter = q;
                    onTools = false;
                    refresh();
                }).setNegativeButton("Отмена",null).create();
        input.setOnEditorActionListener((v,action,event) -> {
            if (action != android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) return false;
            popup.getButton(AlertDialog.BUTTON_POSITIVE).performClick();
            return true;
        });
        popup.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        popup.show();
        input.requestFocus();
    }

    AlertDialog.Builder dialog() {
        return new AlertDialog.Builder(this,android.R.style.Theme_Material_Dialog_Alert);
    }

    private void menu(String id) {
        Entry item = apps.get(id);
        if (item == null || rows.isEmpty() || moving != null) return;
        String from = rows.get(grid.row).id;
        boolean pinned = layout.pins.contains(id), quick = layout.shortcuts.containsKey(id);
        List<String> options = new ArrayList<>();
        options.add(pinned ? "Убрать из избранного" :
                from.equals("continue") ? "Переместить в избранное" : "В избранное");
        options.add(quick ? "Убрать из быстрого доступа" :
                from.equals("pins") ? "Переместить в быстрый доступ" : "В быстрый доступ");
        options.add("Переместить");
        if (pinned) options.add("Поставить первым");
        options.add("О приложении");
        popup = dialog().setTitle(item.name).setItems(options.toArray(new String[0]),(dialog,index) -> {
            if (!active || !apps.containsKey(id)) return;
            if (index == options.size()-1) {
                open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.fromParts("package",id,null)));
            } else if (index == 2) {
                beginMove(id,from);
            } else {
                changeMembership(id,from,index == 1,index == 3);
            }
        }).create();
        popup.setOnKeyListener((box,key,event) -> okKey(key) && event.getRepeatCount()>0);
        popup.show();
    }

    private List<String> members(boolean quick) {
        List<String> list = new ArrayList<>(quick ? layout.shortcuts.keySet() : layout.pins);
        list.retainAll(apps.keySet());
        return list;
    }

    private void changeMembership(String id, String from, boolean quick, boolean first) {
        List<String> next = members(quick);
        boolean removing = next.remove(id) && !first;
        if (!removing) {
            if (next.size() >= HomeLayout.LIMIT) { message("В этом ряду уже 32 приложения"); return; }
            next.add(first ? 0 : next.size(),id);
        }
        String target = quick ? "continue" : "pins";
        String other = quick ? "pins" : "continue";
        SharedPreferences.Editor change = prefs.edit().putString(HomeOrder.key(target),new JSONArray(next).toString());
        if (!removing && !first && from.equals(other)) {
            List<String> old = members(!quick);
            old.remove(id);
            change.putString(HomeOrder.key(other), new JSONArray(old).toString());
            section = target;
        } else if (removing && from.equals(target)) {
            wanted = next.isEmpty() ? "" : next.get(Math.min(grid.col,next.size()-1));
        }
        change.apply();
        refresh();
        message(first ? "Теперь в начале" : quick ?
                (removing ? "Убрано из быстрого доступа" : "Добавлено в быстрый доступ") :
                (removing ? "Убрано из избранного" : "Добавлено в избранное"));
    }

    private void beginMove(String id, String from) {
        if (!filter.isEmpty()) {
            clearSearch();
            if (!drawer) toggleDrawer();
            wanted = id;
            section = "apps";
            onTools = false;
            refresh();
        }
        List<String> order = new ArrayList<>();
        for (Shelf shelf : rows) if (shelf.id.equals(from))
            for (Entry entry : shelf.items) order.add(entry.pkg);
        if (!order.contains(id) || order.size()<2) { message("В ряду только одно приложение"); return; }
        section = from;
        wanted = id;
        moving = new HomeOrder(from,id,order);
        onTools = false;
        refresh();
    }

    private void finishMove(boolean save) {
        if (moving == null) return;
        if (save) moving.commit(prefs);
        section = moving.section;
        wanted = moving.pkg;
        moving = null;
        refresh();
        if (save) message("Порядок сохранён");
    }

    @Override public void onWindowFocusChanged(boolean value) {
        super.onWindowFocusChanged(value);
        if (gallery!=null) gallery.onFocus(value);
        repair.focus(value);
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode,resultCode,data);
        repair.result(requestCode);
    }

    void setAmbient(boolean value) {
        ambient = value;
        stage.animate().cancel();
        stage.setImportantForAccessibility(value ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        if (android.animation.ValueAnimator.areAnimatorsEnabled() && active) {
            stage.animate().alpha(value ? 0 : 1).setDuration(value ? 320 : 165).start();
        } else stage.setAlpha(value ? 0 : 1);
        if (!value && active) focus();
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (gallery.browsing()) gallery.cancelPreview();
        if (ambient) setAmbient(false);
        if (moving != null) finishMove(false);
        if (!filter.isEmpty()) clearSearch();
        if (drawer) toggleDrawer();
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (ambient) {
            if (e.getActionMasked() == android.view.MotionEvent.ACTION_UP) {
                if (gallery.browsing()) gallery.cancelPreview(); else setAmbient(false);
            }
            return true;
        }
        return super.dispatchTouchEvent(e);
    }

    private void wallpapers() { gallery.menu(); }

    private void systemMenu() {
        popup = dialog().setTitle("EnterCord Home").setItems(new String[]{
                "Выбор главного экрана","Вернуть исходный порядок приложений","Выключить EnterCord Home",
                getString(R.string.a11y_settings),getString(R.string.modules_title)},
                (d,index) -> {
                    if (index==0) open(new Intent(Settings.ACTION_HOME_SETTINGS));
                    if (index==3) repair.openSettings();
                    if (index==4) startActivity(new Intent(this, ModuleActivity.class));
                    if (index==1) {
                        popup = dialog().setTitle("Сбросить порядок приложений?")
                                .setMessage("Вернутся исходные избранное, быстрый доступ и порядок приложений.")
                                .setNegativeButton("Отмена",null).setPositiveButton("Сбросить",(box,which) -> {
                                    SharedPreferences.Editor edit = prefs.edit().remove(PINS)
                                            .remove(HomeOrder.QUICK).remove(HomeOrder.APPS);
                                    for (String key : prefs.getAll().keySet())
                                        if (key.startsWith("order.shelf.")) edit.remove(key);
                                    edit.apply();
                                    refresh();
                                }).show();
                    }
                    if (index==2) popup = dialog().setTitle("Выключить EnterCord Home?")
                            .setMessage("Откроется системный экран. Агент и его память сохранятся.")
                            .setNegativeButton("Отмена",null)
                            .setPositiveButton("Выключить",(box,which) ->
                                    prefs.edit().putBoolean(HomeModule.KEY_ENABLED,false).apply()).show();
                }).show();
    }

    private void exitToSystem() {
        if (isFinishing()) return;
        try {
            Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            for (ComponentName target : new SystemHomes(this).components) {
                try {
                    startActivity(new Intent(i).setComponent(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    finish();
                    return;
                } catch (RuntimeException ignored) { }
            }
        } catch (RuntimeException ignored) { }
        open(new Intent(Settings.ACTION_HOME_SETTINGS));
        finish();
    }

    private void launch(String id) {
        if ("module:seasonvar".equals(id)) {
            open(new Intent(this, SeasonvarActivity.class));
            return;
        }
        try {
            PackageManager pm = getPackageManager();
            Intent i = pm.getLeanbackLaunchIntentForPackage(id);
            if (i == null) i = pm.getLaunchIntentForPackage(id);
            if (i != null) { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return; }
        } catch (RuntimeException unavailable) { /* refresh below */ }
        message("Приложение недоступно");
        source.cache.remove(id);
        scanApps();
    }

    private void open(Intent intent) {
        try { startActivity(intent); }
        catch (RuntimeException unavailable) { message("Раздел недоступен на этом телевизоре"); }
    }

    void message(String text) { Toast.makeText(this,text,Toast.LENGTH_SHORT).show(); }
}
