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

    public static final class BoardGeometry {
        public final int imgW;
        public final int imgH;
        public final int boardX0, boardY0, boardX1, boardY1;
        public final double cellW, cellH, cellSize;
        public final int[] colX;
        public final int[] rowY;
        public final int boardRoiX0, boardRoiY0, boardRoiX1, boardRoiY1;
        public final int trayX0, trayY0, trayX1, trayY1;
        /** 1 = wide left margin, 2 = wide right margin, 3 = narrow/portrait adaptive edge + gap strip */
        public final int trayBgMode;
        public final int trayBgX0, trayBgX1;
        public final int gapRefY0, gapRefY1;

        // Scale-adaptive vision & drag parameters
        public final int innerR;
        public final int covR;
        public final int bevelX;
        public final int bevelYUp;
        public final int bevelYDown;
        public final int sampleStride;
        public final int diffStride;
        public final double trayCellPitch;
        public final int trayMinSegPx;
        public final int traySeamMergePx;
        public final int trayMinPiecePx;
        public final int trayCellPatchR;
        public final double bounceTolPx;
        public final double dragScale;
        public final double dragLiftY;
        public final boolean isXiaomiPad7Preset;

        public BoardGeometry(
                int imgW, int imgH,
                int boardX0, int boardY0, int boardX1, int boardY1,
                int[] colX, int[] rowY,
                int boardRoiX0, int boardRoiY0, int boardRoiX1, int boardRoiY1,
                int trayX0, int trayY0, int trayX1, int trayY1,
                int trayBgMode, int trayBgX0, int trayBgX1,
                int gapRefY0, int gapRefY1,
                double dragScale, double dragLiftY,
                boolean isXiaomiPad7Preset) {
            this.imgW = imgW;
            this.imgH = imgH;
            this.boardX0 = boardX0;
            this.boardY0 = boardY0;
            this.boardX1 = boardX1;
            this.boardY1 = boardY1;
            this.colX = colX;
            this.rowY = rowY;
            this.cellW = (colX[7] - colX[0]) / 7.0;
            this.cellH = (rowY[7] - rowY[0]) / 7.0;
            this.cellSize = 0.5 * (this.cellW + this.cellH);
            this.boardRoiX0 = Math.max(0, Math.min(imgW, boardRoiX0));
            this.boardRoiY0 = Math.max(0, Math.min(imgH, boardRoiY0));
            this.boardRoiX1 = Math.max(this.boardRoiX0 + 1, Math.min(imgW, boardRoiX1));
            this.boardRoiY1 = Math.max(this.boardRoiY0 + 1, Math.min(imgH, boardRoiY1));
            this.trayX0 = Math.max(0, Math.min(imgW, trayX0));
            this.trayY0 = Math.max(0, Math.min(imgH, trayY0));
            this.trayX1 = Math.max(this.trayX0 + 1, Math.min(imgW, trayX1));
            this.trayY1 = Math.max(this.trayY0 + 1, Math.min(imgH, trayY1));
            this.trayBgMode = trayBgMode;
            this.trayBgX0 = Math.max(0, Math.min(imgW, trayBgX0));
            this.trayBgX1 = Math.max(this.trayBgX0 + 1, Math.min(imgW, trayBgX1));
            this.gapRefY0 = Math.max(0, Math.min(imgH - 2, gapRefY0));
            this.gapRefY1 = Math.max(this.gapRefY0 + 2, Math.min(imgH, gapRefY1));

            double s = this.cellSize;
            this.innerR = Math.max(5, (int) Math.round(0.167 * s));
            this.covR = Math.max(8, (int) Math.round(0.243 * s));
            this.bevelX = Math.max(8, (int) Math.round(0.228 * s));
            this.bevelYUp = Math.max(6, (int) Math.round(0.152 * s));
            this.bevelYDown = Math.max(10, (int) Math.round(0.319 * s));
            this.sampleStride = (s >= 95.0) ? 2 : 1;
            this.diffStride = Math.max(2, (int) Math.round(s / 33.0));
            this.trayCellPitch = isXiaomiPad7Preset ? 59.0 : (0.448 * s);
            this.trayMinSegPx = Math.max(5, (int) Math.round(0.091 * s));
            this.traySeamMergePx = Math.max(6, (int) Math.round(0.137 * s));
            this.trayMinPiecePx = Math.max(12, (int) Math.round(0.190 * s));
            this.trayCellPatchR = Math.max(4, (int) Math.round(0.091 * s));
            this.bounceTolPx = Math.max(22.0, 0.494 * s);
            this.dragScale = dragScale;
            this.dragLiftY = dragLiftY;
            this.isXiaomiPad7Preset = isXiaomiPad7Preset;
        }

        public String describe() {
            return String.format(java.util.Locale.US,
                    "%dx%d(%s) board=(%d,%d)-(%d,%d) cell=%.0fpx bgMode=%d",
                    imgW, imgH, (imgW >= imgH ? "Yatay" : "Dikey"),
                    boardX0, boardY0, boardX1, boardY1, cellSize, trayBgMode);
        }
    }

    public static BoardGeometry defaultXiaomiPad7Geometry(int bgSide) {
        int mode = (bgSide == 2) ? 2 : 1;
        int bgX0 = (mode == 2) ? TRAY_BG_RIGHT_X0 : TRAY_BG_LEFT_X0;
        int bgX1 = (mode == 2) ? TRAY_BG_RIGHT_X1 : TRAY_BG_LEFT_X1;
        return new BoardGeometry(
                EXPECTED_W, EXPECTED_H,
                1070, 394, 2130, 1442,
                COL_X.clone(), ROW_Y.clone(),
                BOARD_ROI_X0, BOARD_ROI_Y0, BOARD_ROI_X1, BOARD_ROI_Y1,
                TRAY_X0, TRAY_Y0, TRAY_X1, TRAY_Y1,
                mode, bgX0, bgX1,
                1480, 1545,
                DRAG_SCALE, DRAG_LIFT_Y,
                true
        );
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

    public static RoiDiff computeBoardRoiDiff(int[] prevPixels, int[] currPixels, BoardGeometry geom) {
        return computeRoiDiff(prevPixels, currPixels, geom.imgW,
                geom.boardRoiX0, geom.boardRoiX1, geom.boardRoiY0, geom.boardRoiY1, geom.diffStride, 18);
    }

    public static RoiDiff computeTrayRoiDiff(int[] prevPixels, int[] currPixels, int imgW) {
        return computeRoiDiff(prevPixels, currPixels, imgW,
                TRAY_X0, TRAY_X1, TRAY_Y0, TRAY_Y1, 4, 18);
    }

    public static RoiDiff computeTrayRoiDiff(int[] prevPixels, int[] currPixels, BoardGeometry geom) {
        return computeRoiDiff(prevPixels, currPixels, geom.imgW,
                geom.trayX0, geom.trayX1, geom.trayY0, geom.trayY1, geom.diffStride, 18);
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
        return isPieceStillInTray(currentPieces, dragged, 65.0);
    }

    public static boolean isPieceStillInTray(List<Piece> currentPieces, Piece dragged, BoardGeometry geom) {
        return isPieceStillInTray(currentPieces, dragged, geom != null ? geom.bounceTolPx : 65.0);
    }

    public static boolean isPieceStillInTray(List<Piece> currentPieces, Piece dragged, double tolPx) {
        if (currentPieces == null || dragged == null) return false;
        for (Piece p : currentPieces) {
            if (Math.abs(p.cx - dragged.cx) <= tolPx) {
                if (p.shapeMask == dragged.shapeMask) return true;
                if (p.h == dragged.h && p.w == dragged.w && Math.abs(p.ncells - dragged.ncells) <= 1) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Universal resolution- & orientation-independent Block Blast board & tray auto-detector.
     * Works on any Android phone (portrait/landscape), tablet, or foldable across dark, pastel,
     * and gradient color palettes in ~8-15ms. Returns null if no Block Blast board is visible.
     */
    public static BoardGeometry detectBoardGeometry(int[] pixels, int imgW, int imgH) {
        if (pixels == null || imgW < 320 || imgH < 320 || pixels.length < imgW * imgH) {
            return null;
        }
        int minDim = Math.min(imgW, imgH);
        int scale = Math.max(1, minDim / 420);
        int sw = (imgW + scale - 1) / scale;
        int sh = (imgH + scale - 1) / scale;
        int smin = Math.min(sw, sh);
        if (sw < 64 || sh < 64) return null;

        // Downsample pixels once into compact RGB arrays for fast gradient + integral projection
        int[] sR = new int[sh * sw];
        int[] sG = new int[sh * sw];
        int[] sB = new int[sh * sw];
        for (int sy = 0; sy < sh; sy++) {
            int y = Math.min(imgH - 1, sy * scale);
            int srcOff = y * imgW;
            int dstOff = sy * sw;
            for (int sx = 0; sx < sw; sx++) {
                int x = Math.min(imgW - 1, sx * scale);
                int argb = pixels[srcOff + x];
                sR[dstOff + sx] = (argb >> 16) & 0xFF;
                sG[dstOff + sx] = (argb >> 8) & 0xFF;
                sB[dstOff + sx] = argb & 0xFF;
            }
        }

        int gxW = sw - 2;
        int gyH = sh - 2;
        // Integral tables:
        // vxCsum[(y) * gxW + (x-1)] = count of vertical edge pixels in rows [0..y-1] at col x
        int[] vxCsum = new int[(sh + 1) * gxW];
        for (int y = 0; y < sh; y++) {
            int rowOff = y * sw;
            int prevOff = y * gxW;
            int curOff = (y + 1) * gxW;
            for (int c = 0; c < gxW; c++) {
                int iL = rowOff + c;
                int iR = iL + 2;
                int dr = sR[iR] - sR[iL];
                int dg = sG[iR] - sG[iL];
                int db = sB[iR] - sB[iL];
                int l1 = (dr < 0 ? -dr : dr) + (dg < 0 ? -dg : dg) + (db < 0 ? -db : db);
                vxCsum[curOff + c] = vxCsum[prevOff + c] + (l1 > 26 ? 1 : 0);
            }
        }

        // hyCsum[(y-1) * (sw+1) + x] = count of horizontal edge pixels in cols [0..x-1] at row y
        int hyStride = sw + 1;
        int[] hyCsum = new int[gyH * hyStride];
        for (int r = 0; r < gyH; r++) {
            int rowU = r * sw;
            int rowD = (r + 2) * sw;
            int outOff = r * hyStride;
            int acc = 0;
            hyCsum[outOff] = 0;
            for (int x = 0; x < sw; x++) {
                int dr = sR[rowD + x] - sR[rowU + x];
                int dg = sG[rowD + x] - sG[rowU + x];
                int db = sB[rowD + x] - sB[rowU + x];
                int l1 = (dr < 0 ? -dr : dr) + (dg < 0 ? -dg : dg) + (db < 0 ? -db : db);
                if (l1 > 26) acc++;
                hyCsum[outOff + x + 1] = acc;
            }
        }

        int cx = sw / 2;
        int minB = (int) (0.40 * smin);
        int maxB = (int) (0.97 * smin);

        int vy0 = (int) (0.20 * sh);
        int vy1 = (int) (0.66 * sh);
        int vyLen = Math.max(1, vy1 - vy0);
        double[] vProf = new double[gxW];
        for (int c = 0; c < gxW; c++) {
            vProf[c] = (double) (vxCsum[vy1 * gxW + c] - vxCsum[vy0 * gxW + c]) / vyLen;
        }
        int[] px0 = findProfilePeaks(vProf, 1, Math.min(gxW - 1, cx - minB / 2 + 10), 0.35, 4);
        int[] px1 = findProfilePeaks(vProf, Math.max(1, cx + minB / 2 - 10), gxW - 2, 0.35, 4);

        int hx0 = Math.max(2, cx - minB / 3);
        int hx1 = Math.min(sw - 2, cx + minB / 3);
        int hxLen = Math.max(1, hx1 - hx0);
        double[] hProf = new double[gyH];
        for (int r = 0; r < gyH; r++) {
            int off = r * hyStride;
            hProf[r] = (double) (hyCsum[off + hx1] - hyCsum[off + hx0]) / hxLen;
        }
        int[] py0 = findProfilePeaks(hProf, (int) (0.08 * sh), Math.min(gyH - 1, (int) (0.44 * sh)), 0.35, 4);
        int[] py1 = findProfilePeaks(hProf, Math.max(1, (int) (0.36 * sh)), Math.min(gyH - 2, (int) (0.86 * sh)), 0.35, 4);

        int bestX0 = -1, bestY0 = -1, bestX1 = -1, bestY1 = -1;
        double bestScore = -1.0;

        for (int ix0 : px0) {
            int x0 = ix0 + 1;
            for (int ix1 : px1) {
                int x1 = ix1 + 1;
                int bw = x1 - x0;
                if (bw < minB || bw > maxB) continue;
                double midX = 0.5 * (x0 + x1);
                if (Math.abs(midX - cx) > 0.10 * sw) continue;

                for (int iy0 : py0) {
                    int y0 = iy0 + 1;
                    for (int iy1 : py1) {
                        int y1 = iy1 + 1;
                        int bh = y1 - y0;
                        if (Math.abs(bh - bw) > Math.max(4, (int) (0.055 * bw))) continue;

                        double sLeft = (double) (vxCsum[y1 * gxW + (x0 - 1)] - vxCsum[y0 * gxW + (x0 - 1)]) / bh;
                        double sRight = (double) (vxCsum[y1 * gxW + (x1 - 1)] - vxCsum[y0 * gxW + (x1 - 1)]) / bh;
                        double sTop = (double) (hyCsum[(y0 - 1) * hyStride + x1] - hyCsum[(y0 - 1) * hyStride + x0]) / bw;
                        double sBot = (double) (hyCsum[(y1 - 1) * hyStride + x1] - hyCsum[(y1 - 1) * hyStride + x0]) / bw;
                        double minBorder = Math.min(Math.min(sLeft, sRight), Math.min(sTop, sBot));
                        if (minBorder < 0.82) continue;

                        // Verify clean background gap right below the board (separates board from tray)
                        int gY0 = Math.min(sh - 2, y1 + Math.max(2, (int) (0.035 * bh)));
                        int gY1 = Math.min(sh - 1, y1 + Math.max(4, (int) (0.085 * bh)));
                        int gX0 = Math.min(sw - 2, x0 + 4);
                        int gX1 = Math.max(gX0 + 2, x1 - 4);
                        if (gY1 <= gY0 || gX1 <= gX0) continue;

                        if (!isSmallRegionSmoothGameBg(sR, sG, sB, sw, gY0, gY1, gX0, gX1)) {
                            continue;
                        }

                        // Internal 8x8 grid periodicity score
                        double gridHits = 0.0;
                        for (int k = 1; k < 8; k++) {
                            int gxk = (int) Math.round(x0 + bw * (k / 8.0));
                            int gyk = (int) Math.round(y0 + bh * (k / 8.0));
                            double lv = 0.0, lh = 0.0;
                            for (int d = -1; d <= 1; d++) {
                                int ci = gxk - 1 + d;
                                if (ci >= 0 && ci < gxW) {
                                    double v = (double) (vxCsum[y1 * gxW + ci] - vxCsum[y0 * gxW + ci]) / bh;
                                    if (v > lv) lv = v;
                                }
                                int ri = gyk - 1 + d;
                                if (ri >= 0 && ri < gyH) {
                                    double h = (double) (hyCsum[ri * hyStride + x1] - hyCsum[ri * hyStride + x0]) / bw;
                                    if (h > lh) lh = h;
                                }
                            }
                            gridHits += lv + lh;
                        }
                        double gridAvg = gridHits / 14.0;
                        double score = (sLeft + sRight + sTop + sBot) * 2.0 + gridAvg * 3.0 + ((double) bw / smin) * 0.5;
                        if (score > bestScore) {
                            bestScore = score;
                            bestX0 = x0 * scale;
                            bestY0 = y0 * scale;
                            bestX1 = x1 * scale;
                            bestY1 = y1 * scale;
                        }
                    }
                }
            }
        }

        if (bestX0 < 0) return null;

        // Xiaomi Pad 7 (3200x2136 landscape) exact calibrated preset lock (zero regression!)
        if (imgW == EXPECTED_W && imgH == EXPECTED_H
                && Math.abs(bestX0 - 1070) <= 45 && Math.abs(bestX1 - 2130) <= 45
                && Math.abs(bestY0 - 394) <= 45 && Math.abs(bestY1 - 1442) <= 45) {
            int side = detectVisibleSide(pixels, imgW, imgH);
            if (side == 0) side = 1;
            return defaultXiaomiPad7Geometry(side);
        }

        // Universal full-resolution inner-rim refinement for any other phone / tablet / foldable
        int bwFull = bestX1 - bestX0;
        int bhFull = bestY1 - bestY0;
        int rimSearch = Math.max(scale + 2, (int) Math.round(0.022 * bwFull));
        int inX0 = refineVerticalRim(pixels, imgW, imgH, bestX0, bestY0, bestY1, scale, rimSearch, true);
        int inX1 = refineVerticalRim(pixels, imgW, imgH, bestX1, bestY0, bestY1, scale, rimSearch, false);
        int inY0 = refineHorizontalRim(pixels, imgW, imgH, bestY0, bestX0, bestX1, scale, rimSearch, true);
        int inY1 = refineHorizontalRim(pixels, imgW, imgH, bestY1, bestX0, bestX1, scale, rimSearch, false);

        if (inX1 - inX0 < (int) (0.90 * bwFull) || inY1 - inY0 < (int) (0.90 * bhFull)) {
            inX0 = bestX0; inX1 = bestX1; inY0 = bestY0; inY1 = bestY1;
        }

        double cellW = (inX1 - inX0) / 8.0;
        double cellH = (inY1 - inY0) / 8.0;
        double cellS = 0.5 * (cellW + cellH);

        int[] dynColX = new int[8];
        int[] dynRowY = new int[8];
        for (int i = 0; i < 8; i++) {
            dynColX[i] = Math.max(0, Math.min(imgW - 1, (int) Math.round(inX0 + (i + 0.5) * cellW)));
            dynRowY[i] = Math.max(0, Math.min(imgH - 1, (int) Math.round(inY0 + (i + 0.5) * cellH)));
        }

        int gapY0 = Math.min(imgH - 4, inY1 + Math.max(4, (int) Math.round(0.24 * cellS)));
        int gapY1 = Math.min(imgH - 2, inY1 + Math.max(10, (int) Math.round(0.62 * cellS)));
        int tY0 = Math.min(imgH - 20, inY1 + (int) Math.round(0.90 * cellS));
        int tY1 = Math.min(imgH - 6, inY1 + (int) Math.round(3.85 * cellS));
        int tX0 = Math.max(2, inX0 - (int) Math.round(0.32 * cellS));
        int tX1 = Math.min(imgW - 2, inX1 + (int) Math.round(0.32 * cellS));
        if (tY1 - tY0 < (int) Math.round(1.2 * cellS)) {
            // Very compact aspect ratio (e.g., 16:9 or split screen): pull tray bounds gently
            tY0 = Math.min(imgH - 20, inY1 + (int) Math.round(0.55 * cellS));
            tY1 = Math.min(imgH - 4, inY1 + (int) Math.round(3.2 * cellS));
        }

        // Determine tray background sampling mode: wide left/right margin (landscape tablets) vs narrow/portrait
        int trayBgMode = 3;
        int trayBgX0 = 0;
        int trayBgX1 = 1;
        int marginBandW = Math.max(16, (int) Math.round(0.45 * cellS));
        int leftBgX1 = inX0 - (int) Math.round(0.55 * cellS);
        int leftBgX0 = leftBgX1 - marginBandW;
        int rightBgX0 = inX1 + (int) Math.round(0.55 * cellS);
        int rightBgX1 = rightBgX0 + marginBandW;

        double[] gapRef = regionPaletteStats(pixels, imgW, gapY0, gapY1,
                Math.min(imgW - 4, inX0 + (int) cellS), Math.max(inX0 + (int) cellS + 4, inX1 - (int) cellS));

        if (leftBgX0 >= 12 && isMarginMatchingGap(pixels, imgW, tY0, tY1, leftBgX0, leftBgX1, gapRef)) {
            trayBgMode = 1;
            trayBgX0 = leftBgX0;
            trayBgX1 = leftBgX1;
        } else if (rightBgX1 <= imgW - 12 && isMarginMatchingGap(pixels, imgW, tY0, tY1, rightBgX0, rightBgX1, gapRef)) {
            trayBgMode = 2;
            trayBgX0 = rightBgX0;
            trayBgX1 = rightBgX1;
        }

        return new BoardGeometry(
                imgW, imgH,
                inX0, inY0, inX1, inY1,
                dynColX, dynRowY,
                inX0, inY0, inX1, inY1,
                tX0, tY0, tX1, tY1,
                trayBgMode, trayBgX0, trayBgX1,
                gapY0, gapY1,
                DRAG_SCALE, 2.297 * cellS,
                false
        );
    }

    /**
     * Ultra-fast (<1ms) check verifying a cached BoardGeometry is still visible on the current frame.
     */
    public static boolean isGeometryStillVisible(int[] pixels, int imgW, int imgH, BoardGeometry geom) {
        if (pixels == null || geom == null || imgW != geom.imgW || imgH != geom.imgH) {
            return false;
        }
        if (geom.isXiaomiPad7Preset) {
            return detectVisibleSide(pixels, imgW, imgH) != 0;
        }
        // 1. Check clean background strip between board and tray
        int gx0 = Math.min(imgW - 4, geom.boardX0 + (int) geom.cellSize);
        int gx1 = Math.max(gx0 + 4, geom.boardX1 - (int) geom.cellSize);
        double[] gapStats = regionPaletteStats(pixels, imgW, geom.gapRefY0, geom.gapRefY1, gx0, gx1);
        if (gapStats[3] > 22.0 || gapStats[2] > 55.0 || gapStats[1] < 10.0) {
            return false;
        }
        // 2. Check board boundary still has crisp frame edges along sampled points
        int step = Math.max(4, (geom.boardX1 - geom.boardX0) / 28);
        int hits = 0, total = 0;
        int span = Math.max(4, (int) Math.round(0.025 * (geom.boardX1 - geom.boardX0)));
        for (int y = geom.boardY0 + step; y < geom.boardY1 - step; y += step) {
            if (maxHorizGradNear(pixels, imgW, y, geom.boardX0, span) > 24) hits++;
            if (maxHorizGradNear(pixels, imgW, y, geom.boardX1, span) > 24) hits++;
            total += 2;
        }
        for (int x = geom.boardX0 + step; x < geom.boardX1 - step; x += step) {
            if (maxVertGradNear(pixels, imgW, imgH, x, geom.boardY0, span) > 24) hits++;
            if (maxVertGradNear(pixels, imgW, imgH, x, geom.boardY1, span) > 24) hits++;
            total += 2;
        }
        return total > 0 && ((double) hits / total) >= 0.72;
    }

    private static int maxHorizGradNear(int[] pixels, int imgW, int y, int cx, int span) {
        int off = y * imgW;
        int xMin = Math.max(2, cx - span);
        int xMax = Math.min(imgW - 3, cx + span);
        int best = 0;
        for (int x = xMin; x <= xMax; x++) {
            int pL = pixels[off + x - 2];
            int pR = pixels[off + x + 2];
            int l1 = Math.abs(((pR >> 16) & 0xFF) - ((pL >> 16) & 0xFF))
                    + Math.abs(((pR >> 8) & 0xFF) - ((pL >> 8) & 0xFF))
                    + Math.abs((pR & 0xFF) - (pL & 0xFF));
            if (l1 > best) best = l1;
        }
        return best;
    }

    private static int maxVertGradNear(int[] pixels, int imgW, int imgH, int x, int cy, int span) {
        int yMin = Math.max(2, cy - span);
        int yMax = Math.min(imgH - 3, cy + span);
        int best = 0;
        for (int y = yMin; y <= yMax; y++) {
            int pU = pixels[(y - 2) * imgW + x];
            int pD = pixels[(y + 2) * imgW + x];
            int l1 = Math.abs(((pD >> 16) & 0xFF) - ((pU >> 16) & 0xFF))
                    + Math.abs(((pD >> 8) & 0xFF) - ((pU >> 8) & 0xFF))
                    + Math.abs((pD & 0xFF) - (pU & 0xFF));
            if (l1 > best) best = l1;
        }
        return best;
    }

    private static boolean isMarginMatchingGap(int[] pixels, int imgW, int tY0, int tY1,
                                               int bx0, int bx1, double[] gapRef) {
        int midY0 = tY0 + (tY1 - tY0) / 4;
        int midY1 = tY1 - (tY1 - tY0) / 4;
        if (midY1 <= midY0 + 4) { midY0 = tY0; midY1 = tY1; }
        double[] st = regionPaletteStats(pixels, imgW, midY0, midY1, bx0, bx1);
        if (st[3] > 18.0 || st[2] > 45.0 || st[1] < 10.0) return false;
        if (Math.abs(st[0] - gapRef[0]) > 75.0) return false;
        return true;
    }

    private static int refineVerticalRim(int[] pixels, int imgW, int imgH, int coarseX,
                                         int y0, int y1, int scale, int inwardSpan, boolean isLeft) {
        int xStart = isLeft ? Math.max(2, coarseX - scale) : Math.max(2, coarseX - inwardSpan);
        int xEnd = isLeft ? Math.min(imgW - 3, coarseX + inwardSpan) : Math.min(imgW - 3, coarseX + scale);
        if (xEnd <= xStart) return coarseX;

        int yA = Math.max(2, y0 + (y1 - y0) / 8);
        int yB = Math.min(imgH - 3, y1 - (y1 - y0) / 8);
        int stepY = Math.max(4, (yB - yA) / 36);
        int len = xEnd - xStart + 1;
        double[] grad = new double[len];
        double maxG = 0.0;
        for (int i = 0; i < len; i++) {
            int x = xStart + i;
            long sum = 0;
            int cnt = 0;
            for (int y = yA; y <= yB; y += stepY) {
                int off = y * imgW;
                int pL = pixels[off + x - 1];
                int pR = pixels[off + x + 1];
                sum += Math.abs(((pR >> 16) & 0xFF) - ((pL >> 16) & 0xFF))
                        + Math.abs(((pR >> 8) & 0xFF) - ((pL >> 8) & 0xFF))
                        + Math.abs((pR & 0xFF) - (pL & 0xFF));
                cnt++;
            }
            double g = (cnt > 0) ? ((double) sum / cnt) : 0.0;
            grad[i] = g;
            if (g > maxG) maxG = g;
        }
        if (maxG < 18.0) return coarseX;
        double thresh = Math.max(18.0, 0.42 * maxG);
        if (isLeft) {
            for (int i = len - 1; i >= 0; i--) {
                if (grad[i] >= thresh) return xStart + i;
            }
        } else {
            for (int i = 0; i < len; i++) {
                if (grad[i] >= thresh) return xStart + i;
            }
        }
        return coarseX;
    }

    private static int refineHorizontalRim(int[] pixels, int imgW, int imgH, int coarseY,
                                           int x0, int x1, int scale, int inwardSpan, boolean isTop) {
        int yStart = isTop ? Math.max(2, coarseY - scale) : Math.max(2, coarseY - inwardSpan);
        int yEnd = isTop ? Math.min(imgH - 3, coarseY + inwardSpan) : Math.min(imgH - 3, coarseY + scale);
        if (yEnd <= yStart) return coarseY;

        int xA = Math.max(2, x0 + (x1 - x0) / 8);
        int xB = Math.min(imgW - 3, x1 - (x1 - x0) / 8);
        int stepX = Math.max(4, (xB - xA) / 36);
        int len = yEnd - yStart + 1;
        double[] grad = new double[len];
        double maxG = 0.0;
        for (int i = 0; i < len; i++) {
            int y = yStart + i;
            int offU = (y - 1) * imgW;
            int offD = (y + 1) * imgW;
            long sum = 0;
            int cnt = 0;
            for (int x = xA; x <= xB; x += stepX) {
                int pU = pixels[offU + x];
                int pD = pixels[offD + x];
                sum += Math.abs(((pD >> 16) & 0xFF) - ((pU >> 16) & 0xFF))
                        + Math.abs(((pD >> 8) & 0xFF) - ((pU >> 8) & 0xFF))
                        + Math.abs((pD & 0xFF) - (pU & 0xFF));
                cnt++;
            }
            double g = (cnt > 0) ? ((double) sum / cnt) : 0.0;
            grad[i] = g;
            if (g > maxG) maxG = g;
        }
        if (maxG < 18.0) return coarseY;
        double thresh = Math.max(18.0, 0.42 * maxG);
        if (isTop) {
            for (int i = len - 1; i >= 0; i--) {
                if (grad[i] >= thresh) return yStart + i;
            }
        } else {
            for (int i = 0; i < len; i++) {
                if (grad[i] >= thresh) return yStart + i;
            }
        }
        return coarseY;
    }

    private static int[] findProfilePeaks(double[] prof, int start, int end, double thresh, int minDist) {
        List<int[]> peaks = new ArrayList<>();
        List<Double> vals = new ArrayList<>();
        int s = Math.max(0, start);
        int e = Math.min(prof.length - 1, end);
        for (int i = s; i <= e; i++) {
            double v = prof[i];
            if (v <= thresh) continue;
            if (peaks.isEmpty() || (i - peaks.get(peaks.size() - 1)[0]) > minDist) {
                peaks.add(new int[] {i});
                vals.add(v);
            } else if (v > vals.get(vals.size() - 1)) {
                peaks.get(peaks.size() - 1)[0] = i;
                vals.set(vals.size() - 1, v);
            }
        }
        int[] out = new int[peaks.size()];
        for (int i = 0; i < out.length; i++) out[i] = peaks.get(i)[0];
        return out;
    }

    private static boolean isSmallRegionSmoothGameBg(int[] sR, int[] sG, int[] sB, int sw,
                                                     int y0, int y1, int x0, int x1) {
        int w = x1 - x0;
        if (w <= 2 || y1 <= y0) return false;
        double rowStdSum = 0.0;
        int rows = 0;
        long sumR = 0, sumG = 0, sumB = 0;
        long n = 0;
        for (int y = y0; y < y1; y++) {
            int off = y * sw;
            long rS = 0, gS = 0, bS = 0;
            long rSq = 0, gSq = 0, bSq = 0;
            for (int x = x0; x < x1; x++) {
                int r = sR[off + x];
                int g = sG[off + x];
                int b = sB[off + x];
                rS += r; gS += g; bS += b;
                rSq += (long) r * r;
                gSq += (long) g * g;
                bSq += (long) b * b;
            }
            sumR += rS; sumG += gS; sumB += bS;
            n += w;
            double rm = (double) rS / w;
            double gm = (double) gS / w;
            double bm = (double) bS / w;
            double rSd = Math.sqrt(Math.max(0.0, (double) rSq / w - rm * rm));
            double gSd = Math.sqrt(Math.max(0.0, (double) gSq / w - gm * gm));
            double bSd = Math.sqrt(Math.max(0.0, (double) bSq / w - bm * bm));
            rowStdSum += Math.max(rSd, Math.max(gSd, bSd));
            rows++;
        }
        double avgRowStd = (rows > 0) ? (rowStdSum / rows) : 99.0;
        if (avgRowStd > 20.0) return false;
        double maxCh = Math.max((double) sumR / n, Math.max((double) sumG / n, (double) sumB / n));
        return maxCh >= 10.0;
    }

    /**
     * Checks whether board and tray backgrounds are visible on the 3200x2136 Xiaomi Pad 7 preset.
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

        if (mStats[3] > 20.0 || tStats[3] > 20.0) return false;
        if (mStats[2] > 55.0 || tStats[2] > 55.0) return false;
        if (mStats[1] < 10.0 && tStats[1] < 10.0) return false;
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
        int rowW = Math.max(1, x1 - x0);
        int yStep = ((y1 - y0) > 20) ? 2 : 1;

        for (int y = y0; y < y1; y += yStep) {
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
        if (n == 0) return new double[] {0.0, 0.0, 99.0, 99.0};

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

    public static BoardReadResult readBoardDetailed(int[] pixels, int imgW) {
        return readBoardDetailed(pixels, defaultXiaomiPad7Geometry(1));
    }

    /**
     * Effect-resistant, palette-agnostic, resolution-adaptive 8x8 board reader.
     * Distinguishes solid filled blocks from translucent text ("Perfect!"/"Good!") or particle overlays
     * using interior pixel coverage, 4-quadrant agreement, and inner face uniformity (std).
     */
    public static BoardReadResult readBoardDetailed(int[] pixels, BoardGeometry geom) {
        int imgW = geom.imgW;
        int imgH = geom.imgH;
        int innerR = geom.innerR;
        int covR = geom.covR;
        int bevelX = geom.bevelX;
        int bevelYUp = geom.bevelYUp;
        int bevelYDown = geom.bevelYDown;
        int step = geom.sampleStride;

        double[] midR = new double[64];
        double[] midG = new double[64];
        double[] midB = new double[64];
        double[] innerStds = new double[64];
        double[] bevelStds = new double[64];

        for (int r = 0; r < 8; r++) {
            int ry = geom.rowY[r];
            for (int c = 0; c < 8; c++) {
                int cx = geom.colX[c];
                int idx = r * 8 + c;

                int iy0 = Math.max(0, ry - innerR);
                int iy1 = Math.min(imgH, ry + innerR);
                int ix0 = Math.max(0, cx - innerR);
                int ix1 = Math.min(imgW, cx + innerR);

                long sR = 0, sG = 0, sB = 0;
                long sSqR = 0, sSqG = 0, sSqB = 0;
                int cnt = 0;
                for (int y = iy0; y < iy1; y += step) {
                    int off = y * imgW;
                    for (int x = ix0; x < ix1; x += step) {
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
                if (cnt == 0) cnt = 1;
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

                int by0 = Math.max(0, ry - bevelYUp);
                int by1 = Math.min(imgH, ry + bevelYDown);
                int bx0 = Math.max(0, cx - bevelX);
                int bx1 = Math.min(imgW, cx + bevelX);

                long bR = 0, bG = 0, bB = 0;
                long bSqR = 0, bSqG = 0, bSqB = 0;
                int bCnt = 0;
                for (int y = by0; y < by1; y += step) {
                    int off = y * imgW;
                    for (int x = bx0; x < bx1; x += step) {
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
                if (bCnt == 0) bCnt = 1;
                double bmR = (double) bR / bCnt;
                double bmG = (double) bG / bCnt;
                double bmB = (double) bB / bCnt;
                double sdR = Math.sqrt(Math.max(0.0, (double) bSqR / bCnt - bmR * bmR));
                double sdG = Math.sqrt(Math.max(0.0, (double) bSqG / bCnt - bmG * bmG));
                double sdB = Math.sqrt(Math.max(0.0, (double) bSqB / bCnt - bmB * bmB));
                bevelStds[idx] = sdR + sdG + sdB;
            }
        }

        double minBevel = Double.MAX_VALUE;
        for (int i = 0; i < 64; i++) {
            if (bevelStds[i] < minBevel) minBevel = bevelStds[i];
        }

        boolean[] isFlatCand = new boolean[64];
        int flatCount = 0;
        if (minBevel < 18.0) {
            // Select cells within +3.5 of the flattest empty cell on the board.
            // Cleanly excludes smooth-shaded 3D blocks (bevelStd ~7-13) even on 44+/64 full 720p boards!
            double relBevelThresh = Math.min(18.0, minBevel + 3.5);
            double relInnerThresh = Math.min(15.0, minBevel + 5.0);
            for (int i = 0; i < 64; i++) {
                if (bevelStds[i] <= relBevelThresh && innerStds[i] <= relInnerThresh) {
                    isFlatCand[i] = true;
                    flatCount++;
                }
            }
        }
        if (flatCount == 0) {
            for (int i = 0; i < 64; i++) {
                if (bevelStds[i] < 26.0 && innerStds[i] < 22.0) {
                    isFlatCand[i] = true;
                    flatCount++;
                }
            }
        }
        if (flatCount == 0) {
            int bestSeed = -1;
            int bestClusterSize = 0;
            for (int i = 0; i < 64; i++) {
                if (innerStds[i] >= 16.0) continue;
                int cSize = 0;
                for (int j = 0; j < 64; j++) {
                    if (innerStds[j] >= 16.0) continue;
                    double d = Math.abs(midR[i] - midR[j]) + Math.abs(midG[i] - midG[j]) + Math.abs(midB[i] - midB[j]);
                    if (d < 22.0) cSize++;
                }
                if (cSize > bestClusterSize) {
                    bestClusterSize = cSize;
                    bestSeed = i;
                }
            }
            if (bestSeed >= 0 && bestClusterSize >= 2) {
                for (int j = 0; j < 64; j++) {
                    if (innerStds[j] >= 16.0) continue;
                    double d = Math.abs(midR[bestSeed] - midR[j])
                            + Math.abs(midG[bestSeed] - midG[j])
                            + Math.abs(midB[bestSeed] - midB[j]);
                    if (d < 22.0) {
                        isFlatCand[j] = true;
                        flatCount++;
                    }
                }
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
                if (isFlatCand[i]) {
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
                int ry = geom.rowY[r];
                for (int c = 0; c < 8; c++) {
                    int cx = geom.colX[c];
                    int idx = r * 8 + c;

                    int nonEmptyPx = 0;
                    int totalPx = 0;
                    long[] qSumR = new long[4];
                    long[] qSumG = new long[4];
                    long[] qSumB = new long[4];
                    int[] qCnt = new int[4];

                    int dyStart = Math.max(-covR, -ry);
                    int dyEnd = Math.min(covR, imgH - ry);
                    int dxStart = Math.max(-covR, -cx);
                    int dxEnd = Math.min(covR, imgW - cx);

                    for (int dy = dyStart; dy < dyEnd; dy += step) {
                        int off = (ry + dy) * imgW;
                        int qRow = (dy < 0) ? 0 : 2;
                        for (int dx = dxStart; dx < dxEnd; dx += step) {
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
        return readTray(pixels, defaultXiaomiPad7Geometry(bgSide), true);
    }

    public static List<Piece> readTray(int[] pixels, int imgW, int bgSide, boolean validateShapes) {
        return readTray(pixels, defaultXiaomiPad7Geometry(bgSide), validateShapes);
    }

    /**
     * Resolution- & palette-agnostic tray reader with canonical 62-shape validation.
     * Supports wide landscape margins (modes 1/2) AND narrow portrait phone edges + gap reference (mode 3).
     */
    public static List<Piece> readTray(int[] pixels, BoardGeometry geom, boolean validateShapes) {
        int imgW = geom.imgW;
        int trayY0 = geom.trayY0;
        int trayY1 = geom.trayY1;
        int trayX0 = geom.trayX0;
        int trayX1 = geom.trayX1;
        int trayH = trayY1 - trayY0;
        int trayW = trayX1 - trayX0;
        if (trayH < 16 || trayW < 32) return new ArrayList<>();

        // Compute clean reference background RGB from gap strip below board (used in mode 3)
        float refBgR = 0f, refBgG = 0f, refBgB = 0f;
        int leftEdgeX0 = 4;
        int leftEdgeX1 = Math.max(leftEdgeX0 + 4, Math.min(geom.boardX0 - 4, 24));
        int rightEdgeX1 = imgW - 4;
        int rightEdgeX0 = Math.min(rightEdgeX1 - 4, Math.max(geom.boardX1 + 4, imgW - 24));

        if (geom.trayBgMode == 3) {
            int gx0 = Math.min(imgW - 4, geom.boardX0 + (int) geom.cellSize);
            int gx1 = Math.max(gx0 + 4, geom.boardX1 - (int) geom.cellSize);
            long sr = 0, sg = 0, sb = 0, cnt = 0;
            for (int y = geom.gapRefY0; y < geom.gapRefY1; y++) {
                int off = y * imgW;
                for (int x = gx0; x < gx1; x += 2) {
                    int argb = pixels[off + x];
                    sr += (argb >> 16) & 0xFF;
                    sg += (argb >> 8) & 0xFF;
                    sb += argb & 0xFF;
                    cnt++;
                }
            }
            if (cnt > 0) {
                refBgR = (float) sr / cnt;
                refBgG = (float) sg / cnt;
                refBgB = (float) sb / cnt;
            }
        }

        boolean[] isBlock = new boolean[trayH * trayW];
        boolean[] colHas = new boolean[trayW];

        for (int dy = 0; dy < trayH; dy++) {
            int y = trayY0 + dy;
            int rowOff = y * imgW;

            float bgR, bgG, bgB;
            if (geom.trayBgMode == 1 || geom.trayBgMode == 2) {
                int bx0 = geom.trayBgX0;
                int bx1 = geom.trayBgX1;
                int bw = Math.max(1, bx1 - bx0);
                int sumR = 0, sumG = 0, sumB = 0;
                for (int x = bx0; x < bx1; x++) {
                    int argb = pixels[rowOff + x];
                    sumR += (argb >> 16) & 0xFF;
                    sumG += (argb >> 8) & 0xFF;
                    sumB += argb & 0xFF;
                }
                bgR = (float) sumR / bw;
                bgG = (float) sumG / bw;
                bgB = (float) sumB / bw;
            } else {
                // Portrait / narrow-margin mode: sample both outer screen edges & validate against gap reference
                float[] lStat = sampleRowStripMeanAndStd(pixels, rowOff, leftEdgeX0, leftEdgeX1);
                float[] rStat = sampleRowStripMeanAndStd(pixels, rowOff, rightEdgeX0, rightEdgeX1);
                float lDiff = Math.abs(lStat[0] - refBgR) + Math.abs(lStat[1] - refBgG) + Math.abs(lStat[2] - refBgB);
                float rDiff = Math.abs(rStat[0] - refBgR) + Math.abs(rStat[1] - refBgG) + Math.abs(rStat[2] - refBgB);
                boolean lOk = (lStat[3] < 18.0f && lDiff < 120.0f);
                boolean rOk = (rStat[3] < 18.0f && rDiff < 120.0f);

                if (lOk && rOk) {
                    float lrDiff = Math.abs(lStat[0] - rStat[0]) + Math.abs(lStat[1] - rStat[1]) + Math.abs(lStat[2] - rStat[2]);
                    if (lrDiff < 30.0f) {
                        bgR = 0.5f * (lStat[0] + rStat[0]);
                        bgG = 0.5f * (lStat[1] + rStat[1]);
                        bgB = 0.5f * (lStat[2] + rStat[2]);
                    } else if (lDiff <= rDiff) {
                        bgR = lStat[0]; bgG = lStat[1]; bgB = lStat[2];
                    } else {
                        bgR = rStat[0]; bgG = rStat[1]; bgB = rStat[2];
                    }
                } else if (lOk) {
                    bgR = lStat[0]; bgG = lStat[1]; bgB = lStat[2];
                } else if (rOk) {
                    bgR = rStat[0]; bgG = rStat[1]; bgB = rStat[2];
                } else {
                    bgR = refBgR; bgG = refBgG; bgB = refBgB;
                }
            }

            float divR = Math.max(bgR, 1.0f);
            float divG = Math.max(bgG, 1.0f);
            float divB = Math.max(bgB, 1.0f);

            int blkRowOff = dy * trayW;
            for (int dx = 0; dx < trayW; dx++) {
                int argb = pixels[rowOff + trayX0 + dx];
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

        // Find contiguous horizontal segments >= trayMinSegPx
        List<int[]> rawSegs = new ArrayList<>();
        boolean inS = false;
        int start = 0;
        for (int i = 0; i < trayW; i++) {
            if (colHas[i] && !inS) {
                start = i;
                inS = true;
            } else if (!colHas[i] && inS) {
                if (i - start >= geom.trayMinSegPx) {
                    rawSegs.add(new int[] {start, i - 1});
                }
                inS = false;
            }
        }
        if (inS && trayW - start >= geom.trayMinSegPx) {
            rawSegs.add(new int[] {start, trayW - 1});
        }

        // Merge segments separated by thin seams (<= traySeamMergePx, handles diagonal pieces IDs 37..41)
        List<int[]> merged = new ArrayList<>();
        for (int[] seg : rawSegs) {
            if (!merged.isEmpty() && (seg[0] - merged.get(merged.size() - 1)[1]) <= geom.traySeamMergePx) {
                merged.get(merged.size() - 1)[1] = seg[1];
            } else {
                merged.add(new int[] {seg[0], seg[1]});
            }
        }

        double pitch = geom.trayCellPitch;
        double xPad = 0.085 * pitch;
        double yPad = 0.203 * pitch;
        int patchR = geom.trayCellPatchR;

        List<Piece> pieces = new ArrayList<>();
        for (int[] seg : merged) {
            int x0 = seg[0], x1 = seg[1];
            if (x1 - x0 + 1 < geom.trayMinPiecePx) continue;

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
            if (yCount < geom.trayMinPiecePx) continue;

            int y0 = yMin, y1 = yMax;
            int w = x1 - x0 + 1;
            int h = y1 - y0 + 1;

            int ncols = Math.max(1, Math.min(5, (int) Math.round((w - xPad) / pitch)));
            int nrows = Math.max(1, Math.min(5, (int) Math.round((h - yPad) / pitch)));

            double cx = trayX0 + (x0 + x1) / 2.0;
            double cy = trayY0 + (y0 + y1) / 2.0;

            List<int[]> cellList = new ArrayList<>();
            for (int r = 0; r < nrows; r++) {
                int py = (int) Math.round(y0 + (r + 0.48) * h / nrows);
                for (int c = 0; c < ncols; c++) {
                    int px = (int) Math.round(x0 + (c + 0.5) * w / ncols);
                    int py0 = Math.max(0, py - patchR);
                    int py1 = Math.min(trayH, py + patchR);
                    int px0 = Math.max(0, px - patchR);
                    int px1 = Math.min(trayW, px + patchR);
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
                    return new ArrayList<>();
                }
                pieces.add(new Piece(
                        cx, cy, maxR + 1, maxC + 1, cells,
                        trayX0 + x0, trayX0 + x1, trayY0 + y0, trayY0 + y1
                ));
            }
        }
        return pieces;
    }

    // returns {meanR, meanG, meanB, maxChannelStd}
    private static float[] sampleRowStripMeanAndStd(int[] pixels, int rowOff, int x0, int x1) {
        int n = Math.max(1, x1 - x0);
        long sR = 0, sG = 0, sB = 0;
        long sqR = 0, sqG = 0, sqB = 0;
        for (int x = x0; x < x1; x++) {
            int argb = pixels[rowOff + x];
            int r = (argb >> 16) & 0xFF;
            int g = (argb >> 8) & 0xFF;
            int b = argb & 0xFF;
            sR += r; sG += g; sB += b;
            sqR += (long) r * r;
            sqG += (long) g * g;
            sqB += (long) b * b;
        }
        float mR = (float) sR / n;
        float mG = (float) sG / n;
        float mB = (float) sB / n;
        float sdR = (float) Math.sqrt(Math.max(0.0, (double) sqR / n - mR * mR));
        float sdG = (float) Math.sqrt(Math.max(0.0, (double) sqG / n - mG * mG));
        float sdB = (float) Math.sqrt(Math.max(0.0, (double) sqB / n - mB * mB));
        return new float[] {mR, mG, mB, Math.max(sdR, Math.max(sdG, sdB))};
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
        return computeDragCoords(piece, r0, c0, defaultXiaomiPad7Geometry(1), 0.0);
    }

    public static DragCoords computeDragCoords(Piece piece, int r0, int c0, BoardGeometry geom, double extraLiftY) {
        double sx = piece.cx;
        double sy = piece.cy;

        double targetC = c0 + (piece.w - 1) / 2.0;
        double targetR = r0 + (piece.h - 1) / 2.0;

        int cLo = Math.max(0, Math.min(7, (int) Math.floor(targetC)));
        int cHi = Math.min(7, cLo + 1);
        double cf = targetC - cLo;
        double targetCx = geom.colX[cLo] * (1.0 - cf) + geom.colX[cHi] * cf;

        int rLo = Math.max(0, Math.min(7, (int) Math.floor(targetR)));
        int rHi = Math.min(7, rLo + 1);
        double rf = targetR - rLo;
        double targetCy = geom.rowY[rLo] * (1.0 - rf) + geom.rowY[rHi] * rf;

        double fx = sx + (targetCx - sx) / geom.dragScale;
        double fy = sy + (targetCy - sy + (geom.dragLiftY + extraLiftY)) / geom.dragScale;

        return new DragCoords(
                (float) Math.round(sx),
                (float) Math.round(sy),
                (float) Math.round(fx),
                (float) Math.round(fy)
        );
    }

    /**
     * Checks if a piece landed shifted by (dr, dc) on the board compared to expected (expR0, expC0).
     * Returns {dr, dc} if a unique shifted placement matches actualBoard bit-for-bit, or null otherwise.
     */
    public static int[] findActualPlacementOffset(long boardBefore, long actualBoard,
                                                  Piece piece, int expR0, int expC0) {
        if (actualBoard == boardBefore || piece == null) return null;
        long[] tmp = new long[2];
        int[] match = null;
        for (int dr = -2; dr <= 2; dr++) {
            int nr = expR0 + dr;
            if (nr < 0 || nr + piece.h > 8) continue;
            for (int dc = -1; dc <= 1; dc++) {
                if (dr == 0 && dc == 0) continue;
                int nc = expC0 + dc;
                if (nc < 0 || nc + piece.w > 8) continue;
                long mask = piece.shapeMask << (nr * 8 + nc);
                if ((boardBefore & mask) != 0L) continue;
                applyMove(boardBefore, mask, tmp);
                if (tmp[0] == actualBoard) {
                    if (match != null) return null; // ambiguous
                    match = new int[] {dr, dc};
                }
            }
        }
        return match;
    }
}
