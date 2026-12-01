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
 * Two formats (see parse()): Live Update (promoted, ProgressStyle) and plain (Maps' "Live updates" off).
 * Nothing is dropped when parsing fails: the title alone still shows. Logs carry field flags only.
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
    /** "clock" (time read from the notification), "dur" (post time + remaining duration) or "none". */
    final String etaHow;
    final String bigText;
    final boolean promoted;
    /** Remaining duration in minutes (-1 unknown) and remaining distance (plain format), not shown. */
    final int durationMin;
    final String remaining;

    private NavState(android.content.Context ctx, StatusBarNotification sbn, Notification n, Bundle x) {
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
        String exHow = "none";
        for (Notification.Action ac : actions) {
            if (ac == null || ac.actionIntent == null) continue;
            if (hasInputs(ac)) continue; // reply-style actions are never "exit"
            CharSequence t = ac.title;
            if (t != null && EXIT.matcher(t).find()) { ex = ac.actionIntent; exHow = "title"; break; }
        }
        if (ex == null) {
            for (Notification.Action ac : actions) {
                if (ac != null && ac.actionIntent != null
                        && ac.getSemanticAction() == Notification.Action.SEMANTIC_ACTION_DELETE
                        && !hasInputs(ac)) {
                    ex = ac.actionIntent; exHow = "semantic"; break;
                }
            }
        }
        if (ex == null && actions.length == 1 && actions[0] != null && actions[0].actionIntent != null
                && !hasInputs(actions[0])) {
            ex = actions[0].actionIntent;
            exHow = "single";
        }
        exitIntent = ex;
        exitHow = exHow;

        bigText = str(x, Notification.EXTRA_BIG_TEXT);
        promoted = (n.flags & FLAG_PROMOTED_ONGOING) != 0;
        Parsed pr = parse(title, text, bigText, subText);
        String d = pr.distance;
        if (d == null && shortText != null) d = shortText;
        String ins = pr.instruction;
        if (ins == null && d == null) ins = title != null ? title : text; // unparseable: show something
        distance = d;
        instruction = ins;
        durationMin = pr.durationMin;
        remaining = pr.remaining;
        String e = pr.clock;
        String how = e != null ? "clock" : "none";
        if (e == null && pr.durationMin >= 0) {
            long base = postTime > 0 ? postTime : System.currentTimeMillis();
            long at = base + pr.durationMin * 60_000L;
            try {
                e = ctx != null ? android.text.format.DateFormat.getTimeFormat(ctx).format(new java.util.Date(at))
                        : new java.text.SimpleDateFormat("HH:mm", java.util.Locale.ROOT).format(new java.util.Date(at));
                how = "dur";
            } catch (RuntimeException ignored) { }
        }
        eta = e;
        etaHow = how;
    }

    /** Result of {@link #parse}; pure Java so it can be checked off-device. */
    static final class Parsed {
        String distance, instruction, clock, remaining;
        int durationMin = -1;
    }

    private static final int OTHER = 0, DIST = 1, DUR = 2, CLOCK = 3, SKIP = 4;
    /** Bullet separators Maps / Waze / SystemUI use between title parts. */
    private static final Pattern SPLIT = Pattern.compile("\\s*[\u00B7\u2022\u2027\u2219\u22C5]\\s*");
    private static final Pattern DIST_RX = Pattern.compile(
            "\\d+(?:[.,]\\d+)?\\s?(?:km|mi|m|ft|yd|\u0643\u0645|\u0645|\u0645\u064A\u0644|\u0642\u062F\u0645)(?!\\p{L})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern HOURS = Pattern.compile(
            "(\\d+)\\s?(?:hours?|hrs?|h|heures?|std|horas?|ore?|\u0633\u0627\u0639\u0627\u062A|\u0633\u0627\u0639\u0629|\u0633)(?!\\p{L})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern MINUTES = Pattern.compile(
            "(\\d+)\\s?(?:minutes?|mins?|mn|min\\.?|\u062F\u0642\u0627\u0626\u0642|\u062F\u0642\u064A\u0642\u0629|\u062F)(?!\\p{L})",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern SKIP_RX = Pattern.compile(
            "now|maintenant|\u0627\u0644\u0622\u0646|ahora|jetzt", Pattern.CASE_INSENSITIVE);

    /**
     * Both Maps formats. Live Update: title "500 m · Turn left onto X", text "Arrive 7:36 AM" (+ ProgressStyle).
     * Plain (Live updates off): title "0 m · 1 hr 2 min · 32 km", text "toward X". Every part is classified as
     * distance / duration / clock time / other; first distance = to the next turn, a later one = remaining.
     */
    static Parsed parse(String title, String text, String bigText, String subText) {
        Parsed r = new Parsed();
        String[] fields = { title, subText, text, bigText };
        String[] other = new String[fields.length];
        int remField = -1;
        for (int f = 0; f < fields.length; f++) {
            String v = fields[f];
            if (v == null) continue;
            StringBuilder ob = new StringBuilder();
            for (String raw : SPLIT.split(v)) {
                String part = raw.replace("\u2026", "").trim();
                if (part.isEmpty()) continue;
                String norm = digits(part);
                int k = classify(norm);
                if (k == DIST) {
                    if (r.distance == null && f == 0) r.distance = part;
                    else if (r.remaining == null) { r.remaining = part; remField = f; }
                } else if (k == DUR) {
                    if (r.durationMin < 0) r.durationMin = minutes(norm);
                } else if (k == CLOCK) {
                    if (r.clock == null) {
                        Matcher m = ETA.matcher(norm);
                        if (m.find()) r.clock = m.group(1);
                    }
                } else if (k == OTHER) {
                    if (ob.length() > 0) ob.append(SEP);
                    ob.append(part);
                }
            }
            other[f] = ob.length() > 0 ? ob.toString() : null;
        }
        // Title's own words (live format) first; then text / big text (plain format: "toward X"); then subText.
        r.instruction = other[0] != null ? other[0] : other[2] != null ? other[2] : other[3] != null ? other[3] : other[1];
        // No distance in the title (Waze-like "Turn left" + text "in 300 m"): a distance in the text is the next turn's.
        if (r.distance == null && r.remaining != null && remField >= 2) { r.distance = r.remaining; r.remaining = null; }
        return r;
    }

    private static int classify(String p) {
        if (SKIP_RX.matcher(p).matches()) return SKIP;
        Matcher d = DIST_RX.matcher(p);
        if (p.indexOf(':') < 0 && d.find() && letters(d.replaceAll("")) <= 4) return DIST;
        Matcher c = ETA.matcher(p);
        if (c.find() && letters(c.replaceAll("")) <= 12) return CLOCK;
        boolean h = HOURS.matcher(p).find(), mi = MINUTES.matcher(p).find();
        if ((h || mi) && letters(MINUTES.matcher(HOURS.matcher(p).replaceAll("")).replaceAll("")) <= 5) return DUR;
        return OTHER;
    }

    private static int minutes(String p) {
        int t = 0;
        Matcher h = HOURS.matcher(p);
        if (h.find()) t += 60 * Integer.parseInt(h.group(1));
        Matcher m = MINUTES.matcher(p);
        if (m.find()) t += Integer.parseInt(m.group(1));
        return t;
    }

    private static int letters(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) n++;
        return n;
    }

    /** Arabic-Indic / Eastern Arabic-Indic digits to ASCII (for parsing only). */
    private static String digits(String s) {
        StringBuilder b = null;
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            char o = ch >= '\u0660' && ch <= '\u0669' ? (char) ('0' + ch - '\u0660')
                    : ch >= '\u06F0' && ch <= '\u06F9' ? (char) ('0' + ch - '\u06F0') : ch;
            if (o != ch && b == null) b = new StringBuilder(s);
            if (b != null) b.setCharAt(i, o);
        }
        return b == null ? s : b.toString();
    }

    /** Null unless this is an ongoing navigation notification. Caller already checked the package. */
    static NavState from(android.content.Context ctx, StatusBarNotification sbn) {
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
            return new NavState(ctx, sbn, n, x);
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
        // "live" = promoted Live Update or ProgressStyle segments; "plain" = Maps with Live updates off.
        StringBuilder sb = new StringBuilder(source()).append(' ')
                .append(promoted || segLen != null ? "live" : "plain").append(';');
        if (title != null) sb.append(" title");
        if (text != null) sb.append(" text");
        if (arrow != null) sb.append(" arrow");
        if (max > 0) sb.append(" progress=").append(progress).append('/').append(max);
        if (segLen != null) sb.append(" segments=").append(segLen.length);
        if (pointPos != null) sb.append(" points=").append(pointPos.length);
        sb.append(" dist=").append(distance != null ? "yes" : "no");
        sb.append(" eta=").append(eta != null ? "yes" : "no");
        sb.append(" instr=").append(instruction != null ? "yes" : "no");
        sb.append(" etafrom=").append(etaHow);
        sb.append(" dur=").append(durationMin >= 0 ? "yes" : "no");
        sb.append(" rem=").append(remaining != null ? "yes" : "no");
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
