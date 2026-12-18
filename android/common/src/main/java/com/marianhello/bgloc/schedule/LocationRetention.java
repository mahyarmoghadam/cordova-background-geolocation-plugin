package com.marianhello.bgloc.schedule;

import com.marianhello.bgloc.data.BackgroundLocation;
import com.marianhello.bgloc.data.LocationDAO;

/**
 * Which stored fixes may still be uploaded. A fix belongs to the tracking window it was taken
 * in: it is sent only while that window is still open and deleted afterwards, so a workday's
 * fixes are never uploaded on a later day and nothing is kept longer than 24 hours.
 */
public final class LocationRetention {
    /** Upper bound for keeping any stored fix (the consent text promises 24 hours). */
    public static final long MAX_AGE_MS = 24L * 60L * 60L * 1000L;

    private LocationRetention() {}

    /**
     * Fixes taken before the returned time can no longer be uploaded and are deleted.
     * <ul>
     * <li>Inside a window: the window start (fixes of earlier windows are gone for good).</li>
     * <li>Outside a window: everything. Native only records inside a stored window, so every
     *     stored fix belongs to a window that has ended, also when the list has run out.</li>
     * </ul>
     */
    public static long oldestUploadableTime(TrackingSchedule schedule, long nowMs) {
        long maxAge = nowMs - MAX_AGE_MS;
        if (!schedule.isRestricted()) {
            return maxAge;
        }
        Long windowStart = schedule.currentWindowStart(nowMs);
        return windowStart != null ? Math.max(windowStart, maxAge) : Long.MAX_VALUE;
    }

    /** Deletes every stored fix that can no longer be uploaded. @return how many. */
    public static int purge(LocationDAO dao, TrackingSchedule schedule, long nowMs) {
        long oldest = oldestUploadableTime(schedule, nowMs);
        if (oldest == Long.MAX_VALUE) {
            return dao.deleteAllLocations();
        }
        int deleted = 0;
        for (BackgroundLocation stored : dao.getValidLocations()) {
            if (stored.getTime() < oldest) {
                dao.deleteLocationById(stored.getLocationId());
                deleted++;
            }
        }
        return deleted;
    }
}
