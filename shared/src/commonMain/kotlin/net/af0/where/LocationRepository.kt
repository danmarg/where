package net.af0.where

import dev.icerock.moko.resources.desc.Raw
import dev.icerock.moko.resources.desc.Resource
import dev.icerock.moko.resources.desc.ResourceFormatted
import dev.icerock.moko.resources.desc.StringDesc
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import net.af0.where.e2ee.ConnectionStatus
import net.af0.where.e2ee.FriendEntry
import net.af0.where.e2ee.InvitePublicKey
import net.af0.where.e2ee.KeyExchangeInitPayload
import net.af0.where.e2ee.PendingInviteView
import net.af0.where.e2ee.UserStore
import net.af0.where.model.UserLocation
import net.af0.where.shared.MR
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Minimal interface over the shared location state, making it injectable for tests. */
interface LocationSource {
    val lastLocation: StateFlow<Triple<Double, Double, Double?>?>
    val friendLocations: StateFlow<Map<String, UserLocation>>
    val friendLastPing: StateFlow<Map<String, Long>>
    val connectionStatus: StateFlow<ConnectionStatus>
    val isAppInForeground: StateFlow<Boolean>

    /** How many times [isAppInForeground] has turned true: shows a visit that has already ended. */
    val foregroundEntries: StateFlow<Int>

    /** Monotonic mark of when [isAppInForeground] last turned false; null while visible or never visible. */
    val appBackgroundedAt: StateFlow<TimeMark?>
    val pendingInitPayload: StateFlow<KeyExchangeInitPayload?>

    /** Wall-clock time [pendingInitPayload] was last set to a non-null value; 0 when null. */
    val pendingInitPayloadSetAt: StateFlow<Long>
    val pendingInitAliceEkPub: StateFlow<InvitePublicKey?>
    val friends: StateFlow<List<FriendEntry>>
    val allPendingInvites: StateFlow<List<PendingInviteView>>
    val lastRapidPollTrigger: StateFlow<Long>

    /** Wait for a poll wake signal (either interval timeout or immediate trigger). */
    suspend fun awaitPollWake(timeoutMillis: Long)

    fun onLocation(
        lat: Double,
        lng: Double,
        bearing: Double? = null,
    )

    fun onFriendUpdate(
        update: UserLocation,
        timestamp: Long = net.af0.where.e2ee.currentTimeMillis(),
    )

    fun onFriendRemoved(id: String)

    fun onConnectionStatus(status: ConnectionStatus)

    fun onConnectionError(e: Throwable)

    fun setAppForeground(foreground: Boolean)

    fun onPendingInit(
        payload: KeyExchangeInitPayload?,
        aliceEkPub: InvitePublicKey? = null,
    )

    fun onPendingInvitesUpdated(invites: List<PendingInviteView>)

    fun setInitialFriendLocations(
        locations: Map<String, UserLocation>,
        pings: Map<String, Long>,
    )

    fun onFriendsUpdated(friends: List<FriendEntry>)

    fun confirmQrScan()

    fun triggerRapidPoll()

    fun resetRapidPoll()

    fun markAwaitingFirstUpdate(friendId: String)

    fun onFriendLocationReceived(friendId: String)

    fun wakePoll()
}

/**
 * Repository that bridges the LocationService (which has no ViewModel access)
 * with the LocationViewModel via simple StateFlows.
 *
 * @param userStore The source of truth for user preferences (sharing, display name, etc).
 */
class LocationRepository(
    private val userStore: UserStore,
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) : LocationSource {
    private val _lastLocation = MutableStateFlow<Triple<Double, Double, Double?>?>(null)
    override val lastLocation: StateFlow<Triple<Double, Double, Double?>?> = _lastLocation.asStateFlow()

    private val _friendLocations = MutableStateFlow<Map<String, UserLocation>>(emptyMap())
    override val friendLocations: StateFlow<Map<String, UserLocation>> = _friendLocations.asStateFlow()

    private val _friendLastPing = MutableStateFlow<Map<String, Long>>(emptyMap())
    override val friendLastPing: StateFlow<Map<String, Long>> = _friendLastPing.asStateFlow()

    private val _connectionStatus = MutableStateFlow<ConnectionStatus>(ConnectionStatus.Ok)
    override val connectionStatus: StateFlow<ConnectionStatus> = _connectionStatus

    private val _isAppInForeground = MutableStateFlow(false)
    override val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    private val _foregroundEntries = MutableStateFlow(0)
    override val foregroundEntries: StateFlow<Int> = _foregroundEntries.asStateFlow()

    private val _appBackgroundedAt = MutableStateFlow<TimeMark?>(null)
    override val appBackgroundedAt: StateFlow<TimeMark?> = _appBackgroundedAt.asStateFlow()

    private val _pendingInitPayload = MutableStateFlow<KeyExchangeInitPayload?>(null)
    override val pendingInitPayload: StateFlow<KeyExchangeInitPayload?> = _pendingInitPayload.asStateFlow()

    private val _pendingInitPayloadSetAt = MutableStateFlow(0L)
    override val pendingInitPayloadSetAt: StateFlow<Long> = _pendingInitPayloadSetAt.asStateFlow()

    private val _pendingInitAliceEkPub = MutableStateFlow<InvitePublicKey?>(null)
    override val pendingInitAliceEkPub: StateFlow<InvitePublicKey?> = _pendingInitAliceEkPub.asStateFlow()

    private val _friends = MutableStateFlow<List<FriendEntry>>(emptyList())
    override val friends: StateFlow<List<FriendEntry>> = _friends.asStateFlow()

    private val _allPendingInvites = MutableStateFlow<List<PendingInviteView>>(emptyList())
    override val allPendingInvites: StateFlow<List<PendingInviteView>> = _allPendingInvites.asStateFlow()

    // The rapid-poll trigger and the friends still awaited live in one cell, so "removed the last
    // awaited id -> clear the trigger" and a concurrent mark/trigger are each a single atomic update.
    private data class RapidState(
        val trigger: Long = 0L,
        val awaiting: Set<String> = emptySet(),
    )

    private val rapidState = MutableStateFlow(RapidState())

    private val pollWakeSignal = Channel<Unit>(Channel.CONFLATED)

    // A read-only view of rapidState.trigger that needs no scope (stateIn would need one).
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val lastRapidPollTrigger: StateFlow<Long> =
        object : StateFlow<Long> {
            override val value: Long get() = rapidState.value.trigger
            override val replayCache: List<Long> get() = listOf(value)

            override suspend fun collect(collector: FlowCollector<Long>): Nothing {
                rapidState.map { it.trigger }.distinctUntilChanged().collect(collector)
                error("unreachable")
            }
        }

    override fun onLocation(
        lat: Double,
        lng: Double,
        bearing: Double?,
    ) {
        _lastLocation.update { Triple(lat, lng, bearing) }
    }

    override fun onFriendUpdate(
        update: UserLocation,
        timestamp: Long,
    ) {
        _friendLocations.update { it + (update.userId to update) }
        _friendLastPing.update { it + (update.userId to timestamp) }
    }

    override fun onFriendRemoved(id: String) {
        _friendLocations.update { it - id }
        _friendLastPing.update { it - id }
    }

    override fun onConnectionStatus(status: ConnectionStatus) {
        _connectionStatus.value = status
    }

    override fun onConnectionError(e: Throwable) {
        if (e is kotlinx.coroutines.CancellationException) return
        val msg =
            when (e) {
                is net.af0.where.e2ee.ConnectException -> StringDesc.Resource(MR.strings.error_no_connection)
                is net.af0.where.e2ee.TimeoutException -> StringDesc.Resource(MR.strings.error_timeout)
                is net.af0.where.e2ee.ServerException -> {
                    if (e.statusCode == 429) {
                        StringDesc.Raw("Too many requests (rate limit)")
                    } else {
                        StringDesc.ResourceFormatted(MR.strings.error_server, e.statusCode)
                    }
                }
                is net.af0.where.e2ee.AuthenticationException -> StringDesc.Resource(MR.strings.error_auth)
                is net.af0.where.e2ee.SelfPairingException -> StringDesc.Raw("Cannot pair with yourself")
                is net.af0.where.e2ee.InviteExpiredException -> StringDesc.Resource(MR.strings.invite_expired)
                is net.af0.where.e2ee.ProtocolException -> StringDesc.Resource(MR.strings.error_protocol)
                is net.af0.where.e2ee.CryptoException -> StringDesc.Resource(MR.strings.error_crypto)
                is net.af0.where.e2ee.NetworkException -> StringDesc.Raw("Network error: ${e.message}")
                else -> StringDesc.Resource(MR.strings.error_unexpected)
            }
        _connectionStatus.value = ConnectionStatus.Error(msg)
    }

    override fun setAppForeground(foreground: Boolean) {
        if (foreground && !_isAppInForeground.value) _foregroundEntries.update { it + 1 }
        // Order so a concurrent reader never sees "not foreground, no mark": the mark goes up before
        // the flag drops, and comes down after the flag is raised.
        if (foreground) {
            _isAppInForeground.value = true
            _appBackgroundedAt.value = null
        } else {
            if (_isAppInForeground.value) _appBackgroundedAt.value = timeSource.markNow()
            _isAppInForeground.value = false
        }
    }

    override fun onPendingInit(
        payload: KeyExchangeInitPayload?,
        aliceEkPub: InvitePublicKey?,
    ) {
        _pendingInitPayload.value = payload
        _pendingInitPayloadSetAt.value = if (payload != null) net.af0.where.e2ee.currentTimeMillis() else 0L
        _pendingInitAliceEkPub.value = aliceEkPub
    }

    override fun onPendingInvitesUpdated(invites: List<PendingInviteView>) {
        _allPendingInvites.value = invites
    }

    override fun confirmQrScan() {
        pollWakeSignal.trySend(Unit)
    }

    override fun setInitialFriendLocations(
        locations: Map<String, UserLocation>,
        pings: Map<String, Long>,
    ) {
        // Merge with current state to avoid overwriting live updates that arrived before initial load
        _friendLocations.update { locations + it }
        _friendLastPing.update { pings + it }
    }

    override fun onFriendsUpdated(friends: List<FriendEntry>) {
        _friends.value = friends
    }

    override fun triggerRapidPoll() {
        val now = net.af0.where.e2ee.currentTimeMillis()
        rapidState.update { it.copy(trigger = now) }
        pollWakeSignal.trySend(Unit)
    }

    override fun resetRapidPoll() {
        rapidState.value = RapidState()
    }

    override fun markAwaitingFirstUpdate(friendId: String) {
        rapidState.update { it.copy(awaiting = it.awaiting + friendId) }
    }

    override fun onFriendLocationReceived(friendId: String) {
        rapidState.update { cur ->
            if (friendId !in cur.awaiting) {
                cur
            } else {
                val rest = cur.awaiting - friendId
                if (rest.isEmpty()) RapidState() else cur.copy(awaiting = rest)
            }
        }
    }

    override fun wakePoll() {
        pollWakeSignal.trySend(Unit)
    }

    override suspend fun awaitPollWake(timeoutMillis: Long) {
        net.af0.where.e2ee.withWallClockTimeoutOrNull(timeoutMillis) {
            pollWakeSignal.receive()
        }
    }

    /** Resets all state for tests. */
    fun reset() {
        _lastLocation.value = null
        _friendLocations.value = emptyMap()
        _friendLastPing.value = emptyMap()
        _connectionStatus.value = ConnectionStatus.Ok
        _isAppInForeground.value = false
        _foregroundEntries.value = 0
        _appBackgroundedAt.value = null
        _pendingInitPayload.value = null
        _pendingInitPayloadSetAt.value = 0L
        _pendingInitAliceEkPub.value = null
        _friends.value = emptyList()
        _allPendingInvites.value = emptyList()
        rapidState.value = RapidState()
        while (pollWakeSignal.tryReceive().isSuccess) { /* drain */ }
    }
}
