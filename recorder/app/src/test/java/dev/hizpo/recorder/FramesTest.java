package dev.hizpo.recorder;

import static org.junit.Assert.*;
import org.junit.Test;

public class FramesTest {
    // Recorded from the car with the front left door open
    private static final String DOOR = "2E010D350146035EFFFF0049054003FF86";

    @Test public void extractsFrameFromLogLine() {
        assertEquals(DOOR, Frames.fromLogLine("08-16 14:54:32.314  3466  3912 D Can     : "
                + "com.nwd.can.setting--DataHandler.java--distribution--1------" + DOOR));
        assertNull(Frames.fromLogLine("D Can     : gps speed---2------------->0"));
    }

    @Test public void decodesRecordedStatus() {
        String text = Frames.describeStatus(Frames.parse(DOOR));
        assertTrue(text.contains("Range           326 km"));
        assertTrue(text.contains("Instant fuel    -- L/100km"));
        assertTrue(text.contains("Average fuel    7.3 L/100km"));
        assertTrue(text.contains("Open            front left"));
    }

    @Test public void rejectsBadChecksum() {
        assertTrue(Frames.valid(Frames.parse("2E20020101DB")));
        assertFalse(Frames.valid(Frames.parse("2E20020101DC")));
    }
}
