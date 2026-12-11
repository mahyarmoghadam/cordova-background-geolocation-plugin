package com.marianhello.backgroundgeolocation;

import com.marianhello.bgloc.BackgroundGeolocationFacade;
import com.marianhello.bgloc.schedule.TrackingScheduleStore;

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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNull;

/** stop(reason) from JS: "user" is persisted before stop() runs; other values store nothing. */
@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 28, manifest = org.robolectric.annotation.Config.NONE)
public class FacadeStopReasonTest {
    private BackgroundGeolocationFacade facade;
    private boolean stopped;
    private String reasonWhenStopped;

    @Before
    public void setUp() throws Exception {
        TrackingScheduleStore.clearStopReason(RuntimeEnvironment.application);
        TrackingScheduleStore.save(RuntimeEnvironment.application, "[]", 919L);
        TrackingScheduleStore.setArmed(RuntimeEnvironment.application, true);
        stopped = false;
        reasonWhenStopped = null;
        // Real stop(reason) without the constructor (it needs app resources); stop() only
        // records what was persisted at that moment. The real stop()'s disarm is covered by
        // TrackingStopTest and the emulator runs, not here.
        facade = Mockito.mock(BackgroundGeolocationFacade.class, Mockito.CALLS_REAL_METHODS);
        Field context = BackgroundGeolocationFacade.class.getDeclaredField("mContext");
        context.setAccessible(true);
        context.set(facade, RuntimeEnvironment.application);
        Mockito.doAnswer(new Answer<Void>() {
            @Override
            public Void answer(InvocationOnMock invocation) {
                stopped = true;
                reasonWhenStopped = TrackingScheduleStore.getStopReason(RuntimeEnvironment.application);
                return null;
            }
        }).when(facade).stop();
    }

    @Test
    public void theUserReasonIsStoredBeforeStopping() {
        facade.stop(TrackingScheduleStore.STOP_REASON_USER);

        assertTrue(stopped);
        assertEquals(TrackingScheduleStore.STOP_REASON_USER, reasonWhenStopped);
        assertEquals(Long.valueOf(919L), TrackingScheduleStore.getStopOwner(RuntimeEnvironment.application));
    }

    @Test
    public void aPlainStopDisarmsWithoutAReason() {
        facade.stop(null);

        assertTrue(stopped);
        assertNull(reasonWhenStopped);
    }

    @Test
    public void anUnknownReasonIsNotStored() {
        facade.stop("whatever");

        assertTrue(stopped);
        assertNull(reasonWhenStopped);
    }
}
