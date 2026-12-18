package com.marianhello.bgloc;

import com.marianhello.bgloc.data.BackgroundLocation;
import com.marianhello.bgloc.data.LocationDAO;
import com.marianhello.logging.LoggerManager;

import org.json.JSONArray;
import org.json.JSONException;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * Location task to post/sync locations from location providers
 *
 * All locations updates are recorded in local db at all times.
 * Also location is also send to all messenger clients.
 *
 * If option.url is defined, each location is also immediately posted.
 * If post is successful, the location is deleted from local db.
 * All failed to post locations are coalesced and send in some time later in one single batch.
 * Batch sync takes place only when number of failed to post locations reaches syncTreshold.
 *
 * If only option.syncUrl is defined, locations are send only in single batch,
 * when number of locations reaches syncTreshold.
 *
 */
public class PostLocationTask {
    private final LocationDAO mLocationDAO;
    private final AuthFailureCounter mAuthFailures = new AuthFailureCounter();
    private final PostLocationTaskListener mTaskListener;
    private final ConnectivityListener mConnectivityListener;

    private final ExecutorService mExecutor;

    private volatile boolean mHasConnectivity = true;
    private volatile Config mConfig;

    private org.slf4j.Logger logger;

    public interface PostLocationTaskListener
    {
        void onSyncRequested();
        void onRequestedAbortUpdates();
        void onHttpAuthorizationUpdates();
        /** Several 401 responses in a row (see AuthFailureCounter). */
        void onRepeatedHttpAuthorizationFailures();
    }

    /** Optional gate checked right before uploading (e.g. tracking windows). */
    public interface UploadGuard
    {
        boolean isUploadAllowed();

        /**
         * Fixes taken before this time belong to an earlier tracking window: they are deleted
         * unsent (see LocationRetention). Only asked while isUploadAllowed() is true.
         */
        long oldestUploadableTime();
    }

    private volatile UploadGuard mUploadGuard;

    public PostLocationTask(LocationDAO dao, PostLocationTaskListener taskListener,
                            ConnectivityListener connectivityListener) {
        logger = LoggerManager.getLogger(PostLocationTask.class);
        logger.info("Creating PostLocationTask");

        mLocationDAO = dao;
        mTaskListener = taskListener;
        mConnectivityListener = connectivityListener;

        mExecutor = Executors.newSingleThreadExecutor();
    }

    public void setUploadGuard(UploadGuard guard) {
        mUploadGuard = guard;
    }

    public void setConfig(Config config) {
        mConfig = config;
    }

    public void setHasConnectivity(boolean hasConnectivity) {
        mHasConnectivity = hasConnectivity;
    }

    /** Forgets 401 responses of an earlier start (possibly another user's session). */
    public void resetAuthFailures() {
        mAuthFailures.reset();
    }

    public void clearQueue() {
        try {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    mLocationDAO.deleteUnpostedLocations();
                }
            });
        } catch (RejectedExecutionException ex) {
            // Already shut down (service destroyed with a command still queued): delete inline,
            // so nothing unposted survives to be uploaded later.
            mLocationDAO.deleteUnpostedLocations();
        }
    }

    /**
     * Uploads the unsent fixes (SYNC_PENDING) of the current tracking window, oldest first, if
     * an upload is allowed now (armed, inside a window, network, url). Fixes of an earlier
     * window are deleted instead. Safe to call any time; temporary failures keep the rows.
     */
    public void flushPending() {
        try {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    postPending();
                }
            });
        } catch (RejectedExecutionException ex) {
            // Shut down: the rows stay stored for the next start.
        }
    }

    public void add(final BackgroundLocation location) {
        if (mConfig == null) {
            logger.warn("PostLocationTask has no config. Did you called setConfig? Skipping location.");
            return;
        }

        long locationId = mLocationDAO.persistLocation(location);
        location.setLocationId(locationId);

        try {
            mExecutor.execute(new Runnable() {
                @Override
                public void run() {
                    post(location);
                }
            });
        } catch (RejectedExecutionException ex) {
            mLocationDAO.updateLocationForSync(locationId);
        }
    }

    public void shutdown() {
        shutdown(60);
    }

    public void shutdown(int waitSeconds) {
        mExecutor.shutdown();
        try {
            if (!mExecutor.awaitTermination(waitSeconds, TimeUnit.SECONDS)) {
                mExecutor.shutdownNow();
                mLocationDAO.deleteUnpostedLocations();
            }
        } catch (InterruptedException e) {
            mExecutor.shutdownNow();
        }
    }

    private void post(final BackgroundLocation location) {
        long locationId = location.getLocationId();

        UploadGuard guard = mUploadGuard;
        if (guard != null && !guard.isUploadAllowed()) {
            // Queued fix reached the front after the upload window closed (or after a stop):
            // drop it, never sent later.
            mLocationDAO.deleteLocationById(locationId);
            return;
        }
        if (guard != null && location.getTime() < guard.oldestUploadableTime()) {
            // Taken before the current window opened (e.g. a cached fix): never uploaded.
            logger.debug("Dropping location taken before the current tracking window");
            mLocationDAO.deleteLocationById(locationId);
            return;
        }

        if (mHasConnectivity && mConfig.hasValidUrl()) {
            // Older unsent fixes first: the server must never get an older fix after a newer one.
            if (postPending() && postLocation(location) != RETRY) {
                // Sent, or refused by the server for good (see postLocation): not kept.
                mLocationDAO.deleteLocationById(locationId);

                return; // if posted successfully do nothing more
            } else {
                mLocationDAO.updateLocationForSync(locationId);
            }
        } else {
            mLocationDAO.updateLocationForSync(locationId);
        }

        if (mConfig.hasValidSyncUrl()) {
            long syncLocationsCount = mLocationDAO.getLocationsForSyncCount(System.currentTimeMillis());
            if (syncLocationsCount >= mConfig.getSyncThreshold()) {
                logger.debug("Attempt to sync locations: {} threshold: {}", syncLocationsCount, mConfig.getSyncThreshold());
                mTaskListener.onSyncRequested();
            }
        }
    }

    /**
     * Executor thread only. Posts the SYNC_PENDING fixes oldest first and deletes each one sent.
     * A row the server refuses for good is dropped, so it cannot block every later upload.
     * @return true when nothing unsent is left; false when not allowed now or a post failed
     *     temporarily (the remaining rows stay SYNC_PENDING for the next attempt).
     */
    private boolean postPending() {
        Config config = mConfig;
        if (config == null || !config.hasValidUrl() || !mHasConnectivity) {
            return false;
        }
        UploadGuard guard = mUploadGuard;
        if (guard != null && !guard.isUploadAllowed()) {
            return false;
        }
        long oldest = guard != null ? guard.oldestUploadableTime() : Long.MIN_VALUE;
        List<BackgroundLocation> pending = new ArrayList<BackgroundLocation>();
        for (BackgroundLocation stored : mLocationDAO.getValidLocations()) {
            if (stored.getStatus() != BackgroundLocation.SYNC_PENDING) {
                continue;
            }
            if (stored.getTime() < oldest) {
                // An earlier window's fix (e.g. yesterday's): deleted, never uploaded today.
                mLocationDAO.deleteLocationById(stored.getLocationId());
            } else {
                pending.add(stored);
            }
        }
        Collections.sort(pending, new Comparator<BackgroundLocation>() {
            @Override
            public int compare(BackgroundLocation a, BackgroundLocation b) {
                return a.getTime() < b.getTime() ? -1 : (a.getTime() == b.getTime() ? 0 : 1);
            }
        });
        for (BackgroundLocation stored : pending) {
            if (postLocation(stored) == RETRY) {
                return false;
            }
            mLocationDAO.deleteLocationById(stored.getLocationId());
        }
        return true;
    }

    /** postLocation() results. */
    static final int SENT = 0;
    /** Temporary (network, auth, server, configuration): keep the fix and stop for now. */
    static final int RETRY = 1;
    /** The server refused this fix itself, or it cannot be encoded: retrying cannot help. */
    static final int REJECTED = 2;

    /**
     * Only payload-specific refusals count as REJECTED. Auth and endpoint errors (401, 403,
     * 404, ...) would hit every row, so they are retried rather than dropping the backlog.
     */
    static boolean isRejectedByServer(int responseCode) {
        return responseCode == 400 || responseCode == 409 || responseCode == 413 || responseCode == 422;
    }

    private int postLocation(BackgroundLocation location) {
        logger.debug("Executing PostLocationTask#postLocation");
        JSONArray jsonLocations = new JSONArray();

        try {
            jsonLocations.put(mConfig.getTemplate().locationToJson(location));
        } catch (JSONException e) {
            logger.warn("Location to json failed, dropping it: {}", location.toString());
            return REJECTED;
        }

        String url = mConfig.getUrl();
        logger.debug("Posting json to url: {} headers: {}", url, mConfig.getHttpHeaders());
        int responseCode;

        try {
            responseCode = HttpPostService.postJSON(url, jsonLocations, mConfig.getHttpHeaders(), mConfig.getUseWebViewCookieStore());
        } catch (Exception e) {
            mHasConnectivity = mConnectivityListener.hasConnectivity();
            logger.warn("Error while posting locations: {}", e.getMessage());
            return RETRY;
        }

        if (responseCode == 285) {
            // Okay, but we don't need to continue sending these

            logger.debug("Location was sent to the server, and received an \"HTTP 285 Updates Not Required\"");

            if (mTaskListener != null)
                mTaskListener.onRequestedAbortUpdates();
        }

        if (responseCode == 401) {
            if (mTaskListener != null)
                mTaskListener.onHttpAuthorizationUpdates();
        }

        if (mAuthFailures.onResponse(responseCode) && mTaskListener != null) {
            mTaskListener.onRepeatedHttpAuthorizationFailures();
        }

        // All 2xx statuses are okay
        boolean isStatusOkay = responseCode >= 200 && responseCode < 300;

        if (isStatusOkay) {
            return SENT;
        }
        if (isRejectedByServer(responseCode)) {
            logger.warn("Server refused location (responseCode: {}): dropping it", responseCode);
            return REJECTED;
        }
        logger.warn("Server error while posting locations responseCode: {}", responseCode);
        return RETRY;
    }
}
