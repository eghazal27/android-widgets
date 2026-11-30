#!/usr/bin/env bash
# Emulator smoke test for SlimMediaPlayer (run by .github/workflows/slimmediaplayer.yml).
# Installs the APK, grants permissions, plays a fake song, walks through lock-screen
# scenarios and saves a screenshot + the in-app event log at every checkpoint into smoke-out/.
# Gate (exit 1): crash, bar never shown on the lock screen, bar gone after 9 s on it, the
# spacer notification not posted while locked, or the bar still up over a running screensaver.
# Everything else (shade/QS hiding, spacer order, unlock) is reported in smoke-out/summary.txt.
set -u
APK="${1:-lockbar.apk}"
PKG=com.elias.lockbar
OUT=smoke-out
mkdir -p "$OUT"
FAIL=0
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
# Step 3 of the Setup card: lets the app post its "spacer" notification.
adb shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS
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
s1=$(shot locked_1s 1 | tail -1)
s4=$(shot locked_4s 3 | tail -1)
s9=$(shot locked_9s 5 | tail -1)

note "== spacer notification"
# Ours must be posted while locked; a second notification must be laid out below it (= below the bar).
spacer_posted() { adb shell dumpsys notification --noredact 2>/dev/null | grep -E "NotificationRecord.*pkg=$PKG" | head -1; }
sp=$(spacer_posted)
note "spacer record: ${sp:-none}"
adb shell dumpsys notification --noredact 2>/dev/null | grep -A12 -E "NotificationRecord.*pkg=$PKG" \
  | grep -iE "flags=|importance=|colorized|isColorized" | head -4 | tee -a "$OUT/summary.txt"
adb shell cmd notification post -S bigtext -t SmokeBelow smoke_below "This notification must sit below the bar" >/dev/null 2>&1
shot locked_notif 4 >/dev/null
place=$(eventlog | grep -m1 -oE 'place: .*' || echo "place: (no line)")
spline=$(eventlog | grep -m1 -oE 'spacer: .*' || echo "spacer: (no line)")
note "$place"; note "$spline"
# SystemUI's view tree: our row (by the spacer view's id) against the test notification's title.
timeout 40 adb shell uiautomator dump /sdcard/smoke_ui.xml >/dev/null 2>&1
adb shell cat /sdcard/smoke_ui.xml > "$OUT/locked_notif.ui.xml" 2>/dev/null
order=$(python3 - "$OUT/locked_notif.ui.xml" "$PKG" <<'PY'
import re, sys
try:
    x = open(sys.argv[1], encoding="utf-8", errors="replace").read()
except OSError:
    x = ""
def top(pattern):
    m = re.search(r"<node[^>]*" + pattern + r"[^>]*bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", x)
    return (int(m.group(2)), int(m.group(4))) if m else None
ours = top(r"resource-id=\"" + re.escape(sys.argv[2]) + r":id/lockbar_spacer\"")
other = top(r"text=\"SmokeBelow\"")
if not x.strip():
    print("unknown (no uiautomator dump)")
elif ours is None:
    print("unknown (spacer row not in the dump)")
elif other is None:
    print("unknown (test notification not in the dump; spacer y=%d-%d)" % ours)
elif ours[0] < other[0]:
    print("above (spacer y=%d-%d, test notification y=%d-%d)" % (ours + other))
else:
    print("BELOW (spacer y=%d-%d, test notification y=%d-%d)" % (ours + other))
PY
)
note "spacer vs test notification: $order"

note "== notification shade"
# Real gestures: "cmd statusbar" doesn't reliably open/close the shade over the keyguard.
W=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | cut -dx -f1); H=$(adb shell wm size | grep -oE '[0-9]+x[0-9]+' | tail -1 | cut -dx -f2)
pull_down() { adb shell input swipe $((W/2)) 5 $((W/2)) $((H*6/10)) 300; }
push_up()   { adb shell input swipe $((W/2)) $((H*9/10)) $((W/2)) $((H/10)) 300; }
pull_down
sh1=$(shot shade_open 2 | tail -1)
adb shell input keyevent KEYCODE_BACK
sh2=$(shot shade_closed 2 | tail -1)

note "== quick settings"
pull_down; sleep 1; pull_down
q1=$(shot qs_open 2 | tail -1)
adb shell input keyevent KEYCODE_BACK; sleep 1; adb shell input keyevent KEYCODE_BACK
q2=$(shot qs_closed 2 | tail -1)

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
sp_after=$(spacer_posted)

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
if [ -n "$sp" ]; then note "ok   spacer notification posted while locked"
else note "FAIL spacer notification not posted while locked ($spline)"; FAIL=1; fi
case "$place" in "place: spacer row"*) note "ok   bar pinned on the spacer row";;
  *) note "warn bar not on the spacer row ($place)";; esac
case "$order" in above*) note "ok   test notification is below the spacer / bar";;
  BELOW*) note "warn test notification is ABOVE the spacer: $order";;
  *) note "warn spacer order not verified: $order";; esac
case "$dw" in
  *Dreaming*) case "$d1" in
      "bar hidden (dream)"*) note "ok   hidden over the screensaver";;
      "bar hidden"*) note "warn hidden over the screensaver, but for another reason ($d1)";;
      *) note "FAIL bar still up over the screensaver ($d1)"; FAIL=1;; esac
    case "$d2" in "bar shown"*|"bar back"*) note "ok   back after the screensaver";;
      *) note "warn not back after the screensaver ($d2)";; esac;;
  *) note "warn screensaver could not be started on this emulator (${dw:-unknown}); dream check skipped";;
esac
if [ -z "$sp_after" ]; then note "ok   spacer notification removed after unlock"
else note "warn spacer notification still posted after unlock"; fi
case "$sh1" in "bar hidden"*) note "ok   hidden with shade open";; *) note "warn not hidden with shade open ($sh1)";; esac
case "$sh2" in "bar shown"*|"bar back"*) note "ok   back after shade closed";; *) note "warn not back after shade closed ($sh2)";; esac
case "$q1" in "bar hidden"*) note "ok   hidden with quick settings open";; *) note "warn not hidden with QS open ($q1)";; esac
case "$q2" in "bar shown"*|"bar back"*) note "ok   back after quick settings closed";; *) note "warn not back after QS closed ($q2)";; esac
case "$u" in "bar hidden"*) note "ok   gone after unlock";; *) note "warn state after unlock: $u";; esac
exit $FAIL
