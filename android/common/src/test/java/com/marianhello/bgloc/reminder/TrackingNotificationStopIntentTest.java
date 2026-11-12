package com.marianhello.bgloc.reminder;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.assertNotNull;

@RunWith(RobolectricTestRunner.class)
// sdk 28: Robolectric skips sdk 29+ on Java 8, the JDK this legacy Gradle runs on.
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class TrackingNotificationStopIntentTest {

    @Test
    public void trackingNotificationStopSurvivesARebuiltReminder() {
        Context context = RuntimeEnvironment.application;
        assertNotNull(ReminderHelper.trackingNotificationStopIntent(context));
        // What buildReminderNotification does for its Stop action (request code 1).
        Intent stop = new Intent(context, ReminderReceiver.class).setAction(ReminderHelper.ACTION_STOP);
        PendingIntent.getBroadcast(context, 1, stop,
                PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        assertNotNull(PendingIntent.getBroadcast(context, 4, stop,
                PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE));
    }
}
