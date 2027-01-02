# ProVerif model of the version 2 bootstrap

A symbolic model of the proposed hybrid X25519 + ML-KEM-768 bootstrap ([spec §4.5](../../docs/e2ee-location-sync.md#45-hybrid-post-quantum-bootstrap-protocol-version-2--proposed)). It checks the claims of [§4.5.8](../../docs/e2ee-location-sync.md#458-security-claims-assumptions-and-invariants) and [§4.5.9](../../docs/e2ee-location-sync.md#459-telling-a-scanner-that-the-invite-is-closed).

**Status:** `run.sh` passes with ProVerif 2.05: 12 matrix cells, 16 ephemeral-leak cells, one negative control and one scenario for a leak of `EK_A.pub` alone, every query at its expected result. `run.sh` also fails if ProVerif exits non-zero.

## Files

- `where_v2.pvl`: the protocol (Alice, Bob, and the oracles that break X25519 or ML-KEM). Its header lists what is modelled and what is abstracted.
- `matrix.pv.in`: one cell of the threat matrix, with placeholders for the attacker's powers. `run.sh` fills them in.
- `ephemeral.pv.in`: one cell of the ephemeral-leak scenarios (secret key material leaked during or after the handshake). `run.sh` lists the cells and fills them in.
- `scenario_sanity_no_commit_check.pv`: the negative control.
- `scenario_ek_leak.pv`: `EK_A.pub` leaks on its own, after pairing, with both primitives broken.
- `run.sh`: runs every cell and the control, compares each query's result with its expected value, and exits non-zero on any difference (including "cannot be proved").

## The matrix

Three invite states times four primitive states. The attacker always controls the server channel.

| Invite state | Attacker |
|---|---|
| secret (`leak=0`) | sees only server traffic |
| disclosed (`leak=1`) | also reads the invite, but Bob scans the real one |
| replaced (`tamper=1`) | also replaces the invite Bob scans (implies disclosed) |

Each of X25519 and ML-KEM-768 is intact or broken by an oracle that returns the secret for any public value the attacker supplies.

| Query | Meaning | Expected |
|---|---|---|
| `secretB` | Bob's secret stays secret | true, except invite replaced, or disclosed with both broken |
| `secretA` | Alice's secret stays secret | true only while the invite is secret (a holder can pair as Bob, §4.5.6) |
| `agree` | matching Safety Numbers imply the same SK | true in all 12 cells |
| `ssec` | the SK of such a pairing is unknown to the attacker | true, except invite disclosed or replaced with both broken |
| `reach` | such a pairing exists | false (reachable), in all cells: the queries above are not vacuous |
| `inviteKey` | the attacker never learns `EK_A.pub` | true only while the invite is secret, even with both primitives broken |
| `inj` | each Alice acceptance has one Bob session, same keys, transcript and SK | true only while the invite is secret. Where it is false the plain correspondence fails too (ProVerif prints an extra "even event" line), so the result says nothing about injectivity there |
| `inviteDS` | the attacker never learns `discovery_secret` | true only while the invite is secret |
| `hash` | an Alice acceptance and a Bob session with the same X25519 keys have the same handshake hash | **false** when the invite is disclosed and X25519 is broken: the attack of spec §4.5.6, caught only by the Safety Number's transcript |
| `closed` | a scanner takes a closing notice (spec §4.5.9) only for an invite Alice closed | true, except invite replaced: the commitment Bob scanned is then the attacker's |
| `closedBy` | and the notice names the init she accepted, or none | true only while the invite is secret: a holder can reseal a real notice |
| `closedReach` | a scanner can take a notice | false (reachable), in all cells |

The model puts the discovery and offer tokens, the fingerprint of `EK_A.pub` (a worst case; it is only ever an input to deriving routing tokens), and a routing token derived from both fingerprints on the public channel. `inviteKey` and `inviteDS` therefore check that none of them reveals `EK_A.pub` or `discovery_secret`. They are close to regression guards for the model text, since symbolically nothing inverts a hash.

`secretB` and `secretA` are single names shared by every session, so a `true` result covers all sessions. A `false` result doesn't say which session leaked. `agree` (two sides that show the same number hold the same key) and `ssec` (that key is unknown to the attacker) together give the table row of spec §4.5.8: neither is enough alone. Dropping the handshake transcript from the Safety Number makes `agree` fail (spec §4.5.6).

## Negative control

`scenario_sanity_no_commit_check` (with `reach`, `agree`, and an attacker-knowledge query, so its `true` results aren't vacuous): Bob skips the check of `kem_ek` against the invite's commitment. An attacker holding the invite and breaking X25519 then learns Bob's SK (`secretB` leaks), but the Safety Numbers differ, so the attack is detectable (the `ssec` query still holds).

## A leak of `EK_A.pub` alone

`scenario_ek_leak`: the invite stays secret, but the attacker later learns `EK_A.pub` (Bob's ratchet state holds it until his first DH ratchet step, spec §8.2), and both primitives are broken. `discovery_secret` stays secret (`inviteDS`), so the rendezvous mailboxes stay unlinkable to that key, and so do both secrets (`secretB`, `secretA`), because `SK` takes `handshake_hash`, which takes `discovery_secret`. A pairing with matching Safety Numbers is still reachable, so the results are not vacuous. With the earlier design, where `discovery_secret` was a hash of `EK_A.pub` and `kem_ek`, all three fail.

## Leaks of secret ephemeral material

`ephemeral.pv.in` lets the secrets each side holds during the handshake leak: `EK_A.priv`, Alice's ML-KEM seed, `discovery_secret`, `EK_B.priv` (Bob keeps it as `localDhPriv` until his first ratchet step), Bob's encapsulation randomness `m`, and `EK_A.pub` alone. Each leak happens either during the handshake (a device compromised while the invite is open, so the attacker can still act) or only after it (material that should have been zeroed turns up later). `run.sh` runs 16 chosen cells and derives each expected result from what `SK` needs:

- `kem_ss`: from Alice's seed, from Bob's `m`, or by breaking ML-KEM;
- the X25519 output: from `EK_A.priv`, or from `EK_A.pub` together with `EK_B.priv` or a break of X25519;
- `discovery_secret`, the HKDF salt (and a transcript field).

Every cell also checks `closed`: none of these leaks lets anyone forge a closing notice. A leak of `close_secret` itself is not modelled; it would.

`SK` is known exactly when the attacker has all three. Alice's secret also goes to anyone who can pair as Bob during the handshake, that is, who then holds `discovery_secret` and `EK_A.pub`. The cells show that any one leaked private value leaves the session as safe as the other primitive is; that Alice's seed, or Bob's `m`, falls back to version 1; that Bob's bootstrap-window state (`EK_B.priv` and `EK_A.pub`) with ML-KEM broken, and both of Alice's private keys without `discovery_secret`, are still covered by the salt; and that Alice's whole pending invite gives `SK` away, which is expected.

## Limits

A symbolic model does not see entropy, guessing, hash truncation, or what the code logs. Those are assumptions (§4.5.8). It also omits the ratchet, mailboxes, `expires_at`, and Alice's trying each init in turn; see the header of `where_v2.pvl`.

## Running

ProVerif 2.05 or later must be on `PATH`: `opam install proverif`, or `nix build nixpkgs#proverif`.

```bash
./formal/proverif/run.sh
```

## Mutation coverage

For the closing notice, the harness catches dropping the scanner's check against `kem_commit`, deriving `close_secret` from `EK_A.priv` instead of drawing it at random, and revealing `close_secret` before the invite closes. It does **not** test the notice's AAD (not modelled).

The harness catches removing the transcript from the Safety Number, `kem_ct` from the transcript, `discovery_secret` from both the salt and the transcript (through `scenario_ek_leak` and two ephemeral cells), `kem_ek` from the commitment, the commitment check, the confirmation check, or either secret from `SK`, and deriving `discovery_secret` from `EK_A.pub` again. It does **not** catch dropping `discovery_secret` from only one of the salt and `handshake_hash`, or `handshake_hash` from `SK`'s `info` while the salt stays: either one alone keeps `SK` dependent on `discovery_secret`, and a symbolic model can't tell the salt's standard-model argument from the transcript's random-oracle one (spec §4.5.3 step 6). Nor does it catch dropping `handshake_hash` from the key confirmation, or `EK_A`, `EK_B`, `kem_ek` or `kem_commit` from the transcript, because the Safety Number carries the transcript and the queries only reach it there (`kem_commit` is also implied by `kem_ek`). Spec §4.5.3 step 5's claim that the key confirmation also takes the hash is a design choice that this model does not test, as is the binding of `expires_at` (not modelled).
