package com.marianhello.backgroundgeolocation;

import com.marianhello.bgloc.BackgroundGeolocationFacade;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;
import com.marianhello.bgloc.service.LocationServiceProxy;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mockito;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.lang.reflect.Field;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * stop(reason) from JS: "user" is persisted before the service is told to stop, every stop
 * disarms, other values store nothing; each stop makes earlier start requests stale exactly once.
 */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class FacadeStopReasonTest {
    private BackgroundGeolocationFacade facade;
    private LocationServiceProxy service;
    private boolean serviceStopped;
    private String reasonWhenServiceStopped;
    private boolean armedWhenServiceStopped;

    @Before
    public void setUp() throws Exception {
        TrackingScheduleStore.clearStopReason(RuntimeEnvironment.application);
        TrackingScheduleStore.save(RuntimeEnvironment.application, "[]", 919L);
        TrackingScheduleStore.setArmed(RuntimeEnvironment.application, true);
        serviceStopped = false;
        reasonWhenServiceStopped = null;
        armedWhenServiceStopped = true;
        // The real stop code without the constructor (it needs app resources); only the service
        // proxy is a mock that records the persisted state when it is told to stop.
        facade = Mockito.mock(BackgroundGeolocationFacade.class, Mockito.CALLS_REAL_METHODS);
        service = Mockito.mock(LocationServiceProxy.class);
        setField("mContext", RuntimeEnvironment.application);
        setField("mService", service);
        setField("logger", Mockito.mock(org.slf4j.Logger.class));
        Mockito.doAnswer(new Answer<Void>() {
            @Override
            public Void answer(InvocationOnMock invocation) {
                serviceStopped = true;
                reasonWhenServiceStopped = TrackingScheduleStore.getStopReason(RuntimeEnvironment.application);
                armedWhenServiceStopped = TrackingScheduleStore.isArmed(RuntimeEnvironment.application);
                return null;
            }
        }).when(service).stop();
    }

    @Test
    public void theUserReasonIsStoredAndTrackingDisarmedBeforeTheServiceStops() {
        facade.stop(TrackingScheduleStore.STOP_REASON_USER);

        assertTrue(serviceStopped);
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, reasonWhenServiceStopped);
        assertFalse(armedWhenServiceStopped);
        assertEquals(Long.valueOf(919L), TrackingScheduleStore.getStopOwner(RuntimeEnvironment.application));
    }

    // The reason used to be written before the disarm: a kill in between left it armed, and the
    // restarted service resumed tracking although the user had stopped it (seen on the emulator).
    @Test
    public void aUserStopDisarmsAndStoresTheReasonInOneWriteThatSurvivesAKill() {
        PersistedStopStates states = PersistedStopStates.record(RuntimeEnvironment.application);

        facade.stop(TrackingScheduleStore.STOP_REASON_USER);

        states.assertEveryWriteLeft(PersistedStopStates.state(false, TrackingScheduleStore.STOP_REASON_USER));
    }

    @Test
    public void aPlainStopDisarmsWithoutAReason() {
        facade.stop(null);

        assertTrue(serviceStopped);
        assertNull(reasonWhenServiceStopped);
        assertFalse(armedWhenServiceStopped);
    }

    @Test
    public void anUnknownReasonIsNotStored() {
        facade.stop("whatever");

        assertTrue(serviceStopped);
        assertNull(reasonWhenServiceStopped);
        assertFalse(armedWhenServiceStopped);
    }

    @Test
    public void aStopMakesEveryEarlierStartRequestStale() {
        long startRequestedAt = TrackingScheduleStore.stopGeneration();

        facade.stop(TrackingScheduleStore.STOP_REASON_USER);

        assertEquals(startRequestedAt + 1, TrackingScheduleStore.stopGeneration());
    }

    @Test
    public void aStopCountedByThePluginIsNotCountedAgain() {
        // The plugin counts the stop in JS call order; a start() JS called after it reads this
        // value, and must not become stale when the stop itself runs later on a worker thread.
        TrackingScheduleStore.newStopGeneration();
        long startRequestedAfterTheStop = TrackingScheduleStore.stopGeneration();

        facade.stopCounted(TrackingScheduleStore.STOP_REASON_USER);

        assertEquals(startRequestedAfterTheStop, TrackingScheduleStore.stopGeneration());
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, reasonWhenServiceStopped);
        assertFalse(armedWhenServiceStopped);
    }

    private void setField(String name, Object value) throws Exception {
        Field field = BackgroundGeolocationFacade.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(facade, value);
    }
}
