package com.blockblast.bot;

import java.util.Arrays;

/**
 * Pure-Java universal screen geometry & touch-drag calibration for any Android phone (portrait)
 * or tablet (landscape), supporting dark, pastel, and vertical-gradient themes.
 */
public final class DeviceCalibration {

    public final int screenW;
    public final int screenH;
    public final boolean isPortrait;
    public final int[] colX;
    public final int[] rowY;
    public final double cellSize;
    public final int boardRoiX0;
    public final int boardRoiY0;
    public final int boardRoiX1;
    public final int boardRoiY1;
    public final int trayX0;
    public final int trayX1;
    public final int trayY0;
    public final int trayY1;
    public final int trayBgLeftX0;
    public final int trayBgLeftX1;
    public final int trayBgRightX0;
    public final int trayBgRightX1;
    public final double trayCellSize;
    /** Clean background strips: each entry is {y0, y1, x0, x1}. */
    public final int[][] bgRegions;
    public final double dragScale;
    public final double dragLiftY;
    public final boolean dragCalibrated;

    public DeviceCalibration(
            int screenW,
            int screenH,
            int[] colX,
            int[] rowY,
            int trayX0,
            int trayX1,
            int trayY0,
            int trayY1,
            int trayBgLeftX0,
            int trayBgLeftX1,
            int trayBgRightX0,
            int trayBgRightX1,
            double trayCellSize,
            int[][] bgRegions,
            double dragScale,
            double dragLiftY,
            boolean dragCalibrated) {
        if (colX == null || colX.length != 8 || rowY == null || rowY.length != 8) {
            throw new IllegalArgumentException("Calibration requires 8 colX and 8 rowY entries");
        }
        this.screenW = screenW;
        this.screenH = screenH;
        this.isPortrait = screenH > screenW;
        this.colX = Arrays.copyOf(colX, 8);
        this.rowY = Arrays.copyOf(rowY, 8);
        double dx = (this.colX[7] - this.colX[0]) / 7.0;
        double dy = (this.rowY[7] - this.rowY[0]) / 7.0;
        this.cellSize = (dx + dy) / 2.0;

        int half = (int) Math.round(this.cellSize * 0.5);
        this.boardRoiX0 = Math.max(0, this.colX[0] - half);
        this.boardRoiY0 = Math.max(0, this.rowY[0] - half);
        this.boardRoiX1 = Math.min(screenW, this.colX[7] + half);
        this.boardRoiY1 = Math.min(screenH, this.rowY[7] + half);

        this.trayX0 = clamp(trayX0, 0, screenW - 1);
        this.trayX1 = clamp(trayX1, this.trayX0 + 1, screenW);
        this.trayY0 = clamp(trayY0, 0, screenH - 1);
        this.trayY1 = clamp(trayY1, this.trayY0 + 1, screenH);
        this.trayBgLeftX0 = clamp(trayBgLeftX0, 0, screenW - 2);
        this.trayBgLeftX1 = clamp(trayBgLeftX1, this.trayBgLeftX0 + 1, screenW);
        this.trayBgRightX0 = clamp(trayBgRightX0, 0, screenW - 2);
        this.trayBgRightX1 = clamp(trayBgRightX1, this.trayBgRightX0 + 1, screenW);
        this.trayCellSize = trayCellSize;

        this.bgRegions = new int[bgRegions.length][4];
        for (int i = 0; i < bgRegions.length; i++) {
            this.bgRegions[i] = Arrays.copyOf(bgRegions[i], 4);
        }
        this.dragScale = dragScale;
        this.dragLiftY = dragLiftY;
        this.dragCalibrated = dragCalibrated;
    }

    public DeviceCalibration withDragParams(double newScale, double newLiftY, boolean calibrated) {
        return new DeviceCalibration(
                screenW, screenH, colX, rowY,
                trayX0, trayX1, trayY0, trayY1,
                trayBgLeftX0, trayBgLeftX1, trayBgRightX0, trayBgRightX1,
                trayCellSize, bgRegions,
                newScale, newLiftY, calibrated);
    }

    public String profileKey() {
        return "cal_" + screenW + "x" + screenH + "_" + (isPortrait ? "P" : "L");
    }

    public String summaryLabel() {
        return screenW + "x" + screenH + (isPortrait ? " Dikey" : " Yatay")
                + " | hücre=" + Math.round(cellSize) + "px"
                + (dragCalibrated ? " | drag=OK" : " | drag=oto");
    }

    /** Compute (sx, sy, fx, fy) for dragging a piece to board cell (r0, c0). */
    public int[] computeDragCoords(double pieceCx, double pieceCy, int pieceH, int pieceW, int r0, int c0) {
        double targetC = c0 + (pieceW - 1) / 2.0;
        double targetR = r0 + (pieceH - 1) / 2.0;

        int cLo = clamp((int) Math.floor(targetC), 0, 7);
        int cHi = Math.min(7, cLo + 1);
        double cf = targetC - cLo;
        double targetCx = colX[cLo] * (1.0 - cf) + colX[cHi] * cf;

        int rLo = clamp((int) Math.floor(targetR), 0, 7);
        int rHi = Math.min(7, rLo + 1);
        double rf = targetR - rLo;
        double targetCy = rowY[rLo] * (1.0 - rf) + rowY[rHi] * rf;

        double fx = pieceCx + (targetCx - pieceCx) / dragScale;
        double fy = pieceCy + (targetCy - pieceCy + dragLiftY) / dragScale;

        int sxI = clamp((int) Math.round(pieceCx), 4, screenW - 5);
        int syI = clamp((int) Math.round(pieceCy), 4, screenH - 5);
        int fxI = clamp((int) Math.round(fx), 4, screenW - 5);
        int fyI = clamp((int) Math.round(fy), 4, screenH - 5);
        return new int[] {sxI, syI, fxI, fyI};
    }

    /**
     * Closed-loop drag self-calibration from a single observed piece landing on the board.
     * Given drag (sx, sy)->(fx, fy) and the actual landed center (actualCx, actualCy),
     * solves refined (dragScale, dragLiftY). Returns null if displacement is unreliable.
     */
    public DeviceCalibration refineDragFromLanding(
            double sx, double sy, double fx, double fy,
            int pieceH, int pieceW, int actualR0, int actualC0) {
        double ac = actualC0 + (pieceW - 1) / 2.0;
        double ar = actualR0 + (pieceH - 1) / 2.0;
        int cLo = clamp((int) Math.floor(ac), 0, 7);
        int cHi = Math.min(7, cLo + 1);
        double cf = ac - cLo;
        double actualCx = colX[cLo] * (1.0 - cf) + colX[cHi] * cf;

        int rLo = clamp((int) Math.floor(ar), 0, 7);
        int rHi = Math.min(7, rLo + 1);
        double rf = ar - rLo;
        double actualCy = rowY[rLo] * (1.0 - rf) + rowY[rHi] * rf;

        double newScale = dragScale;
        double dxFinger = fx - sx;
        if (Math.abs(dxFinger) >= cellSize * 0.65) {
            double solvedScale = (actualCx - sx) / dxFinger;
            if (solvedScale >= 0.80 && solvedScale <= 1.90) {
                newScale = 0.5 * dragScale + 0.5 * solvedScale;
            }
        }
        double solvedLift = sy + newScale * (fy - sy) - actualCy;
        if (solvedLift < 0.0 || solvedLift > cellSize * 4.5) {
            return null;
        }
        return withDragParams(
                Math.round(newScale * 1000.0) / 1000.0,
                Math.round(solvedLift * 10.0) / 10.0,
                true);
    }

    /**
     * Auto-detect 8x8 board, tray ROI, and theme background strips from any ARGB_8888 gameplay frame.
     * Works on any phone (portrait) or tablet (landscape) and dark/pastel/gradient themes.
     */
    public static DeviceCalibration calibrateFromFrame(int[] pixels, int w, int h) {
        if (pixels == null || w < 300 || h < 300 || pixels.length < w * h) {
            throw new IllegalArgumentException("Invalid frame dimensions: " + w + "x" + h);
        }
        boolean portrait = h > w;

        // 1. Estimate background RGB from clean perimeter strips (lowest per-row horizontal std)
        int edgeW = clamp((int) (w * 0.018), 8, 36);
        int[][] candidateStrips = portrait
                ? new int[][] {
                    {(int) (h * 0.90), (int) (h * 0.96), (int) (w * 0.25), (int) (w * 0.75)},
                    {(int) (h * 0.30), (int) (h * 0.70), 2, 2 + edgeW},
                    {(int) (h * 0.30), (int) (h * 0.70), w - 2 - edgeW, w - 2},
                }
                : new int[][] {
                    {(int) (h * 0.90), (int) (h * 0.96), (int) (w * 0.25), (int) (w * 0.75)},
                    {(int) (h * 0.30), (int) (h * 0.70), 2, 2 + edgeW},
                    {(int) (h * 0.30), (int) (h * 0.70), w - 2 - edgeW, w - 2},
                    {(int) (h * 0.30), (int) (h * 0.60), (int) (w * 0.22), (int) (w * 0.28)},
                    {(int) (h * 0.30), (int) (h * 0.60), (int) (w * 0.72), (int) (w * 0.78)},
                };

        int bestStripIdx = 0;
        double bestRowStd = Double.MAX_VALUE;
        for (int i = 0; i < candidateStrips.length; i++) {
            int[] st = candidateStrips[i];
            double rs = stripHorizontalStd(pixels, w, h, st[0], st[1], st[2], st[3]);
            if (rs < bestRowStd) {
                bestRowStd = rs;
                bestStripIdx = i;
            }
        }
        int[] bestStrip = candidateStrips[bestStripIdx];
        float[] bgRgb = stripMedianRgb(pixels, w, h, bestStrip[0], bestStrip[1], bestStrip[2], bestStrip[3]);

        // 2. Detect 8x8 board square via 2x-subsampled contrast mask
        int sw = (w + 1) / 2;
        int sh = (h + 1) / 2;
        boolean[] mask = new boolean[sw * sh];
        for (int sy = 0; sy < sh; sy++) {
            int py = Math.min(h - 1, sy * 2);
            int rowOff = py * w;
            int mOff = sy * sw;
            for (int sx = 0; sx < sw; sx++) {
                int px = Math.min(w - 1, sx * 2);
                int p = pixels[rowOff + px];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                float diff = Math.abs(r - bgRgb[0]) + Math.abs(g - bgRgb[1]) + Math.abs(b - bgRgb[2]);
                mask[mOff + sx] = diff > 28.0f;
            }
        }

        int yMin = (int) (sh * 0.10);
        int yMax = (int) (sh * 0.76);
        int cxS = sw / 2;
        int minBwS = (int) (portrait ? (0.55 * sw) : (0.30 * sh));
        int halfProbe = Math.max(10, minBwS / 2);
        int probeX0 = Math.max(0, cxS - halfProbe);
        int probeX1 = Math.min(sw, cxS + halfProbe);
        int probeW = Math.max(1, probeX1 - probeX0);

        boolean[] rowGood = new boolean[Math.max(0, yMax - yMin)];
        for (int sy = yMin; sy < yMax; sy++) {
            int mOff = sy * sw;
            int hits = 0;
            for (int sx = probeX0; sx < probeX1; sx++) {
                if (mask[mOff + sx]) hits++;
            }
            rowGood[sy - yMin] = ((double) hits / probeW) >= 0.70;
        }
        int[] yRun = longestTrueRun(rowGood, -1);
        if (yRun == null) {
            throw new IllegalStateException("8x8 tahta dikey olarak tespit edilemedi");
        }
        int by0S = yMin + yRun[0];
        int by1S = yMin + yRun[1];
        int byH = Math.max(1, by1S - by0S + 1);

        boolean[] colGood = new boolean[sw];
        for (int sx = 0; sx < sw; sx++) {
            int hits = 0;
            for (int sy = by0S; sy <= by1S; sy++) {
                if (mask[sy * sw + sx]) hits++;
            }
            colGood[sx] = ((double) hits / byH) >= 0.70;
        }
        int[] xRun = longestTrueRun(colGood, cxS);
        if (xRun == null) {
            throw new IllegalStateException("8x8 tahta yatay olarak tespit edilemedi");
        }
        int bx0 = xRun[0] * 2;
        int bx1 = Math.min(w - 1, xRun[1] * 2 + 1);
        int by0 = by0S * 2;
        int by1 = Math.min(h - 1, by1S * 2 + 1);
        int bw = bx1 - bx0 + 1;
        int bh = by1 - by0 + 1;
        double aspect = (double) bw / Math.max(1, bh);
        if (aspect < 0.82 || aspect > 1.22) {
            throw new IllegalStateException(
                    String.format("Tespit edilen tahta kare değil (%dx%d, oran=%.2f)", bw, bh, aspect));
        }

        double cellW = bw / 8.0;
        double cellH = bh / 8.0;
        double cellSize = (cellW + cellH) / 2.0;
        if (cellSize < 30.0) {
            throw new IllegalStateException("Tespit edilen hücre boyutu çok küçük: " + cellSize);
        }

        int[] colX = new int[8];
        int[] rowY = new int[8];
        for (int i = 0; i < 8; i++) {
            colX[i] = (int) Math.round(bx0 + (i + 0.5) * cellW);
            rowY[i] = (int) Math.round(by0 + (i + 0.5) * cellH);
        }

        // 3. Derive tray ROI and left/right background reference strips
        int trayY0 = clamp((int) Math.round(by1 + 0.85 * cellSize), by1 + 10, h - 40);
        int trayY1 = clamp((int) Math.round(trayY0 + 2.80 * cellSize), trayY0 + 30, (int) (h * 0.94));
        int marginLeft = bx0;
        int marginRight = w - 1 - bx1;

        int trayX0, trayX1;
        int trayBgLeftX0, trayBgLeftX1;
        int trayBgRightX0, trayBgRightX1;
        if (marginLeft >= 70 && marginRight >= 70) {
            // Landscape tablet (wide side margins)
            int pad = (int) Math.round(0.25 * cellSize);
            trayX0 = Math.max(4, bx0 - pad);
            trayX1 = Math.min(w - 4, bx1 + pad);
            int bgW = Math.min(60, Math.max(16, marginLeft / 4));
            trayBgLeftX1 = Math.max(bgW + 2, trayX0 - Math.max(12, bgW));
            trayBgLeftX0 = Math.max(2, trayBgLeftX1 - bgW);
            trayBgRightX0 = Math.min(w - bgW - 2, trayX1 + Math.max(12, bgW));
            trayBgRightX1 = Math.min(w - 2, trayBgRightX0 + bgW);
        } else {
            // Portrait phone (narrow side margins)
            int bgW = clamp((int) (w * 0.015), 8, 22);
            trayBgLeftX0 = 2;
            trayBgLeftX1 = 2 + bgW;
            trayBgRightX0 = w - 2 - bgW;
            trayBgRightX1 = w - 2;
            trayX0 = Math.max(trayBgLeftX1 + 4, bx0);
            trayX1 = Math.min(trayBgRightX0 - 4, bx1);
        }

        double trayCellSize = Math.round(cellSize * 0.445 * 100.0) / 100.0;

        // 4. Clean theme background strips for isBoardVisible()
        int[][] bgRegions;
        if (marginLeft >= 80 && marginRight >= 80) {
            int stripW = Math.min(100, Math.max(30, marginLeft / 3));
            int leftX1 = Math.max(stripW + 4, bx0 - 40);
            int leftX0 = Math.max(4, leftX1 - stripW);
            int rightX0 = Math.min(w - stripW - 4, bx1 + 40);
            int rightX1 = Math.min(w - 4, rightX0 + stripW);
            bgRegions = new int[][] {
                {by0 + bh / 6, by1 - bh / 6, leftX0, leftX1},
                {by0 + bh / 6, by1 - bh / 6, rightX0, rightX1},
                {trayY0 + (trayY1 - trayY0) / 4, trayY1 - (trayY1 - trayY0) / 4, trayBgLeftX0, trayBgLeftX1},
                {trayY0 + (trayY1 - trayY0) / 4, trayY1 - (trayY1 - trayY0) / 4, trayBgRightX0, trayBgRightX1},
            };
        } else {
            int botY0 = Math.min(h - 14, Math.max(trayY1 + 6, (int) (h * 0.93)));
            int botY1 = Math.min(h - 4, botY0 + Math.max(10, (int) (h * 0.025)));
            bgRegions = new int[][] {
                {botY0, botY1, (int) (w * 0.25), (int) (w * 0.75)},
                {by0 + bh / 4, by1 - bh / 4, trayBgLeftX0, trayBgLeftX1},
                {by0 + bh / 4, by1 - bh / 4, trayBgRightX0, trayBgRightX1},
            };
        }

        // 5. Smart initial drag defaults (refined automatically on first move)
        double defaultScale = portrait ? 1.0 : 1.5;
        double defaultLift = Math.round((portrait ? (cellSize * 2.0) : (cellSize * 2.28)) * 10.0) / 10.0;

        return new DeviceCalibration(
                w, h, colX, rowY,
                trayX0, trayX1, trayY0, trayY1,
                trayBgLeftX0, trayBgLeftX1, trayBgRightX0, trayBgRightX1,
                trayCellSize, bgRegions,
                defaultScale, defaultLift, false);
    }

    /** Compact pipe-delimited serialization for SharedPreferences (zero JSON library deps). */
    public String serialize() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("v4|").append(screenW).append('|').append(screenH).append('|');
        for (int i = 0; i < 8; i++) {
            if (i > 0) sb.append(',');
            sb.append(colX[i]);
        }
        sb.append('|');
        for (int i = 0; i < 8; i++) {
            if (i > 0) sb.append(',');
            sb.append(rowY[i]);
        }
        sb.append('|')
                .append(trayX0).append(',').append(trayX1).append(',')
                .append(trayY0).append(',').append(trayY1).append(',')
                .append(trayBgLeftX0).append(',').append(trayBgLeftX1).append(',')
                .append(trayBgRightX0).append(',').append(trayBgRightX1).append('|')
                .append(trayCellSize).append('|')
                .append(dragScale).append('|')
                .append(dragLiftY).append('|')
                .append(dragCalibrated ? '1' : '0').append('|');
        for (int i = 0; i < bgRegions.length; i++) {
            if (i > 0) sb.append(';');
            sb.append(bgRegions[i][0]).append(',')
                    .append(bgRegions[i][1]).append(',')
                    .append(bgRegions[i][2]).append(',')
                    .append(bgRegions[i][3]);
        }
        return sb.toString();
    }

    public static DeviceCalibration deserialize(String raw) {
        if (raw == null || !raw.startsWith("v4|")) return null;
        try {
            String[] p = raw.split("\\|", -1);
            if (p.length < 11) return null;
            int w = Integer.parseInt(p[1]);
            int h = Integer.parseInt(p[2]);
            int[] colX = parseInts(p[3], 8);
            int[] rowY = parseInts(p[4], 8);
            int[] tr = parseInts(p[5], 8);
            double tcs = Double.parseDouble(p[6]);
            double ds = Double.parseDouble(p[7]);
            double dl = Double.parseDouble(p[8]);
            boolean dc = "1".equals(p[9]);
            String[] regParts = p[10].split(";");
            int[][] regs = new int[regParts.length][4];
            for (int i = 0; i < regParts.length; i++) {
                regs[i] = parseInts(regParts[i], 4);
            }
            return new DeviceCalibration(
                    w, h, colX, rowY,
                    tr[0], tr[1], tr[2], tr[3],
                    tr[4], tr[5], tr[6], tr[7],
                    tcs, regs, ds, dl, dc);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int[] parseInts(String csv, int expected) {
        String[] parts = csv.split(",");
        if (parts.length != expected) throw new IllegalArgumentException("Expected " + expected);
        int[] out = new int[expected];
        for (int i = 0; i < expected; i++) out[i] = Integer.parseInt(parts[i]);
        return out;
    }

    private static int[] longestTrueRun(boolean[] arr, int mustCover) {
        int bestS = -1, bestE = -1, bestLen = 0;
        boolean inRun = false;
        int start = 0;
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] && !inRun) {
                start = i;
                inRun = true;
            } else if (!arr[i] && inRun) {
                int end = i - 1;
                if ((mustCover < 0 || (start <= mustCover && mustCover <= end)) && (end - start + 1) > bestLen) {
                    bestS = start;
                    bestE = end;
                    bestLen = end - start + 1;
                }
                inRun = false;
            }
        }
        if (inRun) {
            int end = arr.length - 1;
            if ((mustCover < 0 || (start <= mustCover && mustCover <= end)) && (end - start + 1) > bestLen) {
                bestS = start;
                bestE = end;
                bestLen = end - start + 1;
            }
        }
        return bestLen > 0 ? new int[] {bestS, bestE} : null;
    }

    private static double stripHorizontalStd(int[] pixels, int w, int h, int y0, int y1, int x0, int x1) {
        y0 = clamp(y0, 0, h - 1);
        y1 = clamp(y1, y0 + 1, h);
        x0 = clamp(x0, 0, w - 1);
        x1 = clamp(x1, x0 + 1, w);
        double rowStdSum = 0.0;
        int rows = 0;
        for (int y = y0; y < y1; y += 2) {
            int off = y * w;
            int n = x1 - x0;
            double sr = 0, sg = 0, sb = 0, sr2 = 0, sg2 = 0, sb2 = 0;
            for (int x = x0; x < x1; x++) {
                int p = pixels[off + x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                sr += r; sg += g; sb += b;
                sr2 += r * r; sg2 += g * g; sb2 += b * b;
            }
            double mr = sr / n, mg = sg / n, mb = sb / n;
            double dr = Math.sqrt(Math.max(0.0, sr2 / n - mr * mr));
            double dg = Math.sqrt(Math.max(0.0, sg2 / n - mg * mg));
            double db = Math.sqrt(Math.max(0.0, sb2 / n - mb * mb));
            rowStdSum += Math.max(dr, Math.max(dg, db));
            rows++;
        }
        return rows > 0 ? (rowStdSum / rows) : 1e9;
    }

    private static float[] stripMedianRgb(int[] pixels, int w, int h, int y0, int y1, int x0, int x1) {
        y0 = clamp(y0, 0, h - 1);
        y1 = clamp(y1, y0 + 1, h);
        x0 = clamp(x0, 0, w - 1);
        x1 = clamp(x1, x0 + 1, w);
        int[] histR = new int[256];
        int[] histG = new int[256];
        int[] histB = new int[256];
        int count = 0;
        for (int y = y0; y < y1; y += 2) {
            int off = y * w;
            for (int x = x0; x < x1; x += 2) {
                int p = pixels[off + x];
                histR[(p >> 16) & 0xFF]++;
                histG[(p >> 8) & 0xFF]++;
                histB[p & 0xFF]++;
                count++;
            }
        }
        if (count == 0) return new float[] {0f, 0f, 0f};
        return new float[] {
            histogramMedian(histR, count),
            histogramMedian(histG, count),
            histogramMedian(histB, count)
        };
    }

    private static float histogramMedian(int[] hist, int total) {
        int half = total / 2;
        int acc = 0;
        for (int i = 0; i < 256; i++) {
            acc += hist[i];
            if (acc >= half) return i;
        }
        return 128f;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
