package com.blockblast.bot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Pure-Java Block Blast simulator with all 5 reverse-engineered libtask.so traps:
 * 1. func_death_blcok (PID 24001) — injects missing 3x3 / 1x5 / 5x1 killer when shields drop
 * 2. LimitSmallBlock (score >= 2000 / 3000) — sharply cuts 1..3-cell small blocks
 * 3. LimitHighCombo (PID 12008) — avoids easy clears when combo >= 3 and minGap >= 5
 * 4. InstinctHard (PID 18001/18002) — selects tightest solvable triple among candidates
 * 5. Exact libtask.so scoring (10 * L * (L-1) * combo + 300 All-Clear) & 3-move sliding combo
 */
public final class LibtaskSimulator {

    public enum Mode {
        LIBTASK_FULL,
        SOLVABLE_REALISTIC,
        UNIFORM_HARD
    }

    public static final class PieceDef {
        public final String name;
        public final BlockBlastSolver.Piece piece;
        public final double baseWeight;
        public final long[] masks;

        PieceDef(String name, int[][] cells, double baseWeight) {
            int maxR = 0, maxC = 0;
            for (int[] rc : cells) {
                if (rc[0] > maxR) maxR = rc[0];
                if (rc[1] > maxC) maxC = rc[1];
            }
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
        public final boolean died;
        public final long solveNanos;
        public final int solveCalls;

        EpisodeResult(long score, int rounds, int maxCombo, int comboBreaks, boolean died, long solveNanos, int solveCalls) {
            this.score = score;
            this.rounds = rounds;
            this.maxCombo = maxCombo;
            this.comboBreaks = comboBreaks;
            this.died = died;
            this.solveNanos = solveNanos;
            this.solveCalls = solveCalls;
        }
    }

    public static final PieceDef[] CATALOG;
    private static final int IDX_3X3;
    private static final int IDX_1X5;
    private static final int IDX_5X1;
    private static final double[] CDF_BASE;
    private static final double[] CDF_HIGH;
    private static final double[] CDF_VERY_HIGH;
    private static final int[] BYTE_MIN_GAP = new int[256];

    static {
        for (int x = 0; x < 256; x++) {
            int minR = 9, run = 0;
            for (int bit = 0; bit < 8; bit++) {
                if ((x & (1 << bit)) == 0) run++;
                else if (run > 0) { if (run < minR) minR = run; run = 0; }
            }
            if (run > 0 && run < minR) minR = run;
            BYTE_MIN_GAP[x] = (minR == 9) ? 0 : minR;
        }

        List<PieceDef> list = new ArrayList<>(41);
        list.add(new PieceDef("1x1", new int[][] {{0,0}}, 0.45));
        list.add(new PieceDef("1x2", new int[][] {{0,0},{0,1}}, 1.00));
        list.add(new PieceDef("2x1", new int[][] {{0,0},{1,0}}, 1.00));
        list.add(new PieceDef("1x3", new int[][] {{0,0},{0,1},{0,2}}, 1.25));
        list.add(new PieceDef("3x1", new int[][] {{0,0},{1,0},{2,0}}, 1.25));
        list.add(new PieceDef("1x4", new int[][] {{0,0},{0,1},{0,2},{0,3}}, 0.95));
        list.add(new PieceDef("4x1", new int[][] {{0,0},{1,0},{2,0},{3,0}}, 0.95));
        list.add(new PieceDef("1x5", new int[][] {{0,0},{0,1},{0,2},{0,3},{0,4}}, 0.70));
        list.add(new PieceDef("5x1", new int[][] {{0,0},{1,0},{2,0},{3,0},{4,0}}, 0.70));
        list.add(new PieceDef("2x2", new int[][] {{0,0},{0,1},{1,0},{1,1}}, 1.45));
        list.add(new PieceDef("3x3", new int[][] {{0,0},{0,1},{0,2},{1,0},{1,1},{1,2},{2,0},{2,1},{2,2}}, 0.75));
        list.add(new PieceDef("2x3", new int[][] {{0,0},{0,1},{0,2},{1,0},{1,1},{1,2}}, 0.95));
        list.add(new PieceDef("3x2", new int[][] {{0,0},{0,1},{1,0},{1,1},{2,0},{2,1}}, 0.95));
        // Small L
        list.add(new PieceDef("sL0", new int[][] {{0,0},{1,0},{1,1}}, 1.10));
        list.add(new PieceDef("sL1", new int[][] {{0,1},{1,0},{1,1}}, 1.10));
        list.add(new PieceDef("sL2", new int[][] {{0,0},{0,1},{1,0}}, 1.10));
        list.add(new PieceDef("sL3", new int[][] {{0,0},{0,1},{1,1}}, 1.10));
        // Big L
        list.add(new PieceDef("bL0", new int[][] {{0,0},{1,0},{2,0},{2,1},{2,2}}, 0.65));
        list.add(new PieceDef("bL1", new int[][] {{0,2},{1,2},{2,0},{2,1},{2,2}}, 0.65));
        list.add(new PieceDef("bL2", new int[][] {{0,0},{0,1},{0,2},{1,0},{2,0}}, 0.65));
        list.add(new PieceDef("bL3", new int[][] {{0,0},{0,1},{0,2},{1,2},{2,2}}, 0.65));
        // L4 & J4
        list.add(new PieceDef("L40", new int[][] {{0,0},{1,0},{2,0},{2,1}}, 0.90));
        list.add(new PieceDef("L41", new int[][] {{0,0},{0,1},{0,2},{1,0}}, 0.90));
        list.add(new PieceDef("L42", new int[][] {{0,0},{0,1},{1,1},{2,1}}, 0.90));
        list.add(new PieceDef("L43", new int[][] {{0,2},{1,0},{1,1},{1,2}}, 0.90));
        list.add(new PieceDef("J40", new int[][] {{0,1},{1,1},{2,0},{2,1}}, 0.90));
        list.add(new PieceDef("J41", new int[][] {{0,0},{1,0},{1,1},{1,2}}, 0.90));
        list.add(new PieceDef("J42", new int[][] {{0,0},{0,1},{1,0},{2,0}}, 0.90));
        list.add(new PieceDef("J43", new int[][] {{0,0},{0,1},{0,2},{1,2}}, 0.90));
        // T
        list.add(new PieceDef("T0", new int[][] {{0,0},{0,1},{0,2},{1,1}}, 0.95));
        list.add(new PieceDef("T1", new int[][] {{0,1},{1,0},{1,1},{1,2}}, 0.95));
        list.add(new PieceDef("T2", new int[][] {{0,0},{1,0},{1,1},{2,0}}, 0.95));
        list.add(new PieceDef("T3", new int[][] {{0,1},{1,0},{1,1},{2,1}}, 0.95));
        // S/Z
        list.add(new PieceDef("Sh", new int[][] {{0,1},{0,2},{1,0},{1,1}}, 0.85));
        list.add(new PieceDef("Sv", new int[][] {{0,0},{1,0},{1,1},{2,1}}, 0.85));
        list.add(new PieceDef("Zh", new int[][] {{0,0},{0,1},{1,1},{1,2}}, 0.85));
        list.add(new PieceDef("Zv", new int[][] {{0,1},{1,0},{1,1},{2,0}}, 0.85));
        // Diagonals
        list.add(new PieceDef("d2a", new int[][] {{0,0},{1,1}}, 0.55));
        list.add(new PieceDef("d2b", new int[][] {{0,1},{1,0}}, 0.55));
        list.add(new PieceDef("d3a", new int[][] {{0,0},{1,1},{2,2}}, 0.40));
        list.add(new PieceDef("d3b", new int[][] {{0,2},{1,1},{2,0}}, 0.40));

        CATALOG = list.toArray(new PieceDef[0]);
        int i3 = 0, i15 = 0, i51 = 0;
        for (int i = 0; i < CATALOG.length; i++) {
            if ("3x3".equals(CATALOG[i].name)) i3 = i;
            if ("1x5".equals(CATALOG[i].name)) i15 = i;
            if ("5x1".equals(CATALOG[i].name)) i51 = i;
        }
        IDX_3X3 = i3;
        IDX_1X5 = i15;
        IDX_5X1 = i51;

        CDF_BASE = buildCdf(0);
        CDF_HIGH = buildCdf(1);
        CDF_VERY_HIGH = buildCdf(2);
    }

    private static double[] buildCdf(int tier) {
        double[] cdf = new double[CATALOG.length];
        double sum = 0.0;
        for (int i = 0; i < CATALOG.length; i++) {
            double w = CATALOG[i].baseWeight;
            int nc = CATALOG[i].piece.ncells;
            if (tier == 1 && nc <= 3) w *= 0.25;
            else if (tier == 2) {
                if (nc <= 2) w *= 0.08;
                else if (nc == 3) w *= 0.15;
            }
            sum += w;
            cdf[i] = sum;
        }
        for (int i = 0; i < cdf.length; i++) cdf[i] /= sum;
        cdf[cdf.length - 1] = 1.0;
        return cdf;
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

    private static boolean canPlaceAnyOrder(long board, int i0, int i1, int i2, long[] mv) {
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

    private static boolean boardMinGapGe5(long b) {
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

    private static boolean tripleHasMove1Clear(long board, int i0, int i1, int i2, long[] mv) {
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

    private static void nextTriple(long board, long score, int combo, Mode mode, Random rng, int[] out, long[] mv) {
        double[] cdf = (mode == Mode.LIBTASK_FULL)
                ? (score >= 3000L ? CDF_VERY_HIGH : (score >= 2000L ? CDF_HIGH : CDF_BASE))
                : CDF_BASE;

        if (mode == Mode.UNIFORM_HARD) {
            out[0] = sampleIdx(rng, cdf);
            out[1] = sampleIdx(rng, cdf);
            out[2] = sampleIdx(rng, cdf);
            return;
        }

        if (mode == Mode.LIBTASK_FULL) {
            // Trap 1: func_death_blcok (PID 24001)
            if (score >= 1500L) {
                long empty = ~board;
                long e2h = empty & ((empty >>> 1) & BlockBlastSolver.NOT_COL7);
                long e3h = e2h & ((e2h >>> 1) & BlockBlastSolver.NOT_COL7);
                boolean has3x3 = (e3h & (e3h >>> 8) & (e3h >>> 16)) != 0L;
                boolean has1x5 = (e3h & (e3h >>> 2)) != 0L;
                long e2v = empty & (empty >>> 8);
                long e3v = e2v & (e2v >>> 8);
                boolean has5x1 = (e3v & (e3v >>> 16)) != 0L;
                int[] miss = new int[3];
                int mCnt = 0;
                if (!has3x3) miss[mCnt++] = IDX_3X3;
                if (!has1x5) miss[mCnt++] = IDX_1X5;
                if (!has5x1) miss[mCnt++] = IDX_5X1;
                if (mCnt > 0 && rng.nextDouble() < (score >= 5000L ? 0.55 : 0.40)) {
                    out[0] = miss[rng.nextInt(mCnt)];
                    out[1] = sampleIdx(rng, cdf);
                    out[2] = sampleIdx(rng, cdf);
                    return;
                }
            }

            // Trap 3 & 4: LimitHighCombo & InstinctHard
            boolean limitCombo = (combo >= 3 && boardMinGapGe5(board));
            boolean instinctHard = (score >= 2500L && rng.nextDouble() < 0.28);
            int targetCands = instinctHard ? 4 : (limitCombo ? 5 : 1);

            int bestA = 0, bestB = 0, bestC = 0;
            int bestFreedom = Integer.MAX_VALUE;
            boolean found = false;
            int lastA = 0, lastB = 0, lastC = 0;
            int foundCnt = 0;

            for (int t = 0; t < 15; t++) {
                int a = sampleIdx(rng, cdf);
                int b = sampleIdx(rng, cdf);
                int c = sampleIdx(rng, cdf);
                lastA = a; lastB = b; lastC = c;
                if (canPlaceAnyOrder(board, a, b, c, mv)) {
                    if (limitCombo && !tripleHasMove1Clear(board, a, b, c, mv)) {
                        out[0] = a; out[1] = b; out[2] = c;
                        return;
                    }
                    if (!found) {
                        bestA = a; bestB = b; bestC = c;
                        bestFreedom = instinctHard ? tripleFreedom(board, a, b, c) : 0;
                        found = true;
                    } else if (instinctHard) {
                        int fr = tripleFreedom(board, a, b, c);
                        if (fr < bestFreedom) {
                            bestFreedom = fr;
                            bestA = a; bestB = b; bestC = c;
                        }
                    }
                    foundCnt++;
                    if (foundCnt >= targetCands) break;
                }
            }
            if (found) {
                out[0] = bestA; out[1] = bestB; out[2] = bestC;
            } else {
                out[0] = lastA; out[1] = lastB; out[2] = lastC;
            }
            return;
        }

        // SOLVABLE_REALISTIC
        int lastA = 0, lastB = 0, lastC = 0;
        for (int t = 0; t < 15; t++) {
            int a = sampleIdx(rng, cdf);
            int b = sampleIdx(rng, cdf);
            int c = sampleIdx(rng, cdf);
            lastA = a; lastB = b; lastC = c;
            if (canPlaceAnyOrder(board, a, b, c, mv)) {
                out[0] = a; out[1] = b; out[2] = c;
                return;
            }
        }
        out[0] = lastA; out[1] = lastB; out[2] = lastC;
    }

    public static EpisodeResult runEpisode(WeightSet w, long seed, Mode mode, int maxRounds) {
        Random rng = new Random(seed);
        long board = 0L;
        int combo = 0, msc = 0;
        long score = 0L;
        int rounds = 0, maxCombo = 0, breaks = 0;
        boolean died = false;
        long solveNanos = 0L;
        int solveCalls = 0;

        int[] triple = new int[3];
        long[] mv = new long[2];
        int[] cs = new int[3];
        List<BlockBlastSolver.Piece> pcs = new ArrayList<>(3);

        for (int r = 0; r < maxRounds; r++) {
            nextTriple(board, score, combo, mode, rng, triple, mv);
            pcs.clear();
            pcs.add(CATALOG[triple[0]].piece);
            pcs.add(CATALOG[triple[1]].piece);
            pcs.add(CATALOG[triple[2]].piece);

            long t0 = System.nanoTime();
            BlockBlastSolver.SolveResult res = BlockBlastSolver.solveRound(board, pcs, combo, msc, w);
            solveNanos += (System.nanoTime() - t0);
            solveCalls++;

            if (res.plan.isEmpty()) {
                died = true;
                break;
            }
            for (BlockBlastSolver.PlanStep st : res.plan) {
                board = st.boardAfter;
                BlockBlastSolver.stepCombo(combo, msc, st.lines, cs);
                combo = cs[0];
                msc = cs[1];
                if (cs[2] != 0) breaks++;
                if (combo > maxCombo) maxCombo = combo;
                score += BlockBlastSolver.estimateStepPoints(pcs.get(st.pieceIdx).ncells, st.lines, combo, board);
            }
            if (res.plan.size() < 3) {
                died = true;
                break;
            }
            rounds++;
        }
        return new EpisodeResult(score, rounds, maxCombo, breaks, died, solveNanos, solveCalls);
    }
}
