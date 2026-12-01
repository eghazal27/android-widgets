package com.elias.snapshot;

import android.animation.LayoutTransition;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.function.Consumer;

/**
 * Shared look of the app screens (MainActivity, DiagnosticsActivity), copied from SlimMediaPlayer's
 * Ui.java (same design language): Material You colours from
 * the wallpaper (android.R.color.system_*), following the system light / dark theme.
 * Framework views only, no XML layouts.
 */
final class Ui {

    final Activity a;
    final boolean night;
    final int bg, card, text, dim, primary, onPrimary, heroOn, heroOnText, heroSetup, heroSetupText,
            tonal, outline;

    Ui(Activity a) {
        this.a = a;
        night = (a.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        bg = c(android.R.color.system_neutral1_900, android.R.color.system_neutral1_50);
        card = c(android.R.color.system_neutral1_800, android.R.color.system_neutral1_0);
        text = c(android.R.color.system_neutral1_50, android.R.color.system_neutral1_900);
        dim = c(android.R.color.system_neutral2_300, android.R.color.system_neutral2_600);
        primary = c(android.R.color.system_accent1_200, android.R.color.system_accent1_600);
        onPrimary = c(android.R.color.system_accent1_800, android.R.color.system_accent1_0);
        heroOn = c(android.R.color.system_accent1_700, android.R.color.system_accent1_100);
        heroOnText = c(android.R.color.system_accent1_50, android.R.color.system_accent1_900);
        heroSetup = c(android.R.color.system_accent3_700, android.R.color.system_accent3_100);
        heroSetupText = c(android.R.color.system_accent3_50, android.R.color.system_accent3_900);
        tonal = c(android.R.color.system_accent2_700, android.R.color.system_accent2_100);
        outline = c(android.R.color.system_neutral2_500, android.R.color.system_neutral2_400);
    }

    private int c(int darkRes, int lightRes) {
        return a.getColor(night ? darkRes : lightRes);
    }

    int dp(float v) {
        return Math.round(v * a.getResources().getDisplayMetrics().density);
    }

    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);

    // ------------------------------------------------------------ screen

    /**
     * Edge-to-edge scroll container: system bars + cutout as padding (24 dp extra at the bottom),
     * light / dark system bar icons to match. Returns the column to fill.
     */
    LinearLayout screen() {
        ScrollView scroll = new ScrollView(a);
        scroll.setBackgroundColor(bg);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(true);
        // A focused full-screen ScrollView gets the default focus highlight, which greyed out
        // the whole Diagnostics screen in light mode.
        scroll.setDefaultFocusHighlightEnabled(false);
        scroll.setFocusable(false);
        LinearLayout col = new LinearLayout(a);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), 0, dp(16), 0);
        scroll.addView(col, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        // Status bar scrim: content scrolls under the transparent status bar, so the clock and
        // icons get a background in the screen colour.
        View scrim = new View(a);
        scrim.setBackgroundColor(withAlpha(bg, 0xF0));
        android.widget.FrameLayout frame = new android.widget.FrameLayout(a);
        frame.addView(scroll);
        frame.addView(scrim, new android.widget.FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0));
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(b.left, b.top, b.right, b.bottom + dp(24));
            ViewGroup.LayoutParams sl = scrim.getLayoutParams();
            if (sl.height != b.top) { sl.height = b.top; scrim.setLayoutParams(sl); }
            return insets;
        });
        a.getWindow().setBackgroundDrawable(new ColorDrawable(bg));
        a.setContentView(frame);
        WindowInsetsController ic = a.getWindow().getInsetsController();
        if (ic != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ic.setSystemBarsAppearance(night ? 0 : mask, mask);
        }
        return col;
    }

    void applyInsets(View v) {
        v.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(b.left, b.top, b.right, b.bottom + dp(24));
            return insets;
        });
    }

    // ------------------------------------------------------------ text

    TextView label(CharSequence s, int color, float sp) {
        TextView t = new TextView(a);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(sp);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    /** Big screen header ("SlimMediaPlayer"): 34sp, 48 dp above, 20 dp below. */
    TextView header(CharSequence s) {
        TextView t = label(s, text, 34);
        t.setPadding(dp(8), dp(48), dp(8), dp(20));
        return t;
    }

    /** Small group label above a card ("Updates", "About"): 14sp medium, primary colour. */
    TextView sectionLabel(CharSequence s) {
        TextView t = label(s, primary, 14);
        t.setTypeface(MEDIUM);
        t.setPadding(dp(12), dp(12), dp(12), dp(8));
        t.setAccessibilityHeading(true);
        return t;
    }

    /** Card title: 18sp medium in the primary colour. */
    TextView title(CharSequence s) {
        TextView t = label(s, primary, 18);
        t.setTypeface(MEDIUM);
        return t;
    }

    /** One-line description under a card title: 14sp dim. */
    TextView desc(CharSequence s) {
        TextView t = label(s, dim, 14);
        t.setPadding(0, dp(4), 0, 0);
        return t;
    }

    /** Small dim note (13sp) with some space above. */
    TextView note(CharSequence s) {
        TextView t = label(s, dim, 13);
        t.setPadding(0, dp(10), 0, 0);
        return t;
    }

    // ------------------------------------------------------------ containers

    static GradientDrawable rounded(int color, float radiusPx) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(radiusPx);
        return g;
    }

    /** Card: radius 28 dp, padding 20 dp, 12 dp below it. */
    LinearLayout card() {
        return box(card, 28);
    }

    LinearLayout box(int color, float radiusDp) {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(20), dp(20), dp(20), dp(20));
        c.setBackground(rounded(color, dp(radiusDp)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        c.setLayoutParams(lp);
        LayoutTransition lt = new LayoutTransition();
        lt.enableTransitionType(LayoutTransition.CHANGING);
        c.setLayoutTransition(lt);
        return c;
    }

    // ------------------------------------------------------------ buttons

    /** Pill button, min height 52 dp, 15sp medium. Filled = primary, otherwise tonal. */
    TextView button(CharSequence s, boolean filled, View.OnClickListener click) {
        int fill = filled ? primary : tonal;
        int fg = filled ? onPrimary : (night ? c(android.R.color.system_accent2_50, 0) : a.getColor(android.R.color.system_accent2_900));
        TextView b = label(s, fg, 15);
        b.setTypeface(MEDIUM);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(52));
        b.setPadding(dp(24), dp(8), dp(24), dp(8));
        b.setLineSpacing(0, 1f);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(withAlpha(fg, 0x33)),
                rounded(fill, dp(26)), null));
        b.setClickable(true);
        b.setFocusable(true);
        if (click != null) b.setOnClickListener(click);
        return b;
    }

    /** Compact pill (44 dp) for the end of a row. */
    TextView smallButton(CharSequence s, boolean filled, View.OnClickListener click) {
        TextView b = button(s, filled, click);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(20), dp(4), dp(20), dp(4));
        return b;
    }

    /** Re-styles a button made by {@link #button} as filled / tonal. */
    void restyle(TextView b, boolean filled) {
        int fill = filled ? primary : tonal;
        int fg = filled ? onPrimary : (night ? a.getColor(android.R.color.system_accent2_50)
                : a.getColor(android.R.color.system_accent2_900));
        b.setTextColor(fg);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(withAlpha(fg, 0x33)),
                rounded(fill, dp(26)), null));
    }

    static LinearLayout.LayoutParams fullWidth(int topMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMarginPx;
        return lp;
    }

    static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    Drawable ripple() {
        return new RippleDrawable(ColorStateList.valueOf(withAlpha(text, 0x22)), null,
                new ColorDrawable(Color.WHITE));
    }

    // ------------------------------------------------------------ switch rows

    static final class Row {
        LinearLayout view;
        TextView title;
        TextView summary;
        Toggle sw;
    }

    /**
     * Horizontal row, min height 64 dp: title 16sp + summary 13sp dim on the left (weight 1), a
     * switch on the right. The whole row toggles; the switch itself is not focusable.
     * Writes the boolean pref, then calls onChange (may be null).
     */
    Row switchRow(String title, String summary, SharedPreferences prefs, String key, boolean def,
                  Consumer<Boolean> onChange) {
        Row r = new Row();
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(64));
        row.setPadding(0, dp(8), 0, dp(8));
        LinearLayout texts = new LinearLayout(a);
        texts.setOrientation(LinearLayout.VERTICAL);
        r.title = label(title, text, 16);
        texts.addView(r.title);
        if (summary != null) {
            r.summary = label(summary, dim, 13);
            r.summary.setPadding(0, dp(2), 0, 0);
            texts.addView(r.summary);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Toggle sw = new Toggle();
        sw.setInitial(prefs.getBoolean(key, def));
        sw.setClickable(false);
        sw.setFocusable(false);
        sw.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.leftMargin = dp(16);
        row.addView(sw, slp);
        sw.setOnChange(on -> {
            prefs.edit().putBoolean(key, on).apply();
            row.setStateDescription(on ? "On" : "Off");
            if (onChange != null) onChange.accept(on);
        });
        row.setStateDescription(sw.isChecked() ? "On" : "Off");
        // TalkBack: announce the row as a switch with its checked state.
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Switch");
                info.setCheckable(true);
                info.setChecked(sw.isChecked());
            }
        });
        row.setClickable(true);
        row.setFocusable(true);
        row.setBackground(rounded(Color.TRANSPARENT, dp(16)));
        row.setForeground(new RippleDrawable(ColorStateList.valueOf(withAlpha(text, 0x1F)), null,
                rounded(Color.WHITE, dp(16))));
        row.setOnClickListener(v -> sw.toggle());
        r.view = row;
        r.sw = sw;
        return r;
    }

    /**
     * Material 3 style switch, drawn directly (52x32 dp track; thumb 24 dp when on, 16 dp when off;
     * checked = primary, unchecked = outlined dim). A framework Switch with replaced drawables
     * measured its track and thumb inconsistently, so this small view does the drawing.
     */
    final class Toggle extends View {
        private boolean checked;
        private float pos;   // 0 = off, 1 = on (animated)
        private Consumer<Boolean> listener;
        private final android.graphics.Paint paint = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.RectF rect = new android.graphics.RectF();
        private final int trackOff = night ? a.getColor(android.R.color.system_neutral2_700)
                : a.getColor(android.R.color.system_neutral2_100);

        Toggle() {
            super(a);
            setMinimumWidth(dp(52));
            setMinimumHeight(dp(32));
        }

        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(dp(52), dp(32));
        }

        boolean isChecked() { return checked; }

        void setChecked(boolean on) {
            if (on == checked) return;
            checked = on;
            android.animation.ValueAnimator va = android.animation.ValueAnimator.ofFloat(pos, on ? 1f : 0f);
            va.setDuration(180);
            va.addUpdateListener(an -> { pos = (float) an.getAnimatedValue(); invalidate(); });
            if (isAttachedToWindow()) va.start(); else { pos = on ? 1f : 0f; invalidate(); }
            if (listener != null) listener.accept(on);
        }

        void setInitial(boolean on) { checked = on; pos = on ? 1f : 0f; invalidate(); }

        void toggle() { setChecked(!checked); }

        void setOnChange(Consumer<Boolean> l) { listener = l; }

        @Override protected void onDraw(android.graphics.Canvas cv) {
            float w = getWidth(), h = getHeight(), r = h / 2f, stroke = dp(2);
            int track = blend(trackOff, primary, pos);
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(track);
            rect.set(0, 0, w, h);
            cv.drawRoundRect(rect, r, r, paint);
            if (pos < 1f) {
                paint.setStyle(android.graphics.Paint.Style.STROKE);
                paint.setStrokeWidth(stroke);
                paint.setColor(withAlpha(outline, Math.round(255 * (1f - pos))));
                rect.set(stroke / 2, stroke / 2, w - stroke / 2, h - stroke / 2);
                cv.drawRoundRect(rect, r - stroke / 2, r - stroke / 2, paint);
            }
            float thumbR = dp(8) + (dp(12) - dp(8)) * pos;
            float cx = r + (w - 2 * r) * pos;
            paint.setStyle(android.graphics.Paint.Style.FILL);
            paint.setColor(blend(outline, onPrimary, pos));
            cv.drawCircle(cx, h / 2f, thumbR, paint);
        }
    }

    static int blend(int c1, int c2, float t) {
        int a1 = c1 >>> 24, r1 = (c1 >> 16) & 0xFF, g1 = (c1 >> 8) & 0xFF, b1 = c1 & 0xFF;
        int a2 = c2 >>> 24, r2 = (c2 >> 16) & 0xFF, g2 = (c2 >> 8) & 0xFF, b2 = c2 & 0xFF;
        return (Math.round(a1 + (a2 - a1) * t) << 24) | (Math.round(r1 + (r2 - r1) * t) << 16)
                | (Math.round(g1 + (g2 - g1) * t) << 8) | Math.round(b1 + (b2 - b1) * t);
    }

    static void setRowEnabled(Row r, boolean enabled) {
        r.view.setEnabled(enabled);
        r.view.setClickable(enabled);
        r.view.setAlpha(enabled ? 1f : 0.4f);
    }

    // ------------------------------------------------------------ expander

    /**
     * "label  ›" row (the chevron turns to point down / up) that shows / hides {@code body}.
     * Collapsed by default; not persisted. Add the returned row, then the body, to the card.
     */
    LinearLayout expander(String label, View body) {
        LinearLayout row = new LinearLayout(a);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(52));
        row.setPadding(0, dp(4), 0, dp(4));
        TextView t = label(label, text, 16);
        row.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chev = chevron(dim);
        chev.setRotation(90f);
        row.addView(chev);
        row.setClickable(true);
        row.setFocusable(true);
        row.setForeground(new RippleDrawable(ColorStateList.valueOf(withAlpha(text, 0x1F)), null,
                rounded(Color.WHITE, dp(16))));
        row.setStateDescription("Collapsed");
        body.setVisibility(View.GONE);
        row.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            chev.animate().rotation(open ? -90f : 90f).setDuration(200).start();
            row.setStateDescription(open ? "Expanded" : "Collapsed");
        });
        return row;
    }

    /** "›" in a fixed 24 dp box, so rotating it does not shift the row. */
    TextView chevron(int color) {
        TextView chev = label("›", color, 24);
        chev.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        chev.setGravity(Gravity.CENTER);
        chev.setLineSpacing(0, 1f);
        chev.setIncludeFontPadding(false);
        chev.setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(28)));
        return chev;
    }

    LinearLayout column() {
        LinearLayout c = new LinearLayout(a);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    static void ellipsize(TextView t) {
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
    }

    // ------------------------------------------------------------ state

    /** True if this app's component is in the given colon-separated secure setting. */
    static boolean isEnabled(Context ctx, String setting, Class<?> service) {
        String value;
        try {
            value = Settings.Secure.getString(ctx.getContentResolver(), setting);
        } catch (RuntimeException e) {
            return false;
        }
        if (value == null) return false;
        ComponentName cn = new ComponentName(ctx, service);
        for (String entry : value.split(":")) {
            if (entry.equals(cn.flattenToString()) || entry.equals(cn.flattenToShortString())) return true;
        }
        return false;
    }

    static boolean a11yOn(Context ctx) {
        return isEnabled(ctx, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, SnapService.class);
    }

    // ------------------------------------------------------------ segmented choice

    /**
     * Title + summary, then a row of equal-width pills (one selected, primary-filled). Writes the
     * int pref, then calls onChange (may be null). TalkBack: radio buttons with "n of m".
     */
    LinearLayout choiceRow(String title, String summary, String[] labels, int[] values,
                           SharedPreferences prefs, String key, int def, Consumer<Integer> onChange) {
        LinearLayout box = column();
        box.setPadding(0, dp(10), 0, dp(10));
        box.addView(label(title, text, 16));
        if (summary != null) {
            TextView s = label(summary, dim, 13);
            s.setPadding(0, dp(2), 0, 0);
            box.addView(s);
        }
        LinearLayout seg = new LinearLayout(a);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(4), dp(4), dp(4), dp(4));
        seg.setBackground(rounded(night ? blend(card, bg, 0.5f) : a.getColor(android.R.color.system_neutral1_50), dp(24)));
        TextView[] items = new TextView[labels.length];
        Runnable[] paint = new Runnable[1];
        for (int i = 0; i < labels.length; i++) {
            final int idx = i;
            TextView t = label(labels[i], text, 14);
            t.setTypeface(MEDIUM);
            t.setGravity(Gravity.CENTER);
            t.setLineSpacing(0, 1f);
            t.setSingleLine(true);
            t.setMinHeight(dp(40));
            t.setClickable(true);
            t.setFocusable(true);
            t.setOnClickListener(v -> {
                prefs.edit().putInt(key, values[idx]).apply();
                paint[0].run();
                if (onChange != null) onChange.accept(values[idx]);
            });
            t.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host,
                        android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName("android.widget.RadioButton");
                    info.setCheckable(true);
                    info.setChecked(prefs.getInt(key, def) == values[idx]);
                    info.setCollectionItemInfo(android.view.accessibility.AccessibilityNodeInfo
                            .CollectionItemInfo.obtain(0, 1, idx, 1, false, info.isChecked()));
                }
            });
            seg.addView(t, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            items[i] = t;
        }
        seg.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setCollectionInfo(android.view.accessibility.AccessibilityNodeInfo.CollectionInfo
                        .obtain(1, labels.length, false));
            }
        });
        paint[0] = () -> {
            int v = prefs.getInt(key, def);
            for (int i = 0; i < items.length; i++) {
                boolean on = values[i] == v;
                items[i].setTextColor(on ? onPrimary : dim);
                items[i].setSelected(on);
                items[i].setBackground(new RippleDrawable(ColorStateList.valueOf(withAlpha(text, 0x22)),
                        rounded(on ? primary : Color.TRANSPARENT, dp(20)), rounded(Color.WHITE, dp(20))));
            }
        };
        paint[0].run();
        box.addView(seg, fullWidth(dp(10)));
        return box;
    }
}
