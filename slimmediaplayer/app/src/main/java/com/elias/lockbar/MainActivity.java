package com.elias.lockbar;

import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

/** Setup screen: permission shortcuts, status, where the bar sits and the event log. */
public class MainActivity extends Activity {

    private static final int BG = 0xFF101114;
    private static final int CARD = 0xFF1D1F25;
    private static final int ACCENT = 0xFFD7E3FF;
    private static final int ON_ACCENT = 0xFF111C2E;
    private static final int TEXT = 0xFFE6E6EA;
    private static final int TEXT_DIM = 0xFF9A9CA5;
    private static final int OK = 0xFF7BDC8C;
    private static final int BAD = 0xFFFF8A80;

    private TextView notifStatus;
    private TextView a11yStatus;
    private TextView postStatus;
    private static final int REQ_POST = 1;
    private static final String KEY_ASKED_POST = "asked_post_notifications";
    private TextView log;
    private SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener logListener =
            (p, key) -> { if (key == null || EventLog.KEY.equals(key)) runOnUiThread(this::showLog); };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(24), dp(20), dp(32));

        TextView header = new TextView(this);
        header.setText("SlimMediaPlayer");
        header.setTextColor(TEXT);
        header.setTextSize(30);
        header.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        root.addView(header);

        String version;
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            version = "?";
        }
        TextView tagline = label("A slim media bar for the lock screen  ·  build " + version, TEXT_DIM, 14);
        root.addView(tagline);

        // ---- Updates
        root.addView(heading("Updates"));
        LinearLayout updates = card();
        updateStatus = label("", TEXT, 15);
        updates.addView(updateStatus);
        updateButton = button("Check for updates", true, null);
        LinearLayout.LayoutParams ubLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ubLp.topMargin = dp(10);
        updates.addView(updateButton, ubLp);
        updateButton.setOnClickListener(v -> checkForUpdates());
        root.addView(updates);

        // ---- Setup
        root.addView(heading("Setup"));
        LinearLayout setup = card();
        notifStatus = label("", TEXT, 15);
        setup.addView(notifStatus);
        a11yStatus = label("", TEXT, 15);
        a11yStatus.setPadding(0, dp(6), 0, dp(6));
        setup.addView(a11yStatus);
        postStatus = label("", TEXT, 15);
        postStatus.setPadding(0, 0, 0, dp(10));
        setup.addView(postStatus);
        setup.addView(button("1. Grant notification access", true,
                new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        setup.addView(button("2. Turn on SlimMediaPlayer in Accessibility", true,
                new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        TextView allowPost = button("3. Allow notifications (keeps the bar's spot)", true, null);
        LinearLayout.LayoutParams apLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        apLp.topMargin = dp(8);
        allowPost.setLayoutParams(apLp);
        allowPost.setOnClickListener(v -> askForNotifications());
        setup.addView(allowPost);
        setup.addView(button("If blocked: App info > ⋮ > Allow restricted settings", false,
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()))));
        root.addView(setup);

        // ---- Position
        root.addView(heading("Position"));
        LinearLayout position = card();
        position.addView(label("Fixed, where the system's media card used to be: right under the "
                + "clock and date, with the lock screen's notifications below it.", TEXT, 15));
        TextView how = label("To keep that spot, SlimMediaPlayer posts one silent notification while "
                + "the phone is locked and something is playing, and draws the bar exactly over it. "
                + "It is removed when you unlock. Without step 3 the bar still sits under the date, "
                + "but notifications slide underneath it. The bar can no longer be dragged; tapping "
                + "it opens the card, which grows downward.", TEXT_DIM, 13);
        how.setPadding(0, dp(8), 0, 0);
        position.addView(how);
        root.addView(position);

        // ---- Test
        root.addView(heading("How to test"));
        LinearLayout test = card();
        test.addView(label("Play something, lock the phone, wake it, tap pause on the slim bar. "
                + "Then repeat while casting. Come back here and read the log: "
                + "'TAP ... locked=true' means touches work on the lock screen, and "
                + "'place: spacer row at ..%' means the bar found its fixed spot.", TEXT, 14));
        root.addView(test);

        // ---- Log
        root.addView(heading("Event log"));
        LinearLayout logCard = card();
        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(12);
        log.setTextColor(TEXT);
        log.setLineSpacing(dp(2), 1f);
        log.setTextIsSelectable(true);
        logCard.addView(log);
        TextView clear = button("Clear log", false, null);
        clear.setOnClickListener(v -> { EventLog.clear(this); showLog(); });
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        clearLp.topMargin = dp(12);
        clearLp.gravity = Gravity.END;
        logCard.addView(clear, clearLp);
        root.addView(logCard);

        checkForUpdates();

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setClipToPadding(false);
        scroll.addView(root);
        // targetSdk 36 is always edge-to-edge: keep content clear of the system bars.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean notif = isEnabled("enabled_notification_listeners", MediaListener.class);
        boolean acc = isEnabled(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, LockBarService.class);
        notifStatus.setText(statusLine(notif, "Notification access"));
        a11yStatus.setText(statusLine(acc, "Accessibility service"));
        postStatus.setText(statusLine(canPost(), "Notifications (bar's spot on the lock screen)"));
        prefs.registerOnSharedPreferenceChangeListener(logListener);
        showLog();
    }

    @Override
    protected void onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(logListener);
        super.onPause();
    }

    /** True if this app's component is in the given colon-separated secure setting. */
    private boolean isEnabled(String setting, Class<?> service) {
        String value;
        try {
            value = Settings.Secure.getString(getContentResolver(), setting);
        } catch (RuntimeException e) {
            return false;
        }
        if (value == null) return false;
        ComponentName cn = new ComponentName(this, service);
        for (String entry : value.split(":")) {
            if (entry.equals(cn.flattenToString()) || entry.equals(cn.flattenToShortString())) {
                return true;
            }
        }
        return false;
    }

    private boolean canPost() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        return nm != null && nm.areNotificationsEnabled();
    }

    /**
     * Runtime permission for the spacer notification. Android shows its dialog at most twice;
     * after that (or once granted) this opens the app's notification settings instead.
     */
    private void askForNotifications() {
        boolean granted = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        boolean asked = prefs.getBoolean(KEY_ASKED_POST, false);
        if (!granted && (!asked || shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS))) {
            prefs.edit().putBoolean(KEY_ASKED_POST, true).apply();
            requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, REQ_POST);
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        } catch (RuntimeException e) {
            Toast.makeText(this, "Could not open the notification settings", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_POST && postStatus != null) {
            postStatus.setText(statusLine(canPost(), "Notifications (bar's spot on the lock screen)"));
        }
    }

    private CharSequence statusLine(boolean on, String what) {
        SpannableStringBuilder sb = new SpannableStringBuilder(on ? "✓" : "✗");
        sb.setSpan(new ForegroundColorSpan(on ? OK : BAD), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sb.append("  ").append(what).append(on ? ": on" : ": off");
        return sb;
    }

    private TextView updateStatus;
    private TextView updateButton;
    private final Updater.Listener updateListener = new Updater.Listener() {
        @Override public void onStatus(String message) {
            updateStatus.setText(message);
            updateButton.setText("Check for updates");
            updateButton.setOnClickListener(v -> checkForUpdates());
        }
        @Override public void onAvailable(long latest, String apkUrl) {
            updateStatus.setText("Build " + latest + " is available (you have " + installedCode() + ").");
            updateButton.setText("Install build " + latest);
            updateButton.setOnClickListener(v -> installUpdate(apkUrl));
        }
    };

    private long installedCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    private void checkForUpdates() {
        Updater.check(this, installedCode(), updateListener);
    }

    private void installUpdate(String apkUrl) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            // One-time: Android needs "Install unknown apps" allowed for SlimMediaPlayer.
            updateStatus.setText("Allow SlimMediaPlayer to install apps, then come back and tap Install again.");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) { }
            return;
        }
        Updater.install(this, apkUrl, updateListener);
    }

    private void showLog() {
        log.setText(EventLog.read(this));
    }

    private TextView heading(String text) {
        TextView t = label(text.toUpperCase(), ACCENT, 12);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setLetterSpacing(0.1f);
        t.setPadding(dp(4), dp(24), 0, dp(8));
        return t;
    }

    private TextView label(String text, int color, int sp) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(color);
        t.setTextSize(sp);
        return t;
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(24));
        c.setBackground(bg);
        return c;
    }

    /** Pill button; filled = primary action, otherwise a quiet tonal one. */
    private TextView button(String text, boolean filled, Intent intent) {
        TextView b = label(text, filled ? ON_ACCENT : TEXT, 14);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(18), dp(12), dp(18), dp(12));
        b.setMinHeight(dp(48));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(filled ? ACCENT : 0xFF2C2F38);
        shape.setCornerRadius(dp(24));
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(filled ? 0x33000000 : 0x33FFFFFF), shape, null));
        b.setClickable(true);
        b.setFocusable(true);
        if (intent != null) {
            b.setOnClickListener(v -> {
                try {
                    startActivity(intent);
                } catch (RuntimeException e) {
                    Toast.makeText(this, "Could not open that settings screen", Toast.LENGTH_SHORT).show();
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(8);
            b.setLayoutParams(lp);
        }
        return b;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
