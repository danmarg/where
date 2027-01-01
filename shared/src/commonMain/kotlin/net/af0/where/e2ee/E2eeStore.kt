@file:OptIn(RawKeyAccess::class) // the invites table stores raw key blobs

package net.af0.where.e2ee

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class PendingInvite(
    val qrPayload: QrPayload,
    val aliceEkPriv: DhPrivateKey,
    val createdAt: Long = currentTimeSeconds(),
    val exportedAt: Long? = null,
) {
    /**
     * Epoch seconds until which the inviter keeps this invite: `expires_at` plus twice the grace, so
     * a scanner that still accepts it (by a clock up to one grace behind ours) never posts an init
     * we've dropped.
     */
    fun retainUntil(): Long = (qrPayload.expiresAt ?: (createdAt + INVITE_LIFETIME_SECONDS)) + 2 * INVITE_EXPIRY_GRACE_SECONDS
}

internal sealed class PersistenceAction {
    data class Update(val entry: FriendEntry) : PersistenceAction()

    object Delete : PersistenceAction()

    /** Deletes the friend but leaves its outbox rows for [E2eeStore.getOrphanedOutbox] to deliver. */
    object DeleteKeepingOutbox : PersistenceAction()

    object None : PersistenceAction()
}

/**
 * Handles all persistent storage and concurrency control for the E2EE module.
 * Backed entirely by SQLite.
 */
internal class E2eeStore(
    private val database: net.af0.where.db.WhereDatabase,
    private val ioDispatcher: CoroutineDispatcher = storageDispatcher,
) {
    internal companion object {
        val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }
        private const val MAX_DIAGNOSTIC_EVENTS = 100
    }

    // In-memory cache for fast access and reactivity
    private val friends = mutableMapOf<String, FriendEntry>()
    private val pendingInvites = mutableListOf<PendingInvite>()
    private val _diagnosticLog = MutableStateFlow<List<String>>(emptyList())
    val diagnosticLog: StateFlow<List<String>> = _diagnosticLog.asStateFlow()

    // Single lock for all store operations.
    private val storeLock = Mutex()

    private suspend fun <T> withStoreLock(block: suspend () -> T): T = storeLock.withLock { withContext(ioDispatcher) { block() } }

    // Unreadable rows already reported in this process, so a reload doesn't log them again.
    private val reportedSkips = mutableSetOf<String>()

    init {
        loadFromDb()
    }

    private fun loadFromDb() {
        // A row that no longer decodes (e.g. a key of the wrong length) is skipped, not fatal:
        // failing here would fail the whole store, and with it every other friend. A friend row
        // stays in the database untouched, for a later release to read; an invite row is deleted,
        // since it can never pair (and invites expire anyway).
        val skipped = mutableListOf<String>()
        val migrated = mutableListOf<Pair<String, SessionState>>()
        var migrationFailure: String? = null
        database.friendsQueries.getAllFriends().executeAsList().forEach { f ->
            try {
                val decoded = SessionStateCodec.decode(json, f.sessionBlob.decodeToString())
                friends[f.id] = f.toEntry(decoded.session)
                if (decoded.migrated) migrated += f.id to decoded.session
            } catch (e: Exception) {
                skipped += "friend ${f.id.take(8)} (${e::class.simpleName})"
            }
        }
        // Write migrated sessions back at once, so the rows drop the old fields now, not at the
        // friend's next save. (SQLite may keep the old row bytes in free pages or the WAL until
        // they are reused, as it does for every superseded session.) The version is unchanged:
        // the session is the same.
        if (migrated.isNotEmpty()) {
            try {
                database.transaction {
                    migrated.forEach { (id, session) ->
                        database.friendsQueries.updateSessionBlob(SessionStateCodec.encode(json, session).encodeToByteArray(), id)
                    }
                }
            } catch (e: Exception) {
                // The in-memory sessions are already migrated; the next save of each rewrites it.
                migrationFailure = "load: could not rewrite ${migrated.size} migrated session(s) (${e::class.simpleName})"
            }
        }
        database.invitesQueries.getAllPendingInvites().executeAsList().forEach { p ->
            try {
                pendingInvites.add(p.toInvite())
            } catch (e: Exception) {
                database.invitesQueries.deletePendingInvite(p.ekPub)
                skipped += "invite (${e::class.simpleName}), deleted"
            }
        }
        _diagnosticLog.value =
            database.diagnosticEventsQueries
                .getRecentEvents(MAX_DIAGNOSTIC_EVENTS.toLong())
                .executeAsList()
                .map { "${TimeSource.formatLocalTime(it.ts)} ${it.message}" }
        // Only the exception type: a decoding error's message can quote the stored JSON, keys included.
        skipped.filter { reportedSkips.add(it) }.forEach { addDiagnosticEvent("load: skipped unreadable $it") }
        migrationFailure?.takeIf { reportedSkips.add(it) }?.let { addDiagnosticEvent(it) }
    }

    private fun reloadFromDb() {
        friends.clear()
        pendingInvites.clear()
        loadFromDb()
    }

    suspend fun <T> withMetadataLock(block: suspend MetadataScope.() -> T): T {
        return withStoreLock {
            val scope = MetadataScopeImpl()
            val result: T
            try {
                result = block(scope)
                database.transaction {
                    scope.applyToDb()
                }
                scope.applyToMemory()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reloadFromDb()
                throw e
            }
            result
        }
    }

    suspend fun <T> withFriendAndMetadataLock(
        friendId: String,
        block: suspend (FriendEntry?, MetadataScope) -> Pair<PersistenceAction, T>,
    ): T {
        return withStoreLock {
            val entry = friends[friendId]
            val scope = MetadataScopeImpl()
            val result: T

            try {
                val (action, blockResult) = block(entry, scope)
                result = blockResult

                database.transaction {
                    when (action) {
                        is PersistenceAction.Update -> {
                            scope.stageFriendUpdate(friendId, saveFriendInternal(friendId, action.entry))
                        }
                        is PersistenceAction.Delete -> {
                            deleteFriendInternal(friendId, keepOutbox = false)
                            scope.stageFriendDeletion(friendId)
                        }
                        is PersistenceAction.DeleteKeepingOutbox -> {
                            deleteFriendInternal(friendId, keepOutbox = true)
                            scope.stageFriendDeletion(friendId)
                        }
                        is PersistenceAction.None -> {}
                    }
                    scope.applyToDb()
                    // After the scope's writes: a farewell queued with the deletion records its stop as
                    // in force, but with the session gone no Keepalive will restate it.
                    if (action is PersistenceAction.Delete || action is PersistenceAction.DeleteKeepingOutbox) {
                        database.stopsInForceQueries.clear(friendId)
                    }
                }
                scope.applyToMemory()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reloadFromDb()
                throw e
            }
            result
        }
    }

    suspend fun getFriend(id: String): FriendEntry? = storeLock.withLock { friends[id] }

    suspend fun listFriends(): List<FriendEntry> = storeLock.withLock { friends.values.toList() }

    /**
     * Best effort, and never throws: callers report failures with it, usually of this same database,
     * and Swift calls it without `try`. If the write fails the event is only kept in memory.
     */
    fun addDiagnosticEvent(
        rawMessage: String,
        coalesceKey: String? = null,
    ) {
        // Diagnostics are persisted, shown in the debug UI and shared in bug reports; routing
        // tokens in them (and in exception messages that embed request URLs) are mailbox
        // read/delete capabilities.
        val message = redactSecrets(rawMessage)
        val t = currentTimeSeconds()
        try {
            val latest = if (coalesceKey != null) database.diagnosticEventsQueries.getLatestEvent().executeAsOneOrNull() else null
            if (coalesceKey != null && latest != null && latest.message.startsWith(coalesceKey)) {
                val coalesced = coalesceMessage(latest.message, message, coalesceKey)
                database.diagnosticEventsQueries.updateEvent(ts = t, message = coalesced, id = latest.id)
                val formatted = "${TimeSource.formatLocalTime(t)} $coalesced"
                _diagnosticLog.update { current ->
                    if (current.isEmpty()) listOf(formatted) else listOf(formatted) + current.drop(1)
                }
            } else {
                database.diagnosticEventsQueries.insertEvent(ts = t, message = message)
                database.diagnosticEventsQueries.pruneOldEvents(MAX_DIAGNOSTIC_EVENTS.toLong())
                logDiagnostic(t, message)
            }
        } catch (_: Exception) {
            logDiagnostic(t, message)
        }
    }

    private fun logDiagnostic(
        t: Long,
        message: String,
    ) {
        val formatted = "${TimeSource.formatLocalTime(t)} $message"
        _diagnosticLog.update { current -> (listOf(formatted) + current).take(MAX_DIAGNOSTIC_EVENTS) }
    }

    private fun coalesceMessage(
        previous: String,
        incoming: String,
        coalesceKey: String,
    ): String {
        val prevSuffix = previous.removePrefix(coalesceKey)
        val countMatch = Regex("""^ ×(\d+)""").find(prevSuffix)
        val prevCount = countMatch?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val incomingSuffix = incoming.removePrefix(coalesceKey)
        return "$coalesceKey ×${prevCount + 1}$incomingSuffix"
    }

    private fun saveFriendInternal(
        friendId: String,
        entry: FriendEntry,
    ): FriendEntry {
        val current = friends[friendId]
        if (current != null) {
            // Optimistic concurrency check: ensure we haven't modified the state
            // since it was read from the cache. This guards against race conditions
            // if someone uses an old FriendEntry snapshot to attempt an update.
            if (entry.version != current.version) {
                throw IllegalStateException(
                    "STALE UPDATE: friendId=$friendId version mismatch! current=${current.version}, updating=${entry.version}",
                )
            }

            // Double Ratchet safety: ensure receiving sequence doesn't regress (§5.5)
            // Only applicable within the same DH epoch (same remote DH key).
            if (entry.session.remoteDhPub == current.session.remoteDhPub &&
                entry.session.recvSeq < current.session.recvSeq
            ) {
                throw IllegalStateException(
                    "CRITICAL: recvSeq regression! friendId=$friendId, current=${current.session.recvSeq}, new=${entry.session.recvSeq}",
                )
            }
        }

        val nextVersion = entry.version + 1
        val finalEntry = entry.copy(version = nextVersion)

        database.friendsQueries.insertFriend(
            id = friendId,
            name = finalEntry.name,
            sessionBlob = SessionStateCodec.encode(json, finalEntry.session).encodeToByteArray(),
            isInitiator = if (finalEntry.isInitiator) 1L else 0L,
            lastLat = finalEntry.lastLat,
            lastLng = finalEntry.lastLng,
            lastTs = finalEntry.lastTs,
            lastRecvTs = finalEntry.lastRecvTs,
            isConfirmed = if (finalEntry.isConfirmed) 1L else 0L,
            lastSentTs = finalEntry.lastSentTs,
            lastPollTs = finalEntry.lastPollTs,
            version = nextVersion.toLong(),
            stationarySinceTs = finalEntry.stationarySinceTs,
            stoppedAtTs = finalEntry.stoppedAtTs,
            lastLocationRecvTs = finalEntry.lastLocationRecvTs,
        )
        return finalEntry
    }

    private fun deleteFriendInternal(
        friendId: String,
        keepOutbox: Boolean,
    ) {
        database.friendsQueries.deleteFriend(friendId)
        // Kept frames go with the outbox (§5.4.6): a removed friend's farewell may sit on a token
        // the peer learns only from a kept transition frame, so they stay while the outbox does.
        if (!keepOutbox) {
            database.outboxQueries.deleteOutboxByFriendId(friendId)
            database.keptFramesQueries.deleteByFriendId(friendId)
        }
    }

    /**
     * The server acknowledged [msgId]: drops its outbox row and, if it is a kept frame (§5.4.6),
     * marks the copy delivered under the [generation] the acknowledgement reported, in one
     * transaction, so a crash can't leave the copy undelivered with its outbox row gone.
     */
    suspend fun deleteOutboxByMsgId(
        friendId: String,
        msgId: String,
        generation: String? = null,
    ) = withStoreLock {
        database.transaction {
            database.outboxQueries.deleteOutboxByMsgIdAndFriendId(msgId, friendId)
            database.keptFramesQueries.markDelivered(generation, msgId, friendId)
        }
    }

    /**
     * Delivered kept frames (§5.4.6), oldest first, including those of removed friends; with
     * [excludingGeneration], only those whose last PUT reported a different one (null included).
     */
    suspend fun getDeliveredKeptFrames(excludingGeneration: StoreGeneration? = null): List<KeptFrame> =
        withStoreLock {
            val rows =
                if (excludingGeneration == null) {
                    database.keptFramesQueries.getDelivered().executeAsList()
                } else {
                    database.keptFramesQueries.getDeliveredNotAt(excludingGeneration.value).executeAsList()
                }
            rows.map {
                KeptFrame(
                    friendId = it.friendId,
                    message =
                        EncryptedOutboxMessage(
                            msgId = it.msgId,
                            token = it.token,
                            payload = json.decodeFromString(MailboxPayload.serializer(), it.payloadBlob.decodeToString()),
                            createdAt = it.createdAt,
                        ),
                    generation = it.generation,
                )
            }
        }

    /** Records the [generation] a re-PUT of a kept frame reported. A no-op if the frame was released meanwhile. */
    suspend fun setKeptFrameGeneration(
        friendId: String,
        msgId: String,
        generation: String?,
    ) = withStoreLock { database.keptFramesQueries.setGeneration(generation, msgId, friendId) }

    /** Drops kept frames past their lifetime (§5.4.6 item 2), as of [nowMillis]. */
    suspend fun pruneKeptFrames(nowMillis: Long) =
        withStoreLock {
            database.keptFramesQueries.deleteExpired(
                initCutoff = nowMillis - KEPT_INIT_LIFETIME_MILLIS,
                retentionCutoff = nowMillis - MAILBOX_RETENTION_SECONDS * 1000,
            )
        }

    suspend fun deleteOutboxByFriendId(friendId: String) =
        withStoreLock {
            deleteOutboxByFriendIdInternal(friendId)
        }

    /** The stop in force to [friendId] (§5.7.2), or null if our latest sharing message to them is a Location or there is none. */
    suspend fun getStopInForce(friendId: String): Long? = withStoreLock { database.stopsInForceQueries.get(friendId).executeAsOneOrNull() }

    internal fun deleteOutboxByFriendIdInternal(friendId: String) {
        database.transaction {
            database.outboxQueries.deleteOutboxByFriendId(friendId)
            database.keptFramesQueries.deleteByFriendId(friendId)
        }
    }

    suspend fun getOutbox(friendId: String): List<EncryptedOutboxMessage> =
        withStoreLock {
            getOutboxInternal(friendId)
        }

    internal fun getOutboxInternal(friendId: String): List<EncryptedOutboxMessage> {
        return database.outboxQueries.getOutboxForFriend(friendId).executeAsList().map { it.toMessage() }
    }

    /** Friends a stop is still owed to (see [LocationClient]); survives a restart. */
    suspend fun listOwedStops(): List<String> = withStoreLock { database.owedStopsQueries.getAll().executeAsList() }

    suspend fun addOwedStop(friendId: String) = withStoreLock { database.owedStopsQueries.insertOwed(friendId) }

    suspend fun removeOwedStop(friendId: String) = withStoreLock { database.owedStopsQueries.deleteOwed(friendId) }

    /** Outbox rows whose friend has been removed, oldest first, as (friendId, message) pairs. */
    suspend fun getOrphanedOutbox(): List<Pair<String, EncryptedOutboxMessage>> =
        withStoreLock {
            database.outboxQueries.getOrphanedOutbox().executeAsList().map { it.friendId to it.toMessage() }
        }

    private fun net.af0.where.db.Outbox.toMessage() =
        EncryptedOutboxMessage(
            msgId = msgId,
            token = token,
            payload = json.decodeFromString(MailboxPayload.serializer(), payloadBlob.decodeToString()),
            createdAt = createdAt,
        )

    private fun net.af0.where.db.Friends.toEntry(session: SessionState) =
        FriendEntry(
            name = name,
            session = session,
            isInitiator = isInitiator == 1L,
            lastLat = lastLat,
            lastLng = lastLng,
            lastTs = lastTs,
            lastRecvTs = lastRecvTs,
            isConfirmed = isConfirmed == 1L,
            lastSentTs = lastSentTs,
            lastPollTs = lastPollTs,
            version = version.toInt(),
            stationarySinceTs = stationarySinceTs,
            stoppedAtTs = stoppedAtTs,
            lastLocationRecvTs = lastLocationRecvTs,
        )

    private fun net.af0.where.db.PendingInvites.toInvite() =
        PendingInvite(
            qrPayload =
                QrPayload(
                    suggestedName = suggestedName,
                    ekPub = InvitePublicKey(ekPub),
                    discoverySecret = DiscoverySecret(discoverySecret),
                    // Not persisted: re-derived from creation time, same as at creation.
                    expiresAt = createdAt + INVITE_LIFETIME_SECONDS,
                ),
            aliceEkPriv = DhPrivateKey(privKeyBlob),
            createdAt = createdAt,
            exportedAt = exportedAt,
        )

    interface MetadataScope {
        val friends: List<FriendEntry>
        var pendingInvites: List<PendingInvite>

        fun addDiagnosticEvent(message: String)

        /** True if an invite with this [fingerprint] was accepted here and is still within its retention. */
        fun isInviteConsumed(
            fingerprint: Fingerprint,
            now: Long,
        ): Boolean

        /** Records an accepted invite (kept until [keepUntil]) in the same transaction as the rest; prunes lapsed records. */
        fun markInviteConsumed(
            fingerprint: Fingerprint,
            keepUntil: Long,
            now: Long,
        )

        /**
         * Queues an outbox row. With [keep], also a kept copy (§5.4.6) that outlives the row once
         * the server acknowledges it; [isInit] marks a KeyExchangeInit's copy.
         */
        fun insertOutbox(
            msgId: String,
            friendId: String,
            token: String,
            payloadBlob: ByteArray,
            createdAt: Long,
            keep: Boolean = false,
            isInit: Boolean = false,
        )

        /** Deletes [friendId]'s outbox rows and kept frames for [token], in the same transaction as the rest. */
        fun deleteOutbox(
            friendId: String,
            token: String,
        )

        /** Releases [friendId]'s kept KeyExchangeInit (§5.4.6): the inviter has been heard from. */
        fun releaseKeptInit(friendId: String)

        /** Records [ts] as the stop in force to [friendId] (§5.7.2), or clears it (null). */
        fun setStopInForce(
            friendId: String,
            ts: Long?,
        )
    }

    private data class ConsumedInvite(
        val fingerprint: Fingerprint,
        val keepUntil: Long,
        val now: Long,
    )

    private data class OutboxInsert(
        val msgId: String,
        val friendId: String,
        val token: String,
        val payloadBlob: ByteArray,
        val createdAt: Long,
        val keep: Boolean,
        val isInit: Boolean,
    )

    private inner class MetadataScopeImpl : MetadataScope {
        override val friends: List<FriendEntry> get() = this@E2eeStore.friends.values.toList()

        private val queuedOutboxInserts = mutableListOf<OutboxInsert>()

        private val queuedConsumedInvites = mutableListOf<ConsumedInvite>()

        override fun isInviteConsumed(
            fingerprint: Fingerprint,
            now: Long,
        ): Boolean =
            queuedConsumedInvites.any { it.fingerprint == fingerprint } ||
                database.consumedInvitesQueries.isConsumed(fingerprint.toByteArray(), now).executeAsOne() > 0

        override fun markInviteConsumed(
            fingerprint: Fingerprint,
            keepUntil: Long,
            now: Long,
        ) {
            queuedConsumedInvites.add(ConsumedInvite(fingerprint, keepUntil, now))
        }

        override fun insertOutbox(
            msgId: String,
            friendId: String,
            token: String,
            payloadBlob: ByteArray,
            createdAt: Long,
            keep: Boolean,
            isInit: Boolean,
        ) {
            queuedOutboxInserts.add(OutboxInsert(msgId, friendId, token, payloadBlob, createdAt, keep, isInit))
        }

        private val queuedInitReleases = mutableListOf<String>()

        override fun releaseKeptInit(friendId: String) {
            queuedInitReleases.add(friendId)
        }

        private val queuedStopsInForce = mutableListOf<Pair<String, Long?>>()

        override fun setStopInForce(
            friendId: String,
            ts: Long?,
        ) {
            queuedStopsInForce.add(friendId to ts)
        }

        private val queuedOutboxDeletes = mutableListOf<Pair<String, String>>()

        override fun deleteOutbox(
            friendId: String,
            token: String,
        ) {
            queuedOutboxDeletes.add(friendId to token)
        }

        private var pendingInvitesChanged = false
        private var newPendingInvites: List<PendingInvite> = this@E2eeStore.pendingInvites

        override var pendingInvites: List<PendingInvite>
            get() = if (pendingInvitesChanged) newPendingInvites else this@E2eeStore.pendingInvites
            set(value) {
                pendingInvitesChanged = true
                newPendingInvites = value
            }

        private var friendMemoryUpdate: (() -> Unit)? = null

        fun stageFriendUpdate(
            friendId: String,
            entry: FriendEntry,
        ) {
            friendMemoryUpdate = { this@E2eeStore.friends[friendId] = entry }
        }

        fun stageFriendDeletion(friendId: String) {
            friendMemoryUpdate = { this@E2eeStore.friends.remove(friendId) }
        }

        override fun addDiagnosticEvent(message: String) {
            this@E2eeStore.addDiagnosticEvent(message)
        }

        fun applyToDb() {
            queuedConsumedInvites.forEach { c ->
                database.consumedInvitesQueries.pruneConsumed(c.now)
                database.consumedInvitesQueries.insertConsumed(c.fingerprint.toByteArray(), c.keepUntil)
            }
            queuedOutboxDeletes.forEach { (friendId, token) ->
                database.outboxQueries.deleteOutboxByFriendIdAndToken(friendId, token)
                database.keptFramesQueries.deleteByFriendIdAndToken(friendId, token)
            }
            queuedInitReleases.forEach { database.keptFramesQueries.deleteInitsForFriend(it) }
            queuedStopsInForce.forEach { (friendId, ts) ->
                if (ts == null) database.stopsInForceQueries.clear(friendId) else database.stopsInForceQueries.set(friendId, ts)
            }
            queuedOutboxInserts.forEach { outbox ->
                database.outboxQueries.insertOutbox(
                    msgId = outbox.msgId,
                    friendId = outbox.friendId,
                    token = outbox.token,
                    payloadBlob = outbox.payloadBlob,
                    createdAt = outbox.createdAt,
                )
                if (outbox.keep) {
                    database.keptFramesQueries.insertKept(
                        msgId = outbox.msgId,
                        friendId = outbox.friendId,
                        token = outbox.token,
                        payloadBlob = outbox.payloadBlob,
                        createdAt = outbox.createdAt,
                        isInit = if (outbox.isInit) 1L else 0L,
                    )
                }
            }
            if (pendingInvitesChanged) {
                val value = newPendingInvites
                val current = this@E2eeStore.pendingInvites
                value.forEach { invite ->
                    val existing = current.find { it.qrPayload.ekPub == invite.qrPayload.ekPub }
                    // New, or an existing invite whose name / shared-at time changed (INSERT OR REPLACE).
                    if (existing == null ||
                        existing.qrPayload.suggestedName != invite.qrPayload.suggestedName ||
                        existing.exportedAt != invite.exportedAt
                    ) {
                        database.invitesQueries.insertPendingInvite(
                            ekPub = invite.qrPayload.ekPub.bytes,
                            suggestedName = invite.qrPayload.suggestedName,
                            fingerprint = "",
                            discoverySecret = invite.qrPayload.discoverySecret.bytes,
                            privKeyBlob = invite.aliceEkPriv.bytes,
                            createdAt = invite.createdAt,
                            exportedAt = invite.exportedAt,
                        )
                    }
                }
                current.forEach { invite ->
                    if (value.none { it.qrPayload.ekPub == invite.qrPayload.ekPub }) {
                        database.invitesQueries.deletePendingInvite(invite.qrPayload.ekPub.bytes)
                    }
                }
            }
        }

        fun applyToMemory() {
            friendMemoryUpdate?.invoke()
            if (pendingInvitesChanged) {
                this@E2eeStore.pendingInvites.clear()
                this@E2eeStore.pendingInvites.addAll(newPendingInvites)
            }
        }
    }
}

private val INBOX_PATH = Regex("/inbox/[^/\\s?#\\]\"']+(/[^/\\s?#\\]\"']+)?")
private val ROUTING_TOKEN_HEX = Regex("\\b[0-9a-fA-F]{32}\\b")

/**
 * Strips mailbox capabilities from free-form text: `/inbox/<token>[/<msgId>]` URL paths and
 * bare 32-hex-digit routing tokens (16 bytes, see deriveRoutingToken), keeping a short token
 * prefix so log lines for the same mailbox can still be correlated.
 */
internal fun redactSecrets(text: String): String =
    text
        .replace(INBOX_PATH, "/inbox/<redacted>")
        .replace(ROUTING_TOKEN_HEX) { it.value.take(6) + "…" }
