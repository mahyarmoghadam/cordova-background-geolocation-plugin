package com.marianhello.bgloc.schedule;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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
    public void insideAWindowOnlyThatWindowsFixesAreUploadableAndKept() throws Exception {
        TrackingSchedule s = windows(NOW - DAY - HOUR, NOW - DAY + 7 * HOUR, NOW - HOUR, NOW + 7 * HOUR);

        assertTrue(LocationRetention.isUploadable(s, NOW - HOUR, NOW));
        assertTrue(LocationRetention.isKept(s, NOW - HOUR, NOW));
        assertFalse("before the window opened", LocationRetention.isUploadable(s, NOW - HOUR - 1, NOW));
        assertFalse("yesterday's window", LocationRetention.isUploadable(s, NOW - DAY + HOUR, NOW));
        assertFalse(LocationRetention.isKept(s, NOW - DAY + HOUR, NOW));
        assertFalse("stamped after the window end", LocationRetention.isUploadable(s, NOW + 7 * HOUR, NOW));
        assertFalse(LocationRetention.isKept(s, NOW + 7 * HOUR, NOW));
    }

    @Test
    public void afterAWindowEndTheListConfirmsNothingIsUploadableOrKept() throws Exception {
        TrackingSchedule s = windows(NOW - 9 * HOUR, NOW - HOUR, NOW + 15 * HOUR, NOW + 23 * HOUR);

        assertFalse(LocationRetention.isUploadable(s, NOW - 2 * HOUR, NOW));
        assertFalse(LocationRetention.isKept(s, NOW - 2 * HOUR, NOW));
    }

    @Test
    public void onAnExpiredListFixesAreHeldFor24HoursButNeverUploadable() throws Exception {
        TrackingSchedule s = windows(NOW - 9 * HOUR, NOW - HOUR);

        assertFalse(LocationRetention.isUploadable(s, NOW - 2 * HOUR, NOW));
        assertTrue("held until the app confirms", LocationRetention.isKept(s, NOW - 2 * HOUR, NOW));
        assertFalse("but not past 24 hours", LocationRetention.isKept(s, NOW - DAY - 1, NOW));
    }

    @Test
    public void nothingIsUploadableOrKeptPast24HoursEvenInsideOneLongWindow() throws Exception {
        TrackingSchedule s = windows(NOW - 3 * DAY, NOW + DAY);

        assertTrue(LocationRetention.isUploadable(s, NOW - DAY, NOW));
        assertFalse(LocationRetention.isUploadable(s, NOW - DAY - 1, NOW));
        assertFalse(LocationRetention.isKept(s, NOW - DAY - 1, NOW));
        assertFalse(LocationRetention.isUploadable(TrackingSchedule.unrestricted(), NOW - DAY - 1, NOW));
        assertTrue(LocationRetention.isUploadable(TrackingSchedule.unrestricted(), NOW - DAY, NOW));
    }

    @Test
    public void withAnEmptyListNothingIsUploadableOrKept() throws Exception {
        TrackingSchedule s = TrackingSchedule.fromJson("[]");

        assertFalse(LocationRetention.isUploadable(s, NOW - 1, NOW));
        assertFalse(LocationRetention.isKept(s, NOW - 1, NOW));
    }
}
