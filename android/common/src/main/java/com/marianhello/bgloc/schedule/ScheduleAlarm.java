package com.marianhello.bgloc.schedule;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Single exact alarm that wakes {@link ScheduleReceiver} at the next window start or end. */
public final class ScheduleAlarm {
    private static final Logger logger = LoggerFactory.getLogger(ScheduleAlarm.class);
    private static final int REQUEST_CODE = 0x5C4E;

    private ScheduleAlarm() {}

    private static PendingIntent pendingIntent(Context context) {
        Intent intent = new Intent(context, ScheduleReceiver.class);
        intent.setAction(ScheduleReceiver.ACTION_EVALUATE);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M ? PendingIntent.FLAG_IMMUTABLE : 0);
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent, flags);
    }

    /**
     * Schedules the alarm, or cancels it when triggerAtMs is null.
     * @return true when it fires on time (exact); false for an inexact alarm, which Android may
     *     deliver much later (observed: up to an hour), for a cancel, or without an AlarmManager.
     */
    public static boolean scheduleAt(Context context, Long triggerAtMs) {
        if (triggerAtMs == null) {
            cancel(context);
            return false;
        }
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) {
            return false;
        }
        PendingIntent pi = pendingIntent(context);
        boolean canExact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms();
        if (canExact && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            try {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
                return true;
            } catch (SecurityException e) {
                // Exact-alarm access revoked between the check and the call.
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
                return false;
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            // No "Alarms & reminders" access: Android batches the alarm, delivery can be up to
            // an hour late. Callers must not assume the window boundary is met on time.
            logger.warn("Exact alarms unavailable: tracking window alarm is inexact");
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
            return false;
        } else {
            am.setExact(AlarmManager.RTC_WAKEUP, triggerAtMs, pi);
            return true;
        }
    }

    public static void cancel(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am != null) {
            am.cancel(pendingIntent(context));
        }
    }
}
