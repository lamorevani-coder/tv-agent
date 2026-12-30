package org.tvagent.modules.seasonvar;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Poster loading with a two-layer cache (DESIGN-NEW.md §3.0).
 *
 *  Posters come straight from the site CDN (the relay never proxies
 *  images): memory LRU of the visible window plus a disk cache in the
 *  module's own cache directory, keyed by a hash of the source URL,
 *  capped and evicted oldest-first. Bitmaps are
 *  decoded downsampled to the target tile size; full-size originals are
 *  never held in memory. A 404 (the catalog builds poster URLs without
 *  checking they exist) is remembered for the session, so scrolling a
 *  grid does not hammer the CDN, and the tile simply stays a plain
 *  surface-colored tile — no substitute artwork, ever.
 *
 *  There is no request cancellation: every load tags the ImageView with
 *  its URL, and a finished load is applied only if the view still waits
 *  for exactly that URL. Recycled tiles are therefore safe by tag check.
 *
 *  Plain HttpURLConnection on purpose: posters need nothing beyond the
 *  Android SDK, so the module gains no dependency for images. */
public final class PosterLoader {

    /** Poster URL the site itself uses for a serial page (§2.1). */
    public static String posterUrlForPageId(int pageId) {
        return pageId > 0 ? "https://cdn.svstat.net/oblojka/" + pageId + ".jpg" : null;
    }

    public interface Callback {
        /** Called on the main thread; bitmap is null when there is no poster. */
        void onPoster(Bitmap bitmap);
    }

    private static final int MAX_MEMORY_BITMAPS = 60;          // ~visible window (§3.0)
    private static final long MAX_DISK_BYTES = 50L * 1024 * 1024;
    private static final String DISK_DIR = "seasonvar_posters";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final int READ_TIMEOUT_MS = 15_000;

    private static PosterLoader shared;

    /** One loader per process: the caches are the point, they must be shared. */
    public static synchronized PosterLoader get(Context ctx) {
        if (shared == null) shared = new PosterLoader(ctx);
        return shared;
    }

    private final Context app;
    private final File diskDir;
    private final ExecutorService io = Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());

    // Access-ordered map = LRU; guarded by itself. Key includes the target
    // size because entries are stored already downsampled.
    private final Map<String, Bitmap> memory = new LinkedHashMap<String, Bitmap>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Bitmap> eldest) {
            return size() > MAX_MEMORY_BITMAPS;
        }
    };

    // URLs the CDN has no poster for (404/410) or that did not decode,
    // mapped to the moment the entry expires. Never persisted (a poster
    // may appear), and no longer session-permanent (0.5.0, Qwen audit
    // #7): before this, one undecodable response blacklisted the URL
    // until the process died — a poster fixed on the CDN side, or a
    // decode that failed for a transient reason, never came back.
    private static final long NEGATIVE_TTL_MS = 15 * 60 * 1000L;
    private final Map<String, Long> negative = new LinkedHashMap<>();

    private boolean isNegative(String url) {
        synchronized (negative) {
            Long until = negative.get(url);
            if (until == null) return false;
            if (System.currentTimeMillis() < until) return true;
            negative.remove(url);
            return false;
        }
    }

    private void markNegative(String url) {
        synchronized (negative) {
            negative.put(url, System.currentTimeMillis() + NEGATIVE_TTL_MS);
        }
    }

    // In-flight loads by memory key (0.5.0, Qwen audit #4): the same
    // poster at the same size is fetched and decoded once; extra
    // callers join the pending callback list instead of starting
    // parallel downloads of identical bytes.
    private final Map<String, List<Callback>> inFlight = new LinkedHashMap<>();

    public PosterLoader(Context ctx) {
        app = ctx.getApplicationContext();
        diskDir = new File(app.getCacheDir(), DISK_DIR);
        //noinspection ResultOfMethodCallIgnored
        diskDir.mkdirs();
        // One-time cleanup of the pre-0.4.4 cache files, which were
        // keyed by page_id alone (p<id>.jpg): bytes fetched for one
        // URL were served for every URL of that id, with no TTL --
        // a single crossed fetch poisoned a serial's poster on every
        // screen until the cache filled up. URL-keyed files (u<sha1>)
        // make that class of error impossible; the old files are
        // simply deleted, posters re-fetch on demand.
        File[] legacy = diskDir.listFiles(
                (d, name) -> name.matches("p\\d+\\.jpg"));
        if (legacy != null) for (File f : legacy) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    // ------------------------------------------------------------- loading
    /** Load into a tile of the default shelf size. */
    public void load(ImageView view, String url) {
        load(view, url, 0, Theme.dp(app, Theme.POSTER_SHELF_W_DP),
                Theme.dp(app, Theme.POSTER_SHELF_H_DP));
    }

    public void load(ImageView view, String url, int pageId) {
        load(view, url, pageId, Theme.dp(app, Theme.POSTER_SHELF_W_DP),
                Theme.dp(app, Theme.POSTER_SHELF_H_DP));
    }

    /** Main entry point. targetW/targetH are pixels (use Theme.dp).
     *  A null/empty url falls back to the page_id poster URL; with
     *  neither, the view is left as a plain surface tile. */
    public void load(ImageView view, String url, int pageId, int targetW, int targetH) {
        if (view == null) return;
        final String effective = (url != null && !url.isEmpty()) ? url : posterUrlForPageId(pageId);
        view.setTag(effective);
        if (effective == null || isNegative(effective)) {
            showPlaceholder(view);
            return;
        }
        Bitmap hit = memoryGet(memoryKey(effective, targetW, targetH));
        if (hit != null) {
            view.setImageBitmap(hit);
            return;
        }
        showPlaceholder(view); // dark tile, no per-tile spinner (§3.0)
        loadAsync(effective, pageId, targetW, targetH, bitmap -> {
            // Apply only if this view still waits for this very URL.
            if (effective.equals(view.getTag()) && bitmap != null) view.setImageBitmap(bitmap);
        });
    }

    /** Detach a view from any pending load and blank it (tile recycling). */
    public void clear(ImageView view) {
        if (view == null) return;
        view.setTag(null);
        showPlaceholder(view);
    }

    /** Bitmap without a view (e.g. the details background atmosphere). */
    public void loadBitmap(String url, int pageId, int targetW, int targetH, Callback cb) {
        final String effective = (url != null && !url.isEmpty()) ? url : posterUrlForPageId(pageId);
        if (effective == null || isNegative(effective)) {
            if (cb != null) main.post(() -> cb.onPoster(null));
            return;
        }
        Bitmap hit = memoryGet(memoryKey(effective, targetW, targetH));
        if (hit != null) {
            if (cb != null) main.post(() -> cb.onPoster(hit));
            return;
        }
        loadAsync(effective, pageId, targetW, targetH, cb);
    }

    private void loadAsync(String url, int pageId, int targetW, int targetH, Callback cb) {
        final String key = memoryKey(url, targetW, targetH);
        synchronized (inFlight) {
            List<Callback> pending = inFlight.get(key);
            if (pending != null) {
                // Same poster, same size, already loading: join it.
                if (cb != null) pending.add(cb);
                return;
            }
            List<Callback> first = new ArrayList<>();
            if (cb != null) first.add(cb);
            inFlight.put(key, first);
        }
        io.execute(() -> {
            Bitmap bitmap = null;
            try {
                byte[] bytes = readDisk(pageId, url);
                if (bytes == null) {
                    try {
                        bytes = fetch(url);
                        if (bytes != null) writeDisk(pageId, url, bytes);
                    } catch (NotFound nf) {
                        // Canonical fallback (0.4.8): a feed URL the CDN
                        // answers 404 must not condemn the tile when the
                        // site's own canonical poster for the page id
                        // exists (live case: the top feed's
                        // oblojka/small/51841.jpg is 404 while
                        // oblojka/51841.jpg serves the JPEG; in 0.4.7
                        // the tile stayed a placeholder). One attempt,
                        // under the canonical URL's own cache key; a
                        // second 404 propagates and the ORIGINAL url is
                        // what the negative cache remembers.
                        String canonical = posterUrlForPageId(pageId);
                        if (canonical == null || canonical.equals(url)
                                || isNegative(canonical)) throw nf;
                        bytes = fetch(canonical);
                        if (bytes != null) writeDisk(pageId, canonical, bytes);
                    }
                }
                if (bytes != null) bitmap = decodeSampled(bytes, targetW, targetH);
                if (bytes != null && bitmap == null) markNegative(url); // undecodable: retry after the TTL
            } catch (NotFound e) {
                markNegative(url);
            } catch (Exception ignored) {
                // Transient network failure: not negatively cached, the
                // next time the tile is bound it may succeed.
            }
            if (bitmap != null) memoryPut(key, bitmap);
            final Bitmap result = bitmap;
            final List<Callback> done;
            synchronized (inFlight) { done = inFlight.remove(key); }
            if (done != null) main.post(() -> {
                for (Callback c : done) c.onPoster(result);
            });
        });
    }

    private static void showPlaceholder(ImageView view) {
        view.setImageDrawable(new ColorDrawable(Theme.SURFACE));
    }

    // ---------------------------------------------------------------- cache
    private static String memoryKey(String url, int w, int h) {
        return url + "@" + w + "x" + h;
    }

    private Bitmap memoryGet(String key) {
        synchronized (memory) { return memory.get(key); }
    }

    private void memoryPut(String key, Bitmap bitmap) {
        synchronized (memory) { memory.put(key, bitmap); }
    }

    /** Disk entries are keyed by the URL they were fetched from --
     *  never by page_id alone (see the constructor: the id-only key
     *  crossed posters between screens in 0.4.3). The pageId
     *  parameter is kept for signature stability and ignored. */
    private File diskFile(int pageId, String url) {
        return new File(diskDir, "u" + sha1(url) + ".jpg");
    }

    private byte[] readDisk(int pageId, String url) {
        File f = diskFile(pageId, url);
        if (!f.isFile() || f.length() == 0) return null;
        try (InputStream in = new FileInputStream(f)) {
            byte[] bytes = readAll(in);
            // Touch, so eviction stays least-recently-used, not just oldest.
            //noinspection ResultOfMethodCallIgnored
            f.setLastModified(System.currentTimeMillis());
            return bytes;
        } catch (Exception e) {
            return null;
        }
    }

    private void writeDisk(int pageId, String url, byte[] bytes) {
        File f = diskFile(pageId, url);
        // Unique temp name per write (0.5.0, Qwen audit #6): the pool
        // has three threads and two writes for the same URL shared
        // one ".tmp" name — interleaved bytes could be renamed into
        // the cache as a corrupt poster.
        File tmp = new File(diskDir, f.getName() + "."
                + Thread.currentThread().getId() + "-"
                + System.nanoTime() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(bytes);
            out.flush();
        } catch (Exception e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        //noinspection ResultOfMethodCallIgnored
        if (!tmp.renameTo(f)) tmp.delete();
        evictDisk();
    }

    private void evictDisk() {
        File[] files = diskDir.listFiles();
        if (files == null) return;
        long total = 0;
        for (File f : files) total += f.length();
        if (total <= MAX_DISK_BYTES) return;
        Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
        for (File f : files) {
            if (total <= MAX_DISK_BYTES) break;
            long len = f.length();
            //noinspection ResultOfMethodCallIgnored
            if (f.delete()) total -= len;
        }
    }

    // ----------------------------------------------------------------- http
    private static final class NotFound extends Exception { }

    private static byte[] fetch(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("Accept", "image/*");
        try {
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_NOT_FOUND || code == HttpURLConnection.HTTP_GONE)
                throw new NotFound();
            if (code < 200 || code >= 300) throw new Exception("http_" + code);
            try (InputStream in = conn.getInputStream()) {
                return readAll(in);
            }
        } finally {
            conn.disconnect();
        }
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        return out.toByteArray();
    }

    // --------------------------------------------------------------- decode
    /** Decode at the largest power-of-two downsample that still covers
     *  the target size; a non-positive target means "as decoded". */
    static Bitmap decodeSampled(byte[] bytes, int targetW, int targetH) {
        if (targetW <= 0 || targetH <= 0)
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= targetW
                && bounds.outHeight / (sample * 2) >= targetH) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
    }

    private static String sha1(String s) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-1")
                    .digest(s.getBytes("UTF-8"));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (Exception e) {
            return Integer.toHexString(s.hashCode());
        }
    }
}
