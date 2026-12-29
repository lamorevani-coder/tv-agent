package org.tvagent;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.TextView;

import org.json.JSONObject;

public class MainActivity extends Activity {
    /** True while this activity is on screen. The updater reads it to
     *  decide how to raise a pending update: installer dialog at once
     *  when the UI is foreground, notification otherwise — a
     *  background startActivity of the installer is silently
     *  suppressed by Android (live diagnosis, 2026-12-18). */
    public static volatile boolean inForeground = false;
    public static volatile java.lang.ref.WeakReference<MainActivity> liveInstance =
            new java.lang.ref.WeakReference<>(null);
    private final java.util.concurrent.ExecutorService statusExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "ui-status");
                t.setDaemon(true);
                return t;
            });
    private volatile boolean statusBusy = false;

    private TextView statusText;
    private Button updateButton;
    private EditText relayUrl, deviceId, deviceName, deviceToken;
    private View pairPanel;
    private TextView pairCode, pairStatus;
    private ImageView pairQr;
    private Pairing pairing;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refreshLoop;
    private final A11yRepair repair = new A11yRepair(this);

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusText = findViewById(R.id.statusText);
        updateButton = findViewById(R.id.updateButton);
        relayUrl = findViewById(R.id.relayUrl);
        deviceId = findViewById(R.id.deviceId);
        deviceName = findViewById(R.id.deviceName);
        deviceToken = findViewById(R.id.deviceToken);
        pairPanel = findViewById(R.id.pairPanel);
        pairCode = findViewById(R.id.pairCode);
        pairQr = findViewById(R.id.pairQr);
        pairStatus = findViewById(R.id.pairStatus);

        Prefs p = Prefs.load(this);
        relayUrl.setText(p.relayUrl);
        deviceId.setText(p.deviceId);
        deviceName.setText(p.deviceName);
        deviceToken.setText(p.token);

        findViewById(R.id.saveButton).setOnClickListener(v -> {
            Prefs.save(this, relayUrl.getText().toString().trim(), deviceId.getText().toString().trim(),
                    deviceName.getText().toString().trim(), deviceToken.getText().toString().trim());
            stopService(new Intent(this, AgentService.class));
            startAgentService();
        });
        findViewById(R.id.a11yButton).setOnClickListener(v -> repair.openSettings());
        findViewById(R.id.pairButton).setOnClickListener(v -> startPairing());
        findViewById(R.id.modulesButton).setOnClickListener(v ->
                startActivity(new Intent(this, org.tvagent.modules.ModuleActivity.class)));
        // The install button is the guaranteed raise path for a
        // pending update: the click starts the system installer from
        // this Activity's context, which Android never suppresses.
        updateButton.setOnClickListener(v -> {
            Updater up = AgentService.updaterInstance;
            if (up != null) up.offerInstallFromUi(this);
            else Updater.launchInstaller(this);
        });

        // A pending update left over from an already-installed build
        // must not outlive its version.
        Updater.sweepPending(this);
        // Notifications are the background raise path (API 33+ needs
        // the runtime grant; older versions post freely).
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                        != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }

        startAgentService();

        // First launch of a clean build: no device token yet — greet
        // the owner with a pairing session (code + QR panel) instead of
        // an empty settings form they cannot fill in on a TV.
        if (p.token == null || p.token.trim().isEmpty()) startPairing();
    }

    /** Show the pairing panel and run one pairing session. A click on
     *  the button while a session is live restarts it (Pairing.start
     *  cancels the previous session — one active session per process). */
    private void startPairing() {
        pairPanel.setVisibility(View.VISIBLE);
        pairCode.setText("");
        pairQr.setImageBitmap(null);
        pairQr.setVisibility(View.GONE);
        pairStatus.setText("Запрашиваю код сопряжения…");
        pairing = Pairing.start(this, new Pairing.Listener() {
            @Override public void onCode(String code, android.graphics.Bitmap qrOrNull) {
                pairCode.setText(code);
                if (qrOrNull != null) {
                    pairQr.setImageBitmap(qrOrNull);
                    pairQr.setVisibility(View.VISIBLE);
                } else {
                    pairQr.setVisibility(View.GONE);
                }
                pairStatus.setText("Ожидание подтверждения оператора…");
            }

            @Override public void onApproved(String newDeviceId, String newToken) {
                // Persist exactly like the save button, then restart
                // the service the same way it does.
                Prefs.save(MainActivity.this,
                        relayUrl.getText().toString().trim(),
                        newDeviceId,
                        deviceName.getText().toString().trim(),
                        newToken);
                deviceId.setText(newDeviceId);
                deviceToken.setText(newToken);
                stopService(new Intent(MainActivity.this, AgentService.class));
                startAgentService();
                pairStatus.setText("Подключено как " + newDeviceId);
                ui.postDelayed(() -> pairPanel.setVisibility(View.GONE), 5000);
            }

            @Override public void onError(String message) {
                pairStatus.setText("Ошибка сопряжения: " + message);
            }
        });
    }

    @Override protected void onDestroy() {
        if (pairing != null) pairing.stop();
        statusExec.shutdownNow();
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        inForeground = true;
        liveInstance = new java.lang.ref.WeakReference<>(this);
        refreshLoop();
        repair.resume();
        returnFromRepair();
    }

    @Override protected void onPause() {
        inForeground = false;
        if (liveInstance.get() == this) liveInstance.clear();
        repair.pause();
        // Do not keep scanning apps every second behind a newly opened screen.
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode,resultCode,data);
        repair.result(requestCode);
        returnFromRepair();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        // 0.3.6: if the service needs attention, opening TV Agent takes
        // the owner straight to the accessibility settings once per
        // build (see A11yAutoOpen). Runs before the repair dialog's
        // focus check; a successful launch pauses this activity, which
        // cancels the pending dialog offer via repair.pause().
        if (focused) repair.maybeAutoOpen();
        repair.focus(focused);
        if (focused) returnFromRepair();
    }

    private void returnFromRepair() {
        if (!repair.takeReturn()) return;
        org.tvagent.modules.home.HomeButton button = findViewById(R.id.homeButton);
        button.returnIfEnabled();
    }

    private void startAgentService() {
        Intent svc = new Intent(this, AgentService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);
    }

    // The current service state always wins over a historical update timeout.
    static int accessibilityHint(JSONObject health, JSONObject report, long now) {
        if (health == null || health.optBoolean("service_connected")) return 0;
        if (!health.optBoolean("secure_enabled")) return R.string.a11y_enable;
        if (report != null && "pending".equals(report.optString("status"))
                && report.optInt("for_version_code") == BuildConfig.VERSION_CODE
                && now - report.optLong("started_at") < 10_000) return R.string.a11y_wait;
        return R.string.a11y_reconnect;
    }

    private void refreshLoop() {
        ui.postDelayed(refresh, 2000);
        if (statusBusy) return;
        statusBusy = true;
        final Prefs p = Prefs.load(this);
        final String connStatus = AgentService.status;
        statusExec.execute(() -> {
            JSONObject caps = null;
            try { caps = Capabilities.collect(getApplicationContext()); }
            catch (Exception ignored) { }
            final JSONObject finalCaps = caps;
            final StringBuilder sb = new StringBuilder();
            sb.append("Соединение: ").append(connStatus).append('\n');
            sb.append("Relay: ").append(p.relayUrl).append('\n');
            sb.append("Устройство: ").append(p.deviceId).append(" / ").append(p.deviceName).append('\n');
            sb.append("Модель: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
              .append(", Android ").append(Build.VERSION.RELEASE)
              .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
            if (finalCaps != null) {
                JSONObject a11y = finalCaps.optJSONObject("a11y");
                if (a11y != null) {
                    sb.append(a11y.optBoolean("secure_enabled") ? "Разрешение есть" : "Нет разрешения")
                      .append(a11y.optBoolean("service_connected") ? " · служба подключена" : " · служба не подключена")
                      .append(a11y.optBoolean("control_ok") ? " · управление работает" : " · окно недоступно").append('\n');
                }
                sb.append("Запускаемых приложений: ").append(finalCaps.optJSONArray("launchable_apps") != null
                        ? finalCaps.optJSONArray("launchable_apps").length() : 0);
            }
            ui.post(() -> {
                statusBusy = false;
                if (isDestroyed() || isFinishing()) return;
                if (finalCaps != null) {
                    int hint = accessibilityHint(finalCaps.optJSONObject("a11y"),
                            finalCaps.optJSONObject("a11y_recovery"), System.currentTimeMillis());
                    TextView guidance = findViewById(R.id.a11yHint);
                    if (hint != 0) guidance.setText(hint);
                    guidance.setVisibility(hint == 0 ? View.GONE : View.VISIBLE);
                }
                statusText.setText(sb.toString());
                int pending = Prefs.pendingUpdateCode(MainActivity.this);
                if (pending > BuildConfig.VERSION_CODE) {
                    updateButton.setText("Установить обновление " + Prefs.pendingUpdateName(MainActivity.this));
                    updateButton.setVisibility(View.VISIBLE);
                } else {
                    updateButton.setVisibility(View.GONE);
                }
            });
        });
    }
}
