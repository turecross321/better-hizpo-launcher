package dev.hizpo.launcher;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.Calendar;

public class NavCardViewTest {
    private static long localMillis(int hour24, int minute, int second) {
        Calendar c = Calendar.getInstance();
        c.set(2026, Calendar.JUNE, 15, hour24, minute, second);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    @Test public void arrivalTimeEmptyWhenEtaNotPositive() {
        long now = localMillis(13, 12, 0);
        assertEquals("", NavCardView.formatArrivalTime(0, now, true));
        assertEquals("", NavCardView.formatArrivalTime(-45, now, false));
    }

    @Test public void arrivalTimeFormats24HourAndRoundsNearestMinute() {
        assertEquals("13:26", NavCardView.formatArrivalTime(14 * 60, localMillis(13, 12, 0), true));
        assertEquals("13:12", NavCardView.formatArrivalTime(19, localMillis(13, 12, 10), true));
        assertEquals("13:13", NavCardView.formatArrivalTime(20, localMillis(13, 12, 10), true));
        assertEquals("00:05", NavCardView.formatArrivalTime(10 * 60, localMillis(23, 55, 0), true));
    }

    @Test public void arrivalTimeFormats12HourWithAmPmAndNoonMidnight() {
        assertEquals("1:26 PM", NavCardView.formatArrivalTime(14 * 60, localMillis(13, 12, 0), false));
        assertEquals("12:05 AM", NavCardView.formatArrivalTime(10 * 60, localMillis(23, 55, 0), false));
        assertEquals("12:05 PM", NavCardView.formatArrivalTime(10 * 60, localMillis(11, 55, 0), false));
        assertEquals("9:07 AM", NavCardView.formatArrivalTime(7 * 60, localMillis(9, 0, 0), false));
        assertEquals("12:00 AM", NavCardView.formatArrivalTime(1, localMillis(23, 59, 29), false));
        assertEquals("00:00", NavCardView.formatArrivalTime(1, localMillis(23, 59, 29), true));
        assertEquals("12:00 PM", NavCardView.formatArrivalTime(1, localMillis(11, 59, 29), false));
    }
}
