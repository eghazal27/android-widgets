package com.elias.lockbar;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Self-update from the "lockbar-latest" GitHub release (published by CI).
 * The release notes carry "versionCode=N"; the APK asset is lockbar.apk.
 * Installs through PackageInstaller, so Android shows its own confirm dialog.
 */
final class Updater {

    private static final String RELEASE_API =
            "https://api.github.com/repos/eghazal27/android-widgets/releases/tags/lockbar-latest";

    /** What the app screen shows; raw error text goes to the EventLog only. */
    enum State { CHECKING, UP_TO_DATE, CHECK_FAILED, DOWNLOADING, CONFIRM, INSTALL_FAILED }

    interface Listener {
        void onState(State state);
        /** latest > installed: url of the APK to install. */
        void onAvailable(long latestCode, String apkUrl);
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private Updater() { }

    static void check(Context ctx, long installedCode, Listener l) {
        l.onState(State.CHECKING);
        new Thread(() -> {
            try {
                String json = new String(get(RELEASE_API, "application/vnd.github+json"),
                        StandardCharsets.UTF_8);
                Matcher code = Pattern.compile("versionCode=(\\d+)").matcher(json);
                Matcher url = Pattern.compile(
                        "\"browser_download_url\"\\s*:\\s*\"([^\"]+lockbar\\.apk)\"").matcher(json);
                if (!code.find() || !url.find()) {
                    EventLog.add(ctx.getApplicationContext(), "update check: no versionCode / apk in the release");
                    post(() -> l.onState(State.CHECK_FAILED));
                    return;
                }
                long latest = Long.parseLong(code.group(1));
                String apk = url.group(1);
                post(() -> {
                    if (latest > installedCode) l.onAvailable(latest, apk);
                    else l.onState(State.UP_TO_DATE);
                });
            } catch (Exception e) {
                EventLog.add(ctx.getApplicationContext(), "update check failed: " + e);
                post(() -> l.onState(State.CHECK_FAILED));
            }
        }, "lockbar-update-check").start();
    }

    static void install(Context ctx, String apkUrl, Listener l) {
        Context app = ctx.getApplicationContext();
        l.onState(State.DOWNLOADING);
        new Thread(() -> {
            try {
                byte[] apk = get(apkUrl, "application/octet-stream");
                post(() -> l.onState(State.CONFIRM));

                PackageInstaller pi = app.getPackageManager().getPackageInstaller();
                PackageInstaller.SessionParams params =
                        new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
                params.setAppPackageName(app.getPackageName());
                int id = pi.createSession(params);
                try (PackageInstaller.Session session = pi.openSession(id)) {
                    try (OutputStream out = session.openWrite("lockbar.apk", 0, apk.length)) {
                        out.write(apk);
                        session.fsync(out);
                    }
                    Intent done = new Intent(app, InstallResult.class);
                    PendingIntent pending = PendingIntent.getBroadcast(app, id, done,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_MUTABLE);
                    session.commit(pending.getIntentSender());
                }
                EventLog.add(app, "update downloaded (" + apk.length / 1024 + " KB), installing");
            } catch (Exception e) {
                EventLog.add(app, "ERROR update failed: " + e);
                post(() -> l.onState(State.INSTALL_FAILED));
            }
        }, "lockbar-update-install").start();
    }

    private static byte[] get(String url, String accept) throws Exception {
        // Follows the GitHub -> objects.githubusercontent.com redirect manually (both https).
        for (int hop = 0; hop < 5; hop++) {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Accept", accept);
            c.setRequestProperty("User-Agent", "SlimMediaPlayer-updater");
            int status = c.getResponseCode();
            if (status >= 300 && status < 400) {
                String next = c.getHeaderField("Location");
                c.disconnect();
                if (next == null) throw new Exception("redirect without location");
                url = next;
                continue;
            }
            if (status != 200) {
                c.disconnect();
                throw new Exception("HTTP " + status);
            }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[16384];
                int n;
                while ((n = in.read(b)) > 0) buf.write(b, 0, n);
                return buf.toByteArray();
            } finally {
                c.disconnect();
            }
        }
        throw new Exception("too many redirects");
    }

    private static void post(Runnable r) {
        MAIN.post(r);
    }

    /** Receives the install outcome; launches Android's confirm dialog when it asks for one. */
    public static final class InstallResult extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(confirm);
                }
            } else if (status == PackageInstaller.STATUS_SUCCESS) {
                EventLog.add(context, "update installed");
            } else {
                EventLog.add(context, "ERROR update not installed (" + status + "): "
                        + intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
            }
        }
    }
}
