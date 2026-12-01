#!/usr/bin/env bash
# Emulator smoke test for SlimMediaPlayer (run by .github/workflows/slimmediaplayer.yml).
# Installs the APK, grants permissions, plays a fake song, walks through lock-screen
# scenarios and saves a screenshot + the in-app event log at every checkpoint into smoke-out/.
# Gate (exit 1): crash, bar never shown on the lock screen, bar gone after 9 s on it, the pill
# not in the bottom band (top above 70% of the screen, or overlapping the lock icon found in
# the uiautomator dump), or the bar still up over a running screensaver.
# Everything else (shade / QS / volume-panel hiding, unlock) is reported in smoke-out/summary.txt.
set -u
APK="${1:-lockbar.apk}"
PKG=com.elias.lockbar
OUT=smoke-out
mkdir -p "$OUT"
FAIL=0
# Privacy canaries: notification text that must never reach the event log or logcat.
CANARY='SmokeStreet|Smoke Street|SmokeVoice|Exit navigation|SmokeNotif|SmokePane|Turn left|Arrive 7|must stay at the bottom'
note() { echo "$*" | tee -a "$OUT/summary.txt"; }

adb wait-for-device
adb shell 'while [ "$(getprop sys.boot_completed)" != "1" ]; do sleep 1; done'
adb shell settings put global window_animation_scale 1
adb shell settings put global transition_animation_scale 1
adb shell svc power stayon false
adb shell settings put system screen_off_timeout 600000

adb logcat -c
adb install -r "$APK" || { note "FAIL install"; exit 1; }
sleep 2
# Same as "App info > Allow restricted settings" on the phone; otherwise Android skips
# the accessibility service ("disallowed by AppOps").
adb shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow
adb shell cmd notification allow_listener "$PKG/$PKG.MediaListener"
note "appops: $(adb shell appops get "$PKG" ACCESS_RESTRICTED_SETTINGS 2>&1)"
for attempt in 1 2 3; do
  adb shell settings put secure enabled_accessibility_services "$PKG/$PKG.LockBarService"
  adb shell settings put secure accessibility_enabled 1
  sleep 3
  cur=$(adb shell settings get secure enabled_accessibility_services | tr -d '\r')
  note "a11y attempt $attempt: $cur"
  case "$cur" in *LockBarService*) break;; esac
done
adb logcat -d | grep -iE "AccessibilitySecurityPolicy|AccessibilityManager.*lockbar|restricted" | tail -10 | tee -a "$OUT/summary.txt"
adb shell locksettings set-pin 1234 >/dev/null   # secure lock, like the phone
adb shell am start -W -n "$PKG/.TestPlayerActivity" >/dev/null
sleep 3

note "== diagnostics"
note "a11y enabled: $(adb shell settings get secure enabled_accessibility_services)"
adb shell dumpsys accessibility | grep -iE "lockbar|Bound services|Enabled services" | head -5 | tee -a "$OUT/summary.txt"
adb shell dumpsys media_session | grep -iE "SlimMediaPlayerTest|state=" | head -4 | tee -a "$OUT/summary.txt"
adb shell run-as "$PKG" ls shared_prefs 2>&1 | tee -a "$OUT/summary.txt"

eventlog() {
  adb shell run-as "$PKG" cat shared_prefs/lockbar.xml 2>/dev/null | python3 -c '
import sys, html, re
x = sys.stdin.read()
m = re.search(r"<string name=\"event_log\">(.*?)</string>", x, re.S)
print(html.unescape(m.group(1)) if m else "(no event log)")'
}
# Newest-first log: the first bar shown/back/hidden line is the current state.
barstate() {
  eventlog | grep -m1 -oE 'bar (shown|back|hidden)[^ ]*( \([^)]*\))?' || echo "unknown"
}
shot() {
  sleep "${2:-0}"
  adb exec-out screencap -p > "$OUT/$1.png"
  eventlog > "$OUT/$1.log.txt"
  local st; st=$(barstate)
  note "$(printf '%-14s %s' "$1" "$st")"
  echo "$st"
}

note "== lock + wake"
adb shell input keyevent KEYCODE_SLEEP; sleep 3
adb shell input keyevent KEYCODE_WAKEUP
# Keep the locked screen lit until the screensaver section: the keyguard's own 10 s timeout
# otherwise turns it off and later checks read a stale state over black screenshots.
( while true; do adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1; sleep 3; done ) &
KEEPER=$!
s1=$(shot locked_1s 1 | tail -1)
s4=$(shot locked_4s 3 | tail -1)
s9=$(shot locked_9s 5 | tail -1)

# Before any uiautomator dump: dumps unbind/rebind accessibility services, which looks like a hide.
note "== swipe down on the pill (must NOT hide it)"
# uiautomator dumps make Android unbind/rebind accessibility services; wait until the bar is back and settled.
for i in $(seq 1 15); do case "$(barstate)" in "bar shown"*|"bar back"*) break;; esac; sleep 1; done
sleep 3
sleep 1  # rect is logged ~1 s after the pill settles
rect=$(eventlog | grep -m1 -oE 'rect: pill \[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' ')
if [ -n "$rect" ]; then
  set -- $rect; px=$(( ($1 + $3) / 2 )); py=$(( ($2 + $4) / 2 ))
  # Explicit DOWN / MOVE... / UP (one adb call): every step is a real MOVE, so emulator lag can't turn
  # it into a tap. If the log still shows a tap-like expand, collapse and retry once before failing.
  swipe_down() {
    local cmd="input motionevent DOWN $px $py" k
    for k in 1 2 3 4 5 6 7 8 9 10 11; do cmd="$cmd; input motionevent MOVE $px $((py + k * 20))"; done
    adb shell "$cmd; input motionevent UP $px $((py + 220))"
  }
  for attempt in 1 2; do
    first=$(eventlog | head -1)
    swipe_down
    sw=$(shot swipe_down 2 | tail -1)
    # Only log lines written since the swipe (log is newest first).
    newlines=$(eventlog | awk -v f="$first" '$0==f{exit} {print}')
    echo "$newlines" > "$OUT/swipe_down.new.txt"
    rect_after=$(eventlog | grep -m1 -oE 'rect: pill \[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' ')
    echo "$newlines" | grep -qE "expanded|dismissed" || break
    if [ "$attempt" = 1 ]; then
      note "warn swipe down attempt 1 expanded the pill ($(echo "$newlines" | grep -E 'expanded|dismissed' | head -1)); collapsing and retrying"
      adb shell input tap $px $py; sleep 2   # tap collapses
    fi
  done
  if echo "$newlines" | grep -qE "expanded|dismissed"; then
    note "FAIL swipe down on the pill expanded or dismissed it: $(echo "$newlines" | grep -E 'expanded|dismissed' | head -1)"; FAIL=1
  fi
  [ -n "$rect_after" ] && [ "$rect_after" != "$rect" ] && note "warn pill rect changed after the swipe: $rect -> $rect_after"
  case "$sw" in "bar shown"*|"bar back"*) note "ok   still shown after a swipe down on the pill";;
    *) note "FAIL hidden by a swipe down on the pill ($sw)"; FAIL=1;; esac
else
  note "warn no pill rect in the log, swipe-down test skipped"
fi


note "== placement (bottom pill)"
SIZE=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1)
W=${SIZE%x*}; H=${SIZE#*x}
DENS=$(adb shell wm density | grep -oE '[0-9]+' | tail -1)
# Where the pill is: "rect: pill [l,t][r,b] of WxH" = measured on screen by the service
# (View.getLocationOnScreen), "place: bottom pill at a%-b% (by ids ...|fallback) px=[...]" = intended.
logline() { cat "$OUT"/*.log.txt 2>/dev/null | grep -m1 -oE "$1" ; }
pill_lines() {
  eventlog > "$OUT/$1.log.txt"
  rectl=$(eventlog | grep -m1 -oE 'rect: pill .*' || true)
  place=$(eventlog | grep -m1 -oE 'place: bottom pill .*' || true)
  [ -z "$rectl" ] && rectl=$(logline 'rect: pill .*')
  [ -z "$place" ] && place=$(logline 'place: bottom pill .*')
  note "${place:-place: (no line)}"; note "${rectl:-rect: (no line)}"
}
pill_lines placement
# The real window frame as the window manager sees it (includes 8 dp transparent padding above / below).
adb shell dumpsys window windows > "$OUT/windows.txt" 2>/dev/null
frame=$(grep -A40 -E 'Window\{[^}]* LockBar\}' "$OUT/windows.txt" | grep -m1 -oE '(mFrame|frame)=\[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' || true)
note "LockBar window: ${frame:-not found in dumpsys window}"
# SystemUI's view tree for the lock icon bounds. NOTE: uiautomator suspends accessibility
# services while it runs, so the bar goes away and comes back ("service connected") after it.
timeout 40 adb shell uiautomator dump /sdcard/smoke_ui.xml >/dev/null 2>&1
adb shell cat /sdcard/smoke_ui.xml > "$OUT/locked.ui.xml" 2>/dev/null
band_check() {  # prints "ok ..." / "FAIL ..." / "unknown ..."
python3 - "$OUT/locked.ui.xml" "$H" "${DENS:-420}" "$1" "$2" "$3" <<'PY'
import re, sys
xml_path, H, dens = sys.argv[1], int(sys.argv[2]), int(sys.argv[3])
rectl, place, frame = sys.argv[4], sys.argv[5], sys.argv[6]
dp = dens / 160.0
def box(text, prefix=""):
    m = re.search(prefix + r"\[(\d+),(\d+)\]\[(\d+),(\d+)\]", text or "")
    return tuple(int(g) for g in m.groups()) if m else None
pill, src = box(rectl), "measured rect"
if pill is None:
    pill, src = box(place, r"px="), "place line"
if pill is None:
    f = box(frame)
    if f:
        pad = int(round(8 * dp))
        pill, src = (f[0], f[1] + pad, f[2], f[3] - pad), "window frame"
if pill is None:
    print("FAIL pill position unknown (no rect: / place: line, no LockBar window)")
    sys.exit()
l, t, r, b = pill
out = "pill y=%d-%d (%d%%-%d%% of %d, %s)" % (t, b, t * 100 // H, b * 100 // H, H, src)
if t < int(H * 0.70) - 2:
    print("FAIL pill top above 70%% of the screen: %s" % out)
    sys.exit()
try:
    x = open(xml_path, encoding="utf-8", errors="replace").read()
except OSError:
    x = ""
icon = None
for m in re.finditer(r"<node[^>]*resource-id=\"[^\"]*(device_entry_icon|lock_icon|udfps)[^\"]*\"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", x):
    il, it, ir, ib = (int(g) for g in m.groups()[1:])
    w, h = ir - il, ib - it
    if not (24 * dp <= w <= 140 * dp and 24 * dp <= h <= 140 * dp and (it + ib) / 2 > H / 2):
        continue
    icon = (il, it, ir, ib) if icon is None else (min(icon[0], il), min(icon[1], it), max(icon[2], ir), max(icon[3], ib))
if not x.strip():
    print("ok %s; lock icon unknown (no uiautomator dump)" % out)
elif icon is None:
    print("ok %s; lock icon not in the uiautomator dump" % out)
elif l < icon[2] and icon[0] < r and t < icon[3] and icon[1] < b:
    print("FAIL pill overlaps the lock icon y=%d-%d: %s" % (icon[1], icon[3], out))
else:
    gap = t - icon[3] if t >= icon[3] else icon[1] - b
    print("ok %s; lock icon y=%d-%d, %s it, gap %d px (%d dp)" % (
        out, icon[1], icon[3], "below" if t >= icon[3] else "above", gap, int(gap / dp)))
PY
}
band=$(band_check "$rectl" "$place" "$frame")
note "bottom band: $band"
# uiautomator is gone again: the service reconnects and the bar must be back.
ad=$(shot after_dump 5 | tail -1)
# No notification of ours any more (the build-112 spacer is gone).
ours=$(adb shell dumpsys notification --noredact 2>/dev/null | grep -E "NotificationRecord.*pkg=$PKG" | head -1)
note "own notifications: ${ours:-none}"
# A notification arriving must not move the pill (it lives below the lock icon now).
adb shell cmd notification post -S bigtext -t SmokeNotif smoke_notif "The pill must stay at the bottom" >/dev/null 2>&1
shot locked_notif 4 >/dev/null
pill_lines locked_notif
band2=$(band_check "$rectl" "$place" "")
note "bottom band with a notification: $band2"

note "== navigation row (fake Maps notification from the debug build)"
# Debug builds allow their own package in MediaListener; TestPlayerActivity --es nav on|off posts /
# cancels an ongoing CATEGORY_NAVIGATION notification ("6.5 km · Turn left to stay on SmokeStreet").
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1
# Earlier steps (uiautomator dump, posted notifications) can leave the screen timed out (the keyguard's
# own ~10 s activity timeout): start from an awake lock screen with the media pill up.
adb shell input keyevent KEYCODE_WAKEUP
for i in $(seq 1 20); do case "$(barstate)" in "bar shown"*|"bar back"*) break;; esac; sleep 0.5; done
sleep 2
note "  before nav: $(barstate)"
# Keep it awake during the section (keyguard timeout): poke user activity every 4 s.
( for i in $(seq 1 45); do adb shell input keyevent KEYCODE_WAKEUP >/dev/null 2>&1; sleep 4; done ) &
KEEPAWAKE=$!
rect_now() { eventlog | grep -m1 -oE 'rect: pill \[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' '; }
rect_h() { set -- $1; [ $# -eq 4 ] && echo $(( $4 - $2 )) || echo 0; }
wait_rect_change() {  # $1 = old rect; waits up to 10 s for a different rect line
  local i r; for i in $(seq 1 20); do r=$(rect_now); [ -n "$r" ] && [ "$r" != "$1" ] && break; sleep 0.5; done; echo "$r"
}
NAV_FAIL=""; NAV_WARN=""
DPX=$(python3 -c "print(${DENS:-420}/160.0)")
r0=$(rect_now); h0=$(rect_h "$r0")
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav on >/dev/null
r1=$(wait_rect_change "$r0"); h1=$(rect_h "$r1")
n1=$(shot nav_on 1 | tail -1)
pill_lines nav_on
navon=$(eventlog | grep -m1 -oE 'nav: on .*' || true)
note "  ${navon:-nav: on (no line)}"
note "  $(eventlog | grep -m1 -oE 'nav: row .*' || echo 'nav: row (no line)')"
grow=$(python3 -c "print(round(($h1-$h0)/$DPX))")
note "  pill height ${h0}px -> ${h1}px (+${grow} dp)"
[ -z "$navon" ] && NAV_FAIL="$NAV_FAIL; no 'nav: on' line"
case "$(eventlog | grep -m1 -oE 'nav: row [a-z-]+')" in "nav: row two-row") ;; *) NAV_FAIL="$NAV_FAIL; media row not present with nav (no 'nav: row two-row')";; esac
if [ "$grow" -lt 30 ] || [ "$grow" -gt 40 ]; then NAV_FAIL="$NAV_FAIL; pill height grew by $grow dp (want 30..40)"; fi
case "$n1" in "bar shown"*|"bar back"*) ;; *) NAV_FAIL="$NAV_FAIL; bar not visible with nav ($n1)";; esac
# Traffic segments: blue / orange / red must appear in the nav row's bottom strip (nav_on.png).
if [ -n "$r1" ]; then
  traffic=$(python3 - "$OUT/nav_on.png" $r1 "$DPX" <<'PY'
import sys, zlib, struct
path, l, t, r, b, dpx = sys.argv[1], *map(int, sys.argv[2:6]), float(sys.argv[6])
def png(p):
    d = open(p, "rb").read(); pos = 8; ihdr = None; idat = b""
    while pos < len(d):
        n, = struct.unpack(">I", d[pos:pos+4]); typ = d[pos+4:pos+8]; body = d[pos+8:pos+8+n]; pos += 12 + n
        if typ == b"IHDR": ihdr = struct.unpack(">IIBBBBB", body)
        elif typ == b"IDAT": idat += body
    w, h, bd, ct = ihdr[:4]; bpp = {2: 3, 6: 4}[ct]; raw = zlib.decompress(idat); stride = w * bpp
    rows = []; prev = bytearray(stride); i = 0
    for y in range(h):
        f = raw[i]; line = bytearray(raw[i+1:i+1+stride]); i += 1 + stride
        for x in range(stride):
            a = line[x-bpp] if x >= bpp else 0; c = prev[x-bpp] if x >= bpp else 0; up = prev[x]
            if f == 1: line[x] = (line[x] + a) & 255
            elif f == 2: line[x] = (line[x] + up) & 255
            elif f == 3: line[x] = (line[x] + (a + up) // 2) & 255
            elif f == 4:
                pa, pb, pc = abs(up - c), abs(a - c), abs(a + up - 2*c)
                line[x] = (line[x] + (a if pa <= pb and pa <= pc else up if pb <= pc else c)) & 255
        rows.append(line); prev = line
    return w, bpp, rows
w, bpp, rows = png(path)
navb = t + int(34 * dpx)            # nav row bottom (two-row pill)
found = {"blue": 0, "orange": 0, "red": 0}
for y in range(navb - int(10 * dpx), navb + 1):
    for x in range(l, r):
        R, G, B = rows[y][x*bpp:x*bpp+3]
        if B > 170 and R < 90 and 80 < G < 160: found["blue"] += 1
        elif R > 200 and 120 < G < 190 and B < 60: found["orange"] += 1
        elif R > 180 and G < 80 and B < 80: found["red"] += 1
print(("ok" if all(v >= 5 for v in found.values()) else "FAIL") + " " + " ".join("%s=%d" % kv for kv in found.items()))
PY
)
  note "  traffic colours in the nav row strip: $traffic"
  case "$traffic" in ok*) ;; *) NAV_FAIL="$NAV_FAIL; traffic segments not drawn ($traffic)";; esac
fi
band3=$(band_check "$rectl" "$place" "")
note "  bottom band with the nav row: $band3"
case "$band3" in ok*) ;; *) NAV_FAIL="$NAV_FAIL; two-row pill: ${band3#FAIL }";; esac
# Look-alike from another package (com.android.shell): must be ignored.
before=$(eventlog | grep -c 'nav: on' || true)
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav off >/dev/null; sleep 2
offl=$(eventlog | grep -m1 -oE 'nav: off .*' || true)
note "  ${offl:-nav: off (no line)}"
[ -z "$offl" ] && NAV_FAIL="$NAV_FAIL; no 'nav: off' after cancel"
r2=$(wait_rect_change "$r1"); h2=$(rect_h "$r2")
note "  pill height after nav off: ${h2}px (before nav: ${h0}px)"
[ "$h2" != "$h0" ] && NAV_FAIL="$NAV_FAIL; height after nav off ${h2}px != ${h0}px"
non_before=$(eventlog | grep -c 'nav: on' || true)
# Look-alike: a real nav-shaped notification (ongoing, CATEGORY_NAVIGATION, progress, same title) from a
# package that is NOT on the allow-list (debug pref takes our own package off it for this step).
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav lookalike >/dev/null; sleep 3
la=$(adb shell dumpsys notification --noredact 2>/dev/null | grep -cE "NotificationRecord.*pkg=$PKG" || true)
note "  look-alike posted (records of ours: $la)"
[ "${la:-0}" -lt 1 ] && NAV_WARN="$NAV_WARN; look-alike notification not seen in dumpsys"
# Plus a shell-posted one with the same text (properly quoted).
adb shell "cmd notification post -S bigtext -t '6.5 km · Turn left to stay on SmokeStreet' smoke_nav_fake 'Arrive 7:36 AM'" >/dev/null 2>&1
sleep 3
non_after=$(eventlog | grep -c 'nav: on' || true)
[ "$non_after" != "$non_before" ] && NAV_FAIL="$NAV_FAIL; look-alike from a non-allowed package produced 'nav: on'"
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav off >/dev/null; sleep 1
adb shell cmd notification cancel smoke_nav_fake >/dev/null 2>&1 || true
# Nav with no media session: the pill shows the nav row alone.
adb shell am start -n "$PKG/.TestPlayerActivity" --es state stop >/dev/null; sleep 3
note "  after stopping the session: $(barstate)"
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav on >/dev/null; sleep 4
no=$(shot nav_only 0 | tail -1)
note "  $(eventlog | grep -m1 -oE 'nav: row .*' || echo 'nav: row (no line)')"
case "$no" in "bar shown"*|"bar back"*) ;; *) NAV_FAIL="$NAV_FAIL; nav without media: bar not shown ($no)";; esac
case "$(eventlog | grep -m1 -oE 'nav: row [a-z-]+')" in "nav: row nav-only") ;; *) NAV_FAIL="$NAV_FAIL; nav without media: no 'nav: row nav-only'";; esac
pill_lines nav_only
# Tap on the nav row (upper part of the pill): warning only. May bring up the PIN screen.
r3=$(rect_now)
if [ -n "$r3" ]; then
  set -- $r3; tx=$(( ($1 + $3) / 2 )); ty=$(( ($2 + $4) / 2 ))
  adb shell input tap $tx $ty; sleep 2.5
  tapl=$(eventlog | grep -m1 -oE 'nav: tap -> [a-z]+' || true)
  note "  ${tapl:-nav: tap (no line)}"
  case "$tapl" in *sent*|*unlock*) ;; *) NAV_WARN="$NAV_WARN; tap on the nav row not logged";; esac
  adb shell input keyevent KEYCODE_BACK; sleep 1
  adb shell input keyevent KEYCODE_WAKEUP; sleep 2
fi
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav off >/dev/null; sleep 1
adb shell am start -n "$PKG/.TestPlayerActivity" >/dev/null; sleep 3
note "  restored: $(barstate)"
# Exit button: the fake notification has "Mute SmokeVoice" + "Exit navigation" actions (debug broadcasts).
# First tap on the x only arms it ("End?"), the second sends the exit action -> notification cancelled.
note "  -- exit button (x on the nav row, two taps)"
EXIT_FAIL=""
adb shell input keyevent KEYCODE_WAKEUP
ex_mark=$(eventlog | head -1)
since() { eventlog | awk -v f="$1" '$0==f{exit} {print}'; }
r4=$(rect_now)
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav on >/dev/null
wait_rect_change "$r4" >/dev/null
xr=""
for i in $(seq 1 16); do
  xr=$(since "$ex_mark" | grep -m1 -oE 'rect: exit \[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' ')
  [ -n "$xr" ] && break; sleep 0.5
done
navon2=$(since "$ex_mark" | grep -m1 -oE 'nav: on .*' || true)
note "  ${navon2:-nav: on (no line)}"
case "$navon2" in *"exit=title"*) ;; *) EXIT_FAIL="$EXIT_FAIL; exit action not matched by title";; esac
note "  exit button rect: ${xr:-none}"
if [ -n "$xr" ]; then
  set -- $xr; ex=$(( ($1 + $3) / 2 )); ey=$(( ($2 + $4) / 2 ))
  bw=$(python3 -c "print(round(($3-$1)/$DPX))"); bh=$(python3 -c "print(round(($4-$2)/$DPX))")
  note "  exit button ${bw}x${bh} dp"
  [ "$bw" -lt 40 ] && EXIT_FAIL="$EXIT_FAIL; exit button only ${bw} dp wide"
  shot nav_exit_before 0 >/dev/null
  # Wait for the x rect to be stable (no re-layout in flight) and re-read it right before tapping.
  xrect() { eventlog | grep -m1 -oE 'rect: exit \[[0-9]+,[0-9]+\]\[[0-9]+,[0-9]+\]' | grep -oE '[0-9]+' | tr '\n' ' '; }
  stable_x() {
    local a b i; a=$(xrect)
    for i in 1 2 3 4 5 6; do sleep 0.8; b=$(xrect); [ -n "$b" ] && [ "$a" = "$b" ] && break; a=$b; done
    set -- $b; ex=$(( ($1 + $3) / 2 )); ey=$(( ($2 + $4) / 2 ))
  }
  wait_log() {  # $1 = mark, $2 = regex, $3 = tries of 0.25 s
    local i; for i in $(seq 1 "$3"); do since "$1" | grep -qE "$2" && return 0; sleep 0.25; done; return 1
  }
  # One tap only: arms for 3 s ("nav: exit armed"), then must fall back without sending anything.
  # The keyguard's 10 s activity timeout can turn the screen off mid-test: a wake key right before
  # each tap resets it (a tap on a dark screen does nothing).
  stable_x
  ex_mark1=$(eventlog | head -1)
  adb shell input keyevent KEYCODE_WAKEUP; sleep 0.5
  adb shell input tap $ex $ey
  wait_log "$ex_mark1" 'nav: exit armed' 8 || NAV_WARN="$NAV_WARN; single tap on the x: no 'nav: exit armed'"
  adb exec-out screencap -p > "$OUT/nav_exit_armed.png"   # "End?" state
  sleep 4
  a0=$(since "$ex_mark1")
  echo "$a0" | grep -qE 'test nav: exit received|nav: exit ->' && EXIT_FAIL="$EXIT_FAIL; a single tap fired the exit"
  echo "$a0" | grep -qE 'nav: tap ->' && EXIT_FAIL="$EXIT_FAIL; tap on the x also opened Maps (row click)"
  echo "$a0" | grep -q 'nav: off' && EXIT_FAIL="$EXIT_FAIL; nav row gone after a single tap"
  # Two taps: the second only once the first is seen armed (still well inside the 3 s window).
  # Retried once (emulator lag can drop a tap); each try logs what it saw.
  for try in 1 2; do
    adb shell input keyevent KEYCODE_WAKEUP; sleep 0.5
    case "$(barstate)" in "bar shown"*|"bar back"*) ;; *) sleep 2;; esac
    stable_x
    ex_mark2=$(eventlog | head -1)
    note "  two taps try $try at $ex,$ey: $(adb shell dumpsys power | grep -m1 -oE 'mWakefulness=[A-Za-z]+'), $(barstate)"
    adb shell input tap $ex $ey
    if wait_log "$ex_mark2" 'nav: exit armed' 8; then
      adb shell input tap $ex $ey
      wait_log "$ex_mark2" 'nav: off' 16
    else
      note "  try $try: first tap not seen ($(since "$ex_mark2" | head -3 | tr '\n' '|'))"
    fi
    sleep 1
    since "$ex_mark2" | grep -q 'nav: exit -> sent' && break
    [ "$try" = 1 ] && { note "  try 1 did not send; retrying"; sleep 3.5; }   # let any armed state time out
  done
  shot nav_exit_after 0 >/dev/null
  a2=$(since "$ex_mark2")
  echo "$a2" > "$OUT/nav_exit.new.txt"
  note "  $(echo "$a2" | grep -m1 -oE 'nav: exit -> [a-z ]+' || echo 'nav: exit (no line)'); $(echo "$a2" | grep -m1 -oE 'test nav: exit received' || echo 'no test receipt'); $(echo "$a2" | grep -m1 -oE 'nav: off .*' || echo 'no nav: off')"
  echo "$a2" | grep -q 'nav: exit -> sent' || EXIT_FAIL="$EXIT_FAIL; no 'nav: exit -> sent'"
  echo "$a2" | grep -q 'test nav: exit received' || EXIT_FAIL="$EXIT_FAIL; exit broadcast not received"
  echo "$a2" | grep -q 'nav: off' || EXIT_FAIL="$EXIT_FAIL; nav row did not go away ('nav: off')"
  echo "$a2" | grep -q 'test nav: mute received' && EXIT_FAIL="$EXIT_FAIL; the wrong action (mute) was sent"
  echo "$a2" | grep -qE 'nav: tap ->' && EXIT_FAIL="$EXIT_FAIL; tap on the x also opened Maps (row click)"
  case "$(barstate)" in "bar shown"*|"bar back"*) ;; *) EXIT_FAIL="$EXIT_FAIL; media pill not up after the exit ($(barstate))";; esac
else
  EXIT_FAIL="$EXIT_FAIL; no 'rect: exit' line (x not shown)"
fi
[ -n "$EXIT_FAIL" ] && NAV_FAIL="$NAV_FAIL; exit button:${EXIT_FAIL#;}"
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav off >/dev/null; sleep 1
# Plain format (Maps with "Live updates" off): not promoted, no ProgressStyle, title "0 m · 1 hr 2 min · 32 km",
# text "toward Smoke Street". The row must still show distance + instruction + an ETA (post time + 62 min).
note "  -- plain Maps format (Live updates off)"
adb shell input keyevent KEYCODE_WAKEUP
pl_mark=$(eventlog | head -1)
r5=$(rect_now)
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav plain >/dev/null
wait_rect_change "$r5" >/dev/null
sleep 1
pl=$(since "$pl_mark" | grep -m1 -oE 'nav: on .*' || true)
note "  ${pl:-nav: on (no line)}"
shot nav_plain 0 >/dev/null
case "$pl" in
  *" plain;"*) ;;
  "") NAV_FAIL="$NAV_FAIL; plain format: no 'nav: on' line";;
  *) NAV_FAIL="$NAV_FAIL; plain format not recognised as plain";;
esac
for f in "dist=yes" "eta=yes" "instr=yes" "etafrom=dur" "dur=yes" "rem=yes"; do
  case "$pl" in *"$f"*) ;; *) [ -n "$pl" ] && NAV_FAIL="$NAV_FAIL; plain format: want $f";; esac
done
case "$pl" in *segments=*) NAV_FAIL="$NAV_FAIL; plain format reported traffic segments";; esac
case "$(since "$pl_mark" | grep -m1 -oE 'nav: row [a-z-]+')" in "nav: row two-row") ;; *) NAV_FAIL="$NAV_FAIL; plain format: no 'nav: row two-row'";; esac
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav off >/dev/null; sleep 1
kill $KEEPAWAKE 2>/dev/null; wait $KEEPAWAKE 2>/dev/null

note "== notification shade"
# Privacy canary: a notification whose title SystemUI may announce as a pane title while the shade
# is open on the lock screen. Neither it nor SmokeNotif may ever reach the event log or logcat.
adb shell cmd notification post -S bigtext -t SmokePane smoke_pane "SmokePane canary body" >/dev/null 2>&1
# The full notification list pulled down over the lock screen: the pill must hide.
# 1) "cmd statusbar expand-notifications" (not reliable over the keyguard on every image),
# 2) a real pull-down gesture.
shade_evidence() { eventlog | grep -m1 -oE 'shade: .*' || echo "shade: (no line)"; }
adb shell cmd statusbar expand-notifications >/dev/null 2>&1
shc1=$(shot shade_cmd_open 2 | tail -1)
note "  $(shade_evidence)"
adb shell cmd statusbar collapse >/dev/null 2>&1
shc2=$(shot shade_cmd_closed 2 | tail -1)
pull_down() { adb shell input swipe $((W/2)) 5 $((W/2)) $((H*6/10)) 300; }
push_up()   { adb shell input swipe $((W/2)) $((H*9/10)) $((W/2)) $((H/10)) 300; }
pull_down
sh1=$(shot shade_open 2 | tail -1)
note "  $(shade_evidence)"
adb shell input keyevent KEYCODE_BACK
sh2=$(shot shade_closed 2 | tail -1)

note "== quick settings"
pull_down; sleep 1; pull_down
q1=$(shot qs_open 2 | tail -1)
adb shell input keyevent KEYCODE_BACK; sleep 1; adb shell input keyevent KEYCODE_BACK
q2=$(shot qs_closed 2 | tail -1)

note "== volume panel"
# Volume key on the lock screen: the system volume panel (its own window) must not be covered.
v0=$(barstate)
adb shell input keyevent KEYCODE_VOLUME_UP
v1=$(shot volume_on 1 | tail -1)
note "  $(eventlog | grep -m1 -oE 'volume: .*' || echo 'volume: (no line)')"
note "  $(eventlog | grep -m1 -oE 'cover: .*' || echo 'cover: (no line)')"
adb shell dumpsys window windows 2>/dev/null | grep -iE 'Window\{[^}]*volume' | head -2 | tee -a "$OUT/summary.txt"
v2=$(shot volume_off 5 | tail -1)

kill $KEEPER 2>/dev/null; wait $KEEPER 2>/dev/null
note "== screensaver (dream)"
# The keyguard stays locked under a screensaver: the bar must hide ("bar hidden (dream)").
dreamsvc=$(adb shell cmd package query-services --brief -a android.service.dreams.DreamService 2>/dev/null | grep / | head -1 | tr -d ' \r')
note "dream service: ${dreamsvc:-none found}"
adb shell settings put secure screensaver_enabled 1
adb shell settings put secure screensaver_activate_on_sleep 1
[ -n "$dreamsvc" ] && adb shell settings put secure screensaver_components "$dreamsvc"
wakefulness() { adb shell dumpsys power | grep -m1 -oE 'mWakefulness=[A-Za-z]+' | tr -d '\r'; }
adb shell cmd dreams start-dreaming >/dev/null 2>&1; sleep 2
case "$(wakefulness)" in *Dreaming*) ;; *) adb shell su 0 cmd dreams start-dreaming >/dev/null 2>&1; sleep 2;; esac
dw=$(wakefulness)
note "after start-dreaming: ${dw:-unknown}"
d1=$(shot dream_on 3 | tail -1)
adb shell cmd dreams stop-dreaming >/dev/null 2>&1 || true
adb shell su 0 cmd dreams stop-dreaming >/dev/null 2>&1 || true
sleep 1; adb shell input keyevent KEYCODE_WAKEUP
d2=$(shot dream_off 3 | tail -1)

note "== pause from the app side"
adb shell am start -n "$PKG/.TestPlayerActivity" --es state paused >/dev/null
shot paused 2 >/dev/null

note "== unlock (PIN)"
adb shell wm dismiss-keyguard; sleep 1
adb shell input text 1234; adb shell input keyevent KEYCODE_ENTER
u=$(shot unlocked 2 | tail -1)

note "== double-tap to sleep (specs/double-tap.md)"
wake() { adb shell dumpsys power | grep -m1 -oE 'mWakefulness=[A-Za-z]+' | cut -d= -f2; }
unlock_again() {
  adb shell input keyevent KEYCODE_WAKEUP; sleep 1
  adb shell wm dismiss-keyguard; sleep 1
  adb shell input text 1234; adb shell input keyevent KEYCODE_ENTER; sleep 2
}
dts_aw=$(adb shell dumpsys appwidget | grep -c "SleepWidget" | tr -d '\r')
dts_win0=$(adb shell dumpsys window windows | grep -c "LockBarDts" | tr -d '\r')
adb shell input keyevent KEYCODE_HOME; sleep 1
adb shell am start -n "$PKG/.TestPlayerActivity" --es sleep tap1 >/dev/null; sleep 2
dts_t1=$(wake); note "after tap1: $dts_t1"
adb shell am start -n "$PKG/.TestPlayerActivity" --es sleep tap2 >/dev/null
dts_t2=Awake
for i in 1 2 3 4 5 6; do sleep 0.5; dts_t2=$(wake); [ "$dts_t2" != Awake ] && break; done
note "after tap2: $dts_t2"
dts_log2=$(eventlog | grep -m1 "sleep: widget double-tap" || true)
note "log: ${dts_log2:-none}"
eventlog > "$OUT/sleep_tap2.log.txt"

# Warnings only (experimental / fallback paths).
unlock_again
adb shell cmd statusbar add-tile "$PKG/.SleepTile" >/dev/null 2>&1 || true
sleep 3
dts_tiles=$(adb shell settings get secure sysui_qs_tiles | tr -d '\r')
case "$dts_tiles" in *SleepTile*) dts_listed=yes;; *) dts_listed=no;; esac
note "tile listed: $dts_listed"
adb shell cmd statusbar expand-settings; sleep 2
adb shell cmd statusbar click-tile "$PKG/.SleepTile" 2>&1 | head -2 | tee -a "$OUT/summary.txt"
dts_tile=Awake
for i in 1 2 3 4 5 6; do sleep 0.5; dts_tile=$(wake); [ "$dts_tile" != Awake ] && break; done
note "after click-tile: $dts_tile"
dts_tlog=$(eventlog | grep -m1 "sleep: tile" || true)
unlock_again
adb shell input keyevent KEYCODE_HOME; sleep 1
adb shell am start -n "$PKG/.TestPlayerActivity" --ez dts_home true --ei dts_window_ms 1500 >/dev/null
adb shell input keyevent KEYCODE_HOME; sleep 3
dts_win1=$(adb shell dumpsys window windows | grep -c "LockBarDts" | tr -d '\r')
read -r W H < <(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | tr x ' ')
# One adb shell, ~150 ms apart (realistic spacing; separate adb calls land ~30 ms or ~1 s apart).
adb shell "input tap $((W/2)) $((H*45/100)) & sleep 0.15; input tap $((W/2)) $((H*45/100)); wait"
dts_any=Awake
for i in 1 2 3 4 5 6; do sleep 0.5; dts_any=$(wake); [ "$dts_any" != Awake ] && break; done
note "after 2 taps on the launcher (dts, window=$dts_win1): $dts_any"
eventlog > "$OUT/sleep_dts.log.txt"
adb exec-out screencap -p > "$OUT/sleep_dts.png"
adb shell am start -n "$PKG/.TestPlayerActivity" --ez dts_home false --ei dts_window_ms 0 >/dev/null 2>&1 || true

note "== lock-screen player switch (bar_enabled)"
adb shell am start -n "$PKG/.TestPlayerActivity" >/dev/null; sleep 1
adb shell input keyevent KEYCODE_SLEEP; sleep 2
adb shell input keyevent KEYCODE_WAKEUP
for i in $(seq 1 20); do case "$(barstate)" in "bar shown"*|"bar back"*) break;; esac; sleep 0.5; done
be0=$(barstate)
adb shell am start -n "$PKG/.TestPlayerActivity" --ez bar_enabled false >/dev/null
for i in $(seq 1 10); do sleep 0.5; eventlog | grep -m1 -qE 'bar hidden \(off\)' && break; done
be1=$(shot bar_off 1 | tail -1)
be_off=$(eventlog | grep -m1 -oE 'bar hidden \(off\)' || true)
adb shell am start -n "$PKG/.TestPlayerActivity" --ez bar_enabled true >/dev/null
for i in $(seq 1 10); do sleep 0.5; case "$(barstate)" in "bar shown"*|"bar back"*) break;; esac; done
be2=$(barstate)
note "  before: $be0; off: $be1; on again: $be2"

note "== app screens (last: uiautomator dumps suspend the accessibility service)"
unlock_again
adb shell input keyevent KEYCODE_HOME; sleep 1
APP_FAIL=""; APP_WARN=""
# Texts (text + content-desc) of a uiautomator dump, one per line; and the centre of a node by text.
dump() {  # $1 = name -> $OUT/$1.ui.xml, prints the texts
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
to_top() {  # the relaunched activity keeps its scroll position: swipe back to the top
  adb shell input swipe $((W/2)) $((H*3/10)) $((W/2)) $((H*7/10)) 250; sleep 0.4
  adb shell input swipe $((W/2)) $((H*3/10)) $((W/2)) $((H*7/10)) 250; sleep 1
}
centre() {  # $1 = dump name, $2 = exact text -> "x y"
  python3 - "$OUT/$1.ui.xml" "$2" <<'PY'
import re, sys, xml.etree.ElementTree as ET
try:
    root = ET.parse(sys.argv[1]).getroot()
except Exception:
    sys.exit()
for n in root.iter("node"):
    if n.get("text") == sys.argv[2]:
        l, t, r, b = map(int, re.findall(r"\d+", n.get("bounds")))
        print((l + r) // 2, (t + b) // 2); break
PY
}
# Tabs: $1 = dump, $2 = mode, $3 = tab name.
#   tab   -> "x y" of the bottom-bar item (text or content-desc, centre in the bottom 15%)
#   title -> "ok" if the page title (exact text) is in the top 25% of the screen
#   sel   -> "ok" if the bottom-bar item is selected="true"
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
    if mode in ("tab", "sel") and name in (n.get("text"), n.get("content-desc")) and cy > H * 0.85:
        if mode == "tab": print((l + r) // 2, cy); break
        if n.get("selected") == "true": print("ok"); break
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
TABS="Now Player Navigation Sleep Settings"
CUR=""   # name of the last dump (used to find the bottom bar)
# gotab <tab> <shot name>: tap the bottom-bar item (bounds from the last dump), screenshot, dump,
# require the page title + the selected tab. Page texts -> $GT (no subshell: APP_FAIL must stick).
gotab() {
  local name="$1" shotname="$2" xy
  GT=""
  [ -n "$CUR" ] || { CUR=gotab_pre; dump "$CUR" >/dev/null; }
  xy=$(tabq "$CUR" tab "$name")
  if [ -z "$xy" ]; then dump gotab_retry >/dev/null; CUR=gotab_retry; xy=$(tabq "$CUR" tab "$name"); fi
  if [ -z "$xy" ]; then APP_FAIL="$APP_FAIL; no bottom-bar item \"$name\""; return; fi
  adb shell input tap $xy; sleep 1.2
  shot "$shotname" 0 >/dev/null
  GT=$(dump "$shotname"); CUR="$shotname"
  [ "$(tabq "$shotname" title "$name")" = ok ] || APP_FAIL="$APP_FAIL; $shotname: page title \"$name\" not shown"
  [ "$(tabq "$shotname" sel "$name")" = ok ] || APP_WARN="$APP_WARN; $shotname: tab \"$name\" not marked selected"
}
relaunch() {  # paused first, so the relaunch re-runs onResume
  adb shell input keyevent KEYCODE_HOME; sleep 1
  adb shell am start -W -n "$PKG/.MainActivity" >/dev/null; sleep 2
  CUR=""
}

adb shell am start -W -n "$PKG/.MainActivity" >/dev/null; sleep 2
CUR=""
gotab Now app_tab_now; tnow=$GT
need "$tnow" now "SlimMediaPlayer is active" "On your lock screen" "Lock-screen player"
gotab Player app_tab_player; tplayer=$GT
need "$tplayer" player "Lock-screen player" "Show on the lock screen" "Using the pill" "Android's own media card"
gotab Navigation app_tab_navigation; tnav=$GT
need "$tnav" navigation "Turn-by-turn" "Google Maps" "Waze" "Show exit button" "Hide Maps' own lock-screen card"
gotab Sleep app_tab_sleep; tsleep=$GT
need "$tsleep" sleep "Double-tap to sleep" "Add widget to home screen" "Quick Settings tile" "Advanced"
# Advanced expander open (look + its switches present).
xy=$(centre app_tab_sleep "Advanced")
if [ -n "$xy" ]; then
  adb shell input tap $xy; sleep 1; shot app_tab_sleep_advanced 0 >/dev/null
  tadv=$(dump app_tab_sleep_advanced)
  need "$tadv" sleep-advanced "Show widget outline" "Sleep icon in the app drawer" "Anywhere on the home screen" "On the lock screen"
  adb shell input tap $xy; sleep 0.5; CUR=app_tab_sleep_advanced
fi
gotab Settings app_tab_settings; tset=$GT
need "$tset" settings "Build [0-9]+" "About & diagnostics"
tall=$(printf '%s\n%s\n%s\n%s\n%s\n' "$tnow" "$tplayer" "$tnav" "$tsleep" "$tset")
absent "$tall" tabs "Grant" "Allow restricted settings" "How to test" "Event log"
# Back from another tab returns to Now (and does not leave the app).
adb shell input keyevent KEYCODE_BACK; sleep 1.2
shot app_back 0 >/dev/null
dump app_back >/dev/null; CUR=app_back
[ "$(tabq app_back title Now)" = ok ] || APP_FAIL="$APP_FAIL; back from Settings did not return to Now"
# Diagnostics: Settings > About & diagnostics.
gotab Settings app_tab_settings2
xy=$(centre app_tab_settings2 "About & diagnostics")
if [ -n "$xy" ]; then
  adb shell input tap $xy; sleep 3
  shot app_diagnostics 0 >/dev/null
  td=$(dump app_diagnostics)
  need "$td" diagnostics "Diagnostics" "Event log" "^Copy$" "^Share$" "^Clear$"
  echo "$td" | grep -qE "$CANARY" && APP_FAIL="$APP_FAIL; diagnostics dump holds a canary string"
  adb shell input keyevent KEYCODE_BACK; sleep 1.2
  dump app_after_diag >/dev/null; CUR=app_after_diag
  [ "$(tabq app_after_diag title Settings)" = ok ] || APP_WARN="$APP_WARN; back from Diagnostics did not land on Settings"
else
  APP_FAIL="$APP_FAIL; no \"About & diagnostics\" row to tap"
fi
# Live preview while navigating (warn-only): the debug nav notification, then the Now tab.
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav on >/dev/null; sleep 3
relaunch
gotab Now app_now_navigating; tpv=$GT
echo "$tpv" | grep -q "Navigating" || APP_WARN="$APP_WARN; Now preview does not say 'Navigating' with the nav notification up"
adb shell am start -n "$PKG/.TestPlayerActivity" --es nav off >/dev/null; sleep 2
# Setup state: notification access taken away -> the hero asks for it.
adb shell cmd notification disallow_listener "$PKG/$PKG.MediaListener"; sleep 1
relaunch
gotab Now app_setup; ts=$GT
need "$ts" setup "Allow notification access" "Open notification access"
absent "$ts" setup "SlimMediaPlayer is active"
adb shell cmd notification allow_listener "$PKG/$PKG.MediaListener"; sleep 1
# Master switch from the UI (Now tab): tap the row, the hero says "off", tap again (warn-only).
relaunch
gotab Now app_main_again; to_top
dump app_main_again >/dev/null
xy=$(centre app_main_again "Lock-screen player")
if [ -n "$xy" ]; then
  adb shell input tap $xy; sleep 1.5
  shot app_main_off 0 >/dev/null
  pref=$(adb shell run-as "$PKG" cat shared_prefs/lockbar.xml 2>/dev/null | grep -oE 'name="bar_enabled" value="[a-z]+"' || true)
  toff=$(dump app_main_off)
  echo "$toff" | grep -q "SlimMediaPlayer is off" || APP_WARN="$APP_WARN; hero not 'off' after the switch tap"
  case "$pref" in *false*) ;; *) APP_WARN="$APP_WARN; bar_enabled not false after the switch tap ($pref)";; esac
  # The Player tab's switch mirrors it.
  CUR=app_main_off; gotab Player app_player_off; tpo=$GT
  xy2=$(centre app_player_off "Show on the lock screen")
  [ -n "$xy2" ] && { adb shell input tap $xy2; sleep 1; }
  pref=$(adb shell run-as "$PKG" cat shared_prefs/lockbar.xml 2>/dev/null | grep -oE 'name="bar_enabled" value="[a-z]+"' || true)
  case "$pref" in *true*) ;; *) APP_WARN="$APP_WARN; Player tab switch did not turn bar_enabled back on ($pref)";; esac
else
  APP_WARN="$APP_WARN; no Lock-screen player row to tap"
fi
adb shell am start -n "$PKG/.TestPlayerActivity" --ez bar_enabled true >/dev/null; sleep 1
# Dark theme: every tab again. The theme switch recreates the activity: the selected tab must survive.
relaunch
gotab Player app_tab_player_predark
adb shell cmd uimode night yes >/dev/null 2>&1; sleep 3
dump app_dark_recreated >/dev/null; CUR=app_dark_recreated
[ "$(tabq app_dark_recreated title Player)" = ok ] || APP_WARN="$APP_WARN; selected tab (Player) not kept across the dark-mode recreate"
for t in $TABS; do
  lc=$(echo "$t" | tr 'A-Z' 'a-z')
  gotab "$t" "app_tab_${lc}_dark"
done
xy=$(centre app_tab_settings_dark "About & diagnostics")
if [ -n "$xy" ]; then adb shell input tap $xy; sleep 3; shot app_diagnostics_dark 0 >/dev/null; adb shell input keyevent KEYCODE_BACK; sleep 1; fi
adb shell cmd uimode night no >/dev/null 2>&1; sleep 2
# Leave the app on Now for the next run.
relaunch; gotab Now app_end

adb logcat -d > "$OUT/logcat.txt"
eventlog > "$OUT/eventlog_final.txt"
echo "---- event log (newest first) ----"; cat "$OUT/eventlog_final.txt"
echo "---- logcat LockBar / crashes ----"; grep -E "LockBar|FATAL|AndroidRuntime" "$OUT/logcat.txt" | tail -60

note "== verdict"
if grep -q "FATAL EXCEPTION" "$OUT/logcat.txt" && grep -A3 "FATAL EXCEPTION" "$OUT/logcat.txt" | grep -q "$PKG"; then
  note "FAIL app crashed (see logcat.txt)"; FAIL=1
fi
# The in-app log keeps 100 lines: also look in the per-checkpoint copies.
if ! cat "$OUT"/*.log.txt "$OUT/eventlog_final.txt" 2>/dev/null | grep -q "bar shown"; then note "FAIL bar never shown on the lock screen"; FAIL=1; fi
case "$s9" in "bar shown"*|"bar back"*) note "ok   bar still visible after 9 s locked";;
  *) note "FAIL bar not visible after 9 s locked ($s9)"; FAIL=1;; esac
case "$band" in ok*) note "ok   pill in the bottom band: ${band#ok }";;
  *) note "FAIL ${band#FAIL }"; FAIL=1;; esac
case "$band2" in ok*) note "ok   pill still in the bottom band with a notification";;
  *) note "warn with a notification: $band2";; esac
if [ -z "$NAV_FAIL" ]; then note "ok   nav row: on/off, +${grow} dp, two-row + nav-only, bottom band, look-alike ignored, exit button (2 taps -> sent, nav off)"
else note "FAIL nav row${NAV_FAIL}"; FAIL=1; fi
[ -n "$NAV_WARN" ] && note "warn nav row${NAV_WARN}"
# Privacy: the event log (every checkpoint copy) and the app's logcat lines carry no notification /
# SystemUI text; "sysui:" lines are only "shade", "lock screen" or "other".
grep -E " (LockBar|lockbar) *:" "$OUT/logcat.txt" | sed -E 's/^.* (LockBar|lockbar) *: //' > "$OUT/logcat_lockbar.txt"
priv=$(cat "$OUT"/*.log.txt "$OUT/eventlog_final.txt" "$OUT/logcat_lockbar.txt" 2>/dev/null | python3 -c '
import re, sys
canary = re.compile(sys.argv[1])
for line in sys.stdin:
    line = line.rstrip("\n")
    m = re.search(r"sysui: (.*)$", line)
    if canary.search(line) or (m and m.group(1) not in ("shade", "lock screen", "other")):
        print(line[-90:]); break
' "$CANARY")
if [ -n "$priv" ]; then note "FAIL notification / SystemUI text in the event log or logcat: $priv"; FAIL=1
else note "ok   no notification or SystemUI text in the event log / logcat ($(grep -hoE 'sysui: [a-z ]+$' "$OUT"/*.log.txt "$OUT/eventlog_final.txt" 2>/dev/null | sort -u | tr '\n' ',' ))"; fi
# App screens.
if [ -z "$APP_FAIL" ]; then note "ok   app screens: 5 tabs light + dark, back -> Now, diagnostics, setup state (app_*.png)"
else note "FAIL app screens${APP_FAIL}"; FAIL=1; fi
[ -n "$APP_WARN" ] && note "warn app screens${APP_WARN}"
if [ -n "$be_off" ]; then note "ok   lock-screen player switch off -> 'bar hidden (off)' ($be1, back: $be2)"
else note "warn lock-screen player switch off did not log 'bar hidden (off)' ($be0 -> $be1)"; fi
case "$place" in *"(by ids"*) note "ok   placed by SystemUI ids";;
  *) note "warn placed by fallback percentages (lock icon / shortcut ids not found)";; esac
case "$ad" in "bar shown"*|"bar back"*) note "ok   bar back after the uiautomator dump";;
  *) note "warn bar not back after the uiautomator dump ($ad)";; esac
if [ -z "$ours" ]; then note "ok   no notification posted by the app"
else note "warn the app still has a notification posted: $ours"; fi
case "$dw" in
  *Dreaming*) case "$d1" in
      "bar hidden (dream)"*) note "ok   hidden over the screensaver";;
      "bar hidden"*) note "warn hidden over the screensaver, but for another reason ($d1)";;
      *) note "FAIL bar still up over the screensaver ($d1)"; FAIL=1;; esac
    case "$d2" in "bar shown"*|"bar back"*) note "ok   back after the screensaver";;
      *) note "warn not back after the screensaver ($d2)";; esac;;
  *) note "warn screensaver could not be started on this emulator (${dw:-unknown}); dream check skipped";;
esac
case "$shc1" in "bar hidden"*) note "ok   hidden with shade open (cmd statusbar)";; *) note "warn not hidden with shade open via cmd statusbar ($shc1)";; esac
case "$shc2" in "bar shown"*|"bar back"*) note "ok   back after shade closed (cmd statusbar)";; *) note "warn not back after shade closed via cmd statusbar ($shc2)";; esac
case "$sh1" in "bar hidden"*) note "ok   hidden with shade open (gesture)";; *) note "warn not hidden with shade open ($sh1)";; esac
case "$sh2" in "bar shown"*|"bar back"*) note "ok   back after shade closed (gesture)";; *) note "warn not back after shade closed ($sh2)";; esac
case "$v1" in "bar hidden (volume)"*) note "ok   hidden with the volume panel";;
  "bar hidden"*) note "warn hidden with the volume panel, but for another reason ($v1)";;
  *) note "warn not hidden with the volume panel ($v1, before: $v0)";; esac
case "$v2" in "bar shown"*|"bar back"*) note "ok   back after the volume panel";; *) note "warn not back after the volume panel ($v2)";; esac
case "$q1" in "bar hidden"*) note "ok   hidden with quick settings open";; *) note "warn not hidden with QS open ($q1)";; esac
case "$q2" in "bar shown"*|"bar back"*) note "ok   back after quick settings closed";; *) note "warn not back after QS closed ($q2)";; esac
case "$u" in "bar hidden"*) note "ok   gone after unlock";; *) note "warn state after unlock: $u";; esac
# Double-tap to sleep (gates, then experimental warnings).
case "$dts_t1" in Awake) note "ok   one widget tap keeps the screen on";; *) note "FAIL one widget tap changed wakefulness ($dts_t1)"; FAIL=1;; esac
if [ "$dts_t2" != Awake ] && [ -n "$dts_log2" ] && echo "$dts_log2" | grep -q -- "-> ok"; then note "ok   widget double-tap locked the screen ($dts_t2)"
else note "FAIL widget double-tap did not lock ($dts_t2; ${dts_log2:-no log line})"; FAIL=1; fi
if [ "${dts_aw:-0}" -gt 0 ]; then note "ok   SleepWidget registered with appwidget"; else note "FAIL SleepWidget not in dumpsys appwidget"; FAIL=1; fi
if [ "${dts_win0:-0}" -eq 0 ]; then note "ok   no LockBarDts window with experimental toggles off"; else note "FAIL LockBarDts window present while off"; FAIL=1; fi
if [ "$dts_tile" != Awake ] && echo "$dts_tlog" | grep -q -- "-> ok"; then note "ok   QS tile locked ($dts_tile)"
else note "FAIL QS tile did not lock ($dts_tile, listed=$dts_listed, ${dts_tlog:-no log line})"; FAIL=1; fi
# Experimental, warn-only.
o2=$(grep -m1 "dts: outside #2" "$OUT/sleep_dts.log.txt" || true)
if [ -n "$o2" ]; then note "warn-only dts saw two outside touches: ${o2##*  }"; else note "warn dts: no 'outside #2' (window=$dts_win1)"; fi
case "$dts_any" in Awake) note "warn dts did not lock on two launcher taps";; *) note "ok   dts locked on two launcher taps ($dts_any)";; esac
exit $FAIL
