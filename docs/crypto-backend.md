# Crypto backend: decision record

**Status:** decided (October 2026). **Decision:** keep libsodium, through the
[ionspin multiplatform bindings](https://github.com/ionspin/kotlin-multiplatform-libsodium), pinned
to an exact version. Don't move to HACL\*-backed implementations (e.g. libcrux behind a C shim) for
now; revisit on the triggers below.

## What we use, and where it comes from

| Primitive | JVM / Android | iOS |
|---|---|---|
| X25519, ChaCha20-Poly1305 (IETF), SHA-256/512, CSPRNG | libsodium | libsodium |
| HMAC-SHA-256 | javax `Mac` | CommonCrypto `CCHmac` |
| HKDF-SHA-256 | common Kotlin (`Hkdf.kt`) over the platform HMAC | same |

All of it sits behind `expect`/`actual` in `CryptoPrimitives.kt`, so a backend change touches the
two `CryptoPrimitivesImpl.kt` files and nothing in the protocol.

| Pinned | Version | Where it's set |
|---|---|---|
| Bindings (`com.ionspin.kotlin:multiplatform-crypto-libsodium-bindings`) | 0.9.5, `strictly` | `gradle/libs.versions.toml` |
| libsodium on Android | 1.0.20, bundled in the bindings' AAR | follows the bindings |
| libsodium on iOS | statically linked by the bindings | follows the bindings |
| libsodium on desktop JVM (tests, CLI) | the system library (1.0.18 on CI's Ubuntu) | CI's `apt-get install libsodium-dev` |

`strictly` means a transitive dependency can't silently move the version: a conflict fails the
build instead. The desktop JVM isn't a shipped platform; it runs the tests and the CLI.

## How it's checked

- **Wycheproof** (`commonTest/resources/wycheproof`): every X25519, ChaCha20-Poly1305,
  HMAC-SHA-256 and HKDF-SHA-256 case runs in `CryptoPrimitivesVectorTest` on the JVM
  (`:shared:jvmTest`) and on the iOS simulator (`:shared:iosSimulatorArm64Test`, in `ios.yml`),
  covering both HMAC backends. `X25519LowOrderPointTest` runs Wycheproof's zero-shared-secret
  public keys through `dh()` and both handshake messages.
- **Fuzzing** (`docs/fuzzing.md`): every parser of attacker-controlled bytes, nightly.

The first Wycheproof run found that the bindings pass key and nonce buffers through unchecked: a
short ChaCha20-Poly1305 nonce was read past its end, and a long one was silently truncated. Our
callers always pass 12 bytes, but `aeadEncrypt`/`aeadDecrypt` now refuse anything else
(`requireAeadKeyAndNonce`). It also showed that the iOS HMAC would have thrown on an empty
message (Kotlin/Native's `addressOf(0)` on an empty array). Both bugs were in our glue code, not
in libsodium.

## Why not HACL\* / libcrux now

- **Verification doesn't reach the bindings.** HACL\* and libcrux prove the primitive arithmetic
  correct and constant-time. libsodium's arithmetic has a long, clean record for exactly the
  algorithms we use. Our real risk was the glue: argument sizes, empty buffers, and error
  mapping. A libcrux move replaces one third-party binding with a C/Rust shim of our own, built
  for four Android ABIs, three iOS targets and desktop, and reached through JNI and cinterop
  that we'd write and maintain ourselves. That's more unverified glue, not less.
- **No algorithm gap yet.** Everything the protocol uses today is in libsodium.
- **Cost.** We'd own the native build matrix, its toolchain updates, and reproducibility for
  F-Droid, all for a team of one.

## Known weaknesses of staying

- One maintainer for the bindings. A stalled release could block a Kotlin upgrade.
- Two HMAC backends per platform, alongside libsodium. Wycheproof covers both, but moving HMAC
  onto libsodium (`crypto_auth_hmacsha256_init`, which takes any key length, as HKDF salts
  need) would drop a backend. That's a reasonable follow-up.
- The desktop JVM's libsodium version comes from the OS, not from us.

## Revisit when

- we add post-quantum key agreement (e.g. hybrid X25519 + ML-KEM). That trigger has fired; see
  *Decision: ML-KEM for protocol version 2* below;
- the bindings go unmaintained, or block a Kotlin or AGP upgrade;
- a libsodium advisory affects a primitive we use and no bindings release follows promptly.

## Upgrading the bindings

Bump `libsodium` in the catalog, then run `:shared:jvmTest`, `:shared:iosSimulatorArm64Test`,
`:shared:fuzzCorpusTest` and `./compat-test.sh`. Note the bundled libsodium versions here (for
Android, `strings libsodium.so | grep '^1\.0\.'` on the AAR's `jni/` libraries).

## Decision: ML-KEM for protocol version 2

The trigger in *Revisit when* has fired: the proposed version 2 bootstrap (spec §4.5) needs
ML-KEM-768. **Decision: stay on libsodium, at 1.0.22 or later, and use its
`crypto_kem_mlkem768_*` functions.** Upstream libsodium 1.0.22 added them. Of these, version 2 uses
`crypto_kem_mlkem768_seed_keypair` (64-byte seed, `d` then `z`), `crypto_kem_mlkem768_enc_deterministic`
(32-byte seed, the `m` of FIPS 203), `crypto_kem_mlkem768_enc` and `crypto_kem_mlkem768_dec`. This is
the `(d, z)` and `m` shape the spec asks for (spec §4.5.7), it keeps the one native dependency, and
the primitive is shared with the rest of the crypto backend.

**Why.** The alternatives each add a second native build or second implementation: mlkem-native or
libcrux need their own JNI and cinterop across four Android ABIs, three iOS targets and desktop;
Bouncy Castle has no iOS, and CryptoKit needs a very recent OS; a pure-Kotlin version is
security-critical code we would own, with no constant-time guarantee on the JVM.

**How we get it.**
1. **The bindings.** The ionspin bindings do not wrap these functions: 0.9.5 predates libsodium
   1.0.22, and 0.9.6 (Nov 2026) bundles libsodium 1.0.22 with the ML-KEM symbols on the JVM
   (all four desktop libraries) and iOS (the `libsodium.a` in both klibs) but still 1.0.20, with none,
   on Android (all four ABIs in the AAR, checked on the published 0.9.6 artifacts). Its function list
   (`supported_bindings_list.md`) has no `kem` entries on any platform. No issue or pull request for
   ML-KEM exists upstream (searched). The first strategy is an upstream pull request
   adding them, written by a person: the project does not accept LLM-generated or LLM-assisted
   contributions.
2. **If that does not land in time.** We pin 0.9.6 and declare the four functions ourselves in a thin
   `expect`/`actual` layer (JNA on the JVM, cinterop on iOS) over the libsodium that 0.9.6 bundles.
   That works for the JVM and iOS as bundled; the iOS cinterop must still resolve against the static
   libsodium that ionspin's klib links, which is unverified. **Android is the gap:** the AAR's
   libsodium has no ML-KEM, so we would need a libsodium 1.0.22 or later built for the four Android
   ABIs ourselves (ionspin's `sodiumWrapper` scripts do this), or a later ionspin release that
   rebuilds it. If that is not practical, the fallback is mlkem-native, vendored as C source and built
   for each target ourselves.
3. **The Kotlin upgrade.** ionspin 0.9.6 targets Kotlin 2.4.21; we are on 2.1.20. Taking it means a
   Kotlin upgrade (and AGP, Compose, detekt and the other plugins that move with it), done as its own
   change before any ML-KEM code. The libsodium pin stays `strictly`.
4. **The libsodium that is loaded.** The desktop JVM and CI load the system libsodium (1.0.18 on CI's
   Ubuntu), which has no ML-KEM, even though the 0.9.6 JVM jar bundles 1.0.22. Whether the bindings
   prefer the bundled library is to be checked; tests that exercise ML-KEM need 1.0.22 or later to be
   the one loaded.

**Requirements** (any backend, including the fallback)
- JVM, Android (all four ABIs) and iOS (device and simulator), behind `expect`/`actual` like the
  rest of `CryptoPrimitives.kt`.
- Deterministic `KeyGen_internal(d, z)` and `Encaps_internal(ek, m)`, so the golden transcript can
  replay every party's randomness (spec §4.5.7). Production uses them too, a deliberate departure
  from FIPS 203's guidance, so a FIPS 140-validated module that exposes only the randomized
  interfaces does not qualify as specified.
- The FIPS 203 §7.2 encapsulation-key check (modulus check), which Bob must run on `kem_ek` (spec
  §4.5.3 step 2) and `Encaps_internal` does not do. libsodium's `crypto_kem_mlkem768_enc` and
  `_enc_deterministic` are to be checked for whether they perform it; if not, we do it ourselves.
- Passes the ML-KEM known-answer vectors (NIST ACVP) on each platform, in CI, as Wycheproof does for
  the other primitives, including the `d || z` seed order of `seed_keypair`.
- Constant-time decapsulation with implicit rejection, and a maintained upstream.
- Builds reproducibly for F-Droid with no Play Services.

**Parameter set.** libsodium offers ML-KEM-768 (and X-Wing), not 512 or 1024. The spec fixes
ML-KEM-768 (spec §13), so this fits. Moving to 1024 changes the spec first, because the golden
transcript follows it, and would mean a different backend.

**Not required of it.** The golden transcript needs only the deterministic functions above. If a
future backend cannot provide them, the transcript could take the ML-KEM outputs as recorded data
through a swappable KEM interface, with the ACVP vectors covering ML-KEM itself. That tests the
protocol logic but not a byte-for-byte replay, so it is a weaker vector and not the plan.
