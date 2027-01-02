package net.af0.where.e2ee

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/** Platform-specific Unicode normalization (NFKC) for homograph protection. */
internal expect fun normalizeName(name: String): String

internal fun canonicalId(
    aliceFp: Fingerprint,
    bobFp: Fingerprint,
): String {
    val a = aliceFp.toHex()
    val b = bobFp.toHex()
    return if (a < b) "$a:$b" else "$b:$a"
}

/**
 * Storage interface for persistent E2EE state.
 * Actual implementations will wrap SharedPreferences/UserDefaults.
 */
interface RawKeyValueStorage {
    fun getString(key: String): String?

    @Throws(Exception::class)
    fun putString(
        key: String,
        value: String,
    )
}

/**
 * Friend entry containing their session state.
 */
data class FriendEntry(
    val name: String,
    val session: SessionState,
    val isInitiator: Boolean = false,
    val lastLat: Double? = null,
    val lastLng: Double? = null,
    val lastTs: Long? = null,
    val lastRecvTs: Long = currentTimeSeconds(),
    val isConfirmed: Boolean = false,
    val lastSentTs: Long = 0L,
    val lastPollTs: Long = 0L,
    val version: Int = 0,
    val isCaughtUp: Boolean = false,
    /** Epoch-seconds the peer first reported `stationary=true` in the current run. Null when moving. */
    val stationarySinceTs: Long? = null,
    /** Epoch-seconds the peer sent StoppedSharing. Null when sharing or after they resume. */
    val stoppedAtTs: Long? = null,
    /**
     * Epoch-seconds *we* last received a Location from this friend (our clock, not the sender's
     * [lastTs]). Null for friends stored before it was recorded; see [lastSeenSeconds].
     */
    val lastLocationRecvTs: Long? = null,
) {
    companion object {
        /**
         * After this long without a frame from a friend we stop sending to them ([isStale]) until
         * they send again. Unrelated to how long the session survives: that's the server's
         * [MAILBOX_RETENTION_SECONDS].
         */
        const val INACTIVITY_PAUSE_SECONDS = 7 * 24 * 3600L

        /**
         * [mayNeedRepair] shows this long before [MAILBOX_RETENTION_SECONDS] runs out: our
         * transition frame to a silent friend (spec §5.4.1) usually goes out within minutes of our
         * last receipt from them and expires a retention later, so the warning has to come first.
         * Covers that delay and clock skew.
         */
        const val REPAIR_WARNING_MARGIN_SECONDS = 2 * 24 * 3600L
    }

    /**
     * "Last seen" for display: when we received their last Location, falling back to the sender's
     * GPS time ([lastTs]) for entries stored before [lastLocationRecvTs] existed.
     */
    val lastSeenSeconds: Long? get() = lastLocationRecvTs ?: lastTs

    /**
     * Nothing received from this friend for [INACTIVITY_PAUSE_SECONDS]: we stop sending to them
     * (still polling) until they send again. Clears by itself when a frame arrives.
     */
    val isStale: Boolean
        get() {
            val now = currentTimeSeconds()
            return lastRecvTs != Long.MAX_VALUE && (now - lastRecvTs) > INACTIVITY_PAUSE_SECONDS
        }

    /**
     * UI hint: silent for nearly the server's retention, so what this friend needs has probably
     * expired. Judged from a poll that drained the mailbox ([isCaughtUp]: an empty GET, or a short page fully acked) after the threshold, not the
     * clock, so a returning device doesn't show it before it has looked. Assumes a sane clock.
     */
    val mayNeedRepair: Boolean
        get() {
            if (lastRecvTs == Long.MAX_VALUE || !isCaughtUp) return false
            return lastPollTs - lastRecvTs > MAILBOX_RETENTION_SECONDS - REPAIR_WARNING_MARGIN_SECONDS
        }

    /**
     * We scanned their invite and never heard back, and by now they can no longer accept (they drop
     * the invite by then; someone else may have used it). Until then an unconfirmed friend is just
     * waiting. Judged from a poll that drained the mailbox, like [mayNeedRepair], so a device that
     * was off doesn't show it before looking for the acceptance. We stop sending to them but keep
     * polling, and a late acceptance clears it.
     */
    val inviteUnanswered: Boolean
        get() {
            if (isConfirmed || lastRecvTs == Long.MAX_VALUE || !isCaughtUp) return false
            return lastPollTs - lastRecvTs > INVITE_LIFETIME_SECONDS + 2 * INVITE_EXPIRY_GRACE_SECONDS
        }

    val id: String get() = canonicalId(session.aliceFp, session.bobFp)
    val safetyNumber: String get() = formatSafetyNumber(safetyNumber(session.safetyNumberIkm))

    /**
     * True if this pairing came from [qr]: the session's inviter fingerprint is fixed at pairing
     * time and unique per invite. Lets a re-opened or redelivered invite link be rejected for as
     * long as the friend exists, including friends paired before the app tracked this.
     */
    fun isFromInvite(qr: QrPayload): Boolean = session.aliceFp == fingerprint(qr.ekPub.toDhPublicKey())
}

/**
 * A public view of a pending invite, suitable for UI display.
 */
@Serializable
data class PendingInviteView(
    val qrPayload: QrPayload,
    val createdAt: Long,
    val exportedAt: Long? = null,
)

internal fun PendingInvite.toView() = PendingInviteView(qrPayload, createdAt, exportedAt)

/**
 * Durably manages the E2EE state, including friends, sessions, and outboxes.
 * Acts as a coordinator between persistence and protocol logic.
 *
 * Constructing one loads the store, which opens (and migrates) the database and can fail.
 */
class E2eeManager(
    sqlDriver: app.cash.sqldelight.db.SqlDriver,
    ioDispatcher: CoroutineDispatcher,
) {
    // Secondary constructor for callers (including Swift/ObjC) that don't need to inject a dispatcher.
    // @Throws so Swift can catch a database that won't open; Kotlin/Native would otherwise abort.
    @Throws(Exception::class)
    constructor(sqlDriver: app.cash.sqldelight.db.SqlDriver) : this(sqlDriver, storageDispatcher)

    private val persistence = E2eeStore(net.af0.where.db.WhereDatabase(sqlDriver), ioDispatcher)

    val diagnosticLog: StateFlow<List<String>> = persistence.diagnosticLog

    fun addDiagnosticEvent(
        message: String,
        coalesceKey: String? = null,
    ) {
        persistence.addDiagnosticEvent(message, coalesceKey)
    }

    fun diagnosticLogSnapshot(): List<String> = diagnosticLog.value

    suspend fun createInvite(suggestedName: String): QrPayload =
        persistence.withMetadataLock {
            if (pendingInvites.size >= MAX_PENDING_INVITES) {
                // Evict an unexported invite first: an exported one has been handed to someone
                // and is likely still awaiting its scan.
                val victim =
                    pendingInvites.filter { it.exportedAt == null }.minByOrNull { it.createdAt }
                        ?: pendingInvites.minByOrNull { it.createdAt }
                pendingInvites = pendingInvites.filter { it !== victim }
            }
            val invite =
                ProtocolCore.step(ProtocolCore.State.Idle, ProtocolCore.Event.CreateInvite(suggestedName), currentTimeMillis(), SystemRng)
                    .state as ProtocolCore.State.Inviting
            val (qr, priv) = invite.qr to invite.priv
            // createdAt is tied to the advertised expiry, so a reloaded invite derives the same expires_at.
            val createdAt = qr.expiresAt?.minus(INVITE_LIFETIME_SECONDS) ?: currentTimeSeconds()
            pendingInvites = pendingInvites + PendingInvite(qr, priv, createdAt)
            qr
        }

    @Throws(
        Exception::class,
        SelfPairingException::class,
        AuthenticationException::class,
        IllegalArgumentException::class,
        CancellationException::class,
    )
    suspend fun processKeyExchangeInit(
        payload: KeyExchangeInitPayload,
        aliceSuggestedName: String,
        aliceEkPub: InvitePublicKey,
    ): FriendEntry? {
        val pending = persistence.withMetadataLock { pendingInvites.find { it.qrPayload.ekPub == aliceEkPub } } ?: return null
        val inviteKey = pending.qrPayload.ekPub

        // The core works on a copy of the key: `pending` is the live in-memory invite. If this init
        // is bogus the invite stays pending, and zeroing its key would break every later scan (and,
        // once the invite is re-persisted by a rename or share, write the zeroed key to the DB).
        val step =
            ProtocolCore.step(
                ProtocolCore.State.Inviting(pending.qrPayload, pending.aliceEkPriv),
                ProtocolCore.Event.ProcessInit(payload),
                currentTimeMillis(),
                SystemRng,
            )
        val session = (step.state as ProtocolCore.State.Paired).session

        val entry =
            FriendEntry(
                name = sanitizeName(aliceSuggestedName),
                session = session,
                isInitiator = true,
                isConfirmed = true,
            )

        // The step's RetireToken (the discovery mailbox) is carried out by removing the pending
        // invite, which is what LocationClient polls that mailbox for (#186). In one transaction
        // with saving the friend: removed alone, a crash would leave neither the invite nor the
        // friend, and Bob's init on a mailbox nobody polls. And only if the invite is still
        // pending: a concurrent init for it got there first.
        val paired =
            try {
                persistence.withFriendAndMetadataLock(entry.id) { _, metadata ->
                    if (metadata.pendingInvites.none { it.qrPayload.ekPub == inviteKey }) {
                        return@withFriendAndMetadataLock PersistenceAction.None to false
                    }
                    metadata.pendingInvites = metadata.pendingInvites.filterNot { it.qrPayload.ekPub == inviteKey }
                    PersistenceAction.Update(entry) to true
                }
            } catch (e: CancellationException) {
                // Not a failed write: the transaction may have committed and the friend's cached
                // entry may hold this very session. Leave it alone.
                throw e
            } catch (e: Exception) {
                // The write failed: E2eeStore reloaded from the database, so nothing holds the new
                // session but us. The invite's key is left alone: the reload may have left the
                // invite pending, for a retry.
                session.zeroizeAll()
                throw e
            }
        // Pending no more either way (consumed here, or by a concurrent init that got there
        // first), so its key is dead; the losing session was never saved.
        pending.aliceEkPriv.zeroize()
        if (!paired) {
            session.zeroizeAll()
            return null
        }

        return entry
    }

    /**
     * Changes the name shown in an existing invite, keeping its keys, discovery secret and expiry.
     * Used when the user edits their name while the invite is on screen. A scan of the QR as it was
     * displayed a moment ago still pairs, and nothing is minted per edit. Returns null if the invite
     * no longer exists or expires within [INVITE_RENAME_MIN_REMAINING_SECONDS]; callers then create
     * a fresh invite rather than keep showing one scanners are about to reject.
     */
    suspend fun updateInviteName(
        ekPub: InvitePublicKey,
        suggestedName: String,
    ): QrPayload? =
        persistence.withMetadataLock {
            val old = pendingInvites.find { it.qrPayload.ekPub == ekPub } ?: return@withMetadataLock null
            val expiresAt = old.qrPayload.expiresAt
            if (expiresAt != null && expiresAt - currentTimeSeconds() < INVITE_RENAME_MIN_REMAINING_SECONDS) {
                return@withMetadataLock null
            }
            val updated = old.copy(qrPayload = old.qrPayload.copy(suggestedName = suggestedName))
            pendingInvites = pendingInvites.map { if (it === old) updated else it }
            updated.qrPayload
        }

    suspend fun listPendingInvites(): List<PendingInviteView> =
        persistence.withMetadataLock {
            pendingInvites.map { it.toView() }
        }

    suspend fun clearInvite(ekPub: InvitePublicKey) {
        persistence.withMetadataLock {
            pendingInvites = pendingInvites.filterNot { it.qrPayload.ekPub == ekPub }
        }
    }

    suspend fun markInviteExported(ekPub: InvitePublicKey) {
        persistence.withMetadataLock {
            pendingInvites =
                pendingInvites.map {
                    if (it.qrPayload.ekPub == ekPub) {
                        it.copy(exportedAt = currentTimeSeconds())
                    } else {
                        it
                    }
                }
        }
    }

    /**
     * Drops our own expired invites. Friends whose invite we scanned and who never answered stay,
     * shown as such ([FriendEntry.inviteUnanswered]), until the user removes them.
     */
    suspend fun cleanupExpiredInvites() {
        val now = currentTimeSeconds()
        persistence.withMetadataLock {
            val (kept, expired) = pendingInvites.partition { now <= it.retainUntil() }
            if (expired.isNotEmpty()) pendingInvites = kept
        }
    }

    suspend fun getFriend(id: String): FriendEntry? = persistence.getFriend(id)

    suspend fun listFriends(): List<FriendEntry> = persistence.listFriends()

    suspend fun renameFriend(
        id: String,
        newName: String,
    ) {
        val sanitized = sanitizeName(newName)
        persistence.withFriendAndMetadataLock(id) { entry, _ ->
            if (entry != null) {
                PersistenceAction.Update(entry.copy(name = sanitized)) to Unit
            } else {
                PersistenceAction.None to Unit
            }
        }
    }

    /**
     * Encrypts a message for a friend and atomically persists the advanced ratchet state.
     * This ensures that the sequence number is ALWAYS advanced locally before a network
     * attempt, preventing nonce reuse if the same message is retried later.
     */
    suspend fun encryptAndAdvance(
        friendId: String,
        payload: MessagePlaintext,
    ): Pair<EncryptedMessagePayload, SessionState> {
        return persistence.withFriendAndMetadataLock(friendId) { entry, metadata ->
            if (entry == null) throw Exception("Friend not found: $friendId")
            val (updatedEntry, message) = encryptToOutbox(friendId, entry, metadata, payload)
            PersistenceAction.Update(updatedEntry) to (message to updatedEntry.session)
        }
    }

    /**
     * Removes a friend, first queueing [farewell] (if non-null) to them. Their outbox - the
     * farewell and anything still stuck from before - is kept rather than deleted with the
     * friend, so LocationClient can deliver it later from the token and ciphertext alone.
     * Stuck messages can't simply be dropped: one may be a DH-ratchet transition the peer
     * needs to learn the token every later message (including the farewell) is posted to.
     *
     * If our KeyExchangeInit to them is still queued, pairing never got through: they're deleted
     * outright, outbox included, with no farewell, so the init can't pair us after removal.
     *
     * A farewell that fails to encrypt (e.g. broken session state) is skipped rather than
     * blocking the removal.
     */
    suspend fun deleteFriendKeepingOutbox(
        id: String,
        farewell: MessagePlaintext?,
    ) {
        persistence.withFriendAndMetadataLock(id) { entry, metadata ->
            when {
                entry == null -> PersistenceAction.None to Unit
                persistence.getOutboxInternal(id).any { it.payload is KeyExchangeInitPayload } -> PersistenceAction.Delete to Unit
                else -> {
                    if (farewell != null) {
                        try {
                            // Kept (§5.4.6): nothing follows it, so a store that loses it
                            // leaves the friend showing our last pin for good.
                            encryptToOutbox(id, entry, metadata, farewell, keep = true)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            metadata.addDiagnosticEvent("removeFriend: farewell not sent: ${e.message}")
                        }
                    }
                    PersistenceAction.DeleteKeepingOutbox to Unit
                }
            }
        }
    }

    suspend fun listOwedStops(): List<String> = persistence.listOwedStops()

    suspend fun addOwedStop(friendId: String) = persistence.addOwedStop(friendId)

    suspend fun removeOwedStop(friendId: String) = persistence.removeOwedStop(friendId)

    suspend fun getOrphanedOutbox(): List<Pair<String, EncryptedOutboxMessage>> = persistence.getOrphanedOutbox()

    suspend fun deleteOutboxByFriendId(friendId: String) = persistence.deleteOutboxByFriendId(friendId)

    private fun encryptToOutbox(
        friendId: String,
        entry: FriendEntry,
        metadata: E2eeStore.MetadataScope,
        payload: MessagePlaintext,
        keep: Boolean = false,
    ): Pair<FriendEntry, EncryptedMessagePayload> {
        val step =
            ProtocolCore.step(
                ProtocolCore.State.Paired(entry.session),
                ProtocolCore.Event.Send(payload),
                currentTimeMillis(),
                SystemRng,
            )
        val nextSession = (step.state as ProtocolCore.State.Paired).session
        val put = step.effects.single() as ProtocolCore.Effect.Put
        val message = put.payload as EncryptedMessagePayload
        val outboxMsg = EncryptedOutboxMessage(token = put.mailbox, payload = message)

        // lastSentTs is updated uniformly for every payload type, including Keepalive: both
        // LocationClient.sendLocation's unresponsive-friend throttle and pollFriend's automated
        // keepalive gate on "now - lastSentTs >= UNRESPONSIVE_SEND_INTERVAL_SECONDS", so whichever
        // of the two fires resets the shared clock for the other. That's what keeps them mutually
        // exclusive (a sent Location suppresses the next keepalive, and vice versa) and self-paced
        // at a consistent ~5-minute cadence instead of firing on every poll cycle. For a Location
        // or StoppedSharing it is at least that message's ts, which LocationClient may date a
        // little ahead of the clock (§5.7.2); after a restart it dates the next one from here.
        val sharingTs =
            when (payload) {
                is MessagePlaintext.Location -> payload.ts
                is MessagePlaintext.StoppedSharing -> payload.ts
                else -> Long.MIN_VALUE
            }
        val updatedEntry =
            entry.copy(
                session = nextSession,
                lastSentTs = maxOf(currentTimeSeconds(), sharingTs),
            )

        metadata.insertOutbox(
            msgId = outboxMsg.msgId,
            friendId = friendId,
            token = outboxMsg.token,
            payloadBlob = E2eeStore.json.encodeToString(MailboxPayload.serializer(), outboxMsg.payload).encodeToByteArray(),
            createdAt = outboxMsg.createdAt,
            keep = keep || put.keep,
        )
        // What a Keepalive restates (§5.7.2): the latest stop, until a Location follows it.
        when (payload) {
            is MessagePlaintext.StoppedSharing -> metadata.setStopInForce(friendId, payload.ts)
            is MessagePlaintext.Location -> metadata.setStopInForce(friendId, null)
            else -> {}
        }

        return updatedEntry to message
    }

    /** True if [qr] was already accepted on this device and its record is still kept (even if the friend was removed). */
    suspend fun isInviteConsumed(qr: QrPayload): Boolean =
        persistence.withMetadataLock { isInviteConsumed(fingerprint(qr.ekPub.toDhPublicKey()), currentTimeSeconds()) }

    @Throws(Exception::class, SelfPairingException::class, InviteAlreadyAcceptedException::class, AuthenticationException::class)
    suspend fun processScannedQr(
        qr: QrPayload,
        bobSuggestedName: String = "",
    ): Pair<KeyExchangeInitPayload, FriendEntry> {
        val sanitizedRequestedName = sanitizeName(bobSuggestedName)
        val step =
            ProtocolCore.step(
                ProtocolCore.State.Idle,
                ProtocolCore.Event.ScanQr(qr, sanitizedRequestedName),
                currentTimeMillis(),
                SystemRng,
            )
        val session = (step.state as ProtocolCore.State.Paired).session
        val put = step.effects.single() as ProtocolCore.Effect.Put
        val payload = put.payload as KeyExchangeInitPayload

        val entry =
            FriendEntry(
                // Same sanitization as every other name path (callers put the user's chosen name
                // here, falling back to the inviter's QR-supplied one).
                name = sanitizeName(qr.suggestedName, fallback = "Friend"),
                session = session,
                isInitiator = false,
                lastRecvTs = currentTimeSeconds(),
                isConfirmed = false,
            )

        return persistence.withFriendAndMetadataLock(entry.id) { _, metadata ->
            metadata.insertOutbox(
                msgId = payload.msgId,
                friendId = entry.id,
                token = put.mailbox,
                payloadBlob = E2eeStore.json.encodeToString(MailboxPayload.serializer(), payload).encodeToByteArray(),
                createdAt = currentTimeMillis(),
                keep = put.keep,
                isInit = true,
            )
            if (metadata.pendingInvites.any { it.qrPayload.ekPub == qr.ekPub }) {
                throw SelfPairingException()
            }
            // Checked under the store lock, so two confirms of the same invite can't both pair.
            // The consumed-invite record also covers a friend removed since: the inviter deleted the
            // invite on the first init, so pairing again would reach a mailbox nobody polls.
            val now = currentTimeSeconds()
            val inviteFp = fingerprint(qr.ekPub.toDhPublicKey())
            if (metadata.friends.any { it.isFromInvite(qr) } || metadata.isInviteConsumed(inviteFp, now)) {
                throw InviteAlreadyAcceptedException()
            }
            // An invite without an expiry never lapses on its own, so its record is kept a week.
            val keepUntil = qr.expiresAt?.plus(2 * INVITE_EXPIRY_GRACE_SECONDS) ?: (now + UNDATED_INVITE_RECORD_SECONDS)
            metadata.markInviteConsumed(inviteFp, keepUntil, now)
            PersistenceAction.Update(entry) to (payload to entry)
        }
    }

    /**
     * The server acknowledged [msgId] (reporting store [generation], §10.2): it leaves the outbox,
     * and a kept frame's copy (§5.4.6) is marked delivered in the same transaction.
     */
    suspend fun removeFromOutbox(
        friendId: String,
        msgId: String,
        generation: String? = null,
    ) {
        persistence.deleteOutboxByMsgId(friendId, msgId, generation)
    }

    /** Delivered kept frames (§5.4.6), including removed friends'. */
    suspend fun getDeliveredKeptFrames(excludingGeneration: StoreGeneration? = null): List<KeptFrame> =
        persistence.getDeliveredKeptFrames(excludingGeneration)

    suspend fun setKeptFrameGeneration(
        friendId: String,
        msgId: String,
        generation: String?,
    ) = persistence.setKeptFrameGeneration(friendId, msgId, generation)

    suspend fun pruneKeptFrames() = persistence.pruneKeptFrames(currentTimeMillis())

    /** The ts of the stop in force to [friendId], for a Keepalive to restate (§5.7.2), or null. */
    suspend fun getStopInForce(friendId: String): Long? = persistence.getStopInForce(friendId)

    suspend fun getOutbox(friendId: String): List<EncryptedOutboxMessage> = persistence.getOutbox(friendId)

    /**
     * One polled batch, processed. [ack] and [retiredToken] are the core's mailbox effects, left
     * to LocationClient to carry out (it owns the network and the force-ACK policy).
     */
    data class PollBatchResult(
        val decryptedLocations: List<LocationPlaintext>,
        /** Ids to delete from the polled mailbox (the core's [ProtocolCore.Effect.Ack]). */
        val processedIds: List<String>,
        val anyReplay: Boolean = false,
        val hadDhRatchet: Boolean = false,
        /** The polled mailbox, if the receive token rotated away from it (the core's [ProtocolCore.Effect.RetireToken]). */
        val retiredToken: String? = null,
    )

    suspend fun processBatch(
        friendId: String,
        recvToken: String,
        messages: List<MailboxPayload>,
    ): PollBatchResult? {
        return persistence.withFriendAndMetadataLock(friendId) { entry, metadata ->
            if (entry == null) return@withFriendAndMetadataLock PersistenceAction.None to null
            // A batch from any mailbox but the current one (a poll that raced a token rotation, a
            // stale caller) is refused before anything is decrypted, saved or acked.
            if (recvToken != entry.session.recvToken.toHex()) {
                metadata.addDiagnosticEvent("processBatch($friendId): batch is from a retired mailbox; ignored")
                return@withFriendAndMetadataLock PersistenceAction.None to null
            }

            val step =
                ProtocolCore.step(
                    ProtocolCore.State.Paired(entry.session),
                    ProtocolCore.Event.Receive(recvToken, messages),
                    currentTimeMillis(),
                    SystemRng,
                )
            val finalSession = (step.state as ProtocolCore.State.Paired).session
            val report = step.report!!
            val delivered = step.effects.filterIsInstance<ProtocolCore.Effect.Deliver>().map { it.plaintext }

            // Peer activity = any frame authenticated as theirs, even one whose body was lost
            // (soft-fail). Delivery (locations, anySuccess) is tracked separately.
            val hadActivity =
                delivered.any { it is MessagePlaintext.Location } || (report.anyAuthenticated && finalSession != entry.session)
            // A peer's ts is self-reported (authenticated, but not trustworthy as a clock). A ts
            // more than the allowed skew ahead is replaced by our receive time, and a stored
            // lastTs that far ahead is ignored, so a single far-future value (bad clock or
            // malicious friend) can't freeze the pin: later honest updates are only applied
            // when their ts >= the stored one. (Clamping to now + skew instead would still
            // block honest updates for the whole skew window.)
            val nowTs = currentTimeSeconds()
            val maxTs = nowTs + MAX_PEER_CLOCK_SKEW_SECONDS

            fun clampTs(ts: Long) = if (ts > maxTs) nowTs else ts
            // Clamped values are also what callers see (PollBatchResult -> UserLocation ->
            // updateLastLocation), so the raw ts never reaches storage or the UI.
            val decryptedLocations =
                delivered.filterIsInstance<MessagePlaintext.Location>().map {
                    LocationPlaintext(lat = it.lat, lng = it.lng, acc = it.acc, ts = clampTs(it.ts), stationary = it.stationary)
                }
            val stoppedSharingTs = delivered.filterIsInstance<MessagePlaintext.StoppedSharing>().maxOfOrNull { it.ts }?.let { clampTs(it) }
            // A Keepalive restating the stop in force (§5.7.2): only ever after that stop, and
            // dated no later than any Location sent since.
            val restatedStopTs = delivered.mapNotNull { (it as? MessagePlaintext.Keepalive)?.stopped }.maxOrNull()?.let { clampTs(it) }
            // Newest by ts; on a tie the later frame wins (delivery order).
            val lastLocation = decryptedLocations.withIndex().maxWithOrNull(compareBy({ it.value.ts }, { it.index }))?.value
            val storedLastTs = entry.lastTs?.takeIf { it <= maxTs } ?: 0

            // In the same transaction as the new session (see ProtocolCore's atomicity contract).
            for (effect in step.effects) {
                if (effect is ProtocolCore.Effect.CancelPut) metadata.deleteOutbox(friendId, effect.mailbox)
            }
            // A frame from the inviter proves it has our KeyExchangeInit: no need to keep it (§5.4.6).
            if (report.anyAuthenticated) metadata.releaseKeptInit(friendId)

            // Derive the sharing-state fields (stationarySinceTs, stoppedAtTs) atomically
            // from the most recent event in this batch. Whichever of {last Location, max
            // StoppedSharing ts} is later wins: a Location implies the peer is active
            // (clear stopped); a StoppedSharing implies they paused (clear stationary).
            // Within a stationary run we preserve the original "since" timestamp.
            val lastLocTs = lastLocation?.ts ?: Long.MIN_VALUE
            val stopTs = stoppedSharingTs ?: Long.MIN_VALUE
            var newStationarySinceTs: Long?
            var newStoppedAtTs: Long?
            when {
                lastLocation == null && stoppedSharingTs == null -> {
                    newStationarySinceTs = entry.stationarySinceTs
                    newStoppedAtTs = entry.stoppedAtTs
                }
                stopTs > lastLocTs -> {
                    newStationarySinceTs = null
                    newStoppedAtTs = stoppedSharingTs
                }
                else -> {
                    newStoppedAtTs = null
                    newStationarySinceTs =
                        if (lastLocation!!.stationary) {
                            entry.stationarySinceTs ?: lastLocation.ts
                        } else {
                            null
                        }
                }
            }
            // A restated stop only fills in a StoppedSharing that never arrived: it applies when
            // the peer isn't already shown as stopped and it is later than every Location we have
            // from them (a Location sent after it is dated at or after it, and wins the tie). It
            // never moves an existing stop's time, so a stop that did arrive keeps its own.
            val latestLocationTs = maxOf(lastLocation?.ts ?: Long.MIN_VALUE, entry.lastTs?.takeIf { it <= maxTs } ?: Long.MIN_VALUE)
            val applyRestatedStop =
                restatedStopTs != null && newStoppedAtTs == null &&
                    latestLocationTs != Long.MIN_VALUE && restatedStopTs > latestLocationTs
            if (applyRestatedStop) {
                newStationarySinceTs = null
                newStoppedAtTs = restatedStopTs
            }

            val updatedEntry =
                entry.copy(
                    session = finalSession,
                    isConfirmed = entry.isConfirmed || report.anyAuthenticated,
                    lastRecvTs = if (hadActivity) currentTimeSeconds() else entry.lastRecvTs,
                    lastLat = if (lastLocation != null && (lastLocation.ts >= storedLastTs)) lastLocation.lat else entry.lastLat,
                    lastLng = if (lastLocation != null && (lastLocation.ts >= storedLastTs)) lastLocation.lng else entry.lastLng,
                    lastTs = if (lastLocation != null && (lastLocation.ts >= storedLastTs)) lastLocation.ts else entry.lastTs,
                    // Moves with the shown position: an older, out-of-order Location doesn't make it "just seen".
                    lastLocationRecvTs = if (lastLocation != null && (lastLocation.ts >= storedLastTs)) nowTs else entry.lastLocationRecvTs,
                    lastPollTs = currentTimeSeconds(),
                    // A non-empty batch means the mailbox may hold more: only the poll that ends
                    // it (an empty GET, or a short page fully acked; see updatePollState) says
                    // caught up, so a failed poll can't leave a stale true beside this fresh lastPollTs.
                    isCaughtUp = false,
                    stationarySinceTs = newStationarySinceTs,
                    stoppedAtTs = newStoppedAtTs,
                )

            val idsToAck = step.effects.filterIsInstance<ProtocolCore.Effect.Ack>().flatMap { it.ids }
            PersistenceAction.Update(updatedEntry) to
                PollBatchResult(
                    decryptedLocations = decryptedLocations,
                    processedIds = idsToAck,
                    anyReplay = report.anyReplay,
                    hadDhRatchet = report.dhRatchet,
                    retiredToken = step.effects.filterIsInstance<ProtocolCore.Effect.RetireToken>().singleOrNull()?.mailbox,
                )
        }
    }

    suspend fun updateLastLocation(
        id: String,
        lat: Double,
        lng: Double,
        ts: Long,
    ) {
        persistence.withFriendAndMetadataLock(id) { entry, _ ->
            val maxTs = currentTimeSeconds() + MAX_PEER_CLOCK_SKEW_SECONDS
            val storedTs = entry?.lastTs?.takeIf { it <= maxTs } ?: 0
            // Same rules as processBatch: never store a far-future ts, never go backwards.
            if (entry != null && ts <= maxTs && ts >= storedTs) {
                PersistenceAction.Update(entry.copy(lastLat = lat, lastLng = lng, lastTs = ts)) to Unit
            } else {
                PersistenceAction.None to Unit
            }
        }
    }

    /**
     * Records a finished poll: both fields in one transaction, so they never disagree. A poll that
     * changes nothing but [FriendEntry.lastPollTs] by under [POLL_STATE_WRITE_GRANULARITY_SECONDS]
     * isn't written (the row is a full rewrite, and polls come every few seconds): its readers
     * ([FriendEntry.mayNeedRepair], past-retention, the debug "poll:" age) work in days, and a
     * change of [isCaughtUp] or a clock stepped back is always written.
     */
    suspend fun updatePollState(
        id: String,
        ts: Long,
        isCaughtUp: Boolean,
    ) {
        persistence.withFriendAndMetadataLock(id) { entry, _ ->
            if (entry != null && entry.isCaughtUp == isCaughtUp && ts - entry.lastPollTs in 0 until POLL_STATE_WRITE_GRANULARITY_SECONDS) {
                PersistenceAction.None to Unit
            } else if (entry != null) {
                PersistenceAction.Update(entry.copy(lastPollTs = ts, isCaughtUp = isCaughtUp)) to Unit
            } else {
                PersistenceAction.None to Unit
            }
        }
    }

    @Suppress("RawKeyBytes") // bobEkPub is the scanner's key as received; fromWire checks it
    suspend fun decryptSuggestedName(
        aliceEkPub: InvitePublicKey,
        bobEkPub: ByteArray,
        encryptedName: ByteArray,
    ): String? {
        return persistence.withMetadataLock {
            val pending = pendingInvites.find { it.qrPayload.ekPub == aliceEkPub }
            if (pending == null) return@withMetadataLock null
            try {
                val bobPub = DhPublicKey.fromWire(bobEkPub)
                val sk = dh(pending.aliceEkPriv, bobPub)
                try {
                    KeyExchange.requireNonZeroSharedSecret(sk)
                    KeyExchange.decryptSuggestedName(sk, aliceEkPub.toDhPublicKey(), bobPub, encryptedName)
                } finally {
                    sk.zeroize()
                }
            } catch (e: Exception) {
                addDiagnosticEvent("decryptSuggestedName failed: ${e.message}")
                null
            }
        }
    }

    /**
     * Strips control and format characters (incl. bidi overrides and zero-width marks) and
     * limits length, without dropping emoji or other symbols users pick as names. Falls back to
     * [fallback] if nothing printable remains.
     */
    private fun sanitizeName(
        name: String,
        fallback: String = "",
    ): String {
        val cleaned =
            normalizeName(name)
                .filterNot { it.category == CharCategory.CONTROL || it.category == CharCategory.FORMAT }
                .take(32)
                .let { if (it.isNotEmpty() && it.last().isHighSurrogate()) it.dropLast(1) else it }
                .trim()
        return cleaned.ifEmpty { fallback }
    }

    companion object {
        const val MAX_PENDING_INVITES = 10

        /** How far a peer's self-reported location ts may run ahead of our clock. */
        const val MAX_PEER_CLOCK_SKEW_SECONDS = 10 * 60L
    }
}

private const val UNDATED_INVITE_RECORD_SECONDS = 7L * 24 * 3600
