import os
import sys
import unittest
from unittest.mock import patch

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import blockblast_bot as bb


def make_board(cells):
    b = 0
    for r, c in cells:
        b |= 1 << (r * 8 + c)
    return b


def make_piece(cells):
    return {
        "cells": cells,
        "h": max(r for r, _ in cells) + 1,
        "w": max(c for _, c in cells) + 1,
        "ncells": len(cells),
    }


class TestComboState(unittest.TestCase):
    def test_sliding_3_keep_and_increment(self):
        s = bb.ComboState(rule_mode="sliding_3")
        s, broke = bb.step_combo(s, 1)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (1, 0, False))

        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (1, 1, False))

        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (1, 2, False))

        # 3rd move clears -> combo preserved & incremented
        s, broke = bb.step_combo(s, 2)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (2, 0, False))

    def test_sliding_3_break_on_third_empty(self):
        s = bb.ComboState(streak=5, moves_since_clear=0, rule_mode="sliding_3")
        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (5, 1, False))

        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (5, 2, False))

        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (0, 0, True))

        # Subsequent empty moves when streak == 0 do not break
        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (0, 0, False))

    def test_sliding_3_end_round_is_noop(self):
        s = bb.ComboState(streak=4, moves_since_clear=2, rule_mode="sliding_3")
        s2, broke = bb.end_round_combo(s, 0)
        self.assertEqual(s2, s)
        self.assertFalse(broke)

    def test_per_round_break_and_keep(self):
        s = bb.ComboState(streak=3, moves_since_clear=0, rule_mode="per_round")
        for expected_msc in (1, 2, 3):
            s, broke = bb.step_combo(s, 0)
            self.assertEqual((s.streak, s.moves_since_clear, broke), (3, expected_msc, False))

        # 0 lines in round -> breaks at round end
        s_end, broke = bb.end_round_combo(s, 0)
        self.assertEqual((s_end.streak, s_end.moves_since_clear, broke), (0, 0, True))

        # >= 1 line in round -> keeps streak and resets msc
        s = bb.ComboState(streak=2, moves_since_clear=0, rule_mode="per_round")
        s, broke = bb.step_combo(s, 1)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (3, 0, False))
        s, broke = bb.step_combo(s, 0)
        self.assertEqual((s.streak, s.moves_since_clear, broke), (3, 1, False))
        s_end, broke = bb.end_round_combo(s, 1)
        self.assertEqual((s_end.streak, s_end.moves_since_clear, broke), (3, 0, False))

    def test_invalid_rule_mode_raises(self):
        bad = bb.ComboState(streak=1, moves_since_clear=0, rule_mode="invalid")
        with self.assertRaises(ValueError):
            bb.step_combo(bad, 0)
        with self.assertRaises(ValueError):
            bb.end_round_combo(bad, 0)


class TestEvalBoard(unittest.TestCase):
    def test_backwards_compatibility_default_arg(self):
        b = make_board([(0, c) for c in range(7)] + [(1, c) for c in range(7)])
        self.assertEqual(bb.eval_board(b), bb.eval_board(b, bb.ComboState()))
        self.assertEqual(bb.eval_board(0), 900.0)

    def test_empty_board_low_vs_high_streak(self):
        score_low = bb.eval_board(0, bb.ComboState(streak=0, moves_since_clear=0))
        score_high = bb.eval_board(0, bb.ComboState(streak=25, moves_since_clear=0))
        self.assertGreater(score_low, 0.0)
        self.assertLess(score_high, 0.0)
        self.assertGreater(score_low, score_high)

    def test_ammo_rich_safe_board_beats_empty_at_high_streak(self):
        safe_ammo_board = make_board(
            [(0, c) for c in range(7)] + [(1, c) for c in range(7)] + [(2, 0), (2, 1)]
        )
        st = bb.ComboState(streak=25, moves_since_clear=1)
        self.assertGreater(bb.eval_board(safe_ammo_board, st), bb.eval_board(0, st))

    def test_adjacent_vs_separated_6_cell_row_and_col(self):
        st = bb.ComboState(streak=15, moves_since_clear=1)

        # Row 0: adjacent gaps at (0,6),(0,7) vs separated gaps at (0,3),(0,7)
        row_adj = make_board([(0, 0), (0, 1), (0, 2), (0, 3), (0, 4), (0, 5)])
        row_sep = make_board([(0, 0), (0, 1), (0, 2), (0, 4), (0, 5), (0, 6)])
        self.assertGreater(bb.eval_board(row_adj, st), bb.eval_board(row_sep, st))

        # Col 0: adjacent gaps at (6,0),(7,0) vs separated gaps at (3,0),(7,0)
        col_adj = make_board([(0, 0), (1, 0), (2, 0), (3, 0), (4, 0), (5, 0)])
        col_sep = make_board([(0, 0), (1, 0), (2, 0), (4, 0), (5, 0), (6, 0)])
        self.assertGreater(bb.eval_board(col_adj, st), bb.eval_board(col_sep, st))

    def test_survivability_always_beats_combo_ammo(self):
        # Grid dots block every possible 3x3 placement
        danger = make_board([(r, c) for r in (2, 5) for c in (2, 5)])
        self.assertEqual(sum(1 for _, _, m in bb.KILLER_3X3 if (danger & m) == 0), 0)

        safe = make_board([(0, c) for c in range(7)] + [(1, c) for c in range(7)] + [(2, 0), (2, 1)])
        st = bb.ComboState(streak=50, moves_since_clear=2)
        self.assertLess(bb.eval_board(danger, st), bb.eval_board(safe, st))


class TestSolveRound(unittest.TestCase):
    def test_urgent_move1_combo_rescue(self):
        b = make_board([(0, c) for c in range(7)] + [(1, c) for c in range(7)] + [(2, 0), (2, 1)])
        pieces = [
            make_piece([(0, 0)]),
            make_piece([(0, 0), (0, 1)]),
            make_piece([(0, 0), (1, 0)]),
        ]
        plan = bb.solve_round(b, pieces, combo_state=bb.ComboState(streak=30, moves_since_clear=2))
        self.assertEqual(len(plan), 3)
        self.assertGreater(plan[0][3], 0, "Expected urgent clear on move 1 when msc=2")

    def test_late_clear_preference_for_buffer(self):
        b = make_board([(0, c) for c in range(7)] + [(7, c) for c in range(6)])
        pieces = [
            make_piece([(0, 0)]),
            make_piece([(0, 0), (0, 1), (1, 0), (1, 1)]),
            make_piece([(0, 0), (0, 1), (1, 0), (1, 1)]),
        ]
        st0 = bb.ComboState(streak=15, moves_since_clear=0)
        plan = bb.solve_round(b, pieces, combo_state=st0)
        self.assertEqual(len(plan), 3)

        st = st0
        for step in plan:
            st, _ = bb.step_combo(st, step[3])
        self.assertGreater(plan[2][3], 0, "Expected clear on move 3 to maximize next-round buffer")
        self.assertEqual(st.moves_since_clear, 0)

    def test_sacrifice_combo_instead_of_suicide(self):
        # Only (3,7) clears row 3 with a 3x1 vertical piece, and it destroys the sole remaining 3x3 at (5,5)
        cells = [(3, c) for c in range(7)] + [(2, 2), (2, 5), (2, 7), (4, 2), (4, 5), (5, 2), (5, 4)]
        b = make_board(cells)
        piece_3x1 = make_piece([(0, 0), (1, 0), (2, 0)])

        plan = bb.solve_round(b, [piece_3x1], combo_state=bb.ComboState(streak=30, moves_since_clear=2))
        self.assertEqual(len(plan), 1)
        final_b = plan[0][4]
        final_fit_3x3 = sum(1 for _, _, m in bb.KILLER_3X3 if (final_b & m) == 0)
        self.assertGreaterEqual(final_fit_3x3, 1, "Bot should preserve 3x3 survivability over combo")
        self.assertEqual(plan[0][3], 0)

    def test_exhaustive_fallback_preserves_combo_state(self):
        # Verify exhaustive=True directly respects combo_state
        b = make_board([(0, c) for c in range(7)] + [(1, c) for c in range(7)] + [(2, 0), (2, 1)])
        pieces = [make_piece([(0, 0)]), make_piece([(0, 0), (0, 1)])]
        st = bb.ComboState(streak=25, moves_since_clear=2)
        plan = bb.solve_round(b, pieces, combo_state=st, exhaustive=True)
        self.assertEqual(len(plan), 2)
        self.assertGreater(plan[0][3], 0)

        # Verify recursive exhaustive fallback forwards combo_state=s0 when pruned search finds no path
        # Use a 2-piece unsolvable board where pruned search returns None and triggers exhaustive=True
        full_except_one = ((1 << 64) - 1) ^ 1
        two_2x2 = [
            make_piece([(0, 0), (0, 1), (1, 0), (1, 1)]),
            make_piece([(0, 0), (0, 1), (1, 0), (1, 1)]),
        ]
        orig_solve = bb.solve_round
        calls = []

        def spy_solve(board, pcs, combo_state=None, exhaustive=False, weights=bb.DEFAULT_WEIGHTS):
            calls.append((combo_state, exhaustive))
            return orig_solve(board, pcs, combo_state=combo_state, exhaustive=exhaustive, weights=weights)

        with patch.object(bb, "solve_round", side_effect=spy_solve):
            bb.solve_round(full_except_one, two_2x2, combo_state=st, exhaustive=False)

        self.assertEqual(len(calls), 2)
        self.assertEqual(calls[0], (st, False))
        self.assertEqual(calls[1], (st, True))

    def test_apply_move_bitwise_matches_naive(self):
        import random

        rng = random.Random(12345)
        for _ in range(300):
            # Build boards with high occupancy so rows/cols frequently clear simultaneously
            board = 0
            for bit in range(64):
                if rng.random() < 0.72:
                    board |= 1 << bit
            empty_bits = [i for i in range(64) if not (board & (1 << i))]
            if not empty_bits:
                continue
            k = rng.randint(1, min(5, len(empty_bits)))
            mask = 0
            for b_idx in rng.sample(empty_bits, k):
                mask |= 1 << b_idx

            nb_fast, lines_fast = bb.apply_move(board, mask)

            nb_ref = board | mask
            clear_mask = 0
            lines_ref = 0
            for rm in bb.ROW_MASKS:
                if (nb_ref & rm) == rm:
                    clear_mask |= rm
                    lines_ref += 1
            for cm in bb.COL_MASKS:
                if (nb_ref & cm) == cm:
                    clear_mask |= cm
                    lines_ref += 1
            nb_ref &= ~clear_mask

            self.assertEqual((nb_fast, lines_fast), (nb_ref, lines_ref))

    def test_solve_round_deduplicates_identical_pieces(self):
        # Three identical 2x2 pieces should only evaluate 1 unique permutation (not 6)
        pieces = [make_piece([(0, 0), (0, 1), (1, 0), (1, 1)]) for _ in range(3)]
        plan = bb.solve_round(0, pieces, combo_state=bb.ComboState())
        self.assertEqual(len(plan), 3)
        self.assertEqual(sorted(step[0] for step in plan), [0, 1, 2])


if __name__ == "__main__":
    unittest.main()
