package com.marianhello.bgloc.schedule;

import com.marianhello.bgloc.data.BackgroundLocation;
import com.marianhello.bgloc.data.LocationDAO;

/**
 * Which stored fixes may be uploaded and which are kept. A fix belongs to the tracking window
 * it was taken in: it is sent only while that window is open, so a workday's fixes are never
 * uploaded on a later day. Nothing is kept longer than 24 hours.
 */
public final class LocationRetention {
    /** Upper bound for keeping any stored fix (the consent text promises 24 hours). */
    public static final long MAX_AGE_MS = 24L * 60L * 60L * 1000L;

    private LocationRetention() {}

    /** True when the fix was taken inside the window that is open now (and is under 24 h old). */
    public static boolean isUploadable(TrackingSchedule schedule, long fixTimeMs, long nowMs) {
        if (fixTimeMs < nowMs - MAX_AGE_MS) {
            return false;
        }
        if (!schedule.isRestricted()) {
            return true;
        }
        Long start = schedule.currentWindowStart(nowMs);
        // The end bound keeps out fixes stamped in the future (clock set back).
        return start != null && fixTimeMs >= start && fixTimeMs < schedule.currentWindowEnd(nowMs);
    }

    /**
     * True when the fix stays stored. An expired list (clock past every window the app pushed)
     * is not a confirmed window end: native cannot tell working hours from free time, so the
     * fixes are held, not uploaded, until the app pushes fresh windows, at most 24 hours.
     */
    public static boolean isKept(TrackingSchedule schedule, long fixTimeMs, long nowMs) {
        if (schedule.isExpired(nowMs)) {
            return fixTimeMs >= nowMs - MAX_AGE_MS;
        }
        return isUploadable(schedule, fixTimeMs, nowMs);
    }

    /** Deletes every stored fix that is not kept. @return how many. */
    public static int purge(LocationDAO dao, TrackingSchedule schedule, long nowMs) {
        if (schedule.isRestricted() && !schedule.isExpired(nowMs) && !schedule.isAllowed(nowMs)) {
            // A window end the app's own list confirms: nothing is kept.
            return dao.deleteAllLocations();
        }
        int deleted = 0;
        for (BackgroundLocation stored : dao.getValidLocations()) {
            if (!isKept(schedule, stored.getTime(), nowMs)) {
                dao.deleteLocationById(stored.getLocationId());
                deleted++;
            }
        }
        return deleted;
    }

    /**
     * When the oldest fix held on an expired list reaches 24 hours, or null when nothing is
     * held. Call after purge(): the caller wakes up then to delete it, so held fixes do not
     * outlive 24 hours when the app is never opened. No held fixes, no alarm.
     */
    public static Long nextHeldExpiry(LocationDAO dao, TrackingSchedule schedule, long nowMs) {
        if (!schedule.isExpired(nowMs)) {
            return null;
        }
        Long oldest = null;
        for (BackgroundLocation stored : dao.getValidLocations()) {
            if (oldest == null || stored.getTime() < oldest) {
                oldest = stored.getTime();
            }
        }
        return oldest != null ? Math.max(oldest + MAX_AGE_MS + 1L, nowMs + 60_000L) : null;
    }
}
