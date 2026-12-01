package com.elias.lockbar;

import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;

/** Tap on the nav row: open the navigation app; if the keyguard stays up, ask to unlock first. */
final class NavLauncher {
    private NavLauncher() { }

    static void tap(Context ctx, NavState s, KeyguardManager km, Handler main,
                    java.util.function.BooleanSupplier covered) {
        if (s == null) return;
        boolean ok = launch(ctx, s.contentIntent, s.pkg);
        EventLog.add(ctx, "nav: tap -> " + (ok ? "sent" : "failed"));
        if (!ok) return;
        main.postDelayed(() -> {
            if (km == null || !km.isKeyguardLocked()) return;
            // Maps may show over the keyguard: an app window covering it means it came to the front.
            if (covered != null && covered.getAsBoolean()) {
                EventLog.add(ctx, "nav: tap -> shown over keyguard");
                return;
            }
            try {
                Intent i = new Intent(ctx, UnlockActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        .putExtra(UnlockActivity.EXTRA_PI, s.contentIntent)
                        .putExtra(UnlockActivity.EXTRA_PKG, s.pkg);
                ctx.startActivity(i);
                EventLog.add(ctx, "nav: tap -> unlock");
            } catch (RuntimeException e) {
                EventLog.add(ctx, "nav: tap -> failed (unlock: " + e.getClass().getSimpleName() + ")");
            }
        }, 1000);
    }

    /**
     * The nav row's end button (second tap): fire the navigation app's own "Exit navigation" action.
     * Usually a broadcast / service, so it works while locked. Logs only the outcome.
     */
    static void exit(Context ctx, NavState s) {
        PendingIntent pi = s == null ? null : s.exitIntent;
        if (pi == null) {
            EventLog.add(ctx, "nav: exit -> no action");
            return;
        }
        try {
            ActivityOptions o = ActivityOptions.makeBasic();
            o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
            pi.send(ctx, 0, null, null, null, null, o.toBundle());
            EventLog.add(ctx, "nav: exit -> sent");
        } catch (Exception e) {
            EventLog.add(ctx, "nav: exit -> failed (" + e.getClass().getSimpleName() + ")");
        }
    }

    @SuppressWarnings("deprecation")
    static boolean launch(Context ctx, PendingIntent pi, String pkg) {
        if (pi != null) {
            try {
                ActivityOptions o = ActivityOptions.makeBasic();
                o.setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                pi.send(ctx, 0, null, null, null, null, o.toBundle());
                return true;
            } catch (Exception ignored) { }
        }
        try {
            Intent i = pkg == null ? null : ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
