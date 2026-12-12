package com.blockblast.bot;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Pure-Java adaptive speed-profile controller (SAFE / BALANCED / TURBO) ported from Python SyncMonitor.
 * Automatically steps down speed on sync mismatches and recovers after consecutive clean rounds.
 */
public final class SyncMonitor {

    public enum SpeedProfile {
        SAFE("Güvenli", 250L, 400L, 600L, 340L),
        BALANCED("Dengeli", 190L, 280L, 450L, 210L),
        TURBO("Turbo", 150L, 210L, 360L, 155L);

        public final String label;
        public final long dragDurationMs;
        public final long postPlainSleepMs;
        public final long postClearSleepMs;
        public final long interMoveSleepMs;

        SpeedProfile(String label, long dragDurationMs, long postPlainSleepMs, long postClearSleepMs, long interMoveSleepMs) {
            this.label = label;
            this.dragDurationMs = dragDurationMs;
            this.postPlainSleepMs = postPlainSleepMs;
            this.postClearSleepMs = postClearSleepMs;
            this.interMoveSleepMs = interMoveSleepMs;
        }
    }

    private static final int BACKOFF_WINDOW = 5;
    private static final int BACKOFF_THRESHOLD = 2;
    private static final int RECOVER_CLEAN_STREAK = 20;

    private SpeedProfile targetProfile;
    private SpeedProfile currentProfile;
    private final Deque<Boolean> recentResults = new ArrayDeque<>(BACKOFF_WINDOW);
    private int cleanStreak = 0;
    private int recentSyncIssues = 0;
    private int totalMismatches = 0;

    public SyncMonitor(SpeedProfile target) {
        this.targetProfile = (target != null) ? target : SpeedProfile.BALANCED;
        this.currentProfile = this.targetProfile;
    }

    public synchronized void setTargetProfile(SpeedProfile target) {
        if (target == null) return;
        this.targetProfile = target;
        this.currentProfile = target;
        this.recentResults.clear();
        this.cleanStreak = 0;
        this.recentSyncIssues = 0;
    }

    public synchronized SpeedProfile getCurrentProfile() {
        return currentProfile;
    }

    public synchronized SpeedProfile getTargetProfile() {
        return targetProfile;
    }

    public synchronized boolean shouldVerifyEveryStep(long board, int combo) {
        if (currentProfile == SpeedProfile.SAFE) return true;
        if (recentSyncIssues > 0) return true;
        if (Long.bitCount(board) >= 32) return true;
        return false;
    }

    public synchronized boolean canBatchRound(long board, int combo) {
        return !shouldVerifyEveryStep(board, combo);
    }

    /** Record expected vs actual board; returns true if synced, false if mismatch occurred. */
    public synchronized boolean record(long expectedBoard, long actualBoard) {
        boolean synced = (expectedBoard == actualBoard);
        if (recentResults.size() >= BACKOFF_WINDOW) {
            recentResults.removeFirst();
        }
        recentResults.addLast(synced);

        if (!synced) {
            totalMismatches++;
            cleanStreak = 0;
            recentSyncIssues = 2;
            int failures = 0;
            for (boolean ok : recentResults) {
                if (!ok) failures++;
            }
            if (failures >= BACKOFF_THRESHOLD) {
                int idx = currentProfile.ordinal();
                if (idx > 0) {
                    currentProfile = SpeedProfile.values()[idx - 1];
                    recentResults.clear();
                }
            }
        } else {
            cleanStreak++;
            if (recentSyncIssues > 0) recentSyncIssues--;
            if (cleanStreak >= RECOVER_CLEAN_STREAK && currentProfile.ordinal() < targetProfile.ordinal()) {
                currentProfile = SpeedProfile.values()[currentProfile.ordinal() + 1];
                cleanStreak = 0;
            }
        }
        return synced;
    }

    public synchronized int getTotalMismatches() {
        return totalMismatches;
    }
}
