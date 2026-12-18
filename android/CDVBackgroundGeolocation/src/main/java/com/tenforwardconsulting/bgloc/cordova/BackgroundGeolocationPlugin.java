/*
According to apache license

This is fork of christocracy cordova-plugin-background-geolocation plugin
https://github.com/christocracy/cordova-plugin-background-geolocation

Differences to original version:

1. new methods isLocationEnabled, mMessageReciever, handleMessage
*/

package com.tenforwardconsulting.bgloc.cordova;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.Manifest;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import androidx.core.content.ContextCompat;

import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.marianhello.bgloc.BackgroundGeolocationFacade;
import com.marianhello.bgloc.Config;
import com.marianhello.bgloc.PluginDelegate;
import com.marianhello.bgloc.PluginException;
import com.marianhello.bgloc.cordova.ConfigMapper;
import com.marianhello.bgloc.cordova.PluginRegistry;
import com.marianhello.bgloc.cordova.headless.JsEvaluatorTaskRunner;
import com.marianhello.bgloc.data.BackgroundActivity;
import com.marianhello.bgloc.data.BackgroundLocation;
import com.marianhello.bgloc.reminder.ReminderHelper;
import com.marianhello.bgloc.schedule.ScheduleEvaluator;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;
import com.marianhello.logging.LogEntry;
import com.marianhello.logging.LoggerManager;

import org.apache.cordova.CallbackContext;
import org.apache.cordova.CordovaPlugin;
import org.apache.cordova.PluginResult;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;

public class BackgroundGeolocationPlugin extends CordovaPlugin implements PluginDelegate {

    public static final String LOCATION_EVENT = "location";
    public static final String STATIONARY_EVENT = "stationary";
    public static final String ACTIVITY_EVENT = "activity";
    public static final String FOREGROUND_EVENT = "foreground";
    public static final String BACKGROUND_EVENT = "background";
    public static final String AUTHORIZATION_EVENT = "authorization";
    public static final String START_EVENT = "start";
    public static final String STOP_EVENT = "stop";
    public static final String ABORT_REQUESTED_EVENT = "abort_requested";
    public static final String HTTP_AUTHORIZATION_EVENT = "http_authorization";
    public static final String REMINDER_NOTIFICATION_TAP_EVENT = "reminder_notification_tap";

    public static final String ACTION_START = "start";
    public static final String ACTION_STOP = "stop";
    public static final String ACTION_CONFIGURE = "configure";
    public static final String ACTION_SWITCH_MODE = "switchMode";
    public static final String ACTION_LOCATION_ENABLED_CHECK = "isLocationEnabled";
    public static final String ACTION_SHOW_LOCATION_SETTINGS = "showLocationSettings";
    public static final String ACTION_SHOW_APP_SETTINGS = "showAppSettings";
    public static final String ACTION_GET_STATIONARY = "getStationaryLocation";
    public static final String ACTION_GET_ALL_LOCATIONS = "getLocations";
    public static final String ACTION_GET_VALID_LOCATIONS = "getValidLocations";
    public static final String ACTION_GET_VALID_LOCATIONS_AND_DELETE = "getValidLocationsAndDelete";
    public static final String ACTION_DELETE_LOCATION = "deleteLocation";
    public static final String ACTION_DELETE_ALL_LOCATIONS = "deleteAllLocations";
    public static final String ACTION_GET_CURRENT_LOCATION = "getCurrentLocation";
    public static final String ACTION_GET_CONFIG = "getConfig";
    public static final String ACTION_GET_LOG_ENTRIES = "getLogEntries";
    public static final String ACTION_CHECK_STATUS = "checkStatus";
    public static final String ACTION_REGISTER_EVENT_LISTENER = "addEventListener";
    public static final String ACTION_START_TASK = "startTask";
    public static final String ACTION_END_TASK = "endTask";
    public static final String ACTION_REGISTER_HEADLESS_TASK = "registerHeadlessTask";
    public static final String ACTION_FORCE_SYNC = "forceSync";
    public static final String ACTION_SNOOZE_REMINDER = "snoozeReminder";
    public static final String ACTION_SET_TRACKING_WINDOWS = "setTrackingWindows";
    public static final String ACTION_CLEAR_STOP_REASON = "clearStopReason";
    public static final String ACTION_HAS_BACKGROUND_LOCATION_PERMISSION = "hasBackgroundLocationPermission";
    public static final String ACTION_REQUEST_BACKGROUND_LOCATION_PERMISSION = "requestBackgroundLocationPermission";
    public static final String ACTION_CAN_SCHEDULE_EXACT_ALARMS = "canScheduleExactAlarms";
    public static final String ACTION_REQUEST_EXACT_ALARM_PERMISSION = "requestExactAlarmPermission";

    private static final int REQUEST_BACKGROUND_LOCATION = 7301;
    private static final String PERMISSION_BACKGROUND_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION";

    private BackgroundGeolocationFacade facade;

    private CallbackContext callbackContext;
    private CallbackContext backgroundPermissionCallback;
    private CallbackContext exactAlarmPermissionCallback;

    private org.slf4j.Logger logger;

    private boolean pendingReminderNotificationTap = false;
    private JSONObject pendingReminderNotificationTapPayload;
    private BroadcastReceiver reminderTapReceiver;

    public static class ErrorPluginResult {
        public static PluginResult from(String message, int code) {
            JSONObject json = new JSONObject();
            try {
                json.put("code", code);
                json.put("message", message);
            } catch (JSONException e) {
                // not interested
            }
            return new PluginResult(PluginResult.Status.ERROR, json);
        }

        public static PluginResult from(String message, Throwable cause, int code) {
            JSONObject json = new JSONObject();
            try {
                json.put("code", code);
                json.put("message", message);
                json.put("cause", from(cause));
            } catch (JSONException e) {
                // not interested
            }
            return new PluginResult(PluginResult.Status.ERROR, json);
        }

        public static PluginResult from(PluginException e) {
            JSONObject json = new JSONObject();
            try {
                json.put("code", e.getCode());
                json.put("message", e.getMessage());
                if (e.getCause() != null) {
                    json.put("cause", from(e.getCause()));
                }
            } catch (JSONException ex) {
                // not interested
            }

            return new PluginResult(PluginResult.Status.ERROR, json);
        }

        private static JSONObject from(Throwable e) {
            JSONObject error = new JSONObject();
            try {
                error.put("message", e.getMessage());
            } catch (JSONException e1) {
                // not interested
            }
            return error;
        }
    }

    @Override
    protected void pluginInitialize() {
        super.pluginInitialize();

        logger = LoggerManager.getLogger(BackgroundGeolocationPlugin.class);
        facade = new BackgroundGeolocationFacade(this.getContext(), this);
        facade.resume();

        registerReminderNotificationTapReceiver();
        flushReminderNotificationTapFromStorage();
        handleReminderNotificationTap(getActivity().getIntent());
    }

    public boolean execute(String action, final JSONArray data, final CallbackContext callbackContext) {
        Context context = getContext();

        if (ACTION_REGISTER_EVENT_LISTENER.equals(action)) {
            logger.debug("Registering event listeners");
            this.callbackContext = callbackContext;

            flushPendingReminderNotificationTap();
            flushReminderNotificationTapFromStorage();

            return true;
        }
        else if (ACTION_START.equals(action)) {
            // Read here, in JS call order (the work below runs on a thread pool, unordered).
            final long stopGeneration = TrackingScheduleStore.stopGeneration();
            runOnWebViewThread(new Runnable() {
                public void run() {
                    facade.start(stopGeneration);
                    callbackContext.success();
                }
            });

            return true;
        } else if (ACTION_STOP.equals(action)) {
            // Here, in JS call order: every start() called before this stop is stale from now on.
            TrackingScheduleStore.newStopGeneration();
            final String reason = data != null && data.length() > 0 ? data.optString(0, null) : null;
            runOnWebViewThread(new Runnable() {
                public void run() {
                    facade.stopCounted(reason);
                    callbackContext.success();
                }
            });

            return true;
        } else if (ACTION_SWITCH_MODE.equals(action)) {
            try {
                int mode = data.getInt(0);
                facade.switchMode(mode);
            } catch (JSONException e) {
                logger.error("Switch mode error: {}", e.getMessage());
                sendError(new PluginException(e.getMessage(), PluginException.JSON_ERROR));
            }

            return true;
        } else if (ACTION_CONFIGURE.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        Config config = ConfigMapper.fromJSONObject(data.getJSONObject(0));
                        facade.configure(config);
                        callbackContext.success();
                    } catch (JSONException e) {
                        logger.error("Configuration error: {}", e.getMessage());
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Configuration error", e, PluginException.CONFIGURE_ERROR));
                    } catch (PluginException e) {
                        logger.error("Configuration error: {}", e.getMessage());
                        callbackContext.sendPluginResult(ErrorPluginResult.from(e));
                    }
                }
            });

            return true;
        } else if (ACTION_LOCATION_ENABLED_CHECK.equals(action)) {
            logger.debug("Location services enabled check");
            try {
                callbackContext.success(facade.locationServicesEnabled() ? 1 : 0);
            } catch (PluginException e) {
                logger.error("Location service checked failed: {}", e.getMessage());
                callbackContext.sendPluginResult(ErrorPluginResult.from(e));
            }

            return true;
        } else if (ACTION_SHOW_LOCATION_SETTINGS.equals(action)) {
            BackgroundGeolocationFacade.showLocationSettings(context);

            return true;
        } else if (ACTION_SHOW_APP_SETTINGS.equals(action)) {
            BackgroundGeolocationFacade.showAppSettings(context);

            return true;
        } else if (ACTION_GET_STATIONARY.equals(action)) {
            try {
                BackgroundLocation stationaryLocation = facade.getStationaryLocation();
                if (stationaryLocation != null) {
                    callbackContext.success(stationaryLocation.toJSONObject());
                } else {
                    callbackContext.success();
                }
            } catch (JSONException e) {
                logger.error("Getting stationary location failed: {}", e.getMessage());
                callbackContext.sendPluginResult(ErrorPluginResult.from("Getting stationary location failed", e, PluginException.JSON_ERROR));
            }

            return true;
        } else if (ACTION_GET_ALL_LOCATIONS.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        callbackContext.success(getAllLocations());
                    } catch (JSONException e) {
                        logger.error("Getting all locations failed: {}", e.getMessage());
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Converting locations to JSON failed", e, PluginException.JSON_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_GET_VALID_LOCATIONS.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        callbackContext.success(getValidLocations());
                    } catch (JSONException e) {
                        logger.error("Getting valid locations failed: {}", e.getMessage());
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Converting locations to JSON failed", e, PluginException.JSON_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_GET_VALID_LOCATIONS_AND_DELETE.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        callbackContext.success(getValidLocationsAndDelete());
                    } catch (JSONException e) {
                        logger.error("Getting valid locations and delete failed: {}", e.getMessage());
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Converting locations to JSON failed", e, PluginException.JSON_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_DELETE_LOCATION.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        Long locationId = data.getLong(0);
                        facade.deleteLocation(locationId);
                        callbackContext.success();
                    } catch (JSONException e) {
                        logger.error("Delete location failed: {}", e.getMessage());
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Delete location failed", e, PluginException.JSON_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_DELETE_ALL_LOCATIONS.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    facade.deleteAllLocations();
                    callbackContext.success();
                }
            });

            return true;
        } else if (ACTION_GET_CURRENT_LOCATION.equals(action)) {
            runOnWebViewThread(new Runnable() {
                @Override
                public void run() {
                    int timeout = data.optInt(0, Integer.MAX_VALUE);
                    long maximumAge = data.optLong(1, Long.MAX_VALUE);
                    boolean enableHighAccuracy = data.optBoolean(2, false);
                    try {
                        BackgroundLocation location = facade.getCurrentLocation(timeout, maximumAge, enableHighAccuracy);
                        callbackContext.success(location.toJSONObject());
                    } catch (JSONException e) {
                        callbackContext.sendPluginResult(ErrorPluginResult.from(e.getMessage(), 2));
                    } catch (PluginException e) {
                        callbackContext.sendPluginResult(ErrorPluginResult.from(e));
                    }
                }
            });

            return true;
        } else if (ACTION_GET_CONFIG.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        Config config = facade.getConfig();
                        callbackContext.success(ConfigMapper.toJSONObject(config));
                    } catch (JSONException e) {
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Error getting config", e, PluginException.JSON_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_GET_LOG_ENTRIES.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        int limit = data.getInt(0);
                        int offset = data.getInt(1);
                        String minLevel = data.getString(2);
                        callbackContext.success(getLogs(limit, offset, minLevel));
                    } catch (Exception e) {
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Getting logs failed", e, PluginException.SERVICE_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_CHECK_STATUS.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        callbackContext.success(checkStatus());
                    } catch (Exception e) {
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Checking status failed", e, PluginException.SERVICE_ERROR));
                    }
                }
            });

            return true;
        } else if (ACTION_START_TASK.equals(action)) {
            callbackContext.success(1);
            return true;
        } else if (ACTION_END_TASK.equals(action)) {
            callbackContext.success();
            return true;
        } else if (ACTION_REGISTER_HEADLESS_TASK.equals(action)) {
            logger.debug("Registering headless task");
            try {
                PluginRegistry.getInstance().registerHeadlessTask(data.getString(0));
                facade.registerHeadlessTask(JsEvaluatorTaskRunner.class.getName());
            } catch (JSONException e) {
                callbackContext.sendPluginResult(ErrorPluginResult.from("Registering headless task failed", e, PluginException.JSON_ERROR));
            }
            return true;
        } else if (ACTION_FORCE_SYNC.equals(action)) {
            logger.debug("Forced location sync requested");
            facade.forceSync();
            return true;
        } else if (ACTION_SNOOZE_REMINDER.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        Config config = facade.getConfig();
                        if (config == null) {
                            callbackContext.success();
                            return;
                        }
                        Integer overrideMinutes = null;
                        if (data != null && data.length() > 0 && !data.isNull(0)) {
                            int minutes = data.getInt(0);
                            if (minutes > 0) {
                                overrideMinutes = minutes;
                            }
                        }
                        ReminderHelper.snoozeIfEligible(getContext(), config, overrideMinutes);
                        callbackContext.success();
                    } catch (Exception e) {
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Snooze reminder failed", e, PluginException.SERVICE_ERROR));
                    }
                }
            });
            return true;
        } else if (ACTION_HAS_BACKGROUND_LOCATION_PERMISSION.equals(action)) {
            callbackContext.success(hasBackgroundLocationPermission() ? 1 : 0);
            return true;
        } else if (ACTION_REQUEST_BACKGROUND_LOCATION_PERMISSION.equals(action)) {
            requestBackgroundLocationPermission(callbackContext);
            return true;
        } else if (ACTION_CAN_SCHEDULE_EXACT_ALARMS.equals(action)) {
            callbackContext.success(canScheduleExactAlarms() ? 1 : 0);
            return true;
        } else if (ACTION_REQUEST_EXACT_ALARM_PERMISSION.equals(action)) {
            // UI thread: the pending callback is also resolved from onResume
            getActivity().runOnUiThread(new Runnable() {
                public void run() {
                    requestExactAlarmPermission(callbackContext);
                }
            });
            return true;
        } else if (ACTION_SET_TRACKING_WINDOWS.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    try {
                        JSONArray windows = data.optJSONArray(0);
                        Long owner = data.isNull(1) ? null : data.optLong(1);
                        ScheduleEvaluator.saveWindows(getContext(), windows != null ? windows.toString() : "[]", owner);
                        ScheduleEvaluator.evaluate(getContext(), true);
                        callbackContext.success();
                    } catch (Throwable e) {
                        // Throwable, not Exception: the app sends windows one call at a time and
                        // waits for this answer, so it must come even for an Error.
                        callbackContext.sendPluginResult(ErrorPluginResult.from("Set tracking windows failed", e, PluginException.SERVICE_ERROR));
                    }
                }
            });
            return true;
        } else if (ACTION_CLEAR_STOP_REASON.equals(action)) {
            runOnWebViewThread(new Runnable() {
                public void run() {
                    Long owner = data.isNull(0) ? null : data.optLong(0);
                    TrackingScheduleStore.clearStopReasonIfOwner(getContext(), owner);
                    callbackContext.success();
                }
            });
            return true;
        }

        return false;
    }

    private boolean hasBackgroundLocationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return true;
        }
        return ContextCompat.checkSelfPermission(getContext(), PERMISSION_BACKGROUND_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBackgroundLocationPermission(CallbackContext callback) {
        if (hasBackgroundLocationPermission()) {
            callback.success(1);
            return;
        }
        // Background location can only be requested once foreground location is granted.
        if (ContextCompat.checkSelfPermission(getContext(), Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
                && ContextCompat.checkSelfPermission(getContext(), Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            callback.success(0);
            return;
        }
        if (backgroundPermissionCallback != null) {
            // a request is already in flight; resolve it with the current state
            backgroundPermissionCallback.success(hasBackgroundLocationPermission() ? 1 : 0);
        }
        backgroundPermissionCallback = callback;
        // On Android 11+ the system opens the settings page; the result arrives when the user returns.
        cordova.requestPermissions(this, REQUEST_BACKGROUND_LOCATION, new String[]{PERMISSION_BACKGROUND_LOCATION});
    }

    @Override
    public void onRequestPermissionResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQUEST_BACKGROUND_LOCATION) {
            return;
        }
        CallbackContext callback = backgroundPermissionCallback;
        backgroundPermissionCallback = null;
        // Re-check the real state: the result arrays can be empty when the request was interrupted.
        boolean granted = hasBackgroundLocationPermission();
        if (granted) {
            try {
                ScheduleEvaluator.evaluate(getContext(), true);
            } catch (Exception e) {
                logger.error("Schedule evaluation after background permission failed: {}", e.getMessage());
            }
        }
        if (callback != null) {
            callback.success(granted ? 1 : 0);
        }
    }

    private boolean canScheduleExactAlarms() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            return true;
        }
        AlarmManager am = (AlarmManager) getContext().getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    /**
     * Opens the "Alarms & reminders" settings page for this app. The callback is resolved with a
     * re-check when the app is resumed (see {@link #onResume(boolean)}).
     */
    private void requestExactAlarmPermission(CallbackContext callback) {
        if (canScheduleExactAlarms()) {
            callback.success(1);
            return;
        }
        if (exactAlarmPermissionCallback != null) {
            // a request is already in flight; resolve it with the current state
            exactAlarmPermissionCallback.success(canScheduleExactAlarms() ? 1 : 0);
        }
        exactAlarmPermissionCallback = callback;
        try {
            Intent intent = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + getContext().getPackageName()));
            getActivity().startActivity(intent);
        } catch (Exception e) {
            logger.error("Opening exact alarm settings failed: {}", e.getMessage());
            resolveExactAlarmPermissionCallback();
        }
    }

    /** Resolves a pending exact-alarm request with the current state; re-arms the schedule on grant. */
    private void resolveExactAlarmPermissionCallback() {
        CallbackContext callback = exactAlarmPermissionCallback;
        if (callback == null) {
            return;
        }
        exactAlarmPermissionCallback = null;
        boolean granted = canScheduleExactAlarms();
        if (granted) {
            try {
                // reschedules the next window alarm as an exact alarm
                ScheduleEvaluator.evaluate(getContext(), true);
            } catch (Exception e) {
                logger.error("Schedule evaluation after exact alarm permission failed: {}", e.getMessage());
            }
        }
        callback.success(granted ? 1 : 0);
    }

    /**
     * Called when the system is about to start resuming a previous activity.
     *
     * @param multitasking		Flag indicating if multitasking is turned on for app
     */
    public void onPause(boolean multitasking) {
        logger.info("App will be paused multitasking={}", multitasking);
        facade.pause();
        sendEvent(BACKGROUND_EVENT);
    }

    /**
     * Called when the activity will start interacting with the user.
     *
     * @param multitasking		Flag indicating if multitasking is turned on for app
     */
    public void onResume(boolean multitasking) {
        logger.info("App will be resumed multitasking={}", multitasking);
        facade.resume();
        handleReminderNotificationTap(getActivity().getIntent());
        resolveExactAlarmPermissionCallback();
        sendEvent(FOREGROUND_EVENT);
    }

    public void onNewIntent(Intent intent) {
        handleReminderNotificationTap(intent);
    }

    /**
     * Called when the activity is becoming visible to the user.
     */
    public void onStart() {
        logger.info("App is visible");
    }

    /**
     * Called when the activity is no longer visible to the user.
     */
    public void onStop() {
        logger.info("App is no longer visible");
    }

    /**
     * The final call you receive before your activity is destroyed.
     * Checks to see if it should turn off
     */
    @Override
    public void onDestroy() {
        logger.info("Destroying plugin");
        facade.destroy();
        unregisterReminderNotificationTapReceiver();
        super.onDestroy();
    }

    public Activity getActivity() {
        return cordova.getActivity();
    }

    public Context getContext() {
        return getActivity().getApplicationContext();
    }

    protected Application getApplication() {
        return getActivity().getApplication();
    }

    private void sendEvent(String name) {
        if (callbackContext == null) {
            return;
        }
        JSONObject event = new JSONObject();
        try {
            event.put("name", name);
            PluginResult result = new PluginResult(PluginResult.Status.OK, event);
            result.setKeepCallback(true);
            callbackContext.sendPluginResult(result);
        } catch (JSONException e) {
            logger.error("Error sending event {}: {}", name, e.getMessage());
        }
    }

    private void sendEvent(String name, JSONObject payload) {
        if (callbackContext == null) {
            return;
        }
        JSONObject event = new JSONObject();
        try {
            event.put("name", name);
            event.put("payload", payload);
            PluginResult result = new PluginResult(PluginResult.Status.OK, event);
            result.setKeepCallback(true);
            callbackContext.sendPluginResult(result);
        } catch (JSONException e) {
            logger.error("Error sending event {}: {}", name, e.getMessage());
        }
    }

    private void sendEvent(String name, Integer payload) {
        if (callbackContext == null) {
            return;
        }
        JSONObject event = new JSONObject();
        try {
            event.put("name", name);
            event.put("payload", payload);
            PluginResult result = new PluginResult(PluginResult.Status.OK, event);
            result.setKeepCallback(true);
            callbackContext.sendPluginResult(result);
        } catch (JSONException e) {
            logger.error("Error sending event {}: {}", name, e.getMessage());
        }
    }

    private void sendError(PluginException e) {
        if (callbackContext == null) {
            return;
        }
        PluginResult result = ErrorPluginResult.from(e);
        result.setKeepCallback(true);
        callbackContext.sendPluginResult(result);
    }

    private void handleReminderNotificationTap(Intent intent) {
        if (intent == null) {
            return;
        }
        if (!intent.getBooleanExtra(ReminderHelper.EXTRA_REMINDER_NOTIFICATION_TAP, false)) {
            return;
        }

        intent.removeExtra(ReminderHelper.EXTRA_REMINDER_NOTIFICATION_TAP);

        JSONObject payload = new JSONObject();
        try {
            payload.put("action", "tap");
            payload.put("notificationId", ReminderHelper.REMINDER_NOTIFICATION_ID);
            payload.put("timestamp", System.currentTimeMillis());
        } catch (JSONException e) {
            logger.error("Failed to build reminder notification tap payload: {}", e.getMessage());
        }

        dispatchReminderNotificationTap(payload);
    }

    private void registerReminderNotificationTapReceiver() {
        if (reminderTapReceiver != null) {
            return;
        }
        reminderTapReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                long timestamp = intent != null ? intent.getLongExtra(ReminderHelper.EXTRA_REMINDER_TAP_TIMESTAMP, System.currentTimeMillis())
                        : System.currentTimeMillis();
                JSONObject payload = new JSONObject();
                try {
                    payload.put("action", "tap");
                    payload.put("notificationId", ReminderHelper.REMINDER_NOTIFICATION_ID);
                    payload.put("timestamp", timestamp);
                } catch (JSONException e) {
                    logger.error("Failed to build reminder notification tap payload: {}", e.getMessage());
                }
                dispatchReminderNotificationTap(payload);
            }
        };
        IntentFilter filter = new IntentFilter(ReminderHelper.ACTION_REMINDER_TAP_INTERNAL);
        LocalBroadcastManager.getInstance(getContext().getApplicationContext()).registerReceiver(reminderTapReceiver, filter);
    }

    private void unregisterReminderNotificationTapReceiver() {
        if (reminderTapReceiver == null) {
            return;
        }
        try {
            LocalBroadcastManager.getInstance(getContext().getApplicationContext()).unregisterReceiver(reminderTapReceiver);
        } catch (Throwable ignored) {
        }
        reminderTapReceiver = null;
    }

    private void flushReminderNotificationTapFromStorage() {
        Long timestamp = ReminderHelper.consumeReminderNotificationTapTimestamp(getContext());
        if (timestamp == null) {
            return;
        }
        JSONObject payload = new JSONObject();
        try {
            payload.put("action", "tap");
            payload.put("notificationId", ReminderHelper.REMINDER_NOTIFICATION_ID);
            payload.put("timestamp", timestamp);
        } catch (JSONException e) {
            logger.error("Failed to build reminder notification tap payload: {}", e.getMessage());
        }
        dispatchReminderNotificationTap(payload);
    }

    private void dispatchReminderNotificationTap(JSONObject payload) {
        if (callbackContext == null) {
            pendingReminderNotificationTap = true;
            pendingReminderNotificationTapPayload = payload;
            return;
        }
        sendEvent(REMINDER_NOTIFICATION_TAP_EVENT, payload);
    }

    private void flushPendingReminderNotificationTap() {
        if (!pendingReminderNotificationTap) {
            return;
        }
        pendingReminderNotificationTap = false;
        JSONObject payload = pendingReminderNotificationTapPayload;
        pendingReminderNotificationTapPayload = null;
        if (payload == null) {
            payload = new JSONObject();
            try {
                payload.put("action", "tap");
                payload.put("notificationId", ReminderHelper.REMINDER_NOTIFICATION_ID);
                payload.put("timestamp", System.currentTimeMillis());
            } catch (JSONException e) {
                logger.error("Failed to build reminder notification tap payload: {}", e.getMessage());
            }
        }
        sendEvent(REMINDER_NOTIFICATION_TAP_EVENT, payload);
    }

    private void runOnUiThread(Runnable runnable) {
        getActivity().runOnUiThread(runnable);
    }

    private void runOnWebViewThread(Runnable runnable) {
        cordova.getThreadPool().execute(runnable);
    }

    private JSONArray getAllLocations() throws JSONException {
        JSONArray jsonLocationsArray = new JSONArray();
        Collection<BackgroundLocation> locations = facade.getLocations();
        for (BackgroundLocation location : locations) {
            jsonLocationsArray.put(location.toJSONObjectWithId());
        }
        return jsonLocationsArray;
    }

    private JSONArray getValidLocations() throws JSONException {
        JSONArray jsonLocationsArray = new JSONArray();
        Collection<BackgroundLocation> locations = facade.getValidLocations();
        for (BackgroundLocation location : locations) {
            jsonLocationsArray.put(location.toJSONObjectWithId());
        }
        return jsonLocationsArray;
    }

    private JSONArray getValidLocationsAndDelete() throws JSONException {
        JSONArray jsonLocationsArray = new JSONArray();
        Collection<BackgroundLocation> locations = facade.getValidLocationsAndDelete();
        for (BackgroundLocation location : locations) {
            jsonLocationsArray.put(location.toJSONObjectWithId());
        }
        return jsonLocationsArray;
    }

    private JSONArray getLogs(Integer limit, int offset, String minLevel) throws Exception {
        JSONArray jsonLogsArray = new JSONArray();
        Collection<LogEntry> logEntries = facade.getLogEntries(limit, offset, minLevel);
        for (LogEntry logEntry : logEntries) {
            jsonLogsArray.put(logEntry.toJSONObject());
        }
        return jsonLogsArray;
    }

    private JSONObject checkStatus() throws JSONException, PluginException {
        JSONObject json = new JSONObject();
        json.put("isRunning", facade.isRunning());
        json.put("hasPermissions", facade.hasPermissions()); //@Deprecated
        json.put("locationServicesEnabled", facade.locationServicesEnabled());
        json.put("authorization", facade.getAuthorizationStatus());
        String stopReason = TrackingScheduleStore.getStopReason(getContext());
        Long stopOwner = TrackingScheduleStore.getStopOwner(getContext());
        json.put("stopReason", stopReason != null ? stopReason : JSONObject.NULL);
        json.put("stopReasonOwner", stopOwner != null ? stopOwner : JSONObject.NULL);

        return json;
    }

    @Override
    public void onAuthorizationChanged(int authStatus) {
        sendEvent(AUTHORIZATION_EVENT, authStatus);
    }

    @Override
    public void onLocationChanged(BackgroundLocation location) {
        try {
            sendEvent(LOCATION_EVENT, location.toJSONObjectWithId());
        } catch (JSONException e) {
            logger.error("Error converting location to json: {}", e.getMessage());
            sendError(new PluginException(e.getMessage(), PluginException.JSON_ERROR));
        }
    }

    @Override
    public void onStationaryChanged(BackgroundLocation location) {
        try {
            sendEvent(STATIONARY_EVENT, location.toJSONObjectWithId());
        } catch (JSONException e) {
            logger.error("Error converting location to json: {}", e.getMessage());
            sendError(new PluginException(e.getMessage(), PluginException.JSON_ERROR));
        }
    }

    @Override
    public void onActivityChanged(BackgroundActivity activity) {
        try {
            sendEvent(ACTIVITY_EVENT, activity.toJSONObject());
        } catch (JSONException e) {
            logger.error("Error converting activity to json: {}", e.getMessage());
            sendError(new PluginException(e.getMessage(), PluginException.JSON_ERROR));
        }
    }

    @Override
    public void onServiceStatusChanged(int status) {
        switch (status) {
            case BackgroundGeolocationFacade.SERVICE_STARTED:
                sendEvent(START_EVENT);
                return;
            case BackgroundGeolocationFacade.SERVICE_STOPPED:
                sendEvent(STOP_EVENT);
                return;
        }
    }

    @Override
    public void onAbortRequested() {
        sendEvent(ABORT_REQUESTED_EVENT, 0);
    }

    @Override
    public void onHttpAuthorization() {
        sendEvent(HTTP_AUTHORIZATION_EVENT);
    }

    @Override
    public void onError(PluginException e) {
        sendError(e);
    }
}
