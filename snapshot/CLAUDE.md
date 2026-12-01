# Snapshot

Personal screenshot tool (spec: `specs/snapshot.md`). Package `com.elias.snapshot`, plain Java, no dependencies.

## Approach
- Capture with `AccessibilityService.takeScreenshot` (`SnapService`, `canTakeScreenshot="true"`): no consent prompt,
  no projection chip, works on the lock screen. Overlays use `TYPE_ACCESSIBILITY_OVERLAY`.
- Triggers: floating button (drag, snaps to side, position saved), ongoing notification `Capture` action
  (`ActionReceiver`), quick-settings tile (`CaptureTile`), shake (off by default, in the service).
- Capture sequence: dismiss shade (tile/notification, 450 ms) -> resolve foreground package (topmost
  `TYPE_APPLICATION` window, fallback last window-state event, keyguard wins) -> hide overlays, 2 frames + 50 ms ->
  `takeScreenshot` -> restore -> `Saver` (MediaStore, `Pictures/Snapshot/<label>/Snapshot_yyyyMMdd-HHmmss.png`) -> preview card.
- `INTERVAL_TIME_SHORT` retried once after 400 ms; any other error: toast "Can't capture this screen".
- Preview: Crop (`CropActivity`, overwrites the Uri), Share, Delete, Edit (`ACTION_EDIT`, fallback `ACTION_VIEW`);
  only Delete on the lock screen. 5 s timeout, swipe to dismiss.
- Not handled on purpose: Android 17 Advanced Protection may block the accessibility service.

## Log lines (EventLog, prefs `snapshot`, tag `Snapshot`; never window text)
`capture: <trigger> app=<pkg> label=<label>`, `button: rect [l,t][r,b]`, `saved: <path> WxH <ms> ms`,
`capture failed: <error>`, `preview: shown|<action>|timeout`, `deleted: ...`.

## CI / smoke test
- `.github/workflows/snapshot.yml`: any branch builds + runs `ci/smoke.sh` (API 35 emulator); only `main` publishes
  release `snapshot-latest` (asset `snapshot.apk`, notes `versionCode=N`, N = workflow run number).
- Results pushed to branch `smoke-results-snapshot` (`run-N/`: summary.txt, screenshots, saved PNGs, logs).
- Debug-only `TestHookActivity`: `--ez sentinel true` paints the button solid #FF00FF; `--es do capture|delete_last`.
- Gates: crash; sentinel pixels visible live but absent in the saved PNG; `saved:` + file under `Settings/`;
  PNG size == `wm size`; not all black; `preview: shown`; `delete_last` removes the file.
  Also gated: notification action fires a capture, `Home screen/`; tile shade-free + lock screen gated when provable, else warn.
- TestHookActivity requires `android.permission.DUMP` (adb shell only).
