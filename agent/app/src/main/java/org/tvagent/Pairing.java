package org.tvagent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/** Pairing by code (PROTOCOL.md, "Pairing"): lets a clean agent build
 *  with no baked-in device token onboard itself.
 *
 *  Flow (all on this class's own worker thread; listener callbacks are
 *  delivered on the main looper):
 *   1. Generate a 6-digit code (SecureRandom). One active session per
 *      process — start() cancels the previous session.
 *   2. POST {http-base}/agent/pair/request {"code", "capabilities"} —
 *      the relay parks the session until an operator approves it.
 *   3. GET {http-base}/agent/pair/qr?code=... — an optional QR matrix
 *      ({"size":N,"modules":["0101...", ...]}) rendered locally into a
 *      Bitmap. A 501 (or any failure) is NOT an error: the agent must
 *      live on the numeric code alone, so onCode then carries null.
 *   4. POST {http-base}/agent/pair/poll {"code"} every 4 s until the
 *      relay answers "approved" (device_id + token), "unknown" (the
 *      session is gone), or the session expires (expires_in from the
 *      request reply, 600 s by default).
 *
 *  The HTTP base is derived from prefs.relayUrl by Updater.httpBase
 *  (wss:// -> https://, ws:// -> http://, path cut), the same
 *  derivation the self-update flow uses. */
public final class Pairing {

    public interface Listener {
        /** Session registered with the relay. qr is null when the relay
         *  has no QR for this session — show the code only. */
        void onCode(String code, Bitmap qrOrNull);
        /** Operator approved: persist deviceId/token (Prefs.save). */
        void onApproved(String deviceId, String token);
        /** Terminal failure: expired, unknown session, network or relay error. */
        void onError(String message);
    }

    private static final MediaType JSON = MediaType.parse("application/json");
    private static final long POLL_MS = 4000;
    private static final int QR_QUIET = 4;      // quiet zone, in modules
    private static final int QR_TARGET_PX = 480;

    private static Pairing active;

    private final Context appCtx;
    private final Listener listener;
    private final OkHttpClient client;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean running;
    private Thread worker;

    private Pairing(Context ctx, Listener listener) {
        this.appCtx = ctx.getApplicationContext();
        this.listener = listener;
        this.client = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build();
    }

    /** Start a new pairing session, cancelling any previous one. */
    public static synchronized Pairing start(Context ctx, Listener listener) {
        if (active != null) active.stop();
        active = new Pairing(ctx, listener);
        active.begin();
        return active;
    }

    /** Cancel the session (if any). No listener callback follows. */
    public void stop() {
        running = false;
        Thread t = worker;
        if (t != null) t.interrupt();
        synchronized (Pairing.class) {
            if (active == this) active = null;
        }
    }

    private void begin() {
        running = true;
        worker = new Thread(this::runSession, "tvagent-pairing");
        worker.start();
    }

    private void runSession() {
        try {
            String base = Updater.httpBase(Prefs.load(appCtx).relayUrl);
            if (base.isEmpty()) { fail("relay_url_empty"); return; }
            SecureRandom rng = new SecureRandom();
            String code = String.format(Locale.US, "%06d", rng.nextInt(1000000));
            byte[] secretBytes = new byte[24];
            rng.nextBytes(secretBytes);
            StringBuilder secretHex = new StringBuilder(48);
            for (byte b : secretBytes) secretHex.append(String.format(Locale.US, "%02x", b));
            String pairSecret = secretHex.toString();

            JSONObject reqBody = new JSONObject();
            reqBody.put("code", code);
            reqBody.put("pair_secret", pairSecret);
            reqBody.put("capabilities", Capabilities.collect(appCtx));
            long expiresInSec = 600;
            try (Response resp = postJson(base + "/agent/pair/request", reqBody)) {
                if (!resp.isSuccessful() || resp.body() == null) { fail("pair_request_http_" + resp.code()); return; }
                JSONObject reply = new JSONObject(resp.body().string());
                if (!reply.optBoolean("ok")) { fail("pair_request_refused"); return; }
                expiresInSec = reply.optLong("expires_in", 600);
            }
            if (!running) return;

            Bitmap qr = fetchQr(base, code);   // optional by design
            if (!running) return;
            deliverCode(code, qr);

            long deadline = System.currentTimeMillis() + expiresInSec * 1000L;
            JSONObject pollBody = new JSONObject();
            pollBody.put("code", code);
            pollBody.put("pair_secret", pairSecret);
            while (running && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(POLL_MS);
                } catch (InterruptedException e) {
                    return;   // stop() called
                }
                if (!running) return;
                try (Response resp = postJson(base + "/agent/pair/poll", pollBody)) {
                    if (!resp.isSuccessful() || resp.body() == null) continue;   // transient: keep polling
                    JSONObject reply = new JSONObject(resp.body().string());
                    String status = reply.optString("status", "");
                    if ("approved".equals(status)) {
                        String deviceId = reply.optString("device_id", "");
                        String token = reply.optString("token", "");
                        if (deviceId.isEmpty() || token.isEmpty()) { fail("pair_approved_incomplete"); return; }
                        deliverApproved(deviceId, token);
                        return;
                    }
                    if ("unknown".equals(status)) { fail("pair_session_unknown"); return; }
                    // "pending" (or anything else): keep polling until the deadline.
                } catch (Exception transientError) {
                    // Network hiccup: the session lives on the relay;
                    // keep polling until expiry instead of dying.
                }
            }
            if (running) fail("pair_expired");
        } catch (Exception e) {
            if (running) fail("pair_error:" + e.getClass().getSimpleName());
        } finally {
            synchronized (Pairing.class) {
                if (active == this) active = null;
            }
        }
    }

    private Response postJson(String url, JSONObject body) throws Exception {
        RequestBody rb = RequestBody.create(
                body.toString().getBytes(StandardCharsets.UTF_8), JSON);
        Request req = new Request.Builder().url(url).post(rb).build();
        return client.newCall(req).execute();
    }

    /** QR matrix for the code, or null when the relay has none (501)
     *  or it cannot be fetched/parsed — pairing must work without it. */
    private Bitmap fetchQr(String base, String code) {
        try {
            Request req = new Request.Builder().url(base + "/agent/pair/qr?code=" + code).build();
            try (Response resp = client.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return null;
                JSONObject reply = new JSONObject(resp.body().string());
                int size = reply.optInt("size", 0);
                JSONArray modules = reply.optJSONArray("modules");
                if (size <= 0 || modules == null || modules.length() != size) return null;
                String[] rows = new String[size];
                for (int i = 0; i < size; i++) {
                    rows[i] = modules.optString(i, "");
                    if (rows[i].length() != size) return null;
                }
                return renderQr(rows, size);
            }
        } catch (Exception e) {
            return null;
        }
    }

    /** modules -> Bitmap: '1' = black module, white background,
     *  quiet zone of QR_QUIET modules on every side, scaled to ~480 px. */
    private static Bitmap renderQr(String[] rows, int size) {
        int total = size + 2 * QR_QUIET;
        int scale = Math.max(1, QR_TARGET_PX / total);
        Bitmap bmp = Bitmap.createBitmap(total * scale, total * scale, Bitmap.Config.ARGB_8888);
        bmp.eraseColor(Color.WHITE);
        for (int y = 0; y < size; y++) {
            for (int x = 0; x < size; x++) {
                if (rows[y].charAt(x) != '1') continue;
                int px = (x + QR_QUIET) * scale;
                int py = (y + QR_QUIET) * scale;
                for (int dy = 0; dy < scale; dy++) {
                    for (int dx = 0; dx < scale; dx++) {
                        bmp.setPixel(px + dx, py + dy, Color.BLACK);
                    }
                }
            }
        }
        return bmp;
    }

    private void deliverCode(String code, Bitmap qr) {
        main.post(() -> { if (running) listener.onCode(code, qr); });
    }

    private void deliverApproved(String deviceId, String token) {
        running = false;
        main.post(() -> listener.onApproved(deviceId, token));
    }

    private void fail(String message) {
        if (!running) return;
        running = false;
        main.post(() -> listener.onError(message));
    }
}
