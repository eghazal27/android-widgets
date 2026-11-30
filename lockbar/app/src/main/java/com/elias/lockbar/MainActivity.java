package com.elias.lockbar;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.graphics.Typeface;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/** Setup screen: permission shortcuts, status, and the bar's vertical position. */
public class MainActivity extends Activity {

    private TextView status;
    private TextView yLabel;
    private TextView log;
    private SharedPreferences prefs;
    private final SharedPreferences.OnSharedPreferenceChangeListener logListener =
            (p, key) -> { if (EventLog.KEY.equals(key)) runOnUiThread(this::showLog); };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int pad = Math.round(20 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad * 3, pad, pad);

        status = new TextView(this);
        status.setTextSize(16);
        root.addView(status);

        root.addView(button("1. Grant notification access",
                new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)));
        root.addView(button("2. Turn on LockBar in Accessibility",
                new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(button("If blocked: App info > ⋮ > Allow restricted settings",
                new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName()))));

        prefs = getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE);
        yLabel = new TextView(this);
        yLabel.setPadding(0, pad, 0, 0);
        root.addView(yLabel);

        SeekBar y = new SeekBar(this);
        y.setMax(700);
        y.setProgress(prefs.getInt(LockBarService.KEY_Y_DP, LockBarService.DEFAULT_Y_DP));
        setYLabel(y.getProgress());
        y.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean fromUser) {
                setYLabel(v);
                prefs.edit().putInt(LockBarService.KEY_Y_DP, v).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar s) { }
            @Override public void onStopTrackingTouch(SeekBar s) { }
        });
        root.addView(y);

        TextView hint = new TextView(this);
        hint.setPadding(0, pad, 0, 0);
        hint.setText("Test: play something, lock the phone, wake it, tap pause on the slim bar. "
                + "Then repeat while casting. Come back here and read the log: "
                + "'TAP ... locked=true' means touches work on the lock screen.");
        root.addView(hint);

        Button clear = new Button(this);
        clear.setText("Clear log");
        clear.setAllCaps(false);
        clear.setOnClickListener(v -> EventLog.clear(this));
        root.addView(clear);

        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(12);
        log.setTextIsSelectable(true);
        root.addView(log);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        String pkg = getPackageName();
        String listeners = Settings.Secure.getString(getContentResolver(),
                "enabled_notification_listeners");
        String a11y = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        boolean notif = listeners != null && listeners.contains(pkg);
        boolean acc = a11y != null && a11y.contains(pkg);
        status.setText("Notification access: " + (notif ? "ON" : "off")
                + "\nAccessibility service: " + (acc ? "ON" : "off"));
        prefs.registerOnSharedPreferenceChangeListener(logListener);
        showLog();
    }

    @Override
    protected void onPause() {
        prefs.unregisterOnSharedPreferenceChangeListener(logListener);
        super.onPause();
    }

    private void showLog() {
        log.setText(EventLog.read(this));
    }

    private Button button(String label, Intent intent) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(v -> startActivity(intent));
        return b;
    }

    private void setYLabel(int v) {
        yLabel.setText("Bar position from top: " + v + " dp");
    }
}
