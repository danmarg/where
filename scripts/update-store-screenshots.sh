#!/usr/bin/env bash
# Puts a "Store screenshots" workflow run's screenshots in place, at the paths fastlane (App
# Store, Google Play) and F-Droid read. Each set the run has (e.g. iPad, or F-Droid tablet)
# replaces that set; one it doesn't have, from a job that failed, is left as it is. Review and
# commit the result; fastlane's upload_screenshots lanes then send them to the stores (see
# RELEASING.md), and F-Droid picks them up from the repo.
# Usage: scripts/update-store-screenshots.sh <run id>   (gh run list -w store-screenshots.yml)
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
RUN=${1:?usage: $0 <run id>}
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

gh run download "$RUN" -n store-screenshots -D "$TMP"
cd "$TMP"
find . -type f \( -name '*.png' -o -name '*.jpg' \) | while read -r f; do
  dir=$(dirname "${f#./}")
  name=$(basename "$f")
  # App Store screenshots of every device share one folder, told apart by a prefix (iPhone-*).
  case "$dir" in
    ios/*) set_glob="${name%%-*}-*" ;;
    *) set_glob="*" ;;
  esac
  key="$dir/$set_glob"
  if ! grep -qxF "$key" "$TMP/.cleared" 2>/dev/null; then
    mkdir -p "$ROOT/$dir"
    # shellcheck disable=SC2086 # the glob
    (cd "$ROOT/$dir" && rm -f $set_glob)
    echo "$key" >> "$TMP/.cleared"
  fi
  cp "$f" "$ROOT/$dir/$name"
  echo "$dir/$name"
done
