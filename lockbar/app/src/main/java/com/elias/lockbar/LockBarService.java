package com.elias.lockbar;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * Spike: draws a slim media bar (title + prev / play-pause / next) over the
 * lock screen using an accessibility overlay window. Shown only while the
 * keyguard is up and some app has an active media session.
 *
 * The two questions this spike answers (watch Logcat, tag "LockBar"):
 *   1. Do taps on the bar reach us while the phone is locked?
 *   2. Do transport controls work for a cast session?
 */
public class LockBarService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener {

    static final String TAG = "LockBar";
    static final String PREFS = "lockbar";
    static final String KEY_Y_DP = "y_dp";
    static final int DEFAULT_Y_DP = 240;

    private final Handler main = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private KeyguardManager km;
    private MediaSessionManager msm;
    private ComponentName listener;
    private SharedPreferences prefs;

    private MediaController controller;
    private final java.util.List<MediaController> watched = new java.util.ArrayList<>();
    private String lastSummary = "";
    private View bar;
    private TextView title;
    private ImageButton playPause;

    // Registered on EVERY active session, so we notice when another app starts playing.
    private final MediaController.Callback controllerCallback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { repick(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { render(); }
        @Override public void onSessionDestroyed() { reloadSessions(); }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            controllers -> { watch(controllers); repick(); };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            Log.d(TAG, "screen event: " + intent.getAction());
            // Keyguard state settles a moment after the broadcast.
            main.postDelayed(LockBarService.this::repick, 250);
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        wm = getSystemService(WindowManager.class);
        km = getSystemService(KeyguardManager.class);
        msm = getSystemService(MediaSessionManager.class);
        listener = new ComponentName(this, MediaListener.class);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(this);

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);

        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, listener);
        } catch (SecurityException e) {
            EventLog.add(this, "ERROR no notification access - grant it in LockBar");
        }
        reloadSessions();
        EventLog.add(this, "service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Catches lock/unlock transitions that don't turn the screen on/off.
        refresh();
    }

    @Override public void onInterrupt() { }

    @Override
    public void onDestroy() {
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        try { msm.removeOnActiveSessionsChangedListener(sessionsListener); } catch (Exception ignored) { }
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(this);
        watch(null);
        controller = null;
        hideBar();
        super.onDestroy();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (KEY_Y_DP.equals(key) && bar != null) {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
            lp.y = dp(p.getInt(KEY_Y_DP, DEFAULT_Y_DP));
            wm.updateViewLayout(bar, lp);
        }
    }

    // ---------------------------------------------------------------- sessions

    private void reloadSessions() {
        try {
            watch(msm.getActiveSessions(listener));
        } catch (SecurityException e) {
            watch(null);
        }
        repick();
    }

    private void watch(List<MediaController> controllers) {
        for (MediaController c : watched) c.unregisterCallback(controllerCallback);
        watched.clear();
        if (controllers != null) {
            for (MediaController c : controllers) {
                c.registerCallback(controllerCallback, main);
                watched.add(c);
            }
        }
    }

    /**
     * Prefer a session that is playing (or about to), then a paused one with metadata,
     * then anything. Sessions come most-recent-first from the system.
     */
    private void repick() {
        MediaController best = null;
        int bestScore = -1;
        StringBuilder summary = new StringBuilder();
        for (MediaController c : watched) {
            int st = stateOf(c);
            summary.append(c.getPackageName()).append(' ').append(stateName(st))
                    .append(' ').append(playbackType(c)).append("; ");
            int score;
            if (st == PlaybackState.STATE_PLAYING) score = 3;
            else if (st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_CONNECTING) score = 2;
            else if (c.getMetadata() != null) score = 1;
            else score = 0;
            if (score > bestScore) { best = c; bestScore = score; }
        }
        String sum = summary.length() == 0 ? "none" : summary.toString();
        if (!sum.equals(lastSummary)) {
            lastSummary = sum;
            EventLog.add(this, "sessions: " + sum);
        }
        if (best != controller) {
            controller = best;
            if (controller != null) EventLog.add(this, "using: " + controller.getPackageName());
        }
        refresh();
    }

    private static int stateOf(MediaController c) {
        PlaybackState s = c.getPlaybackState();
        return s == null ? PlaybackState.STATE_NONE : s.getState();
    }

    private static String stateName(int st) {
        switch (st) {
            case PlaybackState.STATE_PLAYING: return "PLAYING";
            case PlaybackState.STATE_PAUSED: return "PAUSED";
            case PlaybackState.STATE_BUFFERING: return "BUFFERING";
            case PlaybackState.STATE_CONNECTING: return "CONNECTING";
            case PlaybackState.STATE_STOPPED: return "STOPPED";
            case PlaybackState.STATE_NONE: return "NONE";
            default: return "state" + st;
        }
    }

    private String appLabel(String pkg) {
        try {
            return getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return pkg;
        }
    }

    private static String playbackType(MediaController c) {
        MediaController.PlaybackInfo info = c.getPlaybackInfo();
        if (info == null) return "?";
        return info.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE
                ? "REMOTE/cast" : "LOCAL";
    }

    // ---------------------------------------------------------------- overlay

    private void refresh() {
        if (km == null) return;
        boolean show = km.isKeyguardLocked() && controller != null;
        if (show && bar == null) showBar();
        else if (!show && bar != null) hideBar();
        render();
    }

    private void showBar() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(16), dp(4), dp(6), dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC1C1C1E);
        bg.setCornerRadius(dp(28));
        row.setBackground(bg);

        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        row.addView(button(android.R.drawable.ic_media_previous, "prev",
                () -> controller.getTransportControls().skipToPrevious()));
        playPause = button(android.R.drawable.ic_media_play, "play/pause", () -> {
            PlaybackState s = controller.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PLAYING) {
                controller.getTransportControls().pause();
            } else {
                controller.getTransportControls().play();
            }
        });
        row.addView(playPause);
        row.addView(button(android.R.drawable.ic_media_next, "next",
                () -> controller.getTransportControls().skipToNext()));

        int width = getResources().getDisplayMetrics().widthPixels - 2 * dp(16);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                width,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.y = dp(prefs.getInt(KEY_Y_DP, DEFAULT_Y_DP));

        try {
            wm.addView(row, lp);
            bar = row;
            EventLog.add(this, "bar shown over lock screen");
        } catch (Exception e) {
            EventLog.add(this, "ERROR could not add overlay: " + e);
        }
    }

    private ImageButton button(int icon, String name, Runnable action) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setColorFilter(Color.WHITE);
        b.setBackgroundColor(Color.TRANSPARENT);
        b.setPadding(dp(10), dp(10), dp(10), dp(10));
        b.setOnClickListener(v -> {
            // Test 1: if this line appears in Logcat while locked, touches work.
            EventLog.add(this, "TAP " + name + " while locked=" + km.isKeyguardLocked()
                    + " session=" + (controller == null ? "none" : controller.getPackageName()
                    + " " + playbackType(controller)));
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            if (controller != null) {
                try { action.run(); } catch (Exception e) { EventLog.add(this, "ERROR control failed: " + e); }
            }
        });
        return b;
    }

    private void hideBar() {
        if (bar == null) return;
        try { wm.removeView(bar); } catch (Exception ignored) { }
        bar = null;
        title = null;
        playPause = null;
        EventLog.add(this, "bar hidden");
    }

    private void render() {
        if (bar == null || controller == null) return;
        MediaMetadata md = controller.getMetadata();
        String t = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_TITLE);
        String a = md == null ? null : md.getString(MediaMetadata.METADATA_KEY_ARTIST);
        String app = appLabel(controller.getPackageName());
        if (t == null || t.isEmpty()) t = app;
        else if (a == null || a.isEmpty()) a = app;
        title.setText(a == null || a.isEmpty() || a.equals(t) ? t : t + "  ·  " + a);

        PlaybackState s = controller.getPlaybackState();
        boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
        playPause.setImageResource(playing ? android.R.drawable.ic_media_pause
                : android.R.drawable.ic_media_play);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
