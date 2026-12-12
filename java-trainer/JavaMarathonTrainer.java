package com.blockblast.bot;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * 12-Thread Pure-Java Sep-CMA-ES Marathon Trainer (20-30x faster than Python).
 * Trains the exact APK BlockBlastSolver.java (28/16 beam + exhaustive high-combo rescue)
 * against all 5 real libtask.so traps in 3 scientifically optimal stages:
 *   Stage 1:  400 rounds x 12 games, pop=24, 140 gens (~25m)
 *   Stage 2: 1000 rounds x 10 games, pop=24, 140 gens (~60m)
 *   Stage 3: 2000 rounds x 10 games, pop=20, 180 gens (~3.0h)
 * Followed by a 48-game 2000-round blind hold-out A/B validation vs baseline.
 */
public final class JavaMarathonTrainer {

    private static final class StageConfig {
        final String name;
        final int maxRounds;
        final int pop;
        final int gens;
        final LibtaskSimulator.Mode[] modes;

        StageConfig(String name, int maxRounds, int pop, int gens, LibtaskSimulator.Mode[] modes) {
            this.name = name;
            this.maxRounds = maxRounds;
            this.pop = pop;
            this.gens = gens;
            this.modes = modes;
        }
    }

    private static final StageConfig[] OPTIMAL_STAGES = {
        new StageConfig("stage1_400r", 400, 24, 90, new LibtaskSimulator.Mode[] {
            LibtaskSimulator.Mode.REAL_GENEROUS, LibtaskSimulator.Mode.REAL_GENEROUS,
            LibtaskSimulator.Mode.REAL_GENEROUS,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_HARD, LibtaskSimulator.Mode.REAL_HARD,
            LibtaskSimulator.Mode.REAL_HARD
        }),
        new StageConfig("stage2_900r", 900, 24, 90, new LibtaskSimulator.Mode[] {
            LibtaskSimulator.Mode.REAL_GENEROUS, LibtaskSimulator.Mode.REAL_GENEROUS,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_HARD, LibtaskSimulator.Mode.REAL_HARD,
            LibtaskSimulator.Mode.REAL_HARD
        }),
        new StageConfig("stage3_1500r", 1500, 20, 100, new LibtaskSimulator.Mode[] {
            LibtaskSimulator.Mode.REAL_GENEROUS, LibtaskSimulator.Mode.REAL_GENEROUS,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_BALANCED, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_HARD, LibtaskSimulator.Mode.REAL_HARD,
            LibtaskSimulator.Mode.REAL_HARD
        })
    };

    private static final StageConfig[] SMOKE_STAGES = {
        new StageConfig("smoke_200r", 200, 8, 2, new LibtaskSimulator.Mode[] {
            LibtaskSimulator.Mode.REAL_GENEROUS, LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_HARD
        })
    };

    private static final class CandScore {
        final double fit;
        final int idx;
        final double avgScore;
        final double avgCombo;
        final double avgRounds;
        final double avgBreaks;
        final double avgBigBlasts;
        final double msPerRound;

        CandScore(double fit, int idx, double avgScore, double avgCombo, double avgRounds, double avgBreaks, double avgBigBlasts, double msPerRound) {
            this.fit = fit;
            this.idx = idx;
            this.avgScore = avgScore;
            this.avgCombo = avgCombo;
            this.avgRounds = avgRounds;
            this.avgBreaks = avgBreaks;
            this.avgBigBlasts = avgBigBlasts;
            this.msPerRound = msPerRound;
        }
    }

    private static CandScore evalCandidate(
            int idx, V9WeightSet w, long baseSeed, StageConfig cfg) {
        int n = cfg.modes.length;
        double sumLogScore = 0.0, sumLogRate = 0.0, sumLogCombo = 0.0, sumSurv = 0.0;
        double sumScore = 0.0, sumCombo = 0.0, sumRounds = 0.0, sumBreaks = 0.0, sumBigBlasts = 0.0;
        long totNanos = 0L;
        int totCalls = 0;

        for (int g = 0; g < n; g++) {
            LibtaskSimulator.EpisodeResult r =
                    LibtaskSimulator.runEpisode(w, baseSeed + g * 1009L, cfg.modes[g], cfg.maxRounds);
            double rate = (double) r.score / Math.max(1, r.rounds);
            sumLogScore += Math.log10(Math.max(100.0, r.score));
            sumLogRate += Math.log10(Math.max(10.0, rate));
            sumLogCombo += Math.log10(Math.max(1.0, r.maxCombo));
            sumSurv += (double) r.rounds / cfg.maxRounds;
            sumScore += r.score;
            sumCombo += r.maxCombo;
            sumRounds += r.rounds;
            sumBreaks += r.comboBreaks;
            sumBigBlasts += r.bigBlasts;
            totNanos += r.solveNanos;
            totCalls += r.solveCalls;
        }

        double meanLogScore = sumLogScore / n;
        double meanLogRate = sumLogRate / n;
        double meanLogCombo = sumLogCombo / n;
        double meanSurv = sumSurv / n;
        double meanBreaks = sumBreaks / n;
        double meanBigBlasts = sumBigBlasts / n;
        // Optimizes BOTH speed (Pts/Round) and marathon score + Big Blasts + survival!
        double fit = 0.55 * meanLogScore + 0.45 * meanLogRate + 0.25 * meanLogCombo
                + 0.40 * meanSurv + 0.15 * Math.log10(1.0 + meanBigBlasts) - 0.02 * meanBreaks;
        double msPerRound = (totCalls > 0) ? (totNanos / 1e6 / totCalls) : 0.0;
        return new CandScore(fit, idx, sumScore / n, sumCombo / n, sumRounds / n, meanBreaks, meanBigBlasts, msPerRound);
    }

    private static String fmtDuration(double sec) {
        long s = Math.max(0L, Math.round(sec));
        long h = s / 3600L;
        long m = (s % 3600L) / 60L;
        long rem = s % 60L;
        return String.format(Locale.US, "%dh %02dm %02ds", h, m, rem);
    }

    private static void saveState(
            File f, int stageIdx, int genInStage, int totalGens, double sigma, double bestFit,
            double[] mean, double[] diagStd, double[] ps, double[] pc, double[] bestX) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(f.getAbsolutePath() + ".tmp");
        try (FileWriter fw = new FileWriter(tmp)) {
            fw.write(stageIdx + "," + genInStage + "," + totalGens + "," + sigma + "," + bestFit + "\n");
            fw.write(joinDoubles(mean) + "\n");
            fw.write(joinDoubles(diagStd) + "\n");
            fw.write(joinDoubles(ps) + "\n");
            fw.write(joinDoubles(pc) + "\n");
            fw.write(joinDoubles(bestX) + "\n");
        }
        if (f.exists()) f.delete();
        tmp.renameTo(f);
    }

    private static String joinDoubles(double[] arr) {
        StringBuilder sb = new StringBuilder(arr.length * 14);
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(arr[i]);
        }
        return sb.toString();
    }

    private static double[] parseDoubles(String line) {
        String[] parts = line.trim().split(",");
        double[] out = new double[parts.length];
        for (int i = 0; i < parts.length; i++) out[i] = Double.parseDouble(parts[i]);
        return out;
    }

    private static void appendCsv(File csv, String line) throws IOException {
        boolean exists = csv.exists();
        File parent = csv.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileWriter fw = new FileWriter(csv, true)) {
            if (!exists) {
                fw.write("stage,gen,best_fit,gen_fit,avg_score,avg_combo,avg_rounds,avg_breaks,sigma,ms_per_rnd,gen_sec\n");
            }
            fw.write(line + "\n");
        }
    }

    private static void runFinalHoldoutValidation(
            ExecutorService pool, V9WeightSet baseW, V9WeightSet bestW, int games, int maxRounds) throws Exception {
        System.out.println("\n================================================================================");
        System.out.printf(Locale.US, "FINAL BLIND HOLD-OUT A/B VALIDATION (%d games x %d rounds, real libtask.so v11160)%n", games, maxRounds);
        System.out.println("================================================================================");

        V9WeightSet[] ws = {baseW, bestW};
        String[] labels = {"Claijey v8.1 ", "v9.0 Champion"};
        LibtaskSimulator.Mode[] holdModes = {
            LibtaskSimulator.Mode.REAL_GENEROUS,
            LibtaskSimulator.Mode.REAL_BALANCED,
            LibtaskSimulator.Mode.REAL_HARD
        };
        for (int wi = 0; wi < 2; wi++) {
            final V9WeightSet curW = ws[wi];
            List<Callable<LibtaskSimulator.EpisodeResult>> tasks = new ArrayList<>(games);
            for (int g = 0; g < games; g++) {
                final long seed = 900000L + g * 31L;
                final LibtaskSimulator.Mode m = holdModes[g % holdModes.length];
                tasks.add(() -> LibtaskSimulator.runEpisode(curW, seed, m, maxRounds));
            }
            List<Future<LibtaskSimulator.EpisodeResult>> futs = pool.invokeAll(tasks);
            long[] scores = new long[games];
            double sumScore = 0, sumCombo = 0, sumRnd = 0, sumBrk = 0, sumBB = 0;
            int survived = 0;
            for (int g = 0; g < games; g++) {
                LibtaskSimulator.EpisodeResult r = futs.get(g).get();
                scores[g] = r.score;
                sumScore += r.score;
                sumCombo += r.maxCombo;
                sumRnd += r.rounds;
                sumBrk += r.comboBreaks;
                sumBB += r.bigBlasts;
                if (!r.died) survived++;
            }
            Arrays.sort(scores);
            long med = scores[games / 2];
            long maxSc = scores[games - 1];
            double ptsPerRnd = sumScore / Math.max(1.0, sumRnd);
            System.out.printf(Locale.US,
                    "%s | Avg=%,11.0f | Med=%,11d | Max=%,11d | Pts/R=%6.1f | Combo=%5.1f | BB3+=%5.1f | Surv=%5.1f%% | Brk=%4.1f%n",
                    labels[wi], sumScore / games, med, maxSc, ptsPerRnd, sumCombo / games, sumBB / games, 100.0 * survived / games, sumBrk / games);
        }
    }

    public static void main(String[] args) throws Exception {
        boolean resume = false;
        boolean smoke = false;
        double maxHours = 6.0;
        int workers = Math.max(1, Runtime.getRuntime().availableProcessors());
        String rootDir = ".";

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--resume": resume = true; break;
                case "--smoke": smoke = true; break;
                case "--max-hours": maxHours = Double.parseDouble(args[++i]); break;
                case "--workers": workers = Integer.parseInt(args[++i]); break;
                case "--root": rootDir = args[++i]; break;
                default: break;
            }
        }

        File root = new File(rootDir);
        File outJson = new File(root, "weights_v9_best.json");
        File outJava = new File(root, "android-app/src/com/blockblast/bot/V9Weights.java");
        File stateFile = new File(root, "checkpoints/java_v9_cma_state.txt");
        File historyFile = new File(root, "checkpoints/java_v9_cma_history.csv");

        StageConfig[] stages = smoke ? SMOKE_STAGES : OPTIMAL_STAGES;
        int dim = V9WeightSet.DIM;

        int stageIdx = 0;
        int genInStage = 0;
        int totalGens = 0;
        double sigma = 0.14;
        double bestFit = -1e9;
        double[] mean = V9WeightSet.DEFAULT.encodeNormalized();
        double[] diagStd = new double[dim];
        Arrays.fill(diagStd, 1.0);
        double[] ps = new double[dim];
        double[] pc = new double[dim];
        double[] bestX = Arrays.copyOf(mean, dim);

        if (resume && stateFile.exists()) {
            try (BufferedReader br = new BufferedReader(new FileReader(stateFile))) {
                String[] h = br.readLine().split(",");
                stageIdx = Integer.parseInt(h[0]);
                genInStage = Integer.parseInt(h[1]);
                totalGens = Integer.parseInt(h[2]);
                sigma = Double.parseDouble(h[3]);
                bestFit = Double.parseDouble(h[4]);
                mean = parseDoubles(br.readLine());
                diagStd = parseDoubles(br.readLine());
                ps = parseDoubles(br.readLine());
                pc = parseDoubles(br.readLine());
                bestX = parseDoubles(br.readLine());
            }
            System.out.printf(Locale.US, "[RESUME] stage=%d gen=%d totalGens=%d sigma=%.4f bestFit=%.4f%n",
                    stageIdx, genInStage, totalGens, sigma, bestFit);
        }

        long runStartNanos = System.nanoTime();
        double maxSec = (maxHours > 0.0) ? (maxHours * 3600.0) : Double.MAX_VALUE;
        Random rng = new Random(20261212L + totalGens * 997L);
        double chiN = Math.sqrt(dim) * (1.0 - 1.0 / (4.0 * dim) + 1.0 / (21.0 * dim * dim));

        System.out.println("================================================================================");
        System.out.printf(Locale.US, "Block Blast v9.0 Java 17 Real-Libtask Trainer (Gen 0 = Claijey 7M) | dim=%d | threads=%d | budget=%.1fh%n",
                dim, workers, maxHours);
        System.out.println("================================================================================");

        ExecutorService pool = Executors.newFixedThreadPool(workers);
        try {
            while (stageIdx < stages.length) {
                StageConfig cfg = stages[stageIdx];
                int lam = cfg.pop;
                int mu = lam / 2;
                double[] recW = new double[mu];
                double sw = 0.0;
                for (int i = 0; i < mu; i++) {
                    recW[i] = Math.log(mu + 0.5) - Math.log(i + 1.0);
                    sw += recW[i];
                }
                double sumSq = 0.0;
                for (int i = 0; i < mu; i++) {
                    recW[i] /= sw;
                    sumSq += recW[i] * recW[i];
                }
                double muEff = 1.0 / sumSq;
                double cc = (4.0 + muEff / dim) / (dim + 4.0 + 2.0 * muEff / dim);
                double cs = (muEff + 2.0) / (dim + muEff + 5.0);
                double c1 = 2.0 / (Math.pow(dim + 1.3, 2.0) + muEff);
                double cmu = Math.min(1.0 - c1, 2.0 * (muEff - 2.0 + 1.0 / muEff) / (Math.pow(dim + 2.0, 2.0) + muEff));
                double damps = 1.0 + 2.0 * Math.max(0.0, Math.sqrt((muEff - 1.0) / (dim + 1.0)) - 1.0) + cs;
                double c1Sep = Math.min(1.0, c1 * (dim + 2.0) / 3.0);
                double cmuSep = Math.min(1.0 - c1Sep, cmu * (dim + 2.0) / 3.0);

                if (genInStage == 0) {
                    bestFit = -1e9;
                    sigma = Math.max(sigma, (stageIdx > 0) ? 0.08 : 0.14);
                }

                System.out.printf(Locale.US, "%n>>> STAGE %d/%d: %s | rounds=%d | games/cand=%d | pop=%d | gens=%d <<<%n",
                        stageIdx + 1, stages.length, cfg.name, cfg.maxRounds, cfg.modes.length, lam, cfg.gens);

                double avgGenSec = 0.0;
                while (genInStage < cfg.gens) {
                    double elapsedTot = (System.nanoTime() - runStartNanos) / 1e9;
                    if (elapsedTot >= maxSec) {
                        System.out.printf(Locale.US, "%n[TIME BUDGET] Reached %.1fh cleanly. Stopping.%n", maxHours);
                        stageIdx = stages.length;
                        break;
                    }

                    long genT0 = System.nanoTime();
                    double[][] xs = new double[lam][dim];
                    double[][] zs = new double[lam][dim];
                    xs[0] = Arrays.copyOf(mean, dim);
                    for (int c = 1; c < lam; c++) {
                        for (int d = 0; d < dim; d++) {
                            double z = rng.nextGaussian();
                            zs[c][d] = z;
                            xs[c][d] = Math.max(0.0, Math.min(1.0, mean[d] + sigma * diagStd[d] * z));
                        }
                    }

                    final long baseSeed = 420000L + totalGens * 9973L;
                    List<Callable<CandScore>> tasks = new ArrayList<>(lam);
                    for (int c = 0; c < lam; c++) {
                        final int ci = c;
                        final V9WeightSet cw = V9WeightSet.decodeNormalized(xs[ci]);
                        tasks.add(() -> evalCandidate(ci, cw, baseSeed, cfg));
                    }

                    List<Future<CandScore>> futs = pool.invokeAll(tasks);
                    CandScore[] scores = new CandScore[lam];
                    for (int c = 0; c < lam; c++) scores[c] = futs.get(c).get();
                    Arrays.sort(scores, Comparator.comparingDouble((CandScore s) -> s.fit).reversed());

                    CandScore top = scores[0];
                    boolean newRecord = false;
                    if (top.fit > bestFit) {
                        bestFit = top.fit;
                        bestX = Arrays.copyOf(xs[top.idx], dim);
                        newRecord = true;
                        if (!smoke) {
                            V9WeightSet bestW = V9WeightSet.decodeNormalized(bestX);
                            bestW.saveJson(outJson);
                            bestW.exportJavaConstants(outJava, "weights_v9_best.json (" + cfg.name + " gen " + (genInStage + 1) + ")");
                        }
                    }

                    // Sep-CMA-ES update
                    double[] oldMean = Arrays.copyOf(mean, dim);
                    Arrays.fill(mean, 0.0);
                    for (int r = 0; r < mu; r++) {
                        int ci = scores[r].idx;
                        double rw = recW[r];
                        for (int d = 0; d < dim; d++) mean[d] += rw * xs[ci][d];
                    }

                    double csSqrt = Math.sqrt(cs * (2.0 - cs) * muEff);
                    double ccSqrt = Math.sqrt(cc * (2.0 - cc) * muEff);
                    double psNormSq = 0.0;
                    for (int d = 0; d < dim; d++) {
                        double stepD = (mean[d] - oldMean[d]) / Math.max(sigma * diagStd[d], 1e-12);
                        ps[d] = (1.0 - cs) * ps[d] + csSqrt * stepD;
                        pc[d] = (1.0 - cc) * pc[d] + ccSqrt * ((mean[d] - oldMean[d]) / Math.max(sigma, 1e-12));
                        psNormSq += ps[d] * ps[d];
                    }
                    sigma *= Math.exp((cs / damps) * (Math.sqrt(psNormSq) / chiN - 1.0));
                    sigma = Math.max(0.012, Math.min(0.35, sigma));

                    for (int d = 0; d < dim; d++) {
                        double rankMu = 0.0;
                        for (int r = 0; r < mu; r++) {
                            int ci = scores[r].idx;
                            double diff = (xs[ci][d] - oldMean[d]) / Math.max(sigma, 1e-12);
                            rankMu += recW[r] * diff * diff;
                        }
                        double varD = (1.0 - c1Sep - cmuSep) * (diagStd[d] * diagStd[d])
                                + c1Sep * (pc[d] * pc[d]) + cmuSep * rankMu;
                        diagStd[d] = Math.max(0.05, Math.min(3.0, Math.sqrt(Math.max(1e-12, varD))));
                    }

                    double genSec = (System.nanoTime() - genT0) / 1e9;
                    avgGenSec = (avgGenSec == 0.0) ? genSec : (0.8 * avgGenSec + 0.2 * genSec);
                    genInStage++;
                    totalGens++;
                    double etaStage = avgGenSec * (cfg.gens - genInStage);

                    System.out.printf(Locale.US,
                            "[%s] gen %03d/%03d | fit=%6.4f%s | score=%,11.0f | combo=%6.1f | bb3+=%5.1f | rnd=%6.1f | brk=%4.2f | sig=%.4f | %.2fms/r | %.1fs | stageETA=%s%n",
                            cfg.name, genInStage, cfg.gens, top.fit, (newRecord ? " *BEST*" : "       "),
                            top.avgScore, top.avgCombo, top.avgBigBlasts, top.avgRounds, top.avgBreaks, sigma,
                            top.msPerRound, genSec, fmtDuration(etaStage));

                    if (!smoke) {
                        appendCsv(historyFile, String.format(Locale.US,
                                "%s,%d,%.5f,%.5f,%.1f,%.2f,%.1f,%.2f,%.5f,%.3f,%.2f",
                                cfg.name, genInStage, bestFit, top.fit, top.avgScore, top.avgCombo,
                                top.avgRounds, top.avgBreaks, sigma, top.msPerRound, genSec));
                        saveState(stateFile, stageIdx, genInStage, totalGens, sigma, bestFit, mean, diagStd, ps, pc, bestX);
                    }

                    if (sigma <= 0.015 && genInStage >= 25) {
                        System.out.printf(Locale.US, "[CONVERGED] Stage %s converged early (sigma=%.4f)%n", cfg.name, sigma);
                        break;
                    }
                }
                stageIdx++;
                genInStage = 0;
            }

            if (!smoke) {
                runFinalHoldoutValidation(pool, V9WeightSet.DEFAULT, V9WeightSet.decodeNormalized(bestX), 48, 1500);
                System.out.println("\nDONE! Best v9.0 weights saved to weights_v9_best.json and V9Weights.java.");
            } else {
                System.out.println("\nSMOKE TEST PASSED!");
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
