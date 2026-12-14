package com.marianhello.backgroundgeolocation;

import android.content.Context;
import android.content.SharedPreferences;

import com.marianhello.bgloc.schedule.TrackingScheduleStore;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

/**
 * Records the stored (armed, stop reason) pair after every write to the tracking store. A write
 * is what survives a process kill, so each recorded pair is a state the next process can find.
 * Writes on the test (main) thread notify synchronously; the non-empty check guards that.
 */
final class PersistedStopStates implements SharedPreferences.OnSharedPreferenceChangeListener {
    private final Context context;
    private final SharedPreferences prefs;
    private final List<String> states = new ArrayList<>();

    private PersistedStopStates(Context context) {
        this.context = context;
        // Same file and mode as TrackingScheduleStore, so the same SharedPreferences instance.
        this.prefs = context.getSharedPreferences("bgloc_tracking_schedule", Context.MODE_MULTI_PROCESS);
    }

    static PersistedStopStates record(Context context) {
        PersistedStopStates recorder = new PersistedStopStates(context);
        recorder.prefs.registerOnSharedPreferenceChangeListener(recorder);
        return recorder;
    }

    static String state(boolean armed, String reason) {
        return "armed=" + armed + " reason=" + reason;
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences sharedPreferences, String key) {
        states.add(state(TrackingScheduleStore.isArmed(context), TrackingScheduleStore.getStopReason(context)));
    }

    /** Stops recording and asserts that every write left exactly the expected state. */
    void assertEveryWriteLeft(String expected) {
        prefs.unregisterOnSharedPreferenceChangeListener(this);
        assertFalse("no write was recorded", states.isEmpty());
        for (String state : states) {
            assertEquals("a kill after this write would leave: " + states, expected, state);
        }
    }
}
