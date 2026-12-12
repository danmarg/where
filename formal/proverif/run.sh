#!/usr/bin/env bash
# Runs the ProVerif model of the v2 bootstrap (where_v2.pvl) over the whole
# threat matrix (matrix.pv.in: invite secret / leaked / tampered, X25519 and
# ML-KEM-768 each intact or broken) plus the negative control, and checks every
# result against its expected value. Exits non-zero on any mismatch, including
# "cannot be proved" and a failed run.
# Needs ProVerif 2.05+ on PATH (https://bblanche.gitlabpages.inria.fr/proverif/).
set -euo pipefail
cd "$(dirname "$0")"
tmp=$(mktemp -d); trap 'rm -rf "$tmp"' EXIT
fail=0

# check <label> <proverif file> <expected results, space-separated true|false...>
check() {
  local label=$1 file=$2; shift 2
  local out rc=0
  out=$(proverif -lib where_v2 "$file" 2>&1) || rc=$?
  if [ $rc != 0 ]; then echo "FAIL $label: proverif exited with status $rc"; fail=1; return; fi
  mapfile -t got < <(grep -E '^RESULT' <<<"$out" | grep -v '^RESULT (even ' | sed -E 's/.* (is true|is false|cannot be proved)\.?$/\1/; s/^is //; s/cannot be proved/unproved/')
  local want=("$@") ok=1
  [ "${#got[@]}" -eq "${#want[@]}" ] || ok=0
  for i in "${!want[@]}"; do [ "${got[$i]:-}" = "${want[$i]}" ] || ok=0; done
  if [ $ok = 1 ]; then echo "ok   $label"; else
    echo "FAIL $label: want [${want[*]}] got [${got[*]:-}]"; fail=1
  fi
}

bool() { [ "$1" = 1 ] && echo true || echo false; }

# Expected results per cell, in the query order of matrix.pv.in (secretB secretA agree ssec reach
# inviteKey inj inviteDS hash). Matching is positional, so keep the order in step with the file.
for tamper in 0 1; do
 for leak in 0 1; do
  [ "$tamper" = 1 ] && [ "$leak" = 0 ] && continue   # tampering implies leaking
  for x in 0 1; do for m in 0 1; do
    # secretB: lost when the invite is replaced, or leaked with both primitives broken
    if [ $tamper = 1 ] || { [ $leak = 1 ] && [ $x = 1 ] && [ $m = 1 ]; }; then sb=false; else sb=true; fi
    # secretA / EK_A.pub / injective agreement: hold exactly while the invite is secret
    if [ $leak = 1 ]; then sa=false; ek=false; inj=false; else sa=true; ek=true; inj=true; fi
    # session key of a matching-SN pairing: lost only when both are broken and the attacker has the invite
    if [ $leak = 1 ] && [ $x = 1 ] && [ $m = 1 ]; then ssec=false; else ssec=true; fi
    # same keys, same transcript: lost when the invite is disclosed and X25519 is broken (§4.5.6)
    if [ $leak = 1 ] && [ $x = 1 ]; then hash=false; else hash=true; fi
    label="leak=$leak tamper=$tamper X25519-broken=$x MLKEM-broken=$m"
    sed -e "s/@LEAK@/$(bool $leak)/g" -e "s/@TAMPER@/$(bool $tamper)/g" \
        -e "s/@X@/$(bool $x)/g" -e "s/@M@/$(bool $m)/g" matrix.pv.in > "$tmp/c_${leak}${tamper}${x}${m}.pv"
    check "$label" "$tmp/c_${leak}${tamper}${x}${m}.pv" $sb $sa true $ssec false $ek $inj $ek $hash
  done; done
 done
done

# Negative control: Bob skips the commitment check, so an attacker holding the
# invite and breaking X25519 learns his SK; Safety Numbers still differ.
check "no commitment check (control)" scenario_sanity_no_commit_check.pv false true false true true

# EK_A.pub leaks alone (as from session state), both primitives broken: the
# random discovery_secret keeps the rendezvous and SK secret.
check "EK_A.pub leaked alone, both broken" scenario_ek_leak.pv true true true false

exit $fail
