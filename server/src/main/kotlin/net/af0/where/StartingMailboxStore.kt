package net.af0.where

import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory

/** The store isn't open yet; answered with a 503, which clients retry. */
internal class StoreNotReadyException : Exception()

/**
 * Stands in for a store whose [open] takes minutes (the one-time import from DynamoDB), so the port
 * is bound and `/health` answers meanwhile; otherwise Fly would fail the deploy's health check.
 * Mailbox requests throw [StoreNotReadyException] until [open] returns. [onFailure] is called if it
 * throws, unless the server is already shutting down.
 */
internal class StartingMailboxStore(
    open: () -> MailboxStore,
    onFailure: (Throwable) -> Unit,
) : MailboxStore {
    @Volatile
    private var store: MailboxStore? = null
    private var closed = false

    private val opener =
        Thread({
            try {
                val opened = open()
                synchronized(this) { if (closed) opened.close() else store = opened }
            } catch (e: Throwable) {
                if (!synchronized(this) { closed }) {
                    LoggerFactory.getLogger("Server").error("Could not open the mailbox store: ${e::class.simpleName}: ${e.message}")
                    onFailure(e)
                }
            }
        }, "mailbox-store-open").apply {
            isDaemon = true
            start()
        }

    private fun ready() = store ?: throw StoreNotReadyException()

    override fun checkIpRateLimit(
        ip: String,
        kind: RequestKind,
    ) = ready().checkIpRateLimit(ip, kind)

    override fun postResult(
        token: String,
        payload: JsonElement,
        msgId: String?,
    ) = ready().postResult(token, payload, msgId)

    override fun drain(token: String) = ready().drain(token)

    override fun deleteById(
        token: String,
        msgId: String,
    ) = ready().deleteById(token, msgId)

    override fun deleteByIds(
        token: String,
        msgIds: List<String>,
    ) = ready().deleteByIds(token, msgIds)

    override fun evict() {
        store?.evict()
    }

    /** null (no header) until the store is open; clients only look at it on 2xx responses. */
    override val generation: String? get() = store?.generation

    override fun close() {
        val opened =
            synchronized(this) {
                closed = true
                store
            }
        if (opened != null) {
            opened.close()
        } else {
            opener.interrupt()
            opener.join(5_000L)
        }
    }

    internal fun awaitOpen(timeoutMs: Long) = opener.join(timeoutMs)
}
