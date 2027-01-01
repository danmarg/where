package net.af0.where.e2ee

import app.cash.sqldelight.db.SqlDriver
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.fail

/**
 * Property test over random schedules of two paired [E2eeManager]s on SQLite, with the transport
 * rules LocationClient and the server follow: the outbox drains in order and stops at the first
 * failed post; no new message is created while it's stuck (WAL safety); the server keeps frames
 * per mailbox token in arrival order and serves them a page at a time; and a receiver polls only
 * its current recvToken (§5.4.2).
 *
 * Within those rules (and one exception: a message can also be created behind a stuck outbox, as
 * LocationClient does for a StoppedSharing) a schedule interleaves sends, failed posts (retried later), frames the
 * server takes and loses, frames stored ahead of the one posted before them (same epoch), crashes
 * after a post but before its outbox entry is cleared (so it's
 * posted again), lost acks (so a frame is served again), batches handed over in any order, replays
 * of frames already decrypted, and restarts that reload a manager from its database. Throughout,
 * it checks that:
 *
 *  - no message decrypts twice, and nothing decrypts that its sender didn't send;
 *  - a replayed frame delivers nothing and leaves the session as it was;
 *  - skippedMessageKeys never exceeds [MAX_SKIPPED_KEYS].
 *
 * Then the network is repaired (outboxes drain, every mailbox is read until empty). Every message
 * that reached the server must have decrypted exactly once, every message created must have
 * reached the server (or been one the server lost), and a fresh message each way must get through.
 * The server may lose any frame it acknowledged, a transition message (seq 1) included: each loss
 * is a store restore that starts a new store generation (§10.2), and a party's kept frames
 * (§5.4.6) whose last PUT reported an older one are re-PUT, at random during the schedule and
 * always during the repair.
 *
 * Sharing state (§5.7.2) too: a party stops sharing (a StoppedSharing, queued behind a stuck
 * outbox like LocationClient's) and resumes, its routine messages are Locations while sharing and
 * Keepalives restating the stop in force while not, and once per schedule a party may remove the
 * other, with LocationClient's farewell (a new stop while sharing, else the stop in force
 * restated), after which only its kept outbox drains and re-PUTs. After the repair, and the
 * sender's next routine message, each side must show the other as stopped exactly when it isn't
 * sharing (a removed one never is): a stop the server lost is restated, by a Keepalive or the
 * farewell. Mutation check (by hand): Keepalives that don't restate, a farewell that doesn't, and
 * a stop not recorded as in force are each caught.
 *
 * A failure names its seed; [replay] reruns one schedule with its full trace.
 */
class ScheduleInterleavingPropertyTest {
    init {
        initializeE2eeTests()
    }

    @Test
    fun randomSchedulesKeepDeliveryInvariants() {
        val failures =
            try {
                (1..SCHEDULES).mapNotNull { seed -> runSchedule(seed.toLong(), verbose = false) }
            } finally {
                TimeSource.setProvider(DefaultTimeProvider)
            }
        if (failures.isNotEmpty()) {
            fail("${failures.size} of $SCHEDULES schedules failed:\n" + failures.sortedBy { it.length }.take(3).joinToString("\n\n"))
        }
    }

    /** Reruns one schedule with its full trace: `--tests '*ScheduleInterleaving*replay' -Dschedule.seed=<n>`. */
    @Test
    fun replay() {
        val seed = System.getProperty("schedule.seed")?.toLong() ?: return
        try {
            runSchedule(seed, verbose = true)?.let { fail(it) }
        } finally {
            TimeSource.setProvider(DefaultTimeProvider)
        }
    }

    private class Party(val name: String, val driver: SqlDriver) {
        var manager = testE2eeManager(driver)

        /** Message numbers this party has decrypted. */
        val decrypted = mutableSetOf<Int>()

        /** Message numbers whose frame reached the server at least once, addressed to this party. */
        val reachedServer = mutableSetOf<Int>()

        /** Whether this party is sharing with the other: it starts on, and a stop turns it off. */
        var sharing = true

        /** Removed the other party (their session is gone; only the kept outbox remains). */
        var removedPeer = false
    }

    /** A frame on the server in mailbox [token], addressed to [to]. */
    private class Frame(val to: Party, val token: String, val number: Int, val payload: EncryptedMessagePayload)

    private enum class Post { OK, FAILED, LOST, CRASH_AFTER_POST }

    /** Runs one schedule; returns a description of the first broken invariant, or null. */
    private fun runSchedule(
        seed: Long,
        verbose: Boolean,
    ): String? {
        val random = Random(seed)
        val trace = mutableListOf<String>()
        var failure: String? = null
        // The wall clock wanders, backwards too: the outbox must drain in queue order regardless.
        val clock = MockTimeProvider()
        TimeSource.setProvider(clock)
        runTest {
            val alice = Party("alice", createTestSqlDriver())
            val bob = Party("bob", createTestSqlDriver())
            val qr = alice.manager.createInvite("Alice")
            val (init, bobEntry) = bob.manager.processScannedQr(qr, "Bob")
            alice.manager.processKeyExchangeInit(init, "Bob", qr.ekPub)
            val friendId = bobEntry.id
            bob.manager.removeFromOutbox(friendId, init.msgId) // the KeyExchangeInit, delivered above

            fun peer(p: Party) = if (p === alice) bob else alice

            val server = mutableListOf<Frame>() // arrival order
            val everPosted = mutableListOf<Frame>()
            val numberOf = mutableMapOf<String, Int>() // msgId -> message number
            val seqOf = mutableMapOf<String, Long>() // msgId -> sendSeq
            var nextNumber = 0
            val lostByServer = mutableSetOf<Int>() // posted, then lost by the server: the outbox entry goes with them
            var generation = 1 // the store generation; each loss is a restore that starts a new one
            val silent = mutableSetOf<Int>() // stops and Keepalives: delivered, but not as a Location

            fun expect(
                ok: Boolean,
                what: () -> String,
            ) {
                if (!ok && failure == null) {
                    failure = "seed $seed: ${what()}\ntrace:\n" + (if (verbose) trace else trace.takeLast(40)).joinToString("\n")
                }
            }

            suspend fun session(p: Party) = p.manager.getFriend(friendId)!!.session

            /**
             * The server takes a PUT; like the real one it is idempotent per msgId while stored.
             * Sometimes it lands ahead of the frame posted before it (postedAt ties): only within
             * an epoch, since a mailbox holds the transition message (seq 1) only after the rest.
             */
            fun post(frame: Frame) {
                if (server.any { it.token == frame.token && it.payload.msgId == frame.payload.msgId }) {
                    // Already stored.
                } else if ((seqOf[frame.payload.msgId] ?: 0) > 1 && random.nextInt(5) == 0) {
                    val previous = server.indexOfLast { it.token == frame.token }
                    val swappable = previous >= 0 && (seqOf[server[previous].payload.msgId] ?: 0) > 1
                    if (swappable) server.add(previous, frame) else server.add(frame)
                } else {
                    server.add(frame)
                }
                everPosted.add(frame)
                frame.to.reachedServer.add(frame.number)
            }

            suspend fun deliver(
                to: Party,
                frames: List<Frame>,
                ackLost: Boolean,
            ) {
                val before = session(to)
                val result =
                    to.manager.processBatch(friendId, before.recvToken.toHex(), frames.map { it.payload })
                        ?: return expect(false) { "${to.name} lost its friend" }
                val numbers = result.decryptedLocations.map { it.lat.toInt() }
                trace += "  ${to.name} got ${frames.map { it.number }} -> decrypted $numbers"
                for (n in numbers) {
                    expect(everPosted.any { it.to === to && it.number == n }) { "${to.name} decrypted unsent #$n" }
                    expect(to.decrypted.add(n)) { "${to.name} decrypted #$n twice" }
                }
                val after = session(to)
                expect(after.skippedMessageKeys.size <= MAX_SKIPPED_KEYS) { "skipped keys ${after.skippedMessageKeys.size}" }
                if (frames.all { it.number in to.decrypted && it.number !in numbers }) {
                    // Every frame was one already decrypted.
                    expect(numbers.isEmpty() && after == before) { "${to.name}: replay of ${frames.map { it.number }} changed the session" }
                }
                // Stops and Keepalives carry no number to decrypt: one counts once it is processed
                // (acked as delivered, not as a replay of one already counted).
                for (f in frames) if (f.number in silent && f.payload.msgId in result.processedIds) to.decrypted.add(f.number)
                if (!ackLost) server.removeAll { f -> f.token == before.recvToken.toHex() && f.payload.msgId in result.processedIds }
            }

            /** LocationClient.deliverInOrder: post in order, stop at the first failure. False if it stopped. */
            suspend fun drainOutbox(
                from: Party,
                outcome: () -> Post,
            ): Boolean {
                for (entry in from.manager.getOutbox(friendId)) {
                    val payload = entry.payload as? EncryptedMessagePayload ?: continue
                    val n = numberOf.getValue(payload.msgId)
                    val frame = Frame(peer(from), entry.token, n, payload)
                    val o = outcome()
                    trace += "  ${from.name} post #$n: $o"
                    when (o) {
                        Post.FAILED -> return false
                        Post.LOST -> {
                            // Acknowledged, then lost in a restore: a new generation from now on.
                            lostByServer.add(n)
                            from.manager.removeFromOutbox(friendId, entry.msgId, "g$generation")
                            generation++
                        }
                        Post.CRASH_AFTER_POST -> {
                            post(frame)
                            from.manager = testE2eeManager(from.driver)
                            return false
                        }
                        Post.OK -> {
                            post(frame)
                            from.manager.removeFromOutbox(friendId, entry.msgId, "g$generation")
                        }
                    }
                }
                return true
            }

            /** LocationClient.refreshKeptFrames: re-PUT kept frames from an older store generation. */
            suspend fun reputKept(from: Party) {
                for (kept in from.manager.getDeliveredKeptFrames()) {
                    val payload = kept.message.payload as? EncryptedMessagePayload ?: continue
                    if (kept.generation == "g$generation") continue
                    val n = numberOf.getValue(payload.msgId)
                    trace += "  ${from.name} re-PUT kept #$n"
                    post(Frame(peer(from), kept.message.token, n, payload))
                    from.manager.setKeptFrameGeneration(friendId, kept.message.msgId, "g$generation")
                }
            }

            fun chaoticPost(): Post =
                when (random.nextInt(12)) {
                    0, 1 -> Post.FAILED
                    2 -> Post.LOST
                    3 -> Post.CRASH_AFTER_POST
                    else -> Post.OK
                }

            // Every message's ts is 1000 + its number, so a stop is later than every Location before
            // it and a Location later than every stop before it (§5.7.2).
            suspend fun createMessage(
                p: Party,
                plaintext: (Int) -> MessagePlaintext = { n -> MessagePlaintext.Location(n.toDouble(), 0.0, 1.0, 1_000L + n) },
            ) {
                val n = nextNumber++
                val pt = plaintext(n)
                val (payload, sent) = p.manager.encryptAndAdvance(friendId, pt)
                numberOf[payload.msgId] = n
                seqOf[payload.msgId] = sent.sendSeq
                if (pt !is MessagePlaintext.Location) silent.add(n)
                trace += "${p.name} send #$n (seq ${sent.sendSeq}) $pt"
            }

            /** What LocationClient sends to a friend: a Location while sharing, else a Keepalive restating the stop. */
            suspend fun createRoutine(p: Party) =
                if (p.sharing) {
                    createMessage(p)
                } else {
                    val stopped = p.manager.getStopInForce(friendId)
                    createMessage(p) { MessagePlaintext.Keepalive(stopped = stopped) }
                }

            /** Removes the peer, with the farewell LocationClient.removeFriend sends. */
            suspend fun remove(p: Party) {
                val n = nextNumber
                val farewell =
                    if (p.sharing) {
                        MessagePlaintext.StoppedSharing(1_000L + n)
                    } else {
                        p.manager.getStopInForce(friendId)?.let { MessagePlaintext.StoppedSharing(it) }
                    }
                val before = p.manager.getOutbox(friendId).map { it.msgId }.toSet()
                p.manager.deleteFriendKeepingOutbox(friendId, farewell)
                p.manager.getOutbox(friendId).filter { it.msgId !in before }.forEach { entry ->
                    numberOf[entry.msgId] = nextNumber++
                    seqOf[entry.msgId] = 0
                    silent.add(numberOf.getValue(entry.msgId))
                }
                p.sharing = false
                p.removedPeer = true
                trace += "${p.name} removes ${peer(p).name} (farewell $farewell)"
            }

            suspend fun send(p: Party): Boolean {
                // WAL safety: a stuck outbox blocks a new message until it drains.
                if (!drainOutbox(p, ::chaoticPost)) return false
                createRoutine(p)
                return true
            }

            /** One poll: the first [page] frames of the mailbox p reads, maybe handed over shuffled. */
            suspend fun poll(
                p: Party,
                page: Int,
                shuffle: Boolean,
                ackLost: Boolean,
            ) {
                if (p.removedPeer) return
                val token = session(p).recvToken.toHex()
                val waiting = server.filter { it.to === p && it.token == token }.take(page)
                if (waiting.isEmpty()) return
                deliver(p, if (shuffle) waiting.shuffled(random) else waiting, ackLost)
            }

            repeat(random.nextInt(MIN_STEPS, MAX_STEPS)) {
                if (failure != null) return@repeat
                clock.advanceSeconds(random.nextInt(-120, 121).toLong())
                val p = if (random.nextBoolean()) alice else bob
                if (p.removedPeer) {
                    // Only the kept outbox is left: it drains, and re-PUTs on a new generation.
                    trace += "${p.name} (removed peer) drains"
                    if (random.nextBoolean()) drainOutbox(p, ::chaoticPost) else reputKept(p)
                    return@repeat
                }
                when (random.nextInt(112)) {
                    in 0..39 -> {
                        if (send(p)) drainOutbox(p, ::chaoticPost)
                    }
                    in 40..69 -> {
                        val ackLost = random.nextInt(8) == 0
                        trace += "${p.name} poll${if (ackLost) " (ack lost)" else ""}"
                        poll(p, page = random.nextInt(1, 8), shuffle = true, ackLost = ackLost)
                    }
                    in 70..79 -> {
                        // The server (or anyone who saw it) replays a frame already decrypted.
                        val old = everPosted.filter { it.to === p && it.number in p.decrypted }.randomOrNull(random) ?: return@repeat
                        trace += "${p.name} replayed #${old.number}"
                        deliver(p, listOf(old), ackLost = false)
                    }
                    in 80..85 -> {
                        trace += "${p.name} retry outbox"
                        drainOutbox(p, ::chaoticPost)
                    }
                    in 86..89 -> {
                        trace += "${p.name} checks the store generation"
                        reputKept(p)
                    }
                    in 90..93 -> {
                        // A message created without draining the outbox first, as LocationClient
                        // does for a StoppedSharing (#369): several entries can be queued at once.
                        createRoutine(p)
                        if (random.nextBoolean()) drainOutbox(p, ::chaoticPost)
                    }
                    in 100..107 -> {
                        // Stop sharing (queued without draining, like LocationClient) or resume (the
                        // next routine message is a Location).
                        if (p.sharing) {
                            p.sharing = false
                            createMessage(p) { n -> MessagePlaintext.StoppedSharing(1_000L + n) }
                            if (random.nextBoolean()) drainOutbox(p, ::chaoticPost)
                        } else {
                            p.sharing = true
                            trace += "${p.name} resumes sharing"
                        }
                    }
                    in 108..109 -> {
                        if (alice.removedPeer || bob.removedPeer || random.nextInt(4) != 0) return@repeat
                        remove(p)
                        if (random.nextBoolean()) drainOutbox(p, ::chaoticPost)
                    }
                    in 94..99, in 110..111 -> {
                        trace += "${p.name} restart"
                        p.manager = testE2eeManager(p.driver)
                    }
                }
            }
            if (failure != null) return@runTest

            // Repair the network: drain both outboxes, read every mailbox until nothing changes. A
            // poll reads only the current recvToken, so a backlog across several epochs takes a
            // round per epoch boundary.
            trace += "-- quiesce"

            suspend fun quiesceState() =
                listOf(alice, bob).map { p ->
                    listOf(if (p.removedPeer) null else session(p).recvToken.toHex(), p.decrypted.size, p.manager.getOutbox(friendId).size)
                } + server.size
            var rounds = 0
            do {
                val before = quiesceState()
                for (p in listOf(alice, bob)) reputKept(p)
                for (p in listOf(alice, bob)) drainOutbox(p) { Post.OK }
                for (p in listOf(alice, bob)) poll(p, page = 50, shuffle = false, ackLost = false)
                rounds++
            } while (quiesceState() != before && rounds < MAX_QUIESCE_ROUNDS)
            expect(rounds < MAX_QUIESCE_ROUNDS) { "the network didn't settle in $MAX_QUIESCE_ROUNDS rounds" }
            for (p in listOf(alice, bob)) {
                if (p.removedPeer) continue // it no longer reads anything
                val missing = p.reachedServer - p.decrypted
                expect(missing.isEmpty()) { "${p.name} never decrypted ${missing.sorted()} (decrypted ${p.decrypted.sorted()})" }
            }
            // Nothing is taken off an outbox unsent except what the server lost: a CancelPut that
            // deleted a message the peer hadn't received would show up here, and nowhere above.
            val neverSent = numberOf.values.toSet() - lostByServer - alice.reachedServer - bob.reachedServer
            expect(neverSent.isEmpty()) { "messages ${neverSent.sorted()} left an outbox without ever reaching the server" }

            // Each side shows the other's sharing state, once the sender's next routine message (a
            // Location while sharing, else a Keepalive restating the stop; after a removal, nothing
            // more) has gone through: a stop lost on the way is restated, a lost resume superseded.
            for (p in listOf(alice, bob)) {
                if (!p.removedPeer) {
                    createRoutine(p)
                    drainOutbox(p) { Post.OK }
                }
                poll(peer(p), page = 50, shuffle = false, ackLost = false)
                if (peer(p).removedPeer) continue
                val view = peer(p).manager.getFriend(friendId)!!
                if (view.lastTs == null) continue // never had a Location from them: no pin to show
                expect((view.stoppedAtTs != null) == !p.sharing) {
                    "${peer(p).name} shows ${p.name} as ${if (view.stoppedAtTs != null) "stopped" else "sharing"}, but ${p.name} is " +
                        (if (p.sharing) "sharing" else "not sharing") + (if (p.removedPeer) " (removed)" else "")
                }
            }
            if (alice.removedPeer || bob.removedPeer) return@runTest

            // And the session still works both ways.
            for (p in listOf(alice, bob)) {
                val n = nextNumber
                drainOutbox(p) { Post.OK }
                createMessage(p)
                drainOutbox(p) { Post.OK }
                poll(peer(p), page = 50, shuffle = false, ackLost = false)
                expect(n in peer(p).decrypted) { "${peer(p).name} could not decrypt a fresh message #$n after the schedule" }
            }
        }
        if (verbose) println(trace.joinToString("\n"))
        return failure
    }

    private companion object {
        const val SCHEDULES = 300
        const val MIN_STEPS = 40
        const val MAX_STEPS = 160
        const val MAX_QUIESCE_ROUNDS = 200
    }
}
