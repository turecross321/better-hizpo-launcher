package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Verifies physics, continuity, floor-clearance, lamp, skid, and camera-framing invariants
 * for every stunt in {@link CarArrivals#STUNTS}.
 */
public class CarArrivalsTest {

    private static final float TWO_PI = (float) (2.0 * Math.PI);
    private static final Set<String> NEW_STUNTS = new HashSet<>(Arrays.asList(
            "figure8", "flick360", "donut", "stoppie", "flatspin", "slalom"
    ));

    @Test public void stuntsRosterIsUniqueAndComplete() {
        assertTrue("expected at least 10 stunts", CarArrivals.STUNTS.length >= 10);
        Set<String> seen = new HashSet<>();
        for (String name : CarArrivals.STUNTS) {
            assertTrue("duplicate stunt name: " + name, seen.add(name));
            CarArrivals.Move move = CarArrivals.build(name);
            assertNotNull(name, move);
            assertNotNull(name + " samples", move.samples);
            assertTrue(name + " duration too short", move.samples.size() > CarArrivals.RATE);
            assertTrue(name + " back invalid", !Float.isNaN(move.back) && move.back >= 1.0f);
        }
        for (String expected : NEW_STUNTS) {
            assertTrue("missing new stunt: " + expected, seen.contains(expected));
        }
    }

    @Test public void allStuntsStartAndSettleCleanlyWithNoFloorClipping() {
        float[] pan = new float[2];
        for (String name : CarArrivals.STUNTS) {
            boolean isNew = NEW_STUNTS.contains(name);
            float startTol = isNew ? 1e-4f : 2e-3f;
            for (int run = 0; run < 20; run++) {
                CarArrivals.Move move = run == 0 ? CarArrivals.build(name) : CarArrivals.stunt(name);
                List<CarArrivals.Sample> samples = move.samples;
                CarArrivals.Sample start = samples.get(0);
                CarArrivals.Sample end = samples.get(samples.size() - 1);

                // Starts parked at origin
                assertEquals(name + " start x", 0f, start.x, startTol);
                assertEquals(name + " start y", 0f, start.y, 1e-4f);
                assertEquals(name + " start z", 0f, start.z, startTol);
                assertEquals(name + " start h", 0f, start.h, startTol);
                assertEquals(name + " start tilt", 0f, start.tilt, 1e-4f);
                assertEquals(name + " start bank", 0f, start.bank, 1e-4f);
                assertEquals(name + " start pitch", 0f, start.pitch, startTol);
                assertEquals(name + " start roll", 0f, start.roll, startTol);
                assertEquals(name + " start heave", 0f, start.heave, 1e-4f);
                assertEquals(name + " start steer", 0f, start.steer, startTol);
                assertEquals(name + " start warp", 0f, start.warp, 1e-4f);
                assertFalse(name + " start brake", start.brake);
                assertFalse(name + " start reverse", start.reverse);
                if (isNew) {
                    assertFalse(name + " start slideFront", start.slideFront);
                    assertFalse(name + " start slideRear", start.slideRear);
                }

                // Settles back to origin at an exact multiple of 2*pi
                assertEquals(name + " end x", 0f, end.x, 1e-3f);
                assertEquals(name + " end y", 0f, end.y, 1e-4f);
                assertEquals(name + " end z", 0f, end.z, 1e-3f);
                float nearest2Pi = Math.round(end.h / TWO_PI) * TWO_PI;
                assertEquals(name + " end yaw mod 2pi", nearest2Pi, end.h, 1e-3f);
                assertEquals(name + " end tilt", 0f, end.tilt, 1e-4f);
                assertEquals(name + " end bank", 0f, end.bank, 1e-4f);
                assertEquals(name + " end pitch", 0f, end.pitch, 1e-4f);
                assertEquals(name + " end roll", 0f, end.roll, 1e-4f);
                assertEquals(name + " end heave", 0f, end.heave, 1e-4f);
                assertEquals(name + " end warp", 0f, end.warp, 1e-4f);
                assertEquals(name + " end steer", 0f, end.steer, 0.05f);
                assertFalse(name + " end brake", end.brake);
                assertFalse(name + " end reverse", end.reverse);
                assertFalse(name + " end slideFront", end.slideFront);
                assertFalse(name + " end slideRear", end.slideRear);

                // Every sample: finite, non-clipping, continuous pose, and valid camera framing
                for (int i = 0; i < samples.size(); i++) {
                    CarArrivals.Sample s = samples.get(i);
                    assertFinite(name, i, s);
                    assertTrue(name + " floor clip y=" + s.y + " at " + i, s.y >= (isNew ? 0f : -1e-4f));
                    if (NEW_STUNTS.contains(name)) {
                        double lowestWheel = s.y
                                - 0.719 * Math.abs(Math.sin(s.bank) * Math.cos(s.tilt))
                                - 1.221 * Math.abs(Math.sin(s.tilt));
                        assertTrue(name + " wheel below floor (" + lowestWheel + ") at " + i,
                                lowestWheel >= -1e-4);
                    }
                    if (i > 0) {
                        CarArrivals.Sample prev = samples.get(i - 1);
                        double stepPos = Math.hypot(s.x - prev.x, s.z - prev.z);
                        assertTrue(name + " position jump " + stepPos + " at " + i, stepPos < 0.25);
                        assertTrue(name + " vertical jump at " + i, Math.abs(s.y - prev.y) < 0.12f);
                        assertTrue(name + " yaw jump at " + i, Math.abs(s.h - prev.h) < 0.12f);
                        assertTrue(name + " tilt jump at " + i, Math.abs(s.tilt - prev.tilt) < 0.05f);
                        assertTrue(name + " bank jump at " + i, Math.abs(s.bank - prev.bank) < 0.05f);
                    }
                    CarArrivals.frame(samples, i, 0.8f, pan);
                    assertTrue(name + " pan finite", Float.isFinite(pan[0]) && Float.isFinite(pan[1]));
                }
            }
        }
    }

    @Test public void newStuntsMaintainC1VelocityContinuity() {
        float dt = 1f / CarArrivals.RATE;
        for (String name : NEW_STUNTS) {
            for (int run = 0; run < 10; run++) {
                CarArrivals.Move move = run == 0 ? CarArrivals.build(name) : CarArrivals.stunt(name);
                List<CarArrivals.Sample> samples = move.samples;
                assertEquals(name + " final steer must settle to zero", 0f, samples.get(samples.size() - 1).steer, 1e-4f);

                // Check velocity steps |dv| = |c - 2b + a| / dt stay bounded across all samples,
                // ensuring no velocity discontinuities at t=0, phase joins, or t=1.
                for (int i = 1; i < samples.size() - 1; i++) {
                    CarArrivals.Sample a = samples.get(i - 1);
                    CarArrivals.Sample b = samples.get(i);
                    CarArrivals.Sample c = samples.get(i + 1);
                    float d2x = Math.abs(c.x - 2f * b.x + a.x) / dt;
                    float d2y = Math.abs(c.y - 2f * b.y + a.y) / dt;
                    float d2z = Math.abs(c.z - 2f * b.z + a.z) / dt;
                    float d2h = Math.abs(c.h - 2f * b.h + a.h) / dt;
                    float d2Tilt = Math.abs(c.tilt - 2f * b.tilt + a.tilt) / dt;
                    float d2Bank = Math.abs(c.bank - 2f * b.bank + a.bank) / dt;
                    float d2Heave = Math.abs(c.heave - 2f * b.heave + a.heave) / dt;
                    assertTrue(name + " vx kink " + d2x + " at " + i, d2x < 0.45f);
                    assertTrue(name + " vy kink " + d2y + " at " + i, d2y < 0.35f);
                    assertTrue(name + " vz kink " + d2z + " at " + i, d2z < 0.45f);
                    assertTrue(name + " yaw-rate kink " + d2h + " at " + i, d2h < 0.35f);
                    assertTrue(name + " tilt-rate kink " + d2Tilt + " at " + i, d2Tilt < 0.25f);
                    assertTrue(name + " bank-rate kink " + d2Bank + " at " + i, d2Bank < 0.25f);
                    assertTrue(name + " heave-rate kink " + d2Heave + " at " + i, d2Heave < 0.35f);
                }
            }
        }
    }

    @Test public void newStuntSignaturesAndAuthenticity() {
        // figure8: swings wide on both +x and -x sides, skids, returns to yaw=0
        CarArrivals.Move fig8 = CarArrivals.build("figure8");
        float minX = 0f, maxX = 0f;
        boolean fig8Skid = false;
        for (CarArrivals.Sample s : fig8.samples) {
            minX = Math.min(minX, s.x);
            maxX = Math.max(maxX, s.x);
            fig8Skid |= s.slideFront || s.slideRear;
        }
        assertTrue("figure8 must drift left", maxX > 3.0f);
        assertTrue("figure8 must drift right", minX < -3.0f);
        assertTrue("figure8 must lay skid marks", fig8Skid);
        assertEquals(0f, fig8.samples.get(fig8.samples.size() - 1).h, 1e-3f);

        // flick360: full 360 rotation, skids, brake lamps, and reverse lamps on return
        CarArrivals.Move flick = CarArrivals.build("flick360");
        boolean flickSkid = false, flickBrake = false, flickRev = false;
        for (CarArrivals.Sample s : flick.samples) {
            flickSkid |= s.slideFront || s.slideRear;
            flickBrake |= s.brake;
            flickRev |= s.reverse;
        }
        assertTrue("flick360 skids", flickSkid);
        assertTrue("flick360 brake lamps", flickBrake);
        assertTrue("flick360 reverse lamps", flickRev);
        assertEquals(-TWO_PI, flick.samples.get(flick.samples.size() - 1).h, 1e-3f);

        // donut: full 720-degree (4*pi) pivot with locked rear wheels and spinning fronts
        CarArrivals.Move donut = CarArrivals.build("donut");
        boolean donutRearLock = false, donutFrontSpin = false;
        for (CarArrivals.Sample s : donut.samples) {
            if (s.slideFront && s.spinFront > 20f) donutFrontSpin = true;
            if (s.spinRear == 0f && s.slideFront) donutRearLock = true;
        }
        assertTrue("donut front wheelspin", donutFrontSpin);
        assertTrue("donut handbrake rear lock", donutRearLock);
        assertEquals(2f * TWO_PI, donut.samples.get(donut.samples.size() - 1).h, 1e-3f);

        // stoppie: lifts rear wheels (tilt > 0) with no rear skid while lifted, brake & reverse lamps
        CarArrivals.Move stoppie = CarArrivals.build("stoppie");
        float maxTilt = 0f;
        boolean stoppieBrake = false, stoppieRev = false;
        for (CarArrivals.Sample s : stoppie.samples) {
            maxTilt = Math.max(maxTilt, s.tilt);
            if (s.tilt > 0.05f) assertFalse("stoppie rear cannot skid in midair", s.slideRear);
            stoppieBrake |= s.brake;
            stoppieRev |= s.reverse;
        }
        assertTrue("stoppie must lift rear axle", maxTilt > 0.15f);
        assertTrue("stoppie brake lamps", stoppieBrake);
        assertTrue("stoppie reverse return", stoppieRev);

        // flatspin: launches airborne above 1.2 m, rotates 360 in midair, never skids in air, lands once
        CarArrivals.Move flatspin = CarArrivals.build("flatspin");
        float maxY = 0f;
        int landings = 0;
        for (CarArrivals.Sample s : flatspin.samples) {
            maxY = Math.max(maxY, s.y);
            if (s.y > 0.05f) {
                assertFalse("airborne car cannot skid front", s.slideFront);
                assertFalse("airborne car cannot skid rear", s.slideRear);
            }
            if (s.landed) landings++;
        }
        assertTrue("flatspin peak height", maxY > 1.2f);
        assertEquals("flatspin single touchdown", 1, landings);
        assertEquals(TWO_PI, flatspin.samples.get(flatspin.samples.size() - 1).h, 1e-3f);

        // slalom: weaves out and back with zero reverse gear and completes 2*pi double hairpin
        CarArrivals.Move slalom = CarArrivals.build("slalom");
        float maxZ = 0f;
        boolean slalomSkid = false;
        for (CarArrivals.Sample s : slalom.samples) {
            maxZ = Math.max(maxZ, s.z);
            slalomSkid |= s.slideFront || s.slideRear;
            assertFalse("slalom stays in forward gear", s.reverse);
        }
        assertTrue("slalom outbound reach", maxZ > 6.0f);
        assertTrue("slalom hairpin skids", slalomSkid);
        assertEquals(TWO_PI, slalom.samples.get(slalom.samples.size() - 1).h, 1e-3f);
    }

    private static void assertFinite(String name, int idx, CarArrivals.Sample s) {
        assertTrue(name + " non-finite at " + idx,
                Float.isFinite(s.x) && Float.isFinite(s.y) && Float.isFinite(s.z)
                        && Float.isFinite(s.h) && Float.isFinite(s.steer)
                        && Float.isFinite(s.heave) && Float.isFinite(s.pitch)
                        && Float.isFinite(s.roll) && Float.isFinite(s.tilt)
                        && Float.isFinite(s.bank) && Float.isFinite(s.spinFront)
                        && Float.isFinite(s.spinRear) && Float.isFinite(s.warp));
    }
}
