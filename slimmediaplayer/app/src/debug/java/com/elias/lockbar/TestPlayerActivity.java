package com.elias.lockbar;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Bundle;
import android.os.SystemClock;

/**
 * CI helper: publishes a fake "playing" media session so the emulator smoke test has
 * something for the bar to show. `am start -n com.elias.lockbar/.TestPlayerActivity`
 * (add `--es state paused` to pause it). No UI; finishes immediately. The session lives
 * in a static field, i.e. as long as the process (the accessibility service keeps it alive).
 */
public class TestPlayerActivity extends Activity {

    private static MediaSession session;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String navArg = getIntent().getStringExtra("nav");
        if (navArg != null) {
            // "lookalike": same nav-shaped notification, but our package is taken off the allow-list.
            getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE).edit()
                    .putBoolean("nav_self", !"lookalike".equals(navArg)).commit();
            nav(!"off".equals(navArg), "plain".equals(navArg));
            finish();
            return;
        }
        if ("stop".equals(getIntent().getStringExtra("state"))) {
            if (session != null) { session.setActive(false); session.release(); session = null; }
            finish();
            return;
        }
        // "Lock-screen player" master switch (specs/smp-ui.md): --ez bar_enabled true|false.
        if (getIntent().hasExtra("bar_enabled")) {
            getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(LockBarService.PREF_BAR_ENABLED, getIntent().getBooleanExtra("bar_enabled", true))
                    .apply();
            finish();
            return;
        }
        // Double-tap-to-sleep hooks for ci/smoke.sh (a widget can't be placed from adb).
        Intent in = getIntent();
        if (in.hasExtra("dts_window_ms")) DtsDetector.maxDtOverride = in.getIntExtra("dts_window_ms", 0);
        android.content.SharedPreferences.Editor ed = getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE).edit();
        if (in.hasExtra("dts_home")) ed.putBoolean(Sleep.PREF_DTS_HOME, in.getBooleanExtra("dts_home", false));
        if (in.hasExtra("dts_lock")) ed.putBoolean(Sleep.PREF_DTS_LOCK, in.getBooleanExtra("dts_lock", false));
        ed.apply();
        String sleep = in.getStringExtra("sleep");
        if (sleep != null || in.hasExtra("dts_window_ms") || in.hasExtra("dts_home") || in.hasExtra("dts_lock")) {
            android.content.Context app = getApplicationContext();
            if (sleep != null) SleepGesture.tap(app);
            if ("tap2".equals(sleep)) new android.os.Handler(android.os.Looper.getMainLooper())
                    .postDelayed(() -> SleepGesture.tap(app), 150);
            finish();
            return;
        }
        if (session == null) {
            session = new MediaSession(getApplicationContext(), "SlimMediaPlayerTest");
            session.setCallback(new MediaSession.Callback() {
                @Override public void onPlay() { setState(PlaybackState.STATE_PLAYING); EventLog.add(TestPlayerActivity.this.getApplicationContext(), "test player: play"); }
                @Override public void onPause() { setState(PlaybackState.STATE_PAUSED); EventLog.add(TestPlayerActivity.this.getApplicationContext(), "test player: pause"); }
                @Override public void onSkipToNext() { EventLog.add(TestPlayerActivity.this.getApplicationContext(), "test player: next"); }
                @Override public void onSkipToPrevious() { EventLog.add(TestPlayerActivity.this.getApplicationContext(), "test player: prev"); }
                @Override public void onSeekTo(long pos) { EventLog.add(TestPlayerActivity.this.getApplicationContext(), "test player: seek " + pos); }
            });
            session.setMetadata(new MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, "Smoke Test Song")
                    .putString(MediaMetadata.METADATA_KEY_ARTIST, "CI Emulator")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, 200_000)
                    .putBitmap(MediaMetadata.METADATA_KEY_ART, art())
                    .build());
            session.setActive(true);
        }
        String state = getIntent().getStringExtra("state");
        setState("paused".equals(state) ? PlaybackState.STATE_PAUSED : PlaybackState.STATE_PLAYING);
        finish();
    }

    private static void setState(int st) {
        session.setPlaybackState(new PlaybackState.Builder()
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                        | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT
                        | PlaybackState.ACTION_SKIP_TO_PREVIOUS | PlaybackState.ACTION_SEEK_TO)
                .setState(st, 42_000, st == PlaybackState.STATE_PLAYING ? 1f : 0f,
                        SystemClock.elapsedRealtime())
                .build());
    }

    static final int NAV_ID = 4712;

    /**
     * `--es nav on|off|plain`: posts / cancels a Maps-like ongoing navigation notification. "plain" mimics Maps
     * with "Live updates" off: not promoted, no ProgressStyle, title "0 m · 1 hr 2 min · 32 km", text "toward ...".
     */
    private void nav(boolean on, boolean plain) {
        android.app.NotificationManager nm = getSystemService(android.app.NotificationManager.class);
        if (!on) { nm.cancel(NAV_ID); return; }
        nm.createNotificationChannel(new android.app.NotificationChannel(
                "smoke_nav", "Smoke navigation", android.app.NotificationManager.IMPORTANCE_LOW));
        android.app.Notification.Builder nb = new android.app.Notification.Builder(this, "smoke_nav")
                .setSmallIcon(android.R.drawable.ic_dialog_map)
                .setContentTitle(plain ? "0 m \u00B7 1 hr 2 min \u00B7 32 km" : "6.5 km \u00B7 Turn left to stay on SmokeStreet")
                .setContentText(plain ? "toward Smoke Street" : "Arrive 7:36 AM")
                .setLargeIcon(arrow())
                .setCategory(android.app.Notification.CATEGORY_NAVIGATION)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(android.app.PendingIntent.getActivity(this, 0,
                        new android.content.Intent(this, MainActivity.class),
                        android.app.PendingIntent.FLAG_IMMUTABLE));
        // Like Maps: a non-exit action first ("Mute ..."), then "Exit navigation". Both are debug
        // broadcasts (NavExitTestReceiver); the exit one cancels this notification.
        nb.addAction(new android.app.Notification.Action.Builder(null, "Mute SmokeVoice",
                NavExitTestReceiver.pending(this, "mute")).build());
        nb.addAction(new android.app.Notification.Action.Builder(null, "Exit navigation",
                NavExitTestReceiver.pending(this, "exit")).build());
        if (!plain) trafficProgress(nb);
        nm.notify(NAV_ID, nb.build());
    }

    /** Maps-like traffic bar: blue 40 / orange 25 / red 35, position 30 (ProgressStyle on API 36+). */
    private static final int[][] SEGS = { { 40, 0xFF1A73E8 }, { 25, 0xFFF29900 }, { 35, 0xFFD93025 } };

    private static void trafficProgress(android.app.Notification.Builder nb) {
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            android.app.Notification.ProgressStyle ps = new android.app.Notification.ProgressStyle();
            for (int[] sg : SEGS) ps.addProgressSegment(new android.app.Notification.ProgressStyle.Segment(sg[0]).setColor(sg[1]));
            ps.setProgress(30);
            nb.setStyle(ps);
            return;
        }
        // Older emulator images: the same extras ProgressStyle writes ("length" / "colorInt" bundles).
        java.util.ArrayList<Bundle> list = new java.util.ArrayList<>();
        for (int[] sg : SEGS) { Bundle b = new Bundle(); b.putInt("length", sg[0]); b.putInt("colorInt", sg[1]); list.add(b); }
        Bundle x = new Bundle();
        x.putParcelableArrayList("android.progressSegments", list);
        x.putInt("android.progress", 30);
        nb.addExtras(x);
    }

    private static Bitmap arrow() {
        Bitmap b = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        android.graphics.Path path = new android.graphics.Path();
        path.moveTo(48, 8); path.lineTo(84, 52); path.lineTo(60, 52); path.lineTo(60, 88);
        path.lineTo(36, 88); path.lineTo(36, 52); path.lineTo(12, 52); path.close();
        c.drawPath(path, p);
        return b;
    }

    private static Bitmap art() {
        Bitmap b = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.rgb(40, 90, 160));
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.rgb(250, 190, 60));
        c.drawCircle(128, 128, 80, p);
        return b;
    }
}
