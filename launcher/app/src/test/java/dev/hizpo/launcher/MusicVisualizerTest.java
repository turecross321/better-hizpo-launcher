package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class MusicVisualizerTest {

    @Test
    public void processFftSilenceProducesZeros() {
        byte[] fft = new byte[1024];
        float[] bands = new float[MusicVisualizerAudio.BANDS];
        // Pre-fill with non-zero to verify complete overwrite.
        for (int i = 0; i < bands.length; i++) bands[i] = 0.75f;

        MusicVisualizerAudio.processFftBytes(fft, bands);
        for (float v : bands) {
            assertEquals(0f, v, 1e-6f);
        }

        // DC byte alone should not trigger bass bands.
        fft[0] = 127;
        MusicVisualizerAudio.processFftBytes(fft, bands);
        for (float v : bands) {
            assertEquals(0f, v, 1e-6f);
        }

        // Null/short arrays degrade safely to 0.
        MusicVisualizerAudio.processFftBytes(null, bands);
        for (float v : bands) {
            assertEquals(0f, v, 1e-6f);
        }
    }

    @Test
    public void processFftLowBinDrivesBassHigherThanTreble() {
        byte[] fft = new byte[1024];
        // Bin k = 2 (~94 Hz at 48 kHz)
        fft[2 * 2] = 100;
        fft[2 * 2 + 1] = 40;

        float[] bands = new float[MusicVisualizerAudio.BANDS];
        MusicVisualizerAudio.processFftBytes(fft, 48_000, bands);

        float bass = (bands[0] + bands[1] + bands[2] + bands[3]) / 4f;
        float treble = (bands[12] + bands[13] + bands[14] + bands[15]) / 4f;
        assertTrue("Expected bass > 0.3, got " + bass, bass > 0.3f);
        assertTrue("Expected bass > treble (" + bass + " vs " + treble + ")", bass > treble);
        assertEquals(0f, treble, 1e-6f);
        assertAllBounded01(bands);
    }

    @Test
    public void processFftHighBinDrivesTrebleHigherThanBass() {
        byte[] fft = new byte[1024];
        // Bin k = 320 (~15 kHz at 48 kHz)
        fft[2 * 320] = 105;
        fft[2 * 320 + 1] = -30;

        float[] bands = new float[MusicVisualizerAudio.BANDS];
        MusicVisualizerAudio.processFftBytes(fft, 48_000, bands);

        float bass = (bands[0] + bands[1] + bands[2] + bands[3]) / 4f;
        float treble = (bands[12] + bands[13] + bands[14] + bands[15]) / 4f;
        float treblePeak = Math.max(Math.max(bands[12], bands[13]), Math.max(bands[14], bands[15]));
        assertTrue("Expected peak treble band > 0.8, got " + treblePeak, treblePeak > 0.8f);
        assertTrue("Expected treble > 0.2, got " + treble, treble > 0.2f);
        assertTrue("Expected treble > bass (" + treble + " vs " + bass + ")", treble > bass);
        assertEquals(0f, bass, 1e-6f);
        assertAllBounded01(bands);
    }

    @Test
    public void processFftExtremeBytesRemainBounded01() {
        byte[] fft = new byte[1024];
        for (int i = 0; i < fft.length; i++) {
            fft[i] = (byte) ((i % 2 == 0) ? -128 : 127);
        }
        float[] bands = new float[MusicVisualizerAudio.BANDS];
        MusicVisualizerAudio.processFftBytes(fft, 48_000, bands);
        assertAllBounded01(bands);
    }

    @Test
    public void beatDetectorOnsetSpikesAndDecaysSmoothly() {
        MusicVisualizerAudio audio = new MusicVisualizerAudio();
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        byte[] silence = new byte[1024];
        byte[] kick = new byte[1024];
        // Strong sub-bass + bass bins (bins 1..4)
        for (int k = 1; k <= 4; k++) {
            kick[2 * k] = 115;
            kick[2 * k + 1] = 50;
        }

        // Prime baseline with silence while playing (short enough not to enter synthetic fallback).
        for (int i = 0; i < 6; i++) {
            audio.feedFftForTest(silence, 48_000);
            audio.step(1f / 60f, true, 42, snap);
        }
        assertEquals(0f, snap.beat, 1e-4f);

        // Inject bass kick across a few frames (rapid attack).
        float peakBeat = 0f;
        for (int i = 0; i < 4; i++) {
            audio.feedFftForTest(kick, 48_000);
            audio.step(1f / 60f, true, 42, snap);
            if (snap.beat > peakBeat) peakBeat = snap.beat;
        }
        assertTrue("Expected beat spike > 0.5, got " + peakBeat, peakBeat > 0.5f);
        assertTrue("Expected beat <= 1.0, got " + peakBeat, peakBeat <= 1.0f);

        // Return to silence and verify monotonic decay (stop playing after kick so synthetic fallback does not trigger).
        float prev = snap.beat;
        for (int i = 0; i < 90; i++) {
            audio.feedFftForTest(silence, 48_000);
            audio.step(1f / 60f, false, 42, snap);
            assertTrue("Beat should decay monotonically", snap.beat <= prev + 1e-6f);
            prev = snap.beat;
        }
        assertTrue("Beat should decay near 0 after 1.5s, got " + snap.beat, snap.beat < 0.02f);
    }

    @Test
    public void pauseDecaysAllBandsAndEnergyToZero() {
        MusicVisualizerAudio audio = new MusicVisualizerAudio();
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();

        // Run synthetic playback for 1.5 s so bands and energy are clearly active.
        for (int i = 0; i < 90; i++) {
            audio.step(1f / 60f, true, 1337, snap);
        }
        assertTrue(snap.active);
        assertTrue(snap.energy > 0.05f);

        // Pause and step for 2.5 s; everything must decay cleanly to zero.
        for (int i = 0; i < 150; i++) {
            audio.step(1f / 60f, false, 1337, snap);
        }
        assertFalse(snap.active);
        assertEquals(0f, snap.energy, 1e-5f);
        assertEquals(0f, snap.bass, 1e-5f);
        assertEquals(0f, snap.mid, 1e-5f);
        assertEquals(0f, snap.treble, 1e-5f);
        assertEquals(0f, snap.beat, 1e-5f);
        for (float v : snap.bands) {
            assertEquals(0f, v, 1e-5f);
        }
    }

    @Test
    public void silentFftActivatesSyntheticFallbackAndYieldsToLiveFft() {
        MusicVisualizerAudio audio = new MusicVisualizerAudio();
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        byte[] silence = new byte[1024];

        // First 0.4 s of silence while playing should not yet be in synthetic mode.
        for (int i = 0; i < 24; i++) {
            audio.feedFftForTest(silence, 48_000);
            audio.step(1f / 60f, true, 77, snap);
        }
        assertFalse(snap.usingSynthetic);

        // Past 0.6 s delay + blend time (~1.2 s total), synthetic fallback must activate.
        for (int i = 0; i < 72; i++) {
            audio.feedFftForTest(silence, 48_000);
            audio.step(1f / 60f, true, 77, snap);
        }
        assertTrue("Expected synthetic fallback to activate", snap.usingSynthetic);
        assertTrue("Expected synthetic energy > 0.05", snap.energy > 0.05f);
        assertEquals("Synthetic fallback must stay beat-free", 0f, snap.beat, 1e-5f);
        assertAllBounded01(snap.bands);

        // Returning live FFT energy should smoothly turn off synthetic mode.
        byte[] live = new byte[1024];
        live[2 * 4] = 90;
        live[2 * 50] = 70;
        for (int i = 0; i < 45; i++) {
            audio.feedFftForTest(live, 48_000);
            audio.step(1f / 60f, true, 77, snap);
        }
        assertFalse("Expected live FFT to override synthetic fallback", snap.usingSynthetic);
    }

    @Test
    public void liveAttachedQuietAudioStaysCalmWithoutSyntheticOrBounce() {
        MusicVisualizerAudio audio = new MusicVisualizerAudio();
        audio.setLiveAttachedForTest(true);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);

        byte[] silence = new byte[1024];
        byte[] quietSubThreshold = new byte[1024];
        quietSubThreshold[2 * 2] = 1;
        quietSubThreshold[2 * 20] = 1;
        float[] rawBands = new float[MusicVisualizerAudio.BANDS];
        MusicVisualizerAudio.processFftBytes(quietSubThreshold, 48_000, rawBands);
        float rawPeak = 0f;
        for (float v : rawBands) {
            if (v > rawPeak) rawPeak = v;
        }
        assertTrue("Expected quiet test FFT rawPeak <= 0.07, got " + rawPeak, rawPeak > 0f && rawPeak <= 0.07f);

        // 1. All-zero live callbacks while playing must never blend into synthetic fallback.
        for (int i = 0; i < 120; i++) {
            audio.feedFftForTest(silence, 48_000);
            audio.step(1f / 60f, true, 77, snap);
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertFalse(snap.usingSynthetic);
        assertEquals(0f, snap.energy, 1e-5f);
        assertEquals(0f, snap.bass, 1e-5f);
        assertEquals(0f, snap.beat, 1e-5f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);

        // 2. Quiet live FFT (rawPeak <= 0.07) stays near 0 with zero fake beats or bounce.
        for (int i = 0; i < 120; i++) {
            audio.feedFftForTest(quietSubThreshold, 48_000);
            audio.step(1f / 60f, true, 77, snap);
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertFalse(snap.usingSynthetic);
        assertTrue("Expected quiet energy near 0, got " + snap.energy, snap.energy < 0.01f);
        assertTrue("Expected quiet bass near 0, got " + snap.bass, snap.bass < 0.01f);
        assertEquals(0f, snap.beat, 1e-5f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);

        // 3. Soft whisper just above LIVE_SIGNAL_MIN (~0.11) is not blown up by AGC and causes no bounce.
        byte[] whisper = new byte[1024];
        whisper[2 * 2] = 2;
        whisper[2 * 3] = 2;
        for (int i = 0; i < 120; i++) {
            audio.feedFftForTest(whisper, 48_000);
            audio.step(1f / 60f, true, 77, snap);
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertFalse(snap.usingSynthetic);
        assertTrue("Expected whisper energy < 0.05, got " + snap.energy, snap.energy < 0.05f);
        assertTrue("Expected whisper bass < 0.08, got " + snap.bass, snap.bass < 0.08f);
        assertEquals(0f, snap.beat, 1e-5f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);

        // 4. Loud kick followed by a quiet passage keeps live mode (never synthetic) and settles back to 0.
        byte[] kick = new byte[1024];
        for (int k = 1; k <= 4; k++) {
            kick[2 * k] = 115;
            kick[2 * k + 1] = 50;
        }
        for (int i = 0; i < 15; i++) {
            audio.feedFftForTest(kick, 48_000);
            audio.step(1f / 60f, true, 77, snap);
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertTrue("Expected loud kick to trigger beat, got " + snap.beat, snap.beat > 0.4f);

        for (int i = 0; i < 120; i++) {
            audio.feedFftForTest(quietSubThreshold, 48_000);
            audio.step(1f / 60f, true, 77, snap);
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertFalse(snap.usingSynthetic);
        assertTrue("Expected energy to decay near 0 on quiet passage, got " + snap.energy, snap.energy < 0.01f);
        assertTrue("Expected bass to decay near 0 on quiet passage, got " + snap.bass, snap.bass < 0.01f);
        assertTrue("Expected beat to decay near 0 on quiet passage, got " + snap.beat, snap.beat < 0.01f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        layer.destroy();
    }

    @Test
    public void syntheticSpectrumVariesByTrackSeedAndStaysBounded() {
        float[] a = new float[MusicVisualizerAudio.BANDS];
        float[] b = new float[MusicVisualizerAudio.BANDS];
        MusicVisualizerAudio.fillSyntheticBands(1.25f, "Track Alpha".hashCode(), a);
        MusicVisualizerAudio.fillSyntheticBands(1.25f, "Track Beta".hashCode(), b);
        assertAllBounded01(a);
        assertAllBounded01(b);

        float diff = 0f;
        for (int i = 0; i < a.length; i++) {
            diff += Math.abs(a[i] - b[i]);
        }
        assertTrue("Expected distinct track seeds to produce distinct spectra", diff > 0.25f);
    }

    @Test
    public void ellipticalRingAndGainMathAreBoundedAndMonotonic() {
        assertEquals(MusicVisualizerLayer.RING_MIN_HALF_X_M,
                MusicVisualizerLayer.computeRingHalfX(0f), 1e-5f);
        assertEquals(MusicVisualizerLayer.RING_MAX_HALF_X_M,
                MusicVisualizerLayer.computeRingHalfX(1f), 1e-5f);
        assertEquals(MusicVisualizerLayer.RING_MIN_HALF_Z_M,
                MusicVisualizerLayer.computeRingHalfZ(0f), 1e-5f);
        assertEquals(MusicVisualizerLayer.RING_MAX_HALF_Z_M,
                MusicVisualizerLayer.computeRingHalfZ(1f), 1e-5f);

        float prevX = 0f, prevZ = 0f;
        for (int i = 0; i <= 20; i++) {
            float p = i / 20f;
            float rx = MusicVisualizerLayer.computeRingHalfX(p);
            float rz = MusicVisualizerLayer.computeRingHalfZ(p);
            assertTrue(rx >= prevX);
            assertTrue(rz >= prevZ);
            assertTrue("Shockwave ellipse must remain longer than wide", rz > rx);
            prevX = rx;
            prevZ = rz;

            float alpha = MusicVisualizerLayer.computeRingAlpha(p, 1f);
            assertTrue(alpha >= 0f && alpha <= 1f);
        }
        assertEquals(0f, MusicVisualizerLayer.computeRingAlpha(0f, 1f), 1e-5f);
        assertEquals(0f, MusicVisualizerLayer.computeRingAlpha(1f, 1f), 1e-5f);
        assertTrue(MusicVisualizerLayer.computeRingAlpha(0.25f, 1f) > 0.3f);
    }

    @Test
    public void drivingFactorAttenuatesCleanlyToZero() {
        assertEquals(1f, MusicVisualizerLayer.computeDrivingAttenuation(0f), 1e-5f);
        assertEquals(0f, MusicVisualizerLayer.computeDrivingAttenuation(1f), 1e-5f);

        float prev = 1.1f;
        for (int i = 0; i <= 10; i++) {
            float d = i / 10f;
            float att = MusicVisualizerLayer.computeDrivingAttenuation(d);
            assertTrue(att >= 0f && att <= 1f);
            assertTrue(att <= prev);
            prev = att;
        }
    }

    @Test
    public void bandColorsRespectBoundsAndRespondToNightAndAccent() {
        float[] day = new float[3];
        float[] night = new float[3];
        float[] tinted = new float[3];

        MusicVisualizerLayer.computeBandColor(14, 0.6f, 0.5f, 0f, 0f, 0f, 0f, 0f, day);
        MusicVisualizerLayer.computeBandColor(14, 0.6f, 0.5f, 1f, 0f, 0f, 0f, 0f, night);
        MusicVisualizerLayer.computeBandColor(2, 0.6f, 0.5f, 1f, 1f, 0.4f, 0.1f, 0.6f, tinted);

        assertAllBounded01(day);
        assertAllBounded01(night);
        assertAllBounded01(tinted);

        float dayNightDiff = Math.abs(day[0] - night[0]) + Math.abs(day[1] - night[1]) + Math.abs(day[2] - night[2]);
        assertTrue("Expected day and night palettes to differ", dayNightDiff > 0.2f);
        assertTrue("Expected warm album-art tint to raise red channel", tinted[0] > 0.3f);
    }

    /** True when a vertex lies strictly inside the sculpted 206 CC silhouette. */
    private static boolean insideCarBody(float x, float y, float z) {
        if (Math.abs(z) >= MusicVisualizerLayer.CAR_HALF_LEN_Z || y < 0f) return false;
        float profY = MusicVisualizerLayer.carProfileY(z);
        if (y >= profY) return false;
        float halfX = MusicVisualizerLayer.carHalfWidthX(z, y);
        return Math.abs(x) < halfX - 1e-3f;
    }

    @Test
    public void carSilhouetteProfileHalfWidthAndHullClearanceAreContinuousAndClear() {
        // Key 206 CC silhouette landmarks: roof dome 1.42 m, sloping hood, flat boot deck, wing mirrors.
        float roofPeak = MusicVisualizerLayer.carProfileY(-0.185f);
        float hoodMid = MusicVisualizerLayer.carProfileY(1.30f);
        float bootMid = MusicVisualizerLayer.carProfileY(-1.40f);
        assertEquals(MusicVisualizerLayer.CAR_ROOF_DOME_Y, roofPeak, 1e-3f);
        assertTrue("Hood must slope below windshield/roof", hoodMid > 0.60f && hoodMid < 0.90f);
        assertTrue("Boot deck must sit below roof and above bumper", bootMid > 0.85f && bootMid < 1.00f);
        assertEquals(0f, MusicVisualizerLayer.carProfileY(MusicVisualizerLayer.CAR_HALF_LEN_Z + 0.05f), 1e-6f);
        assertEquals(0f, MusicVisualizerLayer.carProfileY(-MusicVisualizerLayer.CAR_HALF_LEN_Z - 0.05f), 1e-6f);

        // Wing mirror bulge around z = +0.56 m, y = 0.94 m exceeds beltline width (0.88 m).
        float mirrorX = MusicVisualizerLayer.carHalfWidthX(0.56f, 0.94f);
        float beltX = MusicVisualizerLayer.carHalfWidthX(0.0f, 0.70f);
        assertEquals(MusicVisualizerLayer.CAR_BELT_HALF_X, beltX, 0.02f);
        assertTrue("Wing mirror bulge expected > 0.94 m, got " + mirrorX, mirrorX > 0.94f);
        assertEquals(0f, MusicVisualizerLayer.carHalfWidthX(2.1f, 0.5f), 1e-6f);

        // Continuity of carProfileY(z) and carHalfWidthX(z, y).
        float prevProf = MusicVisualizerLayer.carProfileY(-2.2f);
        float prevWidth = MusicVisualizerLayer.carHalfWidthX(-2.2f, 0.5f);
        for (int i = 1; i <= 440; i++) {
            float z = -2.2f + i * 0.01f;
            float prof = MusicVisualizerLayer.carProfileY(z);
            float width = MusicVisualizerLayer.carHalfWidthX(z, 0.5f);
            assertTrue("carProfileY discontinuity at z=" + z, Math.abs(prof - prevProf) < 0.12f);
            assertTrue("carHalfWidthX discontinuity at z=" + z, Math.abs(width - prevWidth) < 0.25f);
            prevProf = prof;
            prevWidth = width;
        }

        // Continuity of applyCarHullClearance in height across roofline and zero penetration.
        float[] p = new float[3];
        float prevX = Float.NaN, prevY = Float.NaN, prevZ = Float.NaN;
        for (int i = 0; i <= 200; i++) {
            p[0] = 0.55f;
            p[1] = 0.40f + i * 0.008f;
            p[2] = 0.56f;
            MusicVisualizerLayer.applyCarHullClearance(p, 0.16f);
            assertFalse("Cleared point must stay outside car hull", insideCarBody(p[0], p[1], p[2]));
            if (i > 0) {
                assertTrue(Math.abs(p[0] - prevX) < 0.05f);
                assertTrue(Math.abs(p[1] - prevY) < 0.05f);
                assertTrue(Math.abs(p[2] - prevZ) < 0.05f);
            }
            prevX = p[0]; prevY = p[1]; prevZ = p[2];
        }

        // Far point untouched.
        p[0] = 5f; p[1] = 0.8f; p[2] = -6f;
        MusicVisualizerLayer.applyCarHullClearance(p, 0.16f);
        assertEquals(5f, p[0], 1e-6f);
        assertEquals(0.8f, p[1], 1e-6f);
        assertEquals(-6f, p[2], 1e-6f);
    }

    @Test
    public void spectrumArcPositionsBehindCarRelativeToCamYaw() {
        float[] heights = new float[MusicVisualizerLayer.SPECTRUM_BAR_COUNT];
        for (int i = 0; i < heights.length; i++) {
            heights[i] = 0.25f + 0.5f * (i / (float) (heights.length - 1));
        }
        int expectedFloats = MusicVisualizerLayer.SPECTRUM_BAR_COUNT
                * MusicVisualizerLayer.SPECTRUM_VERTS_PER_BAR
                * MusicVisualizerLayer.SPECTRUM_FLOATS_PER_VERTEX;
        float[] out0 = new float[expectedFloats];
        float[] out1 = new float[expectedFloats];
        assertEquals(expectedFloats, MusicVisualizerLayer.fillSpectrumVertices(0f, heights, out0));
        assertEquals(expectedFloats, MusicVisualizerLayer.fillSpectrumVertices(1.57f, heights, out1));

        float refCamDirX = (float) Math.sin(MusicVisualizerLayer.SPECTRUM_WORLD_CENTER_YAW);
        float refCamDirZ = (float) Math.cos(MusicVisualizerLayer.SPECTRUM_WORLD_CENTER_YAW);
        boolean seenFront = false, seenBack = false, seenLeft = false, seenRight = false;
        for (int b = 0; b < MusicVisualizerLayer.SPECTRUM_BAR_COUNT; b++) {
            int base = b * MusicVisualizerLayer.SPECTRUM_VERTS_PER_BAR
                    * MusicVisualizerLayer.SPECTRUM_FLOATS_PER_VERTEX;
            assertEquals("Bar X stays fixed in world space", out0[base], out1[base], 1e-6f);
            assertEquals("Bar Z stays fixed in world space", out0[base + 2], out1[base + 2], 1e-6f);
            float cx = 0.5f * (out0[base] + out0[base + 5]);
            float cz = 0.5f * (out0[base + 2] + out0[base + 7]);
            float radius = (float) Math.hypot(cx, cz);
            assertTrue("Bar " + b + " should sit near arc radius, got " + radius,
                    Math.abs(radius - MusicVisualizerLayer.SPECTRUM_ARC_RADIUS_M) < 0.05f);
            float forwardDot = cx * refCamDirX + cz * refCamDirZ;
            if (forwardDot > 1f) seenFront = true;
            if (forwardDot < -1f) seenBack = true;
            float rightDot = cx * (float) Math.cos(MusicVisualizerLayer.SPECTRUM_WORLD_CENTER_YAW)
                    - cz * (float) Math.sin(MusicVisualizerLayer.SPECTRUM_WORLD_CENTER_YAW);
            if (rightDot > 1f) seenRight = true;
            if (rightDot < -1f) seenLeft = true;

            float yBot = out0[base + 1];
            float yTop = out0[base + 11];
            assertEquals(MusicVisualizerLayer.SPECTRUM_BASE_Y_M, yBot, 1e-5f);
            // For camYaw = 0f, camera is toward +Z: cz < 0 is behind the car (full height),
            // while cz > radius * cos(26 deg) is directly in front of the camera (collapsed).
            if (cz < 0f) {
                assertEquals(MusicVisualizerLayer.SPECTRUM_BASE_Y_M + heights[b], yTop, 1e-5f);
            } else if (cz / radius > Math.cos(Math.toRadians(25.0))) {
                assertEquals(MusicVisualizerLayer.SPECTRUM_BASE_Y_M, yTop, 1e-5f);
            }
        }

        // Too-small or null arrays degrade safely.
        assertEquals(0, MusicVisualizerLayer.fillSpectrumVertices(0f, heights, new float[8]));
        assertEquals(0, MusicVisualizerLayer.fillSpectrumVertices(0f, null, out0));

        assertTrue("360-degree ring must cover all directions around the stage",
                seenFront && seenBack && seenLeft && seenRight);

        // Car driving onto the ring at (0, -5.5): bars directly under car duck to yBot,
        // while nearby wake bars (~2.35 m away) surge above their nominal height.
        float[] wakeOut = new float[expectedFloats];
        assertEquals(expectedFloats, MusicVisualizerLayer.fillSpectrumVertices(0f, 0f, -5.5f, heights, wakeOut));
        boolean sawDucked = false, sawBoosted = false;
        for (int b = 0; b < MusicVisualizerLayer.SPECTRUM_BAR_COUNT; b++) {
            int base = b * MusicVisualizerLayer.SPECTRUM_VERTS_PER_BAR
                    * MusicVisualizerLayer.SPECTRUM_FLOATS_PER_VERTEX;
            float cx = 0.5f * (wakeOut[base] + wakeOut[base + 5]);
            float cz = 0.5f * (wakeOut[base + 2] + wakeOut[base + 7]);
            float d = (float) Math.hypot(cx, cz + 5.5f);
            float h = wakeOut[base + 11] - wakeOut[base + 1];
            if (d < 1.15f) {
                assertEquals("Bar under car should duck flat", 0f, h, 1e-5f);
                sawDucked = true;
            } else if (d > 2.0f && d < 2.7f && cz < 0f) {
                assertTrue("Wake bar should surge above nominal height", h > heights[b] * 1.25f);
                sawBoosted = true;
            }
        }
        assertTrue("Expected ducked and boosted bars when car drives over ring", sawDucked && sawBoosted);
    }

    @Test
    public void spectrumBarsTrackAudioBandsAndDecayOnPauseOrDriving() {
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        snap.active = true;
        snap.audioSignalAvailable = true;
        snap.musicConfidence = 1.0f;
        snap.energy = 0.85f;
        snap.bass = 0.90f;
        snap.beat = 0.70f;
        for (int i = 0; i < 4; i++) snap.bands[i] = 0.95f;
        for (int i = 4; i < MusicVisualizerAudio.BANDS; i++) snap.bands[i] = 0.15f;

        for (int i = 0; i < 90; i++) {
            layer.step(1f / 60f, snap, true, 0f, 0.5f, 0.8f);
        }

        int bassBar = 1;
        int trebleBar = MusicVisualizerAudio.BANDS - 1;
        float bassH = layer.spectrumBarHeight(bassBar);
        float trebleH = layer.spectrumBarHeight(trebleBar);
        assertTrue("Bass bar should exceed treble bar (" + bassH + " vs " + trebleH + ")",
                bassH > trebleH + 0.15f);
        for (int b = 0; b < MusicVisualizerLayer.SPECTRUM_BAR_COUNT; b++) {
            float h = layer.spectrumBarHeight(b);
            assertTrue("Bar height out of bounds: " + h,
                    h >= 0f && h <= MusicVisualizerLayer.SPECTRUM_MIN_HEIGHT_M
                            + MusicVisualizerLayer.SPECTRUM_MAX_HEIGHT_M + 0.05f);
        }

        // Pausing fades bars cleanly back to 0.
        snap.active = false;
        for (int i = 0; i < 150; i++) {
            layer.step(1f / 60f, snap, true, 0f, 0.5f, 0.8f);
        }
        assertEquals(0f, layer.spectrumBarHeight(bassBar), 1e-4f);
        assertFalse(layer.busy());

        // Driving attenuates bars cleanly to 0.
        snap.active = true;
        for (int i = 0; i < 60; i++) {
            layer.step(1f / 60f, snap, true, 0f, 0.5f, 0.8f);
        }
        assertTrue(layer.spectrumBarHeight(bassBar) > 0.2f);
        layer.step(1f / 60f, snap, true, 1f, 0.5f, 0.8f);
        assertEquals(0f, layer.spectrumBarHeight(bassBar), 1e-4f);
        layer.destroy();
    }

    @Test
    public void dayVsNightGainAndRibbonTintAreSeparatedAndBounded() {
        float dayHalo = MusicVisualizerLayer.computeRibbonGain(0f, 0f, false);
        float dayCore = MusicVisualizerLayer.computeRibbonGain(0f, 1f, true);
        float nightHalo = MusicVisualizerLayer.computeRibbonGain(1f, 0f, false);
        float nightCoreZero = MusicVisualizerLayer.computeRibbonGain(1f, 0f, true);
        float nightCoreBeat = MusicVisualizerLayer.computeRibbonGain(1f, 1f, true);

        assertTrue("Day gain must stay in jewel-tone range [0.28, 0.44], got " + dayHalo,
                dayHalo >= 0.28f && dayHalo <= 0.44f);
        assertTrue("Day core gain must stay in jewel-tone range [0.28, 0.44], got " + dayCore,
                dayCore >= 0.28f && dayCore <= 0.44f);
        assertTrue("Night core gain must drive HDR neon [3.10, 3.80], got " + nightCoreZero,
                nightCoreZero >= 3.10f && nightCoreZero <= 3.80f);
        assertTrue("Night core gain with beat must stay in [3.10, 3.80], got " + nightCoreBeat,
                nightCoreBeat >= 3.10f && nightCoreBeat <= 3.80f);
        assertTrue("Night gain must exceed Day gain by large HDR margin", nightHalo > dayCore * 2.5f);

        float[] day = new float[3];
        float[] night = new float[3];
        float[] radio = new float[3];
        MusicVisualizerLayer.computeRibbonTint(0f, 0f, 0f, 0f, 0f, 0f, 0f, day);
        MusicVisualizerLayer.computeRibbonTint(1f, 0f, 0f, 0f, 0f, 0f, 0f, night);
        MusicVisualizerLayer.computeRibbonTint(1f, 0f, 0f, 0f, 0f, 0f, 1f, radio);
        assertAllBounded01(day);
        assertAllBounded01(night);
        assertAllBounded01(radio);
        assertTrue("Day tint should be deeper than night", day[0] < night[0]);
        assertTrue("Radio mode tint should be warm amber (R > G > B)", radio[0] > radio[1] && radio[1] > radio[2]);
    }

    @Test
    public void speechModeSuppressesBeatWhipsShockwavesAndBounce() {
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        snap.active = true;
        snap.audioSignalAvailable = true;
        snap.bass = 0.85f;
        snap.mid = 0.70f;
        snap.treble = 0.45f;
        snap.energy = 0.65f;
        snap.beat = 0.90f;
        snap.musicConfidence = 0.25f;
        for (int i = 4; i < 10; i++) snap.bands[i] = 0.75f;

        // Step for 2.5 s so musicDrive blends cleanly into Speech/Podcast mode.
        for (int i = 0; i < 150; i++) {
            layer.step(1f / 60f, snap, true, 0f, true, 0.8f);
        }

        assertTrue("Speech mode must drive musicDrive near 0, got " + layer.musicDrive(),
                layer.musicDrive() < 0.05f);
        assertEquals("Speech mode must suppress shockwaves", 0, layer.activeRingCount());
        assertTrue("Speech mode spectrum bars must stay calm, got " + layer.spectrumBarHeight(12),
                layer.spectrumBarHeight(12) < 0.85f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);
        layer.destroy();
    }

    @Test
    public void radioModeStaysActiveAndSuppressesBeatsWhipsAndBounce() {
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);
        layer.setRadioMode(true);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        snap.active = false; // Analog FM/AM radio has no AudioFlinger FFT
        snap.beat = 0.95f;
        snap.bass = 0.90f;

        for (int i = 0; i < 90; i++) {
            layer.step(1f / 60f, snap, true, 0f, true, 0.8f);
        }

        assertTrue("Radio mode must stay visibly active even with inactive FFT", layer.busy());
        assertTrue("Radio mode blend must approach 1", layer.radioMix() > 0.90f);
        assertEquals("Radio mode must not show fake waving spectrum bars", 0f, layer.spectrumBarHeight(8), 1e-6f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);
        layer.destroy();
    }

    @Test
    public void bassBounceRespondsToHeavyBeatsAndZerosInQuietSpeechRadioOrDriving() {
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        snap.active = true;
        snap.musicConfidence = 1.0f;
        snap.bass = 0.92f;
        snap.energy = 0.85f;
        snap.beat = 0.88f;

        float peakY = 0f;
        float maxAbsPitch = 0f;
        float maxAbsRoll = 0f;
        for (int i = 0; i < 90; i++) {
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
            float y = layer.bassBounceY();
            float pitch = layer.bassBouncePitchDeg();
            float roll = layer.bassBounceRollDeg();
            assertTrue("bassBounceY out of [0, 0.026]: " + y, y >= 0f && y <= 0.026f);
            assertTrue("bassBouncePitchDeg out of [-0.85, 0.85]: " + pitch, pitch >= -0.85f && pitch <= 0.85f);
            assertTrue("bassBounceRollDeg out of [-0.55, 0.55]: " + roll, roll >= -0.55f && roll <= 0.55f);
            peakY = Math.max(peakY, y);
            maxAbsPitch = Math.max(maxAbsPitch, Math.abs(pitch));
            maxAbsRoll = Math.max(maxAbsRoll, Math.abs(roll));
        }
        assertTrue("Expected non-zero bass bounce Y on heavy bass beat, got " + peakY, peakY > 0.01f);
        assertTrue("Expected non-zero hood pitch nod on heavy bass beat, got " + maxAbsPitch, maxAbsPitch > 0.1f);
        assertTrue("Expected non-zero lateral roll on heavy bass beat, got " + maxAbsRoll, maxAbsRoll > 0.05f);

        // Driving immediately suppresses bounce to 0f.
        layer.step(1f / 60f, snap, true, 0.3f, 1f, 0.8f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);

        // Quiet music decays cleanly to 0f.
        snap.bass = 0.05f;
        snap.energy = 0.05f;
        snap.beat = 0f;
        for (int i = 0; i < 150; i++) {
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);

        // Re-excite bounce, then switch to Radio mode -> immediately zeroes bounce.
        snap.bass = 0.92f; snap.energy = 0.85f; snap.beat = 0.88f;
        for (int i = 0; i < 30; i++) layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        assertTrue(layer.bassBounceY() > 0f);
        layer.setRadioMode(true);
        layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);
        layer.destroy();
    }

    @Test
    public void stepFiveArgOverloadMatchesSixArgDefaultCamYaw() {
        MusicVisualizerLayer a = new MusicVisualizerLayer(null, null, null);
        MusicVisualizerLayer b = new MusicVisualizerLayer(null, null, null);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        snap.active = true;
        snap.audioSignalAvailable = true;
        snap.musicConfidence = 1.0f;
        snap.bass = 0.85f;
        snap.mid = 0.60f;
        snap.treble = 0.50f;
        snap.energy = 0.75f;
        snap.beat = 0.85f;

        for (int i = 0; i < 45; i++) {
            a.step(1f / 60f, snap, true, 0f, 1f);
            b.step(1f / 60f, snap, true, 0f, true, 0.8f);
            assertEquals(a.bassBounceY(), b.bassBounceY(), 1e-6f);
            assertEquals(a.bassBouncePitchDeg(), b.bassBouncePitchDeg(), 1e-6f);
            assertEquals(a.bassBounceRollDeg(), b.bassBounceRollDeg(), 1e-6f);
            assertEquals(a.spectrumBarHeight(12), b.spectrumBarHeight(12), 1e-6f);
            assertEquals(a.activeRingCount(), b.activeRingCount());
            assertEquals(a.arePointLightsInScene(), b.arePointLightsInScene());
        }
        a.destroy();
        b.destroy();
    }

    @Test
    public void nightPointLightsGateOnNightVisibilityAndDriving() {
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        snap.active = true;
        snap.energy = 0.7f;
        snap.bass = 0.7f;

        // Day mode: lights stay off.
        for (int i = 0; i < 30; i++) layer.step(1f / 60f, snap, true, 0f, 0f, 0.8f);
        assertFalse(layer.arePointLightsInScene());

        // Night mode: lights enter scene.
        for (int i = 0; i < 30; i++) layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        assertTrue(layer.arePointLightsInScene());

        // Driving mode: lights leave scene.
        layer.step(1f / 60f, snap, true, 1f, 1f, 0.8f);
        assertFalse(layer.arePointLightsInScene());

        // Back to parked night, then disabled: lights leave scene.
        for (int i = 0; i < 30; i++) layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        assertTrue(layer.arePointLightsInScene());
        for (int i = 0; i < 120; i++) layer.step(1f / 60f, snap, false, 0f, 1f, 0.8f);
        assertFalse(layer.arePointLightsInScene());
        layer.destroy();
    }

    @Test
    public void sampleBandInterpolatesAndClamps() {
        float[] bands = new float[MusicVisualizerAudio.BANDS];
        bands[0] = 0.2f;
        bands[1] = 0.6f;
        bands[bands.length - 1] = 0.9f;
        assertEquals(0.2f, MusicVisualizerLayer.sampleBand(bands, 0f), 1e-5f);
        assertEquals(0.9f, MusicVisualizerLayer.sampleBand(bands, 1f), 1e-5f);
        assertEquals(0.4f, MusicVisualizerLayer.sampleBand(bands, 0.5f / (bands.length - 1)), 1e-5f);
        assertEquals(0f, MusicVisualizerLayer.sampleBand(null, 0.5f), 0f);
        assertEquals(0.2f, MusicVisualizerLayer.sampleBand(bands, -3f), 1e-5f);
    }

    @Test
    public void linearClassifierSeparatesSpeechFromMusicAndGuardsSilentAudio() {
        MusicVisualizerAudio audio = new MusicVisualizerAudio();
        audio.setLiveAttachedForTest(true);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        byte[] silence = new byte[1024];

        // 1. FM Radio / all-zero FFT silence must never report signal available or 100% music.
        for (int i = 0; i < 120; i++) {
            audio.feedFftForTest(silence, 48_000);
            audio.step(1f / 60f, true, 10, snap);
        }
        assertFalse(snap.audioSignalAvailable);
        assertTrue("Expected sentinel negative liveMusicConfidence on silence, got " + snap.liveMusicConfidence,
                snap.liveMusicConfidence < 0f);
        assertFalse(snap.isMusicLikely());
        assertFalse(snap.isSpeechLikely());

        // 2. Synthetic fallback keeps visualizer alive without claiming live audio signal.
        audio.setLiveAttachedForTest(false);
        for (int i = 0; i < 120; i++) {
            audio.step(1f / 60f, true, 10, snap);
        }
        assertTrue(snap.usingSynthetic);
        assertFalse(snap.audioSignalAvailable);
        assertTrue(snap.liveMusicConfidence < 0f);
        assertFalse(snap.isMusicLikely());
        assertFalse(snap.isSpeechLikely());
        assertTrue(snap.musicConfidence > 0.9f);

        // 3. Male voice / podcast with 4 Hz syllabic modulation, F0 in 94-141 Hz, shifting formants, no sub-bass.
        audio.setLiveAttachedForTest(true);
        byte[] speechFft = new byte[1024];
        for (int i = 0; i < 360; i++) {
            int cyclePos = i % 15; // 4 Hz syllables at 60 fps
            if (cyclePos < 8) {
                java.util.Arrays.fill(speechFft, (byte) 0);
                // Male F0 (~94 Hz & 141 Hz) + shifting formants in 375..1600 Hz; zero k=1 sub-bass.
                speechFft[2 * 2] = 80;
                speechFft[2 * 3] = 70;
                int formantBin = 10 + ((i / 15) * 7) % 24;
                speechFft[2 * formantBin] = 95;
                speechFft[2 * (formantBin + 2)] = 75;
                speechFft[2 * 120] = 2;
                audio.feedFftForTest(speechFft, 48_000);
            } else {
                audio.feedFftForTest(silence, 48_000);
            }
            audio.step(1f / 60f, true, 20, snap);
        }
        assertTrue(snap.audioSignalAvailable);
        assertTrue("Expected speech liveMusicConfidence <= 0.32, got " + snap.liveMusicConfidence,
                snap.liveMusicConfidence <= 0.32f);
        assertTrue("Expected speech detector to flag speech", snap.isSpeechLikely());
        assertFalse(snap.isMusicLikely());

        // 4. Switch to rhythmic music with sub-bass (< 85 Hz), sustained chords, and high shimmer (> 5 kHz).
        byte[] musicPad = new byte[1024];
        musicPad[2 * 1] = 42;
        musicPad[2 * 10] = 40;
        musicPad[2 * 15] = 35;
        musicPad[2 * 150] = 26;

        byte[] musicBeat = new byte[1024];
        musicBeat[2 * 1] = 100;
        musicBeat[2 * 10] = 45;
        musicBeat[2 * 15] = 40;
        musicBeat[2 * 150] = 48;
        musicBeat[2 * 210] = 40;

        for (int i = 0; i < 360; i++) {
            boolean beatOn = (i % 30) < 3; // 120 BPM
            audio.feedFftForTest(beatOn ? musicBeat : musicPad, 48_000);
            audio.step(1f / 60f, true, 30, snap);
        }
        assertTrue(snap.audioSignalAvailable);
        assertTrue("Expected music liveMusicConfidence >= 0.62, got " + snap.liveMusicConfidence,
                snap.liveMusicConfidence >= 0.62f);
        assertTrue("Expected music detector to flag music", snap.isMusicLikely());
        assertFalse(snap.isSpeechLikely());
    }

    @Test
    public void setCarPoseAndResetClearState() {
        MusicVisualizerAudio audio = new MusicVisualizerAudio(null);
        MusicVisualizerAudio.Snapshot snap = new MusicVisualizerAudio.Snapshot();
        MusicVisualizerLayer layer = new MusicVisualizerLayer(null, null, null);

        for (int i = 0; i < 45; i++) {
            audio.step(1f / 60f, true, 99, snap);
            layer.setCarPose(2.5f, 0.25f, -3.0f, 1.57f);
            layer.step(1f / 60f, snap, true, 0f, 1f, 0.8f);
        }
        assertTrue("Expected layer busy during stunt pose", layer.busy());

        layer.reset();
        assertFalse("Expected layer idle immediately after reset()", layer.busy());
        assertEquals(0f, layer.bassBounceY(), 1e-6f);
        assertEquals(0f, layer.bassBouncePitchDeg(), 1e-6f);
        assertEquals(0f, layer.bassBounceRollDeg(), 1e-6f);
    }

    private static float dist3(float[] a, float[] b) {
        float dx = a[0] - b[0], dy = a[1] - b[1], dz = a[2] - b[2];
        return (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    private static void assertAllBounded01(float[] values) {
        for (int i = 0; i < values.length; i++) {
            assertTrue("Value[" + i + "] out of [0,1]: " + values[i],
                    values[i] >= 0f && values[i] <= 1f);
        }
    }
}
