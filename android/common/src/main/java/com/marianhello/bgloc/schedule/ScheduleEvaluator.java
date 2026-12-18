package com.marianhello.bgloc.schedule;

import android.content.Context;
import android.content.Intent;
import android.os.Build;

import com.marianhello.bgloc.BackgroundGeolocationFacade;
import com.marianhello.bgloc.data.DAOFactory;
import com.marianhello.bgloc.service.CommandId;
import com.marianhello.bgloc.service.LocationServiceImpl;
import com.marianhello.bgloc.service.LocationServiceIntentBuilder;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies the stored schedule from outside the service (alarm, boot, new windows). */
public final class ScheduleEvaluator {
    private static final Logger logger = LoggerFactory.getLogger(ScheduleEvaluator.class);

    /** Command argument marking a START_FOREGROUND_SERVICE as schedule-triggered. */
    public static final String START_ORIGIN_SCHEDULE = "schedule";

    private static final String[] BACKGROUND_PERMISSIONS = {
            "android.permission.ACCESS_BACKGROUND_LOCATION"
    };

    private ScheduleEvaluator() {}

    /**
     * @param fromForeground true when called while the app is in the foreground (plugin
     *     setTrackingWindows / permission results): a foreground start only needs while-in-use
     *     location. false for alarm/boot paths, which also need ACCESS_BACKGROUND_LOCATION on Q+.
     */
    public static void evaluate(Context context, boolean fromForeground) {
        TrackingSchedule schedule = TrackingScheduleStore.load(context);
        long now = System.currentTimeMillis();
        boolean allowed = schedule.isAllowed(now);

        if (schedule.isExpired(now)) {
            logger.warn("Tracking windows expired (clock past the last window): waiting for new windows from the app");
        }
        Long heldExpiry = null;
        if (!LocationServiceImpl.isRunning()) {
            // A running service does this itself (start, standby). Fixes whose window has ended
            // are deleted, never uploaded in a later one.
            heldExpiry = purgeExpiredLocations(context, schedule, now);
        }

        if (!TrackingScheduleStore.isArmed(context)) {
            ScheduleAlarm.cancel(context);
            return;
        }
        try {
            if (LocationServiceImpl.isRunning()) {
                // Running in foreground: the service decides (stay active or enter standby).
                Intent intent = new LocationServiceIntentBuilder(context)
                        .setCommand(CommandId.EVALUATE_SCHEDULE)
                        .build();
                context.startService(intent);
            } else if (allowed) {
                if (!hasStartPermissions(context, fromForeground)) {
                    // Starting would fail (SecurityException / FGS timeout). Stay armed and
                    // retry at the next window start.
                    logger.warn("Tracking window open but location permission missing; retry at next window");
                    ScheduleAlarm.scheduleAt(context, schedule.nextWindowStart(now));
                    return;
                }
                Intent intent = new LocationServiceIntentBuilder(context)
                        .setCommand(CommandId.START_FOREGROUND_SERVICE, START_ORIGIN_SCHEDULE)
                        .build();
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent);
                } else {
                    context.startService(intent);
                }
            } else {
                Long next = schedule.nextWindowStart(now);
                // Expired list: no next window. Wake up to delete held fixes at 24 hours.
                ScheduleAlarm.scheduleAt(context, next != null ? next : heldExpiry);
            }
        } catch (RuntimeException e) {
            // e.g. ForegroundServiceStartNotAllowedException when the alarm was not exact.
            // Stay armed: wake up again at the next window start.
            logger.error("Schedule evaluation failed; retry at next window", e);
            try {
                ScheduleAlarm.scheduleAt(context, schedule.nextWindowStart(now));
            } catch (RuntimeException ignored) {
                // nothing more we can do
            }
        }
    }

    /** @return when the oldest held fix reaches 24 hours (see LocationRetention), or null. */
    private static Long purgeExpiredLocations(Context context, TrackingSchedule schedule, long now) {
        try {
            com.marianhello.bgloc.data.LocationDAO dao = DAOFactory.createLocationDAO(context);
            int deleted = LocationRetention.purge(dao, schedule, now);
            if (deleted > 0) {
                logger.info("Deleted {} stored locations that can no longer be uploaded", deleted);
            }
            return LocationRetention.nextHeldExpiry(dao, schedule, now);
        } catch (RuntimeException e) {
            logger.error("Deleting expired stored locations failed", e);
            return null;
        }
    }

    private static boolean hasStartPermissions(Context context, boolean fromForeground) {
        if (!BackgroundGeolocationFacade.hasPermissions(context, BackgroundGeolocationFacade.PERMISSIONS)) {
            return false;
        }
        if (fromForeground) {
            return true; // foreground start: while-in-use location is enough
        }
        // Started from the background (alarm / boot): a location FGS needs background location on Q+.
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                || BackgroundGeolocationFacade.hasPermissions(context, BACKGROUND_PERMISSIONS);
    }

    /**
     * Stores the app's windows. Unsent fixes of another app user are purged first: they must
     * never be uploaded with the new user's session in one of the new user's windows.
     */
    public static void saveWindows(Context context, String json, Long owner) throws org.json.JSONException {
        saveWindows(context, json, owner, null);
    }

    /** @param dao the store to purge; null: the app's (DAOFactory). */
    public static void saveWindows(Context context, String json, Long owner,
                                   com.marianhello.bgloc.data.LocationDAO dao) throws org.json.JSONException {
        Long previous = TrackingScheduleStore.getOwner(context);
        if (previous != null && !previous.equals(owner)) {
            logger.info("Tracking windows of another user: purging stored locations");
            try {
                (dao != null ? dao : DAOFactory.createLocationDAO(context)).deleteAllLocations();
            } catch (RuntimeException e) {
                // Fail closed: the new user's windows are not stored (the push fails and the app
                // retries), so no window of theirs can upload the previous user's fixes.
                logger.error("Purging another user's stored locations failed", e);
                throw e;
            }
        }
        TrackingScheduleStore.save(context, json, owner);
    }
}
