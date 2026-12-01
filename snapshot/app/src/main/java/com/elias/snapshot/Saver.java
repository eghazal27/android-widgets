package com.elias.snapshot;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.MediaStore;

import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Writes a PNG to Pictures/Snapshot/<label>/ through MediaStore (own files: no storage permission). */
final class Saver {
    static final String PREF_LAST_URI = "last_uri";

    private Saver() { }

    static String sanitize(String label) {
        if (label == null) return "Other";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < label.length(); i++) {
            char c = label.charAt(i);
            if (c < 0x20 || c == 0x7f || "\\/:*?\"<>|".indexOf(c) >= 0) continue;
            sb.append(c);
        }
        String s = sb.toString().trim();
        if (s.length() > 40) s = s.substring(0, 40).trim();
        return s.isEmpty() ? "Other" : s;
    }

    /** Blocking; call off the main thread. Returns the new Uri or null. */
    static Uri save(Context ctx, Bitmap bmp, String label) {
        long t0 = SystemClock.uptimeMillis();
        String dir = "Pictures/Snapshot/" + sanitize(label);
        String name = "Snapshot_" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".png";
        ContentResolver cr = ctx.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Images.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
        v.put(MediaStore.Images.Media.RELATIVE_PATH, dir);
        v.put(MediaStore.Images.Media.IS_PENDING, 1);
        Uri uri = null;
        try {
            uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v);
            if (uri == null) throw new Exception("insert returned null");
            try (OutputStream out = cr.openOutputStream(uri)) {
                if (out == null || !bmp.compress(Bitmap.CompressFormat.PNG, 100, out)) throw new Exception("compress failed");
            }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Images.Media.IS_PENDING, 0);
            cr.update(uri, done, null, null);
            ctx.getSharedPreferences(SnapService.PREFS, Context.MODE_PRIVATE).edit()
                    .putString(PREF_LAST_URI, uri.toString()).apply();
            EventLog.add(ctx, "saved: " + dir + "/" + name + " " + bmp.getWidth() + "x" + bmp.getHeight()
                    + " " + (SystemClock.uptimeMillis() - t0) + " ms");
            return uri;
        } catch (Exception e) {
            EventLog.add(ctx, "capture failed: SAVE " + e.getClass().getSimpleName() + " " + e.getMessage());
            if (uri != null) try { cr.delete(uri, null, null); } catch (Exception ignored) { }
            return null;
        }
    }

    static boolean delete(Context ctx, Uri uri) {
        try {
            int n = ctx.getContentResolver().delete(uri, null, null);
            EventLog.add(ctx, "deleted: " + uri.getLastPathSegment() + " (" + n + ")");
            return n > 0;
        } catch (Exception e) {
            EventLog.add(ctx, "ERROR delete failed: " + e);
            return false;
        }
    }

    static void deleteLast(Context ctx) {
        String s = ctx.getSharedPreferences(SnapService.PREFS, Context.MODE_PRIVATE).getString(PREF_LAST_URI, null);
        if (s == null) { EventLog.add(ctx, "deleted: nothing to delete"); return; }
        delete(ctx, Uri.parse(s));
    }
}
