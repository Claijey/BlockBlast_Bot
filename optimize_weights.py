#!/usr/bin/env python3
"""Parallel Sep-CMA-ES weight optimizer for Block Blast Bot (pure numpy + stdlib)."""

from __future__ import annotations

import argparse
import csv
import math
import os
import time
from concurrent.futures import ProcessPoolExecutor
from typing import Sequence

import numpy as np

from blockblast_bot import (
    COMBO_RULE_MODE,
    DEFAULT_WEIGHTS,
    EvalWeights,
    WEIGHT_BOUNDS,
    WEIGHT_FIELD_NAMES,
    save_weights,
)
from simulator import (
    EpisodeResult,
    _run_episode_worker,
    load_empirical_freqs,
)

DIM = len(WEIGHT_FIELD_NAMES)
_LOWS = np.array([WEIGHT_BOUNDS[name][0] for name in WEIGHT_FIELD_NAMES], dtype=np.float64)
_HIGHS = np.array([WEIGHT_BOUNDS[name][1] for name in WEIGHT_FIELD_NAMES], dtype=np.float64)
_SPANS = np.maximum(_HIGHS - _LOWS, 1e-12)


def encode(w: EvalWeights) -> np.ndarray:
    """Map EvalWeights into normalized [0.0, 1.0]^DIM space."""
    vec = np.array(w.to_vector(), dtype=np.float64)
    return np.clip((vec - _LOWS) / _SPANS, 0.0, 1.0)


def decode(x: np.ndarray) -> EvalWeights:
    """Map normalized [0.0, 1.0]^DIM vector back to EvalWeights."""
    xc = np.clip(np.asarray(x, dtype=np.float64), 0.0, 1.0)
    vec = _LOWS + xc * _SPANS
    return EvalWeights.from_vector(vec.tolist())


def compute_fitness(results: Sequence[EpisodeResult], max_rounds: int) -> float:
    """Robust log-score + combo + survival fitness function."""
    if not results:
        return -1e9
    log_scores = [math.log10(1.0 + max(0, r.score)) for r in results]
    return (
        0.50 * float(np.mean(log_scores))
        + 0.30 * float(np.median(log_scores))
        + 0.15 * (float(np.mean([r.max_combo for r in results])) / 100.0)
        + 0.05 * (float(np.mean([r.rounds_survived for r in results])) / max(1, max_rounds))
    )


def build_eval_specs(n_games: int, base_seed: int) -> list[tuple[int, str]]:
    """Build interleaved mixed-regime (seed, mode) specs: ~60% solvable, ~25% uniform, ~15% adversarial."""
    if n_games <= 0:
        return []
    n_adv = max(1, round(n_games * 0.15)) if n_games >= 4 else 0
    n_uni = max(1, round(n_games * 0.25)) if n_games >= 2 else 0
    n_sol = max(0, n_games - n_uni - n_adv)
    if n_sol == 0 and n_games > 0:
        n_sol = 1
        if n_uni > 1:
            n_uni -= 1
        elif n_adv > 0:
            n_adv -= 1

    # Interleave deterministically so any prefix (e.g. fast_games) is representative of all regimes
    counts = {"solvable_realistic": n_sol, "uniform_hard": n_uni, "adversarial_combo": n_adv}
    targets = {"solvable_realistic": 0.60, "uniform_hard": 0.25, "adversarial_combo": 0.15}
    used = {"solvable_realistic": 0, "uniform_hard": 0, "adversarial_combo": 0}
    modes: list[str] = []
    for step in range(1, n_games + 1):
        best_m = None
        best_deficit = -1e9
        for m in ("solvable_realistic", "uniform_hard", "adversarial_combo"):
            if used[m] >= counts[m]:
                continue
            deficit = targets[m] * step - used[m]
            if deficit > best_deficit:
                best_deficit = deficit
                best_m = m
        assert best_m is not None
        modes.append(best_m)
        used[best_m] += 1

    return [(base_seed + i, m) for i, m in enumerate(modes)]


def _eval_batch(
    executor: ProcessPoolExecutor | None,
    cand_weights: list[EvalWeights],
    cand_indices: Sequence[int],
    eval_specs: Sequence[tuple[int, str]],
    max_rounds: int,
    rule_mode: str,
    empirical_freqs: dict[str, float] | None,
) -> dict[int, list[EpisodeResult]]:
    """Evaluate a batch of candidates across eval_specs in parallel."""
    if not cand_indices or not eval_specs:
        return {idx: [] for idx in cand_indices}

    tasks = []
    owners = []
    for c_idx in cand_indices:
        w = cand_weights[c_idx]
        for seed, mode in eval_specs:
            tasks.append((w, int(seed), mode, max_rounds, rule_mode, empirical_freqs))
            owners.append(c_idx)

    if executor is None:
        flat_results = [_run_episode_worker(t) for t in tasks]
    else:
        flat_results = list(executor.map(_run_episode_worker, tasks))

    grouped: dict[int, list[EpisodeResult]] = {idx: [] for idx in cand_indices}
    for c_idx, res in zip(owners, flat_results):
        grouped[c_idx].append(res)
    return grouped


class SepCMAES:
    """Separable CMA-ES (diagonal covariance) in [0, 1]^DIM normalized space."""

    def __init__(
        self,
        mean: np.ndarray,
        sigma: float = 0.15,
        pop_size: int = 16,
        C: np.ndarray | None = None,
        p_sigma: np.ndarray | None = None,
        p_c: np.ndarray | None = None,
    ) -> None:
        self.dim = int(mean.shape[0])
        self.mean = np.clip(np.asarray(mean, dtype=np.float64).copy(), 0.0, 1.0)
        self.sigma = float(sigma)
        self.lam = max(4, int(pop_size))
        self.mu = max(2, self.lam // 2)

        w_raw = np.log(self.mu + 0.5) - np.log(np.arange(1, self.mu + 1, dtype=np.float64))
        self.weights = w_raw / np.sum(w_raw)
        self.mueff = float(1.0 / np.sum(self.weights ** 2))

        d = float(self.dim)
        self.cc = (4.0 + self.mueff / d) / (d + 4.0 + 2.0 * self.mueff / d)
        self.cs = (self.mueff + 2.0) / (d + self.mueff + 5.0)
        c1_base = 2.0 / ((d + 1.3) ** 2 + self.mueff)
        cmu_base = min(
            1.0 - c1_base,
            2.0 * (self.mueff - 2.0 + 1.0 / self.mueff) / ((d + 2.0) ** 2 + self.mueff),
        )
        # Diagonal Sep-CMA-ES acceleration factor
        sep_scale = (d + 2.0) / 3.0
        self.c1 = min(1.0, c1_base * sep_scale)
        self.cmu = min(1.0 - self.c1, cmu_base * sep_scale)
        self.damps = 1.0 + 2.0 * max(0.0, math.sqrt((self.mueff - 1.0) / (d + 1.0)) - 1.0) + self.cs
        self.chiN = math.sqrt(d) * (1.0 - 1.0 / (4.0 * d) + 1.0 / (21.0 * d * d))

        self.C = np.ones(self.dim, dtype=np.float64) if C is None else np.asarray(C, dtype=np.float64).copy()
        self.p_sigma = (
            np.zeros(self.dim, dtype=np.float64)
            if p_sigma is None
            else np.asarray(p_sigma, dtype=np.float64).copy()
        )
        self.p_c = (
            np.zeros(self.dim, dtype=np.float64) if p_c is None else np.asarray(p_c, dtype=np.float64).copy()
        )

    def ask(self, rng: np.random.Generator) -> np.ndarray:
        D = np.sqrt(self.C)
        z = rng.standard_normal((self.lam, self.dim))
        return np.clip(self.mean[None, :] + self.sigma * (z * D[None, :]), 0.0, 1.0)

    def tell(self, candidates: np.ndarray, ranked_indices: Sequence[int], gen_idx: int) -> None:
        sel = candidates[list(ranked_indices[: self.mu])]
        mean_new = np.sum(self.weights[:, None] * sel, axis=0)
        y_w = (mean_new - self.mean) / max(self.sigma, 1e-12)
        D = np.sqrt(self.C)

        self.p_sigma = (1.0 - self.cs) * self.p_sigma + math.sqrt(
            self.cs * (2.0 - self.cs) * self.mueff
        ) * (y_w / D)
        norm_ps = float(np.linalg.norm(self.p_sigma))

        denom = math.sqrt(max(1e-12, 1.0 - (1.0 - self.cs) ** (2 * (gen_idx + 1))))
        hsig = 1.0 if (norm_ps / denom / self.chiN) < (1.4 + 2.0 / (self.dim + 1.0)) else 0.0

        self.p_c = (1.0 - self.cc) * self.p_c + hsig * math.sqrt(
            self.cc * (2.0 - self.cc) * self.mueff
        ) * y_w

        y_sel = (sel - self.mean[None, :]) / max(self.sigma, 1e-12)
        c_rank_mu = np.sum(self.weights[:, None] * (y_sel ** 2), axis=0)
        self.C = (
            (1.0 - self.c1 - self.cmu) * self.C
            + self.c1 * (self.p_c ** 2 + (1.0 - hsig) * self.cc * (2.0 - self.cc) * self.C)
            + self.cmu * c_rank_mu
        )
        self.C = np.clip(self.C, 1e-6, 1e4)

        self.sigma = float(
            np.clip(self.sigma * math.exp((self.cs / self.damps) * (norm_ps / self.chiN - 1.0)), 1e-3, 0.5)
        )
        self.mean = np.clip(mean_new, 0.0, 1.0)


def _save_checkpoint(
    out_dir: str,
    cma: SepCMAES,
    next_gen: int,
    best_fitness: float,
    best_vec: np.ndarray,
    gen_idx: int,
    gen_best_fitness: float,
    mean_score: float,
    max_combo: int,
    elapsed_s: float,
) -> None:
    os.makedirs(out_dir, exist_ok=True)
    state_path = os.path.join(out_dir, "cma_state.npz")
    np.savez(
        state_path,
        mean=cma.mean,
        sigma=np.array(cma.sigma, dtype=np.float64),
        C=cma.C,
        p_sigma=cma.p_sigma,
        p_c=cma.p_c,
        gen=np.array(next_gen, dtype=np.int64),
        best_fitness=np.array(best_fitness, dtype=np.float64),
        best_vec=best_vec,
    )

    best_path = os.path.join(out_dir, "best_weights.json")
    save_weights(decode(best_vec), best_path)

    hist_path = os.path.join(out_dir, "history.csv")
    write_header = not os.path.exists(hist_path)
    with open(hist_path, "a", newline="", encoding="utf-8") as f:
        writer = csv.writer(f)
        if write_header:
            writer.writerow(
                ["gen", "best_fitness", "gen_best_fitness", "mean_score", "max_combo", "sigma", "elapsed_s"]
            )
        writer.writerow(
            [
                gen_idx,
                f"{best_fitness:.6f}",
                f"{gen_best_fitness:.6f}",
                f"{mean_score:.1f}",
                max_combo,
                f"{cma.sigma:.5f}",
                f"{elapsed_s:.2f}",
            ]
        )


def main() -> None:
    parser = argparse.ArgumentParser(description="Sep-CMA-ES Weight Optimizer for Block Blast Bot")
    parser.add_argument("--generations", type=int, default=40, help="Total target generations")
    parser.add_argument("--pop-size", type=int, default=16, help="Population size per generation")
    parser.add_argument("--fast-games", type=int, default=6, help="Stage-1 racing games per candidate")
    parser.add_argument("--full-games", type=int, default=18, help="Stage-2 full games for top candidates")
    parser.add_argument("--max-rounds", type=int, default=250, help="Max rounds per simulated game")
    parser.add_argument("--workers", type=int, default=os.cpu_count() or 4, help="Parallel worker processes")
    parser.add_argument("--sigma", type=float, default=0.15, help="Initial Sep-CMA-ES step size")
    parser.add_argument("--seed", type=int, default=42, help="Base RNG seed")
    parser.add_argument("--rule-mode", type=str, default=COMBO_RULE_MODE, choices=("sliding_3", "per_round"))
    parser.add_argument("--empirical-log", type=str, default=None, help="Optional telemetry_pieces.jsonl")
    parser.add_argument("--out-dir", type=str, default="checkpoints", help="Checkpoint output directory")
    parser.add_argument("--resume", action="store_true", help="Resume from <out-dir>/cma_state.npz")
    args = parser.parse_args()

    fast_games = max(1, min(args.fast_games, args.full_games))
    full_games = max(fast_games, args.full_games)
    empirical_freqs = load_empirical_freqs(args.empirical_log) if args.empirical_log else None

    state_path = os.path.join(args.out_dir, "cma_state.npz")
    if args.resume and os.path.exists(state_path):
        st = np.load(state_path)
        cma = SepCMAES(
            mean=st["mean"],
            sigma=float(st["sigma"]),
            pop_size=args.pop_size,
            C=st["C"],
            p_sigma=st["p_sigma"],
            p_c=st["p_c"],
        )
        start_gen = int(st["gen"])
        best_fitness = float(st["best_fitness"])
        best_vec = np.asarray(st["best_vec"], dtype=np.float64)
        print(
            f"[RESUME] Loaded {state_path}: next_gen={start_gen}, best_fitness={best_fitness:.4f}, sigma={cma.sigma:.4f}",
            flush=True,
        )
    else:
        init_mean = encode(DEFAULT_WEIGHTS)
        cma = SepCMAES(mean=init_mean, sigma=args.sigma, pop_size=args.pop_size)
        start_gen = 0
        best_fitness = -1e9
        best_vec = init_mean.copy()

    if start_gen >= args.generations:
        print(f"[DONE] Already at generation {start_gen} >= target {args.generations}.", flush=True)
        return

    # Stage 2 keeps at least mu candidates so all CMA-ES update parents are full-evaluated consistently
    n_stage2 = min(cma.lam, max(cma.mu, 4, cma.lam // 3))
    eff_workers = max(1, int(args.workers))
    executor = ProcessPoolExecutor(max_workers=eff_workers) if eff_workers > 1 else None

    print(
        f"[START] Sep-CMA-ES dim={DIM} pop={cma.lam} mu={cma.mu} stage2={n_stage2} "
        f"games={fast_games}->{full_games} max_rounds={args.max_rounds} workers={eff_workers} "
        f"gens={start_gen}..{args.generations - 1}",
        flush=True,
    )

    try:
        for gen in range(start_gen, args.generations):
            t_gen = time.perf_counter()
            rng = np.random.default_rng(args.seed + gen * 1009)
            candidates = cma.ask(rng)
            # Anchor candidate 0 in gen 0 to DEFAULT_WEIGHTS so baseline is directly compared
            if gen == 0:
                candidates[0] = encode(DEFAULT_WEIGHTS)

            cand_weights = [decode(candidates[i]) for i in range(cma.lam)]
            full_specs = build_eval_specs(full_games, base_seed=args.seed + gen * 10000)
            fast_specs = full_specs[:fast_games]
            extra_specs = full_specs[fast_games:]

            # Stage 1: Fast evaluation on all candidates
            stage1_res = _eval_batch(
                executor,
                cand_weights,
                list(range(cma.lam)),
                fast_specs,
                args.max_rounds,
                args.rule_mode,
                empirical_freqs,
            )
            stage1_fit = [compute_fitness(stage1_res[i], args.max_rounds) for i in range(cma.lam)]
            stage1_order = sorted(range(cma.lam), key=lambda i: stage1_fit[i], reverse=True)

            # Stage 2: Full evaluation on top n_stage2 candidates (reusing Stage 1 games)
            top_indices = stage1_order[:n_stage2]
            if extra_specs:
                stage2_extra = _eval_batch(
                    executor,
                    cand_weights,
                    top_indices,
                    extra_specs,
                    args.max_rounds,
                    args.rule_mode,
                    empirical_freqs,
                )
            else:
                stage2_extra = {i: [] for i in top_indices}

            full_res: dict[int, list[EpisodeResult]] = {}
            stage2_fit: dict[int, float] = {}
            for idx in top_indices:
                combined = stage1_res[idx] + stage2_extra[idx]
                full_res[idx] = combined
                stage2_fit[idx] = compute_fitness(combined, args.max_rounds)

            stage2_order = sorted(top_indices, key=lambda i: stage2_fit[i], reverse=True)
            rest_order = [i for i in stage1_order if i not in stage2_fit]
            final_order = stage2_order + rest_order

            best_idx = stage2_order[0]
            gen_best_fit = stage2_fit[best_idx]
            best_ep_res = full_res[best_idx]
            gen_mean_score = float(np.mean([r.score for r in best_ep_res]))
            gen_max_combo = max(r.max_combo for r in best_ep_res)

            # Fair same-seed elitism: compare gen winner against incumbent best_vec on identical full_specs
            if gen == 0 and best_fitness <= -1e8:
                improved = True
                best_fitness = gen_best_fit
                best_vec = candidates[best_idx].copy()
            else:
                inc_res = _eval_batch(
                    executor,
                    [decode(best_vec)],
                    [0],
                    full_specs,
                    args.max_rounds,
                    args.rule_mode,
                    empirical_freqs,
                )[0]
                inc_fit = compute_fitness(inc_res, args.max_rounds)
                improved = gen_best_fit > inc_fit
                if improved:
                    best_fitness = gen_best_fit
                    best_vec = candidates[best_idx].copy()
                else:
                    best_fitness = inc_fit

            cma.tell(candidates, final_order, gen_idx=gen)
            elapsed_s = time.perf_counter() - t_gen

            _save_checkpoint(
                out_dir=args.out_dir,
                cma=cma,
                next_gen=gen + 1,
                best_fitness=best_fitness,
                best_vec=best_vec,
                gen_idx=gen,
                gen_best_fitness=gen_best_fit,
                mean_score=gen_mean_score,
                max_combo=gen_max_combo,
                elapsed_s=elapsed_s,
            )

            star = "*" if improved else " "
            print(
                f"Gen {gen:03d} {star} | best_fit={best_fitness:.4f} (gen={gen_best_fit:.4f}) | "
                f"mean_score={gen_mean_score:9,.1f} | max_combo={gen_max_combo:3d} | "
                f"sigma={cma.sigma:.4f} | {elapsed_s:.1f}s",
                flush=True,
            )
    finally:
        if executor is not None:
            executor.shutdown(wait=True)


if __name__ == "__main__":
    main()
