package net.af0.where.e2ee

import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Kept frames (spec §5.4.6): a sender keeps each epoch's transition frame and a scanner keeps its
 * KeyExchangeInit past delivery, and re-PUTs them when the server reports a new store generation
 * (§10.2 item 4), so a store that loses acknowledged posts (a restore from a lagging backup, a
 * rollback) doesn't strand the session.
 */
class KeptFramesTest {
    init {
        initializeE2eeTests()
    }

    private val clock = MockTimeProvider().also { TimeSource.setProvider(it) }

    @AfterTest
    fun restoreClock() {
        TimeSource.setProvider(DefaultTimeProvider)
    }

    /**
     * A mailbox server with dedup records and a store generation. [restore] loses whatever posts
     * (and their dedup records, as a consistent restore would, §10.2) it's told to, and starts a
     * new generation unless told not to.
     */
    private class LossyServer : MailboxClient, ReportsStoreGeneration {
        private val queues = mutableMapOf<String, MutableList<MailboxPayload>>()
        private val seen = mutableSetOf<Pair<String, String>>()
        var generation: String? = "g1"
        private var generations = 1

        /** Every PUT received, duplicates included, as (token, msgId). */
        val puts = mutableListOf<Pair<String, String>>()

        /** Tokens whose PUTs are refused with a 429 (a full or rate-limited mailbox). */
        val refused = mutableSetOf<String>()

        fun restore(
            newGeneration: Boolean = true,
            lose: (String, MailboxPayload) -> Boolean,
        ) {
            for ((token, queue) in queues) {
                val lost = queue.filter { lose(token, it) }
                queue.removeAll(lost)
                lost.forEach { seen.remove(token to it.msgId) }
            }
            if (newGeneration) generation = "g${++generations}"
        }

        fun queued(token: String): List<MailboxPayload> = queues[token].orEmpty()

        override suspend fun postReportingGeneration(
            baseUrl: String,
            token: String,
            payload: MailboxPayload,
        ): String? {
            if (token in refused) throw ServerException(429, "refused")
            puts += token to payload.msgId
            if (seen.add(token to payload.msgId)) queues.getOrPut(token) { mutableListOf() }.add(payload)
            return generation
        }

        override suspend fun pollReportingGeneration(
            baseUrl: String,
            token: String,
        ): Pair<List<MailboxPayload>, String?> = queued(token).take(MAILBOX_PAGE_LIMIT) to generation

        override suspend fun post(
            baseUrl: String,
            token: String,
            payload: MailboxPayload,
        ) {
            postReportingGeneration(baseUrl, token, payload)
        }

        override suspend fun poll(
            baseUrl: String,
            token: String,
        ) = pollReportingGeneration(baseUrl, token).first

        override suspend fun ackIds(
            baseUrl: String,
            token: String,
            msgIds: List<String>,
        ) {
            queues[token]?.removeAll { it.msgId in msgIds }
        }
    }

    private class Peers(
        val server: LossyServer,
        val alice: LocationClient,
        val aliceStore: E2eeManager,
        val bob: LocationClient,
        val bobStore: E2eeManager,
        val id: String,
        val aliceDriver: app.cash.sqldelight.db.SqlDriver,
    )

    private suspend fun pair(server: LossyServer = LossyServer()): Peers {
        val aliceDriver = createTestSqlDriver()
        val aliceStore = testE2eeManager(aliceDriver)
        val alice = LocationClient("http://localhost", aliceStore, server)
        val bobStore = testE2eeManager(createTestSqlDriver())
        val bob = LocationClient("http://localhost", bobStore, server)
        val qr = aliceStore.createInvite("Alice")
        val (init, bobEntry) = bobStore.processScannedQr(qr, "Bob")
        bob.postKeyExchangeInit(bobEntry.id, qr, init)
        val pending = alice.pollPendingInvites()
        requireNotNull(aliceStore.processKeyExchangeInit(pending[0].payload, "Bob", pending[0].inviteEkPub))
        return Peers(server, alice, aliceStore, bob, bobStore, bobEntry.id, aliceDriver)
    }

    private suspend fun LocationClient.share(lat: Double) = sendLocation(lat, 0.0, stamp = sharingStamp())

    /** Both sides send and read, so each has ratcheted; Alice reads last. */
    private suspend fun Peers.warmUp() =
        repeat(2) {
            alice.share(1.0)
            clock.advanceSeconds(30)
            bob.poll()
            bob.share(2.0)
            clock.advanceSeconds(30)
            alice.poll()
        }

    @Test
    fun `a transition frame the store lost is re-PUT on the new generation and the session recovers`() =
        runTest {
            val p = pair()
            p.warmUp()
            // Alice's next send starts an epoch: its transition frame goes to the token Bob polls.
            p.alice.share(10.0)
            val kept = p.aliceStore.getDeliveredKeptFrames().single()
            assertEquals("g1", kept.generation)
            // The store loses it (and its dedup record), then comes back as a new generation.
            p.server.restore { token, payload -> token == kept.message.token && payload.msgId == kept.message.msgId }
            clock.advanceSeconds(30)
            // Alice's later frames go to the new token, which Bob can't learn without the lost one.
            p.alice.share(11.0)
            p.bob.poll()
            assertEquals(1.0, p.bobStore.getFriend(p.id)!!.lastLat, "Bob can't see past the lost frame yet")

            // Alice's next poll sees generation g2 and re-PUTs the kept frame.
            p.alice.poll()
            assertEquals("g2", p.aliceStore.getDeliveredKeptFrames().single().generation)
            p.bob.poll()
            p.bob.poll()
            assertEquals(11.0, p.bobStore.getFriend(p.id)!!.lastLat)
        }

    @Test
    fun `without a generation change nothing is re-PUT`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            val putsBefore = p.server.puts.size
            repeat(3) { p.alice.poll() }
            assertEquals(putsBefore, p.server.puts.size)
        }

    @Test
    fun `a re-PUT of a frame the store still holds is a dedup no-op for the receiver`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            val kept = p.aliceStore.getDeliveredKeptFrames().single()
            p.server.restore { _, _ -> false } // a restart: new generation, nothing lost
            p.alice.poll()
            assertEquals(2, p.server.puts.count { it == kept.message.token to kept.message.msgId })
            assertEquals(1, p.server.queued(kept.message.token).count { it.msgId == kept.message.msgId })
            p.bob.poll()
            assertEquals(10.0, p.bobStore.getFriend(p.id)!!.lastLat)
        }

    @Test
    fun `a kept transition frame is released once the peer's ratchet proves it was read`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            assertEquals(1, p.aliceStore.getDeliveredKeptFrames().size)
            p.bob.poll()
            p.bob.share(20.0)
            p.alice.poll()
            assertTrue(p.aliceStore.getDeliveredKeptFrames().isEmpty())
        }

    @Test
    fun `at most one kept frame per peer`() =
        runTest {
            val p = pair()
            repeat(4) {
                p.warmUp()
                assertTrue(p.aliceStore.getDeliveredKeptFrames().size <= 1)
                assertTrue(p.bobStore.getDeliveredKeptFrames().size <= 1)
            }
        }

    @Test
    fun `a lost KeyExchangeInit is re-PUT and the pairing completes`() =
        runTest {
            val server = LossyServer()
            val aliceStore = testE2eeManager(createTestSqlDriver())
            val alice = LocationClient("http://localhost", aliceStore, server)
            val bobStore = testE2eeManager(createTestSqlDriver())
            val bob = LocationClient("http://localhost", bobStore, server)
            val qr = aliceStore.createInvite("Alice")
            val (init, bobEntry) = bobStore.processScannedQr(qr, "Bob")
            bob.postKeyExchangeInit(bobEntry.id, qr, init)
            assertTrue(bobStore.getDeliveredKeptFrames().single().message.payload is KeyExchangeInitPayload)

            server.restore { _, payload -> payload is KeyExchangeInitPayload }
            assertTrue(alice.pollPendingInvites().isEmpty())

            bob.poll()
            val pending = alice.pollPendingInvites()
            assertEquals(1, pending.size)
            requireNotNull(aliceStore.processKeyExchangeInit(pending[0].payload, "Bob", pending[0].inviteEkPub))

            // Once Bob hears from Alice, his init is released.
            alice.share(1.0)
            bob.poll()
            assertTrue(bobStore.getDeliveredKeptFrames().none { it.message.payload is KeyExchangeInitPayload })
            assertEquals(1.0, bobStore.getFriend(bobEntry.id)!!.lastLat)
        }

    @Test
    fun `a response without a generation after one with counts as a change`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            val kept = p.aliceStore.getDeliveredKeptFrames().single()
            // A rollback to a server from before generations.
            p.server.restore(newGeneration = false) { token, payload -> token == kept.message.token && payload.msgId == kept.message.msgId }
            p.server.generation = null
            p.alice.poll()
            assertNull(p.aliceStore.getDeliveredKeptFrames().single().generation)
            p.bob.poll()
            assertEquals(10.0, p.bobStore.getFriend(p.id)!!.lastLat)
        }

    @Test
    fun `removing a friend keeps its transition frame and the farewell, and both recover`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            val kept = p.aliceStore.getDeliveredKeptFrames().single()
            p.alice.removeFriend(p.id)
            p.alice.processOrphanedOutboxes()
            assertNull(p.aliceStore.getFriend(p.id))
            // The transition frame, then the farewell, in the order kept.
            val afterRemoval = p.aliceStore.getDeliveredKeptFrames().map { it.message.msgId }
            assertEquals(2, afterRemoval.size)
            assertEquals(kept.message.msgId, afterRemoval[0])

            // The store loses both: the transition frame and the farewell on the token it announces.
            p.server.restore { _, payload -> payload.msgId in afterRemoval }
            // The generation change is only seen on a response, so Alice's app has to talk to the
            // server: here an open invite's poll (other friends' polls would do the same).
            p.aliceStore.createInvite("Alice")
            p.alice.pollPendingInvites()
            p.alice.poll()
            p.bob.poll()
            p.bob.poll()
            assertNotNull(p.bobStore.getFriend(p.id)!!.stoppedAtTs, "Bob sees Alice's farewell")
        }

    @Test
    fun `a StoppedSharing the store lost is restated by the next Keepalive`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            clock.advanceSeconds(30)
            p.bob.poll()
            assertEquals(10.0, p.bobStore.getFriend(p.id)!!.lastLat)
            // Alice stops sharing with Bob; the store then loses the stop, and nothing else says so.
            p.alice.sendStoppedSharingToFriend(p.id)
            p.server.restore(newGeneration = false) { _, _ -> true }
            p.bob.poll()
            assertNull(p.bobStore.getFriend(p.id)!!.stoppedAtTs, "the stop was lost")

            val stopTs = assertNotNull(p.aliceStore.getStopInForce(p.id))
            // Her Keepalives to him (he's paused on her side) restate it: the stop's own ts, even
            // from a Keepalive sent after another one and a restart of her app.
            clock.advanceSeconds(UNRESPONSIVE_SEND_INTERVAL_SECONDS)
            p.alice.poll(pausedFriendIds = setOf(p.id))
            // That one is lost too; then her app restarts, reloading everything from its database.
            p.server.restore(newGeneration = false) { _, _ -> true }
            clock.advanceSeconds(UNRESPONSIVE_SEND_INTERVAL_SECONDS)
            val aliceStore = testE2eeManager(p.aliceDriver)
            val alice = LocationClient("http://localhost", aliceStore, p.server)
            alice.poll(pausedFriendIds = setOf(p.id))
            p.bob.poll()
            assertEquals(stopTs, p.bobStore.getFriend(p.id)!!.stoppedAtTs, "the Keepalive carried the stop, undated")

            // Sharing again: the Location clears it, and a later restatement of the old stop (as a
            // Keepalive decided before the resume would be) doesn't override it.
            val oldStop = p.bobStore.getFriend(p.id)!!.stoppedAtTs!!
            clock.advanceSeconds(30)
            alice.share(11.0)
            p.bob.poll()
            assertNull(p.bobStore.getFriend(p.id)!!.stoppedAtTs)
            aliceStore.encryptAndAdvance(p.id, MessagePlaintext.Keepalive(stopped = oldStop))
            alice.syncNow()
            p.bob.poll()
            assertNull(p.bobStore.getFriend(p.id)!!.stoppedAtTs, "a restated stop never beats a later Location")
            assertEquals(11.0, p.bobStore.getFriend(p.id)!!.lastLat)
        }

    @Test
    fun `a restated stop doesn't move a stop that arrived, and a Keepalive while sharing restates nothing`() =
        runTest {
            val p = pair()
            p.warmUp()
            // While sharing, the backstop Keepalive carries no stop.
            clock.advanceSeconds(AUTOMATED_KEEPALIVE_BACKSTOP_SECONDS)
            p.alice.poll()
            p.bob.poll()
            assertNull(p.bobStore.getFriend(p.id)!!.stoppedAtTs)

            p.alice.sendStoppedSharingToFriend(p.id)
            p.bob.poll()
            val stoppedAt = assertNotNull(p.bobStore.getFriend(p.id)!!.stoppedAtTs)
            repeat(3) {
                clock.advanceSeconds(UNRESPONSIVE_SEND_INTERVAL_SECONDS)
                p.alice.poll(pausedFriendIds = setOf(p.id))
                p.bob.poll()
            }
            assertEquals(stoppedAt, p.bobStore.getFriend(p.id)!!.stoppedAtTs, "Keepalives don't re-date the stop")
        }

    @Test
    fun `removing a paused friend whose stop the store lost still leaves them shown as stopped`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            clock.advanceSeconds(30)
            p.bob.poll()
            p.alice.sendStoppedSharingToFriend(p.id)
            val stopTs = assertNotNull(p.aliceStore.getStopInForce(p.id))
            // Removed before any Keepalive could restate it; then the store loses the stop.
            p.alice.removeFriend(p.id, pausedFriendIds = setOf(p.id))
            p.alice.processOrphanedOutboxes()
            val kept = p.aliceStore.getDeliveredKeptFrames().map { it.message.msgId }
            p.server.restore(newGeneration = false) { _, payload -> payload.msgId !in kept }
            p.bob.poll()
            p.bob.poll()
            assertEquals(stopTs, p.bobStore.getFriend(p.id)!!.stoppedAtTs, "the farewell restated the lost stop")
        }

    @Test
    fun `kept frames past the server's retention are neither re-PUT nor kept`() =
        runTest {
            val p = pair()
            p.warmUp()
            p.alice.share(10.0)
            val kept = p.aliceStore.getDeliveredKeptFrames().single()
            clock.advanceSeconds(MAILBOX_RETENTION_SECONDS + 3600)
            p.server.restore { _, _ -> false }
            val putsBefore = p.server.puts.size
            p.alice.poll()
            assertTrue(p.server.puts.drop(putsBefore).none { it.second == kept.message.msgId })
            assertTrue(p.aliceStore.getDeliveredKeptFrames().isEmpty(), "pruned by the hourly cleanup")
        }

    @Test
    fun `a kept frame the server keeps refusing doesn't hold up the others`() =
        runTest {
            val server = LossyServer()
            val aliceStore = testE2eeManager(createTestSqlDriver())
            val alice = LocationClient("http://localhost", aliceStore, server)
            val friends =
                listOf("Bob", "Carol").map { name ->
                    val store = testE2eeManager(createTestSqlDriver())
                    val client = LocationClient("http://localhost", store, server)
                    val qr = aliceStore.createInvite("Alice")
                    val (init, entry) = store.processScannedQr(qr, name)
                    client.postKeyExchangeInit(entry.id, qr, init)
                    val pending = alice.pollPendingInvites().single()
                    requireNotNull(aliceStore.processKeyExchangeInit(pending.payload, name, pending.inviteEkPub))
                    Triple(client, store, entry.id)
                }
            // A round each way, so Alice's next send to each friend starts an epoch.
            alice.share(1.0)
            friends.forEach { (client, _, _) ->
                client.poll()
                client.share(2.0)
            }
            alice.poll()
            alice.share(10.0)
            val kept = aliceStore.getDeliveredKeptFrames()
            assertEquals(2, kept.size)
            // Both are lost; the first one's mailbox now refuses every PUT.
            server.restore { _, payload -> kept.any { it.message.msgId == payload.msgId } }
            server.refused += kept[0].message.token
            alice.poll()
            val after = aliceStore.getDeliveredKeptFrames().associateBy { it.message.msgId }
            assertEquals("g1", after.getValue(kept[0].message.msgId).generation, "the refused one is retried later")
            assertEquals("g2", after.getValue(kept[1].message.msgId).generation, "the other one went through")
        }
}
