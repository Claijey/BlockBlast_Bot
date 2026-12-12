#!/usr/bin/env python3
"""4-Stage Marathon Sep-CMA-ES Trainer against all 5 real libtask.so traps (pure Python, zero deps).

Stages:
  Stage 0:  400 rounds x 6 games, pop=16, 75 gens (~3.0h) — broad exploration
  Stage 1: 1000 rounds x 4 games, pop=16, 60 gens (~4.5h) — long combo & ammo discipline
  Stage 2: 2000 rounds x 4 games, pop=12, 65 gens (~9.0h) — 2K marathon mastery
  Stage 3: 3000 rounds x 3 games, pop=12, 15 gens (~2.5h) — ultra-marathon polish

Features:
  - Trains against all 5 real libtask.so traps (mode='libtask_full') + solvable_realistic + uniform_hard
  - Common Random Numbers (CRN) per generation for low-variance fitness ranking
  - Atomic checkpointing after every generation (checkpoints/cma_v5_state.json) + --resume support
  - Windows anti-sleep (SetThreadExecutionState) so PC never sleeps while training
  - Automatically exports best weights to weights_v5_best.json & SolverWeights.java on completion
"""

from __future__ import annotations

import argparse
import csv
import ctypes
import dataclasses
import json
import math
import os
import random
import statistics
import sys
import time
from concurrent.futures import ProcessPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

import blockblast_bot as bb
import simulator as sim
from tools.export_weights_java import export_java

DIM = len(bb.WEIGHT_FIELD_NAMES)
LOWS = [bb.WEIGHT_BOUNDS[name][0] for name in bb.WEIGHT_FIELD_NAMES]
HIGHS = [bb.WEIGHT_BOUNDS[name][1] for name in bb.WEIGHT_FIELD_NAMES]
SPANS = [max(hi - lo, 1e-12) for lo, hi in zip(LOWS, HIGHS)]

STAGES = [
    {"name": "stage1_400r", "max_rounds": 400, "pop": 16, "gens": 50, "modes": ["libtask_full", "libtask_full", "libtask_full", "libtask_full", "solvable_realistic", "uniform_hard"]},
    {"name": "stage2_1000r", "max_rounds": 1000, "pop": 16, "gens": 45, "modes": ["libtask_full", "libtask_full", "libtask_full", "uniform_hard"]},
    {"name": "stage3_2000r", "max_rounds": 2000, "pop": 12, "gens": 40, "modes": ["libtask_full", "libtask_full", "libtask_full", "solvable_realistic"]},
]


def prevent_windows_sleep(enable: bool) -> None:
    if os.name != "nt":
        return
    try:
        ES_CONTINUOUS = 0x80000000
        ES_SYSTEM_REQUIRED = 0x00000001
        flags = (ES_CONTINUOUS | ES_SYSTEM_REQUIRED) if enable else ES_CONTINUOUS
        ctypes.windll.kernel32.SetThreadExecutionState(flags)
    except Exception:
        pass


def encode(w: bb.EvalWeights) -> list[float]:
    vec = w.to_vector()
    return [max(0.0, min(1.0, (v - lo) / sp)) for v, lo, sp in zip(vec, LOWS, SPANS)]


def decode(x: list[float]) -> bb.EvalWeights:
    vec = [lo + max(0.0, min(1.0, xi)) * sp for xi, lo, sp in zip(x, LOWS, SPANS)]
    return bb.EvalWeights.from_vector(vec)


def _eval_episode_worker(args):
    weights_dict, seed, mode, max_rounds = args
    w = bb.EvalWeights(**weights_dict)
    res = sim.run_episode(weights=w, seed=seed, mode=mode, max_rounds=max_rounds)
    return (res.score, res.rounds_survived, res.max_combo, res.combo_breaks, res.died)


def compute_fitness(ep_results: list[tuple[int, int, int, int, bool]], max_rounds: int) -> tuple[float, float, float, float]:
    scores = [r[0] for r in ep_results]
    rounds = [r[1] for r in ep_results]
    combos = [r[2] for r in ep_results]
    breaks = [r[3] for r in ep_results]
    surv_ratio = statistics.mean(r / max(1, max_rounds) for r in rounds)
    mean_log_score = statistics.mean(math.log10(max(100.0, sc)) for sc in scores)
    mean_log_combo = statistics.mean(math.log10(max(1.0, c)) for c in combos)
    mean_breaks = statistics.mean(breaks)
    # Primary: real libtask.so log-score; strong incentives for long unbroken combo & full survival
    fit = mean_log_score + 0.35 * mean_log_combo + 0.65 * surv_ratio - 0.03 * mean_breaks
    return fit, statistics.mean(scores), statistics.mean(combos), statistics.mean(rounds)


def save_state(path: str, state: dict) -> None:
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + ".tmp"
    with open(tmp, "w", encoding="utf-8") as f:
        json.dump(state, f, indent=2)
    os.replace(tmp, path)


def append_history(path: str, row: list) -> None:
    exists = os.path.isfile(path)
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "a", encoding="utf-8", newline="") as f:
        wr = csv.writer(f)
        if not exists:
            wr.writerow(["stage", "gen", "best_fit", "gen_best_fit", "mean_score", "mean_combo", "mean_rounds", "sigma", "elapsed_s"])
        wr.writerow(row)


def main() -> None:
    parser = argparse.ArgumentParser(description="4-Stage 2K Marathon Sep-CMA-ES Trainer")
    parser.add_argument("--init-weights", default=os.path.join(ROOT, "weights_v4.json"))
    parser.add_argument("--out-weights", default=os.path.join(ROOT, "weights_v5_best.json"))
    parser.add_argument("--state-file", default=os.path.join(ROOT, "checkpoints", "cma_v5_state.json"))
    parser.add_argument("--history-file", default=os.path.join(ROOT, "checkpoints", "cma_v5_history.csv"))
    parser.add_argument("--resume", action="store_true", help="Resume from saved state-file")
    parser.add_argument("--workers", type=int, default=max(1, os.cpu_count() or 4))
    parser.add_argument("--max-hours", type=float, default=12.0, help="Hard wall-clock budget in hours (0 = unlimited)")
    parser.add_argument("--seed", type=int, default=2026)
    args = parser.parse_args()
    run_start_mono = time.monotonic()
    max_seconds = (args.max_hours * 3600.0) if args.max_hours > 0 else 0.0

    if args.resume and os.path.isfile(args.state_file):
        with open(args.state_file, "r", encoding="utf-8") as f:
            st = json.load(f)
        stage_idx = int(st["stage_idx"])
        gen_in_stage = int(st["gen_in_stage"])
        mean = list(st["mean"])
        diag_std = list(st["diag_std"])
        ps = list(st["ps"])
        pc = list(st["pc"])
        sigma = float(st["sigma"])
        best_x = list(st["best_x"])
        best_fit = float(st["best_fit"])
        total_gens = int(st["total_gens"])
        print(f"[RESUME] stage={stage_idx} gen={gen_in_stage} total_gens={total_gens} sigma={sigma:.4f} best_fit={best_fit:.4f}", flush=True)
    else:
        w0 = bb.load_weights(args.init_weights)
        mean = encode(w0)
        diag_std = [1.0] * DIM
        ps = [0.0] * DIM
        pc = [0.0] * DIM
        sigma = 0.14
        best_x = list(mean)
        best_fit = -1e9
        stage_idx = 0
        gen_in_stage = 0
        total_gens = 0
        print(f"[START] Initialized from {args.init_weights} | dim={DIM} | workers={args.workers}", flush=True)

    rng = random.Random(args.seed + total_gens * 97)
    chi_n = math.sqrt(DIM) * (1.0 - 1.0 / (4.0 * DIM) + 1.0 / (21.0 * DIM * DIM))

    prevent_windows_sleep(True)
    try:
        with ProcessPoolExecutor(max_workers=args.workers) as ex:
            while stage_idx < len(STAGES):
                cfg = STAGES[stage_idx]
                lam = cfg["pop"]
                mu = lam // 2
                raw_w = [math.log(mu + 0.5) - math.log(i + 1) for i in range(mu)]
                sw = sum(raw_w)
                rec_w = [rw / sw for rw in raw_w]
                mu_eff = 1.0 / sum(rw * rw for rw in rec_w)
                cc = (4.0 + mu_eff / DIM) / (DIM + 4.0 + 2.0 * mu_eff / DIM)
                cs = (mu_eff + 2.0) / (DIM + mu_eff + 5.0)
                c1 = 2.0 / ((DIM + 1.3) ** 2 + mu_eff)
                cmu = min(1.0 - c1, 2.0 * (mu_eff - 2.0 + 1.0 / mu_eff) / ((DIM + 2.0) ** 2 + mu_eff))
                damps = 1.0 + 2.0 * max(0.0, math.sqrt((mu_eff - 1.0) / (DIM + 1.0)) - 1.0) + cs
                # Sep-CMA-ES learning rate scaling for diagonal covariance
                c1_sep = min(1.0, c1 * (DIM + 2.0) / 3.0)
                cmu_sep = min(1.0 - c1_sep, cmu * (DIM + 2.0) / 3.0)

                print(f"\n=== {cfg['name'].upper()} | rounds={cfg['max_rounds']} | pop={lam} | games={len(cfg['modes'])} | gens={cfg['gens']} ===", flush=True)
                # Reset stage best_fit because round count changed; keep best_x & bump sigma slightly for new horizon
                if gen_in_stage == 0:
                    best_fit = -1e9
                    sigma = max(sigma, 0.08 if stage_idx > 0 else 0.14)

                while gen_in_stage < cfg["gens"]:
                    if max_seconds > 0 and (time.monotonic() - run_start_mono) >= max_seconds:
                        print(f"\n[TIME LIMIT] Reached {args.max_hours:.1f}h budget cleanly. Saving & stopping.", flush=True)
                        stage_idx = len(STAGES)
                        break
                    t0 = time.perf_counter()
                    # Candidate 0 is always current mean (elitism check)
                    xs = [list(mean)]
                    zs = [[0.0] * DIM]
                    for _ in range(lam - 1):
                        z = [rng.gauss(0.0, 1.0) for _ in range(DIM)]
                        x = [max(0.0, min(1.0, mean[d] + sigma * diag_std[d] * z[d])) for d in range(DIM)]
                        xs.append(x)
                        zs.append(z)

                    # Common Random Numbers (CRN) for this generation
                    base_seed = args.seed * 1000 + total_gens * 37
                    tasks = []
                    for ci, x in enumerate(xs):
                        wd = dataclasses.asdict(decode(x))
                        for gi, mode in enumerate(cfg["modes"]):
                            tasks.append((wd, base_seed + gi * 101, mode, cfg["max_rounds"]))

                    flat_res = list(ex.map(_eval_episode_worker, tasks))
                    n_games = len(cfg["modes"])
                    cand_stats = []
                    for ci in range(lam):
                        chunk = flat_res[ci * n_games : (ci + 1) * n_games]
                        fit, m_sc, m_c, m_r = compute_fitness(chunk, cfg["max_rounds"])
                        cand_stats.append((fit, ci, m_sc, m_c, m_r))

                    cand_stats.sort(key=lambda t: t[0], reverse=True)
                    top_fit, top_ci, top_sc, top_c, top_r = cand_stats[0]

                    if top_fit > best_fit:
                        best_fit = top_fit
                        best_x = list(xs[top_ci])
                        best_w = decode(best_x)
                        bb.save_weights(best_w, args.out_weights)
                        java_out = os.path.join(ROOT, "android-app", "src", "com", "blockblast", "bot", "SolverWeights.java")
                        export_java(args.out_weights, java_out)

                    # Sep-CMA-ES update
                    old_mean = list(mean)
                    new_mean = [0.0] * DIM
                    z_weighted = [0.0] * DIM
                    for rank in range(mu):
                        ci = cand_stats[rank][1]
                        rw = rec_w[rank]
                        for d in range(DIM):
                            new_mean[d] += rw * xs[ci][d]
                            z_weighted[d] += rw * zs[ci][d]
                    mean = new_mean

                    cs_sqrt = math.sqrt(cs * (2.0 - cs) * mu_eff)
                    cc_sqrt = math.sqrt(cc * (2.0 - cc) * mu_eff)
                    for d in range(DIM):
                        step_d = (mean[d] - old_mean[d]) / max(sigma * diag_std[d], 1e-12)
                        ps[d] = (1.0 - cs) * ps[d] + cs_sqrt * step_d
                        pc[d] = (1.0 - cc) * pc[d] + cc_sqrt * ((mean[d] - old_mean[d]) / max(sigma, 1e-12))

                    ps_norm = math.sqrt(sum(v * v for v in ps))
                    sigma *= math.exp((cs / damps) * (ps_norm / chi_n - 1.0))
                    sigma = max(0.012, min(0.35, sigma))

                    for d in range(DIM):
                        rank_mu_d = 0.0
                        for rank in range(mu):
                            ci = cand_stats[rank][1]
                            diff_d = (xs[ci][d] - old_mean[d]) / max(sigma, 1e-12)
                            rank_mu_d += rec_w[rank] * (diff_d * diff_d)
                        var_d = (1.0 - c1_sep - cmu_sep) * (diag_std[d] ** 2) + c1_sep * (pc[d] ** 2) + cmu_sep * rank_mu_d
                        diag_std[d] = max(0.05, min(3.0, math.sqrt(max(1e-12, var_d))))

                    dt = time.perf_counter() - t0
                    gen_in_stage += 1
                    total_gens += 1
                    print(
                        f"[{cfg['name']}] gen={gen_in_stage:02d}/{cfg['gens']} | "
                        f"best_fit={best_fit:.4f} (gen={top_fit:.4f}) | "
                        f"score={top_sc:11,.0f} | combo={top_c:6.1f} | rnd={top_r:6.1f} | "
                        f"sigma={sigma:.4f} | {dt:.1f}s",
                        flush=True,
                    )
                    append_history(
                        args.history_file,
                        [cfg["name"], gen_in_stage, f"{best_fit:.5f}", f"{top_fit:.5f}", f"{top_sc:.1f}", f"{top_c:.2f}", f"{top_r:.1f}", f"{sigma:.5f}", f"{dt:.1f}"],
                    )
                    save_state(
                        args.state_file,
                        {
                            "stage_idx": stage_idx,
                            "gen_in_stage": gen_in_stage,
                            "total_gens": total_gens,
                            "mean": mean,
                            "diag_std": diag_std,
                            "ps": ps,
                            "pc": pc,
                            "sigma": sigma,
                            "best_x": best_x,
                            "best_fit": best_fit,
                        },
                    )
                    if sigma <= 0.015 and gen_in_stage >= 15:
                        print(f"[EARLY STOP] Stage {cfg['name']} converged (sigma={sigma:.4f})", flush=True)
                        break

                stage_idx += 1
                gen_in_stage = 0

        print(f"\nMARATHON TRAINING COMPLETE! Best weights exported to {args.out_weights} & SolverWeights.java", flush=True)
    finally:
        prevent_windows_sleep(False)


if __name__ == "__main__":
    main()
