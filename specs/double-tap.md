# Spec: Double-tap to sleep (inside SlimMediaPlayer)

Status: ready for implementation (Opus, branch `feat/double-tap-sleep`). Spec/review: Fable. Never compiled.

## Goal
Primary: while the phone is **unlocked on the home screen** (Pixel Launcher), double-tap empty space to lock + turn the
screen off, like One UI. Secondary: the same on the lock screen. No root, we are not the launcher, and touch behaviour
must not change (touch exploration is ruled out).

## What the Pixel already does (searched 2026-12-01)
- **Wake**: native. Settings > System > Gestures > *Tap to check phone* (and *Lift to check phone*). Nothing to build.
- **Sleep**: "Double tap to turn off screen" strings exist since Android 16 QPR1 Beta 1 (lock screen only, Settings > System >
  Gestures); Android 17 QPR2 Beta 3 (Aug 2026) reworded them to "Double tap an empty space on the **home or lock screen**".
  Reported as unreleased work in progress; the Android 17 QPR2 stable (10 Nov 2026) feature lists I found do not mention it.
  **Owner: look in Settings > System > Gestures (and search Settings for "double tap") first. If it is there, drop this spec.**
- **Quick Tap** (back double-tap) offers screenshot, play/pause, show notifications, open app, ...: no lock / screen-off
  action. Its *Open app* can launch an activity of ours, which is used below.

## Options considered for the home screen
| Option | Verdict |
|---|---|
| Accessibility events from the launcher | No event exists for a tap on empty workspace (clicks are only reported for clickable views). Dead end. |
| Touch exploration / gesture detection / `TouchInteractionController` | Changes all touch handling. Rejected. |
| Full-screen or band overlay that consumes touches | Breaks icon taps, page swipes, swipe-down shade. Rejected. |
| Thin consuming strip over the status bar | Deterministic, but a poor tap target at the very top, and it would eat taps on status-bar chips (call, Maps Live Update, recording). Rejected. |
| **Transparent home-screen widget** | **Recommended.** The launcher itself delivers the taps; nothing is intercepted. |
| 1 px "outside touch" sentinel window | Works anywhere and steals nothing, but gets no coordinates: heuristic. Experimental, default off. |
| QS tile / shortcut / Quick Tap | Trivial and reliable. Shipped as fallbacks. |

## Recommended design
All triggers end in one method, `LockBarService.sleepNow(String why)` = `performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)`
(API 28; locks immediately, ignoring the "lock after timeout" grace period; fingerprint/face still unlock).
If the service is not connected: toast "Turn on SlimMediaPlayer's accessibility service". Log `sleep: <why> -> ok|failed`.

**1. Transparent widget "Double-tap to sleep" (main feature).** The owner drops it on empty home-screen cells and resizes it
over the area that should react (one per page). It is fully transparent, so it *is* the empty space.
- `SleepWidget extends AppWidgetProvider`; `res/xml/sleep_widget_info.xml`: `minWidth/minHeight 40dp`, `targetCellWidth/Height 1`,
  `resizeMode="horizontal|vertical"`, `widgetCategory="home_screen"`, `updatePeriodMillis 0`, a `previewLayout` with a dashed
  outline + moon icon so it can be found in the picker. `res/layout/sleep_widget.xml`: one `FrameLayout` `@+id/root`, transparent.
- `setOnClickPendingIntent(root, PendingIntent.getBroadcast(explicit SleepReceiver, FLAG_IMMUTABLE))`, intent flagged
  `FLAG_RECEIVER_FOREGROUND`.
- `SleepGesture.tap(Context)` (static, called by `SleepReceiver`): second tap 40..500 ms after the first (`SystemClock.uptimeMillis`
  at receipt) -> `sleepNow("widget double-tap")`; otherwise remember the time. A single tap does nothing.
- Why it is safe: page swipes, swipe-down for the shade and long-press (edit / move / resize) over a widget are still handled by
  Pixel Launcher. Pref `sleep_widget_outline` (toggle "Show widget outline") draws a faint border to help placement.
- Limits, honestly: reacts only where the widget sits; those cells cannot hold icons; the dock, At a Glance and the
  search bar are not covered; a launcher that debounces widget clicks would break it (Pixel Launcher is not known to).

**2. Fallback triggers (same build).** `SleepTile extends TileService` ("Sleep", one tap); a static app shortcut "Sleep"; and
`SleepActivity` (no UI, `Theme.NoDisplay`, calls `sleepNow`, finishes) exposed through an `<activity-alias>` launcher icon
"Sleep", disabled by default, enabled by a MainActivity toggle "Show Sleep icon (for Quick Tap > Open app)".

**3. Experimental "anywhere" detector (default OFF; covers the lock screen too).** A 1x1 px transparent
`TYPE_ACCESSIBILITY_OVERLAY` window titled `LockBarDts` in a corner with `FLAG_NOT_FOCUSABLE | FLAG_NOT_TOUCH_MODAL |
FLAG_WATCH_OUTSIDE_TOUCH`. Every touch-down elsewhere arrives as `ACTION_OUTSIDE` (timing only; Android 12+ zeroes the
coordinates for other apps' windows) while the touch itself goes to its real target untouched.
- Attached only when awake and either (home) the active window's root package is the default HOME package with no IME / dialog /
  shade, or (lock) keyguard showing and not parked by shade / QS / bouncer / dream. Two separate toggles.
- Two downs 60..300 ms apart arm it; lock 350 ms later unless a **veto** arrives between the first down and the deadline: any
  `TYPE_VIEW_CLICKED / LONG_CLICKED / SCROLLED / WINDOW_STATE_CHANGED / WINDOWS_CHANGED` event (add these types with
  `setServiceInfo` only while the sentinel is attached), a third down, a touch on our own pill, a volume change, the
  existing scan reporting shade / bouncer, or < 400 ms since `SCREEN_ON` (no wake-then-sleep bounce with Tap to check phone).
- Limits, honestly: it cannot know *where* the taps landed nor tell a tap from the start of a swipe; anything that does not emit
  an accessibility event (two aborted swipes, some custom-drawn widgets) can lock the phone by mistake. Delivery of
  `ACTION_OUTSIDE` to an accessibility overlay over the launcher / keyguard is unverified on Android 17: the first build must
  log `dts: outside #n dt=<ms>` and `dts: veto (<reason>)` so the phone's log decides whether this is kept.

**MainActivity**: new card "Double-tap to sleep": how-to text (add the widget), toggles *Show widget outline*, *Show Sleep icon*,
*Experimental: anywhere on home screen*, *Experimental: on lock screen*. Manifest: widget `<receiver>` (exported, `APPWIDGET_UPDATE`),
`SleepReceiver` (not exported), `SleepTile` (`BIND_QUICK_SETTINGS_TILE`), `SleepActivity` + alias. No new permission.

## Edge cases
- Process restart loses the first-tap timestamp: the next double-tap simply works.
- Already asleep / dozing: `sleepNow` is a no-op. During a call or with an app in front the widget is not reachable, by design.
- `GLOBAL_ACTION_LOCK_SCREEN` returning false: log + toast, no retry loop.

## Emulator smoke test (add a section at the end of `ci/smoke.sh`, after the unlock)
A widget cannot be placed from adb, so `TestPlayerActivity` (debug) gains `--es sleep tap1|tap2` (calls `SleepGesture.tap` once /
twice 150 ms apart) and `--ei dts_window_ms N` (widens the detector window so two sequential `input tap`s count).
- Gates: `tap1` -> `mWakefulness=Awake` 2 s later; `tap2` -> not Awake within 3 s and `sleep: widget double-tap -> ok`;
  `dumpsys appwidget` lists `SleepWidget`; with both experimental toggles off no `LockBarDts` window in `dumpsys window`;
  all existing gates unchanged.
- Warnings (experimental): `cmd statusbar click-tile` sleeps; on the launcher two `input tap`s on an empty point log
  `dts: outside #1/#2` and sleep; two taps on an app icon do not; on the lock screen a swipe up still reaches the bouncer
  with the sentinel attached and a double swipe-down logs `dts: veto`.

## Release / CI
Normal SlimMediaPlayer flow: branch -> smoke -> Fable review -> merge to `main` -> `lockbar-latest`. Update `slimmediaplayer/CLAUDE.md`.

## Out of scope
Double-tap to wake (native), consuming overlays of any size, gesture replay via `dispatchGesture`, becoming a launcher,
the dock / At a Glance area, lock-screen widget hub, Shizuku / root, promoting the experimental detector to default-on
(separate decision after the phone's log).
