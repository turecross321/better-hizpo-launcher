package dev.hizpo.launcher;

/**
 * The driving camera's brain. Two moods, like a platformer's camera:
 * <ul>
 * <li><b>follow</b>: a steady chase view behind the car. It only zooms a little with speed and with how sharply the
 * road ahead bends; it never swings or looks sideways, so the picture does not wander;</li>
 * <li><b>overview</b>: shortly before a manoeuvre it eases out to a fixed spot in the world, high above the road
 * and off to the side, from where the car, the junction and the exit are all in view; once the car is through it
 * eases back behind the car.</li>
 * </ul>
 * Pure numbers (every output eases, so noisy input cannot make the view twitch): {@link CarStageView} turns them into a
 * camera position.
 */
final class DriveCam {
    /** The overview starts when the manoeuvre is this near (m), and not before it is this far from the car. */
    static final float OVERVIEW_START_M = 34f, OVERVIEW_MIN_M = 18f, CHAIN_MIN_M = 5f, REARM_M = 100f;
    static final float MIN_START_M = 20f, MAX_START_M = 34f;
    /** Minimum geometric turn angles (deg) for sharp-turn and complex-turn overview eligibility. */
    static final float SHARP_TURN_MIN_DEG = 95f, COMPLEX_TURN_MIN_DEG = 105f;
    /** How long after the junction the overview is held (m of travel). */
    static final float HOLD_AFTER_M = 3.5f;
    /** Overview zoom-out and return-to-chase transition durations (s). */
    static final float ENTER_S = 1.65f, EXIT_S = 1.10f;

    /** Overview framing bounds: steep crane elevation (64..72 deg) keeps the camera forward of chase cam. */
    static final float MIN_RANGE_M = 20f, MAX_RANGE_M = 58f, ELEVATION_DEG = 64f, MAX_ELEVATION_DEG = 72f, OVERVIEW_FOV = 46f;
    /** Roundabout framing bounds: high crane elevation (66..74 deg) frames the full ring and exit without pulling back. */
    static final float ROUNDABOUT_MIN_RANGE_M = 34f, ROUNDABOUT_MAX_RANGE_M = 80f, ROUNDABOUT_ELEVATION_DEG = 66f, ROUNDABOUT_MAX_ELEVATION_DEG = 74f;
    /** Anti-pullback threshold (m in car-relative forward Z): prefer higher elevation if lower elevation pulls further back. */
    private static final float ANTI_PULLBACK_FWD_M = -7.5f;

    /** 0..1 how fast the car goes (full at 100 km/h), eased. */
    float speedFactor;
    /** 0..1 how sharp the road ahead bends, eased: zoom out a little to see the turn. */
    float bend;
    /** 0..1 how far the camera has moved out to the overview position (eased with a smoothstep). */
    float overview;

    private boolean primed, active, armed = true;
    private float progress, travelled, holdUntilM, ageS, standS;


    void step(float dt, float speedMps, float relFar) {
        dt = Math.max(0f, Math.min(dt, 0.1f));
        float sfTarget = Math.max(0f, Math.min(speedMps / 27.8f, 1f));
        float bendTarget = Math.max(0f, Math.min(Math.abs(relFar) / 70f, 1f));
        if (!primed) {
            primed = true;
            speedFactor = sfTarget;
            bend = bendTarget;
        }
        speedFactor += (sfTarget - speedFactor) * k(dt, 1.5f);
        bend += (bendTarget - bend) * k(dt, 1.2f);
    }

    boolean overviewActive() { return active; }

    /** True while the overview is out or moving, so frames must keep coming. */
    boolean overviewBusy() { return active || progress > 0.002f; }

    // The overview in the car's own frame (x right, z forward, metres): where the camera stands, how high, what it looks at.
    // Each is a critically damped spring towards what {@link #solve} wants for the road ahead right now, so the view
    // glides (no snaps, no flips when the turn changes side or a second manoeuvre follows closely).
    float camRight, camFwd, camH, focusRight, focusFwd, fov = OVERVIEW_FOV;
    private final float[] cur = new float[6], vel = new float[6], goal = new float[6];
    private final float[] solveOut = new float[8], lastSolved = new float[6];
    private final float[] carGoal = new float[6], extraAnchorPts = new float[6], boundsScratch = new float[4], solScratch = new float[4];
    private final int[] anchorScratch = new int[2];
    private boolean haveGoal, haveSolved, seeded, roundaboutLatched, ovLatchedRb, lastGeoRoundabout;
    private boolean ovAnchored, haveLastCar, haveOvYaw, haveOvWorldAnchors, hasEntryAnchors, ovMarginThreat;
    private int anchorEpoch, appliedAnchorEpoch;
    private float ovAnchorX, ovAnchorZ, ovAnchorHeading, ovYawRad;
    private float ovJuncWx, ovJuncWz, ovExitWx, ovExitWz;
    private float entryAzDeg, entryJuncX, entryJuncZ, entryExitX, entryExitZ, entryTurnDeg, entryWorldExitBearingDeg;
    private float lastCarX, lastCarZ, lastCarHeading, lastTurnDeg;
    private boolean hadSignificantTurn, hasExplicitTurnProgress;
    private float curHeadingDeg, curExitBearingDeg;
    private float failS;
    static final float SPRING_W = 1.35f;          // rad/s: calm ~2.1 s settle
    static final float MARGIN_SPRING_W = 3.2f;    // rad/s: responsive margin-keeping pull-back
    /** World-stabilized overview anchor deadband (m) and slow follow time constant (s) beyond deadband. */
    static final float OV_DEADBAND_M = 4.5f, OV_DRIFT_TAU_S = 1.2f;
    /** Margin buffer (NDC) that triggers continuous re-framing before any mandatory point clips. */
    static final float MARGIN_REFRAME_PAD = 0.08f;
    /** Car-frame solver deadband while overview is out (m), ignoring small road-replan jitters. */
    static final float TARGET_DEADBAND_M = 1.6f;

    /** Fed by the planner every frame while the overview is wanted: the points to frame, car-relative (x right, z forward). */
    boolean setTargets(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH) {
        return setTargets(pts, n, turnDeg, tanHalfV, tanHalfH, 0.82f, 0.80f, 0.74f, 0.78f);
    }

    /** Fed by the planner with explicit unobstructed screen margins inside the active viewport. */
    boolean setTargets(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH,
                       float mLeft, float mRight, float mLow, float mHigh) {
        boolean geoRb = isRoundabout(pts, n);
        lastGeoRoundabout = geoRb;
        boolean rb = (active && roundaboutLatched) || geoRb;
        if (active) roundaboutLatched = rb;
        return setTargetsInternal(pts, n, turnDeg, tanHalfV, tanHalfH, mLeft, mRight, mLow, mHigh, rb);
    }

    /** Explicit roundabout variant of {@link #setTargets(float[], int, float, float, float, float, float, float, float)}. */
    boolean setTargets(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH,
                       float mLeft, float mRight, float mLow, float mHigh, boolean roundabout) {
        lastGeoRoundabout = roundabout;
        boolean rb = (active && roundaboutLatched) || roundabout;
        if (active) roundaboutLatched = rb;
        return setTargetsInternal(pts, n, turnDeg, tanHalfV, tanHalfH, mLeft, mRight, mLow, mHigh, rb);
    }

    private boolean setTargetsInternal(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH,
                                       float mLeft, float mRight, float mLow, float mHigh, boolean roundabout) {
        lastTurnDeg = turnDeg;
        if (Math.abs(turnDeg) >= 25f) hadSignificantTurn = true;
        int extraN = 0;
        boolean useFixedAz = active && ovAnchored && haveLastCar && haveOvYaw;
        float fixedAzDeg = 0f;
        if (useFixedAz) {
            fixedAzDeg = wrap180((float) Math.toDegrees(ovYawRad - lastCarHeading));
            if (haveOvWorldAnchors) {
                float cc = (float) Math.cos(lastCarHeading), sc = (float) Math.sin(lastCarHeading);
                float dxJ = ovJuncWx - lastCarX, dzJ = ovJuncWz - lastCarZ;
                float jx = dxJ * cc - dzJ * sc, jz = dxJ * sc + dzJ * cc;
                if (jz >= -14f) {
                    extraAnchorPts[0] = jx;
                    extraAnchorPts[1] = jz;
                    float dxE = ovExitWx - lastCarX, dzE = ovExitWz - lastCarZ;
                    extraAnchorPts[2] = dxE * cc - dzE * sc;
                    extraAnchorPts[3] = dxE * sc + dzE * cc;
                    extraN = 2;
                }
            }
        }

        boolean marginThreat = false;
        if (useFixedAz && haveGoal) {
            getAnchorStateInCarFrame(cur, carGoal);
            boolean fitsNow = projectBounds(pts, n, extraAnchorPts, extraN,
                    carGoal[0], carGoal[1], carGoal[2], carGoal[3], carGoal[4], tanHalfV, tanHalfH, boundsScratch);
            marginThreat = !fitsNow
                    || boundsScratch[0] < -(mLeft - MARGIN_REFRAME_PAD)
                    || boundsScratch[1] > (mRight - MARGIN_REFRAME_PAD)
                    || boundsScratch[2] < -(mLow - MARGIN_REFRAME_PAD)
                    || boundsScratch[3] > (mHigh - MARGIN_REFRAME_PAD);
        }
        ovMarginThreat = marginThreat;

        float marginPad = useFixedAz ? (marginThreat ? 0.10f : 0.06f) : 0.04f;
        if (!solveCore(pts, n, turnDeg, tanHalfV, tanHalfH, mLeft, mRight, mLow, mHigh,
                roundabout, useFixedAz, fixedAzDeg, marginPad, extraAnchorPts, extraN,
                solveOut, boundsScratch, anchorScratch, solScratch)) {
            return false;
        }
        System.arraycopy(solveOut, 0, lastSolved, 0, 6);
        haveSolved = true;

        if (!useFixedAz) {
            entryAzDeg = solveOut[7];
            entryTurnDeg = turnDeg;
            int pathEnd = findAnchors(pts, n, anchorScratch);
            if (pathEnd > 0) {
                int ji = anchorScratch[0], ei = anchorScratch[1];
                entryJuncX = pts[ji * 2];
                entryJuncZ = pts[ji * 2 + 1];
                entryExitX = pts[ei * 2];
                entryExitZ = pts[ei * 2 + 1];
                hasEntryAnchors = true;
            }
        }

        if (active && ovAnchored) {
            if (!haveGoal) {
                if (haveLastCar) setGoalFromCarFrame(solveOut);
                else System.arraycopy(solveOut, 0, goal, 0, 6);
                haveGoal = true;
            } else if (roundabout && !ovLatchedRb) {
                ovLatchedRb = true;
                if (haveLastCar) setGoalFromCarFrame(solveOut);
                else System.arraycopy(solveOut, 0, goal, 0, 6);
            } else if (haveLastCar) {
                getAnchorStateInCarFrame(goal, carGoal);
                if (marginThreat || !withinTargetDeadband(solveOut, carGoal)) {
                    setGoalFromCarFrame(solveOut);
                }
            }
            return true;
        }
        if (!haveGoal || !seeded) {
            System.arraycopy(solveOut, 0, goal, 0, 6);
            haveGoal = true;
            if (!seeded && !ovAnchored) {
                System.arraycopy(goal, 0, cur, 0, 6);
                for (int i = 0; i < 6; i++) vel[i] = 0f;
                seeded = true;
            }
            return true;
        }
        if (overview > 0.3f && !(roundabout && !ovLatchedRb) && !marginThreat && withinTargetDeadband(solveOut, goal)) {
            return true;
        }
        ovLatchedRb = roundabout;
        System.arraycopy(solveOut, 0, goal, 0, 6);
        return true;
    }

    private void getAnchorStateInCarFrame(float[] anchorState, float[] outCarFrame) {
        float ca = (float) Math.cos(ovAnchorHeading), sa = (float) Math.sin(ovAnchorHeading);
        float cc = (float) Math.cos(lastCarHeading), sc = (float) Math.sin(lastCarHeading);
        float wCx = ovAnchorX + anchorState[0] * ca + anchorState[1] * sa;
        float wCz = ovAnchorZ - anchorState[0] * sa + anchorState[1] * ca;
        float dCx = wCx - lastCarX, dCz = wCz - lastCarZ;
        outCarFrame[0] = dCx * cc - dCz * sc;
        outCarFrame[1] = dCx * sc + dCz * cc;
        outCarFrame[2] = anchorState[2];
        float wFx = ovAnchorX + anchorState[3] * ca + anchorState[4] * sa;
        float wFz = ovAnchorZ - anchorState[3] * sa + anchorState[4] * ca;
        float dFx = wFx - lastCarX, dFz = wFz - lastCarZ;
        outCarFrame[3] = dFx * cc - dFz * sc;
        outCarFrame[4] = dFx * sc + dFz * cc;
        outCarFrame[5] = anchorState[5];
    }

    private static boolean withinTargetDeadband(float[] a, float[] b) {
        float dCam = (float) Math.hypot(a[0] - b[0], a[1] - b[1]);
        float dFoc = (float) Math.hypot(a[3] - b[3], a[4] - b[4]);
        return dCam < TARGET_DEADBAND_M && dFoc < TARGET_DEADBAND_M
                && Math.abs(a[2] - b[2]) < 1.35f && Math.abs(a[5] - b[5]) < 1.0f;
    }

    private void setGoalFromCarFrame(float[] carFrame) {
        float cc = (float) Math.cos(lastCarHeading), sc = (float) Math.sin(lastCarHeading);
        float ca = (float) Math.cos(ovAnchorHeading), sa = (float) Math.sin(ovAnchorHeading);
        float wCx = lastCarX + carFrame[0] * cc + carFrame[1] * sc;
        float wCz = lastCarZ - carFrame[0] * sc + carFrame[1] * cc;
        float dCx = wCx - ovAnchorX, dCz = wCz - ovAnchorZ;
        goal[0] = dCx * ca - dCz * sa;
        goal[1] = dCx * sa + dCz * ca;
        goal[2] = carFrame[2];
        float wFx = lastCarX + carFrame[3] * cc + carFrame[4] * sc;
        float wFz = lastCarZ - carFrame[3] * sc + carFrame[4] * cc;
        float dFx = wFx - ovAnchorX, dFz = wFz - ovAnchorZ;
        goal[3] = dFx * ca - dFz * sa;
        goal[4] = dFx * sa + dFz * ca;
        goal[5] = carFrame[5];
    }

    private void springs(float dt) {
        if (!haveGoal) return;
        float w = ovMarginThreat ? MARGIN_SPRING_W : SPRING_W;
        for (int i = 0; i < 6; i++) {
            float acc = w * w * (goal[i] - cur[i]) - 2f * w * vel[i];
            vel[i] += acc * dt;
            cur[i] += vel[i] * dt;
        }
        camRight = cur[0];
        camFwd = cur[1];
        camH = cur[2];
        focusRight = cur[3];
        focusFwd = cur[4];
        fov = cur[5];
    }

    /**
     * Where to stand to see the car, the junction and the exit: behind and above the car's approach (so the turn reads
     * the way it is made), rotated a part of the way towards the exit, at the smallest distance at which every point fits
     * the screen with margins. {@code pts} are car-relative (x right, z forward) and must include the junction and the
     * exit; the car itself (the origin) is always framed too.
     *
     * @param tanHalfV,tanHalfH tangents of the half field of view of the area the camera shows (vertical, horizontal)
     * @param out [camRight, camFwd, camH, focusRight, focusFwd, fov, range, azimuthDeg]
     * @return false if there is nothing to frame
     */
    static boolean solve(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH, float[] out) {
        return solve(pts, n, turnDeg, tanHalfV, tanHalfH, 0.82f, 0.80f, 0.74f, 0.78f, out);
    }

    /**
     * Variant of {@link #solve(float[], int, float, float, float, float[])} with asymmetric screen margins
     * {@code [-mLeft, mRight] x [-mLow, mHigh]} so the framed scene stays clear of UI rails, cards, and top bars.
     */
    static boolean solve(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH,
                         float mLeft, float mRight, float mLow, float mHigh, float[] out) {
        return solve(pts, n, turnDeg, tanHalfV, tanHalfH, mLeft, mRight, mLow, mHigh, isRoundabout(pts, n), out);
    }

    /**
     * Roundabout-aware overview solver. Raises elevation up to 72 deg (74 deg roundabout) and trims only excess
     * post-exit tail points beyond the exit anchor before gently expanding range so {car, junction, exit} always stay
     * inside screen margins without pulling backwards behind chase cam.
     */
    static boolean solve(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH,
                         float mLeft, float mRight, float mLow, float mHigh, boolean roundabout, float[] out) {
        return solveCore(pts, n, turnDeg, tanHalfV, tanHalfH, mLeft, mRight, mLow, mHigh,
                roundabout, false, 0f, 0.015f, new float[2], 0, out, new float[4], new int[2], new float[4]);
    }

    private static boolean solveCore(float[] pts, int n, float turnDeg, float tanHalfV, float tanHalfH,
                                     float mLeft, float mRight, float mLow, float mHigh, boolean roundabout,
                                     boolean useFixedAz, float fixedAzDeg, float marginPad,
                                     float[] extraPts, int extraN, float[] out,
                                     float[] bounds, int[] anchorOut, float[] sol) {
        if (n < 1) return false;
        float az;
        if (useFixedAz) {
            az = fixedAzDeg;
        } else {
            float azDeg = roundabout ? roundaboutAzimuthDeg(pts, n, turnDeg) : turnDeg;
            az = roundabout
                    ? Math.max(-32f, Math.min(32f, 0.35f * azDeg))
                    : Math.max(-36f, Math.min(36f, 0.38f * azDeg));
        }
        float sa = (float) Math.sin(Math.toRadians(az)), ca = (float) Math.cos(Math.toRadians(az));
        float elev0 = roundabout ? ROUNDABOUT_ELEVATION_DEG : ELEVATION_DEG;
        float maxElev = roundabout ? ROUNDABOUT_MAX_ELEVATION_DEG : MAX_ELEVATION_DEG;
        float minR = roundabout ? ROUNDABOUT_MIN_RANGE_M : MIN_RANGE_M;
        float maxR = roundabout ? ROUNDABOUT_MAX_RANGE_M : MAX_RANGE_M;
        float inL = Math.max(0.25f, mLeft - marginPad), inR = Math.max(0.25f, mRight - marginPad);
        float inLow = Math.max(0.25f, mLow - marginPad), inHigh = Math.max(0.25f, mHigh - marginPad);
        float targetCx = 0.5f * (mRight - mLeft);

        int pathEnd = findAnchors(pts, n, anchorOut);
        if (!roundabout && extraPts != null && extraPts.length >= (extraN + 1) * 2) {
            extraN = appendChamferCornerApex(pts, pathEnd, anchorOut[0], extraPts, extraN);
        }
        int exitKeepEnd = Math.min(pathEnd, anchorOut[1] + 1);
        float ex = pts[(pathEnd - 1) * 2], ez = pts[(pathEnd - 1) * 2 + 1];
        if (pathEnd >= 2) {
            ex = 0.5f * (ex + pts[(pathEnd - 2) * 2]);
            ez = 0.5f * (ez + pts[(pathEnd - 2) * 2 + 1]);
        }
        float exitA = ex * sa + ez * ca, exitS = ex * ca - ez * sa;

        // Stage 1: fit all n points within [minR, maxR], stepping elevation up to maxElev (64 -> 68 -> 72 / 66 -> 70 -> 74 deg).
        boolean found = tryFitElevations(pts, pathEnd, pathEnd, n, extraPts, extraN,
                sa, ca, exitA, exitS, roundabout, useFixedAz,
                elev0, Math.min(maxElev, elev0 + 4f), maxElev, minR, maxR,
                tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, sol);

        // Stage 2: trim only excess post-exit tail beyond exitKeepEnd (preserving car, junction, and exit anchor).
        if (!found && pathEnd > exitKeepEnd) {
            for (int curEnd = pathEnd - 1; curEnd >= exitKeepEnd; curEnd--) {
                if (tryFitElevations(pts, curEnd, pathEnd, n, extraPts, extraN,
                        sa, ca, exitA, exitS, roundabout, useFixedAz,
                        elev0, Math.min(maxElev, elev0 + 4f), maxElev, minR, maxR,
                        tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, sol)) {
                    found = true;
                    break;
                }
            }
        }

        // Stage 3: never crop mandatory {car, junction, exit}; expand range gently above maxR if needed.
        if (!found) {
            found = tryFitElevations(pts, exitKeepEnd, n, n, extraPts, extraN,
                    sa, ca, exitA, exitS, roundabout, useFixedAz,
                    elev0, maxElev, maxElev, maxR, maxR * 1.25f,
                    tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, sol);
        }
        if (!found) {
            found = tryFitElevations(pts, exitKeepEnd, n, n, extraPts, extraN,
                    sa, ca, exitA, exitS, roundabout, useFixedAz,
                    elev0, maxElev, maxElev, maxR * 1.25f, maxR * 1.85f,
                    tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, sol);
        }
        if (!found) {
            float minA = -2.2f, maxA = 2.2f, minS = -2.2f, maxS = 2.2f;
            for (int i = 0; i < exitKeepEnd; i++) {
                float x = pts[i * 2], z = pts[i * 2 + 1];
                float along = x * sa + z * ca, side = x * ca - z * sa;
                minA = Math.min(minA, along); maxA = Math.max(maxA, along);
                minS = Math.min(minS, side); maxS = Math.max(maxS, side);
            }
            float fa0 = minA + 0.56f * (maxA - minA), fs0 = 0.5f * (minS + maxS);
            sol[0] = maxR * 1.85f;
            sol[1] = elev0;
            sol[2] = fa0 * sa + fs0 * ca;
            sol[3] = fa0 * ca - fs0 * sa;
        }

        float range = sol[0];
        float elevRad = (float) Math.toRadians(sol[1]);
        float ce = (float) Math.cos(elevRad), se = (float) Math.sin(elevRad);
        float fx = sol[2], fz = sol[3];
        out[0] = fx - sa * range * ce;
        out[1] = fz - ca * range * ce;
        out[2] = range * se;
        out[3] = fx;
        out[4] = fz;
        out[5] = OVERVIEW_FOV;
        if (out.length > 7) {
            out[6] = range;
            out[7] = az;
        }
        return true;
    }

    private static boolean tryFitElevations(float[] pts, int activePathEnd, int wallStart, int totalN,
                                            float[] extraPts, int extraN,
                                            float sa, float ca, float exitA, float exitS,
                                            boolean roundabout, boolean useFixedAz,
                                            float e0, float e1, float e2,
                                            float rMin, float rMax,
                                            float tanHalfV, float tanHalfH,
                                            float inL, float inR, float inLow, float inHigh, float targetCx,
                                            float[] bounds, float[] outSol) {
        boolean hasBest = false;
        float bestR = 0f, bestEl = 0f, bestFx = 0f, bestFz = 0f, bestCamFwd = -Float.MAX_VALUE;
        if (tryFitRange(pts, activePathEnd, wallStart, totalN, extraPts, extraN,
                sa, ca, exitA, exitS, roundabout, useFixedAz, e0, rMin, rMax,
                tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, outSol)) {
            float camFwd0 = outSol[3] - ca * outSol[0] * (float) Math.cos(Math.toRadians(outSol[1]));
            if (camFwd0 >= ANTI_PULLBACK_FWD_M) {
                return true;
            }
            hasBest = true;
            bestR = outSol[0];
            bestEl = outSol[1];
            bestFx = outSol[2];
            bestFz = outSol[3];
            bestCamFwd = camFwd0;
        }
        if (e1 > e0 + 0.5f && tryFitRange(pts, activePathEnd, wallStart, totalN, extraPts, extraN,
                sa, ca, exitA, exitS, roundabout, useFixedAz, e1, rMin, rMax,
                tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, outSol)) {
            float camFwd1 = outSol[3] - ca * outSol[0] * (float) Math.cos(Math.toRadians(outSol[1]));
            if (!hasBest || camFwd1 > bestCamFwd + 0.4f) {
                hasBest = true;
                bestR = outSol[0];
                bestEl = outSol[1];
                bestFx = outSol[2];
                bestFz = outSol[3];
                bestCamFwd = camFwd1;
                if (bestCamFwd >= ANTI_PULLBACK_FWD_M) {
                    return true;
                }
            }
        }
        if (e2 > e1 + 0.5f && tryFitRange(pts, activePathEnd, wallStart, totalN, extraPts, extraN,
                sa, ca, exitA, exitS, roundabout, useFixedAz, e2, rMin, rMax,
                tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, outSol)) {
            float camFwd2 = outSol[3] - ca * outSol[0] * (float) Math.cos(Math.toRadians(outSol[1]));
            if (!hasBest || camFwd2 > bestCamFwd + 0.4f) {
                hasBest = true;
                bestR = outSol[0];
                bestEl = outSol[1];
                bestFx = outSol[2];
                bestFz = outSol[3];
                bestCamFwd = camFwd2;
                if (bestCamFwd >= ANTI_PULLBACK_FWD_M) {
                    return true;
                }
            }
        }
        // If e0 pulled back past -8 m and e1/e2 could not fit within rMax, probe +2 deg and +1 deg above e0.
        if (hasBest && bestCamFwd < -8.0f) {
            for (int step = 2; step >= 1; step--) {
                float eMid = Math.min(e2, e0 + step);
                if (eMid > e0 + 0.5f && eMid < e1 - 0.5f && tryFitRange(pts, activePathEnd, wallStart, totalN,
                        extraPts, extraN, sa, ca, exitA, exitS, roundabout, useFixedAz, eMid, rMin, rMax,
                        tanHalfV, tanHalfH, inL, inR, inLow, inHigh, targetCx, bounds, outSol)) {
                    float camFwdMid = outSol[3] - ca * outSol[0] * (float) Math.cos(Math.toRadians(outSol[1]));
                    if (camFwdMid > bestCamFwd + 0.4f) {
                        bestR = outSol[0];
                        bestEl = outSol[1];
                        bestFx = outSol[2];
                        bestFz = outSol[3];
                        bestCamFwd = camFwdMid;
                        if (bestCamFwd >= ANTI_PULLBACK_FWD_M) {
                            return true;
                        }
                    }
                }
            }
        }
        if (hasBest) {
            outSol[0] = bestR;
            outSol[1] = bestEl;
            outSol[2] = bestFx;
            outSol[3] = bestFz;
            return true;
        }
        return false;
    }

    private static boolean tryFitRange(float[] pts, int activePathEnd, int wallStart, int totalN,
                                       float[] extraPts, int extraN,
                                       float sa, float ca, float exitA, float exitS,
                                       boolean roundabout, boolean useFixedAz, float elevDeg,
                                       float rMin, float rMax,
                                       float tanHalfV, float tanHalfH,
                                       float inL, float inR, float inLow, float inHigh, float targetCx,
                                       float[] bounds, float[] outSol) {
        float elev = (float) Math.toRadians(elevDeg), ce = (float) Math.cos(elev), se = (float) Math.sin(elev);
        float minA = -2.2f, maxA = 2.2f, minS = -2.2f, maxS = 2.2f;
        for (int i = 0; i < activePathEnd; i++) {
            float x = pts[i * 2], z = pts[i * 2 + 1];
            float along = x * sa + z * ca, side = x * ca - z * sa;
            minA = Math.min(minA, along); maxA = Math.max(maxA, along);
            minS = Math.min(minS, side); maxS = Math.max(maxS, side);
        }
        for (int i = wallStart; i < totalN; i++) {
            float x = pts[i * 2], z = pts[i * 2 + 1];
            float along = x * sa + z * ca, side = x * ca - z * sa;
            minA = Math.min(minA, along); maxA = Math.max(maxA, along);
            minS = Math.min(minS, side); maxS = Math.max(maxS, side);
        }
        if (extraPts != null) {
            for (int i = 0; i < extraN; i++) {
                float x = extraPts[i * 2], z = extraPts[i * 2 + 1];
                float along = x * sa + z * ca, side = x * ca - z * sa;
                minA = Math.min(minA, along); maxA = Math.max(maxA, along);
                minS = Math.min(minS, side); maxS = Math.max(maxS, side);
            }
        }
        float fa0, fs0;
        if (roundabout && !useFixedAz) {
            float midS = 0.5f * (minS + maxS);
            fs0 = midS + 0.35f * (exitS - midS);
            fa0 = minA + 0.54f * (maxA - minA);
        } else {
            fa0 = minA + (roundabout ? 0.54f : 0.58f) * (maxA - minA);
            fs0 = 0.5f * (minS + maxS);
        }

        for (float r = rMin; ; r += 1.5f) {
            float cr = Math.min(r, rMax);
            float fa = fa0, fs = fs0;
            boolean hasCandidate = false;
            float candFx = 0f, candFz = 0f;
            for (int it = 0; it < 6; it++) {
                float tx = fa * sa + fs * ca, tz = fa * ca - fs * sa;
                float cxr = tx - sa * cr * ce, czr = tz - ca * cr * ce, h = cr * se;
                if (!projectBoundsParts(pts, activePathEnd, wallStart, totalN, extraPts, extraN,
                        cxr, czr, h, tx, tz, tanHalfV, tanHalfH, bounds)) break;
                if (bounds[0] >= -inL && bounds[1] <= inR && bounds[2] >= -inLow && bounds[3] <= inHigh) {
                    hasCandidate = true;
                    candFx = tx;
                    candFz = tz;
                    // If car sits comfortably low or roundabout already fits, accept; otherwise try one step to pull focus forward.
                    if (roundabout || it > 1 || bounds[2] <= -inLow + 0.25f || bounds[3] >= inHigh - 0.15f) {
                        outSol[0] = cr; outSol[1] = elevDeg; outSol[2] = candFx; outSol[3] = candFz;
                        return true;
                    }
                } else if (hasCandidate) {
                    outSol[0] = cr; outSol[1] = elevDeg; outSol[2] = candFx; outSol[3] = candFz;
                    return true;
                }
                float spanY = Math.max(0.1f, bounds[3] - bounds[2]);
                float desiredCy = 0.5f * (inHigh - inLow) - (roundabout ? 0.04f : 0.16f);
                float targetCy = Math.max(-inLow + 0.5f * spanY, Math.min(inHigh - 0.5f * spanY, desiredCy));
                float errX;
                if (roundabout && !useFixedAz) {
                    // Preserve exit-biased horizontal framing when already inside horizontal margins.
                    if (bounds[0] < -inL && bounds[1] > inR) {
                        errX = 0.5f * (bounds[0] + bounds[1]) - targetCx;
                    } else if (bounds[0] < -inL) {
                        errX = bounds[0] + inL;
                    } else if (bounds[1] > inR) {
                        errX = bounds[1] - inR;
                    } else {
                        errX = 0f;
                    }
                } else {
                    errX = 0.5f * (bounds[0] + bounds[1]) - targetCx;
                }
                float errY = 0.5f * (bounds[2] + bounds[3]) - targetCy;
                fs += errX * cr * tanHalfH * 0.75f;
                fa += errY * cr * tanHalfV / se * 0.75f;
            }
            if (hasCandidate) {
                outSol[0] = cr; outSol[1] = elevDeg; outSol[2] = candFx; outSol[3] = candFz;
                return true;
            }
            if (cr >= rMax - 1e-3f) break;
        }
        return false;
    }

    /** Identifies primary path end and {@code [juncIdx, exitAnchorIdx]} (~12 m past junction). */
    private static int findAnchors(float[] pts, int n, int[] outIdx) {
        int pathEnd = n;
        for (int i = 1; i < n; i++) {
            if (Math.hypot(pts[i * 2] - pts[(i - 1) * 2], pts[i * 2 + 1] - pts[(i - 1) * 2 + 1]) > 10f) {
                pathEnd = i;
                break;
            }
        }
        if (pathEnd <= 2) {
            outIdx[0] = 0;
            outIdx[1] = Math.max(0, pathEnd - 1);
            return pathEnd;
        }
        int bestIdx = 0;
        double bestAng = 0.0;
        for (int i = 1; i < pathEnd - 1; i++) {
            double dx1 = pts[i * 2] - pts[(i - 1) * 2], dz1 = pts[i * 2 + 1] - pts[(i - 1) * 2 + 1];
            double dx2 = pts[(i + 1) * 2] - pts[i * 2], dz2 = pts[(i + 1) * 2 + 1] - pts[i * 2 + 1];
            if (Math.hypot(dx1, dz1) < 0.5 || Math.hypot(dx2, dz2) < 0.5) continue;
            double ang = Math.abs(Math.atan2(dx1 * dz2 - dz1 * dx2, dx1 * dx2 + dz1 * dz2));
            if (ang > bestAng) {
                bestAng = ang;
                bestIdx = i;
            }
        }
        if (bestAng < Math.toRadians(12.0)) {
            int junc = pathEnd / 2;
            outIdx[0] = junc;
            outIdx[1] = Math.max(junc, Math.min(pathEnd - 1, (pathEnd * 3) / 4));
            return pathEnd;
        }
        outIdx[0] = bestIdx;
        float distPast = 0f;
        int exitIdx = bestIdx;
        for (int i = bestIdx + 1; i < pathEnd; i++) {
            distPast += (float) Math.hypot(pts[i * 2] - pts[(i - 1) * 2], pts[i * 2 + 1] - pts[(i - 1) * 2 + 1]);
            exitIdx = i;
            if (distPast >= 12f) break;
        }
        outIdx[1] = exitIdx;
        return pathEnd;
    }

    /**
     * When a discretely sampled polyline cuts across a sharp corner (> 45 deg) between {@code k} and {@code k+1},
     * intersects the incoming and outgoing tangents to include the true corner apex in framing bounds.
     */
    private static int appendChamferCornerApex(float[] pts, int pathEnd, int juncIdx, float[] extraPts, int extraN) {
        for (int k = Math.max(1, juncIdx - 1); k <= juncIdx; k++) {
            if (k + 2 >= pathEnd) continue;
            float bx = pts[k * 2], bz = pts[k * 2 + 1];
            float ux = bx - pts[(k - 1) * 2], uz = bz - pts[(k - 1) * 2 + 1];
            float ul = (float) Math.hypot(ux, uz);
            float cx = pts[(k + 1) * 2], cz = pts[(k + 1) * 2 + 1];
            float vx = pts[(k + 2) * 2] - cx, vz = pts[(k + 2) * 2 + 1] - cz;
            float vl = (float) Math.hypot(vx, vz);
            if (ul < 0.5f || vl < 0.5f) continue;
            ux /= ul; uz /= ul;
            vx /= vl; vz /= vl;
            float cosAng = ux * vx + uz * vz;
            float det = ux * vz - uz * vx;
            if (cosAng < 0.707f && Math.abs(det) > 0.08f) {
                float dx = cx - bx, dz = cz - bz;
                float t1 = (dx * vz - dz * vx) / det;
                float t2 = (ux * dz - uz * dx) / det;
                if (t1 > 0.1f && t2 > 0.1f && t1 <= 4.5f && t2 <= 4.5f) {
                    extraPts[extraN * 2] = bx + t1 * ux;
                    extraPts[extraN * 2 + 1] = bz + t1 * uz;
                    return extraN + 1;
                }
            }
        }
        return extraN;
    }

    /**
     * Detects whether {@code pts} describes a roundabout (entry/exit curvature reversal or wide two-sided swing around
     * a central island). Splits at jumps &gt; 10 m so path and wall polylines are inspected independently.
     */
    static boolean isRoundabout(float[] pts, int n) {
        if (n < 4) return false;
        int start = 0;
        for (int i = 1; i <= n; i++) {
            boolean split = i == n || Math.hypot(pts[i * 2] - pts[(i - 1) * 2], pts[i * 2 + 1] - pts[(i - 1) * 2 + 1]) > 10f;
            if (split) {
                if (hasRoundaboutShape(pts, start, i)) return true;
                start = i;
            }
        }
        return false;
    }

    private static boolean hasRoundaboutShape(float[] pts, int start, int end) {
        if (end - start < 4) return false;
        float minX = pts[start * 2], maxX = minX, maxZ = pts[start * 2 + 1];
        float vx = minX, vz = maxZ;
        float prevBx = 0f, prevBz = 0f;
        boolean hasPrevSeg = false;
        float posTurn = 0f, negTurn = 0f;
        for (int i = start + 1; i < end; i++) {
            float x = pts[i * 2], z = pts[i * 2 + 1];
            if (x < minX) minX = x;
            if (x > maxX) maxX = x;
            if (z > maxZ) maxZ = z;
            float dx = x - vx, dz = z - vz;
            float dist = (float) Math.hypot(dx, dz);
            if (dist < 4.0f && i < end - 1) continue;
            if (dist < 1.5f) continue;
            if (hasPrevSeg) {
                float d = wrap180((float) Math.toDegrees(Math.atan2(dx, dz) - Math.atan2(prevBx, prevBz)));
                if (d > 0f) posTurn += d;
                else negTurn += -d;
            }
            prevBx = dx;
            prevBz = dz;
            hasPrevSeg = true;
            vx = x;
            vz = z;
        }
        return (Math.min(posTurn, negTurn) >= 18f && posTurn + negTurn >= 55f)
                || (minX < -6f && maxX > 6f && maxZ > 12f);
    }

    /** Aims azimuth toward the roundabout exit rather than the mid-ring turning tangent. */
    private static float roundaboutAzimuthDeg(float[] pts, int n, float fallbackTurnDeg) {
        int start = 0, end = n;
        for (int i = 1; i < n; i++) {
            if (Math.hypot(pts[i * 2] - pts[(i - 1) * 2], pts[i * 2 + 1] - pts[(i - 1) * 2 + 1]) > 10f) {
                if (n - i >= 2) start = i;
                else {
                    end = i;
                    break;
                }
            }
        }
        if (end - start < 2) return fallbackTurnDeg;
        float ex = pts[(end - 1) * 2], ez = pts[(end - 1) * 2 + 1];
        float px = pts[start * 2], pz = pts[start * 2 + 1];
        for (int i = end - 2; i >= start; i--) {
            float x = pts[i * 2], z = pts[i * 2 + 1];
            if (Math.hypot(ex - x, ez - z) >= 8f || i == start) {
                px = x;
                pz = z;
                break;
            }
        }
        float chordDeg = (float) Math.toDegrees(Math.atan2(ex, ez));
        if (Math.hypot(ex - px, ez - pz) < 2f) return chordDeg;
        float tangentDeg = (float) Math.toDegrees(Math.atan2(ex - px, ez - pz));
        float w = Math.max(0f, 1f - Math.max(0f, Math.abs(tangentDeg) - 95f) / 45f) * 0.5f;
        return chordDeg + w * wrap180(tangentDeg - chordDeg);
    }

    private static float wrap180(float deg) {
        return ((deg + 180f) % 360f + 360f) % 360f - 180f;
    }

    /** Whether every point (and the car) lies within the symmetric screen margins for this camera, looking at (fx, fz). */
    static boolean fits(float[] pts, int n, float cx, float cz, float h, float fx, float fz, float tanV, float tanH, float mX, float mYlow, float mYhigh) {
        return fits(pts, n, cx, cz, h, fx, fz, tanV, tanH, mX, mX, mYlow, mYhigh);
    }

    /** Whether every point (and the car) lies within {@code [-mLeft, mRight] x [-mLow, mHigh]}. */
    static boolean fits(float[] pts, int n, float cx, float cz, float h, float fx, float fz, float tanV, float tanH,
                        float mLeft, float mRight, float mLow, float mHigh) {
        float[] bounds = new float[4];
        return projectBounds(pts, n, null, 0, cx, cz, h, fx, fz, tanV, tanH, bounds)
                && bounds[0] >= -mLeft && bounds[1] <= mRight && bounds[2] >= -mLow && bounds[3] <= mHigh;
    }

    /** Projects the car box and {@code pts[0..n-1]} into normalized screen bounds {@code [minSx, maxSx, minSy, maxSy]}. */
    private static boolean projectBounds(float[] pts, int n, float[] extraPts, int extraN,
                                         float cx, float cz, float h, float fx, float fz,
                                         float tanV, float tanH, float[] bounds) {
        return projectBoundsParts(pts, n, n, n, extraPts, extraN, cx, cz, h, fx, fz, tanV, tanH, bounds);
    }

    private static boolean projectBoundsParts(float[] pts, int activePathEnd, int wallStart, int totalN,
                                              float[] extraPts, int extraN,
                                              float cx, float cz, float h, float fx, float fz,
                                              float tanV, float tanH, float[] bounds) {
        float lx = fx - cx, ly = -h, lz = fz - cz;
        float ll = (float) Math.sqrt(lx * lx + ly * ly + lz * lz);
        if (ll < 1e-4f) return false;
        float fxn = lx / ll, fyn = ly / ll, fzn = lz / ll;
        // In (x right, y up, z forward): right = normalize(up_world x forward) = normalize(fzn, 0, -fxn)
        float rx = fzn, rz = -fxn, rl = (float) Math.hypot(rx, rz);
        if (rl < 1e-4f) return false;
        rx /= rl;
        rz /= rl;
        // up = forward x right (positive y = screen top)
        float ux = rz * fyn, uy = rx * fzn - rz * fxn, uz = -rx * fyn;
        bounds[0] = Float.POSITIVE_INFINITY;
        bounds[1] = Float.NEGATIVE_INFINITY;
        bounds[2] = Float.POSITIVE_INFINITY;
        bounds[3] = Float.NEGATIVE_INFINITY;
        if (!expandScreen(0f, 0f, 0f, cx, h, cz, fxn, fyn, fzn, rx, rz, ux, uy, uz, tanV, tanH, bounds)) return false;
        for (int s = -1; s <= 1; s += 2) {
            float d = s * 1.8f;
            if (!expandScreen(d, 2.2f, 0.8f, cx, h, cz, fxn, fyn, fzn, rx, rz, ux, uy, uz, tanV, tanH, bounds)) return false;
            if (!expandScreen(d, -2.2f, 0.8f, cx, h, cz, fxn, fyn, fzn, rx, rz, ux, uy, uz, tanV, tanH, bounds)) return false;
        }
        for (int i = 0; i < activePathEnd; i++) {
            if (!expandScreen(pts[i * 2], pts[i * 2 + 1], 0f, cx, h, cz, fxn, fyn, fzn, rx, rz, ux, uy, uz, tanV, tanH, bounds)) return false;
        }
        for (int i = wallStart; i < totalN; i++) {
            if (!expandScreen(pts[i * 2], pts[i * 2 + 1], 0f, cx, h, cz, fxn, fyn, fzn, rx, rz, ux, uy, uz, tanV, tanH, bounds)) return false;
        }
        if (extraPts != null) {
            for (int i = 0; i < extraN; i++) {
                if (!expandScreen(extraPts[i * 2], extraPts[i * 2 + 1], 0f, cx, h, cz, fxn, fyn, fzn, rx, rz, ux, uy, uz, tanV, tanH, bounds)) return false;
            }
        }
        return true;
    }

    private static boolean expandScreen(float px, float pz, float py, float cx, float cy, float cz, float fxn, float fyn, float fzn,
                                        float rx, float rz, float ux, float uy, float uz, float tanV, float tanH, float[] bounds) {
        float vx = px - cx, vy = py - cy, vz = pz - cz;
        float depth = vx * fxn + vy * fyn + vz * fzn;
        if (depth < 1f) return false;
        float sx = (vx * rx + vz * rz) / depth / tanH;
        float sy = (vx * ux + vy * uy + vz * uz) / depth / tanV;
        if (sx < bounds[0]) bounds[0] = sx;
        if (sx > bounds[1]) bounds[1] = sx;
        if (sy < bounds[2]) bounds[2] = sy;
        if (sy > bounds[3]) bounds[3] = sy;
        return true;
    }

    static boolean isRoundaboutEvent(int turnEvent) {
        return turnEvent == NavFeed.TURN_ROUNDABOUT_ENTER
                || turnEvent == NavFeed.TURN_ROUNDABOUT_EXIT
                || turnEvent == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT;
    }

    /** Coarse event filter: only roundabouts, U-turns, sharp turns, and turns (subject to geometry/complexity) use overview. */
    static boolean overviewEventEligible(int turnEvent) {
        return isRoundaboutEvent(turnEvent)
                || turnEvent == NavFeed.TURN_U_TURN
                || turnEvent == NavFeed.TURN_SHARP_TURN
                || turnEvent == NavFeed.TURN_TURN;
    }

    /**
     * Full overview eligibility gate combining maneuver event, geometric turn angle, confirmed guidance wall, and
     * junction complexity. Routine non-complex 90 deg turns stay in chase cam; once overview is active it stays
     * eligible through the remainder of the maneuver.
     */
    static boolean overviewEligible(int turnEvent, float pathTurnDeg, boolean hasConfirmedWall,
                                    boolean complexJunction, float wallTurnAngleDeg,
                                    boolean isRoundaboutGeo, boolean alreadyActive) {
        if (!overviewEventEligible(turnEvent)) return false;
        if (alreadyActive) return true;
        if (isRoundaboutEvent(turnEvent)) return hasConfirmedWall || isRoundaboutGeo;
        if (turnEvent == NavFeed.TURN_U_TURN) {
            return Math.abs(pathTurnDeg) >= COMPLEX_TURN_MIN_DEG || hasConfirmedWall;
        }
        if (turnEvent == NavFeed.TURN_SHARP_TURN) {
            boolean sharpAngle = Math.abs(pathTurnDeg) >= SHARP_TURN_MIN_DEG
                    || (!Float.isNaN(wallTurnAngleDeg) && Math.abs(wallTurnAngleDeg) >= SHARP_TURN_MIN_DEG);
            return hasConfirmedWall && sharpAngle;
        }
        if (turnEvent == NavFeed.TURN_TURN) {
            boolean steepTurn = Math.abs(pathTurnDeg) >= COMPLEX_TURN_MIN_DEG
                    || (!Float.isNaN(wallTurnAngleDeg) && Math.abs(wallTurnAngleDeg) >= COMPLEX_TURN_MIN_DEG);
            return hasConfirmedWall && (complexJunction || steepTurn);
        }
        return false;
    }

    /** Clamped look-ahead reach (m) when gathering road/wall points for overview framing. */
    static float overviewTargetReachM(float junctionM, boolean roundabout) {
        float j = Math.max(0f, junctionM);
        return roundabout
                ? Math.max(24f, Math.min(j + 38f, 72f))
                : Math.max(16f, Math.min(j + 14f, 52f));
    }

    /**
     * Lift-first spherical blend from chase camera {@code (cx, cy, cz) -> (tx, ty, tz)} to overview camera
     * {@code (ox, oy, oz) -> (fx, fy, fz)} at blend {@code ov in [0, 1]}. Pitches the camera upward before
     * expanding range so the camera never dips backwards behind the chase position mid-transition.
     *
     * @param out6 {@code [outCx, outCy, outCz, outTx, outTy, outTz]}
     */
    static void blendCamera(double cx, double cy, double cz, double tx, double ty, double tz,
                            double ox, double oy, double oz, double fx, double fy, double fz,
                            double ov, double[] out6) {
        double t = Math.max(0.0, Math.min(1.0, ov));
        double ctx = tx + (fx - tx) * t;
        double cty = ty + (fy - ty) * t;
        double ctz = tz + (fz - tz) * t;
        double ax = cx - tx, ay = cy - ty, az = cz - tz;
        double bx = ox - fx, by = oy - fy, bz = oz - fz;
        double la = Math.sqrt(ax * ax + ay * ay + az * az);
        double lb = Math.sqrt(bx * bx + by * by + bz * bz);
        double outCx = cx, outCy = cy, outCz = cz;
        if (la > 1e-6 && lb > 1e-6) {
            double dirT = 1.0 - Math.pow(1.0 - t, 2.2);
            double lenT = Math.pow(t, 1.6);
            double dx = ax / la + (bx / lb - ax / la) * dirT;
            double dy = ay / la + (by / lb - ay / la) * dirT;
            double dz = az / la + (bz / lb - az / la) * dirT;
            double dl = Math.sqrt(dx * dx + dy * dy + dz * dz);
            double len = la + (lb - la) * lenT;
            if (dl > 1e-6) {
                outCx = ctx + dx / dl * len;
                outCy = cty + dy / dl * len;
                outCz = ctz + dz / dl * len;
            }
        }
        out6[0] = outCx;
        out6[1] = outCy;
        out6[2] = outCz;
        out6[3] = ctx;
        out6[4] = cty;
        out6[5] = ctz;
    }

    /**
     * Decides whether the overview is on, and eases towards it.
     *
     * @param canStart a manoeuvre is coming, the car is sure where it is, and the overview is switched on
     * @param distM metres to the manoeuvre
     * @param plan  called every frame while the overview is wanted: it must hand the points to frame to
     *              {@link #setTargets}; false when there is nothing sure to frame
     */
    static float dynamicStartM(float speedMps, int turnEvent) {
        float v = Math.max(0f, speedMps);
        if (isRoundaboutEvent(turnEvent) || turnEvent == NavFeed.TURN_U_TURN) {
            return Math.max(26f, Math.min(40f, v * 2.5f));
        }
        float base = Math.max(MIN_START_M, Math.min(MAX_START_M, v * 2.1f));
        if (turnEvent == NavFeed.TURN_SHARP_TURN) return Math.min(MAX_START_M + 2f, base + 2f);
        return base;
    }

    static float dynamicHoldM(float speedMps, int turnEvent) {
        float base = Math.max(3.0f, Math.min(6.5f, 2.5f + Math.max(0f, speedMps) * 0.22f));
        if (turnEvent == NavFeed.TURN_ROUNDABOUT_ENTER || turnEvent == NavFeed.TURN_ROUNDABOUT_EXIT
                || turnEvent == NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT || turnEvent == NavFeed.TURN_U_TURN) {
            return base + 2.0f;
        }
        if (turnEvent == NavFeed.TURN_SLIGHT_TURN || turnEvent == NavFeed.TURN_MERGE) {
            return Math.max(2.5f, base - 0.5f);
        }
        return base;
    }

    /** Optional live heading/exit-bearing feed (deg clockwise from North) for prompt turn-completion exit. */
    void noteTurnProgress(float headingDeg, float exitBearingDeg) {
        hasExplicitTurnProgress = true;
        curHeadingDeg = headingDeg;
        curExitBearingDeg = exitBearingDeg;
    }

    void stepOverview(float dt, float speedMps, boolean canStart, float distM, Planner plan) {
        stepOverview(dt, speedMps, canStart, distM, -1, plan);
    }

    void stepOverview(float dt, float speedMps, boolean canStart, float distM, int turnEvent, Planner plan) {
        dt = Math.max(0f, Math.min(dt, 0.1f));
        float prevDistM = lastDistM;
        if (distM > REARM_M || distM < 0f || distM > lastDistM + 8f) armed = true; // a new manoeuvre
        lastDistM = distM;
        float startThresholdM = dynamicStartM(speedMps, turnEvent);
        float holdAfterM = dynamicHoldM(speedMps, turnEvent);
        if (!active) {
            if (canStart && armed && distM <= startThresholdM && distM >= OVERVIEW_MIN_M && speedMps > 1f) {
                haveGoal = false;
                haveOvYaw = false;
                haveOvWorldAnchors = false;
                hasEntryAnchors = false;
                hadSignificantTurn = false;
                ovMarginThreat = false;
                if (!ovAnchored) seeded = false;
                roundaboutLatched = false;
                ovLatchedRb = false;
                if (plan.plan(this, distM) && haveGoal) {
                    active = true;
                    roundaboutLatched = lastGeoRoundabout;
                    ovLatchedRb = lastGeoRoundabout;
                    anchorEpoch++;
                    armed = false;
                    travelled = 0f;
                    ageS = 0f;
                    standS = 0f;
                    failS = 0f;
                    startDistM = distM;
                    holdUntilM = distM + holdAfterM;
                }
            }
        } else {
            travelled += speedMps * dt;
            ageS += dt;
            standS = speedMps < 1f ? standS + dt : 0f;
            // the junction's distance: the phone's while it still names this manoeuvre, else counted down from the start
            float junction = canStart ? distM : Math.max(0f, startDistM - travelled);
            boolean ok = plan.plan(this, junction);
            failS = ok ? 0f : failS + dt;

            // Next-maneuver jump early exit: when AA advances to a distant next turn right after clearing the corner,
            // shorten remaining post-turn hold so we return to chase cam promptly.
            if (canStart && distM > startThresholdM + 15f && prevDistM >= 0f && prevDistM <= 18f
                    && travelled >= startDistM * 0.72f) {
                holdUntilM = Math.min(holdUntilM, travelled + 2.5f);
            }

            // Already in overview: chain to a closely spaced Turn 2 immediately (down to CHAIN_MIN_M) so we never zoom back in before it.
            float chainThresholdM = Math.min(Math.max(MAX_START_M, startThresholdM), startThresholdM + 6f);
            if (canStart && armed && distM <= chainThresholdM && distM >= CHAIN_MIN_M && ok) {
                armed = false;
                roundaboutLatched = lastGeoRoundabout;
                ovLatchedRb = lastGeoRoundabout;
                haveOvYaw = false;
                haveOvWorldAnchors = false;
                hasEntryAnchors = false;
                hadSignificantTurn = false;
                ovMarginThreat = false;
                plan.plan(this, distM);
                anchorEpoch++;
                if (!ovAnchored && haveSolved) System.arraycopy(lastSolved, 0, goal, 0, 6);
                startDistM = distM;
                travelled = 0f;
                holdUntilM = distM + holdAfterM;
                ageS = Math.min(ageS, 15f);
                failS = 0f;
            } else {
                boolean headingAligned = false;
                if (travelled >= startDistM + 2.5f) {
                    if (hasExplicitTurnProgress) {
                        headingAligned = Math.abs(wrap180(curHeadingDeg - curExitBearingDeg)) < 16f;
                    } else if (hadSignificantTurn) {
                        if (haveOvWorldAnchors && haveLastCar) {
                            float diff = Math.abs(wrap180((float) Math.toDegrees(lastCarHeading) - entryWorldExitBearingDeg));
                            headingAligned = diff < 16f;
                        } else {
                            headingAligned = Math.abs(lastTurnDeg) < 16f;
                        }
                    }
                }
                if (travelled >= holdUntilM || headingAligned) {
                    active = false;
                    roundaboutLatched = false;
                }
            }
            // leave when the view cannot be trusted any more (nothing sure to frame for half a second), nothing moves, or it has gone on too long
            if (failS > 0.5f || ageS > 40f || standS > 4f) {
                active = false;
                roundaboutLatched = false;
            }
        }
        springs(dt);
        float target = active ? 1f : 0f;
        float rate = active ? 1f / ENTER_S : 1f / EXIT_S;
        progress += Math.signum(target - progress) * Math.min(Math.abs(target - progress), rate * dt);
        float p = progress;
        overview = p * p * p * (p * (p * 6f - 15f) + 10f);
        if (!active && progress <= 0.001f) {
            hasExplicitTurnProgress = false;
        }
    }

    /**
     * Stabilizes the overview camera in world space so turning and driving through a junction does not whip the
     * camera around with the car. Call right after {@link #stepOverview} with the car's local East/North position (m)
     * and heading (rad clockwise from North). Updates {@link #camRight}, {@link #camFwd}, {@link #focusRight}, and
     * {@link #focusFwd} in the car's current frame (zero-allocation).
     */
    void stabilizeOverview(float dt, float carX, float carZ, float carHeadingRad) {
        dt = Math.max(0f, Math.min(dt, 0.1f));
        if (!active && progress <= 0.001f) {
            ovAnchored = false;
            haveLastCar = false;
            haveOvYaw = false;
            haveOvWorldAnchors = false;
            ovMarginThreat = false;
            return;
        }
        if (!ovAnchored) {
            ovAnchorX = carX;
            ovAnchorZ = carZ;
            ovAnchorHeading = carHeadingRad;
            ovAnchored = true;
            appliedAnchorEpoch = anchorEpoch;
            latchWorldOverviewAnchors(carX, carZ, carHeadingRad);
        } else if (appliedAnchorEpoch != anchorEpoch) {
            // New manoeuvre activated mid-exit or Turn 2 chained: preserve world camera & focus without a jump.
            float caOld = (float) Math.cos(ovAnchorHeading), saOld = (float) Math.sin(ovAnchorHeading);
            float wCamX = ovAnchorX + cur[0] * caOld + cur[1] * saOld;
            float wCamZ = ovAnchorZ - cur[0] * saOld + cur[1] * caOld;
            float wFocX = ovAnchorX + cur[3] * caOld + cur[4] * saOld;
            float wFocZ = ovAnchorZ - cur[3] * saOld + cur[4] * caOld;
            float wVelCamX = vel[0] * caOld + vel[1] * saOld;
            float wVelCamZ = -vel[0] * saOld + vel[1] * caOld;
            float wVelFocX = vel[3] * caOld + vel[4] * saOld;
            float wVelFocZ = -vel[3] * saOld + vel[4] * caOld;

            ovAnchorX = carX;
            ovAnchorZ = carZ;
            ovAnchorHeading = carHeadingRad;
            appliedAnchorEpoch = anchorEpoch;
            latchWorldOverviewAnchors(carX, carZ, carHeadingRad);

            float caNew = (float) Math.cos(ovAnchorHeading), saNew = (float) Math.sin(ovAnchorHeading);
            float dCx = wCamX - ovAnchorX, dCz = wCamZ - ovAnchorZ;
            float dFx = wFocX - ovAnchorX, dFz = wFocZ - ovAnchorZ;
            cur[0] = dCx * caNew - dCz * saNew;
            cur[1] = dCx * saNew + dCz * caNew;
            cur[3] = dFx * caNew - dFz * saNew;
            cur[4] = dFx * saNew + dFz * caNew;
            vel[0] = wVelCamX * caNew - wVelCamZ * saNew;
            vel[1] = wVelCamX * saNew + wVelCamZ * caNew;
            vel[3] = wVelFocX * caNew - wVelFocZ * saNew;
            vel[4] = wVelFocX * saNew + wVelFocZ * caNew;
            if (haveSolved) {
                System.arraycopy(lastSolved, 0, goal, 0, 6);
                haveGoal = true;
            }
            seeded = true;
        } else if (haveLastCar) {
            float jumpX = carX - lastCarX, jumpZ = carZ - lastCarZ;
            if (Math.hypot(jumpX, jumpZ) > 50f) {
                ovAnchorX += jumpX;
                ovAnchorZ += jumpZ;
                if (haveOvWorldAnchors) {
                    ovJuncWx += jumpX;
                    ovJuncWz += jumpZ;
                    ovExitWx += jumpX;
                    ovExitWz += jumpZ;
                }
            }
        }
        lastCarX = carX;
        lastCarZ = carZ;
        lastCarHeading = carHeadingRad;
        haveLastCar = true;

        if (active && !ovMarginThreat) {
            float dx = carX - ovAnchorX, dz = carZ - ovAnchorZ;
            float dist = (float) Math.hypot(dx, dz);
            if (dist > OV_DEADBAND_M && dist > 1e-4f) {
                float step = (dist - OV_DEADBAND_M) * k(dt, OV_DRIFT_TAU_S);
                ovAnchorX += (dx / dist) * step;
                ovAnchorZ += (dz / dist) * step;
            }
        }

        float ca = (float) Math.cos(ovAnchorHeading), sa = (float) Math.sin(ovAnchorHeading);
        float wCamX = ovAnchorX + cur[0] * ca + cur[1] * sa;
        float wCamZ = ovAnchorZ - cur[0] * sa + cur[1] * ca;
        float wFocX = ovAnchorX + cur[3] * ca + cur[4] * sa;
        float wFocZ = ovAnchorZ - cur[3] * sa + cur[4] * ca;

        float cc = (float) Math.cos(carHeadingRad), sc = (float) Math.sin(carHeadingRad);
        float dCx = wCamX - carX, dCz = wCamZ - carZ;
        float dFx = wFocX - carX, dFz = wFocZ - carZ;
        camRight = dCx * cc - dCz * sc;
        camFwd = dCx * sc + dCz * cc;
        focusRight = dFx * cc - dFz * sc;
        focusFwd = dFx * sc + dFz * cc;
    }

    private void latchWorldOverviewAnchors(float carX, float carZ, float carHeadingRad) {
        ovYawRad = carHeadingRad + (float) Math.toRadians(entryAzDeg);
        haveOvYaw = true;
        entryWorldExitBearingDeg = (float) Math.toDegrees(carHeadingRad) + entryTurnDeg;
        if (hasEntryAnchors) {
            float ch = (float) Math.cos(carHeadingRad), sh = (float) Math.sin(carHeadingRad);
            ovJuncWx = carX + entryJuncX * ch + entryJuncZ * sh;
            ovJuncWz = carZ - entryJuncX * sh + entryJuncZ * ch;
            ovExitWx = carX + entryExitX * ch + entryExitZ * sh;
            ovExitWz = carZ - entryExitX * sh + entryExitZ * ch;
            haveOvWorldAnchors = true;
        }
    }

    float stableCamRight() { return camRight; }

    float stableCamFwd() { return camFwd; }

    float stableFocusRight() { return focusRight; }

    float stableFocusFwd() { return focusFwd; }

    private float lastDistM = -1f, startDistM;

    interface Planner { boolean plan(DriveCam cam, float distM); }

    /** How far to stand back (added to the usual distance), metres. */
    float extraDistance() {
        return 1.8f * speedFactor + 1.0f * bend;
    }

    /** How much higher the camera is (added to the usual height), metres. */
    float extraHeight() {
        return 1.3f * speedFactor + 0.8f * bend;
    }

    /** Extra field of view in degrees. */
    float extraFov() {
        return 2f * speedFactor;
    }

    private static float k(float dt, float tau) {
        return 1f - (float) Math.exp(-dt / tau);
    }
}
