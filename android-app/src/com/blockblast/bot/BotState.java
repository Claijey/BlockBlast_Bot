package com.blockblast.bot;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe shared state machine, live diagnostics, and persistent file logger
 * between BlockBlastAccessibilityService and MainActivity.
 */
public final class BotState {

    public enum Phase {
        IDLE,
        CALIBRATING,
        WAITING_STABLE,
        SCANNING,
        SOLVING,
        DRAGGING,
        VERIFYING,
        REPLANNING,
        RECOVERING,
        STOPPED
    }

    public interface Listener {
        void onStateChanged();
    }

    private static final int MAX_LOG_LINES = 80;
    private static final long MAX_LOG_FILE_BYTES = 512 * 1024;
    private static final SimpleDateFormat UI_TIME_FMT = new SimpleDateFormat("HH:mm:ss", Locale.US);
    private static final SimpleDateFormat FILE_TIME_FMT = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);

    private static final List<Listener> listeners = new CopyOnWriteArrayList<>();
    private static final Deque<String> logLines = new ArrayDeque<>();
    private static final Object LOG_LOCK = new Object();

    private static volatile File logFile = null;
    private static volatile boolean serviceConnected = false;
    private static volatile boolean running = false;
    private static volatile boolean overlayVisible = false;
    private static volatile Phase phase = Phase.IDLE;
    private static volatile String phaseDetail = "Hazır";
    private static volatile String stopReason = "";
    private static volatile int round = 0;
    private static volatile int combo = 0;
    private static volatile int movesSinceClear = 0;
    private static volatile long estScore = 0;
    private static volatile int boardOcc = 0;
    private static volatile long runStartElapsedMs = 0L;
    private static volatile long frozenElapsedMs = 0L;
    private static volatile String calibrationSummary = "İlk çalıştırmada otomatik";
    private static volatile String speedProfileLabel = "Dengeli";

    private BotState() {}

    public static void initLogFile(File dir) {
        if (dir == null) return;
        try {
            if (!dir.exists()) {
                dir.mkdirs();
            }
            File f = new File(dir, "bot_log.txt");
            logFile = f;
            synchronized (LOG_LOCK) {
                if (logLines.isEmpty() && f.exists() && f.length() > 0L) {
                    ArrayDeque<String> tail = new ArrayDeque<>(32);
                    try (BufferedReader br = new BufferedReader(new FileReader(f))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            if (line.isEmpty()) continue;
                            tail.addLast(line);
                            while (tail.size() > 25) {
                                tail.removeFirst();
                            }
                        }
                    } catch (Throwable ignored) {}
                    for (String l : tail) {
                        logLines.addLast(l);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static String getLogFilePath() {
        File f = logFile;
        return (f != null) ? f.getAbsolutePath() : "";
    }

    public static void addListener(Listener l) {
        if (!listeners.contains(l)) {
            listeners.add(l);
        }
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    private static void notifyAllListeners() {
        for (Listener l : listeners) {
            try {
                l.onStateChanged();
            } catch (Throwable ignored) {}
        }
    }

    public static boolean isServiceConnected() {
        return serviceConnected;
    }

    private static void freezeTimerIfActive() {
        long start = runStartElapsedMs;
        if (start > 0L) {
            frozenElapsedMs = Math.max(0L, SystemClock.elapsedRealtime() - start);
            runStartElapsedMs = 0L;
        }
    }

    public static long getElapsedRunMs() {
        long start = runStartElapsedMs;
        if (running && start > 0L) {
            return Math.max(0L, SystemClock.elapsedRealtime() - start);
        }
        return frozenElapsedMs;
    }

    public static String getFormattedElapsedTime() {
        long totalSec = getElapsedRunMs() / 1000L;
        long hrs = totalSec / 3600L;
        long mins = (totalSec % 3600L) / 60L;
        long secs = totalSec % 60L;
        if (hrs > 0L) {
            return String.format(Locale.US, "%d:%02d:%02d", hrs, mins, secs);
        }
        return String.format(Locale.US, "%02d:%02d", mins, secs);
    }

    public static void setServiceConnected(boolean connected) {
        serviceConnected = connected;
        if (!connected) {
            freezeTimerIfActive();
            running = false;
            overlayVisible = false;
            phase = Phase.STOPPED;
            stopReason = "Erişilebilirlik servisi bağlı değil";
            phaseDetail = "STOPPED: " + stopReason;
        } else if (!running) {
            phase = Phase.IDLE;
            stopReason = "";
            phaseDetail = "Hazır";
        }
        notifyAllListeners();
    }

    public static boolean isRunning() {
        return running;
    }

    public static Phase getPhase() {
        return phase;
    }

    public static String getPhaseName() {
        return phase.name();
    }

    public static String getPhaseLine() {
        Phase p = phase;
        String detail = phaseDetail;
        if (p == Phase.STOPPED) {
            return (stopReason != null && !stopReason.isEmpty())
                    ? "STOPPED: " + stopReason
                    : "STOPPED";
        }
        if (detail == null || detail.isEmpty()) {
            return p.name();
        }
        return p.name() + " • " + detail;
    }

    public static String getStopReason() {
        return stopReason;
    }

    public static void setPhase(Phase newPhase, String detail) {
        phase = newPhase;
        phaseDetail = (detail != null) ? detail : "";
        if (newPhase != Phase.STOPPED) {
            stopReason = "";
        }
        notifyAllListeners();
    }

    public static void setRunningStarted() {
        running = true;
        frozenElapsedMs = 0L;
        runStartElapsedMs = SystemClock.elapsedRealtime();
        stopReason = "";
        phase = Phase.WAITING_STABLE;
        phaseDetail = "Başlatılıyor...";
        notifyAllListeners();
    }

    public static void setStopped(String reason) {
        freezeTimerIfActive();
        running = false;
        phase = Phase.STOPPED;
        stopReason = (reason != null && !reason.trim().isEmpty()) ? reason.trim() : "Kullanıcı durdurdu";
        phaseDetail = "STOPPED: " + stopReason;
        log("STOPPED: " + stopReason);
        notifyAllListeners();
    }

    public static boolean isOverlayVisible() {
        return overlayVisible;
    }

    public static void setOverlayVisible(boolean visible) {
        overlayVisible = visible;
        notifyAllListeners();
    }

    public static int getRound() {
        return round;
    }

    public static int getCombo() {
        return combo;
    }

    public static int getMovesSinceClear() {
        return movesSinceClear;
    }

    public static long getEstScore() {
        return estScore;
    }

    public static int getBoardOcc() {
        return boardOcc;
    }

    public static String getCalibrationSummary() {
        return calibrationSummary;
    }

    public static void setCalibrationSummary(String summary) {
        calibrationSummary = (summary != null && !summary.isEmpty()) ? summary : "İlk çalıştırmada otomatik";
        notifyAllListeners();
    }

    public static String getSpeedProfileLabel() {
        return speedProfileLabel;
    }

    public static void setSpeedProfileLabel(String label) {
        speedProfileLabel = (label != null && !label.isEmpty()) ? label : "Dengeli";
        notifyAllListeners();
    }

    public static void resetStats() {
        round = 0;
        combo = 0;
        movesSinceClear = 0;
        estScore = 0;
        boardOcc = 0;
        notifyAllListeners();
    }

    public static void updateStats(int r, int c, int msc, long score, int occ) {
        round = r;
        combo = c;
        movesSinceClear = msc;
        estScore = score;
        boardOcc = occ;
        notifyAllListeners();
    }

    public static void updateStats(int r, int c, long score, int occ) {
        updateStats(r, c, movesSinceClear, score, occ);
    }

    public static void log(String message) {
        Date now = new Date();
        String uiLine;
        String fileLine;
        synchronized (LOG_LOCK) {
            uiLine = "[" + UI_TIME_FMT.format(now) + "] " + message;
            fileLine = "[" + FILE_TIME_FMT.format(now) + "] [" + phase.name() + "] " + message + "\n";
            logLines.addLast(uiLine);
            while (logLines.size() > MAX_LOG_LINES) {
                logLines.removeFirst();
            }
            appendToFileLocked(fileLine);
        }
        notifyAllListeners();
    }

    private static void appendToFileLocked(String line) {
        File f = logFile;
        if (f == null) return;
        try {
            if (f.exists() && f.length() > MAX_LOG_FILE_BYTES) {
                File bak = new File(f.getParentFile(), "bot_log.prev.txt");
                if (bak.exists()) bak.delete();
                f.renameTo(bak);
            }
            try (FileWriter fw = new FileWriter(f, true)) {
                fw.write(line);
            }
        } catch (Throwable ignored) {}
    }

    public static String getLogText() {
        synchronized (LOG_LOCK) {
            if (logLines.isEmpty()) {
                return "Hazır. Block Blast'ı açıp ON/OFF düğmesine basın.";
            }
            StringBuilder sb = new StringBuilder();
            for (String line : logLines) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(line);
            }
            return sb.toString();
        }
    }
}
