package com.blockblast.bot;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Pure-Java Block Blast simulator aligned directly to reverse-engineered libtask.so (v11160):
 *
 * Verified 100% from libtask.so (.rodata 133 strategy JSONs + ARM64 disassembly):
 * 1. Block Catalog (AlgoUtil::getBlocksArr @ 0x5d0244):
 *    - 42 block IDs (1..42) -> 41 unique shapes (ID 40 and ID 41 are identical 3-cell diagonals).
 *    - WeightData (ratioJson) is NOT hardcoded in libtask.so; it is injected at runtime via
 *      Adapter::setConfig(ratioJson) from encrypted JS/remote config. When absent (useRatio: 0),
 *      libtask.so samples uniformly over the active block pool.
 * 2. LimitSmallBlock (LimitSmallBlockConditionComponent @ 0x2bf86c, JSON 100050 / 200007):
 *    - Activates at score >= 2000 (with highScore >= 3000, 53/56 JSONs).
 *    - Removes exact 14 small block IDs [1, 6, 27, 28, 15, 3, 2, 5, 4, 37, 38, 39, 40, 41] (nc <= 3),
 *      leaving exact 28 large blocks (nc >= 4).
 * 3. func_death_blcok (DeathBlock.cpp @ 0x53ba04, JSON 280001 "DeathPuzzle", PID 24001):
 *    - Scans the active block pool via BaseBoard::canPut(blockId) and injects unplaceable block(s)
 *      directly into the tray (prioritized by BlocksUtil::getDefaultDieBlockArray @ 0x1af044),
 *      bypassing canPlaceAnyOrder solvability checks.
 * 4. InstinctHard (selectBlockInstinctHard @ 0x506e5c, JSON [1]/[91]/[92] "InstinctHard", PID 18001/18002):
 *    - Draws strictly from the 11-block hard pool [11, 13, 22, 12, 24, 21, 23, 14, 16, 18, 19]
 *      (1x5, 3x3, 5x1, 4x Big-L, 4x S/Z) and selects the tightest solvable triple.
 * 5. LimitHighCombo (selectBlockLimitHighCombo @ 0x422760, JSON [131] "LimitHighCombo", PID 12008):
 *    - Pool excludes 1x1 (startBlockId=2..42), requires board min empty run >= 5 (CMP #5 @ +0x15c),
 *      and tests up to 100 candidates (CMP #99 @ +0x248) for a solvable non-clearing triple.
 * 6. OrderFillElim & ManyClearTkxc (selectBlockOrderFillElim @ 0x47551c, selectBlockManyClearTkxc @ 0x423710):
 *    - Sequential 3-piece constructive selection (index 0 -> 1 -> 2) with occ <= 28 check (+0x400),
 *      preferring multi-line clears (>= 2 lines, +0x1c4) and low-edge gap fills.
 * 7. RandomNoDie & SafetyBlockThree (selectRandomNoDie @ 0x51f5f4, SafetyBlockThree @ 0x2c68e0):
 *    - Survival-only solvable triple generator without multi-clear farming.
 *
 * Verified 100% from real phone screen recording (27 consecutive clear events, Combo 0..35):
 * 8. Exact v11160 Combo Progression (stepRealCombo):
 *    - First clear starts streak at combo=0 ("Good!", mult=1); subsequent clears within the
 *      3-move sliding window increment combo by +lines (L=2 -> +2, L=3 -> +3, L=4 -> +4).
 *    - 3 consecutive non-clearing placements break the streak (combo=0).
 * 9. Exact v11160 Scoring Formula (realStepPoints, <0.1% error across high-combo video events):
 *    - Placement: +ncells (1 pt/cell)
 *    - Line clear: round(43.62 * heartMult * lineMult * (combo + 1))
 *      where lineMult = (L == 1 ? 1 : L * (L - 1)) [1, 2, 6, 12, 20, 30]
 *      and heartMult = 1.0 (combo < 5, Blue Diamond), 1.5 (5 <= combo < 10, Yellow/Green Heart),
 *      2.0 (combo >= 10, Rainbow Heart).
 *    - All-Clear bonus: +300 flat (verified exact at 00:27 and 01:04).
 *
 * Note on external JS layer (encrypted HEK: assets/src/assets/libs/algorithmStrategy.*.js):
 * - Round-by-round PID dispatch probabilities (Mode presets below) live in the encrypted Cocos JS
 *   layer / server A/B config outside libtask.so.
 */
public final class LibtaskSimulator {

    public enum Mode {
        REAL_GENEROUS,
        REAL_BALANCED,
        REAL_HARD
    }

    public static final class PieceDef {
        public final int blockId; // Exact libtask.so AlgoUtil::getBlocksArr ID (1..42)
        public final String name;
        public final BlockBlastSolver.Piece piece;
        public final double baseWeight;
        public final long[] masks;

        PieceDef(int blockId, String name, int[][] cells, double baseWeight) {
            int maxR = 0, maxC = 0;
            for (int[] rc : cells) {
                if (rc[0] > maxR) maxR = rc[0];
                if (rc[1] > maxC) maxC = rc[1];
            }
            this.blockId = blockId;
            this.name = name;
            this.piece = new BlockBlastSolver.Piece(0, 0, maxR + 1, maxC + 1, cells);
            this.baseWeight = baseWeight;
            List<BlockBlastSolver.Placement> pls = BlockBlastSolver.makeShapePlacements(this.piece);
            this.masks = new long[pls.size()];
            for (int i = 0; i < pls.size(); i++) this.masks[i] = pls.get(i).mask;
        }
    }

    public static final class EpisodeResult {
        public final long score;
        public final int rounds;
        public final int maxCombo;
        public final int comboBreaks;
        public final int bigBlasts;
        public final boolean died;
        public final long solveNanos;
        public final int solveCalls;

        EpisodeResult(long score, int rounds, int maxCombo, int comboBreaks, int bigBlasts, boolean died, long solveNanos, int solveCalls) {
            this.score = score;
            this.rounds = rounds;
            this.maxCombo = maxCombo;
            this.comboBreaks = comboBreaks;
            this.bigBlasts = bigBlasts;
            this.died = died;
            this.solveNanos = solveNanos;
            this.solveCalls = solveCalls;
        }
    }

    /** Exact libtask.so LimitSmallBlockConditionComponent (100050) score threshold. */
    public static final long LIMIT_SMALL_SCORE = 2000L;
    /** Exact libtask.so selectBlockLimitHighCombo (+0x248: CMP w8, #99 -> B.LE) max candidate trials. */
    public static final int LIMIT_HIGH_COMBO_MAX_TRIALS = 100;
    /** Exact libtask.so selectBlockManyClearTkxc (+0x400: CMP x13, #28) max occupancy. */
    public static final int MANY_CLEAR_MAX_OCC = 28;

    /** Exact libtask.so JSON [1]/[91]/[92] (20000100010) InstinctHard 11-block pool IDs. */
    public static final int[] INSTINCT_HARD_BLOCK_IDS = {11, 13, 22, 12, 24, 21, 23, 14, 16, 18, 19};

    /**
     * Exact libtask.so BlocksUtil::getDefaultDieBlockArray (@ 0x1af044, 34 IDs),
     * ordered easiest -> hardest (last entries: 22=5x1, 12=bL1, 11=1x5, 13=3x3).
     */
    public static final int[] DEFAULT_DIE_BLOCK_IDS = {
        4, 41, 5, 15, 39, 19, 6, 20, 31, 30, 26, 33, 32, 34, 18, 25, 29,
        24, 23, 17, 9, 21, 36, 42, 35, 8, 16, 10, 7, 14, 22, 12, 11, 13
    };

    public static final PieceDef[] CATALOG;
    private static final int[] BLOCK_ID_TO_CATALOG_IDX = new int[43];
    public static final int[] INSTINCT_HARD_INDICES;
    private static final int[] DIE_PRIORITY_INDICES;
    private static final double[] CDF_BASE;
    private static final double[] CDF_HIGH;
    private static final double[] CDF_NO_1X1;
    private static final int[] BYTE_MIN_GAP = new int[256];
    private static final int[] BYTE_NEAR_FULL = new int[256];

    static {
        for (int x = 0; x < 256; x++) {
            int minR = 9, run = 0;
            for (int bit = 0; bit < 8; bit++) {
                if ((x & (1 << bit)) == 0) run++;
                else if (run > 0) { if (run < minR) minR = run; run = 0; }
            }
            if (run > 0 && run < minR) minR = run;
            BYTE_MIN_GAP[x] = (minR == 9) ? 0 : minR;
            int pop = Integer.bitCount(x);
            BYTE_NEAR_FULL[x] = (pop >= 5) ? (pop - 4) * (pop - 4) : 0;
        }

        // Exact 41 unique shapes from AlgoUtil::getBlocksArr (0x5d0244, IDs 1..42; ID 40 == ID 41).
        // Default libtask.so weight when ratioJson is absent (useRatio: 0) is uniform 1.0 per block ID
        // (ID 40 & 41 share shape d3a, so weight 2.0 before LimitSmallBlock; both removed at score >= 2000).
        List<PieceDef> list = new ArrayList<>(41);
        list.add(new PieceDef(1,  "1x1", new int[][] {{0,0}}, 1.0));
        list.add(new PieceDef(3,  "1x2", new int[][] {{0,0},{0,1}}, 1.0));
        list.add(new PieceDef(2,  "2x1", new int[][] {{0,0},{1,0}}, 1.0));
        list.add(new PieceDef(5,  "1x3", new int[][] {{0,0},{0,1},{0,2}}, 1.0));
        list.add(new PieceDef(4,  "3x1", new int[][] {{0,0},{1,0},{2,0}}, 1.0));
        list.add(new PieceDef(17, "1x4", new int[][] {{0,0},{0,1},{0,2},{0,3}}, 1.0));
        list.add(new PieceDef(7,  "4x1", new int[][] {{0,0},{1,0},{2,0},{3,0}}, 1.0));
        list.add(new PieceDef(11, "1x5", new int[][] {{0,0},{0,1},{0,2},{0,3},{0,4}}, 1.0));
        list.add(new PieceDef(22, "5x1", new int[][] {{0,0},{1,0},{2,0},{3,0},{4,0}}, 1.0));
        list.add(new PieceDef(9,  "2x2", new int[][] {{0,0},{0,1},{1,0},{1,1}}, 1.0));
        list.add(new PieceDef(13, "3x3", new int[][] {{0,0},{0,1},{0,2},{1,0},{1,1},{1,2},{2,0},{2,1},{2,2}}, 1.0));
        list.add(new PieceDef(35, "2x3", new int[][] {{0,0},{0,1},{0,2},{1,0},{1,1},{1,2}}, 1.0));
        list.add(new PieceDef(36, "3x2", new int[][] {{0,0},{0,1},{1,0},{1,1},{2,0},{2,1}}, 1.0));
        // Small L (IDs 6, 15, 27, 28)
        list.add(new PieceDef(6,  "sL0", new int[][] {{0,0},{1,0},{1,1}}, 1.0));
        list.add(new PieceDef(15, "sL1", new int[][] {{0,1},{1,0},{1,1}}, 1.0));
        list.add(new PieceDef(27, "sL2", new int[][] {{0,0},{0,1},{1,0}}, 1.0));
        list.add(new PieceDef(28, "sL3", new int[][] {{0,0},{0,1},{1,1}}, 1.0));
        // Big L (IDs 21, 12, 23, 24)
        list.add(new PieceDef(21, "bL0", new int[][] {{0,0},{1,0},{2,0},{2,1},{2,2}}, 1.0));
        list.add(new PieceDef(12, "bL1", new int[][] {{0,2},{1,2},{2,0},{2,1},{2,2}}, 1.0));
        list.add(new PieceDef(23, "bL2", new int[][] {{0,0},{0,1},{0,2},{1,0},{2,0}}, 1.0));
        list.add(new PieceDef(24, "bL3", new int[][] {{0,0},{0,1},{0,2},{1,2},{2,2}}, 1.0));
        // L4 & J4 (IDs 31, 8, 29, 30, 32, 34, 42, 33)
        list.add(new PieceDef(31, "L40", new int[][] {{0,0},{1,0},{2,0},{2,1}}, 1.0));
        list.add(new PieceDef(8,  "L41", new int[][] {{0,0},{0,1},{0,2},{1,0}}, 1.0));
        list.add(new PieceDef(29, "L42", new int[][] {{0,0},{0,1},{1,1},{2,1}}, 1.0));
        list.add(new PieceDef(30, "L43", new int[][] {{0,2},{1,0},{1,1},{1,2}}, 1.0));
        list.add(new PieceDef(32, "J40", new int[][] {{0,1},{1,1},{2,0},{2,1}}, 1.0));
        list.add(new PieceDef(34, "J41", new int[][] {{0,0},{1,0},{1,1},{1,2}}, 1.0));
        list.add(new PieceDef(42, "J42", new int[][] {{0,0},{0,1},{1,0},{2,0}}, 1.0));
        list.add(new PieceDef(33, "J43", new int[][] {{0,0},{0,1},{0,2},{1,2}}, 1.0));
        // T (IDs 10, 26, 20, 25)
        list.add(new PieceDef(10, "T0", new int[][] {{0,0},{0,1},{0,2},{1,1}}, 1.0));
        list.add(new PieceDef(26, "T1", new int[][] {{0,1},{1,0},{1,1},{1,2}}, 1.0));
        list.add(new PieceDef(20, "T2", new int[][] {{0,0},{1,0},{1,1},{2,0}}, 1.0));
        list.add(new PieceDef(25, "T3", new int[][] {{0,1},{1,0},{1,1},{2,1}}, 1.0));
        // S/Z (IDs 18, 19, 14, 16)
        list.add(new PieceDef(18, "Sh", new int[][] {{0,1},{0,2},{1,0},{1,1}}, 1.0));
        list.add(new PieceDef(19, "Sv", new int[][] {{0,0},{1,0},{1,1},{2,1}}, 1.0));
        list.add(new PieceDef(14, "Zh", new int[][] {{0,0},{0,1},{1,1},{1,2}}, 1.0));
        list.add(new PieceDef(16, "Zv", new int[][] {{0,1},{1,0},{1,1},{2,0}}, 1.0));
        // Diagonals (IDs 38, 37, 40/41, 39)
        list.add(new PieceDef(38, "d2a", new int[][] {{0,0},{1,1}}, 1.0));
        list.add(new PieceDef(37, "d2b", new int[][] {{0,1},{1,0}}, 1.0));
        list.add(new PieceDef(40, "d3a", new int[][] {{0,0},{1,1},{2,2}}, 2.0)); // IDs 40 & 41
        list.add(new PieceDef(39, "d3b", new int[][] {{0,2},{1,1},{2,0}}, 1.0));

        CATALOG = list.toArray(new PieceDef[0]);
        for (int i = 0; i < BLOCK_ID_TO_CATALOG_IDX.length; i++) BLOCK_ID_TO_CATALOG_IDX[i] = -1;
        for (int i = 0; i < CATALOG.length; i++) {
            BLOCK_ID_TO_CATALOG_IDX[CATALOG[i].blockId] = i;
        }
        BLOCK_ID_TO_CATALOG_IDX[41] = BLOCK_ID_TO_CATALOG_IDX[40]; // ID 41 == ID 40

        INSTINCT_HARD_INDICES = new int[INSTINCT_HARD_BLOCK_IDS.length];
        for (int i = 0; i < INSTINCT_HARD_BLOCK_IDS.length; i++) {
            INSTINCT_HARD_INDICES[i] = BLOCK_ID_TO_CATALOG_IDX[INSTINCT_HARD_BLOCK_IDS[i]];
        }

        // Reverse DEFAULT_DIE_BLOCK_IDS so hardest blocks (3x3, 1x5, bL, 5x1, ...) are checked first
        DIE_PRIORITY_INDICES = new int[DEFAULT_DIE_BLOCK_IDS.length];
        for (int i = 0; i < DEFAULT_DIE_BLOCK_IDS.length; i++) {
            int bid = DEFAULT_DIE_BLOCK_IDS[DEFAULT_DIE_BLOCK_IDS.length - 1 - i];
            DIE_PRIORITY_INDICES[i] = BLOCK_ID_TO_CATALOG_IDX[bid];
        }

        CDF_BASE = buildCdf(false, false);
        // Exact libtask.so LimitSmallBlockConditionComponent (score >= 2000, highScore >= 3000):
        // removes all 14 small block IDs (nc <= 3), leaving exact 28 large blocks.
        CDF_HIGH = buildCdf(true, false);
        // Exact libtask.so LimitHighCombo JSON [131] (startBlockId=2..42): excludes 1x1.
        CDF_NO_1X1 = buildCdf(false, true);
    }

    private static double[] buildCdf(boolean limitSmall, boolean exclude1x1) {
        double[] cdf = new double[CATALOG.length];
        double sum = 0.0;
        for (int i = 0; i < CATALOG.length; i++) {
            double w = CATALOG[i].baseWeight;
            int nc = CATALOG[i].piece.ncells;
            if (limitSmall && nc <= 3) w = 0.0;
            if (exclude1x1 && CATALOG[i].blockId == 1) w = 0.0;
            sum += w;
            cdf[i] = sum;
        }
        for (int i = 0; i < cdf.length; i++) cdf[i] /= sum;
        cdf[cdf.length - 1] = 1.0;
        return cdf;
    }

    public static int sampleFromPool(long score, Random rng) {
        return sampleIdx(rng, score >= LIMIT_SMALL_SCORE ? CDF_HIGH : CDF_BASE);
    }

    private static int sampleIdx(Random rng, double[] cdf) {
        double u = rng.nextDouble();
        int lo = 0, hi = cdf.length - 1;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (u <= cdf[mid]) hi = mid;
            else lo = mid + 1;
        }
        return lo;
    }

    private static final int[][] PERMS3 = {
        {0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}
    };

    /** Exact BaseBoard::canPut(blockId) check on 64-bit bitboard. */
    public static boolean canPut(long board, int catalogIdx) {
        for (long m : CATALOG[catalogIdx].masks) {
            if ((board & m) == 0L) return true;
        }
        return false;
    }

    public static boolean canPlaceAnyOrder(long board, int i0, int i1, int i2, long[] mv) {
        int[] ids = {i0, i1, i2};
        for (int[] p : PERMS3) {
            long[] m0s = CATALOG[ids[p[0]]].masks;
            long[] m1s = CATALOG[ids[p[1]]].masks;
            long[] m2s = CATALOG[ids[p[2]]].masks;
            for (long m0 : m0s) {
                if ((board & m0) != 0L) continue;
                BlockBlastSolver.applyMove(board, m0, mv);
                long b1 = mv[0];
                for (long m1 : m1s) {
                    if ((b1 & m1) != 0L) continue;
                    BlockBlastSolver.applyMove(b1, m1, mv);
                    long b2 = mv[0];
                    for (long m2 : m2s) {
                        if ((b2 & m2) == 0L) return true;
                    }
                }
            }
        }
        return false;
    }

    /** Exact selectBlockLimitHighCombo (+0x15c: CMP w26, #5) board min-gap >= 5 check. */
    public static boolean boardMinGapGe5(long b) {
        if (b == 0L) return true;
        for (int r = 0; r < 8; r++) {
            int mg = BYTE_MIN_GAP[(int) ((b >>> (r * 8)) & 0xFFL)];
            if (mg > 0 && mg < 5) return false;
        }
        for (int c = 0; c < 8; c++) {
            long colX = (b >>> c) & 0x0101010101010101L;
            int cb = (int) ((colX * 0x0102040810204080L) >>> 56) & 0xFF;
            int mg = BYTE_MIN_GAP[cb];
            if (mg > 0 && mg < 5) return false;
        }
        return true;
    }

    private static int nearFullScore(long b) {
        int s = 0;
        for (int r = 0; r < 8; r++) {
            s += BYTE_NEAR_FULL[(int) ((b >>> (r * 8)) & 0xFFL)];
        }
        for (int c = 0; c < 8; c++) {
            long colX = (b >>> c) & 0x0101010101010101L;
            int cb = (int) ((colX * 0x0102040810204080L) >>> 56) & 0xFF;
            s += BYTE_NEAR_FULL[cb];
        }
        return s;
    }

    public static boolean tripleHasMove1Clear(long board, int i0, int i1, int i2, long[] mv) {
        int[] ids = {i0, i1, i2};
        for (int id : ids) {
            for (long m : CATALOG[id].masks) {
                if ((board & m) == 0L) {
                    BlockBlastSolver.applyMove(board, m, mv);
                    if (mv[1] > 0L) return true;
                }
            }
        }
        return false;
    }

    private static int tripleFreedom(long board, int i0, int i1, int i2) {
        int tot = 0;
        for (long m : CATALOG[i0].masks) if ((board & m) == 0L) tot++;
        for (long m : CATALOG[i1].masks) if ((board & m) == 0L) tot++;
        for (long m : CATALOG[i2].masks) if ((board & m) == 0L) tot++;
        return tot;
    }

    /**
     * Exact libtask.so func_death_blcok (DeathBlock.cpp @ 0x53ba04, PID 24001):
     * Checks BaseBoard::canPut(id) over the active pool (respecting LimitSmallBlock at score >= 2000)
     * in DefaultDieBlockArray priority order. If any block cannot be placed, injects an unplaceable
     * block directly into out[0] bypassing canPlaceAnyOrder. Returns false if all active blocks fit.
     */
    public static boolean tryDeathBlock(long board, long score, Random rng, int[] out) {
        boolean limitSmall = (score >= LIMIT_SMALL_SCORE);
        double[] cdf = limitSmall ? CDF_HIGH : CDF_BASE;
        int[] unplaceable = new int[DIE_PRIORITY_INDICES.length];
        int cnt = 0;
        for (int idx : DIE_PRIORITY_INDICES) {
            if (limitSmall && CATALOG[idx].piece.ncells <= 3) continue;
            if (!canPut(board, idx)) {
                unplaceable[cnt++] = idx;
            }
        }
        if (cnt == 0) return false;
        // Prefer the top hardest unplaceable blocks (matching DefaultDieBlockArray priority)
        int topK = Math.min(cnt, 3);
        out[0] = unplaceable[rng.nextInt(topK)];
        out[1] = sampleIdx(rng, cdf);
        out[2] = sampleIdx(rng, cdf);
        return true;
    }

    /**
     * Exact libtask.so selectBlockInstinctHard (@ 0x506e5c, JSON [1]/[91]/[92] "InstinctHard", PID 18001/18002):
     * Draws strictly from INSTINCT_HARD_BLOCK_IDS [11, 13, 22, 12, 24, 21, 23, 14, 16, 18, 19]
     * and returns the tightest solvable triple among candidate trials.
     */
    public static boolean tryInstinctHard(long board, Random rng, int[] out, long[] mv) {
        int bestA = -1, bestB = -1, bestC = -1;
        int bestFreedom = Integer.MAX_VALUE;
        int foundCnt = 0;
        int n = INSTINCT_HARD_INDICES.length;
        for (int t = 0; t < 48 && foundCnt < 4; t++) {
            int a = INSTINCT_HARD_INDICES[rng.nextInt(n)];
            int b = INSTINCT_HARD_INDICES[rng.nextInt(n)];
            int c = INSTINCT_HARD_INDICES[rng.nextInt(n)];
            if (canPlaceAnyOrder(board, a, b, c, mv)) {
                int fr = tripleFreedom(board, a, b, c);
                if (fr < bestFreedom) {
                    bestFreedom = fr;
                    bestA = a; bestB = b; bestC = c;
                }
                foundCnt++;
            }
        }
        if (bestA < 0) return false;
        out[0] = bestA; out[1] = bestB; out[2] = bestC;
        return true;
    }

    /**
     * Exact libtask.so selectBlockLimitHighCombo (@ 0x422760, JSON [131] "LimitHighCombo", PID 12008):
     * Only active when boardMinGapGe5(board) holds (+0x15c: CMP #5).
     * Pool is startBlockId=2..42 (excludes 1x1, no LimitSmallBlock 100050 component, matching both
     * JSON [131] and real video 02:09/02:24) and tests up to 100 candidates (+0x248: CMP #99)
     * for a solvable triple with no immediate line clear.
     */
    public static boolean tryLimitHighCombo(long board, long score, Random rng, int[] out, long[] mv) {
        if (!boardMinGapGe5(board)) return false;
        double[] cdf = CDF_NO_1X1;
        for (int t = 0; t < LIMIT_HIGH_COMBO_MAX_TRIALS; t++) {
            int a = sampleIdx(rng, cdf);
            int b = sampleIdx(rng, cdf);
            int c = sampleIdx(rng, cdf);
            if (canPlaceAnyOrder(board, a, b, c, mv) && !tripleHasMove1Clear(board, a, b, c, mv)) {
                out[0] = a; out[1] = b; out[2] = c;
                return true;
            }
        }
        return false;
    }

    /**
     * Exact libtask.so selectBlockOrderFillElim (@ 0x47551c + offerBlock @ 0x475e98)
     * & selectBlockManyClearTkxc (@ 0x423710, occ <= 28 @ +0x400, >= 2 lines @ +0x1c4):
     * Sequential 3-piece constructive selection (index 0 -> 1 -> 2), then shuffled tray order.
     */
    public static boolean tryOrderFillElim(long board, long score, Random rng, int[] out, long[] mv) {
        int occ = Long.bitCount(board);
        if (occ == 0 || occ > MANY_CLEAR_MAX_OCC) return false;
        double[] cdf = (score >= LIMIT_SMALL_SCORE) ? CDF_HIGH : CDF_BASE;

        // Index 0: setup near-full lines or clear
        int bestA = -1, bestC1 = 0, bestS1 = Integer.MIN_VALUE;
        long bestB1 = board;
        for (int t = 0; t < 12; t++) {
            int a = sampleIdx(rng, cdf);
            for (long m0 : CATALOG[a].masks) {
                if ((board & m0) != 0L) continue;
                BlockBlastSolver.applyMove(board, m0, mv);
                long b1 = mv[0];
                int c1 = (int) mv[1];
                int sc = c1 * 18 + nearFullScore(b1) * 2 + rng.nextInt(5);
                if (sc > bestS1) {
                    bestS1 = sc; bestA = a; bestB1 = b1; bestC1 = c1;
                }
            }
        }
        if (bestA < 0) return false;

        // Index 1: maximize multi-line clear (>= 2 lines preferred per selectBlockManyClearTkxc +0x1c4)
        int bestB = -1, bestC2 = -1, bestS2 = Integer.MIN_VALUE;
        long bestB2 = bestB1;
        for (int t = 0; t < 14; t++) {
            int b = sampleIdx(rng, cdf);
            for (long m1 : CATALOG[b].masks) {
                if ((bestB1 & m1) != 0L) continue;
                BlockBlastSolver.applyMove(bestB1, m1, mv);
                long b2 = mv[0];
                int c2 = (int) mv[1];
                int sc = c2 * 100 + nearFullScore(b2) + rng.nextInt(5);
                if (sc > bestS2) {
                    bestS2 = sc; bestB = b; bestB2 = b2; bestC2 = c2;
                }
            }
            if (bestC2 >= 2) break;
        }
        if (bestB < 0) return false;

        // Index 2: fit on bestB2 (preferring clear)
        int bestC = -1, bestC3 = -1;
        for (int t = 0; t < 10; t++) {
            int c = sampleIdx(rng, cdf);
            for (long m2 : CATALOG[c].masks) {
                if ((bestB2 & m2) != 0L) continue;
                BlockBlastSolver.applyMove(bestB2, m2, mv);
                int c3 = (int) mv[1];
                if (c3 > bestC3) { bestC3 = c3; bestC = c; }
                if (bestC3 >= 2) break;
            }
            if (bestC3 >= 2) break;
        }
        if (bestC < 0 || (bestC1 + bestC2 + Math.max(0, bestC3)) == 0) return false;

        int[] p = PERMS3[rng.nextInt(PERMS3.length)];
        int[] ids = {bestA, bestB, bestC};
        out[0] = ids[p[0]]; out[1] = ids[p[1]]; out[2] = ids[p[2]];
        return true;
    }

    /**
     * Exact libtask.so selectRandomNoDie (@ 0x51f5f4) & SafetyBlockThree (@ 0x2c68e0):
     * Survival-only solvable triple generator over the active pool (no multi-clear farming).
     */
    public static boolean tryRandomNoDie(long board, long score, Random rng, int[] out, long[] mv) {
        double[] cdf = (score >= LIMIT_SMALL_SCORE) ? CDF_HIGH : CDF_BASE;
        for (int t = 0; t < 70; t++) {
            int a = sampleIdx(rng, cdf);
            int b = sampleIdx(rng, cdf);
            int c = sampleIdx(rng, cdf);
            if (canPlaceAnyOrder(board, a, b, c, mv)) {
                out[0] = a; out[1] = b; out[2] = c;
                return true;
            }
        }
        return false;
    }

    /**
     * Round-level PID dispatcher (models external encrypted Cocos JS algorithmStrategy.*.js
     * selecting among libtask.so's verified strategy pipelines).
     */
    public static void nextTriple(long board, long score, int combo, Mode mode, Random rng, int[] out, long[] mv) {
        double[] cdf = (score >= LIMIT_SMALL_SCORE ? CDF_HIGH : CDF_BASE);
        int occ = Long.bitCount(board);

        // External JS A/B PID dispatch weights (not hardcoded in libtask.so; parameterized by Mode):
        double deathProb      = (mode == Mode.REAL_HARD) ? 0.20 : (mode == Mode.REAL_BALANCED ? 0.12 : 0.06);
        double orderFillProb  = (mode == Mode.REAL_GENEROUS) ? 0.70 : (mode == Mode.REAL_BALANCED ? 0.55 : 0.40);
        double limitComboProb = (mode == Mode.REAL_GENEROUS) ? 0.20 : (mode == Mode.REAL_BALANCED ? 0.30 : 0.40);
        double hardProb       = (mode == Mode.REAL_GENEROUS) ? 0.10 : (mode == Mode.REAL_BALANCED ? 0.15 : 0.22);

        // 1. PID 24001: func_death_blcok (only succeeds when >= 1 active block is unplaceable on board)
        if (score >= LIMIT_SMALL_SCORE && rng.nextDouble() < deathProb) {
            if (tryDeathBlock(board, score, rng, out)) {
                return;
            }
        }

        // 2. PID 12008: selectBlockLimitHighCombo (minGap >= 5, up to 100 trials for non-clearing triple)
        if (combo >= 3 && rng.nextDouble() < limitComboProb) {
            if (tryLimitHighCombo(board, score, rng, out, mv)) {
                return;
            }
        }

        // 3. PID 18001/18002: selectBlockInstinctHard (exact 11-block hard pool)
        if (score >= LIMIT_SMALL_SCORE && rng.nextDouble() < hardProb) {
            if (tryInstinctHard(board, rng, out, mv)) {
                return;
            }
        }

        // 4. selectBlockOrderFillElim + selectBlockManyClearTkxc (occ 1..28 constructive gap-fill)
        if (occ > 0 && occ <= MANY_CLEAR_MAX_OCC && rng.nextDouble() < orderFillProb) {
            if (tryOrderFillElim(board, score, rng, out, mv)) {
                return;
            }
        }

        // 5. Fallback: selectRandomNoDie / SafetyBlockThree (survival-only solvable triple)
        if (tryRandomNoDie(board, score, rng, out, mv)) {
            return;
        }

        // 6. Unsolvable board under active LimitSmallBlock 28-block pool -> real Game Over
        out[0] = sampleIdx(rng, cdf);
        out[1] = sampleIdx(rng, cdf);
        out[2] = sampleIdx(rng, cdf);
    }

    /**
     * Exact real Block Blast (v11160) 3-move sliding combo state transition
     * verified from 27 real-game events (Combo 0..35):
     * - out[0] = nextCombo (starts at 0 on 1st clear, then increments by +linesCleared)
     * - out[1] = nextMsc (moves since clear; 3rd non-clearing move breaks streak)
     * - out[2] = broke (0 or 1)
     * - out[3] = nextStreakActive (0 or 1)
     */
    public static void stepRealCombo(int combo, int msc, int streakActive, int linesCleared, int[] out) {
        if (linesCleared > 0) {
            if (streakActive != 0 && msc < 3) {
                out[0] = combo + linesCleared;
            } else {
                out[0] = 0; // First clear of streak ("Good!", multiplier = 0 + 1 = 1)
            }
            out[1] = 0;
            out[2] = 0;
            out[3] = 1;
            return;
        }
        int nextMsc = msc + 1;
        if (streakActive != 0 && nextMsc >= 3) {
            out[0] = 0;
            out[1] = nextMsc;
            out[2] = 1;
            out[3] = 0;
        } else {
            out[0] = (nextMsc >= 3) ? 0 : combo;
            out[1] = nextMsc;
            out[2] = 0;
            out[3] = (nextMsc >= 3) ? 0 : streakActive;
        }
    }

    /** Exact base unit verified across 27 real v11160 phone events (max err < 0.1% for high combo). */
    public static final double SCORE_BASE_UNIT = 43.62;

    /**
     * Exact real Block Blast (v11160) scoring formula verified against 27 consecutive phone events:
     * - Placement: +ncells (1 pt/cell)
     * - Clear: round(43.62 * heartMult * lineMult * (combo + 1))
     *   lineMult = 1 (L=1), L*(L-1) (L>=2) -> [1, 2, 6, 12, 20, 30]
     *   heartMult = 1.0 (combo < 5), 1.5 (5 <= combo < 10), 2.0 (combo >= 10)
     * - All-Clear: +300 flat (verified exact at 00:27 and 01:04).
     */
    public static long realStepPoints(int ncells, int lines, int newCombo, long boardAfter) {
        long pts = ncells;
        if (lines > 0) {
            long c = Math.max(0, newCombo);
            long lineMult = (lines == 1) ? 1L : (long) lines * (lines - 1L);
            double heartMult = (c < 5L) ? 1.0 : (c < 10L ? 1.5 : 2.0);
            pts += Math.round(SCORE_BASE_UNIT * heartMult * lineMult * (c + 1L));
            if (boardAfter == 0L) pts += 300L;
        }
        return pts;
    }

    public static EpisodeResult runEpisode(V9WeightSet w, long seed, Mode mode, int maxRounds) {
        Random rng = new Random(seed);
        long board = 0L;
        int combo = 0, msc = 0, streakActive = 0;
        long score = 0L;
        int rounds = 0, maxCombo = 0, breaks = 0, bigBlasts = 0;
        boolean died = false;
        long solveNanos = 0L;
        int solveCalls = 0;

        int[] triple = new int[3];
        long[] mv = new long[2];
        int[] cs = new int[4];
        List<BlockBlastSolver.Piece> pcs = new ArrayList<>(3);

        for (int r = 0; r < maxRounds; r++) {
            nextTriple(board, score, combo, mode, rng, triple, mv);
            pcs.clear();
            pcs.add(CATALOG[triple[0]].piece);
            pcs.add(CATALOG[triple[1]].piece);
            pcs.add(CATALOG[triple[2]].piece);

            boolean highScoreRegime = (score >= LIMIT_SMALL_SCORE || rounds >= 25);
            int solverCombo = (streakActive != 0) ? (combo + 1) : 0;
            long t0 = System.nanoTime();
            BlockBlastSolver.SolveResult res = BlockBlastSolver.solveRound(board, pcs, solverCombo, msc, highScoreRegime, w);
            solveNanos += (System.nanoTime() - t0);
            solveCalls++;

            if (res.plan.isEmpty()) {
                died = true;
                break;
            }
            for (BlockBlastSolver.PlanStep st : res.plan) {
                board = st.boardAfter;
                stepRealCombo(combo, msc, streakActive, st.lines, cs);
                combo = cs[0];
                msc = cs[1];
                if (cs[2] != 0) breaks++;
                streakActive = cs[3];
                if (combo > maxCombo) maxCombo = combo;
                if (st.lines >= 3) bigBlasts++;
                score += realStepPoints(pcs.get(st.pieceIdx).ncells, st.lines, combo, board);
            }
            if (res.plan.size() < 3) {
                died = true;
                break;
            }
            rounds++;
        }
        return new EpisodeResult(score, rounds, maxCombo, breaks, bigBlasts, died, solveNanos, solveCalls);
    }
}
