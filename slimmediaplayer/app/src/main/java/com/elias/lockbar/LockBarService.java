package com.elias.lockbar;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.app.NotificationManager;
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
import android.os.Build;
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
 * Draws a compact media pill (art + title/artist + prev / play-pause / next) at the bottom
 * of the lock screen ("Now Bar" style: below the lock / fingerprint icon, above the two
 * shortcut buttons) using an accessibility overlay window. Shown only while the keyguard
 * is up, the screen is awake and some app has an active media session.
 *
 * The two questions the spike answers (in-app event log, or Logcat tag "LockBar"):
 *   1. Do taps on the bar reach us while the phone is locked?
 *   2. Do transport controls work for a cast session?
 */
public class LockBarService extends AccessibilityService {

    static final String TAG = "LockBar";
    static final String PREFS = "lockbar";
    /** Master switch "Lock-screen player" in the app (default on). Off = nothing to show. */
    static final String PREF_BAR_ENABLED = "bar_enabled";
    /** Connected instance, for the double-tap-to-sleep triggers (Sleep.now). */
    static volatile LockBarService instance;
    private DtsDetector dts;
    /** A touch shorter than this (and without a swipe) is a tap: expand / collapse. */
    private static final long LONG_PRESS_MS = 350;

    // ---- Build 112's "spacer" notification (abandoned, see CLAUDE.md): only cleaned up now.
    private static final int OLD_SPACER_ID = 4711;
    private static final String[] OLD_SPACER_CHANNELS = { "spacer", "spacer_v2" };

    /**
     * Swipe-down dismissal must be a deliberate flick: this far, this fast. A thumb brushing
     * the pill on its way to the fingerprint sensor right above it must not dismiss the bar.
     */
    private static final int DISMISS_DP = 64;
    private static final long DISMISS_MS = 450;

    // ---- The pill: fixed at the bottom of the lock screen, horizontally centred.
    private static final int BAR_HEIGHT_DP = 56;
    /** Nav row above the media row (two-row pill), and the pill height with the nav row alone. */
    private static final int NAV_ROW_DP = 34;
    private static final int NAV_ONLY_DP = 44;
    /** With the nav row the gap to the lock icon may shrink to this (spec: 24 -> min 8 dp). */
    private static final int NAV_ICON_GAP_DP = 8;
    /** Fully rounded ends: radius = height / 2. The expanded card keeps the same radius. */
    private static final int PILL_RADIUS_DP = BAR_HEIGHT_DP / 2;
    private static final float WIDTH_FRACTION = 0.72f;
    private static final int MIN_WIDTH_DP = 280;
    private static final int MAX_WIDTH_DP = 420;
    /** Clearance kept from the lock / fingerprint icon and from the bottom shortcut buttons. */
    private static final int ICON_GAP_DP = 24;
    private static final int SHORTCUT_GAP_DP = 12;
    /** The pill's top never goes above this fraction of the screen, whatever the scan says. */
    private static final float MIN_TOP = 0.70f;
    /** Free band used when SystemUI's ids can't be read (measured on the Pixel 10). */
    private static final float FALLBACK_TOP = 0.79f;
    private static final float FALLBACK_BOTTOM = 0.91f;
    /** The system volume panel stays up about this long after the last volume change. */
    private static final long VOLUME_HINT_MS = 3200;
    /** Sent by AudioService on every stream-volume change (hidden constants, stable strings). */
    private static final String VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    private static final String VOLUME_STREAM_EXTRA = "android.media.EXTRA_VOLUME_STREAM_TYPE";
    /** Transparent room above/below the pill so the slide-in is not clipped by the window. */
    private static final int PAD_V_DP = 8;
    private static final int ART_DP = 40;
    /** Extra height of the expanded card (seek row + actions/volume row); it grows upward. */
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
    /** Last logged SystemUI pane category (shade / lock screen / other); never the pane's text. */
    private String lastSysui = "";
    private final SharedPreferences.OnSharedPreferenceChangeListener barPrefListener = (p, key) -> {
        if (PREF_BAR_ENABLED.equals(key)) main.post(this::refresh);
    };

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
    /** Notification rows: never walked into (their content is not read), only their position is used. */
    private static final String[] ROW_IDS = {
            "expandableNotificationRow", "notification_row", "notificationShelf", "notification_shelf" };
    /** The lock / fingerprint icon in the lower middle of the lock screen: the pill sits below it. */
    private static final String[] ICON_IDS = { "device_entry_icon", "lock_icon", "udfps" };
    /** The two shortcut buttons in the bottom corners: the pill sits above them. */
    private static final String[] SHORTCUT_IDS = { "start_button", "end_button", "affordance", "shortcut" };
    /**
     * Only visible once the notification shade is pulled down (also on the lock screen): the
     * footer under the full list ("Clear all" / history / manage) and the "No notifications" text.
     */
    private static final String[] FOOTER_IDS = {
            "dismiss_text", "clear_all", "manage_text", "history_button", "no_notifications" };
    /** The pulled-down shade's own header (time + date + status chips). Only counts with the lock icon gone. */
    private static final String[] SHADE_HEADER_IDS = { "split_shade_status_bar", "shade_header", "qs_header" };
    /** On the plain lock screen the first notification starts under the clock, never this high. */
    private static final float SHADE_ROW_MAX_Y = 0.13f;
    /** The system volume panel (its own SystemUI window). */
    private static final String[] VOLUME_IDS = { "volume_dialog", "volume_row", "volume_ringer", "volume_drawer" };
    /** Android 16+ "Widgets on lock screen" page (glanceable hub), swiped in from the right edge. */
    private static final String[] HUB_IDS = { "communal_hub", "glanceable_hub" };
    /** The screensaver's SystemUI overlay (status icons / complications drawn over a dream). */
    private static final String[] DREAM_IDS = { "dream_overlay" };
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
    /** Screensaver ("dream") running, from ACTION_DREAMING_STARTED / STOPPED. */
    private boolean dreaming;
    /** Scan result: the screensaver's overlay is on screen (covers a dream that began before we connected). */
    private boolean dreamScan;
    /** Scan result: the lock-screen widget page is showing. */
    private boolean hubScan;
    private String lastHubLog = "";

    // ---- placement (see target()) and the old spacer notification's clean-up
    private NotificationManager nm;
    /**
     * Lock-screen anchors from the scan (screen px). Sticky: kept while they are not visible
     * (shade open, next lock) so the pill does not jump; forgotten when the screen size changes.
     */
    private Rect lockIcon;
    private String lockIconId = "";
    private int shortcutsTop;
    private String shortcutId = "";
    private String anchorsFor = "";
    /** Scan result: the system volume panel's window is up. */
    private boolean volScan;
    /** A stream volume just changed: the volume panel is (about to be) up until this uptime. */
    private long volumeHintUntil;
    /** Last change made with our own volume slider (that one shows no system panel). */
    private long ownVolumeAt;
    private View controls;
    private String lastPlaceLog = "";
    private String lastRectLog = "";
    private int rectTries;
    private int scanScreenH;
    /** Gap between the screen bottom and the bottom our window is anchored to (nav bar inset). */
    private int bottomInset;
    private boolean touching;
    private ValueAnimator yAnim;
    private int yTarget;
    private long lastYChange;
    private String parkedWhy;
    private String lastCoverLog = "";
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
    /** Navigation notification (MediaListener), shown as a row on top of the pill. */
    private NavState nav;
    private NavRow navRow;
    private String navMode = "";
    private boolean navShownBefore;
    private String lastExitRectLog;
    private final Runnable navSink = () -> { nav = MediaListener.current(); refresh(); };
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
    /** The volume hint ran out: look whether the panel is really gone, then come back. */
    private final Runnable volumeEnd = () -> { requestScan(); refresh(); };
    /**
     * A moment after the pill was placed: correct the window if it did not end up where it
     * should (nav-bar inset learnt late), then log where the pill really is on screen
     * ("rect: pill [l,t][r,b] of WxH"; the smoke test gates on this line).
     */
    private int rectStale;
    private final Runnable rectCheck = new Runnable() {
        @Override public void run() {
            if (!connected || bar == null || pill == null || hiding) return;
            if (!bar.isLaidOut() || bar.getVisibility() != View.VISIBLE) return;
            if (touching || yAnim != null || (heightAnim != null && heightAnim.isRunning())) {
                main.postDelayed(this, 500);
                return;
            }
            measureInset();
            int y = windowY(target());
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
            if (Math.abs(lp.y - y) > dp(1) && rectTries++ < 4) {
                moveTo(y, false);
                main.postDelayed(this, 700);
                return;
            }
            rectTries = 0;
            if (expanded) return;
            int[] loc = new int[2];
            pill.getLocationOnScreen(loc);
            // The view's screen position lags a window move; re-measure a few times before logging.
            int wantTop = target()[0];
            if ((SystemClock.uptimeMillis() - lastYChange < 1000 || Math.abs(loc[1] - wantTop) > dp(2))
                    && rectStale++ < 5) {
                bar.requestLayout();
                main.postDelayed(this, 700);
                return;
            }
            rectStale = 0;
            String line = "[" + loc[0] + "," + loc[1] + "][" + (loc[0] + pill.getWidth()) + ","
                    + (loc[1] + pill.getHeight()) + "] of " + screenW() + "x" + screenH();
            if (!line.equals(lastRectLog)) {
                lastRectLog = line;
                EventLog.add(LockBarService.this, "rect: pill " + line);
            }
            logExitRect();
        }
    };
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
            if (VOLUME_CHANGED.equals(action)) {
                onVolumeChanged(intent);
                return;
            }
            if (Intent.ACTION_DREAMING_STARTED.equals(action)) {
                // Screensaver (e.g. the charging clock): the keyguard is still locked underneath,
                // so without this the bar would sit on top of the dream. Also sent for AOD,
                // where the bar is parked as "screen off" anyway: only a dream that starts
                // while the phone is interactive is a screensaver.
                dreaming = pm == null || pm.isInteractive();
                refresh();
            } else if (Intent.ACTION_DREAMING_STOPPED.equals(action)) {
                dreaming = false;
                dreamScan = false;
                refresh();
            } else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                // Unlock: go now, even if isKeyguardLocked() still says true for a moment.
                dreaming = false;
                unlocking = true;
                removeBar();
                main.removeCallbacks(clearUnlocking);
                main.postDelayed(clearUnlocking, 1500);
                refresh();
            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                // A wake-up ends any dream; never stay hidden because DREAMING_STOPPED got lost.
                // (A screensaver starts from the awake state, without a SCREEN_ON after it.)
                dreaming = false;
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
        nm = getSystemService(NotificationManager.class);
        listener = new ComponentName(this, MediaListener.class);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.registerOnSharedPreferenceChangeListener(barPrefListener);
        connected = true;
        // Build 112 posted a "spacer" notification through startForeground(); that approach is
        // gone. Whatever an older build / instance left behind is removed here.
        cleanUpSpacer();
        // No public API tells whether a dream is running right now; if one is, the scan
        // notices its overlay (dreamScan) once the bar would show.
        dreaming = false;

        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        f.addAction(Intent.ACTION_DREAMING_STARTED);
        f.addAction(Intent.ACTION_DREAMING_STOPPED);
        // Volume keys bring up the system volume panel, which the pill must not cover.
        f.addAction(VOLUME_CHANGED);
        registerReceiver(screenReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        if (dm != null) dm.registerDisplayListener(displayListener, main);

        nav = MediaListener.current();
        MediaListener.setSink(navSink);
        reloadSessions();
        instance = this;
        dts = new DtsDetector(this);
        EventLog.add(this, "service connected");
    }

    /** Removes build 112's spacer notification, its foreground state and its channels. */
    private void cleanUpSpacer() {
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (RuntimeException ignored) { }
        if (nm == null) return;
        try { nm.cancel(OLD_SPACER_ID); } catch (RuntimeException ignored) { }
        for (String ch : OLD_SPACER_CHANNELS) {
            try { nm.deleteNotificationChannel(ch); } catch (RuntimeException ignored) { }
        }
    }

    /**
     * A stream volume changed. With the phone locked and awake that almost always means the
     * system volume panel is showing: get out of its way now; the window scan (volScan)
     * keeps the pill away for as long as the panel really stays.
     */
    private void onVolumeChanged(Intent intent) {
        if (bar == null || km == null || !km.isKeyguardLocked() || !isAwake()) return;
        long now = SystemClock.uptimeMillis();
        // Our own slider in the expanded card changes the volume without any system panel.
        if (volumeTouch || now - ownVolumeAt < 1500) return;
        boolean fresh = now >= volumeHintUntil;
        volumeHintUntil = now + VOLUME_HINT_MS;
        main.removeCallbacks(volumeEnd);
        main.postDelayed(volumeEnd, VOLUME_HINT_MS + 50);
        if (fresh) {
            EventLog.add(this, "volume: changed (stream " + intent.getIntExtra(VOLUME_STREAM_EXTRA, -1)
                    + "), hiding while the volume panel is up");
        }
        requestScan();
        refresh();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Catches lock/unlock transitions that don't turn the screen on/off.
        if (!connected || event == null) return;
        if (dts != null) dts.onEvent(event);
        if ((event.getEventType() & DtsDetector.EXTRA_TYPES) != 0) return;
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
     * (e.g. "Notification shade.", "Quick settings.", "Lock screen."). The title is only
     * classified in memory; the log gets the category (shade / lock screen / other), once per
     * change. The text itself can be notification or screen content and is never logged.
     */
    private void trackShade(AccessibilityEvent e) {
        if (e == null || e.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        CharSequence pkg = e.getPackageName();
        if (pkg == null || !"com.android.systemui".contentEquals(pkg)) return;
        StringBuilder sb = new StringBuilder();
        for (CharSequence t : e.getText()) if (t != null) sb.append(t).append(' ');
        if (e.getContentDescription() != null) sb.append(e.getContentDescription());
        String low = sb.toString().trim().toLowerCase(java.util.Locale.ROOT);
        String kind;
        if (low.contains("shade") || low.contains("quick settings") || low.contains("notification")) {
            shadePane = true;
            kind = "shade";
        } else if (low.contains("lock screen") || low.contains("lockscreen") || low.contains("keyguard")) {
            shadePane = false;
            kind = "lock screen";
        } else {
            kind = "other";
        }
        if (!kind.equals(lastSysui)) {
            lastSysui = kind;
            EventLog.add(this, "sysui: " + kind);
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
        if (instance == this) instance = null;
        if (dts != null) { dts.destroy(); dts = null; }
        main.removeCallbacksAndMessages(null);
        MediaListener.setSink(null);
        if (prefs != null) prefs.unregisterOnSharedPreferenceChangeListener(barPrefListener);
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        try { dm.unregisterDisplayListener(displayListener); } catch (Exception ignored) { }
        try { msm.removeOnActiveSessionsChangedListener(sessionsListener); } catch (Exception ignored) { }
        listening = false;
        scanPending = false;
        contentEvents = false;
        scanValid = false;
        shadeScan = false;
        kgLeaving = false;
        seenClean = false;
        unlocking = false;
        dreaming = false;
        dreamScan = false;
        hubScan = false;
        volScan = false;
        volumeHintUntil = 0;
        watch(null);
        current = null;
        removeBar();
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // Rotation / display change: read the live screen size until the next scan.
        scanScreenH = 0;
        relayoutBar();
    }

    private void relayoutBar() {
        if (bar == null) return;
        try {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
            lp.width = pillWidth();
            lp.x = 0;
            wm.updateViewLayout(bar, lp);
        } catch (Exception e) {
            Log.w(TAG, "relayout failed: " + e);
        }
        // Rotation / display change: target() forgets the anchors of the old screen size.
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
        nav = MediaListener.current();
        boolean awake = isAwake();
        boolean locked = km.isKeyguardLocked();
        if (!awake || !locked) {
            shadePane = false;
            shadeScan = false;
            scanValid = false;
            kgLeaving = false;
            seenClean = false;
            dreamScan = false;
            hubScan = false;
            volScan = false;
            volumeHintUntil = 0;
            if (unlocking) { unlocking = false; main.removeCallbacks(clearUnlocking); }
        }
        if (!locked) dreaming = false;
        if (!locked && dismissedAt != 0) {
            // A swipe-down only dismisses the bar for this lock screen, not for good.
            dismissedAt = 0;
            EventLog.add(this, "back: unlocked (dismissal ends with the lock screen)");
        }
        boolean barOn = prefs == null || prefs.getBoolean(PREF_BAR_ENABLED, true);
        boolean watch = barOn && awake && locked && (current != null || nav != null) && dismissedAt == 0;
        setContentEvents(watch);
        boolean covered = scanValid ? shadeScan : shadePane;
        boolean dream = dreaming || dreamScan;
        boolean hub = scanValid && hubScan;
        // Volume panel: its window was seen by the scan, or a stream volume changed a moment ago.
        boolean vol = volScan || SystemClock.uptimeMillis() < volumeHintUntil;
        boolean show = watch && !covered && !kgLeaving && !unlocking && !dream && !hub && !vol;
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
            } else if (!barOn) {
                // Master switch off: like "nothing to show" (no scan, no nav row).
                if (!hiding) hideBar("off");
            } else if ((current != null || nav != null) && dismissedAt == 0) {
                // Screen off / AOD / shade open / keyguard covered / volume panel: keep the
                // window attached but invisible and untouchable, so coming back is instant.
                park(!awake ? "screen off" : dream ? "dream" : kgLeaving ? "keyguard covered"
                        : covered ? "shade" : hub ? "widgets" : "volume");
            } else if (!hiding) {
                hideBar(current == null && nav == null ? "no session" : "dismissed");
            }
        }
        applyNav();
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
        } else if ("dream".equals(why)) {
            // Already hidden for another reason (the dream's window covered the keyguard first).
            EventLog.add(this, "bar hidden (dream)");
        }
    }

    private void unpark() {
        place(false);
        bar.setVisibility(View.VISIBLE);
        setTouchable(true);
        hiding = false;
        if (!"screen off".equals(parkedWhy)) EventLog.add(this, "bar back");
        parkedWhy = null;
        main.removeCallbacks(rectCheck);
        main.postDelayed(rectCheck, 700);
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

    /** Any touch on our own pill cancels a pending double-tap-to-sleep (DtsDetector). */
    private void pillTouched(MotionEvent e) {
        if (dts != null && e.getActionMasked() == MotionEvent.ACTION_DOWN) dts.ownTouch();
    }

    /** Content-changed events are noisy, so they are only requested while the bar may be on screen. */
    private void setContentEvents(boolean on) {
        if (on == contentEvents) return;
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info == null) return;
            int base = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED | AccessibilityEvent.TYPE_WINDOWS_CHANGED;
            info.eventTypes = (on ? base | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED : base)
                    | (dts != null ? dts.extraTypes() : 0);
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
     * Reads SystemUI's windows and node tree (ids, class names, bounds; window titles are only
     * matched in memory and never logged; never node text) to learn: is the shade / quick settings / PIN screen / volume panel up, is the
     * keyguard being covered or leaving, and where the lock icon and the bottom shortcuts are.
     */
    private void runScan(boolean again, boolean fromRefresh) {
        scanPending = false;
        main.removeCallbacks(scan);
        main.removeCallbacks(settle);
        if (!connected || !contentEvents) return;
        lastScanAt = SystemClock.uptimeMillis();

        boolean wasCovered = shadeScan, wasLeaving = kgLeaving, wasValid = scanValid;
        boolean wasDream = dreamScan, wasHub = hubScan, wasVol = volScan;
        Rect oldIcon = lockIcon == null ? null : new Rect(lockIcon);
        int oldShortcuts = shortcutsTop;
        try {
            scanSysui();
        } catch (RuntimeException e) {
            // Fail safe: behave as before this feature existed.
            scanValid = false;
            Log.w(TAG, "scan failed: " + e);
        }
        // One more look after things settle; keep looking while hidden so the bar always comes back.
        if (again) main.postDelayed(settle, 450);
        else if (shadeScan || kgLeaving || dreamScan || hubScan || volScan) main.postDelayed(settle, 700);

        if (fromRefresh) return;
        if (wasCovered != shadeScan || wasLeaving != kgLeaving || wasValid != scanValid
                || wasDream != dreamScan || wasHub != hubScan || wasVol != volScan) refresh();
        // The lock icon / shortcut buttons were found (or moved): the pill follows.
        if (oldShortcuts != shortcutsTop || !java.util.Objects.equals(oldIcon, lockIcon)) place(true);
    }

    private void scanSysui() {
        Rect r = new Rect();
        Rect screen = wm.getCurrentWindowMetrics().getBounds();
        int sw = screen.width();
        int sh = screen.height();
        scanScreenH = sh;
        // Anchors belong to one screen size (rotation / display change forgets them).
        String size = sw + "x" + sh;
        if (!size.equals(anchorsFor)) {
            anchorsFor = size;
            lockIcon = null;
            lockIconId = "";
            shortcutsTop = 0;
            shortcutId = "";
        }

        List<AccessibilityWindowInfo> wins = null;
        try { wins = getWindows(); } catch (RuntimeException ignored) { }
        List<AccessibilityNodeInfo> roots = new ArrayList<>();
        boolean big = false;
        boolean dreamWin = false;
        String volWin = null;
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
                    // A screensaver is an application window; SystemUI draws its overlay
                    // (status icons, complications) into one as well.
                    if (!dreamWin && r.height() >= sh * 0.6f) {
                        AccessibilityNodeInfo appRoot = null;
                        try { appRoot = w.getRoot(); } catch (RuntimeException ignored) { }
                        CharSequence appPkg = appRoot == null ? null : appRoot.getPackageName();
                        if (appPkg != null && SYSUI.contentEquals(appPkg)) {
                            dreamWin = findId(appRoot, DREAM_IDS, 30) != null;
                        }
                    }
                    continue;
                }
                if (type != AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                w.getBoundsInScreen(r);
                boolean tall = r.height() >= sh * 0.6f;
                AccessibilityNodeInfo root = null;
                try { root = w.getRoot(); } catch (RuntimeException ignored) { }
                CharSequence pkg = root == null ? null : root.getPackageName();
                boolean sysui = pkg != null && SYSUI.contentEquals(pkg);
                // The volume panel is a separate SystemUI window ("VolumeDialogImpl" / "Volume
                // controls"); when its title is localized, its view ids still say "volume_...".
                CharSequence wt = null;
                try { wt = w.getTitle(); } catch (RuntimeException ignored) { }
                String tl = wt == null ? "" : wt.toString().toLowerCase(java.util.Locale.ROOT);
                if (tl.contains("volume")) {
                    if (volWin == null) volWin = "window title";
                    continue;
                }
                if (sysui && !tl.contains("shade") && !tl.contains("statusbar")
                        && !tl.contains("status bar") && !tl.contains("navigation")) {
                    String vid = findId(root, VOLUME_IDS, 25);
                    if (vid != null) {
                        if (volWin == null) volWin = "id " + vid;
                        continue;
                    }
                }
                if (tall) big = true;
                if (sysui) roots.add(root);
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
        volScan = volWin != null;

        if (roots.isEmpty()) {
            scanValid = false;
            dreamScan = dreamWin;
            logCover(null, dreamWin ? "dream overlay window" : null, volWin);
            if (!warnedNoTree) {
                warnedNoTree = true;
                EventLog.add(this, "scan: no SystemUI tree (turn the accessibility service off and on?)");
            }
            return;
        }
        warnedNoTree = false;

        int nodes = 0, tiles = 0, ignored = 0, keys = 0;
        String qsId = null, bouncerId = null, hubId = null, dreamId = null;
        String footerId = null, headerId = null;
        Rect icon = null;
        String iconId = null;
        int scTop = 0;
        String scId = null;
        int firstRow = Integer.MAX_VALUE;
        StringBuilder tileLog = new StringBuilder(), ignoredLog = new StringBuilder();
        int tilesMaxY = Math.round(sh * TILES_MAX_Y);
        List<String> newIds = null;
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
                // Lock-screen widget page: counts once it covers most of the screen.
                if (hubId == null && matches(id, HUB_IDS) && r.height() >= sh / 3
                        && Math.min(r.right, sw) - Math.max(r.left, 0) >= sw * 0.6f) {
                    hubId = id + " " + pct(Math.max(r.left, 0), sw) + "-" + pct(Math.min(r.right, sw), sw) + "% wide";
                }
                if (dreamId == null && matches(id, DREAM_IDS) && r.width() >= sw / 2) dreamId = id;
                // Pulled-down shade: the footer under the full notification list, and its header.
                if (footerId == null && matches(id, FOOTER_IDS) && r.width() >= dp(24)
                        && r.height() >= dp(16) && r.bottom > 0 && r.top < sh) {
                    footerId = id + " at " + pct(r.top, sh) + "%";
                }
                if (headerId == null && matches(id, SHADE_HEADER_IDS) && r.width() >= sw / 2
                        && r.height() >= dp(16) && r.top < sh * 0.15f) {
                    headerId = id;
                }
                // Lock / fingerprint icon: a small, roughly centred view in the lower half.
                if (matches(id, ICON_IDS) && r.width() >= dp(24) && r.width() <= dp(140)
                        && r.height() >= dp(24) && r.height() <= dp(140) && r.centerY() > sh / 2
                        && r.bottom <= sh && Math.abs(r.centerX() - sw / 2) < sw / 5) {
                    if (icon == null) { icon = new Rect(r); iconId = id; }
                    else icon.union(r);
                }
                // Bottom shortcut buttons: small views in the bottom corners.
                if (matches(id, SHORTCUT_IDS) && r.top > sh * 0.7f && r.bottom <= sh
                        && r.height() >= dp(24) && r.height() <= dp(110) && r.width() >= dp(24)
                        && r.width() <= dp(160) && (r.centerX() < sw * 0.3f || r.centerX() > sw * 0.7f)) {
                    if (scTop == 0 || r.top < scTop) { scTop = r.top; scId = id; }
                }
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
            if (row) {
                // Rows are never walked (notification content is not read); only where the
                // first real row starts matters: high up = the shade's full list.
                if (!id.contains("helf") && r.height() >= dp(40) && r.bottom > 0 && r.width() >= sw / 2) {
                    firstRow = Math.min(firstRow, Math.max(0, r.top));
                }
                continue;
            }
            for (int i = 0; i < children; i++) {
                AccessibilityNodeInfo c = null;
                try { c = n.getChild(i); } catch (RuntimeException e) { }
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

        // The notification shade pulled down over the lock screen (full list, "Clear all"):
        //  - its footer is visible (never shown on the plain lock screen), or
        //  - the first notification row starts near the top (on the lock screen the stack
        //    begins under the clock / date; a heads-up at the top hides the pill for a moment), or
        //  - the shade's own header is up and the lock icon / shortcuts, seen before, are gone.
        boolean anchorsGone = (lockIcon != null || shortcutsTop > 0) && icon == null && scTop == 0;
        String listEv = null;
        if (footerId != null) {
            listEv = "footer " + footerId;
        } else if (sh > sw && firstRow < Math.round(sh * SHADE_ROW_MAX_Y)) {
            listEv = "first row at " + pct(firstRow, sh) + "%";
        } else if (headerId != null && anchorsGone) {
            listEv = "header " + headerId + ", lock icon gone";
        }

        // kind = what decided it (logged once per change); detail = the exact evidence.
        String kind = bouncerId != null ? "bouncer id" : keys >= 6 ? "bouncer keypad"
                : qsId != null ? "qs id" : tiles >= MIN_TILES ? "tiles"
                : listEv != null ? "notification list" : null;
        String detail = bouncerId != null ? "bouncer id=" + bouncerId
                : keys >= 6 ? "bouncer keypad keys=" + keys
                : qsId != null ? "id=" + qsId + " tiles=" + tiles
                : tiles >= MIN_TILES ? "tiles=" + tiles + " at " + tileLog
                : "notification list: " + listEv;
        shadeScan = kind != null;
        if (dreamId == null && dreamWin) dreamId = "dream overlay window";
        dreamScan = dreamId != null;
        hubScan = hubId != null;
        scanValid = true;
        logCover(hubId, dreamId, volWin);
        String cover = kind == null ? "off" : "on " + kind;
        if (!cover.equals(lastCoverLog)) {
            lastCoverLog = cover;
            EventLog.add(this, "shade: " + (kind == null ? "off" : "on (" + detail + ")") + " nodes=" + nodes
                    + (kind == null && headerId != null ? " (header " + headerId + " visible, not decisive)" : ""));
        }
        // Toggles that did not count (too few, too low, lock-screen ids): logged once per set.
        String ign = (ignored > 0 ? "low/keyguard " + ignored + " at " + ignoredLog : "")
                + (kind == null && tiles > 0 ? " top " + tiles + " (<" + MIN_TILES + ") at " + tileLog : "");
        if (!ign.equals(lastIgnoredLog)) {
            lastIgnoredLog = ign;
            if (!ign.isEmpty()) EventLog.add(this, "toggles ignored: " + ign.trim());
        }

        // The lock-screen anchors are only meaningful while nothing covers the lock screen.
        if (!shadeScan && !kgLeaving && !dreamScan && !hubScan) {
            if (icon != null) { lockIcon = icon; lockIconId = iconId; }
            if (scTop > 0) { shortcutsTop = scTop; shortcutId = scId; }
        }
    }

    /** "cover:" log line: widget page / dream overlay / volume panel, once per change. */
    private void logCover(String hubId, String dreamId, String volWin) {
        String line = (hubId != null ? "widgets page on (" + hubId + ") " : "")
                + (dreamId != null ? "dream overlay on (" + dreamId + ") " : "")
                + (volWin != null ? "volume panel on (" + volWin + ")" : "");
        line = line.trim();
        if (line.equals(lastHubLog)) return;
        lastHubLog = line;
        EventLog.add(this, "cover: " + (line.isEmpty() ? "widgets page / dream overlay / volume panel off" : line));
    }

    /** Breadth-first look for any of these ids near the top of a window's tree; the id found, or null. */
    private static String findId(AccessibilityNodeInfo root, String[] ids, int max) {
        if (root == null) return null;
        ArrayDeque<AccessibilityNodeInfo> q = new ArrayDeque<>();
        q.add(root);
        int seen = 0;
        while (!q.isEmpty() && seen++ < max) {
            AccessibilityNodeInfo n = q.poll();
            String id = n.getViewIdResourceName();
            if (id != null) {
                int slash = id.lastIndexOf('/');
                if (slash >= 0) id = id.substring(slash + 1);
                if (matches(id, ids)) return id;
            }
            int count = n.getChildCount();
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo c = null;
                try { c = n.getChild(i); } catch (RuntimeException e) { }
                if (c != null) q.add(c);
            }
        }
        return null;
    }

    private static int pct(int v, int of) {
        return of <= 0 ? 0 : v * 100 / of;
    }

    private static boolean matches(String id, String[] candidates) {
        for (String c : candidates) if (id.contains(c)) return true;
        return false;
    }

    /** Screen height in px (from the last scan, else the window metrics). */
    private int screenH() {
        if (scanScreenH > 0) return scanScreenH;
        try { return wm.getCurrentWindowMetrics().getBounds().height(); }
        catch (RuntimeException e) { return getResources().getDisplayMetrics().heightPixels; }
    }

    private int screenW() {
        try { return wm.getCurrentWindowMetrics().getBounds().width(); }
        catch (RuntimeException e) { return getResources().getDisplayMetrics().widthPixels; }
    }

    /** ~72% of the screen, 280..420 dp, always leaving a little margin at the sides. */
    private int pillWidth() {
        int sw = screenW();
        int w = Math.max(dp(MIN_WIDTH_DP), Math.min(dp(MAX_WIDTH_DP), Math.round(sw * WIDTH_FRACTION)));
        return Math.max(dp(160), Math.min(w, sw - 2 * dp(8)));
    }

    /**
     * The fixed place of the collapsed pill: {top, height} in screen px. Samsung "Now Bar"
     * style: horizontally centred in the free band BELOW the lock / fingerprint icon and
     * ABOVE the two bottom shortcut buttons, so it never meets the clock, the date or the
     * notifications.
     *  - "by ids": the band is measured from SystemUI's lock icon / shortcut buttons (scan).
     *    If the icon sits so low that nothing fits under it (AOSP: icon between the
     *    shortcuts), the pill goes directly above the icon instead.
     *  - "fallback": ids not readable: centred between 79% and 91% of the screen height.
     * Never above 70% of the screen.
     */
    private int[] target() {
        int sh = screenH();
        int sw = screenW();
        int h = collapsedH();
        boolean fresh = (sw + "x" + sh).equals(anchorsFor);
        Rect icon = fresh ? lockIcon : null;
        int sc = fresh ? shortcutsTop : 0;
        int fbTop = Math.round(sh * FALLBACK_TOP);
        int fbBottom = Math.round(sh * FALLBACK_BOTTOM);
        int top;
        String how;
        if (icon == null && sc <= 0) {
            top = fbTop + (fbBottom - fbTop - h) / 2;
            how = "fallback";
        } else {
            int lo = icon != null ? icon.bottom + dp(ICON_GAP_DP) : fbTop;
            int hi = Math.min(sc > 0 ? sc - dp(SHORTCUT_GAP_DP) : fbBottom, Math.round(sh * 0.94f));
            String where;
            if (hi - lo >= h) {
                top = lo + (hi - lo - h) / 2;
                where = "";
            } else if (nav != null && icon != null && sc > 0 && hi - lo >= dp(BAR_HEIGHT_DP)) {
                // Nav row: keep the bottom edge (shortcuts - 12 dp), let the gap to the icon shrink
                // to 8 dp; if even that is not enough, cover the icon's lower part (as the card does).
                top = hi - h;
                where = top >= icon.bottom + dp(NAV_ICON_GAP_DP) ? ", nav: icon gap shrunk"
                        : ", nav: covers the icon's lower part";
            } else if (icon != null) {
                // No room under the icon: directly above it (and above the shortcuts).
                int bottom = icon.top - dp(ICON_GAP_DP);
                if (sc > 0) bottom = Math.min(bottom, sc - dp(SHORTCUT_GAP_DP));
                top = bottom - h;
                where = ", above the icon: no room under it";
                int under = icon.bottom + dp(ICON_GAP_DP);
                if (top < Math.round(sh * MIN_TOP) && under + h <= sh - dp(8)) {
                    // Above would be too high up: under the icon after all, level with the shortcuts.
                    top = under;
                    where = ", under the icon, level with the shortcuts";
                }
            } else {
                top = hi - h;
                where = ", tight";
            }
            how = "by ids: " + (icon != null ? lockIconId + " " + pct(icon.top, sh) + "-" + pct(icon.bottom, sh) + "%"
                    : "lock icon not found") + ", " + (sc > 0 ? shortcutId + " from " + pct(sc, sh) + "%"
                    : "shortcuts not found") + where;
        }
        int minTop = Math.round(sh * MIN_TOP);
        if (top + h > sh - dp(8)) top = sh - dp(8) - h;
        if (top < minTop) top = minTop;
        int w = pillWidth();
        int left = (sw - w) / 2;
        String line = "bottom pill at " + pct(top, sh) + "%-" + pct(top + h, sh) + "% (" + how + ") px=["
                + left + "," + top + "][" + (left + w) + "," + (top + h) + "] of " + sw + "x" + sh;
        if (!line.equals(lastPlaceLog)) {
            lastPlaceLog = line;
            EventLog.add(this, "place: " + line);
        }
        return new int[] { top, h };
    }

    private int pxToDp(int px) {
        return Math.round(px / getResources().getDisplayMetrics().density);
    }

    /** Window y (distance from the bottom edge it is anchored to) for a pill at t = {top, height}. */
    private int windowY(int[] t) {
        return Math.max(0, screenH() - t[0] - t[1] - bottomInset - dp(PAD_V_DP));
    }

    /**
     * Puts the window where the pill belongs. The window is anchored by its bottom edge and
     * wraps its content, so the expanded card grows upward from the pill's fixed bottom edge
     * without the window being moved.
     */
    private void place(boolean animate) {
        if (bar == null || touching) return;
        measureInset();
        int[] t = target();
        try {
            WindowManager.LayoutParams lp = (WindowManager.LayoutParams) bar.getLayoutParams();
            int w = pillWidth();
            if (lp.width != w || lp.x != 0) {
                lp.width = w;
                lp.x = 0;
                wm.updateViewLayout(bar, lp);
            }
        } catch (Exception e) {
            Log.w(TAG, "resize failed: " + e);
        }
        moveTo(windowY(t), animate);
        main.removeCallbacks(rectCheck);
        main.postDelayed(rectCheck, 700);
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

    private void showBar() {
        // Fresh bar: log its place and real rect again.
        lastPlaceLog = "";
        lastRectLog = "";
        rectTries = 0;
        int[] t = target();
        int barH = t[1];
        FrameLayout root = new FrameLayout(this);
        root.setPadding(0, dp(PAD_V_DP), 0, dp(PAD_V_DP));
        root.setClipChildren(false);
        root.setClipToPadding(false);

        // Glass pill with fully rounded ends: translucent dark tint (hue follows the artwork)
        // + hairline light stroke, readable on bright and dark wallpapers alike.
        // No real blur: an overlay view has no public shape-aware background-blur API.
        FrameLayout p = new FrameLayout(this);
        pillBg = new GradientDrawable();
        pillBg.setCornerRadius(cornerFor(barH));
        pillBg.setColor(curTint);
        pillBg.setStroke(dp(1), 0x30FFFFFF);
        p.setBackground(pillBg);
        p.setClipToOutline(true);
        root.addView(p, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, barH));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), 0, dp(8), 0);
        p.addView(row, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(BAR_HEIGHT_DP), Gravity.TOP));

        // Round thumbnail, concentric with the pill's left end.
        art = new ImageView(this);
        art.setScaleType(ImageView.ScaleType.FIT_XY);
        art.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setOval(0, 0, view.getWidth(), view.getHeight());
            }
        });
        art.setClipToOutline(true);
        row.addView(art, new LinearLayout.LayoutParams(dp(ART_DP), dp(ART_DP)));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        colLp.setMarginStart(dp(10));
        colLp.setMarginEnd(dp(4));
        row.addView(col, colLp);

        // No marquee (build 112 showed scrolling fragments with mixed Arabic / English titles):
        // one line, ellipsized at the end, direction taken from the first strong character.
        title = new TextView(this);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setIncludeFontPadding(false);
        oneLine(title);
        col.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        subtitle = new TextView(this);
        subtitle.setTextColor(0xB3FFFFFF);
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        subtitle.setIncludeFontPadding(false);
        oneLine(subtitle);
        // Subtitle row: animated equalizer while playing, then artist / app name.
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        subRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams subRowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subRowLp.topMargin = dp(2);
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
                new LinearLayout.LayoutParams(dp(36), dp(36)));

        playPause = button(R.drawable.ic_play, "play/pause", "Play", true, w -> {
            if (playingLike(w.st())) w.c.getTransportControls().pause();
            else w.c.getTransportControls().play();
        });
        LinearLayout.LayoutParams playLp = new LinearLayout.LayoutParams(dp(40), dp(40));
        playLp.setMarginStart(dp(1));
        playLp.setMarginEnd(dp(1));
        row.addView(playPause, playLp);

        row.addView(button(R.drawable.ic_next, "next", "Next", false,
                w -> w.c.getTransportControls().skipToNext()),
                new LinearLayout.LayoutParams(dp(36), dp(36)));

        buildExtra(p);

        // Which app of several (swipe left / right): tiny dots at the top edge.
        dots = new TextView(this);
        dots.setTextColor(0x99FFFFFF);
        dots.setTextSize(TypedValue.COMPLEX_UNIT_SP, 5);
        dots.setIncludeFontPadding(false);
        dots.setVisibility(View.GONE);
        FrameLayout.LayoutParams dotsLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        dotsLp.topMargin = dp(3);
        p.addView(dots, dotsLp);

        // Thin progress line just inside the pill's bottom edge, clear of the round ends.
        progress = new ProgressLine(this);
        progress.setColor(curAccent);
        progress.setVisibility(View.INVISIBLE);
        FrameLayout.LayoutParams progLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, dp(2), Gravity.TOP);
        progLp.topMargin = dp(BAR_HEIGHT_DP) - dp(6);
        progLp.leftMargin = dp(PILL_RADIUS_DP);
        progLp.rightMargin = dp(PILL_RADIUS_DP);
        p.addView(progress, progLp);

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                pillWidth(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        // Bottom-anchored: the window ends PAD_V_DP below the visible pill and grows upward.
        lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        lp.x = 0;
        lp.y = windowY(t);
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
        controls = row;
        texts = col;
        View.OnTouchListener drag = dragListener();
        art.setOnTouchListener(drag);
        col.setOnTouchListener(drag);
        EventLog.add(this, "bar shown over lock screen");
        navMode = "";
        applyNav();
        main.removeCallbacks(rectCheck);
        main.postDelayed(rectCheck, 700);

        p.setAlpha(0f);
        p.setTranslationY(dp(8));
        p.setScaleX(0.96f);
        p.setScaleY(0.96f);
        reveal();
    }

    /** One line, "..." at the end; Arabic and English each render in their own direction. */
    private static void oneLine(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        tv.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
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
        pill.animate().alpha(0f).translationY(dp(8)).scaleX(0.97f).scaleY(0.97f)
                .setDuration(160)
                .setInterpolator(new DecelerateInterpolator())
                .withEndAction(() -> { if (bar == leaving && hiding) removeBar(); })
                .start();
    }

    /** Detaches the window immediately. Safe to call in any state. */
    private void removeBar() {
        main.removeCallbacks(tick);
        main.removeCallbacks(rectCheck);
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
        navRow = null;
        navMode = "";
        pill = null;
        pillBg = null;
        controls = null;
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
     * Touches on the artwork / text: tap = expand or collapse, horizontal swipe = other app,
     * swipe up = expand (the card grows upward), swipe down = collapse. No swipe-to-dismiss.
     * The pill's position is fixed (see target()); no dragging.
     */
    private View.OnTouchListener dragListener() {
        return new View.OnTouchListener() {
            float downRawY;
            float downRawX;
            boolean swiped;

            @Override public boolean onTouch(View v, MotionEvent e) {
                pillTouched(e);
                if (bar == null) return false;
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        touching = true;
                        if (yAnim != null) { yAnim.cancel(); yAnim = null; }
                        downRawY = e.getRawY();
                        downRawX = e.getRawX();
                        swiped = false;
                        return true;
                    case MotionEvent.ACTION_MOVE: {
                        float dx = e.getRawX() - downRawX;
                        float dy = e.getRawY() - downRawY;
                        // Horizontal swipe: switch to the next/previous app.
                        if (!swiped && Math.abs(dx) > dp(40) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                            swiped = true;
                            switchSession(dx < 0 ? 1 : -1);
                        }
                        // Vertical swipe: up expands; down collapses (no dismiss).
                        if (!swiped && Math.abs(dy) > dp(36) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                            if (dy < 0) {
                                swiped = true;
                                if (!expanded) setExpanded(true, true);
                            } else if (expanded) {
                                swiped = true;
                                setExpanded(false, true);
                            } else {
                                // Collapsed + down: nothing. Swipe-to-dismiss was removed (build 113
                                // feedback: a slight downward slide hid the bar for the whole lock
                                // screen). Like Samsung's Now Bar, the pill stays put.
                                swiped = true;
                            }
                        }
                        return true;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        touching = false;
                        // Under load MOVE events can be batched or dropped and the UP is the first event
                        // that shows the finger travelled: never read a real swipe as a tap.
                        boolean moved = Math.abs(e.getRawX() - downRawX) > dp(16)
                                || Math.abs(e.getRawY() - downRawY) > dp(16);
                        if (!swiped && moved && e.getActionMasked() == MotionEvent.ACTION_UP) {
                            float dy = e.getRawY() - downRawY, dx = e.getRawX() - downRawX;
                            if (Math.abs(dy) > dp(36) && Math.abs(dy) > Math.abs(dx) * 1.5f) {
                                if (dy < 0 && !expanded) setExpanded(true, true);
                                else if (dy > 0 && expanded) setExpanded(false, true);
                            } else if (Math.abs(dx) > dp(40) && Math.abs(dx) > Math.abs(dy) * 1.5f) {
                                switchSession(dx < 0 ? 1 : -1);
                            }
                            swiped = true;
                        }
                        if (!swiped && e.getActionMasked() == MotionEvent.ACTION_UP
                                && e.getEventTime() - e.getDownTime() < LONG_PRESS_MS) {
                            setExpanded(!expanded, true); // plain tap
                        }
                        // Catch up with any layout change that arrived during the touch.
                        if (bar != null) place(true);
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
        // Side / bottom padding keeps the rows clear of the card's round bottom corners.
        extra.setPadding(dp(18), 0, dp(18), dp(12));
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
                ownVolumeAt = SystemClock.uptimeMillis();
                try { w.c.setVolumeTo(v, 0); } catch (RuntimeException e) { Log.w(TAG, "volume: " + e); }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { volumeTouch = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                volumeTouch = false;
                ownVolumeAt = SystemClock.uptimeMillis();
                EventLog.add(LockBarService.this, "volume " + sb.getProgress() + "/" + sb.getMax());
            }
        });
        bottom.addView(volume, new LinearLayout.LayoutParams(dp(108), dp(32)));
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
     * Tap (or swipe up) grows the pill into a card. The window is anchored by its bottom
     * edge, so the card grows UPWARD from the pill's bottom edge: title / controls move to
     * the top of the card, seek bar and actions / volume appear under them. While open it
     * covers the area above the pill, including the lock / fingerprint icon; that is accepted.
     */
    private void setExpanded(boolean e, boolean animate) {
        if (pill == null || extra == null || e == expanded) return;
        expanded = e;
        EventLog.add(this, e ? "expanded" : "collapsed");
        final View panel = extra;
        final View p = pill;
        final FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) p.getLayoutParams();
        int from = lp.height;
        int to = e ? dp(BAR_HEIGHT_DP) + dp(EXTRA_DP) : collapsedH();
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
        applyNav();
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
            if (shown >= 3) break; // what fits beside the volume slider in the compact card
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
            b.setOnClickListener(v -> {
                Watch cw = current;
                if (cw == null) return;
                // The action's label is app text: log its id only.
                EventLog.add(this, "TAP custom action " + action + " while locked=" + (km != null && km.isKeyguardLocked()));
                v.performHapticFeedback(HapticFeedbackConstants.CONFIRM);
                try { cw.c.getTransportControls().sendCustomAction(action, null); }
                catch (RuntimeException e) { EventLog.add(this, "ERROR action failed: " + e); }
            });
            actionsRow.addView(b, new LinearLayout.LayoutParams(dp(36), dp(36)));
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
            playBg.setCornerRadius(dp(20));
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), playBg, null));
            b.setImageTintList(ColorStateList.valueOf(curOnAccent));
        } else {
            b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), null, null));
            b.setImageTintList(ColorStateList.valueOf(0xF2FFFFFF));
        }
        // Subtle press feedback; returns false so the click still fires.
        b.setOnTouchListener((v, e) -> {
            pillTouched(e);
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

    // ---------------------------------------------------------------- navigation row

    /** Collapsed pill height: media row 56 dp, + nav row 34 dp on top; nav alone 44 dp. */
    private int collapsedH() {
        if (nav == null) return dp(BAR_HEIGHT_DP);
        return current != null ? dp(BAR_HEIGHT_DP) + dp(NAV_ROW_DP) : dp(NAV_ONLY_DP);
    }

    /** "rect: exit [l,t][r,b]" for the nav row's end button (smoke test taps it); bounds only. */
    private void logExitRect() {
        View x = navRow == null || navRow.getVisibility() != View.VISIBLE ? null : navRow.exitButton();
        if (x == null) { lastExitRectLog = null; return; }
        int[] loc = new int[2];
        x.getLocationOnScreen(loc);
        String line = "[" + loc[0] + "," + loc[1] + "][" + (loc[0] + x.getWidth()) + "," + (loc[1] + x.getHeight()) + "]";
        if (line.equals(lastExitRectLog)) return;
        lastExitRectLog = line;
        EventLog.add(this, "rect: exit " + line);
    }

    private int cornerFor(int h) {
        return Math.min(dp(PILL_RADIUS_DP), h / 2);
    }

    /**
     * Adds / updates / removes the nav row. Text changes only rebind the row; the window is
     * re-placed only when the layout mode (media | two-row | nav-only | expanded) changes.
     * The media content is pushed down by the pill's top padding; the nav row sits in that padding.
     */
    private void applyNav() {
        if (bar == null || pill == null) return;
        final FrameLayout p = (FrameLayout) pill;
        boolean media = current != null;
        String mode = nav == null ? "media" : expanded ? "expanded" : media ? "two-row" : "nav-only";
        if (nav != null && navRow == null) {
            navRow = new NavRow(this);
            navRow.setOnClickListener(v -> NavLauncher.tap(this, nav, km, main, () -> kgLeaving));
            p.addView(navRow, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, dp(NAV_ROW_DP), Gravity.TOP));
        }
        if (navRow != null && nav != null) {
            navRow.bind(nav);
            if (!navShownBefore) navRow.resetExit();
            navRow.setExit(nav.exitIntent != null && prefs != null
                            && prefs.getBoolean(MediaListener.PREF_NAV_EXIT, true),
                    () -> NavLauncher.exit(this, nav));
        }
        navShownBefore = nav != null;
        if (mode.equals(navMode)) return;
        boolean quiet = navMode.isEmpty() && "media".equals(mode);
        navMode = mode;
        int navH = "two-row".equals(mode) ? dp(NAV_ROW_DP) : "nav-only".equals(mode) ? dp(NAV_ONLY_DP) : 0;
        int pad = "two-row".equals(mode) ? navH : 0;
        p.setPadding(0, pad, 0, 0);
        // The nav row sits in the padding (negative margin): don't clip it away; the outline still clips.
        p.setClipToPadding(false);
        if (navRow != null) {
            FrameLayout.LayoutParams nlp = (FrameLayout.LayoutParams) navRow.getLayoutParams();
            nlp.height = Math.max(1, navH);
            nlp.topMargin = -pad;
            navRow.setLayoutParams(nlp);
            navRow.setVisibility(navH > 0 ? View.VISIBLE : View.GONE);
            navRow.setMode("two-row".equals(mode), cornerFor(navH));
        }
        boolean navOnly = "nav-only".equals(mode);
        if (controls != null) controls.setVisibility(navOnly ? View.GONE : View.VISIBLE);
        if (navOnly && progress != null) progress.setVisibility(View.INVISIBLE);
        if (navOnly && dots != null) dots.setVisibility(View.GONE);
        if (!expanded && (heightAnim == null || !heightAnim.isRunning())) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) p.getLayoutParams();
            int h = collapsedH();
            if (lp.height != h) {
                lp.height = h;
                p.setLayoutParams(lp);
            }
            if (pillBg != null) pillBg.setCornerRadius(cornerFor(h));
        } else if (expanded && pillBg != null) {
            pillBg.setCornerRadius(dp(PILL_RADIUS_DP));
        }
        if (!quiet && !"expanded".equals(mode)) EventLog.add(this, "nav: row " + mode);
        // The bottom edge normally stays put; place() also re-logs the measured rect.
        place(false);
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
            morphPlayShape(playing == 1 ? dp(14) : dp(20), animate);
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
        float from = radius == dp(20) ? dp(14) : dp(20);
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

    /** Thin rounded line just inside the bottom edge of the pill. */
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
            float rad = h / 2f;
            paint.setColor(0x33FFFFFF);
            canvas.drawRoundRect(0, 0, w, h, rad, rad, paint);
            paint.setColor(color);
            if (fraction > 0f) canvas.drawRoundRect(0, 0, Math.max(h, w * fraction), h, rad, rad, paint);
        }
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
