package com.blockblast.bot;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-Java multi-palette, resolution-independent Block Blast vision engine.
 * Combines:
 * - Dynamic DeviceCalibration geometry (portrait phones & landscape tablets)
 * - Dark/navy, pastel, and vertical-gradient theme support
 * - Monochrome fever-board protection (wide-std + luminance filter)
 * - Canonical 62-shape validation (libtask.so) + scaled diagonal seam merge
 */
public final class BoardVision {

    public enum ScreenState {
        GAMEPLAY,
        DARK_OR_LOCKED,
        OVERLAY_OR_MENU
    }

    public static final class BoardReadResult {
        public final long board;
        public final int contaminatedCells;
        public final int flatCount;
        public final double maxInnerStd;

        public BoardReadResult(long board, int contaminatedCells, int flatCount, double maxInnerStd) {
            this.board = board;
            this.contaminatedCells = contaminatedCells;
            this.flatCount = flatCount;
            this.maxInnerStd = maxInnerStd;
        }
    }

    private static final Set<Integer> VALID_SHAPE_SIGNATURES = new HashSet<>(64);

    static {
        int[][] sigs = {
            {1, 1, 1, 4}, {1, 2, 2, 6}, {2, 1, 2, 6}, {1, 3, 3, 8}, {3, 1, 3, 8},
            {2, 2, 2, 8}, {2, 2, 3, 8}, {3, 3, 3, 12},
            {2, 2, 4, 8}, {1, 4, 4, 10}, {4, 1, 4, 10}, {2, 3, 4, 10}, {3, 2, 4, 10},
            {1, 5, 5, 12}, {5, 1, 5, 12}, {2, 3, 5, 12}, {3, 2, 5, 12}, {3, 3, 5, 12},
            {2, 3, 6, 10}, {3, 2, 6, 10}, {3, 3, 9, 12},
            {5, 2, 10, 14}, {2, 5, 10, 14}, {4, 2, 8, 12}, {2, 4, 8, 12},
            {5, 3, 15, 16}, {3, 5, 15, 16}, {4, 3, 12, 14}, {3, 4, 12, 14},
            {5, 4, 20, 18}, {4, 5, 20, 18}, {5, 5, 25, 20},
        };
        for (int[] s : sigs) {
            VALID_SHAPE_SIGNATURES.add(packSig(s[0], s[1], s[2], s[3]));
        }
    }

    private BoardVision() {}

    private static int packSig(int h, int w, int ncells, int perim) {
        return (h << 24) | (w << 16) | (ncells << 8) | perim;
    }

    public static boolean isValidBlockShape(int[][] normCells, int h, int w) {
        if (normCells == null || normCells.length == 0 || h <= 0 || w <= 0 || h > 5 || w > 5) {
            return false;
        }
        int n = normCells.length;
        boolean[][] grid = new boolean[h][w];
        int rowMask = 0;
        int colMask = 0;
        for (int[] c : normCells) {
            int r = c[0], col = c[1];
            if (r < 0 || r >= h || col < 0 || col >= w || grid[r][col]) return false;
            grid[r][col] = true;
            rowMask |= (1 << r);
            colMask |= (1 << col);
        }
        if (Integer.bitCount(rowMask) != h || Integer.bitCount(colMask) != w) return false;

        int perim = 0;
        for (int[] c : normCells) {
            int r = c[0], col = c[1];
            perim += 4;
            if (r + 1 < h && grid[r + 1][col]) perim -= 2;
            if (col + 1 < w && grid[r][col + 1]) perim -= 2;
        }
        if (!VALID_SHAPE_SIGNATURES.contains(packSig(h, w, n, perim))) return false;

        // Must be a single 8-connected component (supports orthogonal + diagonal shapes)
        boolean[][] vis = new boolean[h][w];
        ArrayDeque<int[]> q = new ArrayDeque<>();
        int sr = normCells[0][0], sc = normCells[0][1];
        vis[sr][sc] = true;
        q.add(new int[] {sr, sc});
        int seen = 0;
        while (!q.isEmpty()) {
            int[] cur = q.poll();
            seen++;
            for (int dr = -1; dr <= 1; dr++) {
                for (int dc = -1; dc <= 1; dc++) {
                    if (dr == 0 && dc == 0) continue;
                    int nr = cur[0] + dr, nc = cur[1] + dc;
                    if (nr >= 0 && nr < h && nc >= 0 && nc < w && grid[nr][nc] && !vis[nr][nc]) {
                        vis[nr][nc] = true;
                        q.add(new int[] {nr, nc});
                    }
                }
            }
        }
        return seen == n;
    }

    /** Multi-palette gameplay visibility check using calibrated background strips. */
    public static boolean isBoardVisible(int[] pixels, int w, int h, DeviceCalibration cal) {
        if (pixels == null || cal == null || w != cal.screenW || h != cal.screenH) return false;
        int n = cal.bgRegions.length;
        if (n == 0) return false;

        double[] means = new double[n];
        double maxChannelMean = 0.0;
        int cleanRegions = 0;

        for (int i = 0; i < n; i++) {
            int y0 = cal.bgRegions[i][0], y1 = cal.bgRegions[i][1];
            int x0 = cal.bgRegions[i][2], x1 = cal.bgRegions[i][3];
            if (y0 < 0 || x0 < 0 || y1 > h || x1 > w || y1 <= y0 || x1 <= x0) continue;

            double rowStdSum = 0.0;
            int rowCnt = 0;
            double tr = 0, tg = 0, tb = 0, tr2 = 0, tg2 = 0, tb2 = 0;
            int total = 0;

            for (int y = y0; y < y1; y += 2) {
                int off = y * w;
                double sr = 0, sg = 0, sb = 0, sr2 = 0, sg2 = 0, sb2 = 0;
                int rw = x1 - x0;
                for (int x = x0; x < x1; x++) {
                    int p = pixels[off + x];
                    int r = (p >> 16) & 0xFF;
                    int g = (p >> 8) & 0xFF;
                    int b = p & 0xFF;
                    sr += r; sg += g; sb += b;
                    sr2 += r * r; sg2 += g * g; sb2 += b * b;
                }
                double mr = sr / rw, mg = sg / rw, mb = sb / rw;
                double dr = Math.sqrt(Math.max(0.0, sr2 / rw - mr * mr));
                double dg = Math.sqrt(Math.max(0.0, sg2 / rw - mg * mg));
                double db = Math.sqrt(Math.max(0.0, sb2 / rw - mb * mb));
                rowStdSum += Math.max(dr, Math.max(dg, db));
                rowCnt++;
                tr += sr; tg += sg; tb += sb;
                tr2 += sr2; tg2 += sg2; tb2 += sb2;
                total += rw;
            }
            if (rowCnt == 0 || total == 0) continue;
            double avgRowStd = rowStdSum / rowCnt;
            double mr = tr / total, mg = tg / total, mb = tb / total;
            double totStd = Math.max(
                    Math.sqrt(Math.max(0.0, tr2 / total - mr * mr)),
                    Math.max(
                            Math.sqrt(Math.max(0.0, tg2 / total - mg * mg)),
                            Math.sqrt(Math.max(0.0, tb2 / total - mb * mb))));
            if (avgRowStd <= 20.0 && totStd <= 55.0) {
                means[cleanRegions] = (mr + mg + mb) / 3.0;
                maxChannelMean = Math.max(maxChannelMean, Math.max(mr, Math.max(mg, mb)));
                cleanRegions++;
            }
        }

        // At least half the background strips must be clean (tolerates floating popup over one side)
        int minRequired = Math.max(1, (n + 1) / 2);
        if (cleanRegions < minRequired) return false;
        if (maxChannelMean < 10.0) return false;

        double minM = means[0], maxM = means[0];
        for (int i = 1; i < cleanRegions; i++) {
            if (means[i] < minM) minM = means[i];
            if (means[i] > maxM) maxM = means[i];
        }
        return (maxM - minM) <= 95.0;
    }

    public static ScreenState classifyScreen(int[] pixels, int w, int h, DeviceCalibration cal) {
        if (isBoardVisible(pixels, w, h, cal)) return ScreenState.GAMEPLAY;
        double sum = 0.0;
        int cnt = 0;
        for (int y = 0; y < h; y += 16) {
            int off = y * w;
            for (int x = 0; x < w; x += 16) {
                int p = pixels[off + x];
                sum += (((p >> 16) & 0xFF) + ((p >> 8) & 0xFF) + (p & 0xFF)) / 3.0;
                cnt++;
            }
        }
        if (cnt > 0 && (sum / cnt) < 35.0) return ScreenState.DARK_OR_LOCKED;
        return ScreenState.OVERLAY_OR_MENU;
    }

    /**
     * Resolution-scaled, monochrome-fever-safe, palette-agnostic 8x8 board reader
     * with Claijey's 4-quadrant coverage & contaminatedCells floating-text/particle filter.
     */
    public static BoardReadResult readBoardDetailed(int[] pixels, int w, int h, DeviceCalibration cal) {
        double cs = cal.cellSize;
        int midR = Math.max(4, (int) Math.round(cs * 0.113));
        int innerR = Math.max(6, (int) Math.round(cs * 0.18));
        int quadR = Math.max(8, (int) Math.round(cs * 0.24));
        int bevUp = Math.max(6, (int) Math.round(cs * 0.151));
        int bevDn = Math.max(12, (int) Math.round(cs * 0.317));
        int bevX = Math.max(8, (int) Math.round(cs * 0.226));
        int wideR = Math.max(12, (int) Math.round(cs * 0.45));

        float[] midRVal = new float[64];
        float[] midGVal = new float[64];
        float[] midBVal = new float[64];
        float[] innerStd = new float[64];
        float[] bevelStd = new float[64];
        float[] wideStd = new float[64];
        double maxInnerStd = 0.0;

        for (int r = 0; r < 8; r++) {
            int ry = cal.rowY[r];
            for (int c = 0; c < 8; c++) {
                int cx = cal.colX[c];
                int idx = r * 8 + c;

                int y0 = Math.max(0, ry - midR), y1 = Math.min(h, ry + midR);
                int x0 = Math.max(0, cx - midR), x1 = Math.min(w, cx + midR);
                double sr = 0, sg = 0, sb = 0;
                int cnt = 0;
                for (int y = y0; y < y1; y++) {
                    int off = y * w;
                    for (int x = x0; x < x1; x++) {
                        int p = pixels[off + x];
                        sr += (p >> 16) & 0xFF;
                        sg += (p >> 8) & 0xFF;
                        sb += p & 0xFF;
                        cnt++;
                    }
                }
                midRVal[idx] = (float) (sr / Math.max(1, cnt));
                midGVal[idx] = (float) (sg / Math.max(1, cnt));
                midBVal[idx] = (float) (sb / Math.max(1, cnt));

                innerStd[idx] = patchRgbStdSum(pixels, w, h, ry - innerR, ry + innerR, cx - innerR, cx + innerR);
                if (innerStd[idx] > maxInnerStd) maxInnerStd = innerStd[idx];
                bevelStd[idx] = patchRgbStdSum(pixels, w, h, ry - bevUp, ry + bevDn, cx - bevX, cx + bevX);
                wideStd[idx] = patchRgbStdSum(pixels, w, h, ry - wideR, ry + wideR, cx - wideR, cx + wideR);
            }
        }

        int[] cands = new int[64];
        int candCnt = 0;
        for (int i = 0; i < 64; i++) {
            if (bevelStd[i] < 15.0f && innerStd[i] < 14.0f) cands[candCnt++] = i;
        }
        if (candCnt == 0) {
            for (int i = 0; i < 64; i++) {
                if (bevelStd[i] < 26.0f && innerStd[i] < 22.0f) cands[candCnt++] = i;
            }
        }

        int contaminatedCells = 0;
        if (candCnt > 0) {
            float minWide = Float.MAX_VALUE;
            for (int i = 0; i < candCnt; i++) {
                if (wideStd[cands[i]] < minWide) minWide = wideStd[cands[i]];
            }
            int[] clean = new int[candCnt];
            int cleanCnt = 0;
            for (int i = 0; i < candCnt; i++) {
                if (wideStd[cands[i]] <= minWide + 25.0f) clean[cleanCnt++] = cands[i];
            }
            if (cleanCnt == 0) {
                clean = cands;
                cleanCnt = candCnt;
            }

            float minLuma = Float.MAX_VALUE, maxLuma = -Float.MAX_VALUE;
            for (int i = 0; i < cleanCnt; i++) {
                int idx = clean[i];
                float luma = (midRVal[idx] + midGVal[idx] + midBVal[idx]) / 3.0f;
                if (luma < minLuma) minLuma = luma;
                if (luma > maxLuma) maxLuma = luma;
            }
            if ((maxLuma - minLuma) > 30.0f) {
                int[] dark = new int[cleanCnt];
                int darkCnt = 0;
                for (int i = 0; i < cleanCnt; i++) {
                    int idx = clean[i];
                    float luma = (midRVal[idx] + midGVal[idx] + midBVal[idx]) / 3.0f;
                    if (luma <= minLuma + 22.0f) dark[darkCnt++] = idx;
                }
                if (darkCnt > 0) {
                    clean = dark;
                    cleanCnt = darkCnt;
                }
            }

            float[] rs = new float[cleanCnt];
            float[] gs = new float[cleanCnt];
            float[] bs = new float[cleanCnt];
            for (int i = 0; i < cleanCnt; i++) {
                rs[i] = midRVal[clean[i]];
                gs[i] = midGVal[clean[i]];
                bs[i] = midBVal[clean[i]];
            }
            Arrays.sort(rs);
            Arrays.sort(gs);
            Arrays.sort(bs);
            float emptyR = rs[cleanCnt / 2];
            float emptyG = gs[cleanCnt / 2];
            float emptyB = bs[cleanCnt / 2];

            // 4-quadrant coverage & floating combo-text contamination detection
            long board = 0L;
            long[] qSumR = new long[4];
            long[] qSumG = new long[4];
            long[] qSumB = new long[4];
            int[] qCnt = new int[4];
            for (int r = 0; r < 8; r++) {
                int ry = cal.rowY[r];
                for (int c = 0; c < 8; c++) {
                    int cx = cal.colX[c];
                    int idx = r * 8 + c;
                    Arrays.fill(qSumR, 0L);
                    Arrays.fill(qSumG, 0L);
                    Arrays.fill(qSumB, 0L);
                    Arrays.fill(qCnt, 0);
                    int nonEmptyPx = 0;
                    int totalPx = 0;
                    for (int dy = -quadR; dy < quadR; dy += 2) {
                        int py = ry + dy;
                        if (py < 0 || py >= h) continue;
                        int off = py * w;
                        int qRow = (dy < 0) ? 0 : 2;
                        for (int dx = -quadR; dx < quadR; dx += 2) {
                            int px = cx + dx;
                            if (px < 0 || px >= w) continue;
                            int p = pixels[off + px];
                            int pr = (p >> 16) & 0xFF;
                            int pg = (p >> 8) & 0xFF;
                            int pb = p & 0xFF;
                            float l1 = Math.abs(pr - emptyR) + Math.abs(pg - emptyG) + Math.abs(pb - emptyB);
                            if (l1 > 26.0f) nonEmptyPx++;
                            totalPx++;
                            int qi = qRow + ((dx < 0) ? 0 : 1);
                            qSumR[qi] += pr;
                            qSumG[qi] += pg;
                            qSumB[qi] += pb;
                            qCnt[qi]++;
                        }
                    }
                    double diffCov = (totalPx > 0) ? ((double) nonEmptyPx / totalPx) : 0.0;
                    float meanDiff = Math.abs(midRVal[idx] - emptyR)
                            + Math.abs(midGVal[idx] - emptyG)
                            + Math.abs(midBVal[idx] - emptyB);
                    int nonEmptyQuads = 0;
                    for (int qi = 0; qi < 4; qi++) {
                        if (qCnt[qi] == 0) continue;
                        double qDiff = Math.abs((double) qSumR[qi] / qCnt[qi] - emptyR)
                                + Math.abs((double) qSumG[qi] / qCnt[qi] - emptyG)
                                + Math.abs((double) qSumB[qi] / qCnt[qi] - emptyB);
                        if (qDiff > 24.0) nonEmptyQuads++;
                    }
                    boolean partialOverlay = (diffCov >= 0.10 && diffCov < 0.78);
                    boolean sharpTextOverlay = (innerStd[idx] > 48.0f);
                    if (partialOverlay || sharpTextOverlay) {
                        contaminatedCells++;
                    }
                    boolean highContrastFake = (innerStd[idx] > 55.0f && diffCov < 0.92);
                    if (diffCov >= 0.78 && meanDiff > 24.0f && nonEmptyQuads >= 3 && !highContrastFake) {
                        board |= (1L << idx);
                    }
                }
            }
            return new BoardReadResult(board, contaminatedCells, cleanCnt, maxInnerStd);
        }

        long board = 0L;
        for (int i = 0; i < 64; i++) {
            if (innerStd[i] > 48.0f) contaminatedCells++;
            if (bevelStd[i] >= 15.0f) board |= (1L << i);
        }
        return new BoardReadResult(board, contaminatedCells, 0, maxInnerStd);
    }

    /** Multi-palette, resolution-scaled tray piece detector with 62-shape validation. */
    public static List<BlockBlastSolver.Piece> readTray(
            int[] pixels, int w, int h, DeviceCalibration cal, boolean validateShapes) {
        double tcs = Math.max(16.0, cal.trayCellSize);
        double scale = tcs / 59.0;
        int minSeg = Math.max(5, (int) Math.round(12.0 * scale));
        int mergeGap = Math.max(5, (int) Math.round(18.0 * scale));
        int minPiece = Math.max(10, (int) Math.round(25.0 * scale));
        int patchR = Math.max(4, (int) Math.round(12.0 * scale));
        double wPad = 5.0 * scale;
        double hPad = 12.0 * scale;

        int trayX0 = cal.trayX0, trayX1 = cal.trayX1;
        int trayY0 = cal.trayY0, trayY1 = cal.trayY1;
        int trayW = trayX1 - trayX0;
        int trayH = trayY1 - trayY0;
        if (trayW <= 0 || trayH <= 0) return new ArrayList<>();

        // Pick cleaner tray background side (left vs right) so floating overlay doesn't corrupt bg
        int bgX0 = cal.trayBgLeftX0, bgX1 = cal.trayBgLeftX1;
        double leftStd = patchRgbStdSum(pixels, w, h, trayY0, trayY1, cal.trayBgLeftX0, cal.trayBgLeftX1);
        double rightStd = patchRgbStdSum(pixels, w, h, trayY0, trayY1, cal.trayBgRightX0, cal.trayBgRightX1);
        if (rightStd < leftStd) {
            bgX0 = cal.trayBgRightX0;
            bgX1 = cal.trayBgRightX1;
        }
        int bgW = Math.max(1, bgX1 - bgX0);

        boolean[] isBlock = new boolean[trayH * trayW];
        boolean[] colHas = new boolean[trayW];

        for (int dy = 0; dy < trayH; dy++) {
            int y = trayY0 + dy;
            int rowOff = y * w;
            float bgR = 0, bgG = 0, bgB = 0;
            for (int x = bgX0; x < bgX1; x++) {
                int p = pixels[rowOff + x];
                bgR += (p >> 16) & 0xFF;
                bgG += (p >> 8) & 0xFF;
                bgB += p & 0xFF;
            }
            bgR /= bgW;
            bgG /= bgW;
            bgB /= bgW;
            float divR = Math.max(1.0f, bgR);
            float divG = Math.max(1.0f, bgG);
            float divB = Math.max(1.0f, bgB);

            int blkOff = dy * trayW;
            for (int dx = 0; dx < trayW; dx++) {
                int p = pixels[rowOff + trayX0 + dx];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                float diff = Math.abs(r - bgR) + Math.abs(g - bgG) + Math.abs(b - bgB);
                if (diff > 36.0f) {
                    boolean isShadow = false;
                    if (r < bgR && g < bgG && b < bgB) {
                        float rr = r / divR, rg = g / divG, rb = b / divB;
                        float rMax = Math.max(rr, Math.max(rg, rb));
                        float rMin = Math.min(rr, Math.min(rg, rb));
                        if ((rMax - rMin) < 0.14f && rMin > 0.25f) {
                            isShadow = true;
                        }
                    }
                    if (!isShadow) {
                        isBlock[blkOff + dx] = true;
                        colHas[dx] = true;
                    }
                }
            }
        }

        List<int[]> rawSegs = new ArrayList<>();
        boolean inS = false;
        int start = 0;
        for (int i = 0; i < trayW; i++) {
            if (colHas[i] && !inS) {
                start = i;
                inS = true;
            } else if (!colHas[i] && inS) {
                if (i - start >= minSeg) rawSegs.add(new int[] {start, i - 1});
                inS = false;
            }
        }
        if (inS && trayW - start >= minSeg) rawSegs.add(new int[] {start, trayW - 1});

        List<int[]> merged = new ArrayList<>();
        for (int[] seg : rawSegs) {
            if (!merged.isEmpty() && (seg[0] - merged.get(merged.size() - 1)[1]) <= mergeGap) {
                merged.get(merged.size() - 1)[1] = seg[1];
            } else {
                merged.add(new int[] {seg[0], seg[1]});
            }
        }

        List<BlockBlastSolver.Piece> pieces = new ArrayList<>();
        for (int[] seg : merged) {
            int x0 = seg[0], x1 = seg[1];
            if (x1 - x0 + 1 < minPiece) continue;

            int yMin = Integer.MAX_VALUE, yMax = -1, yCount = 0;
            for (int dy = 0; dy < trayH; dy++) {
                int blkOff = dy * trayW;
                boolean has = false;
                for (int dx = x0; dx <= x1; dx++) {
                    if (isBlock[blkOff + dx]) {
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
            if (yCount < minPiece) continue;

            int y0 = yMin, y1 = yMax;
            int pw = x1 - x0 + 1;
            int ph = y1 - y0 + 1;

            int ncols = Math.max(1, Math.min(5, (int) Math.round((pw - wPad) / tcs)));
            int nrows = Math.max(1, Math.min(5, (int) Math.round((ph - hPad) / tcs)));
            double cx = trayX0 + (x0 + x1) / 2.0;
            double cy = trayY0 + (y0 + y1) / 2.0;

            List<int[]> cellList = new ArrayList<>();
            for (int r = 0; r < nrows; r++) {
                int py = (int) Math.round(y0 + (r + 0.48) * ph / nrows);
                for (int c = 0; c < ncols; c++) {
                    int px = (int) Math.round(x0 + (c + 0.5) * pw / ncols);
                    int py0 = Math.max(0, py - patchR), py1 = Math.min(trayH, py + patchR);
                    int px0 = Math.max(0, px - patchR), px1 = Math.min(trayW, px + patchR);
                    int hit = 0, tot = 0;
                    for (int yy = py0; yy < py1; yy++) {
                        int off = yy * trayW;
                        for (int xx = px0; xx < px1; xx++) {
                            if (isBlock[off + xx]) hit++;
                            tot++;
                        }
                    }
                    if (tot > 0 && ((double) hit / tot) > 0.35) {
                        cellList.add(new int[] {r, c});
                    }
                }
            }
            if (cellList.isEmpty()) continue;

            int minR = Integer.MAX_VALUE, minC = Integer.MAX_VALUE;
            for (int[] c : cellList) {
                if (c[0] < minR) minR = c[0];
                if (c[1] < minC) minC = c[1];
            }
            int[][] norm = new int[cellList.size()][2];
            int maxR = 0, maxC = 0;
            for (int i = 0; i < cellList.size(); i++) {
                int nr = cellList.get(i)[0] - minR;
                int nc = cellList.get(i)[1] - minC;
                norm[i][0] = nr;
                norm[i][1] = nc;
                if (nr > maxR) maxR = nr;
                if (nc > maxC) maxC = nc;
            }
            Arrays.sort(norm, (a, b) -> (a[0] != b[0]) ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
            int nh = maxR + 1, nw = maxC + 1;
            if (validateShapes && !isValidBlockShape(norm, nh, nw)) {
                return new ArrayList<>();
            }
            pieces.add(new BlockBlastSolver.Piece(cx, cy, nh, nw, norm));
        }
        return pieces;
    }

    /** Fast 4x-subsampled Mean Absolute Difference across board + tray ROIs for animation settling. */
    public static double computeRoiMad(int[] a, int[] b, int w, int h, DeviceCalibration cal) {
        if (a == null || b == null || cal == null) return 999.0;
        long diffSum = 0L;
        int samples = 0;
        int[][] rois = {
            {cal.boardRoiY0, cal.boardRoiY1, cal.boardRoiX0, cal.boardRoiX1},
            {cal.trayY0, cal.trayY1, cal.trayX0, cal.trayX1},
        };
        for (int[] roi : rois) {
            int y0 = Math.max(0, roi[0]), y1 = Math.min(h, roi[1]);
            int x0 = Math.max(0, roi[2]), x1 = Math.min(w, roi[3]);
            for (int y = y0; y < y1; y += 4) {
                int off = y * w;
                for (int x = x0; x < x1; x += 4) {
                    int pa = a[off + x];
                    int pb = b[off + x];
                    diffSum += Math.abs(((pa >> 16) & 0xFF) - ((pb >> 16) & 0xFF));
                    diffSum += Math.abs(((pa >> 8) & 0xFF) - ((pb >> 8) & 0xFF));
                    diffSum += Math.abs((pa & 0xFF) - (pb & 0xFF));
                    samples += 3;
                }
            }
        }
        return samples > 0 ? ((double) diffSum / samples) : 0.0;
    }

    private static float patchRgbStdSum(int[] pixels, int w, int h, int y0, int y1, int x0, int x1) {
        y0 = Math.max(0, y0);
        y1 = Math.min(h, y1);
        x0 = Math.max(0, x0);
        x1 = Math.min(w, x1);
        if (y1 <= y0 || x1 <= x0) return 0f;
        double sr = 0, sg = 0, sb = 0, sr2 = 0, sg2 = 0, sb2 = 0;
        int cnt = 0;
        for (int y = y0; y < y1; y += 2) {
            int off = y * w;
            for (int x = x0; x < x1; x += 2) {
                int p = pixels[off + x];
                int r = (p >> 16) & 0xFF;
                int g = (p >> 8) & 0xFF;
                int b = p & 0xFF;
                sr += r; sg += g; sb += b;
                sr2 += r * r; sg2 += g * g; sb2 += b * b;
                cnt++;
            }
        }
        if (cnt == 0) return 0f;
        double mr = sr / cnt, mg = sg / cnt, mb = sb / cnt;
        return (float) (Math.sqrt(Math.max(0.0, sr2 / cnt - mr * mr))
                + Math.sqrt(Math.max(0.0, sg2 / cnt - mg * mg))
                + Math.sqrt(Math.max(0.0, sb2 / cnt - mb * mb)));
    }
}
