#!/usr/bin/env bash
# Device test for the Android live wallpaper, run on an emulator by .github/workflows/device-test.yml.
# Sets the wallpaper through Android's own picker, then checks (by screenshot colors) that it is
# really on screen on the home screen, after screen off/on (lock screen and unlocked), and after
# switching apps. Screenshots, UI dumps and the app's debug log end up in test/device/out.
set -u
cd "$(dirname "$0")"
OUT=out
mkdir -p "$OUT"
PKG=com.gifwall
APK=../../app/build/outputs/apk/debug/app-debug.apk
FAILS=0
RESULTS="$OUT/results.txt"
: > "$RESULTS"

say() { echo "=== $*"; echo "=== $*" >> "$RESULTS"; }

adb wait-for-device
adb install -r "$APK" || { echo "install failed"; exit 1; }
adb shell settings put system screen_off_timeout 1800000
adb shell settings put secure doze_enabled 0 2>/dev/null
# A swipe lock screen, so screen off/on really shows the keyguard (lock screen picture test).
adb shell locksettings set-disabled false 2>&1 | sed 's/^/   locksettings: /'

# Copy a local file into the app's private storage (debug build: run-as works).
to_app() { # local_file app_relative_path
  adb push "$1" /data/local/tmp/gw_tmp >/dev/null
  adb shell "cat /data/local/tmp/gw_tmp | run-as $PKG sh -c 'cat > $2'"
}

prefs() { # extra xml entries
  cat > "$OUT/prefs.xml" <<EOF
<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
<map>
    <boolean name="auto_update" value="false" />
    <long name="update_last_check" value="9999999999999" />
$1
</map>
EOF
  adb shell run-as $PKG mkdir -p shared_prefs files
  to_app "$OUT/prefs.xml" shared_prefs/gif_wallpaper.xml
}

shot() { adb exec-out screencap -p > "$OUT/$1.png"; }

check() { # name expect
  shot "$1"
  local res
  res=$(python3 check.py "$OUT/$1.png" "$2"); local rc=$?
  echo "$res" | tee -a "$RESULTS"
  if [ $rc -ne 0 ]; then FAILS=$((FAILS + 1)); echo "FAIL: $1" | tee -a "$RESULTS"; fi
}

set_wallpaper() { # tag
  set_wallpaper_once "$1"
  if ! grep -q "$PKG" "$OUT/dumpsys-wallpaper-$1.txt"; then
    echo "   not set yet; trying again"
    set_wallpaper_once "$1-retry"
    cp "$OUT/dumpsys-wallpaper-$1-retry.txt" "$OUT/dumpsys-wallpaper-$1.txt"
  fi
  if grep -q "$PKG" "$OUT/dumpsys-wallpaper-$1.txt"; then say "$1: wallpaper set"; else
    say "$1: COULD NOT SET WALLPAPER"; FAILS=$((FAILS + 1)); fi
}

set_wallpaper_once() { # tag
  adb shell am force-stop $PKG
  adb shell am start -a android.service.wallpaper.CHANGE_LIVE_WALLPAPER \
    --ecn android.service.wallpaper.extra.LIVE_WALLPAPER_COMPONENT $PKG/.GifWallpaperService >/dev/null
  for i in $(seq 1 10); do
    sleep 3
    adb shell uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
    adb pull /sdcard/ui.xml "$OUT/ui-$1-$i.xml" >/dev/null 2>&1
    echo "   screen: $(python3 texts.py "$OUT/ui-$1-$i.xml")"
    focus=$(adb shell dumpsys window | grep -m1 mCurrentFocus)
    target=$(python3 tap.py "$OUT/ui-$1-$i.xml")
    if [ -n "$target" ]; then
      read -r x y label <<< "$target"
      echo "   picker: tap '$label' at $x,$y"
      adb shell input tap "$x" "$y"
    elif ! echo "$focus" | grep -qi -e wallpaper -e livepicker; then
      break # picker closed
    fi
  done
  adb shell input keyevent KEYCODE_HOME
  sleep 4
  adb shell dumpsys wallpaper > "$OUT/dumpsys-wallpaper-$1.txt"
}

screen_cycle() { # tag home_expect lock_expect
  adb shell input keyevent KEYCODE_SLEEP
  sleep 4
  adb shell input keyevent KEYCODE_WAKEUP
  sleep 4
  echo "   keyguard: $(adb shell dumpsys window | grep -m1 -o 'mDreamingLockscreen=[a-z]*\|isKeyguardShowing=[a-z]*\|mShowingLockscreen=[a-z]*')"
  check "$1-2-lockscreen" "$3"
  adb shell wm dismiss-keyguard
  sleep 4
  adb shell input keyevent KEYCODE_HOME
  sleep 3
  check "$1-3-home-after-screen-off" "$2"
}

app_switch() { # tag expect
  adb shell am start -a android.settings.SETTINGS >/dev/null
  sleep 4
  adb shell input keyevent KEYCODE_HOME
  sleep 4
  check "$1-4-home-after-app-switch" "$2"
}

pull_log() {
  # The app keeps its log in device-protected storage (readable before the first unlock).
  adb shell run-as $PKG cat /data/user_de/0/$PKG/files/debug.log > "$OUT/$1-debug.log" 2>/dev/null
  echo "--- app debug log ($1) ---"; cat "$OUT/$1-debug.log"; echo "--- end log ---"
}
clear_log() { adb shell run-as $PKG rm -f files/debug.log /data/user_de/0/$PKG/files/debug.log; }

scenario() { # tag prefs_xml home_expect lock_expect
  say "scenario $1"
  clear_log
  prefs "$2"
  set_wallpaper "$1"
  check "$1-1-home" "$3"
  screen_cycle "$1" "$3" "$4"
  app_switch "$1" "$3"
  # a second screen off/on, since the bug showed up after repeats
  screen_cycle "$1-again" "$3" "$4"
  pull_log "$1"
}

adb shell run-as $PKG mkdir -p files shared_prefs
to_app media/home.gif files/wallpaper.gif
to_app media/lock.gif files/wallpaper_lock.bin

scenario A-gif '    <string name="type">image</string>' home_gif home_gif

scenario B-gif-lock-picture '    <string name="type">image</string>
    <boolean name="lock_separate" value="true" />
    <string name="lock_type">image</string>' home_gif lock_gif

scenario C-gif-speed-effects '    <string name="type">image</string>
    <float name="speed" value="2.0" />
    <boolean name="breathe" value="true" />' home_gif home_gif

to_app media/home.mp4 files/wallpaper.gif
scenario D-video '    <string name="type">video</string>' video video

# ---- F: the app's process is killed in the background (e.g. low memory): must come back.
to_app media/home.gif files/wallpaper.gif
say "scenario F-process-killed"
clear_log
prefs '    <string name="type">image</string>'
set_wallpaper F-process-killed
check F-process-killed-1-home home_gif
adb root >/dev/null 2>&1; sleep 3; adb wait-for-device
adb shell "kill -9 \$(pidof $PKG)" 2>&1 | sed 's/^/   kill: /'
sleep 10
adb shell input keyevent KEYCODE_HOME; sleep 3
check F-process-killed-2-home-after-kill home_gif
screen_cycle F-process-killed home_gif home_gif
pull_log F-process-killed

# ---- E: PIN lock + restart (lock and home pictures must survive a reboot).
PIN=1234
unlock_pin() {
  adb shell wm dismiss-keyguard; sleep 2
  adb shell input text $PIN; adb shell input keyevent KEYCODE_ENTER; sleep 4
  adb shell input keyevent KEYCODE_HOME; sleep 3
}
say "scenario E-reboot-pin"
clear_log
prefs '    <string name="type">image</string>
    <boolean name="lock_separate" value="true" />
    <string name="lock_type">image</string>'
set_wallpaper E-reboot-pin
adb shell locksettings set-pin $PIN 2>&1 | sed 's/^/   locksettings: /'
check E-reboot-pin-1-home home_gif
adb shell input keyevent KEYCODE_SLEEP; sleep 4; adb shell input keyevent KEYCODE_WAKEUP; sleep 4
check E-reboot-pin-2-lockscreen lock_gif
unlock_pin
check E-reboot-pin-3-home-after-pin-unlock home_gif
say "rebooting"
adb reboot
adb wait-for-device
for i in $(seq 1 90); do [ "$(adb shell getprop sys.boot_completed | tr -d '\r')" = "1" ] && break; sleep 2; done
sleep 15
adb shell input keyevent KEYCODE_WAKEUP; sleep 5
check E-reboot-pin-4-lockscreen-after-restart lock_gif
unlock_pin
sleep 5
check E-reboot-pin-5-home-after-restart home_gif
adb shell input keyevent KEYCODE_SLEEP; sleep 4; adb shell input keyevent KEYCODE_WAKEUP; sleep 4
check E-reboot-pin-6-lockscreen-later lock_gif
unlock_pin
check E-reboot-pin-7-home-later home_gif
pull_log E-reboot-pin
adb shell locksettings clear --old $PIN >/dev/null 2>&1

say "failures: $FAILS"
adb logcat -d -t 3000 > "$OUT/logcat.txt" 2>/dev/null
echo "--- logcat (gifwall / errors) ---"
grep -iE "gifwall|FATAL|AndroidRuntime|WallpaperService|EGL" "$OUT/logcat.txt" | tail -150
exit 0 # results are judged from results.txt; the job uploads everything
