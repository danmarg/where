#!/usr/bin/env bash
# Puts a "Store screenshots" workflow run's screenshots in place, at the paths fastlane (App
# Store, Google Play) and F-Droid read. Each set the run has (e.g. iPad, or F-Droid phone)
# replaces that set; one it doesn't have, from a job that failed, is left as it is. Review and
# commit the result; fastlane's upload_screenshots lanes then send them to the stores (see
# RELEASING.md), and F-Droid picks them up from the repo.
# Usage: scripts/update-store-screenshots.sh <run id>   (gh run list -w store-screenshots.yml)
set -euo pipefail
ROOT=$(cd "$(dirname "$0")/.." && pwd)
RUN=${1:?usage: $0 <run id>}
# In the repo, so that putting the new files in place is a rename on the same filesystem.
TMP=$(mktemp -d "$ROOT/.store-screenshots.XXXXXX")
trap 'rm -rf "$TMP"' EXIT

gh run download "$RUN" -n store-screenshots -D "$TMP"
cd "$TMP"
find . -type f \( -name '*.png' -o -name '*.jpg' \) | sort > .files
[ -s .files ] || { echo "no screenshots in run $RUN" >&2; exit 1; }

# Check every image, and that its folder is there, before removing any old one.
while read -r f; do
  case "$(file -b --mime-type "$f")" in
    image/png | image/jpeg) ;;
    *) echo "not a PNG or JPEG, nothing replaced: $f" >&2; exit 1 ;;
  esac
  mkdir -p "$ROOT/$(dirname "$f")"
done < .files

while read -r f; do
  dir=$(dirname "${f#./}")
  name=$(basename "$f")
  # App Store screenshots of every device share one folder, told apart by a prefix (iPhone-*).
  case "$dir" in
    ios/*) set_glob="${name%%-*}-*" ;;
    *) set_glob="*" ;;
  esac
  key="$dir/$set_glob"
  if ! grep -qxF "$key" .cleared 2>/dev/null; then
    # shellcheck disable=SC2086 # the glob
    (cd "$ROOT/$dir" && rm -f $set_glob)
    echo "$key" >> .cleared
  fi
  mv "$f" "$ROOT/$dir/$name"
  echo "$dir/$name"
done < .files
