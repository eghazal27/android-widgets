# Spec: Snapshot (new app, `snapshot/`)

Status: ready for implementation (Opus, own branch `feat/snapshot`). Spec/review: Fable. Never compiled.

## Goal
Personal screenshot tool for the Pixel 10 (Android 17 QPR2, not rooted), in the spirit of "Screenshot touch":
four triggers, one small post-capture preview, files sorted into `Pictures/Snapshot/<app name>/`.

## Decision: capture with `AccessibilityService.takeScreenshot`, not MediaProjection
- MediaProjection: consent dialog for every capture session (Android 14+ tokens are single-use), needs a
  `mediaProjection` foreground service + permanent notification, shows the system "sharing screen" chip (which
  would be in every screenshot), and still needs a second mechanism to learn the foreground app.
- `takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback)` (API 30+, `android:canTakeScreenshot="true"`):
  no prompt ever, works on the lock screen, and the same service gives us the overlay window type
  (`TYPE_ACCESSIBILITY_OVERLAY`, no `SYSTEM_ALERT_WINDOW`), the foreground package, shade dismissal and
  background-activity-start exemption. Play policy would reject this use of accessibility; irrelevant for a sideloaded app.
- Costs to accept: one-time "Allow restricted settings" + enabling the service (same as SlimMediaPlayer);
  `FLAG_SECURE` windows come back black or as `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`; the system rate-limits
  calls (`ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT`: retry once after 400 ms, then give up with a toast).

## User-facing behaviour
1. **Floating button** (44 dp, 60% alpha, draggable, snaps to the nearest side edge, position saved). Tap = capture.
   Hidden on the lock screen and while the preview is up. Toggle in the app.
2. **Notification action**: one silent ongoing notification "Snapshot ready" with a `Capture` action. Toggle.
3. **Quick-settings tile** "Snapshot".
4. **Shake** (default OFF): accelerometer, 2 peaks > 2.7 g within 500 ms, 2 s cool-down, only while the screen is interactive.
5. After capture (no sound, no flash): a **preview card** (thumbnail ~96 dp wide + 4 icon buttons) slides in bottom-left
   for 5 s (swipe sideways to dismiss): **Crop**, **Share**, **Delete**, **Edit**. The file is already saved when the card appears.
6. Saved as `Pictures/Snapshot/<App label>/Snapshot_yyyyMMdd-HHmmss.png`. Label = foreground app's label;
   launcher -> `Home screen`, keyguard -> `Lock screen`, SystemUI/unknown -> `Other`.
7. `MainActivity`: setup steps (accessibility, notifications), the four toggles, "Check for updates", event log.

## Architecture
Package `com.elias.snapshot`, plain Java, no dependencies, `minSdk 33`, `compileSdk/targetSdk 36`, Gradle layout copied from `slimmediaplayer/`.
- `SnapService extends AccessibilityService`: owns button + preview windows, the shake listener and `capture(String trigger)`.
  XML: `canTakeScreenshot="true"`, `canRetrieveWindowContent="true"`, events `typeWindowStateChanged|typeWindowsChanged`,
  flags `flagRetrieveInteractiveWindows`. Static `instance` for the other components.
- **Capture sequence** (single in-flight guard): (a) if triggered from tile/notification call
  `performGlobalAction(GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE)` and wait 450 ms; (b) resolve the foreground package
  *before* hiding anything: topmost `TYPE_APPLICATION` window in `getWindows()` -> `getRoot().getPackageName()`
  (fallback: last `TYPE_WINDOW_STATE_CHANGED` package; `KeyguardManager.isKeyguardLocked()` wins);
  (c) set button + preview `View.INVISIBLE`, wait **two** `Choreographer` frames + 50 ms; (d) `takeScreenshot`;
  (e) in the callback restore the views first, then `Bitmap.wrapHardwareBuffer(buffer, colorSpace)` ->
  `copy(ARGB_8888, false)`, `buffer.close()`; (f) `Saver` on a background thread; (g) show preview.
- `Saver`: `MediaStore.Images` insert with `RELATIVE_PATH = Pictures/Snapshot/<label>`, `IS_PENDING` 1 -> 0, PNG.
  No storage permission needed (own files, API 29+). Label sanitised: strip `\/:*?"<>|` and control chars, trim, max 40 chars.
- Preview actions (activities started from the service with `FLAG_ACTIVITY_NEW_TASK`):
  Share = `ACTION_SEND` chooser, `image/png`, `FLAG_GRANT_READ_URI_PERMISSION`;
  Edit = `ACTION_EDIT` with read+write grant (Pixel's Markup handles it), fallback `ACTION_VIEW`;
  Delete = `ContentResolver.delete(uri)` + toast; Crop = `CropActivity` (full-screen image, draggable rectangle with 4 corner
  handles, `Save` overwrites the same Uri via `openOutputStream(uri, "wt")`, `Cancel`).
- `CaptureTile extends TileService` (`onClick` -> `SnapService.capture("tile")`; state unavailable when the service is off).
- `ActionReceiver` (not exported): notification action -> `capture("notification")`.
- `Updater`, `EventLog`: copied from SlimMediaPlayer; change only the release URL (`.../releases/tags/snapshot-latest`),
  asset name `snapshot.apk`, prefs name `snapshot`, log tag `Snapshot`.
- Manifest permissions: `INTERNET`, `REQUEST_INSTALL_PACKAGES`, `POST_NOTIFICATIONS`, `QUERY_ALL_PACKAGES` (labels).
  No foreground service: the accessibility binding keeps the process alive; the notification is a plain ongoing one.
- Log lines (never window text): `capture: <trigger> app=<pkg> label=<label>`, `button: rect [l,t][r,b]`,
  `saved: <relative path> WxH <ms> ms`, `capture failed: <error name>`, `preview: shown|<action>|timeout`.

## Edge cases
- Service not enabled: tile/notification/shake open `MainActivity` at the setup step instead of failing silently.
- Secure window / error: toast "Can't capture this screen", nothing saved, views restored (use `finally`).
- Rotation / fold / density change: re-clamp the button position; keep it out of the status bar and gesture areas.
- A capture while the preview is showing replaces the preview (old file kept).
- Two apps with the same label share a folder (fine). Label lookup failure -> package name.
- Lock screen: capture allowed (tile/shake); Share/Edit/Crop need unlock, so the preview only offers Delete there.
- Android 17 Advanced Protection mode may block non-tool accessibility services: document, don't work around.

## Emulator smoke test (`snapshot/ci/smoke.sh`, API 35 google_apis, same style as SlimMediaPlayer's)
Setup as in `slimmediaplayer/ci/smoke.sh` (appops `ACCESS_RESTRICTED_SETTINGS`, enable service with retries,
`pm grant ... POST_NOTIFICATIONS`). A **debug-only** exported `TestHookActivity` (`src/debug`) accepts
`--es do capture|delete_last` and `--ez sentinel true` (paints the button solid `#FF00FF`).
Gates (exit 1): crash; with Settings in front and the sentinel on, `adb exec-out screencap` **does** contain `#FF00FF`
pixels inside the logged button rect (button really visible) while the saved PNG **does not** (button hid itself);
`saved:` line present and the file exists under `/sdcard/Pictures/Snapshot/Settings/`; PNG size == `wm size`;
PNG is not uniformly black; `preview: shown` logged; `delete_last` removes the file.
Warnings: tile (`cmd statusbar add-tile` / `click-tile`) produces a second file and the shade is not in it; notification
present with a `Capture` action (`dumpsys notification`); home-screen capture lands in `Home screen/`; lock-screen capture.
Pixel checks need Pillow: `pip install pillow` in the workflow.

## Release / CI
- `.github/workflows/snapshot.yml` = copy of `slimmediaplayer.yml` with: paths `snapshot/**`, concurrency group
  `snapshot-${{ github.ref }}`, artifact `snapshot-apk`, APK name `snapshot.apk`, `BUILD_NUMBER = GITHUB_RUN_NUMBER`
  (no +100 offset), release tag **`snapshot-latest`** with `versionCode=N` in the notes, publish only from `main`.
- Results branch: use **`smoke-results-snapshot`**, not `smoke-results` (that job deletes everything that is not its own `run-*`).
- Signing: copy `slimmediaplayer/app/debug.keystore` to `snapshot/app/` (same committed debug key).
- Add `snapshot/CLAUDE.md` (approach, log lines, smoke gates) and a README row. Review branch stops after the smoke test.

## Out of scope (later ideas)
Screen recording, scrolling capture, OCR / text selection, PDF or image stitching, delayed capture timer, JPEG/quality
options, per-app rules, cloud upload, replacing the system power+volume screenshot, in-app annotation editor
(Markup covers it), partial-region capture before the shot (Crop after covers it).
