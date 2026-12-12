package com.blockblast.bot;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;

/**
 * Pop-up / Freeform window friendly main screen with ON/OFF toggle control,
 * floating popup window toggle, active-duration timer, and HyperOS anti-kill protection.
 */
public class MainActivity extends Activity implements BotState.Listener {

    private static final int REQ_POST_NOTIF = 101;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private TextView tvMainTimer;
    private TextView tvStatus;
    private TextView tvPhaseDetail;
    private LinearLayout permissionBanner;
    private TextView tvPermissionMessage;
    private Button btnEnableAccessibility;
    private LinearLayout hyperOsBanner;
    private Button btnBatteryUnrestricted;
    private Button btnAutostartSettings;
    private Button btnToggleBot;
    private Button btnToggleOverlay;
    private Button btnSpeedProfile;
    private Button btnRecalibrate;
    private TextView tvCalStatus;
    private TextView tvRound;
    private TextView tvCombo;
    private TextView tvScore;
    private TextView tvOcc;
    private TextView tvLog;
    private ScrollView scrollLog;

    private final Runnable mainTimerTick = new Runnable() {
        @Override
        public void run() {
            updateMainTimerOnly();
            if (BotState.isRunning()) {
                uiHandler.postDelayed(this, 1000L);
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        File logDir = getExternalFilesDir(null);
        if (logDir == null) logDir = getFilesDir();
        BotState.initLogFile(logDir);

        tvMainTimer = findViewById(R.id.tvMainTimer);
        tvStatus = findViewById(R.id.tvStatus);
        tvPhaseDetail = findViewById(R.id.tvPhaseDetail);
        permissionBanner = findViewById(R.id.permissionBanner);
        tvPermissionMessage = findViewById(R.id.tvPermissionMessage);
        btnEnableAccessibility = findViewById(R.id.btnEnableAccessibility);
        hyperOsBanner = findViewById(R.id.hyperOsBanner);
        btnBatteryUnrestricted = findViewById(R.id.btnBatteryUnrestricted);
        btnAutostartSettings = findViewById(R.id.btnAutostartSettings);
        btnToggleBot = findViewById(R.id.btnToggleBot);
        btnToggleOverlay = findViewById(R.id.btnToggleOverlay);
        btnSpeedProfile = findViewById(R.id.btnSpeedProfile);
        btnRecalibrate = findViewById(R.id.btnRecalibrate);
        tvCalStatus = findViewById(R.id.tvCalStatus);
        tvRound = findViewById(R.id.tvRound);
        tvCombo = findViewById(R.id.tvCombo);
        tvScore = findViewById(R.id.tvScore);
        tvOcc = findViewById(R.id.tvOcc);
        tvLog = findViewById(R.id.tvLog);
        scrollLog = findViewById(R.id.scrollLog);

        btnEnableAccessibility.setOnClickListener(v -> openAccessibilitySettings());
        btnBatteryUnrestricted.setOnClickListener(v -> requestBatteryExemption());
        btnAutostartSettings.setOnClickListener(v -> openHyperOsAutostartOrAppInfo());

        btnToggleBot.setOnClickListener(v -> {
            BlockBlastAccessibilityService svc = BlockBlastAccessibilityService.getInstance();
            if (svc == null) {
                if (isAccessibilityEnabledInSettings()) {
                    Toast.makeText(this, "Servis bağlantısı kopmuş — Erişilebilirlikten kapatıp tekrar açın", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "Önce Erişilebilirlik iznini açın", Toast.LENGTH_SHORT).show();
                }
                openAccessibilitySettings();
                return;
            }
            svc.toggleBot("ON/OFF düğmesinden kapatıldı");
        });

        btnToggleOverlay.setOnClickListener(v -> {
            BlockBlastAccessibilityService svc = BlockBlastAccessibilityService.getInstance();
            if (svc == null) {
                Toast.makeText(this, "Önce Erişilebilirlik iznini açın", Toast.LENGTH_SHORT).show();
                openAccessibilitySettings();
                return;
            }
            svc.toggleOverlay();
        });

        if (btnSpeedProfile != null) {
            btnSpeedProfile.setOnClickListener(v -> {
                BlockBlastAccessibilityService svc = BlockBlastAccessibilityService.getInstance();
                if (svc != null) {
                    svc.cycleSpeedProfile();
                } else {
                    Toast.makeText(this, "Önce Erişilebilirlik iznini açın", Toast.LENGTH_SHORT).show();
                }
            });
        }

        if (btnRecalibrate != null) {
            btnRecalibrate.setOnClickListener(v -> {
                CalibrationStore.clearAll(this);
                BlockBlastAccessibilityService svc = BlockBlastAccessibilityService.getInstance();
                if (svc != null) {
                    svc.resetCalibration();
                }
                BotState.setCalibrationSummary("Sıfırlandı (sonraki karede otomatik)");
                Toast.makeText(this, "Kalibrasyon sıfırlandı — oyunu açıp Başlat'a basın", Toast.LENGTH_SHORT).show();
            });
        }

        // Only show Xiaomi/HyperOS Autostart button on Xiaomi/Redmi/POCO devices
        if (btnAutostartSettings != null && !isXiaomiDevice()) {
            btnAutostartSettings.setVisibility(View.GONE);
        }

        requestNotificationPermissionIfNeeded();
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[] {"android.permission.POST_NOTIFICATIONS"}, REQ_POST_NOTIF);
                }
            } catch (Throwable ignored) {}
        }
    }

    private void openAccessibilitySettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "Erişilebilirlik ayarları açılamadı", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isXiaomiDevice() {
        String m = (Build.MANUFACTURER != null) ? Build.MANUFACTURER.toLowerCase(java.util.Locale.US) : "";
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco");
    }

    private boolean isIgnoringBatteryOptimizations() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void requestBatteryExemption() {
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
            return;
        } catch (Throwable ignored) {}
        try {
            Intent fallback = new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(fallback);
        } catch (Throwable e) {
            openAppDetailsSettings();
        }
    }

    private void openHyperOsAutostartOrAppInfo() {
        Intent[] candidates = new Intent[] {
            new Intent().setComponent(new ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity")),
            new Intent().setComponent(new ComponentName(
                    "com.miui.powerkeeper",
                    "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                    .putExtra("package_name", getPackageName())
                    .putExtra("package_label", getString(R.string.app_name))
        };
        for (Intent intent : candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(intent);
                return;
            } catch (Throwable ignored) {}
        }
        openAppDetailsSettings();
    }

    private void openAppDetailsSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable e) {
            Toast.makeText(this, "Uygulama ayarları açılamadı", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean isAccessibilityEnabledInSettings() {
        try {
            String enabled = Settings.Secure.getString(
                    getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(enabled)) return false;
            ComponentName expected = new ComponentName(this, BlockBlastAccessibilityService.class);
            String fullFlat = expected.flattenToString();
            String shortFlat = expected.flattenToShortString();
            TextUtils.SimpleStringSplitter splitter = new TextUtils.SimpleStringSplitter(':');
            splitter.setString(enabled);
            while (splitter.hasNext()) {
                String item = splitter.next();
                if (fullFlat.equalsIgnoreCase(item) || shortFlat.equalsIgnoreCase(item)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        BotState.addListener(this);
        refreshUi();
    }

    @Override
    protected void onPause() {
        uiHandler.removeCallbacks(mainTimerTick);
        BotState.removeListener(this);
        super.onPause();
    }

    private void updateMainTimerOnly() {
        if (tvMainTimer == null) return;
        tvMainTimer.setText(BotState.getFormattedElapsedTime());
        tvMainTimer.setTextColor(Color.parseColor(BotState.isRunning() ? "#4ADE80" : "#94A3B8"));
    }

    @Override
    public void onStateChanged() {
        runOnUiThread(this::refreshUi);
    }

    private void refreshUi() {
        BlockBlastAccessibilityService svc = BlockBlastAccessibilityService.getInstance();
        boolean connected = (svc != null) && BotState.isServiceConnected();
        boolean enabledInSettings = !connected && isAccessibilityEnabledInSettings();
        boolean batteryExempt = isIgnoringBatteryOptimizations();
        boolean running = BotState.isRunning();
        boolean overlayOn = BotState.isOverlayVisible();
        BotState.Phase phase = BotState.getPhase();

        permissionBanner.setVisibility(connected ? View.GONE : View.VISIBLE);
        if (!connected) {
            if (enabledInSettings) {
                tvPermissionMessage.setText(
                        "Erişilebilirlik ayarda açık görünüyor ancak HyperOS arka planda servisi kapattı. "
                                + "Önce aşağıdan Pil Kısıtlamasını kaldırın, sonra Erişilebilirlikten kapatıp tekrar açın.");
                tvPermissionMessage.setTextColor(Color.parseColor("#FB923C"));
            } else {
                tvPermissionMessage.setText(
                        "Botun ekranı okuyup blok yerleştirmesi ve yüzen popup açması için Erişilebilirlik iznini açın.");
                tvPermissionMessage.setTextColor(Color.parseColor("#FBBF24"));
            }
        }

        if (hyperOsBanner != null) {
            hyperOsBanner.setVisibility(batteryExempt ? View.GONE : View.VISIBLE);
        }

        btnToggleBot.setEnabled(connected);
        btnToggleBot.setAlpha(connected ? 1.0f : 0.45f);
        btnToggleBot.setBackgroundResource(running ? R.drawable.bg_toggle_on : R.drawable.bg_toggle_off);
        btnToggleBot.setText(running ? R.string.btn_toggle_on : R.string.btn_toggle_off);

        btnToggleOverlay.setEnabled(connected);
        btnToggleOverlay.setAlpha(connected ? 1.0f : 0.45f);
        btnToggleOverlay.setText(overlayOn ? R.string.btn_overlay_hide : R.string.btn_overlay_show);

        if (!connected) {
            tvStatus.setText(enabledInSettings ? "REBIND" : "NO SERVICE");
            tvStatus.setTextColor(Color.parseColor(enabledInSettings ? "#FB923C" : "#FBBF24"));
            tvPhaseDetail.setText(enabledInSettings
                    ? "STOPPED: Ayarlardan servisi kapatıp tekrar açın"
                    : "STOPPED: Erişilebilirlik izni gerekli");
            tvPhaseDetail.setTextColor(Color.parseColor(enabledInSettings ? "#FB923C" : "#FBBF24"));
        } else {
            tvStatus.setText(running ? "ON • " + phase.name() : "OFF");
            tvPhaseDetail.setText(BotState.getPhaseLine());
            if (phase == BotState.Phase.STOPPED) {
                tvStatus.setTextColor(Color.parseColor("#F87171"));
                tvPhaseDetail.setTextColor(Color.parseColor("#F87171"));
            } else if (phase == BotState.Phase.REPLANNING) {
                tvStatus.setTextColor(Color.parseColor("#FBBF24"));
                tvPhaseDetail.setTextColor(Color.parseColor("#FBBF24"));
            } else if (running) {
                tvStatus.setTextColor(Color.parseColor("#4ADE80"));
                tvPhaseDetail.setTextColor(Color.parseColor("#38BDF8"));
            } else {
                tvStatus.setTextColor(Color.parseColor("#E2E8F0"));
                tvPhaseDetail.setTextColor(Color.parseColor("#94A3B8"));
            }
        }

        updateMainTimerOnly();
        uiHandler.removeCallbacks(mainTimerTick);
        if (running) {
            uiHandler.postDelayed(mainTimerTick, 1000L);
        }

        tvRound.setText(String.valueOf(BotState.getRound()));
        tvCombo.setText(String.valueOf(BotState.getCombo()));
        tvScore.setText(String.valueOf(BotState.getEstScore()));
        tvOcc.setText(BotState.getBoardOcc() + "/64");

        if (btnSpeedProfile != null) {
            btnSpeedProfile.setText("Hız: " + BotState.getSpeedProfileLabel());
        }
        if (tvCalStatus != null) {
            tvCalStatus.setText("Kalibrasyon: " + BotState.getCalibrationSummary());
        }

        tvLog.setText(BotState.getLogText());
        scrollLog.post(() -> scrollLog.fullScroll(View.FOCUS_DOWN));
    }
}
