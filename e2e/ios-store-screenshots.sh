#!/usr/bin/env bash
# App Store screenshots of this checkout's iOS app, the scenes the listing shows: a friend on the
# map, the invite QR code, naming a new friend, and the Friends list. The app ("Alice", in Mountain
# View) pairs with the CLI ("Bob", in Bern) through a local server. Saved as
# <out-dir>/<n>-<scene>.png at the simulator's native resolution, with a clean status bar. The
# "Store screenshots" workflow runs this per device and puts the results where fastlane looks.
#
# Requires macOS with Xcode, xcodegen and maestro. Usage: e2e/ios-store-screenshots.sh <out-dir>
# Env: DEVICE (simulator model, or the start of one, default "iPhone 17 Pro Max"), APP (prebuilt .app).
source "$(dirname "$0")/lib.sh"

OUT=${1:?usage: $0 <out-dir>}
BUNDLE=net.af0.WhereApp
SIM=""
STATUS=failed
cleanup() {
  [ "$STATUS" = passed ] || [ -z "$SIM" ] || xcrun simctl io "$SIM" screenshot "$OUT/zz-failed.png" >/dev/null 2>&1 || true
  stop_server
  [ -n "$SIM" ] && { xcrun simctl shutdown "$SIM" 2>/dev/null; xcrun simctl delete "$SIM" 2>/dev/null; } || true
  [ "$STATUS" = passed ] && rm -rf "$WORK" || echo "Failed; state kept in $WORK"
}
trap cleanup EXIT
mkdir -p "$OUT"

app_db() {
  local data
  data=$(xcrun simctl get_app_container "$SIM" "$BUNDLE" data)
  echo "$data/Library/Application Support/databases/where.db"
}
app_query() {
  snapshot_db "$(app_db)" "$WORK/snap.db"
  db_query "$WORK/snap.db" "$1"
}
friend_count_is() { [ "$(app_query "SELECT count(*) FROM Friends")" = "$1" ]; }
app_has_lat() { [ "$(app_query "SELECT lastLat FROM Friends")" = "$1" ]; }

# shot <name>: once the screen has settled (map tiles, animations).
shot() {
  sleep "${2:-2}"
  xcrun simctl io "$SIM" screenshot "$OUT/$1.png" >/dev/null
  echo "✓ $1"
}

app=${APP:-$WORK/Where.app}
[ -d "$app" ] || ios_build_sim_app "$app"
build_server_and_cli
start_server

SIM=$(ios_create_sim where-store "${DEVICE:-iPhone 17 Pro Max}")
export MAESTRO_DEVICE=$SIM
# The status bar of Apple's own screenshots. (An iPad's also shows the date, today's: simctl
# rejected every ISO 8601 date tried for a fixed one.)
xcrun simctl status_bar "$SIM" override --time 9:41 --dataNetwork wifi --wifiMode active --wifiBars 3 \
  --cellularMode active --cellularBars 4 --batteryState charged --batteryLevel 100
# No slide-to-type introduction, which otherwise covers an iPhone's keyboard the first time.
xcrun simctl spawn "$SIM" defaults write com.apple.keyboard.preferences \
  DidShowContinuousPathIntroduction -bool true
xcrun simctl location "$SIM" set 37.3894,-122.0819
xcrun simctl install "$SIM" "$app"
xcrun simctl privacy "$SIM" grant location-always "$BUNDLE"

log "Invite"
maestro_flow store/ios-invite.yaml
shot 2-invite
URL=""
fetch_invite() { URL=$(invite_url_from_db "$(app_db)") && [ -n "$URL" ]; }
retry 30 fetch_invite || fail "no pending invite in the app's database"
cli bob join "$URL" Bob | grep -q "Posted KeyExchangeInit" || fail "CLI could not join the app's invite"

log "Naming the new friend"
maestro_flow store/ios-name-friend.yaml
shot 3-name
maestro_flow store/ios-save-friend.yaml
retry 60 friend_count_is 1 || fail "the app did not complete pairing"

log "Friends and map"
cli bob send 46.947 7.447 --force | grep -q successfully || fail "CLI send failed"
retry 60 app_has_lat 46.947 || fail "the app never received Bob's location"
maestro_flow store/ios-friends.yaml
# Again with the list open, so it says Bob was seen just now.
cli bob send 46.948 7.447 --force | grep -q successfully || fail "CLI send failed"
retry 60 app_has_lat 46.948 || fail "the app never received Bob's second location"
shot 4-friends
maestro_flow store/ios-zoom.yaml
shot 1-map 8

STATUS=passed
log "Screenshots in $OUT"
