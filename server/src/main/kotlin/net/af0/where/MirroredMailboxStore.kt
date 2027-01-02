package net.af0.where

import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps DynamoDB and SQLite in step during the move between them (docs/sqlite-mailbox-store.md,
 * Migration), and checks that they agree. Two modes:
 *
 * - **Shadow** ([serveSqlite] false): DynamoDB serves and decides every answer. SQLite gets the same
 *   writes, but its failures are only logged.
 * - **SQLite serving** ([serveSqlite] true): a post is acknowledged only once it's in both stores, and
 *   a message leaves either only when it's acked, so going back to DynamoDB loses nothing. A failure
 *   in either fails the request; clients retry, and every operation is idempotent in each store.
 *   DynamoDB is written first, so nothing is ever readable that DynamoDB doesn't have.
 *
 * Each poll is then compared in the background. The danger is a message that DynamoDB has and SQLite
 * doesn't: its reader would never get it from SQLite. The opposite is harmless (a replay, which
 * clients drop).
 */
class MirroredMailboxStore(
    private val dynamo: MailboxStore,
    private val sqlite: SqliteMailboxState,
    private val serveSqlite: Boolean,
    // DynamoDB's index is eventually consistent, so a difference counts only if it's still there
    // after this long, twice.
    private val recheckDelayMs: Long = 5_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) : MailboxStore {
    private val log = LoggerFactory.getLogger("Server")

    // A post and an ack of the same message must reach both stores in the same order.
    private val locks = StripedLocks()
    private val serving = if (serveSqlite) sqlite else dynamo

    /** What the comparisons found, for the log and tests; [missing] is the one that matters. */
    data class Counts(
        val compared: Long,
        val missing: Long,
        val extra: Long,
        val reordered: Long,
        val failedWrites: Long,
        val failedComparisons: Long,
        val skipped: Long,
    )

    private val compared = AtomicLong()
    private val missing = AtomicLong()
    private val extra = AtomicLong()
    private val reordered = AtomicLong()
    private val failedWrites = AtomicLong()
    private val failedComparisons = AtomicLong()
    private val skipped = AtomicLong()

    val counts: Counts
        get() =
            Counts(
                compared.get(),
                missing.get(),
                extra.get(),
                reordered.get(),
                failedWrites.get(),
                failedComparisons.get(),
                skipped.get(),
            )

    private val queued = AtomicInteger()
    private val comparer =
        ScheduledThreadPoolExecutor(1) { Thread(it, "mailbox-compare").apply { isDaemon = true } }
            .apply { executeExistingDelayedTasksAfterShutdownPolicy = false }

    // Tokens waiting for a recheck, and ones already reported (so each is counted once per process).
    private val rechecking = ConcurrentHashMap.newKeySet<String>()
    private val reported: MutableSet<String> =
        Collections.newSetFromMap(
            object : LinkedHashMap<String, Boolean>() {
                override fun removeEldestEntry(eldest: Map.Entry<String, Boolean>) = size > MAX_REPORTED
            },
        )
    private var lastSummaryAt = clock()

    /**
     * DynamoDB's in both modes: whichever serves, no acknowledged write is missing, so there's
     * nothing for clients to post again.
     */
    override val generation: String? get() = dynamo.generation

    override fun checkIpRateLimit(
        ip: String,
        kind: RequestKind,
    ) = serving.checkIpRateLimit(ip, kind)

    override fun postResult(
        token: String,
        payload: JsonElement,
        msgId: String?,
    ): PostResult =
        synchronized(locks[token]) {
            val inDynamo = dynamo.postResult(token, payload, msgId)
            if (inDynamo == PostResult.REJECTED) return PostResult.REJECTED
            // Also when DynamoDB already had it: this may be the retry of a post that failed in between.
            if (serveSqlite) return sqlite.postResult(token, payload, msgId)
            shadow { check(sqlite.postResult(token, payload, msgId) != PostResult.REJECTED) { "refused" } }
            inDynamo
        }

    override fun deleteById(
        token: String,
        msgId: String,
    ): Boolean =
        synchronized(locks[token]) {
            val fromDynamo = dynamo.deleteById(token, msgId)
            if (serveSqlite) return sqlite.deleteById(token, msgId)
            shadow { sqlite.deleteById(token, msgId) }
            fromDynamo
        }

    override fun deleteByIds(
        token: String,
        msgIds: List<String>,
    ): Int =
        synchronized(locks[token]) {
            val fromDynamo = dynamo.deleteByIds(token, msgIds)
            if (serveSqlite) return sqlite.deleteByIds(token, msgIds)
            shadow { sqlite.deleteByIds(token, msgIds) }
            fromDynamo
        }

    private inline fun shadow(write: () -> Unit) {
        try {
            write()
        } catch (e: Exception) {
            failedWrites.incrementAndGet()
            log.error("SQLite shadow write failed: ${e::class.simpleName}")
        }
    }

    override fun drain(token: String): List<JsonElement>? {
        val served = serving.drain(token) ?: return null
        if (queued.get() >= MAX_QUEUED || !submit(0) { compare(token, served) }) skipped.incrementAndGet()
        return served
    }

    override fun evict() {
        dynamo.evict()
        if (serveSqlite) sqlite.evict() else shadow { sqlite.evict() }
        if (clock() - lastSummaryAt >= SUMMARY_INTERVAL_MS) {
            lastSummaryAt = clock()
            logSummary()
        }
    }

    private fun logSummary() {
        val c = counts
        val line = "Mailbox stores since start: $c"
        if (c.missing + c.failedWrites > 0) log.error(line) else log.info(line)
    }

    override fun close() {
        comparer.shutdown()
        comparer.awaitTermination(5, TimeUnit.SECONDS)
        logSummary()
        try {
            sqlite.close()
        } finally {
            dynamo.close()
        }
    }

    // ---------------------------------------------------------------------------
    // Comparison
    // ---------------------------------------------------------------------------

    private fun submit(
        delayMs: Long,
        block: () -> Unit,
    ): Boolean {
        queued.incrementAndGet()
        try {
            comparer.schedule({
                try {
                    block()
                } catch (e: Exception) {
                    failedComparisons.incrementAndGet()
                    log.warn("Could not compare the mailbox stores: ${e::class.simpleName}")
                } finally {
                    queued.decrementAndGet()
                }
            }, delayMs, TimeUnit.MILLISECONDS)
            return true
        } catch (_: RejectedExecutionException) {
            // closing
            queued.decrementAndGet()
            return false
        }
    }

    private fun compare(
        token: String,
        served: List<JsonElement>,
    ) {
        val other = (if (serveSqlite) dynamo else sqlite).drain(token) ?: return
        compared.incrementAndGet()
        // Almost always equal, or a write in between; a real difference is still there later.
        if (served != other && token !in reported && rechecking.add(token)) recheckLater(token, 1)
    }

    private fun recheckLater(
        token: String,
        attempt: Int,
    ) {
        val submitted =
            submit(recheckDelayMs) {
                var again = false
                try {
                    val difference = synchronized(locks[token]) { difference(token) }
                    if (difference != null) {
                        if (attempt < RECHECKS) again = true else report(token, difference)
                    }
                } finally {
                    if (!again) rechecking.remove(token)
                }
                if (again) recheckLater(token, attempt + 1)
            }
        if (!submitted) rechecking.remove(token)
    }

    private class Difference(val missing: Int, val extra: Int, val reordered: Boolean)

    /** Under the token's lock, so no write is under way. */
    private fun difference(token: String): Difference? {
        val fromDynamo = dynamo.drain(token)?.map { it.toString() } ?: return null
        // All of them, as SQLite's first page can hold others if it has extras.
        val fromSqlite = sqlite.livePayloads(token)
        val missing = fromDynamo.toMutableList().also { left -> fromSqlite.forEach { left.remove(it) } }.size
        // With a full page there may be more in DynamoDB, so what only SQLite shows proves nothing.
        val isWhole = fromDynamo.size < MAX_MESSAGES_PER_POLL
        val extra = if (isWhole) fromSqlite.size - (fromDynamo.size - missing) else 0
        val inDynamo = fromDynamo.toSet()
        val reordered = missing == 0 && extra == 0 && fromSqlite.filter { it in inDynamo } != fromDynamo
        return Difference(missing, extra, reordered).takeIf { missing > 0 || extra > 0 || reordered }
    }

    /** Counts only, never the token: it's a bearer capability and a stable identifier. */
    private fun report(
        token: String,
        difference: Difference,
    ) {
        if (!reported.add(token)) return
        missing.addAndGet(difference.missing.toLong())
        extra.addAndGet(difference.extra.toLong())
        if (difference.reordered) reordered.incrementAndGet()
        if (difference.missing > 0) {
            log.error("SQLite is missing ${difference.missing} messages of a mailbox that DynamoDB has")
        } else {
            log.warn("The stores differ harmlessly for a mailbox (extra=${difference.extra}, reordered=${difference.reordered})")
        }
    }

    /** Waits until no comparison or recheck is left; for tests. */
    internal fun awaitComparisons(timeoutMs: Long = 10_000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (queued.get() > 0 && System.currentTimeMillis() < deadline) Thread.sleep(2)
        check(queued.get() == 0) { "comparisons still running" }
    }

    private companion object {
        const val MAX_QUEUED = 1_000
        const val RECHECKS = 2
        const val MAX_REPORTED = 10_000
        const val SUMMARY_INTERVAL_MS = 60 * 60 * 1000L
    }
}
