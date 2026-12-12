# Block Blast Bot v4.0 — Universal Android APK

Standalone native Android Accessibility APK combining:
- **Grandmaster v4 Unified Solver (`BlockBlastSolver.java` + `SolverWeights.java`):** Sep-CMA-ES optimized weights + O(1) SWAR bitboards + `libtask.so` defenses (`iso2`/`iso3` enclosed cavities, `LimitHighCombo` `minGap >= 5`, shield overlap) + urgent combo beam expansion (`msc >= 2`) + lossless ply-2 transposition table + tiered `InstinctHard` rescue.
- **Universal Multi-Device Auto-Calibration (`DeviceCalibration.java` + `CalibrationStore.java`):** Works on **any Android phone (portrait)** and **any tablet (landscape)** with zero manual coordinates, plus automatic closed-loop drag self-calibration on the first move.
- **Multi-Palette & 62-Shape Vision (`BoardVision.java`):** Supports dark/navy, pastel, and vertical-gradient themes, monochrome fever-board protection, and canonical 62-shape tray validation.
- **Self-Healing Reliability (`SyncMonitor.java` + `BlockBlastAccessibilityService.java`):** Adaptive `Turbo / Dengeli / Güvenli` speed ladder, 15s overlay/ad recovery grace period, Android 14–16 / HyperOS Foreground keep-alive, `onUnbind` rebind race fix, and atomic `GestureDescription`.

## Quick Build

- **GitHub Actions (Recommended, zero local SDK setup):** Push to GitHub and download `BlockBlastBot-v4.0-universal-apk` from the **Actions** tab.
- **Windows PowerShell:** `cd android-app; .\build.ps1`
- **Linux / macOS / Termux:** `cd android-app && bash build.sh`
