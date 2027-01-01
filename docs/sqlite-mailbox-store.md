# SQLite mailbox store

Status: proposal, not implemented. Reviewed by a fresh-context agent and the advisor (see
[Review notes](#review-notes)).

## Summary

Replace the DynamoDB mailbox store with a SQLite database on a Fly volume in the server's own
process, continuously backed up to Cloudflare R2 with Litestream. DynamoDB bills every write, so
its cost grows with traffic: about $18/month in December 2026 and rising. SQLite on a volume costs
a few dollars a month, and that doesn't grow with traffic until the server outgrows one machine.

The server already runs as exactly one process (`max_machines_running = 1`), and its locking and
caches depend on that, so SQLite gives up no scaling we have today. What it costs:

- **A new operational piece:** the volume and its backups.
- **Weaker durability:** a restore loses the last few seconds of acknowledged posts. Today that
  can permanently break a friendship direction, so this plan pairs the switch with a client
  change (the [transition keep](#transition-keep-the-client-change)) that makes such losses heal.
- **A new place deleted data lingers:** the backups, which the spec's retention section must
  cover.

## Why

**Cost.** DynamoDB is about 95% of the AWS bill:

| Month | DynamoDB | Notes |
|---|---|---|
| Oct 2026 | $46.68 | before compact payloads (#462) |
| Nov 2026 | ~$17.4 | |
| Dec 2026 | ~$18.0 | $15.79 writes, $2.17 reads |

Daily cost rose from ~$0.43 to ~$0.60 over December as posts grew from ~100k/day to ~150k/day.
Each post costs about 5 write units: the message put and delete, the same two on
`postedAt-index`, and the dedup record. The ways to trim that within DynamoDB each help once but
keep per-write billing:

- **Provisioned capacity and the free tier (25 units):** doesn't fit. In late December the
  messages table and its index each peaked at 30–53 write units/s in a minute (p99 about 12/s).
- **Dropping `postedAt-index`:** saves about 40% of writes, but costs a full-partition read on
  every poll of a backlog.
- **Fly's Upstash Redis:** pay-as-you-go ($0.20 per 100k commands) would be about $60/month at
  this traffic. The fixed plans ($10/month for 250 MB, $20 for 1 GB) are flat but close to
  today's bill, and the data is ~260 MB now.

**Operations.** The DynamoDB store carries a lot of code that exists only to keep the bill down or
to work around an eventually consistent index:

- the compact payload layout and its rollout flag;
- the in-process queue-depth cache and its daily re-count;
- the empty-poll negative cache and its post-quiet window;
- two plain puts instead of a transaction (transactions bill double);
- the throughput caps and the 503 mapping for throttling.

With a local database most of that goes away (see [What gets simpler](#what-gets-simpler)).

## Cost

| | DynamoDB today | SQLite on Fly |
|---|---|---|
| Storage | free (~260 MB, under 25 GB) | volume at $0.15/GB-month: 2 GB is $0.30 |
| Per request | ~$0.60/day at 150k posts/day, linear in traffic | none |
| Backups | none (PITR is off on both tables) | Litestream to R2, see below |
| Machine | 512 MB | may need 1 GB (+$2–3/month); measure first |

**Litestream's cost depends on config, not traffic.** It uploads changes every `sync-interval`
(default **1 s**) whenever the database changed, which at our write rate means always. That's
~2.6M uploads a month, about $14/month on S3: as much as DynamoDB costs today. We'll set:

- `sync-interval: 10s`: ~260k uploads a month. This is also the backup lag
  (see [Durability](#durability)).
- The L1 compaction level (default 30 s, another ~86k uploads a month) raised to a few minutes.
  L2 (5 min) and L3 (1 h) add little.

**Backup target: Cloudflare R2.**
- **Free tier:** 10 GB of storage, 1M Class A operations (writes) and 10M Class B operations
  (reads) a month, with no egress fees, so a restore is free.
- **Fit:** it speaks the S3 API Litestream uses, and EU-jurisdiction buckets (a `.eu.` endpoint)
  keep the data in the EU.
- **Cost:** a second vendor account. But once DynamoDB is gone, the server needs no AWS credentials
  at all.
- **To verify:** R2 bills `ListObjects` as Class A, and Litestream's L0 retention check runs every
  15 s. Measure the real monthly Class A count in the idle-infrastructure step before calling it
  free. At worst it's a few dollars.

**So is it always cheaper?** At any traffic one machine can serve, yes. It's roughly $0.30–3 a
month flat, against DynamoDB growing linearly from $18. The exceptions are a misconfigured
Litestream (the 1 s default) and growth past one machine (see [Scaling](#scaling)), which is far
off.

## Design

### Storage

- **Driver:** `org.xerial:sqlite-jdbc`, pinned in the version catalog. Today it arrives only
  transitively, through `sqldelight-sqlite` in tests. Plain JDBC is enough for a handful of queries
  and avoids a code generator in the server.
  - The runtime image is Alpine (musl). Check that the driver's bundled native library loads
    there, and that its extraction directory (`java.io.tmpdir`, or `org.sqlite.tmpdir`) is writable
    and not mounted `noexec`.
- **File:** one database at `/data/mailbox.db` on a Fly volume (`[mounts]` in `fly.toml`).
- **Settings when the database is created:** `auto_vacuum=INCREMENTAL`. It must be set before the
  first table exists; setting it later needs a full `VACUUM`.
- **Settings at every open:**
  - `journal_mode=WAL`;
  - `synchronous=FULL`, so a `204` means the post is on disk (§10.2);
  - `secure_delete=ON` (see [Retention](#retention-and-privacy));
  - `busy_timeout=5000`, because Litestream takes short write locks when it checkpoints;
  - `wal_autocheckpoint=0`. Litestream owns checkpointing (PASSIVE every minute, TRUNCATE only
    past ~500 MB of WAL). An application checkpoint between Litestream's can make it miss frames
    and force a full snapshot ([Litestream tips](https://litestream.io/tips/)). The application
    never checkpoints.
- **Connections:** one writer connection behind a single-thread dispatcher, and reads on a small
  pool of read-only connections, which WAL lets run alongside the writer. At ~2 posts/s with
  sub-millisecond transactions, one writer has ample headroom.

### Schema

```sql
-- Created once, before any table, then schema_version = 1.
PRAGMA auto_vacuum = INCREMENTAL;

CREATE TABLE messages (
  token      TEXT    NOT NULL,
  msg_id     TEXT    NOT NULL,
  posted_at  INTEGER NOT NULL,  -- ms
  expires_at INTEGER NOT NULL,  -- s, like DynamoDB's TTL attribute
  payload    TEXT    NOT NULL,  -- the JSON body as received (~1 KB)
  PRIMARY KEY (token, msg_id)
);                              -- rowid table: rows are too big for WITHOUT ROWID to pay off
CREATE INDEX messages_by_time   ON messages (token, posted_at, msg_id);
CREATE INDEX messages_live      ON messages (token, expires_at);   -- depth count
CREATE INDEX messages_by_expiry ON messages (expires_at);          -- evict

CREATE TABLE received_ids (
  token      TEXT    NOT NULL,
  msg_id     TEXT    NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (token, msg_id)
) WITHOUT ROWID;                -- small rows
CREATE INDEX received_ids_by_expiry ON received_ids (expires_at);

CREATE TABLE store_meta (key TEXT PRIMARY KEY, value TEXT NOT NULL);
-- schema_version, migration_complete (see Migration)
```

Indexes cost nothing extra here, so the delivery-order, depth and expiry indexes all stay.
Payloads are stored as received: the compact layout only existed to fit DynamoDB's 1 KB write unit.

### Operations

Each operation maps onto the existing `MailboxStore` interface, so routes and the wire API don't
change. (There's one small addition: see [Store generation](#store-generation).)

- **`post`** is one transaction, after `checkPost`, as in the DynamoDB store. A dedup hit still
  counts toward the per-token limit, like a rejected post.
  1. **Dedup:** if a `received_ids` row exists with `expires_at > now`, it's a no-op. This is a
     deliberate change: DynamoDB's check ignores `expiresAt` and relies on a TTL sweep that lags
     by up to 48 h, so SQLite dedups exactly as long as §10.2 says and no longer.
  2. **Depth:** count live messages for the token (`messages_live`; `LIMIT MAX_QUEUE_DEPTH` so a
     full queue isn't re-counted in full). At `MAX_QUEUE_DEPTH`, reject, unless this `msg_id` is
     already queued, in which case restore its dedup record and succeed.
  3. **Insert:** insert the message unless a live row exists. `INSERT ... ON CONFLICT DO UPDATE ...
     WHERE expires_at <= now` replaces an expired row.
  4. **Dedup record:** upsert it.

  Because it's one transaction, the message-before-record ordering argument and the orphaned-row
  cases in `DynamoMailboxState.post` go away.
- **`drain`:** `SELECT ... WHERE token = ? AND expires_at > ? ORDER BY posted_at, msg_id LIMIT 50`.
  It's strongly consistent, so no empty-poll cache or quiet window is needed. The
  `POLL_BASELINE_LATENCY_MS` padding stays, for the empty-response timing rule (§10.2). Malformed
  payloads are handled as today: skipped, and legacy JSON that doesn't parse is deleted.
- **`deleteById` / `deleteByIds`:** `DELETE ... WHERE token = ? AND msg_id IN (...)`.
- **`evict`** (already called every minute): delete expired rows from both tables in batches of
  ~1,000, so no single transaction holds the write lock for long:
  ```sql
  DELETE FROM messages WHERE rowid IN
    (SELECT rowid FROM messages WHERE expires_at <= ?1 LIMIT 1000);
  DELETE FROM received_ids WHERE (token, msg_id) IN
    (SELECT token, msg_id FROM received_ids WHERE expires_at <= ?1 LIMIT 1000);  -- row values: SQLite ≥ 3.15
  ```
  Then `PRAGMA incremental_vacuum` returns freed pages. There's no checkpoint here; Litestream owns
  that. Expiry becomes exact, instead of DynamoDB's lazy sweep, which can lag by 48 h.

### Store generation

The server returns a `Where-Store-Generation` response header on mailbox requests: an opaque value
that changes whenever the store might have lost acknowledged writes.
- **The store provides it, not the operator.** Forgetting to change a secret during a volume loss
  would silently break friendships, the failure this exists to prevent. Not a value per boot
  either: the machine auto-stops when idle, and each change makes every client re-PUT, which
  re-queues frames whose dedup record has lapsed (spec §10.2 item 4). `MAILBOX_STORE_GENERATION`
  stays only as a manual override.
- **DynamoDB (as built):** a hash of the two tables' TableIds. Every DynamoDB restore creates a new
  table, so it changes with a restore and with nothing else.
- **SQLite:** a row in the database, rotated at boot (before serving) when either
  - the database file was missing, so the entrypoint's `litestream restore -if-db-not-exists`
    just restored it (the entrypoint tells the server, e.g. by an env var or a flag file), or
  - a marker file on the volume, outside the replicated database, is missing (a new volume, or a
    database copied in by hand).

  Otherwise it is kept (a restart, an auto-start), and the marker is (re)written. A value kept only
  in the data can't work on its own, because a restore brings the old value back with the data. So
  the step that restores must rewrite it. Rotating when in doubt is cheap (one re-PUT per kept
  copy, a few hundred writes), while missing a rotation silently breaks friendships. What this
  doesn't catch is a backup restored by hand over a live database, so the runbook restores only by
  deleting the database file and restarting.
- **Cutover and rollback** need nothing extra: the value changes from DynamoDB's to SQLite's and
  back, and clients compare with the last value they saw.
- **Old clients:** ignore the header.
- **What it is:** an HTTP API addition, not a protocol message change.

It's what tells clients to re-PUT (next section). An explicit signal is needed because a
restore, a cutover or a rollback can happen with no client-visible error: the client polls again
and gets an answer, just from a store that's missing some of its posts.

### Transition keep: the client change

**Now specified in the protocol spec, §5.4.6 (kept frames) and §10.2 item 4 (store generation), which are normative where this section differs.** Since this section was written: removing a friend keeps its copies (the farewell may need them), a removal farewell is kept too, other lost stops are restated by Keepalives (§5.7.2), generations are compared only on 2xx responses, and copies past retention are released.

The design is Appendix A.1 of `docs/long-absence-recovery.md` ("Keep the transition frame alive
until the peer has read it"), reviewed there and deferred because retention covered long absences.
With one change of trigger, it also makes the protocol survive a store that loses acknowledged
posts.

**What's kept:**
- **The transition frame.** When the sender encrypts an epoch's `seq == 1` frame (§5.4.1), it
  writes a copy (token and ciphertext, no keys) in the same transaction as `encryptAndAdvance` and
  the outbox insert.
  - A newer epoch's transition frame replaces the copy.
  - The copy is released when the ratchet proves the peer read it: the same event on which
    `ProtocolCore` emits `Effect.CancelPut` (§5.4.3).
  - It's not kept for the responder's bootstrap epoch (`prevSendToken == sendToken`, matching
    `ProtocolCore`).
- **`KeyExchangeInit`.** The scanner keeps its init while the friend is `!isConfirmed`, which
  already ends at `INVITE_LIFETIME_SECONDS` (48 h). That also matches the init's short server TTL.
- **The latest unconfirmed `StoppedSharing`** (an open decision, see below). Only a transition
  frame's loss breaks routing, but a lost stop that isn't a transition frame leaves the receiver
  showing the friend's last pin as current indefinitely. Keepalives keep the friendship from going
  stale, and the owed-stop retry is cleared once the stop is queued (`LocationClient.kt` around
  424–438).
  - **The hazard:** the receiver takes the sharing state from the later batch (§5.7.2), not from
    the epoch. So a re-PUT stop that lands after a newer Location would undo a resume.
  - **Releasing it:** the stop copy is released as soon as any later Location to that friend is
    queued, as well as by the ratchet proof.
  - **Ordering after a generation change:** outstanding copies are re-PUT before anything new is
    sent to that friend. A stop copy that's still outstanding is then, by construction, the
    friend's latest sharing state.

**Re-PUT rule:**
- **When:** when the store generation differs from the one recorded at the copy's last PUT, or
  when the header is missing after the client has seen one (a rollback to a server without it).
  Nothing is re-PUT routinely, and re-PUTs go before any new send to that friend.
- **Eligibility:** a copy is eligible only once its own outbox row is gone (A.1). Otherwise it
  could overtake an older frame still queued for the same token, and in-order delivery (§5.4.3)
  would break.
- **Same message:** the re-PUT uses the same `msgId` (`sha256(ct)`, or `sha256(ekPub)` for an init),
  so it's the identical message.
- **If the store kept it:** the re-PUT is a dedup hit with no write.
- **If the store lost it:** the dedup record went with it, so the re-PUT inserts. The receiver reads
  it, ratchets to the new token, and the other lost frames become ordinary skipped-key gaps.
- **If the receiver already read it:** the copy lands on a token it no longer polls, and expires.

**Lifecycle:**
- **Removing a friend** deletes the session, so no ratchet event would release that friend's
  copies. They're deleted in the same transaction. The friendship is ending, and the farewell
  goes out through the orphaned outbox as today. A restore that loses an already-delivered
  farewell is an accepted risk.
- **A stale friend** (no frame for 7 days) keeps its copies, because they cost nothing until a
  generation change. Don't re-PUT to a friend past `isStale` or past retention.

**Where it lives:** in `ProtocolCore`, as A.2 recommends, so `ExhaustiveScheduleTest` and
`ScheduleInterleavingPropertyTest` check the real rule. Both gain a "store loses acknowledged
posts and bumps its generation" fault. It regenerates the golden transcript (effects and state
change), but the wire format and `protocol_version` don't change.

**Dropped from A.1:**
- **The 3-day refresh.** It was for continuous presence across retention expiry, and it had
  metadata costs: a periodic, repeated `msgId` marks epoch boundaries, and each re-PUT comes paired
  with a poll from the same IP. A generation-triggered re-PUT happens once per store event.
- **A.1's two server changes** ("dedup honours expiry" is now simply the SQLite behaviour; "touch
  on duplicate" isn't needed).

**Rollout:** per sender, with no coordination. Receivers need no change. An upgraded Bob protects
the Bob → Alice direction whatever Alice runs. On DynamoDB the client change costs little: the
header has to be deployed there first, and each re-PUT after a generation change is a consistent
`GetItem` that counts against `checkPost`. So it can ship before, with or after the cutover.

### What gets simpler

Removed with DynamoDB:
- `CompactPayload` and `MAILBOX_COMPACT_PAYLOADS`;
- the depth cache (`depthCounts`, `DEPTH_CACHE_RESEED_MS`, `noteWrite`);
- the empty-poll cache (`emptyPolls`, `EMPTY_POLL_*`);
- the throughput caps (`MAILBOX_MAX_*_UNITS`, the background `UpdateTable` loop);
- the throttling→503 handler;
- the AWS SDK and its credentials.

The in-memory store stays, for tests and local development.

### Durability

- **Process crash or restart:** nothing acknowledged is lost (`synchronous=FULL`, WAL).
- **Host or volume loss:** Fly volumes live on one physical host and aren't replicated. Fly's own
  advice is to run two volumes, which means two machines (see below). Litestream's replica is at
  most `sync-interval` (10 s) behind, plus upload time, unless replication had stalled; hence the
  lag alarm.
  - **Recovery:** create a new volume and machine. Litestream restores from the replica on boot
    (`litestream restore -if-db-not-exists -if-replica-exists`), and the new boot's store
    generation prompts clients to re-PUT.
  - **Clients during the outage:** they see connection errors and keep their outbox.
  - **Logging:** the restore logs loudly.
- **What a restore loses:**
  - **Locations and Keepalives:** gaps the ratchet tolerates (skipped keys, up to
    `MAX_SKIPPED_KEYS`).
  - **A transition frame:** the receiver only learns the sender's new token from it, so everything
    the sender posts afterwards is invisible, and that direction stays dead until a re-pair
    (§5.4.5). Transition frames are common: when both friends share, most posts start an epoch.
    Losing 10 s (~20 posts) could break up to ~20 directions.
  - **Senders with the transition keep heal from all of these.** For other senders it's an
    accepted risk, because volume loss is rare and the window is seconds.
  - **DynamoDB** avoids this by replicating across availability zones before acknowledging.
    Litestream replicates after.
- **Creating a volume is the restore decision.** `-if-db-not-exists` only fires on an empty volume,
  and on Fly a new volume only appears when someone creates one. The runbook says:
  - If the host is down but the volume exists, prefer waiting while that's plausible.
  - Create a new volume when the old one is gone or the wait is too long.
  - Before most clients have the keep, that trade is between downtime and broken friendships.
- **Keep Fly's daily volume snapshots, with 1-day retention,** until most installs have the keep.
  They're a second recovery path if the replica turns out to be broken.
- **Never two writers.** An accidental second machine (`fly scale count 2`, or a clone during a
  deploy) would get its own empty volume, restore, and replicate into the same R2 path. Litestream
  says concurrent replication to one path can make it unrestorable, and that preventing it is the
  operator's job. So:
  - keep `max_machines_running = 1`, and use a deploy strategy that never runs two machines;
  - put the machine ID in the replica path, or have the server refuse to start when another
    machine's lease is fresh;
  - test what happens in a drill.
- **Why not replicate synchronously instead:**
  - SQLite writes one file, and a Fly machine mounts one volume, so a second copy means a second
    machine and a network protocol.
  - The synchronous options are Raft clusters (rqlite, dqlite). They need three machines to
    survive one failure and bring replication work of their own.
  - LiteFS and Litestream are asynchronous.
  - Holding each `204` until Litestream has uploaded would mean reaching into Litestream's
    internals.

  Making the protocol tolerate lost posts is cheaper, and it also covers a DynamoDB failure, a
  rollback and operator error.
- **Backup lag alarm:** report it through the dead-man's-switch ping (`HEALTHCHECK_PING_URL`):
  skip the ping when Litestream hasn't uploaded for several minutes. Never report it through
  `/health`: that's Fly's routing check, and failing it would take the only machine out of service
  over a backup problem.

### Retention and privacy

The spec promises short retention (§2.1.1): dedup records kept 7 days, messages deleted once read,
and request logs carrying neither tokens nor IPs. DynamoDB keeps no backups today (point-in-time
recovery is off), so a delete there is final. SQLite adds places where deleted rows linger:

1. **The WAL and the volume.** With `secure_delete=ON`, a delete overwrites the content in the
   database file, but in WAL mode that happens when Litestream's next checkpoint copies the page
   back (about a minute). Until then the old page is in the WAL. Truncating or reusing a file
   doesn't scrub the disk blocks underneath, so copies can also survive in the volume's free space.
2. **Litestream's replica.**
   - A deleted row survives in a snapshot for up to `snapshot.interval` + `snapshot.retention`
     (24 h + 24 h by default), and in L1–L3 files for the same window.
   - `l0-retention` already defaults to 5 min; leave it.
   - Add an R2 lifecycle rule as a backstop.
3. **Fly's volume snapshots,** while kept (1 day, see Durability).

The stored data is what DynamoDB holds today: opaque ciphertexts, routing tokens, msgIds and
timestamps.

**The backups aren't encrypted by us, and that's fine.** Litestream v0.5 removed client-side
encryption ([migration guide](https://litestream.io/docs/migration/)), so R2 holds the same data
as the server, under Cloudflare's at-rest encryption:
- **Payloads** are end-to-end encrypted.
- **Routing tokens** are pairwise, random-looking and rotate every epoch. The envelope hides what
  would link one token to the next.
- **No client IPs** are stored.

The spec already treats the server as untrusted (§2.1.1), and AWS holds the same data today, so
Cloudflare seeing it adds nothing the threat model doesn't already assume. The only real change is
retention: deleted data now survives ~48 h in backups.

§2.1.1 and §10.2 get one or two sentences: backups of the server store keep deleted data for up
to ~48 h with the backup provider. The bucket gets
its own credentials, scoped to that bucket.

### Scaling

One shared-CPU machine running SQLite handles thousands of small write transactions a second. We
use about 2 posts/s, and the busiest minutes reach ~7 posts/s.

The in-process rate limiter, per-token locks and caches already tie the server to one process, so
DynamoDB never bought horizontal scaling. If one machine ever isn't enough, mailboxes shard
cleanly: tokens are random and independent, so a thin router can send `hash(token) mod N` to one
of N machines, each with its own database and backup.

### Deploys

- **Downtime:** a machine with a volume can't overlap with its replacement, so every deploy stops
  the old machine before starting the new one. That's a few seconds of refused connections, as
  `fly secrets set` causes today. Clients already retry.
- **Stopping cleanly:**
  - Confirm that `litestream replicate -exec` forwards the stop signal to the server.
  - Raise Fly's `kill_timeout` above its 5 s default, so Litestream's final sync can finish.
- **Scale to zero:** `auto_stop_machines` keeps working, and the volume stays attached.
- **Capacity:** a stopped machine restarts only on its volume's host. If that host is full, it
  can't start elsewhere; that's another case for the runbook.
- **Disk full:** at ~1 KB per message, `MAX_QUEUE_DEPTH` = 10,000 and the per-token rate limits,
  an abusive client can grow the database quickly. Alert on volume usage, and size the volume with
  headroom (2–3 GB against ~300 MB of data).

## Migration

The live data is small (late December: 174k unread messages, ~136 MB; 1.05M dedup records,
~127 MB). So copy it once at cutover, rather than reading both stores for weeks as the
Redis → DynamoDB move did.

1. **Build and test** `SqliteMailboxState` behind `MAILBOX_STORE=sqlite|dynamo` (default
   `dynamo`).
   - Run the `DynamoMailboxStateTest` behaviour cases against it: dedup (including the expiry
     change), expired-row replacement, queued retry with an expired dedup record, the depth cap,
     drain order, malformed payloads and acks.
   - Add a crash test that kills the process mid-transaction and reopens the database.
   - Build the image and open a database on it, to check the Alpine native library.
   - Add the store generation for SQLite (see [Store generation](#store-generation)): the
     DynamoDB one and the header are already built; old clients ignore it.
2. **Infrastructure, idle.**
   - Create the volume, and an R2 bucket (EU jurisdiction) with a token scoped to it.
   - Add Litestream to the image as the entrypoint wrapper.
   - Deploy with the store still `dynamo`.
   - Run a restore drill under a **separate bucket path**, so a drill replica can never be restored
     in place of production.
   - Measure R2 Class A operations for a few days.
   - Check that the previous release's `fly.toml` (no `[mounts]`) still deploys onto the machine,
     so rollback works.
3. **Cutover** (a `server-v*` release). It needn't wait for the transition keep (see
   [Durability](#durability)), though having it in the apps first makes a rollback heal.
   1. **Prepare:** raise the DynamoDB read cap for the window. Scanning ~263 MB is about 33k
      eventually consistent read units, roughly 2.5 minutes at today's 225-unit cap. The scan code
      handles throttling.
   2. **Copy:** on startup with `MAILBOX_STORE=sqlite` and no `migration_complete` marker, the
      server scans both DynamoDB tables into SQLite (decoding compact items with
      `CompactPayload.decode`) before binding the port. It writes the marker in the final
      transaction. A scan that dies halfway leaves no marker, and the next boot clears the tables
      and starts over.
   3. **Verify:** count scanned, inserted, expired and malformed items in the process and log them.
      `describe-table`'s `ItemCount` is hours stale, so don't use it to verify.
   4. **Watch the deploy:** check how `fly deploy` handles the port being unbound for a few minutes,
      against the 15 s health-check grace period. If needed, serve `/health` early, or run the copy
      as a one-off `fly machine run` against the volume first.
   5. **Watch afterwards:** the post-rate log and 5xx, for an hour.
4. **Keep DynamoDB untouched for two weeks.**
   - Rolling back means redeploying the **step-2 release** (DynamoDB, with the store-generation
     header), not anything older, so clients with the keep see the generation change. Posts that
     were made after cutover and are still unread exist only in SQLite, so a rollback drops them.
   - The new store generation prompts senders with the keep to re-PUT, so they heal. The rest may
     need re-pairs.
   - So rollback is for emergencies only, consistent with not supporting downgrades. A reverse
     export isn't worth building.
5. **Clean up:** delete the tables and the `where-api-dynamodb` IAM user, remove the DynamoDB code
   and its secrets, and lower the AWS Budget to match what's left.

## Decisions for the owner

- **The store-generation header:** a small HTTP API addition (not a wire-format change), which the
  transition keep relies on. It replaces re-PUTting on every poll.
- **The auto-restore policy:** "creating a volume is the restore decision" plus a loud log line, or
  a flag that must be set before the entrypoint restores.
- **Keeping the latest `StoppedSharing`** alongside the transition frame, or accepting that a lost
  stop can leave a stale pin showing as current. Keeping it needs the release-on-later-Location
  and re-PUT-before-send rules above, or a re-PUT stop could undo a resume.

## Open questions

- **Protocol v2 (#501).** Its ML-KEM offer is another message whose loss breaks pairing, so Alice
  should keep and re-PUT it while the invite is open. But its anti-hiding argument ("the offer is
  always the oldest message") doesn't hold for an offer restored after junk arrived. Bob's
  `kem_commit` check still rejects the junk; the question is whether junk can push the offer past
  the 50-message GET window.
- **`sync-interval`:** with the keep in place, the window only costs skipped-key gaps, so 10 s is
  fine. On R2, 1 s (~2.6M writes a month) would cost about $7/month beyond the free tier.
- **The unread backlog.** 174k unread messages is a lot for ~300 devices. They're probably posts
  to friends whose device stopped polling. Senders keep sending to such a friend, throttled to one
  message per 5 minutes, for 7 days until `isStale` pauses them: up to ~2,000 writes per dead
  friendship. It's worth confirming, and probably backing off further, whatever the store.

## Review notes

- **Fresh-context agent:**
  - Blockers, all fixed above: the evict SQL used `rowid` on `WITHOUT ROWID` tables; application
    checkpoints fight Litestream; and the rollout order contradicted itself, with an entrypoint
    that restores automatically.
  - Should-fix, taken: stop handling, keep lifecycle, per-poll re-PUT costs, a crash-safe
    migration marker, migration verification and timing, no lag alarm on `/health`, retention
    wording.
  - Nits, taken.
- **Advisor:**
  - Replace per-poll re-PUTs with a store-generation signal. This removes their traffic, metadata
    and DynamoDB cost, and removes the rollout-order tension.
  - Treat auto-restore as a runbook decision, not a gate.
  - Guard against two writers replicating to one path.
  - Second pass: a kept stop could undo a resume (release rules added); rollback must target a
    release that sends the header; Litestream v0.5 doesn't encrypt backups (accepted: the
    server already only sees ciphertext and pairwise tokens).
