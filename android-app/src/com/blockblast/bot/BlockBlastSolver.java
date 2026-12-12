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
 * Pure-Java Grandmaster v4 Block Blast 64-bit bitboard solver (zero Android dependencies).
 * Exact parity with Python v4 engine:
 * - O(1) SWAR applyMove (bitwise row/col clear)
 * - CMA-ES optimized SolverWeights + libtask.so defenses (iso2/iso3 cavities, minGap>=5, shield overlap)
 * - Exact 3-move sliding combo window with urgent clearing beam expansion (msc >= 2)
 * - Duplicate-permutation skipping, lossless ply-2 transposition table, tiered InstinctHard rescue
 * - Highest-scoring partial fallback before Game Over
 */
public final class BlockBlastSolver {

    public static final long NOT_COL0 = 0xFEFEFEFEFEFEFEFEL;
    public static final long NOT_COL7 = 0x7F7F7F7F7F7F7F7FL;
    public static final long COL_BITS_0_6 = 0x7F7F7F7F7F7F7F7FL;
    public static final long CENTER_4X4;

    private static final int[] BYTE_POP = new int[256];
    private static final boolean[] BYTE_ADJ2 = new boolean[256];
    private static final int[] BYTE_MIN_GAP = new int[256];
    private static final boolean[] BYTE_SINGLE_GAP = new boolean[256];
    private static final double INV_LN2 = 1.0 / Math.log(2.0);

    static {
        long c4 = 0L;
        for (int r = 2; r < 6; r++) {
            for (int c = 2; c < 6; c++) {
                c4 |= 1L << (r * 8 + c);
            }
        }
        CENTER_4X4 = c4;

        for (int x = 0; x < 256; x++) {
            int pop = Integer.bitCount(x);
            BYTE_POP[x] = pop;
            int emp = (~x) & 0xFF;
            BYTE_ADJ2[x] = (pop == 6) && ((emp & (emp >>> 1)) != 0);

            int minR = 9;
            int run = 0;
            int runCount = 0;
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

    private static double log2(double x) {
        return Math.log(x) * INV_LN2;
    }

    /** Grandmaster v4/v5 O(1) bitboard evaluation using default SolverWeights. */
    public static double evalBoard(long b, int streak, int msc) {
        return evalBoard(b, streak, msc, WeightSet.DEFAULT);
    }

    /** Thread-safe O(1) bitboard evaluation with an explicit WeightSet. */
    public static double evalBoard(long b, int streak, int msc, WeightSet w) {
        if (b == 0L) {
            if (streak < 3) {
                return w.emptyBoardLowCombo;
            }
            return -Math.min(
                    w.emptyBoardHighComboCap,
                    w.emptyBoardHighComboBase + w.emptyBoardHighComboLog * log2(streak));
        }

        int cnt = Long.bitCount(b);
        double score;
        if (streak < 3) {
            score = -w.occLinear * cnt - w.occQuad * (cnt * cnt);
        } else if (cnt < 10) {
            double diffLow = 10.0 - w.idealOccCenter;
            double baseLow = -w.occComboQuad * (diffLow * diffLow);
            double scarcityMult = (streak >= 15) ? 1.35 : 1.0;
            score = baseLow - (10 - cnt) * w.ammoScarcityPen * scarcityMult;
        } else if (cnt <= 34) {
            double diff = cnt - w.idealOccCenter;
            score = -w.occComboQuad * (diff * diff);
        } else {
            double diffHigh = 34.0 - w.idealOccCenter;
            double baseHigh = -w.occComboQuad * (diffHigh * diffHigh);
            int over = cnt - 34;
            score = baseHigh - w.occOverLinear * over - w.occOverQuad * (over * over);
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

        if (fit3x3 == 1 && (fit1x5 == 1 || fit5x1 == 1) && w.penShieldOverlap > 0.0) {
            long fp3 = expand3x3Footprint(e3x3);
            if (fit1x5 == 1 && (fp3 & expand1x5Footprint(e5h)) != 0L) {
                score -= w.penShieldOverlap;
            }
            if (fit5x1 == 1 && (fp3 & expand5x1Footprint(e5v)) != 0L) {
                score -= w.penShieldOverlap;
            }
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
        if (lFits < 4) {
            score -= (4 - lFits) * w.penMissingL;
        }

        int hTrans = Long.bitCount((b ^ (b >>> 1)) & NOT_COL7);
        int vTrans = Long.bitCount((b ^ (b >>> 8)) & 0x00FFFFFFFFFFFFFFL);
        score -= w.penTransition * (hTrans + vTrans);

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
        long deadEnds = empty & anyNbr & ~twoOrMore;

        double holeMult = (streak >= 5) ? w.holeHighComboMult : 1.0;
        score -= (w.penIsoEmpty * holeMult) * Long.bitCount(iso0);
        score -= w.penDeadEnd * Long.bitCount(deadEnds);

        if (w.penIso2 > 0.0) {
            long onlyR = empty & nbrRight & ~(nbrUp | nbrDown | nbrLeft);
            long onlyL = empty & nbrLeft & ~(nbrUp | nbrDown | nbrRight);
            int iso2H = Long.bitCount(onlyR & (onlyL >>> 1) & COL_BITS_0_6);
            long onlyD = empty & nbrDown & ~(nbrUp | nbrLeft | nbrRight);
            long onlyU = empty & nbrUp & ~(nbrDown | nbrLeft | nbrRight);
            int iso2V = Long.bitCount(onlyD & (onlyU >>> 8));
            score -= (w.penIso2 * holeMult) * (iso2H + iso2V);
        }

        if (w.penIso3 > 0.0) {
            long threeOrMore = (nbrUp & nbrDown & nbrLeft)
                    | (nbrUp & nbrDown & nbrRight)
                    | (nbrUp & nbrLeft & nbrRight)
                    | (nbrDown & nbrLeft & nbrRight);
            long nonDead = empty & ~deadEnds;
            long hasNonDeadNbr = (nonDead >>> 8)
                    | (nonDead << 8)
                    | ((nonDead >>> 1) & NOT_COL7)
                    | ((nonDead << 1) & NOT_COL0);
            long deg2 = empty & twoOrMore & ~threeOrMore;
            int iso3Cnt = Long.bitCount(deg2 & ~hasNonDeadNbr);
            score -= (w.penIso3 * holeMult) * iso3Cnt;
        }

        score += w.bonusCenter4x4 * Long.bitCount(empty & CENTER_4X4);

        boolean boardSafe = fit3x3 >= 1 && fit1x5 >= 1 && fit5x1 >= 1;
        boolean checkGap = streak >= 3 && w.penMinGap5 > 0.0;
        if (boardSafe || checkGap) {
            int n7 = 0, n6Adj = 0, n6Sep = 0, n5Adj = 0;
            int minRowGap = 9, minColGap = 9;
            for (int r = 0; r < 8; r++) {
                int rowBits = (int) ((b >>> (r * 8)) & 0xFFL);
                if (checkGap) {
                    int mg = BYTE_MIN_GAP[rowBits];
                    if (mg > 0 && mg < minRowGap) minRowGap = mg;
                }
                if (boardSafe) {
                    int rc = BYTE_POP[rowBits];
                    if (rc == 7) n7++;
                    else if (rc == 6) {
                        if (BYTE_ADJ2[rowBits]) n6Adj++;
                        else n6Sep++;
                    } else if (rc == 5 && streak >= 3 && BYTE_SINGLE_GAP[rowBits]) {
                        n5Adj++;
                    }
                }
            }
            for (int c = 0; c < 8; c++) {
                long colX = (b >>> c) & 0x0101010101010101L;
                int colBits = (int) ((colX * 0x0102040810204080L) >>> 56) & 0xFF;
                if (checkGap) {
                    int mg = BYTE_MIN_GAP[colBits];
                    if (mg > 0 && mg < minColGap) minColGap = mg;
                }
                if (boardSafe) {
                    int cc = BYTE_POP[colBits];
                    if (cc == 7) n7++;
                    else if (cc == 6) {
                        if (BYTE_ADJ2[colBits]) n6Adj++;
                        else n6Sep++;
                    } else if (cc == 5 && streak >= 3 && BYTE_SINGLE_GAP[colBits]) {
                        n5Adj++;
                    }
                }
            }

            if (checkGap && minRowGap >= 5 && minColGap >= 5) {
                score -= w.penMinGap5;
            }
            if (boardSafe && (n7 > 0 || n6Adj > 0 || n6Sep > 0 || n5Adj > 0)) {
                int rem = 6;
                int take7 = Math.min(n7, rem);
                double ammo = take7 * w.ammo7Bonus;
                rem -= take7;
                if (rem > 0) {
                    int take6a = Math.min(n6Adj, rem);
                    ammo += take6a * w.ammo6AdjBonus;
                    rem -= take6a;
                    if (rem > 0) {
                        int take6s = Math.min(n6Sep, rem);
                        ammo += take6s * w.ammo6SplitBonus;
                        rem -= take6s;
                        if (rem > 0 && n5Adj > 0) {
                            int take5a = Math.min(n5Adj, rem);
                            ammo += take5a * w.ammo5AdjBonus;
                        }
                    }
                }
                double mult = (streak == 0) ? 1.0
                        : (msc == 0) ? w.ammoUrgencyMult0
                        : (msc == 1) ? w.ammoUrgencyMult1
                        : w.ammoUrgencyMult2;
                score += ammo * mult;
            }
        }
        return score;
    }

    private static double moveImmediateReward(int lines, long boardAfter, int streakBefore, WeightSet w) {
        if (lines == 0) return 0.0;
        double multiScale = 1.0 + 0.04 * Math.min(streakBefore, 40);
        double pts = w.lineBase * lines + w.lineMulti * (lines * (lines - 1) / 2.0) * multiScale;
        if (lines >= 3) {
            double comboBoost = 1.0 + 0.015 * Math.min(streakBefore, 200);
            pts += 0.35 * w.lineMulti * (lines - 2) * comboBoost;
        }
        if (boardAfter == 0L && streakBefore < 3) {
            pts += w.allClearLowComboBonus;
        }
        return pts;
    }

    private static double comboBreakPenalty(int lostStreak, WeightSet w) {
        if (lostStreak <= 0) return 0.0;
        double basePen = Math.min(
                w.comboBreakCap,
                w.comboBreakBase + w.comboBreakLog * log2(1.0 + lostStreak));
        if (lostStreak >= 30) {
            double extra = Math.min(650.0, 2.8 * (lostStreak - 29));
            double safeMax = Math.max(w.comboBreakCap, w.penNo3x3 - 250.0);
            return Math.min(safeMax, basePen + extra);
        }
        return basePen;
    }

    private static double comboKeepReward(int newStreak, WeightSet w) {
        if (newStreak <= 0) return 0.0;
        return Math.min(
                w.comboKeepCap,
                w.comboKeepBase + w.comboKeepLog * log2(1.0 + newStreak));
    }

    private static double comboBufferBonus(int streak, int msc, WeightSet w) {
        if (streak == 0) return 0.0;
        double scale = Math.min(2.0, 0.75 + 0.25 * log2(1.0 + streak));
        if (msc == 0) return w.comboBuffer0 * scale;
        if (msc == 1) return w.comboBuffer1 * scale;
        return w.comboBuffer2 * scale;
    }

    /** Advance sliding-3 combo state: out[0]=nextStreak, out[1]=nextMsc, out[2]=broke(0/1). */
    public static void stepCombo(int streak, int msc, int linesCleared, int[] out) {
        if (linesCleared > 0) {
            out[0] = streak + 1;
            out[1] = 0;
            out[2] = 0;
            return;
        }
        if (streak > 0) {
            int nextMsc = msc + 1;
            if (nextMsc >= 3) {
                out[0] = 0;
                out[1] = 0;
                out[2] = 1;
            } else {
                out[0] = streak;
                out[1] = nextMsc;
                out[2] = 0;
            }
            return;
        }
        out[0] = 0;
        out[1] = 0;
        out[2] = 0;
    }

    /**
     * Real modern Block Blast (v11160) scoring formula:
     * - 1-line clear gives low linear points (~10 + combo, e.g. ~69 at combo 56)
     * - 2x..6x multi-line Big Blasts scale super-linearly with combo
     */
    public static long estimateStepPoints(int ncells, int lines, int newCombo, long boardAfter) {
        long pts = ncells;
        if (lines > 0) {
            long c = Math.max(1, newCombo);
            if (lines == 1) {
                pts += 10L + c;
            } else if (lines == 2) {
                pts += 35L * c;
            } else if (lines == 3) {
                pts += 110L * c;
            } else if (lines == 4) {
                pts += 250L * c;
            } else if (lines == 5) {
                pts += 450L * c;
            } else {
                pts += 750L * c;
            }
            if (boardAfter == 0L) {
                pts += 300L * Math.max(1L, c / 4L);
            }
        }
        return pts;
    }

    private static final class Cand {
        final double score;
        final int r0, c0, lines;
        final long board;
        final int streak, msc;
        final double rew;

        Cand(double score, int r0, int c0, int lines, long board, int streak, int msc, double rew) {
            this.score = score;
            this.r0 = r0;
            this.c0 = c0;
            this.lines = lines;
            this.board = board;
            this.streak = streak;
            this.msc = msc;
            this.rew = rew;
        }
    }

    private static final class Ply2Key {
        final long board;
        final int packedMeta;

        Ply2Key(int idx2, long board, int streak, int msc, int clearSteps) {
            this.board = board;
            this.packedMeta = (idx2 << 24) | ((streak & 0xFFFF) << 8) | ((msc & 0xF) << 4) | (clearSteps & 0xF);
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
        return solveRoundInternal(board, pieces, startCombo, startMsc, false, 0, WeightSet.DEFAULT);
    }

    public static SolveResult solveRound(long board, List<Piece> pieces, int startCombo, int startMsc, WeightSet w) {
        return solveRoundInternal(board, pieces, startCombo, startMsc, false, 0, w);
    }

    public static SolveResult solveRoundExhaustive(long board, List<Piece> pieces, int startCombo, int startMsc) {
        return solveRoundInternal(board, pieces, startCombo, startMsc, true, 2, WeightSet.DEFAULT);
    }

    private static SolveResult solveRoundInternal(
            long board, List<Piece> pieces, int s0Streak, int s0Msc, boolean exhaustive, int beamTier, WeightSet w) {
        int n = pieces.size();
        if (n == 0) {
            return new SolveResult(new ArrayList<>(), s0Streak, s0Msc, 0.0);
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
            k1Top = 40; k1Clr = 14; k2Top = 24; k2Clr = 10;
        } else {
            k1Top = 28; k1Clr = 8; k2Top = 16; k2Clr = 5;
        }
        boolean urgentStep1 = (!exhaustive) && beamTier < 2 && s0Streak > 0 && s0Msc >= 2;
        int effK1Clr = urgentStep1 ? Math.max(k1Clr, 14) : k1Clr;

        double bestScore = -1e18;
        List<PlanStep> bestPlan = null;
        int bestEndStreak = s0Streak;
        int bestEndMsc = s0Msc;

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
                    stepCombo(s0Streak, s0Msc, l1, cs);
                    double rew1 = moveImmediateReward(l1, b1, s0Streak, w);
                    if (l1 > 0) rew1 += comboKeepReward(cs[0], w);
                    else if (cs[2] != 0) rew1 -= comboBreakPenalty(s0Streak, w);
                    double val = rew1 + comboBufferBonus(cs[0], cs[1], w) + evalBoard(b1, cs[0], cs[1], w);
                    if (val > bestScore) {
                        bestScore = val;
                        bestPlan = Arrays.asList(new PlanStep(idx0, p0.r0, p0.c0, l1, b1));
                        bestEndStreak = cs[0];
                        bestEndMsc = cs[1];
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
                    stepCombo(s0Streak, s0Msc, l1, cs);
                    double rew1 = moveImmediateReward(l1, b1, s0Streak, w);
                    if (l1 > 0) rew1 += comboKeepReward(cs[0], w);
                    else if (cs[2] != 0) rew1 -= comboBreakPenalty(s0Streak, w);
                    double sc1 = rew1 + evalBoard(b1, cs[0], cs[1], w);
                    cands1.add(new Cand(sc1, p0.r0, p0.c0, l1, b1, cs[0], cs[1], rew1));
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
                        stepCombo(c1.streak, c1.msc, l2, cs);
                        double rew2 = moveImmediateReward(l2, b2, c1.streak, w);
                        if (l2 > 0) rew2 += comboKeepReward(cs[0], w);
                        else if (cs[2] != 0) rew2 -= comboBreakPenalty(c1.streak, w);
                        int clearSteps = cs1 + (l2 > 0 ? 1 : 0);
                        double splitPen = (clearSteps > 1) ? w.penMultiClearSplit * (clearSteps - 1) : 0.0;
                        double val = c1.rew + rew2 + comboBufferBonus(cs[0], cs[1], w) - splitPen
                                + evalBoard(b2, cs[0], cs[1], w);
                        if (val > bestScore) {
                            bestScore = val;
                            bestPlan = Arrays.asList(
                                    new PlanStep(idx0, c1.r0, c1.c0, c1.lines, c1.board),
                                    new PlanStep(idx1, p1.r0, p1.c0, l2, b2));
                            bestEndStreak = cs[0];
                            bestEndMsc = cs[1];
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
                    stepCombo(s0Streak, s0Msc, l1, cs);
                    double rew1 = moveImmediateReward(l1, b1, s0Streak, w);
                    if (l1 > 0) rew1 += comboKeepReward(cs[0], w);
                    else if (cs[2] != 0) rew1 -= comboBreakPenalty(s0Streak, w);
                    double sc1 = rew1 + evalBoard(b1, cs[0], cs[1], w);
                    cands1.add(new Cand(sc1, p0.r0, p0.c0, l1, b1, cs[0], cs[1], rew1));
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
                        stepCombo(c1.streak, c1.msc, l2, cs);
                        double rew2 = moveImmediateReward(l2, b2, c1.streak, w);
                        if (l2 > 0) rew2 += comboKeepReward(cs[0], w);
                        else if (cs[2] != 0) rew2 -= comboBreakPenalty(c1.streak, w);
                        double rew12 = c1.rew + rew2;
                        double sc2 = rew12 + evalBoard(b2, cs[0], cs[1], w);
                        cands2.add(new Cand(sc2, p1.r0, p1.c0, l2, b2, cs[0], cs[1], rew12));
                    }
                    if (cands2.isEmpty()) continue;
                    int effK2Clr = ((!exhaustive) && beamTier < 2 && c1.streak > 0 && c1.msc >= 2)
                            ? Math.max(k2Clr, 12)
                            : k2Clr;
                    List<Cand> kept2 = selectBeam(cands2, k2Top, effK2Clr);

                    for (Cand c2 : kept2) {
                        int cs12 = cs1 + (c2.lines > 0 ? 1 : 0);
                        Ply2Key ttKey = new Ply2Key(idx2, c2.board, c2.streak, c2.msc, cs12);
                        Double prevBest = ttPly2.get(ttKey);
                        if (prevBest != null && c2.rew <= prevBest) continue;
                        ttPly2.put(ttKey, c2.rew);

                        for (Placement p2 : placementsByIdx.get(idx2)) {
                            if ((c2.board & p2.mask) != 0L) continue;
                            applyMove(c2.board, p2.mask, mv);
                            long b3 = mv[0];
                            int l3 = (int) mv[1];
                            stepCombo(c2.streak, c2.msc, l3, cs);
                            double rew3 = moveImmediateReward(l3, b3, c2.streak, w);
                            if (l3 > 0) rew3 += comboKeepReward(cs[0], w);
                            else if (cs[2] != 0) rew3 -= comboBreakPenalty(c2.streak, w);
                            int clearSteps = cs12 + (l3 > 0 ? 1 : 0);
                            double splitPen = (clearSteps > 1) ? w.penMultiClearSplit * (clearSteps - 1) : 0.0;
                            double val = c2.rew + rew3 + comboBufferBonus(cs[0], cs[1], w) - splitPen
                                    + evalBoard(b3, cs[0], cs[1], w);
                            if (val > bestScore) {
                                bestScore = val;
                                bestPlan = Arrays.asList(
                                        new PlanStep(idx0, c1.r0, c1.c0, c1.lines, c1.board),
                                        new PlanStep(idx1, c2.r0, c2.c0, c2.lines, c2.board),
                                        new PlanStep(idx2, p2.r0, p2.c0, l3, b3));
                                bestEndStreak = cs[0];
                                bestEndMsc = cs[1];
                            }
                        }
                    }
                }
            }
        }

        // Tiered auto-retry: full exhaustive if no plan OR high combo (>=15) broke; wide tier-1 otherwise
        if (!exhaustive && n >= 2) {
            if (bestPlan == null && beamTier < 2) {
                return solveRoundInternal(board, pieces, s0Streak, s0Msc, true, 2, w);
            }
            if (beamTier == 0 && bestPlan != null) {
                boolean brokeHighCombo = s0Streak >= 15 && bestEndStreak == 0;
                boolean brokeCombo = s0Streak >= 3 && bestEndStreak == 0;
                boolean lostShields = !hasCoreShields(bestPlan.get(bestPlan.size() - 1).boardAfter);
                if (brokeHighCombo) {
                    SolveResult exRescue = solveRoundInternal(board, pieces, s0Streak, s0Msc, true, 2, w);
                    if (exRescue.plan.size() >= bestPlan.size()) {
                        return exRescue;
                    }
                } else if (brokeCombo || lostShields) {
                    SolveResult rescue = solveRoundInternal(board, pieces, s0Streak, s0Msc, false, 1, w);
                    if (rescue.plan.size() >= bestPlan.size()) {
                        return rescue;
                    }
                }
            }
        }

        if (bestPlan != null) {
            return new SolveResult(bestPlan, bestEndStreak, bestEndMsc, bestScore);
        }

        // Highest-scoring partial fallback (2 of 3, then 1 of n)
        if (n == 3) {
            List<PlanStep> bestP2 = null;
            double bestS2 = -1e18;
            int bestC2 = 0, bestM2 = s0Msc;
            for (int i = 0; i < 3; i++) {
                for (int j = 0; j < 3; j++) {
                    if (i == j) continue;
                    for (Placement p0 : placementsByIdx.get(i)) {
                        if ((board & p0.mask) != 0L) continue;
                        applyMove(board, p0.mask, mv);
                        long b1 = mv[0];
                        int l1 = (int) mv[1];
                        stepCombo(s0Streak, s0Msc, l1, cs);
                        int c1 = cs[0], m1 = cs[1];
                        double r1 = moveImmediateReward(l1, b1, s0Streak, w) + pieces.get(i).ncells;
                        for (Placement p1 : placementsByIdx.get(j)) {
                            if ((b1 & p1.mask) != 0L) continue;
                            applyMove(b1, p1.mask, mv);
                            long b2 = mv[0];
                            int l2 = (int) mv[1];
                            stepCombo(c1, m1, l2, cs);
                            double s2 = r1 + moveImmediateReward(l2, b2, c1, w) + pieces.get(j).ncells;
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
        int bestC1 = 0, bestM1 = s0Msc;
        for (int i = 0; i < n; i++) {
            for (Placement p0 : placementsByIdx.get(i)) {
                if ((board & p0.mask) != 0L) continue;
                applyMove(board, p0.mask, mv);
                long b1 = mv[0];
                int l1 = (int) mv[1];
                stepCombo(s0Streak, s0Msc, l1, cs);
                double s1 = moveImmediateReward(l1, b1, s0Streak, w) + pieces.get(i).ncells;
                if (s1 > bestS1) {
                    bestS1 = s1;
                    bestP1 = Arrays.asList(new PlanStep(i, p0.r0, p0.c0, l1, b1));
                    bestC1 = cs[0];
                    bestM1 = cs[1];
                }
            }
        }
        if (bestP1 != null) return new SolveResult(bestP1, bestC1, bestM1, bestS1);
        return new SolveResult(new ArrayList<>(), 0, s0Msc, -1e18);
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
