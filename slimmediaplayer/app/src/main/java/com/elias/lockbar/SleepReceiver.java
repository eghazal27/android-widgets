package com.elias.lockbar;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives the sleep widget's clicks (explicit, not exported). */
public class SleepReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        SleepGesture.tap(context);
    }
}
