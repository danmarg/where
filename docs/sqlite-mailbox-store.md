# SQLite mailbox store

Status: proposal, not implemented.

## Summary

Replace the DynamoDB mailbox store with a SQLite database on a Fly volume in the server's own
process, continuously backed up to object storage with Litestream. DynamoDB bills every write, so
its cost grows with traffic: about $18/month in December 2026 and rising. SQLite on a volume costs
about $2–3/month (a small volume plus backup requests), and that doesn't grow with traffic until
the server outgrows one machine.

The server already runs as exactly one process (`max_machines_running = 1`), and its locking and
caches depend on that, so SQLite gives up no scaling we have today. The costs are a new operational
piece (the volume and its backups), a slightly weaker durability guarantee (a lost host loses the
last few seconds of posts), and a new place deleted data can linger (backups), which the spec's
retention section must cover.

## Why

**Cost.** DynamoDB is about 95% of the AWS bill:

| Month | DynamoDB | Notes |
|---|---|---|
| Oct 2026 | $46.68 | before compact payloads (#462) |
| Nov 2026 | ~$17.4 | |
| Dec 2026 | ~$18.0 | $15.79 writes, $2.17 reads |

Daily cost rose from ~$0.43 to ~$0.60 over December as posts grew from ~100k/day to ~150k/day.
Each post costs about 5 write units (message put and delete, the same two on `postedAt-index`, and
the dedup record). The ideas for trimming that within DynamoDB each help once but keep per-write
billing:

- **Provisioned capacity and the free tier (25 units):** doesn't fit. In late December the
  messages table and its index each peaked at 30–53 write units/s in a minute (p99 about 12/s).
- **Dropping `postedAt-index`:** saves about 40% of writes, but costs a full-partition read on
  every poll of a backlog.
- **Fly's Upstash Redis:** pay-as-you-go ($0.20 per 100k commands) would be about $60/month at
  this traffic. The fixed plans ($10/month for 250 MB, $20 for 1 GB) are flat but close to
  today's bill, and the data is ~260 MB now.

**Operations.** The DynamoDB store carries a lot of code that only exists to keep the bill down or
to work around an eventually consistent index: the compact payload layout and its rollout flag,
the in-process queue-depth cache and its daily re-count, the empty-poll negative cache and its
post-quiet window, two plain puts instead of a transaction (transactions bill double), the
throughput caps and the 503 mapping for throttling. With a local database most of that goes away
(see [What gets simpler](#what-gets-simpler)).

## Cost

| | DynamoDB today | SQLite on Fly |
|---|---|---|
| Storage | free (~260 MB, under 25 GB) | volume: $0.15/GB-month, so 2 GB is $0.30 |
| Per request | ~$0.60/day at 150k posts/day, linear in traffic | none |
| Backups | none (PITR is off on both tables) | Litestream PUTs, see below; a few cents of storage |
| Fly volume snapshots | — | free up to 10 GB, though we'll mostly turn them off (see [Retention](#retention-and-privacy)) |

**Litestream is the one variable cost, and it depends on config rather than traffic.** It uploads
changes every `sync-interval` (default **1 s**) whenever the database changed, which at our write
rate means always. That's ~2.6M PUTs/month, about **$14/month on S3**: as much as DynamoDB costs
today. We'll set:

- `sync-interval: 10s`: ~260k PUTs/month, about $1.40 on S3. This is also the backup lag (see
  [Durability](#durability)).
- Compaction levels above L0 (defaults L1 30 s, L2 5 min, L3 1 h) add their own uploads. L1 at the
  default 30 s is another ~86k/month, so we'll raise it to a few minutes.

With that, the backup costs roughly $1–2/month on S3, or nothing on **Cloudflare R2, the chosen
target**. R2's free tier covers 10 GB of storage and 1M write and 10M read operations a month,
with no egress fees (a restore is free). It speaks the S3 API Litestream uses, and it offers
EU-jurisdiction buckets. It means a second vendor account, but once DynamoDB is gone the server
needs no AWS credentials at all.

**So is it always cheaper?** At any traffic one machine can serve, yes: about $2–3/month flat,
against DynamoDB growing linearly from $18. The two exceptions are a misconfigured Litestream (the
1 s default) and growth past one machine (see [Scaling](#scaling)), which is far off. The Fly
machine itself costs the same either way. It may need 1 GB of memory instead of 512 MB; measure
before changing.

## Design

### Storage

- `org.xerial:sqlite-jdbc`, added to the version catalog. The catalog already pulls it in for tests
  through `sqldelight-sqlite`; plain JDBC is enough for six queries and avoids a code generator in
  the server.
- One database file at `/data/mailbox.db` on a Fly volume (`[mounts]` in `fly.toml`).
- Pragmas at open: `journal_mode=WAL`, `synchronous=FULL` (a `204` means the post is on disk, per
  §10.2), `secure_delete=ON` (see [Retention](#retention-and-privacy)), `auto_vacuum=INCREMENTAL`,
  `busy_timeout`, `foreign_keys=OFF`.
- One writer connection behind a single-thread dispatcher; reads on a small pool of read-only
  connections (WAL lets them run alongside the writer). At ~2 posts/s with sub-millisecond
  transactions, one writer is ample headroom.

### Schema

```sql
CREATE TABLE messages (
  token      TEXT    NOT NULL,
  msg_id     TEXT    NOT NULL,
  posted_at  INTEGER NOT NULL,  -- ms
  expires_at INTEGER NOT NULL,  -- s, like DynamoDB's TTL attribute
  payload    TEXT    NOT NULL,  -- the JSON body as received
  PRIMARY KEY (token, msg_id)
) WITHOUT ROWID;
CREATE INDEX messages_by_time ON messages (token, posted_at, msg_id);
CREATE INDEX messages_by_expiry ON messages (expires_at);

CREATE TABLE received_ids (
  token      TEXT    NOT NULL,
  msg_id     TEXT    NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY (token, msg_id)
) WITHOUT ROWID;
CREATE INDEX received_ids_by_expiry ON received_ids (expires_at);

CREATE TABLE schema_version (version INTEGER NOT NULL);
```

Indexes cost nothing extra here, so the delivery-order index and the two expiry indexes stay.
Payloads are stored as received: the compact layout only existed to fit DynamoDB's 1 KB write unit.

### Operations

Each maps onto the existing `MailboxStore` interface, so routes, rate limiting and clients don't
change.

- **`post`** is one transaction: if a live `received_ids` row exists, no-op; count live messages for
  the token (index range count, no cache needed) and reject at `MAX_QUEUE_DEPTH`, unless this
  `msg_id` is already queued, in which case restore its dedup record and succeed; insert the message
  unless a live row exists (`INSERT ... ON CONFLICT DO UPDATE ... WHERE expires_at <= now`, so an
  expired row is replaced); upsert the dedup record. Because it's one transaction, the
  message-before-record ordering argument and the orphaned-row cases in `DynamoMailboxState.post`
  disappear.
- **`drain`**: `SELECT ... WHERE token = ? AND expires_at > ? ORDER BY posted_at, msg_id LIMIT 50`.
  Strongly consistent, so no empty-poll cache or quiet window. `POLL_BASELINE_LATENCY_MS` padding
  stays for the empty-response timing rule (§10.2).
- **`deleteById` / `deleteByIds`**: `DELETE ... WHERE token = ? AND msg_id IN (...)`.
- **`evict`** (already called every minute): delete expired rows from both tables in batches of
  ~1,000 (`WHERE rowid IN (SELECT ... LIMIT 1000)`-style on the expiry indexes), so no single
  transaction holds the write lock for long. Then `PRAGMA incremental_vacuum` and a
  `wal_checkpoint(TRUNCATE)` at a quiet moment. Expiry becomes exact instead of DynamoDB's lazy
  sweep, which can lag 48 h.

### What gets simpler

Removed with DynamoDB: `CompactPayload` and `MAILBOX_COMPACT_PAYLOADS`; the depth cache
(`depthCounts`, `DEPTH_CACHE_RESEED_MS`, `noteWrite`); the empty-poll cache (`emptyPolls`,
`EMPTY_POLL_*`); throughput caps (`MAILBOX_MAX_*_UNITS`, the background `UpdateTable` loop); the
throttling→503 handler; the AWS SDK and its credentials. The in-memory store stays for tests and
local development.

### Durability

- **Process crash or restart:** nothing acknowledged is lost (`synchronous=FULL`, WAL).
- **Host or volume loss:** Fly volumes live on one physical host and are not replicated.
  Litestream's replica is at most `sync-interval` (10 s) plus upload time behind. Recovery is a
  new volume and machine, with Litestream restoring from the replica on boot. That takes minutes,
  and clients see connection errors meanwhile and keep their outbox.
- **What lost posts mean: a blocker until the protocol heals them.** The sender got `204` and
  dropped the message from its outbox. A lost Location or Keepalive within an epoch is a gap the
  ratchet tolerates (skipped keys, up to `MAX_SKIPPED_KEYS`). A lost **transition frame** (the
  first message of a new sending epoch, §5.4.1) is not: the receiver only learns the sender's new
  token by reading it, so it never sees anything the sender posts afterwards. That direction of
  the friendship stays dead until a re-pair, and the spec already says so (§5.4.5: "the
  token-transition message is gone and the session will permanently desync"). Transition frames
  aren't rare. When both friends share, nearly every message follows a reply carrying a new DH
  key, so most posts start an epoch. A restore that loses 10 s (~20 posts) could break up to
  ~20 friendship directions. A lost `KeyExchangeInit` breaks that pairing the same way.
  DynamoDB avoids this by replicating across availability zones before acknowledging; Litestream
  replicates after.
- **The fix: keep the transition frame until the peer has read it.** This is already designed
  and reviewed as Appendix A.1 of `docs/long-absence-recovery.md` (deferred there because
  30-day, then 90-day, retention covered long absences). The sender keeps a copy of each epoch's
  transition frame (a `TransitionKeep` row, written in the same transaction as the encrypt and
  outbox insert) until the ratchet proves the peer read it (the same event that emits
  `Effect.CancelPut`, §5.4.3), and re-PUTs it with `msgId = sha256(ct)`. It's only eligible once
  its own outbox row is gone, so it can't overtake an older frame still queued for the same token.
  While the server still holds it, a re-PUT is a dedup hit with no write. If the server lost it,
  the re-PUT restores it, the receiver ratchets to the new token, and the other lost frames are
  ordinary skipped-key gaps. If the receiver already read it, the copy lands on a token it no
  longer polls and expires. A.2 recommends putting it in `ProtocolCore` so the exhaustive and
  property tests check the real rule; that regenerates the golden transcript but changes no wire
  format. Differences for this purpose:
  - **When to re-PUT:** A.1 re-PUTs every 3 days and on the writer's return, aimed at retention
    expiry. Server loss needs a faster cadence. Re-PUT on the poll after a `204` and then on each
    poll until released would be about one dedup read per outstanding frame per poll. That's free
    on SQLite.
  - **Server changes:** A.1's "dedup honours expiry" and "touch on duplicate" are for continuous
    presence across retention expiry, not for this. Neither is needed here. After a loss the
    dedup record is gone too, so the re-PUT inserts.
  - **`KeyExchangeInit`:** not covered by A.1. The scanner keeps it until the inviter's first
    frame arrives.
  - The schedule tests (`ScheduleInterleavingPropertyTest`, `ExhaustiveScheduleTest`) gain a
    "server loses acknowledged posts" fault.
- **It rolls out per sender, with no coordination.** Receivers need no change: a re-post is either
  a dedup hit that never reaches them, or it restores a frame they never read. A receiver that did
  read it has retired that token and never polls it again, so the copy just expires. An upgraded
  Bob protects the Bob → Alice direction whatever Alice runs. The server doesn't have to wait for
  it either: a volume loss is rare and costs only the last ~10 s of posts, so switching to SQLite
  first is an accepted risk for the directions whose sender hasn't upgraded yet.
- **Until then:** after a host failure, wait for the volume to come back rather than restoring from
  the replica, unless the volume is actually lost. With the prerequisite in place, restoring is
  harmless and the spec's "MUST durably persist" (§10.2) can say "to local disk, replicated
  within seconds".
- **Why not replicate synchronously instead:** SQLite writes one file, and a Fly machine mounts
  one volume, so a second copy means a second machine and a network protocol. Synchronous options
  are Raft clusters (rqlite, dqlite), which need three machines to survive one failure, and
  replication ops of their own. LiteFS and Litestream are asynchronous. Holding each `204` until
  Litestream has uploaded would mean reaching into Litestream's internals. Making the protocol
  tolerate a lost frame is cheaper and covers more failures.
- **Backup lag alarm:** the health endpoint (or the dead-man's-switch ping) should fail if
  Litestream hasn't uploaded for several minutes, so a broken backup doesn't go unnoticed until
  it's needed.

### Retention and privacy

The spec promises short retention (§2.1.1: dedup records 7 days, messages deleted once read,
request logs carry neither tokens nor IPs). DynamoDB keeps no backups today (point-in-time
recovery is off), so a delete there is final. SQLite adds three places deleted rows can linger:

1. **Free pages and the WAL.** With `secure_delete=ON`, deleted content is overwritten in the main
   file. Its old copies in the WAL last until a checkpoint reuses them, so `evict` runs a
   `TRUNCATE` checkpoint regularly.
2. **Litestream's replica** holds the database's history for its retention window (snapshot
   `retention`, default 24 h, and `l0-retention`). Set both as short as recovery needs (e.g. 24 h),
   and add a bucket lifecycle rule as a backstop.
3. **Fly's scheduled volume snapshots** (daily, kept 5 days by default) duplicate what Litestream
   already covers. Turn them off, or keep one day.

The stored data is what DynamoDB holds today: opaque ciphertexts, routing tokens, msgIds and
timestamps. The spec's §2.1.1 and §10.2 get one sentence: encrypted backups of the server store
keep deleted data for up to 24 h. The bucket gets its own credentials with access to that bucket
only.

### Scaling

One shared-CPU machine running SQLite handles thousands of small write transactions a second. We
use about 2 posts/s, and the busiest minutes reach ~7 posts/s. The in-process rate limiter, per-token locks
and caches already tie the server to one process, so DynamoDB never bought horizontal scaling. If
one machine ever isn't enough, mailboxes shard cleanly: tokens are random and independent, so a
thin router can send `hash(token) mod N` to one of N machines, each with its own database and
backup.

### Deploys

A machine with a volume can't overlap with its replacement, so every deploy stops the old machine
before starting the new one: a few seconds of refused connections, like `fly secrets set` causes
today. Clients already retry. `auto_stop_machines` keeps working; the volume stays attached.

## Migration

The live data is small (late December: 174k unread messages, ~136 MB; 1.05M dedup records,
~127 MB). Scanning it once costs under a cent, so copy it once at cutover instead of reading both
stores for weeks, as the Redis → DynamoDB move did.

1. **Build and test** `SqliteMailboxState` behind `MAILBOX_STORE=sqlite|dynamo` (default `dynamo`).
   Run the `DynamoMailboxStateTest` behaviour cases against it too: dedup, expired-row replacement,
   the depth cap, drain order, malformed payloads and acks. Add a crash test that kills the process
   mid-transaction and reopens the database.
2. **Infrastructure, idle.** Create the volume and an R2 bucket (EU jurisdiction) with a token scoped to it, add Litestream to the image as the
   entrypoint wrapper (`litestream replicate -exec /app/bin/server`, with
   `litestream restore -if-db-not-exists -if-replica-exists` before it), deploy with the store
   still `dynamo`. Run a restore drill: delete a scratch volume's database and check it comes back
   from the replica.
3. **Cutover** (a `server-v*` release; it needn't wait for the transition-frame re-post, see
   [Durability](#durability)): on startup with `MAILBOX_STORE=sqlite` and an empty
   database, scan both DynamoDB tables into SQLite (decoding compact items with
   `CompactPayload.decode`) before binding the port, then serve from SQLite. The machine is down for
   the scan, about a minute, and posts during it are retried by clients. Check the row counts
   against `describe-table` and watch the post-rate log and 5xx for an hour.
4. **Keep DynamoDB untouched for two weeks.** Rolling back means redeploying the previous tag, but
   posts made after cutover exist only in SQLite, so a rollback drops them: a gap for Locations, a
   possible re-pair for sessions whose transition frame was lost. Unlike a volume loss, that's every
   post since cutover, not 10 s, so it's the bigger risk of the two. Senders with the re-post heal
   from it too; the rest would need re-pairs. So rollback is for emergencies only (consistent with
   not supporting downgrades). A reverse export isn't worth building.
5. **Clean up:** delete the tables and the `where-api-dynamodb` IAM user, remove the DynamoDB code
   and its secrets, and lower the AWS Budget to match what's left.

## Open questions

- **Protocol v2 (#501).** Its ML-KEM offer is another message whose loss breaks pairing. Alice
  should re-post it while the invite is open, like the transition frame. Its anti-hiding argument
  ("the offer is always the oldest message") doesn't hold for an offer restored after junk arrived,
  so #501 should say what happens then (Bob's `kem_commit` check still rejects junk; the question
  is only whether junk can push the offer past the 50-message GET window).

- **`sync-interval`:** with the prerequisite in place, the window only costs skipped-key gaps, so
  10 s is fine. On R2, 1 s (~2.6M writes/month) would cost about $7/month beyond the free tier.
- **The unread backlog.** 174k unread messages is large for ~300 devices. They're probably posts to
  friends whose device stopped polling, which senders keep sending to (throttled to one per 5 min)
  for 7 days until `isStale` pauses them. That's up to ~2,000 writes per dead friendship. It's
  worth confirming and possibly shortening, whatever the store.
