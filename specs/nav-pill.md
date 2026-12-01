# Spec: Navigation row in the lock-screen pill (SlimMediaPlayer)

Status: ready for implementation (Opus, branch `feat/nav-pill`). Spec/review: Fable. Never compiled.
Reference: `.review/build119/maps_lockscreen.png` (local only, `.review/` is git-ignored): Google Maps' Live Update card
("6.5 km · Turn left to stay on Kf…", "Arrive 7:36 AM", arrow at the right, segmented progress, "Exit navigation") takes
~360 px of the 2424 px lock screen.

## Goal
Show the same information as a slim row "turn arrow · distance · instruction · ETA" in our bottom pill; tap opens Maps.

## What an app cannot do, and the owner's manual step
An app cannot hide, shrink or re-rank another app's notification on the lock screen. A notification listener can only cancel
or snooze, both are refused / useless for an ongoing foreground-service notification, and a hidden-by-us notification would
also stop feeding us. So the big card stays until the **owner** hides it; the listener keeps receiving it either way.
Options, in order of preference (labels to be confirmed on the phone: I could not find Android 17 QPR2 documentation for them):
1. Settings > Apps > Maps > Notifications > *Navigation* category > **Lock screen** > *Don't show notifications at all*.
   Keeps the status-bar chip and the shade card when unlocked. Unverified: whether a promoted Live Update obeys the
   per-category lock-screen setting.
2. If it does not: Settings > Apps > Maps > Notifications > turn off **Live info** (Maps' Live Update switch, reported by
   9to5Google for Android 16; long-press the notification > *Turn off* reaches the same place). The card becomes an ordinary
   ongoing notification; with Settings > Notifications > Notifications on lock screen > **Compact view** it collapses to an icon.
Put both recipes in MainActivity under the new toggle. Do not turn Maps notifications off completely: no notification, no row.

## User-facing behaviour
- Toggle "Navigation row (Google Maps)" (default on) and "Also Waze" (default off) in MainActivity.
- While locked + awake and a navigation notification is active, the pill becomes a **two-row pill** in one glass container:
  nav row (34 dp) on top, hairline divider, media row (56 dp) below. No media session: the nav row alone (44 dp tall pill).
- Nav row, left to right: arrow icon 24 dp · distance (14sp medium) · instruction (13sp, ellipsize END, takes the remaining
  width) · ETA right-aligned (13sp, e.g. `7:36`). 2 dp progress line along the row's bottom edge when progress is known.
- Tap on the nav row = open Maps (system asks to unlock if needed). No other gesture. Media row behaves as today; while the
  media card is expanded the nav row is hidden.
- All hide rules (shade, QS, bouncer, dream, widgets page, volume, unlock) apply to the whole pill unchanged.

## Architecture
- **`MediaListener`** (today an empty `NotificationListenerService`) gains `onListenerConnected`, `onNotificationPosted`,
  `onNotificationRemoved`. First statement of each: `if (!ALLOWED.contains(sbn.getPackageName())) return;` with
  `ALLOWED = {com.google.android.apps.maps}` (+ `com.waze` when its toggle is on). On connect, `getActiveNotifications()` is
  filtered the same way before any extras are touched. No other package's notification content is ever read.
- A notification counts as navigation when it is ongoing **and** (`category == CATEGORY_NAVIGATION` **or** has progress extras
  **or** `FLAG_PROMOTED_ONGOING` (API 36)). Several matches: newest `getPostTime()` wins.
- `NavState` (immutable holder, static volatile in `MediaListener`; `LockBarService` is told on the main handler): `pkg`, `key`,
  `title` (`EXTRA_TITLE`), `text` (`EXTRA_TEXT`), `subText`, `shortText` (`"android.shortCriticalText"`, API 36), `arrow`
  (`getLargeIcon()`, else `EXTRA_PICTURE_ICON`, else null), `progress/max` (`EXTRA_PROGRESS`, `EXTRA_PROGRESS_MAX`; if absent, sum of
  `"android.progressSegments"` lengths vs `"android.progress"`), `contentIntent`. Read extras defensively (`try/catch`, nulls).
- Parsing (locale-proof by being dumb): split `title` on the first `" · "` -> distance + instruction; no separator -> whole title as
  instruction, distance from `shortText` if present. ETA = first `\d{1,2}[:.]\d{2}(\s?[AP]M)?` match in `text`; none -> ETA omitted.
  Never drop information because parsing failed: fall back to title only.
- Arrow: `Icon.loadDrawable(context)`, tinted with the pill's on-surface colour only if the icon is a mask
  (`Icon.TYPE_RESOURCE` / single-colour); no icon -> Maps' app icon at 20 dp.
- **`LockBarService`**: `refresh()` shows the bar when `session != null || nav != null`; `showBar()` builds the nav row above the
  media row inside the existing bottom-anchored wrap-content window (it grows upward, like the expanded card).
  Maps updates about once per second: re-render only fields that changed, never re-place the window for a text change.
- Placement: required height is 90 dp (both rows) vs the Pixel 10 band of ~91 dp. `target()` keeps the bottom edge rule
  (shortcuts - 12 dp) and may shrink the gap to the lock icon from 24 dp to a minimum of 8 dp; if it still does not fit, the pill
  keeps its bottom edge and may cover the icon's lower part (already accepted for the expanded card). The 70% rule stays.
- Tap: `contentIntent.send(...)` with `ActivityOptions.setPendingIntentBackgroundActivityStartMode(MODE_BACKGROUND_ACTIVITY_START_ALLOWED)`.
  If nothing comes to the front within 1 s while still locked, start `UnlockActivity` (new, transparent, `setShowWhenLocked(true)`,
  `KeyguardManager.requestDismissKeyguard`) and send the intent again on success. No `contentIntent` -> launch intent for the package.
- Manifest: no new permission (`BIND_NOTIFICATION_LISTENER_SERVICE` and `QUERY_ALL_PACKAGES` already there); add `UnlockActivity`.
- **Logging never contains notification text** (the event log is pushed to the `smoke-results` branch):
  `nav: on (maps; title text arrow progress=42/100 eta=yes dist=yes)`, `nav: update (fields: ...)` at most once per 10 s,
  `nav: off (removed|toggle|listener gone)`, `nav: tap -> sent|unlock|failed`, `rect: pill ...` as today (whole container).

## Edge cases
- Navigation ends / notification removed -> row collapses, pill returns to 56 dp (or hides with no session). Listener
  disconnected or access revoked -> `nav: off (listener gone)`, media row unaffected.
- Walking / transit / "rerouting…" / arrival notifications may lack distance, ETA or arrow: show what exists.
- RTL / mixed Arabic-English text: same `TEXT_DIRECTION_FIRST_STRONG` + `VIEW_START` rules as the media title; no marquee.
- Maps running but only showing a non-navigation notification (downloads, timeline): ignored by the rule above.
- Android Auto / phone not locked: nothing shown (pill is lock-screen only).
- The system card is still visible until the owner applies the manual step: both show the same data; accepted.

## Emulator smoke test (extend `ci/smoke.sh`)
Maps cannot be driven on the emulator. Debug builds add the app's own package to `ALLOWED`, and `TestPlayerActivity` gains
`--es nav on|off`: posts / cancels an ongoing `CATEGORY_NAVIGATION` notification (title `6.5 km · Turn left to stay on SmokeStreet`,
text `Arrive 7:36 AM`, large icon, progress 30/100). `POST_NOTIFICATIONS` goes in `src/debug/AndroidManifest.xml` only (`pm grant`
in the script). Run after the existing "own notifications: none" check and cancel before the verdict.
- Gates: `nav: on` logged and the `rect: pill` height grows by 30..40 dp; the existing bottom-band gate (top >= 70%, no overlap
  with the lock icon beyond the allowed case) passes for the two-row pill; media row still present; `nav off` -> `nav: off` and the
  old height; nav with **no** media session -> `bar shown` with the nav row; the string `SmokeStreet` appears **nowhere** in the event
  log; a look-alike posted by another package (`adb shell cmd notification post ...`, package `com.android.shell`) produces no `nav: on`.
- Warnings: tap on the row logs `nav: tap -> sent|unlock`; screenshots `nav_on.png`, `nav_only.png` for review.

## Release / CI
Normal flow: branch -> smoke -> Fable review -> `main` -> `lockbar-latest`. Update `slimmediaplayer/CLAUDE.md` (new section,
log lines, manual Maps setting). First phone build: ask the owner for the `nav: on (...)` line and a lock-screen screenshot.

## Out of scope
Hiding or cancelling Maps' notification, the "Exit navigation" action, lane guidance / speed / next-next turn, the coloured traffic
segments, a status-bar chip of our own, showing the row when unlocked or on AOD, apps other than Maps and Waze, reading any
other app's notifications, parsing localized units beyond the " · " split.
