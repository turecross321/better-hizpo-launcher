# Car Electronics & Windshield Risk LED Plan ("206 IO Hub")

> **Status: Planned / Deferred** — Architecture and wiring design only. Do **not** implement firmware, Android USB host code, or hardware integration until explicitly requested.

## 1. Goal & Motivation

Extend the Peugeot 206 CC head unit (`better-hizpo-launcher`) from a purely passive CAN-bus display into a **bidirectional automotive electronics controller and sensor hub** that can:

1. **Drive visual & physical outputs** directly from live launcher telemetry — starting with a compact **windshield-mounted RGB risk LED** for road-hazard alerts (`RoadRiskState`: black ice, wildlife zones, serious incidents, overspeed, thermal warnings) and scaling to auxiliary relays (Hella Rallye 3000 spotlights, footwell ambient RGB, cooling fan PWM, piezo chime).
2. **Read real hardware inputs** that the Peugeot 206 VAN/CAN bus or aftermarket head-unit CAN box does not report (true high-beam stalk state, 206 CC convertible roof latch, handbrake switch, 12 V battery voltage, tactile console buttons / rotary encoder, ambient lux, cabin temperature/humidity, and 6-axis IMU).

---

## 2. K2401 Head-Unit Hardware Constraint (Why Wired USB-CDC, Not BLE)

- On the Allwinner K2401 head unit, the vendor Bluetooth daemon (`gocsdk_8800`) owns the Bluetooth radio and blocks standard Android BLE/SPP stacks.
- **Chosen transport:** **Wired USB-CDC Serial (115200 baud)** plugged into one of the spare **rear USB-A pigtails** on the head unit via Android's standard `UsbManager` (USB Host API).
- **Why USB-CDC wins in a car:**
  - `< 2 ms` end-to-end latency (instant LED pulse on hazard or button press).
  - Powered directly from the head unit's ACC-switched 5 V USB rail — **0 mA parasitic battery draw** when parked.
  - Zero pairing flakiness, zero RF interference with wireless Android Auto SoftAP, and survives deep sleep / wake cleanly.

---

## 3. Phased Rollout

### Phase 1 — Windshield High-Risk LED (Zero Car 12 V Wiring)

A completely plug-and-play USB accessory that requires no tapping into the car's electrical harness.

- **Hardware BOM (~10–15 EUR):**
  - **MCU:** Seeed XIAO ESP32-S3, XIAO ESP32-C3, or XIAO RP2040 (native USB-CDC, tiny 21 × 17.5 mm footprint, 5 V USB powered).
  - **LED:** 1–3× individually addressable **WS2812B / SK6812** RGB(W) LEDs mounted inside a small 3D-printed **matte-black anti-glare hood** tucked into the lower windshield corner / A-pillar trim (angled toward the driver, shielded so it never reflects on the glass at night).
  - **Protection:** `330 Ω` series resistor on the LED data line + `100 µF` decoupling capacitor across 5 V / GND.
- **Behavior & Launcher Mapping:**
  - Auto-dimmed in real time using `HomeState.night` (e.g., max brightness `200/255` in day mode, `28/255` in night mode so it never ruins night vision).
  - Priority-ordered visual language driven by `RoadRiskState` + launcher alerts:
    | Priority | Trigger | Pattern | Color |
    | --- | --- | --- | --- |
    | 1 (Highest) | Confirmed black ice / serious incident ahead (`score >= 7`) | Fast pulse (2 Hz) | Red (`#FF2A2A`) or Ice-Blue/Red alternating for confirmed ice |
    | 2 | High wildlife risk zone (`score >= 7`, dusk/dawn hotspot) | Slow breathe (0.8 Hz) | Amber (`#FF9F0A`) |
    | 3 | Moderate ice / frost risk (`score 4..6`) | Steady soft glow | Glacier Cyan (`#38BDF8`) |
    | 4 | Moderate wildlife / weather caution (`score 4..6`) | Steady dim glow | Warm Amber (`#F59E0B`) |
    | 5 | Thermal throttling (`ThermalMonitor.HOT`) or severe overspeed | Short double-blink | Orange / Red |
    | Idle | Calm road (`score < 4`) | **Off** (`#000000`) | Dark (zero cockpit distraction) |
  - **Watchdog failsafe:** If the MCU receives no heartbeat (`ping`) from the launcher for **5 seconds** (crash, reboot, USB glitch), the firmware fades the LED cleanly to **OFF** so it can never get stuck blinding the driver.

### Phase 2 — Bidirectional "206 IO Hub" (Car 12 V Outputs & Inputs)

Upgrade the same MCU board (or swap to an automotive carrier PCB in the glovebox/behind the dash) to bridge real car electrics with the launcher:

#### Outputs (Launcher → Car Electronics)
- **Hella Rallye 3000 Spotlight Control:** Opto-isolated relay channel wired in series with the vehicle's high-beam relay coil (legal interlock: spotlights can only energize when high beams are ON *and* armed in `CarAccessories`).
- **Footwell / Cabin Ambient RGB:** Separate WS2812B/SK6812 strip channel smoothly synced with `Theme` day/night crossfade and door-open courtesy light.
- **Head-Unit Cooling Fan PWM:** 25 kHz PWM MOSFET output driven by `ThermalMonitor` SoC temperature curve (`55 °C` ramp → `75 °C` 100%).
- **Hardware Piezo Warning Chime:** Optional 2.7 kHz passive buzzer for instant ice/collision double-chirp independent of Android media volume or AA audio ducking.

#### Inputs (Car Electronics → Launcher)
- **12 V Optocoupler Inputs** (PC817 / LTV-847 with 2.2 kΩ–4.7 kΩ current-limiting resistor + reverse diode + TVS clamping):
  - **High-beam stalk tap** → feeds `CarStageView.setHighBeam(true)` and triggers Hella 3000 glow in the 3D scene (since the 206 VAN/CAN decoder box does not expose high-beam state).
  - **206 CC convertible roof latch / hydraulic state** → feeds real roof animation (`doors[8]` in `CarStageView`) instead of simulated-only toggle.
  - **Handbrake switch** → park/safety interlock + stunt/cinema unlock.
- **Analog ADC Input** (voltage divider + 3.3 V Zener/Schottky clamp):
  - **12 V battery / alternator voltage** (0–18 V range) → live battery health & charging monitor in Settings / warning pill if `< 11.8 V` or `> 15.0 V`.
- **Tactile Console Controls:**
  - Dedicated physical rotary encoder (volume / zoom / scroll) + 2–4 momentary buttons (e.g., AI push-to-talk, road-risk mute, quick camera) routed straight into `StalkKeys` / `HomeActivity`.
- **I2C Environmental & Motion Sensors:**
  - `BH1750` ambient light sensor → automatic smooth Day/Night & LED brightness without relying solely on headlight state.
  - `BME280` cabin temperature / humidity / pressure → cabin climate telemetry & fogging prediction.
  - `BMI270` 6-axis IMU → accurate pitch/roll/lateral-G for `CarStageView` dynamics and dead-reckoning assistance in tunnels.

---

## 4. USB-CDC Wire Protocol (NDJSON @ 115200 8N1)

Simple, human-debuggable newline-delimited JSON frames over USB-CDC so both ends can be tested from any serial terminal:

### Launcher → MCU Commands
```json
{"cmd":"led","mode":"pulse","rgb":[255,42,42],"hz":2.0,"bri":28}
{"cmd":"led","mode":"off"}
{"cmd":"out","ch":"hella3000","on":true}
{"cmd":"pwm","ch":"fan","duty":65}
{"cmd":"ping","ts":1735530000}
```

### MCU → Launcher Events
```json
{"ev":"hb","fw":"0.1.0","uptimeMs":48120}
{"ev":"in","highBeam":true,"roofOpen":false,"handbrake":false,"vbatMv":14210}
{"ev":"btn","id":"ptt","action":"down"}
{"ev":"enc","id":"vol","delta":1}
{"ev":"sens","lux":18.4,"cabinC":21.2,"humPct":44.0}
```

---

## 5. Planned Launcher Architecture (Future Implementation)

When ready to implement, keep hardware I/O completely isolated off the main and GL threads:

- `CarIoHub.java`: Dedicated background thread managing `UsbManager` attach/detach broadcasts, CDC serial framing (using `usb-serial-for-android` or minimal built-in CDC ACM `UsbDeviceConnection` bulk transfers), 2-second heartbeat timer, and reconnect backoff.
- `RoadRiskLedMapper.java`: Pure-Java state machine (100% unit-testable on JVM) mapping `(RoadRiskState, ThermalMonitor.Level, Theme.night, overspeedTier)` → `LedCommand` with hysteresis and night-dimming curves.
- `SettingsSheetView` → new **Car Electronics (IO Hub)** card (or section inside `AccessoriesSettingsCard`) showing connection status, live voltage/sensor readout, LED brightness slider, and a "Test LED" button.

---

## 6. Automotive Electrical Safety Checklist (Mandatory for Phase 2)

Car electrical systems experience **+14.4 V normal charging**, **-14 V reverse polarity**, and **+40 V to +60 V ISO 7637-2 load-dump transients**:

- [ ] **Phase 1 (USB-only):** Strictly powered from head-unit USB 5 V (`< 250 mA` total with 1–3 LEDs capped in firmware). No connection to vehicle 12 V.
- [ ] **Phase 2 Power:** Dedicated fused tap (2 A mini-blade fuse) → Schottky reverse-polarity diode → `SMBJ18A` TVS surge suppressor → automotive buck converter rated ≥ 36 V input.
- [ ] **Phase 2 Inputs:** Every 12 V sense line passes through an optocoupler (or resistive divider + clamping diodes) so no 12 V fault can ever reach the MCU or the head unit's USB port.
- [ ] **Phase 2 Outputs:** Inductive loads (relays, fans, solenoids) MUST have flyback diodes (`1N4007` / `SS34`) across coils and be fused at the 12 V supply.
- [ ] **High-Beam Legal Interlock:** Auxiliary driving lights (Hella Rallye 3000) must always remain hardware-interlocked with the vehicle's high-beam circuit so an MCU/software bug can never turn them on during dipped beam.
