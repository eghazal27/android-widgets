package com.elias.lockbar;

import android.app.Activity;
import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.os.Bundle;

/**
 * Transparent helper for a tap on the nav row while the phone is still locked: asks the system
 * to dismiss the keyguard (PIN / fingerprint), then opens the navigation app.
 */
public class UnlockActivity extends Activity {
    static final String EXTRA_PI = "pi";
    static final String EXTRA_PKG = "pkg";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setShowWhenLocked(true);
        KeyguardManager km = getSystemService(KeyguardManager.class);
        if (km == null || !km.isKeyguardLocked()) { open(); return; }
        km.requestDismissKeyguard(this, new KeyguardManager.KeyguardDismissCallback() {
            @Override public void onDismissSucceeded() { open(); }
            @Override public void onDismissCancelled() { finish(); }
            @Override public void onDismissError() { finish(); }
        });
    }

    private void open() {
        PendingIntent pi = getIntent().getParcelableExtra(EXTRA_PI, PendingIntent.class);
        String pkg = getIntent().getStringExtra(EXTRA_PKG);
        boolean ok = NavLauncher.launch(this, pi, pkg);
        EventLog.add(this, "nav: unlock -> " + (ok ? "opened" : "failed"));
        finish();
    }
}
