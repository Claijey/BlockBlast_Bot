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
 * Pure-Java Grandmaster v6.0 Block Blast 64-bit bitboard solver (zero Android dependencies).
 * Uses the real-world 7M-proven libtask.so evaluation & combo engine:
 * - O(1) SWAR applyMove (bitwise row/col clear)
 * - func_death_blcok (3x3/1x5/5x1 disjoint shields), LimitHighCombo (minGap>=5), LimitSmallBlock (1/2/3-cell cavities)
 * - Exact 3-move sliding combo window with 6.6x combo-scaled super-linear multi-clear rewards
 * - Lossless Ply2Key transposition table, duplicate-permutation skipping, tiered InstinctHard rescue
 */
public final class BlockBlastSolver {

    public static final long NOT_COL0 = 0xFEFEFEFEFEFEFEFEL;
    public static final long NOT_COL7 = 0x7F7F7F7F7F7F7F7FL;
    public static final long COL_BITS_0_6 = 0x7F7F7F7F7F7F7F7FL;
    public static final long CENTER_4X4;

    private static final int[] BYTE_POP = new int[256];
    private static final int[] BYTE_MIN_GAP = new int[256];
    private static final boolean[] BYTE_SINGLE_GAP = new boolean[256];

    static {
        long c4 = 0L;
        for (int r = 2; r < 6; r++) {
            for (int c = 2; c < 6; c++) {
                c4 |= 1L << (r * 8 + c);
            }
        }
        CENTER_4X4 = c4;

        for (int x = 0; x < 256; x++) {
            BYTE_POP[x] = Integer.bitCount(x);
            int minR = 9, run = 0, runCount = 0;
            for (int bit = 0; bit < 8; bit++) {
                if ((x & (1 << bit)) == 0) {
                    run++;
                } else if (run > 0) {
                    if (run < minR) minR = run;
                    runCount++;
                    run = 0;
                }
            }
            if (run > 0) {
                if (run < minR) minR = run;
                runCount++;
            }
            BYTE_MIN_GAP[x] = (minR == 9) ? 0 : minR;
            BYTE_SINGLE_GAP[x] = (runCount == 1);
        }
    }

    private BlockBlastSolver() {}

    public static final class Piece {
        public final double cx;
        public final double cy;
        public final int h;
        public final int w;
        public final int[][] cells;
        public final int ncells;
        public final long baseMask;
        public final String shapeKey;

        public Piece(double cx, double cy, int h, int w, int[][] cells) {
            this.cx = cx;
            this.cy = cy;
            this.h = h;
            this.w = w;
            this.cells = cells;
            this.ncells = cells.length;
            long base = 0L;
            StringBuilder sb = new StringBuilder(cells.length * 4);
            for (int[] rc : cells) {
                base |= 1L << (rc[0] * 8 + rc[1]);
                sb.append(rc[0]).append(',').append(rc[1]).append(';');
            }
            this.baseMask = base;
            this.shapeKey = sb.toString();
        }
    }

    public static final class Placement {
        public final int r0;
        public final int c0;
        public final long mask;

        public Placement(int r0, int c0, long mask) {
            this.r0 = r0;
            this.c0 = c0;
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
        public final int finalMovesSinceClear;
        public final double bestScore;

        public SolveResult(List<PlanStep> plan, int finalCombo, int finalMovesSinceClear, double bestScore) {
            this.plan = plan;
            this.finalCombo = finalCombo;
            this.finalMovesSinceClear = finalMovesSinceClear;
            this.bestScore = bestScore;
        }
    }

    public static List<Placement> makeShapePlacements(Piece p) {
        int maxR = 9 - p.h;
        int maxC = 9 - p.w;
        List<Placement> out = new ArrayList<>(Math.max(0, maxR * maxC));
        for (int r0 = 0; r0 < maxR; r0++) {
            int rowShift = r0 * 8;
            for (int c0 = 0; c0 < maxC; c0++) {
                out.add(new Placement(r0, c0, p.baseMask << (rowShift + c0)));
            }
        }
        return out;
    }

    /** O(1) SWAR bitwise move application: returns new board in out[0] and lines cleared in out[1]. */
    public static void applyMove(long board, long mask, long[] out) {
        long nb = board | mask;
        long rAnd = nb & (nb >>> 4);
        rAnd &= (rAnd >>> 2);
        rAnd &= (rAnd >>> 1);
        long fullRows = rAnd & 0x0101010101010101L;

        long cAnd = nb & (nb >>> 32);
        cAnd &= (cAnd >>> 16);
        cAnd &= (cAnd >>> 8);
        long fullCols = cAnd & 0xFFL;

        if ((fullRows | fullCols) == 0L) {
            out[0] = nb;
            out[1] = 0L;
            return;
        }
        long clearMask = 0L;
        int lines = 0;
        if (fullRows != 0L) {
            clearMask |= fullRows * 0xFFL;
            lines += Long.bitCount(fullRows);
        }
        if (fullCols != 0L) {
            clearMask |= fullCols * 0x0101010101010101L;
            lines += Long.bitCount(fullCols);
        }
        out[0] = nb & ~clearMask;
        out[1] = lines;
    }

    public static boolean hasCoreShields(long b) {
        long empty = ~b;
        long e2h = empty & ((empty >>> 1) & NOT_COL7);
        long e3h = e2h & ((e2h >>> 1) & NOT_COL7);
        if ((e3h & (e3h >>> 8) & (e3h >>> 16)) == 0L) return false;
        if ((e3h & (e3h >>> 2)) == 0L) return false;
        long e2v = empty & (empty >>> 8);
        long e3v = e2v & (e2v >>> 8);
        return (e3v & (e3v >>> 16)) != 0L;
    }

    private static long expand3x3Footprint(long bit) {
        long r0 = bit | (bit << 1) | (bit << 2);
        return r0 | (r0 << 8) | (r0 << 16);
    }

    private static long expand1x5Footprint(long bit) {
        return bit | (bit << 1) | (bit << 2) | (bit << 3) | (bit << 4);
    }

    private static long expand5x1Footprint(long bit) {
        return bit | (bit << 8) | (bit << 16) | (bit << 24) | (bit << 32);
    }

    /** 7M-proven libtask.so O(1) bitboard evaluation using default V9Weights. */
    public static double evalBoard(long b, int combo, boolean highScoreRegime) {
        return evalBoard(b, combo, highScoreRegime, V9WeightSet.DEFAULT);
    }

    /** Thread-safe 46-parameter O(1) bitboard evaluation (DEFAULT = exact Claijey 7M). */
    public static double evalBoard(long b, int combo, boolean highScoreRegime, V9WeightSet w) {
        if (b == 0L) {
            if (combo <= 2) return w.emptyLowBonus;
            return -w.emptyHighBase - w.emptyHighSlope * Math.min(combo, 30);
        }

        int cnt = Long.bitCount(b);
        double score;
        if (combo >= 3) {
            double occCap = w.idealOccCap;
            if (cnt < 12) {
                score = -w.occLowPen * (12 - cnt);
            } else if (cnt <= occCap) {
                score = -w.occMidSlope * (cnt - 12);
            } else {
                double baseHigh = -w.occMidSlope * (occCap - 12.0);
                double over = cnt - occCap;
                score = baseHigh - w.occOverLinear * over - w.occOverQuad * (over * over);
            }
        } else {
            int over = Math.max(0, cnt - 16);
            score = -w.occLowComboLinear * cnt - w.occLowComboQuad * (over * over);
        }

        long empty = ~b;
        long e2h = empty & ((empty >>> 1) & NOT_COL7);
        long e3h = e2h & ((e2h >>> 1) & NOT_COL7);
        long e4h = e3h & ((e3h >>> 1) & NOT_COL7);
        long e5h = e3h & (e3h >>> 2);

        long e2v = empty & (empty >>> 8);
        long e3v = e2v & (e2v >>> 8);
        long e4v = e3v & (e3v >>> 8);
        long e5v = e3v & (e3v >>> 16);

        long e2x2 = e2h & (e2h >>> 8);
        long e2x3 = e3h & (e3h >>> 8);
        long e3x2 = e2x2 & (e2h >>> 16);
        long e3x3 = e2x3 & (e3h >>> 16);

        int fit3x3 = Long.bitCount(e3x3);
        int fit1x5 = Long.bitCount(e5h);
        int fit5x1 = Long.bitCount(e5v);
        int fit2x2 = Long.bitCount(e2x2);

        // Primary func_death_blcok (PID 24001) shield: keep 3x3, 1x5, and 5x1 open
        if (fit3x3 == 0) {
            score -= w.penNo3x3;
        } else if (fit3x3 == 1) {
            score -= w.penOne3x3;
        } else {
            score += Math.min(fit3x3, 10) * w.bonus3x3;
        }

        if (fit1x5 == 0) {
            score -= w.penNo1x5;
            if (e4h == 0L) score -= w.penNo1x4;
        } else if (fit1x5 == 1) {
            score -= w.penOne5line;
        } else {
            score += Math.min(fit1x5, 10) * w.bonus5line;
        }

        if (fit5x1 == 0) {
            score -= w.penNo5x1;
            if (e4v == 0L) score -= w.penNo4x1;
        } else if (fit5x1 == 1) {
            score -= w.penOne5line;
        } else {
            score += Math.min(fit5x1, 10) * w.bonus5line;
        }

        if (fit3x3 == 1 && (fit1x5 == 1 || fit5x1 == 1)) {
            long fp3 = expand3x3Footprint(e3x3);
            if (fit1x5 == 1 && (fp3 & expand1x5Footprint(e5h)) != 0L) score -= w.penShieldOverlap;
            if (fit5x1 == 1 && (fp3 & expand5x1Footprint(e5v)) != 0L) score -= w.penShieldOverlap;
        }

        if (fit2x2 == 0) {
            score -= w.penNo2x2;
        } else {
            score += Math.min(fit2x2, 12) * w.bonus2x2;
        }

        if (e2x3 == 0L) score -= w.penNo2x3;
        if (e3x2 == 0L) score -= w.penNo2x3;

        long e3hS16 = e3h >>> 16;
        long e3vS2 = e3v >>> 2;
        int lFits = ((e3v & e3hS16) != 0L ? 1 : 0)
                + ((e3vS2 & e3hS16) != 0L ? 1 : 0)
                + ((e3h & e3v) != 0L ? 1 : 0)
                + ((e3h & e3vS2) != 0L ? 1 : 0);
        score += lFits * w.bonusL;
        if (lFits < 4) score -= (4 - lFits) * w.penMissingL;

        int hTrans = Long.bitCount((b ^ (b >>> 1)) & NOT_COL7);
        int vTrans = Long.bitCount(b ^ (b >>> 8));
        score -= w.penTransition * (hTrans + vTrans);

        // Exact 1-, 2-, and 3-cell enclosed cavities (LimitSmallBlock defense)
        long nbrDown = empty >>> 8;
        long nbrUp = empty << 8;
        long nbrRight = (empty >>> 1) & NOT_COL7;
        long nbrLeft = (empty << 1) & NOT_COL0;

        long anyNbr = nbrUp | nbrDown | nbrLeft | nbrRight;
        long iso0 = empty & ~anyNbr;
        long twoOrMore = (nbrUp & nbrDown) | (nbrUp & nbrLeft) | (nbrUp & nbrRight)
                | (nbrDown & nbrLeft) | (nbrDown & nbrRight) | (nbrLeft & nbrRight);
        long threeOrMore = (nbrUp & nbrDown & nbrLeft) | (nbrUp & nbrDown & nbrRight)
                | (nbrUp & nbrLeft & nbrRight) | (nbrDown & nbrLeft & nbrRight);
        long deadEnds = empty & anyNbr & ~twoOrMore;

        long onlyR = empty & nbrRight & ~(nbrUp | nbrDown | nbrLeft);
        long onlyL = empty & nbrLeft & ~(nbrUp | nbrDown | nbrRight);
        int iso2H = Long.bitCount(onlyR & (onlyL >>> 1) & COL_BITS_0_6);
        long onlyD = empty & nbrDown & ~(nbrUp | nbrLeft | nbrRight);
        long onlyU = empty & nbrUp & ~(nbrDown | nbrLeft | nbrRight);
        int iso2V = Long.bitCount(onlyD & (onlyU >>> 8));
        int iso2Cnt = iso2H + iso2V;

        long nonDead = empty & ~deadEnds;
        long hasNonDeadNbr = (nonDead >>> 8) | (nonDead << 8)
                | ((nonDead >>> 1) & NOT_COL7) | ((nonDead << 1) & NOT_COL0);
        long deg2 = empty & twoOrMore & ~threeOrMore;
        int iso3Cnt = Long.bitCount(deg2 & ~hasNonDeadNbr);

        double holeMult = (highScoreRegime || combo >= 5) ? w.holeHighMult : 1.0;
        score -= (w.penIso1 * holeMult) * Long.bitCount(iso0);
        score -= (w.penIso2 * holeMult) * iso2Cnt;
        score -= (w.penIso3 * holeMult) * iso3Cnt;
        score -= w.penDeadEnd * Long.bitCount(deadEnds);

        score += w.bonusCenter4x4 * Long.bitCount(empty & CENTER_4X4);

        // Row & column gap analysis: staggered ready lines (capped at 3) + LimitHighCombo (minGap>=5)
        int minRowGap = 9, minColGap = 9;
        int readyLines = 0;
        double readyBonus = 0.0;
        boolean boardSafe = (fit3x3 >= 1 && fit1x5 >= 1 && fit5x1 >= 1);

        for (int r = 0; r < 8; r++) {
            int rb = (int) ((b >>> (r * 8)) & 0xFFL);
            int mg = BYTE_MIN_GAP[rb];
            if (mg > 0 && mg < minRowGap) minRowGap = mg;
            if (boardSafe && BYTE_SINGLE_GAP[rb]) {
                int filled = BYTE_POP[rb];
                if (filled == 7) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? w.ready7High : (w.ready7High * 0.42);
                } else if (filled == 6) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? w.ready6High : (w.ready6High * 0.39);
                } else if (filled == 5 && combo >= 3) {
                    readyBonus += w.ready5High;
                }
            }
        }
        for (int c = 0; c < 8; c++) {
            long colX = (b >>> c) & 0x0101010101010101L;
            int cb = (int) ((colX * 0x0102040810204080L) >>> 56) & 0xFF;
            int mg = BYTE_MIN_GAP[cb];
            if (mg > 0 && mg < minColGap) minColGap = mg;
            if (boardSafe && BYTE_SINGLE_GAP[cb]) {
                int filled = BYTE_POP[cb];
                if (filled == 7) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? w.ready7High : (w.ready7High * 0.42);
                } else if (filled == 6) {
                    readyLines++;
                    readyBonus += (combo >= 2) ? w.ready6High : (w.ready6High * 0.39);
                } else if (filled == 5 && combo >= 3) {
                    readyBonus += w.ready5High;
                }
            }
        }
        if (readyLines > 3) {
            readyBonus *= 3.0 / readyLines;
        }
        score += readyBonus;

        if (combo >= 3 && minRowGap >= 5 && minColGap >= 5) {
            score -= w.penMinGap5;
        }
        return score;
    }

    private static double moveImmediateReward(int lines, long boardAfter, int newCombo, int startCombo, V9WeightSet w) {
        if (lines == 0) return 0.0;
        double comboScale = 1.0 + w.comboScaleSlope * Math.min(newCombo, 40);
        double pts = (w.lineBase * lines + w.lineMulti * (lines * (lines - 1) / 2.0)) * comboScale;
        if (boardAfter == 0L && startCombo <= 2) {
            pts += 500.0;
        }
        return pts;
    }

    private static double roundTerminalComboReward(int startCombo, int finalCombo, int finalMsc, int clearSteps, V9WeightSet w) {
        double bonus = 0.0;
        if (startCombo > 0 && finalCombo == 0) {
            bonus -= w.comboBreakBase + w.comboBreakSlope * Math.min(startCombo, 50);
        } else if (finalCombo > startCombo) {
            bonus += w.comboKeepBase + w.comboKeepSlope * Math.min(finalCombo, 40);
        }
        if (finalCombo > 0) {
            int bufferLeft = Math.max(0, 2 - finalMsc);
            bonus += bufferLeft * (w.bufferBase + w.bufferSlope * Math.min(finalCombo, 40));
        }
        if (clearSteps > 1) {
            bonus -= w.penMultiClearSplit * (clearSteps - 1);
        }
        return bonus;
    }

    /** Advance sliding-3 combo state: out[0]=nextStreak, out[1]=nextMsc, out[2]=broke(0/1). */
    public static void stepCombo(int streak, int msc, int linesCleared, int[] out) {
        if (linesCleared > 0) {
            out[0] = (streak > 0 && msc < 3) ? (streak + 1) : 1;
            out[1] = 0;
            out[2] = 0;
            return;
        }
        int nextMsc = msc + 1;
        if (streak > 0 && nextMsc >= 3) {
            out[0] = 0;
            out[1] = nextMsc;
            out[2] = 1;
        } else {
            out[0] = (nextMsc >= 3) ? 0 : streak;
            out[1] = nextMsc;
            out[2] = 0;
        }
    }

    public static long estimateStepPoints(int ncells, int lines, int newCombo, long boardAfter) {
        long pts = ncells;
        if (lines > 0) {
            long multiBase = (lines == 1) ? 10L : (10L * lines * (lines - 1));
            pts += multiBase * Math.max(1, newCombo);
            if (boardAfter == 0L) pts += 300L;
        }
        return pts;
    }

    private static final class Cand {
        final double score, rew;
        final int r0, c0, lines;
        final long board;
        final int combo, msc;

        Cand(double score, double rew, int r0, int c0, int lines, long board, int combo, int msc) {
            this.score = score;
            this.rew = rew;
            this.r0 = r0;
            this.c0 = c0;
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
        public int hashCode() {
            long h = board ^ (board >>> 32);
            return (int) (h * 31L + packedMeta);
        }

        @Override
        public boolean equals(Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof Ply2Key)) return false;
            Ply2Key o = (Ply2Key) obj;
            return this.board == o.board && this.packedMeta == o.packedMeta;
        }
    }

    private static final Comparator<Cand> CAND_DESC = (a, b) -> Double.compare(b.score, a.score);

    public static SolveResult solveRound(long board, List<Piece> pieces, int startCombo, int startMsc) {
        return solveRoundInternal(board, pieces, startCombo, startMsc, startCombo >= 5, false, 0, V9WeightSet.DEFAULT);
    }

    public static SolveResult solveRound(
            long board, List<Piece> pieces, int startCombo, int startMsc, boolean highScoreRegime) {
        return solveRoundInternal(board, pieces, startCombo, startMsc, highScoreRegime, false, 0, V9WeightSet.DEFAULT);
    }

    public static SolveResult solveRound(
            long board, List<Piece> pieces, int startCombo, int startMsc, boolean highScoreRegime, V9WeightSet w) {
        return solveRoundInternal(board, pieces, startCombo, startMsc, highScoreRegime, false, 0, w);
    }

    public static SolveResult solveRound(long board, List<Piece> pieces, int startCombo, int startMsc, WeightSet ignored) {
        return solveRoundInternal(board, pieces, startCombo, startMsc, startCombo >= 5, false, 0, V9WeightSet.DEFAULT);
    }

    private static SolveResult solveRoundInternal(
            long board, List<Piece> pieces, int startCombo, int startMsc,
            boolean highScoreRegime, boolean exhaustive, int beamTier, V9WeightSet w) {
        int n = pieces.size();
        if (n == 0) {
            return new SolveResult(new ArrayList<>(), startCombo, startMsc, 0.0);
        }

        List<List<Placement>> placementsByIdx = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            placementsByIdx.add(makeShapePlacements(pieces.get(i)));
        }

        int[][] perms = buildUniquePerms(pieces);

        int k1Top, k1Clr, k2Top, k2Clr;
        if (exhaustive || beamTier >= 2) {
            k1Top = 999; k1Clr = 0; k2Top = 999; k2Clr = 0;
        } else if (beamTier == 1) {
            k1Top = 36; k1Clr = 12; k2Top = 22; k2Clr = 8;
        } else {
            k1Top = 22; k1Clr = 8; k2Top = 14; k2Clr = 5;
        }
        boolean urgentStep1 = (!exhaustive) && beamTier < 2 && startCombo > 0 && startMsc >= 2;
        int effK1Clr = urgentStep1 ? Math.max(k1Clr, 12) : k1Clr;

        double bestScore = -1e18;
        List<PlanStep> bestPlan = null;
        int bestFinalCombo = 0;
        int bestFinalMsc = startMsc;

        Map<Ply2Key, Double> ttPly2 = new HashMap<>(256);
        long[] mv = new long[2];
        int[] cs = new int[3];

        for (int[] perm : perms) {
            if (n == 1) {
                int idx0 = perm[0];
                for (Placement p0 : placementsByIdx.get(idx0)) {
                    if ((board & p0.mask) != 0L) continue;
                    applyMove(board, p0.mask, mv);
                    long b1 = mv[0];
                    int l1 = (int) mv[1];
                    stepCombo(startCombo, startMsc, l1, cs);
                    double val = moveImmediateReward(l1, b1, cs[0], startCombo, w)
                            + roundTerminalComboReward(startCombo, cs[0], cs[1], l1 > 0 ? 1 : 0, w)
                            + evalBoard(b1, cs[0], highScoreRegime, w);
                    if (val > bestScore) {
                        bestScore = val;
                        bestPlan = Arrays.asList(new PlanStep(idx0, p0.r0, p0.c0, l1, b1));
                        bestFinalCombo = cs[0];
                        bestFinalMsc = cs[1];
                    }
                }
            } else if (n == 2) {
                int idx0 = perm[0], idx1 = perm[1];
                List<Cand> cands1 = new ArrayList<>();
                for (Placement p0 : placementsByIdx.get(idx0)) {
                    if ((board & p0.mask) != 0L) continue;
                    applyMove(board, p0.mask, mv);
                    long b1 = mv[0];
                    int l1 = (int) mv[1];
                    stepCombo(startCombo, startMsc, l1, cs);
                    double rew1 = moveImmediateReward(l1, b1, cs[0], startCombo, w);
                    double sc1 = rew1 + evalBoard(b1, cs[0], highScoreRegime, w);
                    cands1.add(new Cand(sc1, rew1, p0.r0, p0.c0, l1, b1, cs[0], cs[1]));
                }
                if (cands1.isEmpty()) continue;
                List<Cand> kept1 = selectBeam(cands1, k1Top, effK1Clr);
                for (Cand c1 : kept1) {
                    int cs1 = (c1.lines > 0) ? 1 : 0;
                    for (Placement p1 : placementsByIdx.get(idx1)) {
                        if ((c1.board & p1.mask) != 0L) continue;
                        applyMove(c1.board, p1.mask, mv);
                        long b2 = mv[0];
                        int l2 = (int) mv[1];
                        stepCombo(c1.combo, c1.msc, l2, cs);
                        double val = c1.rew
                                + moveImmediateReward(l2, b2, cs[0], startCombo, w)
                                + roundTerminalComboReward(startCombo, cs[0], cs[1], cs1 + (l2 > 0 ? 1 : 0), w)
                                + evalBoard(b2, cs[0], highScoreRegime, w);
                        if (val > bestScore) {
                            bestScore = val;
                            bestPlan = Arrays.asList(
                                    new PlanStep(idx0, c1.r0, c1.c0, c1.lines, c1.board),
                                    new PlanStep(idx1, p1.r0, p1.c0, l2, b2));
                            bestFinalCombo = cs[0];
                            bestFinalMsc = cs[1];
                        }
                    }
                }
            } else {
                // n == 3
                int idx0 = perm[0], idx1 = perm[1], idx2 = perm[2];
                List<Cand> cands1 = new ArrayList<>();
                for (Placement p0 : placementsByIdx.get(idx0)) {
                    if ((board & p0.mask) != 0L) continue;
                    applyMove(board, p0.mask, mv);
                    long b1 = mv[0];
                    int l1 = (int) mv[1];
                    stepCombo(startCombo, startMsc, l1, cs);
                    double rew1 = moveImmediateReward(l1, b1, cs[0], startCombo, w);
                    double sc1 = rew1 + evalBoard(b1, cs[0], highScoreRegime, w);
                    cands1.add(new Cand(sc1, rew1, p0.r0, p0.c0, l1, b1, cs[0], cs[1]));
                }
                if (cands1.isEmpty()) continue;
                List<Cand> kept1 = selectBeam(cands1, k1Top, effK1Clr);

                for (Cand c1 : kept1) {
                    int cs1 = (c1.lines > 0) ? 1 : 0;
                    List<Cand> cands2 = new ArrayList<>();
                    for (Placement p1 : placementsByIdx.get(idx1)) {
                        if ((c1.board & p1.mask) != 0L) continue;
                        applyMove(c1.board, p1.mask, mv);
                        long b2 = mv[0];
                        int l2 = (int) mv[1];
                        stepCombo(c1.combo, c1.msc, l2, cs);
                        double rew12 = c1.rew + moveImmediateReward(l2, b2, cs[0], startCombo, w);
                        double sc2 = rew12 + evalBoard(b2, cs[0], highScoreRegime, w);
                        cands2.add(new Cand(sc2, rew12, p1.r0, p1.c0, l2, b2, cs[0], cs[1]));
                    }
                    if (cands2.isEmpty()) continue;
                    int effK2Clr = ((!exhaustive) && beamTier < 2 && c1.combo > 0 && c1.msc >= 2)
                            ? Math.max(k2Clr, 10)
                            : k2Clr;
                    List<Cand> kept2 = selectBeam(cands2, k2Top, effK2Clr);

                    for (Cand c2 : kept2) {
                        int cs12 = cs1 + (c2.lines > 0 ? 1 : 0);
                        Ply2Key ttKey = new Ply2Key(idx2, c2.board, c2.combo, c2.msc, cs12);
                        Double prevBest = ttPly2.get(ttKey);
                        if (prevBest != null && c2.rew <= prevBest) continue;
                        ttPly2.put(ttKey, c2.rew);

                        for (Placement p2 : placementsByIdx.get(idx2)) {
                            if ((c2.board & p2.mask) != 0L) continue;
                            applyMove(c2.board, p2.mask, mv);
                            long b3 = mv[0];
                            int l3 = (int) mv[1];
                            stepCombo(c2.combo, c2.msc, l3, cs);
                            double val = c2.rew
                                    + moveImmediateReward(l3, b3, cs[0], startCombo, w)
                                    + roundTerminalComboReward(startCombo, cs[0], cs[1], cs12 + (l3 > 0 ? 1 : 0), w)
                                    + evalBoard(b3, cs[0], highScoreRegime, w);
                            if (val > bestScore) {
                                bestScore = val;
                                bestPlan = Arrays.asList(
                                        new PlanStep(idx0, c1.r0, c1.c0, c1.lines, c1.board),
                                        new PlanStep(idx1, c2.r0, c2.c0, c2.lines, c2.board),
                                        new PlanStep(idx2, p2.r0, p2.c0, l3, b3));
                                bestFinalCombo = cs[0];
                                bestFinalMsc = cs[1];
                            }
                        }
                    }
                }
            }
        }

        // Tiered InstinctHard & high-combo rescue
        if (!exhaustive && n >= 2) {
            if (bestPlan == null && beamTier < 2) {
                return solveRoundInternal(board, pieces, startCombo, startMsc, highScoreRegime, true, 2, w);
            }
            if (beamTier == 0 && bestPlan != null) {
                boolean brokeCombo = startCombo >= 2 && bestFinalCombo == 0;
                boolean lostShields = !hasCoreShields(bestPlan.get(bestPlan.size() - 1).boardAfter);
                if (brokeCombo && startCombo >= 15) {
                    SolveResult ex = solveRoundInternal(board, pieces, startCombo, startMsc, highScoreRegime, true, 2, w);
                    if (ex.plan.size() >= bestPlan.size()) return ex;
                } else if (brokeCombo || lostShields) {
                    SolveResult rescue = solveRoundInternal(board, pieces, startCombo, startMsc, highScoreRegime, false, 1, w);
                    if (rescue.plan.size() >= bestPlan.size()) return rescue;
                }
            }
        }

        if (bestPlan != null) {
            return new SolveResult(bestPlan, bestFinalCombo, bestFinalMsc, bestScore);
        }

        // Highest-scoring partial fallback (2 of 3, then 1 of n)
        if (n == 3) {
            List<PlanStep> bestP2 = null;
            double bestS2 = -1e18;
            int bestC2 = 0, bestM2 = startMsc;
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    if (i == j) continue;
                    for (Placement p0 : placementsByIdx.get(i)) {
                        if ((board & p0.mask) != 0L) continue;
                        applyMove(board, p0.mask, mv);
                        long b1 = mv[0];
                        int l1 = (int) mv[1];
                        stepCombo(startCombo, startMsc, l1, cs);
                        int c1 = cs[0], m1 = cs[1];
                        double r1 = moveImmediateReward(l1, b1, c1, startCombo, w) + pieces.get(i).ncells;
                        for (Placement p1 : placementsByIdx.get(j)) {
                            if ((b1 & p1.mask) != 0L) continue;
                            applyMove(b1, p1.mask, mv);
                            long b2 = mv[0];
                            int l2 = (int) mv[1];
                            stepCombo(c1, m1, l2, cs);
                            double s2 = r1 + moveImmediateReward(l2, b2, cs[0], startCombo, w) + pieces.get(j).ncells;
                            if (s2 > bestS2) {
                                bestS2 = s2;
                                bestP2 = Arrays.asList(
                                        new PlanStep(i, p0.r0, p0.c0, l1, b1),
                                        new PlanStep(j, p1.r0, p1.c0, l2, b2));
                                bestC2 = cs[0];
                                bestM2 = cs[1];
                            }
                        }
                    }
                }
            }
            if (bestP2 != null) return new SolveResult(bestP2, bestC2, bestM2, bestS2);
        }

        List<PlanStep> bestP1 = null;
        double bestS1 = -1e18;
        int bestC1 = 0, bestM1 = startMsc;
        for (int i = 0; i < n; i++) {
            for (Placement p0 : placementsByIdx.get(i)) {
                if ((board & p0.mask) != 0L) continue;
                applyMove(board, p0.mask, mv);
                long b1 = mv[0];
                int l1 = (int) mv[1];
                stepCombo(startCombo, startMsc, l1, cs);
                double s1 = moveImmediateReward(l1, b1, cs[0], startCombo, w) + pieces.get(i).ncells;
                if (s1 > bestS1) {
                    bestS1 = s1;
                    bestP1 = Arrays.asList(new PlanStep(i, p0.r0, p0.c0, l1, b1));
                    bestC1 = cs[0];
                    bestM1 = cs[1];
                }
            }
        }
        if (bestP1 != null) return new SolveResult(bestP1, bestC1, bestM1, bestS1);
        return new SolveResult(new ArrayList<>(), 0, startMsc, -1e18);
    }

    private static List<Cand> selectBeam(List<Cand> cands, int kTop, int kClr) {
        cands.sort(CAND_DESC);
        int take = Math.min(kTop, cands.size());
        List<Cand> kept = new ArrayList<>(take + Math.max(0, kClr));
        for (int i = 0; i < take; i++) kept.add(cands.get(i));
        if (kClr > 0 && take < cands.size()) {
            int added = 0;
            for (int i = take; i < cands.size() && added < kClr; i++) {
                if (cands.get(i).lines > 0) {
                    kept.add(cands.get(i));
                    added++;
                }
            }
        }
        return kept;
    }

    private static int[][] buildUniquePerms(List<Piece> pieces) {
        int n = pieces.size();
        if (n == 1) return new int[][] {{0}};
        int[][] all = (n == 2)
                ? new int[][] {{0, 1}, {1, 0}}
                : new int[][] {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}};
        List<int[]> unique = new ArrayList<>(all.length);
        Set<String> seen = new HashSet<>();
        for (int[] p : all) {
            StringBuilder key = new StringBuilder();
            for (int idx : p) key.append(pieces.get(idx).shapeKey).append('|');
            if (seen.add(key.toString())) unique.add(p);
        }
        return unique.toArray(new int[0][]);
    }
}
