package com.marianhello.backgroundgeolocation;

import android.app.AlarmManager;
import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;

import com.marianhello.bgloc.Config;
import com.marianhello.bgloc.PostLocationTask;
import com.marianhello.bgloc.data.LocationDAO;
import com.marianhello.bgloc.reminder.ReminderHelper;
import com.marianhello.bgloc.reminder.ReminderReceiver;
import com.marianhello.bgloc.schedule.ScheduleAlarm;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;
import com.marianhello.bgloc.service.CommandId;
import com.marianhello.bgloc.service.LocationServiceImpl;
import com.marianhello.bgloc.service.LocationServiceIntentBuilder;
import com.marianhello.bgloc.sync.NotificationHelper;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowAlarmManager;
import org.robolectric.shadows.ShadowPendingIntent;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The user/session stop: notification Stop, reminder Stop and repeated 401s share one path. */
@RunWith(RobolectricTestRunner.class)
// sdk 28: Robolectric skips sdk 29+ on Java 8, the JDK this legacy Gradle runs on.
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class TrackingStopTest {

    @Test
    public void stopAndDiscardDropsQueuedLocationsThenDisarmsAndCancelsTheAlarm() throws Exception {
        LocationServiceImpl service = Robolectric.buildService(LocationServiceImpl.class).get();
        PostLocationTask postTask = Mockito.mock(PostLocationTask.class);
        LocationDAO dao = Mockito.mock(LocationDAO.class);
        setField(service, "logger", Mockito.mock(org.slf4j.Logger.class));
        setField(service, "mPostLocationTask", postTask);
        setField(service, "mLocationDAO", dao);

        TrackingScheduleStore.setArmed(service, true);
        ScheduleAlarm.scheduleAt(service, System.currentTimeMillis() + 60_000L);
        AlarmManager am = (AlarmManager) service.getSystemService(Context.ALARM_SERVICE);
        ShadowAlarmManager alarms = Shadow.extract(am);
        assertNotNull(alarms.getNextScheduledAlarm());

        service.stopAndDiscardLocations(TrackingScheduleStore.STOP_REASON_USER);

        InOrder order = Mockito.inOrder(postTask, dao);
        order.verify(postTask).clearQueue();
        order.verify(dao).deleteAllLocations();
        assertFalse(TrackingScheduleStore.isArmed(service));
        assertNull(alarms.getNextScheduledAlarm());
    }

    @Test
    public void stopAndDiscardCommandRunsOnTheServiceHandler() throws Exception {
        RecordingService service = new RecordingService();
        HandlerThread thread = new HandlerThread("TrackingStopTest.Handler");
        thread.start();
        try {
            setField(service, "logger", Mockito.mock(org.slf4j.Logger.class));
            setField(service, "mServiceHandler", new Handler(thread.getLooper()));
            Intent intent = new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                    .setCommand(CommandId.STOP_AND_DISCARD_LOCATIONS, TrackingScheduleStore.STOP_REASON_USER)
                    .build();

            service.onStartCommand(intent, 0, 1);

            assertTrue(service.stopAndDiscard.await(5, TimeUnit.SECONDS));
            assertEquals(TrackingScheduleStore.STOP_REASON_USER, service.reason);
            assertFalse(service.plainStopCalled);
        } finally {
            thread.quit();
        }
    }

    @Test
    public void repeatedAuthorizationFailuresUseTheSameStop() throws Exception {
        RecordingService service = new RecordingService();
        HandlerThread thread = new HandlerThread("TrackingStopTest.Handler");
        thread.start();
        try {
            setField(service, "logger", Mockito.mock(org.slf4j.Logger.class));
            setField(service, "mServiceHandler", new Handler(thread.getLooper()));

            service.handleRepeatedHttpAuthorizationFailures();

            assertTrue(service.stopAndDiscard.await(5, TimeUnit.SECONDS));
            assertEquals(TrackingScheduleStore.STOP_REASON_AUTH, service.reason);
        } finally {
            thread.quit();
        }
    }

    @Test
    public void trackingNotificationHasAStopActionRoutedToTheReminderStop() {
        Context context = RuntimeEnvironment.application;
        Notification notification = new NotificationHelper.NotificationFactory(context)
                .getNotification("Title", "Text", null, null, null, "Beenden");

        assertNotNull(notification.actions);
        assertEquals(1, notification.actions.length);
        assertEquals("Beenden", notification.actions[0].title.toString());
        ShadowPendingIntent stop = Shadow.extract(notification.actions[0].actionIntent);
        Intent saved = stop.getSavedIntent();
        assertEquals(ReminderHelper.ACTION_STOP, saved.getAction());
        assertEquals(ReminderReceiver.class.getName(), saved.getComponent().getClassName());
        assertTrue(stop.isBroadcastIntent());
    }

    @Test
    public void stopLabelFallsBackToStop() {
        assertEquals("Stop", ReminderHelper.resolveStopLabel(null));
        assertEquals("Stop", ReminderHelper.resolveStopLabel(Config.getDefault()));
        Config config = Config.getDefault();
        config.setStillTrackingReminderStopLabel("Beenden");
        assertEquals("Beenden", ReminderHelper.resolveStopLabel(config));
    }

    @Test
    public void stopAndDiscardPersistsTheReasonWithTheWindowsOwner() throws Exception {
        LocationServiceImpl service = stoppableService();
        TrackingScheduleStore.save(service, "[]", 7L);

        service.stopAndDiscardLocations(TrackingScheduleStore.STOP_REASON_USER);

        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
        assertEquals(Long.valueOf(7L), TrackingScheduleStore.getStopOwner(service));
    }

    @Test
    public void aPlainStopDoesNotStoreAReason() throws Exception {
        LocationServiceImpl service = stoppableService();
        TrackingScheduleStore.clearStopReason(service);

        service.stop();

        assertNull(TrackingScheduleStore.getStopReason(service));
    }

    @Test
    public void standbyAtAWindowEndDoesNotStoreAReason() throws Exception {
        LocationServiceImpl service = stoppableService();
        TrackingScheduleStore.clearStopReason(service);
        TrackingScheduleStore.save(service, "[]", 7L);
        Method enterStandby = LocationServiceImpl.class.getDeclaredMethod("enterStandby",
                com.marianhello.bgloc.schedule.TrackingSchedule.class);
        enterStandby.setAccessible(true);

        enterStandby.invoke(service, TrackingScheduleStore.load(service));

        assertNull(TrackingScheduleStore.getStopReason(service));
    }

    @Test
    public void anAppStartClearsTheStopReason() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setStopReason(service, TrackingScheduleStore.STOP_REASON_USER);

        service.start(); // outside every window: armed standby

        assertNull(TrackingScheduleStore.getStopReason(service));
        assertTrue(TrackingScheduleStore.isArmed(service));
    }

    @Test
    public void aScheduleAlarmStartClearsTheStopReason() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setStopReason(service, TrackingScheduleStore.STOP_REASON_AUTH);
        HandlerThread thread = new HandlerThread("TrackingStopTest.Handler");
        thread.start();
        try {
            setField(service, "mServiceHandler", new Handler(thread.getLooper()));
            Intent intent = new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                    .setCommand(CommandId.START_FOREGROUND_SERVICE,
                            com.marianhello.bgloc.schedule.ScheduleEvaluator.START_ORIGIN_SCHEDULE)
                    .build();

            service.onStartCommand(intent, 0, 1);
            Handler handler = new Handler(thread.getLooper());
            final CountDownLatch done = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override
                public void run() {
                    done.countDown();
                }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));

            assertNull(TrackingScheduleStore.getStopReason(service));
        } finally {
            thread.quit();
        }
    }

    @Test
    public void clearIfOwnerOnlyClearsTheGivenOwnersReason() {
        Context context = RuntimeEnvironment.application;
        try { TrackingScheduleStore.save(context, "[]", 2L); } catch (org.json.JSONException e) { throw new AssertionError(e); }
        TrackingScheduleStore.setStopReason(context, TrackingScheduleStore.STOP_REASON_USER);

        assertFalse(TrackingScheduleStore.clearStopReasonIfOwner(context, 1L)); // stale call for A
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(context));
        assertTrue(TrackingScheduleStore.clearStopReasonIfOwner(context, 2L));
        assertNull(TrackingScheduleStore.getStopReason(context));
        assertNull(TrackingScheduleStore.getStopOwner(context));
    }

    private static LocationServiceImpl stoppableService() throws Exception {
        LocationServiceImpl service = Robolectric.buildService(LocationServiceImpl.class).get();
        setField(service, "logger", Mockito.mock(org.slf4j.Logger.class));
        setField(service, "mPostLocationTask", Mockito.mock(PostLocationTask.class));
        setField(service, "mLocationDAO", Mockito.mock(LocationDAO.class));
        return service;
    }

    /** Permissions granted, empty windows: start() arms and enters standby without a provider. */
    private static LocationServiceImpl startableService() throws Exception {
        LocationServiceImpl service = stoppableService();
        ((org.robolectric.shadows.ShadowApplication) Shadow.extract(RuntimeEnvironment.application)).grantPermissions(
                android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION);
        setField(service, "mConfig", Config.getDefault());
        TrackingScheduleStore.save(service, "[]", 7L);
        return service;
    }

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = LocationServiceImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static class RecordingService extends LocationServiceImpl {
        private final CountDownLatch stopAndDiscard = new CountDownLatch(1);
        private boolean plainStopCalled;
        private String reason;

        @Override
        public synchronized void stopAndDiscardLocations(String reason) {
            this.reason = reason;
            stopAndDiscard.countDown();
        }

        @Override
        public synchronized void stop() {
            plainStopCalled = true;
        }
    }
}
