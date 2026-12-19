#!/usr/bin/env bash
# Screenshots of this checkout's iOS app: builds it for the simulator, runs a Maestro flow that
# takes screenshots (`takeScreenshot: <name>`), and copies them to <out-dir>. For looking at UI
# changes without a Mac at hand: the "iOS screenshots" workflow runs it on a GitHub macOS runner.
# No server: the Debug build points at 127.0.0.1, so the app starts with no friends.
#
# Requires macOS with Xcode, xcodegen and maestro.
# Usage: e2e/ios-screenshots.sh <flow, relative to e2e/flows/> <out-dir>
#   e.g. e2e/ios-screenshots.sh ios-shots/friends-sheet.yaml /tmp/shots
# Env: DEVICE (simulator model, default "iPhone 17"), APP (a prebuilt .app, skips the build).
source "$(dirname "$0")/lib.sh"

FLOW=${1:?usage: $0 <flow> <out-dir>}
OUT=${2:?usage: $0 <flow> <out-dir>}
BUNDLE=net.af0.WhereApp
SIM=""
cleanup() {
  [ -n "$SIM" ] && { xcrun simctl shutdown "$SIM" 2>/dev/null; xcrun simctl delete "$SIM" 2>/dev/null; } || true
  rm -rf "$WORK"
}
trap cleanup EXIT
mkdir -p "$OUT"

app=${APP:-}
if [ -z "$app" ]; then
  log "Building the app"
  touch "$ROOT/ios/Local.xcconfig"
  (cd "$ROOT/ios" && xcodegen --quiet)
  (cd "$ROOT" && ./gradlew :shared:assembleSharedDebugXCFramework --quiet)
  (cd "$ROOT/ios" && xcodebuild build -scheme Where -configuration Debug -sdk iphonesimulator \
    -destination 'generic/platform=iOS Simulator' -derivedDataPath "$WORK/dd" \
    CODE_SIGN_IDENTITY=- CODE_SIGN_STYLE=Manual DEVELOPMENT_TEAM= PROVISIONING_PROFILE_SPECIFIER= \
    -quiet)
  app="$WORK/dd/Build/Products/Debug-iphonesimulator/Where.app"
fi

log "Running $FLOW"
SIM=$(xcrun simctl create where-shots "${DEVICE:-iPhone 17}")
xcrun simctl boot "$SIM"
xcrun simctl bootstatus "$SIM" -b >/dev/null
xcrun simctl location "$SIM" set 52.520,13.405
xcrun simctl install "$SIM" "$app"
xcrun simctl privacy "$SIM" grant location-always "$BUNDLE"
status=0
maestro --device "$SIM" test --test-output-dir "$WORK/maestro" "$E2E_DIR/flows/$FLOW" || status=$?
# Whatever is on screen at the end, which shows where a failing flow got stuck.
xcrun simctl io "$SIM" screenshot "$OUT/zz-final.png" >/dev/null 2>&1 || true
find "$WORK/maestro" -path '*/takeScreenshot/*.png' -exec cp {} "$OUT/" \;
[ "$status" = 0 ] || { find "$WORK/maestro" -path '*/screenshots/*.png' -exec cp {} "$OUT/" \; ; fail "flow $FLOW failed"; }
log "Screenshots in $OUT"
