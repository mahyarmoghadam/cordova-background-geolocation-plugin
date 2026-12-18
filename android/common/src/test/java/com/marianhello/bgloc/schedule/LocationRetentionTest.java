package com.marianhello.bgloc.schedule;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class LocationRetentionTest {
    private static final long HOUR = 3_600_000L;
    private static final long DAY = 24L * HOUR;
    private static final long NOW = 1_800_000_000_000L;

    private static TrackingSchedule windows(long... bounds) throws Exception {
        StringBuilder json = new StringBuilder("[");
        for (int i = 0; i < bounds.length; i += 2) {
            json.append(i > 0 ? "," : "").append("{\"start\":").append(bounds[i])
                    .append(",\"end\":").append(bounds[i + 1]).append('}');
        }
        return TrackingSchedule.fromJson(json.append(']').toString());
    }

    @Test
    public void insideAWindowOnlyThatWindowsFixesAreUploadable() throws Exception {
        TrackingSchedule s = windows(NOW - DAY - HOUR, NOW - DAY + 7 * HOUR, NOW - HOUR, NOW + 7 * HOUR);

        assertEquals("yesterday's fixes are out", NOW - HOUR, LocationRetention.oldestUploadableTime(s, NOW));
        assertEquals(Long.valueOf(NOW - HOUR), s.currentWindowStart(NOW));
    }

    @Test
    public void afterARealWindowEndNothingIsUploadable() throws Exception {
        TrackingSchedule s = windows(NOW - 9 * HOUR, NOW - HOUR, NOW + 15 * HOUR, NOW + 23 * HOUR);

        assertEquals(Long.MAX_VALUE, LocationRetention.oldestUploadableTime(s, NOW));
        assertNull(s.currentWindowStart(NOW));
    }

    @Test
    public void afterTheLastListedWindowNothingIsUploadableEither() throws Exception {
        TrackingSchedule s = windows(NOW - 9 * HOUR, NOW - HOUR);

        assertEquals(Long.MAX_VALUE, LocationRetention.oldestUploadableTime(s, NOW));
    }

    @Test
    public void nothingIsKeptLongerThan24HoursEvenInsideOneLongWindow() throws Exception {
        TrackingSchedule s = windows(NOW - 3 * DAY, NOW + DAY);

        assertEquals(NOW - DAY, LocationRetention.oldestUploadableTime(s, NOW));
        assertEquals(NOW - DAY, LocationRetention.oldestUploadableTime(TrackingSchedule.unrestricted(), NOW));
    }

    @Test
    public void withAnEmptyListNothingIsUploadable() throws Exception {
        assertEquals(Long.MAX_VALUE, LocationRetention.oldestUploadableTime(TrackingSchedule.fromJson("[]"), NOW));
    }
}
