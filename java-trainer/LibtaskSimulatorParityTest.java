package com.blockblast.bot;

import java.util.HashSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

/**
 * Deterministic, solver-independent parity test suite verifying LibtaskSimulator.java
 * directly against reverse-engineered libtask.so (v11160) rules.
 */
public final class LibtaskSimulatorParityTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(boolean cond, String msg) {
        if (cond) {
            passed++;
            System.out.println("  [PASS] " + msg);
        } else {
            failed++;
            System.out.println("  [FAIL] " + msg);
        }
    }

    /** 1. Catalog & LimitSmallBlock (AlgoUtil::getBlocksArr + LimitSmallBlockConditionComponent 100050). */
    private static void testCatalogAndLimitSmallBlock() {
        System.out.println("\n=== Test 1: Catalog & LimitSmallBlock ===");
        check(LibtaskSimulator.CATALOG.length == 41,
                "CATALOG has exact 41 unique shapes (42 IDs with ID 40 == ID 41)");

        int largeCount = 0;
        int smallCount = 0;
        double baseWeightSum = 0.0;
        for (LibtaskSimulator.PieceDef p : LibtaskSimulator.CATALOG) {
            if (p.piece.ncells >= 4) largeCount++;
            else smallCount++;
            baseWeightSum += p.baseWeight;
        }
        check(largeCount == 28 && smallCount == 13,
                "Exact 28 large blocks (nc >= 4) and 13 unique small shapes (14 IDs with 40==41)");
        check(Math.abs(baseWeightSum - 42.0) < 1e-9,
                "Default libtask.so base weight sum equals 42.0 (1.0 per block ID 1..42)");

        Random rng = new Random(12345L);
        int smallHitsAt2000 = 0;
        for (int i = 0; i < 10_000; i++) {
            int idx = LibtaskSimulator.sampleFromPool(2000L, rng);
            if (LibtaskSimulator.CATALOG[idx].piece.ncells <= 3) smallHitsAt2000++;
        }
        check(smallHitsAt2000 == 0,
                "10,000 draws at score >= 2000 produce exact 0 small blocks (nc <= 3), got=" + smallHitsAt2000);

        int smallHitsBelow2000 = 0;
        for (int i = 0; i < 10_000; i++) {
            int idx = LibtaskSimulator.sampleFromPool(1999L, rng);
            if (LibtaskSimulator.CATALOG[idx].piece.ncells <= 3) smallHitsBelow2000++;
        }
        check(smallHitsBelow2000 > 2500,
                "10,000 draws at score < 2000 include small blocks (~33.3%), got=" + smallHitsBelow2000);
    }

    /** 2. WeightData uniform default distribution (< 1% deviation over 50,000 samples). */
    private static void testWeightDistribution() {
        System.out.println("\n=== Test 2: WeightData Distribution (50,000 samples) ===");
        Random rng = new Random(67890L);
        int N = 50_000;

        // High score (>= 2000): 28 large blocks, uniform 1/28 = 3.5714%
        int[] countsHigh = new int[LibtaskSimulator.CATALOG.length];
        for (int i = 0; i < N; i++) {
            countsHigh[LibtaskSimulator.sampleFromPool(2500L, rng)]++;
        }
        double maxDevHigh = 0.0;
        for (int i = 0; i < LibtaskSimulator.CATALOG.length; i++) {
            double emp = (double) countsHigh[i] / N;
            double exp = (LibtaskSimulator.CATALOG[i].piece.ncells >= 4) ? (1.0 / 28.0) : 0.0;
            maxDevHigh = Math.max(maxDevHigh, Math.abs(emp - exp));
        }
        check(maxDevHigh < 0.01,
                String.format(Locale.US, "score >= 2000 max frequency deviation < 1.0%% (actual=%.4f%%)", maxDevHigh * 100.0));

        // Base score (< 2000): 42 IDs (d3a has weight 2/42, others 1/42)
        int[] countsBase = new int[LibtaskSimulator.CATALOG.length];
        for (int i = 0; i < N; i++) {
            countsBase[LibtaskSimulator.sampleFromPool(0L, rng)]++;
        }
        double maxDevBase = 0.0;
        for (int i = 0; i < LibtaskSimulator.CATALOG.length; i++) {
            double emp = (double) countsBase[i] / N;
            double exp = LibtaskSimulator.CATALOG[i].baseWeight / 42.0;
            maxDevBase = Math.max(maxDevBase, Math.abs(emp - exp));
        }
        check(maxDevBase < 0.01,
                String.format(Locale.US, "score < 2000 max frequency deviation < 1.0%% (actual=%.4f%%)", maxDevBase * 100.0));
    }

    /** 3. Pipeline trigger & threshold tests for all 5 libtask.so strategies. */
    private static void testPipelineTriggers() {
        System.out.println("\n=== Test 3: Pipeline Triggers & Exact libtask.so Rules ===");
        Random rng = new Random(2026L);
        int[] out = new int[3];
        long[] mv = new long[2];

        // 3a. func_death_blcok (PID 24001)
        boolean deathOnEmpty = LibtaskSimulator.tryDeathBlock(0L, 5000L, rng, out);
        check(!deathOnEmpty, "func_death_blcok does NOT trigger on empty/fully-shielded board");

        // Checkerboard with spacing 2: blocks 3x3, 1x5, 5x1, bL, 2x3, 3x2 cannot fit
        long crowdedNo3x3 = 0L;
        for (int r = 0; r < 8; r += 2) {
            for (int c = 0; c < 8; c += 2) {
                crowdedNo3x3 |= 1L << (r * 8 + c);
            }
        }
        boolean deathOnCrowded = LibtaskSimulator.tryDeathBlock(crowdedNo3x3, 5000L, rng, out);
        check(deathOnCrowded && !LibtaskSimulator.canPut(crowdedNo3x3, out[0]),
                "func_death_blcok triggers when active block(s) unplaceable and injects !canPut piece (" +
                LibtaskSimulator.CATALOG[out[0]].name + ")");

        // 3b. InstinctHard (PID 18001/18002, exact 11-block pool [11,13,22,12,24,21,23,14,16,18,19])
        Set<Integer> hardPoolIds = new HashSet<>();
        for (int id : LibtaskSimulator.INSTINCT_HARD_BLOCK_IDS) hardPoolIds.add(id);
        boolean allHardValid = true;
        for (int t = 0; t < 20; t++) {
            boolean ok = LibtaskSimulator.tryInstinctHard(0L, rng, out, mv);
            if (!ok || !LibtaskSimulator.canPlaceAnyOrder(0L, out[0], out[1], out[2], mv)) {
                allHardValid = false; break;
            }
            for (int k = 0; k < 3; k++) {
                if (!hardPoolIds.contains(LibtaskSimulator.CATALOG[out[k]].blockId)) {
                    allHardValid = false; break;
                }
            }
        }
        check(allHardValid, "InstinctHard draws strictly from exact 11-block libtask.so pool and is solvable");

        // 3c. LimitHighCombo (PID 12008: minGap >= 5, no 1x1, no move-1 clear)
        // Board with a 1-cell gap (row 0 = 0b10111111 = 0xBF -> minGap = 1 < 5)
        long boardGapLt5 = 0xBFL;
        check(!LibtaskSimulator.boardMinGapGe5(boardGapLt5), "boardMinGapGe5 is false when 1-cell gap exists");
        check(!LibtaskSimulator.tryLimitHighCombo(boardGapLt5, 5000L, rng, out, mv),
                "LimitHighCombo does NOT trigger when minGap < 5");

        // Board with minGap >= 5 (row 0 has 3 filled cells at cols 0..2 -> empty run = 5)
        long boardGapGe5 = 0x07L;
        check(LibtaskSimulator.boardMinGapGe5(boardGapGe5), "boardMinGapGe5 is true when all empty runs >= 5");
        boolean lhcOk = LibtaskSimulator.tryLimitHighCombo(boardGapGe5, 5000L, rng, out, mv);
        check(lhcOk && LibtaskSimulator.canPlaceAnyOrder(boardGapGe5, out[0], out[1], out[2], mv)
                && !LibtaskSimulator.tripleHasMove1Clear(boardGapGe5, out[0], out[1], out[2], mv),
                "LimitHighCombo triggers when minGap >= 5 and returns solvable non-clearing triple");

        // 3d. OrderFillElim / ManyClearTkxc (occ 1..28 check)
        check(!LibtaskSimulator.tryOrderFillElim(0L, 5000L, rng, out, mv),
                "OrderFillElim does NOT trigger on empty board (occ == 0)");
        // 32-cell board (> 28)
        long board32 = 0x00000000FFFFFFFFL;
        check(!LibtaskSimulator.tryOrderFillElim(board32, 5000L, rng, out, mv),
                "OrderFillElim does NOT trigger when occ > 28 (occ=32)");
        // 14-cell board (2 near-full rows of 7 cells each -> occ=14 <= 28)
        long board14 = 0x0000000000007F7FL;
        boolean ofeOk = LibtaskSimulator.tryOrderFillElim(board14, 5000L, rng, out, mv);
        check(ofeOk && LibtaskSimulator.canPlaceAnyOrder(board14, out[0], out[1], out[2], mv),
                "OrderFillElim triggers on occ=14 (<= 28) near-full board and returns solvable triple");

        // 3e. RandomNoDie / SafetyBlockThree
        boolean rndOk = LibtaskSimulator.tryRandomNoDie(board32, 5000L, rng, out, mv);
        check(rndOk && LibtaskSimulator.canPlaceAnyOrder(board32, out[0], out[1], out[2], mv),
                "RandomNoDie returns solvable survival triple on occ=32 board");
    }

    /** 4. Real v11160 3-move sliding combo (+lines) & video-verified realStepPoints tests. */
    private static void testComboAndScoring() {
        System.out.println("\n=== Test 4: Real v11160 Sliding Combo (+lines) & Video-Verified Scoring ===");
        int[] cs = new int[4];
        // 1st clear (L=2): starts streak at combo=0 ("Good!"), active=1, msc=0
        LibtaskSimulator.stepRealCombo(0, 0, 0, 2, cs);
        check(cs[0] == 0 && cs[1] == 0 && cs[2] == 0 && cs[3] == 1,
                "1st clear starts streak at combo=0 (Good!), active=1");
        // Miss 1 -> combo=0, msc=1, active=1
        LibtaskSimulator.stepRealCombo(0, 0, 1, 0, cs);
        check(cs[0] == 0 && cs[1] == 1 && cs[2] == 0 && cs[3] == 1,
                "Miss 1 preserves streak -> msc=1, active=1");
        // Miss 2 -> combo=0, msc=2, active=1
        LibtaskSimulator.stepRealCombo(0, 1, 1, 0, cs);
        check(cs[0] == 0 && cs[1] == 2 && cs[2] == 0 && cs[3] == 1,
                "Miss 2 preserves streak -> msc=2, active=1");
        // Clear L=1 at msc=2 -> combo=1, msc=0, active=1
        LibtaskSimulator.stepRealCombo(0, 2, 1, 1, cs);
        check(cs[0] == 1 && cs[1] == 0 && cs[2] == 0 && cs[3] == 1,
                "Clear L=1 at msc=2 increments combo -> combo=1, msc=0");
        // Clear L=2 from combo=12 -> jumps +2 to combo=14 (verified at video 01:15)
        LibtaskSimulator.stepRealCombo(12, 0, 1, 2, cs);
        check(cs[0] == 14 && cs[1] == 0 && cs[2] == 0 && cs[3] == 1,
                "Clear L=2 from combo=12 jumps +2 -> combo=14 (video 01:15)");
        // Clear L=3 from combo=8 -> jumps +3 to combo=11 (verified at video 01:04)
        LibtaskSimulator.stepRealCombo(8, 0, 1, 3, cs);
        check(cs[0] == 11 && cs[1] == 0 && cs[2] == 0 && cs[3] == 1,
                "Clear L=3 from combo=8 jumps +3 -> combo=11 (video 01:04)");
        // 3rd consecutive miss (msc=2 -> 3) -> breaks streak! combo=0, msc=3, break=1, active=0
        LibtaskSimulator.stepRealCombo(14, 2, 1, 0, cs);
        check(cs[0] == 0 && cs[1] == 3 && cs[2] == 1 && cs[3] == 0,
                "3rd consecutive miss (msc=2 -> 3) breaks streak -> combo=0, msc=3, break=1");

        // Video ground-truth scoring checks (within <= 1.6% at low combo, <= 0.2% at high combo)
        check(LibtaskSimulator.realStepPoints(4, 0, 15, 1L) == 4L, "L=0 awards ncells only (4)");
        long p_0027 = LibtaskSimulator.realStepPoints(0, 2, 6, 0L); // video 00:27: 916 + 300 All-Clear = 1216
        check(Math.abs(p_0027 - 1216L) <= 2L,
                "Video 00:27 (C=6 Yellow Heart 1.5x, L=2 + All-Clear): pred=" + p_0027 + " actual=1216");
        long p_0052 = LibtaskSimulator.realStepPoints(0, 1, 8, 1L); // video 00:52: 590
        check(Math.abs(p_0052 - 590L) <= 2L,
                "Video 00:52 (C=8 Green Heart 1.5x, L=1): pred=" + p_0052 + " actual=590");
        long p_0104 = LibtaskSimulator.realStepPoints(0, 3, 11, 0L); // video 01:04: 6276 + 300 All-Clear = 6576
        check(Math.abs(p_0104 - 6576L) <= 6L,
                "Video 01:04 (C=11 Rainbow Heart 2.0x, L=3 + All-Clear): pred=" + p_0104 + " actual=6576");
        long p_0115 = LibtaskSimulator.realStepPoints(0, 2, 14, 1L); // video 01:15: 2616
        check(Math.abs(p_0115 - 2616L) <= 2L,
                "Video 01:15 (C=14 Rainbow Heart 2.0x, L=2): pred=" + p_0115 + " actual=2616");
        long p_0204 = LibtaskSimulator.realStepPoints(0, 2, 29, 1L); // video 02:04: 5232
        check(Math.abs(p_0204 - 5232L) <= 3L,
                "Video 02:04 (C=29 Rainbow Heart 2.0x, L=2): pred=" + p_0204 + " actual=5232");
        long p_0221 = LibtaskSimulator.realStepPoints(0, 1, 34, 1L); // video 02:21: 3052
        check(Math.abs(p_0221 - 3052L) <= 2L,
                "Video 02:21 (C=34 Rainbow Heart 2.0x, L=1): pred=" + p_0221 + " actual=3052");
    }

    /** 5. Training vs Hold-out seed leakage check (0 overlap). */
    private static void testSeedLeakage() {
        System.out.println("\n=== Test 5: Train vs Hold-out Seed Separation ===");
        Set<Long> holdoutSeeds = new HashSet<>();
        for (int g = 0; g < 48; g++) {
            holdoutSeeds.add(900000L + g * 31L);
        }
        int overlap = 0;
        for (int totalGens = 0; totalGens < 500; totalGens++) {
            long baseSeed = 420000L + totalGens * 9973L;
            for (int g = 0; g < 16; g++) {
                if (holdoutSeeds.contains(baseSeed + g * 1009L)) overlap++;
            }
        }
        check(overlap == 0, "Zero overlap between 500-gen training seeds and 48 hold-out seeds (overlap=" + overlap + ")");
    }

    public static void main(String[] args) {
        System.out.println("Running LibtaskSimulatorParityTest (bot-independent libtask.so parity)...");
        testCatalogAndLimitSmallBlock();
        testWeightDistribution();
        testPipelineTriggers();
        testComboAndScoring();
        testSeedLeakage();
        System.out.printf(Locale.US, "%nSUMMARY: %d passed, %d failed%n", passed, failed);
        if (failed > 0) System.exit(1);
    }
}
