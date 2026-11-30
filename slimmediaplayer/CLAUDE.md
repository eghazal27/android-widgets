# SlimMediaPlayer (formerly LockBar)

Display name SlimMediaPlayer. Internals keep the old name on purpose:
package `com.elias.lockbar` (changing it = a different app, lost permissions,
broken self-update), class names, and the `lockbar-latest` release / `lockbar.apk`
asset that installed builds update from.

Goal: replace the Pixel's large lock-screen media card with a slim bar
(title + prev / play-pause / next) **on the main lock screen**, not the widget hub.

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
- Avoiding notifications: replaced after build 110 by the fixed position + spacer notification
  (section below). The obstacle bands (`occ`) are now only used to find the lock icon
  (`limitBottom()`); `fit()` / `zone()` / the `bottom_dp` pref, the slider and drag-to-move are gone.
- Unlock: `ACTION_USER_PRESENT` removes the window at once (`unlocking` latch), plus a
  150 ms `isKeyguardLocked()` poll while the bar is visible. No animation on that path.
- AOD: `isAwake()` also requires the display state not to be OFF/DOZE; un-parking fades in (220 ms).
- "Unlocked by face" with the lock screen still up is still the lock screen: bar stays.

Log lines to ask for: `shade: on (tiles=5 at 21%:id,... | id=<id> top-bottom% | bouncer ...)/off nodes=N`,
`toggles ignored: low/keyguard 2 at 93%:id,...`, `win: app= keyguardWin= leaving= (app window covers N% of screen)`,
`bar hidden (no session|dismissed)`, `dismissed (...) swipe dy=..dp ..ms from y=..%`, `swipe down ignored (too slow)`,
`place: ...` / `spacer: ...` / `cover: ...` (see below; `avoid:` is gone), `ids+: ...`
(each SystemUI id once), `bar hidden (shade|keyguard covered|dream|widgets)`, `bar back`,
`no room for the card`, `scan: no SystemUI tree`. `EventLog` keeps 100 lines now.

Not explained by the recording: the bar disappears at 20.5 s, ~1 s before the home
screen, and does not come back on the re-lock at 25 s. Looks like the swipe-down
dismissal (`dismissed (returns when something new plays)`), which survives lock/unlock.

## Build 104: bar vanished ~1 s after appearing and stayed away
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

### Fixed position (`target()`), no more drag / slider
The bar sits where the stock media card sat: directly under clock / date / smartspace.
1. `place: spacer row at N% (Hdp tall, first in the stack | K notification(s) above it | last known place)`
   - pinned exactly over our own spacer notification's row (position, width, height clamped
   to 56..96 dp, 28 dp corners, opaque tint so nothing of the row shows through).
2. `place: fixed under date at N% (by ids | by layout | default, layout unknown; <why no spacer>)` -
   fallback when the row is missing: 12 dp under the clock block. `CLOCK_IDS` (smartspace, clock,
   date, weather, keyguard_status, keyguard_slice) by id; else everything drawn above the first
   notification row / in the top 62%; else 28% of the screen. Notifications then slide under the bar.
- Never lower than `limitBottom()` (63% / 24 dp above the lock icon).
- After a wake the row's last position (`spacerHint`) is used for 2 s so the bar does not jump
  while the lock screen is still laying out; the scan re-polls every 700 ms for 5 s.
- Expanded card: the pill's top stays, the card grows downward and overlays the notifications
  below the spacer (an app cannot make SystemUI expand its row on the keyguard, so the spacer
  is not enlarged). `no room for the card` if it would reach the lock icon.
- Long-press drag, the Position slider and the `bottom_dp` pref were removed (owner asked for fixed).

### Spacer notification (`syncSpacer`, channel `spacer`, id 4711, `res/layout/spacer.xml`)
An overlay cannot reflow SystemUI, but SystemUI lays out a row per notification. We post our own
and draw the bar over its row, so every other notification is below the bar.
- Lifetime: posted while `locked && session && !dismissed` (also with the screen off, so the row
  exists on wake); removed on unlock (`USER_PRESENT` / keyguard gone), no session, swipe-down
  dismissal, service stop. Chosen over keeping it: in the unlocked shade it is only clutter.
  Logs `spacer: posted (...)` / `spacer: removed (...)`.
- Ordering: SystemUI sections are heads-up > colorized foreground service > conversations >
  alerting > silent, and system_server's `NotificationComparator` also ranks "important ongoing
  colorized" first. Colorized only counts for foreground-service notifications, so the
  accessibility service calls `startForeground(..., FOREGROUND_SERVICE_TYPE_SPECIAL_USE)` with
  `setColorized(true)`, `setOngoing`, `FOREGROUND_SERVICE_IMMEDIATE` (manifest: `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_SPECIAL_USE`, `foregroundServiceType="specialUse"` + subtype property).
  If the start is refused (`spacer: posted (plain ongoing, ...: <exception>)`) it is a plain
  ongoing notification in the silent section, i.e. below alerting ones; the bar still sits on its row.
  Only a heads-up or another app's colorized FGS / live update (call, timer, navigation) can sort above.
- Channel importance is LOW on purpose: DEFAULT could pulse / wake the screen when it is posted
  at lock time. Cost: Settings > Notifications > "Hide silent conversations and notifications"
  on the lock screen may hide the row -> fallback 2. LOW also means a small play icon in the
  status bar / AOD while locked (only IMPORTANCE_MIN has no icon, and MIN is not shown on the lock screen).
- Content: `DecoratedCustomViewStyle` + a one-line custom view (title - artist, 28 dp) so the row is
  as low as the template allows; apps targeting 31+ cannot drop the system header. Not blank on
  purpose: if the shade is pulled down on the lock screen (bar parked) it reads as a now-playing
  line instead of an empty row. Colour = the bar's tint. Never `MediaStyle` (would bring back the
  system media card). Updated in place (same id) on title / tint / night-mode change.
- Finding the row: inside each `ROW_IDS` row a bounded search (40 nodes) for the view id
  `com.elias.lockbar:id/lockbar_spacer` or a node reporting our package (RemoteViews are inflated
  with our context); other notifications' content is still never read. If SystemUI's row ids
  differ, the id is found by the normal walk and `rowOf()` climbs to the largest row-sized ancestor.
- Side effects of the foreground service: while locked + playing, quick settings shows
  "1 active app" (Task Manager; "Stop" there kills the process until the system rebinds the service).
- Permission: `POST_NOTIFICATIONS` (runtime). Setup card step 3 + status line; after two denials the
  button opens the app's notification settings. Denied / channel blocked ->
  `spacer: notifications not allowed ...` and fallback 2.
- "Compact" lock-screen notifications (Android 16+: one notification + icon shelf): the one shown is
  the top-ranked, which should be the spacer, so the bar covers it and the rest are icons below.
  If Compact shows only the shelf, or ranks another first, the row is not found -> fallback 2.
  Unverified: read the `place:` line.

### Smoke test additions (`ci/smoke.sh`)
- Grants `POST_NOTIFICATIONS`. Gate: a `NotificationRecord ... pkg=com.elias.lockbar` exists while locked.
- Posts `cmd notification post ... SmokeBelow`, saves `locked_notif.png` + `locked_notif.ui.xml`
  (`uiautomator dump`) and compares the spacer view's y with the test notification's (warn only),
  plus the `place:` / `spacer:` lines in `summary.txt`.
- Dream: enables a screensaver component, `cmd dreams start-dreaming` (also via `su 0`), checks
  `dumpsys power` for `mWakefulness=Dreaming`. Gate only when the dream really started: the bar must
  be hidden (`bar hidden (dream)` expected); otherwise "dream check skipped" warning.
- The "bar shown" gate now also reads the per-checkpoint logs (the in-app log keeps 100 lines).
