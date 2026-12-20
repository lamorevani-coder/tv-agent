package org.tvagent.modules.home;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.BitmapFactory;
import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.Prefs;
import org.tvagent.Updater;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Optional Home data. No executable payloads, third-party hosts or APK updates. */
final class WinterAlbum {
    static final int COUNT = 20;
    private static final String INDEX = "home_winter_index";
    private static final int MAX_FILE = 768 * 1024;
    private static final OkHttpClient HTTP = new OkHttpClient.Builder().followRedirects(false)
            .followSslRedirects(false).callTimeout(25, TimeUnit.SECONDS).build();
    private final File folder;
    private final JSONArray items;

    WinterAlbum(Context ctx, String json) throws Exception {
        folder = new File(ctx.getFilesDir(),"home_winter");
        JSONObject obj = new JSONObject(json);
        items = obj.getJSONArray("items");
        if (obj.getInt("version") != 1 || items.length()!=COUNT) throw new IOException();
        Set<String> seen = new HashSet<>();
        for (int i=0; i<COUNT; i++) {
            JSONObject item = items.getJSONObject(i);
            String hash = item.getString("sha256");
            String title = item.getString("name");
            if (!hash.matches("[0-9a-f]{64}") || !seen.add(hash) ||
                    title.isEmpty() || title.length()>40 || title.matches("(?s).*[\\p{Cc}\\p{Cf}].*"))
                throw new IOException();
        }
    }

    static WinterAlbum local(Context ctx, SharedPreferences prefs) {
        try {
            String json = prefs.getString(INDEX,null);
            if (json == null) return null;
            WinterAlbum album = new WinterAlbum(ctx,json);
            for (int n=1;n<=COUNT;n++) if (!album.file(n).isFile()) return null;
            return album;
        } catch (Exception unavailable) { return null; }
    }

    String title(int n) { return items.optJSONObject(n-1).optString("name"); }
    private String hash(int n) { return items.optJSONObject(n-1).optString("sha256"); }
    File file(int n) { return new File(folder,hash(n)+".webp"); }

    private static byte[] read(InputStream in,int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n=in.read(buf))!=-1) {
            if (Thread.currentThread().isInterrupted() || out.size()+n>max) throw new IOException();
            out.write(buf,0,n);
        }
        return out.toByteArray();
    }

    interface Source { byte[] get(String name,int limit) throws Exception; }

    static WinterAlbum fetch(Context ctx, SharedPreferences prefs, IntConsumer progress) throws Exception {
        Prefs access = Prefs.load(ctx);
        if (!access.relayUrl.startsWith("wss://") || access.token.isEmpty()) throw new IOException();
        String root = Updater.httpBase(access.relayUrl) + "/agent/home/winter/";
        return install(ctx,prefs,(name,limit) -> {
            Request req = new Request.Builder().url(root+name).header("X-Device-Token",access.token).build();
            try (Response response = HTTP.newCall(req).execute()) {
                if (response.code()!=200 || response.body()==null) throw new IOException();
                return read(response.body().byteStream(),limit);
            }
        },progress);
    }

    private static boolean verified(byte[] data,String hash) throws Exception {
        if (data.length>MAX_FILE) return false;
        StringBuilder sum = new StringBuilder(64);
        for (byte b : MessageDigest.getInstance("SHA-256").digest(data))
            sum.append(Integer.toHexString((b&255)|256).substring(1));
        if (!sum.toString().equals(hash)) return false;
        BitmapFactory.Options opt = new BitmapFactory.Options();
        opt.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data,0,data.length,opt);
        return "image/webp".equals(opt.outMimeType) && opt.outWidth>=960 && opt.outWidth<=2048
                && opt.outHeight>=540 && opt.outHeight<=1152;
    }

    /** Partial downloads are resumable. Publish the selection only after all images verify. */
    static synchronized WinterAlbum install(Context ctx,SharedPreferences prefs,Source source,
                                            IntConsumer progress) throws Exception {
        String json = new String(source.get("index.json",8192),StandardCharsets.UTF_8);
        WinterAlbum album = new WinterAlbum(ctx,json);
        if (!album.folder.isDirectory() && !album.folder.mkdirs()) throw new IOException();
        Set<String> keep = new HashSet<>();
        WinterAlbum prior = local(ctx,prefs);
        for (int n=1;n<=COUNT;n++) {
            keep.add(album.file(n).getName());
            if (prior!=null) keep.add(prior.file(n).getName());
        }
        File[] files = album.folder.listFiles();
        if (files!=null) for (File file : files)
            if (file.getName().matches("[0-9a-f]{64}\\.webp") && !keep.contains(file.getName())) file.delete();
        for (int n=1;n<=COUNT;n++) {
            if (Thread.currentThread().isInterrupted()) throw new IOException();
            File target = album.file(n);
            boolean valid = false;
            if (target.isFile() && target.length()<=MAX_FILE) {
                try (InputStream in = new java.io.FileInputStream(target)) {
                    valid = verified(read(in,MAX_FILE),album.hash(n));
                }
            }
            if (!valid) {
                byte[] data = source.get(String.format(Locale.ROOT,"snow_%02d.webp",n),MAX_FILE);
                if (!verified(data,album.hash(n))) throw new IOException();
                File temp = new File(album.folder,"incoming.part");
                try (FileOutputStream stream = new FileOutputStream(temp)) { stream.write(data); }
                if (!temp.renameTo(target)) throw new IOException();
            }
            progress.accept(n);
        }
        if (!prefs.edit().putString(INDEX,json).commit()) throw new IOException();
        return album;
    }
}
