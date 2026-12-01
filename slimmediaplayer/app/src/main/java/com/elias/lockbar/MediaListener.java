package com.elias.lockbar;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.util.HashMap;
import java.util.Map;

/**
 * Its grant lets us call MediaSessionManager.getActiveSessions() (the original reason it exists).
 * It also reads navigation notifications of Google Maps (and Waze when enabled) for the nav row
 * of the pill (specs/nav-pill.md). The package allow-list is the FIRST check of every callback:
 * no other app's notification content is ever read. Debug builds also allow their own package
 * (the CI smoke test posts a fake navigation notification).
 */
public class MediaListener extends NotificationListenerService {

    static final String MAPS = "com.google.android.apps.maps";
    static final String WAZE = "com.waze";
    static final String PREF_NAV = "nav_maps";
    static final String PREF_WAZE = "nav_waze";
    /** "Show exit button" on the nav row (Navigation tab), default on. */
    static final String PREF_NAV_EXIT = "nav_exit";
    private static final long UPDATE_LOG_MS = 10_000;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile NavState current;
    private static volatile Runnable sink;
    private static MediaListener instance;

    private final Map<String, NavState> navs = new HashMap<>();
    private long lastUpdateLog;
    private boolean debuggable;

    /** The navigation state to show, or null. */
    static NavState current() { return current; }

    /** LockBarService registers here; called on the main thread after every change. */
    static void setSink(Runnable r) { sink = r; }

    /** Toggle changed in MainActivity: rebuild from the active notifications. */
    static void rescan() {
        MAIN.post(() -> { if (instance != null) instance.rebuild("toggle"); });
    }

    private boolean allowed(String pkg) {
        if (pkg == null) return false;
        SharedPreferences p = getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE);
        if (MAPS.equals(pkg)) return p.getBoolean(PREF_NAV, true);
        if (WAZE.equals(pkg)) return p.getBoolean(PREF_NAV, true) && p.getBoolean(PREF_WAZE, false);
        // Debug self-test; "nav_self"=false makes our own package a non-allowed one (look-alike test).
        return debuggable && pkg.equals(getPackageName()) && p.getBoolean(PREF_NAV, true)
                && p.getBoolean("nav_self", true);
    }

    @Override
    public void onListenerConnected() {
        debuggable = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        MAIN.post(() -> { instance = this; rebuild("connect"); });
    }

    @Override
    public void onListenerDisconnected() {
        MAIN.post(() -> {
            if (instance == this) instance = null;
            navs.clear();
            publish("listener gone");
        });
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !allowed(sbn.getPackageName())) return;
        final NavState s = NavState.from(this, sbn);
        final String key = sbn.getKey();
        MAIN.post(() -> {
            if (s != null) navs.put(key, s); else navs.remove(key);
            publish("removed");
        });
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !allowed(sbn.getPackageName())) return;
        final String key = sbn.getKey();
        MAIN.post(() -> {
            if (navs.remove(key) != null) publish("removed");
        });
    }

    @Override
    public void onDestroy() {
        MAIN.post(() -> {
            if (instance == this) instance = null;
            navs.clear();
            publish("listener gone");
        });
        super.onDestroy();
    }

    /** Main thread. Re-reads the active notifications, filtered by package before anything else. */
    private void rebuild(String why) {
        navs.clear();
        StatusBarNotification[] all = null;
        try { all = getActiveNotifications(); } catch (RuntimeException ignored) { }
        if (all != null) {
            for (StatusBarNotification sbn : all) {
                if (sbn == null || !allowed(sbn.getPackageName())) continue;
                NavState s = NavState.from(this, sbn);
                if (s != null) navs.put(sbn.getKey(), s);
            }
        }
        publish(why);
    }

    /** Main thread. Newest navigation notification wins; logs on/off/update without any text. */
    private void publish(String offWhy) {
        NavState best = null;
        for (NavState s : navs.values()) if (best == null || s.postTime > best.postTime) best = s;
        NavState old = current;
        current = best;
        Context c = getApplicationContext();
        if (best != null && old == null) {
            EventLog.add(c, "nav: on (" + best.describe() + ")");
            lastUpdateLog = SystemClock.uptimeMillis();
        } else if (best == null && old != null) {
            EventLog.add(c, "nav: off (" + offWhy + ")");
        } else if (best != null) {
            String f = best.changedFields(old);
            long now = SystemClock.uptimeMillis();
            if (!f.isEmpty() && now - lastUpdateLog >= UPDATE_LOG_MS) {
                lastUpdateLog = now;
                EventLog.add(c, "nav: update (fields: " + f + ")");
            }
        }
        if (best == old) return;
        // Text/progress updates (~1/s from Maps) only matter while the pill can be on screen.
        boolean onOff = (best == null) != (old == null);
        if (!onOff) {
            if (best.changedFields(old).isEmpty() && best.arrow == old.arrow) return;
            android.app.KeyguardManager km = getSystemService(android.app.KeyguardManager.class);
            android.os.PowerManager pm = getSystemService(android.os.PowerManager.class);
            if (km == null || !km.isKeyguardLocked() || pm == null || !pm.isInteractive()) return;
        }
        Runnable r = sink;
        if (r != null) r.run();
    }
}
