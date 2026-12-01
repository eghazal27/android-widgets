package com.elias.lockbar;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.widget.Toast;

/**
 * Double-tap to sleep (specs/double-tap.md): every trigger (widget, tile, shortcut, Quick Tap
 * icon, experimental detector) ends here. Locks through the accessibility service, which locks
 * at once and ignores the "lock after timeout" grace period.
 */
final class Sleep {
    static final String PREF_OUTLINE = "sleep_widget_outline";
    static final String PREF_ICON = "sleep_icon";
    static final String PREF_DTS_HOME = "dts_home";
    static final String PREF_DTS_LOCK = "dts_lock";

    private Sleep() { }

    static boolean now(Context ctx, String why) {
        Context app = ctx.getApplicationContext();
        LockBarService s = LockBarService.instance;
        boolean ok = false;
        if (s == null) {
            Toast.makeText(app, "Turn on SlimMediaPlayer's accessibility service", Toast.LENGTH_LONG).show();
        } else {
            try {
                ok = s.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN);
            } catch (RuntimeException e) {
                ok = false;
            }
            if (!ok) Toast.makeText(app, "Could not lock the screen", Toast.LENGTH_SHORT).show();
        }
        EventLog.add(app, "sleep: " + why + " -> " + (ok ? "ok" : s == null ? "failed (service off)" : "failed"));
        return ok;
    }
}
