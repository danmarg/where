# End-to-End Encrypted Location Sync — Design Document

**Status:** Implemented
**Authors:** Daniel Margolis
**Date:** 2026-05-24
**Protocol version:** 1. Normative examples: the golden transcript, vectors version 5 ([§11.1](#111-test-vectors-normative-examples)).
**Proposed:** protocol version 2, a hybrid X25519 + ML-KEM-768 bootstrap ([§4.5](#45-hybrid-post-quantum-bootstrap-protocol-version-2--proposed)). Not yet implemented; until it is, the golden transcript describes version 1 only.

---

## Table of Contents

1. [Background and Motivation](#1-background-and-motivation)
2. [Threat Model](#2-threat-model)
3. [Identity and Key Management — No PKI](#3-identity-and-key-management--no-pki)
4. [Key Exchange Flow](#4-key-exchange-flow)
5. [Ratchet Design for Streaming Location Data](#5-ratchet-design-for-streaming-location-data)
6. [Group Broadcasting — Per-Friend Keys](#6-group-broadcasting--per-friend-keys)
7. [Server's Role and Obliviousness](#7-servers-role-and-obliviousness)
8. [Concrete Protocol Recommendation](#8-concrete-protocol-recommendation)
9. [Wire Format](#9-wire-format)
10. [Server Changes](#10-server-changes)
11. [Cryptographic Primitives Summary](#11-cryptographic-primitives-summary)
12. [Comparison with Signal Protocol (libsignal)](#12-comparison-with-signal-protocol-libsignal)
13. [Open Questions and Future Work](#13-open-questions-and-future-work)

---

## 1. Background and Motivation

### 1.1 Motivation: Unencrypted Baseline

Without E2EE, each client connects to a Ktor server. When a client sends a location update, the server fans out the full user-location map to all connected clients. Each client filters the received list to show only users in its local friends list.

**What the server learns without E2EE:**
- The precise GPS coordinates of every connected user at all times.
- Who is connected and when (presence).
- The frequency of movement (indirectly, from update cadence).
- The full social graph: the server observes exactly which users are sharing with whom.

The goal of this protocol is to make the server cryptographically unable to read location payloads and unable to reconstruct the social graph, even if it is fully compromised.

### 1.2 Scope

This document covers:
- Key establishment between peers with no central identity server
- A ratchet-based forward secrecy scheme adapted for continuous one-way location broadcasting
- Group fan-out (one sender, N recipients)
- The resulting wire format and server changes

This document does **not** cover:
- Post-quantum security of the DH ratchet itself (post-compromise security against a quantum or ECC-breaking adversary; see §13). Post-quantum *confidentiality* of a session is proposed for protocol version 2 (§4.5).

The following potential features are not planned and are out of scope of this project:
- Persistent user identities
- Multidevice support (i.e., allowing Alice to share her location with Bob from *n* devices without *n* separate pairings with Bob)
- Device backup/upgrade/transfer

This decision significantly simplifies the protocol (no persistent identities!) and the UX (no "which device am I sharing from?" or cross-device backup/transfer) while improving security, but it comes at a cost: if Alice loses or resets her phone, she must repair with Bob and Charlie. Similarly, if Bob deletes his connection with Alice while sharing with her, Alice sees only that Bob stopped sharing (§5.7.2) — the same signal as a pause — and then silence; should they wish to resume sharing, they will have to re-pair their phones.

An additional out-of-scope feature is cloud-to-device push-notification-based latency optimization. Two possible implementations exist for this:

1. Alice could notify the server when she is actively looking at Bob's location (i.e. her app is foregrounded), and the server could ping Bob's phone to update Bob's location.
2. Alice could notify the server when she is actively moving, and the server could ping Bob's phone to update Alice's location.

Option 2 is likely a pointless optimization, since at this point Alice's device has already spent the battery on GPS and cell radio; furthermore, the UX improvement is minimal unless Bob's app is in the foreground (in which case it can probably just afford to do rapid polling). 

Option 1 would probably yield significant battery improvements (by reducing the need for Bob to send high latency pings when moving except when Alice is actively using the app), but it requires fairly complex A->server->B communication that would link transient mailbox tokens with persistent long-term device identifiers (needed by push notification infra), creating a meaningful metadata leak.

---

## 2. Threat Model

### 2.1 Attacker Capabilities

| Attacker | Assumed Capabilities |
|---|---|
| Passive network attacker | Can observe all network packets (mitigated by TLS, included for defense-in-depth) |
| Compromised server | Has full access to the server process, memory, database, and all received ciphertext |
| Actively malicious server | Injects or replays messages |
| Honest-but-curious server | Reads all metadata and routing information but does not actively modify messages |
| Malicious friend | A user who was legitimately added as a friend but later turns adversarial |
| MITM during key exchange | Can intercept out-of-band key exchange if the channel is not authenticated |
| Metadata-analyzing server | A server (honest-but-curious or compromised) that performs timing, presence, and social-graph analysis on connection metadata without decrypting payloads |

### 2.1.1 Metadata Threat Model

Metadata leakage is a first-class concern for this protocol, not a footnote. The server learns social graph, presence, and update timing even without decrypting payloads:

- **Honest-but-curious server:** Social graph, presence, and timing leakage are observable limitations. Mitigations (inbox tokens, padding; see §7.4) reduce but do not eliminate this exposure. Timing-based movement inference is essentially unavoidable without cover traffic.
- **Compromised server:** Metadata is less important than ciphertext recovery, but timing analysis can still reveal movement patterns. Payload padding (§7.4) is a mandatory baseline; cover traffic is optional.
- **Passive network attacker:** TLS at the transport layer (§10.3) hides metadata from the network. The server still observes everything above.

**Kept frames.** A server can make clients re-PUT their kept frames (§5.4.6) whenever it likes, by changing its store generation. A re-PUT repeats a message the server has already seen, but it marks that message as the first of an epoch (or a `KeyExchangeInit`). An honest-but-curious server can largely infer this anyway, from a sender's posts moving to a new token.

**Retention.** What a later compromise of the server's store (a breach, a legal demand, a leaked credential) exposes is bounded by what it keeps (§10.2). Unread session frames are kept for `MAILBOX_RETENTION_SECONDS` (90 days), any other payload (a `KeyExchangeInit`, a version 2 `KemKeyOffer` or `InviteClosed` (§4.5), or anything unrecognized) for 7 days, and all are deleted once read; one dedup record per post (routing token, `msgId`, and an expiry that gives the post time) is kept for 7 days, read or not. So the lasting record of all traffic covers a week, and the 90 days only cover traffic nobody has read yet. Request logs carry neither tokens nor client IPs. A server observed live sees all of this regardless of retention.

For threat models that include a metadata-analyzing server, the mitigations in §7.4 are the appropriate countermeasures. This document uses "honest-but-curious server" to mean a server that does not forge or modify ciphertexts, but may perform unlimited metadata analysis.

---

### 2.2 What This Protocol Protects Against

- **Server compromise revealing historical locations.** *Forward secrecy (per-message):* deleting each message key `MK_n` immediately after use ensures that compromise of one key does not expose others. *Post-compromise security (per DH ratchet step):* the DH ratchet step refreshing the root key and symmetric chains limits how long a leaked chain key remains exploitable.
- **Passive eavesdropping.** All location payloads are encrypted with ephemeral symmetric keys derived from a per-friend ratchet. A passive observer with access to ciphertext learns nothing about coordinates.
- **Replay attacks.** Each message carries a monotonically increasing message number `msg_num` which is also authenticated (as AEAD additional data for the body, and encrypted within the header envelope). The recipient rejects any frame with a counter it has already seen within the same DH epoch. 

Across-epoch replay protection comes from header-key rotation: the recipient retains only the current and next receive header keys, so a replayed frame from a retired epoch fails header decryption (`tryDecryptHeader`) and is discarded before any ratchet logic runs. See §8.3.1(6).
- **Ciphertext forgery.** ChaCha20-Poly1305 authentication tags cover both the ciphertext and associated data. Metadata (DH public key and sequence number) is sealed within an encrypted envelope, preventing a malicious server from reading or correlating them across token rotations.
- **Ratchet hijacking.** All messages are AEAD-encrypted under keys derived from the current session root key and symmetric chains. An attacker without session state or header keys cannot forge or inject valid messages.
- **Key mismatch at bootstrap.** The `key_confirmation` field in `KeyExchangeInit` (§4.2) detects corruption or bit-flips in `EK_B.pub` in transit — Alice recomputes the MAC and rejects on mismatch. It does NOT authenticate the origin of the QR code or defeat an active MITM who can intercept and substitute the initial ephemeral key material; trust establishment relies on TOFU + Safety Number verification (§3.4). It is also NOT the primary defense against an attacker substituting `EK_B.pub` with a low-order curve point (which would coerce `SK` to a known constant): defense against that class lives at the X25519 layer — see §4.3 *Public-Key Validation*.

To ensure robustness against network failures, the protocol employs **Server-side Idempotency** and **Client-side Write Ahead Logging (WAL)**:
- **Unique Message IDs:** Every message (encrypted frame or handshake) includes a unique `msg_id` (derived from the ciphertext or public key).
- **Idempotent POST:** Clients use `PUT /inbox/{token}/{msgId}` to post messages. The server tracks received IDs and treats duplicate attempts for the same `msgId` as a no-op success.
- **Outbox WAL:** Clients durably persist outgoing messages in a per-friend **outbox** before any network attempt. Messages are only removed from the outbox after the server returns a success code (a transition message or `KeyExchangeInit` is kept past that, §5.4.6). This allows for reliable recovery and retry after app crashes or network timeouts.

### 2.3 What This Protocol Does NOT Protect Against

- **Traffic analysis.** The server sees packet timing, packet sizes, and connection metadata regardless of payload encryption. For a location app, timing is nearly as sensitive as content: update intervals increasing from 30 seconds (moving) to 5 minutes (stationary) reveal movement state; silence reveals offline/stopped status; synchronized update timing across multiple users suggests co-location. A metadata-analyzing server can infer movement patterns from timing alone, independent of content. The 5-minute bucket already has multiple causes bucketed together indistinguishably (stationary, manually paused, and - since the sender throttles sends to a friend whose client hasn't sent anything back in 5 minutes, to avoid wasting radio/battery on updates nobody is reading - now also "friend unresponsive"); adding another cause to an already-ambiguous bucket doesn't hand an observer new distinguishing power. Per-token cadence itself (which friend's traffic slowed) is already fully visible regardless of this feature, via the existing IP-correlation caveat below and via manual per-friend pause, which already produces the identical observable pattern. Mitigations (cover traffic, padding) are discussed in §7.4; they add overhead and battery cost and are not a panacea. This is elevated here as a top-level limitation for threat models that include a compromised or curious server or persistent passive network attacker.
- **Initial TOFU impersonation.** The first key exchange (§4) uses an ephemeral key delivered out-of-band (QR or link). If an attacker intercepts or replaces Alice's QR before Bob scans it, Bob will establish a session with the attacker rather than Alice. The `key_confirmation` in `KeyExchangeInit` (§4.2) ensures Bob derived the correct `SK` from the `EK_A.pub` he scanned, but it does not authenticate Alice's QR as originating from Alice rather than an attacker who substituted a different key. Safety number verification (§3.4) is the primary mitigation for this residual TOFU risk.
- **A malicious friend.** If Bob is Alice's friend, Bob receives Alice's plaintext location after decryption on his device. Bob can log it, forward it, or otherwise misuse it. The protocol provides no cryptographic protection against a legitimate-but-adversarial recipient.
- **Device seizure or compromise.** If an attacker has physical access to Alice's device, they can read decrypted locations from memory or reconstruct keys from the device's persistent state. This is a device-security problem, not a protocol problem.
- **Metadata about the social graph.** The server never sees user IDs or UUIDs — routing tokens are opaque and pseudorandom. However, the server observes which IP addresses `POST` to and `GET` from each token. If Alice's IP consistently posts to token T and Bob's IP consistently polls T, the server (or a passive network attacker) can infer they share a friendship, even without decrypting any payload. See §7 for partial mitigations (constant-rate polling, dummy tokens).
- **Compromised backups revealing future epochs.** Because the current implementation persists the active ratchet private key (`localDhPriv`) to ensure session stability across app restarts (§5.5), an attacker who recovers a device backup gains access to the current `localDhPriv` and header keys. They can decrypt headers of future messages to observe the peer's new DH public keys, and use `localDhPriv` to advance the root key through each subsequent peer DH epoch — tracking all future message keys until the compromised device generates a fresh DH keypair and the peer ratchets against it. In practice, the exposure window is bounded by the peer's message cadence: the ratchet self-heals after the next complete DH exchange (roughly one location-update interval if both parties are active), but stalls if the peer is offline. Historical messages remain protected by forward secrecy: deleted chain keys cannot be recovered from the backup snapshot. See §5.6 for a detailed analysis of compromise consequences and self-healing (PCS). As mitigation, the `localDhPriv` key is excluded from cloud backups (see §5.5).
- **Map tile server leakage.** When a recipient views a friend's location on a map, the map provider (e.g., Google Maps, Apple Maps, Mapbox) may infer the friend's location from which tiles the recipient's device requests. This can be mitigated at the application layer via tile pre-fetching or caching, but is outside the scope of this protocol.
- **Denial of service / message withholding.** This protocol does not protect against a server that drops or delays messages. From the receiver's perspective, a server withholding new updates is indistinguishable from the sender going offline or staying stationary. The authenticated `ts` field in every message means the receiver can always display an honest "last seen at X" timestamp; no fabricated location or timestamp is possible. The one edge case is a `stationary` flag (§5.7.1): if a server happens to withhold all messages after a stationary update, the receiver's UI may display "here since X" indefinitely — but this is indistinguishable from the sender genuinely remaining stationary, and the timestamp is still authentic.
- **Adversaries who can break X25519.** In protocol version 1, every DH operation uses X25519 (256-bit elliptic curve), which a cryptographically relevant quantum computer running Shor's algorithm would break. The NSA's December 2026 advisory urges an immediate move to post-quantum key establishment. Some cryptographers read it as a sign that 256-bit curves may also be weakened classically (for example, Filippo Valsorda's analysis at words.filippo.io/nsa-advisory); the advisory itself does not say so. Traffic recorded today could then be decrypted later ("harvest now, decrypt later"). Version 1 limits this by design: `EK_A.pub` never passes through the server (§4.2), and every later DH public key travels inside an encrypted header. So a party who saw only server or network traffic cannot compute `SK`, even with the ability to break X25519. Anyone who also saw the invite (a shared URL, §4.3, or a photographed QR) can, and from `SK` can read the whole session. Protocol version 2 (§4.5) removes that exposure by making `SK` a hybrid of X25519 and ML-KEM-768. It does not make the ratchet's post-compromise security post-quantum (§13).

---

## 3. Identity and Key Management — Session as Identity

### 3.1 The Model: No Long-Term Keys, No PKI

This protocol uses **no long-term identity keys**. There is no `IK`, no `SigIK`, and no central registry. Identity is scoped entirely to a single friendship session, anchored by the ephemeral keys exchanged at bootstrap.

This design decision is dependent upon the device management policy (§3.3): when a device is lost or the app is reinstalled, all contacts must be manually re-added. Dropping long-term keys eliminates the exposure of a stable device identifier to the server (§4.4), risking social graph leakage, and considerably simplifies the protocol.

Each friendship session is identified by the pair `(EK_A.pub, EK_B.pub)` — the initial bootstrap ephemeral public keys from Alice and Bob respectively. These keys are used to derive the Safety Number (§3.4) and session fingerprints (§8.3); once paired, the session keeps only those derived values, not the keys (§5.5). The session's root key `SK` is derived from a single X25519 operation over these keys. Alice's private key `EK_A.priv` is deleted immediately after derivation. Bob's private key `EK_B.priv` is **not** deleted at this point — it is copied into `localDhPriv` and persists until Bob completes his first DH ratchet step (see §4.4 and §5.5).

### 3.2 Naming and Local Aliases

To avoid requiring users to manage session keys in the UI, the protocol implements local aliases:

1. **Invite Payload:** An invite contains `{ek_pub, suggested_name: "Alice", discovery_secret}` (§4.2). Alice's suggested name is pre-filled in Bob's naming dialog.
2. **KeyExchangeInit:** Bob includes his own `suggested_name` encrypted under `K_name` (derived from `SK`) when responding to Alice's QR. Alice decrypts it after verifying `key_confirmation` and pre-fills her naming dialog.
3. **Local Import:** The receiving party sees the other's suggested name but may rename it locally before confirming.
4. **Local Storage:** The name is a purely local alias. It is never sent to the server in plaintext. *It's important to note that these names are merely human-friendly aliases*; they are not globally unique or authoritative in any way.

This mechanism allows sides to asign human-readable names to each other at the time of first exchange, with no extra protocol round-trips.

### 3.3 Device Management

1. **One Primary Device per Person:** Sessions are scoped to a single primary device (typically a phone).
2. **Lost Device / Device Replacement:** When a user gets a new phone or loses their device, they re-pair with each friend, generating a new ephemeral key pair per new invite. This is a manual "session reset":
   - The user reinstalls the app and re-adds all contacts via new invite links.
   - Each new pairing produces a new Safety Number.
3. **No Cloud Backup:** Encrypted cloud backup of session state is explicitly excluded, as it introduces a third-party trust dependency.

### 3.4 Trust Establishment and Safety Numbers

This protocol uses **Trust-on-First-Use (TOFU)** with local session pinning.

**Safety Numbers:** Two users can optionally verify their connection by comparing a safety number fingerprint.
- **Calculation:** `HKDF-SHA-256(ikm=SHA-256(lower_EK.pub || higher_EK.pub), salt=null, info="Where-v1-SafetyNumber", length=60)`, where lower and higher are by unsigned bytewise lexicographic order of the 32-byte keys.
- **Rendering (`formatSafetyNumber`):** Split the 60 bytes into 12 consecutive 5-byte chunks. Interpret each chunk as a 40-bit big-endian unsigned integer, take the value modulo 100,000, and zero-pad to 5 decimal digits. Display as 3 lines of 4 space-separated groups (e.g. `"12345 67890 11111 22222"`). This encoding gives each group ~17 bits of entropy (log₂(100,000) ≈ 16.6 bits), for a total of ~199 bits across 12 groups.
- This is **session-scoped**: the Safety Number is unique to the specific pairing event, not to a device. Every re-pairing after a device reset produces a new Safety Number.
- **Storage:** Each side computes `SHA-256(lower_EK.pub || higher_EK.pub)` once at pairing and keeps it as `safety_number_ikm` (§8.2), recomputing the number from it whenever it is shown. The two public keys are not kept (§5.5).
- **Protocol version 2** (proposed, §4.5) also covers the whole handshake transcript, ML-KEM exchange included: `safety_number_ikm = SHA-256(lower_EK.pub || higher_EK.pub || handshake_hash)`, `info = "Where-v2-SafetyNumber"` (§4.5.3 step 8). It is stored the same way, as `safety_number_ikm`; `handshake_hash` is not kept. The version 1 Safety Number is derived solely from the two bootstrap public keys.

**What safety-number verification covers:** In version 1 the safety number is derived solely from the two bootstrap public keys `EK_A.pub` and `EK_B.pub` (version 2 adds the handshake transcript, §4.5.3 step 8). It authenticates the key material only — it does NOT cover the `suggested_name` pre-fill. An attacker who tampers the invite's suggested name while leaving `ek_pub` intact will pass safety-number verification; the name is merely a user-confirmed pre-fill (§3.2) with no cryptographic standing.

**Risk:** If the invite link (Option B, §4.3) is intercepted over an unauthenticated channel (e.g., SMS), an attacker can substitute their own key. Fingerprint verification is the primary countermeasure.

---

## 4. Key Exchange Flow

### 4.1 Prerequisites

Each exchange requires only one ephemeral X25519 key pair per side, generated fresh per invite (protocol version 2 adds one ML-KEM-768 key pair on Alice's side, §4.5):
- **Alice:** Generates a fresh ephemeral key pair `EK_A` when displaying a QR/link. No persistent key material required.
- **Bob:** Generates a fresh ephemeral key pair `EK_B` when scanning Alice's QR.

Alice's private key `EK_A.priv` is deleted immediately after `SK` is computed and verified. Bob's private key `EK_B.priv` is retained as `localDhPriv` until his first DH ratchet step completes (see §4.4 and §5.5).

### 4.2 Option A: In-Person QR Code Exchange (Recommended)

**Setup:**

Alice opens "Add Friend" and generates a fresh ephemeral key pair `EK_A` and a fresh random 32-byte `discovery_secret` (a version 2 invite also carries a commitment to Alice's ML-KEM key, §4.5.2). She displays a QR code encoding:
```
{
  "protocol_version":  1,
  "ek_pub":            base64(Alice.EK_A.pub),  // X25519 ephemeral public key (32 bytes)
  "suggested_name":    "Alice",
  "discovery_secret":  base64(random_32_bytes), // fresh per QR; HKDF IKM for discovery token
  "expires_at":        1798761600               // OPTIONAL: Unix seconds; see below
}
```

No long-term keys, no signatures. The QR is intentionally minimal.

**`expires_at` (optional; required in protocol version 2, §4.5.2).** Alice sets this to her creation time plus 48 hours. It lets a scanner say "this invite has expired" instead of silently posting a `KeyExchangeInit` that Alice may no longer be listening for. Rules:

- **Unit and type:** a JSON integer, Unix epoch seconds. Any other type makes the payload malformed.
- **Missing means no expiry.** Payloads from clients that predate the field omit it and MUST keep working; a scanner MUST NOT reject them as expired.
- **Unknown fields are ignored.** Clients that predate `expires_at` ignore it, so the field is backward compatible in both directions and does not change `protocol_version`.
- **Scanner check:** Bob rejects the invite if `now > expires_at + 300` s. The 300 s grace absorbs clock skew between the two devices.
- **Inviter retention:** Alice MUST NOT drop the invite, or its private key, before `expires_at + 600` s by her own clock (twice the grace), so an invite a scanner still accepts is never one Alice has already dropped, even when the scanner's clock lags hers by up to 300 s. The exceptions are a successful pairing, which consumes the invite (§4.2, discovery window), an explicit cancel, and an implementation's cap on outstanding invites, which evicts the oldest. Alice MAY keep an invite longer. When the invite was shared does not matter: a shared link carries the same `expires_at` as the QR.
- **Not a security control.** In version 1 the field is unauthenticated and does not enter any key derivation or the discovery token (version 2 binds it into the handshake transcript, §4.5.3 step 5). Anyone who can alter the QR can already substitute `ek_pub` (the TOFU risk in §2.1), so tampering with `expires_at` adds nothing. Treat it as UX metadata.

Note the asymmetry: Alice's `suggested_name` above is sent in the clear, because the QR itself is the out-of-band channel (§2.1, MITM row) — there is no `SK` yet to encrypt it under. Bob's reciprocal suggested name, sent later in `KeyExchangeInit` over the (untrusted, server-relayed) discovery mailbox, is instead AEAD-encrypted as `encrypted_name` under a key derived from `SK` (§4.4, §9.3) rather than sent as plaintext.

**Discovery Token (Pre-Session Rendezvous):**

After Alice generates her QR, she derives the discovery token from `discovery_secret`:

```
discovery_token_A = HKDF-SHA-256(IKM  = Alice.discovery_secret,   // 32-byte random secret
                                 salt = 0x00...00,                // 32 zero bytes
                                 info = "Where-v1-Discovery")[0:16]
```

Using a random secret (rather than `EK_A.pub`) as HKDF IKM ensures that only someone who received the QR out-of-band can compute `discovery_token_A`. A network observer who later sees `EK_B.pub` in Bob's `KeyExchangeInit` message cannot retroactively map it to the discovery-phase mailbox. This holds in protocol version 2 too: there `discovery_secret` stays random, and a separate field commits to Alice's ML-KEM key (§4.5.2). In particular, `EK_A.pub`, which Bob's ratchet state holds until his first DH ratchet step (§8.2), does not give the discovery mailbox. Both values still MUST NOT be logged, sent to the server or shown raw (§4.5.8, I1).

- Alice begins polling `GET /inbox/{hex(discovery_token_A)}` immediately.
- Bob derives the same `discovery_token_A` from the scanned `discovery_secret` and POSTs his `KeyExchangeInit` there.
- **Invites are single-use.** The first `KeyExchangeInit` that passes key confirmation establishes the session, and Alice then deletes the invite and its private key (#186). Inits that fail key confirmation are discarded and leave the invite pending. Any later init for the same invite finds no invite and is ignored; that scanner stays "Pending" and must scan a fresh invite (in version 2, Alice's closing notice tells them so, §4.5.9).
- The discovery window closes at the first successful pairing, when the invite expires (see **Inviter retention** above), or when Alice explicitly cancels it, whichever comes first. Closing the Add Friend UI does NOT close the window: a scanner's `KeyExchangeInit` can arrive after the UI is gone, and discarding the invite then would silently drop it, leaving the scanner "Pending" forever. The discovery token MUST be discarded when the window closes.
- **Security note:** The server can always deny service: it can withhold or drop any `KeyExchangeInit` (§2.3), leaving that scanner "Pending". It cannot pair with Alice or intercept an invite. A valid init needs key confirmation under `SK = X25519(EK_B, EK_A.pub)` (in version 2, the hybrid `SK` of §4.5.3), and `EK_A.pub` travels only in the QR code or pairing URL, never through the server (the discovery token is derived from `discovery_secret`, not from `EK_A.pub`). Only a party who has seen the QR or URL can produce an init Alice accepts. Because invites are single-use, such a party racing the intended scanner could pair first, and the intended scanner would stay "Pending"; that is a leak of the out-of-band channel, covered by TOFU and Safety Number verification (§2.1).

### 4.3 Option B: Out-of-Band (URI / Manual)

For situations where QR scanning is impossible (e.g., remote setup over a secure chat), Alice can encode the setup payload as a string URL.

**Format:**
The payload is identical to the QR content defined in §4.2, including the optional `expires_at`. Alice shares this setup payload via a secure out-of-band channel, typically encoded into a URL. The application supports various URL formats for sharing, including:

- **Custom URI Scheme:** `where://invite?q=<encoded-payload>`
- **Web Link (App Linking):** A dedicated website URL that can trigger app linking (e.g., `https://where.af0.net/invite#<encoded-payload>`).

The `<encoded-payload>` is a URL-safe Base64 representation of the JSON setup payload. Bob clicks the link or manually imports the URL, and the process continues exactly as it would for a QR scan (polling the discovery mailbox).

(The use of a web URL is a small security compromise (see §4.5.8, I2, for what the fallback page must satisfy): if a recipient does not have the application installed, or if deep linking fails for some reason, the URL can leak the session initialization parameters to a compromised or malicious web server. It is, however, a great user convenience: the "fallback" web destination can be used to instruct users on how to install the app.)

### 4.4 Key Agreement (Universal)

Regardless of the discovery mechanism used (QR or URI), Bob generates a fresh ephemeral key pair `EK_B` and computes:

```
SK = X25519(Bob.EK_B.priv, Alice.EK_A.pub)
   = X25519(Alice.EK_A.priv, Bob.EK_B.pub)   // Alice computes identically

// Session fingerprints (session-scoped, not device-scoped)
alice_fp = SHA-256(EK_A.pub)   // 32 bytes
bob_fp   = SHA-256(EK_B.pub)   // 32 bytes

// Safety Number (for out-of-band verification)
safety_number_bytes = HKDF-SHA-256(ikm=SHA-256(lower_EK.pub || higher_EK.pub), salt=null, info="Where-v1-SafetyNumber", length=60)
safety_number = formatSafetyNumber(safety_number_bytes)  // encoding defined in §3.4
```

**Key Confirmation:**

Bob MUST include a key confirmation MAC in his `KeyExchangeInit` to prove he derived the same `SK` as Alice. Without this, a bit-flip or substitution of `EK_B.pub` in transit would cause Alice to compute an incorrect `SK` and stream location data into a void, with neither party detecting the mismatch.

```
K_confirm = HKDF-SHA-256(ikm=SK, salt=null, info="Where-v1-ConfirmKey", length=32)

key_confirmation = HMAC-SHA-256(key  = K_confirm,
                                data = "Where-v1-Confirm" || EK_A.pub || EK_B.pub)
```

**Public-Key Validation.** All X25519 operations in this protocol (the `SK` derivation above and every DH ratchet step in §8.3) MUST reject low-order or otherwise invalid public keys. An attacker who substitutes a low-order point for `EK_B.pub` (or for a later ratchet `dh_pub`) could otherwise coerce the X25519 output to a known constant (typically all-zero), compromising forward secrecy and enabling key confirmation to pass under attacker-known inputs.

The reference implementation relies on libsodium's `crypto_scalarmult_curve25519`, which returns an error for all 7 canonical low-order points listed in its blacklist (`0`, `1`, the two cofactor-order generators from cr.yp.to/ecdh.html, and `p-1`, `p`, `p+1`). Our `dh()` wrapper turns that error into an `AuthenticationException`, and `requireNonZeroSharedSecret` rejects the low-order inputs libsodium doesn't refuse, so `KeyExchange` and `Session` surface either as a session-creation or message-decryption failure. The regression guard lives in `shared/.../e2ee/X25519LowOrderPointTest.kt`, which also runs every Wycheproof public key whose shared secret is zero (non-canonical encodings included).

Implementations using a different X25519 library MUST add an equivalent check: either reject the input against the published low-order point list (RFC 7748 §6.1) or verify in constant time that the X25519 output is not all-zero.

Both parties initialize their Double Ratchet state (§8.2) seeded with a root key derived from `SK`. Alice and Bob expand `SK` over 192 bytes to obtain initial chain keys, the starting root key, and the initial header keys:

```
(chain_key_0 || chain_key_1 || root_key_0 || header_key_0 || header_key_1 || next_header_key) = HKDF-SHA-256(
    ikm  = SK,
    salt = null,
    info = "Where-v1-KeyExchange",
    length = 192
)
// Split as: [0:32] = chain_key_0, [32:64] = chain_key_1, [64:96] = root_key_0, [96:128] = header_key_0, [128:160] = header_key_1, [160:192] = next_header_key.
```

- **Alice:** Uses `send_chain = chain_key_0`, `recv_chain = chain_key_1`, `send_header_key = header_key_0`, `recv_header_key = header_key_1`.
- **Bob:** Uses `send_chain = chain_key_1`, `recv_chain = chain_key_0`, `send_header_key = header_key_1`, `recv_header_key = header_key_0`.
- **Root Key:** Both start with `root_key = root_key_0`.
- **`next_header_key`** (bytes [160:192]) is shared by both parties as the seed for the first DH-ratchet receive header key.

**Header-key schedule across DH ratchet steps:**

After Alice's eager ratchet (§4.4 step 10), Alice promotes `next_header_key` to her `send_header_key` for Epoch 1, retaining `header_key_1` as her receive key for Bob's Epoch 0 messages. Her new `next_header_key` comes from the KDF_RK send step of the eager ratchet.

On each subsequent `KDF_RK` (DH ratchet step), two sub-steps are performed — one for the receive direction, one for the send direction — each producing a `new_header_key`. The schedule is:
- `recv_header_key` ← old `next_header_key` (the previous next becomes the current receive key)
- `send_header_key` ← `new_header_key` from the **recv** KDF_RK sub-step
- `next_header_key` ← `new_header_key` from the **send** KDF_RK sub-step

This means a receiver always holds exactly two receive header keys at any time (`recv_header_key` and `next_header_key`), enabling decryption of both current-epoch and one-step-ahead new-epoch headers without retaining any retired keys.

Initial routing tokens are also derived from `SK`:

```
T_AB_0 = HKDF-SHA-256(ikm=SK, salt=null, info="Where-v1-RoutingToken" || alice_fp || bob_fp, length=16)
T_BA_0 = HKDF-SHA-256(ikm=SK, salt=null, info="Where-v1-RoutingToken" || bob_fp || alice_fp, length=16)
```

To prevent leaking Bob's suggested name to the server, Bob encrypts it under a one-shot key derived from `SK`:
```
K_name = HKDF-SHA-256(
    ikm  = SK,
    salt = null,
    info = "Where-v1-SuggestedName",
    length = 32
)
```
```
name_nonce        = random_bytes(12)
name_ct           = ChaCha20-Poly1305-Encrypt(
                        key       = K_name,
                        nonce     = name_nonce,
                        plaintext = UTF-8(suggested_name),   // <= 64 bytes recommended
                        aad       = EK_A.pub || EK_B.pub     // binds ciphertext to this session
                    )
encrypted_name    = name_nonce || name_ct
```

Bob transmits:
```json
{
  "v": 1,
  "type":             "KeyExchangeInit",
  "ek_pub":           "<base64, Bob's X25519 ephemeral public key>",
  "encrypted_name":   "<base64, 12-byte nonce || ChaCha20-Poly1305 ciphertext>",
  "key_confirmation": "<base64, key_confirmation>"
}
```

Bob POSTs this to `POST /inbox/{hex(discovery_token_A)}`.

**Alice's processing:**

Alice receives the `KeyExchangeInit` and:

1. Derives `SK = X25519(Alice.EK_A.priv, Bob.EK_B.pub)`.
2. Recomputes the expected `key_confirmation`.
3. **Aborts and discards** if the MAC does not match — this indicates `EK_B.pub` was corrupted or substituted in transit.
4. Derives `K_name = HKDF-SHA-256(ikm=SK, salt=null, info="Where-v1-SuggestedName", length=32)`.
5. Decrypts `encrypted_name` using `ChaCha20-Poly1305-Decrypt` with key `K_name`, nonce `name_nonce` (the first 12 bytes), ciphertext `name_ct` (the remaining bytes), and AAD `EK_A.pub || EK_B.pub`. If decryption fails, Alice **MUST abort and discard** the session.
6. Derives `alice_fp`, `bob_fp`, `T_AB_0`, `T_BA_0` using the same formulas above.
7. **Deletes `EK_A.priv` immediately.**
9. Prompts user to name Bob (pre-filled with the decrypted `suggested_name` from `KeyExchangeInit`).
10. **Eager Ratchet (Deadlock Breaker):** To prevent the session from being stuck in the initial symmetric chain (Epoch 0), Alice immediately generates a new DH keypair (`A1`) and performs one DH ratchet step using `EK_B.pub` before returning the session. This ensures her very first location message is sent in Epoch 1. When Bob receives this message, he will observe the new `A1` and perform his own DH ratchet step, completing the transition to a fully ratcheted state. This eager approach is a deliberate deadlock breaker; while a Keepalive mechanism (§5.3) provides an alternative path for rotation, the implementation chooses this eager transition to ensure post-compromise security from the first message.
11. Stores the session.

Bob **does not delete `EK_B.priv` immediately** after posting the `KeyExchangeInit`. Instead, it is copied into `localDhPriv` in the session state — Bob needs it to perform his first DH ratchet step when he receives Alice's eager-ratchet message (§4.4 step 10). The original `EK_B.priv` buffer is zeroed after the copy. `localDhPriv` is deleted (zeroed) after Bob completes that first ratchet step.

### 4.5 Hybrid Post-Quantum Bootstrap (Protocol Version 2) — Proposed

**Status:** proposed, not implemented. Everything else in this document describes protocol version 1, and version 2 changes only what this section says.

#### 4.5.1 Goal and Threat

Version 2 makes the bootstrap secret `SK` a hybrid of X25519 and ML-KEM-768 (FIPS 203). Everything in the session derives from `SK`: the key confirmation, Bob's encrypted name, the initial chains, header keys and routing tokens, and through the root key every later epoch. So a session's confidentiality then holds if **either** X25519 **or** ML-KEM-768 holds. The target is a passive adversary who records server or network traffic now, and who may also hold the invite, and later becomes able to break X25519, by a quantum computer or a classical attack on 256-bit curves (§2.3). If ML-KEM-768 is broken instead, the session keeps exactly version 1's security.

Version 1 already resists such an adversary while the invite stays secret, because `EK_A.pub` never passes through the server (§4.2). Version 2 removes that dependence on the invite's secrecy. That matters most for invites shared as URLs (§4.3), which pass through messengers and, when deep linking fails, a web server.

The invite grows only by a 32-byte commitment. An ML-KEM-768 encapsulation key is 1,184 bytes, which would make the QR code dense and hard to scan. So Alice instead posts it to a mailbox derived from the invite, and the invite carries `kem_commit`, a hash that fixes the key. Bob fetches the key, checks it against the commitment, encapsulates to it, and sends the ciphertext in his `KeyExchangeInit`. Both sides then derive `SK` from both shared secrets. After that, version 2 runs exactly as version 1. The ratchet, session frames and all their rules are unchanged.

#### 4.5.2 Alice: Creating a Version 2 Invite

1. Alice generates `EK_A` as in §4.2, and an ML-KEM-768 key pair from a fresh 64-byte seed `(d, z)` (FIPS 203 `ML-KEM.KeyGen_internal`): `(kem_ek, kem_dk)`, where `kem_ek` is 1,184 bytes. She zeroes `kem_dk` at once: she keeps only the seed (step 6), and re-derives the key pair from it when she needs `kem_dk` (§4.5.4 step 4). `kem_ek` is public, so she may keep it for upload retries or re-derive it too.
2. **The invite commits to `kem_ek`.** `discovery_secret` stays 32 random bytes, as in version 1 (§4.2), and the discovery token is derived from it unchanged. The invite carries one more field:
   ```
   close_commit = SHA-256("Where-v2-CloseCommit" || close_secret)
   kem_commit   = SHA-256("Where-v2-KemCommit" || SHA-256(kem_ek) || close_commit)
   ```
   `close_secret` is 32 bytes drawn from the protocol's `Rng`. Alice keeps it secret until the invite closes, and then reveals it to prove that it has (§4.5.9). `kem_commit` is not secret: anyone who reads the offer can compute it. It only binds the invite to one key and one `close_secret`, so that Bob can tell Alice's offer, and her closing notice, from a substitute (§4.5.3 step 2, §4.5.9). `kem_ek` enters as its hash so that the notice can prove itself without repeating the key.

   **Why a separate field.** The commitment would fit in `discovery_secret` itself, by hashing `EK_A.pub` in as well, and keep the invite at its version 1 size. But the offer is public, so `EK_A.pub` alone would then give `discovery_secret` and both mailbox tokens. And `EK_A.pub` outlives the invite in more places than `discovery_secret` does: Bob's ratchet state holds it as `remote_dh_pub` until his first DH ratchet step (§8.2), and it passes through every copy of the invite, where a backup, a diagnostic bundle or a compromise of Bob's device in that window can expose it. With a random `discovery_secret`, such a leak reveals nothing about the rendezvous. Because `SK` takes `discovery_secret` as its HKDF salt (§4.5.3 step 6), it does not reveal `SK` either, even with both primitives broken (§4.5.8, I1). The cost is 32 bytes in the invite, about 80 characters of the base64url pairing link (§4.3).
3. The invite payload (§4.2) gains `"kem_commit": base64(kem_commit)` and has `"protocol_version": 2`; nothing else changes. A version 2 invite MUST carry `expires_at`, at most 6 days after its creation. That keeps it, with the scanner's 300 s grace, well inside the server's 7-day retention of the key offer (§10.2). The default of 48 hours (§4.2) satisfies this.
4. Alice derives the offer mailbox from `discovery_secret`:
   ```
   kem_offer_token = HKDF-SHA-256(ikm = discovery_secret, salt = 0x00*32, info = "Where-v2-KemOfferToken", length = 16)
   ```
   She posts a `KemKeyOffer` (§9.3) carrying `kem_ek` and `close_commit` to `PUT /inbox/{hex(kem_offer_token)}/{msgId}`, with `msgId = hex(offer_id)`, where `offer_id` is 32 bytes drawn from the protocol's `Rng` (§4.5.7). Its 64 hex characters are exactly the server's maximum `msgId` length. The `msgId` is the only handle for deleting the offer (`DELETE /inbox/{token}/{msgId}`), so it MUST NOT be derivable from anything a reader of the offer mailbox sees: `GET` returns stored bodies only, never the path `msgId` (§7.1), and the offer carries no body `msgId` (§9.3). So only Alice and the server can delete it, and an invite holder cannot (§4.5.6). Nobody else knows `offer_id` before she posts, so nobody can claim it first. Every retry of the upload reuses the same `msgId`, stored with the invite (step 7), so a retry after a lost response is a no-op on the server. While the invite is open, Alice also keeps the delivered offer as a kept frame (§5.4.6), and re-PUTs it, with the same `msgId`, when the server's store generation changes: an invite whose offer the server lost can't be scanned.
5. **Upload before showing.** The invite, its ML-KEM seed, its `close_secret` and an outbox entry for the offer MUST be committed in one transaction, and the upload MUST be attempted at once, not at the next poll. A version 2 invite has no friend yet, so this outbox entry belongs to the invite rather than to a friend. It MUST be a distinct kind of entry (or live in its own table), so that the drain for entries of removed friends, with its backoff and age cutoffs, never handles it. The client SHOULD NOT show or share the invite until the offer has landed. If Alice is offline, it MAY show the invite with a note that pairing completes once she is back online.
6. Alice keeps the 64-byte seed and `close_secret` with the invite, under the same storage and retention rules as `EK_A.priv` (§4.2, *Inviter retention*; §5.5). She stores the seed rather than the expanded 2,400-byte `kem_dk`, and re-derives `kem_dk` when she needs it.
7. **Closing the invite.** Every path that closes the invite MUST cancel its offer outbox entries, if any are still queued, and drop the offer's kept copy, in the same transaction that removes the invite. The paths that close it early also queue a closing notice in that transaction (§4.5.9), and SHOULD delete the offer only once the notice has landed, so that a scanner always finds one or the other. Every path SHOULD then delete the offer from the server (`DELETE /inbox/{hex(kem_offer_token)}/{msgId}`). Those paths are: pairing, expiry cleanup, an explicit cancel, eviction by the cap on outstanding invites, and a wipe of local state (such as the device-binding reset, §5.6.3); after a wipe the offer can only lapse by the server's retention. Alice stores `kem_offer_token` and the offer's `msgId` with the invite, so the deletes do not need the seed, which she zeroes with `EK_A.priv`. If a retried upload lands after the delete, the server's 7-day `msgId` record (§10.2) normally makes it a no-op. Not always: the server writes a message before its `msgId` record, so if the first upload stored the offer but not the record (and the client saw an error), a retry after the delete stores the offer again, and it stays readable until the server's retention drops it (§10.2). The offer is public, so this costs only retention and the metadata of §4.5.6, not security; an implementation that wants to close it can send the delete again after any upload retry that was in flight when the invite closed.

The offer is never acked by a reader, because `GET` is non-destructive (§7.1). So it stays readable for every scan until the invite closes.

#### 4.5.3 Bob: Scanning a Version 2 Invite

1. Before fetching anything, Bob checks the invite as in §4.2, and also checks that:
   - it has `expires_at` (a version 2 invite without one is rejected);
   - it has a 32-byte `kem_commit` (a version 2 invite without one is rejected);
   - `expires_at` is at most 7 days ahead of his clock (a later one is rejected as malformed). This is looser than Alice's 6-day limit (§4.5.2 step 3) on purpose, so that clock skew between the two devices cannot make a valid invite fail. The slack costs nothing: `expires_at` is bound into `handshake_hash`, and an invite that outlives its offer only makes the fetch find nothing (step 3);
   - it has not already been consumed;
   - it is not his own invite.
2. **Fetching the offer.** The fetch happens outside the protocol's pure step function (§11.1). The client derives `kem_offer_token` (§4.5.2 step 4) and fetches `GET /inbox/{hex(kem_offer_token)}`. If the response holds a valid closing notice (§4.5.9), the invite is closed: Bob stops here, tells the user that it was already used or cancelled, and stores nothing. This takes precedence over an offer. Otherwise he accepts the first payload that satisfies all of these:
   - it is a `KemKeyOffer`;
   - its `kem_ek` is exactly 1,184 bytes and passes the FIPS 203 encapsulation-key input check (FIPS 203 §7.2);
   - its `close_commit` is exactly 32 bytes;
   - `SHA-256("Where-v2-KemCommit" || SHA-256(kem_ek) || close_commit)` equals the invite's `kem_commit`.

   It ignores every other payload. The verified `kem_ek` and `close_commit` are then inputs to the scan step, alongside the invite.
3. **If neither an offer nor a closing notice is there yet** (Alice's upload has not landed), the client retries with backoff, starting at the pairing cadence. It retries while the user is still in the pairing flow (the fetch MAY run while the user names the friend, with the verified key held only in memory), and for at most a few minutes. Then it tells the user to try again later. A waiting scan is not persisted: Bob stores nothing, `discovery_secret` included, until the scan step runs. This is a change from version 1, where a scan works offline and queues the `KeyExchangeInit`. In version 2, Bob must be online when he scans, and Alice's offer must have reached the server.
4. Bob generates `EK_B` and encapsulates: `(kem_ss, kem_ct) = ML-KEM-768.Encaps_internal(kem_ek, m)`, with the 32-byte `m` drawn from the protocol's `Rng` (§4.5.7), where `kem_ss` is 32 bytes and `kem_ct` is 1,088 bytes.
5. **Handshake transcript.** Both sides compute one hash over every handshake field that carries key material or version information, in a fixed order:
   ```
   handshake_hash = SHA-256(
       "Where-v2-Handshake"
       || u8(protocol_version)          // 2
       || u64_be(expires_at)
       || EK_A.pub                      // 32 bytes
       || discovery_secret              // 32 bytes (random, §4.2)
       || kem_commit                    // 32 bytes (§4.5.2 step 2)
       || kem_ek                        // 1,184 bytes
       || EK_B.pub                      // 32 bytes
       || kem_ct                        // 1,088 bytes
       || close_commit                  // 32 bytes (§4.5.2 step 2)
   )
   ```
   Every field has a fixed length, so the concatenation is unambiguous. `SK` also takes `discovery_secret` directly, as its salt (step 6), so with both primitives broken it needs the whole invite, not `EK_A.pub` alone (§4.5.8, I1); it is in the transcript as well because it is a field of the invite. So are `kem_commit` and `close_commit`, which add nothing once Bob has checked the offer against `kem_commit`, but follow the rule below. This plays the role of Noise's handshake hash `h`: it is the one place where the handshake is bound, and `SK`, the key confirmation and the Safety Number all take it as their only transcript input. **Any field added to the version 2 handshake MUST be appended to this list.**

   Two fields are deliberately left out:
   - **Alice's `suggested_name`.** It has no cryptographic standing (§3.4), and Alice may change it while the invite is displayed, keeping the same keys (`updateInviteName`). Binding it would make a scan of the previous QR fail.
   - **Bob's `encrypted_name`.** It is encrypted under `K_name`, which derives from `SK` and so from this hash, and it is authenticated by that encryption.

   `expires_at` is bound, so in version 2, unlike version 1 (§4.2), tampering with it makes the pairing fail.
6. **Hybrid `SK`.** In place of version 1's `SK = X25519(...)` (§4.4):
   ```
   SK = HKDF-SHA-256(
       ikm    = kem_ss || X25519(EK_B.priv, EK_A.pub),             // 32 || 32 bytes
       salt   = discovery_secret,                                  // 32 bytes (random, §4.2)
       info   = "Where-v2-HybridSK" || handshake_hash,
       length = 32
   )
   ```
   **Why `discovery_secret` is the salt.** HKDF-Extract is HMAC keyed by the salt. `discovery_secret` is 32 random bytes that Alice chose before `EK_B.pub` or `kem_ct` existed, so it is independent of the input keying material, which is what HKDF's extraction argument asks of a salt; `handshake_hash` would not do as the salt, because Bob, or an attacker, picks some of its inputs. And when the invite is secret, the salt is secret too, so `SK` stays unknown even to an attacker who has the whole `ikm`: with both primitives broken and `EK_A.pub` leaked, `PRK = HMAC(discovery_secret, ikm)` is still a PRF output under a key they don't know (§4.5.8, I1). When the invite is disclosed, the salt is public, which HKDF allows, and secrecy rests on `ikm` as usual.

   The X25519 low-order check of §4.4 applies to the X25519 output as in version 1. Bob zeroes `kem_ss`, the X25519 output and the encapsulation randomness `m` as soon as `SK` is computed. `m` needs the same care as `kem_ss`: `kem_ek` is public, so anyone who recovers `m` can rerun `Encaps_internal(kem_ek, m)` and get `kem_ss`.
7. Everything §4.4 derives from `SK` is derived exactly as in version 1: `K_confirm`, `K_name` and `encrypted_name`, the initial chain, root and header keys, and `T_AB_0` and `T_BA_0`. The fingerprints are unchanged. The key confirmation uses a version 2 label and covers the whole transcript:
   ```
   key_confirmation = HMAC-SHA-256(key = K_confirm, data = "Where-v2-Confirm" || handshake_hash)
   ```
8. **Safety Number.** In version 2 it is computed over the whole transcript:
   ```
   safety_number_bytes = HKDF-SHA-256(ikm  = SHA-256(lower_EK.pub || higher_EK.pub || handshake_hash),
                                      salt = null, info = "Where-v2-SafetyNumber", length = 60)
   ```
   The rendering (§3.4) is unchanged. As in version 1, each side computes the `ikm` above once at pairing and keeps it as `safety_number_ikm` (§8.2), recomputing the number from it whenever it is shown. Neither the bootstrap public keys nor `handshake_hash` are kept. `handshake_hash` is an input to `SK`'s `info` and carries `discovery_secret`, so storing it would leave one fewer barrier between a recovered session state and `SK` (§5.5); its hash is all the Safety Number needs.
9. Bob posts a version 2 `KeyExchangeInit` (§9.3), carrying `kem_ct`, to the discovery mailbox, as in version 1. Until Alice answers, he also watches for a closing notice (§4.5.9).

#### 4.5.4 Alice: Processing a Version 2 `KeyExchangeInit`

Alice follows §4.4 with these changes:

1. **Version match.** Alice MUST reject any `KeyExchangeInit` whose `v` is not the `protocol_version` of the invite it answers. A version 1 init for a version 2 invite is discarded like one that fails key confirmation, and the invite stays pending.
2. **Every init is tried.** Alice MUST try each `KeyExchangeInit` in the discovery mailbox until one passes, not only the latest. Otherwise a junk or version 1 init posted after the real one would block the pairing. Each candidate costs one decapsulation, so Alice MUST NOT try the same init twice: she remembers each one she rejects, by SHA-256 of its body, for as long as the invite is open, and skips it on later polls. She SHOULD also acknowledge each rejected init she can (§5.7.3, layer 2), to keep the 50-payload page (§10.2) clear of leftovers. That is housekeeping, not a defence: anyone who holds the invite can post to the discovery mailbox, as they must be able to, since the invite is all Bob has. So they can always fill it ahead of Bob's init, and keep refilling it as fast as Alice clears it, and the invite is dead; the user creates a new one. This costs availability only, as in version 1. If several pass (several scanners of the same invite), the oldest one is offered to the naming screen, and the invite is consumed by the one she confirms (§4.2).
3. **Ciphertext check.** `kem_ct` MUST be exactly 1,088 bytes (FIPS 203's decapsulation input check). Otherwise she discards the init.
4. **Decapsulate:** `kem_ss = ML-KEM-768.Decaps(kem_dk, kem_ct)`, with `kem_dk` re-derived from the invite's seed. Decapsulation does not fail (FIPS 203 uses implicit rejection). A forged or altered `kem_ct` yields an unrelated `kem_ss`, and so a wrong `SK`, and key confirmation fails.
5. Alice computes `handshake_hash` and `SK` as in §4.5.3 steps 5 and 6, from her own copy of the invite's fields, and verifies `key_confirmation` against the version 2 data (§4.5.3 step 7). She discards the init if its decrypted `encrypted_name` is over 64 bytes (§4.5.6, *Size*). From here she proceeds exactly as in version 1, including the eager ratchet (§4.4 step 10). Every computation of `SK` uses this hybrid derivation, including any done before the session is created (for example, to show Bob's suggested name).
6. Alice zeroes `kem_ss`, `kem_dk`, `close_secret` and the invite's seed together with `EK_A.priv` (§4.4 step 7), queues the closing notice in the same transaction (§4.5.9), and stores `safety_number_ikm` (§4.5.3 step 8) in the session, not `handshake_hash`.

#### 4.5.5 Why This Is Enough for Confidentiality

An adversary who breaks X25519 but not ML-KEM-768 can compute the X25519 output, and sees `kem_ek` and `kem_ct`, but not `kem_ss`. So `SK` is unknown to them. So is everything derived from it: the initial keys and tokens directly, and every later root key, because `KDF_RK` (§8.3) is keyed by the previous root key. It stays a pseudorandom function in that key even when the attacker knows its DH input. Every later DH public key also travels in a header sealed under those keys. An adversary who breaks ML-KEM-768 but not X25519 learns `kem_ss`, but not the X25519 output, and is left with version 1's security.

The combiner has the shape of TLS's X25519MLKEM768 (RFC 10024): a concatenation of two fixed-length secrets as HKDF input keying material, with the ML-KEM secret first, and a label used only here. It is secure under the standard assumption that HKDF-Extract is a randomness extractor (or in the random-oracle model) if either input is unknown; the random, independent salt (`discovery_secret`, §4.5.3 step 6) is the case that assumption is stated for. As in X-Wing, which binds the X25519 public key and ciphertext, `info` binds both X25519 public keys, and it also binds the KEM transcript, through `handshake_hash` (§4.5.3 step 5). That is not needed for confidentiality (ML-KEM's shared secret already depends on the encapsulation key), but it ties `SK` to exactly this exchange at no cost.

**Why not a packaged hybrid KEM such as X-Wing.** It would work (Bob can supply the X25519 ephemeral secret as part of the derandomized encapsulation seed), but this design keeps the two primitives separate, for these reasons:
- X-Wing's public key contains the X25519 key, which here is `EK_A.pub`, a value that must not reach the server (§4.5.8, I1). The offer would have to carry just the ML-KEM half, and Bob would assemble the full key from the invite.
- Its combiner does not bind the ML-KEM ciphertext and relies on ML-KEM's specific construction. This design binds the whole transcript instead, and the model analyses exactly this combiner.
- It fixes ML-KEM-768, with no 1024 variant. A backend that offers X-Wing offers raw ML-KEM too, so it would save no integration work, and this design needs the raw form anyway.
- It is an individual, non-IETF draft; the TLS hybrid whose shape this design follows is a standards-track RFC (RFC 10024).
Revisit this if no raw ML-KEM binding is practical on every platform.

#### 4.5.6 What Version 2 Does Not Protect

- **Active attack by a holder of the invite.** A party who can read the invite, but not change it before Bob scans it, can, in real time, race the intended scanner with their own `KeyExchangeInit`, exactly as in version 1 (§4.2). They cannot substitute Alice's KEM key, because the invite commits to it (§4.5.2 step 2). If they can also break X25519 in real time, they can go further: take the discrete log of `EK_B.pub` (or `EK_A.pub`), encapsulate a `kem_ct` of their own to the public `kem_ek`, recompute `handshake_hash`, `SK` and the key confirmation, and have Alice accept a session whose `SK` they know, under Bob's real `EK_B.pub`. Key confirmation does not stop this, and a Safety Number made only of the two X25519 keys, as in version 1, would match on both sides. **What detects it is `handshake_hash` inside the Safety Number (§4.5.3 step 8):** Bob's transcript holds his real `kem_ct`, Alice's holds the attacker's, so the two numbers differ. That makes the transcript in the Safety Number essential, not a defence in depth, and an implementation MUST NOT drop it. The model shows both halves (the `agree` and `hash` queries, `formal/proverif/README.md`). A party who can change the invite in transit can recompute the commitment for a key of their own; that is the version 1 TOFU risk (§2.3), which Safety Number comparison covers.
- **Denial of service.** The server can withhold or delete the offer, as it can any message (§2.3). Someone who holds the invite can derive the offer token (§4.5.2 step 4) and post to it, but cannot delete the offer: that takes its random `msgId`, which no reader of the mailbox sees (§4.5.2 step 4). Junk they post after the offer does not hide it either, because `GET` returns the oldest 50 payloads first (§10.2) and the offer is already there. So Alice needs no presence check, and re-posts only after the server loses data (§4.5.2 step 4). A client other than Alice that reads the offer MUST NOT acknowledge or delete it. Bob checks each payload against `kem_commit`, so security does not depend on the `msgId`. Some cases remain. An invite shown before its offer has landed (Alice offline, §4.5.2 step 5) can be buried by 50 junk payloads posted first by anyone who has the invite; the invite is then dead, and the user creates a new one (new `discovery_secret`, so a new token). And an invite holder can always flood the discovery mailbox, exactly as in version 1 (§4.5.4 step 2). They can likewise bury a closing notice behind 50 junk payloads; a scanner then learns nothing from it and waits for the invite to lapse. All of these cost availability only. Today's decoder also fails the whole response on one undecodable element (§5.7.3, layer 2), so a tolerant decoder is a prerequisite of version 2, not a later improvement.
- **Post-compromise security is not post-quantum.** Ratchet steps are X25519 only. If an adversary who can break X25519 also obtains a device's session state, they can follow the ratchet indefinitely: each new DH key they see can be broken, so the session never heals from that compromise. A post-quantum ratchet (such as Signal's SPQR) would fix this, at about a kilobyte per ratchet step (§13).
- **Transport.** Mailbox tokens and timing are protected from the network only by TLS (§10.3). Whether that TLS uses a post-quantum key exchange is a deployment matter outside this protocol.

**Costs.**
- **Size.** Alice uploads about 1.6 KB per invite (the offer, base64). The version 2 `KeyExchangeInit` is about 1.5 KB larger than version 1's, which leaves about 2.2 KB of the server's 4 KiB body limit (§10.2) for everything else, and nothing else in it varies except `encrypted_name`. So in version 2 Bob's suggested name MUST be at most 64 bytes of UTF-8 before encryption (the size §4.4 recommends); a client truncates a longer name at a code-point boundary before encrypting it, and Alice MUST treat a decrypted name over 64 bytes as a failed init (§4.5.4). Without the limit a long name would make the init too large, and the server would refuse it with 413 on every retry. The offer, about 1.6 KB, fits with no variable part.
- **Metadata.** The offer's `type` and size are visible to the server. It therefore learns when each invite is created and from which IP address, including invites nobody scans. In version 1 it learns of an invite only when someone scans it. Bob's fetch also reveals a scan that is abandoned before any `KeyExchangeInit`, and links the fetching IP to Alice's upload; in version 1 an abandoned scan leaves no trace. The closing notice shows the server when an invite is closed early, and a waiting scanner's checks for it show that the scanner is still waiting. The notice's contents are sealed, so the server can't read from it whether the invite was used or cancelled, though it can often infer that from the session traffic that follows.
- **Liveness.** Bob must be online when he scans, and Alice's offer must have landed (§4.5.3 step 3). In version 1 Bob could scan offline and post his `KeyExchangeInit` later, but the pairing still completed only once he was online. Version 2 moves that requirement to the moment of the scan, and the UI should say so when he is offline. Alice's client SHOULD NOT show the invite until its offer has uploaded (§4.5.2 step 5); if she is offline it MAY show it, and Bob's scan then fails until the offer lands. Once paired, a version 2 session behaves exactly like version 1.

#### 4.5.7 Compatibility and Migration

- **A version 1 scanner and a version 2 invite.** A version 1 client rejects the invite: `bobProcessQr` throws `ProtocolVersionException` because the invite's `protocol_version` is above its `SUPPORTED_MAX_VERSION` (1). The app should tell the user to update. Nothing is posted.
- **A version 2 scanner and a version 1 invite.** A version 2 implementation MAY be backward compatible: it MAY accept a version 1 invite, so that friends whose apps are not yet updated can still pair, until a switchover point of its choosing. After that it rejects version 1 invites as unsupported, as a version 1 client rejects a version 2 invite above. While it accepts them, it SHOULD mark a session made from one as not quantum-resistant in the UI. This is not a downgrade attack: only a party who controls the invite can present a version 1 invite to a version 2 client, and such a party can already substitute `ek_pub` (§2.3, TOFU). An invite edited from version 2 to 1 is not a downgrade either: Alice rejects the version 1 init it produces (§4.5.4 step 1).
- **Rollout order.** First ship scanning of version 2 invites (`SUPPORTED_MAX_VERSION = 2`) while still creating version 1 invites. Switch invite creation to version 2 in a later release, once most clients can scan it.
- **Existing sessions** stay version 1 and keep version 1 security. A client SHOULD offer to re-pair them. Upgrading a running session in place, by a one-time hybrid ratchet step negotiated inside the session, is possible but is not part of version 2 (§13).
- **Session frames are unchanged.** Version 2 changes only the invite, the key offer and the `KeyExchangeInit`. Session frames keep `"v": 1`, header version byte `0x01` and AAD version 1 (§9). Today one constant, `PROTOCOL_VERSION`, sets the invite and init version, the frame `"v"`, the header byte and the AAD version alike. An implementation must split it into a handshake version (2) and a frame version (1), or bumping it will break frames.
- **Server.** No change is needed. A `KemKeyOffer` or an `InviteClosed` is an "other payload", kept for 7 days and stored as JSON (§10.2). The 7 days become a lower bound the client depends on (§4.5.2 step 3), so the implementation moves the server's retention for other payloads into a constant shared with the client, as `MAILBOX_RETENTION_SECONDS` already is, derives the invite expiry cap from it, and tests that the cap plus the scanner's grace stays below it.
- **ML-KEM backend.** The golden transcript replays every party's randomness, so the ML-KEM implementation MUST expose the deterministic FIPS 203 functions `KeyGen_internal(d, z)` and `Encaps_internal(ek, m)`. It must do so on the JVM, Android and iOS, and pass ML-KEM known-answer vectors on each. Production uses them too: Alice stores the seed `(d, z)` and re-derives `kem_dk` from it (§4.5.2 step 6), which the randomized `KeyGen` cannot do, and the protocol's injected `Rng` (§11.1) supplies `(d, z)` and `m`, from the platform CSPRNG in production and from the seeded generator in the golden transcript. That keeps the golden transcript on the code path production runs. This deliberately departs from FIPS 203, which says the internal functions should not be exposed to applications except for testing, and that the module itself should sample the randomness. (FIPS 203 allows storing the seed its own `KeyGen` drew and expanding it later. Supplying `(d, z)` to `KeyGen_internal`, or `m` to `Encaps_internal`, from the application is the departure.) The cost is that a backend validated as a FIPS 140 module, which exposes only the randomized interfaces, cannot be the production backend as specified. The alternative is randomized `Encaps` for Bob in production, with a test-only backend for the golden transcript, and, on Alice's side, storing the 2,400-byte `kem_dk` instead of the seed (§4.5.2 step 6). Version 2 takes the seed and the single code path. Platform KEM APIs may not offer these, and the crypto backend in use today exposes no ML-KEM (see [crypto-backend.md](crypto-backend.md)). The choice, and what remains to verify before implementation starts, is recorded in [crypto-backend.md](crypto-backend.md).
- **Code that changes from version 1.** Four version 1 code paths do not meet this section as they stand:
  - **Suggested name length.** Nothing limits Bob's suggested name today. Version 2 needs `bobProcessQr` to truncate it to 64 bytes of UTF-8 at a code-point boundary before encrypting, and Alice to reject a longer one (§4.5.6, *Size*); a test pairs with a name of many multi-byte characters and checks that the init fits the body limit.
  - **Stored `expires_at`.** The pending-invite store does not keep `expires_at`; it rebuilds it on load as the creation time plus the current invite lifetime. Version 2 binds `expires_at` into `handshake_hash`, so a pending invite MUST store it exactly as issued. Otherwise a change to the lifetime in an app update would make every pairing still in progress fail key confirmation.
  - **Which init is previewed.** The discovery poll looks only at the newest init, and decrypts its suggested name without checking `v`, the `kem_ct` length or the key confirmation. Version 2 needs §4.5.4 steps 1 to 3 there too: try each init, oldest first, skipping remembered rejects, and preview only one that passes.
  - **Version check.** `aliceProcessInit` rejects an init only if its `v` is above the supported maximum. Version 2 needs it to equal the invite's `protocol_version` (§4.5.4 step 1).
- **Versioning and tests.**
  - **Golden transcript (§11.1).** It is regenerated for a version 2 pairing, `vectors_version` is bumped, and `SUPPORTED_MAX_VERSION` becomes 2.
  - **RNG draws.** Alice's ML-KEM seed (64 bytes), then the offer's `offer_id` (32 bytes), then `close_secret` (32 bytes), come after her key pair and discovery secret, which are drawn as in version 1. Bob's encapsulation randomness `m` (32 bytes) comes after his key pair and before his name nonce. The closing notice's `msgId` (32 bytes), then its nonce (12 bytes), are drawn when the invite closes, after the draws of `aliceProcessInit` if a pairing closes it.
  - **New transcript cases.**
    - a version 2 pairing with its offer, offer token, `msgId` and Safety Number;
    - an invite without `kem_commit` (rejected);
    - offers that are ignored: one with a bad commitment, one with a wrong-length `kem_ek`, one failing the modulus check;
    - a `KeyExchangeInit` with an altered `kem_ct` (key confirmation fails and the invite stays pending);
    - a version 1 init on a version 2 invite (rejected);
    - closing notices: one naming the scanner's own init, one naming another, one for a cancelled invite, and ones that are ignored (wrong `close_secret`, wrong `kem_ek` hash, a seal that doesn't open).
  - **Other tests.**
    - `SpecConformanceTest` recomputes the version 2 formulas from the primitives.
    - Fuzz targets cover `KemKeyOffer` and `InviteClosed` parsing.
    - Atomicity tests cover the invite with its offer outbox entry, and the invite's removal with its closing notice.
    - The session and pending-invite codecs migrate in `protocol_version`, the ML-KEM seed, and the invite's `close_secret`, `kem_commit` and `expires_at`. A version 2 session stores `safety_number_ikm` over the transcript and never `handshake_hash`.
    - A pending invite reloaded after the invite lifetime constant changes still pairs (its stored `expires_at` is used).
    - An init that fails key confirmation is decapsulated once, however many polls see it.
    - `compat-test.sh`'s cross-version pairing checks the mixed-version cases above.
    - A symbolic ProVerif model of this handshake ([`formal/proverif/`](../formal/proverif/README.md)) checks the claims of §4.5.5, §4.5.6, §4.5.8 and §4.5.9 about the handshake and the closing notice over every combination of invite state (secret, disclosed, replaced) and primitive state (each of X25519 and ML-KEM-768 intact or broken), including the attack on a disclosed invite described in §4.5.6. Further cells leak each side's secret ephemeral material (`EK_A.priv`, the ML-KEM seed, `discovery_secret`, `EK_B.priv`, `m`), during the handshake or after it. A negative control shows the division of labour there: without Bob's commitment check, an attacker who breaks X25519 and holds the invite learns Bob's `SK`. It does not cover the ratchet (§4.5.5's argument about later root keys), denial of service, post-compromise security, the version match of §4.5.4 step 1, or Alice trying several inits. `run.sh` fails on any result that differs from its expected value. The model MUST be re-run (`formal/proverif/run.sh`) after any change to this handshake.
  - **Labels.** The new labels join `enum class Label`, the seed is held as `SecretBytes`, and the labels stay prefix-free (`LabelTest` checks this within each `Label.Use`, so the new labels need `Use` entries that put them in the same checks, including the SHA-256 input labels `KemCommit`, `CloseCommit`, `InitId` and `Handshake`).

#### 4.5.8 Security Claims, Assumptions and Invariants

**What is claimed.** Take the invite to be *secret* (only Alice and Bob's scanner see it), *disclosed* (an attacker can read it, for example a shared URL, a photo, or a messenger that logs it), or *replaced* (an attacker can also change it before Bob scans it). Take each of X25519 and ML-KEM-768 to be intact or broken (by an attacker who can break it in real time, which includes one who breaks it later). The attacker also sees all server traffic. Then:

| Invite | X25519 | ML-KEM-768 | `SK` of a pairing whose two Safety Numbers match |
|---|---|---|---|
| secret | any | any | secret, **even with both broken** (invariant I1) |
| disclosed or replaced | intact | any | secret |
| disclosed or replaced | any | intact | secret |
| disclosed or replaced | broken | broken | **known to the attacker** (expected) |

In every row, matching Safety Numbers imply the same `SK` on both sides. With a *replaced* invite, Bob pairs with the attacker's keys, so his number can match Alice's only if both hold the same `SK` (query `agree`), which the attacker does not know unless both primitives are broken (query `ssec`). With a *disclosed* invite the attacker can pair with Alice itself, as Bob, as in version 1 (§4.5.6), so Alice's side of that pairing is exposed until the Safety Numbers are compared. With a *replaced* invite it can also pair with Bob. That is the accepted TOFU risk (§2.3), not a break of the hybrid. All twelve combinations (three invite states, four primitive states) are queries in the ProVerif model (`formal/proverif/run.sh`), which checks each against the table, including that a pairing with matching Safety Numbers exists, so no row is vacuous.

**I1. `EK_A.pub` and `discovery_secret` never leave the invite channel in recoverable form (normative).** This is the §4.2 rule. The two values are independent: neither can be computed from the other or from anything public. The KEM offer is public by design (the server holds `kem_ek`), so with both primitives broken, what stands between the server and `SK` is these two values. `EK_A.pub` is needed for the X25519 output, and `discovery_secret` for `SK` itself, which takes it as its HKDF salt (§4.5.3 step 6). That rests on HMAC being a PRF under a secret key, a standard assumption; the either-primitive rows of the table don't depend on it. `discovery_secret` alone also gives the discovery and offer mailboxes, so its holder can link them and deny service while the invite is open (§4.5.6). Their lifetimes differ. `discovery_secret` is not part of session state (§8.2): Alice keeps it with the pending invite, and it goes when the invite closes. Session state does not keep `EK_A.pub` either (§5.5), but Bob's ratchet state holds it as `remote_dh_pub` until his first DH ratchet step, and it is in every copy of the invite, so it is the likelier one to leak; on its own it gives none of the above (`scenario_ek_leak` in the model). So:
- A client MUST NOT send `EK_A.pub` or `discovery_secret` to any server, in any request (path, query, header or body), in raw, hex, base64 or base64url form. Only values derived by a one-way function (the discovery and offer tokens, `alice_fp`, `key_confirmation`, routing tokens) may go out.
- A client MUST NOT write either to a log, analytics event, crash report, diagnostic or bug-report bundle, or any other telemetry, nor show them raw in the UI. This covers Bob's client after he scans, and the copy of `EK_A.pub` that Bob's ratchet state holds until his first DH ratchet step (`remote_dh_pub`, §8.2).
- `alice_fp = SHA-256(EK_A.pub)` is not secret, but a client SHOULD NOT log it either: it lets anyone holding a candidate key confirm it.

**I2. The invite channel is confidential (an assumption, not an invariant).** I1 holds in the protocol; whether the invite stays secret is up to how it is shared. A QR code scanned in person keeps it secret. A URL (§4.3) passes through messengers, and the fallback link, `https://where.af0.net/invite#…`, loads a page from the app's own domain. Browsers do not send the fragment to the web server, but the page's script can read it. So the *secret* rows of the table apply to the fallback page only if that page is static, loads no third-party script and no analytics, never reads or forwards the fragment, and is served from an origin separate from the mailbox API. Where that can't be shown, treat a link-shared invite as *disclosed*. That is what version 2 is for.

**What the model cannot see.** ProVerif works on symbolic terms, and the model leaves out the ratchet, denial of service, `expires_at`, post-compromise security, version matching and Alice's trying several inits. It shows that a leak of `EK_A.pub` alone, with both primitives broken, reveals neither `discovery_secret` nor `SK`, and that no derived value on the wire lets the attacker compute `EK_A.pub` (the model puts both tokens, the fingerprint of `EK_A.pub` as a worst case, and a routing token derived from both fingerprints on the public channel, as a regression guard for the handshake; `discovery_secret` has its own query). It cannot show that a hash of a 256-bit key doesn't reveal it, or that no code path logs it. Those are assumptions, covered by the tests below.

**Tests (with the version 2 implementation).**
- A pairing test over a recording HTTP engine asserts that no request, in any role, contains `EK_A.pub` or `discovery_secret` in any of the encodings above. A test of the server's stored data would only show what the client sent, so it is redundant with this.
- A capturing log sink over a full pairing, with the same assertion.
- A redacting wrapper type for these two values, with a `toString` that prints nothing, so a `data class` dump in an exception message can't carry them, and a lint rule (alongside the key-material rules in `detekt-rules/`) forbidding a logger call that takes one.

#### 4.5.9 Telling a Scanner That the Invite Is Closed

**The problem.** Invites are single-use (§4.2). In version 1 a scanner who comes second is told nothing. They stay "Pending" until their own client gives up on the invite, and can't tell a used invite from an inviter who is offline or hasn't confirmed them yet. In version 2 alone it would be worse: Alice deletes her offer when the invite closes, so a late scanner couldn't tell a closed invite from an offer that hasn't landed (§4.5.3 step 3).

**Alice's notice.** When an invite closes before it expires (a pairing, an explicit cancel, or eviction by the cap on outstanding invites), Alice posts an `InviteClosed` (§9.3) to the offer mailbox, `kem_offer_token`:
```
K_close   = HKDF-SHA-256(ikm = discovery_secret, salt = 0x00*32, info = "Where-v2-CloseKey", length = 32)
init_id   = SHA-256("Where-v2-InitId" || EK_B.pub || kem_ct)     // of the init she accepted; 32 zero bytes if none
plaintext = close_secret || SHA-256(kem_ek) || init_id           // 96 bytes
notice    = nonce || ChaCha20-Poly1305-Encrypt(K_close, nonce, plaintext, aad = "Where-v2-InviteClosed" || kem_offer_token)
```
- The finished notice is built and queued in the transaction that removes the invite. So it survives a crash or being offline, and Alice keeps none of the invite's secrets for it. Its outbox entry is of the same kind as the offer's (§4.5.2 step 5). Every retry sends the same bytes under the same `msgId`.
- Its `msgId` is random and never in the body, for the same reason as the offer's (§4.5.2 step 4): an invite holder must not be able to delete it.
- An invite that expires needs no notice: the scanner knows `expires_at`. A wipe of local state can't send one.
- The server keeps the notice for 7 days (§10.2) from a post made after the offer's, so it outlives every scan that could still accept the invite (§4.5.2 step 3). It isn't a kept frame (§5.4.6): if the server loses it, the scanner falls back to waiting.

**Bob's check.** A notice is valid if it opens under `K_close`, its plaintext is exactly 96 bytes, and
```
SHA-256("Where-v2-KemCommit" || SHA-256(kem_ek) || SHA-256("Where-v2-CloseCommit" || close_secret)) == kem_commit
```
with `kem_commit` from the invite he scanned, and the other two values from the notice. He ignores any other. He looks for one at two points:
- **When he scans**, in the same fetch as the offer (§4.5.3 step 2). A closed invite is refused at once, and no friend is created.
- **While he waits** for Alice's first message. To do so he stores `kem_offer_token`, `K_close`, `kem_commit` and his own `init_id` with the friend, never `discovery_secret`. He deletes them when he authenticates a frame from Alice, when he takes a valid notice, when the friend is removed, or 600 s after `expires_at`. He SHOULD check at most once a minute, whatever his polling rate.

**What a waiting scanner does with it.** If `init_id` is his own, Alice accepted him: he goes on waiting for her first message. Otherwise he tells the user that the invite was already used or cancelled, and to ask for a new one, and stops routine sends to that friend. He MUST keep polling the session, MUST NOT delete the friend or release his kept `KeyExchangeInit` (§5.4.6) because of a notice, and MUST clear the message if a frame from Alice authenticates.

**What it proves.**
- **The invite is closed.** Nobody can make a valid notice before Alice reveals `close_secret`: not the server, and not someone who holds the invite, even with both X25519 and ML-KEM-768 broken. It rests on SHA-256 being one-way and collision-resistant. That is why `close_secret` is random and not derived from `EK_A.priv`, which an invite holder who breaks X25519 could compute. If the invite was *replaced* (§4.5.8), the commitment is the attacker's, and so is the notice.
- **Which init was accepted is weaker.** The seal stops the server from changing it, but an invite holder can open a real notice and reseal it with another `init_id`. This only ever happens to an invite that is closed, and the worst result is a wrong message: the accepted scanner is told that someone else was, until Alice's first frame corrects it, or a rejected one goes on waiting. Hence the MUSTs above. With a secret invite, neither is possible.

It doesn't authenticate Alice beyond the invite, and it says nothing about whether the scanner she accepted was the one she meant. That is what Safety Numbers are for (§3.4). The notice doesn't depend on invites being single-use either: it only says that Alice has stopped accepting.

---

## 5. Ratchet Design for Bidirectional Sessions

This protocol uses a standard **Double Ratchet** session per friendship. This provides both per-message forward secrecy and post-compromise security (PCS).

### 5.1 The Double Ratchet

The Double Ratchet algorithm ([Signal spec](https://signal.org/docs/specifications/doubleratchet/)) combines two mechanisms:

1.  **Symmetric-key ratchet (KDF chain):** Each message advances a hash chain. Given a chain key `CK`, each message derives `(CK', MK, nonce)` where `CK'` replaces `CK` for the next message, `MK` is the per-message encryption key, and `nonce` is derived deterministically from the same KDF step. Deleting old keys provides forward secrecy.

2.  **Diffie-Hellman ratchet:** Each message carries the sender's current DH ratchet public key. When a new DH public key is received from the peer, both parties perform a DH calculation to refresh the root key and re-initialize the symmetric chains. This provides post-compromise security: if chain keys leak, the next DH ratchet step heals the session.

### 5.2 Unified Messaging Model

In this model, there is no distinction between "Alice sharing with Bob" and "Bob sharing with Alice" at the cryptographic layer. Every friendship is a single bidirectional communication channel.

Each peer sends messages to the other's inbox. A message is one of:
-   A **Location Update**: contains coordinates and accuracy, with an optional `stationary` flag.
-   A **Keepalive**: contains an empty payload.
-   A **Stopped-Sharing** notice: signals a deliberate end of the share session.

All three use the same unified wire format and all carry the sender's current DH ratchet public key in the header. The `stationary` flag and `StoppedSharing` variant are described in §9.1; their UI semantics, the rule that "stop sharing" continues emitting Keepalives, and the forward-compatibility behavior for unknown message types are described in §5.7.

### 5.3 Gap-Filling and Multi-Epoch Reliability

To handle out-of-order delivery across DH ratchet steps, the receiver maintains a **skipped message key cache** (§5.5). When a receiver observes a gap in sequence numbers, they derive the missing keys and store them for future use.

**Out-of-Order DH Epoch Transitions:**
If Alice ratchets her DH key from `dh_1` to `dh_2`, Bob may receive `Msg(dh_2, seq=1)` before he receives `Msg(dh_1, seq=last)`.
1.  **Speculative Ratchet:** Bob moves to the new DH epoch upon receiving `Msg(dh_2)`.
2.  **Decryption:** Bob decrypts the *header* of `Msg(dh_2)` to extract `prev_chain_len` (`pn` in the header plaintext, §9.1.1). The header must be decrypted before body keys can be derived.
3.  **Gap Filling:** The `prev_chain_len` field tells Bob exactly how many messages Alice sent in epoch `dh_1`. Bob goes back to the old chain, derives all remaining keys up to `prev_chain_len`, and stores them in the cache.
4.  **Historical Delivery:** When `Msg(dh_1, msg_num=last)` eventually arrives, Bob retrieves the key from the cache, verifies the AAD, and decrypts.

This ensures that gaps are filled deterministically even when the metadata needed for gap calculation is hidden behind the AEAD boundary.

**Scope:** the cross-epoch reorder guarantee above applies to messages that arrive *in the same batch* (`decryptAndSort` orders previous-epoch frames before current-epoch ones, and the cache lookup uses a pre-decrypted header — see §8.3.1). A previous-epoch straggler that arrives in a *later* poll than the one that triggered the ratchet will fail `tryDecryptHeader`, because the receiver retains only the current and next receive header keys (§8.3.1(6)) — the previous epoch's receive header key is discarded on DH ratchet. For location samples this is invisible (next update supersedes); for sticky state transitions (`stop`, `stationary`) it can produce a brief UI glitch until the sender's next message arrives. Because such a straggler can never reach the cache, the receiver drops, after each batch, every cached key no later batch could use: it keeps only keys for the peer's current epoch from `seq` 2 on (sealed under the send header key it holds as `header_key`), plus `seq` 1 in the peer's bootstrap epoch, whose first frame shares that epoch's header key. Any other epoch's `seq` 1, the transition frame, is sealed under the peer's previous send header key (§5.4.1), which the receiver discarded when it ratcheted. The gap fill for the previous chain therefore only ever serves frames in the same batch, and no message key outlives its usefulness (a key kept for a frame that can't be opened would only let a server that withheld the frame decrypt it after a device compromise). Closing the straggler gap would be a purely local state addition (retain `prev_recv_header_key` for a bounded window, and keep the matching keys) — no wire change — and can be added later if it proves to matter in practice.

### 5.4 Routing Token Rotation and Reliability (Epoch Transitions)

Routing tokens are derived from the current root key. Whenever the DH ratchet advances and a new root key is derived, new routing tokens are computed.

A peer's mailbox state is identified by its DH public key `dh_pub`, which serves as the canonical epoch identifier. Epoch numbers may exist as an internal convenience, but they are derived from DH ratchet progression and must never be treated as an independent source of truth.

**The Mailbox Synchronization Challenge:**
In an anonymous mailbox model, a client polling token `T_old` will never see a message posted to `T_new`. The protocol resolves this with a **transition-message rule** on the send side and a **root-key-advance observation** on the retirement side, rather than a two-token polling window on the receive side.

#### 5.4.1 Send Rule (Transition Message on Old Token)
The first message of a new sending epoch (`seq == 1`) MUST be posted to the *previous* send token and encrypted under the *previous* send header key. All subsequent messages in that epoch go to the new send token under the new send header key.

This is symmetric by construction: `prev_send_token` is derived from the pre-ratchet root key, which is exactly the token the peer is currently polling for messages from us. When the peer decrypts the transition message, the new `dh_pub` triggers a DH ratchet step that derives a new `recv_token` matching our new `send_token` — so the next message we post will land on the token the peer has rotated to.

Implementation: `Session.encryptMessage` selects `prevSendHeaderKey` and `prevSendToken` when `sendSeq + 1 == 1` (`SessionState.transportFor`).

#### 5.4.2 Receive Rule (Single Active Token)
The receiver polls exactly one mailbox token at a time (the current `recv_token`). There is no `prev_recv_token` polling — the sender's transition rule (§5.4.1) routes the first new-epoch message onto the token the receiver is already polling. After processing that message, the receiver ratchets forward and switches its polling target to the new `recv_token`.

When a decrypted message carries a new sender `dh_pub`:
1. Speculatively perform the DH ratchet step (§8.3.1(4) requires this to be committed only after body AEAD authentication succeeds — but see §8.3.1(4) note for the deliberate failed-body liveness deviation).
2. Update `recv_token` to the value derived from the new root key.

A batch is processed only against the token it was fetched from. If the client's `recv_token` changed between the GET and processing (a concurrent poll ratcheted), it MUST drop the batch without decrypting, saving or acking anything, leaving it on the server for a later poll.

#### 5.4.3 Send-Side Retirement (Observed Root-Key Advance)
The sender retires its `prev_send_token` (and stops posting fallback retries to it) when it observes an authenticated proof that the peer has processed its new DH key. The proof used here is a successful decryption whose post-ratchet `root_key` is strictly newer than the one in effect when those outbox entries were enqueued — exactly the property an authenticated ack-of-DH would have established, inferred directly from the ratchet instead.

**What retirement discards.** Retiring `prev_send_token` discards every message the sender has queued for that token and not yet delivered. That is safe only because nothing else is owed on that token: the epoch's transition message (`seq == 1`) is the only message of the epoch addressed to `prev_send_token`, and it follows the rest of the previous epoch's messages, which are addressed to the same token. A sender MUST deliver its queued messages in the order it created them (creation order, not timestamps, which can step back), so every earlier message for that token was delivered before the peer could have read the transition message. Messages of the current epoch (`seq >= 2`) are addressed to `send_token`, and retirement MUST NOT discard them.

**Exception: the responder's first ratchet.** The initiator performs one DH step on its own when it processes the `KeyExchangeInit` (§4.4), before reading anything from the responder, so the responder's first ratchet proves nothing about its own messages. Until then its `prev_send_token` is its bootstrap send token, the one the initiator polls, and it is also its `send_token`. While `prev_send_token == send_token` a sender MUST NOT retire: that token holds messages of its current epoch that the peer has not necessarily received.

`ack_remote_dh_pub` is carried in the header, authenticated, and bound into the message AAD (`buildMessageAad`) so its value cannot be modified in flight. The implementation does not currently read it for any retirement decision — retirement is fully driven by observed root-key advance. The field is retained on the wire for backwards compatibility and to leave room for a future ack-driven retirement scheme without a wire break.

> **v2 candidate:** removing `ack_remote_dh_pub` would shave 32 bytes per message and drop a vestigial primitive, but it is both a wire break and an AAD break (old and new clients cannot decrypt each other's messages), so it can only ship as part of a forced re-pair / protocol-version bump. Reconsider at the next v2 break; until then, keep.

#### 5.4.4 Duplicate Handling and Batch Ordering
**Duplicate Handling:**
Duplicates MUST be ACKable. If a peer receives multiple copies of the same transition message, the first advances state. Subsequent duplicates must not poison the batch and should still allow the receiver to generate the authenticated ACK needed to drain the old queue.

**Header-Undecryptable Frames:**
Frames that fail header decryption (both `header_key` and `next_header_key` fail) are silently skipped — not ACKed and not deleted. They remain in the server queue and are re-fetched on subsequent polls. Clients MUST NOT delete them immediately: the client cannot distinguish a corrupted frame from a genuine future-epoch message it has not yet ratcheted to.

To prevent header-undecryptable frames from permanently filling the server's 50-message GET window, clients MUST force-ACK (delete) an entire batch after `MAX_SILENT_DROP_RETRIES` consecutive polls in which no message from that batch could be processed. At a 30-second poll interval and the default of 5 retries, the maximum starvation window is approximately 2.5 minutes.

Note: a duplicate transition message arriving after the ratchet has already advanced is header-undecryptable (the previous epoch's receive header key has been discarded). It will be cleared by the force-ACK mechanism above. If the queue contains a mix of decryptable and undecryptable frames, successfully decryptable frames reset the retry counter, so an undecryptable duplicate may linger longer — but since it is not blocking progress it only occupies a queue slot until it is eventually force-ACKed or ages out (the server's message retention, §10.2).

**Batch Ordering:**
Clients MUST process a batch in the peer's send order, whatever order the server returned it in: frames of the peer's current epoch (`dh_pub == remote_dh_pub`) first, then frames of a new epoch, each by `msg_num`. That is send order for two reasons. A sender finishes each epoch before it starts the next. And a batch holds at most one epoch the receiver hasn't seen: the peer starts a new epoch only on a DH key the receiver sent it, and the receiver makes a new DH key only after reading the peer's latest one. A second unseen epoch can only appear if the receiver's own state was rolled back (lost storage, which §5.4.5 already says needs a re-pair); its frames' position in the order is unspecified. The sharing state (§5.7.2) depends on this order.

#### 5.4.5 Receive-Side Crash Safety

The GET → process → DELETE sequence is the receive-side analogue of the send-side transactional outbox:

1. `GET /inbox/{token}` returns messages; the server retains them.
2. The client decrypts, updates session state, and **durably saves** the new `recvToken` and ratchet state to local storage. Any send-side retirement this triggers (§5.4.3) MUST happen in the same transaction: a crash must never leave the ratchet saved without the discarded messages being gone, or the reverse.
3. The client calls `DELETE /inbox/{token}?ids=...` to release the messages from the server.

If the client crashes between steps 1 and 2, it re-fetches the same messages on next startup (server still holds them) and re-processes them from the same prior session state — idempotent and correct. If it crashes between steps 2 and 3, the session is already saved with the new `recvToken`; the leftover messages on the server are never fetched again and expire after TTL.

**What this does NOT fix:** the server losing a message it already acknowledged, before the client GETs it (a store restored from a backup, a rollback to an older store). If that message is a transition message, everything the sender posts afterwards goes to a token the receiver never learns. §5.4.6 covers this.

**Genuine data loss cases** that still require manual re-pairing:
- Client-side storage corruption (flash failure, encrypted storage key loss)
- User-initiated app data deletion or device wipe
- Session JSON schema migration bug

#### 5.4.6 Kept Frames (Surviving Server Data Loss)

A server acknowledges a PUT only once it has stored it durably (§10.2), but a store can still lose acknowledged posts: a restore from a backup that lags the live store, or a rollback to an older store. Most losses are gaps the ratchet already tolerates (skipped keys, §5.3). Two are not:

- **A transition message** (§5.4.1). The receiver learns the sender's new token only by reading it, so without it the receiver never sees another message from the sender, and that direction of the session is dead until a re-pair.
- **A `KeyExchangeInit`** (§4.4). Without it the inviter never pairs, and the scanner's later frames go to a mailbox nobody polls.

In version 2, losing an invite's key offer also stops anyone from scanning that invite, so the inviter keeps it too, while the invite is open (§4.5.2 step 4).

The sender can't notice either loss, because its outbox (the Outbox WAL, §2.2; §5.4.3) forgets a message once the server acknowledges it. So a sender keeps a copy of these two kinds of message past delivery:

1. **What is kept.** The transition message of each sending epoch, except the responder's bootstrap epoch (`prev_send_token == send_token`, §5.4.3), where the first message isn't a transition. A scanner's `KeyExchangeInit`. And the farewell `StoppedSharing` sent when removing a friend (§5.7.2): nothing follows it, so no later message can correct its loss (while still friends, Keepalives restate a stop, §5.7.2). A kept copy is the outbox row itself (token and ciphertext, no keys), written in the same transaction as the outbox row and marked delivered, rather than deleted, when the server acknowledges it. Delivered copies are not part of the outbox for anything else: they don't block new messages, and they aren't posted again by the normal outbox flush. A copy holds no key: its message key was deleted when it was sent (§5.5), so the device that keeps it can't decrypt it. While the session exists, its token is derivable from the session state anyway. A kept `KeyExchangeInit` carries the scanner's bootstrap `EK_B.pub`, which the session no longer stores (§5.5), but it is released by the same batch as the scanner's first ratchet, so it lasts only as long as the bootstrap window, when `EK_B.priv` is still on disk. The one new residue is a removed friend's kept copies (their last transition message and the farewell): with the session gone nothing releases them, so routing tokens and undecryptable ciphertext stay on the device for up to `MAILBOX_RETENTION_SECONDS` after the removal.
2. **When it is released.**
   - A kept transition message goes at send-side retirement (§5.4.3), in the same transaction, because retirement is exactly the proof that the peer read it.
   - A kept `KeyExchangeInit` goes when the scanner first authenticates a frame from the inviter, or once the inviter can no longer be holding the invite: 48 h + 600 s after the scan at the latest, since `expires_at` is at most 48 h after the invite was made (§4.2).
   - Removing a friend keeps its kept copies, like its outbox (§5.7.2): the farewell may sit on a token the peer learns only from a kept transition message. They go by the other rules here.

   - A kept farewell goes only by retention (below): with the session gone, nothing can show the peer read it.

   So a sender holds at most one kept copy per peer while the session exists. It starts a new epoch only after reading the peer's new DH key, which retires the previous epoch's copy, and the scanner's first epoch starts only after it has read the inviter's first frame, which releases its `KeyExchangeInit`. After a removal there can be two: the last transition message and the farewell (one copy if the farewell is itself the transition message).
   - A copy older than `MAILBOX_RETENTION_SECONDS` goes too. The server would have expired the original by then, so re-PUTting it would bring back a message past retention (§10.2), and a session that lost it that long ago needs a re-pair anyway.
3. **When it is posted again.** A sender MAY re-PUT a kept copy at any time, with the same `msgId`. It MUST re-PUT it when a successful (2xx) mailbox response reports a different store generation (§10.2) from the one stored with the copy, and then stores the new one. The stored value is whatever the copy's last successful PUT returned, and "no header" counts as a value: a copy stored under a generation re-PUTs when a response arrives without one (a rollback to a server that predates generations), and a copy stored without one re-PUTs once when the server starts sending it. Non-2xx responses are ignored, since a proxy in front of the server may answer them without the header.

   Order doesn't matter, though a sender re-PUTs copies in the order it kept them. Nothing is posted to a kept copy's token after it. For a transition message, the rest of its epoch goes to the new send token, and the next transition message needs the peer's next DH key, whose arrival retires the copy. A farewell is the last message of the session. While the session exists there is one copy per peer (item 2). After a removal the farewell is on the token the transition message announces, which the receiver polls only once it has read that message, whichever order the two re-PUTs land in. So a re-PUT landing after newer messages can't change what the receiver reads, or in what order. A re-PUT changes nothing on the receiving side:
   - If the store still holds the message or its dedup record, the PUT is a no-op. This relies on §10.2: a store that keeps a post's dedup record also keeps the post itself until it is acknowledged.
   - If the store lost both, the PUT queues it again. The receiver reads it as if it were new, ratchets to the new token (§5.4.2), and treats any other lost messages as a gap (§5.3).
   - If the receiver already read it, a transition message lands on a token the receiver no longer polls (§5.4.2), and expires. A farewell lands on the token the receiver still polls (nothing replaced it), which reads it as a replay of a message it already has and acks it.

Receivers need no change, so this protects one direction as soon as that direction's sender implements it, whatever the peer runs. Other lost messages aren't kept. A lost `Location` is replaced by the next one. A lost `StoppedSharing` to a friend who is still a friend is restated by the next Keepalive (§5.7.2), for receivers that understand the restatement.

### 5.5 Storage and Memory Hygiene

To maximize forward secrecy, implementations should adhere to the following hygiene rules:

1.  **Zero-after-use:** All temporary buffers used for KDF inputs (`DH_out`, `SK`, `RK`, `CK_n`) MUST be explicitly zeroed immediately after the derived key is computed.
2.  **Delete-after-use:** Each message key `MK_n` MUST be deleted (zeroed) from the `skipped_message_keys` cache immediately after successful decryption.
3.  **Persistence Policy:** 
    - Full `SessionState` (including `localDhPriv`) is persisted to local storage to ensure session stability across app restarts and crashes.
    - **Initial State Hygiene:** Bob's initial ephemeral private key (`ekB.priv`) is copied into `localDhPriv` in the `SessionState` to enable the first DH ratchet step when Alice responds. The original buffer is zeroed immediately after session initialization.
    - **Bootstrap window security implication:** Between Bob posting `KeyExchangeInit` and completing his first DH ratchet step, `localDhPriv` holds a copy of `EK_B.priv`. During this window, an attacker who recovers Bob's device state (e.g., via a backup) *and* has access to the public QR payload (which contains `EK_A.pub`) can reconstruct `SK = X25519(EK_B.priv, EK_A.pub)` and derive all session keys. This window closes as soon as Bob processes Alice's first message and ratchets forward. The QR payload should be treated as sensitive for the duration of the pairing interaction.
    - To mitigate backup-recovery risks, this state MUST be stored using device-local, backup-excluded security controls (e.g., `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` on iOS, `KeyStore`-backed encryption with `allowBackup=false` on Android).
    - **Android 9+:** Use `setIsStrongBoxBacked(true)` if available. If hardware is unavailable, fall back to TEE-backed Keystore with `setUserAuthenticationRequired(true)` and ensure the manifest has `allowBackup=false`.
    - **JVM Memory Hygiene:** On the JVM, `Arrays.fill()` is inherently limited by garbage collector behavior, which may relocate byte arrays and leave stale copies in memory. For improved hygiene, consider using off-heap storage (`DirectByteBuffer`), Conscrypt's `SecretKey` wrappers, or native bindings to libsodium (which handles zeroization natively).
    - **Sequence Safety:** If the message number `send_msg_num` reaches its 64-bit maximum (`Long.MAX_VALUE`), the session is considered "bricked" (`SessionBrickedException`) and no further messages can be sent. This prevents nonce reuse. A full out-of-band session reset is required.
    - **Bootstrap public keys are not kept.** `EK_A.pub` reaches the server in no form (§4.2), so it is the one input to `SK` that recorded traffic lacks. If session state kept it, an attacker who later recovered that state and could break X25519 (for example with a quantum computer) could take `EK_B.priv` from the recorded `KeyExchangeInit`, recompute `SK`, and follow every DH ratchet step from there, reading the whole recorded session, including the epochs before the one the stolen state is in. Session state therefore keeps only SHA-256 digests of the keys: the fingerprints and `safety_number_ikm` (§3.4, §8.2). These protect `EK_A.pub` because SHA-256 is preimage-resistant (one-way), not because the digests are otherwise secret: an attacker can still check a guessed key against them, but `EK_A.pub` is a fresh random X25519 key, so guessing it is no easier than finding a preimage. In protocol version 2 (proposed, §4.5) `SK` also needs the ML-KEM shared secret and `discovery_secret`, neither of which session state keeps, so this measure becomes one of three barriers; for the same reason a version 2 session keeps only `safety_number_ikm`, never the `handshake_hash` it is computed from (§4.5.3 step 8). The limits of this measure:
        - **It protects only past epochs.** It removes one way of reconstructing `SK`; it does nothing against an attacker who already holds the current `root_key`, `local_dh_priv` or other sufficient ratchet state. Recovered session state still exposes the current DH epoch and what follows until the session heals, as described in the next bullet and §5.6. Recovering a backup of session state stays a compromise; this measure only keeps it from also exposing the epochs before it.
        - **It does not apply during the bootstrap window.** Alice's eager ratchet step (§4.4) replaces `EK_A.pub` in her own state at once (her `remote_dh_pub` is `EK_B.pub`, which recorded traffic already holds). Bob's `remote_dh_pub` is `EK_A.pub` until his first DH ratchet step, which also replaces his `local_dh_priv` (still `EK_B.priv`). So `EK_A.pub` stays on disk only within the bootstrap window described above, when Bob's state yields `SK` directly with no X25519 break needed. The protection starts when that window closes.
    - If a device backup is nonetheless recovered by an attacker, the forward secrecy guarantee is reduced to the current DH epoch. Per-message forward secrecy is maintained against a server-side observer who does not have access to the device's persistent store.

**Keychain backup and state-rollback risk:** Platform keychains may be backed up (iCloud Keychain on iOS, Google Play Backup on Android). If a backup is restored to a different device or is compromised, the attacker gains access to the stored root key and can re-derive future message keys from the backed-up epoch forward — until the next DH ratchet step heals the session.

### 5.6 Security Consequences of `localDhPriv` Compromise

If an attacker obtains a copy of a user's persistent session state (e.g., via a compromised device backup), they gain access to the active `localDhPriv` and the current `rootKey`.

#### 5.6.1 What is Disclosed?

*   **Selective Disclosure of Future Messages:** The attacker can decrypt all **incoming** messages sent by the peer that target the compromised `localDhPub`. They can also decrypt all **outgoing** messages sent by the compromised device for the current symmetric chain.
*   **Integrity Violation:** The attacker can forge valid-looking messages to the peer, as they possess the necessary symmetric secrets.
*   **Historical Forward Secrecy Holds:** All **past** messages remain secure. Because symmetric chain keys (`CK`) are advanced and deleted after every message (§5.5), an attacker gaining access to the current state cannot retroactively decrypt historical traffic.

#### 5.6.2 Session Self-Healing (PCS)

The Double Ratchet protocol is designed to "self-heal" over time. A session recovers from a one-time compromise through subsequent DH ratchet steps:

1.  **Initiation:** The compromised side (Alice) sends a message or keepalive carrying a **new** `localDhPub`.
2.  **Ratchet:** The peer (Bob) receives this new key, performs a DH step to move his root key to a new epoch, and responds with a message targeting Alice's new key.
3.  **Recovery:** Once Alice receives Bob's response and ratchets her own root key, the old compromised `localDhPriv` is no longer used in root key calculations. The secrets known to the attacker are now "stale."
4.  **Full PCS:** The session is fully healed once both parties have contributed fresh entropy to the root key derivation. An attacker who only possessed the state at timestamp `T_compromise` cannot derive the new root key at `T_healed`.

#### 5.6.3 Risk Limitation: Symmetric-Chain Gaps

For threat models where an attacker might have continuous read-access to the outbox (e.g., a server-side mirror of the mailbox), the session may never fully heal if the attacker can immediately use the compromised root key to stay ahead of the ratchet. This is mitigated by the **mailbox-polling model**: as long as the legitimate user rotates their ratchet keys, an attacker would need to maintain persistent, real-time access to the device's secure enclave to keep up.

Mandatory mitigations (session state lives in the app's SQLite database on both platforms):
- **iOS:** The database directory is created with `NSURLIsExcludedFromBackupKey` set before SQLite opens anything, which covers the `-wal`/`-shm` files, and the exclusion is verified at every launch. As a second line of defense, the database and a `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly` keychain item hold the same random marker. A database whose marker is missing from or differs from the keychain came from another device or install, so its sessions, pending invites and outbox are discarded before use, and the user is asked to re-pair. A database with no marker (a new one, or one created before this check existed) is adopted. A restore onto the same device restores the same keychain marker and is not detected.
- **Android:** `allowBackup="false"`, plus `dataExtractionRules` that exclude every domain from both cloud backup and device-to-device transfer. `allowBackup` alone does not stop device transfer for apps targeting API 31+. The database is not encrypted at rest.

### 5.7 Sharing-State Semantics and Forward-Compatibility

The plaintext message space carries three distinguishable variants today (`Location`, `Keepalive`, `StoppedSharing`) plus an optional `stationary` flag on `Location`. These exist so the recipient can distinguish three otherwise-indistinguishable "silence" cases: peer parked and OS-suspended, peer deliberately stopped sharing, or peer crashed / lost connectivity.

#### 5.7.1 Stationary Flag

A `Location` carrying `stationary: true` is a signal that the sender does not expect to move and may go quiet (typically because the OS is about to suspend the app). The next `Location` without the flag implicitly clears the state on the recipient. The flag MUST be treated as advisory only — receivers without UI support for it MUST render the message as a normal `Location` update.

#### 5.7.2 StoppedSharing — Semantics

A `StoppedSharing` message signals the deliberate end of a share session (manual toggle-off, per-friend pause, expiry of a time-limited share, or removing the friend — the protocol does not know which). Receivers SHOULD reflect a terminal state in their UI for some bounded window, then suppress the peer's pin entirely.

**Ordering Locations and stops.** The receiver takes the sharing state from whichever of the `Location` and `StoppedSharing` messages its peer sent it came last: across batches, the later batch; within one batch, the later `ts` (the last `Location` against the latest stop), with a `Location` winning a tie. `ts` has one-second resolution, so the sender keeps this right:
- A `Location` decided on before a stop (the sender read "sharing" before the user paused) MUST NOT be sent after that stop.
- A stop's `ts` MUST be later than that of every `Location` sent to that peer before it, and a `Location`'s `ts` no earlier than that of every stop sent to that peer before it, even within one second or after the sender's clock steps back.
- A stop the sender failed to queue (a storage error, say) SHOULD still be sent while the sender isn't sharing with that peer, unless a `Location` decided on after the stop is sent to them first; otherwise the peer keeps showing the last pin as current.

**Restating the stop in Keepalives.** A stop that is queued but lost (by the server, §5.4.6, or any other way) has no successor: Keepalives say nothing about sharing, so the peer would show the last pin until sharing resumes. So a Keepalive to a peer the sender isn't sharing with SHOULD carry `stopped`, the `ts` of the stop in force: the latest stop to that peer, not re-dated. A sender MUST NOT include it if its latest sharing message to that peer is a `Location`, and omits it when it has no stop to restate. Keepalives sent while sharing (e.g. when the sender has no fix) carry no `stopped`.
- The receiver applies a restated stop as if it were that `StoppedSharing`, but only to fill in a stop it never got: only when it isn't already showing the peer as stopped, and only when the restated `ts` is later than every `Location` it has from the peer (and the peer has sent one). It never moves the time of a stop it already has.
- This is safe whichever side of a resume a Keepalive is queued on. The stop's `ts` is later than every `Location` sent before it, and every `Location` sent after it is dated no earlier (above), winning the tie. So a restatement can never override a `Location` sent after the stop. Because the value is the stop's own `ts`, repeating it every Keepalive doesn't re-date the stop. A sender that lost the stop's exact `ts` (a restart) MAY restate any value between it and the next `Location`'s, such as the time of its last message.
- Receivers that don't understand `stopped` ignore it (they decode any `"ka"` as a plain Keepalive), so they keep the old behaviour.

**Critical sender rule: "stop sharing" means "stop sending Locations," not "stop talking."**
After emitting `StoppedSharing`, the sender MUST continue its normal Keepalive cadence. A recipient that hears nothing for `INACTIVITY_PAUSE_SECONDS` (7 days) marks the sender inactive (§13, item 4) and stops sending to them until it hears from them again; if a sender both stopped Locations *and* stopped Keepalives, every recipient would pause it within a week and the DH ratchet would stop moving, losing post-compromise security on the channel until traffic resumed. Keepalives also continue to drive the DH ratchet forward, preserving PCS during the quiet period.

**Removing a friend.** If the sender is still sharing with the friend being removed, it encrypts a `StoppedSharing` to them and then deletes the session in one transaction, keeping that friend's outbox. If it isn't, the farewell restates the stop in force instead: a `StoppedSharing` with that stop's own `ts`, not re-dated. A peer that got the stop sees no change, so a removal still looks like the pause before it, and a peer whose copy was lost gets it back, which no Keepalive would do after the session is gone. A sender that never sent that peer a stop sends no farewell. Outbox rows need only the routing token and ciphertext, so they are delivered after the session is gone, in order (a stuck earlier message may be the DH-ratchet transition the peer needs to find the later token), and dropped undelivered once older than the server's message retention (§10.2). A new farewell's timestamp is set after the last message sent to that friend, so a same-second Location in the same batch can't override it. A restated one keeps the stop's own timestamp, which may be earlier than Keepalives sent since: ordering only has to hold against Locations, and none was sent after that stop. A friend whose `KeyExchangeInit` is still queued (the scanner never got it through) is deleted outbox and all, with no `StoppedSharing`, so the init can't pair the two after removal. Once the init has been posted the inviter may already have paired, so the farewell is sent as usual. No Keepalives follow, so the peer's session expires per §10.2.

#### 5.7.3 Forward-Compatibility — Unknown Message Types

The plaintext JSON object carries an explicit `"type"` discriminator (`"loc"`, `"ka"`, `"stop"`). To preserve room for future variants without coordinated rollout, **receivers MUST treat any unknown `"type"` value as a Keepalive** — decode the message, advance the ratchet, ACK it, but produce no user-visible side effect. This makes new senders monotonically deployable: older receivers see future variants as keepalives (a safe no-op) rather than dropping them, which would otherwise stall the ratchet and corrupt session state.

Every future variant added to this protocol must therefore round-trip safely through every prior client version. A variant that older clients would mis-decode (or that would break the ratchet) is not a valid extension.

**Where compatibility is and is not available.** A future change reaches an older client at four layers, and only the first two tolerate it:

1. **Plaintext message type and fields (above).** Unknown `type` is a Keepalive. Unknown keys are ignored, because `decodeMessage` reads by key.
2. **Mailbox payload `type` and fields.** Unknown fields are ignored. A payload with an unknown `type`, or one that does not decode at all, MUST be acknowledged and skipped, without failing the poll. (Acknowledgement is for mailboxes whose messages are addressed to the reader: a session mailbox, and Alice's discovery mailbox. Nobody acknowledges on the offer mailbox (§4.5.6): Bob skips elements there and leaves them, and Alice deletes only the offer she posted (§4.5.2 step 7). Acknowledging deletes it on the server, so an old client permanently loses a message of a type it cannot read: new types must be designed to be ignorable.) A client that fails the whole response on one such element stays stuck on it, since a poll returns the oldest 50 payloads (§10.2). **Today's decoder does not skip it**: `decodeMailboxPayloads` decodes the response as one list and fails it whole. Tolerating undecodable elements is a prerequisite for adding any `MailboxPayload` type to a session mailbox, and for version 2 (§4.5.6). A client acknowledges by the `msgId` inside the element, and the server does not check that it matches the `msgId` in the path, for any payload, so an element whose body `msgId` is missing or different cannot be acknowledged away. Closing that gap takes a server change and is not part of version 2; version 2's `KemKeyOffer` has no body `msgId` of its own (§9.3), and readers never acknowledge it anyway (§4.5.6). Version 2's `KemKeyOffer` is posted only to its own offer token, which only version 2 clients read, so it cannot wedge a version 1 client. A version 2 client's offer and discovery polls use the same decoder, so it needs the tolerant one (§4.5.6), or an undecodable element stalls the pairing.
3. **The header `flags` byte.** Receivers ignore it (§9.1.1), so a sender cannot use it to require anything.
4. **The header version byte, and the AAD version.** A value other than the supported one makes `decryptHeader` throw, but the caller tries each receive key and discards the exception, so the frame fails as "envelope decryption failed", indistinguishable from an authentication failure. It cannot carry a negotiated change either. The AAD version is likewise fixed at 1 in version 2 (§4.5.7) and enforced. The session-frame JSON `"v"` is not checked by any receive path today (`KeyExchangeInit`'s is, §9), so it cannot carry a requirement either.

**Optional and required extensions.** An extension is *optional* if a receiver that ignores it still computes the same state: a new field on a location, or a new message variant with no effect on keys. These ride on layers 1 and 2. An extension is *required* if both sides must apply it in step, such as a post-quantum ratchet step (§13). It must not ride as an unknown message type: an older receiver treats it as a Keepalive, advances its ratchet and acknowledges it, and the sender then believes a step landed that did not.

A required extension MUST be gated by a capability both sides have shown, and confirmed in-band before either relies on it:
- **Named, versioned capabilities.** A capability is an identifier with a version (for example `pq-ratchet/1`), not a bit in a fixed field. A side advertises the set it supports, as an authenticated plaintext field inside the session, at most 64 bytes encoded so that a location frame still fits the padded plaintext (§9.1.2). An older client ignores it (layer 1), and a client ignores names it does not know, so a new capability needs no change to the format.
- **Advertise on change.** A client advertises its set when the session starts and again whenever the set changes, such as after an app update. It SHOULD also repeat it at each epoch transition (§5.4), so a peer that missed a message still learns it.
- **Order.** Each advertisement carries a counter that its sender increments at every change and keeps in its session state. The peer's current set is the advertisement with the highest counter, not the last one to arrive: a skipped-key delivery can surface an older one late (§5.3). A sender whose state was rolled back (§5.6.3) restarts from an older counter, so its new advertisements are ignored until the counter passes the old maximum; that only delays a proposal.
- **An advertisement says when to propose, not when to rely.** It can be stale: the peer may have been downgraded to a build that never advertises, or withdrawn it while frames are still queued. So a sender proposes a required extension only after seeing the advertisement, and relies on it only after the peer confirms it, in a frame the peer built after applying it. A stale advertisement then costs an ignored proposal, not a desync: a build that does not know the extension turns the proposal into a Keepalive and never answers, so the proposer MUST tolerate silence and not block on a reply.
- **Sticky once used.** Once a required extension has been confirmed and has changed shared state, a later advertisement without it, or a downgrade, does not turn it off. A session that can no longer continue is re-paired by the user; nothing times out into a re-pair. An advertisement is authenticated only by the ratchet's own keys, so allowing withdrawal would let an attacker who holds a device's state and can break X25519 forge one and strip the extension. Before first use that protection does not exist: such an attacker can also suppress or intercept the proposal itself, so an in-place upgrade cannot evict an attacker who already holds the state. Withdrawing a capability that has not been used just stops proposals.
- **What an extension's specification must say.** Which frame is the first to use the new mode (the switch point, since frames queued before the confirmation are in the old mode), how simultaneous proposals from both sides are resolved, and what a peer that cannot continue does.

Pairing-time gating alone (`protocol_version`, bound into the handshake hash in version 2, §4.5.3) is not enough for this, because a session lives for months and either app may be updated during it. It stays right for a change to the handshake itself. Version 2 does not reserve a capabilities or features field in the handshake transcript, and does not need one.

---

## 6. Group Broadcasting — Per-Friend Keys

### 6.1 The Problem

In Signal's 1:1 model, each party has a single Double Ratchet session. Where has a 1:N model: Alice broadcasts her location to N friends. She must encrypt separately for each friend, because:

1. Different friends may be at different ratchet epochs (e.g., Bob has been offline for 2 hours).
2. Group key schemes (like MLS) require all-to-all consistency. In Where, the "group" is implicitly defined by Alice's friend list and changes as Alice adds/removes friends. There is no need for a full group key agreement round.
3. Using a single group key would mean that any one friend's device compromise exposes Alice's location to everyone — a disproportionate blast radius.

### 6.2 Per-Friend Symmetric Sessions

The recommended approach is straightforward: **Alice maintains one independent ratchet session per friend.**

When Alice sends a location update:
1. She computes the plaintext: `loc = {lat, lng, accuracy, timestamp}`.
2. For each friend `F_i` in her friend list:
   - Derive `MK_i` from Alice→F_i ratchet chain.
   - Encrypt: `CT_i = ChaCha20-Poly1305(key=MK_i, plaintext=loc, aad=buildAad(alice_fp_i, bob_fp_i, msg_num_i, dh_pub_i, ack_remote_dh_pub_i))` where `alice_fp_i` and `bob_fp_i` are the session fingerprints for friendship i (see §8.3).
   - Post to `T_send_i`.
3. The server routes each `(token_i, CT_i)` frame to the corresponding mailbox.

**Bandwidth:** For N friends, Alice sends N encrypted frames per location update. At 30-second intervals with 20 friends and ~100 bytes per ciphertext, this is ~2,000 bytes per update — entirely within mobile data budgets.

**Comparison to group key schemes:**

| Approach | Bandwidth | Blast radius on key compromise | Implementation complexity |
|---|---|---|---|
| Per-friend ratchet (recommended) | O(N) per update | Single friend | Low |
| Signal Sender Keys | O(1) send + O(N) distribute | All current group members | Medium |
| MLS (RFC 9420) | O(log N) tree ops | Single member | High |

Signal's Sender Keys protocol would reduce Alice's outbound bandwidth to O(1) — she encrypts once and sends one ciphertext — but the server must then fan it out, and all members share a forward-ratcheting sender key. One compromised recipient can derive past messages from the shared chain. For Where's small group sizes (typically < 50 friends), O(N) per-friend encryption is the right tradeoff: simpler, stronger blast-radius isolation, no group-state synchronization needed.

MLS (RFC 9420) is the gold standard for large groups and achieves O(log N) key operations. It is also vastly more complex to implement correctly, requires tree state synchronization, and is overkill for groups of tens of users.

**Scalability note:** For N ≤ 50 friends, per-friend encryption is practical — deriving 50 message keys per location update is sub-millisecond on modern mobile hardware, and 20-friend sessions require ~8 KB per 30-second cycle.

### 6.3 Handling Friend Add/Remove

**Adding a friend:** When Alice adds Bob as a friend, she runs the key exchange (§4) and initializes a new ratchet session seeded from the resulting `SK`. There is no effect on other friends' sessions.

**Removing a friend:** Alice removes the ratchet session state for Bob. Since she was encrypting separately for each friend, Bob's removal immediately stops the flow of ciphertext addressed to him. He cannot recover future location updates.

**Important:** Removing Bob does not provide cryptographic protection against Bob's having cached past location updates. If Bob logged Alice's decrypted locations before being removed, there is no technical mechanism to prevent that. This is a property of the application layer (consent model), not the cryptographic protocol.

**Multi-device note:** This design does not address multi-device friend-list synchronisation (deferred to §12). Friend additions and removals are per-device: a user with two devices may have divergent friend lists, causing different friends to receive location from each device. Multi-device support with synchronised friend lists is planned for future work.

---

## 7. Server's Role and Obliviousness

### 7.1 The Mailbox Model

The server's role is strictly limited to acting as a stateless message router for anonymous mailboxes.

1. **Routing Token (T):** A random-looking 16-byte token derived pairwise by clients (§4.2).
2. **Mailbox API:**
   - `PUT /inbox/{token}/{msgId}`: Clients push an encrypted payload into the mailbox. **Idempotent.**
   - `GET /inbox/{token}`: Clients poll for pending payloads. **Non-destructive:** messages are retained until explicitly deleted. The response carries the stored payload bodies only, never the `msgId` each was posted under; a protocol version 2 key offer and closing notice rely on this (§4.5.2 step 4, §4.5.9), so the server MUST NOT add it.
   - `DELETE /inbox/{token}/{msgId}`: Clients confirm receipt of a specific message by its ID. **Idempotent.**
3. **Server Obliviousness:** The server does not know the sender or recipient identity—only the opaque routing token.

**Receive atomicity (§5.4.5):** The three-step GET → save → DELETE sequence ensures that a client crash between receiving messages and persisting session state does not cause permanent token desync. On restart, the unACK'd messages are still available for re-processing from the same session state.

### 7.2 Invariant: Indistinguishable Responses

To prevent a network attacker from learning whether a routing token corresponds to a real relationship, the following invariant is mandatory:

**The server MUST return an identical response body for all token queries where no messages are pending, regardless of whether the token has ever been used.**

There is no "create mailbox" or "register token" step. Mailboxes exist implicitly upon the first `POST`. A `GET` for a non-existent token MUST be indistinguishable at the API level from a `GET` for an empty real mailbox.

### 7.3 Metadata Exposure and Traffic Analysis

The server (or a network attacker) can still observe the timing and frequency of `POST` and `GET` requests for specific tokens. IP correlation can be used to infer relationships over time.

### 7.4 Mitigations

#### 7.4.1 Metadata Obfuscation: Hidden Chain Metadata

Standard Double Ratchet protocols leak the message sequence number (`msg_num`) and length of the previous symmetric chain (`prev_chain_len`) in the unencrypted header. This allows a server to observe activity patterns (e.g., "Alice sent 142 messages in her last 30-minute epoch").

To mitigate this, Where moves all session metadata into the **encrypted envelope header** (§9.1.1):
1. **Encrypted Header:** The envelope header includes `dh_pub`, `ack_remote_dh_pub`, `msg_num`, and `prev_chain_len`.
2. **Post-Decryption Extraction:** The receiver first decrypts the envelope header using the current or next `header_key` and *then* reads the metadata to perform historical gap-filling of the old chain (§5.3).
3. **Cache Storage:** When storing skipped keys for out-of-order delivery, the receiver stores `(MK_n, Nonce_n)` plus an insertion timestamp for age-based eviction. `prev_chain_len` is not included in the AAD (`buildMessageAad`), so it is not retained in the cache entry.

This removes session-related metadata from the server's payload view, but it does not eliminate timing, IP correlation, or polling-pattern leakage.

#### 7.4.2 Payload padding

- **Payload padding (mandatory):** All payloads MUST be padded to a fixed length (512 bytes recommended) before encryption. 256 bytes is insufficient: a JSON location payload plus the 16-byte Poly1305 tag already approaches ~150 bytes, leaving little headroom for variable-length fields. 512 bytes provides comfortable clearance while remaining a small fixed multiple of a cache line.

#### 7.4.3 Polling Strategy

To prevent timing-based social-graph inference, Bob SHOULD poll at a roughly constant rate regardless of whether messages are expected. Polling more frequently when a location update is expected, or less frequently when offline, creates a timing side-channel the server can exploit to infer when friends are actively sharing. Implementations that deviate from constant-rate polling — due to battery optimizations, foreground/background transitions, or movement-triggered updates — increase the risk that the server can infer presence, movement state, or session activity from polling patterns alone.

**Polling cadence is a UX/battery parameter, not a cryptographic one.** The polling interval should be set based on freshness requirements and battery budget. A 60–120 second poll interval provides acceptable location freshness for a mapping application without the battery drain of 10-second polling, and without revealing fine-grained app-foreground state to the server. Recommended default: **60 seconds**.

Bob polls for all of his friendship tokens in a fixed, shuffled order. The shuffle MUST be re-randomised on each poll cycle to prevent ordering-based inference. This, combined with the indistinguishable-response invariant (§7.2), means the server cannot distinguish "polling for a real active friendship" from "polling for a stale or never-used token".

### 7.5 Future: Dummy Token Polling

Because of the indistinguishable response invariant (§7.2), clients can implement **dummy token polling** as a future enhancement. A client polls for random "dummy" tokens alongside real ones. The server cannot distinguish real polls from noise. This significantly raises the bar for traffic analysis and requires no server-side changes to implement.

**Dummy polling is deferred to a future release** and MUST NOT be described as currently available. Cover traffic provides no meaningful privacy benefit until the user base is large enough that dummy polls are indistinguishable from real sessions at the population level; premature deployment creates implementation complexity without the corresponding privacy gain.

---

## 8. Concrete Protocol Recommendation

### 8.1 Key Types and Operations

| Purpose | Algorithm | Key size | Notes |
|---|---|---|---|
| Bootstrap DH (Alice) | X25519 (`EK_A`) | 256-bit | Ephemeral, generated per invite; deleted after SK derivation |
| Bootstrap DH (Bob) | X25519 (`EK_B`) | 256-bit | Ephemeral, generated per QR scan; deleted after SK derivation |
| Ratchet DH | X25519 (`RK`) | 256-bit | Generated per DH ratchet step; private key deleted after DH |
| Root KDF | HKDF-SHA-256 | 256-bit output | Inputs: DH output + current root key |
| Chain KDF | HKDF-SHA-256 | — | Advancing symmetric ratchet |
| Message encryption | ChaCha20-Poly1305 | 256-bit | Per-message key; deleted after use |
| Message authentication | ChaCha20-Poly1305 tag | 128-bit | Included in AEAD output; covers AAD |
| Key exchange KDF | HKDF-SHA-256 | — | `info = "Where-v1-KeyExchange"` (initial SK) |
| Initial routing tokens | HKDF-SHA-256 | 16-byte output each | pair-wise derived from SK and fingerprints (§4.2) |
| Discovery token | HKDF-SHA-256 | 16-byte output | `ikm = discovery_secret` (32-byte random, from the QR payload), `salt = 0x00*32`, `info = "Where-v1-Discovery"` (§4.2) |
| Bootstrap KEM (Alice), v2 only | ML-KEM-768 (`kem_ek`, `kem_dk`) | 1,184-byte encapsulation key; stored as a 64-byte seed | Generated per invite; `kem_ek` posted as a key offer the invite commits to; seed deleted with `EK_A.priv` (§4.5.2) |
| Hybrid `SK`, v2 only | HKDF-SHA-256 | 32-byte output | `ikm = kem_ss ‖ X25519 output`, `salt = discovery_secret`, `info = "Where-v2-HybridSK" ‖ handshake_hash` (§4.5.3) |
| Invite commitment and offer mailbox, v2 only | SHA-256, HKDF-SHA-256 | 32-byte commitment, 16-byte token | `kem_commit = SHA-256("Where-v2-KemCommit" ‖ SHA-256(kem_ek) ‖ close_commit)`, carried in the invite; `kem_offer_token` from `discovery_secret` with `info = "Where-v2-KemOfferToken"` (§4.5.2) |
| Closing notice, v2 only | SHA-256, HKDF-SHA-256, ChaCha20-Poly1305 | 32-byte `close_secret`, 32-byte key | Proves that an invite is closed by revealing `close_secret`, which `kem_commit` commits to; sealed under `K_close` from `discovery_secret` with `info = "Where-v2-CloseKey"` (§4.5.9) |

### 8.2 Session State Per Friend-Pair

Each friendship maintains a standard Double Ratchet state:

```
SessionState {
  root_key:           [32]byte        // current root key
  send_chain_key:     [32]byte        // CK for outgoing messages
  recv_chain_key:     [32]byte        // CK for incoming messages
  send_token:         [16]byte        // token for highest_peer_dh_pub_seen
  recv_token:         [16]byte        // token for current local ratchet key
  send_msg_num:       uint64          // sender chain message number
  recv_msg_num:       uint64          // highest received msg_num in the current epoch (for replay rejection)
  highest_peer_dh_pub_seen: [32]byte  // highest peer DH pub key successfully processed
  local_dh_pub:       [32]byte        // current local ratchet public key
  remote_dh_pub:      [32]byte        // last received remote ratchet public key
  safety_number_ikm:  [32]byte        // SHA-256(lower_EK.pub || higher_EK.pub), §3.4 (stable)
  alice_fp:           [32]byte        // SHA-256(EK_A.pub) (stable)
  bob_fp:             [32]byte        // SHA-256(EK_B.pub) (stable)

  protocol_version:   uint8           // handshake version the session was paired with: 1, or 2 (§4.5);
                                      // in version 2, safety_number_ikm also covers handshake_hash (§4.5.3 step 8)
}
```

The bootstrap public keys `EK_A.pub` and `EK_B.pub` are not kept: the session stores only what is derived from them, the fingerprints and the Safety Number's input `safety_number_ikm` (§3.4, §5.5). Bootstrap keys can still appear as ordinary ratchet state that a later step replaces: Alice's `remote_dh_pub` is `EK_B.pub` until she receives Bob's first new ratchet key, and Bob's `local_dh_pub` / `remote_dh_pub` are `EK_B.pub` / `EK_A.pub` until his first DH ratchet step (§5.5 explains why that leaves the protection intact outside the bootstrap window). Sessions stored by earlier versions held `alice_ek_pub` and `bob_ek_pub`; a client converts them to `safety_number_ikm` when it loads them and writes the session back without the keys. A stored session is accepted in exactly two forms: `safety_number_ikm` with neither legacy field, or both legacy fields without `safety_number_ikm`. Any other combination is contradictory, so it is rejected as malformed, not repaired.

**Note on Alice's Initial State:** Due to the eager ratchet step performed in `aliceProcessInit` (§4.4), Alice's initial session state will already have `isSendTokenPending = true` and `local_dh_pub` set to $A_1$. Bob's initial state remains in Epoch 0 until he receives Alice's first message.

### 8.3 Ratchet Step Functions

**KDF_RK (Diffie-Hellman ratchet step):**
```
(new_root_key, new_chain_key, new_header_key) = HKDF-SHA-256(
    salt = current_root_key,
    ikm  = X25519(dh_priv, dh_pub),
    info = "Where-v1-RatchetStep",
    length = 96
)
```
Output: 96 bytes split as `[0:32] = new_root_key`, `[32:64] = new_chain_key`, `[64:96] = new_header_key`.

**Routing Token Derivation:**

After each DH ratchet step, new routing tokens MUST be derived from the new root key:
```
new_token = HKDF-SHA-256(
    ikm  = root_key,
    salt = null,
    info = "Where-v1-RoutingToken" || sender_fp || recipient_fp,
    length = 16
)
```
Direction is encoded explicitly via the `sender_fp || recipient_fp` ordering in the info field.

A DH ratchet step runs KDF_RK twice (receive sub-step, then send sub-step with the new key pair; Alice's eager ratchet in §4.4 runs only the send sub-step), and each token comes from its own sub-step's root key: `recv_token = RoutingToken(root from the receive sub-step, peer_fp || my_fp)` and `send_token = RoutingToken(root from the send sub-step, my_fp || peer_fp)`. The session keeps the send sub-step's root. So the peer's `send_token`, derived from the root its own send sub-step produced, is the same value as our `recv_token`. The previous `send_token` becomes `prev_send_token` (§5.4.1).

**KDF_CK (symmetric ratchet step):**
```
message_key     = HMAC-SHA-256(key = current_chain_key, data = 0x01)
next_chain_key  = HMAC-SHA-256(key = current_chain_key, data = 0x02)
message_nonce   = HKDF-SHA-256(ikm = message_key, salt = null, info = "Where-v1-MsgNonce", length = 12)
```
The message key is used for AEAD encryption of the payload, and the nonce is derived from it to ensure uniqueness without needing a separate per-message nonce counter in the wire format.

The `dh_pub` is included in the AAD to cryptographically bind the message to the current DH epoch.

### 8.3.1 Ordering, Replay, and Chain Advancement

Each message frame carries a `msg_num` counter. Recipients enforce:

1.  **Replay rejection:** Any frame with `msg_num <= max_msg_num_received` (within the same DH epoch) is dropped, EXCEPT if the key for that message number is present in the **skipped message key cache**.
2.  **Maximum gap:** recipients MUST reject a frame whose same-epoch gap would cause the skipped-key cache to exceed `MAX_SKIPPED_KEYS` (1,000). This pre-check fires before any key derivation begins, bounding the HMAC work a malicious server can force to ~1,000 operations per frame. The server cannot inflate `msg_num` beyond what a genuine sender transmitted (the field is inside the encrypted header), so it can only replay or withhold genuine frames.
3.  **OutOfOrder Support:** If a message is skipped (e.g., recipient receives `msg_num=10` after `msg_num=8`), the recipient advances the symmetric ratchet to `msg_num=10` and stores the intermediate message keys in a bounded cache (1,000 entries, `MAX_SKIPPED_KEYS`). The bound is sized to comfortably absorb a full `MAX_MESSAGES_PER_POLL = 500` backlog with headroom.

    **Cross-epoch gap-filling:** when a new-DH-epoch frame arrives, the receiver also fills in skipped keys for the *previous* epoch's chain up to `prev_chain_len`. This fill counts toward the same `MAX_SKIPPED_KEYS` admission check as same-epoch gaps: if the existing cache plus the new same-epoch gap plus the previous-chain gap would exceed `MAX_SKIPPED_KEYS`, the frame is rejected before any derivation (no eviction).
4.  **Transactional Commitment:** The receiving state (receiving chain, root key, skipped keys) MUST only be updated if the message AEAD authentication succeeds. The receiving state MUST not be committed earlier.

    *Exception:* if the header authenticated but the body AEAD failed, the receiver MUST still advance `recv_msg_num` and the chain key. Without this, a server-dropped message and a server-corrupted message would leave different ratchet states, causing permanent DH desync. The failed message's key MUST NOT be cached — caching it confers no robustness benefit (a server willing to corrupt a message can equally drop it) and unnecessarily extends the key's lifetime. The committed state MUST be exactly what a drop followed by a later good frame would produce: for a new-epoch frame this includes the DH ratchet (both sub-steps, with no further send-side ratchet pending) and the cross-epoch gap-fill above. The same applies when the body authenticates but its plaintext is malformed (bad padding or undecodable): the frame came from the peer, so its state advance is committed and the message is discarded. Such soft-failed frames count as authenticated peer activity (they confirm a new pairing and refresh the last-received time) but not as delivery, and they are ACKed: a mailbox ACK is receiver-side transport cleanup only. Senders never read the receiver's mailbox, so an ACK is never a delivery signal, and a soft-failed frame is indistinguishable to the sender from a server-side drop.
5.  **Epoch Transition:** When a message with a new `dh_pub` is received, the `msg_num` counter resets to 0 (so the first message in the new epoch has `seq == 1`). After the batch, every skipped message key whose frame no later batch can open MUST be dropped (§5.3, "Scope"); that includes every key from an epoch older than the *previous* one. The initial `recv_msg_num` is 0; the replay check is `seq <= recv_msg_num`, so seq=1 is accepted.
6.  **Across-Epoch Replay:** Recipients hold only two receive header keys at any time — the current epoch's `header_key` and the next epoch's `next_header_key`. The previous epoch's receive header key is discarded on DH ratchet (`Session.performDhRatchet`). A replayed frame from a retired epoch therefore fails `tryDecryptHeader` and is dropped before any ratchet logic runs, with no dedicated `retired_dh_pubs` set required. Within-epoch replay is caught by the `msg_num <= recv_msg_num` check plus the single-use skipped-key cache.


---

## 9. Wire Format

All messages are JSON-encoded. Every message MUST include a top-level `"v"` field set to the current protocol version (currently `1`; in proposed version 2 the invite, `KemKeyOffer`, `InviteClosed` and `KeyExchangeInit` carry `2` while session frames keep `1`, §4.5.7). A `KeyExchangeInit` with a `"v"` above the supported maximum is rejected (`aliceProcessInit`); session frames are not checked this way (§5.7.3).

**PROTOCOL_VERSION encodings:** the version field appears in three distinct contexts with different byte widths, each serving a different purpose:
- **JSON `"v"` field** (integer `1`): outer versioning. Only `KeyExchangeInit` checks it today. For session frames the header version byte and the AAD version are the checks that are enforced (§5.7.3).
- **Encrypted header** (1 byte, `0x01`, offset 0 of the 82-byte header plaintext): checked after header decryption to catch version mismatches inside the sealed envelope.
- **Body AAD** (4 bytes big-endian, `0x00000001`): bound into the AEAD tag, ensuring the version is authenticated as part of the message integrity check.

On a session frame, the header byte and the AAD version must agree for a valid message. The different widths are intentional: the header byte is space-constrained (fixed 82-byte plaintext); the AAD uses a 4-byte int for straightforward serialization.

### 9.1 Encrypted Location Frame

The mailbox payload for a standard location update is a JSON object with `type: "EncryptedMessage"`. Metadata (`dh_pub`, `msg_num`, `ack_remote_dh_pub`, etc.) is hidden within an encrypted `envelope` to prevent server correlation.

```json
{
  "type": "EncryptedMessage",
  "v": 1,
  "envelope": "base64(...)",
  "ct": "base64(...)"
}
```

#### 9.1.1 Envelope Structure

The `envelope` is a 110-byte binary blob consisting of:
1. **Nonce (12 bytes)**: A random nonce used for header encryption.
2. **Encrypted Header (98 bytes)**: ChaCha20-Poly1305 ciphertext of the metadata.

**Header Plaintext (82 bytes):**
- `PROTOCOL_VERSION` (1 byte, `0x01`)
- `dh_pub` (32 bytes): sender’s current DH public key.
- `ack_remote_dh_pub` (32 bytes): the newest peer DH public key for which at least one message has been successfully authenticated and committed to session state (see §5.4.3).
- `msg_num` (8 bytes, big-endian Long): sender chain message number.
- `prev_chain_len` (8 bytes, big-endian Long): length of the previous sending chain.
- `flags` (1 byte): reserved. Senders set `0x00` and receivers ignore it. (A `TRANSITION` flag, `0x01`, was once planned; it is not used: an epoch's transition frame is the one with `msg_num` 1, §5.4.1.)

The header is encrypted using the current `header_key` derived from the DH ratchet.

**AAD for Header:**
- `alice_fp` (32 bytes): Alice's session fingerprint (constant for the lifetime of the session).
- `bob_fp` (32 bytes): Bob's session fingerprint (constant for the lifetime of the session).

This binds each header ciphertext to its session, preventing a party who has obtained a header key from detaching and re-attaching headers across sessions.

#### 9.1.2 Ciphertext (ct)

The `ct` field contains the ChaCha20-Poly1305 ciphertext of the location payload, plus a 16-byte authentication tag.

**AAD for Ciphertext:**
- `AAD_PREFIX` ("Where-v1-Message")
- `PROTOCOL_VERSION` (4 bytes big-endian, `0x00000001`)
- `sender_fp` (32 bytes)
- `recipient_fp` (32 bytes)
- `msg_num` (8 bytes, big-endian uint64)
- `dh_pub` (32 bytes)
- `ack_remote_dh_pub` (32 bytes)

Implementations MUST parse the `msg_num` field as a uint64 integer and serialize it as 8 bytes in big-endian order for AAD computation. Never hash the decimal JSON string directly.

Note that even though metadata is hidden from the server in the envelope, the client uses the *decrypted* values to verify the body AAD, ensuring the body and header are cryptographically bound together.

**Plaintext (before encryption):**
The plaintext is a JSON object. All plaintext payloads MUST be padded to a fixed 512-byte length **before** encryption. The padding is included in the plaintext and authenticated by the AEAD tag.

**Padding rule:** append `0x80` immediately after the last byte of plaintext, then fill the remaining bytes with `0x00` to reach 512 bytes. The plaintext MUST be at most 511 bytes (at least one `0x80` byte is always required). Implementations MUST reject plaintexts of 512 bytes or more at encode time.

**De-padding rule:** scan backwards from the end of the decrypted 512-byte buffer. Skip `0x00` bytes. The first non-zero byte MUST be `0x80`; everything before it is the plaintext. Reject (throw) if no `0x80` marker is found or if any non-`0x00` byte is encountered before the marker.

Every plaintext object carries a string `"type"` discriminator identifying its variant. Receivers MUST dispatch on `"type"` and MUST treat any unknown value as a Keepalive (see §5.7.3 for the forward-compatibility contract). Receivers MUST also accept the legacy schemas defined below for backwards-compatibility.

For a **Location Update** (`"type": "loc"`):
```json
{
  "type": "loc",
  "lat": 37.7749,
  "lng": -122.4194,
  "acc": 15.0,
  "ts":  1711152000,
  "precision": "FINE",
  "stationary": false
}
```
*   `precision` (string, optional): One of `"FINE"` (exact) or `"COARSE"` (rounded to ~1.1km). If absent, defaults to `"FINE"`.
*   `stationary` (bool, optional): When `true`, signals that the sender is parked and may go quiet (see §5.7.1). Senders SHOULD omit the key entirely when `false` to minimize on-wire entropy. Absent ⇒ `false`.
*   `lat`, `lng`, `acc` and `ts` are required. A Location missing one, or with a coordinate or accuracy that isn't a finite number (e.g. `1e999`, `NaN`), is decoded as a Keepalive.

For a **Keepalive** (`"type": "ka"`):
```json
{ "type": "ka" }
```
or, while the sender isn't sharing with the recipient, restating the stop in force (§5.7.2):
```json
{ "type": "ka", "stopped": 1711152000 }
```
*   `stopped` (int, optional): the `ts` of the sender's latest `StoppedSharing` to this recipient. A value that isn't an integer is ignored (a plain Keepalive).

For a **Stopped-Sharing** notice (`"type": "stop"`):
```json
{
  "type": "stop",
  "ts": 1711152000
}
```
*   `ts` (int): Sender's wall-clock at the moment sharing was stopped, or one second after the last `Location` sent to that peer if that is later (§5.7.2). The recipient uses this to render the terminal state ("stopped sharing at HH:mm"). See §5.7.2 for sender obligations after emitting this message.

Senders MUST emit the `"type"` field on every plaintext message. Receivers MUST dispatch on it, treating any unrecognized value as a Keepalive (§5.7.3).

### 9.2 Poll Request (Bob → Server)

Bob retrieves pending messages by performing a `GET` request to his pairwise receive token: `GET /inbox/{hex(recv_token_T)}`. There is no JSON payload for the poll request itself.

The receiver polls **exactly one token per cycle** — the current `recv_token`. Epoch transitions are handled entirely on the send side (§5.4.1): the sender's transition-message rule routes the first new-epoch message onto the token the receiver is already polling, so the receiver naturally observes the new `dh_pub`, ratchets forward, and switches its polling target without needing a two-token window.

The server returns a JSON array of `MailboxPayload` objects, or an empty array `[]` if no messages are pending (§7.2).

### 9.3 KeyExchangeInit

**KeyExchangeInit** (Bob → Alice, posted to discovery token). Field names below match `KeyExchangeInitPayload` (`MailboxMessage.kt`) and its `@SerialName` annotations:
```json
{
  "v":                1,
  "type":             "KeyExchangeInit",
  "ek_pub":           "<base64, Bob's X25519 ephemeral public key>",
  "key_confirmation": "<base64, HMAC-SHA-256(K_confirm, \"Where-v1-Confirm\" || EK_A.pub || EK_B.pub)>",
  "encrypted_name":   "<base64, 12-byte nonce || ChaCha20-Poly1305 ciphertext>"
}
```
*   `v` (int): protocol version.
*   `ek_pub` (bytes): Bob's ephemeral X25519 public key, `EK_B.pub`.
*   `key_confirmation` (bytes): proves Bob derived the same `SK` as Alice (§4.4).
*   `encrypted_name` (bytes): Bob's suggested display name, AEAD-encrypted — not sent in plaintext. `nonce (12 bytes) || ChaCha20-Poly1305-Encrypt(key = K_name, nonce, plaintext = UTF-8(suggested_name), aad = EK_A.pub || EK_B.pub)`, where `K_name = HKDF-SHA-256(ikm=SK, salt=null, info="Where-v1-SuggestedName", length=32)` (§4.4).

Alice MUST verify `key_confirmation` and decrypt/verify `encrypted_name` before accepting the session. Abort and discard if either fails.

**Protocol version 2** (§4.5): `"v": 2`, one more field, and key confirmation over the KEM transcript:
```json
{
  "v":                2,
  "type":             "KeyExchangeInit",
  "ek_pub":           "<base64, EK_B.pub>",
  "kem_ct":           "<base64, ML-KEM-768 ciphertext to Alice's kem_ek, 1088 bytes>",
  "key_confirmation": "<base64, HMAC-SHA-256(K_confirm, \"Where-v2-Confirm\" || handshake_hash)>",
  "encrypted_name":   "<base64, as in version 1, under K_name from the hybrid SK>"
}
```
Alice also checks that `v` matches her invite's `protocol_version` and that `kem_ct` is 1,088 bytes (§4.5.4).

**KemKeyOffer** (protocol version 2 only; Alice → Bob, posted to `kem_offer_token` under a random `msgId` when the invite is created, §4.5.2 step 4):
```json
{
  "v":      2,
  "type":   "KemKeyOffer",
  "kem_ek": "<base64, Alice's ML-KEM-768 encapsulation key, 1184 bytes>",
  "close_commit": "<base64, SHA-256(\"Where-v2-CloseCommit\" || close_secret), 32 bytes>"
}
```
The offer has no body `msgId`, and a reader MUST NOT require one. A body `msgId` would show an invite holder, who can read the offer mailbox, the offer's random `msgId`, and so let them delete it (§4.5.6). Decoding is not the problem (the subclasses default `msgId`). The reference encoder writes it (`encodeDefaults`), and the reference `post` builds the path from the payload's own `msgId`, so posting the offer that way would put its id in the body. An implementation must not serialize `msgId` on the offer, and must pass the path `msgId` to the post call separately from the payload. Bob accepts it only if `SHA-256("Where-v2-KemCommit" || SHA-256(kem_ek) || close_commit)` equals the invite's `kem_commit` (§4.5.3).

**InviteClosed** (protocol version 2 only; Alice → any scanner, posted to `kem_offer_token` under a random `msgId` when the invite closes before it expires, §4.5.9):
```json
{
  "v":      2,
  "type":   "InviteClosed",
  "notice": "<base64, 12-byte nonce || ChaCha20-Poly1305 ciphertext of 96 bytes, 124 bytes in all>"
}
```
Like the offer, it has no body `msgId`, and readers never acknowledge it.

A version 2 client that sends a version 1 `KeyExchangeInit` (§4.5.7) MUST omit `kem_ct` entirely rather than send it as `null`.

---

## 10. Server Changes

### 10.1 Server Architecture

| Component | Design |
|---|---|
| Routing Model | **Anonymous Mailboxes.** Routes opaque `EncryptedLocation` payloads by pairwise routing tokens (T). No userid-based addressing. |
| Client Interaction | **Registration-less.** Clients poll `GET /inbox/{token}` and post `POST /inbox/{token}`; the server has no knowledge of user identity. |
| Persistent store | **Opaque Payload Buffer.** Durable buffer of encrypted payloads indexed by routing token T, retained for 90 days unread (§10.2). |
| Metadata Exposure | **Obfuscated.** Routing tokens are pairwise and random-looking; social graph is hidden from the server. |

### 10.2 Routing Table

The server maintains a persistent map of **mailboxes** indexed by 16-byte routing tokens. Mailboxes are durable across server restarts.

1. **PUT /inbox/{token}/{msgId}:**
   - Push the payload into the corresponding queue if `msgId` hasn't been seen yet.
   - If `msgId` has been seen, return `204 No Content` without adding to queue (Idempotent).
   - Keep each session frame (`type` `EncryptedMessage`) for `MAILBOX_RETENTION_SECONDS` (90 days) unless it is deleted first; keep any other payload (`KeyExchangeInit`, a version 2 `KemKeyOffer` or `InviteClosed`, or an unrecognized type) for at most 7 days. A `KemKeyOffer` or `InviteClosed` MUST be kept for at least 7 days from its first write, unless deleted: invite expiry (§4.5.2 step 3) and the closing notice (§4.5.9) rely on that lower bound. This is a server retention policy, not a cryptographic guarantee, and the 90 days are the longest a device can be away: past it, a transition frame (§5.4.1) it never read may have expired, and the session needs a re-pair. Within it nothing expires, so a returning device reads its backlog in order.
   - Keep the record that `msgId` was seen for 7 days, independently of the message. It only has to cover retries, and it is the one record kept after a message is read (§2.1.1). A retry whose message is still queued MUST NOT queue it again, even when its record has expired. A retry after both have gone queues it again; the receiver drops that copy as a replay (§8.3.1).
   - The server MUST durably persist the payload before returning `204 No Content`. Clients treat any non-2xx response as delivery failure and retain the outbox for retry.
   - "Durably" holds within one store generation (item 4): a store restored from a backup or rolled back may have lost acknowledged posts, and it then reports a new generation.
   - Whatever a store loses, it MUST NOT keep a post's dedup record (item 1) while losing the post itself before it was acknowledged. Writing the post no later than its record, and restoring from a consistent point in time, is enough. Otherwise the record would turn a recovering re-PUT (§5.4.6) into a no-op.

2. **GET /inbox/{token}:**
   - Return up to 50 messages from the front of the queue. **Does not delete them.**
   - **Empty-Response Invariant:** The server MUST return an identical response body for non-existent tokens. Server implementations SHOULD minimize timing differences between "hit" and "miss" cases. A server that does not will increase the risk of token-existence oracle attacks, allowing a metadata-analyzing adversary to confirm whether a given token has ever been used and thereby partially reconstruct the social graph.

3. **DELETE /inbox/{token}/{msgId}:**
   - Remove the specific message by ID from the queue. **Idempotent.**

4. **Store generation.** A server that tracks generations sends a `Where-Store-Generation` header with every response to a mailbox request: an opaque string of at most 64 characters, the same for every client and every token.
   - The server MUST change it whenever the store may have lost a post it acknowledged: a restore from a backup, a rollback to an older store, or a move to a different store.
   - It SHOULD come from something the restore itself replaces, not an operator's action: a restore that depends on someone remembering to change it fails silently when they don't. It MUST NOT be a value only kept in the store's data, since a restore brings the old value back with the data. (A DynamoDB table's id changes with every restore; a value in the database works if the same step that restores the database rewrites it.)
   - Every server instance sharing one store MUST report the same value at the same time. Otherwise clients routed between instances would see it change on every request.
   - It SHOULD NOT change it otherwise. Every change makes every client re-PUT its kept frames (§5.4.6), and a frame whose dedup record has lapsed is queued again, on a token its receiver may no longer poll, until retention. So a new value per process start is too often for a server that stops when idle.
   - A server with no generation sends no header.
   - A client compares the value with the one returned with each kept copy's last PUT (§5.4.6). A response without the header, after the client has seen one, counts as a change: it may come from an older server that doesn't know about generations.

The server exposes the mailbox API: `PUT /inbox/{token}/{msgId}`, `GET /inbox/{token}`, and `DELETE /inbox/{token}/{msgId}`.

### 10.3 Server Cannot Decrypt or Link

With this design, and assuming only the advertised mailbox API and payload encryption:
- The server has no knowledge of any session keys or identity keys.
- The server does not know the sender or recipient identity—only the opaque routing token.
- A full server compromise reveals only the timing and frequency of anonymous posts and polls. Social graph and content remain hidden.
- Location and keepalive messages are padded to the same fixed size (512 bytes), so the server cannot distinguish them based on message length.

---

## 11. Cryptographic Primitives Summary

| Primitive | Algorithm | Purpose | Library |
|---|---|---|---|
| Asymmetric key agreement | X25519 (ECDH) | Diffie-Hellman key exchange at bootstrap and each DH ratchet step | libsodium / Tink / CryptoKit |
| Symmetric encryption | ChaCha20-Poly1305 (IETF) | Encrypt location payloads and control messages (AEAD) | libsodium |
| Key derivation (KDF_RK) | HKDF-SHA-256 | Derive new root key and chain key from DH output | common Kotlin over platform HMAC |
| Chain KDF (KDF_CK) | HMAC-SHA-256 + HKDF-SHA-256 | Advance symmetric ratchet: `MK = HMAC(CK, 0x01)`, `CK' = HMAC(CK, 0x02)`, `nonce = HKDF(ikm=MK, info="Where-v1-MsgNonce", length=12)` | platform HMAC |
| Suggested name KDF | HKDF-SHA-256 | Derive name encryption key `K_name` from shared secret `SK` | common Kotlin over platform HMAC |
| Suggested name encryption | ChaCha20-Poly1305 (IETF) | Encrypt/decrypt suggested name during key exchange | libsodium |
| Session auth | HMAC-SHA-256 | Authenticate `KeyExchangeInit` key confirmation | javax `Mac` (JVM/Android), CommonCrypto `CCHmac` (iOS) |
| Hash / fingerprint | SHA-256 | Session fingerprints (`alice_fp`, `bob_fp`), safety number, discovery token | libsodium |
| Random number generation | OS CSPRNG | Ephemeral key generation | libsodium `randombytes_buf` (OS CSPRNG) |
| Key encapsulation (v2 only) | ML-KEM-768 (FIPS 203) | Hybrid bootstrap (§4.5) | Chosen and recorded in [crypto-backend.md](crypto-backend.md); must run on JVM, Android and iOS, take caller-supplied randomness (the transcript replays it, and production supplies it from the protocol's `Rng`, §4.5.7) and pass the Wycheproof / NIST ACVP ML-KEM vectors |

**Library recommendations:**
- **Kotlin Multiplatform:** Use [ionspin/kotlin-multiplatform-libsodium](https://github.com/ionspin/kotlin-multiplatform-libsodium) for X25519, ChaCha20-Poly1305 and SHA-256; HMAC-SHA-256 is the platform's (javax `Mac`, CommonCrypto). See [crypto-backend.md](crypto-backend.md) for why, the pinned versions, and how each is tested (Wycheproof on both platforms). Libsodium provides a unified API across JVM, Android, and iOS, eliminating platform-specific implementation variance. All crypto operations are common-code `expect/actual` implementations.
- **Android / Kotlin:** Libsodium bindings use `libsodium.so` (statically linked). Store root keys in Android Keystore where supported; a Keystore-backed wrapper key can protect the master key material.
- **iOS / Swift:** Libsodium bindings use the native `libsodium` framework (iOS includes sodium.dylib). Key material persists in the Secure Enclave-backed Keychain. SwiftUI calls the KMP shared module for crypto operations.

### 11.1 Test Vectors (Normative Examples)

[`shared/src/commonTest/resources/vectors/where-v1-transcript.json`](../shared/src/commonTest/resources/vectors/where-v1-transcript.json) is the normative example of this protocol. It is the normative fixture for wire formats, encodings and derivations: where this document and the transcript disagree about those, the transcript records what interoperating clients do, and the document has a bug. It is not the authority on security properties (when a message may be discarded, what an ack may delete, which keys may be kept). A transcript reproduces whatever the reference implementation does, including a bug, so those properties are stated in this document and checked independently of it (by the reference implementation's conformance, schedule-interleaving and atomicity tests); a disagreement about one is settled by deciding which side is wrong, not by deferring to the transcript.

The transcript is one pairing run through the protocol's pure step function (`ProtocolCore.step(state, event, now, rng)` in `shared/.../e2ee/ProtocolCore.kt`) with a fixed clock and a seeded RNG for each party. The file defines the RNG; reproducing the draws also takes the order the reference implementation makes them in (per party: the invite key pair, then the discovery secret; on a scan, the key pair, then the name nonce; on a send, the header nonce; on a DH ratchet, the new key pair). Each step records the event, the effects (mailbox puts with their exact wire bodies and whether the sender keeps them past delivery, §5.4.6; acks, deliveries, cancelled transition frames, retired tokens) and the party's state afterwards. It covers:

- the invite (§4.2: QR payload, discovery secret and token, the inviter's ephemeral key), the `KeyExchangeInit` (§9.3), and `SK` with both sides' initial root, chain and header keys and routing tokens (§4.4);
- frames in each direction, every side's receive of a new DH key being a ratchet with a routing-token rotation, the transition frame on the old token (§5.4.1) and its send-side retirement (§5.4.3); Alice sends in three epochs, Bob in two;
- out-of-order delivery: a skipped key cached and later used (§5.3, §8.3.1(3)), a replay that is still acked (§5.4.4), and a batch sorted by sequence before decryption;
- a corrupted body (committed and acked but not delivered, §8.3.1(4)) and a non-frame payload on a session mailbox (acked unread);
- Location (with and without `stationary`), StoppedSharing and Keepalive plaintexts (§5.7, §9.1.2).

`GoldenTranscriptTest` replays it on the JVM and on the iOS simulator: feeding each step the recorded inputs must reproduce the recorded outputs byte for byte, and generating it from scratch must reproduce the file. That only shows reproducibility, so `SpecConformanceTest` checks the file against this document instead: it recomputes the handshake (§4.2, §4.4), every DH ratchet, header-key and token rotation, and every chain step (§8.3) from the formulas here, using only the raw primitives and the info strings as written here, and checks that what is delivered is what was sent, once, and that token effects match the state. The keys in the file are public test values: never treat it as a recording of a real session. The transcript is versioned with this document: a change that alters it is a protocol change, which regenerates the file (`WHERE_WRITE_VECTORS=1 ./gradlew :shared:jvmTest --tests '*GoldenTranscriptWriter*'`), bumps `vectors_version` (`GoldenTranscript.VECTORS_VERSION`, which writes it into the file) and the version named at the top of this document, and bumps `protocol_version` if old and new clients no longer interoperate.

---

## 12. Comparison with Signal Protocol (libsignal)

While this protocol shares the core **Double Ratchet** design with Signal, it makes several deliberate architectural departures to optimize for anonymous location broadcasting and decentralized identity.

### 12.1 Identity and Handshake (No X3DH)

- **Signal:** Uses **X3DH** (Extended Triple Diffie-Hellman) which relies on long-term **Identity Keys (IK)** and a central server to host Signed Prekeys and One-time Prekeys. This enables asynchronous session establishment (Alice can message Bob even if he is offline).
- **Where:** Uses an **ephemeral-only bootstrap handshake**. There are no long-term identity keys. "Identity" is scoped to a single friendship session ("Session as Identity"). This eliminates the need for a central PKI or prekey server and ensures that no stable device identifier is ever exposed to the server. Key exchange is synchronous and out-of-band (QR code or secure link).

### 12.2 Cryptographic Primitives (ChaChaPoly vs AES-GCM)

- **Signal:** Modern libsignal implementations primarily use **AES-256-GCM** for message encryption. AES-GCM is hardware-accelerated on most modern desktop and mobile CPUs (AES-NI).
- **Where:** Uses **ChaCha20-Poly1305 (IETF)** for all AEAD operations (both payload and header envelope). ChaCha20 is generally faster and more secure in software-only implementations (preventing timing attacks) and is often preferred for mobile battery efficiency in the absence of specialized AES hardware.

### 12.3 Metadata Protection and Routing

- **Signal:** Historically identified users by stable identifiers (phone numbers, now UUIDs). "Sealed Sender" was added later as an extension to hide the sender from the server.
- **Where:** Metadata protection is integrated into the base protocol.
    - **Header Encryption:** Every message uses an **Encrypted Envelope** that hides the DH public key, message number (`msg_num`), and previous chain length (`prev_chain_len`) from the server.
    - **Dynamic Routing:** Instead of stable user IDs, Where uses **Pairwise Routing Tokens** derived from the session root key. These tokens rotate automatically with the DH ratchet, making it impossible for the server to correlate message *content* across epochs without session state. Cross-epoch correlation at the IP level remains possible: the same client IP that was polling T_old will begin polling T_new in the next cycle. This is a metadata limitation acknowledged in §2.3 and §7.3, not a content-layer weakness.

### 12.4 Group Messaging (Sender Keys vs Per-Friend)

- **Signal:** Uses **Sender Keys** for efficient group messaging. Alice encrypts her message once and the server fans it out. This is O(1) bandwidth for the sender but shares a symmetric chain among all group members.
- **Where:** Uses **Per-Friend Symmetric Sessions**. Alice encrypts a separate ciphertext for each friend (O(N) bandwidth). For small groups (tens of friends), this provides superior blast-radius isolation: a compromise of one friend's device only exposes Alice's location to that friend, with no impact on the security of her sessions with others.

### 12.5 Post-Quantum Resistance

- **Signal:** Recently introduced **PQXDH** and **SPQR**, incorporating Kyber into the initial handshake and ratchet to provide post-quantum confidentiality.
- **Where:** Version 1 relies entirely on X25519 (ECDH). Version 2 (proposed, §4.5) makes the bootstrap secret a hybrid of X25519 and ML-KEM-768, in the spirit of PQXDH. Where has no prekey server, so the inviter posts its KEM key to a mailbox derived from the invite, and the invite commits to the key in 32 more bytes. Like PQXDH without SPQR, it gives post-quantum confidentiality but not post-quantum post-compromise security (§4.5.6, §13, item 2).

### 12.6 Safety Numbers

- **Signal:** Safety Numbers are derived from long-term Identity Keys and are stable across the lifetime of the user's account.
- **Where:** Safety Numbers are **session-scoped**. They are derived from the ephemeral keys used at bootstrap. A device reset or a session re-pairing results in a new Safety Number, reflecting the transient nature of identity in the protocol.

---

## 13. Open Questions and Future Work

1. **Cross-Device Signing.** The protocol currently scopes identity to a single primary device. A future extension would allow the old device to sign the new pairing's Safety Number, allowing contacts to auto-migrate trust without re-adding the friend.

2. **Post-Quantum Cryptography.** Post-quantum confidentiality is proposed for protocol version 2 (§4.5). Still open:
   - **A post-quantum ratchet** (such as Signal's SPQR), so that post-compromise healing also holds against an adversary who can break X25519. The cost is about a kilobyte per KEM step, so a sparse schedule (one KEM step every N epochs, or per day) is likely the right shape for a battery-bound location app. The key schedule needs no change for it now. How such a ratchet combines with the DH ratchet (a second input to `KDF_RK`, or a parallel ratchet mixed into the message keys, as SPQR does) is left open here, and it would be negotiated in-session and gated as a required extension (§5.7.3).
   - **In-place upgrade of version 1 sessions** by a one-time hybrid (X25519 + ML-KEM) ratchet step negotiated inside the session, instead of a re-pair.
   - **ML-KEM-1024**, if CNSA 2.0 compliance is ever wanted. It would replace ML-KEM-768, with a 1,568-byte encapsulation key and a 1,568-byte ciphertext. Version 2 uses ML-KEM-768 (it matches X25519MLKEM768), and the sizes in this document assume it. Moving to 1024 after the golden transcript exists is a protocol change.

3. **Multi-Device Support.** Full session synchronization across multiple devices (e.g., phone and tablet) is a complex challenge planned for future work.

4. **Session Expiry and Staleness Handling.** If Alice stops sharing (app uninstalled, account deleted, extended offline period), Bob's client continues polling indefinitely against a token that will never receive new messages. Two heuristics, neither a protocol retirement rule, give the user a signal:
   - `FriendEntry.isStale`: nothing received for more than `INACTIVITY_PAUSE_SECONDS` (7 days). The client stops routine sends to that friend (Locations and Keepalives; a StoppedSharing still goes, since they can come back and read the Locations before it) and shows them as inactive, but keeps polling, and the flag clears when anything arrives. This doesn't stop recovery: the frames sent before the pause stay on the server for the retention (§10.2), so a friend who comes back reads them and replies. A client MUST send a stale friend one Keepalive if it has sent them nothing since they went stale (`lastSentTs < lastRecvTs + INACTIVITY_PAUSE_SECONDS`): just after the pause if it was running, or on its first poll back if it wasn't. Without it, two friends whose apps were both stopped across the pause each come back to find nothing, see the other as stale, and never send again. It is one frame per pause.
   - `FriendEntry.mayNeedRepair`: no frame for nearly the server's retention (`MAILBOX_RETENTION_SECONDS` minus 2 days), judged from a poll made after that point. What the friend needs from us has probably expired, so the client suggests a re-pair. Polling still doesn't stop, and the flag clears if anything arrives.

