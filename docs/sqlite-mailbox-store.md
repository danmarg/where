# SQLite mailbox store

Status: the store, the DynamoDB import and the configuration are implemented (migration step 1) and
off by default; production still runs on DynamoDB. The volume, Litestream and the cutover are not
done. Reviewed by a fresh-context agent and the advisor (see
[Review notes](#review-notes)).

## Summary

Replace the DynamoDB mailbox store with a SQLite database on a Fly volume in the server's own
process, continuously backed up to S3 with Litestream. DynamoDB bills every write, so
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
| Storage | free (~260 MB, under 25 GB) | volume at $0.15/GB-month: 3 GB is $0.45 |
| Per request | ~$0.60/day at 150k posts/day, linear in traffic | none |
| Backups | none (PITR is off on both tables) | Litestream to S3: ~$1.50, see below |
| Machine | 512 MB | may need 1 GB (+$2–3/month); measure first |

**Litestream's cost depends on config, not traffic.** It uploads changes every `sync-interval`
(default **1 s**) whenever the database changed, which at our write rate means always. That's
~2.6M uploads a month, about $14/month on S3: as much as DynamoDB costs today. We'll set:

- `sync-interval: 10s`: ~260k uploads a month. This is also the backup lag
  (see [Durability](#durability)).
- The L1 compaction level (default 30 s, another ~86k uploads a month) raised to 5 min, with L2 at
  1 h.
- `l0-retention-check-interval: 5m`. Each check lists the bucket, which S3 bills like an upload, and
  the default of 15 s would be up to ~170k a month.

**Backup target: S3, in eu-central-1.** S3 charges $0.0054 per 1,000 uploads or lists there
(AWS price list, December 2026), so the settings above come to about **$1.50 a month**, or ~$0.60 with
`sync-interval: 30s`. Storage (~1 GB) is a few cents, and a restore onto Fly a few cents of egress.

- **R2 was the first choice,** because its free tier (1M writes a month) would cover this. But it
  saves only that $1.50, and costs a new vendor account with its own billing, credentials and
  recovery, plus a new company in the privacy policy. AWS already holds this data, in this region.
- **Fly's Tigris** needs no new account either, but it puts the backup with the same vendor as the
  volume, so one account problem could take both.
- It's only Litestream configuration (all three speak the S3 API), so it can change later.

**So is it always cheaper?** At any traffic one machine can serve, yes. It's roughly $2–5 a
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
-- Created once, before any table; then PRAGMA user_version = 1.
PRAGMA auto_vacuum = INCREMENTAL;

CREATE TABLE messages (
  id         INTEGER PRIMARY KEY,  -- posting order, for messages in the same millisecond
  token      TEXT    NOT NULL,
  msg_id     TEXT    NOT NULL,
  posted_at  INTEGER NOT NULL,  -- ms
  expires_at INTEGER NOT NULL,  -- s, like DynamoDB's TTL attribute
  payload    TEXT    NOT NULL,  -- the JSON body as received (~1 KB)
  UNIQUE (token, msg_id)
);
CREATE INDEX messages_by_time   ON messages (token, posted_at);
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
-- generation, initialized (see Migration)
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
- **`drain`:** `SELECT ... WHERE token = ? AND expires_at > ? ORDER BY posted_at, id`, read until
  there are 50 valid messages.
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
  Then, once a quarter of the file is free, `PRAGMA incremental_vacuum` returns up to 1,000 pages
  (not every time: new posts reuse free pages, and moving others is more to upload). There's no checkpoint here; Litestream owns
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
- **SQLite (as built):** a value kept both in the database and in a file beside it on the volume,
  `mailbox.db.generation`, which isn't backed up. At open, if the two differ or either is missing (a
  new volume, a restore, another database copied in), a new value is written to both. Otherwise it
  is kept (a restart, an auto-start).
  - **The entrypoint must delete that file before it restores.** That needs no message to the
    server, and a crash between the restore and the server's start is still noticed.
  - Rotating when in doubt is cheap (one re-PUT per kept copy, a few hundred writes), while missing
    a rotation silently breaks friendships. What this doesn't catch is a backup restored by hand
    over the database with the file left in place, so the runbook restores only by deleting both
    files and restarting.
- **While both stores are written** (see [Migration](#migration)) the value is DynamoDB's, whichever
  serves, since nothing is lost by switching. It changes to SQLite's when DynamoDB is dropped.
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
- **The latest unconfirmed `StoppedSharing`** (decided instead: Keepalives restate the stop in
  force, §5.7.2, and only a removal farewell is kept; the rest of this item is the reasoning that
  led there). Only a transition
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
- the AWS SDK. (Litestream keeps AWS credentials, limited to the backup bucket.)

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
  deploy) would get its own empty volume, restore, and replicate into the same backup path. Litestream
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
   - Add an S3 lifecycle rule as a backstop, and leave bucket versioning off.
3. **Fly's volume snapshots,** while kept (1 day, see Durability).

The stored data is what DynamoDB holds today: opaque ciphertexts, routing tokens, msgIds and
timestamps.

**The backups aren't encrypted by us, and that's fine.** Litestream v0.5 removed client-side
encryption ([migration guide](https://litestream.io/docs/migration/)), so S3 holds the same data
as the server, under AWS's at-rest encryption:
- **Payloads** are end-to-end encrypted.
- **Routing tokens** are pairwise, random-looking and rotate every epoch. The envelope hides what
  would link one token to the next.
- **No client IPs** are stored.

The spec already treats the server as untrusted (§2.1.1), and AWS holds the same data today. The
only real change is retention: deleted data now survives ~48 h in backups.

§2.1.1 and §10.2 get one or two sentences: backups of the server store keep deleted data for up
to ~48 h with the backup provider, and so does the privacy policy. The bucket gets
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
  headroom: 3 GB. December's data takes ~600 MB (the indexes repeat the 64-character tokens), plus up
  to 500 MB of WAL and Litestream's local files; 1.3 GB in all in a test.

## Migration

**No session may be lost.** A session breaks when the server acknowledges a post and then loses it. So
the two stores are written together for a while (`MirroredMailboxStore`), and until DynamoDB is
dropped, every acknowledged post is in DynamoDB:

| Stage | `MAILBOX_STORE` | `MAILBOX_MIRROR` | Serves | Going back |
|---|---|---|---|---|
| 1. Shadow, ~3 days | `dynamo` | `sqlite` | DynamoDB; a SQLite failure is only logged | loses nothing |
| 2. Switched, ~8 days | `sqlite` | `dynamo` | SQLite; a post is acknowledged once both have it | loses nothing |
| 3. SQLite only | `sqlite` | – | SQLite | not possible |

**The evidence is mostly from simulation, not from time in production** (see [Tests](#tests)). The
production stages are short, for what can't be simulated: the real volume, Litestream, S3 and real
traffic. Stage 2 lasts 8 days because dedup records expire after 7. Each week costs about $4.

**While both are written,** each poll is compared in the background, and differences that persist
are counted, with an hourly summary in the log (`Mailbox stores since start: ...`, never a token).
`missing` is the dangerous one: a message that DynamoDB has and SQLite doesn't. `extra` and
`reordered` are harmless. `failedWrites` counts failed shadow writes.

**SQLite is checked against DynamoDB before it serves.** The database records what it was last used
as. Unless it has been serving without interruption, all of DynamoDB is scanned at startup and
whatever SQLite lacks is added, while mailbox requests get a 503. That covers a new database, a
shadow taking over, a restored backup and a server that ran without it for a while. Scanning
~263 MB is about 66k strongly consistent read units, so ~5 minutes at today's 225-unit cap; raise
the cap for stages 1 and 2's first deploys, which should bring it to about a minute.

1. **Build and test. Done;** see [As built](#as-built).
2. **Infrastructure.**
   - Create the volume (3 GB, `fra`), and an S3 bucket in eu-central-1 with an IAM user limited to it.
   - Add Litestream to the image as the entrypoint wrapper.
   - Rehearse on a **separate Fly app and backup path**, so a drill replica can never be restored in
     place of production, and with **another `AWS_REGION` and credentials that can't reach the
     production tables**: the table names are fixed, and stage 1 and 2 write to them. Try attaching a volume to an existing machine (never two machines
     at once), a full-size import, a restore, and all three stages.
   - Update the privacy policy (backups keep deleted data for ~48 h).
3. **Stage 1.** Raise the read cap, deploy, and watch the log for `Import finished`. A successful
   deploy doesn't mean that it worked: the port is bound and `/health` answers meanwhile. If the
   shadow can't be opened or filled, DynamoDB serves without it and the log says `No SQLite shadow`.
   - **Go on when:** `missing` and `failedWrites` are 0 or explained, over at least 3 days, a
     restart and a restore drill.
4. **Stage 2.** Deploy with the two variables swapped. The log says how many messages SQLite was
   missing; expect 0 if nothing failed in stage 1.
   - **If anything looks wrong,** swap them back. Both stores are complete, so nothing is lost. Don't
     go back to a release from before the mirror unless there is no other way: SQLite can't tell
     that it missed the writes made then, so delete `mailbox.db*` before using it again. The same goes
     for a time when the server ran without the volume.
   - **If DynamoDB is down,** so is the server, as today.
   - **Go on when:** `missing` is still 0 after 8 days.
5. **Stage 3.** Remove `MAILBOX_MIRROR`. This is the step that can't be undone: the server refuses
   DynamoDB from then on, because it's out of date. It's also when a volume loss first costs posts
   (the last ~10 s), which newer apps repair by themselves and older ones may not, so check that most
   active installs have the [transition keep](#transition-keep-the-client-change). The store
   generation changes here, so those apps re-PUT their kept frames once.
6. **Clean up:** delete the tables and the `where-api-dynamodb` IAM user, remove the DynamoDB code
   and its secrets, and lower the AWS Budget to match what's left.

### Tests

- **`MailboxStoreRolloutTest`:** real clients (pairing, ratchet, outbox, kept frames) share through a
  server that moves between the stages in random order, opened as in production against DynamoDB
  Local. Crashes (also between the two writes), lost requests and responses, lost volumes, old
  backups, rollbacks and days passing are thrown in. Afterwards every friendship must work both ways
  without a re-pair, and, unless a backup was restored in stage 3, no acknowledged post may be
  missing. More with `-Drollout.seeds=200`.
- **`MirroredMailboxStoreTest`:** each failure of either store, and random histories (posts, retries,
  acks, restarts, expiry) on which SQLite must answer like the in-memory store.
- **`SqliteMailboxStateTest`:** the store by itself, including a `kill -9` while posting.
- **Not simulated:** power loss, Fly volumes, and Litestream against S3.

## As built

Step 1 is in `server/` (`SqliteMailboxState`, `MirroredMailboxStore`, `DynamoImport`,
`StartingMailboxStore`, `MailboxStoreConfig`). Nothing changes until one of these is set:

| Variable | Meaning |
|---|---|
| `MAILBOX_STORE` | `dynamo`, `sqlite` or `memory`. Unset: DynamoDB if there are AWS credentials, else in-memory. |
| `MAILBOX_MIRROR` | The other store to write as well, `sqlite` or `dynamo`. Unset: none. |
| `MAILBOX_SQLITE_PATH` | The database, default `/data/mailbox.db`. |
| `MAILBOX_SQLITE_EXTERNAL_CHECKPOINTS` | `true` when Litestream runs: turns SQLite's own checkpoints off. |
| `MAILBOX_SQLITE_START_EMPTY` | `true` to accept a new, empty store instead of importing. |

On Fly the server refuses to serve SQLite with the database off a volume, or when it may lack messages
and there are no AWS credentials to check it with (a new one can be told to start empty), so a lost volume or a missing secret can't
silently become an empty store.

Tried in the production runtime image (Alpine, 1 CPU, 512 MB) with Litestream 0.5.22 replicating to a
local directory, and December's row counts (174k messages, 1.05M dedup records):
- The driver's native library loads on musl.
- Posts took 3 ms at the median and 26 ms at p99, with memory at ~330 MB, so 512 MB looks enough.
- After a kill and a restart, the generation stayed. After losing the volume, a restore took about
  10 s, brought every row back and changed the generation.

Not tried yet: S3 itself, a Fly volume, and the import at full size against real DynamoDB.

## Decisions for the owner

- **Decided:** backups go to S3 in eu-central-1, not R2 (see [Cost](#cost)).
- **Decided:** the store-generation header (built in #516; the DynamoDB generation comes from the
  table IDs). A lost stop is restated by Keepalives rather than kept and re-PUT; a removal
  farewell is kept.
- **The auto-restore policy:** "creating a volume is the restore decision" plus a loud log line, or
  a flag that must be set before the entrypoint restores.

## Open questions

- **Protocol v2 (#501).** Its ML-KEM offer is another message whose loss breaks pairing, so Alice
  should keep and re-PUT it while the invite is open. But its anti-hiding argument ("the offer is
  always the oldest message") doesn't hold for an offer restored after junk arrived. Bob's
  `kem_commit` check still rejects the junk; the question is whether junk can push the offer past
  the 50-message GET window.
- **`sync-interval`:** with the keep in place, the window only costs skipped-key gaps, so 10 s is
  fine, and 30 s would save about $1 a month once most installs have it.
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
