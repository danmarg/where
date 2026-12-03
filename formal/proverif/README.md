# ProVerif model of the version 2 bootstrap

A symbolic model of the proposed hybrid X25519 + ML-KEM-768 bootstrap ([spec §4.5](../../docs/e2ee-location-sync.md#45-hybrid-post-quantum-bootstrap-protocol-version-2--proposed)).

**Status:** all scenarios run with ProVerif 2.05 (December 2026) and give the expected results below. Re-run `./run.sh` after any change to the handshake in §4.5.

## Files

- `where_v2.pvl`: the protocol (Alice, Bob, and the oracles that break X25519 or ML-KEM). Its header lists what is modelled and what is abstracted.
- `scenario_*.pv`: one attacker per file, each with its queries and expected results.
- `run.sh`: runs every scenario (`proverif -lib where_v2 <scenario>`).

## Scenarios and expected results

| Scenario | Attacker | Result |
|---|---|---|
| `scenario_pq_with_invite` | breaks X25519 in real time, holds the invite | Bob's SK secret; matching Safety Numbers imply the same SK, unknown to the attacker; a pairing with matching Safety Numbers is reachable (non-vacuity) |
| `scenario_kem_broken` | breaks ML-KEM | both sides' SK secret; injective agreement on keys, transcript and SK; pairing reachable |
| `scenario_both_broken_invite_secret` | breaks both, invite not leaked | Bob's SK secret (the version 1 argument) |
| `scenario_sanity_all_broken` | breaks both, holds the invite | attack found (shows the model is not vacuous) |
| `scenario_sanity_no_commit_check` | as `scenario_pq_with_invite`, but Bob skips the commitment check | Bob's SK leaks (the commitment is what stops it), but Safety Numbers still differ (the transcript hash makes it detectable) |

A `RESULT ... is true` line means the property holds. For the sanity scenarios and the reachability queries, `is false` is the expected result.

## Running

ProVerif 2.05 or later must be on `PATH`. Build it from source (it needs OCaml) or install it with `opam install proverif`.

```bash
./formal/proverif/run.sh
```

Output as of the last run:

```
== scenario_both_broken_invite_secret.pv
RESULT not attacker(secretB[]) is true.
== scenario_kem_broken.pv
RESULT not attacker(secretA[]) is true.
RESULT not attacker(secretB[]) is true.
RESULT inj-event(AliceAccept(a_1,b_1,h,k)) ==> inj-event(BobInit(a_1,b_1,h,k)) is true.
RESULT not event(AliceAccept(a_1,b_1,h,k)) is false.
== scenario_pq_with_invite.pv
RESULT not attacker(secretB[]) is true.
RESULT event(AliceSN(sn_2,k1)) && event(BobSN(sn_2,k2)) ==> k1 = k2 is true.
RESULT not (event(AliceSN(sn_2,k)) && event(BobSN(sn_2,k)) && attacker(k)) is true.
RESULT not (event(AliceSN(sn_2,k)) && event(BobSN(sn_2,k))) is false.
== scenario_sanity_all_broken.pv
RESULT not attacker(secretB[]) is false.
== scenario_sanity_no_commit_check.pv
RESULT not attacker(secretB[]) is false.
RESULT not (event(AliceSN(sn_2,k)) && event(BobSN(sn_2,k)) && attacker(k)) is true.
```
