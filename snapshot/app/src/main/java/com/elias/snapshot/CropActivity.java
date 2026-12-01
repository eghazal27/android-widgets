package com.elias.snapshot;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.io.InputStream;
import java.io.OutputStream;

/** Full-screen image with a draggable crop rectangle; Save overwrites the same Uri. */
public class CropActivity extends Activity {
    private Uri uri;
    private Bitmap bmp;
    private CropView view;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        uri = getIntent().getData();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            bmp = BitmapFactory.decodeStream(in);
        } catch (Exception e) {
            bmp = null;
        }
        if (bmp == null) { Toast.makeText(this, "Can't open the screenshot", Toast.LENGTH_SHORT).show(); finish(); return; }
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        view = new CropView(this, bmp);
        root.addView(view);
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER);
        Button cancel = new Button(this);
        cancel.setText("Cancel");
        cancel.setOnClickListener(v -> finish());
        Button save = new Button(this);
        save.setText("Save");
        save.setOnClickListener(v -> save());
        bar.addView(cancel);
        bar.addView(save);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        lp.bottomMargin = (int) (32 * getResources().getDisplayMetrics().density);
        root.addView(bar, lp);
        setContentView(root);
    }

    private void save() {
        Rect r = view.cropRect();
        if (r.width() < 2 || r.height() < 2) { finish(); return; }
        Bitmap out = Bitmap.createBitmap(bmp, r.left, r.top, r.width(), r.height());
        try (OutputStream os = getContentResolver().openOutputStream(uri, "wt")) {
            boolean jpeg = "image/jpeg".equals(Saver.mime(this, uri));
            out.compress(jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG, jpeg ? 95 : 100, os);
            EventLog.add(this, "cropped: " + r.width() + "x" + r.height());
            Toast.makeText(this, "Cropped", Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            EventLog.add(this, "ERROR crop save: " + e);
            Toast.makeText(this, "Crop failed", Toast.LENGTH_SHORT).show();
        }
        finish();
    }

    static class CropView extends View {
        private final Bitmap bmp;
        private final RectF img = new RectF();     // image on screen
        private final RectF crop = new RectF();    // crop on screen
        private final Paint frame = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shade = new Paint();
        private final float hr;
        private int mode = -1; // 0..3 corners, 4 move
        private float lx, ly;

        CropView(Context c, Bitmap b) {
            super(c);
            bmp = b;
            float d = c.getResources().getDisplayMetrics().density;
            hr = 14 * d;
            frame.setStyle(Paint.Style.STROKE);
            frame.setStrokeWidth(2 * d);
            frame.setColor(Color.WHITE);
            handle.setColor(Color.WHITE);
            shade.setColor(Color.argb(140, 0, 0, 0));
        }

        @Override
        protected void onSizeChanged(int w, int h, int ow, int oh) {
            float m = 24 * getResources().getDisplayMetrics().density;
            float availH = h - m * 4;
            float s = Math.min((w - 2 * m) / bmp.getWidth(), availH / bmp.getHeight());
            float iw = bmp.getWidth() * s, ih = bmp.getHeight() * s;
            img.set((w - iw) / 2, m, (w + iw) / 2, m + ih);
            crop.set(img);
        }

        Rect cropRect() {
            float s = bmp.getWidth() / img.width();
            Rect r = new Rect(Math.round((crop.left - img.left) * s), Math.round((crop.top - img.top) * s),
                    Math.round((crop.right - img.left) * s), Math.round((crop.bottom - img.top) * s));
            r.intersect(0, 0, bmp.getWidth(), bmp.getHeight());
            return r;
        }

        @Override
        protected void onDraw(Canvas c) {
            c.drawBitmap(bmp, null, img, null);
            c.drawRect(img.left, img.top, img.right, crop.top, shade);
            c.drawRect(img.left, crop.bottom, img.right, img.bottom, shade);
            c.drawRect(img.left, crop.top, crop.left, crop.bottom, shade);
            c.drawRect(crop.right, crop.top, img.right, crop.bottom, shade);
            c.drawRect(crop, frame);
            float r = hr / 2;
            c.drawCircle(crop.left, crop.top, r, handle);
            c.drawCircle(crop.right, crop.top, r, handle);
            c.drawCircle(crop.left, crop.bottom, r, handle);
            c.drawCircle(crop.right, crop.bottom, r, handle);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            float x = e.getX(), y = e.getY();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    float[][] pts = {{crop.left, crop.top}, {crop.right, crop.top}, {crop.left, crop.bottom}, {crop.right, crop.bottom}};
                    mode = -1;
                    for (int i = 0; i < 4; i++) if (Math.hypot(x - pts[i][0], y - pts[i][1]) < hr * 2) { mode = i; break; }
                    if (mode < 0 && crop.contains(x, y)) mode = 4;
                    lx = x; ly = y;
                    return mode >= 0;
                case MotionEvent.ACTION_MOVE:
                    float min = hr * 3;
                    if (mode == 4) {
                        float dx = Math.max(img.left - crop.left, Math.min(img.right - crop.right, x - lx));
                        float dy = Math.max(img.top - crop.top, Math.min(img.bottom - crop.bottom, y - ly));
                        crop.offset(dx, dy);
                    } else {
                        float cx = Math.max(img.left, Math.min(img.right, x));
                        float cy = Math.max(img.top, Math.min(img.bottom, y));
                        if (mode == 0 || mode == 2) crop.left = Math.min(cx, crop.right - min);
                        else crop.right = Math.max(cx, crop.left + min);
                        if (mode == 0 || mode == 1) crop.top = Math.min(cy, crop.bottom - min);
                        else crop.bottom = Math.max(cy, crop.top + min);
                    }
                    lx = x; ly = y;
                    invalidate();
                    return true;
                default:
                    mode = -1;
                    return true;
            }
        }
    }
}
