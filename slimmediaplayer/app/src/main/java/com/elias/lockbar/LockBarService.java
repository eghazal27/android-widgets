package com.elias.lockbar;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.hardware.display.DisplayManager;
import android.media.MediaMetadata;
import android.content.res.Resources;
import android.media.VolumeProvider;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Draws a slim media bar (art + title/artist + prev / play-pause / next) over the
 * lock screen using an accessibility overlay window. Shown only while the
 * keyguard is up, the screen is awake and some app has an active media session.
 *
 * The two questions the spike answers (in-app event log, or Logcat tag "LockBar"):
 *   1. Do taps on the bar reach us while the phone is locked?
 *   2. Do transport controls work for a cast session?
 */
public class LockBarService extends AccessibilityService
        implements SharedPreferences.OnSharedPreferenceChangeListener {

    static final String TAG = "LockBar";
    static final String PREFS = "lockbar";
    /** Distance from the bottom of the screen to the bottom of the pill. */
    static final String KEY_Y_DP = "bottom_dp";
    /** Just above the lock icon on a Pixel 10, in the empty band under the notifications. */
    static final int DEFAULT_Y_DP = 300;
    private static final long LONG_PRESS_MS = 350;
    /**
     * Swipe-down dismissal must be a deliberate flick: this far, this fast. A thumb landing on
     * the pill on its way to the fingerprint sensor right below it must not dismiss the bar.
     */
    private static final int DISMISS_DP = 64;
    private static final long DISMISS_MS = 450;

    private static final int BAR_HEIGHT_DP = 60;
    private static final int MARGIN_DP = 16;
    /** Transparent room above/below the pill so the slide-in is not clipped by the window. */
    private static final int PAD_V_DP = 8;
    private static final int ART_DP = 40;
    /** Extra height of the expanded card (seek row + actions/volume row). */
    private static final int EXTRA_DP = 92;
    /** Like iOS: a paused session disappears after 15 minutes. */
    private static final long STALE_MS = 15 * 60 * 1000L;
    private static final long TICK_MS = 500;

    private static final int NEUTRAL_ACCENT = 0xFFD7E3FF;
    private static final int NEUTRAL_ON_ACCENT = 0xFF111C2E;
    private static final int NEUTRAL_TINT = 0xCC1C1C1E;

    private final Handler main = new Handler(Looper.getMainLooper());

    private WindowManager wm;
    private KeyguardManager km;
    private PowerManager pm;
    private DisplayManager dm;
    private MediaSessionManager msm;
    private ComponentName listener;
    private SharedPreferences prefs;

    private boolean connected;
    /** Pane-title guess (old detector); only trusted while SystemUI's layout can't be read. */
    private boolean shadePane;
    private String lastSysui = "";

    // ---- SystemUI layout awareness (see scanSysui). Only ids, classes and bounds are read, never text.
    private static final String SYSUI = "com.android.systemui";
    private static final long SCAN_MIN_MS = 120;
    private static final int SCAN_MAX_NODES = 600;
    /** Visible ids that mean quick settings / the shade is expanded. */
    private static final String[] QS_IDS = {
            "quick_settings_panel", "quick_qs_panel", "qs_pager", "qs_footer_actions", "brightness_slider" };
    /** Visible ids that mean the PIN / pattern / password screen is up (only when the node is large). */
    private static final String[] BOUNCER_IDS = {
            "lockPatternView", "keyguard_pin_view", "keyguard_pattern_view", "keyguard_password_view" };
    /** Toggles with these ids belong to the plain lock screen (bottom shortcuts), never to QS. */
    private static final String[] NOT_TILE_IDS = {
            "affordance", "shortcut", "keyguard", "start_button", "end_button", "lock_icon", "udfps" };
    /** Quick settings shows a grid of toggles in the top part of the screen. */
    private static final int MIN_TILES = 4;
    private static final float TILES_MAX_Y = 0.45f;
    /** An application window must cover this much of the screen to count as "keyguard covered". */
    private static final int APP_COVER_PCT = 70;
    /** Containers that count as one obstacle even though they have children. */
    private static final String[] ROW_IDS = {
            "expandableNotificationRow", "notification_row", "notificationShelf", "notification_shelf" };
    /** Whether window-content events are currently requested (only while the bar may show). */
    private boolean contentEvents;
    private boolean scanPending;
    private long lastScanAt;
    /** The last scan could read SystemUI's node tree. */
    private boolean scanValid;
    /** Scan result: shade / quick settings / bouncer is covering the lock screen. */
    private boolean shadeScan;
    /** Scan result: an application window covers most of the screen while still "locked". */
    private boolean kgLeaving;
    private boolean seenClean;
    /** ACTION_USER_PRESENT arrived; stay away until the keyguard state catches up. */
    private boolean unlocking;
    /** Merged vertical bands [top, bottom, top, bottom...] (screen px) used by lock-screen content. */
    private int[] occ = new int[0];
    private boolean layoutValid;
    private int scanScreenH;
    /** Gap between the screen bottom and the bottom our window is anchored to (nav bar inset). */
    private int bottomInset;
    private boolean touching;
    private ValueAnimator yAnim;
    private int yTarget;
    private long lastYChange;
    private String parkedWhy;
    private String lastCoverLog = "";
    private String lastAvoidLog = "";
    private String lastWinLog = "";
    private String lastIgnoredLog = "";
    private boolean warnedNoTree;
    private final Set<String> loggedIds = new HashSet<>();
    private boolean listening;
    private boolean warnedNoAccess;
    private int lastDisplayState = Display.STATE_UNKNOWN;

    private final List<Watch> watched = new ArrayList<>();
    private Watch current;
    /** Session the user swiped to; kept until another app starts playing after the swipe. */
    private Watch manual;
    private long manualAt;
    private String lastSummary = "";

    // Overlay views; all null while the bar is not attached.
    private View bar;
    private View pill;
    private GradientDrawable pillBg;
    private ImageView art;
    private View texts;
    private TextView title;
    private TextView subtitle;
    private ImageView playPause;
    private GradientDrawable playBg;
    private ProgressLine progress;
    private TextView dots;
    private EqBars eq;
    private LinearLayout extra;
    private SeekBar seek;
    private TextView tElapsed;
    private TextView tRemain;
    private LinearLayout actionsRow;
    private ImageView outIcon;
    private SeekBar volume;
    private boolean expanded;
    private boolean seeking;
    private boolean volumeTouch;
    private String actionsSig;
    private ValueAnimator heightAnim;
    private boolean hiding;

    /** Swipe-down dismissal; cleared when something starts playing or the track changes. */
    private long dismissedAt;
    /** When each session stopped playing (survives session reloads). */
    private final Map<MediaSession.Token, Long> pausedSince = new HashMap<>();
    private final Runnable staleCheck = this::repick;

    // What the views currently show, so repeated callbacks don't re-animate.
    private String metaSig;
    private String pendingTitle;
    private String pendingSub;
    private boolean artDone;
    private MediaMetadata artSource;
    private String artPkg;
    private int artKey;
    private int shownPlaying = -1;
    private long duration;
    private int curAccent = NEUTRAL_ACCENT;
    private int curOnAccent = NEUTRAL_ON_ACCENT;
    private int curTint = NEUTRAL_TINT;
    private ValueAnimator colorAnim;
    private ValueAnimator shapeAnim;

    /** One per active session, so we notice when another app starts playing. */
    private final class Watch extends MediaController.Callback {
        final MediaController c;
        final String pkg;
        final MediaSession.Token token;
        PlaybackState state;
        MediaMetadata md;
        String type = "?";
        String label;
        long startedAt;

        Watch(MediaController c) {
            this.c = c;
            this.pkg = c.getPackageName();
            this.token = c.getSessionToken();
        }

        void load() {
            try {
                state = c.getPlaybackState();
                md = c.getMetadata();
                type = playbackType(c.getPlaybackInfo());
            } catch (RuntimeException e) {
                Log.w(TAG, "session read failed: " + e);
            }
            notePlayback(this);
        }

        int st() {
            return state == null ? PlaybackState.STATE_NONE : state.getState();
        }

        @Override public void onPlaybackStateChanged(PlaybackState s) {
            boolean was = playingLike(st());
            state = s;
            if (!was && playingLike(st())) {
                startedAt = android.os.SystemClock.elapsedRealtime();
                if (dismissedAt != 0) { dismissedAt = 0; EventLog.add(LockBarService.this, "back: playback started"); }
            }
            notePlayback(this);
            repick();
        }

        @Override public void onMetadataChanged(MediaMetadata m) {
            String oldT = text(md, MediaMetadata.METADATA_KEY_TITLE);
            String newT = text(m, MediaMetadata.METADATA_KEY_TITLE);
            if (dismissedAt != 0 && newT != null && !newT.equals(oldT)) {
                dismissedAt = 0;
                EventLog.add(LockBarService.this, "back: track changed");
                main.post(recheck);
            }
            boolean had = md != null;
            md = m;
            if (had != (m != null)) repick();
            else if (this == current) render();
        }

        @Override public void onAudioInfoChanged(MediaController.PlaybackInfo info) {
            type = playbackType(info);
            if (this == current && !volumeTouch) renderVolume(this);
            repick();
        }

        @Override public void onSessionDestroyed() {
            // Don't unregister callbacks from inside a callback.
            main.post(reload);
        }
    }

    private final Runnable reload = this::reloadSessions;
    private final Runnable recheck = this::refresh;
    private final Runnable tick = this::updateProgress;
    private final Runnable scan = () -> runScan(true, false);
    private final Runnable settle = () -> runScan(false, false);
    private final Runnable clearUnlocking = () -> { unlocking = false; refresh(); };
    /** While the bar is visible: notice the keyguard going away without waiting for an event. */
    private final Runnable kgPoll = new Runnable() {
        @Override public void run() {
            if (!connected || bar == null || km == null) return;
            if (!km.isKeyguardLocked() || !isAwake()) refresh();
            else main.postDelayed(this, 150);
        }
    };

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            controllers -> { watch(controllers); repick(); };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            Log.d(TAG, "screen event: " + action);
            if (!connected) return;
            if (Intent.ACTION_USER_PRESENT.equals(action)) {
                // Unlock: go now, even if isKeyguardLocked() still says true for a moment.
                unlocking = true;
                removeBar();
                main.removeCallbacks(clearUnlocking);
                main.postDelayed(clearUnlocking, 1500);
                refresh();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                // Also retries after notification access was granted late, and
                // resyncs in case a session callback was missed while dozing.
                reloadSessions();
            } else {
                refresh();
            }
            scheduleRechecks();
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) { }
        @Override public void onDisplayRemoved(int displayId) { }
        @Override public void onDisplayChanged(int displayId) {
            if (displayId != Display.DEFAULT_DISPLAY || dm == null) return;
            Display d = dm.getDisplay(Display.DEFAULT_DISPLAY);
            int state = d == null ? Display.STATE_UNKNOWN : d.getState();
            if (state == lastDisplayState) return;
            lastDisplayState = state;
            // Usually arrives before the SCREEN_ON/OFF broadcast.
            refresh();
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        teardown();
        wm = getSystemService(WindowManager.class);
        km = getSystemService(KeyguardManager.class);
        pm = getSystemService(PowerManager.class);
        dm = getSystemService(DisplayManager.class);
        msm = getSystemService(MediaSessionManager.class);
        listener = new ComponentName(this, MediaListener.class);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(this);
        connected = true;

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        if (dm != null) dm.registerDisplayListener(displayListener, main);

        reloadSessions();
        EventLog.add(this, "service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Catches lock/unlock transitions that don't turn the screen on/off.
        if (!connected || event == null) return;
        if (event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            // Frequent: only SystemUI's are interesting, and they only schedule a throttled scan.
            CharSequence pkg = event.getPackageName();
            if (pkg != null && SYSUI.contentEquals(pkg)) requestScan();
            return;
        }
        trackShade(event);
        requestScan();
        if (!listening) reloadSessions();
        else refresh();
    }

    @Override public void onInterrupt() { }

    /**
     * SystemUI announces pane titles when the shade or quick settings open/close
     * (e.g. "Notification shade.", "Quick settings.", "Lock screen."). Exact wording
     * varies by build, so every distinct SystemUI title is logged to tune this.
     */
    private void trackShade(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName();
        if (pkg == null || !"com.android.systemui".contentEquals(pkg)) return;
        StringBuilder sb = new StringBuilder();
        for (CharSequence t : e.getText()) if (t != null) sb.append(t).append(' ');
        if (e.getContentDescription() != null) sb.append(e.getContentDescription());
        String text = sb.toString().trim();
        if (!text.equals(lastSysui)) {
            lastSysui = text;
            EventLog.add(this, "sysui: \"" + text + "\"");
        }
        String low = text.toLowerCase(java.util.Locale.ROOT);
        if (low.contains("shade") || low.contains("quick settings") || low.contains("notification")) {
            shadePane = true;
        } else if (low.contains("lock screen") || low.contains("lockscreen") || low.contains("keyguard")) {
            shadePane = false;
        }
    }

    @Override
    public boolean onUnbind(Intent intent) {
        teardown();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        teardown();
        super.onDestroy();
    }

    /** Idempotent: releases every registration and the overlay window. */
    private void teardown() {
        if (!connected) return;
        connected = false;
        main.removeCallbacksAndMessages(null);
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        try { dm.unregisterDisplayListener(displayListener); } catch (Exception ignored) { }
        try { msm.removeOnActiveSessionsChangedListener(sessionsListener); } catch (Exception ignored) { }
        listening = false;
        scanPending = false;
        contentEvents = false;
        scanValid = false;
        layoutValid = false;
        shadeScan = false;
        kgLeaving = false;
        seenClean = false;
        unlocking = false;
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(this);
        watch(null);
        current = null;
        removeBar();
    }

    @Override
    public void onSharedPreferenceChanged(SharedPreferences p, String key) {
        if (KEY_Y_DP.equals(key)) relayoutBar();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        relayoutBar();
    }

    private void relayoutBar() {
        if (bar == null) return;
        try {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
            lp.width = barWidth();
            wm.updateViewLayout(bar, lp);
        } catch (Exception e) {
            Log.w(TAG, "relayout failed: " + e);
        }
        place(true);
    }

    private void scheduleRechecks() {
        // Keyguard state settles a moment after the broadcast.
        main.removeCallbacks(recheck);
        main.postDelayed(recheck, 250);
        main.postDelayed(recheck, 1000);
    }

    // ---------------------------------------------------------------- sessions

    private void reloadSessions() {
        if (!connected) return;
        try {
            if (!listening) {
                msm.addOnActiveSessionsChangedListener(sessionsListener, listener, main);
                listening = true;
                if (warnedNoAccess) EventLog.add(this, "notification access OK");
                warnedNoAccess = false;
            }
            watch(msm.getActiveSessions(listener));
        } catch (SecurityException e) {
            // Not granted yet, or revoked while running. Retried on screen-on / window events.
            if (listening) {
                try { msm.removeOnActiveSessionsChangedListener(sessionsListener); } catch (Exception ignored) { }
            }
            listening = false;
            if (!warnedNoAccess) {
                warnedNoAccess = true;
                EventLog.add(this, "ERROR no notification access - grant it in SlimMediaPlayer");
            }
            watch(null);
        }
        repick();
    }

    private void watch(List<MediaController> controllers) {
        for (Watch w : watched) {
            try { w.c.unregisterCallback(w); } catch (RuntimeException ignored) { }
        }
        watched.clear();
        if (controllers == null) return;
        for (MediaController c : controllers) {
            if (c == null) continue;
            Watch w = new Watch(c);
            try {
                c.registerCallback(w, main);
            } catch (RuntimeException e) {
                continue;
            }
            w.load();
            watched.add(w);
        }
        Set<MediaSession.Token> live = new HashSet<>();
        for (Watch w : watched) live.add(w.token);
        pausedSince.keySet().retainAll(live);
    }

    /**
     * Prefer a session that is playing, then one about to play, then a paused one,
     * then one with metadata, then anything. Sessions come most-recent-first from
     * the system; on a tie we stay with the session already shown so pausing does
     * not make the bar jump to another app.
     */
    private void repick() {
        if (!connected) return;
        Watch best = null;
        Watch same = null;
        int bestScore = -1;
        StringBuilder summary = new StringBuilder();
        for (Watch w : watched) {
            summary.append(w.pkg).append(' ').append(stateName(w.st()))
                    .append(' ').append(w.type).append("; ");
            int score = score(w);
            if (score >= 0 && score > bestScore) { best = w; bestScore = score; }
            if (same == null && current != null && sameSession(w, current)) same = w;
        }
        if (same != null && bestScore >= 0 && score(same) == bestScore) best = same;

        // A swiped-to session wins until it goes away or another app starts playing after the swipe.
        Watch man = null;
        if (manual != null) {
            for (Watch w : watched) if (score(w) >= 0 && sameSession(w, manual)) man = w;
            if (man != null) {
                for (Watch w : watched) {
                    if (w != man && playingLike(w.st()) && w.startedAt > manualAt) { man = null; break; }
                }
            }
        }
        manual = man;
        if (man != null) best = man;

        String sum = summary.length() == 0 ? "none" : summary.toString();
        if (!sum.equals(lastSummary)) {
            lastSummary = sum;
            EventLog.add(this, "sessions: " + sum);
        }
        boolean switched = best != null && (current == null || !sameSession(best, current));
        if (best == null && current != null) EventLog.add(this, "nothing worth showing");
        current = best;
        if (switched) EventLog.add(this, "using: " + best.pkg);
        refresh();
    }

    private void notePlayback(Watch w) {
        if (playingLike(w.st())) {
            pausedSince.remove(w.token);
        } else if (!pausedSince.containsKey(w.token)) {
            pausedSince.put(w.token, SystemClock.elapsedRealtime());
            main.postDelayed(staleCheck, STALE_MS + 1000);
        }
    }

    private boolean stale(Watch w) {
        Long t = pausedSince.get(w.token);
        return t != null && SystemClock.elapsedRealtime() - t > STALE_MS;
    }

    private int score(Watch w) {
        if (stale(w)) return -1;
        switch (w.st()) {
            case PlaybackState.STATE_PLAYING:
                return 4;
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_CONNECTING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
            case PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM:
                return 3;
            case PlaybackState.STATE_PAUSED:
                return hasTitle(w) ? 2 : -1;
            default:
                return hasTitle(w) ? 1 : -1;
        }
    }

    /** Idle sessions with no title (e.g. a closed music app) are hidden, not shown as an app id. */
    private static boolean hasTitle(Watch w) {
        if (w.md == null) return false;
        CharSequence t = w.md.getText(MediaMetadata.METADATA_KEY_TITLE);
        if (t == null) t = w.md.getText(MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        return t != null && t.toString().trim().length() > 0;
    }

    private static boolean sameSession(Watch a, Watch b) {
        return a == b || a.c.getSessionToken().equals(b.c.getSessionToken());
    }

    private static boolean playingLike(int st) {
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING
                || st == PlaybackState.STATE_CONNECTING;
    }

    private static String stateName(int st) {
        switch (st) {
            case PlaybackState.STATE_PLAYING: return "PLAYING";
            case PlaybackState.STATE_PAUSED: return "PAUSED";
            case PlaybackState.STATE_BUFFERING: return "BUFFERING";
            case PlaybackState.STATE_CONNECTING: return "CONNECTING";
            case PlaybackState.STATE_STOPPED: return "STOPPED";
            case PlaybackState.STATE_ERROR: return "ERROR";
            case PlaybackState.STATE_NONE: return "NONE";
            default: return "state" + st;
        }
    }

    private String appLabel(Watch w) {
        if (w.label == null) {
            try {
                w.label = getPackageManager().getApplicationLabel(
                        getPackageManager().getApplicationInfo(w.pkg, 0)).toString();
            } catch (Exception e) {
                w.label = w.pkg;
            }
        }
        return w.label;
    }

    private static String playbackType(MediaController.PlaybackInfo info) {
        if (info == null) return "?";
        return info.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE
                ? "REMOTE/cast" : "LOCAL";
    }

    // ---------------------------------------------------------------- overlay

    /** Interactive and the panel really on (not AOD / dozing, not the first dark frames of a wake). */
    private boolean isAwake() {
        if (pm != null && !pm.isInteractive()) return false;
        Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        int st = d == null ? Display.STATE_UNKNOWN : d.getState();
        return st != Display.STATE_OFF && st != Display.STATE_DOZE && st != Display.STATE_DOZE_SUSPEND;
    }

    private void refresh() {
        if (!connected || km == null) return;
        boolean awake = isAwake();
        boolean locked = km.isKeyguardLocked();
        if (!awake || !locked) {
            shadePane = false;
            shadeScan = false;
            scanValid = false;
            kgLeaving = false;
            seenClean = false;
            if (unlocking) { unlocking = false; main.removeCallbacks(clearUnlocking); }
        }
        if (!locked) layoutValid = false;
        if (!locked && dismissedAt != 0) {
            // A swipe-down only dismisses the bar for this lock screen, not for good.
            dismissedAt = 0;
            EventLog.add(this, "back: unlocked (dismissal ends with the lock screen)");
        }
        boolean watch = awake && locked && current != null && dismissedAt == 0;
        setContentEvents(watch);
        boolean covered = scanValid ? shadeScan : shadePane;
        boolean show = watch && !covered && !kgLeaving && !unlocking;
        if (show) {
            if (bar == null) showBar();
            else if (bar.getVisibility() != View.VISIBLE) unpark();
            else if (hiding) reveal();
            main.removeCallbacks(kgPoll);
            if (bar != null) main.postDelayed(kgPoll, 150);
        } else if (bar != null) {
            main.removeCallbacks(kgPoll);
            if (!locked || unlocking) {
                // Unlocked: get out of the way immediately, no animation.
                removeBar();
            } else if (current != null && dismissedAt == 0) {
                // Screen off / AOD / shade open / keyguard covered: keep the window attached
                // but invisible and untouchable, so coming back is instant.
                park(!awake ? "screen off" : kgLeaving ? "keyguard covered" : "shade");
            } else if (!hiding) {
                hideBar(current == null ? "no session" : "dismissed");
            }
        }
        render();
    }

    private void park(String why) {
        if (bar == null) return;
        if (bar.getVisibility() != View.VISIBLE && why.equals(parkedWhy)) return;
        parkedWhy = why;
        main.removeCallbacks(tick);
        if (pill != null) pill.animate().cancel();
        if (expanded) setExpanded(false, false);
        if (bar.getVisibility() == View.VISIBLE) {
            bar.setVisibility(View.INVISIBLE);
            // An invisible window would still swallow touches meant for the tiles under it.
            setTouchable(false);
            if (!"screen off".equals(why)) EventLog.add(this, "bar hidden (" + why + ")");
        }
    }

    private void unpark() {
        place(false);
        bar.setVisibility(View.VISIBLE);
        setTouchable(true);
        hiding = false;
        if (!"screen off".equals(parkedWhy)) EventLog.add(this, "bar back");
        parkedWhy = null;
        if (pill != null) {
            // Short fade so it does not pop at full brightness ahead of the lock screen on wake.
            pill.animate().cancel();
            pill.setTranslationY(0f);
            pill.setScaleX(1f);
            pill.setScaleY(1f);
            pill.setAlpha(0f);
            pill.animate().alpha(1f).setDuration(220).setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    private void setTouchable(boolean touchable) {
        if (bar == null) return;
        try {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
            int flags = touchable ? lp.flags & ~WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    : lp.flags | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
            if (flags == lp.flags) return;
            lp.flags = flags;
            wm.updateViewLayout(bar, lp);
        } catch (Exception e) {
            Log.w(TAG, "touchable failed: " + e);
        }
    }

    // ---------------------------------------------------------------- SystemUI layout

    /** Content-changed events are noisy, so they are only requested while the bar may be on screen. */
    private void setContentEvents(boolean on) {
        if (on == contentEvents) return;
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            int base = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
            info.eventTypes = on ? base | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED : base;
            setServiceInfo(info);
        } catch (RuntimeException e) {
            Log.w(TAG, "setServiceInfo failed: " + e);
            return;
        }
        contentEvents = on;
        if (on) {
            // Know the layout before the bar is shown, so it does not jump afterwards.
            runScan(true, true);
        } else {
            scanPending = false;
            main.removeCallbacks(scan);
            main.removeCallbacks(settle);
        }
    }

    /** At most one scan per SCAN_MIN_MS; the first event of a burst scans right away. */
    private void requestScan() {
        if (!contentEvents || scanPending) return;
        scanPending = true;
        main.postDelayed(scan, Math.max(0, lastScanAt + SCAN_MIN_MS - SystemClock.uptimeMillis()));
    }

    /**
     * Reads SystemUI's windows and node tree (ids, class names, bounds - never text) to learn:
     * is the shade / quick settings / PIN screen up, is the keyguard being covered or leaving,
     * and which vertical bands of the lock screen are in use.
     */
    private void runScan(boolean again, boolean fromRefresh) {
        scanPending = false;
        main.removeCallbacks(scan);
        main.removeCallbacks(settle);
        if (!connected || !contentEvents) return;
        lastScanAt = SystemClock.uptimeMillis();

        boolean wasCovered = shadeScan, wasLeaving = kgLeaving, wasValid = scanValid;
        int[] oldOcc = occ;
        try {
            scanSysui();
        } catch (RuntimeException e) {
            // Fail safe: behave as before this feature existed.
            scanValid = false;
            Log.w(TAG, "scan failed: " + e);
        }
        // One more look after things settle; keep looking while hidden so the bar always comes back.
        if (again) main.postDelayed(settle, 450);
        else if (shadeScan || kgLeaving) main.postDelayed(settle, 700);

        if (fromRefresh) return;
        if (wasCovered != shadeScan || wasLeaving != kgLeaving || wasValid != scanValid) refresh();
        if (!Arrays.equals(oldOcc, occ)) place(true);
    }

    private void scanSysui() {
        Rect r = new Rect();
        int sw, sh;
        Rect screen = wm.getCurrentWindowMetrics().getBounds();
        sw = screen.width();
        sh = screen.height();

        List<AccessibilityWindowInfo> wins = null;
        try { wins = getWindows(); } catch (RuntimeException ignored) { }
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        boolean big = false;
        int appPct = 0;
        boolean winsKnown = wins != null && !wins.isEmpty();
        if (winsKnown) {
            for (AccessibilityWindowInfo w : wins) {
                if (w == null) continue;
                int type = w.getType();
                if (type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    w.getBoundsInScreen(r);
                    long area = (long) Math.max(0, r.width()) * Math.max(0, r.height());
                    appPct = Math.max(appPct, (int) (area * 100 / Math.max(1L, (long) sw * sh)));
                    continue;
                }
                if (type != AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                w.getBoundsInScreen(r);
                if (r.height() >= sh * 0.6f) big = true;
                AccessibilityNodeInfo root = null;
                try { root = w.getRoot(); } catch (RuntimeException ignored) { }
                CharSequence pkg = root == null ? null : root.getPackageName();
                if (pkg != null && SYSUI.contentEquals(pkg)) roots.add(root);
            }
        }
        if (roots.isEmpty()) {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            CharSequence pkg = root == null ? null : root.getPackageName();
            if (pkg != null && SYSUI.contentEquals(pkg)) roots.add(root);
        }

        // Keyguard covered (camera, call): an application window covers most of the screen.
        // Small / partial app windows and a missing or resized system window prove nothing
        // (unlock is handled by USER_PRESENT + the keyguard poll), so they never hide the bar.
        // Only trusted after the normal state was seen once.
        boolean app = appPct >= APP_COVER_PCT;
        if (winsKnown) {
            if (!app) {
                if (big) seenClean = true;
                kgLeaving = false;
            } else if (seenClean) {
                kgLeaving = true;
            }
            String win = "app=" + app + " keyguardWin=" + big + " leaving=" + kgLeaving
                    + (kgLeaving ? " (app window covers " + appPct + "% of screen)" : "");
            if (!win.equals(lastWinLog)) {
                lastWinLog = win;
                EventLog.add(this, "win: " + win);
            }
        }

        if (roots.isEmpty()) {
            scanValid = false;
            if (!warnedNoTree) {
                warnedNoTree = true;
                EventLog.add(this, "scan: no SystemUI tree (turn the accessibility service off and on?)");
            }
            return;
        }
        warnedNoTree = false;

        int nodes = 0, tiles = 0, ignored = 0, keys = 0;
        String qsId = null, bouncerId = null;
        StringBuilder tileLog = new StringBuilder(), ignoredLog = new StringBuilder();
        int tilesMaxY = Math.round(sh * TILES_MAX_Y);
        List<int[]> spans = new ArrayList<>();
        List<String> newIds = null;
        int minH = dp(4), maxH = sh / 2;
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>(roots);
        while (!queue.isEmpty() && nodes < SCAN_MAX_NODES) {
            AccessibilityNodeInfo n = queue.poll();
            nodes++;
            if (!n.isVisibleToUser()) continue; // nothing below it is visible either
            n.getBoundsInScreen(r);
            int children = n.getChildCount();
            boolean row = false;
            boolean tile = false;
            boolean notTile = false;
            String id = n.getViewIdResourceName();
            if (id != null) {
                int slash = id.lastIndexOf('/');
                if (slash >= 0) id = id.substring(slash + 1);
                if (loggedIds.size() < 200 && loggedIds.add(id)) {
                    if (newIds == null) newIds = new ArrayList<>();
                    newIds.add(id);
                }
                // A QS container only counts when it is really laid out: wide, not a sliver, up top.
                if (qsId == null && matches(id, QS_IDS) && r.width() >= sw / 2
                        && r.height() >= dp(32) && r.top < sh * 0.6f) {
                    qsId = id + " " + pct(r.top, sh) + "-" + pct(r.bottom, sh) + "%";
                }
                // The PIN / pattern / password screen: a large container, not a stray small view.
                if (bouncerId == null && matches(id, BOUNCER_IDS) && r.width() >= sw / 2
                        && r.height() >= sh / 5) {
                    bouncerId = id + " " + pct(r.top, sh) + "-" + pct(r.bottom, sh) + "%";
                }
                if (id.length() == 4 && id.startsWith("key") && Character.isDigit(id.charAt(3))) keys++;
                row = matches(id, ROW_IDS);
                tile = id.contains("qs_tile") || id.startsWith("tile_");
                notTile = matches(id, NOT_TILE_IDS);
            }
            // Quick-settings tiles are toggles in a grid near the top. The lock screen's own
            // toggles (bottom shortcuts: ringer mode, flashlight) are low on the screen: ignored.
            CharSequence cls = n.getClassName();
            if (tile || n.isCheckable() || (cls != null && cls.toString().endsWith(".Switch"))) {
                int cy = r.centerY();
                boolean counts = !notTile && r.height() >= dp(24) && r.width() >= dp(24)
                        && cy > 0 && cy < tilesMaxY;
                StringBuilder sb = counts ? tileLog : ignoredLog;
                if ((counts ? tiles : ignored) < 6) {
                    if (sb.length() > 0) sb.append(',');
                    sb.append(pct(cy, sh)).append('%');
                    if (id != null) sb.append(':').append(id);
                }
                if (counts) tiles++; else ignored++;
            }
            // Drawn things (leaves) and whole notification rows are obstacles; big containers are not.
            if ((children == 0 || row) && r.height() >= minH && r.height() <= maxH
                    && r.width() > 0 && r.right > 0 && r.left < sw && r.bottom > 0 && r.top < sh) {
                spans.add(new int[] { Math.max(0, r.top), Math.min(sh, r.bottom) });
            }
            if (row) continue;
            for (int i = 0; i < children; i++) {
                AccessibilityNodeInfo c = null;
                try { c = n.getChild(i); } catch (RuntimeException ignored) { }
                if (c != null) queue.add(c);
            }
        }

        if (newIds != null) {
            // New ids only, a few per line, so the in-app log can be used to tune the lists above.
            StringBuilder sb = new StringBuilder();
            for (String s : newIds) {
                if (sb.length() + s.length() > 150) { EventLog.add(this, "ids+: " + sb); sb.setLength(0); }
                if (sb.length() > 0) sb.append(',');
                sb.append(s);
            }
            if (sb.length() > 0) EventLog.add(this, "ids+: " + sb);
        }

        // kind = what decided it (logged once per change); detail = the exact evidence.
        String kind = bouncerId != null ? "bouncer id" : keys >= 6 ? "bouncer keypad"
                : qsId != null ? "qs id" : tiles >= MIN_TILES ? "tiles" : null;
        String detail = bouncerId != null ? "bouncer id=" + bouncerId
                : keys >= 6 ? "bouncer keypad keys=" + keys
                : qsId != null ? "id=" + qsId + " tiles=" + tiles
                : "tiles=" + tiles + " at " + tileLog;
        shadeScan = kind != null;
        scanValid = true;
        String cover = kind == null ? "off" : "on " + kind;
        if (!cover.equals(lastCoverLog)) {
            lastCoverLog = cover;
            EventLog.add(this, "shade: " + (kind == null ? "off" : "on (" + detail + ")") + " nodes=" + nodes);
        }
        // Toggles that did not count (too few, too low, lock-screen ids): logged once per set.
        String ign = (ignored > 0 ? "low/keyguard " + ignored + " at " + ignoredLog : "")
                + (kind == null && tiles > 0 ? " top " + tiles + " (<" + MIN_TILES + ") at " + tileLog : "");
        if (!ign.equals(lastIgnoredLog)) {
            lastIgnoredLog = ign;
            if (!ign.isEmpty()) EventLog.add(this, "toggles ignored: " + ign.trim());
        }

        // The lock-screen layout is only meaningful while nothing covers it.
        if (!shadeScan && !kgLeaving) {
            occ = merge(spans);
            scanScreenH = sh;
            layoutValid = true;
        }
    }

    private static int pct(int v, int of) {
        return of <= 0 ? 0 : v * 100 / of;
    }

    private static boolean matches(String id, String[] candidates) {
        for (String c : candidates) if (id.contains(c)) return true;
        return false;
    }

    /** Sorted, merged [top, bottom] pairs. */
    private static int[] merge(List<int[]> spans) {
        spans.sort((a, b) -> Integer.compare(a[0], b[0]));
        int[] out = new int[spans.size() * 2];
        int n = 0;
        for (int[] s : spans) {
            if (n > 0 && s[0] <= out[n - 1]) out[n - 1] = Math.max(out[n - 1], s[1]);
            else { out[n++] = s[0]; out[n++] = s[1]; }
        }
        return Arrays.copyOf(out, n);
    }

    /** Screen height in px (from the last scan, else the window metrics). */
    private int screenH() {
        if (scanScreenH > 0) return scanScreenH;
        try { return wm.getCurrentWindowMetrics().getBounds().height(); }
        catch (RuntimeException e) { return getResources().getDisplayMetrics().heightPixels; }
    }

    /**
     * The only part of the lock screen the bar may use: below the clock / date / weather /
     * notifications and above the lock icon / bottom shortcuts. [top, bottom] in screen px.
     * Never above 28% of the screen (clock + date + weather live there on a Pixel), never
     * below 63% (lock icon / fingerprint sensor sits at ~69%), whatever the scan says.
     */
    private int[] zone() {
        int sh = screenH();
        int top = Math.round(sh * 0.28f);
        // Keep well clear of the lock icon: it is also the fingerprint sensor, and a thumb
        // heading for it used to land on the bar (build 104: accidental swipe-down dismiss).
        int bottom = Math.round(sh * 0.63f);
        if (layoutValid && occ.length > 0 && scanScreenH > 0) {
            int split = Math.round(sh * 0.66f);
            for (int i = 0; i + 1 < occ.length; i += 2) {
                int t = occ[i], b = occ[i + 1];
                if (t < split) top = Math.max(top, b);   // clock, date, notifications
                else bottom = Math.min(bottom, t - dp(24)); // lock icon / sensor, shortcuts
            }
        }
        int gap = dp(8);
        return new int[] { top + gap, Math.max(top + gap, bottom - gap) };
    }

    /**
     * Where a box of this height can sit inside the zone, as close as possible to the wanted
     * position. Both values are the box's bottom edge measured up from the screen bottom.
     * Returns -1 if the zone is too small for it.
     */
    private int fit(int height, int wantBottom) {
        int sh = screenH();
        int[] z = zone();
        if (z[1] - z[0] < height) return -1;
        int wantTop = sh - wantBottom - height;
        int t = Math.max(z[0], Math.min(wantTop, z[1] - height));
        return sh - t - height;
    }

    /** The user's chosen position (slider / drag), as the pill's bottom above the screen bottom. */
    private int wantedBottom() {
        return dp(prefs.getInt(KEY_Y_DP, DEFAULT_Y_DP)) + bottomInset;
    }

    /** Bottom of the collapsed pill: the user's position, nudged into the nearest free band. */
    private int collapsedBottom() {
        int want = wantedBottom();
        int b = fit(dp(BAR_HEIGHT_DP), want);
        String note = !layoutValid ? "" : b < 0 ? "no room between notifications and lock icon"
                : b == want ? "" : pxToDp(want) + "dp -> " + pxToDp(b) + "dp";
        if (!note.equals(lastAvoidLog)) {
            lastAvoidLog = note;
            if (note.isEmpty()) EventLog.add(this, "avoid: at chosen position");
            else EventLog.add(this, "avoid: " + note + " busy%=" + busy());
        }
        if (b < 0) b = screenH() - zone()[1]; // lots of notifications: just above the lock icon
        return b;
    }

    /** Occupied bands as percentages of the screen height, e.g. "0-5 8-14 27-33". */
    private String busy() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < occ.length && scanScreenH > 0; i += 2) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(occ[i] * 100 / scanScreenH).append('-').append(occ[i + 1] * 100 / scanScreenH);
        }
        return sb.toString();
    }

    private int pxToDp(int px) {
        return Math.round(px / getResources().getDisplayMetrics().density);
    }

    /** Moves the window to where the pill / card should be for the current layout and state. */
    private void place(boolean animate) {
        if (bar == null || touching) return;
        measureInset();
        int b = collapsedBottom();
        if (expanded) {
            // Wanting the same bottom edge = grow upward; otherwise the card slides down / away.
            int cb = fit(dp(BAR_HEIGHT_DP) + dp(EXTRA_DP), b);
            if (cb < 0) {
                EventLog.add(this, "no room for the card");
                setExpanded(false, animate); // places again, collapsed
                return;
            }
            b = cb;
        }
        moveTo(Math.max(0, b - bottomInset - dp(PAD_V_DP)), animate);
    }

    /** Learns the nav-bar inset from where the window really ended up. */
    private void measureInset() {
        if (bar == null || !bar.isLaidOut() || yAnim != null || scanScreenH <= 0) return;
        if (heightAnim != null && heightAnim.isRunning()) return;
        // The window manager applies moves a little later; only trust a position that has settled.
        if (SystemClock.uptimeMillis() - lastYChange < 500) return;
        int[] loc = new int[2];
        bar.getLocationOnScreen(loc);
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
        int inset = scanScreenH - lp.y - (loc[1] + bar.getHeight());
        if (inset >= 0 && inset < dp(80)) bottomInset = inset;
    }

    private void moveTo(final int y, boolean animate) {
        final View target = bar;
        final WindowManager.LayoutParams lp = (WindowManager.LayoutParams) target.getLayoutParams();
        if (yAnim != null && yTarget == y) return; // already on its way there
        if (yAnim != null) { yAnim.cancel(); yAnim = null; }
        if (lp.y == y) return;
        yTarget = y;
        lastYChange = SystemClock.uptimeMillis();
        if (!animate || target.getVisibility() != View.VISIBLE) {
            lp.y = y;
            try { wm.updateViewLayout(target, lp); } catch (Exception ignored) { }
            return;
        }
        if (Math.abs(lp.y - y) < dp(4)) return; // don't chase small layout jitter
        // Same timing as the height animation, so a card growing downward keeps its top still.
        final ValueAnimator a = ValueAnimator.ofInt(lp.y, y);
        a.setDuration(280);
        a.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
        a.addUpdateListener(an -> {
            if (bar != target) return;
            lp.y = (Integer) an.getAnimatedValue();
            lastYChange = SystemClock.uptimeMillis();
            try { wm.updateViewLayout(target, lp); } catch (Exception ignored) { }
        });
        a.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator animation) {
                if (yAnim == a) yAnim = null;
            }
        });
        yAnim = a;
        a.start();
    }

    private int barWidth() {
        int screen;
        try {
            screen = wm.getCurrentWindowMetrics().getBounds().width();
        } catch (RuntimeException e) {
            screen = getResources().getDisplayMetrics().widthPixels;
        }
        return Math.max(dp(200), screen - 2 * dp(MARGIN_DP));
    }

    private int barY() {
        // Bottom-anchored: the window ends PAD_V_DP below the visible pill.
        return Math.max(0, collapsedBottom() - bottomInset - dp(PAD_V_DP));
    }

    private void showBar() {
        FrameLayout root = new FrameLayout(this);
        root.setPadding(0, dp(PAD_V_DP), 0, dp(PAD_V_DP));
        root.setClipChildren(false);
        root.setClipToPadding(false);

        // Glass pill: translucent dark tint (hue follows the artwork) + hairline light stroke.
        // No real blur: an overlay view has no public shape-aware background-blur API.
        FrameLayout p = new FrameLayout(this);
        pillBg = new GradientDrawable();
        pillBg.setCornerRadius(dp(22));
        pillBg.setColor(curTint);
        pillBg.setStroke(dp(1), 0x30FFFFFF);
        p.setBackground(pillBg);
        p.setClipToOutline(true);
        root.addView(p, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP)));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(10), 0, dp(8), 0);
        p.addView(row, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP), Gravity.TOP));

        art = new ImageView(this);
        art.setScaleType(ImageView.ScaleType.FIT_XY);
        final float artRadius = dp(12);
        art.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), artRadius);
            }
        });
        art.setClipToOutline(true);
        row.addView(art, new LinearLayout.LayoutParams(dp(ART_DP), dp(ART_DP)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colLp.setMarginStart(dp(12));
        colLp.setMarginEnd(dp(6));
        row.addView(col, colLp);

        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setIncludeFontPadding(false);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.MARQUEE);
        title.setMarqueeRepeatLimit(-1);
        title.setSelected(true); // marquee runs only on a selected/focused view
        col.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        subtitle = new TextView(this);
        subtitle.setTextColor(0xB3FFFFFF);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subtitle.setIncludeFontPadding(false);
        subtitle.setSingleLine(true);
        subtitle.setEllipsize(TextUtils.TruncateAt.END);
        // Subtitle row: animated equalizer while playing, then artist / app name.
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams subRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subRowLp.topMargin = dp(3);
        col.addView(subRow, subRowLp);
        eq = new EqBars(this);
        eq.setColor(curAccent);
        LinearLayout.LayoutParams eqLp = new LinearLayout.LayoutParams(dp(10), dp(9));
        eqLp.setMarginEnd(dp(6));
        subRow.addView(eq, eqLp);
        subRow.addView(subtitle, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        row.addView(button(R.drawable.ic_prev, "prev", "Previous", false,
                w -> w.c.getTransportControls().skipToPrevious()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));

        playPause = button(R.drawable.ic_play, "play/pause", "Play", true, w -> {
            if (playingLike(w.st())) w.c.getTransportControls().pause();
            else w.c.getTransportControls().play();
        });
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(dp(44), dp(44));
        playLp.setMarginStart(dp(2));
        playLp.setMarginEnd(dp(2));
        row.addView(playPause, playLp);

        row.addView(button(R.drawable.ic_next, "next", "Next", false,
                w -> w.c.getTransportControls().skipToNext()),
                new LinearLayout.LayoutParams(dp(40), dp(40)));

        buildExtra(p);

        dots = new TextView(this);
        dots.setTextColor(0x99FFFFFF);
        dots.setTextSize(TypedValue.COMPLEX_UNIT_SP, 6);
        dots.setIncludeFontPadding(false);
        dots.setVisibility(View.GONE);
        FrameLayout.LayoutParams dotsLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        dotsLp.bottomMargin = dp(5);
        p.addView(dots, dotsLp);

        progress = new ProgressLine(this);
        progress.setColor(curAccent);
        progress.setVisibility(View.INVISIBLE);
        p.addView(progress, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(3), Gravity.BOTTOM));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                barWidth(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.y = barY();
        lp.setTitle("LockBar");

        // Fresh views: forget what the previous bar instance was showing.
        metaSig = null;
        artDone = false;
        artSource = null;
        artPkg = null;
        shownPlaying = -1;
        hiding = false;

        try {
            wm.addView(root, lp);
        } catch (Exception e) {
            clearViews();
            EventLog.add(this, "ERROR could not add overlay: " + e);
            return;
        }
        bar = root;
        parkedWhy = null;
        pill = p;
        texts = col;
        View.OnTouchListener drag = dragListener();
        art.setOnTouchListener(drag);
        col.setOnTouchListener(drag);
        EventLog.add(this, "bar shown over lock screen");

        p.setAlpha(0f);
        p.setTranslationY(dp(10));
        p.setScaleX(0.96f);
        p.setScaleY(0.96f);
        reveal();
    }

    /** Fade + slide in (also used to cancel a fade-out that is still running). */
    private void reveal() {
        if (pill == null) return;
        if (hiding) EventLog.add(this, "bar shown over lock screen");
        hiding = false;
        pill.animate().cancel();
        pill.animate().alpha(1f).translationY(0f).scaleX(1f).scaleY(1f)
                .setDuration(280)
                .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
                .start();
    }

    private void hideBar(String why) {
        if (bar == null || hiding) return;
        hiding = true;
        main.removeCallbacks(tick);
        EventLog.add(this, "bar hidden (" + why + ")");
        final View leaving = bar;
        pill.animate().cancel();
        pill.animate().alpha(0f).translationY(-dp(6)).scaleX(0.97f).scaleY(0.97f)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> { if (bar == leaving && hiding) removeBar(); })
                .start();
    }

    /** Detaches the window immediately. Safe to call in any state. */
    private void removeBar() {
        main.removeCallbacks(tick);
        if (colorAnim != null) { colorAnim.cancel(); colorAnim = null; }
        if (shapeAnim != null) { shapeAnim.cancel(); shapeAnim = null; }
        if (bar == null) return;
        boolean logged = hiding;
        if (pill != null) pill.animate().cancel();
        try { wm.removeViewImmediate(bar); } catch (Exception ignored) { }
        clearViews();
        if (!logged) EventLog.add(this, "bar hidden");
    }

    private void clearViews() {
        bar = null;
        pill = null;
        pillBg = null;
        art = null;
        texts = null;
        title = null;
        subtitle = null;
        playPause = null;
        playBg = null;
        progress = null;
        dots = null;
        eq = null;
        extra = null;
        seek = null;
        tElapsed = null;
        tRemain = null;
        actionsRow = null;
        outIcon = null;
        volume = null;
        expanded = false;
        seeking = false;
        volumeTouch = false;
        actionsSig = null;
        if (heightAnim != null) { heightAnim.cancel(); heightAnim = null; }
        if (yAnim != null) { yAnim.cancel(); yAnim = null; }
        touching = false;
        artSource = null;
        hiding = false;
    }

    /**
     * Long-press the artwork or the text, then drag to move the bar up/down.
     * The new position is saved and also shown on the slider in the app.
     */
    private View.OnTouchListener dragListener() {
        return new View.OnTouchListener() {
            float downRawY;
            float downRawX;
            int downY;
            boolean dragging;
            boolean swiped;
            final Runnable arm = () -> {
                if (bar == null || pill == null) return;
                dragging = true;
                pill.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                pill.animate().scaleX(1.03f).scaleY(1.03f).setDuration(120).start();
            };

            @Override public boolean onTouch(View v, MotionEvent e) {
                if (bar == null) return false;
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        touching = true;
                        if (yAnim != null) { yAnim.cancel(); yAnim = null; }
                        downRawY = e.getRawY();
                        downRawX = e.getRawX();
                        downY = lp.y;
                        dragging = false;
                        swiped = false;
                        main.postDelayed(arm, LONG_PRESS_MS);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (!dragging) {
                            float dx = e.getRawX() - downRawX;
                            float dy = e.getRawY() - downRawY;
                            // Moved before the long-press fired: not a drag.
                            if (Math.abs(dx) > dp(8) || Math.abs(dy) > dp(8)) main.removeCallbacks(arm);
                            // Horizontal swipe: switch to the next/previous app.
                            if (!swiped && Math.abs(dx) > dp(40) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                                swiped = true;
                                switchSession(dx < 0 ? 1 : -1);
                            }
                            // Vertical swipe: up expands; down collapses, or dismisses when collapsed.
                            if (!swiped && Math.abs(dy) > dp(36) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                                if (dy < 0) {
                                    swiped = true;
                                    if (!expanded) setExpanded(true, true);
                                } else if (expanded) {
                                    swiped = true;
                                    setExpanded(false, true);
                                } else if (dy > dp(DISMISS_DP) && dy > Math.abs(dx) * 2f) {
                                    // Collapsed + down = dismiss, but only for a quick, long flick.
                                    swiped = true;
                                    long ms = e.getEventTime() - e.getDownTime();
                                    String how = "swipe dy=" + pxToDp(Math.round(dy)) + "dp " + ms + "ms from y="
                                            + Math.round(downRawY * 100 / screenH()) + "%";
                                    if (ms <= DISMISS_MS) dismiss(how);
                                    else EventLog.add(LockBarService.this, "swipe down ignored (too slow): " + how);
                                }
                            }
                            return true;
                        }
                        // Gravity is BOTTOM, so moving the finger up increases y.
                        // Clamped to the allowed zone: can't go over the clock/date or below the lock icon.
                        int sh = screenH();
                        int[] z = zone();
                        int pillH = pill != null && pill.getHeight() > 0 ? pill.getHeight() : dp(BAR_HEIGHT_DP);
                        int yMin = sh - z[1] - bottomInset - dp(PAD_V_DP);
                        int yMax = Math.max(yMin, sh - z[0] - pillH - bottomInset - dp(PAD_V_DP));
                        lp.y = Math.max(Math.max(0, yMin), Math.min(yMax,
                                downY - Math.round(e.getRawY() - downRawY)));
                        lastYChange = SystemClock.uptimeMillis();
                        try { wm.updateViewLayout(bar, lp); } catch (Exception ignored) { }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        main.removeCallbacks(arm);
                        touching = false;
                        if (!dragging && !swiped && e.getActionMasked() == MotionEvent.ACTION_UP
                                && e.getEventTime() - e.getDownTime() < LONG_PRESS_MS) {
                            setExpanded(!expanded, true); // plain tap
                        }
                        if (dragging) {
                            dragging = false;
                            if (pill != null) pill.animate().scaleX(1f).scaleY(1f).setDuration(160).start();
                            int bottomDp = Math.round((lp.y + dp(PAD_V_DP))
                                    / getResources().getDisplayMetrics().density);
                            prefs.edit().putInt(KEY_Y_DP, bottomDp).apply();
                            EventLog.add(LockBarService.this, "moved bar to " + bottomDp + " dp from bottom");
                        }
                        // Settle into the nearest free band (also when the position did not change).
                        place(true);
                        return true;
                    default:
                        return true;
                }
            }
        };
    }

    private List<Watch> candidates() {
        List<Watch> out = new ArrayList<>();
        for (Watch w : watched) if (score(w) >= 0) out.add(w);
        return out;
    }

    /** dir = +1 next app, -1 previous app (wraps around), like the system player's carousel. */
    private void switchSession(int dir) {
        List<Watch> list = candidates();
        if (list.size() < 2 || current == null) return;
        int i = 0;
        for (int k = 0; k < list.size(); k++) if (sameSession(list.get(k), current)) i = k;
        Watch next = list.get((i + dir + list.size()) % list.size());
        manual = next;
        manualAt = android.os.SystemClock.elapsedRealtime();
        current = next;
        EventLog.add(this, "switched to: " + next.pkg);
        if (pill != null) pill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
        // Content slides in from the side the finger came from.
        float from = dir > 0 ? dp(28) : -dp(28);
        for (View v : new View[] { art, texts }) {
            if (v == null) continue;
            v.animate().cancel();
            v.setTranslationX(from);
            v.setAlpha(0.2f);
            v.animate().translationX(0f).alpha(1f).setDuration(220)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
        render();
    }

    private void updateDots() {
        if (dots == null) return;
        List<Watch> list = candidates();
        if (list.size() < 2) { dots.setVisibility(View.GONE); return; }
        StringBuilder sb = new StringBuilder();
        for (Watch w : list) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(current != null && sameSession(w, current) ? '\u25CF' : '\u25CB');
        }
        dots.setText(sb);
        dots.setVisibility(View.VISIBLE);
    }

    // ---------------------------------------------------------------- expanded card

    private void buildExtra(FrameLayout p) {
        extra = new LinearLayout(this);
        extra.setOrientation(LinearLayout.VERTICAL);
        extra.setPadding(dp(14), 0, dp(14), dp(10));
        extra.setVisibility(View.GONE);
        extra.setAlpha(0f);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(EXTRA_DP), Gravity.TOP);
        lp.topMargin = dp(BAR_HEIGHT_DP);
        p.addView(extra, lp);

        // Seek row: elapsed | bar | remaining
        LinearLayout seekRow = new LinearLayout(this);
        seekRow.setGravity(Gravity.CENTER_VERTICAL);
        tElapsed = smallText();
        tRemain = smallText();
        seek = new SeekBar(this);
        seek.setMax(1000);
        seek.setProgressBackgroundTintList(ColorStateList.valueOf(0x40FFFFFF));
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int v, boolean fromUser) {
                if (fromUser && duration > 0 && tElapsed != null) tElapsed.setText(fmt(v * duration / 1000));
            }
            @Override public void onStartTrackingTouch(SeekBar sb) {
                seeking = true;
                main.removeCallbacks(tick);
            }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seeking = false;
                Watch w = current;
                if (w != null && duration > 0) {
                    long to = (long) sb.getProgress() * duration / 1000;
                    try {
                        w.c.getTransportControls().seekTo(to);
                        EventLog.add(LockBarService.this, "seek to " + fmt(to));
                    } catch (RuntimeException e) {
                        EventLog.add(LockBarService.this, "ERROR seek failed: " + e);
                    }
                }
                updateProgress();
            }
        });
        seekRow.addView(tElapsed, new LinearLayout.LayoutParams(dp(44), LinearLayout.LayoutParams.WRAP_CONTENT));
        seekRow.addView(seek, new LinearLayout.LayoutParams(0, dp(32), 1f));
        tRemain.setGravity(Gravity.END);
        seekRow.addView(tRemain, new LinearLayout.LayoutParams(dp(48), LinearLayout.LayoutParams.WRAP_CONTENT));
        extra.addView(seekRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(36)));

        // Bottom row: the app's own buttons (like, shuffle, ...) | output icon + volume
        LinearLayout bottom = new LinearLayout(this);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        actionsRow = new LinearLayout(this);
        actionsRow.setGravity(Gravity.CENTER_VERTICAL);
        bottom.addView(actionsRow, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f));
        outIcon = new ImageView(this);
        outIcon.setImageResource(R.drawable.ic_speaker);
        outIcon.setImageTintList(ColorStateList.valueOf(0xCCFFFFFF));
        bottom.addView(outIcon, new LinearLayout.LayoutParams(dp(20), dp(20)));
        volume = new SeekBar(this);
        volume.setProgressBackgroundTintList(ColorStateList.valueOf(0x40FFFFFF));
        volume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int v, boolean fromUser) {
                Watch w = current;
                if (!fromUser || w == null) return;
                try { w.c.setVolumeTo(v, 0); } catch (RuntimeException e) { Log.w(TAG, "volume: " + e); }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { volumeTouch = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                volumeTouch = false;
                EventLog.add(LockBarService.this, "volume " + sb.getProgress() + "/" + sb.getMax());
            }
        });
        bottom.addView(volume, new LinearLayout.LayoutParams(dp(120), dp(32)));
        extra.addView(bottom, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(44)));
        applyColors(curAccent, curOnAccent, curTint);
    }

    private TextView smallText() {
        TextView t = new TextView(this);
        t.setTextColor(0xB3FFFFFF);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        t.setFontFeatureSettings("tnum");
        t.setIncludeFontPadding(false);
        return t;
    }

    /**
     * Tap (or swipe up) grows the pill into a card. It grows upward when there is room above,
     * otherwise downward / into the nearest free band (see place), and refuses when the
     * lock-screen layout is known and the card fits nowhere.
     */
    private void setExpanded(boolean e, boolean animate) {
        if (pill == null || extra == null || e == expanded) return;
        if (e && fit(dp(BAR_HEIGHT_DP) + dp(EXTRA_DP), collapsedBottom()) < 0) {
            EventLog.add(this, "no room for the card");
            pill.performHapticFeedback(HapticFeedbackConstants.REJECT);
            return;
        }
        expanded = e;
        EventLog.add(this, e ? "expanded" : "collapsed");
        final View panel = extra;
        final View p = pill;
        final FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) p.getLayoutParams();
        int from = lp.height;
        int to = dp(BAR_HEIGHT_DP) + (e ? dp(EXTRA_DP) : 0);
        if (heightAnim != null) heightAnim.cancel();
        panel.animate().cancel();
        if (e) {
            panel.setVisibility(View.VISIBLE);
            actionsSig = null;
        }
        if (dots != null) dots.setAlpha(e ? 0f : 1f);
        if (!animate) {
            lp.height = to;
            p.setLayoutParams(lp);
            panel.setAlpha(e ? 1f : 0f);
            if (!e) panel.setVisibility(View.GONE);
        } else {
            p.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            heightAnim = ValueAnimator.ofInt(from, to);
            heightAnim.setDuration(280);
            heightAnim.setInterpolator(new PathInterpolator(0.2f, 0f, 0f, 1f));
            heightAnim.addUpdateListener(an -> {
                lp.height = (Integer) an.getAnimatedValue();
                p.setLayoutParams(lp);
            });
            heightAnim.start();
            panel.animate().alpha(e ? 1f : 0f).setStartDelay(e ? 90 : 0).setDuration(e ? 200 : 110)
                    .withEndAction(() -> { if (!expanded) panel.setVisibility(View.GONE); })
                    .start();
        }
        // A swipe-up expands mid-touch; the window still has to follow.
        boolean wasTouching = touching;
        touching = false;
        place(animate);
        touching = wasTouching;
        render();
    }

    /** The app's own buttons from PlaybackState.getCustomActions() (like, shuffle, repeat, 30s skip...). */
    private void renderActions(Watch w) {
        if (actionsRow == null) return;
        List<PlaybackState.CustomAction> list = w.state == null ? null : w.state.getCustomActions();
        StringBuilder sig = new StringBuilder(w.pkg);
        if (list != null) for (PlaybackState.CustomAction ca : list) sig.append('|').append(ca.getAction()).append(ca.getIcon());
        if (sig.toString().equals(actionsSig)) return;
        actionsSig = sig.toString();
        actionsRow.removeAllViews();
        if (list == null || list.isEmpty()) return;
        Resources res;
        try {
            res = getPackageManager().getResourcesForApplication(w.pkg);
        } catch (Exception e) {
            return;
        }
        int shown = 0;
        for (PlaybackState.CustomAction ca : list) {
            if (shown >= 4) break;
            Drawable d = null;
            try { d = res.getDrawable(ca.getIcon(), null); } catch (Exception ignored) { }
            if (d == null) continue;
            shown++;
            ImageView b = new ImageView(this);
            b.setImageDrawable(d);
            b.setScaleType(ImageView.ScaleType.FIT_CENTER);
            b.setPadding(dp(8), dp(8), dp(8), dp(8));
            b.setImageTintList(ColorStateList.valueOf(0xE6FFFFFF));
            b.setContentDescription(ca.getName());
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, null));
            final String action = ca.getAction();
            final CharSequence name = ca.getName();
            b.setOnClickListener(v -> {
                Watch cw = current;
                if (cw == null) return;
                EventLog.add(this, "TAP " + name + " while locked=" + (km != null && km.isKeyguardLocked()));
                v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                try { cw.c.getTransportControls().sendCustomAction(action, null); }
                catch (RuntimeException e) { EventLog.add(this, "ERROR action failed: " + e); }
            });
            actionsRow.addView(b, new LinearLayout.LayoutParams(dp(38), dp(38)));
        }
    }

    /** Cast (remote) sessions get the cast device's volume; local ones the media volume. */
    private void renderVolume(Watch w) {
        if (volume == null || outIcon == null) return;
        MediaController.PlaybackInfo info = null;
        try { info = w.c.getPlaybackInfo(); } catch (RuntimeException ignored) { }
        boolean remote = info != null
                && info.getPlaybackType() == MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE;
        outIcon.setImageResource(remote ? R.drawable.ic_cast : R.drawable.ic_speaker);
        outIcon.setContentDescription(remote ? "Casting" : "This phone");
        if (info == null || info.getMaxVolume() <= 0) {
            volume.setEnabled(false);
            return;
        }
        volume.setEnabled(info.getVolumeControl() != VolumeProvider.VOLUME_CONTROL_FIXED);
        volume.setMax(info.getMaxVolume());
        volume.setProgress(info.getCurrentVolume());
    }

    /** Swipe down on the collapsed bar: hide until something starts playing or the track changes. */
    private void dismiss(String how) {
        dismissedAt = SystemClock.elapsedRealtime();
        EventLog.add(this, "dismissed (returns when something new plays) " + how);
        if (pill != null) pill.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
        hideBar("dismissed");
    }

    /** Three little bars that dance while audio plays (not audio-reactive: that needs mic permission). */
    private static final class EqBars extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean running;

        EqBars(Context c) {
            super(c);
            paint.setColor(Color.WHITE);
        }

        void setColor(int c) {
            paint.setColor(c);
            invalidate();
        }

        void setRunning(boolean r) {
            running = r;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float bw = w / 5f;
            long t = SystemClock.uptimeMillis();
            for (int i = 0; i < 3; i++) {
                float f = running
                        ? 0.3f + 0.7f * (0.5f + 0.5f * (float) Math.sin(t / (110.0 + i * 37) + i * 1.9))
                        : 0.3f;
                float bh = Math.max(bw, h * f);
                float x = i * 2 * bw;
                canvas.drawRoundRect(x, h - bh, x + bw, h, bw / 2, bw / 2, paint);
            }
            if (running && isShown()) postInvalidateOnAnimation();
        }
    }

    private interface Action {
        void run(Watch w);
    }

    private ImageView button(int icon, String name, String description, boolean filled, Action action) {
        ImageView b = new ImageView(this);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setContentDescription(description);
        if (filled) {
            playBg = new GradientDrawable();
            playBg.setColor(curAccent);
            playBg.setCornerRadius(dp(22));
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), playBg, null));
            b.setImageTintList(ColorStateList.valueOf(curOnAccent));
        } else {
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, null));
            b.setImageTintList(ColorStateList.valueOf(0xF2FFFFFF));
        }
        // Subtle press feedback; returns false so the click still fires.
        b.setOnTouchListener((v, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    v.animate().scaleX(0.86f).scaleY(0.86f).setDuration(90)
                            .setInterpolator(new DecelerateInterpolator()).start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.animate().scaleX(1f).scaleY(1f).setDuration(260)
                            .setInterpolator(new OvershootInterpolator(3f)).start();
                    break;
                default:
                    break;
            }
            return false;
        });
        b.setOnClickListener(v -> {
            Watch w = current;
            // Test 1: if this line appears in the log while locked, touches work.
            EventLog.add(this, "TAP " + name + " while locked=" + (km != null && km.isKeyguardLocked())
                    + " session=" + (w == null ? "none" : w.pkg + " " + w.type));
            v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
            if (w != null) {
                try { action.run(w); } catch (Exception e) { EventLog.add(this, "ERROR control failed: " + e); }
            }
        });
        return b;
    }

    // ---------------------------------------------------------------- rendering

    private void render() {
        if (bar == null || current == null) return;
        updateDots();
        Watch w = current;
        MediaMetadata md = w.md;
        boolean first = metaSig == null;

        String t = text(md, MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        String a = text(md, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        String app = appLabel(w);
        if (t == null) t = app;
        else if (a == null) a = app;
        if (a != null && a.equals(t)) a = null;

        String sig = w.pkg + '\n' + t + '\n' + a;
        if (!sig.equals(metaSig)) {
            metaSig = sig;
            setTexts(t, a, !first);
        }

        if (!artDone || md != artSource || !w.pkg.equals(artPkg)) {
            boolean animate = artDone;
            artDone = true;
            artSource = md;
            artPkg = w.pkg;
            duration = md == null ? 0 : md.getLong(MediaMetadata.METADATA_KEY_DURATION);
            updateArt(md, w.pkg, animate);
        }

        int playing = playingLike(w.st()) ? 1 : 0;
        if (playing != shownPlaying) {
            boolean animate = shownPlaying != -1;
            shownPlaying = playing;
            playPause.setImageResource(playing == 1 ? R.drawable.ic_pause : R.drawable.ic_play);
            playPause.setContentDescription(playing == 1 ? "Pause" : "Play");
            // Expressive shape morph: circle when paused, rounded square while playing.
            morphPlayShape(playing == 1 ? dp(15) : dp(22), animate);
        }
        if (eq != null) eq.setRunning(playing == 1);
        if (expanded) {
            renderActions(w);
            if (!volumeTouch) renderVolume(w);
        }
        updateProgress();
    }

    private static String text(MediaMetadata md, String... keys) {
        if (md == null) return null;
        for (String k : keys) {
            String s = md.getString(k);
            if (s != null && !s.trim().isEmpty()) return s;
        }
        return null;
    }

    private void setTexts(String t, String sub, boolean animate) {
        pendingTitle = t;
        pendingSub = sub;
        final TextView tv = title;
        final TextView sv = subtitle;
        final View box = texts;
        if (box == null) return;
        box.animate().cancel();
        if (!animate) {
            box.setAlpha(1f);
            applyTexts(tv, sv);
            return;
        }
        // Always applies the latest pending text, even if several changes overlap.
        box.animate().alpha(0f).setDuration(90).withEndAction(() -> {
            applyTexts(tv, sv);
            box.animate().alpha(1f).setDuration(200).start();
        }).start();
    }

    private void applyTexts(TextView tv, TextView sv) {
        tv.setText(pendingTitle);
        if (pendingSub == null) {
            sv.setVisibility(View.GONE);
        } else {
            sv.setText(pendingSub);
            sv.setVisibility(View.VISIBLE);
        }
    }

    private void morphPlayShape(float radius, boolean animate) {
        if (shapeAnim != null) { shapeAnim.cancel(); shapeAnim = null; }
        final GradientDrawable bg = playBg;
        if (bg == null) return;
        if (!animate) {
            bg.setCornerRadius(radius);
            return;
        }
        float from = radius == dp(22) ? dp(15) : dp(22);
        shapeAnim = ValueAnimator.ofFloat(from, radius);
        shapeAnim.setDuration(240);
        shapeAnim.setInterpolator(new OvershootInterpolator(2f));
        shapeAnim.addUpdateListener(an -> bg.setCornerRadius(
                Math.max(0f, (Float) an.getAnimatedValue())));
        shapeAnim.start();
    }

    // ---------------------------------------------------------------- artwork + accent

    private void updateArt(MediaMetadata md, String pkg, boolean animate) {
        int size = dp(ART_DP);
        Bitmap src = null;
        if (md != null) {
            src = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (src == null) src = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (src == null) src = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        }
        Bitmap thumb = src == null ? null : squareThumb(src, size);
        if (thumb == null) thumb = iconThumb(pkg, size);

        int[] px = thumb == null ? null : samplePixels(thumb);
        int key = px == null ? 0 : Arrays.hashCode(px);
        if (animate && key == artKey) return; // same picture delivered again
        artKey = key;

        Drawable next;
        if (thumb != null) {
            next = new BitmapDrawable(getResources(), thumb);
        } else {
            GradientDrawable ph = new GradientDrawable();
            ph.setColor(0x26FFFFFF);
            next = ph;
        }
        Drawable prev = art.getDrawable();
        if (prev instanceof TransitionDrawable) prev = ((TransitionDrawable) prev).getDrawable(1);
        if (animate && prev != null) {
            TransitionDrawable td = new TransitionDrawable(new Drawable[] {prev, next});
            td.setCrossFadeEnabled(true);
            art.setImageDrawable(td);
            td.startTransition(300);
        } else {
            art.setImageDrawable(next);
        }

        int accent = NEUTRAL_ACCENT;
        int onAccent = NEUTRAL_ON_ACCENT;
        int tint = NEUTRAL_TINT;
        float[] hsv = px == null ? null : dominantHsv(px);
        if (hsv != null) {
            float h = hsv[0];
            float s = hsv[1];
            accent = Color.HSVToColor(new float[] {h, clamp(s, 0.28f, 0.55f), 0.97f});
            onAccent = Color.HSVToColor(new float[] {h, clamp(s + 0.25f, 0.45f, 0.85f), 0.20f});
            tint = (Color.HSVToColor(new float[] {h, clamp(s, 0.25f, 0.45f), 0.17f}) & 0x00FFFFFF)
                    | 0xCC000000;
        }
        setColors(accent, onAccent, tint, animate);
    }

    /** Centre-cropped software copy at thumbnail size, or null if the bitmap is unusable. */
    private static Bitmap squareThumb(Bitmap src, int size) {
        try {
            if (src.isRecycled() || src.getWidth() <= 0 || src.getHeight() <= 0) return null;
            Bitmap in = src;
            if (in.getConfig() == Bitmap.Config.HARDWARE) {
                in = in.copy(Bitmap.Config.ARGB_8888, false);
                if (in == null) return null;
            }
            int w = in.getWidth();
            int h = in.getHeight();
            int s = Math.min(w, h);
            int l = (w - s) / 2;
            int t = (h - s) / 2;
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            new Canvas(out).drawBitmap(in, new Rect(l, t, l + s, t + s), new Rect(0, 0, size, size),
                    new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
            return out;
        } catch (RuntimeException | OutOfMemoryError e) {
            Log.w(TAG, "art thumb failed: " + e);
            return null;
        }
    }

    private Bitmap iconThumb(String pkg, int size) {
        try {
            Drawable d = getPackageManager().getApplicationIcon(pkg);
            Bitmap out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            d.setBounds(0, 0, size, size);
            d.draw(new Canvas(out));
            return out;
        } catch (Exception | OutOfMemoryError e) {
            Log.w(TAG, "icon thumb failed: " + e);
            return null;
        }
    }

    /** 16x16 downscale of a software bitmap. */
    private static int[] samplePixels(Bitmap thumb) {
        try {
            final int n = 16;
            Bitmap small = Bitmap.createScaledBitmap(thumb, n, n, true);
            int[] px = new int[n * n];
            small.getPixels(px, 0, n, 0, 0, n, n);
            return px;
        } catch (RuntimeException | OutOfMemoryError e) {
            return null;
        }
    }

    /**
     * Cheap stand-in for Palette: average colour where colourful pixels weigh more.
     * Returns null when the picture is (nearly) grey so the neutral scheme is used.
     */
    private static float[] dominantHsv(int[] px) {
        double r = 0, g = 0, b = 0, total = 0;
        for (int p : px) {
            if ((p >>> 24) < 128) continue;
            int pr = (p >> 16) & 0xFF;
            int pg = (p >> 8) & 0xFF;
            int pb = p & 0xFF;
            int max = Math.max(pr, Math.max(pg, pb));
            int min = Math.min(pr, Math.min(pg, pb));
            double sat = (max - min) / 255.0;
            double wgt = 0.05 + sat * sat;
            r += pr * wgt;
            g += pg * wgt;
            b += pb * wgt;
            total += wgt;
        }
        if (total <= 0) return null;
        float[] hsv = new float[3];
        Color.RGBToHSV((int) Math.round(r / total), (int) Math.round(g / total),
                (int) Math.round(b / total), hsv);
        return hsv[1] < 0.12f ? null : hsv;
    }

    private void setColors(final int accent, final int onAccent, final int tint, boolean animate) {
        if (colorAnim != null) { colorAnim.cancel(); colorAnim = null; }
        if (!animate) {
            applyColors(accent, onAccent, tint);
            return;
        }
        final int fromAccent = curAccent;
        final int fromOn = curOnAccent;
        final int fromTint = curTint;
        colorAnim = ValueAnimator.ofFloat(0f, 1f);
        colorAnim.setDuration(350);
        colorAnim.addUpdateListener(an -> {
            float f = (Float) an.getAnimatedValue();
            applyColors(lerpColor(fromAccent, accent, f), lerpColor(fromOn, onAccent, f),
                    lerpColor(fromTint, tint, f));
        });
        colorAnim.start();
    }

    private void applyColors(int accent, int onAccent, int tint) {
        curAccent = accent;
        curOnAccent = onAccent;
        curTint = tint;
        if (playBg != null) playBg.setColor(accent);
        if (playPause != null) playPause.setImageTintList(ColorStateList.valueOf(onAccent));
        if (progress != null) progress.setColor(accent);
        if (pillBg != null) pillBg.setColor(tint);
        if (eq != null) eq.setColor(accent);
        ColorStateList acc = ColorStateList.valueOf(accent);
        for (SeekBar sb : new SeekBar[] { seek, volume }) {
            if (sb == null) continue;
            sb.setProgressTintList(acc);
            sb.setThumbTintList(acc);
        }
    }

    private static int lerpColor(int from, int to, float f) {
        int a = Math.round(Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * f);
        int r = Math.round(Color.red(from) + (Color.red(to) - Color.red(from)) * f);
        int g = Math.round(Color.green(from) + (Color.green(to) - Color.green(from)) * f);
        int b = Math.round(Color.blue(from) + (Color.blue(to) - Color.blue(from)) * f);
        return Color.argb(a, r, g, b);
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    // ---------------------------------------------------------------- progress

    /** Draws the current position and re-arms itself only while visible and playing. */
    private void updateProgress() {
        main.removeCallbacks(tick);
        if (bar == null || hiding || current == null || progress == null) return;
        PlaybackState s = current.state;
        long pos = s == null ? -1 : s.getPosition();
        boolean known = s != null && duration > 0 && pos >= 0;
        boolean playing = s != null && s.getState() == PlaybackState.STATE_PLAYING;
        if (known && playing && s.getLastPositionUpdateTime() > 0) {
            long dt = SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime();
            if (dt > 0) pos += (long) (dt * s.getPlaybackSpeed());
        }
        if (known) pos = Math.min(pos, duration);
        float frac = known ? clamp(pos / (float) duration, 0f, 1f) : 0f;
        if (known) progress.setFraction(frac);
        progress.setVisibility(known && !expanded ? View.VISIBLE : View.INVISIBLE);

        if (expanded && seek != null && !seeking) {
            boolean canSeek = known && (s.getActions() & PlaybackState.ACTION_SEEK_TO) != 0;
            seek.setEnabled(canSeek);
            seek.setProgress(Math.round(frac * 1000));
            tElapsed.setText(known ? fmt(pos) : "");
            tRemain.setText(known ? "-" + fmt(duration - pos) : (playing ? "LIVE" : ""));
        }
        if (known && playing && pos < duration && (pm == null || pm.isInteractive())) {
            main.postDelayed(tick, expanded ? 250 : TICK_MS);
        }
    }

    private static String fmt(long ms) {
        long t = Math.max(0, ms / 1000);
        long h = t / 3600, m = (t / 60) % 60, sec = t % 60;
        return h > 0 ? String.format(java.util.Locale.US, "%d:%02d:%02d", h, m, sec)
                : String.format(java.util.Locale.US, "%d:%02d", m, sec);
    }

    /** Thin line along the bottom edge of the pill (clipped by the pill's rounded outline). */
    private static final class ProgressLine extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float fraction;
        private int color = Color.WHITE;

        ProgressLine(Context context) {
            super(context);
        }

        void setFraction(float f) {
            if (f != fraction) {
                fraction = f;
                invalidate();
            }
        }

        void setColor(int c) {
            if (c != color) {
                color = c;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            paint.setColor(0x1FFFFFFF);
            canvas.drawRect(0, 0, w, h, paint);
            paint.setColor(color);
            canvas.drawRect(0, 0, w * fraction, h, paint);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
