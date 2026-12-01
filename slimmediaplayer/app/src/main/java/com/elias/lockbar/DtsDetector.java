package com.elias.lockbar;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

/**
 * EXPERIMENTAL "anywhere" double-tap detector (specs/double-tap.md section 3), default off.
 * A 1x1 px accessibility overlay with FLAG_WATCH_OUTSIDE_TOUCH gets every touch-down elsewhere
 * as ACTION_OUTSIDE (timing only) while the touch itself goes to its real target. Two downs
 * 60..300 ms apart arm it; it locks 350 ms later unless something vetoes it.
 */
final class DtsDetector {
    static final String TITLE = "LockBarDts";
    static final int EXTRA_TYPES = AccessibilityEvent.TYPE_VIEW_CLICKED
            | AccessibilityEvent.TYPE_VIEW_LONG_CLICKED | AccessibilityEvent.TYPE_VIEW_SCROLLED;
    private static final int VETO_TYPES = EXTRA_TYPES | AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
    private static final long MIN_DT = 60;
    private static final long DEFAULT_MAX_DT = 300;
    private static final long LOCK_DELAY = 350;
    private static final long AFTER_SCREEN_ON = 400;
    private static final String VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";

    /** CI only (TestPlayerActivity --ei dts_window_ms): widens the 300 ms window. */
    static volatile long maxDtOverride = 0;

    private final LockBarService svc;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final WindowManager wm;
    private final KeyguardManager km;
    private final PowerManager pm;
    private final SharedPreferences prefs;
    private View sentinel;
    private boolean extraEvents;
    private long firstDown, lastScreenOn;
    private int downs;
    private long ownTouchAt;
    private boolean armed;
    private String mode = "";

    private final Runnable lock = this::lockNow;

    private void lockNow() {
        if (!armed) return;
        reset();
        Sleep.now(svc, "dts " + mode);
    }
    private final Runnable evaluate = this::evaluate;
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (p, k) -> {
        if (Sleep.PREF_DTS_HOME.equals(k) || Sleep.PREF_DTS_LOCK.equals(k)) post();
    };
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            String a = i.getAction();
            if (Intent.ACTION_SCREEN_ON.equals(a)) lastScreenOn = SystemClock.uptimeMillis();
            if (VOLUME_CHANGED.equals(a)) veto("volume");
            post();
        }
    };

    DtsDetector(LockBarService svc) {
        this.svc = svc;
        wm = svc.getSystemService(WindowManager.class);
        km = svc.getSystemService(KeyguardManager.class);
        pm = svc.getSystemService(PowerManager.class);
        prefs = svc.getSharedPreferences(LockBarService.PREFS, Context.MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        f.addAction(VOLUME_CHANGED);
        svc.registerReceiver(receiver, f, Context.RECEIVER_NOT_EXPORTED);
        post();
    }

    /** Event types to keep in the service info (LockBarService.setContentEvents preserves them). */
    int extraTypes() { return extraEvents ? EXTRA_TYPES : 0; }

    void destroy() {
        main.removeCallbacksAndMessages(null);
        try { prefs.unregisterOnSharedPreferenceChangeListener(prefListener); } catch (Exception ignored) { }
        try { svc.unregisterReceiver(receiver); } catch (Exception ignored) { }
        detach();
    }

    /** Hook from LockBarService.onAccessibilityEvent. */
    void onEvent(AccessibilityEvent e) {
        int t = e.getEventType();
        if (sentinel != null && (firstDown != 0 || armed) && (t & VETO_TYPES) != 0) {
            veto(AccessibilityEvent.eventTypeToString(t));
        }
        if (t == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || t == AccessibilityEvent.TYPE_WINDOWS_CHANGED) post();
    }

    /** Hook: a touch on the pill. Vetoes a pending double-tap and ignores the next outside down it causes. */
    void ownTouch() {
        ownTouchAt = SystemClock.uptimeMillis();
        veto("own pill");
    }

    private void post() {
        main.removeCallbacks(evaluate);
        main.postDelayed(evaluate, 80);
    }

    private void evaluate() {
        boolean home = prefs.getBoolean(Sleep.PREF_DTS_HOME, false);
        boolean lockOn = prefs.getBoolean(Sleep.PREF_DTS_LOCK, false);
        String want = null;
        if ((home || lockOn) && pm != null && pm.isInteractive()) {
            boolean locked = km != null && km.isKeyguardLocked();
            if (locked && lockOn && plainKeyguard()) want = "lock";
            else if (!locked && home && onHome()) want = "home";
        }
        if (want == null) { detach(); return; }
        mode = want;
        attach();
    }

    private boolean onHome() {
        String homePkg = homePackage();
        if (homePkg == null) return false;
        List<AccessibilityWindowInfo> ws;
        try { ws = svc.getWindows(); } catch (RuntimeException e) { return false; }
        boolean homeActive = false;
        for (AccessibilityWindowInfo w : ws) {
            int type = w.getType();
            if (type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return false;
            AccessibilityNodeInfo r = w.getRoot();
            CharSequence p = r != null ? r.getPackageName() : null;
            if (type == AccessibilityWindowInfo.TYPE_APPLICATION && w.isActive()) {
                homeActive = p != null && homePkg.contentEquals(p);
                if (!homeActive) return false;
            } else if (type == AccessibilityWindowInfo.TYPE_APPLICATION && p != null && !homePkg.contentEquals(p)) {
                return false;   // a dialog / another app on top
            } else if (type == AccessibilityWindowInfo.TYPE_SYSTEM && w.isActive()) {
                return false;   // shade / QS has focus
            }
        }
        return homeActive;
    }

    /** Keyguard with nothing focusable in front (shade, QS, bouncer have their own active window). */
    private boolean plainKeyguard() {
        try {
            for (AccessibilityWindowInfo w : svc.getWindows()) {
                if (w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) return false;   // occluding app / dream
            }
        } catch (RuntimeException e) { return false; }
        return true;
    }

    private String homePackage() {
        Intent i = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
        ResolveInfo ri = svc.getPackageManager().resolveActivity(i, 0);
        return ri != null && ri.activityInfo != null ? ri.activityInfo.packageName : null;
    }

    private void attach() {
        if (sentinel != null) return;
        View v = new View(svc);
        v.setOnTouchListener((view, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE) onDown();
            else veto("own window");
            return false;
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setTitle(TITLE);
        try {
            wm.addView(v, lp);
            sentinel = v;
            setExtraEvents(true);
            EventLog.add(svc, "dts: attached (" + mode + ")");
        } catch (RuntimeException e) {
            Log.w(LockBarService.TAG, "dts attach failed: " + e);
        }
    }

    private void detach() {
        reset();
        if (sentinel == null) return;
        try { wm.removeViewImmediate(sentinel); } catch (RuntimeException ignored) { }
        sentinel = null;
        setExtraEvents(false);
        EventLog.add(svc, "dts: detached");
    }

    private void setExtraEvents(boolean on) {
        extraEvents = on;
        try {
            AccessibilityServiceInfo info = svc.getServiceInfo();
            if (info == null) return;
            info.eventTypes = on ? info.eventTypes | EXTRA_TYPES : info.eventTypes & ~EXTRA_TYPES;
            svc.setServiceInfo(info);
        } catch (RuntimeException e) {
            Log.w(LockBarService.TAG, "dts setServiceInfo failed: " + e);
        }
    }

    private void onDown() {
        long now = SystemClock.uptimeMillis();
        long dt = firstDown == 0 ? -1 : now - firstDown;
        downs++;
        EventLog.add(svc, "dts: outside #" + downs + " dt=" + dt);
        if (armed) { veto("third down"); return; }
        long max = maxDtOverride > 0 ? maxDtOverride : DEFAULT_MAX_DT;
        if (now - ownTouchAt <= max + LOCK_DELAY) { veto("own pill"); firstDown = 0; return; }
        if (firstDown == 0 || dt > max) {
            firstDown = now; downs = 1;
            return;
        }
        if (dt < MIN_DT) return;
        if (now - lastScreenOn < AFTER_SCREEN_ON) { veto("just woke"); return; }
        armed = true;
        main.postDelayed(lock, LOCK_DELAY);
    }

    private void veto(String why) {
        if (firstDown == 0 && !armed) return;
        EventLog.add(svc, "dts: veto (" + why + ")");
        reset();
    }

    private void reset() {
        main.removeCallbacks(lock);
        armed = false;
        firstDown = 0;
        downs = 0;
    }
}
