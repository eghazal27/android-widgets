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
    private static final String EXTRA_POINTS = "android.progressPoints";
    private static final String SEP = " · ";
    private static final Pattern ETA = Pattern.compile("(\\d{1,2}[:.]\\d{2})(\\s?[AP]M)?");
    /**
     * Titles of Maps' / Waze's "Exit navigation" action in the languages the owner uses (and a few
     * more). Matched case-insensitively; the title itself is never logged.
     */
    private static final Pattern EXIT = Pattern.compile(
            "\\b(exit|stop|end|quit|close|quitter|arr\u00EAter|terminer|fermer|salir|terminar|detener"
            + "|beenden|stoppen|esci|termina|sair|encerrar)\\b"
            + "|\u0625\u0646\u0647\u0627\u0621|\u0627\u0646\u0647\u0627\u0621|\u0625\u064A\u0642\u0627\u0641"
            + "|\u0627\u064A\u0642\u0627\u0641|\u062E\u0631\u0648\u062C",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE); // ICU regex: \\b is Unicode-aware already; UNICODE_CHARACTER_CLASS throws on Android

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
    /** The notification's actions (may be empty), and the one that ends navigation (null if none found). */
    final Notification.Action[] actions;
    final PendingIntent exitIntent;
    /** How exitIntent was found: "title", "semantic", "single" or "none" (for logs; never the title). */
    final String exitHow;
    /** ProgressStyle (API 36) traffic segments / points: lengths, positions and colours; null if none. */
    final int[] segLen;
    final int[] segColor;
    final int[] pointPos;
    final int[] pointColor;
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
        }
        // ProgressStyle bundles (Notification.ProgressStyle.Segment/Point.toBundle):
        // "length" / "position", "colorInt", "id". Segments define max; they win over EXTRA_PROGRESS_MAX.
        int[][] seg = bundles(x, EXTRA_SEGMENTS, "length");
        int[][] pts = bundles(x, EXTRA_POINTS, "position");
        if (seg != null) {
            int sum = 0;
            for (int l : seg[0]) sum += l;
            if (sum > 0) {
                m = sum;
                try { p = x.getInt(Notification.EXTRA_PROGRESS, 0); } catch (RuntimeException ignored) { }
            } else {
                seg = null;
            }
        }
        segLen = seg == null ? null : seg[0];
        segColor = seg == null ? null : seg[1];
        pointPos = pts == null ? null : pts[0];
        pointColor = pts == null ? null : pts[1];
        if (m > 0) p = Math.max(0, Math.min(p, m)); else p = 0;
        progress = p;
        max = m;
        contentIntent = n.contentIntent;
        actions = n.actions != null ? n.actions.clone() : new Notification.Action[0];
        PendingIntent ex = null;
        String how = "none";
        for (Notification.Action ac : actions) {
            if (ac == null || ac.actionIntent == null) continue;
            if (hasInputs(ac)) continue; // reply-style actions are never "exit"
            CharSequence t = ac.title;
            if (t != null && EXIT.matcher(t).find()) { ex = ac.actionIntent; how = "title"; break; }
        }
        if (ex == null) {
            for (Notification.Action ac : actions) {
                if (ac != null && ac.actionIntent != null
                        && ac.getSemanticAction() == Notification.Action.SEMANTIC_ACTION_DELETE
                        && !hasInputs(ac)) {
                    ex = ac.actionIntent; how = "semantic"; break;
                }
            }
        }
        if (ex == null && actions.length == 1 && actions[0] != null && actions[0].actionIntent != null
                && !hasInputs(actions[0])) {
            ex = actions[0].actionIntent;
            how = "single";
        }
        exitIntent = ex;
        exitHow = how;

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

    private static boolean hasInputs(Notification.Action a) {
        android.app.RemoteInput[] ri = a.getRemoteInputs();
        return ri != null && ri.length > 0;
    }

    /** {values, colours} from a list of ProgressStyle bundles, or null. */
    private static int[][] bundles(Bundle x, String key, String valueKey) {
        if (x == null) return null;
        try {
            ArrayList<Bundle> list = x.getParcelableArrayList(key, Bundle.class);
            if (list == null || list.isEmpty()) return null;
            int n = Math.min(list.size(), 64);
            int[] v = new int[n], c = new int[n];
            for (int i = 0; i < n; i++) {
                Bundle b = list.get(i);
                if (b == null) continue;
                v[i] = Math.max(0, b.getInt(valueKey, 0));
                c[i] = b.getInt("colorInt", 0);
            }
            return new int[][] { v, c };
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
        if (segLen != null) sb.append(" segments=").append(segLen.length);
        if (pointPos != null) sb.append(" points=").append(pointPos.length);
        sb.append(" eta=").append(eta != null ? "yes" : "no");
        sb.append(" dist=").append(distance != null ? "yes" : "no");
        sb.append(" actions=").append(actions.length).append(" exit=").append(exitHow);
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
        if (!java.util.Arrays.equals(segLen, o.segLen) || !java.util.Arrays.equals(segColor, o.segColor)
                || !java.util.Arrays.equals(pointPos, o.pointPos)) sb.append("segments ");
        if ((exitIntent == null) != (o.exitIntent == null)) sb.append("exit ");
        return sb.toString().trim();
    }
}
