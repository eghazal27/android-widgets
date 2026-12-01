package com.elias.lockbar;

import android.app.PendingIntent;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProvider;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.widget.RemoteViews;

/**
 * Transparent, resizable home-screen widget: it *is* the empty space. Pixel Launcher delivers
 * the taps (as clicks); swipes, the shade gesture and long-press stay with the launcher.
 */
public class SleepWidget extends AppWidgetProvider {

    @Override
    public void onUpdate(Context context, AppWidgetManager mgr, int[] ids) {
        boolean outline = context.getSharedPreferences(LockBarService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(Sleep.PREF_OUTLINE, false);
        Intent i = new Intent(context, SleepReceiver.class).addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
        PendingIntent pi = PendingIntent.getBroadcast(context, 0, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        for (int id : ids) {
            RemoteViews rv = new RemoteViews(context.getPackageName(),
                    outline ? R.layout.sleep_widget_outline : R.layout.sleep_widget);
            rv.setOnClickPendingIntent(R.id.root, pi);
            mgr.updateAppWidget(id, rv);
        }
    }

    /** Re-renders every placed widget (after the outline toggle changed). */
    static void refreshAll(Context context) {
        AppWidgetManager mgr = AppWidgetManager.getInstance(context);
        int[] ids = mgr.getAppWidgetIds(new ComponentName(context, SleepWidget.class));
        if (ids != null && ids.length > 0) new SleepWidget().onUpdate(context, mgr, ids);
    }
}
