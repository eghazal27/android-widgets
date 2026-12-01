# Spec: SlimMediaPlayer app screen redesign (settings app, not a debug page)

Status: ready for implementation (Opus, branch `feat/smp-ui`). Spec/review: Fable. Never compiled. Base: main = build 131.
Plain Java, framework views only, no deps, minSdk 33. Pref keys, `Updater`, `Sleep*`, package name stay as they are.

## Files
- `MainActivity` rewritten (settings). New `DiagnosticsActivity` (not exported, `parentActivityName=.MainActivity`).
- New `Ui.java` (package-private statics): palette, `dp`, `card()`, `title()`, `switchRow()`, `button()`, `expander()`,
  `applyInsets()`. Both activities use it; no XML layouts.
- `res/values/styles.xml`: `Theme.Smp` parent `@android:style/Theme.DeviceDefault.DayNight`, `windowActionBar=false`,
  `windowNoTitle=true`, transparent status/nav bars. Use it for both activities.
- `LockBarService`, `EventLog`, `ci/smoke.sh`, `CLAUDE.md` (short "App screen" section): see below.

## Visual rules (`Ui`)
- Night = `uiMode & UI_MODE_NIGHT_MASK`. Colours from `android.R.color` (dynamic, API 31+), resolved with `getColor`:

  | role | dark | light |
  |---|---|---|
  | background | `system_neutral1_900` | `system_neutral1_50` |
  | card | `system_neutral1_800` | `system_neutral1_0` |
  | text / dim text | `system_neutral1_50` / `system_neutral2_300` | `system_neutral1_900` / `system_neutral2_600` |
  | primary (filled button, switch on, titles) / on-primary | `system_accent1_200` / `system_accent1_800` | `system_accent1_600` / `system_accent1_0` |
  | hero active bg / its text | `system_accent1_700` / `system_accent1_50` | `system_accent1_100` / `system_accent1_900` |
  | hero setup bg / its text | `system_accent3_700` / `system_accent3_50` | `system_accent3_100` / `system_accent3_900` |
  | tonal button | `system_accent2_700` | `system_accent2_100` |
- Header "SlimMediaPlayer" 34sp, start-aligned, 48dp above / 20dp below; no build number there. Cards: radius 28dp, padding
  20dp, 12dp between cards, 16dp screen margin. Hero radius 36dp. Card title 18sp medium in primary colour inside the card
  (no ALL-CAPS headings); one-line description 14sp dim under it. Buttons: pills, min height 52dp, 15sp medium.
- `switchRow(title, summary, key, default, onChange)`: horizontal row, min height 64dp, text column weight 1 (title 16sp,
  summary 13sp dim), `Switch` end-aligned and vertically centred, tinted with `setThumbTintList` / `setTrackTintList`
  (checked = primary, unchecked = dim). Whole row clickable (toggles the switch); switch not focusable on its own.
- `expander(label)`: row "label  ⌄/⌃" that shows/hides a child container (`LayoutTransition` on the card); collapsed by
  default; state not persisted.
- Edge-to-edge: `ScrollView` with `clipToPadding=false`; insets (system bars + cutout) as padding, plus 24dp at the bottom.
  Light mode: `getWindow().getInsetsController().setSystemBarsAppearance(LIGHT_STATUS|LIGHT_NAVIGATION, same)`.
- Every string below is final copy. No log jargon, no build history on the main screen.

## Main screen
```
 SlimMediaPlayer
 ╭──────────────────────────────────────╮   HERO, state A (both permissions granted)
 │  ✓   SlimMediaPlayer is active       │   subtitle: "Play something and lock your phone."
 │      Play something and lock …       │   (master switch off: "⏸ SlimMediaPlayer is off" /
 ╰──────────────────────────────────────╯    "Turn on the lock-screen player below.")
 ╭──────────────────────────────────────╮   HERO, state B (something missing): only the FIRST
 │  Step 1 of 2                         │   missing step, one filled full-width button.
 │  Allow notification access           │
 │  Lets SlimMediaPlayer see what's     │
 │  playing and control it.             │
 │  [   Open notification access    ]   │
 ╰──────────────────────────────────────╯
 ╭ Lock-screen player ────────────── ◉ ─╮  "A slim media bar at the bottom of your lock screen."
 ╰──────────────────────────────────────╯
 ╭ Navigation ──────────────────────────╮  "Shows your next turn above the player while you navigate."
 │ Google Maps                      ◉   │
 │ Waze                             ○   │  disabled (alpha .4) while Google Maps is off
 │ Hide Maps' own lock-screen card  ⌄   │
 ╰──────────────────────────────────────╯
 ╭ Double-tap to sleep ─────────────────╮  "Double-tap empty space on your home screen to lock the phone."
 │ [      Add widget to home screen   ] │
 │ Also available: the "Sleep" Quick    │
 │ Settings tile and app shortcut.      │
 │ Advanced                         ⌄   │
 ╰──────────────────────────────────────╯
 ╭ Build 131 · Up to date      [ Check ]╮  Updates: one row
 ╰──────────────────────────────────────╯
   About & diagnostics                 ›    plain row, no card
```
**Hero / setup** (recomputed in `onResume`, using the existing `isEnabled()`):
- Step 1 = notification access (copy above; `ACTION_NOTIFICATION_LISTENER_SETTINGS`). Step 2 = "Turn on the accessibility
  service" / "Lets SlimMediaPlayer draw the player on the lock screen. It reads the lock screen's layout, never your
  notifications or apps." / button "Open accessibility settings". If only one is missing, drop the "Step n of 2" line.
- Both granted: no buttons at all. The old status lines and the three always-visible buttons are deleted.
- "Restricted settings" help is shown only inside the hero and only when `blocked`: `AppOpsManager.unsafeCheckOpNoThrow(
  "android:access_restricted_settings", uid, pkg) != MODE_ALLOWED` (wrap in try/catch: any exception = unknown), OR the user
  already tapped the step button once and came back still not granted (boolean field, set on click, checked in `onResume`).
  Copy: "Android blocked this? Open App info, tap ⋮ (top right), then 'Allow restricted settings', and try again." +
  tonal button "Open App info" (`ACTION_APPLICATION_DETAILS_SETTINGS`). Verify the app-op on the emulator (the smoke
  script sets it with `appops set ... ACCESS_RESTRICTED_SETTINGS allow`); if it is unreadable, keep only the second rule.
- While setup is incomplete, the settings cards stay visible below at full opacity (they are harmless).

**Lock-screen player**: new pref `bar_enabled` (default true), constant in `LockBarService`. One switch, nothing else.
In `LockBarService`, the method that computes `boolean watch = awake && locked && ...` treats `!bar_enabled` like "nothing
to show": `hideBar("off")`, no scan, no nav row; a pref listener re-runs that method. No other behaviour change.
The old "Position" card and its text are deleted (including "quick flick down dismisses", "build-112 placeholder").

**Navigation**: switches keep `MediaListener.PREF_NAV` (default on) / `PREF_WAZE` (default off) + `MediaListener.rescan()`.
Summaries: Google Maps "Turn, distance and arrival time", Waze "Same, for Waze". Under the switches, dim 13sp: "Only
reads Maps and Waze navigation notifications, nothing else." Expander body (current steps, reworded, numbered):
"Android can't let an app hide it for you. 1. Settings > Apps > Maps > Notifications > Navigation > Lock screen > Don't
show notifications at all. 2. Still there? In the same place turn off Live info, then Settings > Notifications >
Notifications on lock screen > Compact view. Keep Maps notifications on, or the turn row has nothing to show."

**Double-tap to sleep**: "Add widget" calls `AppWidgetManager.requestPinAppWidget(new ComponentName(this,
SleepWidget.class), null, null)` when `isRequestPinAppWidgetSupported()`; if unsupported or it returns false, toast
"Long-press your home screen > Widgets > SlimMediaPlayer". Below the button, dim: "The widget is invisible. Resize it over
the empty area that should react." Advanced expander: "Show widget outline" (`Sleep.PREF_OUTLINE`, "Helps while placing
it"), "Sleep icon in the app drawer" (`Sleep.PREF_ICON`, "For Quick Tap > Open app"; same component toggle as today),
"Anywhere on the home screen" and "On the lock screen" (`PREF_DTS_HOME` / `PREF_DTS_LOCK`, each with an "Experimental"
suffix), then the caveat: "Experimental modes can't see where you tapped, so two quick taps anywhere may lock the phone."

**Updates**: one row, text weight 1 + compact button. States from `Updater.Listener`: "Build N · Up to date" [Check];
"Build N · Checking…" (button disabled); "Build M available" [Install] (filled); "Downloading…" / "Confirm the install
prompt" (disabled); errors "Couldn't check. Try again." [Check]. Map by adding `onState(enum, detail)` to the listener or
by matching the existing messages; raw exception text goes to `EventLog` only. Install flow (unknown-sources redirect,
`Updater.install`) unchanged; the redirect message becomes "Allow installs for SlimMediaPlayer, then tap Install again."
Auto-check on `onCreate` stays.

**About & diagnostics** row: opens `DiagnosticsActivity`.

## Diagnostics screen
```
 ←  Diagnostics
 ╭ About ───────────────────────────────╮  SlimMediaPlayer 0.2.131 (build 131) · Android 17 · Pixel 10
 │ Notification access ✓  Accessibility ✓│  bar_enabled / nav / waze / dts flags on one dim line
 ╰──────────────────────────────────────╯
 ╭ How to test ⌄ ───────────────────────╮  collapsed; today's "How to test" text minus the stale parts
 ╰──────────────────────────────────────╯
 ╭ Event log ───────────────────────────╮
 │ [ Copy ] [ Share ] [ Clear ]         │  tonal buttons, equal weight
 │ 13:23:52  place: bottom pill at …    │  monospace 12sp, selectable, live-updating (move the
 │ 13:23:52  sysui: lock screen         │  existing pref listener + showLog here)
 ╰──────────────────────────────────────╯
```
"←" is a 48dp text button calling `finish()`. Copy = `ClipboardManager` + toast "Log copied". Share = `ACTION_SEND`
`text/plain` chooser with a first line "SlimMediaPlayer build N, Android R, MODEL". Clear = `EventLog.clear`.
Place / rect / ids details exist only as log lines here; nothing on the main screen refers to the log.

## Privacy: no SystemUI text in the log
`LockBarService.trackShade()` currently logs `sysui: "<first 24 chars of the pane title>"`, which is notification or
screen text in practice ("Exit the parking lot tow...", "News", "Edit screenshot"). Change:
- Classify the event text in memory exactly as today, then log only `sysui: shade | lock screen | other`, and only when
  the category changes. Delete `pane` / `lastSysui` string logging; no `getText()` / content-description character may
  reach `EventLog` or logcat. Fix the method comment and `a11y_description` if it implies otherwise.
- `EventLog.read()` drops any stored line containing `sysui: "` (old builds' lines) and rewrites the pref once.
- Audit the other `EventLog.add` calls: window titles (`cover: volume panel`), session lines and exception messages must
  carry ids / package names / classes only, never titles or text. State the result in the PR.

## Smoke test (`ci/smoke.sh`)
1. Privacy gate (extend the existing "notification text in the event log" check; same files plus `logcat.txt` lines
   tagged `LockBar`): FAIL if any line matches `sysui: "` or `sysui: ` followed by anything other than
   `shade|lock screen|other`. Add `SmokePane` to the canary regex and open a SystemUI pane carrying it while locked (the
   posted notification's title already does this for the shade: keep `SmokeNotif`).
2. New section "app screens", last (uiautomator dumps suspend the accessibility service), after unlocking with the PIN:
   - `am start -W -n $PKG/.MainActivity`; `shot app_main`; `uiautomator dump`; gate on texts "SlimMediaPlayer is active",
     "Lock-screen player", "Navigation", "Double-tap to sleep", "Add widget to home screen", "About & diagnostics",
     `Build [0-9]+`; gate that "Grant", "Allow restricted settings", "How to test", "Event log" are absent.
   - Swipe up, `shot app_main_bottom`. Tap "About & diagnostics" (bounds from the dump); `shot app_diagnostics`; dump;
     gate on "Diagnostics", "Event log", "Copy", "Share", "Clear"; gate that the dump holds no canary string.
   - Setup state: `cmd notification disallow_listener`, relaunch MainActivity, `shot app_setup`; gate on "Allow
     notification access" + "Open notification access" present and "SlimMediaPlayer is active" absent; re-allow.
   - `bar_enabled`: warn-only check that toggling it off logs `bar hidden (off)` on the next lock.
   - Crash gate (existing `FATAL EXCEPTION` check) must run after this section.

## Acceptance
Main screen fits the wireframe in dark and light with the wallpaper accent; no setup button visible once granted; no
developer text outside Diagnostics; log contains no SystemUI / notification text; smoke green with the three new screenshots.
