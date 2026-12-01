package com.elias.lockbar;

import android.app.Activity;
import android.app.AppOpsManager;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * The app screen (specs/smp-ui.md): a short setup hero while a permission is missing, then
 * plain settings. Developer details (event log, build info) live in DiagnosticsActivity.
 */
public class MainActivity extends Activity {

    private Ui ui;
    private SharedPreferences prefs;

    private LinearLayout hero;
    private Ui.Row barRow;
    /** Setup step whose settings button was tapped (1 / 2); 0 = none. Shows the restricted-settings help. */
    private int askedStep;
    /** Last hero kind shown (true = setup); a change scrolls back to the top so it is seen. */
    private Boolean lastSetup;

    private TextView updTitle;
    private TextView updSummary;
    private TextView updButton;
    private Updater.State updState;
    private boolean pausedInConfirm;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE);
        ui = new Ui(this);
        LinearLayout col = ui.screen();

        col.addView(ui.header(getString(R.string.app_name)));

        hero = ui.box(ui.heroOn, 36);
        col.addView(hero);

        // ---- Lock-screen player (master switch)
        LinearLayout player = ui.card();
        player.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        barRow = ui.switchRow("Lock-screen player", "A slim media bar at the bottom of your lock screen.",
                prefs, LockBarService.PREF_BAR_ENABLED, true, on -> renderHero());
        barRow.title.setTextColor(ui.primary);
        barRow.title.setTextSize(18);
        barRow.title.setTypeface(Ui.MEDIUM);
        barRow.summary.setTextSize(14);
        player.addView(barRow.view);
        col.addView(player);

        // ---- Navigation
        LinearLayout nav = ui.card();
        nav.addView(ui.title("Navigation"));
        nav.addView(ui.desc("Shows your next turn above the player while you navigate."));
        Ui.Row waze = ui.switchRow("Waze", "Same, for Waze", prefs, MediaListener.PREF_WAZE, false,
                on -> MediaListener.rescan());
        Ui.Row maps = ui.switchRow("Google Maps", "Turn, distance and arrival time", prefs,
                MediaListener.PREF_NAV, true, on -> {
                    Ui.setRowEnabled(waze, on);
                    MediaListener.rescan();
                });
        LinearLayout.LayoutParams firstRow = Ui.fullWidth(ui.dp(8));
        nav.addView(maps.view, firstRow);
        nav.addView(waze.view);
        Ui.setRowEnabled(waze, maps.sw.isChecked());
        nav.addView(ui.note("Only reads Maps and Waze navigation notifications, nothing else."));
        TextView hide = ui.label("Android can't let an app hide it for you.\n\n"
                + "1. Settings > Apps > Maps > Notifications > Navigation > Lock screen > "
                + "Don't show notifications at all.\n\n"
                + "2. Still there? In the same place turn off Live info, then Settings > Notifications > "
                + "Notifications on lock screen > Compact view.\n\n"
                + "Keep Maps notifications on, or the turn row has nothing to show.", ui.dim, 14);
        hide.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        nav.addView(ui.expander("Hide Maps' own lock-screen card", hide), Ui.fullWidth(ui.dp(8)));
        nav.addView(hide);
        col.addView(nav);

        // ---- Double-tap to sleep
        LinearLayout dts = ui.card();
        dts.addView(ui.title("Double-tap to sleep"));
        dts.addView(ui.desc("Double-tap empty space on your home screen to lock the phone."));
        dts.addView(ui.button("Add widget to home screen", true, v -> addWidget()), Ui.fullWidth(ui.dp(16)));
        dts.addView(ui.note("The widget is invisible. Resize it over the empty area that should react."));
        TextView also = ui.note("Also available: the \"Sleep\" Quick Settings tile and app shortcut.");
        also.setPadding(0, ui.dp(6), 0, 0);
        dts.addView(also);
        LinearLayout adv = ui.column();
        adv.addView(ui.switchRow("Show widget outline", "Helps while placing it", prefs,
                Sleep.PREF_OUTLINE, false, on -> SleepWidget.refreshAll(this)).view);
        adv.addView(ui.switchRow("Sleep icon in the app drawer", "For Quick Tap > Open app", prefs,
                Sleep.PREF_ICON, false, on -> getPackageManager().setComponentEnabledSetting(
                        new ComponentName(this, getPackageName() + ".SleepIcon"),
                        on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                           : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP)).view);
        adv.addView(ui.switchRow("Anywhere on the home screen", "Experimental", prefs,
                Sleep.PREF_DTS_HOME, false, null).view);
        adv.addView(ui.switchRow("On the lock screen", "Experimental", prefs,
                Sleep.PREF_DTS_LOCK, false, null).view);
        TextView caveat = ui.note("Experimental modes can't see where you tapped, so two quick taps "
                + "anywhere may lock the phone.");
        caveat.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(4));
        adv.addView(caveat);
        dts.addView(ui.expander("Advanced", adv), Ui.fullWidth(ui.dp(8)));
        dts.addView(adv);
        col.addView(dts);

        // ---- Updates: one row
        LinearLayout upd = ui.card();
        upd.setOrientation(LinearLayout.HORIZONTAL);
        upd.setGravity(Gravity.CENTER_VERTICAL);
        upd.setPadding(ui.dp(24), ui.dp(16), ui.dp(16), ui.dp(16));
        LinearLayout updText = ui.column();
        updTitle = ui.label("Build " + installedCode(), ui.text, 16);
        updSummary = ui.label("", ui.dim, 13);
        updSummary.setPadding(0, ui.dp(2), 0, 0);
        updText.addView(updTitle);
        updText.addView(updSummary);
        upd.addView(updText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        updButton = ui.smallButton("Check", false, v -> checkForUpdates());
        LinearLayout.LayoutParams ubl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ubl.leftMargin = ui.dp(12);
        upd.addView(updButton, ubl);
        col.addView(upd);

        // ---- About & diagnostics: plain row, no card
        LinearLayout about = new LinearLayout(this);
        about.setOrientation(LinearLayout.HORIZONTAL);
        about.setGravity(Gravity.CENTER_VERTICAL);
        about.setMinimumHeight(ui.dp(56));
        about.setPadding(ui.dp(20), 0, ui.dp(16), 0);
        about.addView(ui.label("About & diagnostics", ui.text, 16),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        about.addView(ui.chevron(ui.dim));
        about.setClickable(true);
        about.setFocusable(true);
        about.setForeground(new RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(ui.text, 0x1F)), null,
                Ui.rounded(Color.WHITE, ui.dp(28))));
        about.setOnClickListener(v -> startActivity(new Intent(this, DiagnosticsActivity.class)));
        col.addView(about);

        checkForUpdates();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // The switch may have been changed elsewhere (e.g. by a restore); keep it in sync.
        boolean barOn = prefs.getBoolean(LockBarService.PREF_BAR_ENABLED, true);
        if (barRow.sw.isChecked() != barOn) barRow.sw.setChecked(barOn);
        renderHero();
        if (pausedInConfirm) {
            // Back from the system install prompt without being replaced: it was cancelled.
            pausedInConfirm = false;
            checkForUpdates();
        }
    }

    @Override
    protected void onPause() {
        if (updState == Updater.State.CONFIRM) pausedInConfirm = true;
        super.onPause();
    }

    // ------------------------------------------------------------ hero

    private void renderHero() {
        boolean notif = Ui.notifAccess(this);
        boolean acc = Ui.a11yOn(this);
        boolean setup = !(notif && acc);
        if (lastSetup != null && lastSetup != setup && hero.getParent() != null
                && hero.getParent().getParent() instanceof View) {
            ((View) hero.getParent().getParent()).scrollTo(0, 0);
        }
        lastSetup = setup;
        hero.removeAllViews();
        if (notif && acc) {
            askedStep = 0;
            boolean on = prefs.getBoolean(LockBarService.PREF_BAR_ENABLED, true);
            hero.setBackground(Ui.rounded(ui.heroOn, ui.dp(36)));
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            ImageView badge = new ImageView(this);
            badge.setImageResource(on ? R.drawable.ic_check : R.drawable.ic_pause);
            badge.setImageTintList(ColorStateList.valueOf(ui.heroOn));
            badge.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            badge.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(ui.heroOnText);
            badge.setBackground(circle);
            row.addView(badge, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
            LinearLayout texts = ui.column();
            TextView t = ui.label(on ? "SlimMediaPlayer is active" : "SlimMediaPlayer is off", ui.heroOnText, 20);
            t.setTypeface(Ui.MEDIUM);
            texts.addView(t);
            TextView s = ui.label(on ? "Play something and lock your phone."
                    : "Turn on the lock-screen player below.", ui.heroOnText, 14);
            s.setAlpha(0.85f);
            s.setPadding(0, ui.dp(2), 0, 0);
            texts.addView(s);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tl.leftMargin = ui.dp(16);
            row.addView(texts, tl);
            hero.addView(row);
            return;
        }

        hero.setBackground(Ui.rounded(ui.heroSetup, ui.dp(36)));
        final int step = notif ? 2 : 1;
        if (askedStep != 0 && askedStep != step) askedStep = 0;
        boolean blocked = restrictedByAppOp() || askedStep == step;
        if (!notif && !acc) {
            TextView n = ui.label("Step " + step + " of 2", ui.heroSetupText, 13);
            n.setTypeface(Ui.MEDIUM);
            n.setAlpha(0.8f);
            n.setPadding(0, 0, 0, ui.dp(6));
            hero.addView(n);
        }
        TextView t = ui.label(step == 1 ? "Allow notification access" : "Turn on the accessibility service",
                ui.heroSetupText, 22);
        t.setTypeface(Ui.MEDIUM);
        hero.addView(t);
        TextView d = ui.label(step == 1 ? "Lets SlimMediaPlayer see what's playing and control it."
                : "Lets SlimMediaPlayer draw the player on the lock screen. It reads the lock screen's "
                + "layout, never your notifications or apps.", ui.heroSetupText, 14);
        d.setAlpha(0.85f);
        d.setPadding(0, ui.dp(6), 0, 0);
        hero.addView(d);
        String action = step == 1 ? Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                : Settings.ACTION_ACCESSIBILITY_SETTINGS;
        hero.addView(ui.button(step == 1 ? "Open notification access" : "Open accessibility settings", true,
                v -> {
                    askedStep = step;
                    open(new Intent(action));
                }), Ui.fullWidth(ui.dp(18)));
        if (blocked) {
            TextView h = ui.label("Android blocked this? Open App info, tap ⋮ (top right), then "
                    + "'Allow restricted settings', and try again.", ui.heroSetupText, 14);
            h.setPadding(0, ui.dp(16), 0, 0);
            hero.addView(h);
            hero.addView(ui.button("Open App info", false, v -> open(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())))),
                    Ui.fullWidth(ui.dp(12)));
        }
    }

    /** True only when the restricted-settings app-op is readable and not allowed. */
    private boolean restrictedByAppOp() {
        try {
            AppOpsManager ops = getSystemService(AppOpsManager.class);
            int mode = ops.unsafeCheckOpNoThrow("android:access_restricted_settings",
                    Process.myUid(), getPackageName());
            Log.i(LockBarService.TAG, "ui: restricted-settings app-op mode=" + mode);
            return mode != AppOpsManager.MODE_ALLOWED;
        } catch (Exception e) {
            Log.i(LockBarService.TAG, "ui: restricted-settings app-op unreadable (" + e.getClass().getSimpleName() + ")");
            return false;
        }
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            Toast.makeText(this, "Couldn't open that settings screen", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------ double-tap widget

    private void addWidget() {
        boolean ok = false;
        try {
            AppWidgetManager awm = getSystemService(AppWidgetManager.class);
            if (awm != null && awm.isRequestPinAppWidgetSupported()) {
                ok = awm.requestPinAppWidget(new ComponentName(this, SleepWidget.class), null, null);
            }
        } catch (RuntimeException ignored) { }
        if (!ok) {
            Toast.makeText(this, "Long-press your home screen > Widgets > SlimMediaPlayer",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------ updates

    private final Updater.Listener updateListener = new Updater.Listener() {
        @Override public void onState(Updater.State s) {
            updState = s;
            updTitle.setText("Build " + installedCode());
            switch (s) {
                case CHECKING: setUpdate("Checking…", "Check", false, false, null); break;
                case UP_TO_DATE: setUpdate("Up to date", "Check", false, true, v -> checkForUpdates()); break;
                case DOWNLOADING: setUpdate("Downloading…", "Install", true, false, null); break;
                case CONFIRM: setUpdate("Confirm the install prompt", "Install", true, false, null); break;
                case INSTALL_FAILED: setUpdate("Couldn't update. Try again.", "Check", false, true,
                        v -> checkForUpdates()); break;
                default: setUpdate("Couldn't check. Try again.", "Check", false, true, v -> checkForUpdates());
            }
        }
        @Override public void onAvailable(long latest, String apkUrl) {
            updState = null;
            updTitle.setText("Build " + latest + " available");
            setUpdate("You have build " + installedCode(), "Install", true, true, v -> installUpdate(apkUrl));
        }
    };

    private void setUpdate(String summary, String button, boolean filled, boolean enabled, View.OnClickListener l) {
        updSummary.setText(summary);
        updButton.setText(button);
        ui.restyle(updButton, filled);
        updButton.setEnabled(enabled);
        updButton.setAlpha(enabled ? 1f : 0.5f);
        updButton.setOnClickListener(l);
        if (l == null) updButton.setClickable(false);
    }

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
            updSummary.setText("Allow installs for SlimMediaPlayer, then tap Install again.");
            open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        Updater.install(this, apkUrl, updateListener);
    }
}
