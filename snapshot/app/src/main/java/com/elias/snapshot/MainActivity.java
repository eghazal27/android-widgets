package com.elias.snapshot;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.StatusBarManager;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.database.ContentObserver;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.Settings;
import android.text.format.DateUtils;
import android.util.LruCache;
import android.util.Size;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * The app: one Activity, a bottom navigation bar with four tabs (Capture, Gallery, Options,
 * Settings), one page view per tab kept alive and shown / hidden. Same design language as
 * SlimMediaPlayer (Ui.java). Framework views only. The event log lives in DiagnosticsActivity.
 */
public class MainActivity extends Activity {

    static final String PREF_TAB = "ui_tab";
    static final String EXTRA_TAB = "tab";
    private static final String STATE_TAB = "tab";
    static final int CAPTURE = 0, GALLERY = 1, OPTIONS = 2, SETTINGS = 3;
    private static final String[] TAB_TITLES = { "Capture", "Gallery", "Options", "Settings" };
    private static final int[] TAB_ICONS = { R.drawable.ic_tab_capture, R.drawable.ic_tab_gallery,
            R.drawable.ic_tab_options, R.drawable.ic_tab_settings };
    private static final int GRID_COLS = 3;
    private static final int GROUP_PREVIEW = 6;   // thumbnails per app before "Show all"
    private static final int GALLERY_LIMIT = 300;
    private static final float THUMB_RATIO = 1.7f;   // height / width of a gallery cell

    private Ui ui;
    private SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final View[] pages = new View[TAB_TITLES.length];
    private final ScrollView[] scrolls = new ScrollView[TAB_TITLES.length];
    private final TextView[] headExtras = new TextView[TAB_TITLES.length];
    private final LinearLayout[] tabItems = new LinearLayout[TAB_TITLES.length];
    private final FrameLayout[] tabPills = new FrameLayout[TAB_TITLES.length];
    private final ImageView[] tabIcons = new ImageView[TAB_TITLES.length];
    private final TextView[] tabLabels = new TextView[TAB_TITLES.length];
    private int tab = -1;
    private boolean backRegistered;
    private boolean resumed;
    private final OnBackInvokedCallback backToFirst = () -> select(CAPTURE);

    // Capture
    private LinearLayout hero;
    private TextView shootButton;
    private Ui.Row rowButton, rowShake, rowNotif;
    /** Setup step whose settings button was tapped (1 / 2); 0 = none. Shows the restricted-settings help. */
    private int askedStep;
    private boolean askedNotif;

    // Gallery
    private LinearLayout galleryCol;
    private final Set<String> expanded = new HashSet<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final LruCache<Long, Bitmap> thumbs = new LruCache<Long, Bitmap>(24 * 1024 * 1024) {
        @Override protected int sizeOf(Long k, Bitmap b) { return b.getByteCount(); }
    };
    private int galleryGen;
    private final Runnable galleryReload = this::loadGallery;
    private final ContentObserver mediaObserver = new ContentObserver(main) {
        @Override public void onChange(boolean self) {
            main.removeCallbacks(galleryReload);
            main.postDelayed(galleryReload, 600);
        }
    };

    // Options
    private View jpegQuality;
    private LinearLayout buttonLook;
    private TextView foldersSummary;

    // Settings
    private TextView updTitle, updSummary, updButton;

    static void openSetup(Context ctx) {
        ctx.startActivity(new Intent(ctx, MainActivity.class).putExtra(EXTRA_TAB, CAPTURE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        prefs = getSharedPreferences(SnapService.PREFS, MODE_PRIVATE);
        ui = new Ui(this);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(ui.bg);
        FrameLayout content = new FrameLayout(this);
        root.addView(content, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        pages[CAPTURE] = page(CAPTURE, this::buildCapture, R.drawable.ic_diagnostics, "Diagnostics", v -> openDiagnostics());
        pages[GALLERY] = page(GALLERY, this::buildGallery, R.drawable.ic_refresh, "Refresh", v -> loadGallery());
        pages[OPTIONS] = page(OPTIONS, this::buildOptions, R.drawable.ic_diagnostics, "Diagnostics", v -> openDiagnostics());
        pages[SETTINGS] = page(SETTINGS, this::buildSettings, R.drawable.ic_diagnostics, "Diagnostics", v -> openDiagnostics());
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
        if (savedInstanceState != null) start = savedInstanceState.getInt(STATE_TAB, CAPTURE);
        else if (getIntent().hasExtra(EXTRA_TAB)) start = getIntent().getIntExtra(EXTRA_TAB, CAPTURE);
        else if (!serviceOn()) start = CAPTURE;   // setup first
        else start = prefs.getInt(PREF_TAB, CAPTURE);
        select(Math.max(0, Math.min(TAB_TITLES.length - 1, start)));

        checkForUpdates();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.hasExtra(EXTRA_TAB)) select(intent.getIntExtra(EXTRA_TAB, CAPTURE));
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
        renderCapture();
        getContentResolver().registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver);
        if (tab == GALLERY) loadGallery();
    }

    @Override
    protected void onPause() {
        resumed = false;
        getContentResolver().unregisterContentObserver(mediaObserver);
        main.removeCallbacks(galleryReload);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        io.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (SnapService.instance != null) SnapService.instance.applySettings();
        renderCapture();
    }

    // ------------------------------------------------------------ scaffold

    /** A tab page: fixed header (big title, optional note, one action), then a scrolling column. */
    private View page(int index, Consumer<LinearLayout> build, int actionIcon, String actionDesc,
                      View.OnClickListener actionClick) {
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
        TextView extra = ui.label("", ui.dim, 15);
        extra.setLineSpacing(0, 1f);
        extra.setVisibility(View.GONE);
        LinearLayout.LayoutParams el = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        el.rightMargin = ui.dp(8);
        head.addView(extra, el);
        headExtras[index] = extra;
        ImageView action = new ImageView(this);
        action.setImageResource(actionIcon);
        action.setImageTintList(ColorStateList.valueOf(ui.text));
        action.setScaleType(ImageView.ScaleType.CENTER);
        action.setContentDescription(actionDesc);
        action.setTooltipText(actionDesc);
        action.setBackground(new RippleDrawable(ColorStateList.valueOf(Ui.withAlpha(ui.text, 0x22)), null,
                Ui.rounded(Color.WHITE, ui.dp(24))));
        action.setClickable(true);
        action.setFocusable(true);
        action.setOnClickListener(actionClick);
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
        scrolls[index] = scroll;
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
        // TalkBack: a row of tabs, "n of 4".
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
        // Back from any other tab returns to Capture; on Capture it leaves the app as usual.
        OnBackInvokedDispatcher d = getOnBackInvokedDispatcher();
        if (index != CAPTURE && !backRegistered) {
            d.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, backToFirst);
            backRegistered = true;
        } else if (index == CAPTURE && backRegistered) {
            d.unregisterOnBackInvokedCallback(backToFirst);
            backRegistered = false;
        }
        if (index == GALLERY && resumed) loadGallery();
        if (changed) {
            View t = pages[index];
            t.setAlpha(0f);
            t.animate().alpha(1f).setDuration(150).start();
            t.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
        }
    }

    private void openDiagnostics() {
        startActivity(new Intent(this, DiagnosticsActivity.class));
    }

    private void open(Intent i) {
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            Toast.makeText(this, "Couldn't open that screen", Toast.LENGTH_SHORT).show();
        }
    }

    private boolean serviceOn() {
        return SnapService.instance != null || Ui.a11yOn(this);
    }

    private boolean notifAllowed() {
        return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private void settingChanged(String key, Object value) {
        EventLog.add(this, "setting: " + key + "=" + value);
        if (SnapService.instance != null) SnapService.instance.applySettings();
    }

    // ------------------------------------------------------------ Capture

    private void buildCapture(LinearLayout col) {
        hero = ui.box(ui.heroOn, 36);
        col.addView(hero);

        // ---- Take one now
        LinearLayout now = ui.card();
        now.addView(ui.title("Take a screenshot"));
        now.addView(ui.desc("Snapshot steps aside and captures the screen behind it."));
        shootButton = ui.button("Take screenshot now", true, v -> shootNow());
        now.addView(shootButton, Ui.fullWidth(ui.dp(16)));
        col.addView(now);

        // ---- Ways to capture
        col.addView(ui.sectionLabel("Ways to capture"));
        LinearLayout ways = ui.card();
        ways.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8));
        rowButton = ui.switchRow("Floating button", "A small round button over your apps. Tap to capture, "
                + "drag to move.", prefs, SnapService.PREF_BUTTON, true, on -> {
                    settingChanged(SnapService.PREF_BUTTON, on);
                    renderCapture();
                });
        ways.addView(rowButton.view);
        rowShake = ui.switchRow("Shake to capture", "Shake the phone twice, firmly. Off while the screen is off.",
                prefs, SnapService.PREF_SHAKE, false, on -> {
                    settingChanged(SnapService.PREF_SHAKE, on);
                    renderCapture();
                });
        ways.addView(rowShake.view);
        rowNotif = ui.switchRow("Notification action", "A silent notification with a Capture button.",
                prefs, SnapService.PREF_NOTIF, true, on -> {
                    settingChanged(SnapService.PREF_NOTIF, on);
                    if (on && !notifAllowed()) requestNotif();
                    renderCapture();
                });
        ways.addView(rowNotif.view);

        // Quick Settings tile: info + "Add" (system prompt).
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.HORIZONTAL);
        tile.setGravity(Gravity.CENTER_VERTICAL);
        tile.setMinimumHeight(ui.dp(64));
        tile.setPadding(0, ui.dp(8), 0, ui.dp(8));
        LinearLayout tt = ui.column();
        tt.addView(ui.label("Quick Settings tile", ui.text, 16));
        TextView ts = ui.label("Swipe down twice and tap “Snapshot”. Or edit your tiles and add it.", ui.dim, 13);
        ts.setPadding(0, ui.dp(2), 0, 0);
        tt.addView(ts);
        tile.addView(tt, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        al.leftMargin = ui.dp(12);
        TextView add = ui.smallButton("Add", false, v -> addTile());
        add.setContentDescription("Add Quick Settings tile");
        tile.addView(add, al);
        ways.addView(tile);
        col.addView(ways);
    }

    private void shootNow() {
        SnapService s = SnapService.instance;
        if (s == null) {
            Toast.makeText(this, serviceOn() ? "Snapshot's service is starting. Try again in a moment."
                    : "Turn on the accessibility service first.", Toast.LENGTH_SHORT).show();
            return;
        }
        EventLog.add(this, "app: take screenshot now");
        moveTaskToBack(true);
        s.captureDelayed("app", 900);
    }

    private void addTile() {
        StatusBarManager sbm = getSystemService(StatusBarManager.class);
        if (sbm == null) return;
        try {
            sbm.requestAddTileService(new ComponentName(this, CaptureTile.class), getString(R.string.tile_label),
                    Icon.createWithResource(this, android.R.drawable.ic_menu_camera), getMainExecutor(), result -> {
                        String m = result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED
                                ? "The Snapshot tile is already in Quick Settings."
                                : result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                                ? "Tile added." : null;
                        EventLog.add(this, "tile: add request result " + result);
                        if (m != null) Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
                    });
        } catch (RuntimeException e) {
            Toast.makeText(this, "Edit Quick Settings and drag “Snapshot” in.", Toast.LENGTH_LONG).show();
        }
    }

    private void requestNotif() {
        askedNotif = true;
        if (!shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)
                && prefs.getBoolean("notif_asked", false)) {
            // Denied for good: only the system screen can change it.
            open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
            return;
        }
        prefs.edit().putBoolean("notif_asked", true).apply();
        requestPermissions(new String[] { Manifest.permission.POST_NOTIFICATIONS }, 1);
    }

    private void renderCapture() {
        if (hero == null) return;
        boolean acc = serviceOn();
        boolean wantNotif = prefs.getBoolean(SnapService.PREF_NOTIF, true);
        boolean notif = notifAllowed();
        hero.removeAllViews();
        shootButton.setAlpha(acc ? 1f : 0.5f);

        if (acc && (notif || !wantNotif)) {
            askedStep = 0;
            List<String> ways = new ArrayList<>();
            if (prefs.getBoolean(SnapService.PREF_BUTTON, true)) ways.add("floating button");
            if (prefs.getBoolean(SnapService.PREF_SHAKE, false)) ways.add("shake");
            if (wantNotif) ways.add("notification");
            ways.add("Quick Settings tile");
            hero.setBackground(Ui.rounded(ui.heroOn, ui.dp(36)));
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            ImageView badge = new ImageView(this);
            badge.setImageResource(R.drawable.ic_check);
            badge.setImageTintList(ColorStateList.valueOf(ui.heroOn));
            badge.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            badge.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            GradientDrawable circle = new GradientDrawable();
            circle.setShape(GradientDrawable.OVAL);
            circle.setColor(ui.heroOnText);
            badge.setBackground(circle);
            row.addView(badge, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));
            LinearLayout texts = ui.column();
            TextView t = ui.label("Snapshot is ready", ui.heroOnText, 20);
            t.setTypeface(Ui.MEDIUM);
            texts.addView(t);
            StringBuilder sb = new StringBuilder("Capture with the ");
            for (int i = 0; i < ways.size(); i++) {
                if (i > 0) sb.append(i == ways.size() - 1 ? " or " : ", ");
                sb.append(ways.get(i));
            }
            TextView s = ui.label(sb.append('.').toString(), ui.heroOnText, 14);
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
        final int step = acc ? 2 : 1;
        if (askedStep != 0 && askedStep != step) askedStep = 0;
        boolean blocked = askedStep == step && step == 1;
        TextView n = ui.label("Step " + step + " of 2", ui.heroSetupText, 13);
        n.setTypeface(Ui.MEDIUM);
        n.setAlpha(0.8f);
        n.setPadding(0, 0, 0, ui.dp(6));
        hero.addView(n);
        TextView t = ui.label(step == 1 ? "Turn on the accessibility service" : "Allow notifications",
                ui.heroSetupText, 22);
        t.setTypeface(Ui.MEDIUM);
        hero.addView(t);
        TextView d = ui.label(step == 1
                ? "Snapshot uses it to take screenshots without a prompt. It only reads which app is in "
                + "front (to name the folder), never what's on the screen."
                : "For the silent “Snapshot ready” notification with its Capture button.",
                ui.heroSetupText, 14);
        d.setAlpha(0.85f);
        d.setPadding(0, ui.dp(6), 0, 0);
        hero.addView(d);
        if (step == 1) {
            hero.addView(ui.button("Open accessibility settings", true, v -> {
                askedStep = 1;
                open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
            }), Ui.fullWidth(ui.dp(18)));
        } else {
            hero.addView(ui.button("Allow notifications", true, v -> requestNotif()), Ui.fullWidth(ui.dp(18)));
            hero.addView(ui.button("Not now", false, v -> {
                prefs.edit().putBoolean(SnapService.PREF_NOTIF, false).apply();
                rowNotif.sw.setInitial(false);
                rowNotif.view.setStateDescription("Off");
                settingChanged(SnapService.PREF_NOTIF, false);
                renderCapture();
            }), Ui.fullWidth(ui.dp(10)));
        }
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

    // ------------------------------------------------------------ Gallery

    private void buildGallery(LinearLayout col) {
        galleryCol = col;
    }

    static final class Shot {
        long id;
        Uri uri;
        String name, folder, mime;
        long dateMs;
    }

    /** Reads this app's captures (Pictures/Snapshot/...) off the main thread, then redraws the grid. */
    private void loadGallery() {
        main.removeCallbacks(galleryReload);
        final int gen = ++galleryGen;
        io.execute(() -> {
            List<Shot> list = queryShots();
            main.post(() -> { if (gen == galleryGen && !isDestroyed()) renderGallery(list); });
        });
    }

    private List<Shot> queryShots() {
        List<Shot> out = new ArrayList<>();
        Uri coll = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] proj = { MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH, MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.MIME_TYPE };
        Bundle q = new Bundle();
        q.putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION,
                MediaStore.Images.Media.RELATIVE_PATH + " LIKE ?");
        q.putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS,
                new String[] { Saver.ROOT + "/%" });
        q.putStringArray(android.content.ContentResolver.QUERY_ARG_SORT_COLUMNS,
                new String[] { MediaStore.Images.Media.DATE_ADDED });
        q.putInt(android.content.ContentResolver.QUERY_ARG_SORT_DIRECTION,
                android.content.ContentResolver.QUERY_SORT_DIRECTION_DESCENDING);
        q.putInt(android.content.ContentResolver.QUERY_ARG_LIMIT, GALLERY_LIMIT);
        try (Cursor c = getContentResolver().query(coll, proj, q, null)) {
            if (c == null) return out;
            while (c.moveToNext()) {
                Shot s = new Shot();
                s.id = c.getLong(0);
                s.uri = ContentUris.withAppendedId(coll, s.id);
                s.name = c.getString(1);
                String rel = c.getString(2);
                String f = rel == null ? "" : rel;
                if (f.startsWith(Saver.ROOT)) f = f.substring(Saver.ROOT.length());
                while (f.startsWith("/")) f = f.substring(1);
                while (f.endsWith("/")) f = f.substring(0, f.length() - 1);
                s.folder = f.isEmpty() ? "Snapshot" : f;
                s.dateMs = c.getLong(3) * 1000L;
                s.mime = c.getString(4);
                out.add(s);
            }
        } catch (RuntimeException e) {
            EventLog.add(this, "ERROR gallery query: " + e.getClass().getSimpleName());
        }
        return out;
    }

    private void renderGallery(List<Shot> shots) {
        galleryCol.removeAllViews();
        TextView extra = headExtras[GALLERY];
        extra.setText(shots.isEmpty() ? "" : shots.size() + (shots.size() == 1 ? " shot" : " shots"));
        extra.setVisibility(shots.isEmpty() ? View.GONE : View.VISIBLE);
        if (shots.isEmpty()) {
            LinearLayout empty = ui.card();
            empty.setGravity(Gravity.CENTER_HORIZONTAL);
            empty.setPadding(ui.dp(24), ui.dp(32), ui.dp(24), ui.dp(24));
            ImageView ic = new ImageView(this);
            ic.setImageResource(R.drawable.ic_tab_gallery);
            ic.setImageTintList(ColorStateList.valueOf(ui.primary));
            ic.setScaleType(ImageView.ScaleType.CENTER);
            ic.setBackground(Ui.rounded(Ui.withAlpha(ui.primary, 0x26), ui.dp(28)));
            ic.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            empty.addView(ic, new LinearLayout.LayoutParams(ui.dp(56), ui.dp(56)));
            TextView t = ui.title("No screenshots yet");
            t.setGravity(Gravity.CENTER);
            t.setPadding(0, ui.dp(16), 0, 0);
            empty.addView(t);
            TextView d = ui.desc("Your captures show up here, sorted by app.");
            d.setGravity(Gravity.CENTER);
            empty.addView(d);
            empty.addView(ui.button("Go to Capture", false, v -> select(CAPTURE)), Ui.fullWidth(ui.dp(20)));
            galleryCol.addView(empty);
            return;
        }
        // Group by folder, groups ordered by their newest capture (the list is newest first).
        Map<String, List<Shot>> groups = new LinkedHashMap<>();
        for (Shot s : shots) {
            List<Shot> g = groups.get(s.folder);
            if (g == null) groups.put(s.folder, g = new ArrayList<>());
            g.add(s);
        }
        for (Map.Entry<String, List<Shot>> e : groups.entrySet()) galleryCol.addView(groupCard(e.getKey(), e.getValue()));
    }

    private View groupCard(String folder, List<Shot> list) {
        LinearLayout card = ui.card();
        card.setLayoutTransition(null);
        card.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(ui.dp(4), 0, ui.dp(4), ui.dp(12));
        TextView name = ui.title(folder);
        name.setTextSize(17);
        name.setAccessibilityHeading(true);
        Ui.ellipsize(name);
        head.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView count = ui.label(String.valueOf(list.size()), ui.dim, 14);
        count.setContentDescription(list.size() + (list.size() == 1 ? " screenshot" : " screenshots"));
        head.addView(count);
        card.addView(head);

        boolean all = expanded.contains(folder);
        int show = all ? list.size() : Math.min(GROUP_PREVIEW, list.size());
        int gap = ui.dp(6);
        LinearLayout row = null;
        for (int i = 0; i < show; i++) {
            if (i % GRID_COLS == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                card.addView(row, Ui.fullWidth(i == 0 ? 0 : gap));
            }
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i % GRID_COLS != 0) lp.leftMargin = gap;
            row.addView(thumb(list.get(i)), lp);
        }
        if (row != null) {   // pad the last row so cells keep their size
            for (int k = show % GRID_COLS; k != 0 && k < GRID_COLS; k++) {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, 1, 1f);
                lp.leftMargin = gap;
                row.addView(new View(this), lp);
            }
        }
        if (list.size() > GROUP_PREVIEW) {
            TextView more = ui.button(all ? "Show less" : "Show all " + list.size(), false, v -> {
                if (!expanded.remove(folder)) expanded.add(folder);
                loadGallery();
            });
            more.setMinHeight(ui.dp(44));
            card.addView(more, Ui.fullWidth(ui.dp(12)));
        }
        return card;
    }

    /** Portrait (phone-shaped), rounded thumbnail; loads in the background (cached). */
    private View thumb(Shot s) {
        ImageView iv = new ImageView(this) {
            @Override protected void onMeasure(int w, int h) {
                super.onMeasure(w, w);
                setMeasuredDimension(getMeasuredWidth(), Math.round(getMeasuredWidth() * THUMB_RATIO));
            }
        };
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackground(Ui.rounded(ui.night ? Ui.blend(ui.card, ui.bg, 0.5f) : getColor(android.R.color.system_neutral1_100), ui.dp(14)));
        iv.setOutlineProvider(ViewOutlineProvider.BACKGROUND);
        iv.setClipToOutline(true);
        iv.setForeground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, Ui.rounded(Color.WHITE, ui.dp(14))));
        iv.setContentDescription("Screenshot from " + s.folder + ", " + when(s.dateMs));
        iv.setClickable(true);
        iv.setFocusable(true);
        iv.setOnClickListener(v -> openShot(s));
        Bitmap cached = thumbs.get(s.id);
        if (cached != null) {
            iv.setImageBitmap(cached);
        } else {
            final int gen = galleryGen;
            io.execute(() -> {
                if (gen != galleryGen) return;
                Bitmap b = null;
                try {
                    b = getContentResolver().loadThumbnail(s.uri, new Size(ui.dp(128), Math.round(ui.dp(128) * THUMB_RATIO)), null);
                } catch (Exception ignored) { }
                if (b == null) return;
                thumbs.put(s.id, b);
                final Bitmap fb = b;
                main.post(() -> iv.setImageBitmap(fb));
            });
        }
        return iv;
    }

    private String when(long ms) {
        return DateUtils.formatDateTime(this, ms, DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME
                | DateUtils.FORMAT_ABBREV_MONTH);
    }

    /** A card over the gallery: the screenshot, where / when, and Open / Share / Crop / Delete. */
    private void openShot(Shot s) {
        Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout box = ui.box(ui.card, 28);
        box.setLayoutTransition(null);
        box.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
        ImageView img = new ImageView(this);
        img.setScaleType(ImageView.ScaleType.FIT_CENTER);
        img.setAdjustViewBounds(true);
        img.setMaxHeight(Math.round(getResources().getDisplayMetrics().heightPixels * 0.55f));
        img.setContentDescription("Screenshot from " + s.folder);
        img.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View v, android.graphics.Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), ui.dp(16));
            }
        });
        img.setClipToOutline(true);
        Bitmap small = thumbs.get(s.id);
        if (small != null) img.setImageBitmap(small);
        LinearLayout.LayoutParams il = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        il.gravity = Gravity.CENTER_HORIZONTAL;
        box.addView(img, il);
        io.execute(() -> {
            Bitmap b = null;
            try { b = getContentResolver().loadThumbnail(s.uri, new Size(1080, 2400), null); } catch (Exception ignored) { }
            final Bitmap fb = b;
            if (fb != null) main.post(() -> img.setImageBitmap(fb));
        });
        TextView t = ui.title(s.folder);
        t.setPadding(ui.dp(4), ui.dp(16), ui.dp(4), 0);
        box.addView(t);
        TextView d = ui.desc(when(s.dateMs) + " · " + s.name);
        d.setPadding(ui.dp(4), ui.dp(2), ui.dp(4), 0);
        box.addView(d);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        String mime = s.mime != null ? s.mime : "image/png";
        row.addView(ui.smallButton("Open", true, v -> {
            dlg.dismiss();
            open(new Intent(Intent.ACTION_VIEW).setDataAndType(s.uri, mime)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
        }), weighted(0));
        row.addView(ui.smallButton("Share", false, v -> {
            dlg.dismiss();
            Intent send = new Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, s.uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            send.setClipData(ClipData.newRawUri("", s.uri));
            open(Intent.createChooser(send, null));
        }), weighted(ui.dp(6)));
        row.addView(ui.smallButton("Crop", false, v -> {
            dlg.dismiss();
            open(new Intent(this, CropActivity.class).setData(s.uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION));
        }), weighted(ui.dp(6)));
        TextView del = ui.smallButton("Delete", false, null);
        del.setOnClickListener(v -> {
            if (!"Delete?".contentEquals(del.getText())) {   // first tap arms, second deletes
                del.setText("Delete?");
                del.setContentDescription("Tap again to delete");
                ui.restyle(del, true);
                return;
            }
            dlg.dismiss();
            boolean ok = Saver.delete(this, s.uri);
            thumbs.remove(s.id);
            Toast.makeText(this, ok ? "Deleted" : "Couldn't delete", Toast.LENGTH_SHORT).show();
            loadGallery();
        });
        row.addView(del, weighted(ui.dp(6)));
        for (int i = 0; i < row.getChildCount(); i++) ((TextView) row.getChildAt(i)).setPadding(ui.dp(4), 0, ui.dp(4), 0);
        box.addView(row, Ui.fullWidth(ui.dp(16)));

        dlg.setContentView(box);
        Window w = dlg.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setLayout(getResources().getDisplayMetrics().widthPixels - ui.dp(32), ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        dlg.show();
    }

    private static LinearLayout.LayoutParams weighted(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = leftMargin;
        return lp;
    }

    // ------------------------------------------------------------ Options

    private void buildOptions(LinearLayout col) {
        // ---- Saving
        col.addView(ui.sectionLabel("Saving"));
        LinearLayout save = ui.card();
        save.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(12));
        Ui.Row folders = ui.switchRow("Sort into app folders", "", prefs, Saver.PREF_FOLDERS, true, on -> {
            settingChanged(Saver.PREF_FOLDERS, on);
            renderOptions();
        });
        foldersSummary = folders.summary;
        save.addView(folders.view);
        save.addView(ui.choiceRow("File format", "PNG keeps every pixel; JPEG files are much smaller.",
                new String[] { "PNG", "JPEG" }, new int[] { Saver.FORMAT_PNG, Saver.FORMAT_JPEG },
                prefs, Saver.PREF_FORMAT, Saver.FORMAT_PNG, v -> {
                    settingChanged(Saver.PREF_FORMAT, v == Saver.FORMAT_JPEG ? "jpeg" : "png");
                    renderOptions();
                }));
        jpegQuality = ui.choiceRow("JPEG quality", null, new String[] { "High", "Medium", "Low" },
                new int[] { 95, 85, 70 }, prefs, Saver.PREF_QUALITY, 95,
                v -> settingChanged(Saver.PREF_QUALITY, v));
        save.addView(jpegQuality);
        col.addView(save);

        // ---- After a capture
        col.addView(ui.sectionLabel("After a capture"));
        LinearLayout after = ui.card();
        after.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(8));
        after.addView(ui.switchRow("Preview card", "A thumbnail with Crop, Share, Delete and Edit, for 5 seconds. "
                + "Swipe it away to dismiss.", prefs, SnapService.PREF_PREVIEW, true,
                on -> settingChanged(SnapService.PREF_PREVIEW, on)).view);
        col.addView(after);

        // ---- Floating button look
        col.addView(ui.sectionLabel("Floating button"));
        buttonLook = ui.card();
        buttonLook.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(12));
        buttonLook.addView(ui.choiceRow("Size", null, new String[] { "Small", "Medium", "Large" },
                new int[] { 36, 44, 56 }, prefs, SnapService.PREF_BTN_SIZE, 44,
                v -> settingChanged(SnapService.PREF_BTN_SIZE, v)));
        buttonLook.addView(ui.choiceRow("Opacity", null, new String[] { "Faint", "Normal", "Solid" },
                new int[] { 35, 60, 90 }, prefs, SnapService.PREF_BTN_ALPHA, 60,
                v -> settingChanged(SnapService.PREF_BTN_ALPHA, v)));
        TextView hint = ui.note("Drag the button to move it; it snaps to the nearest edge. It hides on the "
                + "lock screen and while a capture is running.");
        hint.setPadding(0, ui.dp(8), 0, 0);
        buttonLook.addView(hint);
        col.addView(buttonLook);
        renderOptions();
    }

    private void renderOptions() {
        if (jpegQuality == null) return;
        boolean folders = prefs.getBoolean(Saver.PREF_FOLDERS, true);
        foldersSummary.setText(folders ? "Pictures/Snapshot/<app name>/" : "Everything in Pictures/Snapshot/");
        jpegQuality.setVisibility(prefs.getInt(Saver.PREF_FORMAT, Saver.FORMAT_PNG) == Saver.FORMAT_JPEG
                ? View.VISIBLE : View.GONE);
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

        // ---- Permissions
        LinearLayout perms = ui.card();
        perms.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        perms.addView(linkRow("Accessibility service", "Turn Snapshot's capture service on or off",
                v -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        perms.addView(linkRow("Notifications", "The silent “Snapshot ready” notification",
                v -> open(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()))));
        perms.addView(linkRow("App info", "Permissions, and 'Allow restricted settings' if Android blocks the service",
                v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())))));
        col.addView(ui.sectionLabel("Permissions"));
        col.addView(perms);

        // ---- About
        LinearLayout about = ui.card();
        about.setPadding(ui.dp(8), ui.dp(8), ui.dp(8), ui.dp(8));
        about.addView(linkRow("About & diagnostics", "Version, status and the event log", v -> openDiagnostics()));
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

    // ------------------------------------------------------------ updates

    private final Updater.Listener updateListener = new Updater.Listener() {
        @Override public void onStatus(String m) {
            if (updSummary == null) return;
            updSummary.setText(m);
            boolean busy = m.startsWith("Checking") || m.startsWith("Downloading") || m.startsWith("Installing");
            if (!busy) {
                updTitle.setText("Build " + installedCode());
                setUpdate("Check", false, true, v -> checkForUpdates());
            } else {
                setUpdate(updButton.getText().toString(), false, false, null);
            }
        }
        @Override public void onAvailable(long latest, String apkUrl) {
            updTitle.setText("Build " + latest + " available");
            updSummary.setText("You have build " + installedCode());
            setUpdate("Install", true, true, v -> installUpdate(apkUrl));
        }
    };

    private void setUpdate(String button, boolean filled, boolean enabled, View.OnClickListener l) {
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
            // One-time: Android needs "Install unknown apps" allowed for Snapshot.
            updSummary.setText("Allow installs for Snapshot, then tap Install again.");
            open(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        Updater.install(this, apkUrl, updateListener);
    }
}
