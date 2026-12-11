/*
According to apache license

This is fork of christocracy cordova-plugin-background-geolocation plugin
https://github.com/christocracy/cordova-plugin-background-geolocation

This is a new class
*/

package com.marianhello.bgloc;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.marianhello.bgloc.schedule.ScheduleEvaluator;

/**
 * BootCompletedReceiver class
 */
public class BootCompletedReceiver extends BroadcastReceiver {
    private static final String TAG = BootCompletedReceiver.class.getName();

    @Override
    public void onReceive(Context context, Intent intent) {
        Log.d(TAG, "Received boot completed");
        // A boot is never an explicit start: it only resumes tracking that is still armed (its
        // window now, or the alarm for the next one). startOnBoot therefore cannot start tracking
        // after a stop, logout or session stop; only the app's own start() arms it again.
        ScheduleEvaluator.evaluate(context, false);
    }
}
