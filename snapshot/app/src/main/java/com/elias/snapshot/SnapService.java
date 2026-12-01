package com.elias.snapshot;

import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ActivityNotFoundException;
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.ColorSpace;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.util.List;
import java.util.concurrent.Executor;

/**
 * Owns the floating button, the post-capture preview, the shake listener and capture().
 * Captures with AccessibilityService.takeScreenshot: no consent prompt, no projection chip.
 */
public class SnapService extends AccessibilityService implements SensorEventListener {
    static final String TAG = "Snapshot";
    static final String PREFS = "snapshot";
    static final String PREF_BUTTON = "button_on";
    static final String PREF_NOTIF = "notif_on";
    static final String PREF_SHAKE = "shake_on";
    static final String PREF_SENTINEL = "sentinel";
    static final String PREF_PREVIEW = "preview_on";
    static final String PREF_BTN_SIZE = "button_size_dp";     // 36 | 44 | 56
    static final String PREF_BTN_ALPHA = "button_alpha_pct";  // 35 | 60 | 90
    private static final String PREF_BX = "button_x", PREF_BY = "button_y";
    private static final String CHANNEL = "ready";
    private static final int NOTIF_ID = 1;
    private static final long PREVIEW_MS = 5000;

    static volatile SnapService instance;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor mainExec = main::post;
    private WindowManager wm;
    private SharedPreferences prefs;
    private View button;
    private WindowManager.LayoutParams buttonLp;
    private int buttonSizeDp;
    private View preview;
    private Uri previewUri;
    private boolean inFlight;
    private boolean retried;
    private String lastPkg;
    /** Snapshot's own screen is the top app window: the floating button hides (the app has its own). */
    private boolean ownAppFront;
    private SensorManager sensors;
    private boolean shakeRegistered;
    private long peak1, lastShake;

    private final Runnable previewTimeout = () -> {
        if (preview != null) { EventLog.add(this, "preview: timeout"); hidePreview(); }
    };

    /** Watchdog: a lost screenshot callback or a dead save thread must not block captures forever. */
    private static final long CAPTURE_TIMEOUT_MS = 8000;
    private final Runnable captureWatchdog = () -> {
        if (inFlight) fail("TIMEOUT");
    };

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            // No accelerometer while the screen is off (battery); back on when it turns on.
            if (Intent.ACTION_SCREEN_OFF.equals(i.getAction())) stopShake();
            else if (prefs.getBoolean(PREF_SHAKE, false)) startShake();
            refreshButton();
            ensureNotification();
        }
    };

    // ---------------------------------------------------------------- lifecycle

    @Override
    protected void onServiceConnected() {
        instance = this;
        wm = getSystemService(WindowManager.class);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        sensors = getSystemService(SensorManager.class);
        IntentFilter f = new IntentFilter(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        registerReceiver(screenReceiver, f);
        EventLog.add(this, "service connected");
        applySettings();
    }

    @Override
    public boolean onUnbind(Intent intent) { shutdown(); return super.onUnbind(intent); }

    @Override
    public void onDestroy() { shutdown(); super.onDestroy(); }

    private void shutdown() {
        if (instance != this) return;
        instance = null;
        try { unregisterReceiver(screenReceiver); } catch (Exception ignored) { }
        removeButton();
        hidePreview();
        stopShake();
        getSystemService(NotificationManager.class).cancel(NOTIF_ID);
        EventLog.add(this, "service stopped");
    }

    @Override
    public void onInterrupt() { }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent e) {
        int type = e.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || type == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            ownAppFront = getPackageName().equals(topAppPackage());
        }
        if (e.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED && e.getPackageName() != null) {
            String p = e.getPackageName().toString();
            if (!p.equals(getPackageName())) lastPkg = p;
            if (SystemClock.uptimeMillis() - lastNotifCheck > 15000) ensureNotification();
        }
        refreshButton();
    }

    @Override
    public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        if (button != null && buttonLp != null) {
            clampButton(false);
            try { wm.updateViewLayout(button, buttonLp); } catch (Exception ignored) { }
            logButtonRect();
        }
    }

    /** Re-reads the toggles (called by MainActivity when one changes). */
    void applySettings() {
        if (button != null && buttonSizeDp != sizeDp()) removeButton();   // size changed: re-add
        if (prefs.getBoolean(PREF_BUTTON, true)) addButton(); else removeButton();
        applySentinel();
        if (prefs.getBoolean(PREF_NOTIF, true)) postNotification();
        else getSystemService(NotificationManager.class).cancel(NOTIF_ID);
        if (prefs.getBoolean(PREF_SHAKE, false)) startShake(); else stopShake();
    }

    // ---------------------------------------------------------------- capture

    void captureDelayed(String trigger, long ms) { main.postDelayed(() -> capture(trigger), ms); }

    /** Entry point for every trigger. Main thread or not: hops to main. */
    void capture(String trigger) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post(() -> capture(trigger)); return; }
        if (inFlight) return;
        inFlight = true;
        retried = false;
        main.postDelayed(captureWatchdog, CAPTURE_TIMEOUT_MS);
        if ("tile".equals(trigger) || "notification".equals(trigger)) {
            performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
            main.postDelayed(() -> waitShadeGone(trigger, SystemClock.uptimeMillis() + 2000), 450);
        } else {
            captureStep(trigger);
        }
    }

    /** The shade (incl. expanded QS) can still be up after 450 ms: re-dismiss and poll until it is gone. */
    private void waitShadeGone(String trigger, long deadline) {
        if (!shadeShowing() || SystemClock.uptimeMillis() > deadline) {
            if (shadeShowing()) EventLog.add(this, "shade: still showing at capture");
            captureStep(trigger);
            return;
        }
        performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE);
        main.postDelayed(() -> waitShadeGone(trigger, deadline), 150);
    }

    /** A SystemUI window covering more than half the screen (notification shade / QS). */
    private boolean shadeShowing() {
        try {
            int h = wm.getCurrentWindowMetrics().getBounds().height();
            Rect r = new Rect();
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                w.getBoundsInScreen(r);
                if (r.height() < h / 2) continue;
                AccessibilityNodeInfo root = w.getRoot();
                if (root != null && "com.android.systemui".contentEquals(root.getPackageName())) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private void captureStep(String trigger) {
        String pkg;
        String label;
        boolean locked = getSystemService(KeyguardManager.class).isKeyguardLocked();
        if (locked) {
            pkg = "keyguard";
            label = "Lock screen";
        } else {
            pkg = foregroundPackage();
            label = labelFor(pkg);
        }
        EventLog.add(this, "capture: " + trigger + " app=" + pkg + " label=" + label);
        setOverlaysVisible(false);
        Choreographer.getInstance().postFrameCallback(t1 ->
                Choreographer.getInstance().postFrameCallback(t2 ->
                        main.postDelayed(() -> shoot(label, locked), 50)));
    }

    private void shoot(String label, boolean locked) {
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExec, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult r) {
                    setOverlaysVisible(true);
                    HardwareBuffer hb = r.getHardwareBuffer();
                    Bitmap bmp = null;
                    try {
                        ColorSpace cs = r.getColorSpace();
                        Bitmap hw = Bitmap.wrapHardwareBuffer(hb, cs != null ? cs : ColorSpace.get(ColorSpace.Named.SRGB));
                        if (hw != null) { bmp = hw.copy(Bitmap.Config.ARGB_8888, false); hw.recycle(); }
                    } catch (Exception e) {
                        EventLog.add(SnapService.this, "capture failed: COPY " + e);
                    } finally {
                        hb.close();
                    }
                    if (bmp == null) { fail("COPY_NULL"); return; }
                    final Bitmap shot = bmp;
                    new Thread(() -> {
                        Uri uri;
                        try {
                            uri = Saver.save(SnapService.this, shot, label);
                        } catch (Throwable t) {   // e.g. OutOfMemoryError
                            main.post(() -> fail("SAVE " + t.getClass().getSimpleName()));
                            return;
                        }
                        main.post(() -> {
                            if (!inFlight) return;   // watchdog already gave up
                            main.removeCallbacks(captureWatchdog);
                            inFlight = false;
                            if (uri == null) { refreshButton(); toast("Couldn't save the screenshot"); return; }
                            if (!prefs.getBoolean(PREF_PREVIEW, true)) {
                                EventLog.add(SnapService.this, "preview: off");
                                refreshButton();
                                return;
                            }
                            try { showPreview(uri, shot, locked); } finally { refreshButton(); }
                        });
                    }, "snapshot-save").start();
                }

                @Override
                public void onFailure(int code) {
                    setOverlaysVisible(true);
                    if (code == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && !retried) {
                        retried = true;
                        EventLog.add(SnapService.this, "capture retry: " + errorName(code));
                        main.postDelayed(() -> {
                            setOverlaysVisible(false);
                            Choreographer.getInstance().postFrameCallback(t1 ->
                                    Choreographer.getInstance().postFrameCallback(t2 ->
                                            main.postDelayed(() -> shoot(label, locked), 50)));
                        }, 400);
                        return;
                    }
                    fail(errorName(code));
                }
            });
        } catch (Exception e) {
            setOverlaysVisible(true);
            fail("EXCEPTION " + e.getClass().getSimpleName());
        }
    }

    private void fail(String name) {
        main.removeCallbacks(captureWatchdog);
        inFlight = false;
        setOverlaysVisible(true);
        EventLog.add(this, "capture failed: " + name);
        toast("Can't capture this screen");
    }

    private static String errorName(int code) {
        switch (code) {
            case ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR: return "INTERNAL_ERROR";
            case ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS: return "NO_ACCESSIBILITY_ACCESS";
            case ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT: return "INTERVAL_TIME_SHORT";
            case ERROR_TAKE_SCREENSHOT_INVALID_DISPLAY: return "INVALID_DISPLAY";
            case ERROR_TAKE_SCREENSHOT_INVALID_WINDOW: return "INVALID_WINDOW";
            case ERROR_TAKE_SCREENSHOT_SECURE_WINDOW: return "SECURE_WINDOW";
            default: return "ERROR_" + code;
        }
    }

    /** Package of the topmost TYPE_APPLICATION window, or null. */
    private String topAppPackage() {
        try {
            AccessibilityWindowInfo top = null;
            for (AccessibilityWindowInfo w : getWindows()) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (top == null || w.getLayer() > top.getLayer()) top = w;
            }
            AccessibilityNodeInfo root = top == null ? null : top.getRoot();
            return root == null || root.getPackageName() == null ? null : root.getPackageName().toString();
        } catch (Exception e) {
            return null;
        }
    }

    /** Topmost application window's package; falls back to the last window-state event. */
    private String foregroundPackage() {
        try {
            List<AccessibilityWindowInfo> ws = getWindows();
            AccessibilityWindowInfo top = null;
            for (AccessibilityWindowInfo w : ws) {
                if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                if (top == null || w.getLayer() > top.getLayer()) top = w;
            }
            if (top != null) {
                AccessibilityNodeInfo root = top.getRoot();
                if (root != null && root.getPackageName() != null) {
                    String p = root.getPackageName().toString();
                    if (!p.equals(getPackageName())) return p;
                }
            }
        } catch (Exception ignored) { }
        return lastPkg != null ? lastPkg : "unknown";
    }

    private String labelFor(String pkg) {
        if (pkg == null || "unknown".equals(pkg) || "com.android.systemui".equals(pkg)) return "Other";
        PackageManager pm = getPackageManager();
        ResolveInfo home = pm.resolveActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                PackageManager.MATCH_DEFAULT_ONLY);
        if (home != null && home.activityInfo != null && pkg.equals(home.activityInfo.packageName)) return "Home screen";
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence l = pm.getApplicationLabel(ai);
            if (l != null && l.length() > 0) return Saver.sanitize(l.toString());
        } catch (Exception ignored) { }
        return Saver.sanitize(pkg);
    }

    private void setOverlaysVisible(boolean visible) {
        int v = visible ? View.VISIBLE : View.INVISIBLE;
        if (preview != null) preview.setVisibility(v);
        if (button != null) {
            if (visible) refreshButton(); else button.setVisibility(View.INVISIBLE);
        }
    }

    // ---------------------------------------------------------------- floating button

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private int sizeDp() {
        int v = prefs.getInt(PREF_BTN_SIZE, 44);
        return Math.max(32, Math.min(64, v));
    }

    private void addButton() {
        if (button != null) return;
        View b = new View(this);
        buttonSizeDp = sizeDp();
        b.setContentDescription("Take screenshot");
        buttonLp = new WindowManager.LayoutParams(dp(buttonSizeDp), dp(buttonSizeDp),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        buttonLp.gravity = Gravity.TOP | Gravity.START;
        buttonLp.setTitle("SnapshotButton");
        buttonLp.x = prefs.getInt(PREF_BX, Integer.MAX_VALUE);
        buttonLp.y = prefs.getInt(PREF_BY, -1);
        b.setOnTouchListener(new DragTouch());
        button = b;
        applySentinel();
        clampButton(false);
        try {
            wm.addView(b, buttonLp);
        } catch (Exception e) {
            EventLog.add(this, "ERROR button: " + e);
            button = null;
            return;
        }
        refreshButton();
        logButtonRect();
    }

    private void removeButton() {
        if (button == null) return;
        try { wm.removeViewImmediate(button); } catch (Exception ignored) { }
        button = null;
    }

    /** Debug sentinel: solid #FF00FF, fully opaque, so the smoke test can find the button's pixels. */
    void applySentinel() {
        if (button == null) return;
        boolean s = prefs.getBoolean(PREF_SENTINEL, false);
        GradientDrawable d = new GradientDrawable();
        if (s) {
            d.setShape(GradientDrawable.RECTANGLE);
            d.setColor(Color.rgb(0xFF, 0x00, 0xFF));
            button.setAlpha(1f);
        } else {
            d.setShape(GradientDrawable.OVAL);
            d.setColor(Color.argb(255, 0x30, 0x30, 0x30));
            d.setStroke(dp(2), Color.WHITE);
            button.setAlpha(Math.max(20, Math.min(100, prefs.getInt(PREF_BTN_ALPHA, 60))) / 100f);
        }
        button.setBackground(d);
    }

    private void refreshButton() {
        if (button == null) return;
        boolean locked = getSystemService(KeyguardManager.class).isKeyguardLocked();
        boolean show = !locked && preview == null && !inFlight && !ownAppFront;
        int v = show ? View.VISIBLE : View.INVISIBLE;
        if (button.getVisibility() != v) button.setVisibility(v);
    }

    /** Keeps the button inside the screen, below the status bar and above the gesture bar. */
    private void clampButton(boolean snap) {
        WindowMetrics m = wm.getCurrentWindowMetrics();
        Rect b = m.getBounds();
        android.graphics.Insets in = m.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.mandatorySystemGestures());
        int size = dp(buttonSizeDp > 0 ? buttonSizeDp : 44);
        int minX = 0, maxX = b.width() - size;
        int minY = in.top, maxY = b.height() - in.bottom - size;
        if (buttonLp.y < 0) buttonLp.y = b.height() / 3;
        if (buttonLp.x == Integer.MAX_VALUE) buttonLp.x = maxX;
        if (snap) buttonLp.x = (buttonLp.x + size / 2 < b.width() / 2) ? minX : maxX;
        buttonLp.x = Math.max(minX, Math.min(maxX, buttonLp.x));
        buttonLp.y = Math.max(minY, Math.min(Math.max(minY, maxY), buttonLp.y));
    }

    private void logButtonRect() {
        if (button == null) return;
        main.postDelayed(() -> {
            if (button == null || !button.isAttachedToWindow()) return;
            int[] xy = new int[2];
            button.getLocationOnScreen(xy);
            EventLog.add(this, "button: rect [" + xy[0] + "," + xy[1] + "][" + (xy[0] + button.getWidth())
                    + "," + (xy[1] + button.getHeight()) + "]");
        }, 500);
    }

    private class DragTouch implements View.OnTouchListener {
        float downRawX, downRawY;
        int startX, startY;
        boolean dragging;

        @Override
        public boolean onTouch(View v, MotionEvent e) {
            int slop = ViewConfiguration.get(SnapService.this).getScaledTouchSlop();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downRawX = e.getRawX(); downRawY = e.getRawY();
                    startX = buttonLp.x; startY = buttonLp.y; dragging = false;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = e.getRawX() - downRawX, dy = e.getRawY() - downRawY;
                    if (!dragging && Math.hypot(dx, dy) > slop) dragging = true;
                    if (dragging) {
                        buttonLp.x = startX + (int) dx; buttonLp.y = startY + (int) dy;
                        try { wm.updateViewLayout(button, buttonLp); } catch (Exception ignored) { }
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (dragging) {
                        clampButton(true);
                        try { wm.updateViewLayout(button, buttonLp); } catch (Exception ignored) { }
                        prefs.edit().putInt(PREF_BX, buttonLp.x).putInt(PREF_BY, buttonLp.y).apply();
                        logButtonRect();
                    } else {
                        capture("button");
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    return true;
            }
            return false;
        }
    }

    // ---------------------------------------------------------------- preview card

    private void showPreview(Uri uri, Bitmap shot, boolean locked) {
        hidePreview();   // a new capture replaces the old card (old file kept)
        previewUri = uri;
        String mime = Saver.mime(this, uri);
        int pad = dp(8);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(235, 0x20, 0x20, 0x20));
        bg.setCornerRadius(dp(16));
        card.setBackground(bg);

        ImageView thumb = new ImageView(this);
        int tw = dp(96);
        int th = Math.max(1, Math.round(tw * (float) shot.getHeight() / shot.getWidth()));
        th = Math.min(th, dp(200));
        thumb.setImageBitmap(Bitmap.createScaledBitmap(shot, tw, Math.max(1, Math.round(tw * (float) shot.getHeight() / shot.getWidth())), true));
        thumb.setScaleType(ImageView.ScaleType.FIT_CENTER);
        card.addView(thumb, new LinearLayout.LayoutParams(tw, th));

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.VERTICAL);
        actions.setPadding(pad, 0, 0, 0);
        if (!locked) {
            actions.addView(action(android.R.drawable.ic_menu_crop, "Crop", () -> {
                startActivity(new Intent(this, CropActivity.class).setData(uri)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION
                                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
            }));
            actions.addView(action(android.R.drawable.ic_menu_share, "Share", () -> {
                Intent send = new Intent(Intent.ACTION_SEND).setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                send.setClipData(ClipData.newRawUri("", uri));
                startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            }));
        }
        actions.addView(action(android.R.drawable.ic_menu_delete, "Delete", () -> {
            if (Saver.delete(this, uri)) toast("Deleted");
        }));
        if (!locked) {
            actions.addView(action(android.R.drawable.ic_menu_edit, "Edit", () -> {
                int fl = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                Intent edit = new Intent(Intent.ACTION_EDIT).setDataAndType(uri, mime).addFlags(fl);
                try {
                    startActivity(edit);
                } catch (ActivityNotFoundException e) {
                    startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_GRANT_READ_URI_PERMISSION));
                }
            }));
        }
        card.addView(actions);
        card.setOnTouchListener(new SwipeDismiss());

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.BOTTOM | Gravity.START;
        lp.setTitle("SnapshotPreview");
        WindowMetrics m = wm.getCurrentWindowMetrics();
        android.graphics.Insets in = m.getWindowInsets().getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() | WindowInsets.Type.mandatorySystemGestures());
        lp.x = dp(12);
        lp.y = in.bottom + dp(12);
        try {
            wm.addView(card, lp);
        } catch (Exception e) {
            EventLog.add(this, "ERROR preview: " + e);
            return;
        }
        preview = card;
        card.setTranslationX(-dp(200));
        card.animate().translationX(0).setDuration(200).start();
        refreshButton();
        EventLog.add(this, "preview: shown");
        main.postDelayed(previewTimeout, PREVIEW_MS);
    }

    private View action(int icon, String name, Runnable r) {
        ImageButton b = new ImageButton(this);
        b.setImageResource(icon);
        b.setContentDescription(name);
        b.setBackground(null);
        b.setColorFilter(Color.WHITE);
        b.setPadding(dp(6), dp(6), dp(6), dp(6));
        b.setOnClickListener(v -> {
            EventLog.add(this, "preview: " + name.toLowerCase());
            hidePreview();
            try { r.run(); } catch (Exception e) { EventLog.add(this, "ERROR " + name + ": " + e); }
        });
        b.setLayoutParams(new LinearLayout.LayoutParams(dp(40), dp(40)));
        return b;
    }

    private void hidePreview() {
        main.removeCallbacks(previewTimeout);
        if (preview != null) {
            try { wm.removeViewImmediate(preview); } catch (Exception ignored) { }
            preview = null;
            previewUri = null;
        }
        refreshButton();
    }

    private class SwipeDismiss implements View.OnTouchListener {
        float downX;
        @Override
        public boolean onTouch(View v, MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: downX = e.getRawX(); main.removeCallbacks(previewTimeout); return true;
                case MotionEvent.ACTION_MOVE: v.setTranslationX(e.getRawX() - downX); return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (Math.abs(e.getRawX() - downX) > dp(60)) {
                        EventLog.add(SnapService.this, "preview: swiped");
                        hidePreview();
                    } else {
                        v.setTranslationX(0);
                        main.postDelayed(previewTimeout, PREVIEW_MS);
                    }
                    return true;
            }
            return false;
        }
    }

    // ---------------------------------------------------------------- notification

    private long lastNotifCheck;

    /**
     * The "Snapshot ready" notification can disappear without us (Android 14+ lets the user swipe
     * ongoing notifications away; seen gone on the CI emulator too): put it back when it is missing.
     */
    private void ensureNotification() {
        lastNotifCheck = SystemClock.uptimeMillis();
        if (prefs == null || !prefs.getBoolean(PREF_NOTIF, true)) return;
        try {
            for (android.service.notification.StatusBarNotification sbn
                    : getSystemService(NotificationManager.class).getActiveNotifications()) {
                if (sbn.getId() == NOTIF_ID) return;
            }
        } catch (Exception ignored) { }
        EventLog.add(this, "notification: missing, posted again");
        postNotification();
    }

    private void postNotification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "Snapshot ready", NotificationManager.IMPORTANCE_LOW);
        ch.setSound(null, null);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
        Intent cap = new Intent(this, ActionReceiver.class).setAction(ActionReceiver.ACTION_CAPTURE);
        PendingIntent pCap = PendingIntent.getBroadcast(this, 1, cap, PendingIntent.FLAG_IMMUTABLE);
        PendingIntent pOpen = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("Snapshot ready")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pOpen)
                .addAction(new Notification.Action.Builder(null, "Capture", pCap).build())
                .build();
        try { nm.notify(NOTIF_ID, n); } catch (Exception e) { EventLog.add(this, "ERROR notification: " + e); }
    }

    // ---------------------------------------------------------------- shake

    private void startShake() {
        if (shakeRegistered || sensors == null) return;
        Sensor acc = sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (acc == null) return;
        shakeRegistered = sensors.registerListener(this, acc, SensorManager.SENSOR_DELAY_GAME);
    }

    private void stopShake() {
        if (!shakeRegistered) return;
        sensors.unregisterListener(this);
        shakeRegistered = false;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float x = e.values[0], y = e.values[1], z = e.values[2];
        double g = Math.sqrt(x * x + y * y + z * z) / SensorManager.GRAVITY_EARTH;
        if (g <= 2.7) return;
        long now = SystemClock.uptimeMillis();
        if (now - lastShake < 2000) return;
        if (peak1 != 0 && now - peak1 > 120 && now - peak1 <= 500) {
            peak1 = 0;
            if (!getSystemService(PowerManager.class).isInteractive()) return;
            lastShake = now;
            capture("shake");
        } else if (peak1 == 0 || now - peak1 > 500) {
            peak1 = now;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor s, int a) { }

    private void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
}
