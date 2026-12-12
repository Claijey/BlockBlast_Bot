#!/usr/bin/env python3
"""Pure-Python parallel evolutionary tuner for v4 weights (no numpy required)."""

from __future__ import annotations

import dataclasses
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

V4_NEW_FIELDS = (
    "pen_iso2",
    "pen_iso3",
    "hole_high_combo_mult",
    "pen_shield_overlap",
    "pen_no_1x4",
    "pen_no_4x1",
    "pen_min_gap_5",
    "pen_multi_clear_split",
)


def _eval_worker(args):
    weights_dict, seed, mode, max_rounds = args
    w = bb.EvalWeights(**weights_dict)
    res = sim.run_episode(weights=w, seed=seed, mode=mode, max_rounds=max_rounds)
    return res.score, res.rounds_survived, res.max_combo, res.died


def evaluate_candidate(ex: ProcessPoolExecutor, w: bb.EvalWeights, seeds: list[int]) -> tuple[float, float, float]:
    wd = dataclasses.asdict(w)
    tasks = []
    for s in seeds:
        tasks.append((wd, s, "solvable_realistic", 130))
        tasks.append((wd, s + 500, "libtask_realistic", 130))
        tasks.append((wd, s + 1000, "uniform_hard", 130))
    results = list(ex.map(_eval_worker, tasks))
    scores = [r[0] for r in results]
    combos = [r[2] for r in results]
    rounds = [r[1] for r in results]
    # Log-score + survival + combo balanced fitness
    fit = statistics.mean(math.log10(max(100.0, sc)) for sc in scores) + 0.002 * statistics.mean(rounds)
    return fit, statistics.mean(scores), statistics.mean(combos)


def main():
    t0 = time.perf_counter()
    base = bb.load_weights(os.path.join(ROOT, "weights_best.json"))
    rng = random.Random(42)
    seeds = [2000 + i for i in range(6)]
    workers = max(1, min(12, os.cpu_count() or 4))

    candidates = [
        ("v4_base_defaults", base),
        (
            "v4_light_defenses",
            dataclasses.replace(
                base,
                pen_iso2=14.0,
                pen_iso3=10.0,
                hole_high_combo_mult=1.15,
                pen_shield_overlap=60.0,
                pen_no_1x4=80.0,
                pen_no_4x1=80.0,
                pen_min_gap_5=50.0,
                pen_multi_clear_split=10.0,
            ),
        ),
        (
            "v4_medium_defenses",
            dataclasses.replace(
                base,
                pen_iso2=30.0,
                pen_iso3=20.0,
                hole_high_combo_mult=1.30,
                pen_shield_overlap=120.0,
                pen_no_1x4=180.0,
                pen_no_4x1=180.0,
                pen_min_gap_5=100.0,
                pen_multi_clear_split=20.0,
            ),
        ),
        (
            "v4_zero_new_pure_best",
            dataclasses.replace(
                base,
                pen_iso2=0.0,
                pen_iso3=0.0,
                hole_high_combo_mult=1.0,
                pen_shield_overlap=0.0,
                pen_no_1x4=0.0,
                pen_no_4x1=0.0,
                pen_min_gap_5=0.0,
                pen_multi_clear_split=0.0,
            ),
        ),
    ]

    with ProcessPoolExecutor(max_workers=workers) as ex:
        best_name, best_w, best_fit, best_sc, best_mc = "", base, -1e9, 0.0, 0.0
        for name, cand in candidates:
            fit, sc, mc = evaluate_candidate(ex, cand, seeds)
            print(f"[INIT] {name:<22} | fit={fit:.4f} | mean_score={sc:10,.0f} | mean_combo={mc:5.1f}", flush=True)
            if fit > best_fit:
                best_name, best_w, best_fit, best_sc, best_mc = name, cand, fit, sc, mc

        # 4 random local-search perturbations around best
        for step in range(4):
            wd = dataclasses.asdict(best_w)
            for fname in V4_NEW_FIELDS:
                lo, hi = bb.WEIGHT_BOUNDS[fname]
                span = (hi - lo) * 0.12
                nv = wd[fname] + rng.gauss(0.0, span)
                wd[fname] = max(lo, min(hi, nv))
            cand = bb.EvalWeights(**wd)
            fit, sc, mc = evaluate_candidate(ex, cand, seeds)
            print(f"[PERT {step}] fit={fit:.4f} | mean_score={sc:10,.0f} | mean_combo={mc:5.1f}", flush=True)
            if fit > best_fit:
                best_name, best_w, best_fit, best_sc, best_mc = f"pert_{step}", cand, fit, sc, mc

    out_path = os.path.join(ROOT, "weights_v4.json")
    bb.save_weights(best_w, out_path)
    print(
        f"\nSaved best v4 weights ({best_name}) -> {out_path} | fit={best_fit:.4f} | "
        f"mean_score={best_sc:,.0f} | mean_combo={best_mc:.1f} | elapsed={time.perf_counter() - t0:.1f}s"
    )


if __name__ == "__main__":
    main()
