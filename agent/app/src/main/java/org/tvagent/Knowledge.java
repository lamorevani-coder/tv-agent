package org.tvagent;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The TV's own memory file (v0.2.14).
 *
 *  The file lives HERE, on the television, in the app's private storage
 *  (filesDir/knowledge.md) — never on the relay. The app creates the
 *  scaffold itself on first use; operating agents only append what they
 *  learn about this TV, its apps and its providers, and read the file
 *  before operating. The relay merely routes knowledge.read /
 *  knowledge.append commands like any other; it stores nothing.
 *
 *  The file survives app updates (package replacement keeps app data);
 *  it is removed only with the app itself. */
public final class Knowledge {

    private static final Object LOCK = new Object();
    private static final int READ_CAP = 200_000;
    static final String[] SECTIONS = {
            "Устройство", "Приложения", "Провайдеры и подписки",
            "Проверенные маршруты", "Капризы и отказы", "Открытые вопросы"};

    private Knowledge() {}

    private static File file(Context ctx) {
        return new File(ctx.getFilesDir(), "knowledge.md");
    }

    /** Create the scaffold if the file does not exist yet. */
    private static File ensure(Context ctx, String deviceId) throws Exception {
        File f = file(ctx);
        if (f.exists()) return f;
        StringBuilder sb = new StringBuilder();
        sb.append("# Память телевизора ").append(deviceId).append("\n\n");
        sb.append("Этот файл — опыт работы с конкретным телевизором и его приложениями.\n");
        sb.append("Он живёт здесь, на самом телевизоре, внутри приложения TV Agent.\n");
        sb.append("Каркас создало приложение при первом обращении, а пополняет каждый\n");
        sb.append("агент, который работает с этим телевизором: нашёл факт — запиши,\n");
        sb.append("проверил маршрут — запиши, наткнулся на отказ — запиши. Читать\n");
        sb.append("перед началом работы с устройством (knowledge.read), пополнять\n");
        sb.append("через knowledge.append.\n\n");
        for (String s : SECTIONS) sb.append("## ").append(s).append("\n\n");
        writeAtomic(f, sb.toString());
        return f;
    }

    private static String readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        try {
            byte[] buf = new byte[(int) Math.min(f.length(), 4_000_000)];
            int off = 0, n;
            while (off < buf.length && (n = in.read(buf, off, buf.length - off)) > 0) off += n;
            return new String(buf, 0, off, "UTF-8");
        } finally { in.close(); }
    }

    private static void writeAtomic(File f, String content) throws Exception {
        File tmp = new File(f.getParentFile(), "knowledge.md.tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes("UTF-8"));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(f)) throw new Exception("knowledge_write_failed");
    }

    public static JSONObject read(Context ctx, String deviceId) throws Exception {
        synchronized (LOCK) {
            File f = ensure(ctx, deviceId);
            String content = readAll(f);
            JSONObject r = new JSONObject();
            boolean truncated = content.length() > READ_CAP;
            r.put("content", truncated ? content.substring(0, READ_CAP) : content);
            r.put("truncated", truncated);
            r.put("chars", content.length());
            r.put("storage", "on_device");
            return r;
        }
    }

    /** Append one dated entry at the end of the named section; an
     *  unknown section is created at the end of the file. */
    public static JSONObject append(Context ctx, String deviceId, JSONObject args) throws Exception {
        String section = args.optString("section", "").trim();
        String title = args.optString("title", "").trim();
        String text = args.optString("text", "").trim();
        String author = args.optString("author", "agent").trim();
        if (section.isEmpty() || text.isEmpty()) throw new Exception("section_and_text_required");
        synchronized (LOCK) {
            File f = ensure(ctx, deviceId);
            String content = readAll(f);
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'", Locale.US);
            fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
            String stamp = fmt.format(new Date());
            String entry = "### " + stamp + " — " + (title.isEmpty() ? "запись" : title)
                    + " _(" + author + ")_\n\n" + text + "\n\n";
            Matcher m = Pattern.compile("(?m)^## " + Pattern.quote(section) + "[ \\t]*\\r?$")
                    .matcher(content);
            String out;
            if (m.find()) {
                int start = m.end();
                Matcher next = Pattern.compile("(?m)^## ").matcher(content);
                if (next.find(start)) {
                    int nxt = next.start();
                    out = content.substring(0, nxt).replaceAll("\\s+$", "")
                            + "\n\n" + entry + content.substring(nxt);
                } else {
                    out = content.replaceAll("\\s+$", "") + "\n\n" + entry;
                }
            } else {
                out = content.replaceAll("\\s+$", "") + "\n\n## " + section + "\n\n" + entry;
            }
            if (out.length() > READ_CAP) throw new Exception("memory_full");
            writeAtomic(f, out);
            JSONObject r = new JSONObject();
            r.put("appended", entry.length());
            r.put("section", section);
            r.put("storage", "on_device");
            return r;
        }
    }
}
