#!/usr/bin/env python3
"""Deterministic offline Block Blast simulator with multi-regime piece generation."""

from __future__ import annotations

import argparse
import json
import os
import random
import statistics
import time
from concurrent.futures import ProcessPoolExecutor
from dataclasses import dataclass
from itertools import permutations
from typing import Sequence

from blockblast_bot import (
    BYTE_MIN_EMPTY_RUN,
    COMBO_RULE_MODE,
    ComboState,
    DEFAULT_WEIGHTS,
    EvalWeights,
    MASK64,
    NOT_COL7,
    apply_move,
    end_round_combo,
    load_weights,
    make_shape_placements,
    solve_round,
    step_combo,
)


def _canonicalize_cells(cells: Sequence[Sequence[int]]) -> tuple[tuple[int, int], ...]:
    pts = [(int(r), int(c)) for r, c in cells]
    if not pts:
        return ()
    min_r = min(r for r, _ in pts)
    min_c = min(c for _, c in pts)
    return tuple(sorted((r - min_r, c - min_c) for r, c in pts))


@dataclass(frozen=True)
class PieceSpec:
    name: str
    cells: tuple[tuple[int, int], ...]
    h: int
    w: int
    ncells: int
    base_weight: float
    is_killer: bool
    placements: tuple[tuple[int, int, int], ...]
    masks: tuple[int, ...]


def _build_catalog() -> tuple[PieceSpec, ...]:
    raw_defs: list[tuple[str, list[tuple[int, int]], float, bool]] = [
        # Single & straight lines
        ("1x1", [(0, 0)], 0.45, False),
        ("1x2", [(0, 0), (0, 1)], 1.00, False),
        ("2x1", [(0, 0), (1, 0)], 1.00, False),
        ("1x3", [(0, 0), (0, 1), (0, 2)], 1.25, False),
        ("3x1", [(0, 0), (1, 0), (2, 0)], 1.25, False),
        ("1x4", [(0, 0), (0, 1), (0, 2), (0, 3)], 0.95, False),
        ("4x1", [(0, 0), (1, 0), (2, 0), (3, 0)], 0.95, False),
        ("1x5", [(0, 0), (0, 1), (0, 2), (0, 3), (0, 4)], 0.70, True),
        ("5x1", [(0, 0), (1, 0), (2, 0), (3, 0), (4, 0)], 0.70, True),
        # Squares & rectangles
        ("2x2", [(0, 0), (0, 1), (1, 0), (1, 1)], 1.45, False),
        ("3x3", [(r, c) for r in range(3) for c in range(3)], 0.75, True),
        ("2x3", [(r, c) for r in range(2) for c in range(3)], 0.95, True),
        ("3x2", [(r, c) for r in range(3) for c in range(2)], 0.95, True),
        # 4 small L (3-cell corners)
        ("sL_0", [(0, 0), (1, 0), (1, 1)], 1.10, False),
        ("sL_1", [(0, 1), (1, 0), (1, 1)], 1.10, False),
        ("sL_2", [(0, 0), (0, 1), (1, 0)], 1.10, False),
        ("sL_3", [(0, 0), (0, 1), (1, 1)], 1.10, False),
        # 4 big L (5-cell 3x3 corners)
        ("bL_0", [(0, 0), (1, 0), (2, 0), (2, 1), (2, 2)], 0.65, True),
        ("bL_1", [(0, 2), (1, 2), (2, 0), (2, 1), (2, 2)], 0.65, True),
        ("bL_2", [(0, 0), (0, 1), (0, 2), (1, 0), (2, 0)], 0.65, True),
        ("bL_3", [(0, 0), (0, 1), (0, 2), (1, 2), (2, 2)], 0.65, True),
        # 4 normal L (4-cell L tetrominoes)
        ("L4_0", [(0, 0), (1, 0), (2, 0), (2, 1)], 0.90, False),
        ("L4_1", [(0, 0), (0, 1), (0, 2), (1, 0)], 0.90, False),
        ("L4_2", [(0, 0), (0, 1), (1, 1), (2, 1)], 0.90, False),
        ("L4_3", [(0, 2), (1, 0), (1, 1), (1, 2)], 0.90, False),
        # 4 normal J (4-cell mirrored L tetrominoes)
        ("J4_0", [(0, 1), (1, 1), (2, 0), (2, 1)], 0.90, False),
        ("J4_1", [(0, 0), (1, 0), (1, 1), (1, 2)], 0.90, False),
        ("J4_2", [(0, 0), (0, 1), (1, 0), (2, 0)], 0.90, False),
        ("J4_3", [(0, 0), (0, 1), (0, 2), (1, 2)], 0.90, False),
        # 4 T (4-cell)
        ("T_0", [(0, 0), (0, 1), (0, 2), (1, 1)], 0.95, False),
        ("T_1", [(0, 1), (1, 0), (1, 1), (1, 2)], 0.95, False),
        ("T_2", [(0, 0), (1, 0), (1, 1), (2, 0)], 0.95, False),
        ("T_3", [(0, 1), (1, 0), (1, 1), (2, 1)], 0.95, False),
        # 4 S/Z (4-cell)
        ("S_h", [(0, 1), (0, 2), (1, 0), (1, 1)], 0.85, False),
        ("S_v", [(0, 0), (1, 0), (1, 1), (2, 1)], 0.85, False),
        ("Z_h", [(0, 0), (0, 1), (1, 1), (1, 2)], 0.85, False),
        ("Z_v", [(0, 1), (1, 0), (1, 1), (2, 0)], 0.85, False),
        # Diagonals (2x2 and 3x3)
        ("diag2_a", [(0, 0), (1, 1)], 0.55, False),
        ("diag2_b", [(0, 1), (1, 0)], 0.55, False),
        ("diag3_a", [(0, 0), (1, 1), (2, 2)], 0.40, True),
        ("diag3_b", [(0, 2), (1, 1), (2, 0)], 0.40, True),
    ]

    catalog: list[PieceSpec] = []
    for name, cells, weight, is_killer in raw_defs:
        canon = _canonicalize_cells(cells)
        h, w, ncells, placements = make_shape_placements(canon)
        masks = tuple(m for _, _, m in placements)
        catalog.append(
            PieceSpec(
                name=name,
                cells=canon,
                h=h,
                w=w,
                ncells=ncells,
                base_weight=weight,
                is_killer=is_killer,
                placements=tuple(placements),
                masks=masks,
            )
        )
    return tuple(catalog)


PIECE_CATALOG: tuple[PieceSpec, ...] = _build_catalog()
NAME_TO_INDEX: dict[str, int] = {spec.name: i for i, spec in enumerate(PIECE_CATALOG)}
CELLS_TO_NAME: dict[tuple[tuple[int, int], ...], str] = {spec.cells: spec.name for spec in PIECE_CATALOG}
VALID_MODES: tuple[str, ...] = (
    "solvable_realistic",
    "uniform_hard",
    "adversarial_combo",
    "libtask_realistic",
    "libtask_full",
)


def _board_shield_flags(board: int) -> tuple[bool, bool, bool]:
    """Return (has_3x3, has_1x5, has_5x1) in O(1) bitwise ops."""
    empty = (~board) & MASK64
    e2h = empty & ((empty >> 1) & NOT_COL7)
    e3h = e2h & ((e2h >> 1) & NOT_COL7)
    has_3x3 = (e3h & (e3h >> 8) & (e3h >> 16)) != 0
    has_1x5 = (e3h & (e3h >> 2)) != 0
    e2v = empty & (empty >> 8)
    e3v = e2v & (e2v >> 8)
    has_5x1 = (e3v & (e3v >> 16)) != 0
    return has_3x3, has_1x5, has_5x1


def _board_min_gap_ge_5(board: int) -> bool:
    """True if every non-full row and column has minimum empty run >= 5 (LimitHighCombo PID 12008 trigger)."""
    if board == 0:
        return True
    for shift in (0, 8, 16, 24, 32, 40, 48, 56):
        mg = BYTE_MIN_EMPTY_RUN[(board >> shift) & 0xFF]
        if 0 < mg < 5:
            return False
    for c in range(8):
        col_x = (board >> c) & 0x0101010101010101
        col_bits = ((col_x * 0x0102040810204080) >> 56) & 0xFF
        mg = BYTE_MIN_EMPTY_RUN[col_bits]
        if 0 < mg < 5:
            return False
    return True


def _triple_has_move1_clear(board: int, triple: tuple[int, int, int]) -> bool:
    for idx in triple:
        for m in PIECE_CATALOG[idx].masks:
            if (board & m) == 0:
                _, lines = apply_move(board, m)
                if lines > 0:
                    return True
    return False


def _triple_placement_freedom(board: int, triple: tuple[int, int, int]) -> int:
    total = 0
    for idx in triple:
        for m in PIECE_CATALOG[idx].masks:
            if (board & m) == 0:
                total += 1
    return total


def can_place_any_order(board: int, piece_indices: tuple[int, int, int]) -> bool:
    """Fast early-exit bitboard backtracking check for whether 3 pieces can all be placed."""
    masks_by_slot = (
        PIECE_CATALOG[piece_indices[0]].masks,
        PIECE_CATALOG[piece_indices[1]].masks,
        PIECE_CATALOG[piece_indices[2]].masks,
    )

    # Deduplicate permutations when identical piece indices appear in the tray
    seen_perms: set[tuple[int, int, int]] = set()
    # Memoize failed intermediate states: (remaining_pair_or_slot_key, board)
    failed_2: set[tuple[int, int, int]] = set()
    failed_1: set[tuple[int, int]] = set()

    for p0, p1, p2 in permutations((0, 1, 2)):
        key_perm = (piece_indices[p0], piece_indices[p1], piece_indices[p2])
        if key_perm in seen_perms:
            continue
        seen_perms.add(key_perm)

        m_list0 = masks_by_slot[p0]
        m_list1 = masks_by_slot[p1]
        m_list2 = masks_by_slot[p2]
        id1 = piece_indices[p1]
        id2 = piece_indices[p2]

        for m0 in m_list0:
            if (board & m0) != 0:
                continue
            b1, _ = apply_move(board, m0)
            st2 = (id1, id2, b1)
            if st2 in failed_2:
                continue

            for m1 in m_list1:
                if (b1 & m1) != 0:
                    continue
                b2, _ = apply_move(b1, m1)
                st1 = (id2, b2)
                if st1 in failed_1:
                    continue
                for m2 in m_list2:
                    if (b2 & m2) == 0:
                        return True
                failed_1.add(st1)

            failed_2.add(st2)

    return False


class PieceGenerator:
    """Multi-regime Block Blast piece triple generator with optional empirical calibration."""

    def __init__(
        self,
        mode: str = "solvable_realistic",
        rng: random.Random | None = None,
        empirical_freqs: dict[str, float] | None = None,
        max_retries: int = 15,
    ) -> None:
        if mode not in VALID_MODES:
            raise ValueError(f"Unknown generator mode {mode!r}; expected one of {VALID_MODES}")
        self.mode = mode
        self.rng = rng if rng is not None else random.Random(0)
        self.max_retries = max_retries
        self._indices = list(range(len(PIECE_CATALOG)))

        weights: list[float] = []
        for spec in PIECE_CATALOG:
            if empirical_freqs is not None and spec.name in empirical_freqs:
                w = max(0.0, float(empirical_freqs[spec.name]))
            elif empirical_freqs is not None:
                # Keep tiny floor for unobserved shapes if empirical frequencies are sparse
                w = 1e-4 * spec.base_weight
            else:
                w = spec.base_weight

            if mode == "adversarial_combo" and spec.is_killer:
                w *= 1.8
            weights.append(w)

        if sum(weights) <= 0.0:
            weights = [spec.base_weight for spec in PIECE_CATALOG]
        self._weights = weights
        self._high_score_weights = [
            (w * 0.25 if spec.ncells <= 3 else w)
            for w, spec in zip(weights, PIECE_CATALOG)
        ]
        self._very_high_score_weights = [
            (w * 0.08 if spec.ncells <= 2 else (w * 0.15 if spec.ncells == 3 else w))
            for w, spec in zip(weights, PIECE_CATALOG)
        ]

    def _active_weights(self, score: int) -> list[float]:
        if self.mode == "libtask_full":
            if score >= 3000:
                return self._very_high_score_weights
            if score >= 2000:
                return self._high_score_weights
            return self._weights
        if self.mode == "libtask_realistic" and score >= 2000:
            return self._high_score_weights
        return self._weights

    def next_triple(self, board: int, score: int = 0, combo: int = 0) -> tuple[int, int, int]:
        active_weights = self._active_weights(score)

        if self.mode == "libtask_full":
            # Trap 1: func_death_blcok (PID 24001) — punish missing 3x3 / 1x5 / 5x1 shields
            if score >= 1500:
                has_3x3, has_1x5, has_5x1 = _board_shield_flags(board)
                missing_killers: list[int] = []
                if not has_3x3:
                    missing_killers.append(NAME_TO_INDEX["3x3"])
                if not has_1x5:
                    missing_killers.append(NAME_TO_INDEX["1x5"])
                if not has_5x1:
                    missing_killers.append(NAME_TO_INDEX["5x1"])
                if missing_killers and self.rng.random() < (0.55 if score >= 5000 else 0.40):
                    killer_idx = self.rng.choice(missing_killers)
                    rest = self.rng.choices(self._indices, weights=active_weights, k=2)
                    return (killer_idx, rest[0], rest[1])

            # Trap 3: LimitHighCombo (PID 12008) — when combo>=3 and minGap>=5, avoid giving easy clears
            limit_combo = combo >= 3 and _board_min_gap_ge_5(board)
            # Trap 4: InstinctHard (PID 18001/18002) — pick tightest solvable triple among candidates
            instinct_hard = score >= 2500 and self.rng.random() < 0.28

            solvable_cands: list[tuple[int, int, int]] = []
            last_chosen: tuple[int, int, int] = (0, 0, 0)
            target_cands = 4 if instinct_hard else (5 if limit_combo else 1)

            for _ in range(self.max_retries):
                draw = self.rng.choices(self._indices, weights=active_weights, k=3)
                cand = (draw[0], draw[1], draw[2])
                last_chosen = cand
                if can_place_any_order(board, cand):
                    if limit_combo and not _triple_has_move1_clear(board, cand):
                        return cand
                    solvable_cands.append(cand)
                    if len(solvable_cands) >= target_cands:
                        break

            if solvable_cands:
                if instinct_hard:
                    return min(solvable_cands, key=lambda tr: _triple_placement_freedom(board, tr))
                return solvable_cands[0]
            return last_chosen

        if self.mode in ("solvable_realistic", "libtask_realistic"):
            chosen: tuple[int, int, int] = (0, 0, 0)
            for _ in range(self.max_retries):
                draw = self.rng.choices(self._indices, weights=active_weights, k=3)
                chosen = (draw[0], draw[1], draw[2])
                if can_place_any_order(board, chosen):
                    return chosen
            return chosen

        # uniform_hard and adversarial_combo: direct weighted sampling without solvability guarantee
        draw = self.rng.choices(self._indices, weights=active_weights, k=3)
        return (draw[0], draw[1], draw[2])


@dataclass(frozen=True)
class EpisodeResult:
    seed: int
    mode: str
    score: int
    rounds_survived: int
    max_combo: int
    avg_combo: float
    total_lines: int
    combo_breaks: int
    died: bool
    avg_solve_ms: float


def _piece_dict(spec: PieceSpec) -> dict:
    return {
        "name": spec.name,
        "cells": spec.cells,
        "h": spec.h,
        "w": spec.w,
        "ncells": spec.ncells,
    }


def _score_move(
    ncells: int, lines: int, streak_after: int, board_after: int, use_libtask_formula: bool = False
) -> int:
    pts = ncells
    if lines > 0:
        if use_libtask_formula:
            multi_base = 10 if lines == 1 else (10 * lines * (lines - 1))
            pts += multi_base * max(1, streak_after)
        else:
            multi_line_bonus = 1.0 if lines == 1 else (1.0 + 0.5 * (lines - 1))
            pts += int(round(10 * lines * max(1, streak_after) * multi_line_bonus))
        if board_after == 0:
            pts += 300
    return pts


def run_episode(
    weights: EvalWeights = DEFAULT_WEIGHTS,
    seed: int = 0,
    mode: str = "solvable_realistic",
    max_rounds: int = 500,
    rule_mode: str = COMBO_RULE_MODE,
    empirical_freqs: dict[str, float] | None = None,
    progress_every: int = 0,
) -> EpisodeResult:
    """Run a single deterministic offline Block Blast game (max_rounds <= 0 means endless)."""
    rng = random.Random(seed)
    gen = PieceGenerator(mode=mode, rng=rng, empirical_freqs=empirical_freqs)

    board = 0
    combo_state = ComboState(rule_mode=rule_mode)
    score = 0
    rounds_survived = 0
    max_combo = 0
    combo_sum = 0
    total_lines = 0
    combo_breaks = 0
    died = False
    total_solve_s = 0.0
    solve_calls = 0

    try:
        use_libtask_scoring = mode in ("libtask_realistic", "libtask_full")
        while max_rounds <= 0 or rounds_survived < max_rounds:
            triple = gen.next_triple(board, score=score, combo=combo_state.streak)
            pieces = [_piece_dict(PIECE_CATALOG[idx]) for idx in triple]

            t0 = time.perf_counter()
            plan = solve_round(board, pieces, combo_state=combo_state, weights=weights)
            total_solve_s += time.perf_counter() - t0
            solve_calls += 1

            if not plan:
                died = True
                break

            round_lines = 0
            for p_idx, _r0, _c0, step_lines, board_after in plan:
                board = board_after
                round_lines += step_lines
                total_lines += step_lines
                combo_state, broke = step_combo(combo_state, step_lines)
                if broke:
                    combo_breaks += 1
                if combo_state.streak > max_combo:
                    max_combo = combo_state.streak
                score += _score_move(
                    pieces[p_idx]["ncells"],
                    step_lines,
                    combo_state.streak,
                    board,
                    use_libtask_formula=use_libtask_scoring,
                )

            if len(plan) < len(pieces):
                died = True
                break

            combo_state, end_broke = end_round_combo(combo_state, round_lines)
            if end_broke:
                combo_breaks += 1

            rounds_survived += 1
            combo_sum += combo_state.streak

            if progress_every > 0 and rounds_survived % progress_every == 0:
                avg_ms = (total_solve_s * 1000.0 / solve_calls) if solve_calls > 0 else 0.0
                print(
                    f"  [R{rounds_survived:5d}] score={score:11,d} | combo={combo_state.streak:4d} "
                    f"(max={max_combo:4d}) | lines={total_lines:5d} | breaks={combo_breaks:3d} | "
                    f"occ={board.bit_count():2d} | {avg_ms:.1f} ms/r",
                    flush=True,
                )
    except KeyboardInterrupt:
        print(f"\n[STOPPED by user at round {rounds_survived}]", flush=True)

    avg_combo = (combo_sum / rounds_survived) if rounds_survived > 0 else 0.0
    avg_solve_ms = (total_solve_s * 1000.0 / solve_calls) if solve_calls > 0 else 0.0

    return EpisodeResult(
        seed=seed,
        mode=mode,
        score=score,
        rounds_survived=rounds_survived,
        max_combo=max_combo,
        avg_combo=avg_combo,
        total_lines=total_lines,
        combo_breaks=combo_breaks,
        died=died,
        avg_solve_ms=avg_solve_ms,
    )


def load_empirical_freqs(jsonl_path: str) -> dict[str, float]:
    """Read telemetry JSONL logs and return normalized empirical piece frequencies."""
    counts: dict[str, int] = {}
    total = 0

    with open(jsonl_path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                rec = json.loads(line)
            except json.JSONDecodeError:
                continue

            items = rec.get("pieces") if isinstance(rec, dict) else None
            if items is None and isinstance(rec, dict) and "cells" in rec:
                items = [rec["cells"]]
            if not isinstance(items, list):
                continue

            for item in items:
                name: str | None = None
                if isinstance(item, str) and item in NAME_TO_INDEX:
                    name = item
                elif isinstance(item, dict) and "cells" in item:
                    name = CELLS_TO_NAME.get(_canonicalize_cells(item["cells"]))
                elif isinstance(item, list):
                    name = CELLS_TO_NAME.get(_canonicalize_cells(item))

                if name is not None:
                    counts[name] = counts.get(name, 0) + 1
                    total += 1

    if total == 0:
        return {}
    return {name: cnt / total for name, cnt in counts.items()}


def _run_episode_worker(
    args: tuple[EvalWeights, int, str, int, str, dict[str, float] | None],
) -> EpisodeResult:
    """Top-level worker function for Windows spawn-compatible ProcessPoolExecutor."""
    weights, seed, mode, max_rounds, rule_mode, empirical_freqs = args
    return run_episode(
        weights=weights,
        seed=seed,
        mode=mode,
        max_rounds=max_rounds,
        rule_mode=rule_mode,
        empirical_freqs=empirical_freqs,
    )


def evaluate_weights_parallel(
    weights: EvalWeights,
    eval_specs: Sequence[tuple[int, str]],
    max_rounds: int,
    rule_mode: str = COMBO_RULE_MODE,
    workers: int | None = None,
    empirical_freqs: dict[str, float] | None = None,
) -> list[EpisodeResult]:
    """Evaluate weights across (seed, mode) specs in parallel, preserving eval_specs order."""
    if not eval_specs:
        return []

    eff_workers = (os.cpu_count() or 4) if workers is None else max(1, int(workers))
    eff_workers = min(eff_workers, len(eval_specs))

    tasks = [
        (weights, int(seed), str(mode), max_rounds, rule_mode, empirical_freqs)
        for seed, mode in eval_specs
    ]

    if eff_workers <= 1:
        return [_run_episode_worker(t) for t in tasks]

    with ProcessPoolExecutor(max_workers=eff_workers) as executor:
        return list(executor.map(_run_episode_worker, tasks))


def _print_summary(results: Sequence[EpisodeResult], elapsed_s: float) -> None:
    scores = [r.score for r in results]
    combos = [r.max_combo for r in results]
    rounds = [r.rounds_survived for r in results]
    solve_ms = [r.avg_solve_ms for r in results]
    deaths = sum(1 for r in results if r.died)

    print(
        f"\n=== Simulator Summary ({len(results)} games, mode={results[0].mode}, elapsed={elapsed_s:.2f}s) ==="
    )
    print(
        f"Score       : mean={statistics.mean(scores):,.1f} | median={statistics.median(scores):,.1f} | max={max(scores):,}"
    )
    print(
        f"Max Combo   : mean={statistics.mean(combos):.1f} | median={statistics.median(combos):.1f} | max={max(combos)}"
    )
    print(
        f"Rounds      : mean={statistics.mean(rounds):.1f} | median={statistics.median(rounds):.1f} | died={deaths}/{len(results)}"
    )
    print(f"Solve Speed : mean={statistics.mean(solve_ms):.2f} ms/round")


def main() -> None:
    parser = argparse.ArgumentParser(description="Offline Block Blast Simulator")
    parser.add_argument("--games", type=int, default=10, help="Number of episodes to run")
    parser.add_argument("--max-rounds", type=int, default=200, help="Maximum rounds per episode")
    parser.add_argument("--mode", type=str, default="solvable_realistic", choices=VALID_MODES)
    parser.add_argument("--seed", type=int, default=42, help="Base random seed")
    parser.add_argument("--weights", type=str, default=None, help="Path to EvalWeights JSON")
    parser.add_argument("--rule-mode", type=str, default=COMBO_RULE_MODE, choices=("sliding_3", "per_round"))
    parser.add_argument("--empirical-log", type=str, default=None, help="Path to telemetry_pieces.jsonl")
    parser.add_argument(
        "--workers",
        type=int,
        default=os.cpu_count() or 4,
        help="Number of parallel worker processes (1 = single-process)",
    )
    parser.add_argument(
        "--progress-every",
        type=int,
        default=0,
        help="Print live progress every N rounds (used when --games 1)",
    )
    args = parser.parse_args()

    weights = load_weights(args.weights) if args.weights else DEFAULT_WEIGHTS
    empirical_freqs = load_empirical_freqs(args.empirical_log) if args.empirical_log else None
    eval_specs = [(args.seed + i, args.mode) for i in range(args.games)]

    t0 = time.perf_counter()
    if args.games == 1 and args.progress_every > 0:
        results = [
            run_episode(
                weights=weights,
                seed=args.seed,
                mode=args.mode,
                max_rounds=args.max_rounds,
                rule_mode=args.rule_mode,
                empirical_freqs=empirical_freqs,
                progress_every=args.progress_every,
            )
        ]
    else:
        results = evaluate_weights_parallel(
            weights=weights,
            eval_specs=eval_specs,
            max_rounds=args.max_rounds,
            rule_mode=args.rule_mode,
            workers=args.workers,
            empirical_freqs=empirical_freqs,
        )
    elapsed_s = time.perf_counter() - t0

    for i, res in enumerate(results):
        status = "DIED" if res.died else "SURV"
        print(
            f"  [G{i+1:02d} seed={res.seed}] {status} | rounds={res.rounds_survived:3d} | score={res.score:8,d} | "
            f"max_combo={res.max_combo:3d} | lines={res.total_lines:3d} | breaks={res.combo_breaks:2d} | {res.avg_solve_ms:.1f} ms/r",
            flush=True,
        )

    _print_summary(results, elapsed_s)


if __name__ == "__main__":
    main()
