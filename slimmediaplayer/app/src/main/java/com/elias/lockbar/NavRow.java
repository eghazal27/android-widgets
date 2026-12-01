package com.elias.lockbar;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.Objects;

/**
 * The navigation row of the pill: arrow · distance · instruction · ETA, a hairline divider under
 * it (two-row pill) and a 2 dp progress line along its bottom edge. bind() only touches the
 * fields that changed (Maps re-posts about once per second).
 */
final class NavRow extends FrameLayout {
    private final ImageView arrow;
    private final TextView dist;
    private final TextView instr;
    private final TextView eta;
    private final View divider;
    private final Line line;
    private Icon shownIcon;
    private String shownPkg;
    private boolean iconDone;

    NavRow(Context c) {
        super(c);
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), 0, dp(18), 0);
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        arrow = new ImageView(c);
        arrow.setScaleType(ImageView.ScaleType.FIT_CENTER);
        row.addView(arrow, new LinearLayout.LayoutParams(dp(24), dp(24)));

        dist = text(c, 14, Color.WHITE);
        dist.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        dLp.setMarginStart(dp(8));
        row.addView(dist, dLp);

        instr = text(c, 13, 0xE6FFFFFF);
        LinearLayout.LayoutParams iLp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        iLp.setMarginStart(dp(8));
        row.addView(instr, iLp);

        eta = text(c, 13, 0xB3FFFFFF);
        eta.setFontFeatureSettings("tnum");
        LinearLayout.LayoutParams eLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        eLp.setMarginStart(dp(8));
        row.addView(eta, eLp);

        divider = new View(c);
        divider.setBackgroundColor(0x30FFFFFF);
        LayoutParams dvLp = new LayoutParams(LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2), Gravity.BOTTOM);
        dvLp.leftMargin = dp(14);
        dvLp.rightMargin = dp(14);
        addView(divider, dvLp);

        line = new Line(c);
        line.setVisibility(GONE);
        addView(line, new LayoutParams(LayoutParams.MATCH_PARENT, dp(2), Gravity.BOTTOM));
        setClickable(true);
        setContentDescription("Navigation, open Maps");
    }

    private TextView text(Context c, int sp, int color) {
        TextView t = new TextView(c);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setIncludeFontPadding(false);
        // Same rules as the media title: one line, no marquee, direction from the first strong char.
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        t.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        return t;
    }

    /** two-row: divider under the row, progress inset by the pill's corner; nav-only: no divider. */
    void setMode(boolean twoRow, int cornerPx) {
        divider.setVisibility(twoRow ? VISIBLE : GONE);
        LayoutParams lp = (LayoutParams) line.getLayoutParams();
        int inset = twoRow ? dp(14) : cornerPx;
        if (lp.leftMargin != inset || lp.bottomMargin != (twoRow ? 0 : dp(4))) {
            lp.leftMargin = inset;
            lp.rightMargin = inset;
            lp.bottomMargin = twoRow ? 0 : dp(4);
            line.setLayoutParams(lp);
        }
    }

    void bind(NavState s) {
        if (s == null) return;
        setText(dist, s.distance);
        setText(instr, s.instruction);
        setText(eta, s.eta);
        if (s.max > 0) {
            line.setFraction(s.progress / (float) s.max);
            if (line.getVisibility() != VISIBLE) line.setVisibility(VISIBLE);
        } else if (line.getVisibility() != GONE) {
            line.setVisibility(GONE);
        }
        if (!iconDone || s.arrow != shownIcon || !Objects.equals(s.pkg, shownPkg)) {
            iconDone = true;
            shownIcon = s.arrow;
            shownPkg = s.pkg;
            loadArrow(s);
        }
    }

    private void loadArrow(NavState s) {
        Drawable d = null;
        boolean mask = false;
        if (s.arrow != null) {
            try {
                d = s.arrow.loadDrawable(getContext());
                mask = s.arrow.getType() == Icon.TYPE_RESOURCE;
            } catch (RuntimeException ignored) { }
        }
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) arrow.getLayoutParams();
        int size = dp(24);
        if (d == null) {
            // No arrow: the navigation app's own icon, a bit smaller.
            try { d = getContext().getPackageManager().getApplicationIcon(s.pkg); } catch (Exception ignored) { }
            size = dp(20);
        }
        if (lp.width != size) {
            lp.width = size;
            lp.height = size;
            arrow.setLayoutParams(lp);
        }
        arrow.setImageTintList(mask ? ColorStateList.valueOf(Color.WHITE) : null);
        arrow.setImageDrawable(d);
        arrow.setVisibility(d == null ? GONE : VISIBLE);
    }

    private static void setText(TextView tv, String s) {
        if (s == null) {
            if (tv.getVisibility() != GONE) tv.setVisibility(GONE);
            return;
        }
        if (!TextUtils.equals(tv.getText(), s)) tv.setText(s);
        if (tv.getVisibility() != VISIBLE) tv.setVisibility(VISIBLE);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    /** 2 dp rounded progress line. */
    private static final class Line extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float fraction = -1f;

        Line(Context c) { super(c); }

        void setFraction(float f) {
            f = Math.max(0f, Math.min(1f, f));
            if (f != fraction) { fraction = f; invalidate(); }
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float r = h / 2f;
            paint.setColor(0x33FFFFFF);
            canvas.drawRoundRect(0, 0, w, h, r, r, paint);
            paint.setColor(0xE6FFFFFF);
            if (fraction > 0f) canvas.drawRoundRect(0, 0, Math.max(h, w * fraction), h, r, r, paint);
        }
    }
}
