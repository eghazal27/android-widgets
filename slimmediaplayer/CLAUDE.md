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
- Avoiding notifications: every visible leaf node (and `ROW_IDS` containers) no taller
  than half the screen is an obstacle; merged into vertical bands (`occ`). `fit()` puts the
  pill in the free band nearest to the user's position (`bottom_dp` stays the preference,
  it is never overwritten). The card wants the same bottom edge (grows up), otherwise the
  nearest band (grows down / moves); if it fits nowhere it refuses or collapses.
  Layout unknown or no band = old behaviour.
- Unlock: `ACTION_USER_PRESENT` removes the window at once (`unlocking` latch), plus a
  150 ms `isKeyguardLocked()` poll while the bar is visible. No animation on that path.
- AOD: `isAwake()` also requires the display state not to be OFF/DOZE; un-parking fades in (220 ms).
- "Unlocked by face" with the lock screen still up is still the lock screen: bar stays.

Log lines to ask for: `shade: on (tiles=5 at 21%:id,... | id=<id> top-bottom% | bouncer ...)/off nodes=N`,
`toggles ignored: low/keyguard 2 at 93%:id,...`, `win: app= keyguardWin= leaving= (app window covers N% of screen)`,
`bar hidden (no session|dismissed)`, `dismissed (...) swipe dy=..dp ..ms from y=..%`, `swipe down ignored (too slow)`,
`avoid: Xdp -> Ydp busy%=...` (occupied bands in % of screen height), `ids+: ...`
(each SystemUI id once), `bar hidden (shade|keyguard covered)`, `bar back`,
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
