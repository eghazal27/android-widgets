package com.elias.snapshot;

import android.app.Activity;
import android.os.Bundle;

/**
 * Debug-only hook for ci/smoke.sh:
 *   am start -n com.elias.snapshot/.TestHookActivity --ez sentinel true --es do capture|delete_last
 * Finishes at once; the capture runs in the service after a short delay so this
 * (translucent) activity is gone and the app below is the foreground app.
 */
public class TestHookActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (getIntent().hasExtra("sentinel")) {
            boolean on = getIntent().getBooleanExtra("sentinel", false);
            getSharedPreferences(SnapService.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(SnapService.PREF_SENTINEL, on).commit();
            EventLog.add(this, "test: sentinel " + on);
            if (SnapService.instance != null) SnapService.instance.applySentinel();
        }
        String what = getIntent().getStringExtra("do");
        if ("capture".equals(what)) {
            if (SnapService.instance != null) SnapService.instance.captureDelayed("test", 800);
            else EventLog.add(this, "test: service not running");
        } else if ("delete_last".equals(what)) {
            Saver.deleteLast(this);
        }
        finish();
    }
}
