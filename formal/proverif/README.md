# ProVerif model of the version 2 bootstrap

A symbolic model of the proposed hybrid X25519 + ML-KEM-768 bootstrap ([spec §4.5](../../docs/e2ee-location-sync.md#45-hybrid-post-quantum-bootstrap-protocol-version-2--proposed)).

**Status: written, not yet run.** The model has not been checked by ProVerif, so it may contain syntax errors, and its results are unknown. Treat it as a draft until `./run.sh` has been run and the results below are confirmed.

## Files

- `where_v2.pvl`: the protocol (Alice, Bob, and the oracles that break X25519 or ML-KEM). Its header lists what is modelled and what is abstracted.
- `scenario_*.pv`: one attacker per file, each with its queries and expected results.
- `run.sh`: runs every scenario (`proverif -lib where_v2 <scenario>`).

## Scenarios and expected results

| Scenario | Attacker | Expected |
|---|---|---|
| `scenario_pq_with_invite` | breaks X25519 in real time, holds the invite | Bob's SK secret; matching Safety Numbers imply the same SK, unknown to the attacker |
| `scenario_kem_broken` | breaks ML-KEM | both sides' SK secret; injective agreement on keys, transcript and SK |
| `scenario_both_broken_invite_secret` | breaks both, invite not leaked | Bob's SK secret (the version 1 argument) |
| `scenario_sanity_all_broken` | breaks both, holds the invite | attack found: shows the model is not vacuous |

A `RESULT ... is true` line means the property holds. For the sanity query and the reachability query in `scenario_kem_broken`, `is false` is the expected result.

## Running

ProVerif 2.05 or later must be on `PATH`. Build it from source (it needs OCaml) or install it with `opam install proverif`.

```bash
./formal/proverif/run.sh
```
