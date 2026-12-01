package com.elias.snapshot;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.Manifest;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** About, test instructions and the on-device event log (moved here from the main screen). */
public class DiagnosticsActivity extends Activity {

    private Ui ui;
    private SharedPreferences prefs;
    private TextView perms;
    private TextView flags;
    private TextView log;
    private final SharedPreferences.OnSharedPreferenceChangeListener prefListener = (p, key) ->
            runOnUiThread(() -> {
                if (key == null || EventLog.KEY.equals(key)) showLog();
                else showState();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(SnapService.PREFS, MODE_PRIVATE);
        ui = new Ui(this);
        LinearLayout col = ui.screen();

        // ---- Top bar: "←" (48 dp) + title
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(0, ui.dp(16), 0, ui.dp(16));
        TextView back = ui.label("←", ui.text, 24);
        back.setGravity(Gravity.CENTER);
        back.setContentDescription("Back");
        back.setClickable(true);
        back.setFocusable(true);
        back.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(ui.text, 0x22)), null,
                Ui.rounded(Color.WHITE, ui.dp(24))));
        back.setOnClickListener(v -> finish());
        top.addView(back, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        TextView title = ui.label("Diagnostics", ui.text, 24);
        title.setPadding(ui.dp(8), 0, 0, 0);
        top.addView(title);
        col.addView(top);

        // ---- About
        LinearLayout about = ui.card();
        about.addView(ui.title("About"));
        TextView ver = ui.label(versionLine(), ui.text, 14);
        ver.setPadding(0, ui.dp(8), 0, 0);
        about.addView(ver);
        perms = ui.label("", ui.text, 14);
        perms.setPadding(0, ui.dp(6), 0, 0);
        about.addView(perms);
        flags = ui.label("", ui.dim, 13);
        flags.setTypeface(Typeface.MONOSPACE);
        flags.setPadding(0, ui.dp(6), 0, 0);
        about.addView(flags);
        col.addView(about);

        // ---- How to test (collapsed)
        LinearLayout test = ui.card();
        test.setPadding(ui.dp(16), ui.dp(8), ui.dp(16), ui.dp(8));
        TextView how = ui.label("Open any app and tap the floating button (or pull down the shade and tap "
                + "Capture / the Snapshot tile). Then read the log here: 'capture: <trigger> app=<package> "
                + "label=<folder>' says what was in front, 'saved: Pictures/Snapshot/<folder>/<file> WxH <ms> ms' "
                + "where it went and how long it took, and 'capture failed: <reason>' why a capture didn't work "
                + "(SECURE_WINDOW = the app blocks screenshots). The log never holds what was on the screen.",
                ui.dim, 14);
        how.setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(12));
        test.addView(ui.expander("How to test", how));
        test.addView(how);
        col.addView(test);

        // ---- Event log
        LinearLayout logCard = ui.card();
        logCard.setLayoutTransition(null);
        logCard.addView(ui.title("Event log"));
        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.addView(ui.smallButton("Copy", false, v -> copy()), weighted(0));
        buttons.addView(ui.smallButton("Share", false, v -> share()), weighted(ui.dp(8)));
        buttons.addView(ui.smallButton("Clear", false, v -> { EventLog.clear(this); showLog(); }),
                weighted(ui.dp(8)));
        logCard.addView(buttons, Ui.fullWidth(ui.dp(12)));
        log = ui.label("", ui.text, 12);
        log.setTypeface(Typeface.MONOSPACE);
        log.setLineSpacing(ui.dp(2), 1f);
        log.setTextIsSelectable(true);
        log.setPadding(0, ui.dp(16), 0, 0);
        logCard.addView(log);
        col.addView(logCard);
    }

    private static LinearLayout.LayoutParams weighted(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = leftMargin;
        return lp;
    }

    @Override
    protected void onResume() {
        super.onResume();
        prefs.registerOnSharedPreferenceChangeListener(prefListener);
        showState();
        showLog();
    }

    @Override
    protected void onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(prefListener);
        super.onPause();
    }

    private long buildNumber() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    private String versionLine() {
        String name;
        try {
            name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            name = "?";
        }
        return getString(R.string.app_name) + " " + name + " (build " + buildNumber() + ") · Android "
                + Build.VERSION.RELEASE + " · " + Build.MODEL;
    }

    private void showState() {
        boolean notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        perms.setText("Accessibility " + (Ui.a11yOn(this) ? "✓" : "✗")
                + "   Service running " + (SnapService.instance != null ? "✓" : "✗")
                + "   Notifications " + (notif ? "✓" : "✗")
                + "\nScreenshots go to Pictures/Snapshot/"
                + (prefs.getBoolean(Saver.PREF_FOLDERS, true) ? "<app>/" : ""));
        flags.setText("button=" + onOff(SnapService.PREF_BUTTON, true)
                + " notif=" + onOff(SnapService.PREF_NOTIF, true)
                + " shake=" + onOff(SnapService.PREF_SHAKE, false)
                + " preview=" + onOff(SnapService.PREF_PREVIEW, true)
                + " folders=" + onOff(Saver.PREF_FOLDERS, true)
                + " format=" + (prefs.getInt(Saver.PREF_FORMAT, Saver.FORMAT_PNG) == Saver.FORMAT_JPEG
                        ? "jpeg" + prefs.getInt(Saver.PREF_QUALITY, 95) : "png")
                + " size=" + prefs.getInt(SnapService.PREF_BTN_SIZE, 44)
                + " alpha=" + prefs.getInt(SnapService.PREF_BTN_ALPHA, 60));
    }

    private String onOff(String key, boolean def) {
        return prefs.getBoolean(key, def) ? "on" : "off";
    }

    private void showLog() {
        log.setText(EventLog.read(this));
    }

    private void copy() {
        ClipboardManager cm = getSystemService(ClipboardManager.class);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Snapshot log", EventLog.read(this)));
        Toast.makeText(this, "Log copied", Toast.LENGTH_SHORT).show();
    }

    private void share() {
        String body = getString(R.string.app_name) + " build " + buildNumber() + ", Android "
                + Build.VERSION.RELEASE + ", " + Build.MODEL + "\n\n" + EventLog.read(this);
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, "Snapshot log");
        send.putExtra(Intent.EXTRA_TEXT, body);
        try {
            startActivity(Intent.createChooser(send, "Share log"));
        } catch (RuntimeException e) {
            Toast.makeText(this, "Nothing to share with", Toast.LENGTH_SHORT).show();
        }
    }
}
