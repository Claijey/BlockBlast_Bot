# Block Blast Bot APK (v3.3 — Universal Android Phone & Tablet)

Standalone native Android APK port of the Grandmaster v3 Block Blast bitboard bot, auto-calibrating for **any Android phone (portrait/landscape), tablet, or foldable** running Android 11–16 (API 30+).

## What's New in v3.3

- **Universal Phone & Tablet Auto-Calibration (`BoardGeometry`):**
  - Automatically detects the exact 8×8 board bounding box, inner grid coordinates (`colX`/`rowY`), tray bounds, and scale-adaptive vision parameters on any screen resolution (`720×1600`, `1080×1920`, `1080×2400`, `1440×3120`, `2000×1200`, `2560×1600`, `1600×2560`, `2208×1768`, `3200×2136`, etc.) in both portrait and landscape modes.
  - Adaptive tray background sampling for wide landscape tablet margins AND narrow portrait phone edges (popup-immune + gradient-safe).
  - Self-calibrating drag lift (`findActualPlacementOffset`) that automatically corrects vertical lift offset if a device shifts piece placement.
  - Density-independent (`dp`) floating popup positioning, rotation-safe overlay re-clamping (`onConfigurationChanged`), and OEM-aware background protection controls.
- **HyperOS / Android 11–16 Accessibility Anti-Kill Fix (v3.2):**
  - Persistent Foreground Service keep-alive active from `onServiceConnected()` until `onUnbind()` (prevents HyperOS PowerKeeper from killing the idle service in background).
  - `android:stopWithTask="false"` + `onTaskRemoved()` protection so swiping the app from Recents keeps the service and floating popup alive.
  - Fixed `cleanupService()` rebind race condition where a stale service instance's `onDestroy()` could clear a newly bound instance's state.
  - 1-tap **Battery Exemption** (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) & **HyperOS Autostart** shortcuts in `MainActivity`, plus persistent `bot_log.txt` tail reload across restarts.
- **Multi-Palette Vision Support (v3.1):** Palette-agnostic `detectVisibleSide`, `readBoardDetailed`, and `readTray` — removes the bright-theme floor so dark navy/obsidian/midnight, pastel, and vertical-gradient themes all work seamlessly.
- **Compact Active-Duration Timer (v3.1):** Lightweight 1-second monospace timer (`00:00` / `H:MM:SS`) in the popup header and main screen showing how long the bot has been running (freezes on OFF, resets on next ON).
- **Floating Popup Window with ON / OFF Toggle:** Auto-opens a compact draggable `TYPE_ACCESSIBILITY_OVERLAY` popup card with a single tactile `● ON / ○ OFF` pill toggle, live `R/C/Score` header, and single-line phase indicator. Main screen also upgraded to a unified ON/OFF toggle with live Score display.
- **Android 14–16 / HyperOS Accessibility Service Fixes:**
  - Clean `onUnbind()` lifecycle cleanup + lazy `captureExecutor` recreation (prevents zombie service or `RejectedExecutionException` after HyperOS unbind/rebind).
  - Android 14+ safe notification handling (avoids calling `startForeground()` inside `AccessibilityService` on API 34–36 without a foreground service type).
  - **Atomic single-stroke `GestureDescription`** (`willContinue = false` + explicit `mainHandler`) replacing the flaky 3-stage `continueStroke()` chain, with adaptive 2-stage fallback on piece bounce-back.
  - Adaptive `takeScreenshot()` rate-limit ceiling raised to `1150ms` with automatic recovery + fast 1-frame verification on non-clearing intermediate moves.
  - `MainActivity` detects the HyperOS "enabled in Settings but system-disconnected" state and shows an explicit recovery prompt.
- **Grandmaster v3 Solver (`BlockBlastSolver.java`):**
  - O(1) bitboard evaluation tailored to `libtask.so` (`func_death_blcok` disjoint `3x3`/`1x5`/`5x1` shields, `LimitHighCombo` `minGap >= 5` defense, `LimitSmallBlock` exact 1-, 2-, and 3-cell enclosed cavity penalties).
  - Exact 3-move sliding `combo` + `movesSinceClear` tracking, super-linear multi-clear scaling, and `12..26` combo ammo occupancy band.
  - Canonical 62-shape tray validation (`isValidBlockShape`) + `<= 18px` diagonal seam merge.
  - Duplicate-permutation skipping, lossless ply-2 transposition table, tiered `InstinctHard` rescue, and highest-scoring partial fallback.

## Build

```bash
bash build.sh
```

Produces `BlockBlastBot.apk` (versionCode `3`, versionName `3.0`, signed with existing `debug.keystore` for in-place update over v2.0) and copies it to `/storage/emulated/0/Download/BlockBlastBot.apk`.
