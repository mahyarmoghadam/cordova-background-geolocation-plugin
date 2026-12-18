package com.marianhello.bgloc.schedule;

import android.app.AlarmManager;
import android.content.Context;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlarmManager;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** sdk 28: no "Alarms & reminders" access exists before Android 12, so alarms are exact. */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class ScheduleAlarmTest {

    @Test
    public void reportsAnExactAlarmBeforeAndroid12() {
        Context context = RuntimeEnvironment.application;
        long at = System.currentTimeMillis() + 60_000L;

        assertTrue(ScheduleAlarm.scheduleAt(context, at));

        ShadowAlarmManager alarms = Shadow.extract(context.getSystemService(Context.ALARM_SERVICE));
        ShadowAlarmManager.ScheduledAlarm alarm = alarms.peekNextScheduledAlarm();
        assertEquals(at, alarm.triggerAtTime);
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.type);
    }

    @Test
    public void aCancelIsNotReportedAsAnExactAlarm() {
        Context context = RuntimeEnvironment.application;
        ScheduleAlarm.scheduleAt(context, System.currentTimeMillis() + 60_000L);

        assertFalse(ScheduleAlarm.scheduleAt(context, null));

        ShadowAlarmManager alarms = Shadow.extract(context.getSystemService(Context.ALARM_SERVICE));
        assertNull(alarms.peekNextScheduledAlarm());
    }
}
