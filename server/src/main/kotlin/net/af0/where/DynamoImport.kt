package net.af0.where

import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.ScanRequest

/**
 * Copies the DynamoDB mailbox tables into a SQLite store before that store serves anything
 * (docs/sqlite-mailbox-store.md, Migration). It only reads DynamoDB, and nothing may be writing
 * there meanwhile: the old server has stopped and the new one doesn't serve yet.
 *
 * A new store is marked initialized only once everything is in; if the process dies first, the next
 * start empties it and begins again. In one already initialized (a shadow about to take over, or a
 * restored backup) it only adds what's missing, so messages are never lost by running it again.
 * What the store has and DynamoDB doesn't stays: at worst a message its reader has already seen,
 * which the client drops as a replay.
 */
internal class DynamoImport(
    private val client: DynamoDbClient,
    private val store: SqliteMailboxState,
    private val messagesTable: String = "where_mailbox_messages",
    private val receivedIdsTable: String = "where_mailbox_received_ids",
    private val throttleDelayMs: Long = 1_000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val log = LoggerFactory.getLogger("Server")

    /** [live] rows were read and understood, of which [added] weren't in the store yet. */
    data class Counts(val scanned: Long, val live: Long, val added: Long, val expired: Long, val malformed: Long)

    data class Result(val messages: Counts, val receivedIds: Counts)

    fun run(): Result {
        val start = System.nanoTime()
        val isNew = !store.initialized
        log.info(if (isNew) "Importing mailboxes from DynamoDB" else "Checking the SQLite store against DynamoDB")
        if (isNew) store.clearForImport()
        val messages = copy(messagesTable, ::message, store::importMessages)
        log.info("Messages: $messages")
        val receivedIds = copy(receivedIdsTable, ::receivedId, store::importReceivedIds)
        log.info("Dedup records: $receivedIds")
        check(store.messageCount() >= messages.live && store.receivedIdCount() >= receivedIds.live) {
            "The store has fewer rows than were read from DynamoDB"
        }
        if (isNew) {
            check(messages.added == messages.live && receivedIds.added == receivedIds.live) { "Not every row was added to the new store" }
        } else if (messages.added > 0) {
            log.warn("The SQLite store was missing ${messages.added} messages; added them")
        }
        if (messages.malformed + receivedIds.malformed > 0) {
            log.error("Import left out ${messages.malformed} messages and ${receivedIds.malformed} dedup records it could not read")
        }
        if (isNew) store.markInitialized("dynamodb")
        log.info("Import finished in ${(System.nanoTime() - start) / 1_000_000_000}s")
        return Result(messages, receivedIds)
    }

    private fun <T : Any> copy(
        table: String,
        convert: (Map<String, AttributeValue>) -> T?,
        insert: (List<T>) -> Int,
    ): Counts {
        var counts = Counts(0, 0, 0, 0, 0)
        var lastKey: Map<String, AttributeValue>? = null
        do {
            val response =
                retryingThrottles {
                    client.scan(
                        // Strongly consistent: the old server's last writes may be a second old.
                        ScanRequest.builder().tableName(table).consistentRead(true).exclusiveStartKey(lastKey).build(),
                    )
                }
            val nowSec = clock() / 1000
            // DynamoDB's TTL sweep can lag by days, so the tables hold expired rows.
            val (expired, live) = response.items().partition { item -> item.number("expiresAt")?.let { it <= nowSec } ?: false }
            val rows = live.mapNotNull(convert)
            val added = insert(rows)
            counts =
                Counts(
                    scanned = counts.scanned + response.items().size,
                    live = counts.live + rows.size,
                    added = counts.added + added,
                    expired = counts.expired + expired.size,
                    malformed = counts.malformed + live.size - rows.size,
                )
            lastKey = response.lastEvaluatedKey().takeIf { it.isNotEmpty() }
        } while (lastKey != null)
        return counts
    }

    private fun message(item: Map<String, AttributeValue>): SqliteMailboxState.ImportedMessage? {
        val payload =
            if (CompactPayload.isCompact(item)) {
                CompactPayload.decode(item)?.toString()
            } else {
                item["payload"]?.s()?.takeIf { runCatching { Json.parseToJsonElement(it) }.isSuccess }
            }
        return SqliteMailboxState.ImportedMessage(
            token = item["token"]?.s() ?: return null,
            msgId = item["msgId"]?.s() ?: return null,
            postedAtMs = item.number("postedAt") ?: return null,
            expiresAtSec = item.number("expiresAt") ?: return null,
            payload = payload ?: return null,
        )
    }

    private fun receivedId(item: Map<String, AttributeValue>): SqliteMailboxState.ImportedReceivedId? {
        return SqliteMailboxState.ImportedReceivedId(
            token = item["token"]?.s() ?: return null,
            msgId = item["msgId"]?.s() ?: return null,
            expiresAtSec = item.number("expiresAt") ?: return null,
        )
    }

    private fun Map<String, AttributeValue>.number(name: String): Long? = this[name]?.n()?.toLongOrNull()

    /** The throughput cap throttles a full scan; wait it out. An interrupt (shutdown) ends the wait. */
    private fun <T> retryingThrottles(call: () -> T): T {
        while (true) {
            try {
                return call()
            } catch (e: DynamoDbException) {
                if (!e.isThrottlingException) throw e
                Thread.sleep(throttleDelayMs)
            }
        }
    }
}
