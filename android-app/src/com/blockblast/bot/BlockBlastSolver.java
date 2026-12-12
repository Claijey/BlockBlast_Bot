package com.blockblast.bot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java Grandmaster v3 Block Blast vision + 64-bit bitboard solver.
 * Tailored to libtask.so (algo-cpp-sdk-all_prod) scoring & block-generation mechanics:
 * - O(1) bitboard evaluation (func_death_blcok shields, LimitHighCombo, LimitSmallBlock)
 * - Exact 3-move sliding combo window & super-linear multi-clear optimization
 * - Canonical 62-shape tray validation (orthogonal + diagonal shapes)
 * - Duplicate-permutation skipping, ply-2 transposition table, tiered InstinctHard rescue
 * Calibrated for 3200x2136 landscape tablet display (Xiaomi Pad).
 */
public final class BlockBlastSolver {

    public static final int EXPECTED_W = 3200;
    public static final int EXPECTED_H = 2136;

    // Board geometry (3200x2136 landscape, Block Blast centered)
    public static final int[] COL_X = {1136, 1269, 1401, 1534, 1666, 1799, 1931, 2064};
    public static final int[] ROW_Y = {460, 592, 724, 857, 990, 1122, 1255, 1376};

    // Board ROI for frame stabilization (covers full 8x8 grid + borders)
    public static final int BOARD_ROI_X0 = 1070;
    public static final int BOARD_ROI_X1 = 2130;
    public static final int BOARD_ROI_Y0 = 395;
    public static final int BOARD_ROI_Y1 = 1445;

    // Tray detection region
    public static final int TRAY_Y0 = 1580;
    public static final int TRAY_Y1 = 1930;
    public static final int TRAY_X0 = 1040;
    public static final int TRAY_X1 = 2180;
    public static final int TRAY_BG_LEFT_X0 = 800;
    public static final int TRAY_BG_LEFT_X1 = 860;
    public static final int TRAY_BG_RIGHT_X0 = 2340;
    public static final int TRAY_BG_RIGHT_X1 = 2400;

    // Drag calibration:
    // piece_cx = sx + 1.5 * (fx - sx)
    // piece_cy = sy + 1.5 * (fy - sy) - 302.5
    public static final double DRAG_SCALE = 1.5;
    public static final double DRAG_LIFT_Y = 302.5;

    // Bitboard masks
    public static final long[] ROW_MASKS = new long[8];
    public static final long[] COL_MASKS = new long[8];
    public static final long NOT_COL0;
    public static final long NOT_COL7;
    public static final long CENTER_4X4;

    private static final long COL_BITS_0_6 = 0x7F7F7F7F7F7F7F7FL;
    private static final long COL_BITS_0_5 = 0x3F3F3F3F3F3F3F3FL;
    private static final long COL_BITS_0_4 = 0x1F1F1F1F1F1F1F1FL;
    private static final long COL_BITS_0_3 = 0x0F0F0F0F0F0F0F0FL;

    // Precomputed 256-entry LUT for O(1) row/column gap & combo analysis
    private static final int[] LUT_FILLED = new int[256];
    private static final int[] LUT_MIN_EMPTY_RUN = new int[256];
    private static final int[] LUT_MAX_EMPTY_RUN = new int[256];
    private static final boolean[] LUT_SINGLE_GAP = new boolean[256];

    // Canonical (h, w, ncells, perimeter) signatures covering all 62 official libtask.so shapes
    private static final Set<Integer> VALID_SHAPE_SIGNATURES = new HashSet<>(64);

    static {
        for (int r = 0; r < 8; r++) {
            ROW_MASKS[r] = 0xFFL << (r * 8);
        }
        for (int c = 0; c < 8; c++) {
            long m = 0L;
            for (int r = 0; r < 8; r++) {
                m |= 1L << (r * 8 + c);
            }
            COL_MASKS[c] = m;
        }
        NOT_COL0 = ~COL_MASKS[0];
        NOT_COL7 = ~COL_MASKS[7];

        long c4 = 0L;
        for (int r = 2; r < 6; r++) {
            for (int c = 2; c < 6; c++) {
                c4 |= 1L << (r * 8 + c);
            }
        }
        CENTER_4X4 = c4;

        // Build 256-entry LINE_LUT
        for (int b = 0; b < 256; b++) {
            LUT_FILLED[b] = Integer.bitCount(b);
            int run = 0;
            int minR = 9;
            int maxR = 0;
            int runCount = 0;
            for (int bit = 0; bit < 8; bit++) {
                if ((b & (1 << bit)) == 0) {
                    run++;
                } else if (run > 0) {
                    if (run < minR) minR = run;
                    if (run > maxR) maxR = run;
                    runCount++;
                    run = 0;
                }
            }
            if (run > 0) {
                if (run < minR) minR = run;
                if (run > maxR) maxR = run;
                runCount++;
            }
            LUT_MIN_EMPTY_RUN[b] = (runCount > 0) ? minR : 0;
            LUT_MAX_EMPTY_RUN[b] = (runCount > 0) ? maxR : 0;
            LUT_SINGLE_GAP[b] = (runCount == 1);
        }

        // Canonical 62-shape signatures: (h, w, ncells, perimeter)
        int[][] sigs = {
            // Small blocks (IDs 1..6, 15, 27, 28, 37..41)
            {1, 1, 1, 4},
            {1, 2, 2, 6}, {2, 1, 2, 6},
            {1, 3, 3, 8}, {3, 1, 3, 8},
            {2, 2, 2, 8},
            {2, 2, 3, 8},
            {3, 3, 3, 12},
            // Standard blocks (IDs 7..14, 16..26, 29..36, 42..51)
            {2, 2, 4, 8},
            {1, 4, 4, 10}, {4, 1, 4, 10},
            {2, 3, 4, 10}, {3, 2, 4, 10},
            {1, 5, 5, 12}, {5, 1, 5, 12},
            {2, 3, 5, 12}, {3, 2, 5, 12},
            {3, 3, 5, 12},
            {2, 3, 6, 10}, {3, 2, 6, 10},
            {3, 3, 9, 12},
            // Special mode large rectangles (IDs 101..111)
            {5, 2, 10, 14}, {2, 5, 10, 14},
            {4, 2, 8, 12}, {2, 4, 8, 12},
            {5, 3, 15, 16}, {3, 5, 15, 16},
            {4, 3, 12, 14}, {3, 4, 12, 14},
            {5, 4, 20, 18}, {4, 5, 20, 18},
            {5, 5, 25, 20}
        };
        for (int[] s : sigs) {
            VALID_SHAPE_SIGNATURES.add(packSignature(s[0], s[1], s[2], s[3]));
        }
    }

    private BlockBlastSolver() {}

    private static int packSignature(int h, int w, int ncells, int perim) {
        return (h << 24) | (w << 16) | (ncells << 8) | perim;
    }

    public static final class Piece {
        public final double cx;
        public final double cy;
        public final int h;
        public final int w;
        public final int[][] cells;
        public final int ncells;
        public final int screenX0;
        public final int screenX1;
        public final int screenY0;
        public final int screenY1;
        public final long shapeMask;

        public Piece(double cx, double cy, int h, int w, int[][] cells,
                     int screenX0, int screenX1, int screenY0, int screenY1) {
            this.cx = cx;
            this.cy = cy;
            this.h = h;
            this.w = w;
            this.cells = cells;
            this.ncells = cells.length;
            this.screenX0 = screenX0;
            this.screenX1 = screenX1;
            this.screenY0 = screenY0;
            this.screenY1 = screenY1;
            long sm = 0L;
            for (int[] rc : cells) {
                sm |= 1L << (rc[0] * 8 + rc[1]);
            }
            this.shapeMask = sm;
        }
    }

    public static final class RoiDiff {
        public final double meanAbsDiff;
        public final double changedRatio;

        public RoiDiff(double meanAbsDiff, double changedRatio) {
            this.meanAbsDiff = meanAbsDiff;
            this.changedRatio = changedRatio;
        }
    }

    public static final class BoardReadResult {
        public final long board;
        public final int contaminatedCells;
        public final int flatEmptyCount;
        public final double maxInnerStd;

        public BoardReadResult(long board, int contaminatedCells, int flatEmptyCount, double maxInnerStd) {
            this.board = board;
            this.contaminatedCells = contaminatedCells;
            this.flatEmptyCount = flatEmptyCount;
            this.maxInnerStd = maxInnerStd;
        }
    }

    public static final class Placement {
        public final int r;
        public final int c;
        public final long mask;

        public Placement(int r, int c, long mask) {
            this.r = r;
            this.c = c;
            this.mask = mask;
        }
    }

    public static final class PlanStep {
        public final int pieceIdx;
        public final int r0;
        public final int c0;
        public final int lines;
        public final long boardAfter;

        public PlanStep(int pieceIdx, int r0, int c0, int lines, long boardAfter) {
            this.pieceIdx = pieceIdx;
            this.r0 = r0;
            this.c0 = c0;
            this.lines = lines;
            this.boardAfter = boardAfter;
        }
    }

    public static final class SolveResult {
        public final List<PlanStep> plan;
        public final int finalCombo;
        public final int finalMsc;

        public SolveResult(List<PlanStep> plan, int finalCombo, int finalMsc) {
            this.plan = plan;
            this.finalCombo = finalCombo;
            this.finalMsc = finalMsc;
        }
    }

    public static final class DragCoords {
        public final float sx, sy, fx, fy;

        public DragCoords(float sx, float sy, float fx, float fy) {
            this.sx = sx;
            this.sy = sy;
            this.fx = fx;
            this.fy = fy;
        }
    }

    /**
     * Validate normalized tray piece cells against canonical libtask.so shape invariants
     * (signature match, full bounding-box coverage, and single 8-connected component).
     */
    public static boolean isValidBlockShape(int[][] cells) {
        if (cells == null || cells.length == 0 || cells.length > 25) return false;
        int n = cells.length;
        boolean[][] grid = new boolean[6][6];
        int maxR = 0, maxC = 0;
        int rowBits = 0, colBits = 0;
        for (int[] rc : cells) {
            int r = rc[0], c = rc[1];
            if (r < 0 || r >= 6 || c < 0 || c >= 6) return false;
            if (grid[r][c]) return false; // duplicate cell
            grid[r][c] = true;
            if (r > maxR) maxR = r;
            if (c > maxC) maxC = c;
            rowBits |= 1 << r;
            colBits |= 1 << c;
        }
        int h = maxR + 1;
        int w = maxC + 1;
        if (rowBits != ((1 << h) - 1) || colBits != ((1 << w) - 1)) return false;

        int perim = 0;
        for (int[] rc : cells) {
            int r = rc[0], c = rc[1];
            perim += 4;
            if (r + 1 < h && grid[r + 1][c]) perim -= 2;
            if (c + 1 < w && grid[r][c + 1]) perim -= 2;
        }
        if (!VALID_SHAPE_SIGNATURES.contains(packSignature(h, w, n, perim))) {
            return false;
        }

        // Single 8-connected component BFS (supports orthogonal + diagonal IDs 37..41)
        boolean[][] visited = new boolean[h][w];
        int[] qR = new int[n];
        int[] qC = new int[n];
        int head = 0, tail = 0;
        qR[tail] = cells[0][0];
        qC[tail] = cells[0][1];
        tail++;
        visited[cells[0][0]][cells[0][1]] = true;

        while (head < tail) {
            int r = qR[head];
            int c = qC[head];
            head++;
            for (int dr = -1; dr <= 1; dr++) {
                int nr = r + dr;
                if (nr < 0 || nr >= h) continue;
                for (int dc = -1; dc <= 1; dc++) {
                    if (dr == 0 && dc == 0) continue;
                    int nc = c + dc;
                    if (nc < 0 || nc >= w) continue;
                    if (grid[nr][nc] && !visited[nr][nc]) {
                        visited[nr][nc] = true;
                        qR[tail] = nr;
                        qC[tail] = nc;
                        tail++;
                    }
                }
            }
        }
        return tail == n;
    }

    public static Placement[] makeShapePlacements(int[][] cells) {
        int h = 0, w = 0;
        long base = 0L;
        for (int[] rc : cells) {
            if (rc[0] + 1 > h) h = rc[0] + 1;
            if (rc[1] + 1 > w) w = rc[1] + 1;
            base |= 1L << (rc[0] * 8 + rc[1]);
        }
        int rows = 9 - h;
        int cols = 9 - w;
        if (rows <= 0 || cols <= 0) return new Placement[0];
        Placement[] out = new Placement[rows * cols];
        int k = 0;
        for (int r0 = 0; r0 < rows; r0++) {
            for (int c0 = 0; c0 < cols; c0++) {
                out[k++] = new Placement(r0, c0, base << (r0 * 8 + c0));
            }
        }
        return out;
    }

    public static RoiDiff computeBoardRoiDiff(int[] prevPixels, int[] currPixels, int imgW) {
        return computeRoiDiff(prevPixels, currPixels, imgW,
                BOARD_ROI_X0, BOARD_ROI_X1, BOARD_ROI_Y0, BOARD_ROI_Y1, 4, 18);
    }

    public static RoiDiff computeTrayRoiDiff(int[] prevPixels, int[] currPixels, int imgW) {
        return computeRoiDiff(prevPixels, currPixels, imgW,
                TRAY_X0, TRAY_X1, TRAY_Y0, TRAY_Y1, 4, 18);
    }

    private static RoiDiff computeRoiDiff(int[] prevPixels, int[] currPixels, int imgW,
                                          int x0, int x1, int y0, int y1, int stride, int pxThresh) {
        long sumDiff = 0L;
        long changed = 0L;
        long total = 0L;
        for (int y = y0; y < y1; y += stride) {
            int off = y * imgW;
            for (int x = x0; x < x1; x += stride) {
                int p1 = prevPixels[off + x];
                int p2 = currPixels[off + x];
                int dr = ((p1 >> 16) & 0xFF) - ((p2 >> 16) & 0xFF);
                int dg = ((p1 >> 8) & 0xFF) - ((p2 >> 8) & 0xFF);
                int db = (p1 & 0xFF) - (p2 & 0xFF);
                int l1 = (dr < 0 ? -dr : dr) + (dg < 0 ? -dg : dg) + (db < 0 ? -db : db);
                sumDiff += l1;
                if (l1 > pxThresh) changed++;
                total++;
            }
        }
        if (total == 0) return new RoiDiff(0.0, 0.0);
        return new RoiDiff((double) sumDiff / total, (double) changed / total);
    }

    public static boolean isPieceStillInTray(List<Piece> currentPieces, Piece dragged) {
        if (currentPieces == null || dragged == null) return false;
        for (Piece p : currentPieces) {
            if (Math.abs(p.cx - dragged.cx) <= 65.0) {
                if (p.shapeMask == dragged.shapeMask) return true;
                if (p.h == dragged.h && p.w == dragged.w && Math.abs(p.ncells - dragged.ncells) <= 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Checks whether board and tray backgrounds are visible.
     * Returns 1 (left margin clean), 2 (right margin clean), or 0 (hidden/ad/gameover).
     */
    public static int detectVisibleSide(int[] pixels, int imgW, int imgH) {
        if (imgW != EXPECTED_W || imgH != EXPECTED_H) {
            return 0;
        }
        if (checkMarginPair(pixels, imgW, 820, 920, 800, 900)) {
            return 1;
        }
        if (checkMarginPair(pixels, imgW, 2280, 2380, 2300, 2400)) {
            return 2;
        }
        return 0;
    }

    private static boolean checkMarginPair(int[] pixels, int imgW, int mX0, int mX1, int tX0, int tX1) {
        // stats = {overallMean, maxChannelMean, overallMaxStd, avgRowMaxStd}
        double[] mStats = regionPaletteStats(pixels, imgW, 600, 1200, mX0, mX1);
        double[] tStats = regionPaletteStats(pixels, imgW, 1700, 1820, tX0, tX1);

        // Horizontal smoothness: handles solid, dark, pastel, and steep vertical-gradient themes
        // while rejecting ads, home screens, or popups overlapping the margin.
        if (mStats[3] > 20.0 || tStats[3] > 20.0) return false;
        if (mStats[2] > 55.0 || tStats[2] > 55.0) return false;

        // Only reject truly pitch-black dead screens (R<10 && G<10 && B<10 everywhere)
        // so dark navy / obsidian / midnight / neon themes work seamlessly.
        if (mStats[1] < 10.0 && tStats[1] < 10.0) return false;

        // Allow smooth vertical-gradient brightness transition from board side to tray side
        if (Math.abs(mStats[0] - tStats[0]) > 95.0) return false;
        return true;
    }

    // returns {overallMean, maxChannelMean, overallMaxStd, avgRowMaxStd}
    private static double[] regionPaletteStats(int[] pixels, int imgW, int y0, int y1, int x0, int x1) {
        long sumR = 0, sumG = 0, sumB = 0;
        long sumSqR = 0, sumSqG = 0, sumSqB = 0;
        long n = 0;

        double rowStdSum = 0.0;
        int rowCount = 0;
        int rowW = x1 - x0;

        for (int y = y0; y < y1; y += 2) {
            int rowOff = y * imgW;
            long rSum = 0, gSum = 0, bSum = 0;
            long rSq = 0, gSq = 0, bSq = 0;
            for (int x = x0; x < x1; x++) {
                int argb = pixels[rowOff + x];
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                rSum += r; gSum += g; bSum += b;
                rSq += (long) r * r;
                gSq += (long) g * g;
                bSq += (long) b * b;
            }
            sumR += rSum; sumG += gSum; sumB += bSum;
            sumSqR += rSq; sumSqG += gSq; sumSqB += bSq;
            n += rowW;

            double rm = (double) rSum / rowW;
            double gm = (double) gSum / rowW;
            double bm = (double) bSum / rowW;
            double rSd = Math.sqrt(Math.max(0.0, (double) rSq / rowW - rm * rm));
            double gSd = Math.sqrt(Math.max(0.0, (double) gSq / rowW - gm * gm));
            double bSd = Math.sqrt(Math.max(0.0, (double) bSq / rowW - bm * bm));
            rowStdSum += Math.max(rSd, Math.max(gSd, bSd));
            rowCount++;
        }

        double meanR = (double) sumR / n;
        double meanG = (double) sumG / n;
        double meanB = (double) sumB / n;
        double stdR = Math.sqrt(Math.max(0.0, (double) sumSqR / n - meanR * meanR));
        double stdG = Math.sqrt(Math.max(0.0, (double) sumSqG / n - meanG * meanG));
        double stdB = Math.sqrt(Math.max(0.0, (double) sumSqB / n - meanB * meanB));
        double overallMean = (meanR + meanG + meanB) / 3.0;
        double maxChannelMean = Math.max(meanR, Math.max(meanG, meanB));
        double overallMaxStd = Math.max(stdR, Math.max(stdG, stdB));
        double avgRowMaxStd = (rowCount > 0) ? (rowStdSum / rowCount) : 0.0;
        return new double[] {overallMean, maxChannelMean, overallMaxStd, avgRowMaxStd};
    }

    public static long readBoard(int[] pixels, int imgW) {
        return readBoardDetailed(pixels, imgW).board;
    }

    /**
     * Effect-resistant, palette-agnostic 8x8 board reader.
     * Distinguishes solid filled blocks from translucent text ("Perfect!"/"Good!") or particle overlays
     * using interior pixel coverage, 4-quadrant agreement, and inner face uniformity (std).
     */
    public static BoardReadResult readBoardDetailed(int[] pixels, int imgW) {
        double[] midR = new double[64];
        double[] midG = new double[64];
        double[] midB = new double[64];
        double[] innerStds = new double[64];
        double[] bevelStds = new double[64];

        for (int r = 0; r < 8; r++) {
            int ry = ROW_Y[r];
            for (int c = 0; c < 8; c++) {
                int cx = COL_X[c];
                int idx = r * 8 + c;

                long sR = 0, sG = 0, sB = 0;
                long sSqR = 0, sSqG = 0, sSqB = 0;
                int cnt = 0;
                for (int y = ry - 22; y < ry + 22; y += 2) {
                    int off = y * imgW;
                    for (int x = cx - 22; x < cx + 22; x += 2) {
                        int argb = pixels[off + x];
                        int pr = (argb >> 16) & 0xFF;
                        int pg = (argb >> 8) & 0xFF;
                        int pb = argb & 0xFF;
                        sR += pr; sG += pg; sB += pb;
                        sSqR += (long) pr * pr;
                        sSqG += (long) pg * pg;
                        sSqB += (long) pb * pb;
                        cnt++;
                    }
                }
                double mR = (double) sR / cnt;
                double mG = (double) sG / cnt;
                double mB = (double) sB / cnt;
                midR[idx] = mR;
                midG[idx] = mG;
                midB[idx] = mB;
                double iSdR = Math.sqrt(Math.max(0.0, (double) sSqR / cnt - mR * mR));
                double iSdG = Math.sqrt(Math.max(0.0, (double) sSqG / cnt - mG * mG));
                double iSdB = Math.sqrt(Math.max(0.0, (double) sSqB / cnt - mB * mB));
                innerStds[idx] = iSdR + iSdG + iSdB;

                long bR = 0, bG = 0, bB = 0;
                long bSqR = 0, bSqG = 0, bSqB = 0;
                int bCnt = 0;
                for (int y = ry - 20; y < ry + 42; y += 2) {
                    int off = y * imgW;
                    for (int x = cx - 30; x < cx + 30; x += 2) {
                        int argb = pixels[off + x];
                        int pr = (argb >> 16) & 0xFF;
                        int pg = (argb >> 8) & 0xFF;
                        int pb = argb & 0xFF;
                        bR += pr; bG += pg; bB += pb;
                        bSqR += (long) pr * pr;
                        bSqG += (long) pg * pg;
                        bSqB += (long) pb * pb;
                        bCnt++;
                    }
                }
                double bmR = (double) bR / bCnt;
                double bmG = (double) bG / bCnt;
                double bmB = (double) bB / bCnt;
                double sdR = Math.sqrt(Math.max(0.0, (double) bSqR / bCnt - bmR * bmR));
                double sdG = Math.sqrt(Math.max(0.0, (double) bSqG / bCnt - bmG * bmG));
                double sdB = Math.sqrt(Math.max(0.0, (double) bSqB / bCnt - bmB * bmB));
                bevelStds[idx] = sdR + sdG + sdB;
            }
        }

        double flatBevelThresh = 15.0;
        double flatInnerThresh = 15.0;
        int flatCount = 0;
        for (int i = 0; i < 64; i++) {
            if (bevelStds[i] < flatBevelThresh && innerStds[i] < flatInnerThresh) flatCount++;
        }
        // Relaxed calibration fallback for textured/patterned board themes
        if (flatCount == 0) {
            flatBevelThresh = 26.0;
            flatInnerThresh = 22.0;
            for (int i = 0; i < 64; i++) {
                if (bevelStds[i] < flatBevelThresh && innerStds[i] < flatInnerThresh) flatCount++;
            }
        }

        long board = 0L;
        int contaminatedCells = 0;
        double maxInnerStd = 0.0;
        for (int i = 0; i < 64; i++) {
            if (innerStds[i] > maxInnerStd) maxInnerStd = innerStds[i];
        }

        if (flatCount > 0) {
            double[] fR = new double[flatCount];
            double[] fG = new double[flatCount];
            double[] fB = new double[flatCount];
            int k = 0;
            for (int i = 0; i < 64; i++) {
                if (bevelStds[i] < flatBevelThresh && innerStds[i] < flatInnerThresh) {
                    fR[k] = midR[i];
                    fG[k] = midG[i];
                    fB[k] = midB[i];
                    k++;
                }
            }
            double emptyR = median(fR);
            double emptyG = median(fG);
            double emptyB = median(fB);

            for (int r = 0; r < 8; r++) {
                int ry = ROW_Y[r];
                for (int c = 0; c < 8; c++) {
                    int cx = COL_X[c];
                    int idx = r * 8 + c;

                    int nonEmptyPx = 0;
                    int totalPx = 0;
                    long[] qSumR = new long[4];
                    long[] qSumG = new long[4];
                    long[] qSumB = new long[4];
                    int[] qCnt = new int[4];

                    for (int dy = -32; dy < 32; dy += 2) {
                        int off = (ry + dy) * imgW;
                        int qRow = (dy < 0) ? 0 : 2;
                        for (int dx = -32; dx < 32; dx += 2) {
                            int argb = pixels[off + (cx + dx)];
                            int pr = (argb >> 16) & 0xFF;
                            int pg = (argb >> 8) & 0xFF;
                            int pb = argb & 0xFF;

                            double l1 = Math.abs(pr - emptyR) + Math.abs(pg - emptyG) + Math.abs(pb - emptyB);
                            if (l1 > 26.0) nonEmptyPx++;
                            totalPx++;

                            int qi = qRow + ((dx < 0) ? 0 : 1);
                            qSumR[qi] += pr;
                            qSumG[qi] += pg;
                            qSumB[qi] += pb;
                            qCnt[qi]++;
                        }
                    }

                    double diffCoverage = (totalPx > 0) ? ((double) nonEmptyPx / totalPx) : 0.0;
                    double meanDiff = Math.abs(midR[idx] - emptyR)
                            + Math.abs(midG[idx] - emptyG)
                            + Math.abs(midB[idx] - emptyB);

                    int nonEmptyQuads = 0;
                    for (int qi = 0; qi < 4; qi++) {
                        if (qCnt[qi] == 0) continue;
                        double qR = (double) qSumR[qi] / qCnt[qi];
                        double qG = (double) qSumG[qi] / qCnt[qi];
                        double qB = (double) qSumB[qi] / qCnt[qi];
                        double qDiff = Math.abs(qR - emptyR) + Math.abs(qG - emptyG) + Math.abs(qB - emptyB);
                        if (qDiff > 24.0) nonEmptyQuads++;
                    }

                    boolean partialOverlay = (diffCoverage >= 0.10 && diffCoverage < 0.78);
                    boolean sharpTextOverlay = (innerStds[idx] > 48.0);
                    if (partialOverlay || sharpTextOverlay) {
                        contaminatedCells++;
                    }

                    boolean highContrastFake = (innerStds[idx] > 55.0 && diffCoverage < 0.92);
                    if (diffCoverage >= 0.78 && meanDiff > 24.0 && nonEmptyQuads >= 3 && !highContrastFake) {
                        board |= 1L << idx;
                    }
                }
            }
            return new BoardReadResult(board, contaminatedCells, flatCount, maxInnerStd);
        }

        for (int i = 0; i < 64; i++) {
            if (innerStds[i] > 48.0) contaminatedCells++;
            if (bevelStds[i] >= 15.0) {
                board |= 1L << i;
            }
        }
        return new BoardReadResult(board, contaminatedCells, 0, maxInnerStd);
    }

    private static double median(double[] arr) {
        Arrays.sort(arr);
        int n = arr.length;
        if ((n & 1) == 1) return arr[n / 2];
        return 0.5 * (arr[n / 2 - 1] + arr[n / 2]);
    }

    public static List<Piece> readTray(int[] pixels, int imgW, int bgSide) {
        return readTray(pixels, imgW, bgSide, true);
    }

    /**
     * Detect remaining pieces in the tray with canonical 62-shape validation.
     * @param bgSide 1 = use left margin for background, 2 = use right margin
     * @param validateShapes if true, rejects the frame if any detected piece fails canonical shape check
     */
    public static List<Piece> readTray(int[] pixels, int imgW, int bgSide, boolean validateShapes) {
        int trayH = TRAY_Y1 - TRAY_Y0;
        int trayW = TRAY_X1 - TRAY_X0;
        int bgX0 = (bgSide == 2) ? TRAY_BG_RIGHT_X0 : TRAY_BG_LEFT_X0;
        int bgX1 = (bgSide == 2) ? TRAY_BG_RIGHT_X1 : TRAY_BG_LEFT_X1;
        int bgW = bgX1 - bgX0;

        boolean[] isBlock = new boolean[trayH * trayW];
        boolean[] colHas = new boolean[trayW];

        for (int dy = 0; dy < trayH; dy++) {
            int y = TRAY_Y0 + dy;
            int rowOff = y * imgW;

            int sumR = 0, sumG = 0, sumB = 0;
            for (int x = bgX0; x < bgX1; x++) {
                int argb = pixels[rowOff + x];
                sumR += (argb >> 16) & 0xFF;
                sumG += (argb >> 8) & 0xFF;
                sumB += argb & 0xFF;
            }
            float bgR = (float) sumR / bgW;
            float bgG = (float) sumG / bgW;
            float bgB = (float) sumB / bgW;
            float divR = Math.max(bgR, 1.0f);
            float divG = Math.max(bgG, 1.0f);
            float divB = Math.max(bgB, 1.0f);

            int blkRowOff = dy * trayW;
            for (int dx = 0; dx < trayW; dx++) {
                int argb = pixels[rowOff + TRAY_X0 + dx];
                float r = (argb >> 16) & 0xFF;
                float g = (argb >> 8) & 0xFF;
                float b = argb & 0xFF;

                float diff = Math.abs(r - bgR) + Math.abs(g - bgG) + Math.abs(b - bgB);
                if (diff > 36.0f) {
                    boolean darker = (r < bgR) && (g < bgG) && (b < bgB);
                    boolean isShadow = false;
                    if (darker) {
                        float rr = r / divR;
                        float rg = g / divG;
                        float rb = b / divB;
                        float rMax = Math.max(rr, Math.max(rg, rb));
                        float rMin = Math.min(rr, Math.min(rg, rb));
                        if ((rMax - rMin) < 0.14f && rMin > 0.25f) {
                            isShadow = true;
                        }
                    }
                    if (!isShadow) {
                        isBlock[blkRowOff + dx] = true;
                        colHas[dx] = true;
                    }
                }
            }
        }

        // Find contiguous horizontal segments >= 12px
        List<int[]> rawSegs = new ArrayList<>();
        boolean inS = false;
        int start = 0;
        for (int i = 0; i < trayW; i++) {
            if (colHas[i] && !inS) {
                start = i;
                inS = true;
            } else if (!colHas[i] && inS) {
                if (i - start >= 12) {
                    rawSegs.add(new int[] {start, i - 1});
                }
                inS = false;
            }
        }
        if (inS && trayW - start >= 12) {
            rawSegs.add(new int[] {start, trayW - 1});
        }

        // Merge segments separated by thin seams (<= 18px, handles diagonal pieces IDs 37..41)
        List<int[]> merged = new ArrayList<>();
        for (int[] seg : rawSegs) {
            if (!merged.isEmpty() && (seg[0] - merged.get(merged.size() - 1)[1]) <= 18) {
                merged.get(merged.size() - 1)[1] = seg[1];
            } else {
                merged.add(new int[] {seg[0], seg[1]});
            }
        }

        List<Piece> pieces = new ArrayList<>();
        for (int[] seg : merged) {
            int x0 = seg[0], x1 = seg[1];
            if (x1 - x0 + 1 < 25) continue;

            int yMin = Integer.MAX_VALUE;
            int yMax = -1;
            int yCount = 0;
            for (int dy = 0; dy < trayH; dy++) {
                int blkRowOff = dy * trayW;
                boolean has = false;
                for (int dx = x0; dx <= x1; dx++) {
                    if (isBlock[blkRowOff + dx]) {
                        has = true;
                        break;
                    }
                }
                if (has) {
                    if (dy < yMin) yMin = dy;
                    if (dy > yMax) yMax = dy;
                    yCount++;
                }
            }
            if (yCount < 25) continue;

            int y0 = yMin, y1 = yMax;
            int w = x1 - x0 + 1;
            int h = y1 - y0 + 1;

            int ncols = Math.max(1, Math.min(5, (int) Math.round((w - 5) / 59.0)));
            int nrows = Math.max(1, Math.min(5, (int) Math.round((h - 12) / 59.0)));

            double cx = TRAY_X0 + (x0 + x1) / 2.0;
            double cy = TRAY_Y0 + (y0 + y1) / 2.0;

            List<int[]> cellList = new ArrayList<>();
            for (int r = 0; r < nrows; r++) {
                int py = (int) Math.round(y0 + (r + 0.48) * h / nrows);
                for (int c = 0; c < ncols; c++) {
                    int px = (int) Math.round(x0 + (c + 0.5) * w / ncols);
                    int py0 = Math.max(0, py - 12);
                    int py1 = Math.min(trayH, py + 12);
                    int px0 = Math.max(0, px - 12);
                    int px1 = Math.min(trayW, px + 12);
                    int hit = 0, total = 0;
                    for (int yy = py0; yy < py1; yy++) {
                        int off = yy * trayW;
                        for (int xx = px0; xx < px1; xx++) {
                            if (isBlock[off + xx]) hit++;
                            total++;
                        }
                    }
                    if (total > 0 && ((double) hit / total) > 0.35) {
                        cellList.add(new int[] {r, c});
                    }
                }
            }

            if (!cellList.isEmpty()) {
                int minR = Integer.MAX_VALUE, minC = Integer.MAX_VALUE;
                for (int[] rc : cellList) {
                    if (rc[0] < minR) minR = rc[0];
                    if (rc[1] < minC) minC = rc[1];
                }
                int[][] cells = new int[cellList.size()][2];
                int maxR = 0, maxC = 0;
                for (int i = 0; i < cellList.size(); i++) {
                    int rr = cellList.get(i)[0] - minR;
                    int cc = cellList.get(i)[1] - minC;
                    cells[i][0] = rr;
                    cells[i][1] = cc;
                    if (rr > maxR) maxR = rr;
                    if (cc > maxC) maxC = cc;
                }
                if (validateShapes && !isValidBlockShape(cells)) {
                    // Reject partial/corrupted animation frame so caller retries cleanly
                    return new ArrayList<>();
                }
                pieces.add(new Piece(
                        cx, cy, maxR + 1, maxC + 1, cells,
                        TRAY_X0 + x0, TRAY_X0 + x1, TRAY_Y0 + y0, TRAY_Y0 + y1
                ));
            }
        }
        return pieces;
    }

    /**
     * Place mask on board, clear full rows/cols.
     * Outputs {newBoard, linesCleared} in outBoardAndLines.
     */
    public static void applyMove(long board, long mask, long[] outBoardAndLines) {
        long nb = board | mask;
        long clearMask = 0L;
        int lines = 0;
        for (int i = 0; i < 8; i++) {
            long rm = ROW_MASKS[i];
            if ((nb & rm) == rm) {
                clearMask |= rm;
                lines++;
            }
        }
        for (int i = 0; i < 8; i++) {
            long cm = COL_MASKS[i];
            if ((nb & cm) == cm) {
                clearMask |= cm;
                lines++;
            }
        }
        if (clearMask != 0L) {
            nb &= ~clearMask;
        }
        outBoardAndLines[0] = nb;
        outBoardAndLines[1] = lines;
    }

    private static long expand3x3Footprint(long topLeftBit) {
        long r0 = topLeftBit | (topLeftBit << 1) | (topLeftBit << 2);
        return r0 | (r0 << 8) | (r0 << 16);
    }

    private static long expand1x5Footprint(long topLeftBit) {
        return topLeftBit
                | (topLeftBit << 1)
                | (topLeftBit << 2)
                | (topLeftBit << 3)
                | (topLeftBit << 4);
    }

    private static long expand5x1Footprint(long topLeftBit) {
        return topLeftBit
                | (topLeftBit << 8)
                | (topLeftBit << 16)
                | (topLeftBit << 24)
                | (topLeftBit << 32);
    }

    public static int extractColByte(long b, int c) {
        long x = (b >>> c) & 0x0101010101010101L;
        return (int) ((x * 0x0102040810204080L) >>> 56);
    }

    /**
     * O(1) check whether board satisfies func_death_blcok (PID 24001) immunity invariants (3x3, 1x5, 5x1).
     */
    public static boolean hasCoreShields(long b) {
        long empty = ~b;
        long h2 = empty & (empty >>> 1) & COL_BITS_0_6;
        long h3 = h2 & (empty >>> 2) & COL_BITS_0_5;
        if ((h3 & (h3 >>> 8) & (h3 >>> 16)) == 0L) return false;
        long h5 = h3 & (empty >>> 3) & COL_BITS_0_4 & (empty >>> 4) & COL_BITS_0_3;
        if (h5 == 0L) return false;
        long v2 = empty & (empty >>> 8);
        long v3 = v2 & (empty >>> 16);
        long v5 = v3 & (empty >>> 24) & (empty >>> 32);
        return v5 != 0L;
    }

    public static double evalBoard(long b) {
        return evalBoard(b, 0, false);
    }

    /**
     * O(1) bitboard evaluation tailored to libtask.so mechanics:
     * - func_death_blcok (PID 24001) immunity via 3x3 + 1x5 + 5x1 disjoint shields
     * - LimitHighCombo (PID 12008) defense (avoid minGap >= 5, maintain 1..3 staggered ready lines)
     * - LimitSmallBlock (score >= 2000/3000) defense (exact 1-, 2-, and 3-cell enclosed cavity penalties)
     * - Controlled occupancy band (12..26 combo ammo zone at high combo) vs. All-Clear at low combo
     */
    public static double evalBoard(long b, int combo, boolean highScoreRegime) {
        if (b == 0L) {
            if (combo <= 2) return 900.0;
            return -180.0 - 35.0 * Math.min(combo, 30);
        }

        int cnt = Long.bitCount(b);
        double score;
        if (combo >= 3) {
            if (cnt < 12) {
                score = -9.0 * (12 - cnt);
            } else if (cnt <= 26) {
                score = -1.1 * (cnt - 12);
            } else {
                int over = cnt - 26;
                score = -15.4 - 4.2 * over - 1.15 * (over * over);
            }
        } else {
            int over = Math.max(0, cnt - 16);
            score = -1.6 * cnt - 0.55 * (over * over);
        }

        long empty = ~b;

        // O(1) killer-shape fit counts via unsigned bitboard shifts
        long h2 = empty & (empty >>> 1) & COL_BITS_0_6;
        long h3 = h2 & (empty >>> 2) & COL_BITS_0_5;
        long h4 = h3 & (empty >>> 3) & COL_BITS_0_4;
        long h5 = h4 & (empty >>> 4) & COL_BITS_0_3;

        long v2 = empty & (empty >>> 8);
        long v3 = v2 & (empty >>> 16);
        long v4 = v3 & (empty >>> 24);
        long v5 = v4 & (empty >>> 32);

        long sq2x2 = h2 & (h2 >>> 8);
        long r2x3 = h3 & (h3 >>> 8);
        long r3x2 = sq2x2 & (h2 >>> 16);
        long sq3x3 = r2x3 & (h3 >>> 16);

        int fit3x3 = Long.bitCount(sq3x3);
        int fit1x5 = Long.bitCount(h5);
        int fit5x1 = Long.bitCount(v5);
        int fit1x4 = Long.bitCount(h4);
        int fit4x1 = Long.bitCount(v4);
        int fit2x2 = Long.bitCount(sq2x2);
        int fit2x3 = Long.bitCount(r2x3);
        int fit3x2 = Long.bitCount(r3x2);

        // Primary func_death_blcok (PID 24001) shield: keep 3x3, 1x5, and 5x1 open
        if (fit3x3 == 0) {
            score -= 2800.0;
        } else if (fit3x3 == 1) {
            score -= 340.0;
        } else {
            score += Math.min(fit3x3, 10) * 20.0;
        }

        if (fit1x5 == 0) {
            score -= 1400.0;
            if (fit1x4 == 0) score -= 600.0;
        } else if (fit1x5 == 1) {
            score -= 100.0;
        } else {
            score += Math.min(fit1x5, 10) * 11.0;
        }

        if (fit5x1 == 0) {
            score -= 1400.0;
            if (fit4x1 == 0) score -= 600.0;
        } else if (fit5x1 == 1) {
            score -= 100.0;
        } else {
            score += Math.min(fit5x1, 10) * 11.0;
        }

        // Penalize overlapping single-pocket shields
        if (fit3x3 == 1 && (fit1x5 == 1 || fit5x1 == 1)) {
            long fp3 = expand3x3Footprint(sq3x3);
            if (fit1x5 == 1 && (fp3 & expand1x5Footprint(h5)) != 0L) {
                score -= 180.0;
            }
            if (fit5x1 == 1 && (fp3 & expand5x1Footprint(v5)) != 0L) {
                score -= 180.0;
            }
        }

        if (fit2x2 == 0) {
            score -= 1500.0;
        } else {
            score += Math.min(fit2x2, 12) * 6.0;
        }

        if (fit2x3 == 0) score -= 500.0;
        if (fit3x2 == 0) score -= 500.0;

        // 4 Big 3x3 L-shapes (IDs 12, 21, 23, 24) in O(1)
        long h3Bot = h3 >>> 16;
        long v3Right = v3 >>> 2;
        int lFits = ((v3 & h3Bot) != 0L ? 1 : 0)
                + ((v3Right & h3Bot) != 0L ? 1 : 0)
                + ((h3 & v3) != 0L ? 1 : 0)
                + ((h3 & v3Right) != 0L ? 1 : 0);
        score += lFits * 45.0;
        if (lFits < 4) {
            score -= (4 - lFits) * 180.0;
        }

        // Smoothness / low fragmentation
        int hTrans = Long.bitCount((b ^ (b >>> 1)) & NOT_COL7);
        int vTrans = Long.bitCount(b ^ (b >>> 8));
        score -= 4.8 * (hTrans + vTrans);

        // Orthogonal empty-neighbor bitmasks for exact 1-, 2-, and 3-cell enclosed cavity detection
        // Bit i = r*8 + c: down=i+8 (>>>8), up=i-8 (<<8), right=i+1 (>>>1 & NOT_COL7), left=i-1 (<<1 & NOT_COL0)
        long nbrDown = empty >>> 8;
        long nbrUp = empty << 8;
        long nbrRight = (empty >>> 1) & NOT_COL7;
        long nbrLeft = (empty << 1) & NOT_COL0;

        long anyNbr = nbrUp | nbrDown | nbrLeft | nbrRight;
        long iso0 = empty & ~anyNbr;

        long twoOrMore = (nbrUp & nbrDown)
                | (nbrUp & nbrLeft)
                | (nbrUp & nbrRight)
                | (nbrDown & nbrLeft)
                | (nbrDown & nbrRight)
                | (nbrLeft & nbrRight);
        long threeOrMore = (nbrUp & nbrDown & nbrLeft)
                | (nbrUp & nbrDown & nbrRight)
                | (nbrUp & nbrLeft & nbrRight)
                | (nbrDown & nbrLeft & nbrRight);
        long deadEnds = empty & anyNbr & ~twoOrMore;

        // Exact 2-cell enclosed cavities (unfillable after LimitSmallBlock removes 1x2/2x1)
        long onlyR = empty & nbrRight & ~(nbrUp | nbrDown | nbrLeft);
        long onlyL = empty & nbrLeft & ~(nbrUp | nbrDown | nbrRight);
        int iso2H = Long.bitCount(onlyR & (onlyL >>> 1) & COL_BITS_0_6);

        long onlyD = empty & nbrDown & ~(nbrUp | nbrLeft | nbrRight);
        long onlyU = empty & nbrUp & ~(nbrDown | nbrLeft | nbrRight);
        int iso2V = Long.bitCount(onlyD & (onlyU >>> 8));
        int iso2Cnt = iso2H + iso2V;

        // Exact 3-cell enclosed cavities (1x3, 3x1, and all 4 small-L pockets)
        long nonDeadEmpty = empty & ~deadEnds;
        long hasNonDeadNbr = (nonDeadEmpty >>> 8)
                | (nonDeadEmpty << 8)
                | ((nonDeadEmpty >>> 1) & NOT_COL7)
                | ((nonDeadEmpty << 1) & NOT_COL0);
        long deg2 = empty & twoOrMore & ~threeOrMore;
        int iso3Cnt = Long.bitCount(deg2 & ~hasNonDeadNbr);

        double holeMult = (highScoreRegime || combo >= 5) ? 1.45 : 1.0;
        score -= (75.0 * holeMult) * Long.bitCount(iso0);
        score -= (55.0 * holeMult) * iso2Cnt;
        score -= (42.0 * holeMult) * iso3Cnt;
        score -= 18.0 * Long.bitCount(deadEnds);

        // Keep central 4x4 open
        score += 4.5 * Long.bitCount(empty & CENTER_4X4);

        // Row & column gap analysis via O(1) 256-entry LUT
        int minRowGap = 9;
        int minColGap = 9;
        int readyLines = 0;
        double readyBonus = 0.0;
        boolean boardSafe = (fit3x3 >= 1 && fit1x5 >= 1 && fit5x1 >= 1);

        for (int r = 0; r < 8; r++) {
            int rb = (int) ((b >>> (r * 8)) & 0xFFL);
            int minR = LUT_MIN_EMPTY_RUN[rb];
            if (minR > 0 && minR < minRowGap) minRowGap = minR;
            if (boardSafe && LUT_SINGLE_GAP[rb]) {
                int filled = LUT_FILLED[rb];
                if (filled == 7) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? 52.0 : 22.0;
                } else if (filled == 6) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? 36.0 : 14.0;
                } else if (filled == 5 && combo >= 3) {
                    readyBonus += 16.0;
                }
            }
        }

        for (int c = 0; c < 8; c++) {
            int cb = extractColByte(b, c);
            int minC = LUT_MIN_EMPTY_RUN[cb];
            if (minC > 0 && minC < minColGap) minColGap = minC;
            if (boardSafe && LUT_SINGLE_GAP[cb]) {
                int filled = LUT_FILLED[cb];
                if (filled == 7) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? 52.0 : 22.0;
                } else if (filled == 6) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? 36.0 : 14.0;
                } else if (filled == 5 && combo >= 3) {
                    readyBonus += 16.0;
                }
            }
        }

        if (readyLines > 3) {
            readyBonus *= 3.0 / readyLines;
        }
        score += readyBonus;

        // LimitHighCombo (PID 12008) defense: penalize minGap >= 5 while combo is active
        if (combo >= 3 && minRowGap >= 5 && minColGap >= 5) {
            score -= 150.0;
        }

        return score;
    }

    /**
     * Advance (combo, movesSinceClear) across a single piece placement (3-move sliding window).
     * Packs result as out[0] = nextCombo, out[1] = nextMsc.
     */
    public static void advanceComboState(int curCombo, int curMsc, int linesCleared, int[] outComboMsc) {
        if (linesCleared > 0) {
            outComboMsc[0] = (curCombo > 0 && curMsc < 3) ? (curCombo + 1) : 1;
            outComboMsc[1] = 0;
        } else {
            int nextMsc = curMsc + 1;
            outComboMsc[0] = (nextMsc >= 3) ? 0 : curCombo;
            outComboMsc[1] = nextMsc;
        }
    }

    public static long estimateStepPoints(int ncells, int lines, int newCombo, long boardAfter) {
        long pts = ncells;
        if (lines > 0) {
            long multiBase = (lines == 1) ? 10L : (10L * lines * (lines - 1));
            pts += multiBase * Math.max(1, newCombo);
            if (boardAfter == 0L) {
                pts += 300L;
            }
        }
        return pts;
    }

    private static double moveImmediateReward(int lines, long boardAfter, int newCombo, int startCombo) {
        if (lines == 0) return 0.0;
        double comboScale = 1.0 + 0.14 * Math.min(newCombo, 40);
        double pts = (115.0 * lines + 135.0 * (lines * (lines - 1) / 2.0)) * comboScale;
        if (boardAfter == 0L && startCombo <= 2) {
            pts += 500.0;
        }
        return pts;
    }

    private static double roundTerminalComboReward(int startCombo, int finalCombo, int finalMsc, int clearSteps) {
        double bonus = 0.0;
        if (startCombo > 0 && finalCombo == 0) {
            bonus -= 450.0 + 65.0 * Math.min(startCombo, 50);
        } else if (finalCombo > startCombo) {
            bonus += 300.0 + 32.0 * Math.min(finalCombo, 40);
        }

        if (finalCombo > 0) {
            int bufferLeft = Math.max(0, 2 - finalMsc);
            bonus += bufferLeft * (35.0 + 6.0 * Math.min(finalCombo, 40));
        }

        if (clearSteps > 1) {
            bonus -= 35.0 * (clearSteps - 1);
        }
        return bonus;
    }

    private static final class Cand {
        final double score;
        final double rew;
        final int r, c, lines;
        final long board;
        final int combo;
        final int msc;

        Cand(double score, double rew, int r, int c, int lines, long board, int combo, int msc) {
            this.score = score;
            this.rew = rew;
            this.r = r;
            this.c = c;
            this.lines = lines;
            this.board = board;
            this.combo = combo;
            this.msc = msc;
        }
    }

    private static final class Ply2Key {
        final long board;
        final int packedMeta;

        Ply2Key(int idx2, long board, int combo, int msc, int clearSteps) {
            this.board = board;
            this.packedMeta = (idx2 << 24) | ((combo & 0xFFFF) << 8) | ((msc & 0xF) << 4) | (clearSteps & 0xF);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Ply2Key)) return false;
            Ply2Key k = (Ply2Key) o;
            return board == k.board && packedMeta == k.packedMeta;
        }

        @Override
        public int hashCode() {
            return (int) (board ^ (board >>> 32)) * 31 + packedMeta;
        }
    }

    private static final Comparator<Cand> CAND_DESC = (a, b) -> Double.compare(b.score, a.score);

    public static List<PlanStep> solveRound(long board, List<Piece> pieces) {
        return solveRound(board, pieces, 0, 0, false).plan;
    }

    public static SolveResult solveRound(long board, List<Piece> pieces,
                                         int combo, int movesSinceClear, boolean highScoreRegime) {
        return solveRoundInternal(board, pieces, combo, movesSinceClear, highScoreRegime, false, 0);
    }

    private static SolveResult solveRoundInternal(long board, List<Piece> pieces,
                                                  int combo, int movesSinceClear,
                                                  boolean highScoreRegime,
                                                  boolean exhaustive, int beamTier) {
        int n = pieces.size();
        if (n == 0) {
            return new SolveResult(new ArrayList<>(), 0, movesSinceClear);
        }

        Placement[][] placementsByIdx = new Placement[n][];
        long[] shapeKeys = new long[n];
        for (int i = 0; i < n; i++) {
            Piece p = pieces.get(i);
            placementsByIdx[i] = makeShapePlacements(p.cells);
            shapeKeys[i] = p.shapeMask;
        }

        // Deduplicate permutations of identical shapes
        int[][] allPerms;
        if (n == 1) {
            allPerms = new int[][] {{0}};
        } else if (n == 2) {
            allPerms = new int[][] {{0, 1}, {1, 0}};
        } else {
            allPerms = new int[][] {
                {0, 1, 2}, {0, 2, 1}, {1, 0, 2},
                {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
            };
        }
        List<int[]> uniquePerms = new ArrayList<>(allPerms.length);
        Set<String> seenPermKeys = new HashSet<>();
        for (int[] perm : allPerms) {
            StringBuilder pk = new StringBuilder(32);
            for (int idx : perm) {
                pk.append(shapeKeys[idx]).append(',');
            }
            if (seenPermKeys.add(pk.toString())) {
                uniquePerms.add(perm);
            }
        }

        final int k1Top, k1Clr, k2Top, k2Clr;
        if (exhaustive || beamTier >= 2) {
            k1Top = 999; k1Clr = 0; k2Top = 999; k2Clr = 0;
        } else if (beamTier == 1) {
            k1Top = 36; k1Clr = 10; k2Top = 20; k2Clr = 8;
        } else {
            k1Top = 18; k1Clr = 6; k2Top = 12; k2Clr = 4;
        }

        double bestScore = -1e18;
        List<PlanStep> bestPlan = null;
        int bestFinalCombo = 0;
        int bestFinalMsc = movesSinceClear;

        long[] tmp = new long[2];
        int[] cm1 = new int[2];
        int[] cm2 = new int[2];
        int[] cm3 = new int[2];

        Map<Ply2Key, Double> bestPly2Seen = (n == 3) ? new HashMap<>(512) : null;

        for (int[] perm : uniquePerms) {
            if (n == 1) {
                int idx0 = perm[0];
                for (Placement p0 : placementsByIdx[idx0]) {
                    if ((board & p0.mask) != 0L) continue;
                    applyMove(board, p0.mask, tmp);
                    long b1 = tmp[0];
                    int l1 = (int) tmp[1];
                    advanceComboState(combo, movesSinceClear, l1, cm1);
                    double val = moveImmediateReward(l1, b1, cm1[0], combo)
                            + roundTerminalComboReward(combo, cm1[0], cm1[1], l1 > 0 ? 1 : 0)
                            + evalBoard(b1, cm1[0], highScoreRegime);
                    if (val > bestScore) {
                        bestScore = val;
                        bestPlan = new ArrayList<>(1);
                        bestPlan.add(new PlanStep(idx0, p0.r, p0.c, l1, b1));
                        bestFinalCombo = cm1[0];
                        bestFinalMsc = cm1[1];
                    }
                }
            } else if (n == 2) {
                int idx0 = perm[0], idx1 = perm[1];
                List<Cand> cands1 = new ArrayList<>();
                for (Placement p0 : placementsByIdx[idx0]) {
                    if ((board & p0.mask) == 0L) {
                        applyMove(board, p0.mask, tmp);
                        long b1 = tmp[0];
                        int l1 = (int) tmp[1];
                        advanceComboState(combo, movesSinceClear, l1, cm1);
                        double rew1 = moveImmediateReward(l1, b1, cm1[0], combo);
                        double s1 = rew1 + evalBoard(b1, cm1[0], highScoreRegime);
                        cands1.add(new Cand(s1, rew1, p0.r, p0.c, l1, b1, cm1[0], cm1[1]));
                    }
                }
                if (cands1.isEmpty()) continue;
                cands1.sort(CAND_DESC);
                List<Cand> kept1 = keepTopAndClears(cands1, k1Top, k1Clr);

                for (Cand c1 : kept1) {
                    int cs1 = (c1.lines > 0) ? 1 : 0;
                    for (Placement p1 : placementsByIdx[idx1]) {
                        if ((c1.board & p1.mask) != 0L) continue;
                        applyMove(c1.board, p1.mask, tmp);
                        long b2 = tmp[0];
                        int l2 = (int) tmp[1];
                        advanceComboState(c1.combo, c1.msc, l2, cm2);
                        double val = c1.rew
                                + moveImmediateReward(l2, b2, cm2[0], combo)
                                + roundTerminalComboReward(combo, cm2[0], cm2[1], cs1 + (l2 > 0 ? 1 : 0))
                                + evalBoard(b2, cm2[0], highScoreRegime);
                        if (val > bestScore) {
                            bestScore = val;
                            bestPlan = new ArrayList<>(2);
                            bestPlan.add(new PlanStep(idx0, c1.r, c1.c, c1.lines, c1.board));
                            bestPlan.add(new PlanStep(idx1, p1.r, p1.c, l2, b2));
                            bestFinalCombo = cm2[0];
                            bestFinalMsc = cm2[1];
                        }
                    }
                }
            } else {
                // n == 3
                int idx0 = perm[0], idx1 = perm[1], idx2 = perm[2];
                List<Cand> cands1 = new ArrayList<>();
                for (Placement p0 : placementsByIdx[idx0]) {
                    if ((board & p0.mask) == 0L) {
                        applyMove(board, p0.mask, tmp);
                        long b1 = tmp[0];
                        int l1 = (int) tmp[1];
                        advanceComboState(combo, movesSinceClear, l1, cm1);
                        double rew1 = moveImmediateReward(l1, b1, cm1[0], combo);
                        double s1 = rew1 + evalBoard(b1, cm1[0], highScoreRegime);
                        cands1.add(new Cand(s1, rew1, p0.r, p0.c, l1, b1, cm1[0], cm1[1]));
                    }
                }
                if (cands1.isEmpty()) continue;
                cands1.sort(CAND_DESC);
                List<Cand> kept1 = keepTopAndClears(cands1, k1Top, k1Clr);

                for (Cand c1 : kept1) {
                    int cs1 = (c1.lines > 0) ? 1 : 0;
                    List<Cand> cands2 = new ArrayList<>();
                    for (Placement p1 : placementsByIdx[idx1]) {
                        if ((c1.board & p1.mask) == 0L) {
                            applyMove(c1.board, p1.mask, tmp);
                            long b2 = tmp[0];
                            int l2 = (int) tmp[1];
                            advanceComboState(c1.combo, c1.msc, l2, cm2);
                            double rew12 = c1.rew + moveImmediateReward(l2, b2, cm2[0], combo);
                            double s2 = rew12 + evalBoard(b2, cm2[0], highScoreRegime);
                            cands2.add(new Cand(s2, rew12, p1.r, p1.c, l2, b2, cm2[0], cm2[1]));
                        }
                    }
                    if (cands2.isEmpty()) continue;
                    cands2.sort(CAND_DESC);
                    List<Cand> kept2 = keepTopAndClears(cands2, k2Top, k2Clr);

                    for (Cand c2 : kept2) {
                        int cs12 = cs1 + (c2.lines > 0 ? 1 : 0);
                        Ply2Key ttKey = new Ply2Key(idx2, c2.board, c2.combo, c2.msc, cs12);
                        Double prevBestRew = bestPly2Seen.get(ttKey);
                        if (prevBestRew != null && c2.rew <= prevBestRew) {
                            continue;
                        }
                        bestPly2Seen.put(ttKey, c2.rew);

                        for (Placement p2 : placementsByIdx[idx2]) {
                            if ((c2.board & p2.mask) != 0L) continue;
                            applyMove(c2.board, p2.mask, tmp);
                            long b3 = tmp[0];
                            int l3 = (int) tmp[1];
                            advanceComboState(c2.combo, c2.msc, l3, cm3);
                            double val = c2.rew
                                    + moveImmediateReward(l3, b3, cm3[0], combo)
                                    + roundTerminalComboReward(combo, cm3[0], cm3[1], cs12 + (l3 > 0 ? 1 : 0))
                                    + evalBoard(b3, cm3[0], highScoreRegime);
                            if (val > bestScore) {
                                bestScore = val;
                                bestPlan = new ArrayList<>(3);
                                bestPlan.add(new PlanStep(idx0, c1.r, c1.c, c1.lines, c1.board));
                                bestPlan.add(new PlanStep(idx1, c2.r, c2.c, c2.lines, c2.board));
                                bestPlan.add(new PlanStep(idx2, p2.r, p2.c, l3, b3));
                                bestFinalCombo = cm3[0];
                                bestFinalMsc = cm3[1];
                            }
                        }
                    }
                }
            }
        }

        // Tiered auto-rescue against InstinctHard (PID 18001/18002) & combo breaks
        if (!exhaustive && n >= 2) {
            if (bestPlan == null && beamTier < 2) {
                return solveRoundInternal(board, pieces, combo, movesSinceClear, highScoreRegime, true, 2);
            }
            if (beamTier == 0 && bestPlan != null) {
                boolean brokeCombo = (combo >= 2 && bestFinalCombo == 0);
                boolean lostShields = !hasCoreShields(bestPlan.get(bestPlan.size() - 1).boardAfter);
                if (brokeCombo || lostShields) {
                    SolveResult rescued = solveRoundInternal(
                            board, pieces, combo, movesSinceClear, highScoreRegime, false, 1);
                    if (!rescued.plan.isEmpty() && rescued.plan.size() >= bestPlan.size()) {
                        return rescued;
                    }
                }
            }
        }

        if (bestPlan != null) {
            return new SolveResult(bestPlan, bestFinalCombo, bestFinalMsc);
        }

        // Highest-scoring partial fallback (2-of-3, then 1-of-n) before Game Over
        if (n == 3) {
            List<PlanStep> bestP2 = null;
            double bestS2 = -1e18;
            int bestC2 = 0, bestM2 = movesSinceClear;
            int[][] pairs = {{0, 1}, {0, 2}, {1, 0}, {1, 2}, {2, 0}, {2, 1}};
            for (int[] pair : pairs) {
                int i = pair[0], j = pair[1];
                int ni = pieces.get(i).ncells;
                int nj = pieces.get(j).ncells;
                for (Placement p0 : placementsByIdx[i]) {
                    if ((board & p0.mask) != 0L) continue;
                    applyMove(board, p0.mask, tmp);
                    long b1 = tmp[0];
                    int l1 = (int) tmp[1];
                    advanceComboState(combo, movesSinceClear, l1, cm1);
                    double rew1 = moveImmediateReward(l1, b1, cm1[0], combo) + ni;
                    for (Placement p1 : placementsByIdx[j]) {
                        if ((b1 & p1.mask) != 0L) continue;
                        applyMove(b1, p1.mask, tmp);
                        long b2 = tmp[0];
                        int l2 = (int) tmp[1];
                        advanceComboState(cm1[0], cm1[1], l2, cm2);
                        double s2 = rew1 + moveImmediateReward(l2, b2, cm2[0], combo) + nj;
                        if (s2 > bestS2) {
                            bestS2 = s2;
                            bestP2 = new ArrayList<>(2);
                            bestP2.add(new PlanStep(i, p0.r, p0.c, l1, b1));
                            bestP2.add(new PlanStep(j, p1.r, p1.c, l2, b2));
                            bestC2 = cm2[0];
                            bestM2 = cm2[1];
                        }
                    }
                }
            }
            if (bestP2 != null) {
                return new SolveResult(bestP2, bestC2, bestM2);
            }
        }

        List<PlanStep> bestP1 = null;
        double bestS1 = -1e18;
        int bestC1 = 0, bestM1 = movesSinceClear;
        for (int idx0 = 0; idx0 < n; idx0++) {
            int n0 = pieces.get(idx0).ncells;
            for (Placement p0 : placementsByIdx[idx0]) {
                if ((board & p0.mask) != 0L) continue;
                applyMove(board, p0.mask, tmp);
                long b1 = tmp[0];
                int l1 = (int) tmp[1];
                advanceComboState(combo, movesSinceClear, l1, cm1);
                double s1 = moveImmediateReward(l1, b1, cm1[0], combo) + n0;
                if (s1 > bestS1) {
                    bestS1 = s1;
                    bestP1 = new ArrayList<>(1);
                    bestP1.add(new PlanStep(idx0, p0.r, p0.c, l1, b1));
                    bestC1 = cm1[0];
                    bestM1 = cm1[1];
                }
            }
        }
        if (bestP1 != null) {
            return new SolveResult(bestP1, bestC1, bestM1);
        }

        return new SolveResult(new ArrayList<>(), 0, movesSinceClear);
    }

    private static List<Cand> keepTopAndClears(List<Cand> sorted, int kTop, int kClr) {
        int lim = Math.min(kTop, sorted.size());
        List<Cand> kept = new ArrayList<>(lim + kClr);
        for (int i = 0; i < lim; i++) {
            kept.add(sorted.get(i));
        }
        if (kClr > 0) {
            int added = 0;
            for (int i = lim; i < sorted.size() && added < kClr; i++) {
                Cand c = sorted.get(i);
                if (c.lines > 0) {
                    kept.add(c);
                    added++;
                }
            }
        }
        return kept;
    }

    public static DragCoords computeDragCoords(Piece piece, int r0, int c0) {
        double sx = piece.cx;
        double sy = piece.cy;

        double targetC = c0 + (piece.w - 1) / 2.0;
        double targetR = r0 + (piece.h - 1) / 2.0;

        int cLo = (int) Math.floor(targetC);
        int cHi = Math.min(7, cLo + 1);
        double cf = targetC - cLo;
        double targetCx = COL_X[cLo] * (1.0 - cf) + COL_X[cHi] * cf;

        int rLo = (int) Math.floor(targetR);
        int rHi = Math.min(7, rLo + 1);
        double rf = targetR - rLo;
        double targetCy = ROW_Y[rLo] * (1.0 - rf) + ROW_Y[rHi] * rf;

        double fx = sx + (targetCx - sx) / DRAG_SCALE;
        double fy = sy + (targetCy - sy + DRAG_LIFT_Y) / DRAG_SCALE;

        return new DragCoords(
                (float) Math.round(sx),
                (float) Math.round(sy),
                (float) Math.round(fx),
                (float) Math.round(fy)
        );
    }
}
