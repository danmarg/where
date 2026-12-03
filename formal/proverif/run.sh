#!/usr/bin/env bash
# Runs every ProVerif scenario against the v2 bootstrap model (where_v2.pvl).
# Needs ProVerif 2.05+ on PATH (https://bblanche.gitlabpages.inria.fr/proverif/).
set -euo pipefail
cd "$(dirname "$0")"
for f in scenario_*.pv; do
  echo "== $f"
  proverif -lib where_v2 "$f" | grep -E '^(RESULT|Error)' || true
done
