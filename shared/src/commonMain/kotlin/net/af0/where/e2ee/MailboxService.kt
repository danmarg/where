package net.af0.where.e2ee

/**
 * High-level service for mailbox network operations.
 * Centralizes all network interactions with the server.
 */
class MailboxService(
    private val baseUrl: String,
    private val client: MailboxClient = KtorMailboxClient,
) {
    /**
     * The store generation (§10.2 item 4) the latest successful post or poll reported, or null
     * before any has succeeded. [StoreGeneration.value] is null when that response had no header.
     */
    @kotlin.concurrent.Volatile
    var lastGeneration: StoreGeneration? = null
        private set

    /**
     * Posts a message to a specific mailbox token, returning the store generation the server
     * reported with its acknowledgement (null if none).
     */
    suspend fun post(
        token: String,
        payload: MailboxPayload,
    ): String? {
        val generation =
            request {
                if (client is ReportsStoreGeneration) {
                    client.postReportingGeneration(baseUrl, token, payload)
                } else {
                    client.post(baseUrl, token, payload)
                    null
                }
            }
        lastGeneration = StoreGeneration(generation)
        return generation
    }

    /**
     * Polls a specific mailbox token for messages.
     */
    suspend fun poll(token: String): List<MailboxPayload> {
        val (messages, generation) =
            request {
                if (client is ReportsStoreGeneration) {
                    client.pollReportingGeneration(baseUrl, token)
                } else {
                    client.poll(baseUrl, token) to null
                }
            }
        lastGeneration = StoreGeneration(generation)
        return messages
    }

    /**
     * Acknowledges receipt of multiple messages by IDs.
     */
    suspend fun ackIds(
        token: String,
        msgIds: List<String>,
    ) {
        request { client.ackIds(baseUrl, token, msgIds) }
    }

    // A wall-clock timeout (withWallClockTimeout) is a CancellationException so that it can stop
    // the request, but to callers it is an ordinary failure like any other network error: one
    // escaping as a cancellation would cancel the caller's whole scope (a poll, a fan-out).
    private suspend fun <T> request(block: suspend () -> T): T =
        try {
            block()
        } catch (e: WallClockTimeoutCancellationException) {
            throw MailboxTimeoutException(e)
        }
}

/** A store generation as a response reported it: [value] is null if the response had no header. */
data class StoreGeneration(val value: String?)

/** A mailbox request that timed out (see [MailboxService]). */
class MailboxTimeoutException(cause: Throwable) : Exception("Mailbox request timed out", cause)
