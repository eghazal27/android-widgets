# LockBar — feasibility spike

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
1. Do taps on the overlay register while locked? Look for `TAP ... locked=true` in Logcat (tag `LockBar`).
2. Do transport controls work for a cast session (`playbackType=REMOTE/cast`)?
3. Does the bar appear on face-unlock wake without flicker?

Only after these pass: design the real bar (mockup first), album art, AOD handling,
auto-avoid clock/notifications, Compose rewrite if worth it.

## Build / run
Open in Android Studio, run on the phone (USB or wireless debugging).
`adb logcat -s LockBar` to watch the test.
