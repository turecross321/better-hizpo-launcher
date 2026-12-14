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
- **ADB:** `adb connect 192.168.1.143:5555`, install with `./tools/launcher.sh install`.
- **Z-Link must be disabled (never deleted):** when deploying `aa-receiver`, always run `./tools/aa-receiver.sh enable` so `com.zjinnova.zlink` is disabled (`pm disable-user`) and does not run alongside `dev.hizpo.aa`. Never uninstall or delete Z-Link from the head unit (`./tools/aa-receiver.sh restore-zlink` restores it).
- **Never** send `ACTION_KEY_VALUE` via `adb` (blanks the unit screen); test stalk keys via `--es open` instead.
- Always reset debug overrides (`--es sim off --es nav off --es gps off --es map 0`) and leave `dev.hizpo.launcher/.HomeActivity` in the foreground after testing.
- Cached 40-tile MVT corpus for benchmarking lives at `dump/maptiles` (`MVT_DIR=dump/maptiles tools/route_bench.sh`).

## Key Docs
- Current status & backlog: `docs/handoff.md`
- Driving map & guidance architecture: `docs/navigation-map.md`
- Route benchmark history: `docs/route-bench.md`
- Accuracy research & prototypes: `docs/accuracy-ideas.md`
- Legacy Z-Link reverse engineering (historical, replaced by `aa-receiver/`): `docs/zlink.md`
- CAN bus API: `docs/can-api.md`
