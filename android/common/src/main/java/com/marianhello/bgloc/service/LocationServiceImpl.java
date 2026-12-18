/*
According to apache license

This is fork of christocracy cordova-plugin-background-geolocation plugin
https://github.com/christocracy/cordova-plugin-background-geolocation

This is a new class
*/

package com.marianhello.bgloc.service;

import android.accounts.Account;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Process;
import androidx.annotation.Nullable;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.marianhello.bgloc.BackgroundGeolocationFacade;
import com.marianhello.bgloc.Config;
import com.marianhello.bgloc.ConnectivityListener;
import com.marianhello.bgloc.sync.NotificationHelper;
import com.marianhello.bgloc.reminder.ReminderHelper;
import com.marianhello.bgloc.PluginException;
import com.marianhello.bgloc.PostLocationTask;
import com.marianhello.bgloc.ResourceResolver;
import com.marianhello.bgloc.data.BackgroundActivity;
import com.marianhello.bgloc.data.BackgroundLocation;
import com.marianhello.bgloc.data.ConfigurationDAO;
import com.marianhello.bgloc.data.DAOFactory;
import com.marianhello.bgloc.data.LocationDAO;
import com.marianhello.bgloc.data.LocationTransform;
import com.marianhello.bgloc.headless.AbstractTaskRunner;
import com.marianhello.bgloc.headless.ActivityTask;
import com.marianhello.bgloc.headless.LocationTask;
import com.marianhello.bgloc.headless.StationaryTask;
import com.marianhello.bgloc.headless.Task;
import com.marianhello.bgloc.headless.TaskRunner;
import com.marianhello.bgloc.headless.TaskRunnerFactory;
import com.marianhello.bgloc.provider.LocationProvider;
import com.marianhello.bgloc.provider.LocationProviderFactory;
import com.marianhello.bgloc.provider.ProviderDelegate;
import com.marianhello.bgloc.schedule.LocationRetention;
import com.marianhello.bgloc.schedule.ScheduleAlarm;
import com.marianhello.bgloc.schedule.ScheduleEvaluator;
import com.marianhello.bgloc.schedule.TrackingSchedule;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;
import com.marianhello.bgloc.sync.AccountHelper;
import com.marianhello.bgloc.sync.SyncService;
import com.marianhello.logging.LoggerManager;
import com.marianhello.logging.UncaughtExceptionLogger;

import org.chromium.content.browser.ThreadUtils;
import org.json.JSONException;

import java.util.Locale;

import static com.marianhello.bgloc.service.LocationServiceIntentBuilder.containsCommand;
import static com.marianhello.bgloc.service.LocationServiceIntentBuilder.containsMessage;
import static com.marianhello.bgloc.service.LocationServiceIntentBuilder.getCommand;
import static com.marianhello.bgloc.service.LocationServiceIntentBuilder.getMessage;

public class LocationServiceImpl extends Service implements ProviderDelegate, LocationService {

    public static final String ACTION_BROADCAST = ".broadcast";

    /**
     * CommandId sent by the service to
     * any registered clients with error.
     */
    public static final int MSG_ON_ERROR = 100;

    /**
     * CommandId sent by the service to
     * any registered clients with the new position.
     */
    public static final int MSG_ON_LOCATION = 101;

    /**
     * CommandId sent by the service to
     * any registered clients whenever the devices enters "stationary-mode"
     */
    public static final int MSG_ON_STATIONARY = 102;

    /**
     * CommandId sent by the service to
     * any registered clients with new detected activity.
     */
    public static final int MSG_ON_ACTIVITY = 103;

    public static final int MSG_ON_SERVICE_STARTED = 104;

    public static final int MSG_ON_SERVICE_STOPPED = 105;

    public static final int MSG_ON_ABORT_REQUESTED = 106;

    public static final int MSG_ON_HTTP_AUTHORIZATION = 107;

    /** notification id */
    private static int NOTIFICATION_ID = 1;
    private static final String FOREGROUND_SERVICE_START_NOT_ALLOWED_EXCEPTION =
            "android.app.ForegroundServiceStartNotAllowedException";

    private ResourceResolver mResolver;
    private Config mConfig;
    private LocationProvider mProvider;
    private Account mSyncAccount;

    private org.slf4j.Logger logger;

    private final IBinder mBinder = new LocalBinder();
    private HandlerThread mHandlerThread;
    private Handler mServiceHandler;
    private LocationDAO mLocationDAO;
    private PostLocationTask mPostLocationTask;
    private String mHeadlessTaskRunnerClass;
    private TaskRunner mHeadlessTaskRunner;

    private long mServiceId = -1;
    private static boolean sIsRunning = false;
    private boolean mIsInForeground = false;
    private volatile boolean mStandbyRequested = false;
    /** Set in onDestroy(): handler messages queued before it must not run on this instance. */
    private volatile boolean mDestroyed = false;
    /** Current start was triggered by the schedule/system, not by JS: failures keep it armed. */
    private volatile boolean mScheduleStart = false;
    /**
     * True while a startForegroundService() call (START_FOREGROUND_SERVICE command, boot intent,
     * system restart) has not yet been answered with startForeground(). Only then enterStandby()
     * posts its short-lived notification; plain startService() launches must not flash it.
     */
    private volatile boolean mForegroundStartPending = false;

    private static LocationTransform sLocationTransform;
    private static LocationProviderFactory sLocationProviderFactory;

    private class ServiceHandler extends Handler {
        public ServiceHandler(Looper looper) {
            super(looper);
        }

        @Override
        public void handleMessage(Message msg) {
            super.handleMessage(msg);
        }
    }

    /**
     * When binding to the service, we return an interface to our messenger
     * for sending messages to the service.
     */
    @Override
    public IBinder onBind(Intent intent) {
        logger.debug("Client binds to service");
        return mBinder;
    }

    @Override
    public void onRebind(Intent intent) {
        logger.debug("Client rebinds to service");
        super.onRebind(intent);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        // All clients have unbound with unbindService()
        logger.debug("All clients have been unbound from service");

        return true; // Ensures onRebind() is called when a client re-binds.
    }

    @Override
    public void onCreate() {
        super.onCreate();

        sIsRunning = false;

        UncaughtExceptionLogger.register(this);

        logger = LoggerManager.getLogger(LocationServiceImpl.class);
        logger.info("Creating LocationServiceImpl");

        mServiceId = System.currentTimeMillis();

        // Start up the thread running the service.  Note that we create a
        // separate thread because the service normally runs in the process's
        // main thread, which we don't want to block.  We also make it
        // background priority so CPU-intensive work will not disrupt our UI.
        if (mHandlerThread == null) {
            mHandlerThread = new HandlerThread("LocationServiceImpl.Thread", Process.THREAD_PRIORITY_BACKGROUND);
        }
        mHandlerThread.start();
        // An Android service handler is a handler running on a specific background thread.
        mServiceHandler = new ServiceHandler(mHandlerThread.getLooper());

        mResolver = ResourceResolver.newInstance(this);

        mSyncAccount = AccountHelper.CreateSyncAccount(this, mResolver.getAccountName(),
                mResolver.getAccountType());

        String authority = mResolver.getAuthority();
        ContentResolver.setIsSyncable(mSyncAccount, authority, 1);
        ContentResolver.setSyncAutomatically(mSyncAccount, authority, true);

        mLocationDAO = DAOFactory.createLocationDAO(this);

        mPostLocationTask = new PostLocationTask(mLocationDAO,
                new PostLocationTask.PostLocationTaskListener() {
                    @Override
                    public void onRequestedAbortUpdates() {
                        handleRequestedAbortUpdates();
                    }

                    @Override
                    public void onHttpAuthorizationUpdates() {
                        handleHttpAuthorizationUpdates();
                    }

                    @Override
                    public void onRepeatedHttpAuthorizationFailures() {
                        handleRepeatedHttpAuthorizationFailures();
                    }

                    @Override
                    public void onSyncRequested() {
                        SyncService.sync(mSyncAccount, mResolver.getAuthority(), false);
                    }
                }, new ConnectivityListener() {
            @Override
            public boolean hasConnectivity() {
                return isNetworkAvailable();
            }
        });

        mPostLocationTask.setUploadGuard(new PostLocationTask.UploadGuard() {
            @Override
            public boolean isUploadAllowed() {
                return TrackingScheduleStore.isUploadAllowed(LocationServiceImpl.this, System.currentTimeMillis());
            }

            @Override
            public boolean isUploadable(long fixTimeMs) {
                return LocationRetention.isUploadable(TrackingScheduleStore.load(LocationServiceImpl.this),
                        fixTimeMs, System.currentTimeMillis());
            }
        });

        registerReceiver(connectivityChangeReceiver, new IntentFilter(ConnectivityManager.CONNECTIVITY_ACTION));
        NotificationHelper.registerServiceChannel(this);
    }

    @Override
    public void onDestroy() {
        logger.info("Destroying LocationServiceImpl");
        mDestroyed = true;
        cancelWindowEndCheck();

        // workaround for issue #276
        if (mProvider != null) {
            mProvider.onDestroy();
        }

        if (mHandlerThread != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
                mHandlerThread.quitSafely();
            } else {
                mHandlerThread.quit(); //sorry
            }
        }

        if (mPostLocationTask != null) {
            final PostLocationTask task = mPostLocationTask;
            try {
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            task.shutdown();
                        } catch (Throwable t) {
                            logger.warn("PostLocationTask shutdown failed", t);
                        }
                    }
                }, "PostLocationTask.Shutdown").start();
            } catch (Throwable t) {
                // Fall back to best-effort shutdown without risking ANR.
                logger.warn("Failed to start PostLocationTask shutdown thread", t);
                try {
                    task.shutdown(0);
                } catch (Throwable ignored) {
                    // noop
                }
            }
        }


        unregisterReceiver(connectivityChangeReceiver);

        sIsRunning = false;
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        logger.debug("Task has been removed");
        // workaround for issue #276
        Config config = getConfig();
        if (config.getStopOnTerminate()) {
            logger.info("Stopping self");
            stop();
        } else {
            logger.info("Continue running in background");
        }
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public int onStartCommand(final Intent intent, int flags, final int startId) {
        mServiceHandler.post(new Runnable() {
            @Override
            public void run() {
                if (mDestroyed) {
                    // Delivered before onDestroy (e.g. queued behind a stopSelf()): this
                    // instance's executor and provider are gone. A new instance runs it.
                    redeliver(intent);
                    return;
                }
                mCommandStartId = startId;
                if (intent == null) {
                    // START_STICKY restart after the process died (e.g. killed right after a
                    // Stop). A system start, not a user action: start() resumes only tracking
                    // that is still armed and never re-arms a stopped one.
                    mScheduleStart = true;
                    mForegroundStartPending = true;
                    start();
                    return;
                }

                boolean hasCommand = containsCommand(intent);
                logger.debug(
                    String.format(Locale.US, "Service in [%s] state. cmdId: [%s]. startId: [%d]",
                                sIsRunning ? "STARTED" : "NOT STARTED",
                                hasCommand ? getCommand(intent).getId() : "N/A",
                                startId)
                );

                if (hasCommand) {
                    LocationServiceIntentBuilder.Command cmd = getCommand(intent);
                    processCommand(cmd.getId(), cmd.getArgument());
                } else {
                    // An intent without a command (the OS restarting the service): a system
                    // start, so start() only resumes armed tracking.
                    mScheduleStart = true;
                    mForegroundStartPending = true;
                    startForegroundService();
                }

                if (containsMessage(intent)) {
                    processMessage(getMessage(intent));
                }
            }
        });

        return START_STICKY;
    }

    /** Sends a command that reached a destroyed instance to a new one. */
    private void redeliver(Intent intent) {
        if (intent == null) {
            return; // sticky restart: Android starts a new instance itself
        }
        try {
            boolean foreground = containsCommand(intent)
                    && getCommand(intent).getId() == CommandId.START_FOREGROUND_SERVICE;
            if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                getApplicationContext().startForegroundService(intent);
            } else {
                getApplicationContext().startService(intent);
            }
        } catch (RuntimeException e) {
            // e.g. background start restrictions; the app re-sends on its next start.
            logger.warn("Could not hand a command queued before onDestroy to a new instance", e);
        }
    }

    private void processMessage(String message) {
        // currently we do not process any message
    }

    /** No stop generation: a start from elsewhere, or from an older caller. Never stale. */
    private static final long NO_STOP_GENERATION = -1;
    private long mStartStopGeneration = NO_STOP_GENERATION;
    /** startId of the command being processed. */
    private int mCommandStartId;

    private static long stopGenerationOf(Object arg) {
        if (arg instanceof String) {
            try {
                return Long.parseLong((String) arg);
            } catch (NumberFormatException ignored) {
                // not a generation
            }
        }
        return NO_STOP_GENERATION;
    }

    private void processCommand(int command, Object arg) {
        try {
            switch (command) {
                case CommandId.START:
                    mScheduleStart = false;
                    mStartStopGeneration = stopGenerationOf(arg);
                    start();
                    break;
                case CommandId.START_FOREGROUND_SERVICE:
                    mForegroundStartPending = true;
                    // A window start is a system start; no origin is the app's own start.
                    mScheduleStart = ScheduleEvaluator.START_ORIGIN_SCHEDULE.equals(arg);
                    mStartStopGeneration = mScheduleStart ? NO_STOP_GENERATION : stopGenerationOf(arg);
                    startForegroundService();
                    break;
                case CommandId.STOP:
                    boolean wasRunning = sIsRunning;
                    stop();
                    if (!wasRunning) {
                        // Nothing ran, e.g. STOP redelivered after the process died: Android
                        // restarted the service with the old foreground notification. End both,
                        // unless a newer command (a start) is already queued.
                        stopForeground(true);
                        mIsInForeground = false;
                        stopSelf(mCommandStartId);
                    }
                    break;
                case CommandId.STOP_AND_DISCARD_LOCATIONS:
                    stopAndDiscardLocations(arg instanceof String
                            ? (String) arg : TrackingScheduleStore.STOP_REASON_USER);
                    break;
                case CommandId.CONFIGURE:
                    configure((Config) arg);
                    break;
                case CommandId.STOP_FOREGROUND:
                    stopForeground();
                    break;
                case CommandId.START_FOREGROUND:
                    startForeground();
                    break;
                case CommandId.REGISTER_HEADLESS_TASK:
                    registerHeadlessTask((String) arg);
                    break;
                case CommandId.START_HEADLESS_TASK:
                    startHeadlessTask();
                    break;
                case CommandId.STOP_HEADLESS_TASK:
                    stopHeadlessTask();
                    break;
                case CommandId.EVALUATE_SCHEDULE:
                    evaluateSchedule();
                    break;
            }
        } catch (Exception e) {
            logger.error("processCommand: exception", e);
        }
    }

    @Override
    public synchronized void start() {
        if (sIsRunning) {
            return;
        }

        if (mScheduleStart && !TrackingScheduleStore.isArmed(this)) {
            // Window start, boot or restart after the process died, but tracking was stopped
            // (Stop, logout, session stop): only an explicit app start may arm it again.
            stayStopped("System or schedule start while disarmed");
            return;
        }

        if (!mScheduleStart && mStartStopGeneration != NO_STOP_GENERATION
                && mStartStopGeneration < TrackingScheduleStore.stopGeneration()) {
            // The app asked to start, then to stop, and the start arrived late: the stop wins.
            // Arming here would clear a stop('user') reason and resume without asking.
            ignoreStaleStart();
            return;
        }

        if (!hasRequiredLocationPermissions()) {
            handlePermissionDenied("Location permission missing. Service start aborted.");
            return;
        }

        if (mConfig == null) {
            logger.warn("Attempt to start unconfigured service. Will use stored or default.");
            mConfig = getConfig();
            // TODO: throw JSONException if config cannot be obtained from db
        }

        if (!mScheduleStart) {
            // Only an explicit app start arms tracking and ends an earlier stop. A system start
            // got here armed, so there is no stop reason to clear.
            TrackingScheduleStore.armClearingStopReason(this);
        }
        TrackingSchedule schedule = TrackingScheduleStore.load(this);
        long now = System.currentTimeMillis();
        if (!schedule.isAllowed(now)) {
            enterStandby(schedule);
            return;
        }
        scheduleWindowEnd(schedule.currentWindowEnd(now));

        logger.debug("Will start service with: {}", mConfig.toString());

        mPostLocationTask.setConfig(mConfig);
        mPostLocationTask.clearQueue();
        mPostLocationTask.resetAuthFailures();
        // A new window: what an earlier window (e.g. yesterday) could not send is deleted, not
        // sent late. Then retry this window's unsent fixes (after a restart inside it).
        purgeExpiredLocations(schedule, now);
        mPostLocationTask.flushPending();

        LocationProviderFactory spf = sLocationProviderFactory != null
                ? sLocationProviderFactory : new LocationProviderFactory(this);
        mProvider = spf.getInstance(mConfig.getLocationProvider());
        mProvider.setDelegate(this);
        mProvider.onCreate();
        mProvider.onConfigure(mConfig);

        sIsRunning = true;
        ThreadUtils.runOnUiThreadBlocking(new Runnable() {
            @Override
            public void run() {
                mProvider.onStart();
                if (mConfig.getStartForeground()) {
                    startForeground();
                }
            }
        });

        if (!sIsRunning) {
            return;
        }

        ReminderHelper.schedule(this, mConfig);

        Bundle bundle = new Bundle();
        bundle.putInt("action", MSG_ON_SERVICE_STARTED);
        bundle.putLong("serviceId", mServiceId);
        broadcastMessage(bundle);
    }

    @Override
    public synchronized void startForegroundService() {
        start();
        startForeground();
    }

    @Override
    public synchronized void stop() {
        // Explicit stop (JS stop, reminder "Stop", stopOnTerminate, failed JS-triggered start)
        // disarms the schedule. Schedule-triggered start failures go to standby instead.
        mScheduleStart = false;
        TrackingScheduleStore.setArmed(this, false);
        ScheduleAlarm.cancel(this);

        if (!sIsRunning) {
            return;
        }

        if (mProvider != null) {
            mProvider.onStop();
        }

        stopForeground(true);
        stopSelf();

        ReminderHelper.cancel(this);

        broadcastMessage(MSG_ON_SERVICE_STOPPED);
        sIsRunning = false;
    }

    @Override
    public void startForeground() {
        if (sIsRunning && !mIsInForeground) {
            if (!hasRequiredLocationPermissions()) {
                handlePermissionDenied("Location permission missing. Foreground start aborted.");
                return;
            }
            Config config = getConfig();
            Notification notification = new NotificationHelper.NotificationFactory(this).getNotification(
                    config.getNotificationTitle(),
                    config.getNotificationText(),
                    config.getLargeNotificationIcon(),
                    config.getSmallNotificationIcon(),
                    config.getNotificationIconColor(),
                    ReminderHelper.resolveStopLabel(config));

            try {
                super.startForeground(NOTIFICATION_ID, notification);
                mIsInForeground = true;
                mForegroundStartPending = false;
                if (mProvider != null) {
                    mProvider.onCommand(LocationProvider.CMD_SWITCH_MODE,
                            LocationProvider.FOREGROUND_MODE);
                }
            } catch (SecurityException e) {
                mIsInForeground = false;
                logger.error("Failed to start foreground service", e);
                handlePermissionDenied(e.getMessage());
            } catch (RuntimeException e) {
                handleStartForegroundRuntimeException(e);
            }
        }
    }

    protected void handleStartForegroundRuntimeException(RuntimeException e) {
        mIsInForeground = false;
        if (isForegroundServiceStartNotAllowedException(e)) {
            logger.warn("Foreground service start was not allowed by Android", e);
            stopAfterStartFailure();
            return;
        }
        throw e;
    }

    /**
     * A start/foreground start failed (permission missing, FGS refused).
     * JS-triggered start: stop() and disarm (unchanged behavior).
     * Schedule/system-triggered start: enter standby, keep armed, retry at the next window start.
     *
     * Runs on the service handler thread. When called from another thread (startForeground() runs
     * on the UI thread inside start()'s runOnUiThreadBlocking while the handler thread holds this
     * monitor) it is posted, so it cannot deadlock on the synchronized stop()/enterStandby().
     */
    private void stopAfterStartFailure() {
        Runnable action = new Runnable() {
            @Override
            public void run() {
                try {
                    synchronized (LocationServiceImpl.this) {
                        if (mScheduleStart && TrackingScheduleStore.isArmed(LocationServiceImpl.this)) {
                            logger.warn("Schedule-triggered start failed; standby until next window");
                            enterStandby(TrackingScheduleStore.load(LocationServiceImpl.this));
                        } else {
                            stop();
                        }
                    }
                } catch (RuntimeException e) {
                    logger.error("Handling start failure failed", e);
                }
            }
        };
        Handler handler = mServiceHandler;
        if (handler == null || Looper.myLooper() == handler.getLooper() || !handler.post(action)) {
            action.run();
        }
    }

    protected boolean isForegroundServiceStartNotAllowedException(RuntimeException e) {
        return Build.VERSION.SDK_INT >= 31
                && FOREGROUND_SERVICE_START_NOT_ALLOWED_EXCEPTION.equals(e.getClass().getName());
    }

    @Override
    public synchronized void stopForeground() {
        if (sIsRunning && mIsInForeground) {
            stopForeground(true);
            if (mProvider != null) {
                mProvider.onCommand(LocationProvider.CMD_SWITCH_MODE,
                        LocationProvider.BACKGROUND_MODE);
            }
            mIsInForeground = false;
        }
    }

    /**
     * Outside working hours: stop collecting, delete the fixes that are not kept (see
     * LocationRetention: all of them at a window end; none of the current window when the
     * standby comes inside one; held when the window list has expired), remove the foreground
     * notification and wake up again at the next window start.
     * Does not call stop(): the schedule stays armed. Must run on the service handler thread.
     */
    private synchronized void enterStandby(TrackingSchedule schedule) {
        logger.info("Entering schedule standby");
        // Re-arm first: a failure below must never cost the wake-up at the next window.
        long now = System.currentTimeMillis();
        ScheduleAlarm.scheduleAt(this, schedule.nextWindowStart(now));
        cancelWindowEndCheck();
        try {
            if (sIsRunning && mProvider != null) {
                mProvider.onStop();
            }
            ReminderHelper.cancel(this);
            Long heldExpiry = purgeExpiredLocations(schedule, now);
            mPostLocationTask.clearQueue();
            if (heldExpiry != null) {
                logger.info("Tracking windows expired: stored locations are held until the app confirms the schedule");
                // No next window to wake up for: wake up to delete them at 24 hours.
                ScheduleAlarm.scheduleAt(this, heldExpiry);
            }
        } finally {
            answerPendingForegroundStart();
            stopForeground(true);
            mIsInForeground = false;
            boolean wasRunning = sIsRunning;
            sIsRunning = false;
            // Not stopSelf(): commands queued meanwhile (e.g. the start after a permission
            // grant) would then run on a destroyed instance. A newer command keeps the service.
            stopSelf(mCommandStartId);
            if (wasRunning) {
                broadcastMessage(MSG_ON_SERVICE_STOPPED);
            }
        }
    }

    /**
     * A launch while disarmed: no location updates, no alarm, no stop-reason change.
     * Must run on the service handler thread.
     */
    /**
     * Like stayStopped(), but stopSelf(startId): a newer start already queued (start, stop,
     * start) keeps the service.
     */
    private synchronized void ignoreStaleStart() {
        logger.info("App start requested before a later stop: staying stopped");
        answerPendingForegroundStart();
        stopForeground(true);
        mIsInForeground = false;
        stopSelf(mCommandStartId);
    }

    private synchronized void stayStopped(String why) {
        logger.info("{}: staying stopped", why);
        answerPendingForegroundStart();
        stopForeground(true);
        mIsInForeground = false;
        stopSelf();
    }

    /**
     * A service launched with startForegroundService() must call startForeground() before it
     * stops, or Android raises an error. Only then the notification is posted (and removed right
     * after by the caller); plain startService() launches must not flash it. super.startForeground()
     * on purpose: this.startForeground() calls stop() (disarm) on failure.
     */
    private void answerPendingForegroundStart() {
        if (!mIsInForeground && mForegroundStartPending) {
            try {
                Config config = getConfig();
                Notification notification = new NotificationHelper.NotificationFactory(this).getNotification(
                        config.getNotificationTitle(),
                        config.getNotificationText(),
                        config.getLargeNotificationIcon(),
                        config.getSmallNotificationIcon(),
                        config.getNotificationIconColor(),
                        ReminderHelper.resolveStopLabel(config));
                super.startForeground(NOTIFICATION_ID, notification);
            } catch (RuntimeException e) {
                logger.debug("startForeground before stopping not possible", e);
            }
        }
        mForegroundStartPending = false;
    }

    /**
     * Retention pass; a storage failure must never break a start or a standby.
     * @return when the oldest held fix reaches 24 hours (see LocationRetention), or null.
     */
    private Long purgeExpiredLocations(TrackingSchedule schedule, long now) {
        try {
            int deleted = LocationRetention.purge(mLocationDAO, schedule, now);
            if (deleted > 0) {
                logger.info("Deleted {} stored locations that can no longer be uploaded", deleted);
            }
            return LocationRetention.nextHeldExpiry(mLocationDAO, schedule, now);
        } catch (RuntimeException e) {
            logger.error("Deleting expired stored locations failed", e);
            return null;
        }
    }

    /** EVALUATE_SCHEDULE command (alarm at window start/end or new windows from JS). */
    private synchronized void evaluateSchedule() {
        if (!TrackingScheduleStore.isArmed(this)) {
            // A stop raced with this command: no alarm, no start. A running service gets the
            // STOP command next.
            if (!sIsRunning) {
                // stopSelf(startId): a start queued behind this command keeps the service.
                stopSelf(mCommandStartId);
            }
            return;
        }
        TrackingSchedule schedule = TrackingScheduleStore.load(this);
        long now = System.currentTimeMillis();
        if (!schedule.isAllowed(now)) {
            if (sIsRunning) {
                enterStandby(schedule);
            } else {
                // Already in standby (the command raced with it): only re-arm the alarm.
                // Sent with startService(), so there is no startForeground() obligation.
                Long next = schedule.nextWindowStart(now);
                ScheduleAlarm.scheduleAt(this, next);
                Long heldExpiry = purgeExpiredLocations(schedule, now);
                if (next == null && heldExpiry != null) {
                    ScheduleAlarm.scheduleAt(this, heldExpiry);
                }
                // stopSelf(startId): a start queued behind this command keeps the service.
                stopSelf(mCommandStartId);
            }
        } else if (!sIsRunning) {
            mScheduleStart = true;
            startForegroundService();
        } else {
            scheduleWindowEnd(schedule.currentWindowEnd(now));
        }
    }

    /** Re-evaluates at the window end when the alarm for it is inexact (may be an hour late). */
    private final Runnable mWindowEndCheck = new Runnable() {
        @Override
        public void run() {
            if (sIsRunning && !mDestroyed) {
                evaluateSchedule();
            }
        }
    };

    /**
     * The window-end alarm, plus a check on the service thread when that alarm is inexact, so
     * a missing "Alarms & reminders" access does not keep tracking running past the window.
     * The handler clock pauses in deep sleep; the alarm and dropIfOutsideWindow() still apply.
     */
    private void scheduleWindowEnd(Long end) {
        boolean exact = ScheduleAlarm.scheduleAt(this, end);
        cancelWindowEndCheck();
        if (!exact && end != null && mServiceHandler != null) {
            mServiceHandler.postDelayed(mWindowEndCheck, Math.max(0L, end - System.currentTimeMillis()));
        }
    }

    private void cancelWindowEndCheck() {
        if (mServiceHandler != null) {
            mServiceHandler.removeCallbacks(mWindowEndCheck);
        }
    }

    /**
     * Called from provider callbacks (any thread). Never enters standby inline: the handler thread
     * may hold this monitor inside start() while blocking on the UI thread (runOnUiThreadBlocking).
     */
    private boolean dropIfOutsideWindow() {
        if (TrackingScheduleStore.load(this).isAllowed(System.currentTimeMillis())) {
            return false;
        }
        // Late fix after the window ended (alarm delayed): drop it and go to standby.
        logger.debug("Dropping location outside tracking window");
        if (!mStandbyRequested) {
            mStandbyRequested = true;
            mServiceHandler.post(new Runnable() {
                @Override
                public void run() {
                    mStandbyRequested = false;
                    if (mDestroyed) {
                        return; // a new instance checks its own window
                    }
                    try {
                        synchronized (LocationServiceImpl.this) {
                            TrackingSchedule schedule = TrackingScheduleStore.load(LocationServiceImpl.this);
                            if (sIsRunning && !schedule.isAllowed(System.currentTimeMillis())) {
                                enterStandby(schedule);
                            }
                        }
                    } catch (RuntimeException e) {
                        // e.g. PostLocationTask executor already shut down by onDestroy().
                        logger.error("Entering standby failed", e);
                    }
                }
            });
        }
        return true;
    }

    @Override
    public synchronized void configure(Config config) {
        if (mConfig == null) {
            mConfig = config;
            return;
        }

        final Config currentConfig = mConfig;
        mConfig = config;

        mPostLocationTask.setConfig(mConfig);

        ThreadUtils.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (sIsRunning) {
                    if (currentConfig.getStartForeground() == true && mConfig.getStartForeground() == false) {
                        stopForeground(true);
                    }

                    if (mConfig.getStartForeground() == true) {
                        if (currentConfig.getStartForeground() == false) {
                            // was not running in foreground, so start in foreground
                            startForeground();
                        } else {
                            // was running in foreground, so just update existing notification
                            Notification notification = new NotificationHelper.NotificationFactory(LocationServiceImpl.this).getNotification(
                                    mConfig.getNotificationTitle(),
                                    mConfig.getNotificationText(),
                                    mConfig.getLargeNotificationIcon(),
                                    mConfig.getSmallNotificationIcon(),
                                    mConfig.getNotificationIconColor(),
                                    ReminderHelper.resolveStopLabel(mConfig));

                            NotificationManager notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
                            notificationManager.notify(NOTIFICATION_ID, notification);
                        }
                    }

                    // reschedule reminder with updated config
                    ReminderHelper.schedule(LocationServiceImpl.this, mConfig);
                }

                if (currentConfig.getLocationProvider() != mConfig.getLocationProvider()) {
                    boolean shouldStart = mProvider.isStarted();
                    mProvider.onDestroy();
                    LocationProviderFactory spf = new LocationProviderFactory(LocationServiceImpl.this);
                    mProvider = spf.getInstance(mConfig.getLocationProvider());
                    mProvider.setDelegate(LocationServiceImpl.this);
                    mProvider.onCreate();
                    mProvider.onConfigure(mConfig);
                    if (shouldStart) {
                        mProvider.onStart();
                    }
                } else {
                    mProvider.onConfigure(mConfig);
                }
            }
        });
    }

    @Override
    public synchronized void registerHeadlessTask(String taskRunnerClass) {
        logger.debug("Registering headless task");
        mHeadlessTaskRunnerClass = taskRunnerClass;
    }

    @Override
    public synchronized void startHeadlessTask() {
        if (mHeadlessTaskRunnerClass != null) {
            TaskRunnerFactory trf = new TaskRunnerFactory();
            try {
                mHeadlessTaskRunner = trf.getTaskRunner(mHeadlessTaskRunnerClass);
                ((AbstractTaskRunner) mHeadlessTaskRunner).setContext(this);
            } catch (Exception e) {
                logger.error("Headless task start failed: {}", e.getMessage());
            }
        }
    }

    @Override
    public synchronized void stopHeadlessTask() {
        mHeadlessTaskRunner = null;
    }

    @Override
    public synchronized void executeProviderCommand(final int command, final int arg1) {
        if (mProvider == null) {
            return;
        }

        ThreadUtils.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                mProvider.onCommand(command, arg1);
            }
        });
    }

    @Override
    public void onLocation(BackgroundLocation location) {
        logger.debug("New location {}", location.toString());

        if (dropIfOutsideWindow()) {
            return;
        }

        location = transformLocation(location);
        if (location == null) {
            logger.debug("Skipping location as requested by the locationTransform");
            return;
        }

        Bundle bundle = new Bundle();
        bundle.putInt("action", MSG_ON_LOCATION);
        bundle.putParcelable("payload", location);
        broadcastMessage(bundle);

        runHeadlessTask(new LocationTask(location) {
            @Override
            public void onError(String errorMessage) {
                logger.error("Location task error: {}", errorMessage);
            }

            @Override
            public void onResult(String value) {
                logger.debug("Location task result: {}", value);
            }
        });

        postLocation(location);
    }

    @Override
    public void onStationary(BackgroundLocation location) {
        logger.debug("New stationary {}", location.toString());

        if (dropIfOutsideWindow()) {
            return;
        }

        location = transformLocation(location);
        if (location == null) {
            logger.debug("Skipping location as requested by the locationTransform");
            return;
        }

        Bundle bundle = new Bundle();
        bundle.putInt("action", MSG_ON_STATIONARY);
        bundle.putParcelable("payload", location);
        broadcastMessage(bundle);

        runHeadlessTask(new StationaryTask(location){
            @Override
            public void onError(String errorMessage) {
                logger.error("Stationary task error: {}", errorMessage);
            }

            @Override
            public void onResult(String value) {
                logger.debug("Stationary task result: {}", value);
            }
        });

        postLocation(location);
    }

    @Override
    public void onActivity(BackgroundActivity activity) {
        logger.debug("New activity {}", activity.toString());

        Bundle bundle = new Bundle();
        bundle.putInt("action", MSG_ON_ACTIVITY);
        bundle.putParcelable("payload", activity);
        broadcastMessage(bundle);

        runHeadlessTask(new ActivityTask(activity){
            @Override
            public void onError(String errorMessage) {
                logger.error("Activity task error: {}", errorMessage);
            }

            @Override
            public void onResult(String value) {
                logger.debug("Activity task result: {}", value);
            }
        });
    }

    @Override
    public void onError(PluginException error) {
        Bundle bundle = new Bundle();
        bundle.putInt("action", MSG_ON_ERROR);
        bundle.putBundle("payload", error.toBundle());
        broadcastMessage(bundle);
    }

    private void broadcastMessage(int msgId) {
        Bundle bundle = new Bundle();
        bundle.putInt("action", msgId);
        broadcastMessage(bundle);
    }

    private void broadcastMessage(Bundle bundle) {
        Intent intent = new Intent(ACTION_BROADCAST);
        intent.putExtras(bundle);
        LocalBroadcastManager.getInstance(getApplicationContext()).sendBroadcast(intent);
    }

    @Override
    public Intent registerReceiver(BroadcastReceiver receiver, IntentFilter filter) {
        // Android 13+ requires specifying exported/not-exported flags for dynamic receivers.
        // Use reflection to avoid a compile-time dependency on API 33.
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                java.lang.reflect.Field field = Context.class.getField("RECEIVER_NOT_EXPORTED");
                int receiverNotExportedFlag = field.getInt(null);
                java.lang.reflect.Method method = Context.class.getMethod(
                        "registerReceiver",
                        BroadcastReceiver.class,
                        IntentFilter.class,
                        String.class,
                        Handler.class,
                        int.class
                );
                Object result = method.invoke(this, receiver, filter, null, mServiceHandler, receiverNotExportedFlag);
                return (Intent) result;
            } catch (Throwable ignored) {
                // Fall back to the pre-Android-13 overload.
            }
        }

        return super.registerReceiver(receiver, filter, null, mServiceHandler);
    }

    @Override
    public void unregisterReceiver(BroadcastReceiver receiver) {
        try {
            super.unregisterReceiver(receiver);
        } catch (IllegalArgumentException ex) {
            // if was not registered ignore exception
        }
    }

    public Config getConfig() {
        Config config = mConfig;
        if (config == null) {
            ConfigurationDAO dao = DAOFactory.createConfigurationDAO(this);
            try {
                config = dao.retrieveConfiguration();
            } catch (JSONException e) {
                logger.error("Config exception: {}", e.getMessage());
            }
        }

        if (config == null) {
            config = Config.getDefault();
        }

        mConfig = config;
        return mConfig;
    }

    public static void setLocationProviderFactory(LocationProviderFactory factory) {
        sLocationProviderFactory = factory;
    }

    private void runHeadlessTask(Task task) {
        if (mHeadlessTaskRunner == null) {
            return;
        }

        logger.debug("Running headless task: {}", task);
        mHeadlessTaskRunner.runTask(task);
    }

    /**
     * Class used for the client Binder.  Since this service runs in the same process as its
     * clients, we don't need to deal with IPC.
     */
    public class LocalBinder extends Binder {
        public LocationServiceImpl getService() {
            return LocationServiceImpl.this;
        }
    }

    private BackgroundLocation transformLocation(BackgroundLocation location) {
        if (sLocationTransform != null) {
            return sLocationTransform.transformLocationBeforeCommit(this, location);
        }

        return location;
    }

    private void postLocation(BackgroundLocation location) {
        // Last line of defense: never store or upload a location outside a tracking window.
        if (!TrackingScheduleStore.load(this).isAllowed(System.currentTimeMillis())) {
            return;
        }
        mPostLocationTask.add(location);
    }

    public void handleRequestedAbortUpdates() {
        broadcastMessage(MSG_ON_ABORT_REQUESTED);
    }

    public void handleHttpAuthorizationUpdates() {
        broadcastMessage(MSG_ON_HTTP_AUTHORIZATION);
    }

    /**
     * The session is gone, so GPS would only drain the battery until the app is opened.
     * The app starts tracking again after a successful login. Posted: the upload thread
     * must not stop the service inline.
     */
    public void handleRepeatedHttpAuthorizationFailures() {
        mServiceHandler.post(new Runnable() {
            @Override
            public void run() {
                logger.warn("Repeated HTTP 401 responses: stopping and disarming tracking");
                stopAndDiscardLocations(TrackingScheduleStore.STOP_REASON_AUTH);
            }
        });
    }

    /**
     * Stop of the user or of the session (notification Stop, reminder Stop, repeated 401s):
     * stop() disarms the schedule and cancels its alarm; queued locations are dropped so they
     * cannot be uploaded later with another user's session. The reason is persisted for the
     * app (checkStatus); JS gets the usual stop event.
     */
    public synchronized void stopAndDiscardLocations(String reason) {
        // Like a JS stop: an app start requested before it is stale, and the disarm and the
        // reason are one write.
        TrackingScheduleStore.newStopGeneration();
        TrackingScheduleStore.disarmWithStopReason(this, reason);
        mPostLocationTask.clearQueue();
        mLocationDAO.deleteAllLocations();
        stop();
    }

    /**
     * Broadcast receiver which detects connectivity change condition
     */
    private BroadcastReceiver connectivityChangeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            boolean hasConnectivity = isNetworkAvailable();
            mPostLocationTask.setHasConnectivity(hasConnectivity);
            if (hasConnectivity) {
                // Back online: send what failed meanwhile (only inside a tracking window).
                mPostLocationTask.flushPending();
            }
            logger.info("Network condition changed has connectivity: {}", hasConnectivity);
        }
    };

    private boolean isNetworkAvailable() {
        ConnectivityManager cm =
                (ConnectivityManager) this.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkInfo activeNetwork = cm.getActiveNetworkInfo();
        return activeNetwork != null && activeNetwork.isConnectedOrConnecting();
    }

    public long getServiceId() {
        return mServiceId;
    }

    public boolean isBound() {
        LocationServiceInfo info = new LocationServiceInfoImpl(this);
        return info.isBound();
    }

    public static boolean isRunning() {
        return sIsRunning;
    }

    public static void setLocationTransform(@Nullable LocationTransform transform) {
        sLocationTransform = transform;
    }

    public static @Nullable LocationTransform getLocationTransform() {
        return sLocationTransform;
    }

    private boolean hasRequiredLocationPermissions() {
        return BackgroundGeolocationFacade.hasPermissions(this, BackgroundGeolocationFacade.PERMISSIONS);
    }

    private void handlePermissionDenied(String message) {
        String errorMessage = message != null ? message : "Location permission denied";
        PluginException error = new PluginException(errorMessage, PluginException.PERMISSION_DENIED_ERROR);
        onError(error);
        stopAfterStartFailure();
    }
}
