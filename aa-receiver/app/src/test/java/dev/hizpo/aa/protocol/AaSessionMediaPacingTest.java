package dev.hizpo.aa.protocol;

import org.junit.Test;

import dev.hizpo.aa.ProtoWire;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class AaSessionMediaPacingTest {

    @Test
    public void maxUnackedTightensVideoAndGivesAudioHeadroom() {
        assertEquals(4, AaSession.maxUnackedForChannel(ServiceDiscovery.CH_VIDEO));
        assertEquals(16, AaSession.maxUnackedForChannel(ServiceDiscovery.CH_AUDIO_MEDIA));
        assertEquals(12, AaSession.maxUnackedForChannel(ServiceDiscovery.CH_AUDIO_GUIDANCE));
        assertEquals(12, AaSession.maxUnackedForChannel(ServiceDiscovery.CH_AUDIO_SYSTEM));
        assertEquals(10, AaSession.maxUnackedForChannel(ServiceDiscovery.CH_MIC));
        assertTrue(AaSession.maxUnackedForChannel(ServiceDiscovery.CH_AUDIO_MEDIA)
                > AaSession.maxUnackedForChannel(ServiceDiscovery.CH_VIDEO));
    }

    @Test
    public void buildMediaAckPayloadEncodesSessionIdAndSingleFrameCount() {
        byte[] wire = AaSession.buildMediaAckPayload(7);
        ProtoWire.Reader r = new ProtoWire.Reader(wire);
        int sessionId = -1;
        int ackCount = -1;
        while (r.hasRemaining()) {
            int tag = r.readTag();
            int f = tag >>> 3;
            int w = tag & 7;
            if (f == 1 && w == ProtoWire.WIRE_VARINT) sessionId = (int) r.readVarint();
            else if (f == 2 && w == ProtoWire.WIRE_VARINT) ackCount = (int) r.readVarint();
            else if (!r.skip(w)) break;
        }
        assertEquals(7, sessionId);
        assertEquals(1, ackCount);
    }
}
