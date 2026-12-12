#!/usr/bin/env python3
"""Blind hold-out A/B validation tool for Block Blast Bot EvalWeights."""

from __future__ import annotations

import argparse
import os
import shutil
import time
from concurrent.futures import ProcessPoolExecutor
from typing import Sequence

import numpy as np

from blockblast_bot import (
    COMBO_RULE_MODE,
    EvalWeights,
    load_weights,
)
from simulator import (
    EpisodeResult,
    VALID_MODES,
    _run_episode_worker,
    load_empirical_freqs,
)


def _compute_metrics(base_res: Sequence[EpisodeResult], cand_res: Sequence[EpisodeResult]) -> dict[str, float]:
    b_scores = np.array([r.score for r in base_res], dtype=np.float64)
    c_scores = np.array([r.score for r in cand_res], dtype=np.float64)
    b_combos = np.array([r.max_combo for r in base_res], dtype=np.float64)
    c_combos = np.array([r.max_combo for r in cand_res], dtype=np.float64)
    b_rounds = np.array([r.rounds_survived for r in base_res], dtype=np.float64)
    c_rounds = np.array([r.rounds_survived for r in cand_res], dtype=np.float64)

    wins = int(np.sum(c_scores > b_scores))
    ties = int(np.sum(c_scores == b_scores))
    total = len(base_res)

    return {
        "n": total,
        "b_mean_score": float(np.mean(b_scores)),
        "c_mean_score": float(np.mean(c_scores)),
        "b_med_score": float(np.median(b_scores)),
        "c_med_score": float(np.median(c_scores)),
        "b_p90_score": float(np.percentile(b_scores, 90)),
        "c_p90_score": float(np.percentile(c_scores, 90)),
        "b_max_score": float(np.max(b_scores)),
        "c_max_score": float(np.max(c_scores)),
        "b_mean_combo": float(np.mean(b_combos)),
        "c_mean_combo": float(np.mean(c_combos)),
        "b_max_combo": float(np.max(b_combos)),
        "c_max_combo": float(np.max(c_combos)),
        "b_mean_rounds": float(np.mean(b_rounds)),
        "c_mean_rounds": float(np.mean(c_rounds)),
        "win_rate": (100.0 * wins / total) if total > 0 else 0.0,
        "tie_rate": (100.0 * ties / total) if total > 0 else 0.0,
    }


def _pct_delta(base_val: float, cand_val: float) -> str:
    if abs(base_val) < 1e-9:
        return "n/a"
    diff = 100.0 * (cand_val - base_val) / abs(base_val)
    return f"{diff:+.1f}%"


def _print_table(title: str, m: dict[str, float]) -> None:
    print(f"\n### {title} (n={int(m['n'])})")
    print("| Metric | Baseline | Candidate | Delta |")
    print("| :--- | ---: | ---: | ---: |")
    print(
        f"| Mean Score | {m['b_mean_score']:,.1f} | {m['c_mean_score']:,.1f} | {_pct_delta(m['b_mean_score'], m['c_mean_score'])} |"
    )
    print(
        f"| Median Score | {m['b_med_score']:,.1f} | {m['c_med_score']:,.1f} | {_pct_delta(m['b_med_score'], m['c_med_score'])} |"
    )
    print(
        f"| P90 Score | {m['b_p90_score']:,.1f} | {m['c_p90_score']:,.1f} | {_pct_delta(m['b_p90_score'], m['c_p90_score'])} |"
    )
    print(
        f"| Max Score | {m['b_max_score']:,.0f} | {m['c_max_score']:,.0f} | {_pct_delta(m['b_max_score'], m['c_max_score'])} |"
    )
    print(
        f"| Mean Max Combo | {m['b_mean_combo']:.1f} | {m['c_mean_combo']:.1f} | {_pct_delta(m['b_mean_combo'], m['c_mean_combo'])} |"
    )
    print(
        f"| Highest Combo | {m['b_max_combo']:.0f} | {m['c_max_combo']:.0f} | {_pct_delta(m['b_max_combo'], m['c_max_combo'])} |"
    )
    print(
        f"| Mean Rounds | {m['b_mean_rounds']:.1f} | {m['c_mean_rounds']:.1f} | {_pct_delta(m['b_mean_rounds'], m['c_mean_rounds'])} |"
    )
    print(
        f"| **Head-to-Head Win Rate** | — | **{m['win_rate']:.1f}%** (ties {m['tie_rate']:.1f}%) | — |"
    )


def _run_tasks(
    executor: ProcessPoolExecutor | None,
    weights: EvalWeights,
    specs: Sequence[tuple[int, str]],
    max_rounds: int,
    rule_mode: str,
    empirical_freqs: dict[str, float] | None,
) -> list[EpisodeResult]:
    tasks = [
        (weights, int(seed), mode, max_rounds, rule_mode, empirical_freqs)
        for seed, mode in specs
    ]
    if executor is None:
        return [_run_episode_worker(t) for t in tasks]
    return list(executor.map(_run_episode_worker, tasks))


def main() -> None:
    parser = argparse.ArgumentParser(description="Hold-out A/B Validation for Block Blast EvalWeights")
    parser.add_argument("--baseline", type=str, default="weights_default.json", help="Baseline weights JSON")
    parser.add_argument("--candidate", type=str, default="checkpoints/best_weights.json", help="Candidate weights JSON")
    parser.add_argument("--games", type=int, default=40, help="Hold-out games per regime")
    parser.add_argument("--max-rounds", type=int, default=300, help="Maximum rounds per game")
    parser.add_argument("--seed-offset", type=int, default=100000, help="Unseen hold-out seed offset")
    parser.add_argument("--workers", type=int, default=os.cpu_count() or 4, help="Parallel worker processes")
    parser.add_argument("--rule-mode", type=str, default=COMBO_RULE_MODE, choices=("sliding_3", "per_round"))
    parser.add_argument("--empirical-log", type=str, default=None, help="Optional telemetry_pieces.jsonl")
    parser.add_argument("--promote", action="store_true", help="Copy candidate to weights_best.json if superior")
    parser.add_argument("--promote-path", type=str, default="weights_best.json", help="Destination path for --promote")
    args = parser.parse_args()

    base_weights = load_weights(args.baseline)
    cand_weights = load_weights(args.candidate)
    empirical_freqs = load_empirical_freqs(args.empirical_log) if args.empirical_log else None

    eff_workers = max(1, int(args.workers))
    executor = ProcessPoolExecutor(max_workers=eff_workers) if eff_workers > 1 else None

    t0 = time.perf_counter()
    print(
        f"[VALIDATE] baseline={args.baseline} vs candidate={args.candidate} | "
        f"games={args.games}/regime ({args.games * len(VALID_MODES)} total/model) | "
        f"max_rounds={args.max_rounds} | seed_offset={args.seed_offset} | workers={eff_workers}",
        flush=True,
    )

    all_base: list[EpisodeResult] = []
    all_cand: list[EpisodeResult] = []
    per_regime_metrics: dict[str, dict[str, float]] = {}

    try:
        for r_idx, mode in enumerate(VALID_MODES):
            specs = [(args.seed_offset + r_idx * 10000 + i, mode) for i in range(args.games)]
            b_res = _run_tasks(executor, base_weights, specs, args.max_rounds, args.rule_mode, empirical_freqs)
            c_res = _run_tasks(executor, cand_weights, specs, args.max_rounds, args.rule_mode, empirical_freqs)
            all_base.extend(b_res)
            all_cand.extend(c_res)
            per_regime_metrics[mode] = _compute_metrics(b_res, c_res)
    finally:
        if executor is not None:
            executor.shutdown(wait=True)

    elapsed_s = time.perf_counter() - t0
    for mode in VALID_MODES:
        _print_table(f"Regime: {mode}", per_regime_metrics[mode])

    overall = _compute_metrics(all_base, all_cand)
    _print_table("OVERALL (All 3 Regimes Combined)", overall)
    print(f"\nElapsed: {elapsed_s:.2f}s", flush=True)

    if args.promote:
        better_median = overall["c_med_score"] > overall["b_med_score"]
        better_combo = overall["c_mean_combo"] >= overall["b_mean_combo"]
        if better_median and better_combo:
            shutil.copyfile(args.candidate, args.promote_path)
            print(
                f"[PROMOTED] {args.candidate} -> {args.promote_path} "
                f"(median {overall['b_med_score']:,.1f} -> {overall['c_med_score']:,.1f}, "
                f"mean_max_combo {overall['b_mean_combo']:.1f} -> {overall['c_mean_combo']:.1f})",
                flush=True,
            )
        else:
            print(
                f"[NOT PROMOTED] Candidate did not beat baseline on overall median score & combo "
                f"(median {overall['b_med_score']:,.1f} vs {overall['c_med_score']:,.1f}, "
                f"mean_max_combo {overall['b_mean_combo']:.1f} vs {overall['c_mean_combo']:.1f})",
                flush=True,
            )


if __name__ == "__main__":
    main()
