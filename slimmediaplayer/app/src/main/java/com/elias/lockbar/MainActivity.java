package com.elias.lockbar;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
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
        a11yStatus.setPadding(0, dp(6), 0, dp(10));
        setup.addView(a11yStatus);
        setup.addView(button("1. Grant notification access", true,
                new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        setup.addView(button("2. Turn on SlimMediaPlayer in Accessibility", true,
                new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        setup.addView(button("If blocked: App info > ⋮ > Allow restricted settings", false,
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()))));
        root.addView(setup);

        // ---- Position
        root.addView(heading("Position"));
        LinearLayout position = card();
        position.addView(label("A compact pill fixed at the bottom of the lock screen: below the "
                + "fingerprint / lock icon and above the two shortcut buttons. It never covers the "
                + "clock, the date or the notifications.", TEXT, 15));
        TextView how = label("Tap it (or swipe up) to open the card, which grows upward; tap or swipe "
                + "down to close it. A quick flick down on the pill dismisses it until something new "
                + "plays; swipe left / right to switch apps. It hides while the notification shade, "
                + "quick settings, the volume panel, the PIN screen or the screensaver is showing. "
                + "No notification is posted any more (the build-112 placeholder is gone).", TEXT_DIM, 13);
        how.setPadding(0, dp(8), 0, 0);
        position.addView(how);
        root.addView(position);

        // ---- Navigation
        root.addView(heading("Navigation"));
        LinearLayout navCard = card();
        navCard.addView(toggle("Navigation row (Google Maps)", MediaListener.PREF_NAV, true));
        navCard.addView(toggle("Also Waze", MediaListener.PREF_WAZE, false));
        TextView navHow = label("While Maps navigates, the pill shows a slim row on top: turn arrow, "
                + "distance, instruction and arrival time. Tap it to open Maps. Only Maps' (and, if "
                + "enabled, Waze's) notifications are read; nothing from other apps.", TEXT_DIM, 13);
        navHow.setPadding(0, dp(8), 0, 0);
        navCard.addView(navHow);
        TextView navHide = label("To hide Maps' big lock-screen card (an app cannot do this for you):\n"
                + "1. Settings > Apps > Maps > Notifications > Navigation category > Lock screen > "
                + "Don't show notifications at all.\n"
                + "2. If the card still shows: Settings > Apps > Maps > Notifications > turn off "
                + "Live info (or long-press the card > Turn off), then Settings > Notifications > "
                + "Notifications on lock screen > Compact view.\n"
                + "Don't turn Maps notifications off completely: no notification, no row.", TEXT, 13);
        navHide.setPadding(0, dp(10), 0, 0);
        navCard.addView(navHide);
        root.addView(navCard);

        // ---- Test
        root.addView(heading("How to test"));
        LinearLayout test = card();
        test.addView(label("Play something, lock the phone, wake it, tap pause on the slim bar. "
                + "Then repeat while casting. Come back here and read the log: "
                + "'TAP ... locked=true' means touches work on the lock screen, and "
                + "'place: bottom pill at ..%-..% (by ids ...)' shows where the pill sits and how "
                + "it found the spot ('fallback' = fixed percentages).", TEXT, 14));
        root.addView(test);

        // ---- Double-tap to sleep
        root.addView(heading("Double-tap to sleep"));
        LinearLayout dts = card();
        dts.addView(label("Long-press an empty spot on the home screen > Widgets > SlimMediaPlayer > "
                + "\"Double-tap to sleep\". Drop it on empty cells and resize it over the area that should "
                + "react (one per page). It is invisible; double-tap there to lock the phone. Swipes, the "
                + "shade and long-press still work over it. Also: Quick Settings tile \"Sleep\", and a "
                + "\"Sleep\" app shortcut (long-press the app icon).", TEXT, 14));
        dts.addView(toggle("Show widget outline", Sleep.PREF_OUTLINE, on -> SleepWidget.refreshAll(this)));
        dts.addView(toggle("Show Sleep icon (for Quick Tap > Open app)", Sleep.PREF_ICON, on ->
                getPackageManager().setComponentEnabledSetting(
                        new ComponentName(this, getPackageName() + ".SleepIcon"),
                        on ? android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                           : android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        android.content.pm.PackageManager.DONT_KILL_APP)));
        dts.addView(toggle("Experimental: anywhere on home screen", Sleep.PREF_DTS_HOME, null));
        dts.addView(toggle("Experimental: on lock screen", Sleep.PREF_DTS_LOCK, null));
        dts.addView(label("Experimental modes only know *when* you touched, not where: two quick taps "
                + "on something that doesn't report itself (or two aborted swipes) can lock the phone. "
                + "Check the log for 'dts:' lines.", TEXT_DIM, 12));
        root.addView(dts);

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

    /** On/off row bound to a boolean pref; tells the listener to re-evaluate. */
    private View toggle(String text, String key, boolean def) {
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setText(text);
        sw.setTextColor(TEXT);
        sw.setTextSize(15);
        sw.setMinHeight(dp(48));
        sw.setChecked(prefs.getBoolean(key, def));
        sw.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(key, on).apply();
            MediaListener.rescan();
        });
        return sw;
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

    private android.widget.Switch toggle(String text, String key, java.util.function.Consumer<Boolean> onChange) {
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setText(text);
        sw.setTextColor(TEXT);
        sw.setTextSize(14);
        sw.setPadding(0, dp(10), 0, dp(4));
        sw.setChecked(prefs.getBoolean(key, false));
        sw.setOnCheckedChangeListener((b, on) -> {
            prefs.edit().putBoolean(key, on).apply();
            if (onChange != null) onChange.accept(on);
        });
        return sw;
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
