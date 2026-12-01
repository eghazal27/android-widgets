package com.elias.lockbar;

import android.app.Activity;
import android.os.Bundle;

/** No UI: the "Sleep" shortcut / launcher icon (for Quick Tap > Open app). */
public class SleepActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String why = getIntent() != null && getIntent().getComponent() != null
                && getIntent().getComponent().getClassName().endsWith("SleepIcon") ? "icon" : "shortcut";
        Sleep.now(this, why);
        finish();
    }
}
