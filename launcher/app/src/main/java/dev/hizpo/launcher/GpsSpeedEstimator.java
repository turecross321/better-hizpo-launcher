package dev.hizpo.launcher;

/**
 * Ground speed for the Driving Mode HUD, from GPS fixes (docs/gps-speed-and-limit.md §1). No Android imports, so it
 * runs in plain JUnit; CarSource converts Location into {@link Fix}.
 *
 * <ul>
 *   <li>Doppler speed ({@code Location.getSpeed()}) is the measurement; the position delta is only a high-variance
 *       fallback for fixes without a speed.</li>
 *   <li>Noise-gated road grade: a winsorized 5 s vertical-rate average, shrunk by its own signal-to-noise ratio
 *       (Wiener), so a bouncing altitude never inflates the speed but a real hill adds its 0.1-1 km/h.</li>
 *   <li>Two-state Kalman filter [v, a] whose process noise rises when the innovation says we are braking or
 *       accelerating hard.</li>
 *   <li>Zero clamp with a stationary latch, integer display hysteresis, a 3.5 s stale timeout, and an optional
 *       CAN-bus speed that confirms standstill and bridges tunnels.</li>
 * </ul>
 *
 * Nothing allocates after construction: {@link Fix} is reusable ({@link Fix#set}) and {@link Estimate} is one object
 * the estimator rewrites on every call (read it, do not keep it). Not thread safe; the caller serialises.
 */
final class GpsSpeedEstimator {
    enum Source { NONE, GPS_DOPPLER, GPS_POS_DELTA, CAN_BRIDGE }

    /** One GPS fix. Reusable: {@link #set} overwrites every field. */
    static final class Fix {
        long elapsedMs;
        double latDeg, lonDeg;
        boolean hasAltitude;
        double altitudeM;
        boolean hasHorizAccuracy;
        float horizAccuracyM;
        boolean hasVertAccuracy;
        float vertAccuracyM;
        boolean hasSpeed;
        float speedMps;
        boolean hasSpeedAccuracy;
        float speedAccuracyMps;

        Fix() { }

        Fix(long elapsedMs, double latDeg, double lonDeg, boolean hasAltitude, double altitudeM,
            boolean hasHorizAccuracy, float horizAccuracyM, boolean hasVertAccuracy, float vertAccuracyM,
            boolean hasSpeed, float speedMps, boolean hasSpeedAccuracy, float speedAccuracyMps) {
            set(elapsedMs, latDeg, lonDeg, hasAltitude, altitudeM, hasHorizAccuracy, horizAccuracyM,
                    hasVertAccuracy, vertAccuracyM, hasSpeed, speedMps, hasSpeedAccuracy, speedAccuracyMps);
        }

        Fix set(long elapsedMs, double latDeg, double lonDeg, boolean hasAltitude, double altitudeM,
                boolean hasHorizAccuracy, float horizAccuracyM, boolean hasVertAccuracy, float vertAccuracyM,
                boolean hasSpeed, float speedMps, boolean hasSpeedAccuracy, float speedAccuracyMps) {
            this.elapsedMs = elapsedMs;
            this.latDeg = latDeg;
            this.lonDeg = lonDeg;
            this.hasAltitude = hasAltitude;
            this.altitudeM = altitudeM;
            this.hasHorizAccuracy = hasHorizAccuracy;
            this.horizAccuracyM = horizAccuracyM;
            this.hasVertAccuracy = hasVertAccuracy;
            this.vertAccuracyM = vertAccuracyM;
            this.hasSpeed = hasSpeed;
            this.speedMps = speedMps;
            this.hasSpeedAccuracy = hasSpeedAccuracy;
            this.speedAccuracyMps = speedAccuracyMps;
            return this;
        }
    }

    /** What the HUD shows. The estimator's own instance, rewritten by every call: copy what you keep. */
    static final class Estimate {
        /** False when never fixed or stale (more than 3.5 s without GPS or CAN). */
        boolean valid;
        /** Filtered 3D road speed in m/s, 0 when clamped. */
        float speedMps;
        float speedKmh;
        /** Hysteresis-rounded km/h, -1 when not valid. */
        int displayKmh = -1;
        /** Estimated road grade, -18..+18 %, 0 when gated off. */
        float gradePercent;
        float accelMps2;
        Source source = Source.NONE;
    }

    // ---- tuning (see the document for where each number comes from) ----
    static final long FRESH_MS = 2500, STALE_MS = 3500;
    private static final float POOR_ACC_M = 25f, MAX_POOR_MOVING_ACC_M = 50f, MAX_POOR_LAUNCH_ACC_M = 60f,
            MULTIPATH_ACC_M = 15f;
    private static final float LATCH_KMH = 3.5f, LATCH_FAST_KMH = 6f, LATCH_BRISK_KMH = 12f,
            LATCH_HIGH_KMH = 25f, LATCH_FAST_ACC_M = 12f, STOP_KMH = 1.5f;
    private static final float ANCHOR_MIN_DISP_M = 4.0f, ANCHOR_BRISK_DISP_M = 3.0f,
            ANCHOR_CRAWL_DISP_M = 2.5f, ANCHOR_POS_DELTA_DISP_M = 5.0f;
    private static final float MAX_SACC_NOISE_FLOOR_MPS = 1.5f;
    private static final float LOW_MOTION_MAX_STEP_M = 0.8f;
    private static final long LOW_ANCHOR_HOLD_MS = 3500L;
    private static final float HYSTERESIS_KMH = 0.65f;
    private static final float P11_MIN = 0.003f;
    private static final float TAU_A = 3f, Q_CRUISE = 0.02f, Q_MANEUVER = 12f;
    private static final float A_MIN = -11f, A_MAX = 6f, EXTRAPOLATE_LIMIT = 3f;
    private static final float VZ_MIN_SPEED = 15f / 3.6f, VZ_MAX_SIGMA_M = 20f, VZ_MAX_POS_SIGMA_M = 8f;
    private static final float TAU_Z = 5f, TAU_EMP = 6f, TAU_DECAY = 3f, MAX_GRADE = 0.18f, T_EFF = 2f * TAU_Z;
    private static final double EARTH_M = 6_371_000.0;
    private static final long CAN_FRESH_MS = 1500;

    // ---- filter state ----
    private boolean fixed;          // any fix seen
    private long lastMs;            // last fix that counted as news (an update, or a stationary one)
    private Source lastSrc = Source.NONE;
    private boolean moving;
    private int steady;             // consecutive fixes above the launch threshold while stopped
    private int poorSteady;         // consecutive high-speed fixes with huge displacement during poor accuracy
    private int zeroDopplerTicks;   // consecutive fixes with speed=0 despite strong position-delta travel
    private int lowMotionTicks;     // consecutive low-speed + near-zero-displacement fixes while moving
    private int outliers;           // consecutive fixes rejected as multipath
    private long poorPrevMs;
    private double poorPrevLat, poorPrevLon;
    private float v, a, p00, p01, p11;
    private float pp00, pp01, pp11; // predicted covariance scratch

    // stationary position anchor (suppresses Doppler noise unclamping while parked/stopped)
    private boolean hasAnchor;
    private double anchorLat, anchorLon;
    // low-speed standstill anchor (catches oscillating +-2 m GPS jitter at traffic lights)
    private boolean hasLowAnchor;
    private double lowAnchorLat, lowAnchorLon;
    private long lowAnchorMs;

    // previous fix, for position deltas and altitude rate
    private boolean hasPrev, prevHasAlt;
    private long prevMs;
    private double prevLat, prevLon, prevAlt;
    private float prevAcc;
    private float lastAcc = 5f;

    // grade
    private float vz, sigEmp, sigZEff = VZ_MAX_SIGMA_M, gradePct;

    // display
    private int disp = -1;

    // CAN
    private float canMps = -1f, kCan = 0.95f;
    private long canMs = Long.MIN_VALUE / 2, calibratedFix = Long.MIN_VALUE;
    private int canZeroTicks;

    private final Estimate est = new Estimate();

    void reset() {
        fixed = moving = hasPrev = prevHasAlt = hasAnchor = hasLowAnchor = false;
        lastSrc = Source.NONE;
        steady = poorSteady = zeroDopplerTicks = lowMotionTicks = outliers = canZeroTicks = 0;
        anchorLat = anchorLon = lowAnchorLat = lowAnchorLon = poorPrevLat = poorPrevLon = 0.0;
        lowAnchorMs = poorPrevMs = 0L;
        v = a = p00 = p01 = p11 = vz = sigEmp = gradePct = 0f;
        sigZEff = VZ_MAX_SIGMA_M;
        lastAcc = 5f;
        disp = -1;
        canMps = -1f;
        kCan = 0.95f;
        canMs = Long.MIN_VALUE / 2;
        calibratedFix = Long.MIN_VALUE;
        lastMs = prevMs = 0;
        est.valid = false;
        est.displayKmh = -1;
        est.speedMps = est.speedKmh = est.gradePercent = est.accelMps2 = 0f;
        est.source = Source.NONE;
    }

    /** The learned ratio of true ground speed to the car's CAN speed (initially 0.95). */
    float canScale() {
        return kCan;
    }

    // ---------------------------------------------------------------------------------------------
    // fixes

    Estimate onFix(Fix f) {
        if (fixed && f.elapsedMs <= lastMs || hasPrev && f.elapsedMs <= prevMs) {
            long refMs = Math.max(lastMs, prevMs);
            if (f.elapsedMs < refMs - 10_000L) {
                reset(); // clock jumped backward (e.g. GNSS/sleep reset): recover cleanly instead of locking out forever
            } else {
                return estimateAt(refMs); // out of order / duplicate: nothing to learn
            }
        }
        final boolean hasValidHAcc = f.hasHorizAccuracy && Float.isFinite(f.horizAccuracyM) && f.horizAccuracyM > 0f;
        final float accP = hasValidHAcc ? f.horizAccuracyM : 5f;
        final boolean poor = hasValidHAcc && f.horizAccuracyM > POOR_ACC_M;
        final boolean hasValidDoppler = f.hasSpeed && Float.isFinite(f.speedMps) && f.speedMps >= 0f;
        final boolean hasValidSAcc = f.hasSpeedAccuracy && Float.isFinite(f.speedAccuracyMps) && f.speedAccuracyMps > 0f;

        boolean poorOverrideLaunch = false;
        if (poor) {
            if (!moving) {
                if (!hasAnchor) {
                    if (hasPrev) setAnchor(prevLat, prevLon);
                    else setAnchor(f.latDeg, f.lonDeg);
                }
                float poorDispM = (float) distance(anchorLat, anchorLon, f.latDeg, f.lonDeg);
                boolean poorStepped = poorPrevMs <= 0L
                        || distance(poorPrevLat, poorPrevLon, f.latDeg, f.lonDeg) >= 2.5;
                if (accP <= MAX_POOR_LAUNCH_ACC_M && hasValidDoppler && f.speedMps >= 5f
                        && poorDispM >= Math.max(45f, 2.0f * accP) && poorStepped) {
                    poorSteady++;
                    poorOverrideLaunch = poorSteady >= 2;
                } else {
                    poorSteady = 0;
                }
                poorPrevMs = f.elapsedMs;
                poorPrevLat = f.latDeg;
                poorPrevLon = f.lonDeg;
                if (!poorOverrideLaunch) {
                    fixed = true;
                    lastMs = f.elapsedMs;
                    lastSrc = f.hasSpeed ? Source.GPS_DOPPLER : Source.GPS_POS_DELTA;
                    steady = 0;
                    return estimateAt(f.elapsedMs);
                }
            } else if (!(accP <= MAX_POOR_MOVING_ACC_M && hasValidDoppler)) {
                // While already moving, ignore severe non-Doppler or >50 m accuracy spikes and let staleness run.
                return estimateAt(f.elapsedMs);
            }
        } else {
            poorSteady = 0;
            poorPrevMs = 0L;
        }

        // 1. the horizontal speed this fix measures
        final double dt = hasPrev ? (f.elapsedMs - prevMs) / 1000.0 : 0.0;
        final boolean hasPosDelta = hasPrev && dt >= 0.2 && dt <= 5.0;
        final float stepM = hasPrev ? (float) distance(prevLat, prevLon, f.latDeg, f.lonDeg) : 0f;
        final float posDeltaMps = hasPosDelta ? (float) (stepM / dt) : -1f;
        if (hasValidDoppler && f.speedMps < 0.2f && hasPosDelta && posDeltaMps * 3.6f >= 8.0f
                && accP <= MAX_POOR_LAUNCH_ACC_M
                && (moving || (hasAnchor && distance(anchorLat, anchorLon, f.latDeg, f.lonDeg) >= Math.max(15f, 1.5f * accP)))) {
            zeroDopplerTicks++;
        } else {
            zeroDopplerTicks = 0;
        }
        float vh, r;
        Source src;
        if (hasValidDoppler && !(zeroDopplerTicks >= 2 && hasPosDelta)) {
            vh = f.speedMps;
            float sv = poor ? 4f : (hasValidSAcc ? clamp(f.speedAccuracyMps, 0.25f, 4f) : 0.5f);
            if (!poor && accP > MULTIPATH_ACC_M) sv *= 1.5f;
            r = sv * sv;
            src = Source.GPS_DOPPLER;
        } else if (hasPosDelta) {
            vh = posDeltaMps;
            r = (float) Math.max(1.0, ((double) accP * accP + (double) prevAcc * prevAcc) / (dt * dt));
            src = Source.GPS_POS_DELTA;
        } else {
            if (!moving && !hasAnchor) setAnchor(f.latDeg, f.lonDeg);
            remember(f, accP); // the first fix, or one after a long gap: nothing to measure yet
            return estimateAt(f.elapsedMs);
        }

        // 2. the filter
        boolean accepted = true;
        if (!moving) {
            float kmh = vh * 3.6f;
            float clampedSAcc = hasValidSAcc ? Math.min(f.speedAccuracyMps, MAX_SACC_NOISE_FLOOR_MPS) : 0f;
            boolean shouldMove;
            if (!hasPrev && !hasAnchor) {
                boolean dopplerAboveNoise = src != Source.GPS_DOPPLER || clampedSAcc <= 0f
                        || vh >= 2.0f * clampedSAcc;
                steady = (kmh >= LATCH_KMH && dopplerAboveNoise) ? steady + 1 : 0;
                // First fix ever (e.g. app launched mid-drive): allow immediate latch on a clean Doppler fix.
                shouldMove = src == Source.GPS_DOPPLER && kmh >= LATCH_FAST_KMH
                        && accP <= LATCH_FAST_ACC_M && dopplerAboveNoise;
            } else {
                if (!hasAnchor) setAnchor(prevLat, prevLon);
                float dispM = (float) distance(anchorLat, anchorLon, f.latDeg, f.lonDeg);
                boolean largeDisp = dispM >= Math.max(12f, 1.25f * accP);
                boolean dopplerAboveNoise = src != Source.GPS_DOPPLER || clampedSAcc <= 0f
                        || vh >= 2.0f * clampedSAcc || largeDisp;
                steady = (kmh >= LATCH_KMH && dopplerAboveNoise) ? steady + 1 : 0;
                float needDispM = src == Source.GPS_POS_DELTA
                        ? Math.max(ANCHOR_POS_DELTA_DISP_M, 0.8f * accP)
                        : Math.max(ANCHOR_MIN_DISP_M, 0.65f * accP);
                boolean steadyLaunch = steady >= 2 && dispM >= needDispM;
                boolean slowCrawlLaunch = src == Source.GPS_DOPPLER && steady >= 3
                        && kmh >= 5.0f && accP <= 10f && dopplerAboveNoise && dispM >= ANCHOR_CRAWL_DISP_M;
                boolean briskLaunch = src == Source.GPS_DOPPLER && kmh >= LATCH_BRISK_KMH
                        && accP <= LATCH_FAST_ACC_M && dopplerAboveNoise && dispM >= ANCHOR_BRISK_DISP_M;
                boolean highSpeedLaunch = src == Source.GPS_DOPPLER && kmh >= LATCH_HIGH_KMH
                        && !poor && dispM >= Math.max(12f, accP);
                shouldMove = poorOverrideLaunch || steadyLaunch || slowCrawlLaunch || briskLaunch || highSpeedLaunch;
                if (!shouldMove && kmh < 1.5f && accP <= 10f && dispM < 8f) {
                    // Gently track slow atmospheric drift while genuinely parked, without chasing jumps.
                    anchorLat += 0.1 * (f.latDeg - anchorLat);
                    anchorLon += 0.1 * (f.lonDeg - anchorLon);
                }
            }
            if (shouldMove) {
                moving = true;
                hasAnchor = false;
                hasLowAnchor = false;
                poorSteady = 0;
                lowMotionTicks = 0;
                seed(vh, r);
            } else {
                if (!hasAnchor) setAnchor(f.latDeg, f.lonDeg);
                clampStopped();
            }
        } else if (f.elapsedMs - lastMs > STALE_MS) {
            hasLowAnchor = false;
            lowMotionTicks = 0;
            seed(vh, r); // came back from a tunnel: the old state means nothing
        } else {
            float vMeas = compensate(f, vh, dt, accP);
            accepted = kalman(vMeas, r, accP, f.elapsedMs);
            if (accepted && hasPrev && dt >= 0.5 && dt <= 3.0) {
                if (v * 3.6f < 4.5f && vh * 3.6f < 4.8f) {
                    if (stepM < LOW_MOTION_MAX_STEP_M) lowMotionTicks++;
                    else lowMotionTicks = 0;
                    if (!hasLowAnchor) {
                        hasLowAnchor = true;
                        lowAnchorLat = f.latDeg;
                        lowAnchorLon = f.lonDeg;
                        lowAnchorMs = f.elapsedMs;
                    } else {
                        float lowDisp = (float) distance(lowAnchorLat, lowAnchorLon, f.latDeg, f.lonDeg);
                        float crawlGate = clamp(0.35f * accP, 2.2f, 4.5f);
                        if (lowDisp >= crawlGate) {
                            // Genuinely crawling in traffic: advance anchor and keep moving.
                            lowAnchorLat = f.latDeg;
                            lowAnchorLon = f.lonDeg;
                            lowAnchorMs = f.elapsedMs;
                        } else if (f.elapsedMs - lowAnchorMs >= LOW_ANCHOR_HOLD_MS) {
                            // Oscillating GPS jitter inside the noise cloud for >= 3.5 s -> stopped at a light.
                            lowMotionTicks = 3;
                        }
                    }
                } else {
                    hasLowAnchor = false;
                    lowMotionTicks = 0;
                }
            }
        }
        if (moving && (v * 3.6f < STOP_KMH || lowMotionTicks >= 3)) {
            clampStopped();
            moving = false;
            lowMotionTicks = 0;
            if (hasLowAnchor) {
                setAnchor(lowAnchorLat, lowAnchorLon);
                hasLowAnchor = false;
            } else {
                setAnchor(f.latDeg, f.lonDeg);
            }
        }
        if (accepted) {
            lastMs = f.elapsedMs;
            lastSrc = src;
            lastAcc = accP;
            fixed = true;
            remember(f, accP);
            calibrate(f.elapsedMs);
        }
        return estimateAt(f.elapsedMs);
    }

    /** What the speed is at nowElapsedMs, between fixes (and after the last one). Updates only the display latch. */
    Estimate estimateAt(long nowElapsedMs) {
        final Estimate e = est;
        long age = fixed ? nowElapsedMs - lastMs : Long.MAX_VALUE;
        float out = 0f;
        boolean valid = true;
        Source src = lastSrc;
        if (!fixed || age > STALE_MS) {
            if (canFresh(nowElapsedMs)) {
                out = canMps < 0.2f ? 0f : kCan * canMps;
                src = Source.CAN_BRIDGE;
            } else {
                valid = false;
                src = Source.NONE;
            }
        } else if (moving) {
            float t = Math.max(0L, Math.min(age, FRESH_MS)) / 1000f; // held at its 2.5 s value after that
            out = v + a * TAU_A * (1f - (float) Math.exp(-t / TAU_A));
            out = clamp(out, v - EXTRAPOLATE_LIMIT, v + EXTRAPOLATE_LIMIT);
            if (out * 3.6f < STOP_KMH) out = 0f;
        }
        e.valid = valid;
        e.source = src;
        e.speedMps = valid ? out : 0f;
        e.speedKmh = e.speedMps * 3.6f;
        boolean live = valid && src != Source.CAN_BRIDGE && moving;
        e.gradePercent = live ? gradePct : 0f;
        e.accelMps2 = live ? a : 0f;
        if (!valid) {
            disp = -1;
        } else if (e.speedMps <= 0f) {
            disp = 0;
        } else if (disp <= 0 || Math.abs(e.speedKmh - disp) >= HYSTERESIS_KMH) {
            disp = Math.round(e.speedKmh);
        }
        e.displayKmh = disp;
        return e;
    }

    // ---------------------------------------------------------------------------------------------
    // CAN (optional: this car's box sends no wheel speed, see docs/can-api.md)

    /** The car's own speed, from CAN or OBD. GPS stays the authority; this calibrates itself against it. */
    void onCanSpeed(float canSpeedMps, long elapsedMs) {
        if (canSpeedMps != canSpeedMps || canSpeedMps < 0f) return;
        canMps = canSpeedMps;
        canMs = elapsedMs;
        canZeroTicks = canSpeedMps < 0.2f ? canZeroTicks + 1 : 0;
        // Standstill confirmed by the wheels beats a GPS second of lag (not while GPS is far from stopped)
        if (canZeroTicks >= 2 && moving && v < 4f) {
            clampStopped();
            moving = false;
            steady = 0;
            hasLowAnchor = false;
            lowMotionTicks = 0;
            if (hasPrev) setAnchor(prevLat, prevLon);
        }
        calibrate(elapsedMs);
    }

    private boolean canFresh(long now) {
        return canMps >= 0f && now - canMs <= CAN_FRESH_MS && now - canMs >= -CAN_FRESH_MS;
    }

    /** k = true ground speed / CAN speed, nudged only while GPS is steady and good. Once per GPS fix. */
    private void calibrate(long now) {
        if (!moving || !fixed || now - lastMs > CAN_FRESH_MS || lastMs == calibratedFix) return;
        if (!canFresh(now) || canMps <= 10f) return;
        if (Math.abs(a) >= 0.5f || v < 10f || v > 40f || lastAcc > 8f) return;
        calibratedFix = lastMs;
        kCan = clamp(kCan + 0.02f * (v / canMps - kCan), 0.88f, 1.02f);
    }

    // ---------------------------------------------------------------------------------------------
    // internals

    private void seed(float speed, float r) {
        v = speed;
        a = 0f;
        p00 = r;
        p01 = 0f;
        p11 = 0.1f;
        outliers = 0;
        steady = 0;
    }

    private void setAnchor(double lat, double lon) {
        hasAnchor = true;
        anchorLat = lat;
        anchorLon = lon;
    }

    private void clampStopped() {
        v = a = vz = gradePct = 0f;
        p00 = p01 = 0f;
        p11 = 0.1f;
        outliers = 0;
    }

    private void remember(Fix f, float accP) {
        hasPrev = true;
        prevMs = f.elapsedMs;
        prevLat = f.latDeg;
        prevLon = f.lonDeg;
        prevAcc = accP;
        prevHasAlt = f.hasAltitude && f.altitudeM == f.altitudeM;
        prevAlt = f.altitudeM;
    }

    /** P^- = F P F^T + Q(q) for F = [[1, dt], [0, g]], into pp00/pp01/pp11. */
    private void predictCov(float q, float dt, float g) {
        float t2 = dt * dt, t3 = t2 * dt;
        pp00 = p00 + 2f * dt * p01 + t2 * p11 + q * t3 / 3f;
        pp01 = g * (p01 + dt * p11) + q * t2 * 0.5f;
        pp11 = g * g * p11 + q * dt;
    }

    /** One predict + scalar update of [v, a]. False when the fix was rejected as a multipath jump. */
    private boolean kalman(float z, float r, float accP, long nowMs) {
        float dt = clamp((nowMs - lastMs) / 1000f, 0.05f, 5f);
        float g = (float) Math.exp(-dt / TAU_A);
        float vPred = Math.max(0f, v + a * dt), aPred = g * a;
        predictCov(Q_CRUISE, dt, g);
        float res = z - vPred;
        float sNom = pp00 + r;
        if (res * res / sNom > 4f) predictCov(Q_MANEUVER, dt, g); // braking or accelerating hard: trust the fix more
        if (accP > MULTIPATH_ACC_M && outliers == 0 && Math.abs(res) > Math.max(12f, 5f * (float) Math.sqrt(sNom))) {
            outliers = 1; // once; if the next fix agrees (a real emergency stop) it is taken at once
            return false;
        }
        outliers = 0;
        float s = pp00 + r;
        float k0 = pp00 / s, k1 = pp01 / s;
        v = Math.max(0f, vPred + k0 * res);
        a = clamp(aPred + k1 * res, A_MIN, A_MAX);
        p00 = (1f - k0) * pp00;
        p01 = (1f - k0) * pp01;
        p11 = Math.max(P11_MIN, pp11 - k1 * pp01);
        return true;
    }

    /**
     * The horizontal speed vh turned into the speed along the road, from a noise-gated grade (§1.1 C).
     * Updates the vertical-rate state and gradePct; never returns less than vh.
     */
    private float compensate(Fix f, float vh, double dt, float accP) {
        boolean eligible = f.hasAltitude && f.altitudeM == f.altitudeM && prevHasAlt
                && dt >= 0.25 && dt <= 3.0 && vh >= VZ_MIN_SPEED;
        float sRep = 0f;
        if (eligible) {
            if (f.hasVertAccuracy) {
                sRep = f.vertAccuracyM;
            } else {
                sRep = 2.5f * accP;
                if (accP > VZ_MAX_POS_SIGMA_M) eligible = false;
            }
            if (sRep > VZ_MAX_SIGMA_M) eligible = false;
        }
        float dts = (float) Math.min(Math.max(dt, 0.05), 5.0);
        if (eligible) {
            float dz = (float) (f.altitudeM - prevAlt);
            float rate = clamp(dz / dts, -0.25f * vh, 0.25f * vh); // a spike cannot corrupt the average
            float e = Math.abs(dz - vz * dts);                      // jitter the reported accuracy may deny
            sigEmp += (1f - (float) Math.exp(-dts / TAU_EMP)) * (e - sigEmp);
            vz += (1f - (float) Math.exp(-dts / TAU_Z)) * (rate - vz);
            sigZEff = Math.max(sRep, 1.4826f * sigEmp);
        } else {
            vz *= (float) Math.exp(-dts / TAU_DECAY);
        }
        if (vh < 1f) {
            gradePct = 0f;
            return vh;
        }
        float g = clamp(vz / vh, -MAX_GRADE, MAX_GRADE);
        float vzCap = g * vh;
        float sVz = 1.41421356f * sigZEff / T_EFF;
        float den = vzCap * vzCap + 4f * sVz * sVz;
        float w = den > 0f ? vzCap * vzCap / den : 0f; // Wiener shrinkage: noise alone must not add speed
        gradePct = w >= 0.5f ? 100f * g : 0f;
        float vzUse = w * vzCap;
        return (float) Math.sqrt(vh * vh + vzUse * vzUse);
    }

    /** Metres between two fixes (equirectangular: plenty for a second of driving). */
    private static double distance(double lat1, double lon1, double lat2, double lon2) {
        double mid = Math.toRadians((lat1 + lat2) * 0.5);
        double dy = Math.toRadians(lat2 - lat1) * EARTH_M;
        double dx = Math.toRadians(lon2 - lon1) * Math.cos(mid) * EARTH_M;
        return Math.sqrt(dx * dx + dy * dy);
    }

    private static float clamp(float x, float lo, float hi) {
        return x < lo ? lo : Math.min(x, hi);
    }
}
