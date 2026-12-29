package org.tvagent.modules.home;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.util.LruCache;

import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** No package queries or icon decoding in the focus path. */
final class HomeApps {
    static final class Art {
        final Bitmap icon;
        final int tint;
        Art(Bitmap icon, int tint) { this.icon = icon; this.tint = tint; }
    }

    private final Context app;
    private final PackageManager pm;
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    // At most 48 * 128 * 128 * 4 bytes in the cache. Never retain app drawables.
    final LruCache<String,Art> cache = new LruCache<>(48);

    HomeApps(Context context) {
        app = context.getApplicationContext();
        pm = app.getPackageManager();
    }

    Map<String,HomeLayout.Entry> query() {
        Map<String,HomeLayout.Entry> byId = new LinkedHashMap<>();
        for (String cat : new String[]{Intent.CATEGORY_LEANBACK_LAUNCHER, Intent.CATEGORY_LAUNCHER}) {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(cat);
            for (ResolveInfo ri : pm.queryIntentActivities(intent, 0)) {
                if (ri.activityInfo == null || !ri.activityInfo.exported) continue;
                String id = ri.activityInfo.packageName;
                if (id == null || byId.containsKey(id) || id.equals(app.getPackageName())) continue;
                try {
                    byId.put(id, new HomeLayout.Entry(id, String.valueOf(ri.loadLabel(pm))));
                } catch (RuntimeException removed) { /* package was updated during scan */ }
            }
        }
        List<HomeLayout.Entry> items = new ArrayList<>(byId.values());
        Collator order = Collator.getInstance(new Locale("ru"));
        items.sort((a,b) -> {
            int diff = order.compare(a.name, b.name);
            return diff != 0 ? diff : a.pkg.compareTo(b.pkg);
        });
        byId.clear();
        for (HomeLayout.Entry item : items) byId.put(item.pkg, item);
        return byId;
    }

    Art load(String id) {
        Art hit = cache.get(id);
        if (hit != null) return hit;
        Art result;
        try {
            Drawable d = null;
            try { d = pm.getApplicationBanner(id); } catch (Exception ignored) { }
            if (d == null) d = pm.getApplicationIcon(id);
            d = d.mutate();
            Bitmap b = Bitmap.createBitmap(128,128, Bitmap.Config.ARGB_8888);
            int w = Math.max(1, d.getIntrinsicWidth()), h = Math.max(1, d.getIntrinsicHeight());
            float scale = 64f / Math.max(w, h);
            int x = Math.round(w * scale), y = Math.round(h * scale);
            d.setBounds(64-x,64-y,64+x,64+y);
            d.draw(new Canvas(b));
            result = new Art(b, tint(b));
        } catch (Exception unavailable) {
            result = new Art(null, 0xff344868);
        }
        cache.put(id, result);
        return result;
    }

    // Alpha- and chroma-weighted histogram. A white logo or transparent margin
    // must not wash out the brand hue. Keep the surface dark for white captions.
    private static int tint(Bitmap b) {
        float[] hsv = new float[3], bins = new float[24];
        int best = 0;
        for (int y=4; y<128; y+=8) for (int x=4; x<128; x+=8) {
            int color = b.getPixel(x,y);
            Color.colorToHSV(color, hsv);
            int bin = Math.round(hsv[0] / 15) % bins.length;
            bins[bin] += Color.alpha(color) / 255f * hsv[1] * hsv[2];
            if (bins[bin] > bins[best]) best = bin;
        }
        return bins[best] < 4 ? 0xff3d506d :
                Color.HSVToColor(new float[]{best * 15f, .66f, .55f});
    }
}
