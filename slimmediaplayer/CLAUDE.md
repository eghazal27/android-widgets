# SlimMediaPlayer (formerly LockBar)

Display name SlimMediaPlayer. Internals keep the old name on purpose:
package `com.elias.lockbar` (changing it = a different app, lost permissions,
broken self-update), class names, and the `lockbar-latest` release / `lockbar.apk`
asset that installed builds update from.

Goal: replace the Pixel's large lock-screen media card with a slim bar
(title + prev / play-pause / next) **on the main lock screen**, not the widget hub.
Since build 113 it is a compact pill fixed at the bottom of the lock screen (Samsung
"Now Bar" style), see "After build 112" at the end; older sections are history.

Device: Pixel 10, Android 17 QPR2 (stock, not rooted). Owner: Elias.

## Approach
- `MediaListener` — empty NotificationListenerService; its grant lets us call
  `MediaSessionManager.getActiveSessions()` and control other apps' sessions.
- `LockBarService` — AccessibilityService that adds a `TYPE_ACCESSIBILITY_OVERLAY`
  window while `KeyguardManager.isKeyguardLocked()` and a session exists.
- System card is turned off separately: Settings > Security & privacy >
  More security & privacy > Show media on lock screen = off.
- No dependencies, plain Java + framework APIs.

## What this spike must answer (go/no-go)
1. Do taps on the overlay register while locked? Look for `TAP ... locked=true` in the app's event log.
2. Do transport controls work for a cast session (`playbackType=REMOTE/cast`)?
3. Does the bar appear on face-unlock wake without flicker?

Only after these pass: design the real bar (mockup first), album art, AOD handling,
auto-avoid clock/notifications, Compose rewrite if worth it.

## Build / run
No Android Studio: GitHub Actions builds every push to `slimmediaplayer/**`
(`.github/workflows/slimmediaplayer.yml`) and publishes the APK to the
`lockbar-latest` release. Install once from that release page; afterwards use "Check for updates" in the app
(`Updater`: reads `versionCode=N` from the release notes, installs via PackageInstaller).
Signed with the committed debug key (`app/debug.keystore`, debug-only) so
new builds install as updates.

Test results show inside the app (on-device event log via `EventLog`);
`adb logcat -s LockBar` (log tag unchanged) also works when a PC is around.

## Lock-screen awareness (after the build-102 recording)
The accessibility service now has `canRetrieveWindowContent`, `flagReportViewIds`
and `flagRetrieveInteractiveWindows`. `LockBarService.scanSysui()` walks SystemUI's
windows / node tree and reads **ids, class names and bounds only, never text**.
Nothing here was compiled or run on a device yet: treat the heuristics as a first guess
and tune them from the in-app log.

- Cost control: the XML only asks for `typeWindowStateChanged|typeWindowsChanged`.
  `typeWindowContentChanged` is added with `setServiceInfo` only while the bar may show
  (awake + locked + session), SystemUI events only, at most one scan per 120 ms, max 600
  nodes, one settle scan 450 ms later, and a 700 ms poll only while the bar is hidden by a scan.
- Shade / QS / bouncer (`shadeScan`), tightened after build 104 (prefer the bar briefly over
  the shade to the bar missing from the lock screen): >= 4 toggles (checkable / `Switch` /
  `qs_tile`) centred in the top 45% of the screen, toggles with lock-screen ids
  (`NOT_TILE_IDS`: affordance, shortcut, keyguard...) or lower down never count (the two bottom
  shortcuts, ringer mode + flashlight, are toggles); or a `QS_IDS` node that is wide, >= 32 dp
  tall and starts in the top 60%; or a `BOUNCER_IDS` container >= 20% of the screen tall, or
  >= 6 keypad ids (`key0`..`key9`). The old pane-title detector (`trackShade`, `shadePane`)
  is only used when the tree can't be read.
- Keyguard covered (`kgLeaving`): an application window covering >= 70% of the screen, after
  the normal state was seen once. A missing / resized system window no longer counts.
- Hidden for any of these = "parked": window stays attached, INVISIBLE and
  `FLAG_NOT_TOUCHABLE` (an invisible window otherwise eats taps meant for QS tiles).
- Avoiding notifications: no longer needed, the pill sits at the bottom (last section). `occ`,
  `limitBottom()`, `fit()` / `zone()`, the `bottom_dp` pref, the slider and drag-to-move are gone.
- Unlock: `ACTION_USER_PRESENT` removes the window at once (`unlocking` latch), plus a
  150 ms `isKeyguardLocked()` poll while the bar is visible. No animation on that path.
- AOD: `isAwake()` also requires the display state not to be OFF/DOZE; un-parking fades in (220 ms).
- "Unlocked by face" with the lock screen still up is still the lock screen: bar stays.

Log lines to ask for: `shade: on (tiles=5 at 21%:id,... | id=<id> top-bottom% | bouncer ...)/off nodes=N`,
`toggles ignored: low/keyguard 2 at 93%:id,...`, `win: app= keyguardWin= leaving= (app window covers N% of screen)`,
`bar hidden (no session)`,
`place: bottom pill at ...` / `rect: pill ...` / `cover: ...` / `volume: ...` (last section), `ids+: ...`
(each SystemUI id once), `bar hidden (shade|keyguard covered|dream|widgets|volume)`, `bar back`,
`scan: no SystemUI tree`. `EventLog` keeps 100 lines now.

Not explained by the recording: the bar disappears at 20.5 s, ~1 s before the home
screen, and does not come back on the re-lock at 25 s. Looks like the swipe-down
dismissal (`dismissed (returns when something new plays)`), which survives lock/unlock.

## Build 104: bar vanished ~1 s after appearing and stayed away (history; dismiss later removed entirely)
Frame-by-frame, both recordings show a 160 ms fade with a slight rise. Only `hideBar()` animates
like that; `park()` (shade / keyguard covered) and `removeBar()` (unlock) are instant. So it was
not the scan: it was the swipe-down dismissal (or, less likely, the session vanishing). The pill
sat directly on top of the fingerprint / lock icon, so a thumb going for the sensor landed on the
pill and slid 36 dp down = `dismiss()`; the dismissal then survived lock/unlock until playback
restarted, hence "never comes back". No log was captured, so this is read from the video + code.
- Dismiss now needs a flick: >= 64 dp down, within 450 ms of touch-down, twice as vertical as
  horizontal; slower ones log `swipe down ignored (too slow)`.
- A dismissal ends at the next unlock (`back: unlocked (dismissal ends with the lock screen)`),
  besides playback start / track change.
- The scan heuristics were tightened anyway (above); every hide path now logs its reason.
- Still open: a plain tap by that thumb expands the card; the zone keeps ~30 dp from the icon.

## After build 110: screensaver, fixed position, spacer notification
Not compiled or run when written (no SDK in the authoring environment; javac syntax pass only).
The emulator smoke test (API 35 AOSP) is the first real run; the Pixel is Android 17.

### Screensaver ("dream") and the widget page
- Bug: while charging, the Pixel's screensaver runs with the keyguard still locked, so the bar
  was drawn over the dream's clock. Now `ACTION_DREAMING_STARTED` / `_STOPPED` set `dreaming`
  and the bar is parked like screen-off: `bar hidden (dream)`, `bar back` afterwards.
- AOD is a dream too, so STARTED only counts when `PowerManager.isInteractive()` (a screensaver
  starts from the awake state). `SCREEN_ON`, `USER_PRESENT` and unlock clear the flag, so a
  lost STOPPED can never keep the bar away.
- No public API says "dreaming right now" at connect time. Backup: the scan looks for SystemUI's
  dream overlay ids (`DREAM_IDS` = `dream_overlay*`) in system windows and in big application
  windows owned by SystemUI (`dreamScan`). Guess, untested on the phone.
- Android 16+ "Widgets on lock screen" page: `HUB_IDS` (`communal_hub`, `glanceable_hub`), only
  when the node is >= 1/3 of the screen tall and >= 60% of its width on screen -> parked as
  `bar hidden (widgets)`. Ids are a guess (Compose test tags; they may not be exported as
  resource ids at all): check `ids+:` lines after swiping to that page. Deliberately narrow, a
  wrong match would hide the bar for good. Log: `cover: widgets page on (...) / dream overlay on (...)`.

## After build 112: bottom pill ("Now Bar" style); the spacer notification is abandoned
Type-checked with javac against android-36's `android.jar`, never run when written: the emulator
smoke test is the first real run, and every SystemUI id below is a guess until the phone's log confirms it.

**Abandoned: the spacer notification (builds 111-112).** We posted our own colorized
foreground-service notification and drew the bar over its row so other notifications were laid out
below it. On the phone: (a) Google Maps navigation, also an ongoing colorized notification, ranked
above it, so the bar covered the Maps card's header; (b) with several notifications the spacer
collapsed into the lock-screen icon shelf, the row was not found and the fallback drew the bar over
the clock; (c) the row was clutter in the pulled-down shade. An app cannot control notification
ranking or the keyguard's layout, so the bar no longer competes for that area at all. Don't retry it.
Removed: `syncSpacer` & co, `res/layout/spacer.xml`, `POST_NOTIFICATIONS`, `FOREGROUND_SERVICE*`,
`foregroundServiceType`, setup step 3. `cleanUpSpacer()` (every service connect) still cancels id
4711, calls `stopForeground` and deletes the channels `spacer` / `spacer_v2` for users coming from 112.

### Placement (`target()`): fixed, never draggable
- Pill: centred, 72% of the screen width (280..420 dp), 56 dp tall, corner = height / 2.
- Band: below the lock / fingerprint icon (`ICON_IDS`: `device_entry_icon*`, `lock_icon*`, `udfps*`;
  small, centred, lower half) + 24 dp, above the bottom shortcuts (`SHORTCUT_IDS`: `start_button`,
  `end_button`, `*affordance*`, `*shortcut*`; small, bottom corners) - 12 dp; pill centred in it.
  Pixel 10 (1080x2424): icon ~1680-1880, shortcuts from ~2215 -> pill ~1990-2137.
- Icon too low for that (AOSP emulator: icon between the shortcuts): directly above the icon.
- Ids not found: `fallback`, centred between 79% and 91% of the height (same spot on the Pixel).
- Never above 70% of the screen. Anchors are sticky (kept while the shade covers them and across
  locks), forgotten when the screen size changes.
- Logs: `place: bottom pill at a%-b% (by ids: <icon id> x-y%, <shortcut id> from z% | fallback) px=[l,t][r,b] of WxH`
  (intended) and, 700 ms later, `rect: pill [l,t][r,b] of WxH` (measured with `getLocationOnScreen`;
  `rectCheck` also corrects the window once the nav-bar inset is known).
- Window: bottom-anchored, wrap-content. The expanded card (tap / swipe up, +92 dp) therefore grows
  UPWARD from the pill's bottom edge with no window move; it covers the sensor icon while open
  (accepted). Tap / swipe down collapses. Swipe down on the collapsed pill does nothing (swipe-to-dismiss removed after build 113: a slight slide hid the bar).

### Hidden while (all "parked", come back by the 700 ms poll / events)
- Notification list pulled down on the lock screen: `shade: on (notification list: footer <id> at N% |
  first row at N% | header <id>, lock icon gone)`. Footer = `FOOTER_IDS` (`dismiss_text` = "Clear all",
  `history_button`, `manage_text`, `no_notifications`) visible; or the first notification row starts
  above 13% of the screen (portrait; a heads-up at the top hides the pill briefly too); or a
  `SHADE_HEADER_IDS` node is up while the lock icon / shortcuts seen earlier are gone.
- Volume panel: `bar hidden (volume)`. (1) `android.media.VOLUME_CHANGED_ACTION` broadcast while
  locked + awake -> hidden for 3.2 s (`volume: changed (stream N), ...`; ignored for our own slider);
  (2) scan: a system window whose title contains "volume" or whose first nodes have `VOLUME_IDS`
  (`cover: volume panel on (...)`) keeps it hidden while the panel really stays. Side effect: any
  stream-volume change by an app on the lock screen hides the pill for ~3 s.
- QS, bouncer, dream, widgets page, keyguard covered, unlock: unchanged.

### Look
Glass tint + hairline stroke as before; round art (40 dp) concentric with the left end; title 14sp /
subtitle 12sp, **no marquee**: single line, ellipsize END, `TEXT_DIRECTION_FIRST_STRONG` +
`TEXT_ALIGNMENT_VIEW_START` (build 112 showed scrolling fragments of a mixed Arabic / English title);
prev 36 / play 40 (accent, shape morph) / next 36 dp; 2 dp rounded progress line 4 dp above the bottom
edge, inset by the corner radius; app dots moved to the top edge. Same width expanded; max 3 custom actions.

### Smoke test (`ci/smoke.sh`)
- Gates: crash, bar shown, still shown after 9 s, dream hide, and **bottom band**: pill rect (from
  `rect:`, else `place: ... px=`, else the `LockBar` frame in `dumpsys window`) must have its top at
  >= 70% of the screen and must not overlap the lock icon found in `uiautomator dump` (`locked.ui.xml`).
  `uiautomator dump` suspends accessibility services: the bar disappears and reconnects after it
  (checkpoint `after_dump`).
- Warnings: placed by ids vs fallback, pill unmoved by a posted notification, no notification of ours,
  shade via `cmd statusbar expand-notifications` and via gesture (with the `shade:` evidence line), QS,
  volume (`KEYCODE_VOLUME_UP` -> `bar hidden (volume)`, back ~5 s later; `volume_on/off.png`), unlock.

## Double-tap to sleep (specs/double-tap.md)
All triggers call `Sleep.now(ctx, why)` -> `LockBarService.instance.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)`,
logging `sleep: <why> -> ok|failed`. Triggers: transparent resizable widget `SleepWidget` (clicks -> `SleepReceiver`
-> `SleepGesture.tap`, 40..500 ms = double-tap), QS tile `SleepTile`, static shortcut + optional launcher alias
`SleepIcon` -> `SleepActivity`. Experimental `DtsDetector` (1 px `LockBarDts` outside-touch sentinel, prefs
`dts_home` / `dts_lock`, default off) logs `dts: outside #n dt=` / `dts: veto (...)`. LockBarService hooks are
limited to `instance`, creating/destroying `dts`, forwarding events, and preserving its event types in
`setContentEvents`. Smoke: `TestPlayerActivity --es sleep tap1|tap2`, `--ez dts_home`, `--ei dts_window_ms`.

## Navigation row (specs/nav-pill.md, branch feat/nav-pill)
- `MediaListener` now reads notifications, but the package allow-list (`com.google.android.apps.maps`,
  `com.waze` when "Also Waze" is on; debug builds also their own package for the smoke test) is the first
  check of every callback. Ongoing + (`CATEGORY_NAVIGATION` | progress | `FLAG_PROMOTED_ONGOING`) = navigation;
  newest wins. `NavState` parses (title split on " · ", ETA regex on text), `NavRow` renders,
  `NavLauncher` / `UnlockActivity` handle the tap.
- Pill: two-row (nav 34 dp + media 56 dp) or nav-only (44 dp). Media content is pushed down by the pill's top
  padding; the nav row lives in that padding. Expanded card hides the nav row. Window is re-placed only on a
  mode change; with the nav row `target()` keeps the bottom edge and may shrink the icon gap to 8 dp.
- Logs (never notification text): `nav: on (maps; title text arrow progress=30/100 eta=yes dist=yes)`,
  `nav: update (fields: ...)` (<= 1 per 10 s), `nav: off (removed|toggle|listener gone)`,
  `nav: row two-row|nav-only|media`, `nav: tap -> sent|unlock|failed`, `nav: unlock -> opened|failed`.
- Manual step for the owner (in MainActivity): hide Maps' card via the Navigation category's lock-screen
  setting, else turn off Maps' "Live info" + Compact view. Never turn Maps notifications off entirely.
- Smoke: `TestPlayerActivity --es nav on|off|plain`, `--es state stop`; gates in the "navigation row" section.
- Two Maps formats (branch fix/nav-plain-format): Live Update (promoted / ProgressStyle, title "500 m · Turn left
  onto X", text "Arrive 7:36") and **plain** (Maps' "Live updates" off: not promoted, no segments, title
  "0 m · 1 hr 2 min · 32 km", text "toward X"). `NavState.parse()` splits title / subText / text / bigText on
  "·•‧∙⋅" and classifies each part (distance, duration incl. h/min/heure/ساعة/دقيقة with Arabic digits, clock time,
  other). First title distance = next turn, later one = remaining; instruction = title's other parts, else the
  text's; ETA = clock time found, else post time + duration (system 12/24 h format). Log:
  `nav: on (self plain; ... dist=yes eta=yes instr=yes etafrom=clock|dur|none dur=yes rem=yes ...)`.
- Exit button (branch feat/nav-exit): `NavState` keeps the notification's actions and picks `exitIntent`
  (no remote inputs; title matches exit/stop/end/quit/quitter/terminer/salir/beenden/إنهاء/... case-insensitively,
  else `SEMANTIC_ACTION_DELETE`, else the only action if there is exactly one). `NavRow` shows a "×" chip at the end
  (48 dp wide target, "Exit navigation"); first tap arms it ("End?", red, 3 s), second tap ->
  `NavLauncher.exit()` sends the PendingIntent with BAL-allowed options. Pref `nav_exit` ("Show exit button",
  Navigation tab, default on). Logs: `nav: on (... actions=N exit=title|semantic|single|none)`,
  `nav: exit -> sent|no action|failed`, `rect: exit [l,t][r,b]` (bounds only, never the action title).
  Smoke: the fake notification has "Mute SmokeVoice" + "Exit navigation" debug broadcasts (`NavExitTestReceiver`,
  logs `test nav: exit|mute received`); two taps via `rect: exit` must give sent + received + `nav: off`
  (`nav_exit_before|armed|after.png`).

## App screen (specs/smp-ui.md)
- `MainActivity` is a settings screen, not a debug page: setup hero (first missing permission only, with the
  "Allow restricted settings" help once a step's button was tapped and the permission is still off; the
  `access_restricted_settings` app-op is not readable by apps: SecurityException on the emulator), then cards: Lock-screen player (master switch `bar_enabled`, default on;
  off = `LockBarService.refresh()` treats it as nothing to show: `bar hidden (off)`, no scan, no nav row),
  Navigation, Double-tap to sleep (Advanced expander), Updates (one row, `Updater.State`), About & diagnostics.
- `DiagnosticsActivity`: version / permissions / flags, "How to test", the event log (Copy / Share / Clear).
- `Ui.java`: shared palette (Material You `system_*` colours, follows the system light / dark theme), cards,
  switch rows, pill buttons, expanders, edge-to-edge insets. Theme `Theme.Smp`. No XML layouts.
- Privacy: `trackShade()` logs only `sysui: shade | lock screen | other`; `EventLog.read()` drops older
  `sysui: "<title>"` lines. No notification / screen text in `EventLog` or logcat (smoke gate, canaries
  `SmokeNotif` / `SmokePane` / nav text).
- Tabs (branch feat/smp-tabs): `MainActivity` is one Activity with a bottom navigation bar (icon in a 64x32 dp
  pill tinted with the accent when selected + always-visible label) and five pages kept alive and shown / hidden:
  **Now** (hero, live preview of the pill from the active media session + `MediaListener.current()` nav state, polled
  1 s while visible; master switch), **Player** (mirror of the master switch, how the pill behaves, hiding Android's
  media card), **Navigation** (Maps / Waze switches, hide-Maps-card help), **Sleep** (add widget, tile / shortcut,
  Advanced expander), **Settings** (updates, About & diagnostics, App info). Each page: fixed header (30sp title +
  Diagnostics icon), scrolling column. Selected tab: `savedInstanceState` + pref `ui_tab` (forced to Now while setup
  is incomplete). Back on a non-Now tab returns to Now (`OnBackInvokedCallback`, `enableOnBackInvokedCallback=true`).
  Tabs are announced as tabs (`android.app.ActionBar$Tab` class name, selected, collection item n of 5).
- Smoke "app screens" section (last): every tab via bottom-bar bounds (`app_tab_<name>.png`, `_dark`), title +
  per-tab texts gated, back -> Now gated, diagnostics, `app_now_navigating.png`, `app_setup.png`, master switch.
