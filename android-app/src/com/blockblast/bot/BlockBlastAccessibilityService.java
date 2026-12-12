package com.blockblast.bot;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.res.Configuration;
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
 * Universal Android phone & tablet Block Blast v3 AccessibilityService:
 * - Auto-calibrating BoardGeometry for any screen resolution & portrait/landscape orientation
 * - Self-calibrating drag lift + atomic single-stroke GestureDescription with 2-stage fallback
 * - Persistent Foreground Service keep-alive + Android 11-16 lifecycle protection
 * - Adaptive takeScreenshot() rate-limit handling (up to 1150ms) + fast 1-frame verification
 * - Draggable dp-scaled floating ON/OFF toggle popup window with active-duration timer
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

    // Adaptive drag mode & per-device dynamic board/lift calibration
    private volatile boolean useTwoStageDrag = false;
    private volatile BlockBlastSolver.BoardGeometry cachedGeometry = null;
    private volatile double dynamicLiftOffsetPx = 0.0;

    // Reusable ping-pong pixel buffers (prevents GC churn per screenshot)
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
        startForegroundKeepAlive("OFF • Hazır (Servis aktif)");
        BotState.log("Servis bağlandı (v3.3 Evrensel Telefon & Tablet). Popup pencere hazır.");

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
                .setContentTitle("Block Blast Bot v3.3")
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

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        cachedGeometry = null;
        dynamicLiftOffsetPx = 0.0;
        mainHandler.post(this::reclampOverlayToDisplay);
    }

    private void reclampOverlayToDisplay() {
        if (overlayView == null || overlayParams == null || windowManager == null) return;
        try {
            DisplayMetrics dm = getResources().getDisplayMetrics();
            int maxX = Math.max(24, dm.widthPixels - Math.max(overlayView.getWidth(), Math.round(160 * dm.density)));
            int maxY = Math.max(48, dm.heightPixels - Math.max(overlayView.getHeight(), Math.round(90 * dm.density)));
            overlayParams.x = Math.max(8, Math.min(maxX, overlayParams.x));
            overlayParams.y = Math.max(Math.round(24 * dm.density), Math.min(maxY, overlayParams.y));
            windowManager.updateViewLayout(overlayView, overlayParams);
        } catch (Throwable ignored) {}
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

            DisplayMetrics dm = getResources().getDisplayMetrics();
            float density = Math.max(1.0f, dm.density);
            boolean isLandscape = dm.widthPixels >= dm.heightPixels;

            overlayParams = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
            );
            overlayParams.gravity = Gravity.TOP | Gravity.END;
            overlayParams.x = Math.round((isLandscape ? 10f : 8f) * density);
            overlayParams.y = Math.round((isLandscape ? 32f : 36f) * density);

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
                            DisplayMetrics curDm = getResources().getDisplayMetrics();
                            int maxX = Math.max(40, curDm.widthPixels - Math.max(overlayView.getWidth(), Math.round(150 * curDm.density)));
                            int maxY = Math.max(60, curDm.heightPixels - Math.max(overlayView.getHeight(), Math.round(90 * curDm.density)));
                            int nx = startX - Math.round(event.getRawX() - touchX);
                            int ny = startY + Math.round(event.getRawY() - touchY);
                            overlayParams.x = Math.max(6, Math.min(maxX, nx));
                            overlayParams.y = Math.max(20, Math.min(maxY, ny));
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
        tv.setTextColor(Color.parseColor(BotState.isRunning() ? "#4ADE80" : "#94A3B8"));
    }

    private void refreshOverlayUi() {
        if (overlayView == null) return;
        boolean running = BotState.isRunning();
        BotState.Phase p = BotState.getPhase();
        if (tvMiniInfo != null) {
            tvMiniInfo.setText(String.format(Locale.US, "BB v3 • R%d C%d • %d",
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
                tvMiniPhase.setTextColor(Color.parseColor("#F87171"));
            } else if (p == BotState.Phase.REPLANNING) {
                tvMiniPhase.setTextColor(Color.parseColor("#FBBF24"));
            } else if (running) {
                tvMiniPhase.setTextColor(Color.parseColor("#4ADE80"));
            } else {
                tvMiniPhase.setTextColor(Color.parseColor("#38BDF8"));
            }
        }
        if (btnMiniToggle != null) {
            btnMiniToggle.setBackgroundResource(running ? R.drawable.bg_toggle_on : R.drawable.bg_toggle_off);
            btnMiniToggle.setText(running ? "● ON  •  Durdur" : "○ OFF  •  Başlat");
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
        final BlockBlastSolver.BoardGeometry geom;
        final BlockBlastSolver.BoardReadResult boardRes;
        final boolean settled;

        StableFrame(Frame frame, BlockBlastSolver.BoardGeometry geom,
                    BlockBlastSolver.BoardReadResult boardRes, boolean settled) {
            this.frame = frame;
            this.geom = geom;
            this.boardRes = boardRes;
            this.settled = settled;
        }
    }

    private BlockBlastSolver.BoardGeometry resolveGeometry(Frame frame) {
        if (frame == null) return null;
        BlockBlastSolver.BoardGeometry cur = cachedGeometry;
        if (cur != null && cur.imgW == frame.w && cur.imgH == frame.h
                && BlockBlastSolver.isGeometryStillVisible(frame.pixels, frame.w, frame.h, cur)) {
            return cur;
        }
        BlockBlastSolver.BoardGeometry detected =
                BlockBlastSolver.detectBoardGeometry(frame.pixels, frame.w, frame.h);
        if (detected != null) {
            boolean changed = (cur == null)
                    || (cur.imgW != detected.imgW)
                    || (cur.imgH != detected.imgH)
                    || (Math.abs(cur.boardX0 - detected.boardX0) > 16)
                    || (Math.abs(cur.boardY0 - detected.boardY0) > 16);
            if (changed) {
                dynamicLiftOffsetPx = 0.0;
                BotState.log("[LAYOUT] " + detected.describe());
            }
            cachedGeometry = detected;
        }
        return detected;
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
     * Waits until consecutive frames show negligible pixel change in the detected board
     * (and optionally tray) ROI AND no transient overlay/text contamination.
     * Works identically on portrait phones and landscape/portrait tablets.
     */
    private StableFrame waitForStableFrame(BotState.Phase displayPhase, String label,
                                           boolean requireTrayStable, int requiredStablePairs,
                                           long maxWaitMs) {
        setPhase(displayPhase, label);
        long deadline = SystemClock.elapsedRealtime() + maxWaitMs;

        Frame prev = captureFrame();
        if (prev == null || stopRequested) return null;

        int stableStreak = 0;
        Frame lastFrame = prev;
        BlockBlastSolver.BoardGeometry lastGeom = resolveGeometry(prev);
        BlockBlastSolver.BoardReadResult lastBoard =
                (lastGeom != null) ? BlockBlastSolver.readBoardDetailed(prev.pixels, lastGeom) : null;

        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            Frame curr = captureFrame();
            if (curr == null || stopRequested) return null;

            BlockBlastSolver.BoardGeometry geom = resolveGeometry(curr);
            if (geom == null) {
                return new StableFrame(curr, null, null, false);
            }

            // If screen rotated/resized between frames, reset motion baseline
            if (curr.w != lastFrame.w || curr.h != lastFrame.h) {
                lastFrame = curr;
                lastGeom = geom;
                lastBoard = BlockBlastSolver.readBoardDetailed(curr.pixels, geom);
                stableStreak = 0;
                continue;
            }

            BlockBlastSolver.RoiDiff boardDiff =
                    BlockBlastSolver.computeBoardRoiDiff(lastFrame.pixels, curr.pixels, geom);
            BlockBlastSolver.RoiDiff trayDiff =
                    BlockBlastSolver.computeTrayRoiDiff(lastFrame.pixels, curr.pixels, geom);
            BlockBlastSolver.BoardReadResult boardRes =
                    BlockBlastSolver.readBoardDetailed(curr.pixels, geom);

            boolean boardStill = (boardDiff.meanAbsDiff < 2.2 && boardDiff.changedRatio < 0.008);
            boolean trayStill = !requireTrayStable
                    || (trayDiff.meanAbsDiff < 2.5 && trayDiff.changedRatio < 0.010);
            boolean cleanBoard = (boardRes.contaminatedCells == 0);

            lastFrame = curr;
            lastGeom = geom;
            lastBoard = boardRes;

            if (boardStill && trayStill && cleanBoard) {
                stableStreak++;
                if (stableStreak >= requiredStablePairs) {
                    return new StableFrame(curr, geom, boardRes, true);
                }
            } else {
                stableStreak = 0;
                setPhase(displayPhase, String.format(Locale.US, "%s (dB=%.1f dT=%.1f c=%d)",
                        label, boardDiff.meanAbsDiff, trayDiff.meanAbsDiff, boardRes.contaminatedCells));
            }
        }

        if (lastBoard != null && lastBoard.contaminatedCells > 0) {
            BotState.log(String.format(Locale.US,
                    "[STABLE WARN] maxWait (%dms) aşıldı, contam=%d maxStd=%.1f",
                    maxWaitMs, lastBoard.contaminatedCells, lastBoard.maxInnerStd));
        }
        return new StableFrame(lastFrame, lastGeom, lastBoard, false);
    }

    /**
     * Dispatches a touch drag from (sx, sy) to (fx, fy), clamped strictly to actual screen dimensions.
     * Uses a single atomic GestureDescription (willContinue=false) by default, with 2-stage settle fallback.
     */
    private DragStatus performDrag(float sx, float sy, float fx, float fy,
                                   int screenW, int screenH, long extraHoldMs, boolean twoStage) {
        if (stopRequested) return DragStatus.STOPPED;
        touchHeartbeat();

        final float maxX = Math.max(16f, screenW - 8f);
        final float maxY = Math.max(16f, screenH - 8f);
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
            final long durationMs = 310L + extraHoldMs;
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
            final long moveMs = 240L + extraHoldMs;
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
     * Universal phone & tablet self-healing v3 main state machine:
     * WAITING_STABLE -> SCANNING -> SOLVING (v3) -> (DRAGGING -> VERIFYING -> [AUTO-CAL / REPLANNING])
     */
    private String botLoop() {
        long estScore = 0L;
        int combo = 0;
        int movesSinceClear = 0;
        int roundsDone = 0;
        int[] cmTmp = new int[2];

        int notVisibleRetries = 0;
        int trayRetries = 0;
        int noMoveRetries = 0;
        int verifyFails = 0;
        int captureFails = 0;
        int consecutiveErrors = 0;

        StableFrame cachedStable = null;

        // Short grace period so ON toggle touch ripple settles
        if (!sleepInterruptible(260L)) {
            return "Kullanıcı durdurdu";
        }

        while (!stopRequested) {
            try {
                acquireOrRenewWakeLock();
                touchHeartbeat();

                // --- 1. WAITING_STABLE ---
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

                // --- 2. SCANNING ---
                setPhase(BotState.Phase.SCANNING, "Tahta ve tepsi okunuyor");
                if (sf.geom == null || sf.boardRes == null) {
                    notVisibleRetries++;
                    BotState.log("[SCAN] Tahta görünmüyor (" + notVisibleRetries + "/" + MAX_NOT_VISIBLE_RETRIES
                            + ", " + sf.frame.w + "x" + sf.frame.h + ")");
                    if (notVisibleRetries >= MAX_NOT_VISIBLE_RETRIES) {
                        return "Tahta görünmüyor (Oyun Bitti / Reklam / Menü)";
                    }
                    if (!sleepInterruptible(450L)) return "Kullanıcı durdurdu";
                    continue;
                }
                notVisibleRetries = 0;
                BlockBlastSolver.BoardGeometry geom = sf.geom;

                List<BlockBlastSolver.Piece> pieces =
                        BlockBlastSolver.readTray(sf.frame.pixels, geom, true);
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

                // --- 3. SOLVING (v3 Engine) ---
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
                            "[NO MOVE] deneme %d/%d (occ=%d, taş=%d, contam=%d) -> yeniden taranıyor",
                            noMoveRetries, MAX_NO_MOVE_RETRIES, occStart, pieces.size(), sf.boardRes.contaminatedCells));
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
                BotState.log(String.format(Locale.US, "R%03d | occ=%d C%d m%d | %dms | %s",
                        roundsDone, occStart, combo, movesSinceClear, solveMs, planDesc.toString()));

                // --- 4. STEP-BY-STEP DRAGGING + FAST POST-MOVE VERIFICATION ---
                long liveBoard = board;
                int remainingPiecesInTray = pieces.size();
                boolean replanned = false;

                for (int i = 0; i < plan.size(); i++) {
                    if (stopRequested) return "Kullanıcı durdurdu";

                    BlockBlastSolver.PlanStep st = plan.get(i);
                    BlockBlastSolver.Piece pc = pieces.get(st.pieceIdx);
                    BlockBlastSolver.DragCoords dc =
                            BlockBlastSolver.computeDragCoords(pc, st.r0, st.c0, geom, dynamicLiftOffsetPx);

                    String moveTag = String.format(Locale.US, "R%d [%d/%d] s%d(%dx%d)->(%d,%d)",
                            roundsDone, i + 1, plan.size(), st.pieceIdx, pc.h, pc.w, st.r0, st.c0);
                    setPhase(BotState.Phase.DRAGGING, moveTag);

                    long extraHoldMs = (verifyFails > 0) ? (50L * Math.min(verifyFails, 3)) : 0L;
                    boolean twoStageNow = useTwoStageDrag;
                    DragStatus dragStatus = performDrag(
                            dc.sx, dc.sy, dc.fx, dc.fy, geom.imgW, geom.imgH, extraHoldMs, twoStageNow);
                    if (dragStatus == DragStatus.STOPPED || stopRequested) {
                        return "Kullanıcı durdurdu";
                    }
                    if (dragStatus != DragStatus.OK) {
                        verifyFails++;
                        if (twoStageNow) {
                            useTwoStageDrag = false;
                        }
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
                    boolean expectClear = (st.lines > 0);

                    if (!sleepInterruptible(expectClear ? 250L : 170L)) {
                        return "Kullanıcı durdurdu";
                    }

                    StableFrame vf = null;
                    List<BlockBlastSolver.Piece> vPieces = null;
                    boolean fastVerified = false;

                    // Fast 1-frame verification for clean intermediate non-clearing moves
                    if (!expectClear && !isLastPieceOfTray) {
                        setPhase(BotState.Phase.VERIFYING, "Hızlı doğrulama " + moveTag);
                        Frame f1 = captureFrame();
                        if (stopRequested) return "Kullanıcı durdurdu";
                        if (f1 != null) {
                            BlockBlastSolver.BoardGeometry g1 = resolveGeometry(f1);
                            if (g1 != null) {
                                BlockBlastSolver.BoardReadResult br1 =
                                        BlockBlastSolver.readBoardDetailed(f1.pixels, g1);
                                if (br1.contaminatedCells == 0 && br1.board == st.boardAfter) {
                                    List<BlockBlastSolver.Piece> vp1 =
                                            BlockBlastSolver.readTray(f1.pixels, g1, false);
                                    if (!BlockBlastSolver.isPieceStillInTray(vp1, pc, g1)) {
                                        vf = new StableFrame(f1, g1, br1, true);
                                        vPieces = vp1;
                                        fastVerified = true;
                                    }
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

                        if (vf == null || vf.frame == null || vf.geom == null || vf.boardRes == null) {
                            BotState.log("[VERIFY] Ekran geçici olarak okunamadı -> REPLANNING");
                            setPhase(BotState.Phase.REPLANNING, "Doğrulama karesi alınamadı");
                            replanned = true;
                            break;
                        }
                        vPieces = BlockBlastSolver.readTray(vf.frame.pixels, vf.geom, isLastPieceOfTray);
                    }

                    BlockBlastSolver.BoardGeometry vGeom = vf.geom;
                    long actualBoard = vf.boardRes.board;
                    int diffBits = Long.bitCount(actualBoard ^ st.boardAfter);

                    boolean bounced;
                    if (!isLastPieceOfTray) {
                        bounced = BlockBlastSolver.isPieceStillInTray(vPieces, pc, vGeom);
                    } else {
                        bounced = (actualBoard == liveBoard)
                                && (vPieces.size() == 1)
                                && BlockBlastSolver.isPieceStillInTray(vPieces, pc, vGeom);
                    }

                    if (bounced || diffBits != 0) {
                        verifyFails++;
                        if (bounced) {
                            useTwoStageDrag = !useTwoStageDrag;
                        } else if (actualBoard != liveBoard) {
                            // Auto-calibrate vertical drag lift if piece landed cleanly shifted by dr rows
                            int[] shift = BlockBlastSolver.findActualPlacementOffset(
                                    liveBoard, actualBoard, pc, st.r0, st.c0);
                            if (shift != null && shift[0] != 0 && shift[1] == 0) {
                                double maxAdj = 1.6 * vGeom.cellSize;
                                double delta = -shift[0] * vGeom.cellSize * 0.65;
                                dynamicLiftOffsetPx = Math.max(-maxAdj, Math.min(maxAdj, dynamicLiftOffsetPx + delta));
                                BotState.log(String.format(Locale.US,
                                        "[AUTO-CAL] Dikey kayma dr=%+d -> liftAdj=%.1fpx",
                                        shift[0], dynamicLiftOffsetPx));
                            }
                        }
                        BotState.log(String.format(Locale.US,
                                "[VERIFY FAIL] %s | bounced=%b expOcc=%d actOcc=%d diffBits=%d expL=%d contam=%d (%d/%d) -> REPLANNING",
                                moveTag, bounced, Long.bitCount(st.boardAfter), Long.bitCount(actualBoard),
                                diffBits, st.lines, vf.boardRes.contaminatedCells, verifyFails, MAX_VERIFY_FAILS));
                        setPhase(BotState.Phase.REPLANNING,
                                bounced ? "Taş geri sekti -> yeniden çözülüyor"
                                        : "Tahta uyuşmazlığı (" + diffBits + " bit) -> yeniden çözülüyor");

                        if (verifyFails >= MAX_VERIFY_FAILS) {
                            return String.format(Locale.US,
                                    "Ardışık doğrulama/geri sekme hatası (%dx)", verifyFails);
                        }
                        if (vf.settled && vf.boardRes.contaminatedCells == 0) {
                            cachedStable = vf;
                        }
                        replanned = true;
                        break;
                    }

                    // Move verified! Advance sliding 3-move combo state & score
                    verifyFails = 0;
                    liveBoard = actualBoard;
                    remainingPiecesInTray--;

                    BlockBlastSolver.advanceComboState(combo, movesSinceClear, st.lines, cmTmp);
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

                    if (i == plan.size() - 1 && vf.settled && vf.boardRes.contaminatedCells == 0) {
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
