package net.af0.where.e2ee

import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What a scanner whose KeyExchangeInit is never answered sees and sends ([FriendEntry.inviteUnanswered]). */
class UnansweredInviteTest {
    init {
        initializeE2eeTests()
    }

    private class Clock(var seconds: Long) : TimeProvider {
        override fun currentTimeMillis() = seconds * 1000

        override fun currentTimeSeconds() = seconds

        override fun formatLocalTime(seconds: Long): String = platformFormatLocalTime(seconds)
    }

    private val clock = Clock(1_800_000_000L).also { TimeSource.setProvider(it) }
    private val mailbox = MemoryMailboxClient()
    private val aliceManager = testE2eeManager(createTestSqlDriver())
    private val alice = LocationClient("http://localhost", aliceManager, mailbox)
    private val bobManager = testE2eeManager(createTestSqlDriver())
    private val bob = LocationClient("http://localhost", bobManager, mailbox)

    @AfterTest
    fun restoreClock() = TimeSource.setProvider(DefaultTimeProvider)

    private suspend fun scan(): String {
        val qr = aliceManager.createInvite("Alice")
        val (init, entry) = bobManager.processScannedQr(qr, "Bob")
        bob.postKeyExchangeInit(entry.id, qr, init)
        return entry.id
    }

    private suspend fun aliceAccepts() {
        val pending = alice.pollPendingInvites().single()
        val friend = assertNotNull(aliceManager.processKeyExchangeInit(pending.payload, "Bob", pending.inviteEkPub))
        alice.sendLocationToFriend(friend.id, 1.0, 2.0, stamp = alice.sharingStamp())
    }

    private suspend fun friend(id: String) = assertNotNull(bobManager.getFriend(id), "the friend must not be deleted")

    @Test
    fun staysPendingUntilTheInviterCanNoLongerAccept_thenUnanswered() =
        runTest {
            val id = scan()
            bob.poll()
            assertFalse(friend(id).inviteUnanswered)

            clock.seconds += INVITE_LIFETIME_SECONDS + 2 * INVITE_EXPIRY_GRACE_SECONDS
            bob.poll()
            assertFalse(friend(id).inviteUnanswered, "the inviter may still accept")

            clock.seconds += 3600
            bob.poll()
            assertTrue(friend(id).inviteUnanswered)
        }

    @Test
    fun unanswered_stopsRoutineSends() =
        runTest {
            val id = scan()
            bob.sendLocation(1.0, 2.0, stamp = bob.sharingStamp())
            val sentWhilePending = friend(id).lastSentTs
            assertEquals(clock.seconds, sentWhilePending)

            clock.seconds += 3 * 24 * 3600
            bob.poll()
            assertTrue(friend(id).inviteUnanswered)
            bob.sendLocation(1.0, 2.0, stamp = bob.sharingStamp())
            assertEquals(sentWhilePending, friend(id).lastSentTs)
        }

    /** Cleanup runs before the poll, and used to delete the friend without looking for the acceptance. */
    @Test
    fun deviceOffPastTheDeadline_stillFindsTheAcceptance() =
        runTest {
            val id = scan()
            aliceAccepts()

            clock.seconds += 3 * 24 * 3600
            assertFalse(friend(id).inviteUnanswered, "not before a poll has looked")
            bob.poll()
            assertTrue(friend(id).isConfirmed)
            assertFalse(friend(id).inviteUnanswered)
        }
}
