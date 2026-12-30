package org.tvagent;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.view.Display;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;
import org.tvagent.modules.ModuleRegistry;
import org.tvagent.modules.ModuleCatalog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/** Foreground service holding one outbound WebSocket to the relay.
 *  Protocol: see relay/PROTOCOL.md (model-neutral, v1). */
public class AgentService extends Service {
    public static volatile String status = "stopped";
    private static final String CHANNEL = "tvagent";

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService navExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "nav-cmd"); t.setDaemon(true); return t;
    });
    private final ExecutorService ioExec = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "agent-io"); t.setDaemon(true); return t;
    });
    private final Runnable reconnectTask = this::connect;
    private OkHttpClient client;
    private volatile WebSocket ws;
    private volatile long backoffMs = 1000;
    private volatile boolean stopped = false;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Prefs prefs;
    private Updater updater;
    /** The live updater of the running service, so MainActivity's
     *  install button can raise the installer through it (and report
     *  the update_offered event) instead of a bare intent. */
    public static volatile Updater updaterInstance;
    private static volatile AgentService instance;
    public static void sendModuleEvent(String name, JSONObject data) {
        AgentService svc = instance;
        if (svc != null) svc.sendEvent(name, data);
    }
    private boolean updateLoopStarted = false;
    private static final long UPDATE_INTERVAL_MS = 6L * 60 * 60 * 1000;

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        ModuleRegistry.init(getApplicationContext());
        // Post-update a11y watch (0.2.25): the receiver starts it too;
        // this covers a service restart that reaches us first.
        A11yHealth.maybeStartWatch(getApplicationContext());
        client = new OkHttpClient.Builder().pingInterval(30, TimeUnit.SECONDS).build();
        startForeground(1, notification("connecting"));
        registerNetworkCallback();
        connect();
    }

    private void registerNetworkCallback() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return;
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                if (stopped) return;
                main.post(() -> {
                    if (!stopped && ws == null) {
                        backoffMs = 1000;
                        main.removeCallbacks(reconnectTask);
                        connect();
                    }
                });
            }
        };
        try { cm.registerDefaultNetworkCallback(networkCallback); }
        catch (RuntimeException ignored) { networkCallback = null; }
    }

    private Notification notification(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "TV Agent",
                    NotificationManager.IMPORTANCE_LOW));
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setContentTitle("TV Agent").setContentText(text)
                .setSmallIcon(android.R.drawable.presence_online).build();
    }

    /** Updater events go back to the relay over the same WebSocket. */
    private void sendEvent(String name, JSONObject data) {
        try {
            JSONObject ev = new JSONObject();
            ev.put("type", "event");
            ev.put("name", name);
            ev.put("data", data);
            if (ws != null) ws.send(ev.toString());
        } catch (Exception ignored) { }
    }

    private void triggerUpdateCheck(String source) {
        if (updater == null) return;
        ioExec.execute(() -> {
            try { updater.checkNow(source); } catch (Exception ignored) { }
        });
    }

    /** Periodic self-update check: on connect, then every ~6 hours. */
    private final Runnable updateLoop = new Runnable() {
        @Override public void run() {
            triggerUpdateCheck("periodic");
            main.postDelayed(this, UPDATE_INTERVAL_MS);
        }
    };

    private void startUpdateLoop() {
        if (updateLoopStarted) return;
        updateLoopStarted = true;
        main.postDelayed(updateLoop, UPDATE_INTERVAL_MS);
    }

    private void connect() {
        if (stopped) return;
        main.removeCallbacks(reconnectTask);
        prefs = Prefs.load(this);
        if (prefs.token == null || prefs.token.trim().isEmpty()) {
            status = "unpaired (waiting for token)";
            return;
        }
        updater = new Updater(getApplicationContext(), client, prefs, this::sendEvent);
        updaterInstance = updater;
        WebSocket prev = ws;
        if (prev != null) {
            ws = null;
            try { prev.close(1000, "reconnecting"); } catch (Exception ignored) { }
        }
        status = "connecting to " + prefs.relayUrl;
        Request req = new Request.Builder().url(prefs.relayUrl).build();
        ws = client.newWebSocket(req, new WebSocketListener() {
            @Override public void onOpen(WebSocket webSocket, Response response) {
                if (stopped || webSocket != ws) return;
                backoffMs = 1000;
                try {
                    JSONObject hello = new JSONObject();
                    hello.put("type", "hello");
                    hello.put("device_id", prefs.deviceId);
                    hello.put("name", prefs.deviceName);
                    hello.put("model", Build.MODEL);
                    hello.put("token", prefs.token);
                    hello.put("capabilities", Capabilities.collect(AgentService.this));
                    hello.put("module_hash", ModuleCatalog.hash(AgentService.this));
                    webSocket.send(hello.toString());
                    status = "hello sent, waiting for relay";
                } catch (Exception e) { status = "hello error: " + e.getMessage(); }
                main.post(() -> { if (!stopped && webSocket == ws) heartbeat(); });
            }
            @Override public void onMessage(WebSocket webSocket, String text) {
                if (!stopped && webSocket == ws) handle(webSocket, text);
            }
            @Override public void onFailure(WebSocket webSocket, Throwable t, Response r) {
                if (stopped || webSocket != ws) return;
                ws = null;
                status = "disconnected: " + t.getMessage();
                scheduleReconnect();
            }
            @Override public void onClosed(WebSocket webSocket, int code, String reason) {
                if (stopped || webSocket != ws) return;
                ws = null;
                status = "closed: " + reason;
                scheduleReconnect();
            }
        });
    }

    public static volatile String payloadVersion = null;

    /** Server-chosen payload: DATA (UX description / module config), never code.
     *  The client APK is a frozen bootstrap and is never silently replaced —
     *  Android cannot reinstall an APK without the owner anyway.
     *  Flow: download -> verify sha256 -> store as current payload data. */
    private static final int MAX_PAYLOAD_BYTES = 1024 * 1024;

    private void applyPayload(JSONObject payload) {
        final String version = payload.optString("version", "");
        final String url = payload.optString("url", "");
        final String sha = payload.optString("sha256", "");
        if (version.isEmpty() || url.isEmpty() || sha.isEmpty()) return;
        if (version.equals(payloadVersion)) return;
        String base = Updater.httpBase(prefs.relayUrl);
        Uri baseUri = Uri.parse(base);
        Uri targetUri = Uri.parse(url);
        String targetScheme = targetUri.getScheme() == null ? "" : targetUri.getScheme();
        if (!"https".equalsIgnoreCase(targetScheme)
                && !(baseUri.getScheme() != null && baseUri.getScheme().equalsIgnoreCase(targetScheme)
                     && baseUri.getHost() != null && baseUri.getHost().equalsIgnoreCase(targetUri.getHost()))) {
            status = "payload url rejected";
            return;
        }
        OkHttpClient safeClient = client.newBuilder().followRedirects(false).followSslRedirects(false).build();
        ioExec.execute(() -> {
            try {
                okhttp3.Request req = new okhttp3.Request.Builder().url(url).build();
                try (Response resp = safeClient.newCall(req).execute()) {
                    if (!resp.isSuccessful() || resp.body() == null) { status = "payload download failed"; return; }
                    java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                    try (InputStream in = resp.body().byteStream()) {
                        byte[] buf = new byte[16384];
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            if (bos.size() + n > MAX_PAYLOAD_BYTES) { status = "payload too large — rejected"; return; }
                            bos.write(buf, 0, n);
                        }
                    }
                    byte[] data = bos.toByteArray();
                    java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
                    StringBuilder hex = new StringBuilder();
                    for (byte b : md.digest(data)) hex.append(String.format("%02x", b));
                    if (!hex.toString().equalsIgnoreCase(sha)) { status = "payload sha256 mismatch — rejected"; return; }
                    File tmp = new File(getFilesDir(), "payload.json.tmp");
                    File f = new File(getFilesDir(), "payload.json");
                    try (FileOutputStream out = new FileOutputStream(tmp)) {
                        out.write(data);
                        out.flush();
                        out.getFD().sync();
                    }
                    if (!tmp.renameTo(f)) { status = "payload write failed"; return; }
                    payloadVersion = version;
                    status = "connected; payload applied: " + version;
                }
            } catch (Exception e) { status = "payload error: " + e.getMessage(); }
        });
    }

    /** Re-check eligibility when the owner opens Modules after installing an app. */
    public static void refreshModules() {
        AgentService service = instance;
        if (service != null && service.ws != null) {
            WebSocket socket = service.ws;
            new Thread(() -> {
                try {
                    JSONArray apps = new JSONArray(Capabilities.launchableApps(service));
                    if (instance == service && socket == service.ws) service.sendPing(socket, apps);
                } catch (RuntimeException ignored) { }
            }, "module-apps").start();
        }
    }

    private void sendPing(WebSocket socket, JSONArray apps) {
        try {
            JSONObject message = new JSONObject().put("type", "ping")
                    .put("active_modules", ModuleRegistry.active(this))
                    .put("module_hash", ModuleCatalog.hash(this));
            if (apps != null) message.put("launchable_apps", apps);
            socket.send(message.toString());
        } catch (Exception ignored) { }
    }

    private final Runnable ping = new Runnable() {
        @Override public void run() {
            if (ws == null) return;
            sendPing(ws, null);
            heartbeat();
        }
    };
    private void heartbeat() { main.removeCallbacks(ping); main.postDelayed(ping, 30000); }

    private void scheduleReconnect() {
        main.removeCallbacks(ping);
        main.removeCallbacks(reconnectTask);
        if (stopped) return;
        long delay = backoffMs;
        backoffMs = Math.min(backoffMs * 2, 60000);
        main.postDelayed(reconnectTask, delay);
    }

    // ---------- command handling ----------

    private void handle(WebSocket origin, String text) {
        try {
            JSONObject msg = new JSONObject(text);
            String type = msg.optString("type", "");
            if (("hello_ok".equals(type) || "pong".equals(type)) && msg.has("module_catalog")
                    && prefs.relayUrl.startsWith("wss://")) {
                ModuleCatalog.receive(this, msg.optJSONObject("module_catalog"));
            }
            if ("hello_ok".equals(type)) {
                status = "connected (registered)";
                JSONObject payload = msg.optJSONObject("payload");
                if (payload != null) applyPayload(payload);
                triggerUpdateCheck("startup");
                startUpdateLoop();
                return;
            }
            if ("pong".equals(type)) return;
            if ("error".equals(type)) { status = "relay error: " + msg.optString("error"); return; }
            final String id = msg.optString("id", "");
            final String action = msg.optString("action", "");
            JSONObject parsedArgs = msg.optJSONObject("args");
            final JSONObject args = parsedArgs != null ? parsedArgs : new JSONObject();
            if ("update.check".equals(action)) {
                ioExec.execute(() -> {
                    JSONObject reply = new JSONObject();
                    try {
                        reply.put("id", id);
                        reply.put("ok", true);
                        reply.put("result", updater != null
                                ? updater.checkNow("command")
                                : new JSONObject().put("checked", false).put("reason", "updater_not_ready"));
                    } catch (Exception e) {
                        try { reply.put("ok", false); reply.put("error", "agent_error: " + e.getMessage()); }
                        catch (Exception ignored) { }
                    }
                    if (!stopped && origin == ws) origin.send(reply.toString());
                });
                return;
            }
            if ("capsule.deliver".equals(action)) {
                // Encrypted capsule (0.3.5): decryption and validation
                // are CPU work and type_text rides the nav machinery,
                // so capsules run on their own thread like nav.*.
                new Thread(() -> {
                    JSONObject reply = executeCapsule(id, args);
                    if (!stopped && origin == ws) origin.send(reply.toString());
                }, "capsule-cmd").start();
                return;
            }
            if (action.startsWith("nav.") || action.startsWith("ui.")) {
                // Serialized single-thread queue prevents concurrent
                // tree walks / gestures racing (agy hardening, merged
                // manually onto 0.3.6); neither may block the main looper.
                navExec.execute(() -> {
                    JSONObject reply = executeNav(id, action, args);
                    if (!stopped && origin == ws) origin.send(reply.toString());
                });
                return;
            }
            main.post(() -> {
                JSONObject reply = execute(id, action, args);
                if (!stopped && origin == ws) origin.send(reply.toString());
            });
        } catch (Exception ignored) { }
    }

    private JSONObject execute(String id, String action, JSONObject args) {
        JSONObject r = new JSONObject();
        try {
            r.put("id", id);
            AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
            switch (action) {
                case "volume.set": {
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int level = Math.max(0, Math.min(max, args.optInt("level", 0)));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, level, 0);
                    return ok(r, new JSONObject().put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC)));
                }
                case "volume.up":
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0);
                    return ok(r, new JSONObject().put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC)));
                case "volume.down":
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0);
                    return ok(r, new JSONObject().put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC)));
                case "volume.mute": {
                    boolean muted = am.isStreamMute(AudioManager.STREAM_MUSIC);
                    am.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                            muted ? AudioManager.ADJUST_UNMUTE : AudioManager.ADJUST_MUTE, 0);
                    return ok(r, new JSONObject().put("muted", am.isStreamMute(AudioManager.STREAM_MUSIC)));
                }
                case "app.launch": {
                    String pkg = args.optString("package", "");
                    String url = args.optString("url", "");
                    if (!pkg.isEmpty() && !url.isEmpty()) {
                        // Targeted launch: hand the URL to a SPECIFIC player.
                        // A bare generic VIEW for a stream URL silently dies
                        // on some TVs (no handler claims it), while naming the
                        // package makes the delivery deterministic.
                        Intent vi = new Intent(Intent.ACTION_VIEW);
                        vi.setPackage(pkg);
                        vi.setDataAndType(Uri.parse(url), "video/*");
                        vi.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(vi);
                        return ok(r, new JSONObject().put("launched", pkg).put("url", url)
                                .put("mode", "package_url"));
                    }
                    if (!url.isEmpty()) {
                        startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        return ok(r, new JSONObject().put("launched", pkg).put("url", url));
                    }
                    if (!launchPackage(pkg)) return err(r, "app_not_installed");
                    return ok(r, new JSONObject().put("launched", pkg));
                }
                case "app.youtube_search": {
                    String q = args.optString("query", "");
                    String url = "https://www.youtube.com/results?search_query=" + Uri.encode(q);
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                    return ok(r, new JSONObject().put("launched", "youtube_search").put("query", q));
                }
                case "key.home": return globalAction(r, AccessibilityService.GLOBAL_ACTION_HOME, "home");
                case "key.back": return globalAction(r, AccessibilityService.GLOBAL_ACTION_BACK, "back");
                case "screen.off": {
                    if (Build.VERSION.SDK_INT < 28) return err(r, "unsupported_on_device");
                    TvAccessibilityService svc = TvAccessibilityService.instance;
                    if (svc == null) return err(r, "accessibility_not_enabled");
                    boolean issued = svc.globalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
                    if (!issued) return err(r, "unsupported_on_device");
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    boolean stillOn = pm != null && pm.isInteractive();
                    return ok(r, new JSONObject().put("requested", true).put("screen_on", stillOn));
                }
                case "media.play_pause": return mediaKey(r, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, action);
                case "media.next": return mediaKey(r, KeyEvent.KEYCODE_MEDIA_NEXT, action);
                case "media.prev": return mediaKey(r, KeyEvent.KEYCODE_MEDIA_PREVIOUS, action);
                case "device.state": {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    boolean interactive = pm != null && pm.isInteractive();
                    int displayState = Display.STATE_UNKNOWN;
                    DisplayManager dm = (DisplayManager) getSystemService(DISPLAY_SERVICE);
                    if (dm != null) {
                        Display disp = dm.getDisplay(Display.DEFAULT_DISPLAY);
                        if (disp != null) displayState = disp.getState();
                    }
                    JSONObject st = new JSONObject();
                    st.put("screen_on", interactive);
                    st.put("interactive", interactive);
                    st.put("display_state", displayState);
                    st.put("volume", am.getStreamVolume(AudioManager.STREAM_MUSIC));
                    st.put("volume_max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                    st.put("volume_fixed", am.isVolumeFixed());
                    st.put("muted", am.isStreamMute(AudioManager.STREAM_MUSIC));
                    st.put("foreground", TvAccessibilityService.foregroundPackage);
                    st.put("payload_version", payloadVersion);
                    st.put("agent_version_code", BuildConfig.VERSION_CODE);
                    st.put("agent_version_name", BuildConfig.VERSION_NAME);
                    st.put("modules", ModuleRegistry.describe());
                    st.put("capabilities", Capabilities.collect(this));
                    return ok(r, st);
                }
                case "device.apps": {
                    JSONArray apps = Capabilities.appsWithLabels(this);
                    JSONObject r2 = new JSONObject();
                    r2.put("apps", apps);
                    r2.put("count", apps.length());
                    return ok(r, r2);
                }
                case "knowledge.read": {
                    // The TV's memory file lives on the TV (v0.2.14);
                    // the relay only routes this command.
                    return ok(r, Knowledge.read(this, prefs != null ? prefs.deviceId : "tv"));
                }
                case "knowledge.append": {
                    return ok(r, Knowledge.append(this, prefs != null ? prefs.deviceId : "tv", args));
                }
                // Stage 2 — honest stubs, not silent success:
                case "screen.shot":
                case "key.dpad":
                case "input.text":
                    return err(r, "not_implemented_stage2");
                default: {
                    // Modules own their namespaces ("<id>.*"); the core
                    // routes and stays ignorant of what a module does.
                    JSONObject modResult = ModuleRegistry.remote(this, action, args);
                    if (modResult != null) return ok(r, modResult);
                    return err(r, "unknown_action");
                }
            }
        } catch (Exception e) {
            try {
                r.put("ok", false);
                r.put("error", "missing_url".equals(e.getMessage()) ? "missing_url" : "agent_error: " + e.getMessage());
            } catch (Exception ignored) { }
            return r;
        }
    }

    /** Encrypted capsule delivery (0.3.5). The blob is opened and
     *  validated by org.tvagent.capsule.Capsule (authentication, time
     *  window, nonce replay, kind whitelist, payload shape). Any
     *  capsule-level failure answers {ok:false, error:"capsule_<reason>"}
     *  and NOTHING is executed. Only after every check passes is the
     *  inner command gated on the live capabilities_state and run
     *  through the existing primitives; the reply is the primitive's
     *  own reply. */
    private JSONObject executeCapsule(String id, JSONObject args) {
        JSONObject r = new JSONObject();
        try {
            r.put("id", id);
            String blob = args.optString("blob", "");
            if (blob.isEmpty()) return err(r, "capsule_malformed");
            org.tvagent.capsule.Capsule.Opened opened;
            try {
                opened = org.tvagent.capsule.Capsule.open(blob,
                        CapsuleKeys.privateKey(this),
                        System.currentTimeMillis(),
                        CapsuleKeys.nonceStore(this));
            } catch (org.tvagent.capsule.Capsule.CapsuleException e) {
                return err(r, "capsule_" + e.reason);
            }
            JSONObject state = Capabilities.capabilitiesState(this, A11yHealth.snapshot(this));
            JSONObject payload = new JSONObject(opened.payloadJson);
            switch (opened.kind) {
                case "play": {
                    if (!"available".equals(state.optString("media"))) {
                        return err(r, "capsule_capability_unavailable");
                    }
                    return execute(id, "media.play", payload);
                }
                case "youtube_search":
                    return execute(id, "app.youtube_search", payload);
                case "type_text": {
                    String nav = state.optString("navigation");
                    String a11y = state.optString("accessibility");
                    if (!"available".equals(nav) || !"available".equals(a11y)) {
                        return err(r, "capsule_capability_unavailable");
                    }
                    return executeNav(id, "ui.type", payload);
                }
                case "launch":
                    return execute(id, "app.launch", payload);
                default:
                    return err(r, "capsule_kind_not_allowed");
            }
        } catch (Exception e) {
            try { r.put("ok", false); r.put("error", "capsule_error: " + e.getMessage()); }
            catch (Exception ignored) { }
            return r;
        }
    }

    /** Navigation inside other apps (v0.2.6), delegated to Navigator.
     *  Runs on the nav-cmd thread (see handle()). All of these require
     *  the accessibility service — without it Navigator answers the
     *  honest error accessibility_off. */
    private JSONObject executeNav(String id, String action, JSONObject args) {
        JSONObject r = new JSONObject();
        try {
            r.put("id", id);
            switch (action) {
                case "ui.tree": return ok(r, Navigator.tree());
                case "nav.up":
                case "nav.down":
                case "nav.left":
                case "nav.right": return ok(r, Navigator.move(action));
                case "nav.ok": return ok(r, Navigator.ok());
                case "nav.tap": return ok(r, Navigator.tap(args));
                case "ui.type": return ok(r, Navigator.type(args));
                case "ui.click": return ok(r, Navigator.click(args));
                case "ui.long_click": return ok(r, Navigator.longClick(args));
                case "ui.scroll": return ok(r, Navigator.scroll(args));
                case "ui.shot": {
                    // Screenshot (v0.2.9+): downscaled to max_width (default 1280)
                    // to avoid 33 MB 4K ARGB copies on low-RAM Android TVs.
                    Navigator.Shot shot = Navigator.capture(args);
                    if (prefs == null || client == null) return err(r, "agent_error: not_connected");
                    String shotUrl = Updater.httpBase(prefs.relayUrl) + "/agent/shot";
                    okhttp3.RequestBody body = okhttp3.RequestBody.create(
                            shot.jpeg, okhttp3.MediaType.parse("image/jpeg"));
                    okhttp3.Request req = new okhttp3.Request.Builder().url(shotUrl)
                            .header("X-Device-Token", prefs.token).post(body).build();
                    try (okhttp3.Response resp = client.newCall(req).execute()) {
                        if (!resp.isSuccessful()) return err(r, "shot_upload_failed:http_" + resp.code());
                    }
                    return ok(r, new JSONObject().put("size", shot.jpeg.length)
                            .put("w", shot.width).put("h", shot.height));
                }
                default: return err(r, "unknown_action");
            }
        } catch (Navigator.NavError e) {
            try { r.put("ok", false); r.put("error", e.getMessage()); } catch (Exception ignored) { }
            return r;
        } catch (Exception e) {
            try { r.put("ok", false); r.put("error", "agent_error: " + e.getMessage()); } catch (Exception ignored) { }
            return r;
        }
    }

    private boolean launchPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        if (i == null) return false;
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(i);
        return true;
    }

    private JSONObject globalAction(JSONObject r, int action, String name) throws Exception {
        TvAccessibilityService svc = TvAccessibilityService.instance;
        if (svc == null) return err(r, "accessibility_not_enabled");
        if (!svc.globalAction(action)) return err(r, "unsupported_on_device");
        return ok(r, new JSONObject().put("key", name));
    }

    private JSONObject mediaKey(JSONObject r, int keycode, String name) throws Exception {
        // 0.4.6: when our own player is open, drive it directly.
        // The AudioManager dispatch below goes to the media-session
        // stack; before the player had a session of its own it
        // demonstrably never paused playback (live check 2026-12-30:
        // media.play_pause sent, position kept advancing). The
        // dispatch remains the fallback for other players/sessions.
        if (PlayerActivity.handleCommandKey(keycode))
            return ok(r, new JSONObject().put("media", name).put("via", "player"));
        AudioManager am = (AudioManager) getSystemService(AUDIO_SERVICE);
        long now = android.os.SystemClock.uptimeMillis();
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keycode, 0));
        am.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keycode, 0));
        return ok(r, new JSONObject().put("media", name));
    }

    private JSONObject ok(JSONObject r, JSONObject result) throws Exception {
        r.put("ok", true); r.put("result", result); return r;
    }
    private JSONObject err(JSONObject r, String error) throws Exception {
        r.put("ok", false); r.put("error", error); return r;
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) { return START_STICKY; }
    @Override public void onDestroy() {
        if (instance == this) instance = null;
        stopped = true;
        main.removeCallbacksAndMessages(null);
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm != null && networkCallback != null) {
            try { cm.unregisterNetworkCallback(networkCallback); } catch (RuntimeException ignored) { }
            networkCallback = null;
        }
        WebSocket s = ws;
        ws = null;
        if (s != null) s.close(1000, "service stopped");
        navExec.shutdownNow();
        ioExec.shutdownNow();
        super.onDestroy();
    }
    @Override public IBinder onBind(Intent intent) { return null; }
}
