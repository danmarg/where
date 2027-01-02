package net.af0.where

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.calllogging.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.routing.delete
import io.ktor.utils.io.readRemaining
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.io.readByteArray
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import net.af0.where.e2ee.EncryptedMessagePayload
import net.af0.where.e2ee.MAILBOX_PAGE_LIMIT
import net.af0.where.e2ee.MAILBOX_RETENTION_SECONDS
import net.af0.where.e2ee.STORE_GENERATION_HEADER
import org.slf4j.LoggerFactory
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.awscore.retry.AwsRetryStrategy
import software.amazon.awssdk.core.SdkBytes
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.BatchGetItemRequest
import software.amazon.awssdk.services.dynamodb.model.BatchWriteItemRequest
import software.amazon.awssdk.services.dynamodb.model.BillingMode
import software.amazon.awssdk.services.dynamodb.model.ConditionalCheckFailedException
import software.amazon.awssdk.services.dynamodb.model.CreateTableRequest
import software.amazon.awssdk.services.dynamodb.model.DeleteItemRequest
import software.amazon.awssdk.services.dynamodb.model.DeleteRequest
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.GetItemRequest
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndex
import software.amazon.awssdk.services.dynamodb.model.GlobalSecondaryIndexUpdate
import software.amazon.awssdk.services.dynamodb.model.IndexStatus
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement
import software.amazon.awssdk.services.dynamodb.model.KeyType
import software.amazon.awssdk.services.dynamodb.model.KeysAndAttributes
import software.amazon.awssdk.services.dynamodb.model.OnDemandThroughput
import software.amazon.awssdk.services.dynamodb.model.Projection
import software.amazon.awssdk.services.dynamodb.model.ProjectionType
import software.amazon.awssdk.services.dynamodb.model.PutItemRequest
import software.amazon.awssdk.services.dynamodb.model.QueryRequest
import software.amazon.awssdk.services.dynamodb.model.ResourceInUseException
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException
import software.amazon.awssdk.services.dynamodb.model.ReturnValue
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType
import software.amazon.awssdk.services.dynamodb.model.Select
import software.amazon.awssdk.services.dynamodb.model.TableDescription
import software.amazon.awssdk.services.dynamodb.model.TableStatus
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveSpecification
import software.amazon.awssdk.services.dynamodb.model.TimeToLiveStatus
import software.amazon.awssdk.services.dynamodb.model.UpdateGlobalSecondaryIndexAction
import software.amazon.awssdk.services.dynamodb.model.UpdateTableRequest
import software.amazon.awssdk.services.dynamodb.model.UpdateTimeToLiveRequest
import software.amazon.awssdk.services.dynamodb.model.WriteRequest
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

// ---------------------------------------------------------------------------
// Server module
// ---------------------------------------------------------------------------

private val json =
    Json {
        classDiscriminator = "type"
        ignoreUnknownKeys = true
    }

private const val RATE_LIMIT_WINDOW_MS = 60 * 1000L
private const val MAX_BODY_BYTES = 4 * 1024
private const val POLL_BASELINE_LATENCY_MS = 50L

/** How long an unread message is kept: long enough for a device to be away that long (§10.2). */
internal const val MAILBOX_TTL_MS = MAILBOX_RETENTION_SECONDS * 1000L

/**
 * How long a message's dedup record is kept: only long enough for retries, since these records
 * (one per post, kept after the message is read) are the server's lasting traffic log (§2.1.1, §10.2).
 */
internal const val RECEIVED_IDS_TTL_MS = 7 * 24 * 60 * 60 * 1000L

/**
 * How long an unread message other than a session frame is kept. A KeyExchangeInit only matters
 * while its invite is valid (48 h), so there's no reason to hold a scanner's key and name for
 * [MAILBOX_TTL_MS]; any other type (or junk) gets no more than that either.
 *
 * This is also a lower bound clients rely on: the proposed protocol version 2 posts a KemKeyOffer
 * when an invite is created and caps the invite's expiry at 6 days so the offer outlives it
 * (spec §4.5.2 step 3, §10.2). Shortening this below 7 days breaks those invites; the server can't
 * tell an offer from junk, so it can't be given a separate TTL. When version 2 is implemented this
 * moves to a shared constant, like MAILBOX_RETENTION_SECONDS, and the client's cap is derived from it.
 */
internal const val SHORT_MESSAGE_TTL_MS = 7 * 24 * 60 * 60 * 1000L

/** The wire `type` of a session frame, the only payload kept for [MAILBOX_TTL_MS]. */
internal val SESSION_FRAME_TYPE = EncryptedMessagePayload.serializer().descriptor.serialName

/** The TTL for [payload]: a session frame is kept for the retention, anything else shorter. */
internal fun messageTtlMs(payload: JsonElement): Long {
    val type = ((payload as? JsonObject)?.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.content
    return if (type == SESSION_FRAME_TYPE) MAILBOX_TTL_MS else SHORT_MESSAGE_TTL_MS
}

/** Maximum messages retained per token. Prevents unbounded memory growth from floods. */
private const val MAX_QUEUE_DEPTH = 10000

/** Maximum messages returned in a single poll request. */
private const val MAX_MESSAGES_PER_POLL = MAILBOX_PAGE_LIMIT

/** Maximum POST requests per token within the rate-limit window.
 * Increased 10x to accommodate WAL retry bursts during reconnects (e.g. 20 friends x 50 retries).
 */
internal const val RATE_LIMIT_MAX_POSTS = 1000

/** Maximum GET requests per token within the rate-limit window. */
internal const val RATE_LIMIT_MAX_GETS = 2000

// ---------------------------------------------------------------------------
// In-process rate limiter (used by the in-memory store)
// ---------------------------------------------------------------------------

/**
 * Tracks per-token POST/GET counts and per-IP POST counts entirely in the JVM
 * process. Rate-limit counters are short-lived,
 * so keeping them out of the persistent store avoids a write per request.
 *
 * Thread-safe via ConcurrentHashMap + ConcurrentLinkedQueue; no locking needed
 * because we only need approximate counts (a few extra requests past the limit
 * are harmless, and missing a concurrent removal is safe).
 */
class InProcessRateLimiter {
    private val postTimes = ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>()
    private val getTimes = ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>()
    private val ipTimes = RequestKind.entries.associateWith { ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>() }

    fun checkPost(token: String): Boolean = check(postTimes, token, RATE_LIMIT_MAX_POSTS)

    fun checkGet(token: String): Boolean = check(getTimes, token, RATE_LIMIT_MAX_GETS)

    fun checkIp(
        ip: String,
        kind: RequestKind = RequestKind.WRITE,
    ): Boolean = check(ipTimes.getValue(kind), ip, kind.ipLimit)

    /**
     * Trims timestamps older than [windowMs] and drops keys whose queues are then empty, so
     * maps don't grow by one entry per distinct token/IP forever. A check() racing with the
     * removal may count into an orphaned queue; that loses at most one request's count, which
     * is within this limiter's approximate-by-design contract.
     */
    fun evict(windowMs: Long = RATE_LIMIT_WINDOW_MS) {
        val cutoff = System.currentTimeMillis() - windowMs
        for (map in listOf(postTimes, getTimes) + ipTimes.values) {
            for (key in map.keys) {
                map.computeIfPresent(key) { _, q ->
                    q.removeIf { it < cutoff }
                    q.takeUnless { it.isEmpty() }
                }
            }
        }
    }

    internal fun trackedKeyCount(): Int = postTimes.size + getTimes.size + ipTimes.values.sumOf { it.size }

    private fun check(
        map: ConcurrentHashMap<String, ConcurrentLinkedQueue<Long>>,
        key: String,
        limit: Int,
    ): Boolean {
        val now = System.currentTimeMillis()
        val q = map.getOrPut(key) { ConcurrentLinkedQueue() }
        q.removeIf { it < now - RATE_LIMIT_WINDOW_MS }
        if (q.size >= limit) return false
        q.add(now)
        return true
    }
}

/**
 * Per-IP request budgets per [RATE_LIMIT_WINDOW_MS], in separate buckets so heavy polling
 * can't starve posts. Generous because carrier-grade NAT puts many clients behind one IP;
 * these are estimates, not measured — revisit against real per-IP traffic.
 */
enum class RequestKind(val ipLimit: Int) {
    WRITE(2000),
    READ(4000),
    DELETE(4000),
}

/**
 * Fixed pool of monitors for per-token mutual exclusion. A map of one lock per token grows
 * with every distinct token ever seen and can't be safely pruned (a pruned lock could be
 * held while a new one is handed out); striping bounds memory at the cost of occasional
 * unrelated tokens sharing a stripe.
 */
internal class StripedLocks(stripes: Int = 256) {
    private val locks = Array(stripes) { Any() }

    operator fun get(key: String): Any = locks[Math.floorMod(key.hashCode(), locks.size)]
}

enum class PostResult { STORED, DUPLICATE, REJECTED }

interface MailboxStore : AutoCloseable {
    fun checkIpRateLimit(
        ip: String,
        kind: RequestKind = RequestKind.WRITE,
    ): Boolean

    /**
     * Posts a [payload] to the inbox for [token]: [PostResult.STORED] if it was queued,
     * [PostResult.DUPLICATE] if [msgId] was already posted (an idempotent no-op that still counts
     * as success), [PostResult.REJECTED] if rate-limited or the mailbox is full.
     */
    fun postResult(
        token: String,
        payload: JsonElement,
        msgId: String? = null,
    ): PostResult

    /** [postResult] as a success flag: true unless the post was rejected. */
    fun post(
        token: String,
        payload: JsonElement,
        msgId: String? = null,
    ): Boolean = postResult(token, payload, msgId) != PostResult.REJECTED

    /**
     * Drains up to 50 messages from the inbox for [token].
     * Returns null if rate-limited.
     */
    fun drain(token: String): List<JsonElement>?

    /**
     * Deletes a specific message by [msgId]. Idempotent.
     */
    fun deleteById(
        token: String,
        msgId: String,
    ): Boolean

    /**
     * Deletes multiple messages by [msgIds]. Idempotent.
     */
    fun deleteByIds(
        token: String,
        msgIds: List<String>,
    ): Int

    /** Reclaim stale entries. No-op for implementations where the store handles expiry. */
    fun evict() {}

    /**
     * This store's generation (spec §10.2 item 4): a value that changes whenever the store is
     * replaced by one that may lack acknowledged writes (a restore, a rollback, a move), and
     * otherwise not, so clients can tell when to re-PUT their kept frames (§5.4.6). It must come
     * from something the restore itself replaces, never a value kept in the data (a restore would
     * bring the old value back). null: not tracked, no header.
     */
    val generation: String? get() = null

    override fun close() {}
}

/** Utility to help with testing eviction logic. */
fun MailboxStore.evictForTest(rateLimitWindowMs: Long) {
    if (this is InMemoryMailboxState) {
        evictWithParams(rateLimitWindowMs)
    }
}

// ---------------------------------------------------------------------------
// In-memory implementation (tests / local dev)
// ---------------------------------------------------------------------------

private data class MailboxEntry(val payload: JsonElement, val expiresAt: Long, val msgId: String? = null)

class InMemoryMailboxState(
    private val limiter: InProcessRateLimiter = InProcessRateLimiter(),
    private val clock: () -> Long = System::currentTimeMillis,
) : MailboxStore {
    private val mailboxes = ConcurrentHashMap<String, ConcurrentLinkedQueue<MailboxEntry>>()

    // Everything is lost when the process ends, so each instance is its own generation.
    override val generation: String = java.util.UUID.randomUUID().toString()

    // token -> msgId -> when its dedup record expires (ms), oldest first; see RECEIVED_IDS_TTL_MS.
    // Each token's map is only touched under that token's lock.
    private val receivedIds = ConcurrentHashMap<String, LinkedHashMap<String, Long>>()
    private val dummyQueue = ConcurrentLinkedQueue<MailboxEntry>()

    private val locks = StripedLocks()

    private fun getLock(token: String) = locks[token]

    override fun checkIpRateLimit(
        ip: String,
        kind: RequestKind,
    ) = limiter.checkIp(ip, kind)

    override fun postResult(
        token: String,
        payload: JsonElement,
        msgId: String?,
    ): PostResult =
        synchronized(getLock(token)) {
            val now = clock()

            if (msgId != null) {
                val seenUntil = receivedIds[token]?.get(msgId)
                if (seenUntil != null && seenUntil > now) return PostResult.DUPLICATE
            }

            if (!limiter.checkPost(token)) return PostResult.REJECTED

            val queue = mailboxes.getOrPut(token) { ConcurrentLinkedQueue() }
            queue.removeIf { it.expiresAt <= now }
            // The dedup record can expire before the message (RECEIVED_IDS_TTL_MS): a retry of a
            // message still queued must not queue it twice. Like DynamoMailboxState's conditional put.
            val alreadyQueued = msgId != null && queue.any { it.msgId == msgId }
            if (!alreadyQueued) {
                if (queue.size >= MAX_QUEUE_DEPTH) return PostResult.REJECTED
                queue.add(MailboxEntry(payload, now + messageTtlMs(payload), msgId))
            }
            if (msgId != null) {
                val ids = receivedIds.getOrPut(token) { LinkedHashMap() }
                ids.remove(msgId) // re-insert, so the map stays in expiry order
                ids[msgId] = now + RECEIVED_IDS_TTL_MS
            }
            return if (alreadyQueued) PostResult.DUPLICATE else PostResult.STORED
        }

    override fun drain(token: String): List<JsonElement>? {
        if (!limiter.checkGet(token)) return null
        val now = clock()
        val queue = mailboxes[token] ?: dummyQueue
        return queue.asSequence()
            .filter { it.expiresAt > now }
            .map { it.payload }
            .take(MAX_MESSAGES_PER_POLL)
            .toList()
    }

    override fun deleteById(
        token: String,
        msgId: String,
    ): Boolean {
        val queue = mailboxes[token] ?: return false
        return queue.removeIf { it.msgId == msgId }
    }

    override fun deleteByIds(
        token: String,
        msgIds: List<String>,
    ): Int {
        val queue = mailboxes[token] ?: return 0
        val initialSize = queue.size
        queue.removeIf { it.msgId in msgIds }
        return initialSize - queue.size
    }

    override fun evict() = evictWithParams(RATE_LIMIT_WINDOW_MS)

    // Kept for tests that need to drive eviction with a custom window.
    internal fun evictWithParams(rateLimitWindowMs: Long) {
        limiter.evict(rateLimitWindowMs)

        val now = clock()
        // Under the token's lock: post() adds to the queue it got from the map while holding it,
        // so removing an emptied queue unlocked could drop a message post() just answered true for.
        mailboxes.keys.forEach { token ->
            synchronized(getLock(token)) {
                mailboxes.computeIfPresent(token) { _, q ->
                    q.removeIf { it.expiresAt <= now }
                    if (q.isEmpty()) null else q
                }
            }
        }

        receivedIds.forEach { (token, ids) ->
            synchronized(getLock(token)) {
                // Oldest first, so expired records are a prefix, then the size cap trims from the front.
                val oldestFirst = ids.entries.iterator()
                while (oldestFirst.hasNext()) {
                    val (_, expiresAt) = oldestFirst.next()
                    if (expiresAt > now && ids.size <= MAX_QUEUE_DEPTH) break
                    oldestFirst.remove()
                }
                if (ids.isEmpty()) receivedIds.remove(token)
            }
        }
    }
}

// ---------------------------------------------------------------------------
// DynamoDB implementation
// ---------------------------------------------------------------------------

/**
 * Builds a [DynamoDbClient] from explicit credentials rather than relying on the SDK's default
 * credential chain (instance metadata, profile files, etc). This app only ever runs on Fly with
 * static keys passed as secrets, so an explicit provider fails fast with a clear config error
 * instead of the chain silently trying (and failing) several irrelevant credential sources first.
 *
 * [endpointOverride] is for pointing at DynamoDB Local in tests; left null in production so the
 * SDK routes to the real regional endpoint.
 */
fun createDynamoDbClient(
    accessKeyId: String,
    secretAccessKey: String,
    region: String,
    endpointOverride: String? = null,
): DynamoDbClient =
    DynamoDbClient.builder()
        .region(Region.of(region))
        .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKeyId, secretAccessKey)))
        .apply { endpointOverride?.let { endpointOverride(URI(it)) } }
        // The SDK default (9 attempts with growing backoff) holds a request for a long time when
        // DynamoDB is throttling, e.g. at the throughput cap, so a flood ties up the server before
        // the 503 goes out. Fail after a few attempts instead; clients poll and retry anyway.
        .overrideConfiguration {
            it.retryStrategy(
                AwsRetryStrategy.standardRetryStrategy().toBuilder().maxAttempts(DYNAMO_MAX_ATTEMPTS).build(),
            )
        }
        .build()

private const val DYNAMO_MAX_ATTEMPTS = 3

/**
 * A smaller DynamoDB layout for location messages. DynamoDB bills a write unit per started 1 KB of
 * item, and an EncryptedMessage stored as its JSON string comes to ~1.13 KB, so each put, delete
 * and their GSI copies cost 2 units. Storing the base64 fields as raw bytes and dropping the parts
 * the item already holds (the type, implied by the layout, and msgId, which is the sort key) brings
 * it to ~780 B, 1 unit each.
 *
 * Only a payload that is exactly what clients send is compacted: these keys in this order, an
 * integer `v`, canonical padded base64, and the path's msgId. [decode] then rebuilds JSON that is
 * byte-identical to the original. Anything else (other message types, new fields, a client that
 * omits defaults) is stored as its JSON string, as before.
 *
 * Rollout: a server without [decode] can't read these items, and GET fails for their token until
 * they're acked or expire, so writing them is behind DynamoMailboxState.compactPayloads
 * (MAILBOX_COMPACT_PAYLOADS). Turning the flag off is always safe, but it only stops new compact
 * writes: existing compact items stay compact. Rolling back to a binary from before this layout
 * needs the flag off and every compact item acked or expired (TTL is a lazy upper bound).
 */
internal object CompactPayload {
    private val KEYS = listOf("type", "v", "envelope", "ct", "msgId")
    private val TYPE = SESSION_FRAME_TYPE
    private val UNSIGNED_INT = Regex("0|[1-9][0-9]*")
    private val ATTRIBUTES = setOf("v", "e", "c")

    /** The attributes that replace `payload` for [payload], or null if it doesn't qualify. */
    fun encode(
        payload: JsonElement,
        msgId: String?,
    ): Map<String, AttributeValue>? {
        if (msgId == null || payload !is JsonObject || payload.keys.toList() != KEYS) return null
        val type = payload.getValue("type") as? JsonPrimitive ?: return null
        val v = payload.getValue("v") as? JsonPrimitive ?: return null
        val innerMsgId = payload.getValue("msgId") as? JsonPrimitive ?: return null
        if (!type.isString || type.content != TYPE) return null
        if (v.isString || !UNSIGNED_INT.matches(v.content) || v.content.toIntOrNull() == null) return null
        if (!innerMsgId.isString || innerMsgId.content != msgId) return null
        val envelope = canonicalBase64(payload.getValue("envelope")) ?: return null
        val ct = canonicalBase64(payload.getValue("ct")) ?: return null
        return mapOf(
            "v" to AttributeValue.fromN(v.content),
            "e" to AttributeValue.fromB(SdkBytes.fromByteArray(envelope)),
            "c" to AttributeValue.fromB(SdkBytes.fromByteArray(ct)),
        )
    }

    /** True if [item] uses the compact layout: it has any of its attributes, rather than `payload`. */
    fun isCompact(item: Map<String, AttributeValue>): Boolean = item.keys.any { it in ATTRIBUTES }

    /**
     * The original payload JSON for a compact item [encode] wrote, or null if [item] is malformed
     * (an attribute missing, of the wrong DynamoDB type, empty, or `v` not an unsigned Int). Check
     * [isCompact] first: this never falls back to `payload`, so a half-compact item fails here
     * rather than somewhere less obvious.
     */
    fun decode(item: Map<String, AttributeValue>): JsonElement? {
        val version =
            item["v"]?.n()?.takeIf { UNSIGNED_INT.matches(it) }?.toIntOrNull() ?: return null
        val envelope = item["e"]?.b()?.asByteArray()?.takeIf { it.isNotEmpty() } ?: return null
        val ciphertext = item["c"]?.b()?.asByteArray()?.takeIf { it.isNotEmpty() } ?: return null
        val msgId = item["msgId"]?.s() ?: return null
        val base64 = Base64.getEncoder()
        return buildJsonObject {
            put("type", TYPE)
            put("v", version)
            put("envelope", base64.encodeToString(envelope))
            put("ct", base64.encodeToString(ciphertext))
            put("msgId", msgId)
        }
    }

    // Decoded bytes only if re-encoding gives back the same string, which rules out missing
    // padding, the URL-safe alphabet and stray bits the decoder would drop. Empty is rejected too.
    private fun canonicalBase64(element: JsonElement): ByteArray? {
        val s = (element as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val bytes = runCatching { Base64.getDecoder().decode(s) }.getOrNull() ?: return null
        return bytes.takeIf { it.isNotEmpty() && Base64.getEncoder().encodeToString(it) == s }
    }
}

/** A table or index was still not ACTIVE when the wait for it ran out. */
internal class TableNotIdleException(table: String, waitedMs: Long) :
    Exception("$table still updating after ${waitedMs / 1000}s")

/**
 * DynamoDB-backed mailbox store. Two tables, mirroring the same split PostgresMailboxState used
 * and for the same reason: mailbox_received_ids must outlive message deletion, so idempotency
 * can't be folded into the messages table.
 *
 * Both tables use on-demand (PAY_PER_REQUEST) billing - pure per-operation cost with no idle
 * charge, unlike Neon's compute-hour billing which is what killed the Postgres attempt for this
 * poll-heavy traffic pattern. Both use DynamoDB's native TTL on `expiresAt`, so - like Firestore
 * would have - there's no manual eviction sweep to run at all; drain()/post() already filter
 * expiresAt > now in-query, so the TTL sweep's up-to-48h background deletion lag is
 * correctness-neutral, same reasoning already used for Postgres's evict().
 *
 * Primary key is (token, msgId) rather than (token, postedAt+msgId) specifically so
 * deleteById/deleteByIds - which only ever know msgId, not postedAt - are direct O(1)
 * DeleteItem calls with no secondary index or lookup needed. drain() needs postedAt order
 * though, so messagesTable also carries a [POSTED_AT_INDEX_NAME] GSI (token hash + postedAt
 * range, ALL projection) purely for that read path - see drain()'s doc for why a client-side
 * sort over the whole partition wasn't good enough at this app's actual traffic shape.
 *
 * post()'s dedup-check + depth-check + insert sequence is serialized per token via [locks],
 * the same pattern the deleted PostgresMailboxState used. That's sufficient (rather than a
 * DynamoDB transaction) because Fly runs this server as exactly one JVM (`max_machines_running
 * = 1` in fly.toml) - there is never a second writer to race against.
 *
 * The depth guard itself is backed by [depthCounts], an in-process cache of each token's live
 * message count, lazily seeded from one real (paginated, exact) count query and then maintained
 * by simple increment/decrement on post/delete - see currentDepth()'s doc for why a per-post
 * COUNT scan was too expensive under real sustained traffic (one party posting steadily while
 * the other is offline for hours/days - not just an abuse scenario) and how its one failure
 * mode (overcounting rows that expired without an app delete) is bounded by a daily re-count.
 */
class DynamoMailboxState(
    private val client: DynamoDbClient,
    private val limiter: InProcessRateLimiter = InProcessRateLimiter(),
    private val messagesTable: String = "where_mailbox_messages",
    private val receivedIdsTable: String = "where_mailbox_received_ids",
    // Write location messages in [CompactPayload]'s layout. drain() reads both layouts whatever
    // this is set to; see CompactPayload for why it's a flag.
    private val compactPayloads: Boolean = false,
    // Hard ceiling on each table's (and the GSI's) on-demand request units per second, so a flood
    // of traffic gets throttled instead of billed without limit. null = uncapped.
    private val maxReadUnits: Long? = null,
    private val maxWriteUnits: Long? = null,
    // How long the background cap update waits for a table to settle, and how long it waits before
    // each retry after a failed attempt (the last delay repeats). Parameters so tests can shorten them.
    private val capIdleTimeoutMs: Long = TABLE_IDLE_TIMEOUT_MS,
    private val capRetryDelaysMs: List<Long> = CAP_RETRY_DELAYS_MS,
    private val clock: () -> Long = System::currentTimeMillis,
) : MailboxStore {
    init {
        require(capRetryDelaysMs.isNotEmpty()) { "capRetryDelaysMs must not be empty" }
    }

    private val locks = StripedLocks()
    private val depthCounts = ConcurrentHashMap<String, CachedDepth>()

    /**
     * Per-token state behind drain()'s negative cache. [gen] is a unique id issued at each post() write (before
     * and after each), [lastPostAt] is the clock at the last bump, and [emptyAt] is the clock
     * when a drain query that came back empty started (null: none cached).
     */
    private data class EmptyPollState(val gen: Long, val lastPostAt: Long, val emptyAt: Long?)

    private val emptyPolls = ConcurrentHashMap<String, EmptyPollState>()

    // Generations come from one counter shared by all tokens and never reused, so an entry evicted
    // and recreated can never match the generation a drain read before the eviction.
    private val nextPollGen = java.util.concurrent.atomic.AtomicLong()

    private fun noteWrite(token: String) {
        val now = clock()
        emptyPolls.compute(token) { _, _ -> EmptyPollState(nextPollGen.incrementAndGet(), now, null) }
    }

    /** A token's live message count, and when it was last counted from the table (ms). */
    private data class CachedDepth(val count: Int, val countedAt: Long)

    private fun getLock(token: String) = locks[token]

    // Applies the throughput cap to tables that already exist. Off the startup path because an
    // index update takes minutes and the server would otherwise not listen for that long; until it
    // finishes the tables keep their previous cap (or none). Retries until it succeeds, so a
    // transient failure doesn't leave the tables uncapped until the next deploy.
    private var capThread: Thread? = null
    private val capLog = LoggerFactory.getLogger("Server")

    // Set by close(): an interrupt that lands inside an SDK call comes back as an ordinary
    // exception (the SDK wraps it), so the cap thread can't rely on seeing InterruptedException.
    @Volatile
    private var closed = false

    /** True once the configured cap is confirmed on both tables (never true when none is configured). */
    @Volatile
    internal var throughputCapApplied = false
        private set

    // DynamoDB restores (point-in-time or from a backup) always create a new table, with a new
    // TableId, so the pair of ids changes exactly when either table was replaced; restarts,
    // auto-starts and redeploys keep it. Writes acknowledged by DynamoDB are otherwise durable.
    override val generation: String

    init {
        val messagesId = ensureTable(messagesTable, withPostedAtIndex = true)
        val receivedIdsId = ensureTable(receivedIdsTable, withPostedAtIndex = false)
        // Hashed to fit the header's 64 characters (spec §10.2 item 4).
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("$messagesId\n$receivedIdsId".toByteArray())
        generation = "ddb-" + digest.take(16).joinToString("") { "%02x".format(it) }
        if (onDemandCap() == null) {
            capLog.info("DynamoDB throughput cap: not configured; existing tables are left as they are")
        } else {
            capLog.info(
                "DynamoDB throughput cap: read=${capUnits(maxReadUnits)}, write=${capUnits(maxWriteUnits)}; applying in the background",
            )
            capThread =
                Thread(::applyThroughputCapWithRetries, "dynamo-throughput-cap").apply {
                    isDaemon = true
                    start()
                }
        }
    }

    private fun capUnits(v: Long?) = if (v == null || v == UNLIMITED_UNITS) "unlimited" else v.toString()

    private fun applyThroughputCapWithRetries() {
        var attempt = 0
        while (!closed) {
            try {
                ensureThroughputCap(messagesTable, withPostedAtIndex = true)
                ensureThroughputCap(receivedIdsTable, withPostedAtIndex = false)
                throughputCapApplied = true
                capLog.info("DynamoDB throughput cap in place: read=${capUnits(maxReadUnits)}, write=${capUnits(maxWriteUnits)}")
                return
            } catch (_: InterruptedException) {
                return // close() while an update was still being awaited.
            } catch (e: Exception) {
                if (closed) return // the failure is the client closing under us, not a real one.
                val delayMs = capRetryDelaysMs[minOf(attempt++, capRetryDelaysMs.size - 1)]
                capLog.error(
                    "Could not apply throughput cap (${e::class.simpleName}: ${e.message}); " +
                        "tables keep their previous cap; retrying in ${delayMs / 1000}s",
                )
                try {
                    Thread.sleep(delayMs)
                } catch (_: InterruptedException) {
                    return
                }
            }
        }
    }

    /** Waits for the background cap update started at construction; for tests. */
    internal fun awaitThroughputCap(timeoutMs: Long = 60_000L) {
        capThread?.join(timeoutMs)
    }

    /** Creates [tableName] if it is missing, and returns its TableId. */
    private fun ensureTable(
        tableName: String,
        withPostedAtIndex: Boolean,
    ): String {
        val exists =
            try {
                client.describeTable { it.tableName(tableName) }
                true
            } catch (e: ResourceNotFoundException) {
                false
            }
        if (!exists) createTable(tableName, withPostedAtIndex)
        // Checked on every startup, not just after creation: a table created by hand, or by a
        // run that died before enabling TTL, would otherwise retain messages forever.
        ensureTtl(tableName)
        // TableId, or (should a DynamoDB without it, like an old DynamoDB Local, leave it out) the
        // ARN and creation time, which a restore also changes.
        val table = client.describeTable { it.tableName(tableName) }.table()
        return table.tableId() ?: "${table.tableArn()}@${table.creationDateTime()?.toEpochMilli()}"
    }

    /**
     * The cap to enforce, or null when neither limit is configured (the tables are then left alone).
     * A limit left unset while the other is set means unlimited, which DynamoDB spells -1; setting
     * both to -1 therefore removes an existing cap.
     */
    private fun onDemandCap(): OnDemandThroughput? =
        if (maxReadUnits == null && maxWriteUnits == null) {
            null
        } else {
            OnDemandThroughput.builder()
                .maxReadRequestUnits(maxReadUnits ?: UNLIMITED_UNITS)
                .maxWriteRequestUnits(maxWriteUnits ?: UNLIMITED_UNITS)
                .build()
        }

    /**
     * [onDemandCap] for a new table: only the limits actually set, since CreateTable rejects -1
     * (it is valid only on UpdateTable, to lift a limit), or null when there is nothing to set.
     */
    private fun capForNewTable(): OnDemandThroughput? {
        val read = maxReadUnits?.takeIf { it > 0 }
        val write = maxWriteUnits?.takeIf { it > 0 }
        if (read == null && write == null) return null
        return OnDemandThroughput.builder().maxReadRequestUnits(read).maxWriteRequestUnits(write).build()
    }

    /**
     * Applies the configured on-demand throughput cap to an existing table and its GSI, returning
     * only when both are in place and settled. Throws if it can't (missing UpdateTable permission,
     * a table that won't settle), for [applyThroughputCapWithRetries] to log and retry; every step
     * checks the live state first, so a retry picks up wherever the last attempt stopped. A table
     * created by [createTable] already carries the cap, so this changes nothing for it.
     */
    private fun ensureThroughputCap(
        tableName: String,
        withPostedAtIndex: Boolean,
    ) {
        val cap = onDemandCap() ?: return
        // A previous deploy's update may still be running; UpdateTable is refused while it is.
        var table = awaitTableIdle(tableName)

        // DynamoDB reports an unlimited (or never set) limit as -1 or leaves it out.
        fun OnDemandThroughput?.matches() =
            (this?.maxReadRequestUnits() ?: UNLIMITED_UNITS) == cap.maxReadRequestUnits() &&
                (this?.maxWriteRequestUnits() ?: UNLIMITED_UNITS) == cap.maxWriteRequestUnits()
        if (withPostedAtIndex) {
            val gsi = table.globalSecondaryIndexes().firstOrNull { it.indexName() == POSTED_AT_INDEX_NAME }
            if (gsi != null && !gsi.onDemandThroughput().matches()) {
                client.updateTable(
                    UpdateTableRequest.builder()
                        .tableName(tableName)
                        .globalSecondaryIndexUpdates(
                            GlobalSecondaryIndexUpdate.builder()
                                .update(
                                    UpdateGlobalSecondaryIndexAction.builder()
                                        .indexName(POSTED_AT_INDEX_NAME)
                                        .onDemandThroughput(cap)
                                        .build(),
                                )
                                .build(),
                        )
                        .build(),
                )
                // An index update leaves the index UPDATING for a minute or more, and the table
                // update below is refused until it finishes. Decide the table step from the
                // settled state, not the one read before the index update.
                table = awaitTableIdle(tableName)
            }
        }
        if (!table.onDemandThroughput().matches()) {
            client.updateTable(UpdateTableRequest.builder().tableName(tableName).onDemandThroughput(cap).build())
            awaitTableIdle(tableName)
        }
    }

    /**
     * Polls until the table and all its indexes are ACTIVE and returns that description. Throws
     * [TableNotIdleException] if they aren't within [capIdleTimeoutMs], rather than handing back a
     * table that is still changing.
     */
    private fun awaitTableIdle(tableName: String): TableDescription {
        val deadline = System.currentTimeMillis() + capIdleTimeoutMs
        while (true) {
            val table = client.describeTable { it.tableName(tableName) }.table()
            val idle =
                table.tableStatus() == TableStatus.ACTIVE &&
                    table.globalSecondaryIndexes().all { it.indexStatus() == IndexStatus.ACTIVE }
            if (idle) return table
            if (System.currentTimeMillis() >= deadline) throw TableNotIdleException(tableName, capIdleTimeoutMs)
            Thread.sleep(minOf(TABLE_IDLE_POLL_MS, capIdleTimeoutMs))
        }
    }

    private fun ensureTtl(tableName: String) {
        // Best-effort: if the deploy credentials lack DescribeTimeToLive/UpdateTimeToLive, warn
        // loudly rather than crash-looping the server on startup.
        try {
            val status = client.describeTimeToLive { it.tableName(tableName) }.timeToLiveDescription()?.timeToLiveStatus()
            if (status == TimeToLiveStatus.ENABLED || status == TimeToLiveStatus.ENABLING) return
            client.updateTimeToLive(
                UpdateTimeToLiveRequest.builder()
                    .tableName(tableName)
                    .timeToLiveSpecification(
                        TimeToLiveSpecification.builder().attributeName("expiresAt").enabled(true).build(),
                    )
                    .build(),
            )
        } catch (e: DynamoDbException) {
            LoggerFactory.getLogger(
                "Server",
            ).error("Could not verify/enable TTL on $tableName (${e::class.simpleName}); messages may never expire")
        }
    }

    private fun createTable(
        tableName: String,
        withPostedAtIndex: Boolean,
    ) {
        try {
            val attributeDefinitions =
                mutableListOf(
                    AttributeDefinition.builder().attributeName("token").attributeType(ScalarAttributeType.S).build(),
                    AttributeDefinition.builder().attributeName("msgId").attributeType(ScalarAttributeType.S).build(),
                )
            val createTableRequest =
                CreateTableRequest.builder()
                    .tableName(tableName)
                    .billingMode(BillingMode.PAY_PER_REQUEST)
                    .also { b -> capForNewTable()?.let { b.onDemandThroughput(it) } }
                    .keySchema(
                        KeySchemaElement.builder().attributeName("token").keyType(KeyType.HASH).build(),
                        KeySchemaElement.builder().attributeName("msgId").keyType(KeyType.RANGE).build(),
                    )
            if (withPostedAtIndex) {
                attributeDefinitions.add(
                    AttributeDefinition.builder().attributeName("postedAt").attributeType(ScalarAttributeType.N).build(),
                )
                createTableRequest.globalSecondaryIndexes(
                    GlobalSecondaryIndex.builder()
                        .indexName(POSTED_AT_INDEX_NAME)
                        .keySchema(
                            KeySchemaElement.builder().attributeName("token").keyType(KeyType.HASH).build(),
                            KeySchemaElement.builder().attributeName("postedAt").keyType(KeyType.RANGE).build(),
                        )
                        .projection(Projection.builder().projectionType(ProjectionType.ALL).build())
                        .also { b -> capForNewTable()?.let { b.onDemandThroughput(it) } }
                        .build(),
                )
            }
            client.createTable(createTableRequest.attributeDefinitions(attributeDefinitions).build())
        } catch (e: ResourceInUseException) {
            // Another process/run already created it between our describeTable and createTable -
            // fall through to the waiter below, which is safe to call either way.
        }
        client.waiter().waitUntilTableExists { it.tableName(tableName) }
    }

    private companion object {
        // GSI on messagesTable only: token (hash) + postedAt (range), ALL projection - lets
        // drain() query in delivery order directly instead of scanning+sorting client-side.
        const val POSTED_AT_INDEX_NAME = "postedAt-index"
        const val MAX_BATCH_RETRIES = 8
        const val UNLIMITED_UNITS = -1L
        const val TABLE_IDLE_TIMEOUT_MS = 10 * 60_000L
        const val TABLE_IDLE_POLL_MS = 2_000L

        // Retry delays for the background cap update: 1, 5, 15, then every 30 minutes.
        val CAP_RETRY_DELAYS_MS = listOf(60_000L, 5 * 60_000L, 15 * 60_000L, 30 * 60_000L)

        const val MAX_DEPTH_CACHE_ENTRIES = 50_000

        // drain()'s negative cache: an empty result is trusted this long, and not recorded within
        // the quiet period after a post (GSI reads are eventually consistent).
        const val EMPTY_POLL_MAX_AGE_MS = 60_000L
        const val EMPTY_POLL_QUIET_MS = 5_000L
        const val EMPTY_POLL_STATE_IDLE_MS = 10 * 60_000L

        // A cached depth is re-counted from the table once it's this old, so rows the TTL sweep
        // deleted (which never decrement it) stop counting against MAX_QUEUE_DEPTH.
        const val DEPTH_CACHE_RESEED_MS = 24 * 60 * 60 * 1000L
    }

    override fun checkIpRateLimit(
        ip: String,
        kind: RequestKind,
    ) = limiter.checkIp(ip, kind)

    override fun postResult(
        token: String,
        payload: JsonElement,
        msgId: String?,
    ): PostResult {
        if (!limiter.checkPost(token)) return PostResult.REJECTED
        synchronized(getLock(token)) {
            val now = clock()
            val expiresAt = (now + messageTtlMs(payload)) / 1000
            val receivedIdExpiresAt = (now + RECEIVED_IDS_TTL_MS) / 1000

            if (msgId != null) {
                val existing =
                    client.getItem(
                        GetItemRequest.builder()
                            .tableName(receivedIdsTable)
                            .key(mapOf("token" to AttributeValue.fromS(token), "msgId" to AttributeValue.fromS(msgId)))
                            .consistentRead(true)
                            .build(),
                    )
                if (existing.hasItem()) {
                    // Already seen: idempotent no-op. Not checked against its expiresAt: a record
                    // past RECEIVED_IDS_TTL_MS that the TTL sweep hasn't removed yet (it can lag ~48 h)
                    // just dedups a little longer, which is safe (the message itself was posted).
                    return PostResult.DUPLICATE
                }
            }

            // Depth check happens before either write below, so a post that's rejected for being
            // over the limit leaves no trace in receivedIds - a retry of the same msgId (which the
            // HTTP layer's 429 response implicitly invites) still has a real message to enqueue,
            // rather than being silently swallowed by a dedup entry from the failed attempt.
            val depth = currentDepth(token, now)
            if (depth >= MAX_QUEUE_DEPTH) {
                // A retry of a message still queued (its dedup record expired first) is a no-op,
                // not a 429, like InMemoryMailboxState: restore the record and report success.
                if (msgId != null && isQueued(token, msgId, now)) {
                    putReceivedId(token, msgId, receivedIdExpiresAt)
                    return PostResult.DUPLICATE
                }
                return PostResult.REJECTED
            }

            val messageItem =
                mapOf(
                    "token" to AttributeValue.fromS(token),
                    // A null msgId means "no idempotency requested" (never happens over the real
                    // HTTP API, which requires msgId in the path) - give it a unique key so it
                    // behaves like InMemoryMailboxState's queue (a fresh entry per post), not a
                    // dedup target.
                    "msgId" to AttributeValue.fromS(msgId ?: UUID.randomUUID().toString()),
                    "postedAt" to AttributeValue.fromN(now.toString()),
                    "expiresAt" to AttributeValue.fromN(expiresAt.toString()),
                ) + (
                    (if (compactPayloads) CompactPayload.encode(payload, msgId) else null)
                        ?: mapOf("payload" to AttributeValue.fromS(payload.toString()))
                )

            // A write that throws may still have committed (client timeout, retries exhausted
            // after a landed attempt), and its retry won't increment for that row (deduped above,
            // or the message put below finds the row), so the cached count would stay one short.
            // Drop it; the next post re-counts exactly.
            noteWrite(token)
            try {
                if (msgId != null) {
                    // Two plain PutItems rather than one TransactWriteItems: a transaction bills every
                    // item at double the write units, and these two writes are most of the bill.
                    // Message first, then its receivedIds record, so a failure between them can only
                    // leave a message with no record, never a record with no message (which would turn
                    // the client's retry into a silent drop). A message with no record is safe: the
                    // retry finds the row below and writes the record then. If the recipient has
                    // already acked the row, the retry re-inserts it and the recipient's ratchet
                    // classifies the second copy as a replay and drops it.
                    //
                    // A retry whose orphaned row is still queued counts toward the depth check above;
                    // on a full queue it is recognized as queued there and the record is restored.
                    val inserted =
                        try {
                            client.putItem(
                                PutItemRequest.builder()
                                    .tableName(messagesTable)
                                    .item(messageItem)
                                    // Never overwrite a live row: that would reset postedAt (reordering
                                    // delivery) and replace the original payload. An expired row the TTL
                                    // sweep hasn't removed yet is fair game; it's no longer counted or
                                    // delivered, so treating it as present would drop this message.
                                    .conditionExpression("attribute_not_exists(msgId) OR expiresAt <= :now")
                                    .expressionAttributeValues(mapOf(":now" to AttributeValue.fromN((now / 1000).toString())))
                                    .build(),
                            )
                            true
                        } catch (e: ConditionalCheckFailedException) {
                            // The row exists: an earlier attempt's write landed, or the SDK's own retry
                            // of this call found the row its first, timed-out attempt wrote. Only the
                            // latter is missing from the cached count and the two can't be told apart,
                            // so drop the cache; the next post re-counts exactly.
                            depthCounts.remove(token)
                            false
                        }
                    putReceivedId(token, msgId, receivedIdExpiresAt)
                    // Also reported for the SDK-retry case above, a first post whose first attempt
                    // landed; the two can't be told apart, and that one is rare.
                    if (!inserted) return PostResult.DUPLICATE
                } else {
                    client.putItem(PutItemRequest.builder().tableName(messagesTable).item(messageItem).build())
                }
            } catch (e: Throwable) {
                depthCounts.remove(token)
                throw e
            } finally {
                // After the write (committed or not), so a drain that began before it can't cache
                // its empty result over the new row.
                noteWrite(token)
            }
            depthCounts.computeIfPresent(token) { _, cached -> cached.copy(count = depth + 1) }
            return PostResult.STORED
        }
    }

    private fun putReceivedId(
        token: String,
        msgId: String,
        expiresAtSec: Long,
    ) {
        client.putItem(
            PutItemRequest.builder()
                .tableName(receivedIdsTable)
                .item(
                    mapOf(
                        "token" to AttributeValue.fromS(token),
                        "msgId" to AttributeValue.fromS(msgId),
                        "expiresAt" to AttributeValue.fromN(expiresAtSec.toString()),
                    ),
                )
                .build(),
        )
    }

    /** Whether [token] holds a live message row for [msgId] (strongly consistent). */
    private fun isQueued(
        token: String,
        msgId: String,
        now: Long,
    ): Boolean {
        val response =
            client.getItem(
                GetItemRequest.builder()
                    .tableName(messagesTable)
                    .key(mapOf("token" to AttributeValue.fromS(token), "msgId" to AttributeValue.fromS(msgId)))
                    .consistentRead(true)
                    .build(),
            )
        return response.hasItem() && (response.item()["expiresAt"]?.n()?.toLongOrNull() ?: Long.MIN_VALUE) > now / 1000
    }

    /**
     * Returns [token]'s current live (unexpired) message count, from [depthCounts] if cached or
     * by seeding it with one real paginated count query otherwise. Must be called while holding
     * [getLock] for [token], same as the rest of post()'s critical section.
     *
     * This replaces a per-post COUNT scan of the partition. That scan was cheap for the abuse
     * case it was originally written for (reject fast once already over the limit) but expensive
     * for a real, non-abusive one: one party posting steadily (e.g. every 30s while traveling)
     * while the other is offline for hours - every single post during that stretch would have
     * re-scanned the entire, growing backlog just to confirm it's still under the limit. The
     * cache turns that into one scan per token per process lifetime instead of one per post.
     *
     * Locking: every read or write of [depthCounts] *and* every DynamoDB write that changes
     * [token]'s live count (post's insert, deleteById/deleteByIds) runs under [getLock] for
     * [token]. Holding the lock across the delete itself (not just the decrement) matters: if a
     * delete committed in DynamoDB but decremented later, a post() in between could re-seed from
     * the already-reduced count and the late decrement would then subtract it a second time - an
     * undercount, which lets post() exceed MAX_QUEUE_DEPTH.
     *
     * Drift: every app delete goes through deleteById/deleteByIds, which decrement it, but a
     * message DynamoDB's native TTL sweep deletes doesn't (TTL fires with no application hook),
     * and a message past its expiresAt stops being live before the sweep. Either way the cache
     * only ever overcounts, which can reject a post early but never lets a queue exceed
     * MAX_QUEUE_DEPTH. To bound that, an entry older than [DEPTH_CACHE_RESEED_MS] is re-counted
     * from the table (exact: the count runs under the same lock as every delete, and filters on
     * expiresAt).
     */
    private fun currentDepth(
        token: String,
        now: Long,
    ): Int {
        val cached = depthCounts[token]
        if (cached != null && now - cached.countedAt < DEPTH_CACHE_RESEED_MS) return cached.count
        val count = queryLiveDepth(token, now)
        // Entries at 0 are kept, so the cache is bounded here as well as by evict(): past twice
        // the cap a token is simply re-counted on its next post instead of being cached.
        if (cached != null || depthCounts.size < 2 * MAX_DEPTH_CACHE_ENTRIES) depthCounts[token] = CachedDepth(count, now)
        return count
    }

    private fun queryLiveDepth(
        token: String,
        now: Long,
    ): Int {
        var count = 0
        var lastKey: Map<String, AttributeValue>? = null
        do {
            val response =
                client.query(
                    QueryRequest.builder()
                        .tableName(messagesTable)
                        // "token" is a DynamoDB reserved keyword, so it can't appear bare in an
                        // expression - #tok aliases it via ExpressionAttributeNames.
                        .keyConditionExpression("#tok = :token")
                        .filterExpression("expiresAt > :now")
                        .expressionAttributeNames(mapOf("#tok" to "token"))
                        .expressionAttributeValues(
                            mapOf(
                                ":token" to AttributeValue.fromS(token),
                                ":now" to AttributeValue.fromN((now / 1000).toString()),
                            ),
                        )
                        .select(Select.COUNT)
                        // Strongly consistent: an eventually consistent count can miss a row just
                        // written, undercounting and letting the queue pass MAX_QUEUE_DEPTH.
                        .consistentRead(true)
                        .exclusiveStartKey(lastKey)
                        .build(),
                )
            count += response.count()
            lastKey = response.lastEvaluatedKey().takeIf { it.isNotEmpty() }
        } while (lastKey != null)
        return count
    }

    // A row with no (or unparsable) expiresAt is not live, matching the `expiresAt > :now` filter
    // that depth counts and drain() use: it was never counted, so deleting it frees no slot.
    private fun isLive(item: Map<String, AttributeValue>): Boolean =
        (item["expiresAt"]?.n()?.toLongOrNull() ?: Long.MIN_VALUE) > clock() / 1000

    // Must be called while holding getLock(token) - see currentDepth()'s doc.
    private fun decrementDepth(
        token: String,
        by: Int,
    ) {
        // Reaching exactly 0 keeps the entry (the next post needs no COUNT query); freeing more
        // than the cache thought was queued means it was wrong, so drop it to be re-counted.
        depthCounts.computeIfPresent(token) { _, cached ->
            (cached.count - by).takeIf { it >= 0 }?.let { cached.copy(count = it) }
        }
    }

    /**
     * Queries the [POSTED_AT_INDEX_NAME] GSI rather than the base table, so results come back
     * already in postedAt order via ScanIndexForward - no need to read the whole partition and
     * sort client-side. Limit is applied before FilterExpression on DynamoDB's side, so a page
     * can return fewer than [MAX_MESSAGES_PER_POLL] live items if some in it are expired; the
     * loop keeps paging until it either has enough or the index is exhausted. "Enough" counts
     * decoded messages, not raw items: malformed items are skipped (they still expire via TTL), and
     * counting them would let a run of 50 of them hide every valid message behind it.
     */
    override fun drain(token: String): List<JsonElement>? {
        if (!limiter.checkGet(token)) return null
        val startMs = clock()
        val before = emptyPolls[token]
        // Negative cache: the only way a row appears is post() on this one JVM, which resets this
        // state (see EmptyPollState), and rows only ever leave a queue, so an empty result stays
        // empty until the next post. Capped at EMPTY_POLL_MAX_AGE_MS in case that ever stops holding
        // (e.g. a second machine during a deploy overlap).
        before?.emptyAt?.let { if (startMs - it in 0 until EMPTY_POLL_MAX_AGE_MS) return emptyList() }
        val now = startMs / 1000
        val messages = mutableListOf<JsonElement>()
        var badCompact = 0
        var badPayload = 0
        val corrupt = mutableMapOf<String, String>() // msgId -> the payload string observed
        var lastKey: Map<String, AttributeValue>? = null
        do {
            val response =
                client.query(
                    QueryRequest.builder()
                        .tableName(messagesTable)
                        .indexName(POSTED_AT_INDEX_NAME)
                        .keyConditionExpression("#tok = :token")
                        .filterExpression("expiresAt > :now")
                        .expressionAttributeNames(mapOf("#tok" to "token"))
                        .expressionAttributeValues(
                            mapOf(
                                ":token" to AttributeValue.fromS(token),
                                ":now" to AttributeValue.fromN(now.toString()),
                            ),
                        )
                        .scanIndexForward(true)
                        .limit(MAX_MESSAGES_PER_POLL)
                        .exclusiveStartKey(lastKey)
                        .build(),
                )
            for (item in response.items()) {
                val compact = CompactPayload.isCompact(item)
                val message =
                    if (compact) {
                        CompactPayload.decode(item)
                    } else {
                        item["payload"]?.s()?.let { runCatching { json.parseToJsonElement(it) }.getOrNull() }
                    }
                if (message == null) {
                    // Only a legacy JSON payload that doesn't parse is corrupt whatever the version.
                    // A compact item or one with no payload may be a newer layout this binary can't
                    // read (e.g. after a rollback): skipped, never deleted.
                    if (!compact) item["payload"]?.s()?.let { p -> item["msgId"]?.s()?.let { corrupt[it] = p } }
                    if (compact) badCompact++ else badPayload++
                } else if (messages.size < MAX_MESSAGES_PER_POLL) {
                    messages.add(message)
                }
            }
            lastKey = response.lastEvaluatedKey().takeIf { it.isNotEmpty() }
        } while (lastKey != null && messages.size < MAX_MESSAGES_PER_POLL)

        // A corrupt payload would be re-skipped every poll and keep counting toward the depth cap
        // until its TTL, so remove it. Best effort: a failed delete must not fail the poll.
        if (corrupt.isNotEmpty()) {
            try {
                withDepthLock(token) {
                    corrupt.forEach { (badId, badPayload) ->
                        // Only the row drain() saw: if it was acked and replaced meanwhile, leave it.
                        val deleted =
                            try {
                                client.deleteItem(
                                    DeleteItemRequest.builder()
                                        .tableName(messagesTable)
                                        .key(mapOf("token" to AttributeValue.fromS(token), "msgId" to AttributeValue.fromS(badId)))
                                        .conditionExpression("payload = :p")
                                        .expressionAttributeValues(mapOf(":p" to AttributeValue.fromS(badPayload)))
                                        .returnValues(ReturnValue.ALL_OLD)
                                        .build(),
                                )
                            } catch (e: ConditionalCheckFailedException) {
                                null
                            }
                        if (deleted != null && deleted.hasAttributes() && isLive(deleted.attributes())) decrementDepth(token, 1)
                    }
                }
            } catch (e: Exception) {
                auditLog.warn("Could not remove malformed mailbox items: {}", e.javaClass.simpleName)
            }
        }

        // One line per poll, counts only: never the token or a msgId (stable identifiers; see redactPath).
        if (badCompact + badPayload > 0) {
            auditLog.warn(
                "Skipped {} malformed mailbox items (compact={}, payload={})",
                badCompact + badPayload,
                badCompact,
                badPayload,
            )
        }
        if (messages.isEmpty() && badCompact + badPayload == 0) cacheEmptyPoll(token, before, startMs)
        return messages
    }

    /**
     * Records that the drain query started at [startMs] found nothing, unless a post to [token]
     * may be racing it: [before] is the state read before the query, and the entry is only written
     * if no post bumped it since. Also skipped for [EMPTY_POLL_QUIET_MS] after a post, because the
     * index is eventually consistent and may not show a just-written row yet.
     */
    private fun cacheEmptyPoll(
        token: String,
        before: EmptyPollState?,
        startMs: Long,
    ) {
        if (before != null && startMs - before.lastPostAt < EMPTY_POLL_QUIET_MS) return
        if (before == null && emptyPolls.size >= 2 * MAX_DEPTH_CACHE_ENTRIES) return
        emptyPolls.compute(token) { _, cur ->
            if ((cur?.gen ?: 0L) == (before?.gen ?: 0L)) {
                EmptyPollState(cur?.gen ?: 0L, cur?.lastPostAt ?: Long.MIN_VALUE / 2, startMs)
            } else {
                cur
            }
        }
    }

    override fun deleteById(
        token: String,
        msgId: String,
    ): Boolean {
        // ReturnValues.ALL_OLD tells us whether an item actually existed to delete - a retried
        // delete-ack for an id already removed by a prior call must not decrement depthCounts
        // again. Unlike the TTL-drift case, an undercount here is unsafe in the wrong direction:
        // it lets post() accept messages past MAX_QUEUE_DEPTH instead of just rejecting slightly
        // early.
        withDepthLock(token) {
            val response =
                client.deleteItem(
                    DeleteItemRequest.builder()
                        .tableName(messagesTable)
                        .key(mapOf("token" to AttributeValue.fromS(token), "msgId" to AttributeValue.fromS(msgId)))
                        .returnValues(ReturnValue.ALL_OLD)
                        .build(),
                )
            // Only a row still live was counted (currentDepth's re-count skips expired ones).
            if (response.hasAttributes() && isLive(response.attributes())) decrementDepth(token, 1)
        }
        return true
    }

    override fun deleteByIds(
        token: String,
        msgIds: List<String>,
    ): Int {
        // BatchWriteItem's response doesn't say which keys actually existed (only which requests
        // are unprocessed and need retrying), so - unlike deleteById's ReturnValues.ALL_OLD -
        // there's no way to get an accurate decrement count from the delete calls themselves.
        // Check existence first via BatchGetItem instead; see deleteById's doc for why an
        // inflated decrement here is unsafe, not just imprecise.
        // BatchGetItem/BatchWriteItem reject a request containing duplicate keys outright
        // (ValidationException), which would fail the whole ack.
        val ids = msgIds.distinct()
        withDepthLock(token) {
            var existingCount = 0
            // The existence check only feeds decrementDepth(), which does nothing for a token with
            // no cached entry, or one cached at 0 (nothing live to free; the cache only ever
            // overcounts). Skip the BatchGetItem then: usually a retried ack or one after a restart.
            val needsCount = (depthCounts[token]?.count ?: 0) > 0
            (if (needsCount) ids else emptyList()).chunked(100).forEach { chunk ->
                var keysToCheck =
                    chunk.map { msgId ->
                        mapOf("token" to AttributeValue.fromS(token), "msgId" to AttributeValue.fromS(msgId))
                    }
                var attempt = 0
                while (keysToCheck.isNotEmpty()) {
                    backoffBeforeRetry(attempt++)
                    val response =
                        client.batchGetItem(
                            BatchGetItemRequest.builder()
                                .requestItems(
                                    mapOf(
                                        messagesTable to
                                            KeysAndAttributes.builder()
                                                .keys(keysToCheck)
                                                .projectionExpression("msgId, expiresAt")
                                                .consistentRead(true)
                                                .build(),
                                    ),
                                )
                                .build(),
                        )
                    existingCount += response.responses()[messagesTable]?.count { isLive(it) } ?: 0
                    keysToCheck = response.unprocessedKeys()[messagesTable]?.keys() ?: emptyList()
                }
            }

            // BatchWriteItem caps at 25 requests per call and doesn't guarantee all of them land -
            // unprocessed ones come back in the response and get retried until none remain.
            ids.chunked(25).forEach { chunk ->
                var requests =
                    chunk.map { msgId ->
                        WriteRequest.builder()
                            .deleteRequest(
                                DeleteRequest.builder()
                                    .key(mapOf("token" to AttributeValue.fromS(token), "msgId" to AttributeValue.fromS(msgId)))
                                    .build(),
                            )
                            .build()
                    }
                var attempt = 0
                while (requests.isNotEmpty()) {
                    backoffBeforeRetry(attempt++)
                    val response =
                        client.batchWriteItem(
                            BatchWriteItemRequest.builder()
                                .requestItems(mapOf(messagesTable to requests))
                                .build(),
                        )
                    requests = response.unprocessedItems()[messagesTable] ?: emptyList()
                }
            }
            decrementDepth(token, existingCount)
        }
        return ids.size
    }

    /**
     * Runs a delete of [token]'s messages under its lock (see currentDepth()'s doc). If [block]
     * fails, some of its deletes may already have committed (e.g. one BatchWriteItem chunk landed
     * and a later one exhausted its retries), so the cached count can no longer be trusted: drop
     * it, and the next post() re-seeds it from DynamoDB with one exact count query.
     */
    private inline fun withDepthLock(
        token: String,
        block: () -> Unit,
    ) {
        synchronized(getLock(token)) {
            try {
                block()
            } catch (e: Throwable) {
                depthCounts.remove(token)
                throw e
            }
        }
    }

    /**
     * Unprocessed batch items mean DynamoDB is throttling; retrying immediately in a tight loop
     * only adds load. Exponential backoff, then give up (surfacing a 500) rather than spin.
     */
    private fun backoffBeforeRetry(attempt: Int) {
        if (attempt == 0) return
        check(attempt <= MAX_BATCH_RETRIES) { "DynamoDB batch still unprocessed after $MAX_BATCH_RETRIES retries" }
        Thread.sleep(minOf(1_000L, 25L shl attempt))
    }

    override fun evict() {
        // Both tables use native DynamoDB TTL, which sweeps expired items in the background at
        // no extra cost (see the class doc), so only in-process state needs trimming here.
        limiter.evict()
        // depthCounts is a cache of an exact, re-seedable count (see currentDepth), so dropping an
        // entry under its token's lock is safe: no delete for that token can be mid-flight (they
        // hold the same lock), so the next post re-seeds an exact count. Bound it so tokens that
        // stop posting (their messages expired by TTL) don't accumulate forever.
        if (depthCounts.size > MAX_DEPTH_CACHE_ENTRIES) {
            for (token in depthCounts.keys) synchronized(getLock(token)) { depthCounts.remove(token) }
        }
        // Drop idle poll state. Only entries whose last post is long past: removing one that a
        // concurrent drain is about to compare against would reset its generation, so keep any
        // that a post touched recently.
        val cutoff = clock() - EMPTY_POLL_STATE_IDLE_MS
        emptyPolls.entries.removeIf { (_, st) -> st.lastPostAt < cutoff && (st.emptyAt ?: Long.MIN_VALUE) < cutoff }
    }

    override fun close() {
        closed = true
        capThread?.let {
            it.interrupt()
            it.join(5_000L)
        }
        client.close()
    }
}

// ---------------------------------------------------------------------------
// Main
// ---------------------------------------------------------------------------

private val auditLog = LoggerFactory.getLogger("Server")

/**
 * Redacts a raw request path for logging so logs never contain routing tokens or msgIds.
 * `/inbox/...` keeps only its shape; any other path except the allowlisted `/health` is
 * collapsed entirely. The first segment is URL-decoded because routing matches decoded
 * segments (`/%69nbox/...` is served by the inbox routes).
 */
internal fun redactPath(path: String): String {
    if (path == "/health") return path
    val segments = path.trimStart('/').split('/')
    val first = runCatching { segments.first().decodeURLPart() }.getOrNull()
    if (first != "inbox") return "/<other>"
    return buildString {
        append("/inbox")
        if (segments.size > 1) append("/:token")
        if (segments.size > 2) append("/:msgId")
        if (segments.size > 3) append("/...")
    }
}

data class ServerState(
    val mailbox: MailboxStore = InMemoryMailboxState(),
    val trustProxy: Boolean = System.getenv("TRUST_PROXY")?.toBoolean() ?: false,
    val debug: Boolean = false,
    val healthcheckPingUrl: String? = null,
    /** Loopback URL of this server's own /health; the dead-man's-switch pings only if it answers 2xx. */
    val selfHealthUrl: String? = null,
    /** Where blocking store calls run (never the Netty event loop); injectable so tests can tell. */
    val storeDispatcher: CoroutineDispatcher = Dispatchers.IO,
    /**
     * From MAILBOX_STORE_GENERATION: replaces the store's own generation (an escape hatch for a
     * recovery the store can't see; not needed for a DynamoDB restore). See [storeGeneration].
     */
    val storeGenerationOverride: String? = System.getenv("MAILBOX_STORE_GENERATION")?.trim()?.takeIf { it.isNotEmpty() },
    /** Per-token and per-IP post counts, logged hourly as histograms only (see [PostRateStats]). */
    val postRates: PostRateStats = PostRateStats(),
) {
    /**
     * Sent as [STORE_GENERATION_HEADER] on every mailbox response (spec §10.2 item 4), or no header
     * if null: [storeGenerationOverride], else the store's own [MailboxStore.generation] (read
     * here, so a copy with another store reports that store's). Every change makes every client
     * re-PUT its kept frames (§5.4.6), which re-queues any whose dedup record has lapsed, so it
     * must not change per process.
     */
    val storeGeneration: String? get() = storeGenerationOverride ?: mailbox.generation
}

/** Adds the store generation header, if there is one. */
private fun ApplicationCall.storeGenerationHeader(state: ServerState) {
    state.storeGeneration?.let { response.header(STORE_GENERATION_HEADER, it) }
}

/**
 * How often the process pings HEALTHCHECK_PING_URL (a Healthchecks.io-style dead-man's-switch
 * URL) while it's alive and its event loop is responsive. Deliberately much shorter than
 * whatever period/grace the check itself is configured with in Healthchecks.io (e.g. a 5min
 * period / 2min grace) so a couple of missed pings from transient blips don't false-positive,
 * while a real sustained outage (crash loop, hung process) is still caught within a few minutes.
 */
private const val HEALTHCHECK_PING_INTERVAL_MS = 60_000L

/** Lets Netty bind before the first self /health check, which would otherwise always fail at startup. */
private const val HEALTHCHECK_INITIAL_DELAY_MS = 5_000L

/**
 * One dead-man's-switch round: if [selfHealthUrl] is set, first GET it (through the real HTTP
 * stack, proving the server is serving) and skip the ping unless it answers 2xx; then GET
 * [pingUrl] and treat a non-2xx answer as a failure. Returns whether the ping was delivered.
 * Logs only exception types / status codes: client exception messages embed the request URL,
 * and the ping URL is itself a secret.
 */
internal suspend fun pingHealthcheck(
    client: HttpClient,
    selfHealthUrl: String?,
    pingUrl: String,
): Boolean {
    if (selfHealthUrl != null) {
        val self = runCatchingCooperative { client.get(selfHealthUrl) }
        val selfOk = self.getOrNull()?.isSuccess() == true
        if (!selfOk) {
            auditLog.warn("Self health check failed (${self.describeFailure()}); skipping Healthchecks.io ping")
            return false
        }
    }
    val ping = runCatchingCooperative { client.get(pingUrl) }
    if (ping.getOrNull()?.isSuccess() != true) {
        auditLog.warn("Healthchecks.io ping failed (${ping.describeFailure()})")
        return false
    }
    return true
}

/** [runCatching] that lets coroutine cancellation propagate instead of swallowing it. */
private inline fun <T> runCatchingCooperative(block: () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

private fun HttpResponse.isSuccess(): Boolean = status.value in 200..299

private fun Result<HttpResponse>.describeFailure(): String =
    exceptionOrNull()?.let { it::class.simpleName } ?: "HTTP ${getOrNull()?.status?.value}"

/**
 * A DynamoDB throughput limit from the environment: a positive number, or -1 to lift a cap that was
 * set earlier. Blank means not configured; anything else is logged and ignored, so a typo in this
 * optional safety setting can't stop the server from starting.
 */
internal fun throughputEnv(name: String): Long? = parseThroughputUnits(name, System.getenv(name))

internal fun parseThroughputUnits(
    name: String,
    raw: String?,
): Long? {
    val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val value = text.toLongOrNull()
    if (value == null || value == 0L || value < -1L) {
        LoggerFactory.getLogger("Server")
            .warn("Ignoring $name: expected a positive number or -1, got a different value; no cap is configured from it")
        return null
    }
    return value
}

fun main() {
    val port = System.getenv("PORT")?.toInt() ?: 8080
    // DynamoDB when AWS credentials are configured; otherwise an in-memory store (local dev).
    val mailbox =
        System.getenv("AWS_ACCESS_KEY_ID")?.let { accessKeyId ->
            println("Using DynamoDB store")
            DynamoMailboxState(
                createDynamoDbClient(
                    accessKeyId = accessKeyId,
                    secretAccessKey =
                        System.getenv("AWS_SECRET_ACCESS_KEY")
                            ?: error("AWS_SECRET_ACCESS_KEY is required when AWS_ACCESS_KEY_ID is set"),
                    region = System.getenv("AWS_REGION") ?: error("AWS_REGION is required when AWS_ACCESS_KEY_ID is set"),
                ),
                compactPayloads = System.getenv("MAILBOX_COMPACT_PAYLOADS")?.toBoolean() ?: false,
                maxReadUnits = throughputEnv("MAILBOX_MAX_READ_UNITS"),
                maxWriteUnits = throughputEnv("MAILBOX_MAX_WRITE_UNITS"),
            )
        } ?: run {
            // On Fly, a missing secret must not silently fall back to a store that loses every
            // message on each auto-stop.
            check(System.getenv("FLY_APP_NAME") == null) { "AWS_ACCESS_KEY_ID is required in production (FLY_APP_NAME is set)" }
            InMemoryMailboxState().also { println("Using in-memory store") }
        }
    val healthcheckPingUrl = System.getenv("HEALTHCHECK_PING_URL")
    if (healthcheckPingUrl == null) {
        auditLog.warn("HEALTHCHECK_PING_URL not set; no external uptime monitoring configured")
    }
    val state =
        ServerState(
            mailbox = mailbox,
            healthcheckPingUrl = healthcheckPingUrl,
            selfHealthUrl = "http://127.0.0.1:$port/health",
        )

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        module(state)
    }.start(wait = true)
}

fun Application.module(state: ServerState = ServerState()) {
    install(ContentNegotiation) { json(json) }
    install(CallLogging) {
        // The default format logs the full URI, which carries routing tokens (bearer
        // capabilities: anyone holding one can read/delete that mailbox) and msgIds.
        format { call ->
            "${call.response.status()?.value ?: "-"} ${call.request.httpMethod.value} ${redactPath(call.request.path())}"
        }
    }
    install(StatusPages) {
        // DynamoDB throttling (e.g. the on-demand throughput cap being hit): tell clients to back off
        // rather than reporting a server fault.
        exception<DynamoDbException> { call, cause ->
            if (cause.isThrottlingException) {
                auditLog.warn("503 ${call.request.httpMethod.value} ${redactPath(call.request.path())}: throttled")
                call.response.header(HttpHeaders.RetryAfter, "30")
                call.respond(HttpStatusCode.ServiceUnavailable)
            } else {
                auditLog.error("500 ${call.request.httpMethod.value} ${redactPath(call.request.path())}: ${cause::class.simpleName}")
                call.respond(HttpStatusCode.InternalServerError)
            }
        }
        // Without a handler, Ktor logs uncaught route exceptions as "Unhandled: METHOD - <raw path>",
        // leaking the token. Log only the redacted path and the exception type (store exception
        // messages may echo key values).
        exception<Throwable> { call, cause ->
            auditLog.error("500 ${call.request.httpMethod.value} ${redactPath(call.request.path())}: ${cause::class.simpleName}")
            call.respond(HttpStatusCode.InternalServerError)
        }
    }
    monitor.subscribe(ApplicationStopped) {
        state.mailbox.close()
    }

    launch(Dispatchers.Default) {
        while (isActive) {
            delay(RATE_LIMIT_WINDOW_MS)
            withContext(state.storeDispatcher) { state.mailbox.evict() }
        }
    }

    launch(Dispatchers.Default) {
        while (isActive) {
            delay(PostRateStats.WINDOW_MS)
            auditLog.info(state.postRates.snapshotAndReset().format())
        }
    }
    // A deploy, crash-restart or idle auto-stop ends the window early; log what it counted so far.
    monitor.subscribe(ApplicationStopping) {
        auditLog.info(state.postRates.snapshotAndReset().format())
    }

    if (state.healthcheckPingUrl != null) {
        val healthcheckClient =
            HttpClient(CIO) {
                install(HttpTimeout) {
                    requestTimeoutMillis = 10_000
                    connectTimeoutMillis = 10_000
                }
            }
        monitor.subscribe(ApplicationStopped) { healthcheckClient.close() }
        launch(Dispatchers.Default) {
            delay(HEALTHCHECK_INITIAL_DELAY_MS)
            while (isActive) {
                pingHealthcheck(healthcheckClient, state.selfHealthUrl, state.healthcheckPingUrl)
                delay(HEALTHCHECK_PING_INTERVAL_MS)
            }
        }
    }

    routing {
        get("/health") { call.respondText("ok") }

        put("/inbox/{token}/{msgId}") {
            call.storeGenerationHeader(state)
            val token = call.parameters["token"] ?: return@put call.respond(HttpStatusCode.BadRequest)
            val msgId = call.parameters["msgId"] ?: return@put call.respond(HttpStatusCode.BadRequest)

            if (token.length > 64 || msgId.length > 64) {
                return@put call.respond(HttpStatusCode.BadRequest)
            }

            val ip = call.clientIp(state.trustProxy)
            if (!state.mailbox.checkIpRateLimit(ip, RequestKind.WRITE)) return@put call.respond(HttpStatusCode.TooManyRequests)

            // Size limits prevent OOM from large bodies. Content-Length is checked up front, but a
            // chunked body has none, so the read itself is bounded too: read at most one byte past
            // the limit and reject if that byte arrives.
            val contentLength = call.request.contentLength()
            if (contentLength != null && contentLength > MAX_BODY_BYTES) {
                return@put call.respond(HttpStatusCode.PayloadTooLarge)
            }
            val bytes = call.receiveChannel().readRemaining(MAX_BODY_BYTES + 1L).readByteArray()
            if (bytes.size > MAX_BODY_BYTES) {
                return@put call.respond(HttpStatusCode.PayloadTooLarge)
            }
            val body = bytes.decodeToString()

            val payload = runCatching { json.parseToJsonElement(body) }.getOrNull()
            if (payload !is JsonObject || !payload.containsKey("type")) {
                return@put call.respond(HttpStatusCode.BadRequest)
            }
            val result = withContext(state.storeDispatcher) { state.mailbox.postResult(token, payload, msgId) }
            if (result == PostResult.REJECTED) return@put call.respond(HttpStatusCode.TooManyRequests)
            // A retry of a msgId already stored is how often the network fails, not how often the
            // client sends, so it's counted apart from the posts.
            if (result == PostResult.DUPLICATE) {
                state.postRates.recordDuplicate()
            } else {
                val type = (payload["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                state.postRates.record(token, ip, sessionFrame = type == SESSION_FRAME_TYPE)
            }
            call.respond(HttpStatusCode.NoContent)
        }

        get("/inbox/{token}") {
            call.storeGenerationHeader(state)
            val token = call.parameters["token"] ?: return@get call.respond(HttpStatusCode.BadRequest)
            if (token.length > 64) return@get call.respond(HttpStatusCode.BadRequest)
            // Per-token limits alone are bypassed by rotating random tokens, each costing a store query.
            if (!state.mailbox.checkIpRateLimit(call.clientIp(state.trustProxy), RequestKind.READ)) {
                return@get call.respond(HttpStatusCode.TooManyRequests)
            }
            val startTime = System.currentTimeMillis()
            val messages =
                withContext(state.storeDispatcher) { state.mailbox.drain(token) }
                    ?: return@get call.respond(HttpStatusCode.TooManyRequests)
            val responseString = json.encodeToString(messages)
            val elapsed = System.currentTimeMillis() - startTime
            if (!state.debug && elapsed < POLL_BASELINE_LATENCY_MS) delay(POLL_BASELINE_LATENCY_MS - elapsed)
            call.respondText(responseString, ContentType.Application.Json)
        }

        delete("/inbox/{token}") {
            call.storeGenerationHeader(state)
            val token = call.parameters["token"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            if (token.length > 64) return@delete call.respond(HttpStatusCode.BadRequest)
            val ids = call.request.queryParameters["ids"]?.split(",")?.filter { it.isNotEmpty() }?.distinct()
            if (ids == null || ids.size > MAX_MESSAGES_PER_POLL || ids.any { it.length > 64 }) {
                call.respond(HttpStatusCode.BadRequest)
                return@delete
            }
            if (!state.mailbox.checkIpRateLimit(call.clientIp(state.trustProxy), RequestKind.DELETE)) {
                return@delete call.respond(HttpStatusCode.TooManyRequests)
            }
            withContext(state.storeDispatcher) { state.mailbox.deleteByIds(token, ids) }
            call.respond(HttpStatusCode.NoContent)
        }

        delete("/inbox/{token}/{msgId}") {
            call.storeGenerationHeader(state)
            val token = call.parameters["token"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            val msgId = call.parameters["msgId"] ?: return@delete call.respond(HttpStatusCode.BadRequest)
            if (token.length > 64 || msgId.length > 64) {
                return@delete call.respond(HttpStatusCode.BadRequest)
            }
            if (!state.mailbox.checkIpRateLimit(call.clientIp(state.trustProxy), RequestKind.DELETE)) {
                return@delete call.respond(HttpStatusCode.TooManyRequests)
            }
            withContext(state.storeDispatcher) { state.mailbox.deleteById(token, msgId) }
            call.respond(HttpStatusCode.NoContent)
        }
    }
}

/**
 * Behind Fly's proxy, [ApplicationRequest.local.remoteHost] is the proxy, so every client would
 * share one rate-limit bucket. Fly's edge sets `Fly-Client-IP` and overwrites any client-supplied
 * value; `X-Forwarded-For` is NOT used because its first entry is client-controlled.
 */
private fun ApplicationCall.clientIp(trustProxy: Boolean): String =
    rateLimitKey(
        (if (trustProxy) request.header("Fly-Client-IP")?.trim()?.takeIf { it.isNotEmpty() } else null)
            ?: request.local.remoteHost,
    )

/**
 * Per-IP bucket key. IPv6 clients typically control a whole /64, so keying by full address
 * would hand out a fresh bucket per request; key by the /64 prefix instead. Only IP literals
 * are parsed (never resolved); anything else is used verbatim.
 */
internal fun rateLimitKey(ip: String): String {
    val literal = ip.removePrefix("[").removeSuffix("]")
    // getByName() would do a DNS lookup for anything that isn't a literal; only hand it hex/colon/dot.
    if (':' !in literal || !literal.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return ip
    val addr = runCatching { InetAddress.getByName(literal) }.getOrNull()
    if (addr !is Inet6Address) return ip
    return addr.address.copyOfRange(0, 8).joinToString(":", postfix = "::/64") { "%02x".format(it) }
}
