package net.af0.where

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import net.af0.where.db.WhereDatabase
import net.af0.where.e2ee.E2eeManager
import net.af0.where.e2ee.LocationClient
import net.af0.where.e2ee.MailboxClient
import net.af0.where.e2ee.MailboxPayload
import net.af0.where.e2ee.ReportsStoreGeneration
import net.af0.where.e2ee.ServerException
import net.af0.where.e2ee.TimeProvider
import net.af0.where.e2ee.TimeSource
import net.af0.where.e2ee.discoveryToken
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The move from DynamoDB to SQLite, rehearsed: the stores are opened from the environment as in
 * production ([openMailboxStore]) against DynamoDB Local, and real clients ([LocationClient]) keep
 * sharing through them.
 */
class MailboxStoreRolloutTest {
    companion object {
        private val container =
            GenericContainer(DockerImageName.parse("amazon/dynamodb-local:latest"))
                .withExposedPorts(8000)
                .waitingFor(Wait.forListeningPort())
                .apply { start() }

        private val DYNAMO = emptyMap<String, String>()
        private val SHADOW = mapOf("MAILBOX_STORE" to "dynamo", "MAILBOX_MIRROR" to "sqlite")
        private val SERVING = mapOf("MAILBOX_STORE" to "sqlite", "MAILBOX_MIRROR" to "dynamo")
        private val ALONE = mapOf("MAILBOX_STORE" to "sqlite")
    }

    private val dir: Path = Files.createTempDirectory("rollout")

    @AfterTest
    fun cleanUp() {
        TimeSource.setProvider(offsetClock(0))
        dir.toFile().deleteRecursively()
    }

    private fun offsetClock(offsetMs: Long) =
        object : TimeProvider {
            override fun currentTimeMillis() = System.currentTimeMillis() + offsetMs

            override fun currentTimeSeconds() = currentTimeMillis() / 1000

            override fun formatLocalTime(seconds: Long) = "$seconds"
        }

    /** One server's storage over its life: [stage] is the configuration of its last deploy. */
    private inner class Deployment(name: String) : AutoCloseable {
        var offsetMs = 0L
        var stage = DYNAMO
            private set
        private val volume = Files.createDirectories(dir.resolve(name))
        private val backup = Files.createDirectories(dir.resolve("$name-backup"))

        // DynamoDB Local keeps a separate database per access key.
        private val base =
            mapOf(
                "AWS_ACCESS_KEY_ID" to "k" + name.filter(Char::isLetterOrDigit),
                "AWS_SECRET_ACCESS_KEY" to "x",
                "AWS_REGION" to "eu-central-1",
                "AWS_ENDPOINT_URL_DYNAMODB" to "http://${container.host}:${container.getMappedPort(8000)}",
                "MAILBOX_SQLITE_PATH" to "${volume.resolve("mailbox.db")}",
            )
        var store: MailboxStore = open()
            private set

        private fun open() =
            openMailboxStore(base + stage, clock = { System.currentTimeMillis() + offsetMs }) { throw AssertionError("did not start", it) }
                .also { if (it is StartingMailboxStore) it.awaitOpen(60_000) }

        /** Stops the server, and starts it again with [next]. */
        fun deploy(next: Map<String, String> = stage) {
            store.close()
            stage = next
            store = open()
        }

        private fun files(from: Path) = Files.list(from).use { it.toList() }.filter { it.fileName.toString().startsWith("mailbox.db") }

        fun takeBackup() {
            store.close()
            files(backup).forEach(Files::delete)
            files(volume).forEach { Files.copy(it, backup.resolve(it.fileName), StandardCopyOption.REPLACE_EXISTING) }
            store = open()
        }

        /** A new volume, with the last backup restored if [restore]; the generation file isn't part of it. */
        fun loseVolume(restore: Boolean) {
            store.close()
            files(volume).forEach(Files::delete)
            if (restore) {
                files(backup).filter { !it.fileName.toString().endsWith(SqliteMailboxState.GENERATION_FILE_SUFFIX) }
                    .forEach { Files.copy(it, volume.resolve(it.fileName)) }
            }
            store = open()
        }

        /** [block] runs with something that isn't a database in its place, as if it couldn't be read for a while. */
        fun withUnreadableDatabase(block: () -> Unit) {
            store.close()
            val db = volume.resolve("mailbox.db")
            val aside = volume.resolve("aside")
            Files.move(db, aside)
            Files.write(db, ByteArray(8192) { 7 })
            block()
            store.close()
            files(volume).filter { !it.fileName.toString().endsWith(SqliteMailboxState.GENERATION_FILE_SUFFIX) }.forEach(Files::delete)
            Files.move(aside, db)
        }

        /** The server writes to DynamoDB and dies before SQLite (possible only while both are written). */
        fun dieAfterDynamoWrite(write: (MailboxStore) -> Unit) {
            store.close()
            openMailboxStore(base + mapOf("MAILBOX_SQLITE_PATH" to "$volume/none"), clock = { System.currentTimeMillis() + offsetMs })
                .use(write)
            store = open()
        }

        override fun close() = store.close()
    }

    /**
     * The network between clients and [server], with faults from [random] while [chaos] is on. Also
     * keeps the server to its promise: [pending] is what was acknowledged and not acked since.
     */
    private class Network(
        val server: Deployment,
        val random: Random,
    ) : MailboxClient, ReportsStoreGeneration {
        private val json =
            Json {
                classDiscriminator = "type"
                encodeDefaults = true
            }
        var chaos = false
        val pending = mutableSetOf<Pair<String, String>>()
        private val acked = mutableSetOf<Pair<String, String>>()
        var crashes = 0

        private val writesBoth get() = "MAILBOX_MIRROR" in server.stage

        private fun <T> request(op: (MailboxStore) -> T): T {
            if (chaos) {
                when (random.nextInt(40)) {
                    0 -> throw ServerException(503, "lost request")
                    1 -> {
                        op(server.store)
                        throw ServerException(500, "lost response")
                    }
                    2 -> {
                        crashes++
                        if (writesBoth) server.dieAfterDynamoWrite { op(it) } else server.deploy()
                        throw ServerException(500, "crashed")
                    }
                }
            }
            return op(server.store)
        }

        override suspend fun postReportingGeneration(
            baseUrl: String,
            token: String,
            payload: MailboxPayload,
        ): String? {
            val element = json.encodeToJsonElement(MailboxPayload.serializer(), payload)
            val result = request { it.postResult(token, element, payload.msgId) }
            if (result == PostResult.REJECTED) throw ServerException(429, "rejected")
            // A duplicate is as much of a promise: it may be the retry of a post that failed halfway.
            if (token to payload.msgId !in acked) pending.add(token to payload.msgId)
            return server.store.generation
        }

        override suspend fun pollReportingGeneration(
            baseUrl: String,
            token: String,
        ): Pair<List<MailboxPayload>, String?> {
            val messages = request { it.drain(token) } ?: throw ServerException(429, "rejected")
            return messages.map { json.decodeFromJsonElement(MailboxPayload.serializer(), it) } to server.store.generation
        }

        override suspend fun ackIds(
            baseUrl: String,
            token: String,
            msgIds: List<String>,
        ) {
            msgIds.forEach {
                pending.remove(token to it)
                acked.add(token to it)
            }
            request { it.deleteByIds(token, msgIds) }
        }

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
    }

    private class Phone(network: MailboxClient) {
        val manager =
            E2eeManager(JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { WhereDatabase.Schema.create(it) })
        val client = LocationClient("http://server", manager, network)
        val seen = mutableSetOf<Double>()

        suspend fun poll() = client.poll().forEach { seen.add(it.lat) }
    }

    private suspend fun pair(
        network: Network,
        alice: Phone,
        bob: Phone,
    ) {
        val qr = alice.manager.createInvite("Alice")
        val (init, _) = bob.manager.processScannedQr(qr, "Bob")
        val token = qr.discoveryToken().toHex()
        network.post("", token, init)
        val received = network.poll("", token).single() as net.af0.where.e2ee.KeyExchangeInitPayload
        alice.manager.processKeyExchangeInit(received, "Bob", qr.ekPub)!!
        network.ackIds("", token, listOf(received.msgId))
        // The scanner drops a pairing that isn't confirmed within 48 h, which is not what this tests.
        alice.client.sendLocation(0.0, 1.0)
        bob.poll()
        assertTrue(bob.manager.listFriends().single().isConfirmed)
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    /** What can happen to the server at each stage, and the stages it can go to next. */
    private fun disrupt(
        server: Deployment,
        random: Random,
        losses: () -> Unit,
    ): String {
        val stages = listOf(DYNAMO, SHADOW, SERVING, ALONE)
        return when (val stage = server.stage) {
            DYNAMO -> if (random.nextInt(3) == 0) "restart".also { server.deploy() } else "shadow".also { server.deploy(SHADOW) }
            SHADOW, SERVING ->
                when (random.nextInt(8)) {
                    0 -> "restart".also { server.deploy() }
                    1 -> "backup".also { server.takeBackup() }
                    2 -> "lose volume".also { server.loseVolume(restore = false) }
                    3 -> "restore".also { server.loseVolume(restore = true) }
                    4 -> "roll back".also { server.deploy(if (stage == SHADOW) DYNAMO else SHADOW) }
                    5 -> "back to DynamoDB alone".also { server.deploy(DYNAMO) }
                    else -> stages[stages.indexOf(stage) + 1].let { "on to $it".also { _ -> server.deploy(it) } }
                }
            else ->
                when (random.nextInt(4)) {
                    0 -> "backup".also { server.takeBackup() }
                    1 -> {
                        // The one case that loses acknowledged posts: clients must heal by themselves.
                        // Backups are seconds old in production; here as old as the last one taken.
                        losses()
                        "backup and restore".also { server.loseVolume(restore = true) }
                    }
                    else -> "restart".also { server.deploy() }
                }
        }
    }

    /**
     * Two pairs of friends share through a server that goes through the whole move, back and forth,
     * with crashes, lost requests and responses, lost volumes and restores. Afterwards every
     * friendship must still work in both directions, without a re-pair, and no acknowledged post may
     * be gone. Rerun one with -Drollout.seed=n, more with -Drollout.seeds=n.
     */
    @Test
    fun `sessions survive the move, in any order of stages and failures`() {
        initializeLibsodium()
        val only = System.getProperty("rollout.seed")?.toInt()
        val first = System.getProperty("rollout.first")?.toInt() ?: 0
        val seeds = if (only != null) only..only else first until first + (System.getProperty("rollout.seeds")?.toInt() ?: 12)
        val reached = mutableMapOf<Map<String, String>, Int>()
        var crashes = 0
        for (seed in seeds) {
            runBlocking { crashes += runRollout(seed) { reached.merge(it, 1, Int::plus) } }
        }
        println("Rollouts: ${seeds.count()}, last stages: $reached, crashes: $crashes")
    }

    private suspend fun runRollout(
        seed: Int,
        ended: (Map<String, String>) -> Unit,
    ): Int {
        val random = Random(seed)
        val log = mutableListOf<String>()
        Deployment("seed$seed-${Random.nextInt(1_000_000)}").use { server ->
            val network = Network(server, random)
            val pairs = List(2) { Phone(network) to Phone(network) }
            val phones = pairs.flatMap { it.toList() }
            try {
                TimeSource.setProvider(offsetClock(0))
                pairs.forEach { (a, b) -> pair(network, a, b) }
                var lat = 0.0
                var lost = false

                fun checkPromises() {
                    if (lost) return
                    // Whichever store serves now has every post that was acknowledged and never acked.
                    for ((token, ids) in network.pending.groupBy({ it.first }, { it.second })) {
                        val there = server.store.drain(token)!!.map { it.toString() }
                        if (there.size == MAX_MESSAGES_PER_POLL) continue
                        for (id in ids) assertTrue(there.any { id in it }, "an acknowledged post is gone")
                    }
                }
                repeat(12) {
                    network.chaos = true
                    repeat(random.nextInt(5, 25)) {
                        val phone = phones.random(random)
                        // A failed send stays in the phone's outbox, as in the app.
                        if (random.nextInt(3) == 0) {
                            lat += 0.001
                            runCatching { phone.client.sendLocation(lat, 1.0) }
                        } else {
                            runCatching { phone.poll() }
                        }
                    }
                    network.chaos = false
                    checkPromises()
                    if (random.nextInt(4) == 0) {
                        server.offsetMs += random.nextLong(1, 48) * 3_600_000
                        TimeSource.setProvider(offsetClock(server.offsetMs))
                        log.add("time passes: now +${server.offsetMs / 3_600_000} h")
                    }
                    log.add(
                        disrupt(server, random) {
                            lost = true
                            network.pending.clear()
                        },
                    )
                    checkPromises()
                }

                // Everyone back online, each way, a few rounds for anything to heal.
                for ((a, b) in pairs) {
                    for ((from, to) in listOf(a to b, b to a)) {
                        var arrived = false
                        for (round in 0 until 8) {
                            // Clients send a friend they hear nothing from only every 5 min.
                            server.offsetMs += 6 * 60_000
                            TimeSource.setProvider(offsetClock(server.offsetMs))
                            lat += 0.001
                            from.client.sendLocation(lat, 1.0)
                            repeat(2) { phones.forEach { it.poll() } }
                            if (lat in to.seen) {
                                arrived = true
                                break
                            }
                        }
                        if (!arrived) {
                            for ((who, phone) in listOf("sender" to from, "reader" to to)) {
                                log.add("$who: ${phone.manager.listFriends().map { "stale=${it.isStale}" }}")
                                log.addAll(phone.manager.diagnosticLog.value.take(12))
                            }
                        }
                        assertTrue(arrived, "a friendship no longer works")
                    }
                }
                ended(server.stage)
                return network.crashes
            } catch (e: Throwable) {
                throw AssertionError("rollout seed $seed: ${e.message}\n${log.joinToString("\n")}", e)
            }
        }
    }

    // -- The steps one by one --

    private val frame = Json.parseToJsonElement("""{"type":"x"}""")

    @Test
    fun `a SQLite store that replaced DynamoDB is never given up for it`() {
        Deployment("replaced").use { server ->
            server.deploy(SHADOW)
            server.deploy(SERVING)
            server.deploy(ALONE)
            server.store.post("t", frame, "only-sqlite")
            server.store.close()
            for (stage in listOf(DYNAMO, SHADOW, SERVING)) {
                assertFailsWith<IllegalStateException>("$stage") { server.deploy(stage) }
            }
            server.deploy(ALONE)
            assertEquals(1, server.store.drain("t")?.size)
        }
    }

    @Test
    fun `a shadow that missed writes has them when it takes over`() {
        Deployment("missed").use { server ->
            server.deploy(SHADOW)
            server.deploy(DYNAMO) // e.g. a rollback: SQLite stays on the volume and sees nothing of this
            server.store.post("t", frame, "m")
            server.deploy(SERVING)
            assertIs<StartingMailboxStore>(server.store) // it was checked against DynamoDB first
            assertEquals(1, server.store.drain("t")?.size)
            server.deploy(SERVING)
            assertIs<MirroredMailboxStore>(server.store) // and not again
        }
    }

    @Test
    fun `a restored backup is brought up to date from DynamoDB`() {
        Deployment("restored").use { server ->
            server.deploy(SHADOW)
            server.deploy(SERVING)
            server.takeBackup()
            val generation = server.store.generation
            server.store.post("t", frame, "after-backup")
            server.loseVolume(restore = true)
            assertEquals(1, server.store.drain("t")?.size)
            assertEquals(generation, server.store.generation) // nothing was lost, so nothing to re-PUT
        }
    }

    @Test
    fun `a primary that couldn't be opened during a rollback isn't trusted afterwards`() {
        for (rollback in listOf(SHADOW, DYNAMO)) {
            Deployment("unopened-${rollback.size}").use { server ->
                server.deploy(SHADOW)
                server.deploy(SERVING)
                server.withUnreadableDatabase {
                    server.deploy(rollback)
                    assertIs<DynamoMailboxState>(server.store)
                    server.store.post("t", frame, "m")
                }
                server.deploy(SERVING)
                assertEquals(1, server.store.drain("t")?.size)
            }
        }
    }

    @Test
    fun `a shadow that can't be opened doesn't stop DynamoDB from serving`() {
        Deployment("broken").use { server ->
            server.deploy(SHADOW + ("MAILBOX_SQLITE_PATH" to "/nonexistent/mailbox.db"))
            assertIs<DynamoMailboxState>(server.store)
            assertTrue(server.store.post("t", frame, "m"))
        }
    }
}
