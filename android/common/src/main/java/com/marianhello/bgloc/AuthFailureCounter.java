package com.marianhello.bgloc;

/**
 * Consecutive HTTP 401 responses of location uploads. Any other HTTP response ends the
 * streak; a request without a response (no network) neither counts nor resets it.
 */
public class AuthFailureCounter {
    /** One 401 can be a server hiccup; this many in a row means the session is gone. */
    public static final int MAX_CONSECUTIVE_FAILURES = 3;

    private int consecutiveFailures = 0;

    /** @return true when the streak reaches the limit; the streak then starts over. */
    public synchronized boolean onResponse(int responseCode) {
        if (responseCode != 401) {
            consecutiveFailures = 0;
            return false;
        }
        consecutiveFailures++;
        if (consecutiveFailures < MAX_CONSECUTIVE_FAILURES) {
            return false;
        }
        consecutiveFailures = 0;
        return true;
    }

    public synchronized void reset() {
        consecutiveFailures = 0;
    }
}
