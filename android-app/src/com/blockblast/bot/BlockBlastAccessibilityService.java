package com.blockblast.bot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Button;
import android.widget.TextView;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Self-healing Block Blast v3 AccessibilityService:
 * - Android 14-16 / HyperOS-safe lifecycle (onUnbind cleanup, safe notifications, lazy capture executor)
 * - Atomic single-stroke GestureDescription with adaptive 2-stage fallback (eliminates continueStroke cancels)
 * - Adaptive takeScreenshot() rate-limit handling (up to 1150ms) + fast 1-frame intermediate verification
 * - Draggable floating ON/OFF toggle popup window (TYPE_ACCESSIBILITY_OVERLAY)
 * - Full v3 libtask.so-aware bitboard solver with sliding 3-move combo & movesSinceClear tracking
 */
public class BlockBlastAccessibilityService extends AccessibilityService {

    private static final String NOTIF_CHANNEL_ID = "bb_bot_service_channel";
    private static final int NOTIF_ID = 4201;

    private static final int MAX_NOT_VISIBLE_RETRIES = 6;
    private static final int MAX_TRAY_RETRIES = 6;
    private static final int MAX_NO_MOVE_RETRIES = 4;
    private static final int MAX_VERIFY_FAILS = 6;
    private static final int MAX_CAPTURE_FAILS = 5;
    private static final int MAX_CONSECUTIVE_ERRORS = 5;

    private static final long GESTURE_TIMEOUT_MS = 2600L;
    private static final long CAPTURE_TIMEOUT_MS = 4500L;
    private static final long WATCHDOG_TIMEOUT_MS = 22000L;

    private static volatile BlockBlastAccessibilityService instance;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object executorLock = new Object();
    private ExecutorService captureExecutor = null;

    private volatile boolean stopRequested = false;
    private volatile Thread workerThread = null;
    private volatile Thread watchdogThread = null;
    private volatile long lastCaptureElapsedMs = 0L;
    private volatile long adaptiveMinCaptureMs = 220L;
    private volatile int cleanCaptureStreak = 0;
    private volatile long lastHeartbeatMs = 0L;
    private volatile long lastToggleMs = 0L;

    // Adaptive drag mode: default single atomic stroke (safe on Android 16 / HyperOS)
    private volatile boolean useTwoStageDrag = false;
    private volatile DeviceCalibration activeCalibration = null;
    private final SyncMonitor syncMonitor = new SyncMonitor(SyncMonitor.SpeedProfile.BALANCED);

    // Reusable ping-pong pixel buffers (prevents ~27MB GC churn per screenshot)
    private int[] pixelBufA = null;
    private int[] pixelBufB = null;
    private boolean nextUseBufA = true;

    // WakeLock & notification state
    private PowerManager.WakeLock wakeLock = null;
    private NotificationManager notificationManager = null;
    private volatile boolean foregroundActive = false;
    private volatile boolean notificationPosted = false;

    // Floating ON/OFF popup window (TYPE_ACCESSIBILITY_OVERLAY)
    private WindowManager windowManager;
    private View overlayView;
    private WindowManager.LayoutParams overlayParams;
    private TextView tvMiniInfo;
    private TextView tvMiniTimer;
    private TextView tvMiniPhase;
    private Button btnMiniToggle;

    private final Runnable overlayTimerTick = new Runnable() {
        @Override
        public void run() {
            updateOverlayTimerOnly();
            if (overlayView != null && BotState.isRunning()) {
                mainHandler.postDelayed(this, 1000L);
            }
        }
    };

    private final BotState.Listener overlayStateListener = () -> mainHandler.post(this::refreshOverlayUi);

    public void cycleSpeedProfile() {
        SyncMonitor.SpeedProfile[] vals = SyncMonitor.SpeedProfile.values();
        int next = (syncMonitor.getTargetProfile().ordinal() + 1) % vals.length;
        syncMonitor.setTargetProfile(vals[next]);
        BotState.setSpeedProfileLabel(vals[next].label);
        BotState.log("[SPEED] Hedef hız profili: " + vals[next].label);
    }

    public void resetCalibration() {
        activeCalibration = null;
        BotState.log("[CAL] Kalibrasyon önbelleği temizlendi");
    }

    private DeviceCalibration ensureCalibration(Frame f) {
        if (f == null) return null;
        DeviceCalibration cur = activeCalibration;
        if (cur != null && cur.screenW == f.w && cur.screenH == f.h) {
            return cur;
        }
        DeviceCalibration stored = CalibrationStore.load(this, f.w, f.h);
        if (stored != null) {
            activeCalibration = stored;
            BotState.setCalibrationSummary(stored.summaryLabel());
            BotState.log("[CAL] Kayıtlı profil yüklendi: " + stored.summaryLabel());
            return stored;
        }
        try {
            setPhase(BotState.Phase.CALIBRATING, "Ekran otomatik kalibre ediliyor...");
            DeviceCalibration fresh = DeviceCalibration.calibrateFromFrame(f.pixels, f.w, f.h);
            activeCalibration = fresh;
            CalibrationStore.save(this, fresh);
            BotState.setCalibrationSummary(fresh.summaryLabel());
            BotState.log("[CAL] Otomatik kalibrasyon başarılı: " + fresh.summaryLabel());
            return fresh;
        } catch (Throwable t) {
            BotState.log("[CAL] Bekleniyor: " + t.getMessage());
            return null;
        }
    }

    private static boolean isPieceStillInTray(List<BlockBlastSolver.Piece> tray, BlockBlastSolver.Piece target, double cellSize) {
        if (tray == null || target == null) return false;
        double tol = Math.max(35.0, cellSize * 0.55);
        for (BlockBlastSolver.Piece p : tray) {
            if (p.shapeKey.equals(target.shapeKey)
                    && Math.abs(p.cx - target.cx) <= tol
                    && Math.abs(p.cy - target.cy) <= tol) {
                return true;
            }
        }
        return false;
    }

    public static BlockBlastAccessibilityService getInstance() {
        return instance;
    }

    private ExecutorService getCaptureExecutor() {
        synchronized (executorLock) {
            if (captureExecutor == null || captureExecutor.isShutdown() || captureExecutor.isTerminated()) {
                captureExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "BBCaptureWorker");
                    t.setDaemon(true);
                    return t;
                });
            }
            return captureExecutor;
        }
    }

    private void shutdownCaptureExecutor() {
        synchronized (executorLock) {
            if (captureExecutor != null) {
                try {
                    captureExecutor.shutdownNow();
                } catch (Throwable ignored) {}
                captureExecutor = null;
            }
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        notificationManager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        ensureNotificationChannel();
        getCaptureExecutor();

        File logDir = getExternalFilesDir(null);
        if (logDir == null) logDir = getFilesDir();
        BotState.initLogFile(logDir);

        BotState.addListener(overlayStateListener);
        BotState.setServiceConnected(true);
        BotState.setSpeedProfileLabel(syncMonitor.getCurrentProfile().label);
        startForegroundKeepAlive("OFF • Hazır (Servis aktif)");
        BotState.log("Servis bağlandı (v4.0 Evrensel + HyperOS koruması aktif). Popup pencere hazır.");

        // Short delay lets system_server finish accessibility bind handshake before attaching overlay
        mainHandler.postDelayed(() -> {
            if (instance == this) {
                showOverlay();
            }
        }, 250L);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Keep AccessibilityService & floating popup alive even if MainActivity is swiped from Recents
        if (instance == this) {
            startForegroundKeepAlive(BotState.isRunning()
                    ? String.format(Locale.US, "R%d C%d • %s",
                        BotState.getRound(), BotState.getCombo(), BotState.getPhaseLine())
                    : "OFF • Hazır (Servis aktif)");
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // On-demand bot controlled by ON/OFF toggle.
    }

    @Override
    public void onInterrupt() {
        if (instance == this) {
            stopBot("Erişilebilirlik servisi kesintiye uğradı");
        }
    }

    @Override
    public boolean onUnbind(Intent intent) {
        cleanupService("Erişilebilirlik bağlantısı kesildi");
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        cleanupService("Erişilebilirlik servisi kapatıldı");
        super.onDestroy();
    }

    private void cleanupService(String reason) {
        boolean isCurrent = (instance == this);
        if (isCurrent) {
            stopBot(reason);
        } else {
            stopRequested = true;
        }
        hideOverlayImmediate();
        releaseWakeLock();
        stopNotificationSafe();
        BotState.removeListener(overlayStateListener);
        shutdownCaptureExecutor();
        pixelBufA = null;
        pixelBufB = null;
        if (isCurrent) {
            instance = null;
            BotState.setOverlayVisible(false);
            BotState.setServiceConnected(false);
        }
    }

    private void ensureNotificationChannel() {
        if (notificationManager == null) return;
        try {
            NotificationChannel ch = new NotificationChannel(
                    NOTIF_CHANNEL_ID,
                    "Block Blast Bot",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setDescription("Block Blast Bot erişilebilirlik koruma bildirimi");
            ch.setShowBadge(false);
            notificationManager.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    private Notification buildNotification(String text) {
        Intent launchIntent = new Intent(this, MainActivity.class);
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(
                this, 0, launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
        return new Notification.Builder(this, NOTIF_CHANNEL_ID)
                .setContentTitle("Block Blast Bot v3.2")
                .setContentText(text)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    /**
     * Keeps the AccessibilityService elevated at Foreground Service priority while connected
     * so Xiaomi HyperOS PowerKeeper does not kill the process in the background.
     * Safe on Android 11-16 at targetSdkVersion=30, with graceful fallback if blocked.
     */
    private void startForegroundKeepAlive(String text) {
        try {
            Notification notif = buildNotification(text);
            if (!foregroundActive) {
                startForeground(NOTIF_ID, notif);
                foregroundActive = true;
                notificationPosted = true;
            } else if (notificationManager != null) {
                notificationManager.notify(NOTIF_ID, notif);
                notificationPosted = true;
            }
        } catch (Throwable t) {
            BotState.log("[WARN] Foreground koruma fallback: " + t.getClass().getSimpleName());
            try {
                if (notificationManager != null && notificationManager.areNotificationsEnabled()) {
                    notificationManager.notify(NOTIF_ID, buildNotification(text));
                    notificationPosted = true;
                }
            } catch (Throwable ignored) {}
        }
    }

    private void updateNotificationSafe(String text) {
        if (!notificationPosted || notificationManager == null) return;
        try {
            notificationManager.notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable ignored) {}
    }

    private void stopNotificationSafe() {
        if (foregroundActive) {
            foregroundActive = false;
            try {
                stopForeground(true);
            } catch (Throwable ignored) {}
        }
        if (notificationPosted && notificationManager != null) {
            notificationPosted = false;
            try {
                notificationManager.cancel(NOTIF_ID);
            } catch (Throwable ignored) {}
        }
    }

    private synchronized void acquireOrRenewWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlockBlastBot:WorkerLock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null) {
                wakeLock.acquire(10L * 60L * 1000L);
            }
        } catch (Throwable t) {
            BotState.log("[WARN] WakeLock alınamadı: " + t.getMessage());
        }
    }

    private synchronized void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Throwable ignored) {}
    }

    private void touchHeartbeat() {
        lastHeartbeatMs = SystemClock.elapsedRealtime();
    }

    private void setPhase(BotState.Phase phase, String detail) {
        touchHeartbeat();
        BotState.setPhase(phase, detail);
        if (notificationPosted) {
            updateNotificationSafe(String.format(Locale.US, "R%d C%d • %s",
                    BotState.getRound(), BotState.getCombo(), BotState.getPhaseLine()));
        }
    }

    public synchronized void toggleBot(String stopReason) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastToggleMs < 350L) return;
        lastToggleMs = now;
        if (BotState.isRunning()) {
            stopBot(stopReason != null ? stopReason : "OFF konumuna alındı");
        } else {
            startBot();
        }
    }

    public synchronized void startBot() {
        if (BotState.isRunning()) return;
        stopRequested = false;
        useTwoStageDrag = false;
        BotState.resetStats();
        BotState.setRunningStarted();
        BotState.log("Bot ON (v3.2 Grandmaster motor aktif).");

        touchHeartbeat();
        acquireOrRenewWakeLock();
        startForegroundKeepAlive("ON • WAITING_STABLE • Başlatılıyor...");

        Thread w = new Thread(this::botLoopSafe, "BlockBlastBotWorker");
        workerThread = w;
        w.start();

        Thread wd = new Thread(this::watchdogLoop, "BlockBlastBotWatchdog");
        wd.setDaemon(true);
        watchdogThread = wd;
        wd.start();
    }

    public synchronized void stopBot(String reason) {
        stopRequested = true;
        Thread w = workerThread;
        if (w != null) {
            w.interrupt();
        }
        Thread wd = watchdogThread;
        if (wd != null) {
            wd.interrupt();
        }
        if (BotState.isRunning()) {
            BotState.setStopped(reason != null ? reason : "Kullanıcı tarafından durduruldu");
        }
        releaseWakeLock();
        // Keep Foreground Service alive while AccessibilityService remains connected!
        updateNotificationSafe("OFF • Hazır (Servis aktif)");
    }

    private void watchdogLoop() {
        while (!stopRequested && BotState.isRunning()) {
            try {
                Thread.sleep(2000L);
            } catch (InterruptedException e) {
                return;
            }
            if (stopRequested || !BotState.isRunning()) return;
            long idleMs = SystemClock.elapsedRealtime() - lastHeartbeatMs;
            if (idleMs > WATCHDOG_TIMEOUT_MS) {
                String stuckPhase = BotState.getPhaseLine();
                BotState.log("[WATCHDOG] " + (idleMs / 1000) + "s ilerleme yok (" + stuckPhase + ") -> worker uyarılıyor");
                Thread w = workerThread;
                if (w != null) {
                    w.interrupt();
                }
                try {
                    Thread.sleep(3000L);
                } catch (InterruptedException e) {
                    return;
                }
                if (!stopRequested && BotState.isRunning()
                        && (SystemClock.elapsedRealtime() - lastHeartbeatMs) > WATCHDOG_TIMEOUT_MS) {
                    stopBot("Watchdog zaman aşımı (" + stuckPhase + ")");
                    return;
                }
            }
        }
    }

    public void toggleOverlay() {
        mainHandler.post(() -> {
            if (overlayView != null) {
                hideOverlay();
            } else {
                showOverlay();
            }
        });
    }

    public void showOverlayIfHidden() {
        mainHandler.post(() -> {
            if (overlayView == null) {
                showOverlay();
            }
        });
    }

    private void showOverlay() {
        if (overlayView != null || windowManager == null) return;
        try {
            LayoutInflater inflater = LayoutInflater.from(this);
            overlayView = inflater.inflate(R.layout.overlay_mini, null);
            UiFonts.applyTree(this, overlayView);

            overlayParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
            );
            overlayParams.gravity = Gravity.TOP | Gravity.END;
            overlayParams.x = 24;
            overlayParams.y = 90;

            View overlayRoot = overlayView.findViewById(R.id.overlayRoot);
            View overlayHeader = overlayView.findViewById(R.id.overlayHeader);
            tvMiniInfo = overlayView.findViewById(R.id.tvMiniInfo);
            tvMiniTimer = overlayView.findViewById(R.id.tvMiniTimer);
            tvMiniPhase = overlayView.findViewById(R.id.tvMiniPhase);
            btnMiniToggle = overlayView.findViewById(R.id.btnMiniToggle);
            TextView btnMiniClose = overlayView.findViewById(R.id.btnMiniClose);

            btnMiniToggle.setOnClickListener(v -> toggleBot("Popup ON/OFF düğmesiyle kapatıldı"));
            btnMiniClose.setOnClickListener(v -> hideOverlay());

            View.OnTouchListener dragListener = new View.OnTouchListener() {
                private int startX, startY;
                private float touchX, touchY;

                @Override
                public boolean onTouch(View v, MotionEvent event) {
                    if (overlayParams == null || overlayView == null || windowManager == null) return false;
                    switch (event.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                            startX = overlayParams.x;
                            startY = overlayParams.y;
                            touchX = event.getRawX();
                            touchY = event.getRawY();
                            return true;
                        case MotionEvent.ACTION_MOVE:
                            DisplayMetrics dm = getResources().getDisplayMetrics();
                            int maxX = Math.max(100, dm.widthPixels - Math.max(overlayView.getWidth(), 160));
                            int maxY = Math.max(100, dm.heightPixels - Math.max(overlayView.getHeight(), 120));
                            int nx = startX - Math.round(event.getRawX() - touchX);
                            int ny = startY + Math.round(event.getRawY() - touchY);
                            overlayParams.x = Math.max(8, Math.min(maxX, nx));
                            overlayParams.y = Math.max(24, Math.min(maxY, ny));
                            try {
                                windowManager.updateViewLayout(overlayView, overlayParams);
                            } catch (Throwable ignored) {}
                            return true;
                    }
                    return false;
                }
            };
            if (overlayRoot != null) overlayRoot.setOnTouchListener(dragListener);
            if (overlayHeader != null) overlayHeader.setOnTouchListener(dragListener);
            tvMiniInfo.setOnTouchListener(dragListener);
            if (tvMiniTimer != null) tvMiniTimer.setOnTouchListener(dragListener);
            tvMiniPhase.setOnTouchListener(dragListener);

            windowManager.addView(overlayView, overlayParams);
            BotState.setOverlayVisible(true);
            refreshOverlayUi();
        } catch (Throwable e) {
            overlayView = null;
            BotState.log("Yüzen popup açılamadı: " + e.getMessage());
        }
    }

    private void hideOverlay() {
        hideOverlayImmediate();
        BotState.setOverlayVisible(false);
    }

    private void hideOverlayImmediate() {
        mainHandler.removeCallbacks(overlayTimerTick);
        View v = overlayView;
        overlayView = null;
        tvMiniInfo = null;
        tvMiniTimer = null;
        tvMiniPhase = null;
        btnMiniToggle = null;
        if (v != null && windowManager != null) {
            try {
                windowManager.removeView(v);
            } catch (Throwable ignored) {}
        }
    }

    private void updateOverlayTimerOnly() {
        TextView tv = tvMiniTimer;
        if (tv == null) return;
        tv.setText(BotState.getFormattedElapsedTime());
        tv.setTextColor(Color.parseColor(BotState.isRunning() ? "#E8EAED" : "#9AA0A6"));
    }

    private void refreshOverlayUi() {
        if (overlayView == null) return;
        boolean running = BotState.isRunning();
        BotState.Phase p = BotState.getPhase();
        if (tvMiniInfo != null) {
            tvMiniInfo.setText(String.format(Locale.US, "R%d · C%d · %d",
                    BotState.getRound(), BotState.getCombo(), BotState.getEstScore()));
        }
        updateOverlayTimerOnly();
        mainHandler.removeCallbacks(overlayTimerTick);
        if (running) {
            mainHandler.postDelayed(overlayTimerTick, 1000L);
        }
        if (tvMiniPhase != null) {
            tvMiniPhase.setText(BotState.getPhaseLine());
            if (p == BotState.Phase.STOPPED) {
                tvMiniPhase.setTextColor(Color.parseColor("#F28B82"));
            } else if (running) {
                tvMiniPhase.setTextColor(Color.parseColor("#81C995"));
            } else {
                tvMiniPhase.setTextColor(Color.parseColor("#9AA0A6"));
            }
        }
        if (btnMiniToggle != null) {
            btnMiniToggle.setBackgroundResource(running ? R.drawable.bg_toggle_on : R.drawable.bg_toggle_off);
            btnMiniToggle.setText(running ? R.string.btn_mini_on : R.string.btn_mini_off);
        }
    }

    private static final class Frame {
        final int[] pixels;
        final int w;
        final int h;

        Frame(int[] pixels, int w, int h) {
            this.pixels = pixels;
            this.w = w;
            this.h = h;
        }
    }

    private static final class StableFrame {
        final Frame frame;
        final DeviceCalibration cal;
        final boolean visible;
        final BoardVision.BoardReadResult boardRes;
        final boolean settled;

        StableFrame(Frame frame, DeviceCalibration cal, boolean visible,
                    BoardVision.BoardReadResult boardRes, boolean settled) {
            this.frame = frame;
            this.cal = cal;
            this.visible = visible;
            this.boardRes = boardRes;
            this.settled = settled;
        }
    }

    private enum DragStatus {
        OK,
        CANCELLED,
        TIMEOUT,
        DISPATCH_FAILED,
        STOPPED
    }

    private int[] acquirePixelBuffer(int needed) {
        int[] buf;
        if (nextUseBufA) {
            if (pixelBufA == null || pixelBufA.length != needed) {
                pixelBufA = new int[needed];
            }
            buf = pixelBufA;
        } else {
            if (pixelBufB == null || pixelBufB.length != needed) {
                pixelBufB = new int[needed];
            }
            buf = pixelBufB;
        }
        nextUseBufA = !nextUseBufA;
        return buf;
    }

    private boolean sleepInterruptible(long ms) {
        if (ms <= 0) return !stopRequested;
        long end = SystemClock.elapsedRealtime() + ms;
        while (!stopRequested) {
            long rem = end - SystemClock.elapsedRealtime();
            if (rem <= 0) return true;
            try {
                Thread.sleep(Math.min(rem, 80L));
            } catch (InterruptedException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Captures a single screen frame into a reusable ping-pong buffer.
     * Adapts automatically to Android 11-16 takeScreenshot() rate limits (up to 1150ms).
     */
    private Frame captureFrame() {
        for (int attempt = 0; attempt < 6; attempt++) {
            if (stopRequested) return null;

            long sinceLast = SystemClock.elapsedRealtime() - lastCaptureElapsedMs;
            long minGap = adaptiveMinCaptureMs;
            if (sinceLast < minGap) {
                if (!sleepInterruptible(minGap - sinceLast)) return null;
            }
            if (stopRequested) return null;

            CountDownLatch latch = new CountDownLatch(1);
            AtomicBoolean timedOut = new AtomicBoolean(false);
            AtomicReference<Frame> frameRef = new AtomicReference<>(null);
            AtomicInteger errRef = new AtomicInteger(0);

            lastCaptureElapsedMs = SystemClock.elapsedRealtime();
            touchHeartbeat();

            try {
                ExecutorService exec = getCaptureExecutor();
                takeScreenshot(Display.DEFAULT_DISPLAY, exec, new TakeScreenshotCallback() {
                    @Override
                    public void onSuccess(ScreenshotResult screenshot) {
                        HardwareBuffer hb = null;
                        Bitmap hwBmp = null;
                        Bitmap swBmp = null;
                        try {
                            hb = screenshot.getHardwareBuffer();
                            if (timedOut.get() || stopRequested) {
                                return;
                            }
                            ColorSpace cs = screenshot.getColorSpace();
                            hwBmp = Bitmap.wrapHardwareBuffer(hb, cs);
                            if (hwBmp != null && !timedOut.get() && !stopRequested) {
                                swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false);
                                if (swBmp != null && !timedOut.get() && !stopRequested) {
                                    int w = swBmp.getWidth();
                                    int h = swBmp.getHeight();
                                    int[] buf = acquirePixelBuffer(w * h);
                                    swBmp.getPixels(buf, 0, w, 0, 0, w, h);
                                    frameRef.set(new Frame(buf, w, h));
                                }
                            }
                        } catch (Throwable t) {
                            errRef.set(-1);
                        } finally {
                            if (swBmp != null) {
                                try { swBmp.recycle(); } catch (Throwable ignored) {}
                            }
                            if (hwBmp != null) {
                                try { hwBmp.recycle(); } catch (Throwable ignored) {}
                            }
                            if (hb != null) {
                                try { hb.close(); } catch (Throwable ignored) {}
                            }
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onFailure(int errorCode) {
                        errRef.set(errorCode);
                        latch.countDown();
                    }
                });
            } catch (Throwable t) {
                errRef.set(-2);
                latch.countDown();
            }

            boolean completed;
            try {
                completed = latch.await(CAPTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                timedOut.set(true);
                return null;
            }
            if (!completed) {
                timedOut.set(true);
                BotState.log("[CAPTURE TIMEOUT] attempt=" + (attempt + 1));
                if (!sleepInterruptible(350L)) return null;
                continue;
            }

            Frame f = frameRef.get();
            if (f != null) {
                touchHeartbeat();
                cleanCaptureStreak++;
                if (cleanCaptureStreak >= 12 && adaptiveMinCaptureMs > 220L) {
                    adaptiveMinCaptureMs = Math.max(220L, adaptiveMinCaptureMs - 30L);
                    cleanCaptureStreak = 0;
                }
                return f;
            }

            cleanCaptureStreak = 0;
            int err = errRef.get();
            if (err == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                long prevInterval = adaptiveMinCaptureMs;
                adaptiveMinCaptureMs = Math.min(1150L, Math.max(400L, adaptiveMinCaptureMs + 150L));
                if (adaptiveMinCaptureMs != prevInterval) {
                    BotState.log("[CAPTURE] Sistem hız limiti -> aralık " + adaptiveMinCaptureMs + "ms");
                }
                if (!sleepInterruptible(Math.min(500L, adaptiveMinCaptureMs))) return null;
            } else {
                BotState.log("[CAPTURE ERR=" + err + "] retry " + (attempt + 1) + "/6");
                if (!sleepInterruptible(350L + 150L * attempt)) return null;
            }
        }
        return null;
    }

    /**
     * Waits until consecutive frames show negligible pixel change in the board
     * (and optionally tray) ROI AND no transient overlay/text contamination.
     */
    private StableFrame waitForStableFrame(BotState.Phase displayPhase, String label,
                                           boolean requireTrayStable, int requiredStablePairs,
                                           long maxWaitMs) {
        setPhase(displayPhase, label);
        long deadline = SystemClock.elapsedRealtime() + maxWaitMs;

        Frame prev = captureFrame();
        if (prev == null || stopRequested) return null;
        DeviceCalibration cal = ensureCalibration(prev);
        if (cal == null) {
            return new StableFrame(prev, null, false, null, false);
        }

        int stableStreak = 0;
        Frame lastFrame = prev;
        boolean lastVis = BoardVision.isBoardVisible(prev.pixels, prev.w, prev.h, cal);
        BoardVision.BoardReadResult lastBoard =
                lastVis ? BoardVision.readBoardDetailed(prev.pixels, prev.w, prev.h, cal) : null;

        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            Frame curr = captureFrame();
            if (curr == null || stopRequested) return null;
            if (curr.w != cal.screenW || curr.h != cal.screenH) {
                cal = ensureCalibration(curr);
                if (cal == null) return new StableFrame(curr, null, false, null, false);
                lastFrame = curr;
                stableStreak = 0;
                continue;
            }

            boolean vis = BoardVision.isBoardVisible(curr.pixels, curr.w, curr.h, cal);
            if (!vis) {
                return new StableFrame(curr, cal, false, null, false);
            }

            double mad = BoardVision.computeRoiMad(lastFrame.pixels, curr.pixels, curr.w, curr.h, cal);
            BoardVision.BoardReadResult boardRes =
                    BoardVision.readBoardDetailed(curr.pixels, curr.w, curr.h, cal);

            boolean still = (mad < (requireTrayStable ? 2.4 : 2.8));
            boolean cleanBoard = (boardRes.contaminatedCells == 0);
            lastFrame = curr;
            lastVis = true;
            lastBoard = boardRes;

            if (still && cleanBoard) {
                stableStreak++;
                if (stableStreak >= requiredStablePairs) {
                    return new StableFrame(curr, cal, true, boardRes, true);
                }
            } else {
                stableStreak = 0;
                setPhase(displayPhase, String.format(Locale.US, "%s (mad=%.1f c=%d)", label, mad, boardRes.contaminatedCells));
            }
        }
        return new StableFrame(lastFrame, cal, lastVis, lastBoard, false);
    }

    private DragStatus performDrag(DeviceCalibration cal, float sx, float sy, float fx, float fy,
                                   long baseDurationMs, long extraHoldMs, boolean twoStage) {
        if (stopRequested) return DragStatus.STOPPED;
        touchHeartbeat();

        final float maxX = Math.max(16f, cal.screenW - 8f);
        final float maxY = Math.max(16f, cal.screenH - 8f);
        final float csx = Math.max(8f, Math.min(maxX, sx));
        final float csy = Math.max(8f, Math.min(maxY, sy));
        float cfx = Math.max(8f, Math.min(maxX, fx));
        final float cfy = Math.max(8f, Math.min(maxY, fy));
        if (Math.abs(cfx - csx) < 1f && Math.abs(cfy - csy) < 1f) {
            cfx = Math.min(maxX, csx + 2f);
        }
        final float finalFx = cfx;

        CountDownLatch latch = new CountDownLatch(1);
        AtomicBoolean finished = new AtomicBoolean(false);
        AtomicReference<DragStatus> statusRef = new AtomicReference<>(DragStatus.TIMEOUT);

        if (!twoStage) {
            final long durationMs = Math.max(150L, baseDurationMs) + extraHoldMs;
            Path path = new Path();
            path.moveTo(csx, csy);
            path.lineTo(finalFx, cfy);

            GestureDescription.StrokeDescription stroke =
                    new GestureDescription.StrokeDescription(path, 0L, durationMs, false);
            GestureDescription gesture = new GestureDescription.Builder().addStroke(stroke).build();

            mainHandler.post(() -> {
                if (stopRequested || finished.get()) {
                    if (finished.compareAndSet(false, true)) {
                        statusRef.set(DragStatus.STOPPED);
                        latch.countDown();
                    }
                    return;
                }
                boolean ok = dispatchGesture(gesture, new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gd) {
                        if (finished.compareAndSet(false, true)) {
                            statusRef.set(DragStatus.OK);
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onCancelled(GestureDescription gd) {
                        if (finished.compareAndSet(false, true)) {
                            statusRef.set(DragStatus.CANCELLED);
                            latch.countDown();
                        }
                    }
                }, mainHandler);
                if (!ok && finished.compareAndSet(false, true)) {
                    statusRef.set(DragStatus.DISPATCH_FAILED);
                    latch.countDown();
                }
            });
        } else {
            final long moveMs = Math.max(140L, baseDurationMs - 30L) + extraHoldMs;
            final long settleMs = 75L + (extraHoldMs / 2L);

            Path pMove = new Path();
            pMove.moveTo(csx, csy);
            pMove.lineTo(finalFx, cfy);

            Path pHold = new Path();
            pHold.moveTo(finalFx, cfy);
            pHold.lineTo(Math.min(maxX, finalFx + 0.5f), cfy);

            GestureDescription.StrokeDescription s1 =
                    new GestureDescription.StrokeDescription(pMove, 0L, moveMs, true);
            GestureDescription g1 = new GestureDescription.Builder().addStroke(s1).build();

            mainHandler.post(() -> {
                if (stopRequested || finished.get()) {
                    if (finished.compareAndSet(false, true)) {
                        statusRef.set(DragStatus.STOPPED);
                        latch.countDown();
                    }
                    return;
                }
                boolean d1 = dispatchGesture(g1, new GestureResultCallback() {
                    @Override
                    public void onCompleted(GestureDescription gd1) {
                        if (stopRequested || finished.get()) {
                            if (finished.compareAndSet(false, true)) {
                                statusRef.set(DragStatus.STOPPED);
                                latch.countDown();
                            }
                            return;
                        }
                        GestureDescription.StrokeDescription s2 =
                                s1.continueStroke(pHold, 0L, settleMs, false);
                        GestureDescription g2 = new GestureDescription.Builder().addStroke(s2).build();
                        boolean d2 = dispatchGesture(g2, new GestureResultCallback() {
                            @Override
                            public void onCompleted(GestureDescription gd2) {
                                if (finished.compareAndSet(false, true)) {
                                    statusRef.set(DragStatus.OK);
                                    latch.countDown();
                                }
                            }

                            @Override
                            public void onCancelled(GestureDescription gd2) {
                                if (finished.compareAndSet(false, true)) {
                                    statusRef.set(DragStatus.CANCELLED);
                                    latch.countDown();
                                }
                            }
                        }, mainHandler);
                        if (!d2 && finished.compareAndSet(false, true)) {
                            statusRef.set(DragStatus.DISPATCH_FAILED);
                            latch.countDown();
                        }
                    }

                    @Override
                    public void onCancelled(GestureDescription gd1) {
                        if (finished.compareAndSet(false, true)) {
                            statusRef.set(DragStatus.CANCELLED);
                            latch.countDown();
                        }
                    }
                }, mainHandler);
                if (!d1 && finished.compareAndSet(false, true)) {
                    statusRef.set(DragStatus.DISPATCH_FAILED);
                    latch.countDown();
                }
            });
        }

        try {
            boolean done = latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            if (!done && finished.compareAndSet(false, true)) {
                statusRef.set(DragStatus.TIMEOUT);
            }
        } catch (InterruptedException e) {
            finished.set(true);
            return DragStatus.STOPPED;
        }
        touchHeartbeat();
        return statusRef.get();
    }

    /**
     * Top-level crash-proof wrapper around botLoop().
     */
    private void botLoopSafe() {
        String stopReason = null;
        try {
            stopReason = botLoop();
        } catch (Throwable t) {
            stopReason = "Beklenmeyen hata: " + t.getClass().getSimpleName() + ": " + t.getMessage();
            BotState.log("[FATAL] " + stopReason);
        } finally {
            workerThread = null;
            Thread wd = watchdogThread;
            watchdogThread = null;
            if (wd != null) wd.interrupt();

            if (BotState.isRunning()) {
                BotState.setStopped(stopReason != null ? stopReason : "Durduruldu");
            }
            releaseWakeLock();
            updateNotificationSafe("OFF • Hazır (Servis aktif)");
        }
    }

    /**
     * Stateless, self-healing v4 universal main state machine:
     * CALIBRATING -> WAITING_STABLE -> SCANNING -> SOLVING (v4) -> DRAGGING -> VERIFYING -> [RECOVERING/REPLANNING]
     */
    private String botLoop() {
        long estScore = 0L;
        int combo = 0;
        int movesSinceClear = 0;
        int roundsDone = 0;
        int[] cmTmp = new int[3];

        int notVisibleRetries = 0;
        int trayRetries = 0;
        int noMoveRetries = 0;
        int verifyFails = 0;
        int captureFails = 0;
        int consecutiveErrors = 0;
        int uncalBounceIdx = 0;
        final double[] probeScales = {1.5, 1.35, 1.65, 1.2, 1.0};
        final double[] probeLiftMults = {2.28, 2.0, 2.55, 1.85, 2.1};

        StableFrame cachedStable = null;

        if (!sleepInterruptible(260L)) {
            return "Kullanıcı durdurdu";
        }

        while (!stopRequested) {
            try {
                acquireOrRenewWakeLock();
                touchHeartbeat();

                // --- 1. WAITING_STABLE & AUTO-CALIBRATION ---
                StableFrame sf = cachedStable;
                cachedStable = null;
                if (sf == null) {
                    sf = waitForStableFrame(
                            BotState.Phase.WAITING_STABLE,
                            "Tahta & tepsi bekleniyor",
                            true,
                            1,
                            3600L
                    );
                }
                if (stopRequested) return "Kullanıcı durdurdu";

                if (sf == null || sf.frame == null) {
                    captureFails++;
                    BotState.log("[CAPTURE FAIL] " + captureFails + "/" + MAX_CAPTURE_FAILS);
                    if (captureFails >= MAX_CAPTURE_FAILS) {
                        return "Ekran görüntüsü alınamadı (" + captureFails + "x deneme)";
                    }
                    if (!sleepInterruptible(500L)) return "Kullanıcı durdurdu";
                    continue;
                }
                captureFails = 0;

                DeviceCalibration cal = sf.cal;
                if (cal == null || !sf.visible || sf.boardRes == null) {
                    notVisibleRetries++;
                    setPhase(BotState.Phase.RECOVERING,
                            "Oyun ekranı bekleniyor (" + notVisibleRetries + "/15)");
                    BotState.log("[RECOVER] Tahta görünmüyor (" + notVisibleRetries + "/15)");
                    if (notVisibleRetries >= 15) {
                        return "Tahta görünmüyor (Oyun Bitti / Reklam / Menü)";
                    }
                    if (!sleepInterruptible(1000L)) return "Kullanıcı durdurdu";
                    continue;
                }
                notVisibleRetries = 0;

                // --- 2. SCANNING ---
                setPhase(BotState.Phase.SCANNING, "Tahta ve tepsi okunuyor");
                List<BlockBlastSolver.Piece> pieces =
                        BoardVision.readTray(sf.frame.pixels, sf.frame.w, sf.frame.h, cal, true);
                if (pieces.isEmpty() || pieces.size() > 3) {
                    trayRetries++;
                    BotState.log("[SCAN] Tepsi okunamadı (bulunan=" + pieces.size()
                            + ", deneme " + trayRetries + "/" + MAX_TRAY_RETRIES + ")");
                    if (trayRetries >= MAX_TRAY_RETRIES) {
                        return "Tepside geçerli taş bulunamadı (bulunan=" + pieces.size() + ")";
                    }
                    if (!sleepInterruptible(320L)) return "Kullanıcı durdurdu";
                    continue;
                }
                trayRetries = 0;

                long board = sf.boardRes.board;
                int occStart = Long.bitCount(board);
                boolean highScoreRegime = (estScore >= 2000L || roundsDone >= 25);

                // --- 3. SOLVING (v8.1 Claijey 7M Engine) ---
                setPhase(BotState.Phase.SOLVING,
                        String.format(Locale.US, "R%d • occ=%d C%d taş=%d", roundsDone, occStart, combo, pieces.size()));
                long t0 = SystemClock.elapsedRealtime();
                BlockBlastSolver.SolveResult solved =
                        BlockBlastSolver.solveRound(board, pieces, combo, movesSinceClear, highScoreRegime);
                List<BlockBlastSolver.PlanStep> plan = solved.plan;
                long solveMs = SystemClock.elapsedRealtime() - t0;

                if (plan.isEmpty()) {
                    noMoveRetries++;
                    BotState.log(String.format(Locale.US,
                            "[NO MOVE] deneme %d/%d (occ=%d, taş=%d) -> yeniden taranıyor",
                            noMoveRetries, MAX_NO_MOVE_RETRIES, occStart, pieces.size()));
                    if (noMoveRetries >= MAX_NO_MOVE_RETRIES) {
                        return String.format(Locale.US,
                                "Oyun Bitti (No Space Left - R%d, est+=%d)", roundsDone, estScore);
                    }
                    setPhase(BotState.Phase.REPLANNING,
                            "Hamle yok, yeniden taranıyor (" + noMoveRetries + "/" + MAX_NO_MOVE_RETRIES + ")");
                    if (!sleepInterruptible(350L)) return "Kullanıcı durdurdu";
                    continue;
                }
                noMoveRetries = 0;
                consecutiveErrors = 0;

                StringBuilder planDesc = new StringBuilder();
                for (int i = 0; i < plan.size(); i++) {
                    BlockBlastSolver.PlanStep st = plan.get(i);
                    BlockBlastSolver.Piece pc = pieces.get(st.pieceIdx);
                    if (i > 0) planDesc.append(", ");
                    planDesc.append(String.format(Locale.US, "s%d(%dx%d)->(%d,%d)[L=%d]",
                            st.pieceIdx, pc.h, pc.w, st.r0, st.c0, st.lines));
                }
                SyncMonitor.SpeedProfile prof = syncMonitor.getCurrentProfile();
                BotState.setSpeedProfileLabel(prof.label);
                BotState.log(String.format(Locale.US, "R%03d [%s] | occ=%d C%d m%d | %dms | %s",
                        roundsDone, prof.label, occStart, combo, movesSinceClear, solveMs, planDesc.toString()));

                // --- 4. STEP-BY-STEP DRAGGING + FAST 1-FRAME VERIFICATION (zero blind-batch desync) ---
                long liveBoard = board;
                int remainingPiecesInTray = pieces.size();
                boolean replanned = false;
                final int preRoundCombo = combo;
                final int preRoundMsc = movesSinceClear;
                boolean batchMode = (prof == SyncMonitor.SpeedProfile.TURBO)
                        && cal.dragCalibrated
                        && syncMonitor.canBatchRound(board, combo);

                for (int i = 0; i < plan.size(); i++) {
                    if (stopRequested) return "Kullanıcı durdurdu";

                    BlockBlastSolver.PlanStep st = plan.get(i);
                    BlockBlastSolver.Piece pc = pieces.get(st.pieceIdx);
                    int[] dc = cal.computeDragCoords(pc.cx, pc.cy, pc.h, pc.w, st.r0, st.c0);
                    int sx = dc[0], sy = dc[1], fx = dc[2], fy = dc[3];

                    String moveTag = String.format(Locale.US, "R%d [%d/%d] s%d(%dx%d)->(%d,%d)",
                            roundsDone, i + 1, plan.size(), st.pieceIdx, pc.h, pc.w, st.r0, st.c0);
                    setPhase(BotState.Phase.DRAGGING, (batchMode ? "⚡ " : "") + moveTag);

                    long extraHoldMs = (verifyFails > 0) ? (50L * Math.min(verifyFails, 3)) : 0L;
                    boolean twoStageNow = useTwoStageDrag;
                    DragStatus dragStatus = performDrag(
                            cal, sx, sy, fx, fy, prof.dragDurationMs, extraHoldMs, twoStageNow);
                    if (dragStatus == DragStatus.STOPPED || stopRequested) {
                        return "Kullanıcı durdurdu";
                    }
                    if (dragStatus != DragStatus.OK) {
                        verifyFails++;
                        if (twoStageNow) useTwoStageDrag = false;
                        BotState.log("[DRAG " + dragStatus.name() + "] " + moveTag
                                + " (" + verifyFails + "/" + MAX_VERIFY_FAILS + ") -> REPLANNING");
                        setPhase(BotState.Phase.REPLANNING, "Sürükleme " + dragStatus.name());
                        if (verifyFails >= MAX_VERIFY_FAILS) {
                            return "Ardışık sürükleme hatası (" + dragStatus.name() + " x" + verifyFails + ")";
                        }
                        replanned = true;
                        break;
                    }

                    // --- 5. POST-MOVE VERIFICATION ---
                    boolean isLastPieceOfTray = (remainingPiecesInTray <= 1);
                    boolean isLastPlanStep = (i == plan.size() - 1);
                    boolean expectClear = (st.lines > 0);

                    // Fast batch mode: only skip intermediate takeScreenshot() on non-clearing moves!
                    // Always verify after any line clear so clear animations never cause bounces or combo desync.
                    if (batchMode && !isLastPlanStep && !expectClear) {
                        if (!sleepInterruptible(prof.interMoveSleepMs)) {
                            return "Kullanıcı durdurdu";
                        }
                        liveBoard = st.boardAfter;
                        remainingPiecesInTray--;
                        BlockBlastSolver.stepCombo(combo, movesSinceClear, st.lines, cmTmp);
                        combo = cmTmp[0];
                        movesSinceClear = cmTmp[1];
                        estScore += BlockBlastSolver.estimateStepPoints(pc.ncells, st.lines, combo, st.boardAfter);
                        BotState.updateStats(roundsDone, combo, movesSinceClear, estScore, Long.bitCount(st.boardAfter));
                        continue;
                    }

                    if (!sleepInterruptible(expectClear ? prof.postClearSleepMs : prof.postPlainSleepMs)) {
                        return "Kullanıcı durdurdu";
                    }

                    StableFrame vf = null;
                    List<BlockBlastSolver.Piece> vPieces = null;
                    boolean fastVerified = false;

                    if (!expectClear && !isLastPieceOfTray && cal.dragCalibrated) {
                        setPhase(BotState.Phase.VERIFYING, "Hızlı doğrulama " + moveTag);
                        Frame f1 = captureFrame();
                        if (stopRequested) return "Kullanıcı durdurdu";
                        if (f1 != null && f1.w == cal.screenW && f1.h == cal.screenH
                                && BoardVision.isBoardVisible(f1.pixels, f1.w, f1.h, cal)) {
                            BoardVision.BoardReadResult br1 =
                                    BoardVision.readBoardDetailed(f1.pixels, f1.w, f1.h, cal);
                            if (br1.contaminatedCells == 0 && br1.board == st.boardAfter) {
                                List<BlockBlastSolver.Piece> vp1 =
                                        BoardVision.readTray(f1.pixels, f1.w, f1.h, cal, false);
                                if (!isPieceStillInTray(vp1, pc, cal.cellSize)) {
                                    vf = new StableFrame(f1, cal, true, br1, true);
                                    vPieces = vp1;
                                    fastVerified = true;
                                }
                            }
                        }
                    }

                    if (!fastVerified) {
                        boolean waitTray = isLastPieceOfTray || expectClear;
                        long verifyMaxWaitMs = expectClear ? 3800L : (isLastPieceOfTray ? 3400L : 2400L);
                        vf = waitForStableFrame(
                                BotState.Phase.VERIFYING,
                                "Doğrulanıyor " + moveTag,
                                waitTray,
                                1,
                                verifyMaxWaitMs
                        );
                        if (stopRequested) return "Kullanıcı durdurdu";

                        if (vf == null || vf.frame == null || !vf.visible || vf.boardRes == null) {
                            BotState.log("[VERIFY] Ekran geçici olarak okunamadı -> REPLANNING");
                            setPhase(BotState.Phase.REPLANNING, "Doğrulama karesi alınamadı");
                            replanned = true;
                            break;
                        }
                        vPieces = BoardVision.readTray(
                                vf.frame.pixels, vf.frame.w, vf.frame.h, cal, isLastPieceOfTray);
                    }

                    long actualBoard = vf.boardRes.board;
                    int diffBits = Long.bitCount(actualBoard ^ st.boardAfter);

                    // Closed-loop self-calibration of dragScale & dragLiftY on first non-clearing landing
                    if (!cal.dragCalibrated && !expectClear && actualBoard != liveBoard) {
                        long added = actualBoard & ~liveBoard;
                        if (Long.bitCount(added) == pc.ncells) {
                            int minR = 8, minC = 8;
                            long tmp = added;
                            while (tmp != 0L) {
                                int bit = Long.numberOfTrailingZeros(tmp);
                                int r = bit / 8, c = bit % 8;
                                if (r < minR) minR = r;
                                if (c < minC) minC = c;
                                tmp &= (tmp - 1L);
                            }
                            DeviceCalibration refined = cal.refineDragFromLanding(
                                    sx, sy, fx, fy, pc.h, pc.w, minR, minC);
                            if (refined != null) {
                                cal = refined;
                                activeCalibration = refined;
                                CalibrationStore.save(this, refined);
                                BotState.setCalibrationSummary(refined.summaryLabel());
                                BotState.log(String.format(Locale.US,
                                        "[CAL] Drag kalibre edildi: scale=%.3f lift=%.1f (hedef=%d,%d iniş=%d,%d)",
                                        refined.dragScale, refined.dragLiftY, st.r0, st.c0, minR, minC));
                            }
                        }
                    }

                    boolean bounced;
                    if (!isLastPieceOfTray) {
                        bounced = isPieceStillInTray(vPieces, pc, cal.cellSize);
                    } else {
                        bounced = (actualBoard == liveBoard)
                                && (vPieces.size() == 1)
                                && isPieceStillInTray(vPieces, pc, cal.cellSize);
                    }

                    boolean synced = syncMonitor.record(st.boardAfter, actualBoard);
                    BotState.setSpeedProfileLabel(syncMonitor.getCurrentProfile().label);

                    if (bounced || !synced) {
                        verifyFails++;
                        if (batchMode && i > 0) {
                            // Roll back speculative batch combo counters on mismatch to prevent combo hallucination
                            combo = preRoundCombo;
                            movesSinceClear = preRoundMsc;
                        }
                        if (bounced) {
                            if (!cal.dragCalibrated) {
                                uncalBounceIdx = (uncalBounceIdx + 1) % probeScales.length;
                                double tryScale = probeScales[uncalBounceIdx];
                                double tryLift = Math.round(cal.cellSize * probeLiftMults[uncalBounceIdx] * 10.0) / 10.0;
                                cal = cal.withDragParams(tryScale, tryLift, false);
                                activeCalibration = cal;
                                BotState.setCalibrationSummary(cal.summaryLabel());
                                BotState.log(String.format(Locale.US,
                                        "[CAL PROBE] Geri sekme -> yeni drag denemesi: scale=%.2f lift=%.1f",
                                        tryScale, tryLift));
                            } else {
                                useTwoStageDrag = !useTwoStageDrag;
                            }
                        }
                        BotState.log(String.format(Locale.US,
                                "[VERIFY FAIL] %s | bounced=%b expOcc=%d actOcc=%d diffBits=%d (%d/%d) -> REPLANNING",
                                moveTag, bounced, Long.bitCount(st.boardAfter), Long.bitCount(actualBoard),
                                diffBits, verifyFails, MAX_VERIFY_FAILS));
                        setPhase(BotState.Phase.REPLANNING,
                                bounced ? "Taş geri sekti -> yeniden çözülüyor"
                                        : "Tahta uyuşmazlığı (" + diffBits + " bit) -> yeniden çözülüyor");

                        if (verifyFails >= MAX_VERIFY_FAILS) {
                            return String.format(Locale.US,
                                    "Ardışık doğrulama/geri sekme hatası (%dx)", verifyFails);
                        }
                        if (vf.settled) cachedStable = vf;
                        replanned = true;
                        break;
                    }

                    verifyFails = 0;
                    liveBoard = actualBoard;
                    remainingPiecesInTray--;

                    BlockBlastSolver.stepCombo(combo, movesSinceClear, st.lines, cmTmp);
                    combo = cmTmp[0];
                    movesSinceClear = cmTmp[1];
                    estScore += BlockBlastSolver.estimateStepPoints(pc.ncells, st.lines, combo, actualBoard);

                    BotState.updateStats(
                            roundsDone + (isLastPieceOfTray ? 1 : 0),
                            combo,
                            movesSinceClear,
                            estScore,
                            Long.bitCount(actualBoard)
                    );

                    if (i == plan.size() - 1 && vf.settled) {
                        if ((isLastPieceOfTray && vPieces.size() == 3)
                                || (!isLastPieceOfTray && !vPieces.isEmpty())) {
                            cachedStable = vf;
                        }
                    }
                }

                if (!replanned) {
                    roundsDone++;
                    BotState.updateStats(roundsDone, combo, movesSinceClear, estScore, Long.bitCount(liveBoard));
                }
            } catch (Throwable t) {
                consecutiveErrors++;
                BotState.log(String.format(Locale.US, "[ERR %d/%d] %s: %s",
                        consecutiveErrors, MAX_CONSECUTIVE_ERRORS,
                        t.getClass().getSimpleName(), String.valueOf(t.getMessage())));
                if (t instanceof OutOfMemoryError || consecutiveErrors >= MAX_CONSECUTIVE_ERRORS) {
                    return "Kritik hata (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")";
                }
                setPhase(BotState.Phase.REPLANNING, "Hata sonrası toparlanıyor...");
                cachedStable = null;
                if (!sleepInterruptible(500L)) return "Kullanıcı durdurdu";
            }
        }

        return "Kullanıcı durdurdu";
    }
}
