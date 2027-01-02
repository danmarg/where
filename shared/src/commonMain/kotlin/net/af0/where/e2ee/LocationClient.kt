package net.af0.where.e2ee

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import net.af0.where.model.UserLocation
import net.af0.where.model.newestPerUser

/** Silence from a friend beyond this is treated as "not currently reading" - see sendLocation(). */
const val UNRESPONSIVE_THRESHOLD_SECONDS = 5 * 60L

/** Throttled send cadence to an unresponsive friend, instead of the normal 30s/heartbeat rate. */
const val UNRESPONSIVE_SEND_INTERVAL_SECONDS = 5 * 60L

/**
 * How long an actively-shared friend must go without ANY send (real or keepalive) before
 * pollFriend's automated keepalive treats it as a stalled heartbeat trigger and steps in - see
 * pollFriend(). Deliberately several multiples of UNRESPONSIVE_SEND_INTERVAL_SECONDS: doPoll()
 * (which runs pollFriend) always precedes the heartbeat's sendLocation() call within the same
 * service wake cycle, so if this used the same interval as sendLocation's own unresponsive-friend
 * retry throttle, the keepalive would win that race on every single cycle - resetting lastSentTs
 * moments before sendLocation's check runs, so the throttled retry looks "not due yet" forever and
 * a real Location never gets through to a friend who's merely unresponsive (not actually stalled).
 * This must stay well outside sendLocation's normal retry cadence so a functioning heartbeat
 * trigger always gets several clean chances before the backstop ever engages.
 */
const val AUTOMATED_KEEPALIVE_BACKSTOP_SECONDS = 3 * UNRESPONSIVE_SEND_INTERVAL_SECONDS

/** A removed friend's undelivered messages are retried this long - the server's own retention. */
const val ORPHANED_OUTBOX_RETENTION_MILLIS = MAILBOX_RETENTION_SECONDS * 1000

/** Backoff for a removed friend's undelivered messages after a failed round: doubles from 1 min to 6 h. */
private const val ORPHAN_RETRY_BASE_MILLIS = 60_000L

// Consecutive failures retried at once, so a brief outage costs nothing once back online.
private const val ORPHAN_RETRY_FREE_FAILURES = 3
private const val ORPHAN_RETRY_MAX_MILLIS = 6 * 3600_000L

/**
 * Orchestrates the end-to-end encrypted location sharing protocol.
 * Unifies polling, decryption, ratchet rotation, and sending for all platforms.
 */
open class LocationClient(
    baseUrl: String,
    private val store: E2eeManager,
    val mailbox: MailboxClient = KtorMailboxClient,
    var enableAutomatedKeepalives: Boolean = true,
) {
    /** Secondary constructor for Swift/native compatibility. */
    constructor(baseUrl: String, store: E2eeManager) : this(baseUrl, store, KtorMailboxClient)

    private val service = MailboxService(baseUrl, mailbox)

    // Shared by sendLocation() and sendRecoveryKeepalives() - a friend is eligible for routine
    // outbound traffic unless individually paused, stale, or never
    // having answered our scan of their invite. Stops ignore staleness: a friend we
    // paused can still come back (within MAILBOX_RETENTION_SECONDS) and read our earlier
    // Locations, so they must find the stop after them too. Past that retention (see
    // [pastRetention]) the session can't recover and our earlier frames have expired, so a stop
    // would be a write for nothing.
    private fun isActiveFriend(
        friend: FriendEntry,
        pausedFriendIds: Set<String>,
    ): Boolean = friend.id !in pausedFriendIds && !friend.isStale && !friend.inviteUnanswered

    // Sending fresh GPS fixes every 30s is wasted radio/battery/server-write cost if this
    // friend's client isn't alive to read them - automated keepalives (§5.3) mean any live
    // client sends us *something* at least every UNRESPONSIVE_THRESHOLD_SECONDS regardless of
    // their own sharing state, so silence beyond that is a reasonable proxy for "not currently
    // reading." Throttle to UNRESPONSIVE_SEND_INTERVAL_SECONDS instead of stopping entirely -
    // self-heals the moment they send anything (lastRecvTs updates, next call sees it fresh, no
    // separate recovery/cooldown logic needed). Shared by sendLocation()'s activeFriends filter
    // and sendRecoveryKeepalives() so the two throttle cadences can't drift apart.
    private fun isSendDueForUnresponsiveFriend(
        friend: FriendEntry,
        now: Long,
    ): Boolean {
        val unresponsive = now - friend.lastRecvTs >= UNRESPONSIVE_THRESHOLD_SECONDS
        return !unresponsive || now - friend.lastSentTs >= UNRESPONSIVE_SEND_INTERVAL_SECONDS
    }

    private val friendMutexes = mutableMapOf<String, Mutex>()

    // Guarded by mutexLock.
    private val silentDropRetries = mutableMapOf<String, Int>()
    private val mutexLock = Mutex()

    private suspend fun getFriendMutex(id: String): Mutex {
        mutexLock.withLock {
            return friendMutexes.getOrPut(id) { Mutex() }
        }
    }

    // Sharing-state order (§5.7.2). The receiver takes "sharing" or "stopped" from the order of
    // our Locations and stops and, within one batch, from their ts (the later wins, a Location
    // winning a tie). So per friend we never send a Location that was decided on before a stop
    // after that stop, and date each message after the ones before it (see locationTs and stopTs).
    // stopsIssued counts stops; lastStopIssued is its value at each friend's latest stop, and
    // lastStopIssuedToAll at the latest stop to everyone. owedStops holds the friends a stop was
    // issued to that isn't queued yet (see retryOwedStopLocked), and stopsInFlight how many stop
    // calls to each are still running. All of it, and sharingTsByFriend, changes under
    // sharingOrderMutex; stopsIssued is also read without it, by sharingStamp().
    private val sharingOrderMutex = Mutex()

    @kotlin.concurrent.Volatile
    private var stopsIssued = 0L
    private val lastStopIssued = mutableMapOf<String, Long>()
    private var lastStopIssuedToAll = 0L
    private val owedStops = mutableSetOf<String>()

    // owedStops is mirrored in the store so a restart keeps the debt; loaded on first use.
    private var owedStopsLoaded = false
    private val stopsInFlight = mutableMapOf<String, Int>()

    private class SharingTs(var location: Long, var stop: Long)

    private val sharingTsByFriend = mutableMapOf<String, SharingTs>()

    // Friends whose latest sharing message from us, as queued, is a Location. A quiet friend's
    // throttle counts our stop as a recent send, so for anyone else the next Location skips it:
    // otherwise the one that resumes sharing would wait out the interval while they show us as
    // stopped. In memory, so after a restart each friend's first Location skips it once: at most
    // one extra post per quiet friend per process start.
    private val locationIsLatest = mutableSetOf<String>()

    /**
     * Take this BEFORE reading the sharing and pause state that decides a Location send, and pass
     * it to [sendLocation] or [sendLocationToFriend] (it is required there, so no caller can skip
     * it; one that reads no such state takes it right before the call). A stop issued to a friend
     * after the stamp means that read may predate the pause, so the Location is not sent to that
     * friend: it would follow the stop and undo it. Callers flip the pause state before calling
     * the stop functions, so a read that comes after the stamp of such a stop already sees the
     * pause.
     *
     * A stop is recorded before it is encrypted and queued. If that then fails or is cancelled, the
     * Locations it drops were still decided before the pause, so dropping them stays right, and
     * the stop is still owed: [poll] and [syncNow] queue it while we still aren't sharing with
     * that friend. Owed stops are persisted, so one survives the app being killed first.
     */
    fun sharingStamp(): Long = stopsIssued

    /**
     * [friendId] null: a stop to every friend, including one paired while it goes out. Such a
     * friend has had no Location from us, so it shows no pin, and gets none until a send whose
     * stamp is taken after this stop finds sharing on. The stop is owed to [owedTo] from here, in
     * the same step, so cancelling the caller later can't lose it, and in flight to them until the
     * caller's [endStopAttempt].
     */
    private suspend fun issueStop(
        friendId: String?,
        owedTo: Collection<String>,
    ) = sharingOrderMutex.withLock {
        stopsIssued++
        if (friendId == null) lastStopIssuedToAll = stopsIssued else lastStopIssued[friendId] = stopsIssued
        for (id in owedTo) owedAddLocked(id)
        for (id in owedTo) stopsInFlight[id] = (stopsInFlight[id] ?: 0) + 1
    }

    // However the stop call ends: from here on, a stop still owed to them is the retry's to send.
    private suspend fun endStopAttempt(friendIds: Collection<String>) =
        withContext(NonCancellable) {
            sharingOrderMutex.withLock {
                for (id in friendIds) {
                    val n = (stopsInFlight[id] ?: 1) - 1
                    if (n > 0) stopsInFlight[id] = n else stopsInFlight.remove(id)
                }
            }
        }

    // Once a stop to them is queued, nothing is owed: every stop is queued under the friend's
    // mutex, so a later stop not yet queued was issued before this one was, and this one says the
    // same, after every Location before it.
    private suspend fun stopQueued(friendId: String) =
        sharingOrderMutex.withLock {
            owedRemoveLocked(friendId)
            locationIsLatest.remove(friendId)
        }

    // Under sharingOrderMutex. The store write is best effort: memory stays authoritative for this
    // run, and a failed write only costs the restart guarantee.
    private suspend fun loadOwedLocked() {
        if (owedStopsLoaded) return
        try {
            owedStops.addAll(store.listOwedStops())
            owedStopsLoaded = true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.addDiagnosticEvent("load owed stops: ${e.message}", coalesceKey = "owed stops")
        }
    }

    private suspend fun owedAddLocked(friendId: String) {
        owedStops.add(friendId)
        persistOwed { store.addOwedStop(friendId) }
    }

    private suspend fun owedRemoveLocked(friendId: String) {
        loadOwedLocked()
        // If the load failed, memory doesn't know what the row holds: delete it anyway, or a stale
        // stop would be sent after a restart to a friend we are sharing with. (Once loaded, memory
        // is authoritative and a delete for an absent id is skipped.)
        if (owedStops.remove(friendId) || !owedStopsLoaded) persistOwed { store.removeOwedStop(friendId) }
    }

    private suspend fun owedContainsLocked(friendId: String): Boolean {
        loadOwedLocked()
        return friendId in owedStops
    }

    private suspend fun persistOwed(write: suspend () -> Unit) {
        try {
            withContext(NonCancellable) { write() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.addDiagnosticEvent("persist owed stop: ${e.message}", coalesceKey = "owed stops")
        }
    }

    // Silent for the server's whole retention: what we sent has expired and the session can't be
    // picked up again without a re-pair, so a stop or farewell would never be read. Judged from a
    // poll that has run and come back empty (as for FriendEntry.mayNeedRepair), not the wall clock:
    // a device that sat in a drawer looks silent for as long as it was off, until it has looked.
    private fun pastRetention(friend: FriendEntry): Boolean =
        friend.lastRecvTs != Long.MAX_VALUE && friend.isCaughtUp &&
            friend.lastPollTs - friend.lastRecvTs >= MAILBOX_RETENTION_SECONDS

    // Once a Location with [stamp] is queued: one decided on after every stop to them means
    // sharing is on again, so nothing is owed. One decided on before a stop (it passed its check,
    // then waited while that stop was issued) pays nothing: the stop may still fail.
    private suspend fun locationQueued(
        friendId: String,
        stamp: Long,
    ) = sharingOrderMutex.withLock {
        if (!stopIssuedSinceLocked(friendId, stamp)) {
            owedRemoveLocked(friendId)
            locationIsLatest.add(friendId)
        }
    }

    internal suspend fun isStopOwed(friendId: String): Boolean = sharingOrderMutex.withLock { owedContainsLocked(friendId) }

    // Under the friend's mutex (so one friend's calls don't interleave). A stop is dated after
    // every Location sent to this friend before it, and a Location no earlier than every stop
    // before it, so whichever we sent last wins at the receiver, even in one second or after our
    // clock steps back. Keepalives don't count, and a Location only moves later for a stop, so a
    // clock that ran ahead and was corrected dates Locations right again at once. Kept in memory
    // and set up once per friend, under the ordering lock, from lastSentTs (no earlier than the
    // last message's ts when it was a Location or stop, E2eeManager.encryptToOutbox), which stands
    // in after a restart.

    /** The ts for a Location to [friendId], or null if a stop to them was issued after [stamp]. */
    private suspend fun locationTs(
        friendId: String,
        stamp: Long,
    ): Long? {
        val now = currentTimeSeconds()
        return sharingOrderMutex.withLock {
            if (stopIssuedSinceLocked(friendId, stamp)) return@withLock null
            val last = sharingTsLocked(friendId)
            maxOf(now, last.stop).also { last.location = maxOf(last.location, it) }
        }
    }

    private suspend fun stopTs(friendId: String): Long {
        val now = currentTimeSeconds()
        return sharingOrderMutex.withLock {
            val last = sharingTsLocked(friendId)
            maxOf(now, last.location + 1).also { last.stop = maxOf(last.stop, it) }
        }
    }

    // The stop in force for a Keepalive to restate (§5.7.2): the ts of the latest stop queued to
    // them, persisted with it, or null if a Location was queued after it (sharing came back on
    // since the caller's pause check) or we never sent one. Not a new stop and not re-dated: the
    // stop's own ts is after every Location sent before it, and every Location decided since is
    // dated at or after it (locationTs), where a Location wins the tie, so a Keepalive queued on
    // either side of a resume can't override it. (The receiver's strict comparison is what makes
    // that hold; skipping it once a Location has been queued this run is just belt and braces.)
    // A stop queued before StopsInForce existed isn't restated: its row was never written.
    private suspend fun restatedStopTs(friendId: String): Long? {
        if (sharingOrderMutex.withLock { friendId in locationIsLatest }) return null
        return store.getStopInForce(friendId)
    }

    // Holding sharingOrderMutex.
    private fun stopIssuedSinceLocked(
        friendId: String,
        stamp: Long,
    ): Boolean = maxOf(lastStopIssued[friendId] ?: 0L, lastStopIssuedToAll) > stamp

    // Holding sharingOrderMutex.
    private suspend fun sharingTsLocked(friendId: String): SharingTs =
        sharingTsByFriend[friendId] ?: run {
            val seed = store.getFriend(friendId)?.lastSentTs ?: Long.MIN_VALUE
            SharingTs(seed, seed).also { sharingTsByFriend[friendId] = it }
        }

    // Stands in for the error of a friend pollAll skipped, so its outbox is still flushed.
    private object PollSkipped : Exception("poll skipped: already in flight")

    private val inFlightPolls = mutableSetOf<String>()
    private val inFlightMutex = Mutex()

    private var lastCleanupTime = 0L

    /**
     * Poll all friends and all pending invites.
     */
    @Throws(Exception::class)
    suspend fun poll(
        isForeground: Boolean = true,
        pausedFriendIds: Set<String> = emptySet(),
        sharingEnabled: Boolean = true,
    ): List<UserLocation> = newestPerUser(pollAll(isForeground, pausedFriendIds, sharingEnabled))

    // Every decrypted Location in delivery order; poll() reduces it to the newest per user.
    internal suspend fun pollAll(
        isForeground: Boolean = true,
        pausedFriendIds: Set<String> = emptySet(),
        sharingEnabled: Boolean = true,
    ): List<UserLocation> =
        coroutineScope {
            // Friends' outboxes are flushed by pollFriend (after its poll, so what the poll queued
            // goes out too, and it logs a failure); only the orphans are drained up front.
            try {
                processOrphanedOutboxes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Ignore
            }

            val now = currentTimeSeconds()
            // The one place expired invites are cleaned up, for every platform: at most hourly, a
            // failure retried in an hour like a success, and never able to starve the poll below.
            // Check-and-set under the lock so overlapping polls don't both clean up.
            val cleanupDue =
                mutexLock.withLock {
                    (now - lastCleanupTime > 3600).also { if (it) lastCleanupTime = now }
                }
            if (cleanupDue) {
                try {
                    store.cleanupExpiredInvites()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    store.addDiagnosticEvent("cleanupExpiredInvites failed: ${e.message}", coalesceKey = "cleanupExpiredInvites")
                }
                try {
                    store.pruneKeptFrames()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    store.addDiagnosticEvent("pruneKeptFrames failed: ${e.message}", coalesceKey = "pruneKeptFrames")
                }
            }

            val friends =
                try {
                    store.listFriends()
                } catch (e: Exception) {
                    store.addDiagnosticEvent("listFriends() failed, skipping poll cycle: ${e.message}")
                    emptyList()
                }

            val deferreds =
                friends.map { friend ->
                    async {
                        try {
                            val mutex = getFriendMutex(friend.id)
                            mutex.withLock {
                                val alreadyPolling =
                                    inFlightMutex.withLock {
                                        if (inFlightPolls.contains(friend.id)) {
                                            true
                                        } else {
                                            inFlightPolls.add(friend.id)
                                            false
                                        }
                                    }
                                if (alreadyPolling) return@async Pair(emptyList<UserLocation>(), PollSkipped)

                                try {
                                    // "Paused" for pollFriend's purposes means "sendLocation isn't
                                    // sending this friend anything" - true if they're individually
                                    // paused, or if location sharing is off entirely.
                                    val isPaused = !sharingEnabled || friend.id in pausedFriendIds
                                    if (isPaused) retryOwedStopLocked(friend.id)
                                    val updates = pollFriend(friend.id, isPaused)
                                    Pair(updates, null)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Pair(emptyList<UserLocation>(), e)
                                } finally {
                                    inFlightMutex.withLock {
                                        inFlightPolls.remove(friend.id)
                                    }
                                }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Pair(emptyList<UserLocation>(), e)
                        }
                    }
                }

            val results = deferreds.awaitAll()
            val allUpdates = mutableListOf<UserLocation>()

            val failed = mutableListOf<FriendEntry>()
            results.forEachIndexed { i, (updates, error) ->
                allUpdates.addAll(updates)
                if (error != null) failed.add(friends[i])
            }

            // pollFriend flushed every friend whose poll ran to the end; one that failed outright or
            // was skipped (already polling) never got there, so its outbox still goes out, as do
            // any orphans.
            try {
                forEachFriendParallel(failed) { friend -> processOutbox(friend.id) }
                processOrphanedOutboxes()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Ignore
            }

            try {
                refreshKeptFrames()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.addDiagnosticEvent("refreshKeptFrames failed: ${e.message}", coalesceKey = "refreshKeptFrames")
            }

            allUpdates
        }

    private val keptFramesMutex = Mutex()

    /**
     * Re-PUTs every kept frame (§5.4.6) whose last PUT reported a different store generation from
     * the latest successful response (§10.2 item 4): the store may have lost it since. A frame
     * the store kept is a dedup no-op; one it lost is queued again, so the peer can still follow
     * the token rotation (or the pairing, or the farewell) it carries. Order doesn't matter, though
     * frames go in the order kept: nothing is posted to a kept frame's token after it, and a
     * removed friend's farewell (its second kept frame) sits on the token its kept transition
     * frame announces, which the peer reaches only through that frame.
     *
     * A frame whose re-PUT fails keeps its old generation, so the next poll retries it. A server
     * error (a full or rate-limited mailbox) skips just that frame; a network failure ends the
     * round, since the rest would fail the same way. Rounds don't overlap. A round works from a
     * snapshot, so it may re-PUT a frame released meanwhile: harmless, as a re-PUT of any kept
     * frame is (a dedup no-op, a copy on a token the peer no longer polls, or a replay it acks).
     */
    internal suspend fun refreshKeptFrames() {
        val current = service.lastGeneration ?: return
        if (!keptFramesMutex.tryLock()) return
        try {
            val now = currentTimeMillis()
            for (kept in store.getDeliveredKeptFrames(excludingGeneration = current)) {
                // Past its lifetime (pruned hourly): re-PUTting it would outlive the server's retention.
                val isInit = kept.message.payload is KeyExchangeInitPayload
                val lifetime = if (isInit) KEPT_INIT_LIFETIME_MILLIS else MAILBOX_RETENTION_SECONDS * 1000
                if (now - kept.message.createdAt > lifetime) continue
                val generation =
                    try {
                        service.post(kept.message.token, kept.message.payload)
                    } catch (e: ServerException) {
                        store.addDiagnosticEvent(
                            "refreshKeptFrames: re-PUT rejected (${e.statusCode})",
                            coalesceKey = "refreshKeptFrames rejected",
                        )
                        continue
                    }
                store.setKeptFrameGeneration(kept.friendId, kept.message.msgId, generation)
            }
        } finally {
            keptFramesMutex.unlock()
        }
    }

    // Under the friend's mutex. Queues a stop that was owed but never queued (the store failed, or
    // it was cancelled first). The caller has checked we still aren't sharing with them; if we are
    // again, a Location clears the debt instead. Not a new stop, so it drops no Locations: the
    // original stop already dropped those decided before it.
    // A stop call still running for them will queue it itself, so it isn't sent twice.
    private suspend fun retryOwedStopLocked(friendId: String) {
        if (!sharingOrderMutex.withLock { owedContainsLocked(friendId) && friendId !in stopsInFlight }) return
        val friend = store.getFriend(friendId)
        if (friend == null || pastRetention(friend)) {
            // Removed, or gone silent past retention: nothing the stop could reach.
            sharingOrderMutex.withLock { owedRemoveLocked(friendId) }
            return
        }
        try {
            sendMessageToFriendInternal(
                friendId,
                MessagePlaintext.StoppedSharing(ts = stopTs(friendId)),
                requireDrainedOutboxFirst = false,
                onQueued = { stopQueued(friendId) },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Either the stop wasn't queued (still owed) or it was and delivery failed (the outbox
            // retries it).
            store.addDiagnosticEvent("retry owed stop($friendId): ${e.message}", coalesceKey = "retry owed stop")
        }
    }

    @Throws(Exception::class)
    suspend fun pollPendingInvites(): List<PendingInviteResult> =
        coroutineScope {
            val pending = store.listPendingInvites()
            pending.map { invite ->
                async {
                    try {
                        val discoveryHex = invite.qrPayload.discoveryToken().toHex()
                        val messages = service.poll(discoveryHex)
                        val inits = messages.filterIsInstance<KeyExchangeInitPayload>()
                        val last = inits.lastOrNull()
                        if (last != null) {
                            val decryptedName =
                                store.decryptSuggestedName(
                                    aliceEkPub = invite.qrPayload.ekPub,
                                    bobEkPub = last.ekPub,
                                    encryptedName = last.encryptedName,
                                )
                            if (decryptedName == null) {
                                store.addDiagnosticEvent("Failed to decrypt suggested_name for invite from discovery=$discoveryHex")
                                PendingInviteResult(
                                    payload = last,
                                    inviteEkPub = invite.qrPayload.ekPub,
                                    multipleScansDetected = inits.size > 1,
                                    pairingError = "Handshake failed: Cryptographic verification error.",
                                )
                            } else {
                                // Return a copy of the payload with the transient suggestedName field populated for UI consumption.
                                // Alice will use this to pre-fill her naming dialog.
                                val populatedPayload = last.copy(suggestedName = decryptedName)
                                PendingInviteResult(
                                    payload = populatedPayload,
                                    inviteEkPub = invite.qrPayload.ekPub,
                                    multipleScansDetected = inits.size > 1,
                                )
                            }
                        } else {
                            null
                        }
                    } catch (e: Exception) {
                        null
                    }
                }
            }.awaitAll().filterNotNull()
        }

    @Throws(Exception::class)
    suspend fun postKeyExchangeInit(
        friendId: String,
        qr: QrPayload,
        initPayload: KeyExchangeInitPayload,
    ) {
        val discoveryHex = qr.discoveryToken().toHex()
        val generation = service.post(discoveryHex, initPayload)

        // WAL: Cleanup the outbox for the newly created friendship (its kept copy stays, §5.4.6)
        store.removeFromOutbox(friendId, initPayload.msgId, generation)
    }

    internal suspend fun pollFriend(
        friendId: String,
        isPaused: Boolean = false,
    ): List<UserLocation> =
        coroutineScope {
            val resultLocations = mutableListOf<UserLocation>()

            var totalMessagesProcessed = 0
            var tokenFollows = 0
            var stopPolling = false
            var caughtUp = false

            while (!stopPolling && totalMessagesProcessed < MAX_MESSAGES_PER_POLL) {
                val friend = store.getFriend(friendId) ?: break
                val currentToken = friend.session.recvToken.toHex()

                val pollStartMs = currentTimeMillis()

                fun recordPollFailure(e: Throwable) {
                    val elapsedMs = currentTimeMillis() - pollStartMs
                    store.addDiagnosticEvent(
                        "poll($friendId) failed on $currentToken after ${elapsedMs}ms: ${e.message}",
                    )
                    stopPolling = true
                }

                val messages =
                    try {
                        service.poll(currentToken)
                    } catch (e: CancellationException) {
                        // A genuine outer shutdown signal - must propagate. (A request timeout
                        // arrives as MailboxTimeoutException, an ordinary failure below.)
                        throw e
                    } catch (e: Exception) {
                        recordPollFailure(e)
                        continue
                    }

                if (messages.isEmpty()) {
                    stopPolling = true
                    caughtUp = true
                    continue
                }

                try {
                    val result = store.processBatch(friendId, currentToken, messages)
                    if (result == null) {
                        store.addDiagnosticEvent("processBatch($friendId) rejected ${messages.size} message(s) on $currentToken")
                        stopPolling = true
                        continue
                    }

                    var idsToAck = result.processedIds
                    if (idsToAck.isEmpty()) {
                        val retryKey = "$friendId:$currentToken"
                        // Guarded: pollFriend runs for several friends in parallel.
                        val currentRetries =
                            mutexLock.withLock {
                                val n = (silentDropRetries[retryKey] ?: 0) + 1
                                silentDropRetries[retryKey] = n
                                n
                            }

                        if (currentRetries >= MAX_SILENT_DROP_RETRIES) {
                            store.addDiagnosticEvent("force-ACK $friendId after $currentRetries silent drops on $currentToken")
                            idsToAck = messages.map { it.msgId }
                            mutexLock.withLock { silentDropRetries.remove(retryKey) }
                        }
                        // If we couldn't process any messages and it's not a force-ACK, stop to avoid looping.
                        if (idsToAck.isEmpty()) {
                            stopPolling = true
                        }
                    } else {
                        mutexLock.withLock { silentDropRetries.remove("$friendId:$currentToken") }
                    }

                    var acked = false
                    if (idsToAck.isNotEmpty()) {
                        try {
                            service.ackIds(currentToken, idsToAck)
                            acked = true
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            // Ignore: an unacked message is redelivered and deduped.
                        }
                    }

                    resultLocations.addAll(
                        result.decryptedLocations.map { loc ->
                            UserLocation(
                                userId = friendId,
                                lat = loc.lat,
                                lng = loc.lng,
                                timestamp = loc.ts,
                            )
                        },
                    )

                    totalMessagesProcessed += messages.size

                    // The tail: a short page, all of it processed and acked, and the token didn't
                    // rotate. The server had nothing more when it answered, so the confirming empty
                    // GET would only repeat that (anything posted since is the next poll's).
                    if (result.retiredToken == null && acked && messages.size < MAILBOX_PAGE_LIMIT &&
                        idsToAck.size == messages.size && result.processedIds.size == messages.size
                    ) {
                        stopPolling = true
                        caughtUp = true
                    }

                    // The receive token rotated (RetireToken): the next iteration polls the new one.
                    if (result.retiredToken != null) {
                        tokenFollows++
                        if (tokenFollows >= MAX_TOKEN_FOLLOWS_PER_POLL) {
                            stopPolling = true
                        }
                    }
                } catch (e: Exception) {
                    store.addDiagnosticEvent("pollFriend($friendId) failed processing batch on $currentToken: ${e.message}")
                    stopPolling = true
                }
            }

            try {
                store.updatePollState(friendId, currentTimeSeconds(), caughtUp)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.addDiagnosticEvent("pollFriend($friendId) failed to update poll state: ${e.message}")
            }

            // Recovery: process any pending outbox messages for this friend. A message stuck
            // here blocks encryptAndAdvance() (see sendMessageToFriendInternal) indefinitely -
            // sendToken freezes while lastPollTs/lastRecvTs keep advancing normally via the
            // unrelated incoming path above, so this failure must be logged, not swallowed
            // silently: without it, a stuck outbox looks identical to a healthy friend in every
            // diagnostic except recvTok/sendTok visibly diverging, and the previous behavior gave
            // no signal at all that something needed a restart to unstick.
            try {
                processOutbox(friendId)
            } catch (e: Exception) {
                store.addDiagnosticEvent(
                    "pollFriend($friendId): outbox recovery flush failed: ${e.message}",
                    coalesceKey = "pollFriend($friendId): outbox recovery flush failed",
                )
            }

            val friendAfter = store.getFriend(friendId)
            if (friendAfter != null) {
                val now = currentTimeSeconds()

                // Automated Keepalive Rule: two cases, on two different clocks off the same
                // lastSentTs field.
                //  - Paused/not-sharing: sendLocation() never sends this friend anything, so this
                //    is the sole source of their traffic. Paced to UNRESPONSIVE_SEND_INTERVAL_SECONDS
                //    (same cadence as sendLocation's own unresponsive-friend retry) so a passive
                //    observer of send timing can't distinguish "sharing paused/off" from "sharing
                //    but friend unresponsive" (§7.4/line 114 of the protocol spec - both
                //    deliberately bucketed together to avoid a traffic-analysis leak). Also what
                //    lets a one-way listener (who only receives, never sends back) still keep
                //    hearing from us, so we don't go stale to them after INACTIVITY_PAUSE_SECONDS.
                //  - Actively sharing: sendLocation() is normally the sole source of this friend's
                //    traffic, so the keepalive must stay out of its way entirely under normal
                //    operation - it only exists as a backstop for when the platform-side trigger
                //    that's supposed to call sendLocation() on a heartbeat cadence stalls or is
                //    delayed for multiple cycles (e.g. a stuck background wake source leaving a
                //    stationary device silent for hours - see the "here since" background-
                //    triggering investigation). This MUST use a materially longer threshold
                //    (AUTOMATED_KEEPALIVE_BACKSTOP_SECONDS) than sendLocation's own retry interval:
                //    doPoll() (which runs pollFriend) always precedes the heartbeat's
                //    sendLocation() call within the same service wake cycle, so if both used the
                //    same threshold, this keepalive would win that race on every single cycle -
                //    resetting lastSentTs moments before sendLocation's own throttle check runs,
                //    permanently starving a merely-unresponsive (not actually stalled) friend of
                //    real Location updates in favor of empty Keepalives, forever.
                val weAreSilent = now - friendAfter.lastSentTs >= UNRESPONSIVE_SEND_INTERVAL_SECONDS
                val heartbeatTriggerStalled = now - friendAfter.lastSentTs >= AUTOMATED_KEEPALIVE_BACKSTOP_SECONDS

                val stale = friendAfter.isStale
                val regularDue = !stale && (if (isPaused) weAreSilent else heartbeatTriggerStalled)
                // Parting keepalive: a friend we've paused gets one frame dated after the pause, so
                // two friends both away across it don't each find nothing and never send again
                // (spec §13 item 4, docs/long-absence-recovery.md).
                // Not past retention: by then the session can't recover, and a dead friendship
                // (e.g. every already-stale friend on upgrade) would get a write for nothing.
                val owedPartingKeepalive =
                    stale && friendAfter.lastSentTs < friendAfter.lastRecvTs + FriendEntry.INACTIVITY_PAUSE_SECONDS &&
                        now - friendAfter.lastRecvTs < MAILBOX_RETENTION_SECONDS

                // Check outbox to avoid redundant keepalives.
                val dueForAutomatedKeepalive =
                    enableAutomatedKeepalives &&
                        (regularDue || owedPartingKeepalive) &&
                        friendAfter.isConfirmed &&
                        store.getOutbox(friendId).isEmpty()

                if (dueForAutomatedKeepalive) {
                    try {
                        // Not sharing with them: restate the stop in force, so a lost
                        // StoppedSharing doesn't leave our last pin showing (§5.7.2).
                        val stopped = if (isPaused) restatedStopTs(friendId) else null
                        sendMessageToFriendInternal(friendId, MessagePlaintext.Keepalive(stopped = stopped))
                    } catch (e: Exception) {
                        // Ignore
                    }
                }
            }

            resultLocations
        }

    // Runs [block] for each friend in parallel, holding that friend's mutex, swallowing
    // per-friend failures (but not cancellation) so one friend's error can't block the rest.
    // Shared by syncNow(), processOutboxes(), sendStoppedSharing(), and sendRecoveryKeepalives().
    private suspend fun forEachFriendParallel(
        friends: List<FriendEntry>,
        block: suspend (FriendEntry) -> Unit,
    ) {
        coroutineScope {
            friends.map { friend ->
                async {
                    try {
                        val mutex = getFriendMutex(friend.id)
                        mutex.withLock { block(friend) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // ignore per-friend failures
                    }
                }
            }.awaitAll()
        }
    }

    @Throws(Exception::class)
    suspend fun syncNow(
        pausedFriendIds: Set<String> = emptySet(),
        sharingEnabled: Boolean = true,
    ) {
        forEachFriendParallel(store.listFriends()) { friend ->
            val isPaused = !sharingEnabled || friend.id in pausedFriendIds
            // First: it queues behind a stuck outbox, which processOutbox may throw on.
            if (isPaused) retryOwedStopLocked(friend.id)
            processOutbox(friend.id)
            pollFriend(friend.id, isPaused)
        }
    }

    @Throws(Exception::class)
    suspend fun processOutboxes() {
        runCatching { store.listFriends() }.onSuccess { friends ->
            forEachFriendParallel(friends) { friend -> processOutbox(friend.id) }
        }
        runCatching { processOrphanedOutboxes() }.onFailure { if (it is CancellationException) throw it }
    }

    /**
     * Removes [friendId]. If we were still sharing with them, a StoppedSharing is queued first so
     * their app shows us as stopped rather than leaving our last pin to go stale; if we weren't,
     * the farewell restates the stop already sent (same ts), in case it was lost. Local only: the
     * friend's outbox outlives the friend (see [E2eeManager.deleteFriendKeepingOutbox]) and is
     * delivered by [processOrphanedOutboxes] (also run by every poll), which callers should kick
     * off once their UI has updated.
     */
    @Throws(Exception::class)
    open suspend fun removeFriend(
        friendId: String,
        pausedFriendIds: Set<String> = emptySet(),
        sharingEnabled: Boolean = true,
    ) {
        getFriendMutex(friendId).withLock {
            val friend = store.getFriend(friendId) ?: return
            val stopOwed = sharingOrderMutex.withLock { owedContainsLocked(friendId) }
            // Nothing follows the farewell, so it can safely be dated after everything before it:
            // the receiver lets a Location win a same-second tie (as for a resume right after a
            // pause), and a stuck Location from this second may arrive in the same batch.
            // Not sharing with them: the farewell restates the stop in force, with its own ts, so a
            // friend who got that stop sees nothing change (a removal looks like the pause before
            // it), and one whose copy was lost gets it (§5.7.2). None if we never sent a stop.
            val farewell =
                when {
                    pastRetention(friend) -> null
                    (sharingEnabled && friend.id !in pausedFriendIds) || stopOwed ->
                        MessagePlaintext.StoppedSharing(ts = maxOf(currentTimeSeconds(), friend.lastSentTs + 1))
                    else -> restatedStopTs(friendId)?.let { MessagePlaintext.StoppedSharing(ts = it) }
                }
            store.deleteFriendKeepingOutbox(friendId, farewell)
        }
        sharingOrderMutex.withLock {
            lastStopIssued.remove(friendId)
            owedRemoveLocked(friendId)
            sharingTsByFriend.remove(friendId)
            locationIsLatest.remove(friendId)
        }
        mutexLock.withLock {
            silentDropRetries.keys.removeAll { it.startsWith("$friendId:") }
            orphanedOutboxGeneration++
            orphanRetries.clear()
            orphanNextRetryAt = 0L
            mayHaveOrphanedOutbox = true
        }
    }

    // True at startup (a removal may have been left undelivered by a previous run), after a
    // removal, and until a drain finds nothing left - so routine polls skip the orphan queries.
    @kotlin.concurrent.Volatile
    private var mayHaveOrphanedOutbox = true

    // Bumped (under mutexLock) by each removal, so a drain already in progress - which a
    // concurrent caller's tryLock defers to - picks up a removal that landed after it started.
    @kotlin.concurrent.Volatile
    private var orphanedOutboxGeneration = 0L
    private val orphanedOutboxMutex = Mutex()

    // Failed orphan deliveries per friend (count, earliest next attempt in ms), in memory: a
    // rejected farewell would otherwise be re-posted by every poll until it expires (90 days).
    // After ORPHAN_RETRY_FREE_FAILURES failures it backs off exponentially from ORPHAN_RETRY_BASE_MILLIS to ORPHAN_RETRY_MAX_MILLIS. A
    // removal resets it (new work), as does a restart.
    private val orphanRetries = mutableMapOf<String, Pair<Int, Long>>()

    // Earliest next attempt (ms) among friends backing off, 0 if none. A backing-off friend leaves
    // mayHaveOrphanedOutbox false (so routine polls don't re-query the store for up to 6 h); the
    // drain runs again once this time passes.
    @kotlin.concurrent.Volatile
    private var orphanNextRetryAt = 0L

    /**
     * Delivers outbox rows left behind by removed friends, in order per friend (friends in
     * parallel), stopping a friend's queue at its first failure. Rows older than the server's
     * retention are dropped undelivered: the mailbox would have expired them anyway. One drain at
     * a time - concurrent ones could re-post a message the peer has already read and acked.
     */
    @Throws(Exception::class)
    suspend fun processOrphanedOutboxes() {
        val retryAt = orphanNextRetryAt
        val retryDue = retryAt != 0L && currentTimeMillis() >= retryAt
        if (!(mayHaveOrphanedOutbox || retryDue) || !orphanedOutboxMutex.tryLock()) return
        try {
            do {
                val generation = orphanedOutboxGeneration
                mayHaveOrphanedOutbox = false
                drainOrphanedOutboxesOnce()
            } while (orphanedOutboxGeneration != generation)
        } catch (e: Throwable) {
            mayHaveOrphanedOutbox = true
            throw e
        } finally {
            orphanedOutboxMutex.unlock()
        }
    }

    private suspend fun drainOrphanedOutboxesOnce() {
        val cutoff = currentTimeMillis() - ORPHANED_OUTBOX_RETENTION_MILLIS
        val byFriend = store.getOrphanedOutbox().groupBy({ it.first }, { it.second })
        mutexLock.withLock {
            orphanRetries.keys.retainAll(byFriend.keys)
            orphanNextRetryAt = 0L
        }
        coroutineScope {
            byFriend.map { (friendId, messages) ->
                async {
                    // Expire a friend's queue as a whole once its head is past retention: posting
                    // the rest after dropping the head could send them to a token the peer only
                    // learns from the head (a DH-ratchet transition).
                    if (messages.first().createdAt < cutoff) {
                        store.deleteOutboxByFriendId(friendId)
                        return@async
                    }
                    val retry = mutexLock.withLock { orphanRetries[friendId] }
                    if (retry != null && currentTimeMillis() < retry.second) {
                        // Still backing off: don't re-arm the flag, just remember when to look again.
                        mutexLock.withLock { noteOrphanRetryAt(retry.second) }
                        return@async
                    }
                    try {
                        deliverInOrder(friendId, messages)
                        mutexLock.withLock { orphanRetries.remove(friendId) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        mutexLock.withLock {
                            val failures = (orphanRetries[friendId]?.first ?: 0) + 1
                            val delay =
                                if (failures <= ORPHAN_RETRY_FREE_FAILURES) {
                                    0L
                                } else {
                                    val doublings = minOf(failures - ORPHAN_RETRY_FREE_FAILURES - 1, 20)
                                    minOf(ORPHAN_RETRY_BASE_MILLIS shl doublings, ORPHAN_RETRY_MAX_MILLIS)
                                }
                            orphanRetries[friendId] = failures to currentTimeMillis() + delay
                            if (delay == 0L) {
                                mayHaveOrphanedOutbox = true // a free retry: the next poll
                            } else {
                                noteOrphanRetryAt(currentTimeMillis() + delay)
                            }
                        }
                    }
                }
            }.awaitAll()
        }
    }

    // Caller holds mutexLock.
    private fun noteOrphanRetryAt(at: Long) {
        if (orphanNextRetryAt == 0L || at < orphanNextRetryAt) orphanNextRetryAt = at
    }

    /**
     * Delivers everything queued for [friendId], stopping (and letting the exception propagate)
     * on the first failure to preserve delivery order - a later message must never be delivered
     * before an earlier one that's still stuck. Deliberately doesn't catch here: callers that
     * only care about best-effort delivery (e.g. [processOutboxes]) catch around their own call
     * site instead, so a caller that DOES care whether delivery actually happened (e.g.
     * [sendMessageToFriendInternal], and transitively `LocationService.sendLocationIfNeeded`'s
     * retry/backoff and connection-status reporting) can see real failures instead of a silent
     * false success. See https://github.com/danmarg/where/issues/343.
     */
    private suspend fun processOutbox(friendId: String) {
        // A removed friend's queue belongs to processOrphanedOutboxes alone (a caller here may be
        // working from a friend list read before the removal); two senders could double-post.
        if (store.getFriend(friendId) == null) return
        deliverInOrder(friendId, store.getOutbox(friendId))
    }

    private suspend fun deliverInOrder(
        friendId: String,
        outbox: List<EncryptedOutboxMessage>,
    ) {
        for (outboxMsg in outbox) {
            val generation = service.post(outboxMsg.token, outboxMsg.payload)
            store.removeFromOutbox(friendId, outboxMsg.msgId, generation)
        }
    }

    // A friend whose outbox read fails is treated as not-stuck (falls through to the normal
    // throttle check) rather than the exception aborting sendLocation() for every friend - this
    // is per-friend I/O, so like the per-friend send path it must not take down the whole batch
    // over one friend's store error.
    private suspend fun isSendEligible(
        friend: FriendEntry,
        pausedFriendIds: Set<String>,
        now: Long,
    ): Boolean {
        if (!isActiveFriend(friend, pausedFriendIds)) return false
        // A message already stuck in this friend's outbox isn't "new" traffic to someone who
        // isn't reading - it's retrying delivery of something already committed
        // (encryptAndAdvance() already ran, ratchet already advanced). Always retry it at the
        // normal cadence; the throttle below only gates the DECISION to generate a fresh ping
        // for a quiet friend, not retries of one already generated. Without this, a single
        // failed send to an unresponsive friend - a very likely combination - would wait a full
        // UNRESPONSIVE_SEND_INTERVAL_SECONDS before even trying again, since lastSentTs is set
        // at generation time regardless of delivery success.
        val hasStuckOutbox = runCatching { store.getOutbox(friend.id) }.getOrNull()?.isNotEmpty() == true
        // And a friend whose latest queued message from us isn't a Location (a stop, or unknown
        // after a restart) gets the next one regardless, so a resume isn't held behind the stop.
        return hasStuckOutbox ||
            isSendDueForUnresponsiveFriend(friend, now) ||
            sharingOrderMutex.withLock { friend.id !in locationIsLatest }
    }

    @Throws(Exception::class)
    open suspend fun sendLocation(
        lat: Double,
        lng: Double,
        pausedFriendIds: Set<String> = emptySet(),
        stationary: Boolean = false,
        stamp: Long,
    ) {
        coroutineScope {
            val now = currentTimeSeconds()
            // Sequential: each friend's eligibility check is a local-DB read serialized behind
            // E2eeStore's single storeLock anyway, so fanning these out via async/awaitAll (like
            // the network send phase below) buys no real concurrency, just dispatch overhead.
            val active = store.listFriends().filter { isActiveFriend(it, pausedFriendIds) }
            val activeFriends = active.filter { isSendEligible(it, pausedFriendIds, now) }

            // Distinct from "no active friends" (paused/no friends yet - expected, not worth a
            // diagnostic event): every active friend was individually eligible for OUTBOUND
            // traffic but got filtered out by the unresponsive-friend throttle. sendLocation()
            // otherwise returns normally in this case (see below), which previously meant
            // LocationService.sendLocationIfNeeded logged "OK" and cleared its status for a send
            // that reached nobody - see #347.
            if (active.isNotEmpty() && activeFriends.isEmpty()) {
                store.addDiagnosticEvent(
                    "sendLocation: all ${active.size} active friend(s) throttled as unresponsive - nothing sent",
                    coalesceKey = "sendLocation: all",
                )
            }

            // Parallel send to all active friends to minimize radio wake time.
            // Exceptions are caught per-friend so one failure doesn't block updates to others.
            val deferreds =
                activeFriends.map { friend ->
                    async {
                        runCatching {
                            val mutex = getFriendMutex(friend.id)
                            mutex.withLock {
                                sendLocationLocked(friend.id, lat, lng, stationary, stamp)
                            }
                        }.onFailure { if (it is CancellationException) throw it }
                    }
                }

            val results = deferreds.awaitAll()
            val successCount = results.count { it.isSuccess }
            val failCount = results.count { it.isFailure }

            // If we failed to send to ANYONE but had at least one target, propagate the last error.
            if (successCount == 0 && failCount > 0) {
                throw results.first { it.isFailure }.exceptionOrNull()!!
            }
        }
    }

    @Throws(Exception::class)
    suspend fun sendLocationToFriend(
        friendId: String,
        lat: Double,
        lng: Double,
        stationary: Boolean = false,
        stamp: Long,
    ) {
        val mutex = getFriendMutex(friendId)
        mutex.withLock {
            sendLocationLocked(friendId, lat, lng, stationary, stamp)
        }
    }

    // Under the friend's mutex.
    private suspend fun sendLocationLocked(
        friendId: String,
        lat: Double,
        lng: Double,
        stationary: Boolean,
        stamp: Long,
    ) {
        val ts = locationTs(friendId, stamp)
        if (ts == null) {
            store.addDiagnosticEvent("sendLocation($friendId): sharing stopped since this send was decided; skipped")
            return
        }
        sendMessageToFriendInternal(
            friendId,
            MessagePlaintext.Location(lat = lat, lng = lng, acc = 0.0, ts = ts, stationary = stationary),
            onQueued = { locationQueued(friendId, stamp) },
        )
    }

    /**
     * Enqueue a StoppedSharing message to every non-paused friend, stale ones included (they may
     * still come back and read our earlier Locations) but not one silent past
     * [MAILBOX_RETENTION_SECONDS], whom no stop can reach.
     * This only writes to the WAL outbox; the existing processOutboxes loop handles delivery.
     * Keepalives continue afterwards so the peer's session doesn't go stale.
     */
    @Throws(Exception::class)
    open suspend fun sendStoppedSharing(pausedFriendIds: Set<String> = emptySet()) {
        // Listed and issued as one step, so a cancellation can't land between them: the stop is
        // issued (dropping Locations decided before it) and owed to each friend, or neither.
        val activeFriends =
            withContext(NonCancellable) {
                store.listFriends().filter { it.id !in pausedFriendIds && !pastRetention(it) }.also { friends ->
                    issueStop(null, owedTo = friends.map { it.id })
                }
            }
        try {
            forEachFriendParallel(activeFriends) { friend ->
                val payload = MessagePlaintext.StoppedSharing(ts = stopTs(friend.id))
                sendMessageToFriendInternal(friend.id, payload, requireDrainedOutboxFirst = false, onQueued = { stopQueued(friend.id) })
            }
        } finally {
            endStopAttempt(activeFriends.map { it.id })
        }
    }

    /**
     * Enqueue a StoppedSharing message to a single friend (used by the per-friend expiry watcher).
     * Same WAL-outbox semantics as [sendStoppedSharing]; Keepalives continue afterwards.
     */
    @Throws(Exception::class)
    open suspend fun sendStoppedSharingToFriend(friendId: String) {
        val friend = store.getFriend(friendId)
        val unreachable = friend != null && pastRetention(friend)
        // Still issued, for the ordering stamp (it drops Locations decided before it); nothing is
        // owed or sent to a friend no stop can reach.
        issueStop(friendId, owedTo = if (unreachable) emptyList() else listOf(friendId))
        if (unreachable) return
        try {
            getFriendMutex(friendId).withLock {
                try {
                    val payload = MessagePlaintext.StoppedSharing(ts = stopTs(friendId))
                    sendMessageToFriendInternal(friendId, payload, requireDrainedOutboxFirst = false, onQueued = { stopQueued(friendId) })
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Ignore
                }
            }
        } finally {
            endStopAttempt(listOf(friendId))
        }
    }

    @Throws(Exception::class)
    suspend fun sendKeepalive(friendId: String) {
        val mutex = getFriendMutex(friendId)
        mutex.withLock {
            sendMessageToFriendInternal(friendId, MessagePlaintext.Keepalive())
        }
    }

    /**
     * RECOVERY (§5.3): send a keepalive to every active (non-paused, non-stale) friend, e.g. when
     * we have no GPS fix but are still sharing. Uses the same unresponsive-friend throttle as
     * [sendLocation] so a silent friend doesn't get spammed every RECOVERY cycle, and skips
     * friends with a non-empty outbox - a pending Location/Keepalive already covers this cycle's
     * "let them know we're still there" duty, so generating a redundant Keepalive on top of it
     * would just be belt-and-suspenders traffic.
     */
    @Throws(Exception::class)
    suspend fun sendRecoveryKeepalives(pausedFriendIds: Set<String> = emptySet()) {
        val now = currentTimeSeconds()
        val activeFriends =
            store.listFriends().filter {
                isActiveFriend(it, pausedFriendIds) && isSendDueForUnresponsiveFriend(it, now)
            }
        forEachFriendParallel(activeFriends) { friend ->
            if (store.getOutbox(friend.id).isEmpty()) {
                sendMessageToFriendInternal(friend.id, MessagePlaintext.Keepalive())
            }
        }
    }

    private suspend fun sendMessageToFriendInternal(
        friendId: String,
        payload: MessagePlaintext,
        requireDrainedOutboxFirst: Boolean = true,
        onQueued: suspend () -> Unit = {},
    ) {
        // WAL Safety: by default (Location/Keepalive), a non-empty outbox blocks generating a new
        // message - without this, a stuck friend during an outage would accumulate a fresh
        // Location every send cycle instead of just retrying the one already queued.
        // requireDrainedOutboxFirst=false (StoppedSharing) queues it straight away instead, so a
        // terminal signal isn't dropped just because an older message is stuck (#369), and isn't
        // held up behind a drain either: the outbox is FIFO, so it still goes out after them.
        // Safe here specifically because StoppedSharing has no routine cadence to flood the outbox
        // with, and the receive side already takes the latest timestamp across duplicate/stale
        // StoppedSharing messages (see E2eeProtocol).
        if (requireDrainedOutboxFirst && store.getOutbox(friendId).isNotEmpty()) {
            processOutbox(friendId)
        }

        // One step: a cancellation landing after the write commits mustn't skip onQueued.
        withContext(NonCancellable) {
            store.encryptAndAdvance(friendId, payload)
            onQueued()
        }

        // We trigger sequential outbox processing for this friend.
        // This ensures messages are sent in order (0, 1, 2...) even if multiple calls happen rapidly.
        processOutbox(friendId)
    }
}
