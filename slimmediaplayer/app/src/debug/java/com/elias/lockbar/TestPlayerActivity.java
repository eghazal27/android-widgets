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
