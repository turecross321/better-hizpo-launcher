# Accurate 3D GPS Speed & Speed Limit HUD — Architecture & Specification

Status: **Design ready for implementation** (2026-12-10).  
Target: `dev.hizpo.launcher` on the 1024×600 landscape Allwinner Android 10 head unit (`1 dp = 1 px`).

---

## 0. Goals & Non-Negotiable Constraints

1. **Accurate, responsive, jitter-free ground speed**: Fuse GNSS Doppler speed (`Location.getSpeed()`), speed accuracy, and noise-gated 3D elevation/grade compensation into a 1D Kalman filter that tracks hard braking immediately yet stays rock-steady at cruise and cleanly clamps to `0 km/h` when stopped.
2. **Fail-safe speed limit display**: Never show a stale, ambiguous, or seasonal-wrong speed limit. Hide the circular EU limit sign cleanly whenever uncertain while keeping the live GPS speed readout visible.
3. **Locked 60 fps**: Pure 2D `View` HUD (`SpeedHudView`), zero GL work, zero allocations in `onDraw`, invalidates only when displayed integer speed, warning tier, limit, or theme changes.
4. **Offline-first**: Live GPS speed works anywhere with zero connectivity; speed limits plug into the offline OSM pack architecture from [nav-integration-research.md](nav-integration-research.md) via a clean `SpeedLimitLookup` interface, testable immediately with `--es limit 50`.
5. **Driving Mode only**: Fades in smoothly when the car enters Driving Mode and hides cleanly when parked, reversing, in cinema mode, or viewing full-screen panels.

---

## 1. Accurate 3D GPS Speed Estimator (`GpsSpeedEstimator.java`)

### 1.1 Physics & Sensor Analysis

#### A. GNSS Doppler Speed (`Location.getSpeed()`) vs Position Delta (`ds/dt`)
* **Primary source — Doppler horizontal speed ($v_h$)**: Android's `Location.getSpeed()` is derived by the GNSS chipset from carrier-phase Doppler shift across tracked satellites. Typical accuracy is $\sigma_v \approx 0.15\text{–}0.5\text{ m/s}$ ($0.5\text{–}1.8\text{ km/h}$) with low latency and no position-multipath differentiation blowup.
* **Fallback only — position delta ($v_{\Delta p} = \Delta s / \Delta t$)**: Differentiating horizontal positions with $\sigma_p = 5\text{ m}$ at $1\text{ Hz}$ yields $\sigma_{v} = \sqrt{2}\,\sigma_p / \Delta t \approx 7.1\text{ m/s}$ ($25.5\text{ km/h}$). Therefore, $v_{\Delta p}$ is **never** used when `hasSpeed` is true; it is only used as a high-variance fallback when `!hasSpeed`, with measurement variance:
  $$R_{\Delta p} = \max\!\left(1.0,\;\frac{\sigma_{p,k}^2 + \sigma_{p,k-1}^2}{\Delta t^2}\right)$$

#### B. 3D Elevation / Grade Compensation & Altitude Noise
On a road with slope angle $\theta$ and grade $g = \tan\theta = \frac{\Delta z}{\Delta s_h}$, the horizontal GNSS speed $v_h$ under-reports true 3D road speed $v_{3\text{D}}$:
$$v_{3\text{D}} = \sqrt{v_h^2 + v_z^2} = v_h \sqrt{1 + g^2} = \frac{v_h}{\cos\theta}$$

| Road grade $g$ | $\theta$ | Under-report $1 - \cos\theta$ | $\Delta v$ at 80 km/h | $\Delta v$ at 120 km/h |
|---|---|---|---|---|
| 6% (highway hill) | 3.4° | 0.18% | +0.14 km/h | +0.22 km/h |
| 10% (steep hill) | 5.7° | 0.50% | +0.40 km/h | +0.60 km/h |
| 12% (mountain pass) | 6.8° | 0.71% | +0.57 km/h | +0.86 km/h |
| 18% (extreme paved) | 10.2° | 1.58% | +1.29 km/h | +1.93 km/h |

**Why naive `d(alt)/dt` fails badly:**
Consumer GNSS vertical accuracy (`getVerticalAccuracyMeters()`) is $2\text{–}3\times$ worse than horizontal accuracy (typically $\pm 10\text{–}25\text{ m}$). On a flat road at $v_h = 15\text{ m/s}$ ($54\text{ km/h}$), a single $+15\text{ m}$ altitude jump in $1\text{ s}$ yields naive $v_{3\text{D}} = \sqrt{15^2 + 15^2} = 21.2\text{ m/s}$ (**+22.4 km/h false spike**). Even zero-mean vertical noise causes a strictly positive speed bias because $\sqrt{v_h^2 + v_z^2} \ge v_h$ is convex (Jensen's inequality).

#### C. Principled Noise-Gated Grade Estimator
To capture real sustained hill climbs while guaranteeing **zero false spikes** on flat roads with noisy altitude:

1. **Eligibility gates** (if any fails, decay $\hat{v}_z$ toward $0$ with $\tau_{\text{decay}} = 3.0\text{ s}$ and skip measurement update):
   * Both current and previous fixes have `hasAltitude == true`.
   * $\Delta t \in [0.25\text{ s},\; 3.0\text{ s}]$.
   * Horizontal speed $v_h \ge 4.17\text{ m/s}$ ($15\text{ km/h}$). Below 15 km/h, 3D grade delta is $< 0.25\text{ km/h}$ and vertical SNR is unusable.
   * Reported vertical accuracy $\sigma_{z,\text{rep}} \le 20.0\text{ m}$ (when `hasVertAccuracy`; if unavailable, conservatively estimate $\sigma_{z,\text{rep}} = 2.5 \cdot \sigma_{p}$ and require $\sigma_p \le 8.0\text{ m}$).
2. **Winsorized vertical rate + 5 s low-pass filter**:
   * Compute raw vertical rate $v_{z,\text{raw}} = (z_k - z_{k-1}) / \Delta t$.
   * Track empirical altitude residual jitter (protects against GNSS HALs that report overly optimistic `verticalAccuracyMeters` while altitude bounces $\pm 15\text{ m}$):
     $$e_z = |z_k - z_{k-1} - \hat{v}_z \Delta t|, \qquad \hat{\sigma}_{\text{emp}} \leftarrow \hat{\sigma}_{\text{emp}} + \alpha_{\text{emp}}\,(e_z - \hat{\sigma}_{\text{emp}}), \quad \tau_{\text{emp}} = 6.0\text{ s}$$
   * Clamp $v_{z,\text{raw}}$ to the physical envelope $[-0.25\,v_h,\; +0.25\,v_h]$ so a single multipath spike cannot corrupt the EMA state.
   * Update low-pass vertical velocity with time constant $\tau_z = 5.0\text{ s}$:
     $$\alpha_z = 1 - e^{-\Delta t / 5.0}, \qquad \hat{v}_z \leftarrow \hat{v}_z + \alpha_z\,(v_{z,\text{raw,clamped}} - \hat{v}_z)$$
3. **Physical grade cap & Wiener SNR shrinkage**:
   * Cap implied road grade to $|\hat{g}| \le 0.18$ ($18\%$):
     $$\hat{g} = \text{clamp}\!\left(\frac{\hat{v}_z}{v_h},\; -0.18,\; +0.18\right), \qquad \hat{v}_{z,\text{cap}} = \hat{g}\cdot v_h$$
   * Effective vertical position noise $\sigma_{z,\text{eff}} = \max(\sigma_{z,\text{rep}},\; 1.4826 \cdot \hat{\sigma}_{\text{emp}})$.
   * Over the EMA effective window $T_{\text{eff}} = 2\tau_z = 10.0\text{ s}$, the standard error of the vertical rate estimate is $\sigma_{\hat{v}_z} = \frac{\sqrt{2}\,\sigma_{z,\text{eff}}}{T_{\text{eff}}}$.
   * Apply Wiener shrinkage weight $w_z \in [0, 1]$ (eliminates Jensen's inequality bias on noisy flat roads):
     $$w_z = \frac{\hat{v}_{z,\text{cap}}^2}{\hat{v}_{z,\text{cap}}^2 + (2.0\,\sigma_{\hat{v}_z})^2}$$
   * Fused 3D speed measurement:
     $$v_{3\text{D,meas}} = \sqrt{v_h^2 + (w_z \cdot \hat{v}_{z,\text{cap}})^2}$$

**Numerical sanity check:**
* *10% grade at 72 km/h ($20\text{ m/s}$), clean altitude ($\sigma_z = 2\text{ m}$)*: $\hat{v}_z \to 2.0\text{ m/s}$, $\sigma_{\hat{v}_z} \approx 0.28\text{ m/s}$, $w_z = 0.93$, $v_{3\text{D}} = 20.09\text{ m/s}$ vs true $20.10\text{ m/s}$ (**error $< 0.05\text{ km/h}$**).
* *Flat road at 72 km/h with $\pm 15\text{ m}$ alternating altitude jitter*: $\hat{\sigma}_{\text{emp}} \approx 15\text{ m} \implies \sigma_{\hat{v}_z} \ge 3.1\text{ m/s}$, $|\hat{v}_z| < 1.2\text{ m/s} \implies w_z < 0.04 \implies v_{3\text{D}} - v_h < 0.001\text{ km/h}$ (**zero spike**).

---

### 1.2 Adaptive 1D Kalman Filter (State $[v, a]^T$)

A 2-state constant-acceleration Kalman filter with damped acceleration and innovation-adaptive process noise delivers **sub-second braking response** without cruise jitter.

* **State**: $\mathbf{x} = \begin{bmatrix} v \\ a \end{bmatrix}$ (3D speed in m/s, longitudinal acceleration in m/s²), symmetric $2\times 2$ covariance $\mathbf{P} = \begin{bmatrix} p_{00} & p_{01} \\ p_{01} & p_{11} \end{bmatrix}$.
* **Predict** over $\Delta t = \text{clamp}((t_k - t_{k-1})/1000,\; 0.05,\; 5.0)$:
  $$\gamma = e^{-\Delta t / 3.0}, \qquad \mathbf{F} = \begin{bmatrix} 1 & \Delta t \\ 0 & \gamma \end{bmatrix}$$
  $$\hat{v}^- = \max(0,\; v + a\,\Delta t), \qquad \hat{a}^- = \gamma\,a$$
  Base process noise spectral density $q$:
  * Compute pre-update innovation $r = z - \hat{v}^-$ and nominal innovation variance $S_{\text{nom}} = p_{00}^- + R$ (evaluated with $q_{\text{cruise}} = 0.6\text{ m}^2/\text{s}^5$).
  * **Maneuver detection**: if $r^2 / S_{\text{nom}} > 4.0$ ($> 2\sigma$, e.g. hard braking or brisk acceleration), re-evaluate $\mathbf{P}^-$ with $q_{\text{maneuver}} = 12.0\text{ m}^2/\text{s}^5$.
  * Discrete process noise matrix:
    $$\mathbf{Q}(q, \Delta t) = q \begin{bmatrix} \frac{\Delta t^3}{3} & \frac{\Delta t^2}{2} \\ \frac{\Delta t^2}{2} & \Delta t \end{bmatrix}$$
* **Measurement noise $R$**:
  * If Doppler `hasSpeed`: $\sigma_v = \text{hasSpeedAccuracy} ? \text{clamp}(\sigma_{v,\text{rep}}, 0.25, 4.0) : 0.50\text{ m/s}$; inflate by $1.5\times$ if $\sigma_p > 15\text{ m}$; $R = \sigma_v^2$.
  * Else position-delta fallback: $R = R_{\Delta p}$.
* **Outlier rejection**:
  * Reject a single-fix multipath jump if $|r| > \max(12.0\text{ m/s}, 5\sqrt{S_{\text{nom}}})$ **and** $\sigma_p > 15\text{ m}$ **and** `consecutiveOutliers == 0`. If a second consecutive fix agrees, accept it immediately (never suppress genuine emergency braking).
* **Scalar Kalman Update** ($\mathbf{H} = [1,\; 0]$):
  $$S = p_{00}^- + R, \qquad K_0 = \frac{p_{00}^-}{S}, \qquad K_1 = \frac{p_{01}^-}{S}$$
  $$v \leftarrow \max(0,\; \hat{v}^- + K_0\,r), \qquad a \leftarrow \text{clamp}(\hat{a}^- + K_1\,r,\; -11.0,\; +6.0)$$
  (Joseph-safe / scalar covariance update: $p_{00} = (1 - K_0) p_{00}^-$, $p_{01} = (1 - K_0) p_{01}^-$, $p_{11} = \max(0.05,\; p_{11}^- - K_1 p_{01}^-)$).

---

### 1.3 Zero-Speed Clamp, Display Hysteresis & Tunnel Dropout

1. **Accuracy gate**: If `hasHorizAccuracy && horizAccuracyM > 25.0f`:
   * Do not transition from stationary to moving; if stationary, output `0 km/h` (`valid = true` only if recent fix, else degraded).
   * If already moving, skip the measurement update (let staleness timer run) rather than injecting wild multipath speed.
2. **Stationary latch & zero clamp**:
   * **While stopped** (`!moving`): transition to `moving = true` only when either:
     * `v * 3.6f >= 3.5f` for **2 consecutive valid fixes**, OR
     * `v * 3.6f >= 6.0f` with `horizAccuracyM <= 12.0f` (fast launch from standstill).
     Otherwise clamp output speed to `0.0 m/s`, `a = 0`, `vz = 0`.
   * **While moving**: clamp to `0.0 m/s` (`moving = false`, `a = 0`, `vz = 0`) when `v * 3.6f < 1.5f`.
3. **Display integer hysteresis** (prevents `49 ↔ 50` flicker at 49.5 km/h):
   * When clamped to `0`: `displayKmh = 0` immediately.
   * Otherwise: update `displayKmh = Math.round(vKmh)` only when `Math.abs(vKmh - displayKmh) >= 0.65f` (or when transitioning from `0` / invalid).
4. **GPS tunnel / signal dropout (`estimateAt(long nowElapsedMs)`)**:
   * Let `ageMs = nowElapsedMs - lastFixElapsedMs`.
   * `ageMs <= 2500`: **FRESH** — extrapolate gently with damped acceleration: $v(t) = \max(0, v + a \cdot \tau_a (1 - e^{-\Delta t/\tau_a}))$, clamped within $\pm 3\text{ m/s}$ of last updated $v$.
   * `2500 < ageMs <= 3500`: **HOLDING** — hold last speed while waiting for next fix.
   * `ageMs > 3500`: **STALE** — if calibrated CAN speed is available (see §1.4), use it; otherwise return `valid = false` (`displayKmh = -1`, HUD renders `—` instead of a frozen stale speed).

---

### 1.4 Reconciliation with CAN-Bus Speed

Per [can-api.md](can-api.md), the Peugeot 206 CC's CAN box (`com.nwd.can.setting`, `peugeot_206to307.simple`) **does not transmit instantaneous wheel speed** in raw `0x01` frames (offset 0 is trip *average* speed only, and the binder's `addCarInfoCallBack` simply mirrors GPS speed).

However, `GpsSpeedEstimator` includes an optional `onCanSpeed(float canSpeedMps, long elapsedMs)` hook for future vehicles or OBD-II adapters, following these rules:
* **GPS is authoritative for ground speed**: Under UNECE Regulation 39, car speedometers are legally forbidden from under-reading and intentionally over-read by **+4% to +8%** (plus tire-wear variance). GPS Doppler + 3D grade gives true ground speed.
* **Online scale calibration**: Whenever GPS is fresh, steady ($|a| < 0.5\text{ m/s}^2$, $v_{\text{gps}} \in [10, 40]\text{ m/s}$, $\sigma_p \le 8\text{ m}$), and CAN speed is fresh ($> 10\text{ m/s}$), slowly adapt a scale factor $k_{\text{can}} \leftarrow k_{\text{can}} + 0.02\,(v_{\text{gps}} / v_{\text{can}} - k_{\text{can}})$, clamped to $[0.88, 1.02]$ (initial $0.95$).
* **How CAN assists when present**:
  1. **Instant zero-speed confirmation**: If `canSpeedMps < 0.2f` for 2 ticks, clamp `v = 0` immediately (beats 1 Hz GPS lag at traffic lights).
  2. **Tunnel bridge**: When GPS goes `STALE` (`ageMs > 3500`) inside a tunnel, seamlessly output `k_can * canSpeedMps` with `source = Source.CAN_BRIDGE` until GPS returns.

---

### 1.5 Pure-Java Class API & Unit Test Matrix

`GpsSpeedEstimator` has **zero Android imports** (`java.lang.Math` only), so it runs directly in JVM JUnit tests (`launcher/app/src/test/java/dev/hizpo/launcher/GpsSpeedEstimatorTest.java`).

```java
final class GpsSpeedEstimator {
    enum Source { NONE, GPS_DOPPLER, GPS_POS_DELTA, CAN_BRIDGE }

    static final class Fix {
        final long elapsedMs;
        final double latDeg, lonDeg;
        final boolean hasAltitude;
        final double altitudeM;
        final boolean hasHorizAccuracy;
        final float horizAccuracyM;
        final boolean hasVertAccuracy;
        final float vertAccuracyM;
        final boolean hasSpeed;
        final float speedMps;
        final boolean hasSpeedAccuracy;
        final float speedAccuracyMps;
        // constructor + static fromAndroid(Location, long elapsedMs) in CarSource
    }

    static final class Estimate {
        final boolean valid;        // false when never fixed or stale (> 3.5 s without GPS/CAN)
        final float speedMps;       // filtered 3D road speed (m/s), 0 when clamped
        final float speedKmh;       // speedMps * 3.6f
        final int displayKmh;       // hysteresis-rounded integer, -1 when !valid
        final float gradePercent;   // estimated road grade (-18..+18%), 0 when gated off
        final float accelMps2;      // estimated longitudinal acceleration
        final Source source;
    }

    Estimate onFix(Fix fix);
    Estimate estimateAt(long nowElapsedMs);
    void onCanSpeed(float canSpeedMps, long elapsedMs);
    void reset();
}
```

#### Required Unit Test Matrix (`GpsSpeedEstimatorTest.java`)

| # | Test Case | Synthetic Input (1 Hz unless noted) | Pass Criteria |
|---|---|---|---|
| 1 | **Flat cruise** | 20 fixes at 80.0 km/h (`22.22 m/s`) ± `0.3 m/s` Gaussian Doppler noise, flat `alt = 50 m`, `horizAcc = 4 m`, `speedAcc = 0.4 m/s` | After 5 s: `|speedKmh - 80.0| < 0.8 km/h`; `displayKmh` stays `80` (no flicker); `|gradePercent| < 0.5%`. |
| 2 | **Hard braking** | 10 s cruise at 90 km/h, then `-8.0 m/s²` braking to `0 km/h` over 3.1 s, then 3 s stopped | Within 1 s of stop, `speedKmh < 3.0`; by 2 s stopped, `displayKmh == 0`; lag during deceleration `< 4 km/h` (adaptive $q$ triggers). |
| 3 | **10% hill climb (clean alt)** | 20 s at $v_h = 72.0\text{ km/h}$ ($20.0\text{ m/s}$), `alt += 2.0 m/s` (10% grade), `vertAcc = 2.0 m` | After 12 s: `gradePercent` in `[8.5%, 10.5%]`; `speedKmh` converges toward true 3D speed `72.36 km/h` (`> 72.25 km/h` and `< 72.50 km/h`). |
| 4 | **Flat road + ±15 m noisy altitude** | 30 s at $v_h = 72.0\text{ km/h}$, `alt = 50 + (±15 m)` alternating/random jitter, both with `vertAcc = 18 m` AND with lying HAL `vertAcc = 3 m` | Max `speedKmh` deviation from `72.0` is `< 0.3 km/h` (zero false spikes); `displayKmh == 72` throughout. |
| 5 | **Stationary drift** | 30 fixes stationary with random `0..6.5 km/h` single-fix spikes and `horizAcc = 8..30 m` | Single-fix spikes never unclamp; `displayKmh == 0` for all 30 fixes. |
| 6 | **Poor accuracy gate** | Fix with `speed = 40 km/h`, `horizAcc = 35 m` from standstill | Rejected; stays `displayKmh == 0`. |
| 7 | **GPS tunnel dropout** | 10 s cruise at 60 km/h, then no fixes; query `estimateAt` at `+1.0 s`, `+2.0 s`, `+3.0 s`, `+4.0 s` | Valid at `+1..+3 s`; at `+4.0 s` (`> 3.5 s`), `valid == false` and `displayKmh == -1`. |
| 8 | **Display hysteresis** | Oscillate `49.45 ↔ 49.55 km/h` for 20 fixes | `displayKmh` does not toggle back and forth (stays constant). |
| 9 | **Position-delta fallback** | 10 fixes with `hasSpeed = false`, moving north at 50 km/h, `horizAcc = 3 m` | Converges within `±3 km/h` of 50 km/h, `source == GPS_POS_DELTA`. |
| 10 | **CAN calibration + tunnel bridge** | 30 s cruise at `v_gps = 80 km/h`, `v_can = 85 km/h` (+6.25% speedo over-read), then GPS dropout for 6 s | Learns $k_{\text{can}} \approx 0.941$; during tunnel, outputs `~80 km/h` (`source == CAN_BRIDGE`) instead of `85 km/h` or `--`. |

---

## 2. Speed Limit Display & Offline Data Path

### 2.1 `SpeedLimitLookup` Interface

Defined in `SpeedLimitLookup.java` (pure Java, zero Android imports) so the Driving Mode HUD ships immediately with live GPS speed and a pluggable speed-limit provider:

```java
interface SpeedLimitLookup {
    enum Confidence { NONE, EXACT, DEBUG }

    final class Query {
        final double latDeg, lonDeg;
        final float headingDeg;
        final boolean hasHeading;
        final float horizAccuracyM;
        final float speedMps;
        final long fixElapsedMs;
    }

    final class Result {
        static final Result UNKNOWN = new Result(0, Confidence.NONE, "", 0L);

        final int limitKph;         // <= 0 means unknown (hide sign)
        final Confidence confidence;
        final String source;        // e.g. "osm_pack", "debug"
        final long validUntilMs;    // elapsedRealtime after which HUD must hide if not refreshed
    }

    Result lookup(Query query);

    SpeedLimitLookup NONE = q -> Result.UNKNOWN;
}
```

### 2.2 Integration with the Offline OSM Pack (`docs/nav-integration-research.md` §4.2–4.4)

* **Now (Phase 1 — this feature)**:
  * Production provider is `SpeedLimitLookup.NONE` (limit sign stays cleanly hidden; live GPS speed pill is always shown in Driving Mode).
  * Debug override wrapper (`DebugSpeedLimitLookup`) intercepts when `--es limit <kph>` is active (e.g. `50`, `80`, `100`), returning `Confidence.DEBUG` with infinite TTL until `--es limit off`.
* **Next (Phase 2 — offline OSM hazard pack)**:
  * `tools/hazard_pack.py` extracts `way[maxspeed][highway]` from Geofabrik Finland PBF into a z14-tile-bucketed binary file (`files/hazards/hazards.bin`), flagging `maxspeed:conditional`, `signals`, `walk`, `none` as **uncertain** (critical for Finland's seasonal winter limits).
  * `HazardSpeedLimitLookup` implements `SpeedLimitLookup` on the `MapMatch` / `MapTiles` background thread and posts `SpeedLimitLookup.Result` to the UI thread. No changes to `SpeedHudView` or `HomeActivity` layout are needed.

### 2.3 Fail-Safe Visibility Rules (Zero Misleading Limits)

The circular EU speed-limit sign is **hidden completely** (never shows a stale or guessed number) whenever ANY of the following holds:
1. `result == null || result.limitKph <= 0 || result.confidence == Confidence.NONE`.
2. In non-debug mode: GPS horizontal accuracy `> 15 m` or GPS fix age `> 3.0 s`.
3. In non-debug mode (Phase 2 matcher): more than one candidate road way within `12 m` and `±25°` bearing (prevents motorway/service-road cross-talk), within `15 m` of a junction where the limit changes, or OSM way has conditional/variable `maxspeed` tag.
4. Hold-over grace: if a previously valid limit drops to `UNKNOWN` for a single GPS hiccup, hold for at most **`2.0 s`** (`validUntilMs`), then fade out cleanly.
5. **Independent of GPS speed**: Hiding the speed limit sign **never** hides or dims the live GPS speed readout.

---

## 3. Driving Mode HUD UI Design (`SpeedHudView.java`, 1024×600)

### 3.1 Exact Screen Placement & Collision Audit (`1024×600`, `1 dp = 1 px`)

```
0       88  104           298           512          664                1024
+-------+---+-------------+-------------+------------+------------------+ 0
|       |   | CompassView (x=88..664, y=0..40)       |                  |
|       |   | RouteTestUi.HudBar (x=96..664, y=10..80, test drive only) | 80
| Rail  |                                            |    BentoView     |
| View  |              3D Driving Stage              |  (or Settings)   |
|       |        (Road ahead + 3D Peugeot 206        |  x = 664..1024   |
| 0..88 |         car centered ~x=376, y=360..515)   |    w = 360       |
|       |                                            |                  |
|       |   +------------------+                     |                  | 500
|       |   | [  62  ]  ( 50 ) |  <- SpeedHudView    |                  |
|       |   | [ km/h ]         |     x=104..298      |                  |
|       |   +------------------+     y=500..584      |                  | 584
+-------+--------------------------------------------+------------------+ 600
```

| Existing HUD Element | Bounds (`x`, `y`, `w × h`) | Relationship to `SpeedHudView` (`x=104..298, y=500..584`) |
|---|---|---|
| `RailView` | `0..88, 0..600` (`88×600`) | Clear by `16 px` horizontally. |
| `CompassView` | `88..664, 0..40` (`576×40`) | Clear by `460 px` vertically. |
| `RouteTestUi.HudBar` | `96..664, 10..80` (`568×70`) | Clear by `420 px` vertically (visible together during test drives!). |
| `BentoView` / `SettingsSheetView` | `664..1024, 0..600` (`360×600`) | Clear by `366 px` horizontally. |
| 3D Car (chase camera) | `~315..435, ~360..515` | Sits to the lower-left of the car, clear of chassis and road ahead. |
| `ReversePill` | `~80..204, 540..580` (`~124×40`) | Mutually exclusive: Reverse immediately hides `SpeedHudView`. |
| `toast` | Bottom-center around `x=512, y~536..576` | `> 200 px` right of cluster; ephemeral 2.5 s overlay. |

### 3.2 Component Geometry (`W = 194 px`, `H = 84 px` at `x = 104, y = 500`)

The speed card is **anchored on the left** so it never shifts horizontally when the speed limit sign appears or disappears:

1. **Live Speed Card** (`local x = 0..112`, `y = 0..84`, corner radius `22 px`):
   * Background: `CardDrawable(22f)` styled by `Theme.DAY` / `Theme.NIGHT` (same surface, hairline, night specular highlight, and stacked drop shadow as `BentoView` cards and `ReversePill`).
   * **Speed numeral**: `Ui.BOLD`, `44 px`, `letterSpacing = -0.03f`, `setFontFeatureSettings("tnum")` (tabular digits — zero horizontal wobble), centered horizontally at `cx = 56 px`, baseline `y = 50 px`. Displays `"0"`..`"240"`, or `"—"` when GPS is stale (`displayKmh < 0`).
   * **Unit label**: `"km/h"`, `Ui.MEDIUM`, `13 px`, `letterSpacing = 0.04f`, `Theme.ink2`, centered at `cx = 56 px`, baseline `y = 70 px`.
2. **European Speed Limit Sign** (`local x = 122..194`, `y = 6..78`, `72×72 px` circle, `10 px` gap from speed card):
   * Only drawn when `limitAlpha > 0.005f` (smoothly animated `0 ↔ 1` over `220 ms` with `Ui.OUT` / `Ui.IN`, subtle scale `0.88 → 1.0`).
   * Soft stacked shadow rings matching `Theme.shadowAlpha / shadowReach / shadowDy`.
   * Outer red ring: radius `36 px`, stroke width `7.5 px` (inner white disc radius `28.5 px`).
     * `Theme.DAY`: red `#D92B2B`, white disc `#FFFFFF`, numeral `#111214`.
     * `Theme.NIGHT`: red `#E03A3A`, soft-white disc `#E8E8ED` (eliminates harsh night glare while preserving instant sign recognition), numeral `#111214`.
   * Limit numeral: `Ui.BOLD`, `tnum`, centered in disc:
     * 2-digit (`10`–`99`): `29 px`.
     * 3-digit (`100`–`130`): `23.5 px`, `letterSpacing = -0.04f`.

### 3.3 Over-Speed Warning States (with Hysteresis)

Active **only** when both a valid speed limit (`limitKph > 0`) and valid live GPS speed (`displayKmh >= 0`) are present:

| Tier | Enter Condition (`delta = displayKmh - limitKph`) | Exit Condition (2 km/h hysteresis) | Speed Card Visual |
|---|---|---|---|
| **Normal** | `delta < 5` | — | `Theme.ink` digits, standard `Theme.surface` fill, `Theme.hairline` border |
| **Amber** | `delta >= 5` | `delta <= 3` | `Theme.amber` digits, `1.5 px` `Theme.amber` border (55% alpha), `Theme.surface` fill |
| **Red** | `delta >= 10` | `delta <= 8` | `Theme.red` digits, `1.5 px` `Theme.red` border (75% alpha), subtle tinted fill `Theme.over(Theme.alpha(t.red, 0.14f), t.surface)` |

### 3.4 Visibility, Touch & Performance Rules

* **Show condition** (evaluated in `HomeActivity.applyLayout()` and whenever `driving` changes):
  ```java
  boolean showSpeed = driving && !rev && !cin && (screen == Screen.HOME || screen == Screen.SETTINGS);
  ```
* **Entrance/exit animation**: Matches `ReversePill` — fade + scale (`0.94 ↔ 1.0`), `260 ms` `Ui.OUT` on show, `200 ms` `Ui.IN` on hide (`GONE` at end). Immediate hide when entering Reverse or Cinema.
* **Touch pass-through**: `SpeedHudView` sets `setClickable(false)` and does not consume touch events, so dragging the 3D stage never snags on it.
* **Zero per-frame overhead**:
  * Placed in `hud` above `stageView` and below `rail` / `toast`.
  * All `Paint`, `TextPaint`, `RectF`, and `CardDrawable` instances are allocated once in the constructor.
  * `setSpeed(int displayKmh)` and `setLimit(int limitKph)` no-op immediately if values are unchanged.

---

## 4. Implementation Plan & File Ownership

Ready to hand directly to a **Gemini 4 Hydrogen** implementation agent.

### 4.1 New Files

| File | Responsibility | Dependencies |
|---|---|---|
| `launcher/app/src/main/java/dev/hizpo/launcher/GpsSpeedEstimator.java` | Pure-Java 3D speed estimator (Doppler + noise-gated 5 s grade EMA + Wiener shrinkage + adaptive 2-state Kalman + zero-speed clamp + hysteresis + tunnel timeout + optional CAN calibration). | None (`java.lang.Math` only). |
| `launcher/app/src/main/java/dev/hizpo/launcher/SpeedLimitLookup.java` | Pure-Java `SpeedLimitLookup` interface, `Query`, `Result`, `NONE`, and `Debug` wrapper for `--es limit`. | None. |
| `launcher/app/src/main/java/dev/hizpo/launcher/SpeedHudView.java` | `View implements Theme.Themed`: anchored live GPS speed card + animated EU circular speed-limit sign + amber/red over-speed hysteresis + Day/Night theming. | `Theme`, `Ui`, `CardDrawable`. |
| `launcher/app/src/test/java/dev/hizpo/launcher/GpsSpeedEstimatorTest.java` | JUnit 4 suite covering all 10 scenarios in §1.5. | JUnit 4. |

### 4.2 Modified Files

| File | Exact Changes |
|---|---|
| `CarSource.java` | Own a `GpsSpeedEstimator` instance (accessed on the GPS callback / poll thread). Convert `Location` → `GpsSpeedEstimator.Fix` (using `hasVerticalAccuracy()`/`getVerticalAccuracyMeters()` and `hasSpeedAccuracy()`/`getSpeedAccuracyMetersPerSecond()` on API 26+). Publish `"speed"` from `est.displayKmh` (when `est.valid`, else `"0"` for legacy consumers) and add a typed `SpeedListener` (or publish `"speed_hud"` / callback with `GpsSpeedEstimator.Estimate`) so `HomeActivity` gets `valid`, `displayKmh`, `speedMps`, and `gradePercent` without string parsing. Keep heading gated by `est.speedKmh > 5f && l.hasBearing()`. |
| `CarStageView.java` | Add `private volatile Consumer<Boolean> onDrivingChanged;` + `setOnDrivingChanged(Consumer<Boolean>)`. Notify on `mainHandler` whenever `driving` flips in `follow(...)`, `stopTask`, or `setDebugMap(...)`. Zero GL-thread work beyond posting a boolean on rare state transitions. |
| `HomeActivity.java` | 1. Instantiate `SpeedHudView speedHud` in `buildHud()` at `Ui.place(hud, speedHud, 104, 500, SpeedHudView.WIDTH, SpeedHudView.HEIGHT)` (above `stageView`, below `rail`), initially `GONE`.<br>2. Hook `carStage.setOnDrivingChanged(d -> { drivingMode = d; updateSpeedHudVisibility(); })`.<br>3. Wire live `GpsSpeedEstimator.Estimate` from `CarSource` + a `1 s` staleness check (only scheduled while `drivingMode && !debugGps`) so tunnel dropouts transition to `—` after `3.5 s`.<br>4. Feed `speedHud.setSpeed(...)` during `startCorpusTest`, `startSim`, `startRouteSim`, and `--es gps` / `--es event "speed=..."` debug drives so test drives show live speed.<br>5. Wire `SpeedLimitLookup` (`SpeedLimitLookup.NONE` wrapped by debug override) and add `--es limit <kph|off>` in `handleDebug(...)`.<br>6. Update `applyLayout()` to sync `speedHud` visibility (`drivingMode && !rev && !cin && (screen == Screen.HOME || screen == Screen.SETTINGS)`). |

### 4.3 Verification Checklist (for Implementation Agent)

1. **JVM unit tests**:
   ```bash
   cd launcher && ./gradlew testDebugUnitTest --tests dev.hizpo.launcher.GpsSpeedEstimatorTest
   ```
   All 10 test cases must pass with zero flakiness.
2. **Build & install**: `./tools/launcher.sh install` (ensure no concurrent build/install).
3. **On-device visual & behavior verification** (`192.168.1.143:5555`):
   * Parked (`map=0, sim=off`): `SpeedHudView` is **completely hidden**.
   * Driving without limit (`--es map 1 --es event "speed=48"`): speed card (`48 km/h`) visible at bottom-left, no limit sign.
   * Driving with limit, normal / amber / red (`--es limit 50` with `speed=48`, `speed=56`, `speed=62`), in both `Theme.DAY` (`lights=0`) and `Theme.NIGHT` (`lights=1`): capture screenshots, verify crisp alignment, clear of rail/compass/car/Bento/RouteTestUi.
   * Reverse gear (`--es event "reverse=1"`): `SpeedHudView` hides immediately; `ReversePill` appears cleanly.
   * FPS check: verify `render fps=60.0` in `logcat -s 206Home3D` during a route test drive with `SpeedHudView` active.
4. **Reset device state** after testing:
   ```bash
   adb shell am start -n dev.hizpo.launcher/.HomeActivity --es sim off --es nav off --es gps off --es map 0 --es limit off --es event "lights=0;;reverse=0;;speed=0"
   ```
   Leave `dev.hizpo.launcher/.HomeActivity` in the foreground.
