package com.marianhello.bgloc.schedule;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class TrackingScheduleTest {
    private static final String JSON = "[{\"start\":1000,\"end\":2000},{\"start\":5000,\"end\":6000}]";

    @Test
    public void unrestrictedAlwaysAllows() {
        TrackingSchedule s = TrackingSchedule.unrestricted();
        assertFalse(s.isRestricted());
        assertTrue(s.isAllowed(0));
        assertNull(s.nextWindowStart(0));
    }

    @Test
    public void startInclusiveEndExclusive() throws Exception {
        TrackingSchedule s = TrackingSchedule.fromJson(JSON);
        assertFalse(s.isAllowed(999));
        assertTrue(s.isAllowed(1000));
        assertTrue(s.isAllowed(1999));
        assertFalse(s.isAllowed(2000));
    }

    @Test
    public void nextStartAndCurrentEnd() throws Exception {
        TrackingSchedule s = TrackingSchedule.fromJson(JSON);
        assertEquals(Long.valueOf(2000), s.currentWindowEnd(1500));
        assertNull(s.currentWindowEnd(3000));
        assertEquals(Long.valueOf(5000), s.nextWindowStart(3000));
        assertEquals(Long.valueOf(5000), s.nextWindowStart(1500));
        assertNull(s.nextWindowStart(6000));
    }

    @Test
    public void emptyListBlocksEverything() throws Exception {
        TrackingSchedule s = TrackingSchedule.fromJson("[]");
        assertTrue(s.isRestricted());
        assertFalse(s.isAllowed(1000));
    }

    @Test
    public void roundTripsJson() throws Exception {
        TrackingSchedule s = TrackingSchedule.fromJson(JSON);
        assertTrue(TrackingSchedule.fromJson(s.toJson()).isAllowed(5500));
    }

    @Test(expected = org.json.JSONException.class)
    public void rejectsInvertedWindow() throws Exception {
        TrackingSchedule.fromJson("[{\"start\":2000,\"end\":1000}]");
    }

    @Test
    public void expiresOnlyOnceTheLastWindowIsOver() throws Exception {
        TrackingSchedule s = TrackingSchedule.fromJson(JSON);
        assertFalse(s.isExpired(1500));
        assertFalse("between windows: just outside", s.isExpired(3000));
        assertFalse(s.isExpired(5999));
        assertTrue(s.isExpired(6000));
        assertTrue("a clock far past the pushed horizon", s.isExpired(6000 + 90L * 24 * 3_600_000L));
    }

    @Test
    public void anEmptyListOrNoListNeverExpires() throws Exception {
        assertFalse("no working time at all is a real answer", TrackingSchedule.fromJson("[]").isExpired(1000));
        assertFalse(TrackingSchedule.unrestricted().isExpired(1000));
    }

    // 2027-03-28 in Berlin: 01:00 CET (00:00Z) to 03:00 CEST (01:00Z) is one hour, the hour
    // skipped at DST start lies inside. The run-1 standby at 01:59:12 CET must not happen.
    @Test
    public void aWindowAcrossTheDstStartStaysOpenUntilItsEnd() throws Exception {
        long start = 1806192000000L; // 2027-03-28T00:00:00Z
        long end = 1806195600000L;   // 2027-03-28T01:00:00Z
        TrackingSchedule s = TrackingSchedule.fromJson("[{\"start\":" + start + ",\"end\":" + end + "}]");
        long at015912Cet = start + 59 * 60_000L + 12_000L;

        assertTrue(s.isAllowed(at015912Cet));
        assertEquals(Long.valueOf(end), s.currentWindowEnd(at015912Cet));
        assertFalse(s.isExpired(at015912Cet));
        assertTrue(s.isAllowed(end - 1));
        assertFalse(s.isAllowed(end));
    }
}
