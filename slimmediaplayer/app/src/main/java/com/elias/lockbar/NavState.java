package com.elias.lockbar;

import android.app.Notification;
import android.app.PendingIntent;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Parcelable;
import android.service.notification.StatusBarNotification;

import java.util.ArrayList;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Immutable snapshot of a navigation notification (Google Maps / Waze), see specs/nav-pill.md.
 * Only ever built from a notification whose package already passed MediaListener's allow-list.
 * Parsing is deliberately dumb (locale-proof): title split on the first " · ", first time-like
 * token of the text as ETA. Nothing is dropped when parsing fails: the title alone still shows.
 */
final class NavState {
    /** Notification.FLAG_PROMOTED_ONGOING (API 36), as a literal so older SDK stubs compile. */
    private static final int FLAG_PROMOTED_ONGOING = 0x00040000;
    private static final String EXTRA_SHORT_CRITICAL = "android.shortCriticalText";
    private static final String EXTRA_SEGMENTS = "android.progressSegments";
    private static final String SEP = " · ";
    private static final Pattern ETA = Pattern.compile("(\\d{1,2}[:.]\\d{2})(\\s?[AP]M)?");

    final String pkg;
    final String key;
    final long postTime;
    final String title;
    final String text;
    final String subText;
    final String shortText;
    final Icon arrow;
    final int progress;
    final int max;
    final PendingIntent contentIntent;
    // Derived for display.
    final String distance;
    final String instruction;
    final String eta;

    private NavState(StatusBarNotification sbn, Notification n, Bundle x) {
        pkg = sbn.getPackageName();
        key = sbn.getKey();
        postTime = sbn.getPostTime();
        title = str(x, Notification.EXTRA_TITLE);
        text = str(x, Notification.EXTRA_TEXT);
        subText = str(x, Notification.EXTRA_SUB_TEXT);
        shortText = str(x, EXTRA_SHORT_CRITICAL);
        Icon a = null;
        try { a = n.getLargeIcon(); } catch (RuntimeException ignored) { }
        if (a == null && x != null) {
            try { a = x.getParcelable(Notification.EXTRA_PICTURE_ICON, Icon.class); } catch (RuntimeException ignored) { }
        }
        arrow = a;
        int p = 0, m = 0;
        if (x != null) {
            try {
                p = x.getInt(Notification.EXTRA_PROGRESS, 0);
                m = x.getInt(Notification.EXTRA_PROGRESS_MAX, 0);
            } catch (RuntimeException ignored) { }
            if (m <= 0) {
                // ProgressStyle (API 36): segments with a "length" each, position in "android.progress".
                try {
                    ArrayList<Bundle> segs = x.getParcelableArrayList(EXTRA_SEGMENTS, Bundle.class);
                    if (segs != null) {
                        int sum = 0;
                        for (Bundle b : segs) if (b != null) sum += Math.max(0, b.getInt("length", 0));
                        if (sum > 0) { m = sum; p = x.getInt(Notification.EXTRA_PROGRESS, 0); }
                    }
                } catch (RuntimeException ignored) { }
            }
        }
        if (m > 0) p = Math.max(0, Math.min(p, m)); else p = 0;
        progress = p;
        max = m;
        contentIntent = n.contentIntent;

        String d = null, ins = title;
        if (title != null) {
            int i = title.indexOf(SEP);
            if (i > 0) {
                String l = title.substring(0, i).trim();
                String r = title.substring(i + SEP.length()).trim();
                if (!l.isEmpty() && !r.isEmpty()) { d = l; ins = r; }
            }
        }
        if (d == null && shortText != null) d = shortText;
        if (ins == null) ins = text; // no title at all: show the text rather than nothing
        distance = d;
        instruction = ins;
        String e = null;
        if (text != null) {
            Matcher mt = ETA.matcher(text);
            if (mt.find()) e = mt.group(1);
        }
        eta = e;
    }

    /** Null unless this is an ongoing navigation notification. Caller already checked the package. */
    static NavState from(StatusBarNotification sbn) {
        try {
            Notification n = sbn.getNotification();
            if (n == null) return null;
            boolean ongoing = sbn.isOngoing() || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0;
            if (!ongoing) return null;
            Bundle x = n.extras;
            // Ongoing + progress alone also matches offline-map downloads: require the navigation
            // category or a promoted Live Update (FLAG_PROMOTED_ONGOING, API 36).
            boolean nav = Notification.CATEGORY_NAVIGATION.equals(n.category)
                    || (n.flags & FLAG_PROMOTED_ONGOING) != 0;
            if (!nav) return null;
            return new NavState(sbn, n, x);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Bundle x, String k) {
        if (x == null) return null;
        try {
            CharSequence cs = x.getCharSequence(k);
            if (cs == null) return null;
            String s = cs.toString().trim();
            return s.isEmpty() ? null : s;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** "maps", "waze" or the package (debug self-test): never notification content. */
    String source() {
        if ("com.google.android.apps.maps".equals(pkg)) return "maps";
        if ("com.waze".equals(pkg)) return "waze";
        return "self";
    }

    /** Field names / flags only, for "nav: on (...)". Never the text itself. */
    String describe() {
        StringBuilder sb = new StringBuilder(source()).append(';');
        if (title != null) sb.append(" title");
        if (text != null) sb.append(" text");
        if (arrow != null) sb.append(" arrow");
        if (max > 0) sb.append(" progress=").append(progress).append('/').append(max);
        sb.append(" eta=").append(eta != null ? "yes" : "no");
        sb.append(" dist=").append(distance != null ? "yes" : "no");
        return sb.toString();
    }

    /** Names of the fields that differ from {@code o} (no content). */
    String changedFields(NavState o) {
        StringBuilder sb = new StringBuilder();
        if (o == null) return "all";
        if (!Objects.equals(distance, o.distance)) sb.append("dist ");
        if (!Objects.equals(instruction, o.instruction)) sb.append("instruction ");
        if (!Objects.equals(eta, o.eta)) sb.append("eta ");
        if (progress != o.progress || max != o.max) sb.append("progress ");
        if ((arrow == null) != (o.arrow == null)) sb.append("arrow ");
        return sb.toString().trim();
    }
}
