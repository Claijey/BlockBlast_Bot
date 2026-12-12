package com.blockblast.bot;

import java.io.File;
import java.io.FileWriter;
import java.io.IOException;
import java.util.Locale;

/**
 * Immutable 46-parameter thread-safe weight vector for v9.0 Grandmaster solver.
 * Gen 0 (DEFAULT) is bit-for-bit identical to Claijey's 7M-proven v8.1 solver.
 */
public final class V9WeightSet {

    public static final int DIM = 46;

    public static final String[] NAMES = {
        "empty_low_bonus", "empty_high_base", "empty_high_slope",
        "occ_low_pen", "occ_mid_slope", "occ_over_linear", "occ_over_quad",
        "occ_low_combo_linear", "occ_low_combo_quad", "ideal_occ_cap",
        "pen_no_3x3", "pen_one_3x3", "bonus_3x3",
        "pen_no_1x5", "pen_no_1x4", "pen_one_5line", "bonus_5line",
        "pen_no_5x1", "pen_no_4x1", "pen_shield_overlap",
        "pen_no_2x2", "bonus_2x2", "pen_no_2x3", "bonus_L", "pen_missing_L",
        "pen_transition", "hole_high_mult", "pen_iso1", "pen_iso2", "pen_iso3",
        "pen_dead_end", "bonus_center_4x4",
        "ready7_high", "ready6_high", "ready5_high", "pen_min_gap_5",
        "combo_scale_slope", "line_base", "line_multi",
        "combo_break_base", "combo_break_slope",
        "combo_keep_base", "combo_keep_slope",
        "buffer_base", "buffer_slope", "pen_multi_clear_split"
    };

    public static final double[] LOWS = {
        100.0, 0.0, 0.0,
        0.0, 0.0, 0.5, 0.05,
        0.0, 0.05, 20.0,
        1500.0, 0.0, 0.0,
        400.0, 0.0, 0.0, 0.0,
        400.0, 0.0, 0.0,
        500.0, 0.0, 100.0, 0.0, 0.0,
        0.5, 1.0, 10.0, 5.0, 5.0,
        0.0, 0.0,
        0.0, 0.0, 0.0, 0.0,
        0.02, 10.0, 40.0,
        50.0, 5.0,
        50.0, 2.0,
        0.0, 0.0, 0.0
    };

    public static final double[] HIGHS = {
        2000.0, 800.0, 120.0,
        60.0, 12.0, 40.0, 4.0,
        15.0, 3.0, 34.0,
        5000.0, 900.0, 80.0,
        3000.0, 1500.0, 400.0, 50.0,
        3000.0, 1500.0, 600.0,
        3500.0, 40.0, 1500.0, 150.0, 600.0,
        25.0, 2.5, 250.0, 200.0, 160.0,
        100.0, 25.0,
        160.0, 120.0, 70.0, 500.0,
        0.30, 300.0, 450.0,
        1500.0, 200.0,
        1200.0, 120.0,
        180.0, 40.0, 250.0
    };

    public final double emptyLowBonus, emptyHighBase, emptyHighSlope;
    public final double occLowPen, occMidSlope, occOverLinear, occOverQuad;
    public final double occLowComboLinear, occLowComboQuad, idealOccCap;
    public final double penNo3x3, penOne3x3, bonus3x3;
    public final double penNo1x5, penNo1x4, penOne5line, bonus5line;
    public final double penNo5x1, penNo4x1, penShieldOverlap;
    public final double penNo2x2, bonus2x2, penNo2x3, bonusL, penMissingL;
    public final double penTransition, holeHighMult, penIso1, penIso2, penIso3;
    public final double penDeadEnd, bonusCenter4x4;
    public final double ready7High, ready6High, ready5High, penMinGap5;
    public final double comboScaleSlope, lineBase, lineMulti;
    public final double comboBreakBase, comboBreakSlope;
    public final double comboKeepBase, comboKeepSlope;
    public final double bufferBase, bufferSlope, penMultiClearSplit;

    public static final V9WeightSet DEFAULT = new V9WeightSet(new double[] {
        V9Weights.EMPTY_LOW_BONUS, V9Weights.EMPTY_HIGH_BASE, V9Weights.EMPTY_HIGH_SLOPE,
        V9Weights.OCC_LOW_PEN, V9Weights.OCC_MID_SLOPE, V9Weights.OCC_OVER_LINEAR, V9Weights.OCC_OVER_QUAD,
        V9Weights.OCC_LOW_COMBO_LINEAR, V9Weights.OCC_LOW_COMBO_QUAD, V9Weights.IDEAL_OCC_CAP,
        V9Weights.PEN_NO_3X3, V9Weights.PEN_ONE_3X3, V9Weights.BONUS_3X3,
        V9Weights.PEN_NO_1X5, V9Weights.PEN_NO_1X4, V9Weights.PEN_ONE_5LINE, V9Weights.BONUS_5LINE,
        V9Weights.PEN_NO_5X1, V9Weights.PEN_NO_4X1, V9Weights.PEN_SHIELD_OVERLAP,
        V9Weights.PEN_NO_2X2, V9Weights.BONUS_2X2, V9Weights.PEN_NO_2X3, V9Weights.BONUS_L, V9Weights.PEN_MISSING_L,
        V9Weights.PEN_TRANSITION, V9Weights.HOLE_HIGH_MULT, V9Weights.PEN_ISO1, V9Weights.PEN_ISO2, V9Weights.PEN_ISO3,
        V9Weights.PEN_DEAD_END, V9Weights.BONUS_CENTER_4X4,
        V9Weights.READY7_HIGH, V9Weights.READY6_HIGH, V9Weights.READY5_HIGH, V9Weights.PEN_MIN_GAP_5,
        V9Weights.COMBO_SCALE_SLOPE, V9Weights.LINE_BASE, V9Weights.LINE_MULTI,
        V9Weights.COMBO_BREAK_BASE, V9Weights.COMBO_BREAK_SLOPE,
        V9Weights.COMBO_KEEP_BASE, V9Weights.COMBO_KEEP_SLOPE,
        V9Weights.BUFFER_BASE, V9Weights.BUFFER_SLOPE, V9Weights.PEN_MULTI_CLEAR_SPLIT
    });

    public V9WeightSet(double[] v) {
        if (v == null || v.length != DIM) {
            throw new IllegalArgumentException("Expected " + DIM + " weights");
        }
        int i = 0;
        emptyLowBonus = v[i++]; emptyHighBase = v[i++]; emptyHighSlope = v[i++];
        occLowPen = v[i++]; occMidSlope = v[i++]; occOverLinear = v[i++]; occOverQuad = v[i++];
        occLowComboLinear = v[i++]; occLowComboQuad = v[i++]; idealOccCap = v[i++];
        penNo3x3 = v[i++]; penOne3x3 = v[i++]; bonus3x3 = v[i++];
        penNo1x5 = v[i++]; penNo1x4 = v[i++]; penOne5line = v[i++]; bonus5line = v[i++];
        penNo5x1 = v[i++]; penNo4x1 = v[i++]; penShieldOverlap = v[i++];
        penNo2x2 = v[i++]; bonus2x2 = v[i++]; penNo2x3 = v[i++]; bonusL = v[i++]; penMissingL = v[i++];
        penTransition = v[i++]; holeHighMult = v[i++]; penIso1 = v[i++]; penIso2 = v[i++]; penIso3 = v[i++];
        penDeadEnd = v[i++]; bonusCenter4x4 = v[i++];
        ready7High = v[i++]; ready6High = v[i++]; ready5High = v[i++]; penMinGap5 = v[i++];
        comboScaleSlope = v[i++]; lineBase = v[i++]; lineMulti = v[i++];
        comboBreakBase = v[i++]; comboBreakSlope = v[i++];
        comboKeepBase = v[i++]; comboKeepSlope = v[i++];
        bufferBase = v[i++]; bufferSlope = v[i++]; penMultiClearSplit = v[i++];
    }

    public double[] toArray() {
        return new double[] {
            emptyLowBonus, emptyHighBase, emptyHighSlope,
            occLowPen, occMidSlope, occOverLinear, occOverQuad,
            occLowComboLinear, occLowComboQuad, idealOccCap,
            penNo3x3, penOne3x3, bonus3x3,
            penNo1x5, penNo1x4, penOne5line, bonus5line,
            penNo5x1, penNo4x1, penShieldOverlap,
            penNo2x2, bonus2x2, penNo2x3, bonusL, penMissingL,
            penTransition, holeHighMult, penIso1, penIso2, penIso3,
            penDeadEnd, bonusCenter4x4,
            ready7High, ready6High, ready5High, penMinGap5,
            comboScaleSlope, lineBase, lineMulti,
            comboBreakBase, comboBreakSlope,
            comboKeepBase, comboKeepSlope,
            bufferBase, bufferSlope, penMultiClearSplit
        };
    }

    public double[] encodeNormalized() {
        double[] raw = toArray();
        double[] x = new double[DIM];
        for (int i = 0; i < DIM; i++) {
            double span = HIGHS[i] - LOWS[i];
            x[i] = (span > 0.0) ? Math.max(0.0, Math.min(1.0, (raw[i] - LOWS[i]) / span)) : 0.5;
        }
        return x;
    }

    public static V9WeightSet decodeNormalized(double[] x) {
        double[] raw = new double[DIM];
        for (int i = 0; i < DIM; i++) {
            double c = Math.max(0.0, Math.min(1.0, x[i]));
            raw[i] = LOWS[i] + c * (HIGHS[i] - LOWS[i]);
        }
        return new V9WeightSet(raw);
    }

    public void saveJson(File outFile) throws IOException {
        double[] raw = toArray();
        StringBuilder sb = new StringBuilder(2048);
        sb.append("{\n");
        for (int i = 0; i < DIM; i++) {
            sb.append("  \"").append(NAMES[i]).append("\": ");
            sb.append(String.format(Locale.US, "%.10f", raw[i]));
            sb.append(i + 1 < DIM ? ",\n" : "\n");
        }
        sb.append("}\n");
        File tmp = new File(outFile.getAbsolutePath() + ".tmp");
        try (FileWriter fw = new FileWriter(tmp)) {
            fw.write(sb.toString());
        }
        if (outFile.exists()) outFile.delete();
        tmp.renameTo(outFile);
    }

    public void exportJavaConstants(File outFile, String sourceTag) throws IOException {
        double[] raw = toArray();
        StringBuilder sb = new StringBuilder(3072);
        sb.append("package com.blockblast.bot;\n\n");
        sb.append("/**\n");
        sb.append(" * Auto-generated from ").append(sourceTag).append(" by JavaMarathonTrainer (v9.0).\n");
        sb.append(" * Single source of truth for v9.0 Grandmaster evaluation weights (46 params).\n");
        sb.append(" */\n");
        sb.append("public final class V9Weights {\n");
        sb.append("    private V9Weights() {}\n\n");
        for (int i = 0; i < DIM; i++) {
            String constName = NAMES[i].toUpperCase(Locale.US);
            sb.append(String.format(Locale.US, "    public static final double %s = %.10f;\n", constName, raw[i]));
        }
        sb.append("}\n");
        File tmp = new File(outFile.getAbsolutePath() + ".tmp");
        try (FileWriter fw = new FileWriter(tmp)) {
            fw.write(sb.toString());
        }
        if (outFile.exists()) outFile.delete();
        tmp.renameTo(outFile);
    }
}
