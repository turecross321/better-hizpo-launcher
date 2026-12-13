package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class DriveCamTest {
    private static final float TAN_V = (float) Math.tan(Math.toRadians(DriveCam.OVERVIEW_FOV * 0.5f));
    private static final float TAN_H = TAN_V * (592f / 600f); // unobstructed stage between left rail and Bento cards

    /** A straight approach to a junction {@code d} m ahead, then an exit leaving at {@code turnDeg}. Car-relative (x right, z forward). */
    static float[] route(float d, float turnDeg, int[] n) {
        float[] p = new float[2 * 40];
        int k = 0;
        for (float s = 3f; s <= d; s += 3f) { p[k * 2] = 0f; p[k * 2 + 1] = s; k++; }
        float sx = (float) Math.sin(Math.toRadians(turnDeg)), cz = (float) Math.cos(Math.toRadians(turnDeg));
        for (float s = 3f; s <= 20f; s += 3f) { p[k * 2] = sx * s; p[k * 2 + 1] = d + cz * s; k++; }
        n[0] = k;
        return p;
    }

    private static final DriveCam.Planner OK = (c, d) -> {
        int[] n = new int[1];
        float[] p = route(Math.max(d, 9f), 90f, n);
        return c.setTargets(p, n[0], 90f, TAN_V, TAN_H);
    };

    @Test public void fasterMeansHigherAndFurtherBack() {
        DriveCam slow = new DriveCam(), fast = new DriveCam();
        for (int i = 0; i < 600; i++) {
            slow.step(1f / 60f, 3f, 0f);
            fast.step(1f / 60f, 25f, 0f);
        }
        assertTrue(fast.extraDistance() > slow.extraDistance() + 1f);
        assertTrue(fast.extraHeight() > slow.extraHeight() + 0.6f);
    }

    @Test public void overviewComesOutBeforeAManeuverHoldsAndReturnsWhenThroughOnlyOnce() {
        DriveCam c = new DriveCam();
        float dist = 120f, v = 10f, maxOv = 0f;
        boolean wasOut = false, cameBack = false;
        int starts = 0;
        boolean prev = false;
        for (int i = 0; i < 60 * 40; i++) {
            dist -= v / 60f;
            c.stepOverview(1f / 60f, v, true, Math.max(dist, 0f), OK);
            if (c.overviewActive() && !prev) starts++;
            prev = c.overviewActive();
            maxOv = Math.max(maxOv, c.overview);
            if (c.overview > 0.99f) wasOut = true;
            if (wasOut && c.overview < 0.01f) cameBack = true;
        }
        assertEquals("starts once", 1, starts);
        assertTrue(wasOut && cameBack);
        assertTrue(maxOv <= 1f);
    }

    @Test public void overviewMovesSmoothly() {
        DriveCam c = new DriveCam();
        float dist = 70f, prev = 0f, maxStep = 0f;
        for (int i = 0; i < 60 * 30; i++) {
            dist -= 10f / 60f;
            c.stepOverview(1f / 60f, 10f, true, Math.max(dist, 0f), OK);
            maxStep = Math.max(maxStep, Math.abs(c.overview - prev));
            prev = c.overview;
        }
        assertTrue("step " + maxStep, maxStep < 0.03f);
    }

    @Test public void noOverviewWhenNotSureTooFarOrStanding() {
        DriveCam a = new DriveCam(), b = new DriveCam(), s = new DriveCam();
        for (int i = 0; i < 300; i++) {
            a.stepOverview(1f / 60f, 10f, false, 40f, OK);   // track not certain / option off
            b.stepOverview(1f / 60f, 10f, true, 300f, OK);   // too far
            s.stepOverview(1f / 60f, 0f, true, 40f, OK);     // standing still
        }
        assertFalse(a.overviewActive() || b.overviewActive() || s.overviewActive());
        assertEquals(0f, a.overview + b.overview + s.overview, 1e-6f);
    }

    @Test public void framesCarJunctionAndExitForManyTurns() {
        float[] turns = {90f, 105f, 135f, 170f, -90f, -105f, -135f, -170f};
        float[] dists = {18f, 26f, 34f};
        float[] out = new float[8];
        for (float turn : turns) {
            for (float d : dists) {
                assertSolvedTurnFrame(turn, d, out);
                assertTrue("camFwd forward of chase cam for turn " + turn + " at " + d + " m: " + out[1],
                        out[1] >= -6.0f);
            }
        }
        for (float gentle : new float[]{20f, 45f, -20f, -45f}) {
            assertSolvedTurnFrame(gentle, 18f, out);
        }
    }

    private static void assertSolvedTurnFrame(float turn, float d, float[] out) {
        int[] n = new int[1];
        float[] p = route(d, turn, n);
        assertTrue(DriveCam.solve(p, n[0], turn, TAN_V, TAN_H, out));
        // the car, the junction and the exit are inside the screen rect (margins applied by the solver)
        float sx = (float) Math.sin(Math.toRadians(turn)), cz = (float) Math.cos(Math.toRadians(turn));
        float[][] must = d <= 28f
                ? new float[][]{{0f, 0f}, {0f, d}, {p[(n[0] - 1) * 2], p[(n[0] - 1) * 2 + 1]}}
                : new float[][]{{0f, 0f}, {0f, d}, {sx * 12f, d + cz * 12f}};
        for (float[] q : must) {
            float[] one = {q[0], q[1]};
            assertTrue("turn " + turn + " at " + d + " m: point " + q[0] + "," + q[1] + " off screen for camera " + out[0] + "," + out[1] + " h " + out[2],
                    DriveCam.fits(one, 1, out[0], out[1], out[2], out[3], out[4], TAN_V, TAN_H, 0.85f, 0.82f, 0.76f, 0.80f));
        }
        assertTrue("range tightly capped for car prominence: " + out[6],
                out[6] >= DriveCam.MIN_RANGE_M && out[6] <= DriveCam.MAX_RANGE_M);
        double elevDeg = Math.toDegrees(Math.atan2(out[2], Math.hypot(out[0] - out[3], out[1] - out[4])));
        assertTrue("readable crane elevation " + elevDeg, elevDeg >= 62.0 && elevDeg <= 74.0);
        assertTrue("high enough to see " + out[2], out[2] > 12f);
        // ahead of chase cam (-10.1 m) and behind/beside the car's approach (never in front of it)
        assertTrue("camera never pulls back behind chase cam: z " + out[1], out[1] >= -8.0f && out[1] < 4f);
        // the way it is turned: towards the exit
        if (turn > 30f) assertTrue(out[7] > 0f); else if (turn < -30f) assertTrue(out[7] < 0f);
    }

    @Test public void cameraGlidesAndDoesNotFlipWhenTheTurnChangesSide() {
        DriveCam c = new DriveCam();
        final float[] turn = {90f};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f), turn[0], n);
            return cam.setTargets(p, n[0], turn[0], TAN_V, TAN_H);
        };
        float dist = 36f, prevX = Float.NaN, prevH = Float.NaN, maxDx = 0, maxDh = 0;
        for (int i = 0; i < 60 * 10; i++) {
            dist -= 8f / 60f;
            if (i == 60 * 4) turn[0] = -90f;       // the exit swaps side mid-way while overview is fully out
            c.stepOverview(1f / 60f, 8f, true, Math.max(dist, 0f), planner);
            if (c.overview > 0.5f) {
                if (!Float.isNaN(prevX)) {
                    maxDx = Math.max(maxDx, Math.abs(c.camRight - prevX) * 60f);
                    maxDh = Math.max(maxDh, Math.abs(c.camH - prevH) * 60f);
                }
                prevX = c.camRight;
                prevH = c.camH;
            }
        }
        assertTrue("camera moved " + maxDx + " m/s sideways", maxDx < 36f);
        assertTrue("camera height changed " + maxDh + " m/s", maxDh < 15f);
    }

    @Test public void fallsBackToTheChaseViewWhenNothingCanBeFramed() {
        DriveCam c = new DriveCam();
        boolean[] ok = {true};
        DriveCam.Planner planner = (cam, d) -> ok[0] && OK.plan(cam, d);
        float dist = 26f;
        for (int i = 0; i < 60 * 3; i++) { dist -= 6f / 60f; c.stepOverview(1f / 60f, 6f, true, dist, planner); }
        assertTrue(c.overview > 0.5f);
        ok[0] = false;                                   // graph swap / uncertain track
        for (int i = 0; i < 60 * 3; i++) { dist -= 6f / 60f; c.stepOverview(1f / 60f, 6f, true, dist, planner); }
        assertEquals(0f, c.overview, 1e-3f);
    }

    @Test public void aSecondManeuverCloseBehindKeepsTheViewOutWithoutAFlash() {
        DriveCam c = new DriveCam();
        float dist = 42f, minOverview = 1f;
        boolean second = false;
        int dips = 0;
        float v = 8f;
        for (int i = 0; i < 60 * 15; i++) {
            dist -= v / 60f;
            if (dist < -1f && !second) { second = true; dist = 26f; } // the next one is 26 m after the first
            c.stepOverview(1f / 60f, v, true, Math.max(dist, 0f), OK);
            if (second && c.overview < 0.9f && i > 60 * 6) dips++;
            if (second && c.overviewActive()) minOverview = Math.min(minOverview, c.overview);
        }
        assertTrue("view stayed out across the second manoeuvre (min " + minOverview + ")", minOverview > 0.9f || !second);
    }

    @Test public void framesInsideAsymmetricUnobstructedMarginsAwayFromBentoCards() {
        float[] out = new float[8];
        float mLeft = 0.83f, mRight = 0.76f, mLow = 0.76f, mHigh = 0.75f;
        for (float turn : new float[]{-135f, -90f, 90f, 135f}) {
            for (float d : new float[]{24f, 34f}) {
                assertAsymmetricMargins(turn, d, mLeft, mRight, mLow, mHigh, out);
                assertTrue("camFwd >= -6 for turn " + turn + " d=" + d + ": " + out[1], out[1] >= -6.0f);
            }
        }
        for (float turn : new float[]{-45f, 45f}) {
            for (float d : new float[]{20f, 24f}) {
                assertAsymmetricMargins(turn, d, mLeft, mRight, mLow, mHigh, out);
            }
        }
    }

    private static void assertAsymmetricMargins(float turn, float d,
                                                float mLeft, float mRight, float mLow, float mHigh, float[] out) {
        int[] n = new int[1];
        float[] p = route(d, turn, n);
        assertTrue(DriveCam.solve(p, n[0], turn, TAN_V, TAN_H, mLeft, mRight, mLow, mHigh, out));
        assertTrue("range capped " + out[6], out[6] >= DriveCam.MIN_RANGE_M && out[6] <= DriveCam.MAX_RANGE_M);
        float[] car = {0f, 0f}, junc = {0f, d};
        assertTrue("car clear of Bento/rail for turn " + turn + " d=" + d,
                DriveCam.fits(car, 1, out[0], out[1], out[2], out[3], out[4], TAN_V, TAN_H, mLeft + 0.02f, mRight + 0.02f, mLow + 0.02f, mHigh + 0.02f));
        assertTrue("junction clear of Bento/rail/compass for turn " + turn + " d=" + d,
                DriveCam.fits(junc, 1, out[0], out[1], out[2], out[3], out[4], TAN_V, TAN_H, mLeft + 0.02f, mRight + 0.02f, mLow + 0.02f, mHigh + 0.02f));
    }

    @Test public void reenteringOverviewStartsCleanlyWithoutStaleSpringVelocity() {
        DriveCam c = new DriveCam();
        final float[] turn = {90f};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f), turn[0], n);
            return cam.setTargets(p, n[0], turn[0], TAN_V, TAN_H);
        };
        float dist = 50f;
        for (int i = 0; i < 60 * 10; i++) {
            dist -= 10f / 60f;
            c.stepOverview(1f / 60f, 10f, true, Math.max(dist, 0f), planner);
        }
        assertFalse(c.overviewActive());
        turn[0] = -90f;
        dist = 120f;
        float prevCamX = Float.NaN, maxJump = 0f;
        for (int i = 0; i < 60 * 10; i++) {
            dist -= 10f / 60f;
            boolean was = c.overviewActive();
            c.stepOverview(1f / 60f, 10f, true, Math.max(dist, 0f), planner);
            if (c.overviewActive() && was && !Float.isNaN(prevCamX)) {
                maxJump = Math.max(maxJump, Math.abs(c.camRight - prevCamX));
            }
            if (c.overviewActive()) prevCamX = c.camRight;
        }
        assertTrue("re-entry camera jump " + maxJump, maxJump < 0.5f);
    }

    @Test public void rapidBackToBackTurnsTwentyFiveMetersApartStayInOverview() {
        DriveCam c = new DriveCam();
        final float[] turn = {90f};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f), turn[0], n);
            return cam.setTargets(p, n[0], turn[0], TAN_V, TAN_H);
        };
        float v = 10f, dist = 60f, minOvBetween = 1f;
        boolean second = false, reachedEnd = false;
        int starts = 0;
        boolean prevActive = false;
        for (int i = 0; i < 60 * 20; i++) {
            dist -= v / 60f;
            if (!second && dist <= 0f) {
                second = true;
                dist = 25f;
                turn[0] = -90f;
            }
            c.stepOverview(1f / 60f, v, true, Math.max(dist, 0f), planner);
            if (c.overviewActive() && !prevActive) starts++;
            prevActive = c.overviewActive();
            if (second && dist > -DriveCam.HOLD_AFTER_M + 2f) {
                minOvBetween = Math.min(minOvBetween, c.overview);
                assertTrue("overview stayed active between 25 m turns at dist=" + dist, c.overviewActive());
            }
            if (second && dist < -DriveCam.HOLD_AFTER_M - 1f && !c.overviewActive()) reachedEnd = true;
        }
        assertEquals("overview started once across both turns", 1, starts);
        assertTrue("overview stayed full between turns (min " + minOvBetween + ")", minOvBetween > 0.99f);
        assertTrue("overview exited after Turn 2", reachedEnd);
    }

    @Test public void closelySpacedTurnRearmsOnSmallJumpEightToTwentyTwoMeters() {
        DriveCam c = new DriveCam();
        final float[] turn = {90f};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f), turn[0], n);
            return cam.setTargets(p, n[0], turn[0], TAN_V, TAN_H);
        };
        float v = 10f, dist = 50f;
        boolean second = false;
        int starts = 0;
        boolean prevActive = false;
        for (int i = 0; i < 60 * 15; i++) {
            dist -= v / 60f;
            if (!second && dist <= 8f) {
                second = true;
                dist = 22f; // +14 m jump (< old +15 m threshold, > new +8 m threshold)
                turn[0] = -90f;
            }
            c.stepOverview(1f / 60f, v, true, Math.max(dist, 0f), planner);
            if (c.overviewActive() && !prevActive) starts++;
            prevActive = c.overviewActive();
            if (second && dist > -DriveCam.HOLD_AFTER_M + 2f) {
                assertTrue("overview stayed active after 8->22 m jump at dist=" + dist, c.overviewActive());
            }
        }
        assertEquals("single continuous overview", 1, starts);
    }

    @Test public void coldEntryFromChaseViewStillRespectsOverviewMinDistance() {
        DriveCam tooClose = new DriveCam();
        float v = 10f, dist = 17.5f;
        for (int i = 0; i < 60 * 3; i++) {
            dist = Math.max(0f, dist - v / 60f);
            tooClose.stepOverview(1f / 60f, v, true, dist, OK);
            assertFalse("cold entry must stay in chase below OVERVIEW_MIN_M", tooClose.overviewActive());
            assertEquals(0f, tooClose.overview, 1e-6f);
        }

        DriveCam valid = new DriveCam();
        valid.stepOverview(1f / 60f, v, true, 18.5f, OK);
        assertTrue("cold entry allowed at >= OVERVIEW_MIN_M", valid.overviewActive());
    }

    /** Right-hand-traffic roundabout: straight approach {@code d} m, counter-clockwise ring, then exit arm. */
    static float[] roundaboutRoute(float d, float radius, int exitQuadrant, float exitLen, int[] n) {
        float[] p = new float[2 * 60];
        int k = 0;
        for (float s = 3f; s <= d; s += 3f) { p[k * 2] = 0f; p[k * 2 + 1] = s; k++; }
        float cz = d + radius;
        float endDeg = exitQuadrant == 1 ? 0f : exitQuadrant == 2 ? 90f : 180f;
        for (float deg = -67.5f; deg <= endDeg + 0.1f; deg += 22.5f) {
            double rad = Math.toRadians(deg);
            p[k * 2] = (float) (radius * Math.cos(rad));
            p[k * 2 + 1] = (float) (cz + radius * Math.sin(rad));
            k++;
        }
        float ex = p[(k - 1) * 2], ez = p[(k - 1) * 2 + 1];
        float dx = exitQuadrant == 1 ? 1f : exitQuadrant == 3 ? -1f : 0f;
        float dz = exitQuadrant == 2 ? 1f : 0f;
        for (float s = 4f; s <= exitLen + 0.1f; s += 4f) {
            p[k * 2] = ex + dx * s;
            p[k * 2 + 1] = ez + dz * s;
            k++;
        }
        n[0] = k;
        return p;
    }

    @Test public void roundaboutZoomsOutFartherAndHigherThanRegularTurn() {
        int[] tn = new int[1];
        float[] turnPts = route(18f, 90f, tn);
        float[] outTurn = new float[8];
        assertFalse(DriveCam.isRoundabout(turnPts, tn[0]));
        assertTrue(DriveCam.solve(turnPts, tn[0], 90f, TAN_V, TAN_H, outTurn));

        float[] outRb = new float[8];
        for (int exit = 1; exit <= 3; exit++) {
            int[] rn = new int[1];
            float[] rb = roundaboutRoute(18f, 12f, exit, 14f, rn);
            assertTrue("exit " + exit + " detected as roundabout", DriveCam.isRoundabout(rb, rn[0]));
            assertTrue("exit " + exit + " solved", DriveCam.solve(rb, rn[0], -75f, TAN_V, TAN_H, outRb));
            assertTrue("exit " + exit + " range " + outRb[6] + " in [ROUNDABOUT_MIN_RANGE_M, ROUNDABOUT_MAX_RANGE_M]",
                    outRb[6] >= DriveCam.ROUNDABOUT_MIN_RANGE_M && outRb[6] <= DriveCam.ROUNDABOUT_MAX_RANGE_M);
            double elevRb = Math.toDegrees(Math.atan2(outRb[2], Math.hypot(outRb[0] - outRb[3], outRb[1] - outRb[4])));
            assertTrue("exit " + exit + " crane elevation " + elevRb, elevRb >= 65.0 && elevRb <= 75.0);
            assertTrue("exit " + exit + " camFwd does not pull backwards: " + outRb[1],
                    outRb[1] >= -10.0f && outRb[1] < 4f);
            assertTrue("exit " + exit + " zooms out farther (" + outRb[6] + " vs " + outTurn[6] + ")",
                    outRb[6] > outTurn[6] + 10f);
            assertTrue("exit " + exit + " climbs higher (" + outRb[2] + " vs " + outTurn[2] + ")",
                    outRb[2] > outTurn[2] + 10f);
            assertTrue("exit " + exit + " frames car, entire ring, and exit",
                    DriveCam.fits(rb, rn[0], outRb[0], outRb[1], outRb[2], outRb[3], outRb[4], TAN_V, TAN_H, 0.85f, 0.82f, 0.76f, 0.80f));
        }
    }

    @Test public void roundaboutFocusesTowardExitRatherThanInnerCurve() {
        int[] tn = new int[1];
        float[] turnPts = route(18f, 90f, tn);
        float[] outTurn = new float[8];
        assertTrue(DriveCam.solve(turnPts, tn[0], 90f, TAN_V, TAN_H, outTurn));

        // 2nd exit (straight): mid-ring turnDeg=-75 would twist old camera sideways into the inner ring
        int[] sn = new int[1];
        float[] straightRb = roundaboutRoute(18f, 12f, 2, 10f, sn);
        float[] outStraight = new float[8];
        float[] outStraightNoRb = new float[8];
        assertTrue(DriveCam.solve(straightRb, sn[0], -75f, TAN_V, TAN_H, outStraight));
        assertTrue(DriveCam.solve(straightRb, sn[0], -75f, TAN_V, TAN_H, 0.82f, 0.80f, 0.74f, 0.78f, false, outStraightNoRb));
        assertTrue("straight exit azimuth stays aligned with exit: " + outStraight[7], Math.abs(outStraight[7]) < 12f);
        assertTrue("straight exit focus moves forward past entry (" + outStraight[4] + " vs turn " + outTurn[4] + ")",
                outStraight[4] > outTurn[4] + 5f && outStraight[4] > 18f);
        assertTrue("straight exit camFwd >= -10 m: " + outStraight[1], outStraight[1] >= -10.0f);
        assertTrue("roundabout mode zooms out wider than non-roundabout fallback",
                outStraight[6] > outStraightNoRb[6] && outStraight[2] > outStraightNoRb[2]);

        // 3rd exit (left): ring bulges +12 m right before exiting -26 m left; focus must shift toward left exit
        int[] ln = new int[1];
        float[] leftRb = roundaboutRoute(18f, 12f, 3, 14f, ln);
        float[] outLeft = new float[8];
        assertTrue(DriveCam.solve(leftRb, ln[0], -80f, TAN_V, TAN_H, outLeft));
        assertTrue("left exit azimuth aims left: " + outLeft[7], outLeft[7] < -10f);
        assertTrue("left exit focus shifts toward left exit (" + outLeft[3] + ")", outLeft[3] < 0f);
        assertTrue("left exit camFwd >= -10 m: " + outLeft[1], outLeft[1] >= -10.0f);

        // 1st exit (right): focus shifts toward right exit
        int[] rn = new int[1];
        float[] rightRb = roundaboutRoute(18f, 12f, 1, 14f, rn);
        float[] outRight = new float[8];
        assertTrue(DriveCam.solve(rightRb, rn[0], 85f, TAN_V, TAN_H, outRight));
        assertTrue("right exit azimuth aims right: " + outRight[7], outRight[7] > 10f);
        assertTrue("right exit focus shifts toward right exit (" + outRight[3] + ")", outRight[3] > 0f);
        assertTrue("right exit camFwd >= -10 m: " + outRight[1], outRight[1] >= -10.0f);

        // Combined path + jumped wall polyline: normal turn+wall stays non-roundabout; roundabout+wall detects & frames exit
        float[] turnPlusWall = new float[2 * 40];
        System.arraycopy(turnPts, 0, turnPlusWall, 0, tn[0] * 2);
        int tw = tn[0];
        for (int i = 1; i < tn[0]; i++) { // jump back to offset wall points
            turnPlusWall[tw * 2] = turnPts[i * 2] + 3.2f;
            turnPlusWall[tw * 2 + 1] = turnPts[i * 2 + 1];
            tw++;
        }
        assertFalse("normal 90 turn with offset wall is not a roundabout", DriveCam.isRoundabout(turnPlusWall, tw));

        float[] rbPlusWall = new float[2 * 80];
        int aheadN = 0;
        for (int i = 0; i < sn[0] && i < 10; i++) {
            rbPlusWall[aheadN * 2] = straightRb[i * 2];
            rbPlusWall[aheadN * 2 + 1] = straightRb[i * 2 + 1];
            aheadN++;
        }
        for (int i = 2; i < sn[0]; i++) { // jump back to wall points tracing ring + exit
            rbPlusWall[aheadN * 2] = straightRb[i * 2];
            rbPlusWall[aheadN * 2 + 1] = straightRb[i * 2 + 1];
            aheadN++;
        }
        assertTrue("combined path + roundabout wall detected", DriveCam.isRoundabout(rbPlusWall, aheadN));
        float[] outWall = new float[8];
        assertTrue(DriveCam.solve(rbPlusWall, aheadN, -50f, TAN_V, TAN_H, outWall));
        assertTrue(DriveCam.fits(rbPlusWall, aheadN, outWall[0], outWall[1], outWall[2], outWall[3], outWall[4], TAN_V, TAN_H, 0.85f, 0.82f, 0.76f, 0.80f));
    }

    @Test public void roundaboutLatchesSmoothlyThroughExitAndChainsToNextTurn() {
        DriveCam c = new DriveCam();
        final boolean[] inTurn2 = {false};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            if (!inTurn2[0]) {
                // While nearing/traversing the roundabout, full geometry may shorten to exit arm once inside
                float[] p = d >= 8f ? roundaboutRoute(Math.max(d, 10f), 11f, 2, 12f, n) : route(Math.max(d, 6f), 20f, n);
                return cam.setTargets(p, n[0], -55f, TAN_V, TAN_H);
            }
            float[] p = route(Math.max(d, 9f), 90f, n);
            return cam.setTargets(p, n[0], 90f, TAN_V, TAN_H);
        };
        float v = 10f, dist = 50f, prevOv = 0f, prevH = Float.NaN, maxOvStep = 0f, maxDh = 0f;
        float minRbH = Float.POSITIVE_INFINITY, endH = 0f;
        int starts = 0;
        boolean prevActive = false;
        for (int i = 0; i < 60 * 18; i++) {
            dist -= v / 60f;
            if (!inTurn2[0] && dist <= 4f) {
                inTurn2[0] = true;
                dist = 24f; // chain Turn 2 shortly after roundabout exit
            }
            c.stepOverview(1f / 60f, v, true, Math.max(dist, 0f), planner);
            if (c.overviewActive() && !prevActive) starts++;
            prevActive = c.overviewActive();
            maxOvStep = Math.max(maxOvStep, Math.abs(c.overview - prevOv));
            prevOv = c.overview;
            if (c.overview > 0.5f) {
                if (!Float.isNaN(prevH)) maxDh = Math.max(maxDh, Math.abs(c.camH - prevH) * 60f);
                prevH = c.camH;
                if (!inTurn2[0]) minRbH = Math.min(minRbH, c.camH);
                else endH = c.camH;
            }
        }
        assertEquals("continuous overview across roundabout and Turn 2", 1, starts);
        assertTrue("smooth overview curve " + maxOvStep, maxOvStep < 0.03f);
        assertTrue("smooth height glide " + maxDh + " m/s", maxDh < 26f);
        assertTrue("latched roundabout height stayed elevated: " + minRbH, minRbH > 40f);
        assertTrue("glided back down for Turn 2: " + endH + " vs rb " + minRbH, endH < 34f && endH < minRbH - 10f);
    }

    @Test public void overviewTransitionTakesLongerWithQuinticEasing() {
        DriveCam c = new DriveCam();
        float dt = 1f / 60f, v = 10f, dist = 30f;
        int enterFrames = 0, exitFrames = 0;
        boolean entered = false, exiting = false, exited = false;
        float ovAt02s = 0f, ovAt08s = 0f;
        for (int i = 0; i < 60 * 15; i++) {
            dist -= v * dt;
            boolean prevActive = c.overviewActive();
            c.stepOverview(dt, v, true, Math.max(dist, 0f), OK);
            if (c.overviewActive() && !entered) {
                enterFrames++;
                if (enterFrames == 12) ovAt02s = c.overview;
                if (enterFrames == 48) ovAt08s = c.overview;
                if (c.overview >= 0.999f) entered = true;
            }
            if (prevActive && !c.overviewActive()) exiting = true;
            if (exiting && !exited) {
                exitFrames++;
                if (c.overview <= 0.001f) exited = true;
            }
        }
        float enterS = enterFrames * dt, exitS = exitFrames * dt;
        assertTrue("entered overview smoothly", entered);
        assertTrue("exited overview smoothly", exited);
        assertTrue("quintic ease-in starts gently at 0.2s: " + ovAt02s, ovAt02s < 0.03f);
        assertTrue("still mid-transition at 0.8s: " + ovAt08s, ovAt08s > 0.35f && ovAt08s < 0.65f);
        assertTrue("enter duration ~1.65s: " + enterS, enterS >= 1.55f && enterS <= 1.75f);
        assertTrue("exit duration ~1.10s: " + exitS, exitS >= 1.02f && exitS <= 1.18f);
    }

    @Test public void stabilizeOverviewKeepsWorldCameraAndYawSteadyThroughNinetyDegreeTurn() {
        DriveCam c = new DriveCam();
        float dt = 1f / 60f, v = 10f;
        // Start at dist = 28 m (car at (0, 0), heading 0), drive 13 m straight to (0, 13),
        // then turn 90 degrees right while driving 15 m through the intersection (arc R = 15 / (pi/2) = 9.55 m).
        float carX = 0f, carZ = 0f, heading = 0f;
        float juncZ = 28f;
        final float[] turnParam = {90f};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f), turnParam[0], n);
            return cam.setTargets(p, n[0], turnParam[0], TAN_V, TAN_H);
        };

        float refYawDeg = Float.NaN;
        float prevCamX = Float.NaN, prevCamZ = Float.NaN, maxStepM = 0f, maxYawDriftDeg = 0f;
        boolean enteredTurn = false;

        // Phase 1: 1.0 s straight approach (overview ramps up and tracks forward)
        for (int i = 0; i < 60; i++) {
            carZ += v * dt;
            float dist = Math.max(0f, juncZ - carZ);
            c.stepOverview(dt, v, true, dist, planner);
            c.stabilizeOverview(dt, carX, carZ, heading);
        }
        // Phase 2: rotate 90 deg clockwise over 15 m of travel through the turn
        float turnArcM = 15f;
        int turnFrames = Math.round((turnArcM / v) / dt);
        float radius = turnArcM / (float) (Math.PI * 0.5);
        for (int i = 0; i < turnFrames; i++) {
            heading += (float) (Math.PI * 0.5) / turnFrames;
            carX += v * dt * (float) Math.sin(heading);
            carZ += v * dt * (float) Math.cos(heading);
            float dist = Math.max(0f, radius * (float) (Math.PI * 0.5 - heading));
            // Simulate road replanner shrinking/straightening as car turns into exit
            turnParam[0] = Math.max(0f, 90f * (1f - heading / (float) (Math.PI * 0.5)));
            c.stepOverview(dt, v, true, dist, planner);
            c.stabilizeOverview(dt, carX, carZ, heading);

            assertEquals(c.camRight, c.stableCamRight(), 1e-6f);
            assertEquals(c.camFwd, c.stableCamFwd(), 1e-6f);
            assertEquals(c.focusRight, c.stableFocusRight(), 1e-6f);
            assertEquals(c.focusFwd, c.stableFocusFwd(), 1e-6f);

            float ch = (float) Math.cos(heading), sh = (float) Math.sin(heading);
            float wCamX = carX + c.stableCamRight() * ch + c.stableCamFwd() * sh;
            float wCamZ = carZ - c.stableCamRight() * sh + c.stableCamFwd() * ch;
            float wFocX = carX + c.stableFocusRight() * ch + c.stableFocusFwd() * sh;
            float wFocZ = carZ - c.stableFocusRight() * sh + c.stableFocusFwd() * ch;
            float yawDeg = (float) Math.toDegrees(Math.atan2(wFocX - wCamX, wFocZ - wCamZ));
            if (!enteredTurn) {
                enteredTurn = true;
                refYawDeg = yawDeg;
            } else {
                maxStepM = Math.max(maxStepM, (float) Math.hypot(wCamX - prevCamX, wCamZ - prevCamZ));
                float dyaw = Math.abs(((yawDeg - refYawDeg + 180f) % 360f + 360f) % 360f - 180f);
                maxYawDriftDeg = Math.max(maxYawDriftDeg, dyaw);
            }
            prevCamX = wCamX;
            prevCamZ = wCamZ;
        }
        assertTrue("car rotated ~90 deg", Math.toDegrees(heading) > 88f);
        assertTrue("world camera moved smoothly without jumps during 90 deg turn: " + maxStepM + " m",
                maxStepM < 0.5f);
        assertTrue("world camera yaw stayed steady during 90 deg turn: " + maxYawDriftDeg + " deg",
                maxYawDriftDeg < 2.5f);
    }

    @Test public void stabilizeOverviewFollowsSlowlyPastDeadbandAndChainsSmoothly() {
        DriveCam c = new DriveCam();
        float dt = 1f / 60f, v = 10f;
        float carX = 0f, carZ = 0f, heading = 0f, dist = 29f;
        final float[] turn = {90f};
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f), turn[0], n);
            return cam.setTargets(p, n[0], turn[0], TAN_V, TAN_H);
        };

        float startCamZ = Float.NaN, prevCamX = Float.NaN, prevCamZ = Float.NaN;
        float maxStepM = 0f;
        boolean chained = false;
        for (int i = 0; i < 60 * 6; i++) {
            carZ += v * dt;
            dist -= v * dt;
            if (!chained && i == 60 * 3) {
                chained = true;
                dist = 24f;
                turn[0] = -90f;
            }
            c.stepOverview(dt, v, true, Math.max(dist, 0f), planner);
            c.stabilizeOverview(dt, carX, carZ, heading);
            if (c.overviewBusy()) {
                float wCamX = carX + c.stableCamRight();
                float wCamZ = carZ + c.stableCamFwd();
                if (Float.isNaN(startCamZ)) startCamZ = wCamZ;
                if (!Float.isNaN(prevCamX)) {
                    maxStepM = Math.max(maxStepM, (float) Math.hypot(wCamX - prevCamX, wCamZ - prevCamZ));
                }
                prevCamX = wCamX;
                prevCamZ = wCamZ;
            }
        }
        float endCamZ = carZ + c.stableCamFwd();
        assertTrue("camera gently followed past 12 m deadband (" + (endCamZ - startCamZ) + " m)", endCamZ - startCamZ > 8f);
        assertTrue("no jump on deadband follow or Turn-2 chain: max step " + maxStepM + " m", maxStepM < 0.5f);
    }

    @Test public void setTargetsDeadbandIgnoresSmallJitterWhenOverviewIsOut() {
        DriveCam c = new DriveCam();
        float dt = 1f / 60f;
        final float[] jitter = {0f};
        DriveCam.Planner jitterPlanner = (cam, d) -> {
            int[] n = new int[1];
            float[] p = route(Math.max(d, 9f) + jitter[0], 90f + jitter[0] * 1.5f, n);
            return cam.setTargets(p, n[0], 90f + jitter[0] * 1.5f, TAN_V, TAN_H);
        };
        for (int i = 0; i < 60 * 3; i++) {
            c.stepOverview(dt, 6f, true, 19.5f, jitterPlanner);
        }
        assertTrue(c.overview > 0.99f);
        float baseR = c.camRight, baseF = c.camFwd, baseH = c.camH;
        for (int i = 0; i < 60; i++) {
            jitter[0] = (i % 2 == 0) ? 0.6f : -0.6f;
            c.stepOverview(dt, 6f, true, 19.5f, jitterPlanner);
            assertEquals("camRight ignored small jitter", baseR, c.camRight, 0.02f);
            assertEquals("camFwd ignored small jitter", baseF, c.camFwd, 0.02f);
            assertEquals("camH ignored small jitter", baseH, c.camH, 0.02f);
        }
    }

    @Test public void carAndTurnExitStayOnScreenThroughEntireTurn() {
        verifyFullTurnFraming(90f, 60f, false);
        verifyFullTurnFraming(-90f, 60f, false);
        verifyFullTurnFraming(120f, 60f, false);
        verifyFullTurnFraming(0f, 45f, true);
    }

    private static void verifyFullTurnFraming(float turnDeg, float juncS, boolean roundabout) {
        final float mLeft = 0.82f, mRight = 0.80f, mLow = 0.74f, mHigh = 0.78f;
        float[] wx = new float[120], wz = new float[120], cum = new float[120];
        int wn = 0;
        for (float s = 0f; s <= juncS + 0.1f; s += 2f) {
            wx[wn] = 0f;
            wz[wn] = s;
            wn++;
        }
        float juncWx = 0f, juncWz = juncS;
        float exitWx, exitWz;
        if (roundabout) {
            float radius = 12f, cz = juncS + radius;
            for (float deg = -67.5f; deg <= 90.1f; deg += 15f) {
                double rad = Math.toRadians(deg);
                wx[wn] = (float) (radius * Math.cos(rad));
                wz[wn] = (float) (cz + radius * Math.sin(rad));
                wn++;
            }
            float ex = wx[wn - 1], ez = wz[wn - 1];
            exitWx = ex;
            exitWz = ez + 12f;
            for (float s = 2f; s <= 24f; s += 2f) {
                wx[wn] = ex;
                wz[wn] = ez + s;
                wn++;
            }
        } else {
            float r = 10f, sign = turnDeg >= 0f ? 1f : -1f;
            float totalRad = (float) Math.toRadians(Math.abs(turnDeg));
            int steps = 20;
            for (int i = 1; i <= steps; i++) {
                float ang = sign * totalRad * i / steps;
                wx[wn] = sign * r - sign * r * (float) Math.cos(ang);
                wz[wn] = juncS + r * (float) Math.sin(Math.abs(ang));
                wn++;
            }
            float ex = wx[wn - 1], ez = wz[wn - 1];
            float dx = (float) Math.sin(Math.toRadians(turnDeg)), dz = (float) Math.cos(Math.toRadians(turnDeg));
            float arcLen = totalRad * r;
            if (arcLen >= 12f) {
                int ei = Math.min(wn - 1, Math.round(juncS / 2f) + Math.round(12f / arcLen * steps));
                exitWx = wx[ei];
                exitWz = wz[ei];
            } else {
                exitWx = ex + dx * (12f - arcLen);
                exitWz = ez + dz * (12f - arcLen);
            }
            for (float s = 2f; s <= 28f; s += 2f) {
                wx[wn] = ex + dx * s;
                wz[wn] = ez + dz * s;
                wn++;
            }
        }
        cum[0] = 0f;
        for (int i = 1; i < wn; i++) {
            cum[i] = cum[i - 1] + (float) Math.hypot(wx[i] - wx[i - 1], wz[i] - wz[i - 1]);
        }

        DriveCam cam = new DriveCam();
        float dt = 1f / 60f, v = 13f; // dynamicStartM ~ 39 m (47 m roundabout)
        int turnEvent = roundabout ? NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT
                : (Math.abs(turnDeg) > 105f ? NavFeed.TURN_SHARP_TURN : NavFeed.TURN_TURN);
        float sTot = 0f;
        int activeFrames = 0;
        float[] cPts = new float[2 * 64];
        int[] cCount = new int[1];
        float[] frameTurn = new float[1];
        DriveCam.Planner planner = (c, d) ->
                c.setTargets(cPts, cCount[0], frameTurn[0], TAN_V, TAN_H, mLeft, mRight, mLow, mHigh, roundabout);

        for (int frame = 0; frame < 60 * 14; frame++) {
            sTot += v * dt;
            if (sTot > juncS + 10f && !cam.overviewActive()) break;
            int idx = 0;
            while (idx + 1 < wn && cum[idx + 1] < sTot) idx++;
            if (idx + 1 >= wn) break;
            float f = (sTot - cum[idx]) / Math.max(1e-5f, cum[idx + 1] - cum[idx]);
            float carX = wx[idx] + f * (wx[idx + 1] - wx[idx]);
            float carZ = wz[idx] + f * (wz[idx + 1] - wz[idx]);
            float headingRad = (float) Math.atan2(wx[idx + 1] - wx[idx], wz[idx + 1] - wz[idx]);
            float distM = Math.max(0f, juncS - sTot);

            float ch = (float) Math.cos(headingRad), sh = (float) Math.sin(headingRad);
            int k = 0;
            float lookReach = roundabout ? distM + 52f : distM + 16f;
            for (int j = idx + 1; j < wn && k < 58; j++) {
                if (cum[j] - sTot > lookReach) break;
                float dx = wx[j] - carX, dz = wz[j] - carZ;
                cPts[k * 2] = dx * ch - dz * sh;
                cPts[k * 2 + 1] = dx * sh + dz * ch;
                k++;
            }
            if (k < 2) break;
            cCount[0] = k;
            float tx = cPts[(k - 1) * 2] - cPts[Math.max(0, k - 4) * 2];
            float tz = cPts[(k - 1) * 2 + 1] - cPts[Math.max(0, k - 4) * 2 + 1];
            frameTurn[0] = (float) Math.toDegrees(Math.atan2(tx, tz));

            cam.stepOverview(dt, v, true, distM, turnEvent, planner);
            cam.stabilizeOverview(dt, carX, carZ, headingRad);

            if (cam.overviewActive()) {
                activeFrames++;
                float[] must = new float[4];
                float dxJ = juncWx - carX, dzJ = juncWz - carZ;
                must[0] = dxJ * ch - dzJ * sh;
                must[1] = dxJ * sh + dzJ * ch;
                float dxE = exitWx - carX, dzE = exitWz - carZ;
                must[2] = dxE * ch - dzE * sh;
                must[3] = dxE * sh + dzE * ch;
                assertTrue("turn=" + turnDeg + " rb=" + roundabout + " frame=" + frame
                                + " s=" + sTot + " cropped car/junction/exit",
                        DriveCam.fits(must, 2, cam.stableCamRight(), cam.stableCamFwd(), cam.camH,
                                cam.stableFocusRight(), cam.stableFocusFwd(), TAN_V, TAN_H,
                                mLeft, mRight, mLow, mHigh));
            }
        }
        assertTrue("overview activated for turn=" + turnDeg + " rb=" + roundabout, activeFrames > 30);
    }

    @Test public void exitsPromptlyAfterTurnAligned() {
        DriveCam c = new DriveCam();
        float dt = 1f / 60f, v = 10f, dist = 30f;
        float carX = 0f, carZ = 0f;
        final float[] headingDeg = {0f};
        final float exitBearingDeg = 90f;
        DriveCam.Planner planner = (cam, d) -> {
            int[] n = new int[1];
            float relTurn = Math.max(0f, exitBearingDeg - headingDeg[0]);
            float[] p = route(Math.max(d, 9f), relTurn, n);
            return cam.setTargets(p, n[0], relTurn, TAN_V, TAN_H);
        };

        float travelledPastJuncAtExit = -1f;
        float exitStartS = -1f, exitDoneS = -1f;
        boolean wasActive = false;
        for (int i = 0; i < 60 * 10; i++) {
            float t = i * dt;
            dist -= v * dt;
            carZ += v * dt;
            // Smoothly turn heading from 0 -> 90 deg around the junction (dist 8 m -> -2 m)
            if (dist <= 8f) {
                float frac = Math.min(1f, (8f - dist) / 10f);
                headingDeg[0] = exitBearingDeg * frac;
            }
            c.noteTurnProgress(headingDeg[0], exitBearingDeg);
            c.stepOverview(dt, v, true, Math.max(dist, 0f), NavFeed.TURN_TURN, planner);
            c.stabilizeOverview(dt, carX, carZ, (float) Math.toRadians(headingDeg[0]));
            if (wasActive && !c.overviewActive()) {
                travelledPastJuncAtExit = -dist;
                exitStartS = t;
            }
            if (exitStartS >= 0f && exitDoneS < 0f && c.overview <= 0.001f) {
                exitDoneS = t - exitStartS;
            }
            wasActive = c.overviewActive();
        }
        assertTrue("exited within <= 4 m past junction (was " + travelledPastJuncAtExit + " m)",
                travelledPastJuncAtExit >= 0f && travelledPastJuncAtExit <= 4.0f);
        assertTrue("completed chase-cam return within 1.2 s (was " + exitDoneS + " s)",
                exitDoneS >= 0f && exitDoneS <= 1.2f);

        // Next-maneuver jump early exit: dist jumps from 5 m to 85 m after clearing corner
        DriveCam c2 = new DriveCam();
        float dist2 = 30f;
        for (int i = 0; i < 60 * 3; i++) {
            dist2 -= v * dt;
            c2.stepOverview(dt, v, true, Math.max(dist2, 0f), NavFeed.TURN_TURN, OK);
        }
        assertTrue(c2.overviewActive());
        float jumpExitDist = 0f;
        for (int i = 0; i < 60 * 2; i++) {
            c2.stepOverview(dt, v, true, 85f, NavFeed.TURN_TURN, OK);
            jumpExitDist += v * dt;
            if (!c2.overviewActive()) break;
        }
        assertFalse("exited promptly after next-maneuver jump", c2.overviewActive());
        assertTrue("shortened remaining hold <= 3.2 m (was " + jumpExitDist + " m)", jumpExitDist <= 3.2f);
    }

    @Test public void overviewEligibilityRestrictsRoutineTurnsAndAllowsComplexSharpUturnRoundabout() {
        // Never activate for gentle/ramp/straight events
        for (int ev : new int[]{NavFeed.TURN_SLIGHT_TURN, NavFeed.TURN_FORK, NavFeed.TURN_OFF_RAMP,
                NavFeed.TURN_ON_RAMP, NavFeed.TURN_MERGE, NavFeed.TURN_STRAIGHT, NavFeed.TURN_NAME_CHANGE, NavFeed.TURN_DESTINATION}) {
            assertFalse("event " + ev + " never eligible", DriveCam.overviewEventEligible(ev));
            assertFalse("event " + ev + " rejected even with wall",
                    DriveCam.overviewEligible(ev, 110f, true, true, 110f, false, false));
        }

        // Routine 90-deg TURN_TURN without complexJunction stays in chase cam
        assertFalse("routine 90 turn stays in chase",
                DriveCam.overviewEligible(NavFeed.TURN_TURN, 90f, true, false, 90f, false, false));
        // Unconfirmed wall on TURN_TURN stays in chase even if steep
        assertFalse("unconfirmed wall stays in chase",
                DriveCam.overviewEligible(NavFeed.TURN_TURN, 110f, false, true, 110f, false, false));
        // Complex junction or >= 105 deg turn with wall activates overview
        assertTrue("complex junction activates overview",
                DriveCam.overviewEligible(NavFeed.TURN_TURN, 88f, true, true, 88f, false, false));
        assertTrue(">=105 deg wall turn activates overview",
                DriveCam.overviewEligible(NavFeed.TURN_TURN, 90f, true, false, 106f, false, false));

        // Sharp turns require confirmed wall AND >= 95 deg
        assertFalse("sharp turn <95 deg rejected",
                DriveCam.overviewEligible(NavFeed.TURN_SHARP_TURN, 85f, true, false, 88f, false, false));
        assertFalse("sharp turn without wall rejected",
                DriveCam.overviewEligible(NavFeed.TURN_SHARP_TURN, 115f, false, false, 115f, false, false));
        assertTrue("sharp turn >=95 deg with wall activates",
                DriveCam.overviewEligible(NavFeed.TURN_SHARP_TURN, 96f, true, false, 96f, false, false));

        // U-turn activates on >=105 deg or confirmed wall
        assertFalse("straight U-turn without wall rejected",
                DriveCam.overviewEligible(NavFeed.TURN_U_TURN, 10f, false, false, 0f, false, false));
        assertTrue("U-turn >=105 deg activates",
                DriveCam.overviewEligible(NavFeed.TURN_U_TURN, 165f, false, false, 0f, false, false));
        assertTrue("U-turn with wall activates",
                DriveCam.overviewEligible(NavFeed.TURN_U_TURN, 0f, true, false, 0f, false, false));

        // Roundabouts require confirmed wall or roundabout geometry
        assertFalse("roundabout on straight unmarked road rejected",
                DriveCam.overviewEligible(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, 0f, false, false, 0f, false, false));
        assertTrue("roundabout with geometry activates",
                DriveCam.overviewEligible(NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT, 0f, false, false, 0f, true, false));
        assertTrue("roundabout with wall activates",
                DriveCam.overviewEligible(NavFeed.TURN_ROUNDABOUT_EXIT, 0f, true, false, 0f, false, false));

        // Once already active, stay eligible even as car turns into exit and pathTurnDeg shrinks
        assertTrue("active overview stays eligible mid-turn",
                DriveCam.overviewEligible(NavFeed.TURN_TURN, 5f, false, false, 0f, false, true));
    }

    @Test public void dynamicStartDistancesAreTightenedForTurnsAndRoundabouts() {
        assertEquals(20f, DriveCam.dynamicStartM(5f, NavFeed.TURN_TURN), 1e-4f);
        assertEquals(34f, DriveCam.dynamicStartM(25f, NavFeed.TURN_TURN), 1e-4f);
        assertEquals(36f, DriveCam.dynamicStartM(25f, NavFeed.TURN_SHARP_TURN), 1e-4f);
        assertEquals(26f, DriveCam.dynamicStartM(5f, NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT), 1e-4f);
        assertEquals(40f, DriveCam.dynamicStartM(25f, NavFeed.TURN_ROUNDABOUT_ENTER_AND_EXIT), 1e-4f);
        assertEquals(40f, DriveCam.dynamicStartM(25f, NavFeed.TURN_U_TURN), 1e-4f);
    }

    @Test public void liftFirstBlendNeverPullsCameraBackwards() {
        double chaseCx = 0.0, chaseCy = 5.3, chaseCz = -10.10;
        double chaseTx = 0.0, chaseTy = 0.55, chaseTz = 8.0;
        double[][] targets = {
                {0.0, 27.4, -3.20, 0.0, 0.55, 11.0},    // hairpin
                {-2.5, 43.6, -5.22, -2.5, 0.55, 14.0},  // 90 deg turn
                {-7.7, 58.7, -6.05, -7.7, 0.55, 13.7},  // roundabout exit 1
                {-4.5, 73.6, -9.76, -4.5, 0.55, 21.5},  // roundabout exit 2 (tall 80 m range)
        };
        double[] out = new double[6];
        for (double[] tgt : targets) {
            double prevCy = chaseCy;
            for (int step = 0; step <= 40; step++) {
                double ov = step / 40.0;
                DriveCam.blendCamera(chaseCx, chaseCy, chaseCz, chaseTx, chaseTy, chaseTz,
                        tgt[0], tgt[1], tgt[2], tgt[3], tgt[4], tgt[5], ov, out);
                assertTrue("camera cz dipped behind chase cam at ov=" + ov + ": " + out[2] + " vs chase " + chaseCz,
                        out[2] >= chaseCz - 0.05);
                assertTrue("camera cy lifted monotonically at ov=" + ov + ": " + out[1] + " < " + prevCy,
                        out[1] >= prevCy - 0.05);
                prevCy = out[1];
            }
            assertEquals("end cx matches overview", tgt[0], out[0], 1e-4);
            assertEquals("end cy matches overview", tgt[1], out[1], 1e-4);
            assertEquals("end cz matches overview", tgt[2], out[2], 1e-4);
        }
    }
}
