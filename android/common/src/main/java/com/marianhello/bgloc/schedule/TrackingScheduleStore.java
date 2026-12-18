package com.marianhello.bgloc.schedule;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Persists tracking windows and the "armed" flag (tracking was started and not explicitly stopped)
 * so alarms and boot can resume tracking without the WebView.
 */
public final class TrackingScheduleStore {
    private static final Logger logger = LoggerFactory.getLogger(TrackingScheduleStore.class);
    private static final String PREFS = "bgloc_tracking_schedule";
    private static final String KEY_WINDOWS = "windows";
    private static final String KEY_ARMED = "armed";
    /** App user the stored windows belong to (passed by the app with the windows). */
    private static final String KEY_OWNER = "owner";
    private static final String KEY_STOP_REASON = "stopReason";
    private static final String KEY_STOP_OWNER = "stopOwner";

    /** Stop of the user (notification or reminder Stop). Cleared by any valid start. */
    public static final String STOP_REASON_USER = "user";
    /** Stop after repeated HTTP 401 responses. Cleared by any valid start. */
    public static final String STOP_REASON_AUTH = "auth";

    /**
     * Bumped by every stop request. An app start carries the value it saw when it was requested,
     * so a start that reaches the service after a later stop is stale. In memory: after a process
     * death it restarts at 0, so a START that Android delivers to the new process is current,
     * as it was before this check.
     */
    private static final AtomicLong sStopGeneration = new AtomicLong();

    private TrackingScheduleStore() {}

    public static long stopGeneration() {
        return sStopGeneration.get();
    }

    /** Call before a stop writes its reason or disarms. */
    public static void newStopGeneration() {
        sStopGeneration.incrementAndGet();
    }

    /**
     * MODE_MULTI_PROCESS: the SyncAdapter runs in the ":sync" process and must see windows written
     * by the main process (re-reads the file when it changed on disk). Deprecated but functional.
     */
    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS,
                Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static TrackingSchedule load(Context context) {
        String json = prefs(context).getString(KEY_WINDOWS, null);
        if (json == null) {
            return TrackingSchedule.unrestricted();
        }
        try {
            return TrackingSchedule.fromJson(json);
        } catch (JSONException e) {
            // Fail closed: corrupted windows must not allow tracking.
            logger.error("Invalid stored tracking windows", e);
            try {
                return TrackingSchedule.fromJson("[]");
            } catch (JSONException impossible) {
                throw new IllegalStateException(impossible);
            }
        }
    }

    /** Validates and stores the windows JSON array of the given app user (null: unknown). */
    public static void save(Context context, String json, Long owner) throws JSONException {
        String normalized = TrackingSchedule.fromJson(json).toJson();
        SharedPreferences.Editor editor = prefs(context).edit().putString(KEY_WINDOWS, normalized);
        if (owner != null) {
            editor.putLong(KEY_OWNER, owner);
        } else {
            editor.remove(KEY_OWNER);
        }
        editor.apply();
    }

    /** The app user the stored windows belong to, or null. */
    public static Long getOwner(Context context) {
        SharedPreferences prefs = prefs(context);
        return prefs.contains(KEY_OWNER) ? prefs.getLong(KEY_OWNER, 0L) : null;
    }

    /**
     * Stored fixes may be uploaded only inside a tracking window while tracking is armed: a
     * user Stop, a mode change away from live or a logout disarms, and their fixes must never
     * be sent, even when deleting them failed.
     */
    public static boolean isUploadAllowed(Context context, long nowMs) {
        return isArmed(context) && load(context).isAllowed(nowMs);
    }

    public static boolean isArmed(Context context) {
        return prefs(context).getBoolean(KEY_ARMED, false);
    }

    public static void setArmed(Context context, boolean armed) {
        // commit(): the flag must survive a process kill right after the write.
        prefs(context).edit().putBoolean(KEY_ARMED, armed).commit();
    }

    /** Records why tracking stopped, together with the owner of the current windows. */
    public static synchronized void setStopReason(Context context, String reason) {
        SharedPreferences prefs = prefs(context);
        // commit(): the reason must survive the process being killed right after the stop.
        putStopReason(prefs, prefs.edit(), reason).commit();
    }

    /**
     * Disarms and records why in one commit (one atomic file write), so a process kill can leave
     * neither the reason while still armed (a restart would resume) nor the disarm without the
     * reason (the next app start would resume without asking).
     */
    public static synchronized void disarmWithStopReason(Context context, String reason) {
        SharedPreferences prefs = prefs(context);
        putStopReason(prefs, prefs.edit().putBoolean(KEY_ARMED, false), reason).commit();
    }

    /** A valid app start: arms and ends an earlier stop in one commit, for the same reason. */
    public static synchronized void armClearingStopReason(Context context) {
        prefs(context).edit()
                .putBoolean(KEY_ARMED, true)
                .remove(KEY_STOP_REASON)
                .remove(KEY_STOP_OWNER)
                .commit();
    }

    private static SharedPreferences.Editor putStopReason(SharedPreferences prefs,
            SharedPreferences.Editor editor, String reason) {
        editor.putString(KEY_STOP_REASON, reason);
        if (prefs.contains(KEY_OWNER)) {
            editor.putLong(KEY_STOP_OWNER, prefs.getLong(KEY_OWNER, 0));
        } else {
            editor.remove(KEY_STOP_OWNER);
        }
        return editor;
    }

    public static String getStopReason(Context context) {
        return prefs(context).getString(KEY_STOP_REASON, null);
    }

    /** Owner of the windows when tracking stopped; null when unknown. */
    public static Long getStopOwner(Context context) {
        SharedPreferences prefs = prefs(context);
        return prefs.contains(KEY_STOP_OWNER) ? prefs.getLong(KEY_STOP_OWNER, 0) : null;
    }

    public static synchronized void clearStopReason(Context context) {
        SharedPreferences prefs = prefs(context);
        if (prefs.contains(KEY_STOP_REASON) || prefs.contains(KEY_STOP_OWNER)) {
            prefs.edit().remove(KEY_STOP_REASON).remove(KEY_STOP_OWNER).commit();
        }
    }

    /**
     * Clears the stop reason only while it still belongs to the given owner, so a late request
     * for an earlier user cannot clear a newer user's stop.
     */
    public static synchronized boolean clearStopReasonIfOwner(Context context, Long owner) {
        if (getStopReason(context) == null) {
            return false;
        }
        Long current = getStopOwner(context);
        if (owner == null ? current != null : !owner.equals(current)) {
            return false;
        }
        clearStopReason(context);
        return true;
    }
}
