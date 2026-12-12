#!/usr/bin/env python3
"""Offline Block Blast simulator and A/B strategy benchmark (baseline vs combo_aware)."""

import argparse
import random
import statistics
import time
from itertools import permutations

import blockblast_bot as bb


# Standard Block Blast piece pool (cells normalized to (0, 0) top-left)
RAW_PIECE_SHAPES = [
    # Singles & lines
    [(0, 0)],
    [(0, 0), (0, 1)],
    [(0, 0), (0, 1), (0, 2)],
    [(0, 0), (0, 1), (0, 2), (0, 3)],
    [(0, 0), (0, 1), (0, 2), (0, 3), (0, 4)],
    [(0, 0), (1, 0)],
    [(0, 0), (1, 0), (2, 0)],
    [(0, 0), (1, 0), (2, 0), (3, 0)],
    [(0, 0), (1, 0), (2, 0), (3, 0), (4, 0)],
    # Squares & rectangles
    [(0, 0), (0, 1), (1, 0), (1, 1)],
    [(r, c) for r in range(3) for c in range(3)],
    [(r, c) for r in range(2) for c in range(3)],
    [(r, c) for r in range(3) for c in range(2)],
    # Small L's (3-cell corners)
    [(0, 0), (1, 0), (1, 1)],
    [(0, 1), (1, 0), (1, 1)],
    [(0, 0), (0, 1), (1, 0)],
    [(0, 0), (0, 1), (1, 1)],
    # Big L's (5-cell 3x3 corners)
    [(0, 0), (1, 0), (2, 0), (2, 1), (2, 2)],
    [(0, 2), (1, 2), (2, 0), (2, 1), (2, 2)],
    [(0, 0), (0, 1), (0, 2), (1, 0), (2, 0)],
    [(0, 0), (0, 1), (0, 2), (1, 2), (2, 2)],
    # Medium L's (4-cell)
    [(0, 0), (1, 0), (2, 0), (2, 1)],
    [(0, 1), (1, 1), (2, 0), (2, 1)],
    [(0, 0), (0, 1), (1, 0), (2, 0)],
    [(0, 0), (0, 1), (1, 1), (2, 1)],
    [(0, 0), (0, 1), (0, 2), (1, 0)],
    [(0, 0), (0, 1), (0, 2), (1, 2)],
    [(0, 0), (1, 0), (1, 1), (1, 2)],
    [(0, 2), (1, 0), (1, 1), (1, 2)],
    # T shapes
    [(0, 0), (0, 1), (0, 2), (1, 1)],
    [(0, 1), (1, 0), (1, 1), (1, 2)],
    [(0, 0), (1, 0), (2, 0), (1, 1)],
    [(0, 1), (1, 0), (1, 1), (2, 1)],
    # Z / S shapes
    [(0, 0), (0, 1), (1, 1), (1, 2)],
    [(0, 1), (0, 2), (1, 0), (1, 1)],
    [(0, 0), (1, 0), (1, 1), (2, 1)],
    [(0, 1), (1, 0), (1, 1), (2, 0)],
    # Diagonals (2-cell and 3-cell)
    [(0, 0), (1, 1)],
    [(0, 1), (1, 0)],
    [(0, 0), (1, 1), (2, 2)],
    [(0, 2), (1, 1), (2, 0)],
]


def _build_piece_pool():
    pool = []
    placements = []
    for cells in RAW_PIECE_SHAPES:
        h, w, ncells, pl = bb.make_shape_placements(cells)
        pool.append({"cells": cells, "h": h, "w": w, "ncells": ncells})
        placements.append([m for _, _, m in pl])
    return pool, placements


PIECE_POOL, PIECE_MASKS = _build_piece_pool()


def is_solvable_set(board: int, idxs: tuple[int, int, int]) -> bool:
    """Fast DFS feasibility check: True if there exists any valid 3-piece placement sequence."""
    m_lists = (PIECE_MASKS[idxs[0]], PIECE_MASKS[idxs[1]], PIECE_MASKS[idxs[2]])
    for p0, p1, p2 in permutations((0, 1, 2)):
        for m0 in m_lists[p0]:
            if (board & m0) != 0:
                continue
            b1, _ = bb.apply_move(board, m0)
            for m1 in m_lists[p1]:
                if (b1 & m1) != 0:
                    continue
                b2, _ = bb.apply_move(b1, m1)
                for m2 in m_lists[p2]:
                    if (b2 & m2) == 0:
                        return True
    return False


def generate_round_pieces(board: int, rng: random.Random, mode: str, max_tries: int = 35):
    """Generate a 3-piece tray under 'solvable' or 'uniform' mode."""
    n_pool = len(PIECE_POOL)
    if mode == "uniform":
        idxs = (rng.randrange(n_pool), rng.randrange(n_pool), rng.randrange(n_pool))
        return [PIECE_POOL[i] for i in idxs]

    last_idxs = None
    for _ in range(max_tries):
        idxs = (rng.randrange(n_pool), rng.randrange(n_pool), rng.randrange(n_pool))
        last_idxs = idxs
        if is_solvable_set(board, idxs):
            return [PIECE_POOL[i] for i in idxs]
    return [PIECE_POOL[i] for i in last_idxs]


def simulate_game(seed: int, strategy: str, max_rounds: int, mode: str, rule_mode: str):
    """Simulate a single Block Blast game and return metrics dict."""
    rng = random.Random(seed)
    board = 0
    true_combo = bb.ComboState(rule_mode=rule_mode)
    score = 0
    max_combo = 0
    rounds_survived = 0
    total_solve_time = 0.0

    for _ in range(max_rounds):
        pieces = generate_round_pieces(board, rng, mode=mode)
        solver_combo = (
            bb.ComboState(0, 0, rule_mode) if strategy == "baseline" else true_combo
        )

        t0 = time.perf_counter()
        plan = bb.solve_round(board, pieces, combo_state=solver_combo)
        total_solve_time += time.perf_counter() - t0

        if not plan:
            break

        round_lines = 0
        for p_idx, _, _, step_lines, board_after in plan:
            step_cells = pieces[p_idx]["ncells"]
            round_lines += step_lines
            true_combo, _ = bb.step_combo(true_combo, step_lines)
            if true_combo.streak > max_combo:
                max_combo = true_combo.streak

            score += step_cells
            if step_lines > 0:
                multi_line_bonus = step_lines
                score += 10 * step_lines * max(1, true_combo.streak) * multi_line_bonus
            board = board_after

        true_combo, _ = bb.end_round_combo(true_combo, round_lines)
        rounds_survived += 1

        # Partial placement means remaining pieces could not fit -> Game Over
        if len(plan) < len(pieces):
            break

    avg_ms = (total_solve_time / rounds_survived * 1000.0) if rounds_survived > 0 else 0.0
    return {
        "score": score,
        "max_combo": max_combo,
        "rounds": rounds_survived,
        "avg_ms": avg_ms,
        "solve_time": total_solve_time,
    }


def summarize_results(results):
    scores = [r["score"] for r in results]
    combos = [r["max_combo"] for r in results]
    rounds = [r["rounds"] for r in results]
    total_rounds = sum(rounds)
    total_time = sum(r["solve_time"] for r in results)
    avg_ms = (total_time / total_rounds * 1000.0) if total_rounds > 0 else 0.0
    return {
        "avg_score": statistics.mean(scores),
        "median_score": statistics.median(scores),
        "max_score": max(scores),
        "avg_max_combo": statistics.mean(combos),
        "avg_rounds": statistics.mean(rounds),
        "avg_ms": avg_ms,
    }


def print_comparison(base_sum, new_sum, args):
    print(
        f"\nBlock Blast Strategy Benchmark | games={args.games} max_rounds={args.max_rounds} "
        f"seed={args.seed} mode={args.mode} rule={args.rule_mode}"
    )
    print("-" * 78)
    print(f"{'Metric':<28} | {'baseline':>14} | {'combo_aware':>14} | {'Delta':>12}")
    print("-" * 78)

    rows = [
        ("Avg Score", "avg_score", ".1f"),
        ("Median Score", "median_score", ".1f"),
        ("Max Score", "max_score", ".0f"),
        ("Avg Max Combo", "avg_max_combo", ".2f"),
        ("Avg Rounds Survived", "avg_rounds", ".1f"),
        ("Avg Solve Time (ms/round)", "avg_ms", ".1f"),
    ]
    for label, key, fmt in rows:
        bval = base_sum[key]
        nval = new_sum[key]
        diff = nval - bval
        pct = (diff / bval * 100.0) if bval != 0 else 0.0
        delta_str = f"{diff:+{fmt}} ({pct:+.1f}%)" if key != "avg_ms" else f"{diff:+{fmt}}"
        print(f"{label:<28} | {bval:>14{fmt}} | {nval:>14{fmt}} | {delta_str:>12}")
    print("-" * 78)


def main():
    parser = argparse.ArgumentParser(description="Offline Block Blast strategy A/B benchmark")
    parser.add_argument("--games", type=int, default=20, help="Number of games per strategy")
    parser.add_argument("--max-rounds", type=int, default=400, help="Maximum rounds per game")
    parser.add_argument("--seed", type=int, default=42, help="Base random seed")
    parser.add_argument(
        "--mode",
        choices=("solvable", "uniform"),
        default="solvable",
        help="Piece generation mode",
    )
    parser.add_argument(
        "--rule-mode",
        choices=("sliding_3", "per_round"),
        default=bb.COMBO_RULE_MODE,
        help="Combo rule mode",
    )
    args = parser.parse_args()

    seeds = [args.seed + i for i in range(args.games)]

    base_results = []
    new_results = []
    for i, s in enumerate(seeds, 1):
        rb = simulate_game(s, "baseline", args.max_rounds, args.mode, args.rule_mode)
        rn = simulate_game(s, "combo_aware", args.max_rounds, args.mode, args.rule_mode)
        base_results.append(rb)
        new_results.append(rn)
        print(
            f"Game {i:02d}/{args.games} (seed={s}): "
            f"baseline[score={rb['score']}, max_combo={rb['max_combo']}, rounds={rb['rounds']}] vs "
            f"combo_aware[score={rn['score']}, max_combo={rn['max_combo']}, rounds={rn['rounds']}]",
            flush=True,
        )

    base_sum = summarize_results(base_results)
    new_sum = summarize_results(new_results)
    print_comparison(base_sum, new_sum, args)


if __name__ == "__main__":
    main()
