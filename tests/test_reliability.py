import json
import os
import sys
import tempfile
import unittest

import numpy as np

# Ensure project root is importable when running `python -m unittest discover -s tests`
PROJECT_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if PROJECT_ROOT not in sys.path:
    sys.path.insert(0, PROJECT_ROOT)

import blockblast_bot as bb


def _make_sample_pieces():
    return [
        {"cx": 1200.0, "cy": 1750.0, "h": 1, "w": 1, "cells": [(0, 0)], "ncells": 1},
        {"cx": 1600.0, "cy": 1750.0, "h": 1, "w": 1, "cells": [(0, 0)], "ncells": 1},
        {"cx": 2000.0, "cy": 1750.0, "h": 1, "w": 1, "cells": [(0, 0)], "ncells": 1},
    ]


class TestClosedLoopExecution(unittest.TestCase):
    def setUp(self):
        self.pieces = _make_sample_pieces()
        self.start_board = 0
        self.b1 = 1 << 0
        self.b2 = self.b1 | (1 << 1)
        self.b3 = self.b2 | (1 << 2)
        self.plan = [
            (0, 0, 0, 0, self.b1),
            (1, 0, 1, 1, self.b2),
            (2, 0, 2, 0, self.b3),
        ]

    def test_verified_all_steps_ok(self):
        cmds = []
        reads = iter([self.b1, self.b2, self.b3])
        outcome = bb.execute_plan_verified(
            self.pieces,
            self.plan,
            self.start_board,
            lambda: next(reads),
            cmd_runner=cmds.append,
        )
        self.assertEqual(outcome.status, "OK")
        self.assertEqual(outcome.steps_executed, 3)
        self.assertEqual(outcome.retries, 0)
        self.assertEqual(outcome.last_actual_board, self.b3)
        self.assertEqual(outcome.lines_cleared_est, 1)
        self.assertEqual(len(cmds), 3)

    def test_missed_first_move_recovers_with_slow_retry(self):
        cmds = []
        reads = iter([self.start_board, self.b1, self.b2, self.b3])
        outcome = bb.execute_plan_verified(
            self.pieces,
            self.plan,
            self.start_board,
            lambda: next(reads),
            cmd_runner=cmds.append,
        )
        self.assertEqual(outcome.status, "RETRIED_OK")
        self.assertEqual(outcome.steps_executed, 3)
        self.assertEqual(outcome.retries, 1)
        self.assertEqual(outcome.last_actual_board, self.b3)
        self.assertEqual(len(cmds), 4)
        self.assertIn("sleep 0.1 &&", cmds[1])
        self.assertIn("sleep 0.16 &&", cmds[1])

    def test_drifted_first_move_aborts_remaining_and_replans(self):
        cmds = []
        drifted_board = 1 << 9
        reads = iter([drifted_board])
        outcome = bb.execute_plan_verified(
            self.pieces,
            self.plan,
            self.start_board,
            lambda: next(reads),
            cmd_runner=cmds.append,
        )
        self.assertEqual(outcome.status, "REPLAN")
        self.assertEqual(outcome.steps_executed, 0)
        self.assertEqual(outcome.retries, 0)
        self.assertEqual(outcome.last_actual_board, drifted_board)
        self.assertEqual(len(cmds), 1)

    def test_retry_still_fails_triggers_replan(self):
        cmds = []
        reads = iter([self.start_board, self.start_board])
        outcome = bb.execute_plan_verified(
            self.pieces,
            self.plan,
            self.start_board,
            lambda: next(reads),
            cmd_runner=cmds.append,
        )
        self.assertEqual(outcome.status, "REPLAN")
        self.assertEqual(outcome.steps_executed, 0)
        self.assertEqual(outcome.retries, 1)
        self.assertEqual(len(cmds), 2)

    def test_adaptive_mode_triggers_on_risk_factors(self):
        self.assertTrue(bb.should_use_verified_mode(0, 0, 0, "verified"))
        self.assertFalse(bb.should_use_verified_mode((1 << 40) - 1, 50, 2, "batch"))
        self.assertFalse(bb.should_use_verified_mode((1 << 35) - 1, 14, 0, "adaptive"))
        # High combo
        self.assertTrue(bb.should_use_verified_mode(0, 15, 0, "adaptive"))
        # High occupancy
        self.assertTrue(bb.should_use_verified_mode((1 << 36) - 1, 0, 0, "adaptive"))
        # Recent sync issue
        self.assertTrue(bb.should_use_verified_mode(0, 0, 1, "adaptive"))

    def test_batch_execute_plan_sends_single_command(self):
        cmds = []
        bb.execute_plan(self.pieces, self.plan, cmd_runner=cmds.append)
        self.assertEqual(len(cmds), 1)


class TestSyncMonitor(unittest.TestCase):
    def test_backoff_and_recovery_ladder(self):
        mon = bb.SyncMonitor(target_profile="turbo", backoff_window=5, backoff_threshold=2, recover_clean_streak=20)

        neutral = mon.record(None, 0b101)
        self.assertTrue(neutral["synced"])
        self.assertIsNone(neutral["profile_changed"])

        # 2 mismatches -> turbo -> balanced
        r1 = mon.record(0b0011, 0b0001)
        self.assertFalse(r1["synced"])
        self.assertEqual(r1["mismatch_bits"], 1)
        self.assertEqual(r1["delta_occ"], -1)
        self.assertEqual(mon.current_profile, "turbo")
        self.assertEqual(mon.recent_sync_issues, 2)

        r2 = mon.record(0b0011, 0b0111)
        self.assertFalse(r2["synced"])
        self.assertEqual(r2["profile_changed"], ("turbo", "balanced"))
        self.assertEqual(mon.current_profile, "balanced")

        # 2 more mismatches -> balanced -> safe
        mon.record(0b1111, 0b0000)
        r4 = mon.record(0b1111, 0b0001)
        self.assertEqual(r4["profile_changed"], ("balanced", "safe"))
        self.assertEqual(mon.current_profile, "safe")
        self.assertEqual(mon.total_mismatches, 4)

        # 20 clean rounds -> safe -> balanced
        for _ in range(19):
            res = mon.record(0b1010, 0b1010)
            self.assertTrue(res["synced"])
            self.assertIsNone(res["profile_changed"])
        res20 = mon.record(0b1010, 0b1010)
        self.assertEqual(res20["profile_changed"], ("safe", "balanced"))
        self.assertEqual(mon.current_profile, "balanced")
        self.assertEqual(mon.recent_sync_issues, 0)

        # 20 more clean rounds -> balanced -> turbo
        for _ in range(19):
            res = mon.record(0b1010, 0b1010)
            self.assertIsNone(res["profile_changed"])
        res40 = mon.record(0b1010, 0b1010)
        self.assertEqual(res40["profile_changed"], ("balanced", "turbo"))
        self.assertEqual(mon.current_profile, "turbo")

        # Never exceeds target_profile
        for _ in range(25):
            res = mon.record(0b1010, 0b1010)
            self.assertIsNone(res["profile_changed"])
        self.assertEqual(mon.current_profile, "turbo")


class TestRecoveryManager(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.gameplay_img = np.full((2136, 3200, 3), 150, dtype=np.uint8)
        cls.dark_img = np.full((2136, 3200, 3), 10, dtype=np.uint8)
        cls.overlay_img = np.full((2136, 3200, 3), 200, dtype=np.uint8)
        cls.overlay_img[600:1200, 820:920] = np.resize(
            np.array([0, 255, 0, 255], dtype=np.uint8), (600, 100, 3)
        )

    def test_classify_screen_states(self):
        self.assertEqual(bb.classify_screen(self.gameplay_img), "GAMEPLAY")
        self.assertEqual(bb.classify_screen(self.dark_img), "DARK_OR_LOCKED")
        self.assertEqual(bb.classify_screen(self.overlay_img), "OVERLAY_OR_MENU")

    def test_transient_overlay_recovers(self):
        now = [0.0]
        sleeps = []

        def fake_sleep(dt):
            sleeps.append(dt)
            now[0] += dt

        rm = bb.RecoveryManager(
            max_recovery_wait=15.0,
            poll_interval=1.0,
            sleep_fn=fake_sleep,
            clock_fn=lambda: now[0],
        )
        frames = iter([self.overlay_img, self.overlay_img, self.overlay_img, self.gameplay_img])
        ok, state, img = rm.wait_for_gameplay(lambda: next(frames))
        self.assertTrue(ok)
        self.assertEqual(state, "GAMEPLAY")
        self.assertIs(img, self.gameplay_img)
        self.assertEqual(len(sleeps), 3)

    def test_permanent_overlay_times_out_cleanly(self):
        rm = bb.RecoveryManager(max_recovery_wait=5.0, poll_interval=1.0, sleep_fn=lambda _: None)
        ok, state, img = rm.wait_for_gameplay(lambda: self.overlay_img)
        self.assertFalse(ok)
        self.assertEqual(state, "OVERLAY_OR_MENU")
        self.assertIs(img, self.overlay_img)

    def test_dark_screen_triggers_single_wakeup_and_recovers(self):
        wakes = []
        rm = bb.RecoveryManager(max_recovery_wait=5.0, poll_interval=1.0, sleep_fn=lambda _: None)
        frames = iter([self.dark_img, self.dark_img, self.gameplay_img])
        ok, state, _ = rm.wait_for_gameplay(lambda: next(frames), on_dark_fn=lambda: wakes.append(1))
        self.assertTrue(ok)
        self.assertEqual(state, "GAMEPLAY")
        self.assertEqual(len(wakes), 1)

    def test_transient_error_exponential_backoff_and_limit(self):
        sleeps = []
        restarts = []
        rm = bb.RecoveryManager(max_consecutive_errors=5, sleep_fn=sleeps.append)
        for _ in range(5):
            self.assertTrue(
                rm.handle_transient_error(RuntimeError("rish timeout"), restart_fn=lambda: restarts.append(1))
            )
        self.assertEqual(sleeps, [1.0, 2.0, 4.0, 8.0, 8.0])
        self.assertEqual(len(restarts), 5)

        # 6th consecutive error exceeds limit -> stop
        self.assertFalse(
            rm.handle_transient_error(RuntimeError("rish timeout"), restart_fn=lambda: restarts.append(1))
        )

        # Reset allows recovery again
        rm.reset_errors()
        self.assertEqual(rm.consecutive_errors, 0)
        self.assertTrue(rm.handle_transient_error(RuntimeError("rish timeout")))


class TestStateAndDumper(unittest.TestCase):
    def test_run_state_store_atomic_save_load_and_corruption_tolerance(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            state_path = os.path.join(tmpdir, "run_state.json")
            store = bb.RunStateStore(path=state_path)

            # Missing file returns None
            self.assertIsNone(store.load())

            payload = {
                "rounds_done": 142,
                "est_score": 98765,
                "combo_state": {"streak": 27, "moves_since_clear": 1, "rule_mode": "sliding_3"},
                "timing_profile": "balanced",
                "sync_mismatches": 3,
            }
            store.save(payload)
            self.assertFalse(os.path.exists(f"{state_path}.tmp"))
            self.assertEqual(store.load(), payload)

            # Corrupted JSON returns None without raising
            with open(state_path, "w", encoding="utf-8") as f:
                f.write("{corrupt json!!!")
            self.assertIsNone(store.load())

    def test_debug_dumper_rotation_and_report_contents(self):
        with tempfile.TemporaryDirectory() as tmpdir:
            dump_root = os.path.join(tmpdir, "debug_dumps")
            dumper = bb.DebugDumper(base_dir=dump_root, max_dumps=20)
            tiny_img = np.zeros((16, 16, 3), dtype=np.uint8)

            last_dir = None
            for i in range(25):
                last_dir = dumper.dump(
                    round_i=i,
                    reason="SYNC_WARN",
                    img=tiny_img if i == 24 else None,
                    expected_board=0b101,
                    actual_board=0b111,
                    pieces=_make_sample_pieces(),
                    plan=[(0, 0, 0, 0, 0b101)],
                    extra={"timing_profile": "turbo"},
                )

            subdirs = [
                name for name in os.listdir(dump_root) if os.path.isdir(os.path.join(dump_root, name))
            ]
            self.assertEqual(len(subdirs), 20)
            self.assertIsNotNone(last_dir)

            report_path = os.path.join(last_dir, "report.json")
            self.assertTrue(os.path.isfile(report_path))
            with open(report_path, "r", encoding="utf-8") as f:
                report = json.load(f)

            self.assertEqual(report["round"], 24)
            self.assertEqual(report["reason"], "SYNC_WARN")
            self.assertEqual(report["expected_board_ascii"][0], "#.#.....")
            self.assertEqual(report["actual_board_ascii"][0], "###.....")
            self.assertEqual(len(report["expected_board_ascii"]), 8)
            self.assertEqual(report["extra"]["timing_profile"], "turbo")

            if bb.Image is not None:
                self.assertTrue(os.path.isfile(os.path.join(last_dir, "screen.png")))

    def test_save_debug_frame_creates_missing_parent_dir(self):
        if bb.Image is None:
            self.skipTest("Pillow not installed")
        with tempfile.TemporaryDirectory() as tmpdir:
            nested = os.path.join(tmpdir, "nested", "screens", "test.png")
            tiny_img = np.zeros((16, 16, 3), dtype=np.uint8)
            bb.save_debug_frame(tiny_img, nested)
            self.assertTrue(os.path.isfile(nested))


if __name__ == "__main__":
    unittest.main()
