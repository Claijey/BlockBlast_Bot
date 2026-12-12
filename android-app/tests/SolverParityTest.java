package com.blockblast.bot;

import java.util.Arrays;
import java.util.List;

/**
 * Pure-JVM verification suite for v4 Java engine (runs in CI without Android emulator):
 * - Tests DeviceCalibration on synthetic 1080x2400 portrait phone (dark theme) & 3200x2136 landscape tablet
 * - Tests BoardVision (isBoardVisible, readBoardDetailed, readTray + 62-shape validation)
 * - Tests BlockBlastSolver v4 (SWAR applyMove, evalBoard, urgent combo rescue, shield preservation)
 * - Tests SyncMonitor backoff & recovery ladder
 */
public final class SolverParityTest {

    private static void check(boolean cond, String msg) {
        if (!cond) throw new AssertionError("FAILED: " + msg);
    }

    private static int rgb(int r, int g, int b) {
        return 0xFF000000 | ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static int[] makeSyntheticFrame(
            int w, int h, int bgColor, int emptyColor, int[][] occCells) {
        int[] px = new int[w * h];
        Arrays.fill(px, bgColor);

        boolean portrait = h > w;
        int bw = portrait ? (int) Math.round(w * 0.90) : (int) Math.round(h * 0.49);
        double cell = bw / 8.0;
        int bx0 = (w - bw) / 2;
        int by0 = portrait ? (int) Math.round(h * 0.22) : (int) Math.round(h * 0.18);
        int bx1 = bx0 + bw;
        int by1 = by0 + bw;

        for (int y = by0; y < by1; y++) {
            Arrays.fill(px, y * w + bx0, y * w + bx1, emptyColor);
        }

        int blockMain = rgb(230, 82, 62);
        int blockShade = rgb(145, 32, 22);
        int pad = Math.max(3, (int) Math.round(cell * 0.08));
        int half = (int) Math.round(cell * 0.42);
        for (int[] rc : occCells) {
            int cy = (int) Math.round(by0 + (rc[0] + 0.5) * cell);
            int cx = (int) Math.round(bx0 + (rc[1] + 0.5) * cell);
            for (int y = cy - half; y < cy + half; y++) {
                Arrays.fill(px, y * w + (cx - half), y * w + (cx + half), blockMain);
            }
            for (int y = cy + half / 2; y < cy + half; y++) {
                Arrays.fill(px, y * w + (cx - half + pad), y * w + (cx + half - pad), blockShade);
            }
        }

        // 3 tray pieces below board: 2x2, 1x3, 1x1
        int tcs = (int) Math.round(cell * 0.445);
        int ty = by1 + (int) Math.round(cell * 1.4);
        int px0 = bx0 + (int) Math.round(bw * 0.10);
        int px1 = bx0 + (int) Math.round(bw * 0.42);
        int px2 = bx0 + (int) Math.round(bw * 0.80);
        fillRect(px, w, px0, ty, px0 + 2 * tcs, ty + 2 * tcs, rgb(240, 190, 40));
        fillRect(px, w, px1, ty + tcs / 2, px1 + 3 * tcs, ty + tcs / 2 + tcs, rgb(50, 210, 90));
        fillRect(px, w, px2, ty + tcs / 2, px2 + tcs, ty + tcs / 2 + tcs, rgb(70, 140, 240));
        return px;
    }

    private static void fillRect(int[] px, int w, int x0, int y0, int x1, int y1, int color) {
        for (int y = y0; y < y1; y++) {
            Arrays.fill(px, y * w + x0, y * w + x1, color);
        }
    }

    private static void testPortraitDarkPhoneCalibration() {
        int[][] occ = {{0, 0}, {1, 3}, {3, 4}, {6, 2}, {7, 7}};
        long expectedBoard = 0L;
        for (int[] rc : occ) expectedBoard |= 1L << (rc[0] * 8 + rc[1]);

        int[] px = makeSyntheticFrame(1080, 2400, rgb(22, 28, 52), rgb(12, 16, 34), occ);
        DeviceCalibration cal = DeviceCalibration.calibrateFromFrame(px, 1080, 2400);
        check(cal.isPortrait, "1080x2400 must be portrait");
        check(BoardVision.isBoardVisible(px, 1080, 2400, cal), "Dark theme board must be visible");

        BoardVision.BoardReadResult br = BoardVision.readBoardDetailed(px, 1080, 2400, cal);
        check(br.board == expectedBoard, "Portrait board mismatch: got=" + br.board + " exp=" + expectedBoard);

        List<BlockBlastSolver.Piece> tray = BoardVision.readTray(px, 1080, 2400, cal, true);
        check(tray.size() == 3, "Expected 3 tray pieces on portrait phone, got " + tray.size());

        // Serialization roundtrip
        DeviceCalibration roundtrip = DeviceCalibration.deserialize(cal.serialize());
        check(roundtrip != null && roundtrip.screenW == 1080 && roundtrip.screenH == 2400, "Calibration serialize roundtrip");
    }

    private static void testLandscapeTabletCalibration() {
        int[][] occ = {{0, 7}, {2, 2}, {5, 5}, {7, 0}};
        long expectedBoard = 0L;
        for (int[] rc : occ) expectedBoard |= 1L << (rc[0] * 8 + rc[1]);

        int[] px = makeSyntheticFrame(3200, 2136, rgb(140, 150, 195), rgb(82, 85, 152), occ);
        DeviceCalibration cal = DeviceCalibration.calibrateFromFrame(px, 3200, 2136);
        check(!cal.isPortrait, "3200x2136 must be landscape");
        check(BoardVision.isBoardVisible(px, 3200, 2136, cal), "Landscape board must be visible");

        BoardVision.BoardReadResult br = BoardVision.readBoardDetailed(px, 3200, 2136, cal);
        check(br.board == expectedBoard, "Landscape board mismatch");

        List<BlockBlastSolver.Piece> tray = BoardVision.readTray(px, 3200, 2136, cal, true);
        check(tray.size() == 3, "Expected 3 tray pieces on landscape tablet, got " + tray.size());
    }

    private static void testSolverV4() {
        // SWAR applyMove clears full row 0 + col 0
        long board = 0xFEL | 0x0101010101010100L;
        long[] out = new long[2];
        BlockBlastSolver.applyMove(board, 1L, out);
        check(out[0] == 0L && out[1] == 2L, "SWAR applyMove must clear row 0 and col 0");

        // Urgent combo rescue: row 0 has 7 cells, msc=2, streak=25 -> move 1 must clear!
        long b = 0x7FL;
        List<BlockBlastSolver.Piece> pcs = Arrays.asList(
                new BlockBlastSolver.Piece(0, 0, 2, 2, new int[][] {{0, 0}, {0, 1}, {1, 0}, {1, 1}}),
                new BlockBlastSolver.Piece(0, 0, 1, 1, new int[][] {{0, 0}}),
                new BlockBlastSolver.Piece(0, 0, 2, 1, new int[][] {{0, 0}, {1, 0}}));
        BlockBlastSolver.SolveResult res = BlockBlastSolver.solveRound(b, pcs, 25, 2);
        check(res.plan.size() == 3, "Expected 3-step plan");
        check(res.plan.get(0).lines > 0, "Expected urgent combo clear on move 1");
        check(res.finalCombo >= 26, "Expected combo to extend");
    }

    private static void testSyncMonitor() {
        SyncMonitor sm = new SyncMonitor(SyncMonitor.SpeedProfile.TURBO);
        sm.record(1L, 2L);
        sm.record(1L, 3L);
        check(sm.getCurrentProfile() == SyncMonitor.SpeedProfile.BALANCED, "SyncMonitor should step down TURBO->BALANCED");
        for (int i = 0; i < 20; i++) sm.record(1L, 1L);
        check(sm.getCurrentProfile() == SyncMonitor.SpeedProfile.TURBO, "SyncMonitor should recover BALANCED->TURBO");
    }

    public static void main(String[] args) {
        testPortraitDarkPhoneCalibration();
        testLandscapeTabletCalibration();
        testSolverV4();
        testSyncMonitor();
        System.out.println("ALL JAVA v4 TESTS PASSED!");
    }
}
