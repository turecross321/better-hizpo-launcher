# Project Instructions — better-hizpo-launcher

## Agent Workflow
- Use **Antigravity** agents by default.
- **Gemini 4 Neon** always does the planning, architecture, and review.
- **Gemini 4 Hydrogen** executes the implementation, benchmarks, and device testing.
- Do not run concurrent agents that build or install to the head unit at the same time.

## Engineering Requirements
- **Smooth & Animated UI (mandatory)**: every single part of the UI must be smooth and animated — never use abrupt visibility pops, hard layout snaps, or un-interpolated state jumps. Use `Ui`'s shared motion helpers (`Ui.OUT`, `Ui.IN`, `Ui.POP`, `Ui.EASE`, `Ui.panelIn`/`panelOut`, `Ui.slideIn`/`slideOut`, `Ui.sheetIn`/`sheetOut`, `Ui.popIn`/`popOut`, `Ui.fade`) for all tab switches, panels, overlays, dialogs, sliders, toggles, segmented controls, list/card reflows, and wake/sleep transitions. All animations must run at locked 60 fps using GPU hardware layers (`withLayer()`), frame-aligned enter starts (`onPreDraw` + `postOnAnimation` when transitioning from `GONE`), and zero main-thread I/O, IPC, bitmap decoding, or per-frame allocations.
- **Locked 60 fps** on the head unit (`192.168.1.143:5555`, Allwinner Android 10): no heavy shaders or ACES tone mapping on map materials, no GL-thread or main-thread parsing/allocations.
- **Zero misleading navigation arrows**: never draw a guidance wall or guard if uncertain (`0` wrong walls and `0` guard-route overlaps across all 5 benchmark seeds). Fail safe (draw nothing) when ambiguous or stale.
- **Offline-first in the car**: the head unit has no SIM and wireless Android Auto uses the phone's Wi-Fi hotspot, so map tiles and bundled test routes must work completely offline from disk cache.
- **Long-term goal**: replace the full navigation app interface inside the launcher (universal search bar letting the user pick which nav app to search through, warnings/hazards, road-closure overlays like Waze). Android Auto is handled by our custom `aa-receiver` module (replacing Z-Link).
- **No git commits** unless explicitly requested.

## Head Unit Testing Gotchas
- **ADB (home LAN):** `adb connect 192.168.1.143:5555`, install with `./tools/launcher.sh install`.
- **ADB (live while driving, via Pi 5 Car Bridge tunnel):** when running on the Pi 5 (`tureservers`), check if the car is connected via `adb connect 127.0.0.1:15555 && adb -s 127.0.0.1:15555 get-state`.
  - Read-only inspection (`logcat -d`, `dumpsys`, `screencap`, reading prefs/files) is always allowed.
  - **Never** run `adb install`, `am force-stop`, `pm disable/enable`, or `./tools/launcher.sh install` / `./tools/aa-receiver.sh install` over `127.0.0.1:15555` without explicit user confirmation first — build & run unit tests (`./gradlew testDebugUnitTest`), report what is ready, and wait for the user to confirm applying the update.
- **Car Bridge protocol (`[CAR ...]` messages):**
  - Questions / log checks / chat → answer directly; start reply with `MODE: ANSWER` and `SPOKEN: <1-2 sentences for TTS>`.
  - Code / AA / system change requests → inspect only (no edits yet); start reply with `MODE: PLAN`, `TARGETS: launcher|aa-receiver|both|system`, and `SPOKEN: <1-2 sentence plan for TTS>`, followed by brief steps.
  - On `[CAR APPROVED ...]`: implement, run unit tests (+ `route_bench.sh` if nav changed), build `assembleDebug`, do **not** install/restart, and start reply with `MODE: READY_TO_APPLY`, `TARGETS: ...`, and `SPOKEN: <1-2 sentence summary>`.
- **Z-Link must be disabled (never deleted):** when deploying `aa-receiver`, always run `./tools/aa-receiver.sh enable` so `com.zjinnova.zlink` is disabled (`pm disable-user`) and does not run alongside `dev.hizpo.aa`. Never uninstall or delete Z-Link from the head unit (`./tools/aa-receiver.sh restore-zlink` restores it).
- **Never** send `ACTION_KEY_VALUE` via `adb` (blanks the unit screen); test stalk keys via `--es open` instead.
- Always reset debug overrides (`--es sim off --es nav off --es gps off --es map 0`) and leave `dev.hizpo.launcher/.HomeActivity` in the foreground after testing.
- Cached 40-tile MVT corpus for benchmarking lives at `dump/maptiles` (`MVT_DIR=dump/maptiles tools/route_bench.sh`).
- **Private assets (3D car `.glb` + benchmark `dump/maptiles`):** stored in private repo `git@github.com:turecross321/hizpo-private-assets.git` so the main repo stays public. On any fresh clone or worktree missing `launcher/app/src/main/assets/model/*.glb` or `dump/maptiles`, run `./tools/sync-assets.sh pull` (`./tools/sync-assets.sh push` to publish model updates).

## Remote Pixel 6 ADB & Android Signing
- **Remote Pixel 6 ADB (`phone-adb`):** check with `phone-adb status` or wait with `phone-adb wait --timeout 120` (user taps **Enable Remote ADB** in Phone ADB Gate on the Pixel 6; 0% idle battery). Uses fixed serial `adb -s 127.0.0.1:15556` (distinct from head unit `127.0.0.1:15555`), works over Wi-Fi and 5G via `wss://phone-adb.ture.fish/ws/phone`, and should be closed with `phone-adb disconnect` when done.
- **Android Build Keystore:** always sign all Android builds with `~/.android/debug.keystore` (`SHA-256: BD:B8:90:8F:...`, alias `androiddebugkey`) unless specified otherwise.

## Key Docs
- Current status & backlog: `docs/handoff.md`
- Driving map & guidance architecture: `docs/navigation-map.md`
- Route benchmark history: `docs/route-bench.md`
- Accuracy research & prototypes: `docs/accuracy-ideas.md`
- Legacy Z-Link reverse engineering (historical, replaced by `aa-receiver/`): `docs/zlink.md`
- CAN bus API: `docs/can-api.md`
