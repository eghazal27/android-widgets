package com.elias.snapshot;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** "Capture" action of the ongoing notification (not exported). */
public class ActionReceiver extends BroadcastReceiver {
    static final String ACTION_CAPTURE = "com.elias.snapshot.CAPTURE";

    @Override
    public void onReceive(Context ctx, Intent intent) {
        if (!ACTION_CAPTURE.equals(intent.getAction())) return;
        if (SnapService.instance != null) SnapService.instance.capture("notification");
        else MainActivity.openSetup(ctx);
    }
}
