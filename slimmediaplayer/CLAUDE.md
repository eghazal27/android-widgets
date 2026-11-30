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
- Shade / QS / bouncer (`shadeScan`): >= 2 visible toggle nodes (checkable or `Switch`,
  i.e. QS tiles), or a visible id from `QS_IDS` / `BOUNCER_IDS`. The old pane-title
  detector (`trackShade`, `shadePane`) is only used when the tree can't be read.
- Keyguard covered / leaving (`kgLeaving`): an application window appears, or the
  full-height system window disappears, after the normal state was seen once.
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

Log lines to ask for: `shade: on (...)/off nodes=N`, `win: app= keyguardWin= leaving=`,
`avoid: Xdp -> Ydp busy%=...` (occupied bands in % of screen height), `ids+: ...`
(each SystemUI id once), `bar hidden (shade|keyguard covered)`, `bar back`,
`no room for the card`, `scan: no SystemUI tree`. `EventLog` keeps 100 lines now.

Not explained by the recording: the bar disappears at 20.5 s, ~1 s before the home
screen, and does not come back on the re-lock at 25 s. Looks like the swipe-down
dismissal (`dismissed (returns when something new plays)`), which survives lock/unlock.
