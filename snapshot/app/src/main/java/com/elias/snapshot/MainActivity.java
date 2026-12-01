package com.elias.snapshot;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

/** Setup steps, the four trigger toggles, "Check for updates" and the event log. */
public class MainActivity extends Activity {
    private TextView status, log, updateStatus;
    private Button updateBtn;
    private SharedPreferences prefs;

    static void openSetup(Context ctx) {
        ctx.startActivity(new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences(SnapService.PREFS, MODE_PRIVATE);
        int pad = (int) (16 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad * 3, pad, pad);

        TextView title = new TextView(this);
        title.setText("Snapshot");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        status = new TextView(this);
        status.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(status);

        Button a11y = new Button(this);
        a11y.setText("1. Enable accessibility service");
        a11y.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(a11y);
        Button restricted = new Button(this);
        restricted.setText("   (blocked? App info > Allow restricted settings)");
        restricted.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.parse("package:" + getPackageName()))));
        root.addView(restricted);
        Button notif = new Button(this);
        notif.setText("2. Allow notifications");
        notif.setOnClickListener(v -> requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1));
        root.addView(notif);

        root.addView(toggle("Floating button", SnapService.PREF_BUTTON, true));
        root.addView(toggle("Notification with Capture action", SnapService.PREF_NOTIF, true));
        root.addView(toggle("Shake to capture", SnapService.PREF_SHAKE, false));
        TextView tile = new TextView(this);
        tile.setText("Quick-settings tile: edit your Quick Settings and add \"Snapshot\".");
        tile.setPadding(0, pad / 2, 0, pad / 2);
        root.addView(tile);

        updateBtn = new Button(this);
        updateBtn.setText("Check for updates");
        updateStatus = new TextView(this);
        updateBtn.setOnClickListener(v -> Updater.check(this, installedCode(), listener));
        root.addView(updateBtn);
        root.addView(updateStatus);

        LinearLayout row = new LinearLayout(this);
        Button refresh = new Button(this);
        refresh.setText("Refresh log");
        refresh.setOnClickListener(v -> refresh());
        Button clear = new Button(this);
        clear.setText("Clear log");
        clear.setOnClickListener(v -> { EventLog.clear(this); refresh(); });
        row.addView(refresh);
        row.addView(clear);
        root.addView(row);

        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        root.addView(log);

        ScrollView sv = new ScrollView(this);
        sv.addView(root);
        setContentView(sv);
    }

    private final Updater.Listener listener = new Updater.Listener() {
        @Override public void onStatus(String m) { updateStatus.setText(m); }
        @Override public void onAvailable(long code, String url) {
            updateStatus.setText("Build " + code + " available.");
            updateBtn.setText("Install build " + code);
            updateBtn.setOnClickListener(v -> Updater.install(MainActivity.this, url, listener));
        }
    };

    private long installedCode() {
        try { return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode(); }
        catch (PackageManager.NameNotFoundException e) { return 0; }
    }

    private View toggle(String label, String key, boolean def) {
        Switch s = new Switch(this);
        s.setText(label);
        s.setChecked(prefs.getBoolean(key, def));
        s.setOnCheckedChangeListener((v, on) -> {
            prefs.edit().putBoolean(key, on).commit();
            EventLog.add(this, "setting: " + key + "=" + on);
            if (SnapService.instance != null) SnapService.instance.applySettings();
        });
        return s;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void refresh() {
        boolean svc = SnapService.instance != null;
        boolean notif = checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        status.setText("Accessibility service: " + (svc ? "ON" : "OFF - enable it (step 1)")
                + "\nNotifications: " + (notif ? "allowed" : "not allowed (step 2)")
                + "\nBuild " + installedCode()
                + "\nScreenshots go to Pictures/Snapshot/<app>/");
        log.setText(EventLog.read(this));
    }
}
