package com.elias.lockbar;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Tiny on-device log so the spike can be tested without adb: the service
 * writes here, MainActivity shows it. Keeps the last ~100 lines.
 */
final class EventLog {
    static final String KEY = "event_log";
    private static final int MAX_LINES = 100;

    private EventLog() { }

    static void add(Context ctx, String line) {
        Log.i(LockBarService.TAG, line);
        SharedPreferences p = ctx.getSharedPreferences(LockBarService.PREFS, Context.MODE_PRIVATE);
        String stamp = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        String all = stamp + "  " + line + "\n" + p.getString(KEY, "");
        String[] lines = all.split("\n");
        if (lines.length > MAX_LINES) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < MAX_LINES; i++) sb.append(lines[i]).append('\n');
            all = sb.toString();
        }
        p.edit().putString(KEY, all).apply();
    }

    static String read(Context ctx) {
        return ctx.getSharedPreferences(LockBarService.PREFS, Context.MODE_PRIVATE)
                .getString(KEY, "(no events yet)");
    }

    static void clear(Context ctx) {
        ctx.getSharedPreferences(LockBarService.PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY).apply();
    }
}
