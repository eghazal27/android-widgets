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
