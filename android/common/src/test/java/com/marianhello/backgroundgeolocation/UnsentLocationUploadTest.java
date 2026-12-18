package com.marianhello.backgroundgeolocation;

import com.marianhello.bgloc.Config;
import com.marianhello.bgloc.ConnectivityListener;
import com.marianhello.bgloc.PostLocationTask;
import com.marianhello.bgloc.data.BackgroundLocation;
import com.marianhello.bgloc.data.LocationDAO;
import com.marianhello.bgloc.data.sqlite.SQLiteLocationDAO;
import com.marianhello.bgloc.data.sqlite.SQLiteOpenHelper;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Unsent fixes are kept and uploaded later, oldest first, never outside a tracking window.
 * A real local HTTP endpoint and the real SQLite store: the rows that survive are the proof.
 * (PostLocationTaskTest runs on sdk 30, which Robolectric skips on this Java 8 build.)
 */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class UnsentLocationUploadTest {
    private static final String CRLF = "\r\n";

    private ServerSocket server;
    /** Fix times: half an hour ago, inside the default window of setUp(). */
    private static final long T = System.currentTimeMillis() - 1_800_000L;

    private final List<String> bodies = Collections.synchronizedList(new ArrayList<String>());
    private volatile int status = 200;
    /** When set: requests whose body contains it get rejectStatus instead of status. */
    private volatile String rejectBodyContaining;
    private volatile int rejectStatus;
    private LocationDAO dao;

    @Before
    public void setUp() throws Exception {
        server = new ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"));
        Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!server.isClosed()) {
                    try {
                        Socket socket = server.accept();
                        try {
                            String body = readBody(socket.getInputStream());
                            bodies.add(body);
                            String marker = rejectBodyContaining;
                            int code = marker != null && body.contains(marker) ? rejectStatus : status;
                            OutputStream out = socket.getOutputStream();
                            String response = "HTTP/1.1 " + code + " X" + CRLF
                                    + "Content-Length: 0" + CRLF
                                    + "Connection: close" + CRLF + CRLF;
                            out.write(response.getBytes("US-ASCII"));
                            out.flush();
                        } finally {
                            socket.close();
                        }
                    } catch (IOException closed) {
                        return;
                    }
                }
            }
        });
        serverThread.setDaemon(true);
        serverThread.start();
        // a fresh helper: the getHelper() singleton holds a connection of an earlier test environment
        dao = new SQLiteLocationDAO(new SQLiteOpenHelper(RuntimeEnvironment.application).getWritableDatabase());
        dao.deleteAllLocations();
        // Default: armed, inside a window (the service's real upload gate reads this state).
        setWindow(System.currentTimeMillis() - 3_600_000L, System.currentTimeMillis() + 3_600_000L);
        TrackingScheduleStore.setArmed(RuntimeEnvironment.application, true);
    }

    @After
    public void tearDown() {
        try {
            server.close();
        } catch (IOException ignored) {
            // test cleanup only
        }
    }

    @Test
    public void storedFixesAreUploadedOldestFirstOnceAWindowAllowsIt() throws Exception {
        storeUnsent(T + 3_000L);
        storeUnsent(T + 1_000L);
        storeUnsent(T + 2_000L);
        PostLocationTask task = task();

        task.flushPending();
        task.shutdown(10);

        assertEquals(3, bodies.size());
        assertTrue(bodies.get(0), bodies.get(0).contains("\"time\":" + (T + 1_000L)));
        assertTrue(bodies.get(1), bodies.get(1).contains("\"time\":" + (T + 2_000L)));
        assertTrue(bodies.get(2), bodies.get(2).contains("\"time\":" + (T + 3_000L)));
        assertEquals("sent rows are removed", 0, count(BackgroundLocation.SYNC_PENDING));
    }

    @Test
    public void nothingIsUploadedOutsideAWindowAndALateFixIsDropped() throws Exception {
        setWindow(System.currentTimeMillis() - 7_200_000L, System.currentTimeMillis() - 3_600_000L);
        storeUnsent(T + 1_000L);
        storeUnsent(T + 2_000L);
        PostLocationTask task = task();

        task.flushPending();
        task.add(fix(T + 3_000L)); // a fix that reaches the queue front after the window closed
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals("not sent; the service's retention pass deletes these", 2, count(BackgroundLocation.SYNC_PENDING));
        assertEquals("the late fix is dropped at once", 0, count(BackgroundLocation.POST_PENDING));
    }

    // Consent: a user Stop, a switch away from live or a logout disarms. Their stored fixes are
    // deleted by the app; should that delete fail, they must still never be sent.
    @Test
    public void nothingIsUploadedWhileDisarmedEvenInsideAWindow() throws Exception {
        TrackingScheduleStore.setArmed(RuntimeEnvironment.application, false);
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();

        task.flushPending();
        task.add(fix(T + 3_000L));
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals(1, count(BackgroundLocation.SYNC_PENDING));
        assertEquals(0, count(BackgroundLocation.POST_PENDING));
    }

    @Test
    public void aNewFixIsSentAfterTheOlderBacklog() throws Exception {
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();

        task.add(fix(T + 5_000L));
        task.shutdown(10);

        assertEquals(2, bodies.size());
        assertTrue(bodies.get(0), bodies.get(0).contains("\"time\":" + (T + 1_000L)));
        assertTrue(bodies.get(1), bodies.get(1).contains("\"time\":" + (T + 5_000L)));
        assertEquals(0, count(BackgroundLocation.SYNC_PENDING));
        assertEquals(0, count(BackgroundLocation.POST_PENDING));
    }

    @Test
    public void aFailedUploadKeepsTheBacklogAndTheNewFix() throws Exception {
        status = 503;
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();

        task.add(fix(T + 5_000L));
        task.shutdown(10);

        assertEquals("stops at the first failure", 1, bodies.size());
        assertEquals(2, count(BackgroundLocation.SYNC_PENDING));
    }

    // A fix the server refuses for good (here an old timestamp after a clock jump) must not
    // block every later upload: it is dropped and the rest goes on, oldest first.
    @Test
    public void aFixTheServerRefusesIsDroppedAndDoesNotBlockLaterUploads() throws Exception {
        rejectBodyContaining = "\"time\":" + (T + 1_000L);
        rejectStatus = 400;
        storeUnsent(T + 2_000L);
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();

        task.add(fix(T + 5_000L));
        task.shutdown(10);

        assertEquals(3, bodies.size());
        assertTrue(bodies.get(0), bodies.get(0).contains("\"time\":" + (T + 1_000L)));
        assertTrue(bodies.get(1), bodies.get(1).contains("\"time\":" + (T + 2_000L)));
        assertTrue(bodies.get(2), bodies.get(2).contains("\"time\":" + (T + 5_000L)));
        assertEquals(0, count(BackgroundLocation.SYNC_PENDING));
        assertEquals(0, count(BackgroundLocation.POST_PENDING));
    }

    // Auth or endpoint errors hit every row: nothing is dropped, everything waits.
    @Test
    public void authOrEndpointErrorsKeepTheWholeBacklog() throws Exception {
        for (int code : new int[] {401, 403, 404, 429}) {
            bodies.clear();
            dao.deleteAllLocations();
            rejectBodyContaining = "\"time\":" + (T + 1_000L);
            rejectStatus = code;
            storeUnsent(T + 1_000L);
            storeUnsent(T + 2_000L);
            PostLocationTask task = task();

            task.add(fix(T + 5_000L));
            task.shutdown(10);

            assertEquals("HTTP " + code + ": stops at the first row", 1, bodies.size());
            assertEquals("HTTP " + code + ": all kept", 3, count(BackgroundLocation.SYNC_PENDING));
        }
    }

    @Test
    public void withoutNetworkNothingIsSentAndTheBacklogIsKept() throws Exception {
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();
        task.setHasConnectivity(false);

        task.flushPending();
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals(1, count(BackgroundLocation.SYNC_PENDING));
    }

    // The requirement: a workday's fixes are never uploaded on a later day. Fixes taken before
    // the current window opened are deleted, the current window's are sent.
    @Test
    public void fixesOfAnEarlierWindowAreDeletedAndNeverUploadedInTheNextOne() throws Exception {
        long now = System.currentTimeMillis();
        long yesterday = now - 20L * 3_600_000L;
        com.marianhello.bgloc.schedule.TrackingScheduleStore.save(RuntimeEnvironment.application,
                "[{\"start\":" + (yesterday - 3_600_000L) + ",\"end\":" + (yesterday + 3_600_000L) + "},"
                + "{\"start\":" + (now - 3_600_000L) + ",\"end\":" + (now + 3_600_000L) + "}]", 7L);
        storeUnsent(yesterday);
        storeUnsent(yesterday + 60_000L);
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();

        task.flushPending();
        task.shutdown(10);

        assertEquals("only today's fix is sent", 1, bodies.size());
        assertTrue(bodies.get(0), bodies.get(0).contains("\"time\":" + (T + 1_000L)));
        assertEquals("yesterday's are gone, not waiting", 0, count(BackgroundLocation.SYNC_PENDING));
    }

    @Test
    public void aFailedUploadDoesNotKeepAnEarlierWindowsFixes() throws Exception {
        status = 503;
        storeUnsent(System.currentTimeMillis() - 20L * 3_600_000L);
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();

        task.flushPending();
        task.shutdown(10);

        assertEquals("only today's fix was tried", 1, bodies.size());
        assertTrue(bodies.get(0), bodies.get(0).contains("\"time\":" + (T + 1_000L)));
        assertEquals("today's waits for a retry in this window", 1, count(BackgroundLocation.SYNC_PENDING));
    }

    // A cached fix delivered at the window start can carry a time before it: outside working hours.
    @Test
    public void aNewFixTakenBeforeTheWindowOpenedIsNotUploaded() throws Exception {
        PostLocationTask task = task();

        task.add(fix(System.currentTimeMillis() - 2L * 3_600_000L));
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals(0, count(BackgroundLocation.SYNC_PENDING));
        assertEquals(0, count(BackgroundLocation.POST_PENDING));
    }

    @Test
    public void withoutAConfiguredEndpointNothingIsSentAndTheBacklogIsKept() throws Exception {
        storeUnsent(T + 1_000L);
        PostLocationTask task = task();
        Config config = Config.getDefault();
        config.setUrl("");
        task.setConfig(config);

        task.flushPending();
        task.add(fix(T + 2_000L));
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals(2, count(BackgroundLocation.SYNC_PENDING));
    }

    // Uploads carry the session of whoever is logged in: the previous user's fixes must be gone
    // before a window of the new user can open the upload gate.
    @Test
    public void anotherUsersStoredFixesAreNeverUploadedInTheNewUsersWindow() throws Exception {
        storeUnsent(T + 1_000L);
        storeUnsent(T + 2_000L);
        long now = System.currentTimeMillis();

        com.marianhello.bgloc.schedule.ScheduleEvaluator.saveWindows(RuntimeEnvironment.application,
                "[{\"start\":" + (now - 3_600_000L) + ",\"end\":" + (now + 3_600_000L) + "}]", 8L, dao);
        PostLocationTask task = task();
        task.flushPending();
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals(0, count(BackgroundLocation.SYNC_PENDING));
        assertEquals(0, count(BackgroundLocation.POST_PENDING));
    }

    // A stale schedule (list expired): the fixes are held but not sent. Only the app's fresh
    // windows can put them back into an open window, and then they are uploaded.
    @Test
    public void heldFixesAreUploadedOnlyAfterAFreshPushPutsThemInAnOpenWindow() throws Exception {
        long now = System.currentTimeMillis();
        setWindow(now - 3L * 3_600_000L, now - 1_200_000L);
        storeUnsent(T + 1_000L);
        PostLocationTask stale = task();
        stale.flushPending();
        stale.shutdown(10);
        assertEquals("expired list: nothing sent", 0, bodies.size());
        assertEquals("but kept", 1, count(BackgroundLocation.SYNC_PENDING));

        com.marianhello.bgloc.schedule.ScheduleEvaluator.saveWindows(RuntimeEnvironment.application,
                "[{\"start\":" + (now - 3_600_000L) + ",\"end\":" + (now + 3_600_000L) + "}]", 7L, dao);
        PostLocationTask fresh = task();
        fresh.flushPending();
        fresh.shutdown(10);

        assertEquals(1, bodies.size());
        assertEquals(0, count(BackgroundLocation.SYNC_PENDING));
    }

    // A fix stamped after the open window's end (clock set back) is not this window's fix.
    @Test
    public void aFixStampedAfterTheWindowEndIsDeletedNotUploaded() throws Exception {
        long now = System.currentTimeMillis();
        setWindow(now - 3_600_000L, now + 3_600_000L);
        storeUnsent(now + 2L * 3_600_000L);
        PostLocationTask task = task();

        task.flushPending();
        task.shutdown(10);

        assertEquals(0, bodies.size());
        assertEquals(0, count(BackgroundLocation.SYNC_PENDING));
    }

    private PostLocationTask task() {
        PostLocationTask task = new PostLocationTask(dao,
                Mockito.mock(PostLocationTask.PostLocationTaskListener.class),
                new ConnectivityListener() {
                    @Override
                    public boolean hasConnectivity() {
                        return true;
                    }
                });
        Config config = Config.getDefault();
        config.setUrl("http://127.0.0.1:" + server.getLocalPort() + "/locations");
        task.setConfig(config);
        task.setUploadGuard(new PostLocationTask.UploadGuard() {
            @Override
            public boolean isUploadAllowed() {
                return TrackingScheduleStore.isUploadAllowed(RuntimeEnvironment.application, System.currentTimeMillis());
            }

            @Override
            public boolean isUploadable(long fixTimeMs) {
                return com.marianhello.bgloc.schedule.LocationRetention.isUploadable(
                        TrackingScheduleStore.load(RuntimeEnvironment.application), fixTimeMs, System.currentTimeMillis());
            }
        });
        return task;
    }

    private static void setWindow(long start, long end) throws org.json.JSONException {
        TrackingScheduleStore.save(RuntimeEnvironment.application,
                "[{\"start\":" + start + ",\"end\":" + end + "}]", 7L);
    }

    private static BackgroundLocation fix(long time) {
        BackgroundLocation fix = new BackgroundLocation();
        fix.setTime(time);
        fix.setLatitude(52.52);
        fix.setLongitude(13.40);
        return fix;
    }

    private void storeUnsent(long time) {
        dao.updateLocationForSync(dao.persistLocation(fix(time)));
    }

    private int count(int status) {
        int count = 0;
        for (BackgroundLocation stored : dao.getAllLocations()) {
            if (stored.getStatus() == status) {
                count++;
            }
        }
        return count;
    }

    /** Minimal HTTP/1.1 request reader: headers up to the blank line, then Content-Length bytes. */
    private static String readBody(InputStream in) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            head.write(b);
            byte[] h = head.toByteArray();
            int n = h.length;
            if (n >= 4 && h[n - 4] == 13 && h[n - 3] == 10 && h[n - 2] == 13 && h[n - 1] == 10) {
                break;
            }
        }
        int length = 0;
        for (String line : head.toString("US-ASCII").split(CRLF)) {
            if (line.toLowerCase(Locale.US).startsWith("content-length:")) {
                length = Integer.parseInt(line.substring("content-length:".length()).trim());
            }
        }
        byte[] body = new byte[length];
        int read = 0;
        while (read < length) {
            int n = in.read(body, read, length - read);
            if (n < 0) {
                break;
            }
            read += n;
        }
        return new String(body, 0, read, "UTF-8");
    }
}
