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
    /** "×" end button (touch target 48 dp wide x row height) and its visible chip. */
    private final FrameLayout exit;
    private final TextView exitChip;
    private final android.graphics.drawable.GradientDrawable chipBg;
    private Runnable onExit;
    private boolean armed;
    private boolean fired;
    private final Runnable disarm = () -> { setArmed(false); EventLog.add(getContext(), "nav: exit disarmed (timeout)"); };
    private final Runnable reenable = this::resetExit;
    static final long CONFIRM_MS = 3000;
    private Icon shownIcon;
    private String shownPkg;
    private boolean iconDone;

    NavRow(Context c) {
        super(c);
        LinearLayout row = new LinearLayout(c);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(18), 0, dp(18), 0);
        row.setClipToPadding(false); // the exit chip reaches into the end padding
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

        exit = new FrameLayout(c);
        exit.setClickable(true);
        exit.setFocusable(true);
        exit.setContentDescription("Exit navigation");
        exit.setVisibility(GONE);
        exitChip = new TextView(c);
        exitChip.setGravity(Gravity.CENTER);
        exitChip.setIncludeFontPadding(false);
        exitChip.setSingleLine(true);
        exitChip.setTextColor(0xE6FFFFFF);
        chipBg = new android.graphics.drawable.GradientDrawable();
        chipBg.setCornerRadius(dp(14));
        exitChip.setBackground(chipBg);
        exitChip.setMinWidth(dp(26));
        exitChip.setMinHeight(dp(26));
        exitChip.setPadding(dp(6), 0, dp(6), 0);
        LayoutParams cLp = new LayoutParams(LayoutParams.WRAP_CONTENT, dp(26), Gravity.CENTER);
        cLp.leftMargin = dp(4);
        cLp.rightMargin = dp(4);
        exit.addView(exitChip, cLp);
        exit.setMinimumWidth(dp(48));
        exit.setOnClickListener(v -> {
            if (fired || onExit == null) return;
            v.performHapticFeedback(android.view.HapticFeedbackConstants.CONFIRM);
            if (!armed) { setArmed(true); EventLog.add(getContext(), "nav: exit armed"); return; }
            fired = true;
            setArmed(false);
            exit.setEnabled(false);
            exit.setAlpha(0.5f);
            onExit.run();
            // Normally the notification goes away; if the app ignored it, allow another try.
            postDelayed(reenable, 5000);
        });
        setArmed(false);
        // Wraps the chip (min 48 dp): "End?" grows the button towards the start, its end edge stays put.
        LinearLayout.LayoutParams xLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT);
        xLp.setMarginStart(dp(2));
        xLp.setMarginEnd(-dp(10)); // into the row's end padding: the chip lines up with the pill's edge
        row.addView(exit, xLp);

        divider = new View(c);
        divider.setBackgroundColor(0x30FFFFFF);
        LayoutParams dvLp = new LayoutParams(LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2), Gravity.BOTTOM);
        dvLp.leftMargin = dp(14);
        dvLp.rightMargin = dp(14);
        addView(divider, dvLp);

        line = new Line(c);
        line.setVisibility(GONE);
        addView(line, new LayoutParams(LayoutParams.MATCH_PARENT, dp(8), Gravity.BOTTOM));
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

    /** Shows / hides the end button. onFire runs on the second tap within CONFIRM_MS. */
    void setExit(boolean show, Runnable onFire) {
        onExit = onFire;
        int v = show ? VISIBLE : GONE;
        if (exit.getVisibility() != v) {
            exit.setVisibility(v);
            if (!show) {
                setArmed(false);
                fired = false;
                exit.setEnabled(true);
                exit.setAlpha(1f);
            }
        }
    }

    /** The end button if shown (for the rect log), else null. */
    View exitButton() {
        return exit.getVisibility() == VISIBLE && exit.isLaidOut() ? exit : null;
    }

    /** New navigation (a different notification): the button may be used again. */
    void resetExit() {
        removeCallbacks(reenable);
        fired = false;
        exit.setEnabled(true);
        exit.setAlpha(1f);
        setArmed(false);
    }

    private void setArmed(boolean a) {
        armed = a;
        removeCallbacks(disarm);
        if (a) {
            exitChip.setText("End?");
            exitChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            exitChip.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            exitChip.setTextColor(Color.WHITE);
            chipBg.setColor(0xF0D93025);
            exit.setContentDescription("Tap again to exit navigation");
            exit.announceForAccessibility("Tap again to exit navigation");
            postDelayed(disarm, CONFIRM_MS);
        } else {
            exitChip.setText("\u00D7");
            exitChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            exitChip.setTypeface(Typeface.DEFAULT);
            exitChip.setTextColor(0xE6FFFFFF);
            chipBg.setColor(0x26FFFFFF);
            exit.setContentDescription("Exit navigation");
        }
    }

    void bind(NavState s) {
        if (s == null) return;
        setText(dist, s.distance);
        setText(instr, s.instruction);
        setText(eta, s.eta);
        if (s.max > 0) {
            line.set(s.progress / (float) s.max, s);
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

    /**
     * Progress along the row's bottom edge: Maps' traffic-coloured segments (ProgressStyle, each as
     * long as its share of the route) with a position dot, or a plain 2 dp line without segments.
     */
    private static final class Line extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float fraction = -1f;
        private int[] segLen, segColor, pointPos, pointColor;
        private int max;

        Line(Context c) { super(c); }

        void set(float f, NavState s) {
            f = Math.max(0f, Math.min(1f, f));
            boolean same = f == fraction && max == s.max
                    && java.util.Arrays.equals(segLen, s.segLen) && java.util.Arrays.equals(segColor, s.segColor)
                    && java.util.Arrays.equals(pointPos, s.pointPos) && java.util.Arrays.equals(pointColor, s.pointColor);
            if (same) return;
            fraction = f;
            max = s.max;
            segLen = s.segLen;
            segColor = s.segColor;
            pointPos = s.pointPos;
            pointColor = s.pointColor;
            invalidate();
        }

        private float dpf(float v) { return v * getResources().getDisplayMetrics().density; }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            float cy = h / 2f;
            if (segLen == null) {
                float t = dpf(2), r = t / 2f;
                paint.setColor(0x33FFFFFF);
                canvas.drawRoundRect(0, cy - r, w, cy + r, r, r, paint);
                paint.setColor(0xE6FFFFFF);
                if (fraction > 0f) canvas.drawRoundRect(0, cy - r, Math.max(t, w * fraction), cy + r, r, r, paint);
                return;
            }
            float t = dpf(3), r = t / 2f, gap = dpf(1.5f);
            float total = 0;
            for (int l : segLen) total += l;
            float x = 0;
            for (int i = 0; i < segLen.length; i++) {
                float sw = total > 0 ? w * segLen[i] / total : 0;
                if (sw <= 0) continue;
                int col = segColor[i] == 0 ? 0xCCFFFFFF : segColor[i] | 0xFF000000;
                paint.setColor(col);
                float l = x + (i > 0 ? gap / 2 : 0), rr = x + sw - (i < segLen.length - 1 ? gap / 2 : 0);
                if (rr > l) canvas.drawRoundRect(l, cy - r, rr, cy + r, r, r, paint);
                x += sw;
            }
            if (pointPos != null && max > 0) {
                for (int i = 0; i < pointPos.length; i++) {
                    paint.setColor(pointColor[i] == 0 ? 0xFFFFFFFF : pointColor[i] | 0xFF000000);
                    canvas.drawCircle(w * Math.min(1f, pointPos[i] / (float) max), cy, dpf(2.5f), paint);
                }
            }
            // Current position: white dot with a dark rim.
            float px = Math.max(dpf(4), Math.min(w - dpf(4), w * Math.max(0f, fraction)));
            paint.setColor(0xFF1C1C1E);
            canvas.drawCircle(px, cy, dpf(4), paint);
            paint.setColor(Color.WHITE);
            canvas.drawCircle(px, cy, dpf(3), paint);
        }
    }
}
