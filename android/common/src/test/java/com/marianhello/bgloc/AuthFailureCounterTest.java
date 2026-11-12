package com.marianhello.bgloc;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class AuthFailureCounterTest {
    @Test
    public void triggersOnlyAfterConsecutiveFailures() {
        AuthFailureCounter c = new AuthFailureCounter();
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(401));
        assertTrue(c.onResponse(401));
    }

    @Test
    public void anyOtherResponseEndsTheStreak() {
        AuthFailureCounter c = new AuthFailureCounter();
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(200));
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(500));
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(401));
        assertTrue(c.onResponse(401));
    }

    @Test
    public void startsOverAfterTriggering() {
        AuthFailureCounter c = new AuthFailureCounter();
        c.onResponse(401);
        c.onResponse(401);
        assertTrue(c.onResponse(401));
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(401));
        assertTrue(c.onResponse(401));
    }

    @Test
    public void resetClearsFailuresOfAnEarlierStart() {
        AuthFailureCounter c = new AuthFailureCounter();
        c.onResponse(401);
        c.onResponse(401);
        c.reset();
        assertFalse(c.onResponse(401));
        assertFalse(c.onResponse(401));
        assertTrue(c.onResponse(401));
    }
}
