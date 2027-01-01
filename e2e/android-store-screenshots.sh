#!/usr/bin/env bash
# Store screenshots of this checkout's Android app (Google Play, F-Droid): the same scenes as
# e2e/ios-store-screenshots.sh (a friend on the map, the invite QR code, naming a new friend, the
# friends list), saved as <out-dir>/<n>-<scene>.png with a clean status bar (demo mode). Uses a
# Debug build, which talks to the host's local server (10.0.2.2:8080). The emulator's screen
# decides what they're screenshots of (phone, tablet). The "Store screenshots" workflow runs this
# per flavor and screen and puts the results where fastlane and F-Droid look.
#
# Runs against a booted emulator with maestro installed. Usage: e2e/android-store-screenshots.sh <out-dir>
# Env: FLAVOR (fdroid, default, or gms: Google Maps draws no tiles without a real MAPS_API_KEY),
#      MAPS_API_KEY_SET (true/false: whether a prebuilt gms APK has a real key; otherwise worked out
#      from MAPS_API_KEY and local.properties. With one, a map without Bob's pin fails the run),
#      APK (prebuilt; built here if missing), ABI (default x86_64), E2E_BUILD_ONLY=1 (build the APK and stop).
source "$(dirname "$0")/lib.sh"

OUT=${1:?usage: $0 <out-dir>}
PKG=net.af0.where
FLAVOR=${FLAVOR:-fdroid}
case "$FLAVOR" in
  fdroid) FLAVOR_CAP=Fdroid ;;
  gms)
    FLAVOR_CAP=Gms
    if [ -z "${MAPS_API_KEY_SET:-}" ]; then
      MAPS_API_KEY_SET=false
      if [ -n "${MAPS_API_KEY:-}" ] || grep -qs '^MAPS_API_KEY=.' "$ROOT/local.properties"; then
        MAPS_API_KEY_SET=true
      fi
    fi
    if [ "$MAPS_API_KEY_SET" != true ]; then
      echo "::warning::MAPS_API_KEY is not set: the gms build's map will have no tiles"
      export MAPS_API_KEY=placeholder
    fi
    ;;
  *) echo "FLAVOR must be fdroid or gms" >&2; exit 2 ;;
esac
ABI=${ABI:-x86_64}
APK=${APK:-$WORK/app.apk}
STATUS=failed
cleanup() {
  if [ "$STATUS" != passed ] && [ -z "$E2E_BUILD_ONLY" ]; then
    adb exec-out screencap -p > "$OUT/zz-failed.png" 2>/dev/null || true
  fi
  stop_server
  [ "$STATUS" = passed ] && rm -rf "$WORK" || echo "Failed; state kept in $WORK"
}
trap cleanup EXIT
mkdir -p "$OUT"

if [ ! -f "$APK" ]; then
  log "Building the Android app ($FLAVOR)"
  # Retried after a pause: Maven Central sometimes rate-limits CI (HTTP 429), more so with several
  # of these jobs starting at once.
  for wait in 60 180 0; do
    (cd "$ROOT" && ./gradlew :android:assembleStandard${FLAVOR_CAP}Debug --quiet) && break
    [ "$wait" = 0 ] && fail "the build failed"
    echo "build failed; retrying in ${wait}s" >&2
    sleep "$wait"
  done
  cp "$(ls "$ROOT"/android/build/outputs/apk/standard${FLAVOR_CAP}/debug/*"$ABI"*.apk | head -1)" "$APK"
fi
if [ -n "$E2E_BUILD_ONLY" ]; then
  STATUS=passed
  exit 0
fi

# The debug build is debuggable, so run-as can read its database.
app_query() {
  adb exec-out run-as "$PKG" cat databases/where.db > "$WORK/app.db" 2>/dev/null || return 1
  db_query "$WORK/app.db" "$1"
}
friend_count_is() { [ "$(app_query "SELECT count(*) FROM Friends")" = "$1" ]; }
app_has_lat() { [ "$(app_query "SELECT lastLat FROM Friends")" = "$1" ]; }
invite_url() {
  adb exec-out run-as "$PKG" cat databases/where.db > "$WORK/app.db" 2>/dev/null || return 1
  invite_url_from_db "$WORK/app.db"
}

set_location() {
  local p
  for p in gps network; do
    adb shell cmd location providers set-test-provider-location $p --location "$1,$2" --accuracy 10
  done
}

demo() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" >/dev/null; }

# A clean status bar (demo mode). Set before each screenshot: it doesn't always stick.
clean_status_bar() {
  demo enter
  demo clock -e hhmm 0941
  demo battery -e level 100 -e plugged false
  demo network -e wifi show -e level 4 -e fully true # else the icon has a "!" (no internet)
  demo network -e mobile show -e datatype none -e level 4
  demo notifications -e visible false
}

# Whether a friend's pin is on screen: the app's pins (and Google Maps' default marker) are red,
# which the map's own colors aren't. Counted in a raw screencap (a header, then RGBA rows).
pin_visible() {
  adb exec-out screencap > "$WORK/screen.raw" || return 1
  python3 -I - "$WORK/screen.raw" <<'PY'
import struct, sys
d = open(sys.argv[1], "rb").read()
w, h = struct.unpack_from("<II", d)
px = d[len(d) - w * h * 4:]
red = sum(1 for i in range(0, len(px), 16) if px[i] > 128 and px[i + 1] < 51 and px[i + 2] < 64)
sys.exit(0 if red > 50 else 1)
PY
}

# shot <name> [<seconds to settle>]
shot() {
  clean_status_bar
  sleep "${2:-2}"
  adb exec-out screencap -p > "$OUT/$1.png"
  echo "✓ $1"
}

build_server_and_cli
start_server

adb wait-for-device
adb uninstall "$PKG" >/dev/null 2>&1 || true
adb shell cmd location set-location-enabled true
adb shell appops set com.android.shell android:mock_location allow
adb shell cmd location providers add-test-provider gps --requiresSatellite --supportsAltitude
adb shell cmd location providers add-test-provider network --requiresNetwork --supportsAltitude
adb shell cmd location providers set-test-provider-enabled gps true
adb shell cmd location providers set-test-provider-enabled network true
set_location 37.3894 -122.0819

# Gesture navigation, as on current phones.
adb shell cmd overlay enable-exclusive --category com.android.internal.systemui.navbar.gestural ||
  echo "couldn't switch to gesture navigation" >&2
# A tablet (600dp+ wide) keeps the launcher's taskbar, app icons and all, on screen over apps
# even then; without a launcher there's none.
# (wm prints the physical value, then any override.)
size=$(adb shell wm size | tr -d '\r' | awk 'NF {v = $NF} END {print v}')
dpi=$(adb shell wm density | tr -d '\r' | awk 'NF {v = $NF} END {print v}')
echo "screen: $size at ${dpi}dpi"
w=${size%x*} h=${size#*x}
if [ $(((w < h ? w : h) * 160 / dpi)) -ge 600 ]; then
  launcher=$(adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN \
    -c android.intent.category.HOME | tr -d '\r' | tail -1)
  echo "tablet: disabling the launcher (${launcher%%/*}) to hide its taskbar"
  adb shell pm disable-user --user 0 "${launcher%%/*}" >/dev/null || echo "couldn't disable the launcher" >&2
fi
sleep 5

adb install "$APK" >/dev/null
for p in ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION ACCESS_BACKGROUND_LOCATION POST_NOTIFICATIONS; do
  adb shell pm grant "$PKG" "android.permission.$p" 2>/dev/null || true
done
# As a user who accepted the app's battery prompt (which otherwise covers the screen on launch).
adb shell dumpsys deviceidle whitelist "+$PKG" >/dev/null

adb shell settings put global sysui_demo_allowed 1

log "Invite"
maestro_flow store/android-invite.yaml
shot 2-invite
URL=""
fetch_invite() { URL=$(invite_url) && [ -n "$URL" ]; }
retry 30 fetch_invite || fail "no pending invite in the app's database"
cli bob join "$URL" Bob | grep -q "Posted KeyExchangeInit" || fail "CLI could not join the app's invite"

log "Naming the new friend"
maestro_flow store/android-name-friend.yaml
shot 3-name
maestro_flow store/android-save-friend.yaml
retry 60 friend_count_is 1 || fail "the app did not complete pairing"

log "Friends and map"
cli bob send 46.947 7.447 --force | grep -q successfully || fail "CLI send failed"
retry 60 app_has_lat 46.947 || fail "the app never received Bob's location"
maestro_flow store/android-friends.yaml
# Again with the list open, so it says Bob was seen just now.
cli bob send 46.948 7.447 --force | grep -q successfully || fail "CLI send failed"
retry 60 app_has_lat 46.948 || fail "the app never received Bob's second location"
shot 4-friends
# On the emulator, MapLibre sometimes draws no symbols at all (labels, pins) after the long jump
# to Bob, and doesn't recover; a fresh start of the app usually does. (Real devices are fine.)
for attempt in 1 2 3; do
  # A new location each time, so the label of the selected pin says just now.
  cli bob send "46.949$attempt" 7.447 --force | grep -q successfully || fail "CLI send failed"
  retry 60 app_has_lat "46.949$attempt" || fail "the app never received Bob's location"
  maestro_flow store/android-zoom.yaml
  sleep 8
  retry 20 pin_visible && break
  if [ "$attempt" = 3 ]; then
    # Expected only of Google Maps without a key; MapLibre (fdroid) needs none.
    if [ "$FLAVOR" = gms ] && [ "$MAPS_API_KEY_SET" != true ]; then
      echo "::warning::no pin for Bob on the map (no MAPS_API_KEY)"
      break
    fi
    [ "$FLAVOR" = gms ] && echo "Does MAPS_API_KEY work for debug-signed builds?" >&2
    fail "no pin for Bob on the map after $attempt attempts"
  fi
  echo "no pin for Bob on the map (attempt $attempt); restarting the app"
  adb shell am force-stop "$PKG"
  maestro_flow store/android-friends.yaml
done
shot 1-map 0

STATUS=passed
log "Screenshots in $OUT"
