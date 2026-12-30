package dev.hizpo.aa.protocol;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AudioSinkPolicyTest {

    @Test
    public void prebufferWaitsForTargetOrTimeoutOrShortClipIdleFlush() {
        int target = AudioSink.MEDIA_INITIAL_PREBUF_BYTES;
        // Not enough bytes and within both timeouts
        assertFalse(AudioSink.shouldStartPlaybackFromPrebuf(target - 4, target, 1000L, 1180L, 1250L));
        // Never starts with less than one stereo frame
        assertFalse(AudioSink.shouldStartPlaybackFromPrebuf(0, target, 1000L, 1000L, 2000L));
        // Target reached -> start immediately
        assertTrue(AudioSink.shouldStartPlaybackFromPrebuf(target, target, 1000L, 1210L, 1210L));
        // Prebuffer timeout reached (450ms) -> start with partial buffer
        assertTrue(AudioSink.shouldStartPlaybackFromPrebuf(8192, target, 1000L, 1440L, 1450L));
        // Short clip stopped arriving for >= 120ms -> flush early instead of waiting full 450ms
        assertTrue(AudioSink.shouldStartPlaybackFromPrebuf(8192, target, 1000L, 1050L, 1170L));
    }

    @Test
    public void rebufferSkipsWhenBurstRefilledCushionAndTriggersWhenDepleted() {
        // Wi-Fi burst already sitting in ring >= low cushion -> do not pause/rebuffer
        assertFalse(AudioSink.shouldTriggerRebuffer(AudioSink.MEDIA_LOW_CUSHION_BYTES, 1000L, 0L, 5000L));
        // Too soon after play start
        assertFalse(AudioSink.shouldTriggerRebuffer(4096, 4800L, 0L, 5000L));
        // Within cooldown window
        assertFalse(AudioSink.shouldTriggerRebuffer(4096, 1000L, 3000L, 5000L));
        // Cushion genuinely depleted and outside cooldown -> trigger adaptive rebuffer
        assertTrue(AudioSink.shouldTriggerRebuffer(4096, 1000L, 1000L, 5000L));
    }

    @Test
    public void adaptivePrebufferStepsUpToCeilingAndDecaysBackToInitial() {
        int t = AudioSink.MEDIA_INITIAL_PREBUF_BYTES;
        int t1 = AudioSink.nextAdaptiveTargetBytes(t, true);
        assertEquals(t + AudioSink.MEDIA_REBUF_STEP_BYTES, t1);
        int t2 = AudioSink.nextAdaptiveTargetBytes(t1, true);
        int t3 = AudioSink.nextAdaptiveTargetBytes(t2, true);
        int t4 = AudioSink.nextAdaptiveTargetBytes(t3, true);
        assertEquals(AudioSink.MEDIA_MAX_REBUF_BYTES, t4);

        // Decays back toward initial target without dropping below initial
        int decayed = AudioSink.nextAdaptiveTargetBytes(t1, false);
        assertEquals(t1 - AudioSink.MEDIA_REBUF_DECAY_STEP_BYTES, decayed);
        assertEquals(AudioSink.MEDIA_INITIAL_PREBUF_BYTES,
                AudioSink.nextAdaptiveTargetBytes(AudioSink.MEDIA_INITIAL_PREBUF_BYTES, false));
    }

    @Test
    public void idlePauseWaitsUntilTrackTailHasDrained() {
        // Audio stopped arriving at t=1000, but 350ms tail still playing until t=1350
        assertFalse(AudioSink.shouldIdlePauseMedia(0, 1000L, 1350L, 1300L));
        // Still inside 100ms drain guard after 1350
        assertFalse(AudioSink.shouldIdlePauseMedia(0, 1000L, 1350L, 1420L));
        // Ring non-empty -> never idle pause
        assertFalse(AudioSink.shouldIdlePauseMedia(4096, 1000L, 1350L, 2000L));
        // Silent >= 280ms AND past drain end + guard -> idle pause cleanly
        assertTrue(AudioSink.shouldIdlePauseMedia(0, 1000L, 1350L, 1450L));
    }

    @Test
    public void fadeInStereo16RampsFromZeroAndPreservesTail() {
        byte[] pcm = new byte[10 * 4]; // 10 stereo frames
        for (int f = 0; f < 10; f++) {
            short l = 20000;
            short r = -16000;
            int p = f * 4;
            pcm[p] = (byte) (l & 0xff);
            pcm[p + 1] = (byte) ((l >>> 8) & 0xff);
            pcm[p + 2] = (byte) (r & 0xff);
            pcm[p + 3] = (byte) ((r >>> 8) & 0xff);
        }

        AudioSink.applyFadeInStereo16(pcm, 0, pcm.length, 4);

        // Frame 0 ramped to 0 (eliminates step pop)
        assertEquals(0, readLe16(pcm, 0));
        assertEquals(0, readLe16(pcm, 2));
        // Frame 2 is 2/4 = 50%
        assertEquals(10000, readLe16(pcm, 8));
        assertEquals(-8000, readLe16(pcm, 10));
        // Frame 4 and beyond untouched
        assertEquals(20000, readLe16(pcm, 16));
        assertEquals(-16000, readLe16(pcm, 18));
    }

    @Test
    public void computeTrackBufferBytesAlignsAndHandlesInvalidMinBuf() {
        assertEquals(AudioSink.MEDIA_TRACK_MIN_BUF_BYTES, AudioSink.computeTrackBufferBytes(48000, -1));
        assertEquals(AudioSink.MEDIA_TRACK_MIN_BUF_BYTES, AudioSink.computeTrackBufferBytes(48000, 12000));
        assertEquals(160000, AudioSink.computeTrackBufferBytes(48000, 20000));
        assertEquals(0, AudioSink.computeTrackBufferBytes(48000, 20001) % 4);
        assertEquals(AudioSink.AUX_TRACK_MIN_BUF_BYTES, AudioSink.computeTrackBufferBytes(16000, -2));
    }

    private static short readLe16(byte[] b, int off) {
        return (short) ((b[off] & 0xff) | (b[off + 1] << 8));
    }
}
