package com.elias.lockbar;

import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Debug-only target of the fake navigation notification's actions (ci/smoke.sh): "exit" cancels the
 * notification like Maps' "Exit navigation" and logs "test nav: exit received"; "mute" only logs.
 */
public class NavExitTestReceiver extends BroadcastReceiver {
    static PendingIntent pending(Context c, String what) {
        Intent i = new Intent(c, NavExitTestReceiver.class).setAction("com.elias.lockbar.TEST_NAV_" + what);
        return PendingIntent.getBroadcast(c, what.hashCode(), i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public void onReceive(Context c, Intent in) {
        String a = in.getAction() == null ? "" : in.getAction();
        if (a.endsWith("_exit")) {
            NotificationManager nm = c.getSystemService(NotificationManager.class);
            if (nm != null) nm.cancel(TestPlayerActivity.NAV_ID);
            EventLog.add(c, "test nav: exit received");
        } else {
            EventLog.add(c, "test nav: mute received");
        }
    }
}
