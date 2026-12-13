# Speedometer, Speed Limit & Speeding Fine HUD — Overhaul Specification

Status: **Implementation-ready spec** (for Gemini 4 Hydrogen)  
Target: `launcher/app/src/main/java/dev/hizpo/launcher/SpeedHudView.java` (`1024 × 600` landscape, `160 dpi`, `1 dp = 1 px`, locked `60 fps`, zero `onDraw` allocations).

---

## 1. Design Goals & Root-Cause Diagnosis

Every item from user feedback maps directly to a structural or rendering root cause in the previous `SpeedHudView.java`:

| User Feedback | Root Cause in Old `SpeedHudView` | Redesign Fix |
|---|---|---|
| **"the fine should show up over the speedo"** | Fine pill sat horizontally at `x = 204..444`, stretching across the stage toward the 3D car. | Overhead fine capsule rises directly **above** the speedometer pod (`local y = 0..32`, `8 px` above pod), emerging upward from behind the pod's top silhouette. |
| **"speedo is a rectangle speed limit is a circle?"** | Three mismatched shapes (`112×84 r=22` rect, `72×72` floating circle, `42 px r=14` pill) with arbitrary gaps. | **Single unified stadium capsule** (`H = 76 px`, `R = 38 px`) that smoothly expands rightward (`104 → 174 px`) to cradle the circular EU sign (`R = 32 px`) concentrically inside its right semicircle (`32 + 6 = 38 px` exact concentric inset). Overhead fine uses matching full-capsule geometry (`H = 32 px`, `R = 16 px`). |
| **"speed limit font is ugly. it look a little blurry i think."** | (1) Wide generic Roboto Bold looks squashed in a tight circle; (2) `Ui.text()` enables `Paint.SUBPIXEL_TEXT_FLAG`, which disables grid-fitting on a 1x (`160 dpi`) panel; (3) fractional sizes (`23.5f`, `13.5f`) and unrounded `(ascent + descent)` baselines sit off-center and straddle pixel rows; (4) `FILL` + stroked ring leaves anti-aliasing fringe. | (1) Use Android's built-in `Typeface.create("sans-serif-condensed", Typeface.BOLD)` (DIN / Tratex-like tall condensed European road-sign numerals); (2) disable `SUBPIXEL_TEXT_FLAG`, enable `Paint.HINTING_ON` + `setLinearText(false)`; (3) strictly integer font sizes (`30 px` / `24 px`), `getTextBounds` optical centering rounded to integer `(x, y)`; (4) draw sign as two crisp concentric filled circles (`R = 32` red, `R = 26` disc); (5) skip `c.scale()` completely at rest (`scale == 1f`). |
| **"fine ui looks like claude ui so much"** | Pale 14%-tinted rounded box + 55% hairline border + tiny `3.5 px` status dot + medium text (textbook Tailwind/SaaS badge). | **Solid automotive signal capsule** (Apple CarPlay / OEM instrument-cluster telltale): solid Signal Amber with crisp dark obsidian ink (`#111214`) for caution, solid Signal Red with pure white ink (`#FFFFFF`) for severe, paired with a crisp Canvas-drawn ISO rounded warning triangle (no status dot, no emoji). |
| **"everything also needs to be smooth and animation. fines changing isnt animated for example."** | Only limit opacity and fine opacity animated; speed digits, limit value changes, overspeed tier colors, fine width/position, fine text swaps, and fine severity changes snapped in 1 frame. | Single unified **60 fps `Choreographer` physics loop** (zero allocations, sleeps at 0% CPU when settled) driving: per-digit speed odometer roll, capsule width expansion, limit sign pop + vertical value swap + ring pulse, smooth tier color/rim crossfade + subtle red breathing pulse, fine pop-up/tuck-behind, fine width & X-center morph, directional fine text slot-swap, severity color crossfade, and escalation emphasis pop. |

---

## 2. Screen Placement & Collision Audit (`1024 × 600`)

`HomeActivity.java` already places `SpeedHudView` using its package-private static constants (`SpeedHudView.X, Y, WIDTH, HEIGHT`) inside `hud` (which has `hud.setClipChildren(false)`), so **no changes to `HomeActivity.java` are required**.

### View Bounds Constants

```java
static final int X = 104;      // 16 px clear of RailView (0..88), aligned with StageQuickBar
static final int Y = 468;      // Y + HEIGHT = 584 (aligned with BentoView & resetCamBtn bottom)
static final int WIDTH = 256;  // 248 px max fine width + 8 px right shadow margin
static final int HEIGHT = 116; // 32 px fine capsule + 8 px gap + 76 px main pod
```

### Stage Map (`1024 × 600`, `1 dp = 1 px`)

```text
0       88  104                278    352       514   664                1024
+-------+---+------------------+------+---------+-----+------------------+ 0
|       |   | CompassView (88..664, 0..40)            |                  |
|       |   | StageQuickBar (104..356, 16..60)        |                  | 60
| Rail  |   | RouteTestUi.HudBar (96..664, 10..80)    |    BentoView     | 80
| View  |                                             |  (or Settings)   |
|       |             3D Driving Stage                |   664..1024      |
| 0..88 |        (3D Peugeot 206 ~x=315..435,         |    w = 360       |
|       |         y=360..515, centered ~x=376)        |                  |
|       |                                             |                  |
|       |   +------------------+                      |                  | 468
|       |   |   [ ▲  €170  ]   |  <- Fine capsule     |                  | 500
|       |   |╭─────────╭────╮╮ |     (y=468..500)     |                  | 508
|       |   |│   62    │(50)││ |  <- Unified pod      |                  |
|       |   |│  km/h   ╰────╯│ |     (y=508..584)     |  [Reset camera]  |
|       |   |╰───────────────╯ |                      |   514..648       | 584
+-------+---+------------------+----------------------+------------------+ 600
```

### Collision Matrix

| HUD Element | Screen Bounds | Clearance vs. New `SpeedHudView` |
|---|---|---|
| `RailView` | `0..88, 0..600` | `16 px` horizontal margin (`x >= 104`). |
| `CompassView` | `88..664, 0..40` | `428 px` vertical clearance. |
| `StageQuickBar` | `104..356, 16..60` | `408 px` vertical clearance. |
| `RouteTestUi.HudBar` | `96..664, 10..80` | `388 px` vertical clearance. |
| 3D Peugeot 206 | `~315..435, ~360..515` | Main pod ends at `x = 278` (`37 px` clear). Short/medium fines (`<= 174 px`) also end at `x <= 278`. Extreme max-width fines (`248 px`, `x = 352`) only graze the far lower-left edge at `y = 468..500`, keeping the road ahead and guidance walls 100% unobstructed. |
| `resetCamBtn` | `514..648, 544..584` | `162–236 px` clear horizontally; bottom edges align cleanly at `y = 584`. |
| `BentoView` / `SettingsSheetView` | `664..1024, 0..600` | `312+ px` clear horizontally; bottom edges align cleanly at `y = 584`. |
| `ReversePill` | `~80..204, 540..580` | Mutually exclusive (Reverse hides `SpeedHudView` immediately). |
| `toast` | Bottom-center `~x=512, y=536..576` | `> 150 px` clear. |

---

## 3. Unified Visual Architecture & Exact Pixel Geometry

All coordinates below are **view-local** inside `SpeedHudView` (`0..256`, `0..116`).

### Visual States Blueprint

**A. Solo Speed (limit unknown — `podW = 104 px`)**
```text
y=40   ╭────────────╮
       │     48     │   104 × 76 px true stadium (R = 38 px)
       │    km/h    │   speed anchored at cx = 52 px
y=116  ╰────────────╯
```

**B. Speed + Concentric Limit Sign (`podW = 174 px`)**
```text
y=40   ╭───────────╭──────╮╮
       │     48    │  50  ││   174 × 76 px stadium (R = 38 px)
       │    km/h   ╰──────╯│   64 × 64 px EU sign (R = 32 px), 6 px uniform inset
y=116  ╰───────────────────╯   (32 + 6 = 38 == R_pod: exact concentric curves)
```

**C. Overspeeding + Caution Fine (amber solid capsule centered over pod)**
```text
y=0        ╭─────────────╮
           │  ▲  2 000 kr│     32 px tall full capsule (R = 16 px), solid Signal Amber
y=32       ╰─────────────╯     centered over podW (clamped left >= 0)
           ─── 8 px gap ──
y=40   ╭───────────╭──────╮╮
       │     64    │  50  ││   amber speed digits, 2 px illuminated amber rim
       │    km/h   ╰──────╯│
y=116  ╰───────────────────╯
```

**D. Severe Overspeeding + Severe Fine (long fine clamps `left = 0`, expands smoothly right)**
```text
y=0    ╭─────────────────────────────╮
       │  ▲  €260 + 2 pts + 1-mo ban │   solid Signal Red, pure white ink & icon
y=32   ╰─────────────────────────────╯   smooth width + X-center morph
           ─── 8 px gap ──
y=40   ╭───────────╭──────╮╮
       │     88    │  50  ││   red digits, red-tinted surface, 2 px pulsing red rim
       │    km/h   ╰──────╯│   + subtle breathing outer red halo
y=116  ╰───────────────────╯
```

### Exact Geometry Constants

| Constant | Value (px) | Notes |
|---|---|---|
| `POD_LEFT` | `0` | Anchored left edge; speed readout never shifts horizontally. |
| `POD_TOP` | `40` | Leaves `32 px` fine height + `8 px` vertical air gap above pod. |
| `POD_H` | `76` | Bottom edge `POD_BOTTOM = 116` (`screen y = 584`). |
| `POD_R` | `38f` | Exact half-height (`76 / 2`) → true stadium capsule. |
| `POD_CY` | `78` | Vertical center of pod (`40 + 38`). |
| `POD_W_SOLO` | `104` | Width when no speed limit is visible (`x = 0..104`). |
| `POD_W_LIMIT` | `174` | Width when speed limit sign is visible (`x = 0..174`). |
| `SPEED_CX` | `52` | Exact horizontal center of solo pod (`104 / 2`), invariant when limit toggles. |
| `SPEED_OPTICAL_CY` | `70` | Optical vertical center of the speed digit ink box (`8 px` above `POD_CY`). |
| `UNIT_OPTICAL_CY` | `95` | Optical vertical center of `km/h` / `mph` (`17 px` top & bottom symmetry inside `40..116`). |
| `SIGN_INSET` | `6` | Uniform bezel between capsule outer edge and sign outer edge (top, bottom, right). |
| `SIGN_OUTER_R` | `32f` | `64 × 64 px` EU sign diameter. `SIGN_OUTER_R + SIGN_INSET == POD_R` (`32 + 6 = 38`). |
| `SIGN_INNER_R` | `26f` | `52 × 52 px` white disc → exact `6 px` solid red Vienna Convention ring. |
| `SIGN_CX` | `136` | `POD_W_LIMIT - SIGN_INSET - SIGN_OUTER_R` (`174 - 6 - 32 = 136`). Left edge `104` is tangent to `POD_W_SOLO`, giving symmetric `20 px` margins around 3-digit speeds and `30 px` around 2-digit speeds! |
| `SIGN_CY` | `78` | Vertically centered in pod (`POD_CY`). |
| `FINE_TOP` | `0` | Top of fine capsule (`screen y = 468`). |
| `FINE_H` | `32` | Bottom edge `FINE_BOTTOM = 32` (`8 px` air gap to `POD_TOP = 40`). |
| `FINE_R` | `16f` | Exact half-height (`32 / 2`) → true full capsule matching pod geometry. |
| `FINE_CY` | `16` | Vertical center of fine capsule. |
| `FINE_MIN_W` | `92f` | Prevents short strings (`"€20"`) from looking cramped. |
| `FINE_MAX_W` | `248f` | Hard cap inside `WIDTH = 256` (leaving `8 px` right shadow room). |
| `FINE_ICON_CX_OFFSET` | `19f` | `12 px` left pad + `7 px` half-icon width. |
| `FINE_TEXT_X_OFFSET` | `32f` | `19 + 7` icon right edge + `6 px` icon-to-text gap. |
| `FINE_RIGHT_PAD` | `14f` | Right padding inside fine capsule (`FINE_MAX_TEXT_W = 248 - 32 - 14 = 202f`). |
| `POD_BORDER_NORMAL` | `1.0f` | Crisp `1 px` hairline stroke at rest (`inset 0.5 px`). |
| `POD_BORDER_WARN` | `2.0f` | Crisp `2 px` illuminated rim on Amber / Red overspeed (`inset 1.0 px`). |

### Overhead Fine Horizontal Placement Formula

Every frame, compute the fine capsule's left edge dynamically from the currently animated pod width (`podDrawW`) and fine width (`fineDrawW`):

```java
float fineLeft = Math.max(0f, (podDrawW - fineDrawW) * 0.5f);
```

- When fine width `<= 174 px` (90%+ of fines: `"€100"`, `"2 000 kr"`, `"CHF 120"`, `"£100 + 3 pts"`), it crowns **symmetrically centered** over the Speed + Limit pod.
- When a long fine exceeds `174 px` (`"Day-fine (income-based)"`, `"€260 + 2 pts + 1-mo ban"`), `fineLeft` clamps smoothly to `0f` (never encroaching on `RailView`) and expands cleanly rightward up to `248 px`.

### Vector Warning Triangle Geometry (Zero Emoji, Zero `saveLayer`)

Pre-build one `Path` (`warnTriPath`) in the constructor centered at `(0, 0)` (approx. `13.5 × 12 px` with rounded vertices via `quadTo`):

```java
// Vertices: top (0, -6.0), bottom-right (+6.75, +5.5), bottom-left (-6.75, +5.5), ~1.5 px corner rounding
warnTriPath.moveTo(-1.15f, -4.75f);
warnTriPath.quadTo(0f, -6.70f, 1.15f, -4.75f);
warnTriPath.lineTo(6.10f, 3.85f);
warnTriPath.quadTo(7.20f, 5.70f, 5.05f, 5.70f);
warnTriPath.lineTo(-5.05f, 5.70f);
warnTriPath.quadTo(-7.20f, 5.70f, -6.10f, 3.85f);
warnTriPath.close();
```

Render at `(Math.round(fineLeft + FINE_ICON_CX_OFFSET), FINE_CY)`:
1. Fill `warnTriPath` with `fineInkColor` (`#111214` on Amber, `#FFFFFF` on Red, modulated by `fineAlpha`).
2. Draw the `!` exclamation cutout directly on top using `fineFillColor` (avoiding `PorterDuff.CLEAR` / `saveLayer` FBO allocation!):
   - Stem: `drawRoundRect(-1.0f, -2.5f, 1.0f, 1.3f, 1.0f, 1.0f, paint)` (`2 × 3.8 px`).
   - Dot: `drawCircle(0f, 3.3f, 1.05f, paint)`.

---

## 4. Razor-Sharp 160 dpi Typography & Hardware Rendering Rules

On this `1024 × 600` (`160 dpi`, 1x physical pixel) LCD, Skia's `SUBPIXEL_TEXT_FLAG`, fractional sizes, unrounded baselines, and residual `c.scale()` matrices are the direct cause of blurry numbers. Follow all **six** rules strictly:

1. **No `SUBPIXEL_TEXT_FLAG` on HUD paints**: Construct every `TextPaint` in `SpeedHudView` with a local helper instead of `Ui.text(...)`:
   ```java
   private static TextPaint crispText(Typeface face, int sizePx, float letterSpacing, boolean tnum) {
       TextPaint p = new TextPaint(Paint.ANTI_ALIAS_FLAG);
       p.setHinting(Paint.HINTING_ON);
       p.setLinearText(false);
       p.setSubpixelText(false);
       p.setTypeface(face);
       p.setTextSize(sizePx);
       if (letterSpacing != 0f) p.setLetterSpacing(letterSpacing);
       if (tnum) p.setFontFeatureSettings("tnum");
       return p;
   }
   ```
2. **Authentic condensed traffic-sign typeface for speed limits**:
   - `private static final Typeface LIMIT_FACE = Typeface.create("sans-serif-condensed", Typeface.BOLD);` (Android 10 system `RobotoCondensed-Bold.ttf` — tall, vertical-sided European road-sign numerals).
3. **Strictly integer font sizes**:
   | Paint | Typeface | Size (px) | Tracking | `tnum` | Align |
   |---|---|---|---|---|---|
   | `speedPaint` | `Ui.BOLD` | `36` (all 1–3 digits — no jump at `99 → 100`) | `-0.02f` | Yes | `CENTER` |
   | `unitPaint` | `Ui.MEDIUM` | `11` | `0.05f` | No | `CENTER` |
   | `limitPaint2` (1–2 digits) | `LIMIT_FACE` | `30` | `0f` | Yes | `CENTER` |
   | `limitPaint3` (3 digits) | `LIMIT_FACE` | `24` | `-0.02f` | Yes | `CENTER` |
   | `finePaint` | `Ui.BOLD` | `13` | `0.01f` | Yes | `LEFT` |
4. **Optical vertical centering with `getTextBounds` + integer pixel snapping**:
   - Precompute baselines once in the constructor using a reusable `Rect` (zero allocations in `onDraw`):
     ```java
     private static int opticalBaseline(TextPaint p, String sample, int centerY) {
         Rect b = new Rect();
         p.getTextBounds(sample, 0, sample.length(), b);
         return Math.round(centerY - (b.top + b.bottom) * 0.5f);
     }
     ```
   - Samples: `"80"` for `speedBaselineY` (`SPEED_OPTICAL_CY = 70`), `"km/h"` for `unitBaselineY` (`UNIT_OPTICAL_CY = 95`), `"80"` for `limitBaseline2Y` (`SIGN_CY = 78`), `"100"` for `limitBaseline3Y` (`SIGN_CY = 78`), `"€100"` for `fineBaselineY` (`FINE_CY = 16`).
   - Draw all settled text at integer coordinates (`Math.round(x)`, `baselineY`).
5. **Identity Canvas transform at rest**:
   - Never push `c.scale(...)` or `c.translate(...)` when `Math.abs(scale - 1f) < 0.001f && Math.abs(dy) < 0.05f`.
   - On `show(true, false)`, `withLayer()` automatically tears down the temporary hardware layer when the 280 ms entrance finishes so resting text renders directly to the window surface at native 1:1 pixels.
6. **Hardware scissor `clipRect` only (no `clipPath`, no `saveLayer`)**:
   - During speed digit roll (`speedRoll < 1f`): `c.clipRect(12f, 48f, 92f, 92f)`.
   - During limit numeral swap (`limitSwap < 1f`): `c.clipRect(signCx - 23f, SIGN_CY - 16f, signCx + 23f, SIGN_CY + 16f)` (lies cleanly inside the `R = 26 px` white disc).
   - During fine text swap (`fineTextSwap < 1f`): `c.clipRect(fineLeft + FINE_TEXT_X_OFFSET - 2f, FINE_TOP + 3f, fineLeft + fineDrawW - 10f, FINE_BOTTOM - 3f)`.
   - When settled (`progress >= 1f`): **zero `clipRect` calls**.

---

## 5. Day & Night Color System (`Theme.java` Integration)

All colors derive from `Theme.DAY` / `Theme.NIGHT` with high-contrast automotive overrides where daylight legibility on white requires darker pigment.

| Token | `Theme.DAY` | `Theme.NIGHT` | Usage |
|---|---|---|---|
| **Pod fill — Normal** | `t.surface` (`0xFFFFFFFF`) | `t.surface` (`0xFF181A1F`) | Base capsule fill |
| **Pod fill — Amber** | `Theme.over(Theme.alpha(t.amber, 0.10f), t.surface)` | `Theme.over(Theme.alpha(t.amber, 0.14f), t.surface)` | Subtle warm overspeed wash |
| **Pod fill — Red** | `Theme.over(Theme.alpha(t.red, 0.14f), t.surface)` | `Theme.over(Theme.alpha(t.red, 0.22f), t.surface)` | Clear high-overspeed wash |
| **Pod border — Normal** | `t.hairline` (`0x12000000`) | `t.hairline` (`0x14FFFFFF`) | `1 px` resting edge |
| **Pod specular — Normal** | `0` (off) | `t.specular` (`0x0FFFFFFF`) | `1 px` top gloss (`POD_LEFT + POD_R` to `right - POD_R`, `POD_TOP + 1f`) |
| **Pod border — Amber** | `Theme.alpha(t.amber, 0.85f)` | `Theme.alpha(t.amber, 0.85f)` | `2 px` illuminated amber rim |
| **Pod border — Red** | `t.red` (`0xFFFF3B30`) | `t.red` (`0xFFFF453A`) | `2 px` red rim, alpha pulses `0.68..1.00` |
| **Pod red outer halo** | `t.red` at alpha `0.04..0.14` | `t.red` at alpha `0.08..0.22` | `2 px` stroke expanded `+1.5 px` outside pod during Red pulse |
| **Speed digits — Normal** | `t.ink` (`0xFF1C1C1E`) | `t.ink` (`0xFFF5F5F7`) | High contrast neutral |
| **Speed digits — Amber** | `0xFFC86D00` *(darkened for daylight legibility on `#FFF5E5`)* | `t.amber` (`0xFFFF9F0A`) | Readable in direct sun + luminous at night |
| **Speed digits — Red** | `0xFFD92B2B` | `t.red` (`0xFFFF453A`) | Unmistakable overspeed digits |
| **Unit (`km/h` / `mph`)** | `t.ink2` (`0xFF636366`) | `t.ink2` (`0xFF98989F`) | Secondary hierarchy |
| **Sign red ring** | `0xFFD92B2B` | `0xFFE03A3A` | Solid outer circle (`R = 32`) |
| **Sign inner disc** | `0xFFFFFFFF` | `0xFFECEDF2` | Solid inner circle (`R = 26`); glare-softened at night |
| **Sign numeral** | `0xFF0E1013` | `0xFF0E1013` | Deep ink on light disc |
| **Sign socket rim** | `0x18000000` (`1 px`) | `0x30000000` (`1 px`) | Subtle physical seating ring at `R = 32` |
| **Fine fill — Caution** | `0xFFF59E0B` | `0xFFE59008` | Solid automotive Signal Amber |
| **Fine ink & icon — Caution** | `0xFF111214` | `0xFF111214` | ~9.5:1 contrast on amber |
| **Fine border — Caution** | `0x1F000000` (`1 px`) | `0x24FFFFFF` top specular (`1 px`) + `0x24000000` edge | Tactile OEM badge definition |
| **Fine fill — Severe** | `0xFFDC2626` | `0xFFE03131` | Solid automotive Signal Red |
| **Fine ink & icon — Severe** | `0xFFFFFFFF` | `0xFFFFFFFF` | Crisp white on red |
| **Fine border — Severe** | `0x24000000` (`1 px`) | `0x2EFFFFFF` top specular (`1 px`) + `0x24000000` edge | Crisp physical rim |
| **Fine severe outer halo** | `0xFFDC2626` at alpha `0.06..0.16` | `0xFFFF453A` at alpha `0.10..0.24` | Soft breathing pulse synced with red phase |

---

## 6. 60 fps Unified Animation Engine & State Machine

Replace all individual `ValueAnimator` fields (`limitAnim`, `fineAnim`) with a **single zero-allocation `Choreographer.FrameCallback` step loop** that runs **only while an animation or red pulse is active**, and unschedules itself immediately when settled (`0%` idle CPU, `0` GC allocations per frame).

### 6.1 Ticker Lifecycle & Frame Step

```java
private final Choreographer choreographer = Choreographer.getInstance();
private boolean tickerRunning;
private long lastFrameNanos;

private final Choreographer.FrameCallback frameCallback = new Choreographer.FrameCallback() {
    @Override public void doFrame(long frameTimeNanos) {
        tickerRunning = false;
        if (getVisibility() != VISIBLE || !isAttachedToWindow()) {
            lastFrameNanos = 0L;
            return;
        }
        float dt = lastFrameNanos == 0L ? (1f / 60f)
                : Ui.clamp((frameTimeNanos - lastFrameNanos) * 1e-9f, 0.001f, 0.050f);
        lastFrameNanos = frameTimeNanos;
        boolean more = stepAnimations(dt);
        invalidate();
        if (more) {
            tickerRunning = true;
            choreographer.postFrameCallback(this);
        } else {
            lastFrameNanos = 0L;
        }
    }
};
```

**Lifecycle rules:**
- `ensureTicker()`: if `getVisibility() == VISIBLE && isAttachedToWindow() && !tickerRunning && hasActiveAnimation()`, set `tickerRunning = true; lastFrameNanos = 0L; choreographer.postFrameCallback(frameCallback);`.
- `stopTicker()`: if `tickerRunning`, `choreographer.removeFrameCallback(frameCallback); tickerRunning = false; lastFrameNanos = 0L;`.
- Call `stopTicker()` in `onDetachedFromWindow()` and whenever `onVisibilityChanged(...)` / `onWindowVisibilityChanged(...)` becomes `!= VISIBLE`. Call `ensureTicker()` when becoming `VISIBLE`.
- **Snap-when-hidden rule**: Whenever `setSpeed`, `setLimit`, `setFine`, or `syncUnits` is called while `getVisibility() != VISIBLE`, snap the corresponding animation progress directly to its target (so opening Driving Mode never replays stale transitions).

### 6.2 Shared Easing Helpers (Zero Allocations)

```java
private static float easeOutCubic(float t) {
    float u = 1f - Ui.clamp(t, 0f, 1f);
    return 1f - u * u * u;
}

private static float easeInCubic(float t) {
    float c = Ui.clamp(t, 0f, 1f);
    return c * c * c;
}

/** Frame-rate independent exponential smoothing toward target (tau in seconds). */
private static float approach(float cur, float target, float dt, float tau) {
    if (Math.abs(target - cur) < 0.001f) return target;
    float alpha = 1f - (float) Math.exp(-dt / tau);
    float next = cur + (target - cur) * alpha;
    return Math.abs(target - next) < 0.001f ? target : next;
}
```

### 6.3 Complete Animation Catalog & State Transitions

#### A. Whole-HUD Entrance / Exit (`show(boolean on, boolean immediate)`)
- **Show**: `alpha: 0 → 1`, `translationY: 14f → 0f`, `scaleX/Y: 0.95f → 1f`, `280 ms`, `Ui.OUT`, `.withLayer()` (layer cleared on completion). Calls `ensureTicker()` if any pulse/animation is pending.
- **Hide**: `alpha: 1 → 0`, `translationY: 0f → 10f`, `scaleX/Y: 1f → 0.96f`, `180 ms`, `Ui.IN`, `.withLayer()`, end action sets `GONE` and calls `stopTicker()`. Immediate (`immediate == true`) snaps without animation.

#### B. Speed Numeral Odometer Roll & Unit Switch (`setSpeed`, `syncUnits`)
- **Pre-allocated digit buffers**: `private final char[] prevSpeedChars = new char[4], currSpeedChars = new char[4];` + `prevSpeedLen`, `currSpeedLen`, plus `digitAdvance = speedPaint.measureText("0")`.
- **State**: `float speedRoll = 1f` (`0 → 1` over `0.150f` s), `int speedRollDir` (`+1` accelerating: old rolls up `0 → -11 px`, new rises `+11 → 0 px`; `-1` decelerating: old rolls down `0 → +11 px`, new drops `-11 → 0 px`).
- **Behavior**:
  - When `newDisplaySpeed != oldDisplaySpeed` (and visible):
    - Snapshot `currSpeedChars` → `prevSpeedChars`, write new string chars into `currSpeedChars`.
    - `speedRollDir = (newVal > oldVal) ? +1 : -1;`
    - `speedRoll = 0f;`
  - **Per-digit column roll** (when `prevSpeedLen == currSpeedLen` and neither is `"—"`):
    - Compute leftmost digit center `startX = SPEED_CX - (currSpeedLen - 1) * 0.5f * digitAdvance`.
    - For each column `i`:
      - If `prevSpeedChars[i] == currSpeedChars[i]`: draw `currSpeedChars[i]` **stationary** at full alpha at `(startX + i * digitAdvance, speedBaselineY)`!
      - Else: with `e = easeOutCubic(speedRoll)`, draw `prevSpeedChars[i]` at `y = speedBaselineY - speedRollDir * 11f * e` with `alpha = 1 - e`, and `currSpeedChars[i]` at `y = speedBaselineY + speedRollDir * 11f * (1 - e)` with `alpha = e`.
  - **Whole-string cross-slide** (when digit count changes, e.g., `99 → 100`, `100 → 99`, or `— ↔ 0`):
    - Cross-slide whole `prevSpeedText` and `speedText` vertically (`±9 px`) with `easeOutCubic(speedRoll)` over `0.160f` s.
  - **Settled (`speedRoll >= 1f`)**: draw `speedText` once at `(SPEED_CX, speedBaselineY)` with no clip rect.
- **Unit switch (`km/h ↔ mph`)**: `unitFade` animates `0 → 1` over `0.180f` s (crossfading `prevUnitText` → `speedUnitText`), and also updates speed + limit cleanly.

#### C. Unified Capsule Expansion & Speed Limit Sign (`setLimit`)
- **State**:
  - `float podExpand = 0f` (`0` = solo `104 px`, `1` = expanded `174 px`), target `podExpandTarget = (targetLimitKph > 0 ? 1f : 0f)`.
    - **Spring physics** for pod expansion (gives tactile mechanical smoothness): `podExpandVel`, `stiffness = 340f`, `damping = 28f` (critically-damped-adjacent with ~1.5% micro-settle; clamps `podExpand >= 0f` so width never shrinks below `104 px`).
    - Current width: `podDrawW = POD_W_SOLO + (POD_W_LIMIT - POD_W_SOLO) * podExpand`.
  - `float signAppear = 0f` (`0 → 1` over `0.240f` s on show, `1 → 0` over `0.170f` s on hide).
    - Coupled slide & scale:
      - `float e = (targetLimitKph > 0) ? easeOutCubic(signAppear) : easeInCubic(signAppear);`
      - `signScale = 0.72f + 0.28f * e + signPulseBoost;`
      - `signDrawCx = SIGN_CX - 10f * (1f - e);` (emerge rightward inside the expanding capsule; snapped to integer `SIGN_CX` when `signAppear >= 0.999f`).
    - When hiding (`targetLimitKph == 0`), clear `drawnLimitKph = 0` only after `signAppear <= 0.005f` and `podExpand <= 0.005f`.
  - **Limit value change (`50 → 80`, `80 → 50`, `80 → 100`)**:
    - When `norm > 0 && drawnLimitKph > 0 && norm != drawnLimitKph`:
      - Snapshot `prevLimitText = limitText`, `prevLimitThreeDigits = (drawnLimitDisplay >= 100)`.
      - Update `drawnLimitKph = norm`, `syncLimitDisplay()`.
      - `limitSwapDir = (norm > oldLimitKph) ? +1 : -1;`
      - `limitSwap = 0f` (`0 → 1` over `0.220f` s, `easeOutCubic`).
      - `signPulse = 1f` (decays `1 → 0` over `0.240f` s; `signPulseBoost = 0.06f * (float) Math.sin(Math.PI * (1f - signPulse))` → subtle `1.0 → 1.06 → 1.0` ring pulse!).
    - Inside the white disc (clipped via `clipRect` only while `limitSwap < 1f`):
      - Old limit text slides out `0 → -limitSwapDir * 12 px` (`alpha: 1 → 0`).
      - New limit text slides in `+limitSwapDir * 12 px → 0` (`alpha: 0 → 1`).

#### D. Overspeed Warning Tiers & Red Breathing Pulse (`updateTier`)
- Preserve exact hysteresis thresholds from `docs/gps-speed-and-limit.md`:
  - `NORMAL → AMBER` at `delta >= 5`, `AMBER → NORMAL` at `delta <= 3`.
  - `NORMAL/AMBER → RED` at `delta >= 10`, `RED → AMBER` at `delta <= 8`, `RED → NORMAL` at `delta <= 3`.
- **Smooth color & stroke crossfade** (`tierBlend`: `0 → 1` over `0.220f` s `easeOutCubic`):
  - On every tier change (or theme change): snapshot current interpolated `fromPodFill, fromPodBorder, fromSpeedColor, fromBorderW` → target `toPodFill, toPodBorder, toSpeedColor, toBorderW`, set `tierBlend = 0f`.
  - Each frame: `Ui.lerpColor(from*, to*, easeOutCubic(tierBlend))` and `curBorderW = fromBorderW + (toBorderW - fromBorderW) * e`.
- **Red Breathing Pulse**:
  - `redPulseActive = (tier == TIER_RED) || (fineTargetVisible && drawnFineSevere)`.
  - `redPulseIntensity = approach(redPulseIntensity, redPulseActive ? 1f : 0f, dt, 0.10f)`.
  - When `redPulseIntensity > 0.005f`: advance `pulsePhase = (pulsePhase + dt * (2f * Math.PI / 1.4f)) % (2f * Math.PI)`.
  - `float wave = 0.5f + 0.5f * (float) Math.sin(pulsePhase);` (smooth `1.4 s` sine wave).
  - Modulates **only** the Red pod border alpha (`0.68f + 0.32f * wave`), the subtle `+1.5 px` outer pod red halo, and the severe fine pill's subtle outer halo. Speed digits and fine text **never** blink or fade.

#### E. Overhead Speeding Fine Capsule (`setFine`)
- **Debounce rules** (preserved): `FINE_SHOW_DEBOUNCE_MS = 1500L` onset, `FINE_HIDE_DEBOUNCE_MS = 500L` exit; immediate update (animated!) on bracket changes once shown; immediate animated dismiss if `setLimit(0)`.
- **State variables**:
  - `float fineAppear = 0f` (`0` tucked behind pod, `1` fully risen `8 px` above pod).
    - Onset (`fineTargetVisible == true`): `0 → 1` over `0.260f` s (`easeOutCubic`).
    - Dismiss (`fineTargetVisible == false`): `1 → 0` over `0.200f` s (`easeInCubic`).
    - Mapped transform:
      - `fineTranslateY = 18f * (1f - e)` (slides out from behind the speedometer capsule!).
      - `fineScale = (0.86f + 0.14f * e) * (1f + fineBumpBoost)` pivoted at `(fineLeft + fineDrawW * 0.5f, FINE_BOTTOM)`.
      - `fineAlpha = e`.
  - **Width & Center-X Morph**:
    - `fineTargetW = Ui.clamp(FINE_TEXT_X_OFFSET + finePaint.measureText(drawnFineText) + FINE_RIGHT_PAD, FINE_MIN_W, FINE_MAX_W)`.
    - On first appearance (from `fineAppear <= 0.005f`): snap `fineDrawW = fineTargetW` immediately so it rises at its true width.
    - On bracket change while visible: smoothly animate `fineDrawW = approach(fineDrawW, fineTargetW, dt, 0.075f)` (~`260 ms` settle). Because `fineLeft = Math.max(0f, (podDrawW - fineDrawW) * 0.5f)`, both width and position glide together seamlessly!
  - **Fine Text Vertical Slot-Swap** (fixes *"fines changing isnt animated"*):
    - Track `drawnFineOverKmh` alongside `drawnFineLabel` and `drawnFineSevere`.
    - When `!next.label.equals(drawnFineLabel)` while `fineShown && fineAppear > 0.05f`:
      - Snapshot `prevFineText = drawnFineText`.
      - Update `drawnFineLabel = next.label`, `drawnFineText = Ui.fit(next.label, finePaint, FINE_MAX_TEXT_W)`.
      - `boolean escalating = (next.severe && !drawnFineSevere) || next.overKmh > drawnFineOverKmh;`
      - `fineSwapDir = escalating ? +1 : -1;`
      - `fineTextSwap = 0f;` (`0 → 1` over `0.220f` s `easeOutCubic`).
      - If `escalating`, set `fineBump = 1f;` (decays `1 → 0` over `0.260f` s; `fineBumpBoost = 0.065f * (float) Math.sin(Math.PI * (1f - fineBump))` → crisp tactile emphasis pop!).
      - Update `drawnFineOverKmh = next.overKmh`.
    - During `fineTextSwap < 1f` (clipped via `clipRect` to text area):
      - `prevFineText` slides `0 → -fineSwapDir * 10f * e` (`alpha: (1 - e) * fineAlpha`).
      - `drawnFineText` slides `+fineSwapDir * 10f * (1 - e) → 0` (`alpha: e * fineAlpha`).
  - **Severity Color Crossfade (`Caution Amber ↔ Severe Red`)**:
    - `float fineSevereBlend = 0f` (`0` = caution amber, `1` = severe red); approaches `drawnFineSevere ? 1f : 0f` with `tau = 0.070f` (~`240 ms`).
    - Every frame while `fineAppear > 0.005f`:
      - `curFineFill = Ui.lerpColor(cautionFill, severeFill, fineSevereBlend)`
      - `curFineInk = Ui.lerpColor(cautionInk, severeInk, fineSevereBlend)`
      - `curFineBorder = Ui.lerpColor(cautionBorder, severeBorder, fineSevereBlend)`
  - **Mid-hide reversal**: If `setFine(nonNull)` arrives while `fineTargetVisible == false` and `fineAppear > 0.005f`, cancel hide timer, set `fineTargetVisible = true`, smoothly reverse `fineAppear` back toward `1f`, and trigger text/width/severity transitions if the bracket changed.
  - **Cleanup**: Only clear `drawnFineLabel`, `drawnFineText`, `prevFineText`, `drawnFineOverKmh = 0`, `drawnFineSevere = false` when `!fineTargetVisible && fineAppear <= 0.005f`.

### 6.4 `hasActiveAnimation()` Condition

The `Choreographer` loop continues if and only if ANY of these is true:
```java
private boolean hasActiveAnimation() {
    return speedRoll < 1f
            || unitFade < 1f
            || Math.abs(podExpand - podExpandTarget) > 0.001f || Math.abs(podExpandVel) > 0.01f
            || Math.abs(signAppear - (targetLimitKph > 0 ? 1f : 0f)) > 0.001f
            || limitSwap < 1f
            || signPulse > 0f
            || tierBlend < 1f
            || redPulseActive || redPulseIntensity > 0.005f
            || Math.abs(fineAppear - (fineTargetVisible ? 1f : 0f)) > 0.001f
            || (fineAppear > 0.005f && Math.abs(fineDrawW - fineTargetW) > 0.25f)
            || fineTextSwap < 1f
            || fineBump > 0f
            || Math.abs(fineSevereBlend - (drawnFineSevere ? 1f : 0f)) > 0.001f;
}
```
At cruise speed (normal tier, steady speed, steady limit, no fine), **every single term is false** → `0` frames scheduled, `0` `onDraw` calls!

---

## 7. Exact `onDraw` Layer Order (Zero Allocations)

Pre-allocate all `Paint`, `TextPaint`, `RectF`, `Path`, and `char[4]` fields once in the constructor. Draw strictly in this back-to-front order:

1. **Layer 1 — Overhead Fine Capsule** (drawn **BEFORE** the main pod so it naturally slides up from behind the speedometer on onset and tucks back behind it on dismiss!):
   - Skip if `fineAppear <= 0.005f || (drawnFineText.isEmpty() && prevFineText.isEmpty())`.
   - Compute `fineLeft = Math.max(0f, (podDrawW - fineDrawW) * 0.5f)` and `fineRect.set(fineLeft, FINE_TOP, fineLeft + fineDrawW, FINE_BOTTOM)`.
   - Push `c.save()` + `c.translate(0f, fineTranslateY)` + `c.scale(fineScale, fineScale, fineRect.centerX(), FINE_BOTTOM)` **only if** `fineTranslateY > 0.05f || Math.abs(fineScale - 1f) > 0.001f`.
   - Stacked drop shadow matching `theme.shadowAlpha * fineAlpha / shadowReach / shadowDy`.
   - If `fineSevereBlend > 0.01f && redPulseIntensity > 0.005f`: draw `+1.5 px` outer severe red halo (`alpha = haloAlpha * fineSevereBlend * fineAlpha`).
   - Fill `fineRect` (`FINE_R = 16f`) with `curFineFill` (at `alpha255`).
   - `1 px` inset stroke with `curFineBorder` + night top specular line (`fineLeft + FINE_R` to `fineRight - FINE_R`, `FINE_TOP + 1f`).
   - Draw vector warning triangle `warnTriPath` translated to `(Math.round(fineLeft + FINE_ICON_CX_OFFSET), FINE_CY)` in `curFineInk`, plus `!` cutout in `curFineFill`.
   - Draw fine label (`fineTextSwap >= 1f`: single `drawText` at `(Math.round(fineLeft + FINE_TEXT_X_OFFSET), fineBaselineY)`; while swapping: hardware `clipRect` + vertical slot-swap of `prevFineText` and `drawnFineText`).
   - `c.restore()` if saved.

2. **Layer 2 — Main Unified Speed + Limit Capsule**:
   - Compute `podRect.set(POD_LEFT, POD_TOP, POD_LEFT + podDrawW, POD_BOTTOM)`.
   - Stacked drop shadow matching `theme.shadowAlpha / shadowReach / shadowDy` following `podRect` (`POD_R = 38f`).
   - If `tier == TIER_RED && redPulseIntensity > 0.005f`: draw subtle `+1.5 px` expanded red halo stroke (`2 px`, `alpha = (day ? 0.04..0.14 : 0.08..0.22) * redPulseIntensity`).
   - Fill `podRect` (`POD_R = 38f`) with `curPodFill`.
   - Stroke inset rim (`curBorderW`, inset by `curBorderW * 0.5f`, radius `POD_R - curBorderW * 0.5f`) with `curPodBorder` (alpha modulated `0.68..1.00` during Red pulse).
   - If `(theme.specular >>> 24) != 0 && tier == TIER_NORMAL && tierBlend >= 1f`: draw `1 px` top specular edge across `POD_LEFT + POD_R` to `podRect.right - POD_R` at `POD_TOP + 1f`.

3. **Layer 3 — Speed Numeral & Unit** (inside left anchored zone `0..104`):
   - Draw speed readout via §6.3.B (either settled single `drawText` at `(SPEED_CX, speedBaselineY)`, per-digit column roll, or whole-string cross-slide, in `curSpeedColor`).
   - Draw unit (`km/h` / `mph`) at `(SPEED_CX, unitBaselineY)` in `theme.ink2` (crossfading if `unitFade < 1f`).

4. **Layer 4 — Concentric EU Speed Limit Sign** (inside right semicircle of pod):
   - Skip if `signAppear <= 0.005f || drawnLimitKph <= 0`.
   - Push `c.save()` + `c.scale(signScale, signScale, signDrawCx, SIGN_CY)` **only if** `Math.abs(signScale - 1f) > 0.001f`.
   - Outer filled red circle: `(signDrawCx, SIGN_CY, SIGN_OUTER_R = 32f)` in `signRed` at `signAlpha255`.
   - Subtle `1 px` outer socket rim at `R = 31.5f` in `signSocketRim` (modulated by `signAppear`).
   - Inner filled disc: `(signDrawCx, SIGN_CY, SIGN_INNER_R = 26f)` in `signDisc` at `signAlpha255`.
   - Limit numeral:
     - Settled (`limitSwap >= 1f`): single `drawText(limitText, Math.round(signDrawCx), threeDigits ? limitBaseline3Y : limitBaseline2Y, threeDigits ? limitPaint3 : limitPaint2)` at `signAlpha255`.
     - Swapping (`limitSwap < 1f`): `c.save()`, hardware `c.clipRect(signDrawCx - 23f, SIGN_CY - 16f, signDrawCx + 23f, SIGN_CY + 16f)`, draw `prevLimitText` sliding out + `limitText` sliding in, `c.restore()`.
   - `c.restore()` if saved.

---

## 8. Implementation & On-Device Verification Checklist (for Gemini 4 Hydrogen)

### Code Scope
- Modify **only** `launcher/app/src/main/java/dev/hizpo/launcher/SpeedHudView.java` (public API & `X/Y/WIDTH/HEIGHT` constants drop straight into `HomeActivity.java` with zero caller changes).
- Run existing JVM unit tests (`./gradlew testDebugUnitTest`) to confirm clean build and zero regressions.

### On-Device Visual & Animation Matrix (`192.168.1.143:5555`)

Install via `./tools/launcher.sh install` and verify every state in **both Day (`lights=0`) and Night (`lights=1`)**, capturing screenshots and inspecting pixel sharpness of the speed limit digits:

1. **Solo Speed (no limit)**:
   ```bash
   adb shell am start -n dev.hizpo.launcher/.HomeActivity --es map 1 --es limit off --es event "lights=0;;speed=48"
   ```
   Verify compact `104 × 76` stadium capsule, centered crisp `48 km/h`, no limit sign, no fine pill.
2. **Limit Pop-In & Concentric Nesting**:
   ```bash
   adb shell am start -n dev.hizpo.launcher/.HomeActivity --es map 1 --es limit 50 --es event "lights=0;;speed=48"
   ```
   Verify smooth rightward capsule expansion (`104 → 174`), concentric `6 px` bezel around the `64 px` EU sign, razor-sharp condensed `"50"` (and test 3-digit `--es limit 100` / `120` for equal sharpness and centering).
3. **Limit Value Transition**:
   Switch `--es limit 50` → `--es limit 80` → `--es limit 100` → `--es limit 50`: verify smooth vertical digit slot-swap inside white disc + subtle red ring pulse.
4. **Speed Odometer Roll**:
   Step `speed=48` → `49` → `50` → `51` → `100` → `48`: verify only changing digits roll vertically (`4` holds steady on `48 → 49`), direction reverses on deceleration, `99 → 100` cross-slides cleanly with no font-size jump.
5. **Overspeed Amber + Caution Fine Overhead**:
   ```bash
   adb shell am start -n dev.hizpo.launcher/.HomeActivity --es map 1 --es limit 50 --es event "lights=0;;speed=58"
   ```
   After `1.5 s` debounce: verify solid automotive amber capsule rises smoothly **from behind the top of the speedometer**, centered over the pod, with crisp vector warning triangle and dark ink. Speed digits and `2 px` rim crossfade smoothly to amber.
6. **Fine Escalation Animation & Severe Red Pulse**:
   ```bash
   adb shell am start -n dev.hizpo.launcher/.HomeActivity --es map 1 --es limit 50 --es event "lights=0;;speed=95"
   ```
   Verify: (a) fine pill smoothly morphs width and X-alignment (clamped at `left = 0` for long severe strings), (b) fine text vertically slot-swaps upward with escalation scale pop, (c) fine fill/ink smoothly crossfade from solid Amber/dark to solid Red/white, (d) pod shifts smoothly to Red tier with gentle `1.4 s` breathing rim/halo while digits remain solid.
7. **Fine De-escalation & Dismiss**:
   Drop `speed=58` (verify downward text slot-swap + red→amber crossfade + width shrink), then drop `speed=48` (verify `0.5 s` debounce then smooth tuck-down behind speedometer).
8. **Night Mode Verification**:
   Repeat states 2, 5, 6 with `lights=1` and verify glare-controlled off-white sign disc (`#ECEDF2`), crisp night specular highlights, and legible amber/red contrast.
9. **60 fps & Idle Verification**:
   Confirm `render fps=60.0` in `logcat -s 206Home3D` during a route test with active fine + red pulse, and confirm zero idle invalidations when settled in normal tier.
10. **Mandatory Reset After Testing**:
    ```bash
    adb shell am start -n dev.hizpo.launcher/.HomeActivity --es sim off --es nav off --es gps off --es map 0 --es limit off --es event "lights=0;;reverse=0;;speed=0"
    ```
    Leave `dev.hizpo.launcher/.HomeActivity` in the foreground.
