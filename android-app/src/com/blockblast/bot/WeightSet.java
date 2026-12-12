package com.blockblast.bot;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Locale;

/**
 * Immutable 54-parameter weight vector for thread-safe parallel evaluation in BlockBlastSolver.
 * Zero shared mutable state -> 12+ threads can evaluate distinct candidate WeightSets concurrently.
 */
public final class WeightSet {

    public static final int DIM = 54;

    public static final String[] NAMES = {
        "occ_linear", "occ_quad", "empty_board_low_combo",
        "empty_board_high_combo_base", "empty_board_high_combo_log", "empty_board_high_combo_cap",
        "ammo_scarcity_pen", "ideal_occ_center", "occ_combo_quad",
        "occ_over_linear", "occ_over_quad",
        "ammo_7_bonus", "ammo_6_adj_bonus", "ammo_6_split_bonus",
        "ammo_urgency_mult_0", "ammo_urgency_mult_1", "ammo_urgency_mult_2",
        "pen_no_3x3", "pen_one_3x3", "bonus_3x3",
        "pen_no_1x5", "pen_no_5x1", "bonus_5line",
        "pen_no_2x2", "bonus_2x2", "pen_no_2x3", "bonus_L", "pen_missing_L",
        "pen_transition", "pen_iso_empty", "pen_dead_end", "bonus_center_4x4",
        "line_base", "line_multi", "all_clear_low_combo_bonus",
        "combo_break_base", "combo_break_log", "combo_break_cap",
        "combo_buffer_0", "combo_buffer_1", "combo_buffer_2",
        "combo_keep_base", "combo_keep_log", "combo_keep_cap",
        "pen_iso2", "pen_iso3", "hole_high_combo_mult",
        "pen_shield_overlap", "pen_no_1x4", "pen_no_4x1",
        "pen_min_gap_5", "pen_multi_clear_split",
        "pen_one_5line", "ammo_5_adj_bonus"
    };

    public static final double[] LOWS = {
        0.0, 0.05, 0.0,
        0.0, 0.0, 200.0,
        0.0, 10.0, 0.1,
        2.0, 0.05,
        0.0, 0.0, 0.0,
        0.5, 0.8, 1.0,
        2000.0, 0.0, 0.0,
        300.0, 300.0, 0.0,
        400.0, 0.0, 100.0, 0.0, 0.0,
        0.0, 0.0, 0.0, 0.0,
        20.0, 0.0, 0.0,
        0.0, 0.0, 500.0,
        0.0, -100.0, -400.0,
        0.0, 0.0, 100.0,
        0.0, 0.0, 1.0,
        0.0, 0.0, 0.0,
        0.0, 0.0,
        0.0, 0.0
    };

    public static final double[] HIGHS = {
        20.0, 3.0, 2000.0,
        1000.0, 300.0, 2000.0,
        100.0, 24.0, 6.0,
        60.0, 4.0,
        100.0, 80.0, 50.0,
        3.0, 4.0, 5.0,
        4500.0, 600.0, 80.0,
        3000.0, 3000.0, 60.0,
        3500.0, 40.0, 1500.0, 150.0, 600.0,
        25.0, 250.0, 100.0, 25.0,
        400.0, 400.0, 1500.0,
        800.0, 500.0, 1950.0,
        450.0, 250.0, 0.0,
        450.0, 250.0, 1200.0,
        200.0, 160.0, 2.5,
        600.0, 1200.0, 1200.0,
        500.0, 120.0,
        400.0, 60.0
    };

    public final double occLinear, occQuad, emptyBoardLowCombo;
    public final double emptyBoardHighComboBase, emptyBoardHighComboLog, emptyBoardHighComboCap;
    public final double ammoScarcityPen, idealOccCenter, occComboQuad;
    public final double occOverLinear, occOverQuad;
    public final double ammo7Bonus, ammo6AdjBonus, ammo6SplitBonus;
    public final double ammoUrgencyMult0, ammoUrgencyMult1, ammoUrgencyMult2;
    public final double penNo3x3, penOne3x3, bonus3x3;
    public final double penNo1x5, penNo5x1, bonus5line;
    public final double penNo2x2, bonus2x2, penNo2x3, bonusL, penMissingL;
    public final double penTransition, penIsoEmpty, penDeadEnd, bonusCenter4x4;
    public final double lineBase, lineMulti, allClearLowComboBonus;
    public final double comboBreakBase, comboBreakLog, comboBreakCap;
    public final double comboBuffer0, comboBuffer1, comboBuffer2;
    public final double comboKeepBase, comboKeepLog, comboKeepCap;
    public final double penIso2, penIso3, holeHighComboMult;
    public final double penShieldOverlap, penNo1x4, penNo4x1;
    public final double penMinGap5, penMultiClearSplit;
    public final double penOne5line, ammo5AdjBonus;

    public static final WeightSet DEFAULT = new WeightSet(new double[] {
        SolverWeights.OCC_LINEAR, SolverWeights.OCC_QUAD, SolverWeights.EMPTY_BOARD_LOW_COMBO,
        SolverWeights.EMPTY_BOARD_HIGH_COMBO_BASE, SolverWeights.EMPTY_BOARD_HIGH_COMBO_LOG, SolverWeights.EMPTY_BOARD_HIGH_COMBO_CAP,
        SolverWeights.AMMO_SCARCITY_PEN, SolverWeights.IDEAL_OCC_CENTER, SolverWeights.OCC_COMBO_QUAD,
        SolverWeights.OCC_OVER_LINEAR, SolverWeights.OCC_OVER_QUAD,
        SolverWeights.AMMO_7_BONUS, SolverWeights.AMMO_6_ADJ_BONUS, SolverWeights.AMMO_6_SPLIT_BONUS,
        SolverWeights.AMMO_URGENCY_MULT_0, SolverWeights.AMMO_URGENCY_MULT_1, SolverWeights.AMMO_URGENCY_MULT_2,
        SolverWeights.PEN_NO_3X3, SolverWeights.PEN_ONE_3X3, SolverWeights.BONUS_3X3,
        SolverWeights.PEN_NO_1X5, SolverWeights.PEN_NO_5X1, SolverWeights.BONUS_5LINE,
        SolverWeights.PEN_NO_2X2, SolverWeights.BONUS_2X2, SolverWeights.PEN_NO_2X3, SolverWeights.BONUS_L, SolverWeights.PEN_MISSING_L,
        SolverWeights.PEN_TRANSITION, SolverWeights.PEN_ISO_EMPTY, SolverWeights.PEN_DEAD_END, SolverWeights.BONUS_CENTER_4X4,
        SolverWeights.LINE_BASE, SolverWeights.LINE_MULTI, SolverWeights.ALL_CLEAR_LOW_COMBO_BONUS,
        SolverWeights.COMBO_BREAK_BASE, SolverWeights.COMBO_BREAK_LOG, SolverWeights.COMBO_BREAK_CAP,
        SolverWeights.COMBO_BUFFER_0, SolverWeights.COMBO_BUFFER_1, SolverWeights.COMBO_BUFFER_2,
        SolverWeights.COMBO_KEEP_BASE, SolverWeights.COMBO_KEEP_LOG, SolverWeights.COMBO_KEEP_CAP,
        SolverWeights.PEN_ISO2, SolverWeights.PEN_ISO3, SolverWeights.HOLE_HIGH_COMBO_MULT,
        SolverWeights.PEN_SHIELD_OVERLAP, SolverWeights.PEN_NO_1X4, SolverWeights.PEN_NO_4X1,
        SolverWeights.PEN_MIN_GAP_5, SolverWeights.PEN_MULTI_CLEAR_SPLIT,
        SolverWeights.PEN_ONE_5LINE, SolverWeights.AMMO_5_ADJ_BONUS
    });

    public WeightSet(double[] v) {
        if (v == null || v.length != DIM) {
            throw new IllegalArgumentException("Expected " + DIM + " weights");
        }
        int i = 0;
        occLinear = v[i++]; occQuad = v[i++]; emptyBoardLowCombo = v[i++];
        emptyBoardHighComboBase = v[i++]; emptyBoardHighComboLog = v[i++]; emptyBoardHighComboCap = v[i++];
        ammoScarcityPen = v[i++]; idealOccCenter = v[i++]; occComboQuad = v[i++];
        occOverLinear = v[i++]; occOverQuad = v[i++];
        ammo7Bonus = v[i++]; ammo6AdjBonus = v[i++]; ammo6SplitBonus = v[i++];
        ammoUrgencyMult0 = v[i++]; ammoUrgencyMult1 = v[i++]; ammoUrgencyMult2 = v[i++];
        penNo3x3 = v[i++]; penOne3x3 = v[i++]; bonus3x3 = v[i++];
        penNo1x5 = v[i++]; penNo5x1 = v[i++]; bonus5line = v[i++];
        penNo2x2 = v[i++]; bonus2x2 = v[i++]; penNo2x3 = v[i++]; bonusL = v[i++]; penMissingL = v[i++];
        penTransition = v[i++]; penIsoEmpty = v[i++]; penDeadEnd = v[i++]; bonusCenter4x4 = v[i++];
        lineBase = v[i++]; lineMulti = v[i++]; allClearLowComboBonus = v[i++];
        comboBreakBase = v[i++]; comboBreakLog = v[i++]; comboBreakCap = v[i++];
        comboBuffer0 = v[i++]; comboBuffer1 = v[i++]; comboBuffer2 = v[i++];
        comboKeepBase = v[i++]; comboKeepLog = v[i++]; comboKeepCap = v[i++];
        penIso2 = v[i++]; penIso3 = v[i++]; holeHighComboMult = v[i++];
        penShieldOverlap = v[i++]; penNo1x4 = v[i++]; penNo4x1 = v[i++];
        penMinGap5 = v[i++]; penMultiClearSplit = v[i++];
        penOne5line = v[i++]; ammo5AdjBonus = v[i++];
    }

    public double[] toArray() {
        return new double[] {
            occLinear, occQuad, emptyBoardLowCombo,
            emptyBoardHighComboBase, emptyBoardHighComboLog, emptyBoardHighComboCap,
            ammoScarcityPen, idealOccCenter, occComboQuad,
            occOverLinear, occOverQuad,
            ammo7Bonus, ammo6AdjBonus, ammo6SplitBonus,
            ammoUrgencyMult0, ammoUrgencyMult1, ammoUrgencyMult2,
            penNo3x3, penOne3x3, bonus3x3,
            penNo1x5, penNo5x1, bonus5line,
            penNo2x2, bonus2x2, penNo2x3, bonusL, penMissingL,
            penTransition, penIsoEmpty, penDeadEnd, bonusCenter4x4,
            lineBase, lineMulti, allClearLowComboBonus,
            comboBreakBase, comboBreakLog, comboBreakCap,
            comboBuffer0, comboBuffer1, comboBuffer2,
            comboKeepBase, comboKeepLog, comboKeepCap,
            penIso2, penIso3, holeHighComboMult,
            penShieldOverlap, penNo1x4, penNo4x1,
            penMinGap5, penMultiClearSplit,
            penOne5line, ammo5AdjBonus
        };
    }

    public double[] encodeNormalized() {
        double[] raw = toArray();
        double[] out = new double[DIM];
        for (int i = 0; i < DIM; i++) {
            double span = Math.max(1e-12, HIGHS[i] - LOWS[i]);
            out[i] = Math.max(0.0, Math.min(1.0, (raw[i] - LOWS[i]) / span));
        }
        return out;
    }

    public static WeightSet decodeNormalized(double[] norm) {
        double[] v = new double[DIM];
        for (int i = 0; i < DIM; i++) {
            double x = Math.max(0.0, Math.min(1.0, norm[i]));
            v[i] = LOWS[i] + x * (HIGHS[i] - LOWS[i]);
        }
        return new WeightSet(v);
    }

    public void saveJson(File outFile) throws IOException {
        double[] v = toArray();
        File parent = outFile.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileWriter fw = new FileWriter(outFile)) {
            fw.write("{\n");
            for (int i = 0; i < DIM; i++) {
                fw.write(String.format(Locale.US, "  \"%s\": %.10f%s\n",
                        NAMES[i], v[i], (i + 1 < DIM) ? "," : ""));
            }
            fw.write("}\n");
        }
    }

    public void exportJavaConstants(File outFile, String sourceLabel) throws IOException {
        double[] v = toArray();
        File parent = outFile.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileWriter fw = new FileWriter(outFile)) {
            fw.write("package com.blockblast.bot;\n\n");
            fw.write("/**\n");
            fw.write(" * Auto-generated from " + sourceLabel + " by JavaMarathonTrainer.\n");
            fw.write(" * Single source of truth for BlockBlastSolver v5 evaluation weights.\n");
            fw.write(" */\n");
            fw.write("public final class SolverWeights {\n");
            fw.write("    private SolverWeights() {}\n\n");
            for (int i = 0; i < DIM; i++) {
                fw.write(String.format(Locale.US, "    public static final double %s = %.10f;\n",
                        NAMES[i].toUpperCase(Locale.US), v[i]));
            }
            fw.write("}\n");
        }
    }
}
