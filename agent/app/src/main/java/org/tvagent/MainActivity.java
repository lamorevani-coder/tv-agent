package org.tvagent;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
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

    private TextView statusText;
    private Button updateButton;
    private EditText relayUrl, deviceId, deviceName, deviceToken;
    private View pairPanel;
    private TextView pairCode, pairStatus;
    private ImageView pairQr;
    private Pairing pairing;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refresh = this::refreshLoop;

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
        findViewById(R.id.a11yButton).setOnClickListener(v ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        findViewById(R.id.pairButton).setOnClickListener(v -> startPairing());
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
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        inForeground = true;
        refreshLoop();
    }

    @Override protected void onPause() {
        inForeground = false;
        // Do not keep scanning apps every second behind a newly opened screen.
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    private void startAgentService() {
        Intent svc = new Intent(this, AgentService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(svc);
        else startService(svc);
    }

    private void refreshLoop() {
        ui.postDelayed(refresh, 1000);
        Prefs p = Prefs.load(this);
        StringBuilder sb = new StringBuilder();
        sb.append("Соединение: ").append(AgentService.status).append('\n');
        sb.append("Relay: ").append(p.relayUrl).append('\n');
        sb.append("Устройство: ").append(p.deviceId).append(" / ").append(p.deviceName).append('\n');
        sb.append("Модель: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
          .append(", Android ").append(Build.VERSION.RELEASE)
          .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n");
        try {
            JSONObject caps = Capabilities.collect(this);
            JSONObject a11y = caps.optJSONObject("a11y");
            if (a11y != null) {
                sb.append("Accessibility: разрешение ").append(a11y.optBoolean("secure_enabled") ? "есть" : "НЕТ")
                  .append(" · служба ").append(a11y.optBoolean("service_connected") ? "подключена" : "НЕ подключена")
                  .append(" · управление ").append(a11y.optBoolean("control_ok") ? "работает" : "НЕ работает").append('\n');
            } else {
                sb.append("Accessibility включён: ").append(caps.optBoolean("accessibility_enabled")).append('\n');
            }
            JSONObject rec = caps.optJSONObject("a11y_recovery");
            if (rec != null && !"recovered".equals(rec.optString("status"))) {
                sb.append("Восстановление после обновления: ").append(rec.optString("status")).append('\n');
            }
            sb.append("Запускаемых приложений: ").append(caps.optJSONArray("launchable_apps") != null
                    ? caps.getJSONArray("launchable_apps").length() : 0);
        } catch (Exception ignored) { }
        statusText.setText(sb.toString());
        int pending = Prefs.pendingUpdateCode(this);
        if (pending > BuildConfig.VERSION_CODE) {
            updateButton.setText("Установить обновление " + Prefs.pendingUpdateName(this));
            updateButton.setVisibility(View.VISIBLE);
        } else {
            updateButton.setVisibility(View.GONE);
        }
    }
}
