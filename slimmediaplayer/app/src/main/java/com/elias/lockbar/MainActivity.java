package com.elias.lockbar;

import android.app.Activity;
import android.appwidget.AppWidgetManager;
import android.content.ComponentName;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Outline;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.List;

/**
 * The app (specs/smp-ui.md, tabs since build 14x): one Activity, a bottom navigation bar with five
 * tabs (Now, Player, Navigation, Sleep, Settings), one page view per tab kept alive and shown /
 * hidden. Framework views only. Developer details (event log, build info) live in DiagnosticsActivity.
 */
public class MainActivity extends Activity {

    static final String PREF_TAB = "ui_tab";
    private static final String STATE_TAB = "tab";
    private static final int NOW = 0, PLAYER = 1, NAV = 2, SLEEP = 3, SETTINGS = 4;
    private static final String[] TAB_TITLES = { "Now", "Player", "Navigation", "Sleep", "Settings" };
    private static final int[] TAB_ICONS = { R.drawable.ic_tab_now, R.drawable.ic_tab_player,
            R.drawable.ic_tab_nav, R.drawable.ic_tab_sleep, R.drawable.ic_tab_settings };
    private static final long PREVIEW_MS = 1000;

    private Ui ui;
    private SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final View[] pages = new View[TAB_TITLES.length];
    private final LinearLayout[] tabItems = new LinearLayout[TAB_TITLES.length];
    private final FrameLayout[] tabPills = new FrameLayout[TAB_TITLES.length];
    private final ImageView[] tabIcons = new ImageView[TAB_TITLES.length];
    private final TextView[] tabLabels = new TextView[TAB_TITLES.length];
    private int tab = -1;
    private boolean backRegistered;
    private final OnBackInvokedCallback backToNow = () -> select(NOW);

    private LinearLayout hero;
    private Ui.Row barRow;        // Now: master switch
    private Ui.Row barRowPlayer;  // Player: same pref, kept in sync
    /** Setup step whose settings button was tapped (1 / 2); 0 = none. Shows the restricted-settings help. */
    private int askedStep;
    /** Last hero kind shown (true = setup); a change scrolls back to the top so it is seen. */
    private Boolean lastSetup;

    // Live preview (Now tab).
    private TextView previewDesc;
    private NavRow pvNav;
    private View pvNavGap;
    private ImageView pvArt;
    private TextView pvTitle;
    private TextView pvSub;
    private ImageView pvPrev, pvPlay, pvNext;
    private GradientDrawable pvBg;
    private View pvPill;
    private MediaController pvController;
    private Object pvArtKey;
    private boolean resumed;
    private final Runnable previewTick = new Runnable() {
        @Override public void run() {
            renderPreview();
            if (resumed && tab == NOW) main.postDelayed(this, PREVIEW_MS);
        }
    };

    private TextView updTitle;
    private TextView updSummary;
    private TextView updButton;
    private Updater.State updState;
    private boolean pausedInConfirm;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(LockBarService.PREFS, MODE_PRIVATE);
        ui = new Ui(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        FrameLayout content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        pages[NOW] = page(NOW, this::buildNow);
        pages[PLAYER] = page(PLAYER, this::buildPlayer);
        pages[NAV] = page(NAV, this::buildNav);
        pages[SLEEP] = page(SLEEP, this::buildSleep);
        pages[SETTINGS] = page(SETTINGS, this::buildSettings);
        for (View p : pages) {
            p.setVisibility(View.GONE);
            content.addView(p, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));
        }

        LinearLayout bar = bottomBar();
        root.addView(bar, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        // Edge-to-edge: status bar + cutout as padding on the root, nav bar inside the bottom bar.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            Insets b = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            v.setPadding(b.left, b.top, b.right, 0);
            bar.setPadding(0, ui.dp(12), 0, ui.dp(16) + b.bottom);
            return WindowInsets.CONSUMED;
        });
        getWindow().setBackgroundDrawable(new ColorDrawable(ui.bg));
        setContentView(root);
        WindowInsetsController ic = getWindow().getInsetsController();
        if (ic != null) {
            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            ic.setSystemBarsAppearance(ui.night ? 0 : mask, mask);
        }

        int start;
        if (savedInstanceState != null) start = savedInstanceState.getInt(STATE_TAB, NOW);
        else if (!(Ui.notifAccess(this) && Ui.a11yOn(this))) start = NOW;   // setup first
        else start = prefs.getInt(PREF_TAB, NOW);
        select(Math.max(0, Math.min(TAB_TITLES.length - 1, start)));

        checkForUpdates();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, tab);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        // The switch may have been changed elsewhere (e.g. by a restore); keep it in sync.
        syncMaster();
        renderHero();
        if (tab == NOW) { main.removeCallbacks(previewTick); main.post(previewTick); }
        if (pausedInConfirm) {
            // Back from the system install prompt without being replaced: it was cancelled.
            pausedInConfirm = false;
            checkForUpdates();
        }
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(previewTick);
        if (updState == Updater.State.CONFIRM) pausedInConfirm = true;
        super.onPause();
    }

    // ------------------------------------------------------------ scaffold

    /** A tab page: fixed header (big title + small diagnostics action), then a scrolling column. */
    private View page(int index, java.util.function.Consumer<LinearLayout> build) {
        LinearLayout pg = new LinearLayout(this);
        pg.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.dp(24), ui.dp(20), ui.dp(12), ui.dp(12));
        TextView title = ui.label(TAB_TITLES[index], ui.text, 30);
        title.setTypeface(Ui.MEDIUM);
        title.setLineSpacing(0, 1f);
        title.setAccessibilityHeading(true);
        head.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView action = new ImageView(this);
        action.setImageResource(R.drawable.ic_diagnostics);
        action.setImageTintList(ColorStateList.valueOf(ui.text));
        action.setScaleType(ImageView.ScaleType.CENTER);
        action.setContentDescription("Diagnostics");
        action.setTooltipText("Diagnostics");
        action.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(ui.text, 0x22)), null,
                Ui.rounded(Color.WHITE, ui.dp(24))));
        action.setClickable(true);
        action.setFocusable(true);
        action.setOnClickListener(v -> openDiagnostics());
        head.addView(action, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
        pg.addView(head);

        ScrollView scroll = new ScrollView(this);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(true);
        scroll.setDefaultFocusHighlightEnabled(false);
        scroll.setFocusable(false);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setPadding(0, ui.dp(4), 0, ui.dp(24));
        LinearLayout col = ui.column();
        col.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        scroll.addView(col, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        pg.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        build.accept(col);
        return pg;
    }

    /** Bottom navigation: icon in a 64x32 dp pill (accent-tinted when selected) + label, always shown. */
    private LinearLayout bottomBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(ui.night ? Ui.blend(ui.bg, ui.card, 0.55f) : ui.card);
        bar.setBackground(bg);
        // Hairline on top.
        bar.setForeground(new android.graphics.drawable.LayerDrawable(new Drawable[] {
                new ColorDrawable(Ui.withAlpha(ui.outline, 0x40)) }) {
            { setLayerGravity(0, Gravity.TOP | Gravity.FILL_HORIZONTAL); setLayerHeight(0, Math.max(1, ui.dp(1) / 2)); }
        });
        // TalkBack: a row of tabs, "n of 5".
        bar.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setCollectionInfo(AccessibilityNodeInfo.CollectionInfo.obtain(1, TAB_TITLES.length, false,
                        AccessibilityNodeInfo.CollectionInfo.SELECTION_MODE_SINGLE));
            }
        });
        for (int i = 0; i < TAB_TITLES.length; i++) {
            final int idx = i;
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.VERTICAL);
            item.setGravity(Gravity.CENTER_HORIZONTAL);
            FrameLayout pill = new FrameLayout(this);
            ImageView icon = new ImageView(this);
            icon.setImageResource(TAB_ICONS[i]);
            icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            pill.addView(icon, new FrameLayout.LayoutParams(ui.dp(24), ui.dp(24), Gravity.CENTER));
            item.addView(pill, new LinearLayout.LayoutParams(ui.dp(64), ui.dp(32)));
            TextView label = ui.label(TAB_TITLES[i], ui.dim, 13);
            label.setLineSpacing(0, 1f);
            label.setSingleLine(true);
            label.setGravity(Gravity.CENTER);
            label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LinearLayout.LayoutParams ll = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ll.topMargin = ui.dp(4);
            item.addView(label, ll);
            item.setContentDescription(TAB_TITLES[i]);
            item.setClickable(true);
            item.setFocusable(true);
            item.setDefaultFocusHighlightEnabled(false);
            RippleDrawable r = new RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(ui.text, 0x1F)), null, null);
            r.setRadius(ui.dp(36));
            item.setBackground(r);
            item.setOnClickListener(v -> select(idx));
            item.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName("android.app.ActionBar$Tab");   // TalkBack role "Tab"
                    info.setSelected(idx == tab);
                    info.setCollectionItemInfo(AccessibilityNodeInfo.CollectionItemInfo.obtain(
                            0, 1, idx, 1, false, idx == tab));
                }
            });
            bar.addView(item, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            tabItems[i] = item;
            tabPills[i] = pill;
            tabIcons[i] = icon;
            tabLabels[i] = label;
        }
        return bar;
    }

    private void select(int index) {
        boolean changed = index != tab;
        tab = index;
        for (int i = 0; i < pages.length; i++) {
            boolean on = i == index;
            pages[i].setVisibility(on ? View.VISIBLE : View.GONE);
            tabPills[i].setBackground(Ui.rounded(on ? Ui.withAlpha(ui.primary, ui.night ? 0x38 : 0x2A)
                    : Color.TRANSPARENT, ui.dp(16)));
            tabIcons[i].setImageTintList(ColorStateList.valueOf(on ? ui.primary : ui.dim));
            tabLabels[i].setTextColor(on ? ui.primary : ui.dim);
            tabLabels[i].setTypeface(on ? Ui.MEDIUM : android.graphics.Typeface.DEFAULT);
            tabItems[i].setSelected(on);
        }
        prefs.edit().putInt(PREF_TAB, index).apply();
        // Back from any other tab returns to Now; on Now it leaves the app as usual.
        OnBackInvokedDispatcher d = getOnBackInvokedDispatcher();
        if (index != NOW && !backRegistered) {
            d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backToNow);
            backRegistered = true;
        } else if (index == NOW && backRegistered) {
            d.unregisterOnBackInvokedCallback(backToNow);
            backRegistered = false;
        }
        main.removeCallbacks(previewTick);
        if (index == NOW && resumed) main.post(previewTick);
        if (changed) {
            View t = pages[index];
            t.setAlpha(0f);
            t.animate().alpha(1f).setDuration(150).start();
            t.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        }
    }

    private void openDiagnostics() {
        startActivity(new Intent(this, DiagnosticsActivity.class));
    }

    // ------------------------------------------------------------ Now

    private void buildNow(LinearLayout col) {
        hero = ui.box(ui.heroOn, 36);
        col.addView(hero);

        // ---- Live preview: what the pill shows right now
        LinearLayout pv = ui.card();
        pv.setLayoutTransition(null);
        pv.addView(ui.title("On your lock screen"));
        previewDesc = ui.desc("");
        pv.addView(previewDesc);
        pv.addView(previewStage(), Ui.fullWidth(ui.dp(16)));
        col.addView(pv);

        // ---- Master switch
        LinearLayout player = ui.card();
        player.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), ui.dp(12));
        barRow = ui.switchRow("Lock-screen player", "A slim media bar at the bottom of your lock screen.",
                prefs, LockBarService.PREF_BAR_ENABLED, true, on -> masterChanged());
        barRow.title.setTextColor(ui.primary);
        barRow.title.setTextSize(18);
        barRow.title.setTypeface(Ui.MEDIUM);
        barRow.summary.setTextSize(14);
        player.addView(barRow.view);
        col.addView(player);
    }

    /** A "wallpaper" panel with a copy of the pill on it: nav row + media row, like LockBarService draws it. */
    private View previewStage() {
        FrameLayout stage = new FrameLayout(this);
        GradientDrawable wall = new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {
                getColor(ui.night ? android.R.color.system_accent1_700 : android.R.color.system_accent1_300),
                getColor(ui.night ? android.R.color.system_accent3_800 : android.R.color.system_accent3_500) });
        wall.setCornerRadius(ui.dp(20));
        stage.setBackground(wall);
        stage.setPadding(ui.dp(14), ui.dp(28), ui.dp(14), ui.dp(28));

        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.VERTICAL);
        pvBg = new GradientDrawable();
        pvBg.setColor(0xF01C1C1E);
        pvBg.setStroke(ui.dp(1), 0x30FFFFFF);
        pvBg.setCornerRadius(ui.dp(28));
        pill.setBackground(pvBg);
        pill.setClipToOutline(true);
        pvPill = pill;

        pvNav = new NavRow(this);
        pvNav.setClickable(false);
        pvNav.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        pvNav.setMode(true, ui.dp(28));
        pvNav.setVisibility(View.GONE);
        pill.addView(pvNav, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(34)));
        pvNavGap = new View(this);
        pvNavGap.setVisibility(View.GONE);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(ui.dp(8), 0, ui.dp(8), 0);
        pvArt = new ImageView(this);
        pvArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
        pvArt.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, Outline o) { o.setOval(0, 0, v.getWidth(), v.getHeight()); }
        });
        pvArt.setClipToOutline(true);
        pvArt.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        row.addView(pvArt, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        LinearLayout texts = ui.column();
        pvTitle = ui.label("", Color.WHITE, 14);
        pvTitle.setTypeface(Ui.MEDIUM);
        pvTitle.setLineSpacing(0, 1f);
        Ui.ellipsize(pvTitle);
        pvTitle.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        pvTitle.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        pvSub = ui.label("", 0xB3FFFFFF, 12);
        pvSub.setLineSpacing(0, 1f);
        Ui.ellipsize(pvSub);
        pvSub.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        pvSub.setTextAlignment(View.TEXT_ALIGNMENT_VIEW_START);
        texts.addView(pvTitle);
        texts.addView(pvSub);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        tl.leftMargin = ui.dp(12);
        tl.rightMargin = ui.dp(4);
        row.addView(texts, tl);
        pvPrev = control(R.drawable.ic_prev, "Previous", 36, false);
        pvPlay = control(R.drawable.ic_play, "Play", 40, true);
        pvNext = control(R.drawable.ic_next, "Next", 36, false);
        pvPrev.setOnClickListener(v -> { if (pvController != null) pvController.getTransportControls().skipToPrevious(); });
        pvNext.setOnClickListener(v -> { if (pvController != null) pvController.getTransportControls().skipToNext(); });
        pvPlay.setOnClickListener(v -> {
            if (pvController == null) return;
            PlaybackState st = pvController.getPlaybackState();
            if (st != null && st.getState() == PlaybackState.STATE_PLAYING) pvController.getTransportControls().pause();
            else pvController.getTransportControls().play();
            main.postDelayed(this::renderPreview, 250);
        });
        row.addView(pvPrev);
        row.addView(pvPlay);
        row.addView(pvNext);
        pill.addView(row, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ui.dp(56)));

        stage.addView(pill, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        return stage;
    }

    private ImageView control(int res, String desc, int sizeDp, boolean accent) {
        ImageView b = new ImageView(this);
        b.setImageResource(res);
        b.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        int pad = ui.dp(accent ? 10 : 8);
        b.setPadding(pad, pad, pad, pad);
        b.setContentDescription(desc);
        int fg = accent ? getColor(android.R.color.system_accent1_800) : Color.WHITE;
        b.setImageTintList(ColorStateList.valueOf(fg));
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(accent ? getColor(android.R.color.system_accent1_200) : Color.TRANSPARENT);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), circle,
                accent ? null : new ColorDrawable(Color.WHITE)));
        b.setClipToOutline(true);
        b.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp));
        lp.leftMargin = ui.dp(2);
        b.setLayoutParams(lp);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    /** Reads the active media session + MediaListener's nav state and redraws the preview pill. */
    private void renderPreview() {
        if (pvTitle == null) return;
        boolean barOn = prefs.getBoolean(LockBarService.PREF_BAR_ENABLED, true);
        MediaController mc = null;
        if (Ui.notifAccess(this)) {
            try {
                MediaSessionManager msm = getSystemService(MediaSessionManager.class);
                List<MediaController> list = msm == null ? null
                        : msm.getActiveSessions(new ComponentName(this, MediaListener.class));
                if (list != null) {
                    for (MediaController c : list) {
                        PlaybackState st = c.getPlaybackState();
                        if (st != null && st.getState() == PlaybackState.STATE_PLAYING) { mc = c; break; }
                        if (mc == null && c.getMetadata() != null) mc = c;
                    }
                }
            } catch (RuntimeException ignored) { }
        }
        pvController = mc;
        NavState nav = MediaListener.current();

        boolean showNav = nav != null && prefs.getBoolean(MediaListener.PREF_NAV, true);
        if (showNav) {
            pvNav.bind(nav);
            pvNav.setExit(nav.exitIntent != null && prefs.getBoolean(MediaListener.PREF_NAV_EXIT, true), null);
        }
        pvNav.setVisibility(showNav ? View.VISIBLE : View.GONE);

        MediaMetadata md = mc == null ? null : mc.getMetadata();
        String title = null, sub = null;
        if (md != null) {
            title = first(md, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE);
            sub = first(md, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
        }
        String app = mc == null ? null : appLabel(mc.getPackageName());
        boolean hasMedia = mc != null;
        if (hasMedia) {
            pvTitle.setText(title != null ? title : (app != null ? app : "Playing"));
            pvSub.setText(sub != null ? sub : (app != null && title != null ? app : ""));
            pvSub.setVisibility(pvSub.getText().length() > 0 ? View.VISIBLE : View.GONE);
            PlaybackState st = mc.getPlaybackState();
            boolean playing = st != null && st.getState() == PlaybackState.STATE_PLAYING;
            pvPlay.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            pvPlay.setContentDescription(playing ? "Pause" : "Play");
            setArt(md, mc.getPackageName());
        } else {
            pvTitle.setText("Nothing playing");
            pvSub.setText("Play something and it shows up here");
            pvSub.setVisibility(View.VISIBLE);
            pvArtKey = null;
            pvArt.setImageResource(R.drawable.ic_tab_player);
            pvArt.setImageTintList(ColorStateList.valueOf(0xB3FFFFFF));
            pvArt.setScaleType(ImageView.ScaleType.CENTER);
            pvArt.setBackground(Ui.rounded(0x26FFFFFF, ui.dp(20)));
        }
        for (View v : new View[] { pvPrev, pvPlay, pvNext }) {
            v.setVisibility(hasMedia ? View.VISIBLE : View.GONE);
        }

        String d;
        if (!barOn) d = "The lock-screen player is off.";
        else if (showNav && hasMedia) d = "Navigating, with " + (app != null ? app : "media") + " playing.";
        else if (showNav) d = "Navigating. Your next turn shows above the player.";
        else if (hasMedia) d = "Now playing" + (app != null ? " on " + app : "") + ".";
        else d = "Live preview of the slim player.";
        previewDesc.setText(d);
        pvPill.setAlpha(barOn ? 1f : 0.45f);
    }

    private void setArt(MediaMetadata md, String pkg) {
        Bitmap bm = null;
        if (md != null) {
            bm = md.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (bm == null) bm = md.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (bm == null) bm = md.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
        }
        // getMetadata() returns a fresh copy each poll: key on what is shown, not the Bitmap object.
        Object key = pkg + "|" + (bm == null ? "icon" : bm.getWidth() + "x" + bm.getHeight() + "|"
                + md.getString(MediaMetadata.METADATA_KEY_TITLE));
        if (key.equals(pvArtKey)) return;
        pvArtKey = key;
        pvArt.setImageTintList(null);
        pvArt.setBackground(null);
        if (bm != null) {
            pvArt.setScaleType(ImageView.ScaleType.CENTER_CROP);
            pvArt.setImageBitmap(bm);
            return;
        }
        try {
            Drawable icon = getPackageManager().getApplicationIcon(pkg);
            pvArt.setScaleType(ImageView.ScaleType.FIT_CENTER);
            pvArt.setImageDrawable(icon);
        } catch (Exception e) {
            pvArt.setImageResource(R.drawable.ic_tab_player);
            pvArt.setImageTintList(ColorStateList.valueOf(0xB3FFFFFF));
            pvArt.setScaleType(ImageView.ScaleType.CENTER);
            pvArt.setBackground(Ui.rounded(0x26FFFFFF, ui.dp(20)));
        }
    }

    private static String first(MediaMetadata md, String... keys) {
        for (String k : keys) {
            CharSequence s = md.getText(k);
            if (s != null && s.toString().trim().length() > 0) return s.toString();
        }
        return null;
    }

    private String appLabel(String pkg) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private void masterChanged() {
        syncMaster();
        renderHero();
        renderPreview();
    }

    private void syncMaster() {
        boolean on = prefs.getBoolean(LockBarService.PREF_BAR_ENABLED, true);
        if (barRow != null && barRow.sw.isChecked() != on) barRow.sw.setChecked(on);
        if (barRowPlayer != null && barRowPlayer.sw.isChecked() != on) barRowPlayer.sw.setChecked(on);
    }

    // ------------------------------------------------------------ Player

    private void buildPlayer(LinearLayout col) {
        LinearLayout c = ui.card();
        c.addView(ui.title("Lock-screen player"));
        c.addView(ui.desc("A slim pill at the bottom of your lock screen instead of the large media card."));
        barRowPlayer = ui.switchRow("Show on the lock screen", "Title and play controls for what's playing",
                prefs, LockBarService.PREF_BAR_ENABLED, true, on -> masterChanged());
        c.addView(barRowPlayer.view, Ui.fullWidth(ui.dp(8)));
        col.addView(c);

        LinearLayout how = ui.card();
        how.addView(ui.title("Using the pill"));
        how.addView(bullet("Tap it, or swipe up, to show more controls. Tap again or swipe down to close."));
        how.addView(bullet("It steps aside for the notification list, quick settings, the volume panel "
                + "and the screensaver, and comes back after."));
        col.addView(how);

        LinearLayout sys = ui.card();
        sys.addView(ui.title("Android's own media card"));
        sys.addView(ui.desc("Turn it off so only the slim player is left."));
        TextView steps = ui.label("Settings > Security & privacy > More security & privacy > "
                + "Show media on lock screen: off.", ui.dim, 14);
        steps.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(8));
        sys.addView(ui.expander("How to hide it", steps), Ui.fullWidth(ui.dp(8)));
        sys.addView(steps);
        col.addView(sys);
    }

    private TextView bullet(String s) {
        TextView t = ui.label("•  " + s, ui.text, 15);
        t.setPadding(0, ui.dp(10), 0, 0);
        return t;
    }

    // ------------------------------------------------------------ Navigation

    private void buildNav(LinearLayout col) {
        LinearLayout nav = ui.card();
        nav.addView(ui.title("Turn-by-turn"));
        nav.addView(ui.desc("Shows your next turn above the player while you navigate."));
        Ui.Row waze = ui.switchRow("Waze", "Same, for Waze", prefs, MediaListener.PREF_WAZE, false,
                on -> MediaListener.rescan());
        Ui.Row exit = ui.switchRow("Show exit button", "\u00D7 on the turn row ends navigation (tap twice)",
                prefs, MediaListener.PREF_NAV_EXIT, true, on -> MediaListener.rescan());
        Ui.Row maps = ui.switchRow("Google Maps", "Turn, distance and arrival time", prefs,
                MediaListener.PREF_NAV, true, on -> {
                    Ui.setRowEnabled(waze, on);
                    Ui.setRowEnabled(exit, on);
                    MediaListener.rescan();
                });
        nav.addView(maps.view, Ui.fullWidth(ui.dp(8)));
        nav.addView(waze.view);
        nav.addView(exit.view);
        Ui.setRowEnabled(waze, maps.sw.isChecked());
        Ui.setRowEnabled(exit, maps.sw.isChecked());
        nav.addView(ui.note("Only reads Maps and Waze navigation notifications, nothing else."));
        col.addView(nav);

        LinearLayout card = ui.card();
        card.addView(ui.title("Maps' own lock-screen card"));
        card.addView(ui.desc("Hide it so the turn row isn't shown twice."));
        TextView hide = ui.label("Android can't let an app hide it for you.\n\n"
                + "1. Settings > Apps > Maps > Notifications > Navigation > Lock screen > "
                + "Don't show notifications at all.\n\n"
                + "2. Still there? In the same place turn off Live info, then Settings > Notifications > "
                + "Notifications on lock screen > Compact view.\n\n"
                + "Keep Maps notifications on, or the turn row has nothing to show.", ui.dim, 14);
        hide.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
        card.addView(ui.expander("Hide Maps' own lock-screen card", hide), Ui.fullWidth(ui.dp(8)));
        card.addView(hide);
        col.addView(card);
    }

    // ------------------------------------------------------------ Sleep

    private void buildSleep(LinearLayout col) {
        LinearLayout dts = ui.card();
        dts.addView(ui.title("Double-tap to sleep"));
        dts.addView(ui.desc("Double-tap empty space on your home screen to lock the phone."));
        dts.addView(ui.button("Add widget to home screen", true, v -> addWidget()), Ui.fullWidth(ui.dp(16)));
        dts.addView(ui.note("The widget is invisible. Resize it over the empty area that should react."));
        col.addView(dts);

        LinearLayout more = ui.card();
        more.addView(ui.title("Other ways to sleep"));
        more.addView(ui.desc("Also available: the \"Sleep\" Quick Settings tile and app shortcut "
                + "(long-press the app icon)."));
        col.addView(more);

        LinearLayout advCard = ui.card();
        advCard.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8));
        LinearLayout adv = ui.column();
        adv.addView(ui.switchRow("Show widget outline", "Helps while placing it", prefs,
                Sleep.PREF_OUTLINE, false, on -> SleepWidget.refreshAll(this)).view);
        adv.addView(ui.switchRow("Sleep icon in the app drawer", "For Quick Tap > Open app", prefs,
                Sleep.PREF_ICON, false, on -> getPackageManager().setComponentEnabledSetting(
                        new ComponentName(this, getPackageName() + ".SleepIcon"),
                        on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                           : PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                        PackageManager.DONT_KILL_APP)).view);
        adv.addView(ui.switchRow("Anywhere on the home screen", "Experimental", prefs,
                Sleep.PREF_DTS_HOME, false, null).view);
        adv.addView(ui.switchRow("On the lock screen", "Experimental", prefs,
                Sleep.PREF_DTS_LOCK, false, null).view);
        TextView caveat = ui.note("Experimental modes can't see where you tapped, so two quick taps "
                + "anywhere may lock the phone.");
        caveat.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), ui.dp(4));
        adv.addView(caveat);
        advCard.addView(ui.expander("Advanced", adv));
        advCard.addView(adv);
        col.addView(advCard);
    }

    // ------------------------------------------------------------ Settings

    private void buildSettings(LinearLayout col) {
        // ---- Updates: one row
        LinearLayout upd = ui.card();
        upd.setOrientation(LinearLayout.HORIZONTAL);
        upd.setGravity(Gravity.CENTER_VERTICAL);
        upd.setPadding(ui.dp(24), ui.dp(16), ui.dp(16), ui.dp(16));
        LinearLayout updText = ui.column();
        updTitle = ui.label("Build " + installedCode(), ui.text, 16);
        updSummary = ui.label("", ui.dim, 13);
        updSummary.setPadding(0, ui.dp(2), 0, 0);
        updText.addView(updTitle);
        updText.addView(updSummary);
        upd.addView(updText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        updButton = ui.smallButton("Check", false, v -> checkForUpdates());
        LinearLayout.LayoutParams ubl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ubl.leftMargin = ui.dp(12);
        upd.addView(updButton, ubl);
        col.addView(ui.sectionLabel("Updates"));
        col.addView(upd);

        // ---- About & diagnostics
        LinearLayout about = ui.card();
        about.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        about.addView(linkRow("About & diagnostics", "Version, permissions and the event log",
                v -> openDiagnostics()));
        about.addView(linkRow("Permissions", "Notification access and accessibility",
                v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())))));
        col.addView(ui.sectionLabel("About"));
        col.addView(about);
    }

    private LinearLayout linkRow(String title, String summary, View.OnClickListener click) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(64));
        row.setPadding(ui.dp(16), ui.dp(8), ui.dp(12), ui.dp(8));
        LinearLayout texts = ui.column();
        texts.addView(ui.label(title, ui.text, 16));
        TextView s = ui.label(summary, ui.dim, 13);
        s.setPadding(0, ui.dp(2), 0, 0);
        texts.addView(s);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(ui.chevron(ui.dim));
        row.setClickable(true);
        row.setFocusable(true);
        row.setForeground(new RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(ui.text, 0x1F)), null,
                Ui.rounded(Color.WHITE, ui.dp(20))));
        row.setOnClickListener(click);
        return row;
    }

    // ------------------------------------------------------------ hero

    private void renderHero() {
        boolean notif = Ui.notifAccess(this);
        boolean acc = Ui.a11yOn(this);
        boolean setup = !(notif && acc);
        if (lastSetup != null && lastSetup != setup && hero.getParent() != null
                && hero.getParent().getParent() instanceof View) {
            View scroll = (View) hero.getParent().getParent();
            scroll.post(() -> scroll.scrollTo(0, 0));
        }
        lastSetup = setup;
        hero.removeAllViews();
        if (notif && acc) {
            askedStep = 0;
            boolean on = prefs.getBoolean(LockBarService.PREF_BAR_ENABLED, true);
            hero.setBackground(Ui.rounded(ui.heroOn, ui.dp(36)));
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            ImageView badge = new ImageView(this);
            badge.setImageResource(on ? R.drawable.ic_check : R.drawable.ic_pause);
            badge.setImageTintList(ColorStateList.valueOf(ui.heroOn));
            badge.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            badge.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(ui.heroOnText);
            badge.setBackground(circle);
            row.addView(badge, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
            LinearLayout texts = ui.column();
            TextView t = ui.label(on ? "SlimMediaPlayer is active" : "SlimMediaPlayer is off", ui.heroOnText, 20);
            t.setTypeface(Ui.MEDIUM);
            texts.addView(t);
            TextView s = ui.label(on ? "Play something and lock your phone."
                    : "Turn on the lock-screen player below.", ui.heroOnText, 14);
            s.setAlpha(0.85f);
            s.setPadding(0, ui.dp(2), 0, 0);
            texts.addView(s);
            LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            tl.leftMargin = ui.dp(16);
            row.addView(texts, tl);
            hero.addView(row);
            return;
        }

        hero.setBackground(Ui.rounded(ui.heroSetup, ui.dp(36)));
        final int step = notif ? 2 : 1;
        if (askedStep != 0 && askedStep != step) askedStep = 0;
        // The restricted-settings app-op (android:access_restricted_settings) is not readable by apps
        // (SecurityException on the API 35 emulator), so only the "tried once, still off" rule is used.
        boolean blocked = askedStep == step;
        if (!notif && !acc) {
            TextView n = ui.label("Step " + step + " of 2", ui.heroSetupText, 13);
            n.setTypeface(Ui.MEDIUM);
            n.setAlpha(0.8f);
            n.setPadding(0, 0, 0, ui.dp(6));
            hero.addView(n);
        }
        TextView t = ui.label(step == 1 ? "Allow notification access" : "Turn on the accessibility service",
                ui.heroSetupText, 22);
        t.setTypeface(Ui.MEDIUM);
        hero.addView(t);
        TextView d = ui.label(step == 1 ? "Lets SlimMediaPlayer see what's playing and control it."
                : "Lets SlimMediaPlayer draw the player on the lock screen. It reads the lock screen's "
                + "layout, never your notifications or apps.", ui.heroSetupText, 14);
        d.setAlpha(0.85f);
        d.setPadding(0, ui.dp(6), 0, 0);
        hero.addView(d);
        String action = step == 1 ? Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS
                : Settings.ACTION_ACCESSIBILITY_SETTINGS;
        hero.addView(ui.button(step == 1 ? "Open notification access" : "Open accessibility settings", true,
                v -> {
                    askedStep = step;
                    open(new Intent(action));
                }), Ui.fullWidth(ui.dp(18)));
        if (blocked) {
            TextView h = ui.label("Android blocked this? Open App info, tap ⋮ (top right), then "
                    + "'Allow restricted settings', and try again.", ui.heroSetupText, 14);
            h.setPadding(0, ui.dp(16), 0, 0);
            hero.addView(h);
            hero.addView(ui.button("Open App info", false, v -> open(new Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + getPackageName())))),
                    Ui.fullWidth(ui.dp(12)));
        }
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            Toast.makeText(this, "Couldn't open that settings screen", Toast.LENGTH_SHORT).show();
        }
    }

    // ------------------------------------------------------------ double-tap widget

    private void addWidget() {
        boolean ok = false;
        try {
            AppWidgetManager awm = getSystemService(AppWidgetManager.class);
            if (awm != null && awm.isRequestPinAppWidgetSupported()) {
                ok = awm.requestPinAppWidget(new ComponentName(this, SleepWidget.class), null, null);
            }
        } catch (RuntimeException ignored) { }
        if (!ok) {
            Toast.makeText(this, "Long-press your home screen > Widgets > SlimMediaPlayer",
                    Toast.LENGTH_LONG).show();
        }
    }

    // ------------------------------------------------------------ updates

    private final Updater.Listener updateListener = new Updater.Listener() {
        @Override public void onState(Updater.State s) {
            updState = s;
            updTitle.setText("Build " + installedCode());
            switch (s) {
                case CHECKING: setUpdate("Checking…", "Check", false, false, null); break;
                case UP_TO_DATE: setUpdate("Up to date", "Check", false, true, v -> checkForUpdates()); break;
                case DOWNLOADING: setUpdate("Downloading…", "Install", true, false, null); break;
                case CONFIRM: setUpdate("Confirm the install prompt", "Install", true, false, null); break;
                case INSTALL_FAILED: setUpdate("Couldn't update. Try again.", "Check", false, true,
                        v -> checkForUpdates()); break;
                default: setUpdate("Couldn't check. Try again.", "Check", false, true, v -> checkForUpdates());
            }
        }
        @Override public void onAvailable(long latest, String apkUrl) {
            updState = null;
            updTitle.setText("Build " + latest + " available");
            setUpdate("You have build " + installedCode(), "Install", true, true, v -> installUpdate(apkUrl));
        }
    };

    private void setUpdate(String summary, String button, boolean filled, boolean enabled, View.OnClickListener l) {
        updSummary.setText(summary);
        updButton.setText(button);
        ui.restyle(updButton, filled);
        updButton.setEnabled(enabled);
        updButton.setAlpha(enabled ? 1f : 0.5f);
        updButton.setOnClickListener(l);
        if (l == null) updButton.setClickable(false);
    }

    private long installedCode() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    private void checkForUpdates() {
        Updater.check(this, installedCode(), updateListener);
    }

    private void installUpdate(String apkUrl) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            // One-time: Android needs "Install unknown apps" allowed for SlimMediaPlayer.
            updSummary.setText("Allow installs for SlimMediaPlayer, then tap Install again.");
            open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        Updater.install(this, apkUrl, updateListener);
    }
}
