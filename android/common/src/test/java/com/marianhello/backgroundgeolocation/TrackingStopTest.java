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
import com.marianhello.bgloc.schedule.ScheduleEvaluator;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;
import com.marianhello.bgloc.service.CommandId;
import com.marianhello.bgloc.service.LocationServiceImpl;
import com.marianhello.bgloc.service.LocationServiceIntentBuilder;
import com.marianhello.bgloc.sync.NotificationHelper;

import org.junit.Before;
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
import org.robolectric.shadows.ShadowService;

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

    @Before
    public void resetRunningFlag() throws Exception {
        // Static and shared by every service instance: without the reset, test order decides.
        Field running = LocationServiceImpl.class.getDeclaredField("sIsRunning");
        running.setAccessible(true);
        running.set(null, false);
    }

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

    // Regression: the app process was killed right after a Stop, Android restarted the sticky
    // service with a null intent, and start() re-armed tracking and cleared the stop reason.
    @Test
    public void aSystemRestartWhileDisarmedStaysStoppedAndKeepsTheReason() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);

        runCommand(service, null);

        assertStayedStopped(service, TrackingScheduleStore.STOP_REASON_USER);
        assertForegroundObligationAnswered(service);
    }

    @Test
    public void anIntentWithoutACommandWhileDisarmedStaysStopped() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);

        runCommand(service, new Intent(RuntimeEnvironment.application, LocationServiceImpl.class));

        assertStayedStopped(service, TrackingScheduleStore.STOP_REASON_USER);
        assertForegroundObligationAnswered(service);
    }

    @Test
    public void aWindowStartWhileDisarmedStaysStoppedAndKeepsTheReason() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_AUTH);

        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.START_FOREGROUND_SERVICE, ScheduleEvaluator.START_ORIGIN_SCHEDULE)
                .build());

        assertStayedStopped(service, TrackingScheduleStore.STOP_REASON_AUTH);
        assertForegroundObligationAnswered(service);
    }

    // Logout and a plain stop() store no reason; a boot (startOnBoot or not) must still not start.
    @Test
    public void aBootAfterAPlainStopStartsNothing() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);
        TrackingScheduleStore.clearStopReason(service);
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(service,
                "[{\"start\":" + (now - 60_000L) + ",\"end\":" + (now + 3_600_000L) + "}]", 7L);
        Config bootConfig = Config.getDefault();
        bootConfig.setStartOnBoot(true);
        com.marianhello.bgloc.data.DAOFactory.createConfigurationDAO(service).persistConfiguration(bootConfig);
        org.robolectric.shadows.ShadowApplication app = Shadow.extract(RuntimeEnvironment.application);
        while (app.getNextStartedService() != null) { } // drop intents of earlier tests

        new com.marianhello.bgloc.BootCompletedReceiver().onReceive(service,
                new Intent(Intent.ACTION_BOOT_COMPLETED));

        assertNull("no service start", app.getNextStartedService());
        AlarmManager am = (AlarmManager) service.getSystemService(Context.ALARM_SERVICE);
        assertNull("no window alarm", ((ShadowAlarmManager) Shadow.extract(am)).getNextScheduledAlarm());
        assertFalse(TrackingScheduleStore.isArmed(service));
    }

    @Test
    public void aBootWhileArmedInsideAWindowResumesAsAWindowStart() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setArmed(service, true);
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(service,
                "[{\"start\":" + (now - 60_000L) + ",\"end\":" + (now + 3_600_000L) + "}]", 7L);
        org.robolectric.shadows.ShadowApplication app = Shadow.extract(RuntimeEnvironment.application);
        while (app.getNextStartedService() != null) { }

        new com.marianhello.bgloc.BootCompletedReceiver().onReceive(service,
                new Intent(Intent.ACTION_BOOT_COMPLETED));

        Intent started = app.getNextStartedService();
        assertNotNull(started);
        LocationServiceIntentBuilder.Command command = LocationServiceIntentBuilder.getCommand(started);
        assertEquals(CommandId.START_FOREGROUND_SERVICE, command.getId());
        assertEquals(ScheduleEvaluator.START_ORIGIN_SCHEDULE, command.getArgument());
    }

    @Test
    public void aScheduleEvaluationWhileDisarmedNeitherStartsNorSchedulesAnAlarm() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(service,
                "[{\"start\":" + (now - 60_000L) + ",\"end\":" + (now + 3_600_000L) + "}]", 7L);

        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.EVALUATE_SCHEDULE)
                .build());

        assertStayedStopped(service, TrackingScheduleStore.STOP_REASON_USER);
        AlarmManager am = (AlarmManager) service.getSystemService(Context.ALARM_SERVICE);
        assertNull(((ShadowAlarmManager) Shadow.extract(am)).getNextScheduledAlarm());
    }

    @Test
    public void aSystemRestartWhileArmedResumesTheSchedule() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.clearStopReason(service);
        TrackingScheduleStore.setArmed(service, true);

        runCommand(service, null); // no window now: armed standby

        assertTrue(TrackingScheduleStore.isArmed(service));
        assertNull(TrackingScheduleStore.getStopReason(service));
    }

    @Test
    public void anExplicitStartCommandAfterAUserStopArmsAndClearsTheReason() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);

        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.START)
                .build());

        assertTrue(TrackingScheduleStore.isArmed(service));
        assertNull(TrackingScheduleStore.getStopReason(service));
    }

    // Race: the app calls start(), then stop('user'), and the start reaches the service last
    // (permission check or command queue). Seen on the emulator before the stop generation.

    @Test
    public void aStartRequestedBeforeAUserStopIsIgnoredAndKeepsTheReason() throws Exception {
        LocationServiceImpl service = startableService();
        long startRequestedAt = TrackingScheduleStore.stopGeneration(); // 1. start(), delayed
        userStop(service);                                              // 2. stop('user')

        runCommand(service, appStart(CommandId.START, startRequestedAt)); // 3. the late start
        ShadowService shadow = Shadow.extract(service);
        assertEquals("stops itself, only if nothing newer came", 1, shadow.getStopSelfId());
        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.STOP).build());                    // 4. the stop arrives

        // 5. the next app start reads this: disarmed with reason 'user', so it asks first.
        assertFalse(TrackingScheduleStore.isArmed(service));
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
        assertFalse(LocationServiceImpl.isRunning());
    }

    @Test
    public void aLateForegroundStartAfterAUserStopStaysStoppedAndAnswersTheForegroundObligation() throws Exception {
        LocationServiceImpl service = startableService();
        long startRequestedAt = TrackingScheduleStore.stopGeneration();
        userStop(service);

        runCommand(service, appStart(CommandId.START_FOREGROUND_SERVICE, startRequestedAt));

        assertFalse(TrackingScheduleStore.isArmed(service));
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
        assertFalse(LocationServiceImpl.isRunning());
        assertForegroundObligationAnswered(service);
    }

    @Test
    public void aStartRequestedAfterAUserStopArmsAndClearsTheReason() throws Exception {
        LocationServiceImpl service = startableService();
        userStop(service);
        long startRequestedAt = TrackingScheduleStore.stopGeneration(); // the later request wins

        runCommand(service, appStart(CommandId.START, startRequestedAt));

        assertTrue(TrackingScheduleStore.isArmed(service));
        assertNull(TrackingScheduleStore.getStopReason(service));
    }

    @Test
    public void aUserStopAfterAProcessedStartDisarmsAndKeepsTheReason() throws Exception {
        LocationServiceImpl service = startableService();
        runCommand(service, appStart(CommandId.START, TrackingScheduleStore.stopGeneration()));
        assertTrue(TrackingScheduleStore.isArmed(service));

        userStop(service);
        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.STOP).build());

        assertFalse(TrackingScheduleStore.isArmed(service));
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
    }

    @Test
    public void startStopStartQueuedTogetherEndsArmedAndKeepsTheService() throws Exception {
        LocationServiceImpl service = startableService();
        long firstStart = TrackingScheduleStore.stopGeneration();
        userStop(service);
        long secondStart = TrackingScheduleStore.stopGeneration();

        runCommands(service,
                appStart(CommandId.START, firstStart),
                new LocationServiceIntentBuilder(RuntimeEnvironment.application).setCommand(CommandId.STOP).build(),
                appStart(CommandId.START, secondStart));

        ShadowService shadow = Shadow.extract(service);
        // Steps 1 and 2 stop only with their own ids, which Android ignores while start 3 is
        // queued. Start 3 enters standby (no windows) and ends the service with its own id.
        assertEquals("every stop is id-scoped; only start 3 may end the service",
                3, shadow.getStopSelfId());
        assertTrue(TrackingScheduleStore.isArmed(service));
        assertNull(TrackingScheduleStore.getStopReason(service));
    }

    @Test
    public void aStartRequestedBeforeANotificationStopIsIgnoredAndKeepsTheReason() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setArmed(service, true);
        long startRequestedAt = TrackingScheduleStore.stopGeneration(); // app start(), delayed

        service.stopAndDiscardLocations(TrackingScheduleStore.STOP_REASON_USER); // notification Stop
        runCommand(service, appStart(CommandId.START, startRequestedAt));

        assertFalse(TrackingScheduleStore.isArmed(service));
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
        assertFalse(LocationServiceImpl.isRunning());
    }

    @Test
    public void aNotificationStopDisarmsAndStoresTheReasonInOneWriteThatSurvivesAKill() throws Exception {
        LocationServiceImpl service = stoppableService();
        TrackingScheduleStore.save(service, "[]", 7L);
        TrackingScheduleStore.clearStopReason(service);
        TrackingScheduleStore.setArmed(service, true);
        PersistedStopStates states = PersistedStopStates.record(service);

        service.stopAndDiscardLocations(TrackingScheduleStore.STOP_REASON_USER);

        states.assertEveryWriteLeft(PersistedStopStates.state(false, TrackingScheduleStore.STOP_REASON_USER));
    }

    @Test
    public void anAppStartArmsAndClearsTheReasonInOneWriteThatSurvivesAKill() throws Exception {
        LocationServiceImpl service = startableService();
        userStop(service);
        PersistedStopStates states = PersistedStopStates.record(service);

        service.start(); // outside every window: armed standby

        states.assertEveryWriteLeft(PersistedStopStates.state(true, null));
    }

    @Test
    public void aStopForAServiceThatIsNotRunningEndsItAndRemovesTheNotification() throws Exception {
        // Seen on the emulator: the process died after STOP was sent; Android restarted the
        // service, redelivered STOP and kept the old foreground notification on the record.
        LocationServiceImpl service = stoppableService();
        TrackingScheduleStore.setStopReason(service, TrackingScheduleStore.STOP_REASON_USER);
        TrackingScheduleStore.setArmed(service, false);

        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.STOP).build());

        ShadowService shadow = Shadow.extract(service);
        assertTrue("the notification goes", shadow.isForegroundStopped());
        assertEquals("the service ends, unless a newer command came", 1, shadow.getStopSelfId());
        assertFalse(TrackingScheduleStore.isArmed(service));
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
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

    // Regression (emulator, permission grant): commands Android delivered before onDestroy ran
    // on the destroyed instance; clearQueue() threw RejectedExecutionException on the shut-down
    // executor, so the standby skipped the purge, the alarm and the service cleanup.
    @Test
    public void clearQueueOnAShutDownExecutorDeletesUnpostedLocationsInline() {
        LocationDAO dao = Mockito.mock(LocationDAO.class);
        PostLocationTask task = shutDownPostLocationTask(dao);

        task.clearQueue();

        Mockito.verify(dao).deleteUnpostedLocations();
    }

    // A window end: that window's fixes can never be uploaded any more, so they are deleted.
    @Test
    public void standbyAtAWindowEndWithAShutDownExecutorStillReArmsDeletesAndStops() throws Exception {
        LocationServiceImpl service = stoppableService();
        LocationDAO dao = Mockito.mock(LocationDAO.class);
        setField(service, "mPostLocationTask", shutDownPostLocationTask(dao));
        setField(service, "mLocationDAO", dao);
        long nextStart = saveWindowInOneHour(service);

        enterStandby(service);

        assertEquals("re-armed for the next window start", nextStart, nextAlarmAt(service));
        Mockito.verify(dao).deleteUnpostedLocations();
        Mockito.verify(dao).deleteAllLocations();
        ShadowService shadow = Shadow.extract(service);
        assertTrue(shadow.isForegroundStopped());
        assertTrue(shadow.isStoppedBySelf());
    }

    @Test
    public void standbyReArmsAndStopsEvenWhenKeepingTheQueueFails() throws Exception {
        LocationServiceImpl service = stoppableService();
        LocationDAO dao = Mockito.mock(LocationDAO.class);
        Mockito.doThrow(new IllegalStateException("database closed")).when(dao).deleteUnpostedLocations();
        setField(service, "mPostLocationTask", shutDownPostLocationTask(dao));
        setField(service, "mLocationDAO", dao);
        long nextStart = saveWindowInOneHour(service);

        try {
            enterStandby(service);
            org.junit.Assert.fail("the failure must still be reported");
        } catch (java.lang.reflect.InvocationTargetException e) {
            assertTrue(e.getCause() instanceof IllegalStateException);
        }

        assertEquals("re-armed for the next window start", nextStart, nextAlarmAt(service));
        ShadowService shadow = Shadow.extract(service);
        assertTrue(shadow.isForegroundStopped());
        assertTrue(shadow.isStoppedBySelf());
    }

    // A failing delete is logged and retried at the next evaluation or start; it must not cost
    // the wake-up alarm or the stop, and uploads stay bound to the fix's own window anyway.
    @Test
    public void standbyReArmsAndStopsEvenWhenDeletingTheStoredFixesFails() throws Exception {
        LocationServiceImpl service = stoppableService();
        LocationDAO dao = Mockito.mock(LocationDAO.class);
        Mockito.doThrow(new IllegalStateException("database closed")).when(dao).deleteAllLocations();
        org.slf4j.Logger log = Mockito.mock(org.slf4j.Logger.class);
        setField(service, "logger", log);
        setField(service, "mPostLocationTask", shutDownPostLocationTask(dao));
        setField(service, "mLocationDAO", dao);
        long nextStart = saveWindowInOneHour(service);

        enterStandby(service);

        Mockito.verify(log).error(Mockito.eq("Deleting expired stored locations failed"), Mockito.any(Throwable.class));
        assertEquals("re-armed for the next window start", nextStart, nextAlarmAt(service));
        ShadowService shadow = Shadow.extract(service);
        assertTrue(shadow.isForegroundStopped());
        assertTrue(shadow.isStoppedBySelf());
    }

    // The sequence from the emulator log: the first start enters standby while the commands of
    // the permission grant are already queued. stopSelf() (no id) let Android destroy the
    // service under them; stopSelf(startId) leaves them to this instance.
    @Test
    public void standbyLeavesTheServiceToCommandsQueuedAfterIt() throws Exception {
        LocationServiceImpl service = startableService();
        long generation = TrackingScheduleStore.stopGeneration();

        runCommands(service,
                appStart(CommandId.START_FOREGROUND_SERVICE, generation),
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.STOP_HEADLESS_TASK).build());

        ShadowService shadow = Shadow.extract(service);
        assertEquals("stopSelf(1), which Android ignores because command 2 is queued",
                1, shadow.getStopSelfId());
        assertForegroundObligationAnswered(service);
        assertTrue(TrackingScheduleStore.isArmed(service));
    }

    // A command delivered before onDestroy must not run on the destroyed instance (shut-down
    // executor, no provider, shared static state): a new instance gets it.
    @Test
    public void aCommandQueuedBeforeOnDestroyGoesToANewInstance() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);
        long startAfterTheStop = TrackingScheduleStore.stopGeneration();
        destroy(service);
        org.robolectric.shadows.ShadowApplication app = Shadow.extract(RuntimeEnvironment.application);
        app.clearStartedServices();

        runCommand(service, appStart(CommandId.START, startAfterTheStop));

        assertFalse("the dead instance must not arm", TrackingScheduleStore.isArmed(service));
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, TrackingScheduleStore.getStopReason(service));
        Intent redelivered = app.getNextStartedService();
        assertNotNull("handed to a new instance", redelivered);
        assertEquals(CommandId.START, LocationServiceIntentBuilder.getCommand(redelivered).getId());
    }

    // ---- Unsent location retention (stale schedule after a forward clock jump) ----

    private static final long DAY = 24L * 3_600_000L;

    // An overdue window-end alarm evaluated against an expired list (the emulator case: clock
    // moved months past the last pushed window). The stored fixes are older than 24 hours, so
    // they are deleted. Native stays armed and the app's next windows push starts tracking again.
    @Test
    public void anOverdueAlarmOnAnExpiredListDeletesTheEndedWindowsFixesAndAJsPushResumes() throws Exception {
        LocationServiceImpl service = startableService();
        LocationDAO dao = realDao(service);
        PostLocationTask post = idlePostTask(dao);
        setField(service, "mLocationDAO", dao);
        setField(service, "mPostLocationTask", post);
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(service, windowJson(now - 100 * DAY, now - 100 * DAY + 8 * 3_600_000L), 7L);
        TrackingScheduleStore.setArmed(service, true);
        storeFix(dao, now - 100 * DAY + 3_600_000L, false); // queued, not posted yet
        storeFix(dao, now - 100 * DAY + 3_700_000L, true);  // post failed earlier
        setRunning(true);
        org.robolectric.shadows.ShadowApplication app = Shadow.extract(RuntimeEnvironment.application);
        app.clearStartedServices();

        new com.marianhello.bgloc.schedule.ScheduleReceiver().onReceive(service,
                new Intent(com.marianhello.bgloc.schedule.ScheduleReceiver.ACTION_EVALUATE));
        Intent evaluate = app.getNextStartedService();
        assertEquals(CommandId.EVALUATE_SCHEDULE, LocationServiceIntentBuilder.getCommand(evaluate).getId());
        runCommand(service, evaluate);
        post.shutdown(5); // let the queued clearQueue() finish

        assertFalse("standby", LocationServiceImpl.isRunning());
        assertTrue("stays armed", TrackingScheduleStore.isArmed(service));
        assertEquals("nothing of the ended window waits for an upload", 0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertEquals(0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.POST_PENDING));

        ScheduleEvaluator.saveWindows(service, windowJson(now - 3_600_000L, now + 3_600_000L), 7L, dao);
        ScheduleEvaluator.evaluate(service, true);

        Intent resume = app.getNextStartedService();
        assertNotNull("the new windows start tracking", resume);
        assertEquals(CommandId.START_FOREGROUND_SERVICE, LocationServiceIntentBuilder.getCommand(resume).getId());
        assertEquals(ScheduleEvaluator.START_ORIGIN_SCHEDULE, LocationServiceIntentBuilder.getCommand(resume).getArgument());
    }

    // The requirement: a workday's fixes are never uploaded the next day. At a window end
    // everything unsent is deleted.
    @Test
    public void aWindowEndDeletesThatWindowsUnsentFixes() throws Exception {
        LocationServiceImpl service = startableService();
        LocationDAO dao = realDao(service);
        PostLocationTask post = idlePostTask(dao);
        setField(service, "mLocationDAO", dao);
        setField(service, "mPostLocationTask", post);
        long now = System.currentTimeMillis();
        long nextStart = now + DAY;
        TrackingScheduleStore.save(service, "[" + windowObject(now - 3_600_000L, now - 1_000L) + ","
                + windowObject(nextStart, nextStart + 3_600_000L) + "]", 7L);
        TrackingScheduleStore.setArmed(service, true);
        storeFix(dao, now - 60_000L, true);
        storeFix(dao, now - 30_000L, true);
        storeFix(dao, now - 10_000L, false);
        setRunning(true);

        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.EVALUATE_SCHEDULE).build());
        post.shutdown(5);

        assertFalse(LocationServiceImpl.isRunning());
        assertEquals(nextStart, nextAlarmAt(service));
        assertEquals(0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertEquals(0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.POST_PENDING));
    }

    // An accidental stop inside an open window (a refused scheduled start, a stray standby) must
    // not cost that window's fixes; only what was taken before the window opened goes.
    @Test
    public void aStandbyInsideAnOpenWindowKeepsThatWindowsFixes() throws Exception {
        LocationServiceImpl service = stoppableService();
        LocationDAO dao = realDao(service);
        setField(service, "mLocationDAO", dao);
        setField(service, "mPostLocationTask", idlePostTask(dao));
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(service, windowJson(now - 3_600_000L, now + 3_600_000L), 7L);
        storeFix(dao, now - 2 * 3_600_000L, true); // before the window opened
        storeFix(dao, now - 1_800_000L, true);
        storeFix(dao, now - 60_000L, true);

        enterStandby(service);

        assertEquals(2, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertEquals(1, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.DELETED));
    }

    // ---- stale schedule: fixes are held until the app confirms the schedule ----

    /** The evaluation as the service runs it (the receiver's own path needs the content provider). */
    private static void evaluateInService(LocationServiceImpl service) throws Exception {
        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.EVALUATE_SCHEDULE).build());
    }

    /** Expired list (ended an hour ago), two recent fixes, then the stale alarm's evaluation. */
    private LocationDAO standbyOnAnExpiredList(LocationServiceImpl service, long now) throws Exception {
        LocationDAO dao = realDao(service);
        PostLocationTask post = idlePostTask(dao);
        setField(service, "mLocationDAO", dao);
        setField(service, "mPostLocationTask", post);
        TrackingScheduleStore.save(service, windowJson(now - 9 * 3_600_000L, now - 3_600_000L), 7L);
        TrackingScheduleStore.setArmed(service, true);
        storeFix(dao, now - 2 * 3_600_000L, true);
        storeFix(dao, now - 5_400_000L, true);
        setRunning(true);
        runCommand(service, new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(CommandId.EVALUATE_SCHEDULE).build());
        post.shutdown(5);
        assertFalse("standby", LocationServiceImpl.isRunning());
        return dao;
    }

    @Test
    public void aStaleAlarmOnAnExpiredListHoldsTheFixesAndUploadsNothing() throws Exception {
        LocationServiceImpl service = startableService();
        long now = System.currentTimeMillis();

        LocationDAO dao = standbyOnAnExpiredList(service, now);

        assertEquals("held", 2, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertFalse("not uploadable", TrackingScheduleStore.isUploadAllowed(service, System.currentTimeMillis()));
        assertEquals("wakes up when the oldest held fix is 24 hours old",
                now - 2 * 3_600_000L + DAY + 1L, nextAlarmAt(service));
    }

    @Test
    public void onceTheAppConfirmsTheWindowEndedTheHeldFixesAreDeleted() throws Exception {
        LocationServiceImpl service = startableService();
        long now = System.currentTimeMillis();
        LocationDAO dao = standbyOnAnExpiredList(service, now);

        ScheduleEvaluator.saveWindows(service, windowJson(now + DAY, now + DAY + 3_600_000L), 7L, dao);
        evaluateInService(service);

        assertEquals(0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertEquals(now + DAY, nextAlarmAt(service));
    }

    @Test
    public void aFreshPushInsideAWindowKeepsOnlyThatWindowsHeldFixes() throws Exception {
        LocationServiceImpl service = startableService();
        long now = System.currentTimeMillis();
        LocationDAO dao = standbyOnAnExpiredList(service, now);
        // The window really opened 100 minutes ago: one held fix is older than that.
        ScheduleEvaluator.saveWindows(service, windowJson(now - 6_000_000L, now + 3_600_000L), 7L, dao);
        // The retention pass of the start that follows the push (the restart itself:
        // anOverdueAlarmOnAnExpiredList...AJsPushResumes).
        com.marianhello.bgloc.schedule.LocationRetention.purge(dao, TrackingScheduleStore.load(service), System.currentTimeMillis());

        assertEquals("the fix from before this window is gone", 1,
                countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
    }

    @Test
    public void anotherUsersPushDeletesTheHeldFixes() throws Exception {
        LocationServiceImpl service = startableService();
        long now = System.currentTimeMillis();
        LocationDAO dao = standbyOnAnExpiredList(service, now);

        ScheduleEvaluator.saveWindows(service, windowJson(now - 3 * 3_600_000L, now + 3_600_000L), 8L, dao);

        assertEquals(0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
    }

    // The app is never opened: held fixes still go at 24 hours, and then no alarm stays armed.
    @Test
    public void heldFixesAreDeletedAt24HoursAndTheSweepAlarmEndsWithThem() throws Exception {
        LocationServiceImpl service = startableService();
        LocationDAO dao = realDao(service);
        setField(service, "mLocationDAO", dao);
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(service, windowJson(now - 40 * 3_600_000L, now - 22 * 3_600_000L), 7L);
        TrackingScheduleStore.setArmed(service, true);
        storeFix(dao, now - 25 * 3_600_000L, true);
        long younger = now - 23 * 3_600_000L;
        long youngerId = storeFix(dao, younger, true);
        setRunning(false);

        evaluateInService(service);

        assertEquals(1, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertEquals(younger + DAY + 1L, nextAlarmAt(service));

        dao.deleteLocationById(youngerId); // what the sweep does an hour later
        evaluateInService(service);

        ShadowAlarmManager alarms = Shadow.extract(service.getSystemService(Context.ALARM_SERVICE));
        org.junit.Assert.assertNull("nothing held, no alarm", alarms.peekNextScheduledAlarm());
    }

    // Privacy: unsent fixes of a previous user (session expired, someone else logged in) must
    // never be uploaded with the new user's session.
    @Test
    public void windowsOfAnotherUserPurgeTheStoredFixesButTheSameUsersKeepThem() throws Exception {
        LocationServiceImpl service = startableService();
        LocationDAO dao = realDao(service);
        long now = System.currentTimeMillis();
        ScheduleEvaluator.saveWindows(service, windowJson(now + DAY, now + DAY + 3_600_000L), 7L, dao);
        storeFix(dao, now - 60_000L, true);

        ScheduleEvaluator.saveWindows(service, windowJson(now + 2 * DAY, now + 2 * DAY + 3_600_000L), 7L, dao);
        assertEquals("same user: kept", 1, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));

        ScheduleEvaluator.saveWindows(service, windowJson(now + DAY, now + DAY + 3_600_000L), 8L, dao);
        assertEquals("other user: purged", 0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
        assertEquals(Long.valueOf(8L), TrackingScheduleStore.getOwner(service));
    }

    // ---- upload gate: an open window AND armed tracking (consent, no user Stop) ----

    @Test
    public void uploadsNeedAnOpenWindowAndArmedTracking() throws Exception {
        Context context = RuntimeEnvironment.application;
        long now = System.currentTimeMillis();
        TrackingScheduleStore.save(context, windowJson(now - 3_600_000L, now + 3_600_000L), 7L);

        TrackingScheduleStore.setArmed(context, true);
        assertTrue("armed, inside a window", TrackingScheduleStore.isUploadAllowed(context, now));

        TrackingScheduleStore.setArmed(context, false);
        assertFalse("user Stop, mode off or logout: never upload, even inside a window",
                TrackingScheduleStore.isUploadAllowed(context, now));

        TrackingScheduleStore.setArmed(context, true);
        assertFalse("armed, after the window", TrackingScheduleStore.isUploadAllowed(context, now + 2 * 3_600_000L));
        assertFalse("armed, expired window list (clock jump)",
                TrackingScheduleStore.isUploadAllowed(context, now + 100 * DAY));
    }

    // ---- stopSelf(startId) in evaluateSchedule() ----

    // stopSelf() (no id) let Android destroy the service under a command queued behind the
    // evaluation; with a startForegroundService() queued, that is a "did not call
    // startForeground()" crash.
    @Test
    public void anEvaluationWhileDisarmedLeavesTheServiceToACommandQueuedBehindIt() throws Exception {
        LocationServiceImpl service = disarmedAfter(TrackingScheduleStore.STOP_REASON_USER);

        runCommands(service,
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.EVALUATE_SCHEDULE).build(),
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.STOP_HEADLESS_TASK).build());

        ShadowService shadow = Shadow.extract(service);
        assertEquals("stopSelf(1), which Android ignores because command 2 is queued",
                1, shadow.getStopSelfId());
    }

    @Test
    public void anEvaluationOutsideAWindowLeavesTheServiceToACommandQueuedBehindIt() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setArmed(service, true);
        long nextStart = saveWindowInOneHour(service);

        runCommands(service,
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.EVALUATE_SCHEDULE).build(),
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.STOP_HEADLESS_TASK).build());

        ShadowService shadow = Shadow.extract(service);
        assertEquals(1, shadow.getStopSelfId());
        assertEquals(nextStart, nextAlarmAt(service));
    }

    @Test
    public void aScheduledStartQueuedBehindAnEvaluationOutsideAWindowStillAnswersStartForeground() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setArmed(service, true);
        long nextStart = saveWindowInOneHour(service);

        runCommands(service,
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.EVALUATE_SCHEDULE).build(),
                new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                        .setCommand(CommandId.START_FOREGROUND_SERVICE, ScheduleEvaluator.START_ORIGIN_SCHEDULE).build());

        assertForegroundObligationAnswered(service);
        ShadowService shadow = Shadow.extract(service);
        assertEquals("the queued start ends the service with its own id", 2, shadow.getStopSelfId());
        assertTrue(TrackingScheduleStore.isArmed(service));
        assertEquals(nextStart, nextAlarmAt(service));
    }

    // ---- window-end check when the alarm may be late (inexact) ----

    @Test
    public void theWindowEndCheckEntersStandbyOnceTheWindowIsOver() throws Exception {
        LocationServiceImpl service = startableService();
        LocationDAO dao = realDao(service);
        PostLocationTask post = idlePostTask(dao);
        setField(service, "mLocationDAO", dao);
        setField(service, "mPostLocationTask", post);
        TrackingScheduleStore.setArmed(service, true);
        long nextStart = saveWindowInOneHour(service);
        storeFix(dao, System.currentTimeMillis() - 60_000L, true);
        setRunning(true);
        Field check = LocationServiceImpl.class.getDeclaredField("mWindowEndCheck");
        check.setAccessible(true);

        ((Runnable) check.get(service)).run();
        post.shutdown(5);

        assertFalse(LocationServiceImpl.isRunning());
        assertEquals(nextStart, nextAlarmAt(service));
        assertEquals("the ended window's fix is deleted", 0, countWithStatus(dao, com.marianhello.bgloc.data.BackgroundLocation.SYNC_PENDING));
    }

    @Test
    public void theWindowEndCheckDoesNothingOnceTheServiceStopped() throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setArmed(service, true);
        saveWindowInOneHour(service);
        Field check = LocationServiceImpl.class.getDeclaredField("mWindowEndCheck");
        check.setAccessible(true);

        ((Runnable) check.get(service)).run();

        ShadowService shadow = Shadow.extract(service);
        assertFalse("no evaluation, no stop", shadow.isStoppedBySelf());
    }

    private static LocationDAO realDao(Context context) {
        LocationDAO dao = new com.marianhello.bgloc.data.sqlite.SQLiteLocationDAO(
                new com.marianhello.bgloc.data.sqlite.SQLiteOpenHelper(context).getWritableDatabase());
        dao.deleteAllLocations();
        return dao;
    }

    /** No url: never uploads, so the rows only change through the service. */
    private static PostLocationTask idlePostTask(LocationDAO dao) {
        PostLocationTask task = new PostLocationTask(dao,
                Mockito.mock(PostLocationTask.PostLocationTaskListener.class),
                Mockito.mock(com.marianhello.bgloc.ConnectivityListener.class));
        task.setConfig(Config.getDefault());
        return task;
    }

    private static long storeFix(LocationDAO dao, long time, boolean postFailed) {
        com.marianhello.bgloc.data.BackgroundLocation fix = new com.marianhello.bgloc.data.BackgroundLocation();
        fix.setTime(time);
        fix.setLatitude(52.52);
        fix.setLongitude(13.40);
        long id = dao.persistLocation(fix);
        if (postFailed) {
            dao.updateLocationForSync(id);
        }
        return id;
    }

    private static int countWithStatus(LocationDAO dao, int status) {
        int count = 0;
        for (com.marianhello.bgloc.data.BackgroundLocation stored : dao.getAllLocations()) {
            if (stored.getStatus() == status) {
                count++;
            }
        }
        return count;
    }

    private static String windowObject(long start, long end) {
        return "{\"start\":" + start + ",\"end\":" + end + "}";
    }

    private static String windowJson(long start, long end) {
        return "[" + windowObject(start, end) + "]";
    }

    private static void setRunning(boolean running) throws Exception {
        Field field = LocationServiceImpl.class.getDeclaredField("sIsRunning");
        field.setAccessible(true);
        field.set(null, running);
    }

    private static PostLocationTask shutDownPostLocationTask(LocationDAO dao) {
        PostLocationTask task = new PostLocationTask(dao,
                Mockito.mock(PostLocationTask.PostLocationTaskListener.class),
                Mockito.mock(com.marianhello.bgloc.ConnectivityListener.class));
        task.shutdown(0); // what onDestroy() does
        return task;
    }

    private static long saveWindowInOneHour(Context context) throws org.json.JSONException {
        long start = System.currentTimeMillis() + 3_600_000L;
        TrackingScheduleStore.save(context,
                "[{\"start\":" + start + ",\"end\":" + (start + 3_600_000L) + "}]", 7L);
        return start;
    }

    private static void enterStandby(LocationServiceImpl service) throws Exception {
        Method enterStandby = LocationServiceImpl.class.getDeclaredMethod("enterStandby",
                com.marianhello.bgloc.schedule.TrackingSchedule.class);
        enterStandby.setAccessible(true);
        enterStandby.invoke(service, TrackingScheduleStore.load(service));
    }

    private static long nextAlarmAt(Context context) {
        ShadowAlarmManager alarms = Shadow.extract(context.getSystemService(Context.ALARM_SERVICE));
        ShadowAlarmManager.ScheduledAlarm alarm = alarms.peekNextScheduledAlarm();
        assertNotNull("an alarm is scheduled", alarm);
        return alarm.triggerAtTime;
    }

    /** onDestroy() as Android calls it; the receiver is registered in onCreate(), which tests skip. */
    private static void destroy(LocationServiceImpl service) throws Exception {
        Field receiver = LocationServiceImpl.class.getDeclaredField("connectivityChangeReceiver");
        receiver.setAccessible(true);
        service.registerReceiver((android.content.BroadcastReceiver) receiver.get(service),
                new android.content.IntentFilter(android.net.ConnectivityManager.CONNECTIVITY_ACTION));
        service.onDestroy();
    }

    /** What BackgroundGeolocationFacade.stop("user") persists before it sends STOP. */
    /** What the Cordova plugin does for stop('user') before the STOP intent reaches the service. */
    private static void userStop(Context context) {
        TrackingScheduleStore.newStopGeneration();
        TrackingScheduleStore.disarmWithStopReason(context, TrackingScheduleStore.STOP_REASON_USER);
    }

    /** What LocationServiceProxy.start(stopGeneration) sends for the app's own start. */
    private static Intent appStart(int command, long stopGeneration) {
        return new LocationServiceIntentBuilder(RuntimeEnvironment.application)
                .setCommand(command, String.valueOf(stopGeneration))
                .build();
    }

    /** Delivers all intents before the handler runs any, like a busy service; startIds 1..n. */
    private static void runCommands(LocationServiceImpl service, Intent... intents) throws Exception {
        HandlerThread thread = new HandlerThread("TrackingStopTest.Queue");
        thread.start();
        try {
            Handler handler = new Handler(thread.getLooper());
            final CountDownLatch gate = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override
                public void run() {
                    try { gate.await(5, TimeUnit.SECONDS); } catch (InterruptedException e) { throw new AssertionError(e); }
                }
            });
            setField(service, "mServiceHandler", handler);
            for (int i = 0; i < intents.length; i++) {
                service.onStartCommand(intents[i], 0, i + 1);
            }
            gate.countDown();
            final CountDownLatch done = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override
                public void run() {
                    done.countDown();
                }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            thread.quit();
        }
    }

    /** A stopped service: disarmed with the given stop reason, permissions granted. */
    private static LocationServiceImpl disarmedAfter(String reason) throws Exception {
        LocationServiceImpl service = startableService();
        TrackingScheduleStore.setStopReason(service, reason);
        TrackingScheduleStore.setArmed(service, false);
        return service;
    }

    /** Delivers the intent like Android does and waits until the service handler ran it. */
    private static void runCommand(LocationServiceImpl service, Intent intent) throws Exception {
        HandlerThread thread = new HandlerThread("TrackingStopTest.Handler");
        thread.start();
        try {
            Handler handler = new Handler(thread.getLooper());
            setField(service, "mServiceHandler", handler);
            service.onStartCommand(intent, 0, 1);
            final CountDownLatch done = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override
                public void run() {
                    done.countDown();
                }
            });
            assertTrue(done.await(5, TimeUnit.SECONDS));
        } finally {
            thread.quit();
        }
    }

    private static void assertStayedStopped(LocationServiceImpl service, String reason) {
        assertFalse("must stay disarmed", TrackingScheduleStore.isArmed(service));
        assertEquals("the stop reason must survive", reason, TrackingScheduleStore.getStopReason(service));
        assertFalse("no tracking", LocationServiceImpl.isRunning());
        ShadowService shadow = Shadow.extract(service);
        assertTrue("the service stops itself", shadow.isStoppedBySelf());
    }

    /** Started with startForegroundService(): startForeground() ran, then the notification went. */
    private static void assertForegroundObligationAnswered(LocationServiceImpl service) {
        ShadowService shadow = Shadow.extract(service);
        // 1 = LocationServiceImpl.NOTIFICATION_ID (private)
        assertEquals("startForeground() answered", 1, shadow.getLastForegroundNotificationId());
        assertTrue("and was removed at once", shadow.isForegroundStopped());
        assertTrue(shadow.getNotificationShouldRemoved());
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
