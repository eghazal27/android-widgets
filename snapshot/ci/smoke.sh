#!/usr/bin/env bash
# Emulator smoke test for Snapshot (run by .github/workflows/snapshot.yml).
# Gates (exit 1): crash; with Settings in front and the sentinel on, the live screen shows #FF00FF
# inside the logged button rect while the saved PNG does not; "saved:" logged and the file exists
# under Pictures/Snapshot/Settings/; PNG size == wm size; PNG not uniformly black; "preview: shown"
# logged; delete_last removes the file.
# Also gated: notification Capture action (real PendingIntent via the debug hook), home-screen folder,
# and when provable: shade not in a tile capture, lock-screen capture. Unprovable steps only warn.
# App screens (last): every tab light + dark with its title and selected bar item, the gallery lists
# every capture still on disk (count + folders) and opens the viewer, Diagnostics, back -> Capture,
# remembered tab.
set -u
APK="${1:-snapshot.apk}"
PKG=com.elias.snapshot
OUT=smoke-out
mkdir -p "$OUT"
FAIL=0
note() { echo "$*" | tee -a "$OUT/summary.txt"; }
gate() { if [ "$1" = ok ]; then note "ok   $2"; else note "FAIL $2"; FAIL=1; fi; }
warn() { if [ "$1" = ok ]; then note "ok   $2"; else note "warn $2"; fi; }
DIR=/sdcard/Pictures/Snapshot

adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done'
adb shell svc power stayon true
adb shell settings put system screen_off_timeout 600000
adb shell input keyevent KEYCODE_WAKEUP
adb shell wm dismiss-keyguard

adb logcat -c
adb install -r "$APK" || { note "FAIL install"; exit 1; }
sleep 2
adb shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
for attempt in 1 2 3; do
  adb shell settings put secure enabled_accessibility_services "$PKG/$PKG.SnapService"
  adb shell settings put secure accessibility_enabled 1
  sleep 3
  cur=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
  note "a11y attempt $attempt: $cur"
  case "$cur" in *SnapService*) break;; esac
done
adb shell dumpsys accessibility | grep -iE "snapshot|Bound services" | head -4 | tee -a "$OUT/summary.txt"

eventlog() {
  adb shell run-as "$PKG" cat shared_prefs/snapshot.xml 2>/dev/null | python3 -c '
import sys, html, re
x = sys.stdin.read()
m = re.search(r"<string name=\"event_log\">(.*?)</string>", x, re.S)
print(html.unescape(m.group(1)) if m else "(no event log)")'
}
hook() { adb shell am start -n "$PKG/.TestHookActivity" "$@" >/dev/null; }
count() { adb shell "ls '$DIR/$1/'" 2>/dev/null | tr -d '\r' | grep -c '\.png$'; }

SIZE=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
note "wm size: $SIZE"

note "== Settings in front, sentinel on"
adb shell am start -W -a android.settings.SETTINGS >/dev/null
sleep 2
hook --ez sentinel true
sleep 3
eventlog > "$OUT/sentinel.log.txt"
rect=$(eventlog | grep -m1 -oE 'button: rect \[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' ')
note "button rect: ${rect:-none}"
adb exec-out screencap -p > "$OUT/live.png"

magenta() {  # prints the fraction of #FF00FF-ish pixels inside the rect
python3 - "$1" $rect <<'PY'
import sys
from PIL import Image
im = Image.open(sys.argv[1]).convert("RGB")
l, t, r, b = (int(v) for v in sys.argv[2:6])
l, t = max(l, 0), max(t, 0); r, b = min(r, im.width), min(b, im.height)
n = hit = 0
for y in range(t + 4, b - 4):
    for x in range(l + 4, r - 4):
        p = im.getpixel((x, y)); n += 1
        if p[0] > 230 and p[1] < 30 and p[2] > 230: hit += 1
print("%.3f" % (hit / n if n else 0))
PY
}
if [ -n "$rect" ]; then
  live=$(magenta "$OUT/live.png"); note "live screen magenta fraction in rect: $live"
  gate "$(python3 -c "print('ok' if $live > 0.5 else 'no')")" "button visible on the live screen (sentinel pixels)"
else
  gate no "button rect logged"
fi

note "== capture (test hook)"
before=$(count Settings)
hook --es do capture
sleep 5
eventlog > "$OUT/capture.log.txt"
adb exec-out screencap -p > "$OUT/preview.png"
grep -m1 -E 'capture: ' "$OUT/capture.log.txt" | tee -a "$OUT/summary.txt"
saved=$(grep -m1 -oE 'saved: .*' "$OUT/capture.log.txt")
note "${saved:-saved: (no line)}"
gate "$([ -n "$saved" ] && echo ok)" "saved: line logged"
gate "$(grep -q 'preview: shown' "$OUT/capture.log.txt" && echo ok)" "preview: shown logged"
f=$(adb shell ls -t "$DIR/Settings/" 2>/dev/null | tr -d '\r' | grep '\.png$' | head -1)
note "newest file in Settings/: ${f:-none} (before: $before)"
gate "$([ -n "$f" ] && echo ok)" "file exists under Pictures/Snapshot/Settings/"
if [ -n "$f" ]; then
  adb pull "$DIR/Settings/$f" "$OUT/saved.png" >/dev/null
  chk=$(python3 - "$OUT/saved.png" <<'PY'
import sys
from PIL import Image
im = Image.open(sys.argv[1]).convert("RGB")
ext = im.getextrema()
print("%dx%d %s" % (im.width, im.height, "black" if all(hi < 8 for lo, hi in ext) else "content"))
PY
)
  note "saved png: $chk"
  gate "$([ "${chk%% *}" = "$SIZE" ] && echo ok)" "PNG size == wm size ($SIZE)"
  gate "$(case "$chk" in *content) echo ok;; esac)" "PNG not uniformly black"
  if [ -n "$rect" ]; then
    sv=$(magenta "$OUT/saved.png"); note "saved png magenta fraction in rect: $sv"
    gate "$(python3 -c "print('ok' if $sv < 0.05 else 'no')")" "button hidden in the saved PNG"
  fi
  note "== delete_last"
  hook --es do delete_last
  sleep 2
  still=$(adb shell ls "$DIR/Settings/$f" 2>/dev/null | tr -d '\r')
  gate "$([ -z "$still" ] && echo ok)" "delete_last removed $f"
fi
hook --ez sentinel false
sleep 2

# Waits (up to $1 s) for a "saved: " line after mark(); the emulator sometimes needs >5 s to save.
waitsaved() { local i; for i in $(seq 1 $(( $1 * 2 ))); do since | grep -q 'saved: ' && return; sleep 0.5; done; }
# Only the log lines written since mark() (the log is newest first).
mark() { MARK=$(eventlog | head -1); }
since() { eventlog | awk -v f="$MARK" '$0==f{exit} {print}'; }
newest() { adb shell "ls -t '$DIR/$1/'" 2>/dev/null | tr -d '\r' | grep '\.png$' | head -1; }
keyguard() { adb shell dumpsys window 2>/dev/null | grep -m1 -oE '(mKeyguardShowing|isKeyguardShowing|KeyguardShowing)=[a-z]+' | tr -d '\r'; }
# Mean abs pixel difference (0-255) below the status bar, at a common size.
diffimg() {
python3 - "$1" "$2" <<'PY'
import sys
from PIL import Image, ImageChops, ImageStat
a = Image.open(sys.argv[1]).convert("L"); b = Image.open(sys.argv[2]).convert("L").resize(a.size)
box = (0, 160, a.width, a.height - 160)
print("%.1f" % ImageStat.Stat(ImageChops.difference(a.crop(box), b.crop(box))).mean[0])
PY
}
gt() { python3 -c "import sys; print('ok' if float('$1') > float('$2') else 'no')"; }
lt() { python3 -c "import sys; print('ok' if float('$1') < float('$2') else 'no')"; }

note "== notification"
adb shell dumpsys notification --noredact > "$OUT/notification.txt" 2>/dev/null
ours=$(grep -A40 -E "NotificationRecord.*pkg=$PKG" "$OUT/notification.txt" | head -60)
gate "$(echo "$ours" | grep -q 'Capture' && echo ok)" "ongoing notification with a Capture action (dumpsys)"
adb shell am start -W -a android.settings.SETTINGS >/dev/null; sleep 6   # old preview gone
mark; nb=$(count Settings)
hook --es do notification
sleep 3; waitsaved 12
since > "$OUT/notification_action.log.txt"
note "  $(grep -m1 -E 'test: notification' "$OUT/notification_action.log.txt")"
gate "$(grep -q 'capture: notification' "$OUT/notification_action.log.txt" && grep -q 'saved: ' "$OUT/notification_action.log.txt" && echo ok)" "Capture action PendingIntent fired -> capture: notification + saved: (new lines only)"
note "  files in Settings/: $nb -> $(count Settings)"

note "== quick-settings tile (shade open)"
adb shell cmd statusbar add-tile "$PKG/.CaptureTile" >/dev/null 2>&1
sleep 7   # preview from the previous capture times out
adb exec-out screencap -p > "$OUT/tile_baseline.png"
adb shell cmd statusbar expand-settings >/dev/null 2>&1; sleep 2
adb exec-out screencap -p > "$OUT/tile_shade_open.png"
shd=$(diffimg "$OUT/tile_baseline.png" "$OUT/tile_shade_open.png")
note "  shade-open vs baseline diff: $shd"
mark
adb shell cmd statusbar click-tile "$PKG/.CaptureTile" >/dev/null 2>&1
sleep 5
since > "$OUT/tile.log.txt"
grep -m1 -E 'capture: ' "$OUT/tile.log.txt" | tee -a "$OUT/summary.txt"
if grep -q 'capture: tile' "$OUT/tile.log.txt" && grep -q 'saved: ' "$OUT/tile.log.txt"; then
  note "ok   tile click -> capture: tile + saved: (new lines only)"
  tf=$(newest Settings); adb pull "$DIR/Settings/$tf" "$OUT/tile_saved.png" >/dev/null
  if [ "$(gt "$shd" 20)" = ok ]; then
    td=$(diffimg "$OUT/tile_baseline.png" "$OUT/tile_saved.png"); note "  tile PNG vs baseline diff: $td"
    gate "$(lt "$td" 8)" "shade not in the tile capture (shade was open: diff $shd; saved diff $td)"
  else
    note "warn shade did not visibly open (diff $shd); 'shade not in it' not proven"
  fi
else
  note "warn tile click produced no capture (cmd statusbar click-tile may not reach the tile on this image)"
fi
adb shell cmd statusbar collapse >/dev/null 2>&1

note "== home screen"
adb shell input keyevent KEYCODE_HOME; sleep 7
mark
hook --es do capture; sleep 3; waitsaved 12
since > "$OUT/home.log.txt"
grep -m1 -E 'capture: ' "$OUT/home.log.txt" | tee -a "$OUT/summary.txt"
gate "$(grep -q 'saved: Pictures/Snapshot/Home screen/' "$OUT/home.log.txt" && [ "$(count 'Home screen')" -gt 0 ] && echo ok)" "home-screen capture saved in 'Home screen/'"
hf=$(newest 'Home screen'); [ -n "$hf" ] && adb pull "$DIR/Home screen/$hf" "$OUT/home_saved.png" >/dev/null

note "== lock screen (delayed test-hook capture)"
# The hook cannot start over the keyguard, so it is started unlocked with a 9 s delay and the device is locked meanwhile.
adb shell svc power stayon false
adb shell locksettings set-pin 1234 >/dev/null
sleep 6
mark
hook --es do capture --el delay 9000
sleep 1
adb shell input keyevent KEYCODE_SLEEP; sleep 3; adb shell input keyevent KEYCODE_WAKEUP; sleep 1
kg=$(keyguard); note "  keyguard: ${kg:-unknown}"
adb shell dumpsys window 2>/dev/null | grep -iE 'keyguard' | head -5 > "$OUT/keyguard.txt"
sleep 9
adb exec-out screencap -p > "$OUT/lock.png"
since > "$OUT/lock.log.txt"
grep -m1 -E 'capture: ' "$OUT/lock.log.txt" | tee -a "$OUT/summary.txt"
if grep -q 'label=Lock screen' "$OUT/lock.log.txt"; then
  gate "$(grep -q 'saved: Pictures/Snapshot/Lock screen/' "$OUT/lock.log.txt" && echo ok)" "lock-screen capture saved in 'Lock screen/' (app saw keyguard locked)"
  lf=$(newest 'Lock screen'); [ -n "$lf" ] && adb pull "$DIR/Lock screen/$lf" "$OUT/lock_saved.png" >/dev/null
else
  note "warn no lock-screen capture in the new log lines (keyguard ${kg:-unknown}); lock-screen path not proven"
fi
adb shell locksettings clear --old 1234 >/dev/null 2>&1

# ---------------------------------------------------------------- app screens
# Last: uiautomator dumps suspend accessibility services. Every tab light + dark (screenshots
# app_tab_*.png), titles + selected tab asserted, the gallery must list the captures made above.
note "== app screens"
adb shell svc power stayon true
adb shell input keyevent KEYCODE_WAKEUP; sleep 1
adb shell wm dismiss-keyguard; sleep 1
adb shell input keyevent KEYCODE_HOME; sleep 1
W=${SIZE%x*}; H=${SIZE#*x}
APP_FAIL=""; APP_WARN=""
shot() { adb exec-out screencap -p > "$OUT/$1.png"; }
dump() {  # $1 = name -> $OUT/$1.ui.xml, prints the texts (text + content-desc), one per line
  timeout 40 adb shell uiautomator dump /sdcard/smoke_app.xml >/dev/null 2>&1
  adb shell cat /sdcard/smoke_app.xml > "$OUT/$1.ui.xml" 2>/dev/null
  python3 - "$OUT/$1.ui.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit()
for n in root.iter("node"):
    for k in ("text", "content-desc"):
        v = n.get(k)
        if v: print(v)
PY
}
# centre <dump> <mode> <value>: "x y" of the first node whose text equals (mode=text) or whose
# content-desc starts with (mode=descpre) the value.
centre() {
  python3 - "$OUT/$1.ui.xml" "$2" "$3" <<'PY'
import re, sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit()
mode, v = sys.argv[2], sys.argv[3]
for n in root.iter("node"):
    ok = n.get("text") == v if mode == "text" else (n.get("content-desc") or "").startswith(v)
    if ok:
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2); break
PY
}
# tabq <dump> <mode> <tab>: tab -> "x y" of the clickable bottom-bar item (bottom 15%);
# title -> "ok" if the page title is in the top 25%; sel -> "ok" if the bar item is selected.
tabq() {
  python3 - "$OUT/$1.ui.xml" "$2" "$3" "$H" <<'PY'
import re, sys, xml.etree.ElementTree as ET
f, mode, name, H = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
try:
    root = ET.parse(f).getroot()
except Exception:
    sys.exit()
for n in root.iter("node"):
    l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds", "[0,0][0,0]")))
    cy = (t + b) // 2
    if mode == "title" and n.get("text") == name and cy < H * 0.25:
        print("ok"); break
    if mode in ("tab", "sel") and n.get("content-desc") == name and n.get("clickable") == "true" and cy > H * 0.85:
        if mode == "tab": print((l + r) // 2, cy); break
        if n.get("selected") == "true": print("ok"); break
PY
}
heading() {  # heading <dump> <text>: "ok" if a node with exactly this text sits above the bottom bar
  python3 - "$OUT/$1.ui.xml" "$2" "$H" <<'PY'
import re, sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit()
for n in root.iter("node"):
    l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds", "[0,0][0,0]")))
    if n.get("text") == sys.argv[2] and (t + b) // 2 < int(sys.argv[3]) * 0.85:
        print("ok"); break
PY
}
need() {  # $1 = texts, $2 = screen, rest = required regexes
  local texts="$1" scr="$2"; shift 2
  for want in "$@"; do echo "$texts" | grep -qE "$want" || APP_FAIL="$APP_FAIL; $scr: missing \"$want\""; done
}
absent() {
  local texts="$1" scr="$2"; shift 2
  for bad in "$@"; do echo "$texts" | grep -qF "$bad" && APP_FAIL="$APP_FAIL; $scr: unexpected \"$bad\""; done
}
CUR=""
gotab() {  # gotab <tab> <shot name>: tap the bar item, screenshot, dump, require title + selection. Texts -> $GT
  local name="$1" shotname="$2" xy
  GT=""
  [ -n "$CUR" ] || { CUR=gotab_pre; dump "$CUR" >/dev/null; }
  xy=$(tabq "$CUR" tab "$name")
  if [ -z "$xy" ]; then dump gotab_retry >/dev/null; CUR=gotab_retry; xy=$(tabq "$CUR" tab "$name"); fi
  if [ -z "$xy" ]; then APP_FAIL="$APP_FAIL; no bottom-bar item \"$name\""; return; fi
  adb shell input tap $xy; sleep 1.5
  shot "$shotname"
  GT=$(dump "$shotname"); CUR="$shotname"
  [ "$(tabq "$shotname" title "$name")" = ok ] || APP_FAIL="$APP_FAIL; $shotname: page title \"$name\" not shown"
  [ "$(tabq "$shotname" sel "$name")" = ok ] || APP_FAIL="$APP_FAIL; $shotname: tab \"$name\" not marked selected"
}
launch() {  # $@ = extra am args; paused first so onResume runs
  adb shell input keyevent KEYCODE_HOME; sleep 1
  adb shell am start -W -n "$PKG/.MainActivity" "$@" >/dev/null; sleep 2.5
  CUR=""
}
TABS="Capture Gallery Options Settings"

# What is on disk (the gallery must show it).
adb shell "find $DIR -type f \( -name '*.png' -o -name '*.jpg' \)" 2>/dev/null | tr -d '\r' > "$OUT/gallery_files.txt"
NFILES=$(grep -c . "$OUT/gallery_files.txt")
FOLDERS=$(sed -E "s#^$DIR/##; s#/[^/]*\$##" "$OUT/gallery_files.txt" | grep -v '\.' | sort -u)
note "  files on disk: $NFILES in: $(echo "$FOLDERS" | tr '\n' ',' )"

gallery_check() {  # $1 = suffix ("" / _dark): Gallery tab; counts, folders, a thumbnail opens the viewer
  local sfx="$1" texts more xy tv
  gotab Gallery "app_tab_gallery$sfx"; texts=$GT
  need "$texts" "gallery$sfx" "^$NFILES shots?\$"
  nthumbs=$(echo "$texts" | grep -c '^Screenshot from ')
  [ "$nthumbs" -gt 0 ] || APP_FAIL="$APP_FAIL; gallery$sfx: no thumbnails"
  # Scroll down to collect the folders below the fold.
  adb shell input swipe $((W/2)) $((H*7/10)) $((W/2)) $((H*3/10)) 300; sleep 1
  more=$(dump "app_tab_gallery${sfx}_scrolled"); shot "app_tab_gallery${sfx}_scrolled"
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    { [ "$(heading "app_tab_gallery$sfx" "$f")" = ok ] || [ "$(heading "app_tab_gallery${sfx}_scrolled" "$f")" = ok ]; } \
      || APP_FAIL="$APP_FAIL; gallery$sfx: folder \"$f\" not shown"
  done <<< "$FOLDERS"
  adb shell input swipe $((W/2)) $((H*3/10)) $((W/2)) $((H*7/10)) 300; sleep 0.4
  adb shell input swipe $((W/2)) $((H*3/10)) $((W/2)) $((H*7/10)) 300; sleep 1
  dump "app_tab_gallery${sfx}_top" >/dev/null; CUR="app_tab_gallery${sfx}_top"
  xy=$(centre "$CUR" descpre "Screenshot from ")
  if [ -n "$xy" ]; then
    adb shell input tap $xy; sleep 2
    shot "app_gallery_viewer$sfx"; tv=$(dump "app_gallery_viewer$sfx")
    need "$tv" "viewer$sfx" "^Open$" "^Share$" "^Crop$" "^Delete$" "Snapshot_[0-9-]+\.(png|jpg)"
    adb shell input keyevent KEYCODE_BACK; sleep 1
    dump app_after_viewer >/dev/null; CUR=app_after_viewer
    [ "$(tabq app_after_viewer title Gallery)" = ok ] || APP_FAIL="$APP_FAIL; back from the viewer$sfx did not return to Gallery"
  else
    APP_FAIL="$APP_FAIL; gallery$sfx: no thumbnail to tap"
  fi
}

launch --ei tab 0
gotab Capture app_tab_capture; tcap=$GT
need "$tcap" capture "Snapshot is ready" "Take screenshot now" "Floating button" "Shake to capture" \
  "Notification action" "Quick Settings tile"
gallery_check ""
gotab Options app_tab_options; topt=$GT
need "$topt" options "Sort into app folders" "File format" "^PNG$" "^JPEG$" "Preview card" "^Size$" "^Opacity$"
absent "$topt" options "JPEG quality"
# JPEG shows the quality choice and writes the pref; back to PNG (warn-only: behaviour, not look).
xy=$(centre app_tab_options text JPEG)
if [ -n "$xy" ]; then
  adb shell input tap $xy; sleep 1; shot app_tab_options_jpeg; tj=$(dump app_tab_options_jpeg)
  echo "$tj" | grep -q "JPEG quality" || APP_WARN="$APP_WARN; JPEG quality choice not shown after picking JPEG"
  adb shell run-as "$PKG" cat shared_prefs/snapshot.xml 2>/dev/null | grep -q 'name="format" value="1"' \
    || APP_WARN="$APP_WARN; format pref not 1 after picking JPEG"
  xy=$(centre app_tab_options_jpeg text PNG); [ -n "$xy" ] && { adb shell input tap $xy; sleep 1; }
  CUR=app_tab_options_jpeg
fi
gotab Settings app_tab_settings; tset=$GT
need "$tset" settings "Build [0-9]+" "Accessibility service" "App info" "About & diagnostics"
tall=$(printf '%s\n%s\n%s\n' "$tcap" "$topt" "$tset")
absent "$tall" tabs "Event log" "Refresh log"
# Back from another tab returns to Capture (and stays in the app).
adb shell input keyevent KEYCODE_BACK; sleep 1.2
shot app_back; dump app_back >/dev/null; CUR=app_back
[ "$(tabq app_back title Capture)" = ok ] || APP_FAIL="$APP_FAIL; back from Settings did not return to Capture"
# Diagnostics: Settings > About & diagnostics.
gotab Settings app_tab_settings2
xy=$(centre app_tab_settings2 text "About & diagnostics")
if [ -n "$xy" ]; then
  adb shell input tap $xy; sleep 3
  shot app_diagnostics; td=$(dump app_diagnostics)
  need "$td" diagnostics "Diagnostics" "Event log" "^Copy$" "^Share$" "^Clear$" "saved: Pictures/Snapshot/"
  adb shell input keyevent KEYCODE_BACK; sleep 1.2
  dump app_after_diag >/dev/null; CUR=app_after_diag
  [ "$(tabq app_after_diag title Settings)" = ok ] || APP_WARN="$APP_WARN; back from Diagnostics did not land on Settings"
else
  APP_FAIL="$APP_FAIL; no \"About & diagnostics\" row to tap"
fi
# Remembered tab: Options, leave, relaunch without an extra -> Options.
gotab Options app_tab_options_pre
launch
dump app_remembered >/dev/null; CUR=app_remembered; shot app_remembered
[ "$(tabq app_remembered title Options)" = ok ] || APP_FAIL="$APP_FAIL; relaunch did not reopen the last tab (Options)"

# Dark theme: every tab again; the recreate keeps the selected tab.
gotab Gallery app_tab_gallery_predark
adb shell cmd uimode night yes >/dev/null 2>&1; sleep 3
dump app_dark_recreated >/dev/null; CUR=app_dark_recreated
[ "$(tabq app_dark_recreated title Gallery)" = ok ] || APP_WARN="$APP_WARN; selected tab (Gallery) not kept across the dark-mode recreate"
gotab Capture app_tab_capture_dark
gallery_check _dark
gotab Options app_tab_options_dark
gotab Settings app_tab_settings_dark
xy=$(centre app_tab_settings_dark text "About & diagnostics")
if [ -n "$xy" ]; then adb shell input tap $xy; sleep 3; shot app_diagnostics_dark; adb shell input keyevent KEYCODE_BACK; sleep 1; fi
adb shell cmd uimode night no >/dev/null 2>&1; sleep 2

# "Take screenshot now" (warn-only: the dumps above may have suspended the service).
launch --ei tab 0
dump app_shoot >/dev/null
xy=$(centre app_shoot text "Take screenshot now")
mark
if [ -n "$xy" ]; then
  adb shell input tap $xy; sleep 5
  since > "$OUT/shoot_now.log.txt"
  if grep -q 'capture: app' "$OUT/shoot_now.log.txt" && grep -q 'saved: ' "$OUT/shoot_now.log.txt"; then
    note "ok   Take screenshot now -> capture: app + saved:"
  else
    note "warn Take screenshot now produced no capture ($(head -2 "$OUT/shoot_now.log.txt" | tr '\n' ' '))"
  fi
else
  note "warn no 'Take screenshot now' button found"
fi
launch --ei tab 0

[ -z "$APP_WARN" ] || note "warn app screens:${APP_WARN#;}"
if [ -z "$APP_FAIL" ]; then note "ok   app screens: tabs (light + dark), gallery, viewer, diagnostics, back, remembered tab"
else note "FAIL app screens:${APP_FAIL#;}"; FAIL=1; fi


adb shell ls -R "$DIR" > "$OUT/files.txt" 2>&1
adb logcat -d > "$OUT/logcat.txt"
eventlog > "$OUT/eventlog_final.txt"
echo "---- event log (newest first) ----"; cat "$OUT/eventlog_final.txt"
echo "---- files ----"; cat "$OUT/files.txt"

note "== verdict"
if grep -A3 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -q "$PKG"; then
  note "FAIL app crashed (see logcat.txt)"; FAIL=1
fi
note "result: $([ $FAIL = 0 ] && echo PASS || echo FAIL)"
exit $FAIL
