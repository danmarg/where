#!/usr/bin/env bash
# Runs the ProVerif model of the v2 bootstrap (where_v2.pvl) over the whole
# threat matrix (matrix.pv.in: invite secret / leaked / tampered, X25519 and
# ML-KEM-768 each intact or broken), leaks of secret ephemeral material
# (ephemeral.pv.in) and the negative control, and checks every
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
# inviteKey inj inviteDS hash closed closedBy closedReach). Matching is positional, so keep the order in step with the file.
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
    # a notice means Alice closed the invite: always, unless Bob scanned the attacker's invite.
    # Which init it names: only while the invite is secret (a holder can reseal a real notice, §4.5.9)
    if [ $tamper = 1 ]; then cl=false; else cl=true; fi
    if [ $leak = 1 ]; then clby=false; else clby=true; fi
    label="leak=$leak tamper=$tamper X25519-broken=$x MLKEM-broken=$m"
    sed -e "s/@LEAK@/$(bool $leak)/g" -e "s/@TAMPER@/$(bool $tamper)/g" \
        -e "s/@X@/$(bool $x)/g" -e "s/@M@/$(bool $m)/g" matrix.pv.in > "$tmp/c_${leak}${tamper}${x}${m}.pv"
    check "$label" "$tmp/c_${leak}${tamper}${x}${m}.pv" $sb $sa true $ssec false $ek $inj $ek $hash $cl $clby false
  done; done
 done
done

# Leaks of secret ephemeral material (ephemeral.pv.in). Each cell is
#   invite X25519 MLKEM late  A KS DS B R EK   (1 = disclosed / broken / leaked)
# where A = EK_A.priv, KS = Alice's ML-KEM seed, DS = discovery_secret,
# B = EK_B.priv, R = Bob's encapsulation randomness m, EK = EK_A.pub alone.
# The expected results follow from what SK = HKDF(salt = discovery_secret,
# ikm = kem_ss || X25519 output) needs: kem_ss (from the seed, from m, or by breaking
# ML-KEM), the X25519 output (from EK_A.priv, or from EK_A.pub with EK_B.priv or a
# break of X25519), and discovery_secret. Alice's secret also goes to anyone who
# can pair as Bob during the handshake: who holds discovery_secret and EK_A.pub then.
ephemeral_cells=(
  "0 0 0 1  1 0 0 0 0 0"   # EK_A.priv alone: kem_ss protects
  "1 0 0 1  1 0 0 0 0 0"   #   even with the invite disclosed
  "1 0 1 1  1 0 0 0 0 0"   #   unless ML-KEM is broken too
  "0 1 0 1  0 1 0 0 0 0"   # ML-KEM seed alone, X25519 broken: EK_A.pub is still secret
  "1 0 0 1  0 1 0 0 0 0"   #   invite disclosed, X25519 intact: the X25519 output protects
  "1 1 0 1  0 1 0 0 0 0"   #   invite disclosed and X25519 broken: falls back to v1, SK known
  "1 0 0 1  0 0 0 1 0 0"   # EK_B.priv, invite disclosed: kem_ss protects
  "1 0 1 1  0 0 0 1 0 0"   #   unless ML-KEM is broken
  "1 0 0 1  0 0 0 0 1 0"   # Bob's m, invite disclosed: the X25519 output protects
  "1 1 0 1  0 0 0 0 1 0"   #   unless X25519 is broken
  "0 0 0 1  0 0 0 1 1 0"   # all of Bob's ephemeral secrets, invite secret: EK_A.pub protects
  "0 0 1 1  0 0 0 1 0 1"   # Bob's bootstrap-window state (EK_B.priv, EK_A.pub), ML-KEM broken: the salt protects
  "0 0 0 1  1 1 0 0 0 0"   # both of Alice's private keys, invite secret: the salt protects
  "0 0 0 1  1 1 1 0 0 0"   # Alice's whole pending invite, after the handshake: SK known
  "0 0 0 0  1 1 1 0 0 0"   # the same during the handshake: SK known, and the attacker can pair as Bob
  "0 1 1 0  0 0 1 0 0 0"   # discovery_secret alone, during the handshake, both broken: EK_A.pub protects
)
for cell in "${ephemeral_cells[@]}"; do
  read -r I X M LATE A KS DS B R EK <<<"$cell"
  ds=$(( I || DS )); eka=$(( I || A || EK ))
  ss=$(( KS || R || M )); dh=$(( A || (eka && (B || X)) ))
  known=$(( ss && dh && ds ))
  pair=$(( I || (!LATE && ds && eka) ))
  if [ $known = 1 ]; then sb=false; ssec=false; else sb=true; ssec=true; fi
  if [ $known = 1 ] || [ $pair = 1 ]; then sa=false; else sa=true; fi
  sed -e "s/@LEAK@/$(bool $I)/g" -e "s/@X@/$(bool $X)/g" -e "s/@M@/$(bool $M)/g" \
      -e "s/@LATE@/$(bool $LATE)/g" -e "s/@A@/$(bool $A)/g" -e "s/@KS@/$(bool $KS)/g" \
      -e "s/@DS@/$(bool $DS)/g" -e "s/@B@/$(bool $B)/g" -e "s/@R@/$(bool $R)/g" \
      -e "s/@EK@/$(bool $EK)/g" ephemeral.pv.in > "$tmp/e_${cell// /}.pv"
  check "ephemeral invite=$I X25519=$X MLKEM=$M late=$LATE A=$A KS=$KS DS=$DS B=$B R=$R EK=$EK" \
    "$tmp/e_${cell// /}.pv" $sb $sa true $ssec false true
done

# Negative control: Bob skips the commitment check, so an attacker holding the
# invite and breaking X25519 learns his SK; Safety Numbers still differ.
check "no commitment check (control)" scenario_sanity_no_commit_check.pv false true false true true

# EK_A.pub leaks alone (as from session state), both primitives broken: the
# random discovery_secret keeps the rendezvous and SK secret.
check "EK_A.pub leaked alone, both broken" scenario_ek_leak.pv true true true false

exit $fail
