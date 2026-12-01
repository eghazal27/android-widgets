package com.elias.lockbar;

import android.content.Context;
import android.os.SystemClock;

/** Widget taps arrive one by one (as broadcasts); two within 40..500 ms put the phone to sleep. */
final class SleepGesture {
    static final long MIN_MS = 40;
    static final long MAX_MS = 500;
    private static long last;   // 0 = no pending first tap (lost on process restart: harmless)

    private SleepGesture() { }

    static synchronized void tap(Context ctx) {
        long now = SystemClock.uptimeMillis();
        long dt = now - last;
        if (last != 0 && dt >= MIN_MS && dt <= MAX_MS) {
            last = 0;
            Sleep.now(ctx, "widget double-tap");
        } else {
            last = now;
        }
    }
}
