package org.tvagent.modules.home;

import android.animation.ValueAnimator;
import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.TransitionDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import org.tvagent.R;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Winter themes live inside Home. Only the displayed scene and the next frame
 * of a fade need decoded pixels. A single worker coalesces fast remote input. */
final class WinterGallery {
    static final String MODE="wallpaper", INDEX="winter_photo", INTERVAL="winter_minutes";
    static final int[] MINUTES={0,1,5,15,30,60};
    private final HomeActivity host;
    private final SharedPreferences prefs;
    private final ImageView photo;
    private final Snowfall snow;
    private final Horizon dusk;
    private final TextView label;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private WinterAlbum album;
    private int index, mode, minutes, saved, savedMode, progress;
    private int displayed = -1;
    private volatile int generation;
    private boolean active, focus, loading, preview, closed;
    private BitmapDrawable current;
    private Runnable clearFade;
    private AlertDialog download;
    private final Runnable next = this::advance;
    private void advance() {
        if (!rotating()) return;
        index = wrap(index,1);
        prefs.edit().putInt(INDEX,index).apply();
        render();
        schedule();
    }

    WinterGallery(HomeActivity activity,SharedPreferences prefs,ImageView photo,
                  Horizon dusk,Snowfall snow,FrameLayout root) {
        this.host=activity;
        this.prefs=prefs;
        this.photo=photo;
        this.dusk=dusk;
        this.snow=snow;
        album=WinterAlbum.local(host,prefs);
        index=album==null ? 0 : Math.max(0, Math.min(WinterAlbum.COUNT,prefs.getInt(INDEX,0)));
        mode=prefs.getInt(MODE,Snowfall.LIGHT);
        if (mode<0 || mode>Snowfall.DUSK) mode=Snowfall.LIGHT;
        for (int step:MINUTES) if (prefs.getInt(INTERVAL,0)==step) minutes=step;
        label=new TextView(activity);
        label.setGravity(Gravity.CENTER);
        label.setTextColor(Color.WHITE);
        label.setShadowLayer(5,0,2,Color.BLACK);
        label.setTextSize(17);
        label.setPadding(16,24,16,30);
        label.setBackgroundColor(0xa5071121);
        label.setVisibility(View.GONE);
        root.addView(label,new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM));
        render();
    }

    static int wrap(int value,int step) { return Math.floorMod(value+step,WinterAlbum.COUNT+1); }
    boolean browsing() { return preview; }

    private boolean rotating() {
        return !closed && active && focus && !preview && minutes>0 && album!=null &&
                mode!=Snowfall.DUSK && photo.isShown();
    }

    private void schedule() {
        photo.removeCallbacks(next);
        if (clearFade != null) photo.removeCallbacks(clearFade);
        if (rotating()) photo.postDelayed(next,minutes*60_000L);
    }

    void onFocus(boolean focused) { focus=focused; schedule(); }
    void resume(boolean resumed) {
        active=resumed;
        if (!active && preview) endPreview(false);
        snow.setResumed(resumed);
        schedule();
    }

    private void render() {
        boolean winter=mode!=Snowfall.DUSK;
        dusk.setVisibility(winter ? View.GONE : View.VISIBLE);
        photo.setVisibility(winter ? View.VISIBLE : View.GONE);
        snow.setMode(mode);
        int request=++generation;
        if (!winter || closed || displayed==index) return;
        final int scene=index;
        final WinterAlbum set=album;
        worker.execute(() -> {
            if (request!=generation) return;
            Bitmap loaded=null;
            try {
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                if (scene==0) BitmapFactory.decodeResource(host.getResources(),R.drawable.winter_lake,bounds);
                else BitmapFactory.decodeFile(set.file(scene).getPath(),bounds);
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                int targetW = Math.max(960, host.getResources().getDisplayMetrics().widthPixels);
                int sample = 1;
                while (bounds.outWidth > 0 && bounds.outWidth / (sample * 2) >= targetW) sample *= 2;
                opts.inSampleSize = sample;
                loaded=scene==0 ? BitmapFactory.decodeResource(host.getResources(),R.drawable.winter_lake,opts)
                        : BitmapFactory.decodeFile(set.file(scene).getPath(),opts);
            } catch (RuntimeException | OutOfMemoryError unavailable) { /* retain a usable background */ }
            final Bitmap image=loaded;
            host.runOnUiThread(() -> {
                if (closed || generation!=request) return;
                if (image==null) {
                    if (scene!=0) {
                        album=null;
                        minutes=index=0;
                        preview=false;
                        label.setVisibility(View.GONE);
                        host.setAmbient(false);
                        host.message("Не удалось открыть пейзаж. Загрузите коллекцию повторно.");
                        render();
                    } else { mode=Snowfall.DUSK; render(); }
                    return;
                }
                BitmapDrawable target=new BitmapDrawable(host.getResources(),image);
                if (current!=null && active && ValueAnimator.areAnimatorsEnabled()) {
                    TransitionDrawable fade=new TransitionDrawable(new Drawable[]{current,target});
                    photo.setImageDrawable(fade);
                    fade.startTransition(preview ? 200 : 900);
                    if (clearFade != null) photo.removeCallbacks(clearFade);
                    clearFade = () -> {
                        if (photo.getDrawable()==fade && !closed) photo.setImageDrawable(target);
                    };
                    photo.postDelayed(clearFade,preview ? 230 : 940);
                } else photo.setImageDrawable(target);
                displayed=scene;
                current=target;
                snow.setLake(scene==0);
            });
        });
    }

    void menu() {
        String[] intensity={"Тихий снег","Снегопад","Без движения","Сумерки"};
        String[] actions={
                album==null ? (loading ? "Загрузка  ·  "+progress+" из 20" : "Загрузить 20 зимних сцен  ·  5,2 МБ")
                        : "Выбрать пейзаж  ·  "+(index+1)+" из 21",
                "Автосмена  ·  "+(minutes==0 || mode==Snowfall.DUSK ? "выкл." : minutes+" мин"),
                "Эффект  ·  "+intensity[mode],
                "Во весь экран"
        };
        host.popup=host.dialog().setTitle("Обои").setItems(actions,(box,which) -> {
            if (which==0) {
                if (album==null) download(); else browse();
            } else if (which==1) {
                if (album==null) host.message("Сначала загрузите зимнюю коллекцию");
                else interval();
            } else if (which==2) {
                host.popup=host.dialog().setTitle("Эффект").setSingleChoiceItems(intensity,mode,(d,i) -> {
                    mode=i;
                    if (i==Snowfall.DUSK) minutes=0;
                    save();
                    d.dismiss();
                }).show();
            } else host.setAmbient(true);
        }).setNegativeButton("Назад",null).show();
    }

    private void save() {
        prefs.edit().putInt(INDEX,index).putInt(MODE,mode).putInt(INTERVAL,minutes).apply();
        render();
        schedule();
    }

    private void interval() {
        String[] options={"Выключить","Каждую минуту","Каждые 5 минут","Каждые 15 минут",
                "Каждые 30 минут","Каждый час"};
        int selected=0;
        for (int i=0;i<MINUTES.length;i++) if (MINUTES[i]==minutes) selected=i;
        host.popup=host.dialog().setTitle("Автосмена пейзажей").setSingleChoiceItems(options,selected,(d,i) -> {
            minutes=MINUTES[i];
            if (minutes>0 && mode==Snowfall.DUSK) mode=Snowfall.LIGHT;
            save();
            d.dismiss();
        }).show();
    }

    private void download() {
        if (loading) { host.message("Коллекция загружается"); return; }
        loading=true;
        progress=0;
        download=host.dialog().setTitle("Зимняя коллекция").setMessage("Подключаемся к серверу…")
                .setNegativeButton("В фоне",null).show();
        host.popup=download;
        network.execute(() -> {
            WinterAlbum result=null;
            try {
                result=WinterAlbum.fetch(host.getApplicationContext(),prefs,n -> host.runOnUiThread(() -> {
                    progress=n;
                    if (!closed && download.isShowing()) download.setMessage("Загружено  "+n+" из 20");
                }));
            } catch (Exception unavailable) { /* report locally without exposing the relay token */ }
            final WinterAlbum pack=result;
            host.runOnUiThread(() -> {
                if (closed) return;
                loading=false;
                boolean show=active && download.isShowing();
                download.dismiss();
                if (pack==null) {
                    if (active) host.message("Коллекция недоступна. Повторите загрузку позже.");
                    return;
                }
                album=pack;
                if (show) {
                    host.popup=host.dialog().setTitle("20 новых пейзажей")
                            .setMessage("Можно выбрать один фон или включить смену каждые 5 минут.")
                            .setPositiveButton("Автосмена",(d,i) -> {
                                index=1;
                                minutes=5;
                                if (mode==Snowfall.DUSK) mode=Snowfall.LIGHT;
                                save();
                            })
                            .setNegativeButton("Выбрать фон",(d,i) -> browse()).show();
                } else if (active) host.message("Зимняя коллекция доступна в «Обоях»");
            });
        });
    }

    private void browse() {
        preview=true;
        saved=index;
        savedMode=mode;
        if (mode==Snowfall.DUSK) mode=Snowfall.LIGHT;
        host.setAmbient(true);
        label.setVisibility(View.VISIBLE);
        schedule();
        previewScene(0);
    }

    private void previewScene(int step) {
        index=wrap(index,step);
        String title=index==0 ? "Зимнее озеро" : album.title(index);
        label.setText("‹    "+(index+1)+" / 21    ·    "+title+"    ›\nОК   Закрепить фон          Назад   Отмена");
        if (step!=0) snow.gust(step);
        render();
    }

    void key(KeyEvent event) {
        if (event.getAction()!=KeyEvent.ACTION_DOWN) return;
        int key=event.getKeyCode();
        if (key==KeyEvent.KEYCODE_DPAD_LEFT) previewScene(-1);
        else if (key==KeyEvent.KEYCODE_DPAD_RIGHT) previewScene(1);
        else if (key==KeyEvent.KEYCODE_BACK) endPreview(false);
        else if (HomeActivity.okKey(key) && event.getRepeatCount()==0) endPreview(true);
    }

    void cancelPreview() { if (preview) endPreview(false); }

    private void endPreview(boolean accept) {
        preview=false;
        label.setVisibility(View.GONE);
        if (accept) { minutes=0; save(); }
        else { index=saved; mode=savedMode; render(); schedule(); }
        host.setAmbient(false);
    }

    void destroy() {
        closed=true;
        generation++;
        photo.removeCallbacks(next);
        if (clearFade != null) photo.removeCallbacks(clearFade);
        worker.shutdownNow();
        network.shutdownNow();
        photo.setImageDrawable(null);
        current=null;
    }
}
