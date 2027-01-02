package net.af0.where

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MirroredMailboxStoreTest {
    private val dir: Path = Files.createTempDirectory("mirror")
    private val sqlite = SqliteMailboxState(dir.resolve("mailbox.db"))
    private val dynamo = FlakyStore(InMemoryMailboxState())

    /** Stands in for DynamoDB; can be made to fail before or after the operation took effect. */
    private class FlakyStore(val real: InMemoryMailboxState) : MailboxStore by real {
        var failBefore = false
        var failAfter = false

        private fun <T> flaky(op: () -> T): T {
            if (failBefore) error("before")
            return op().also { if (failAfter) error("after") }
        }

        override fun postResult(
            token: String,
            payload: JsonElement,
            msgId: String?,
        ) = flaky { real.postResult(token, payload, msgId) }

        override fun deleteByIds(
            token: String,
            msgIds: List<String>,
        ) = flaky { real.deleteByIds(token, msgIds) }
    }

    private fun mirror(serveSqlite: Boolean) = MirroredMailboxStore(dynamo, sqlite, serveSqlite, recheckDelayMs = 20)

    private fun breakSqlite() = sql("ALTER TABLE messages RENAME TO gone")

    private fun repairSqlite() = sql("ALTER TABLE gone RENAME TO messages")

    private fun sql(statement: String) =
        DriverManager.getConnection("jdbc:sqlite:${dir.resolve("mailbox.db")}").use { c ->
            c.createStatement().use { it.execute(statement) }
        }

    private fun json(s: String): JsonElement = JsonPrimitive(s)

    @AfterTest
    fun cleanUp() {
        sqlite.close()
        dir.toFile().deleteRecursively()
    }

    @Test
    fun `posts and acks reach both stores in either mode`() {
        for (serveSqlite in listOf(false, true)) {
            val store = mirror(serveSqlite)
            val t = "t-$serveSqlite"
            assertEquals(PostResult.STORED, store.postResult(t, json("a"), "a"))
            assertEquals(PostResult.DUPLICATE, store.postResult(t, json("a"), "a"))
            store.post(t, json("b"), "b")
            store.post(t, json("c"), "c")
            assertEquals(1, store.deleteByIds(t, listOf("a")))
            assertTrue(store.deleteById(t, "b"))
            assertEquals(listOf(json("c")), store.drain(t))
            assertEquals(listOf(json("c")), dynamo.drain(t))
            assertEquals(listOf(json("c")), sqlite.drain(t))
            store.awaitComparisons()
            assertEquals(MirroredMailboxStore.Counts(1, 0, 0, 0, 0, 0, 0), store.counts)
            assertEquals(dynamo.generation, store.generation)
        }
    }

    @Test
    fun `in shadow a broken SQLite changes nothing for clients, and is counted`() {
        val store = mirror(serveSqlite = false)
        breakSqlite()
        assertEquals(PostResult.STORED, store.postResult("t", json("a"), "a"))
        assertEquals(1, store.drain("t")?.size)
        assertEquals(1, store.deleteByIds("t", listOf("a")))
        store.evict()
        store.awaitComparisons()
        assertEquals(3, store.counts.failedWrites)
        assertEquals(1, store.counts.failedComparisons)
        repairSqlite()
    }

    @Test
    fun `serving SQLite, a post is only acknowledged once it is in both, whichever fails`() {
        val store = mirror(serveSqlite = true)
        dynamo.failBefore = true
        assertFailsWith<IllegalStateException> { store.post("t", json("a"), "a") }
        assertEquals(emptyList(), sqlite.drain("t")) // never readable without DynamoDB having it
        dynamo.failBefore = false

        dynamo.failAfter = true
        assertFailsWith<IllegalStateException> { store.post("t", json("a"), "a") }
        dynamo.failAfter = false

        breakSqlite()
        assertFailsWith<java.sql.SQLException> { store.post("t", json("a"), "a") }
        assertFailsWith<java.sql.SQLException> { store.drain("t") }
        repairSqlite()

        // The client's retry: DynamoDB has it already, and SQLite still gets it.
        assertTrue(store.post("t", json("a"), "a"))
        assertEquals(listOf(json("a")), sqlite.drain("t"))
        assertEquals(listOf(json("a")), dynamo.drain("t"))
    }

    @Test
    fun `serving SQLite, a failed ack leaves the message to be acked again`() {
        val store = mirror(serveSqlite = true)
        store.post("t", json("a"), "a")
        dynamo.failAfter = true
        assertFailsWith<IllegalStateException> { store.deleteByIds("t", listOf("a")) }
        dynamo.failAfter = false
        assertEquals(listOf(json("a")), store.drain("t"))
        assertEquals(1, store.deleteByIds("t", listOf("a")))
        assertEquals(emptyList(), dynamo.drain("t"))
    }

    @Test
    fun `a message SQLite lacks is found, in either mode, and counted once`() {
        for (serveSqlite in listOf(false, true)) {
            val store = mirror(serveSqlite)
            val t = "t-$serveSqlite"
            store.post(t, json("a"), "a")
            store.post(t, json("b"), "b")
            sqlite.deleteById(t, "a")
            repeat(3) {
                store.drain(t)
                store.awaitComparisons()
            }
            assertEquals(1, store.counts.missing)
            assertEquals(0, store.counts.extra)
        }
    }

    @Test
    fun `extras and a different order are told apart from a loss`() {
        val store = mirror(serveSqlite = false)
        store.post("extra", json("a"), "a")
        dynamo.deleteById("extra", "a")
        store.drain("extra")
        listOf("a", "b").forEach { dynamo.post("order", json(it), it) }
        listOf("b", "a").forEach { sqlite.post("order", json(it), it) }
        store.drain("order")
        store.awaitComparisons()
        assertEquals(MirroredMailboxStore.Counts(2, 0, 1, 1, 0, 0, 0), store.counts)
    }

    @Test
    fun `a full page that SQLite's extras push back is not taken for a loss`() {
        val store = mirror(serveSqlite = false)
        repeat(5) { sqlite.post("t", json("extra$it"), "extra$it") }
        repeat(MAX_MESSAGES_PER_POLL + 10) { store.post("t", json("m$it"), "m$it") }
        store.drain("t")
        store.awaitComparisons()
        assertEquals(0, store.counts.missing)
    }

    @Test
    fun `a difference that is gone by the recheck does not count`() {
        val store = MirroredMailboxStore(dynamo, sqlite, serveSqlite = false, recheckDelayMs = 300)
        dynamo.post("t", json("a"), "a")
        store.drain("t")
        Thread.sleep(100)
        sqlite.post("t", json("a"), "a")
        store.awaitComparisons()
        assertEquals(MirroredMailboxStore.Counts(1, 0, 0, 0, 0, 0, 0), store.counts)
    }

    /**
     * Random posts, retries, acks, polls, sweeps, restarts and time jumps, on both SQLite and the
     * in-memory store: every answer must be the same. Rerun one with -Dstore.seed=n, more with
     * -Dstore.seeds=n.
     */
    @Test
    fun `SQLite answers like the in-memory store on random histories`() {
        val only = System.getProperty("store.seed")?.toInt()
        for (seed in if (only != null) only..only else 0 until (System.getProperty("store.seeds")?.toInt() ?: 60)) {
            runHistory(seed)
        }
    }

    private fun runHistory(seed: Int) {
        val random = Random(seed)
        var now = 1_800_000_000_000L
        val path = dir.resolve("history-$seed.db")
        val expected = InMemoryMailboxState(clock = { now })

        fun open() = SqliteMailboxState(path, clock = { now })
        var actual = open()
        val log = mutableListOf<String>()

        fun <T> same(
            what: String,
            op: (MailboxStore) -> T,
        ) {
            log.add(what)
            assertEquals(op(expected), op(actual), "seed $seed, after:\n${log.takeLast(40).joinToString("\n")}")
        }

        fun token() = "s$seed-${random.nextInt(3)}"

        fun id() = "m${random.nextInt(25)}"
        try {
            repeat(400) { step ->
                when (random.nextInt(100)) {
                    in 0..44 -> {
                        val (t, id) = token() to id()
                        // A different payload each time shows which of two posts was kept.
                        val body = """{"type":"${if (random.nextBoolean()) SESSION_FRAME_TYPE else "other"}","n":$step,"s":"é\u0000\"'"}"""
                        val payload = kotlinx.serialization.json.Json.parseToJsonElement(body.replace("\u0000", "\\u0000"))
                        same("post $t $id") { it.postResult(t, payload, id) }
                    }
                    in 45..59 -> {
                        val (t, id) = token() to id()
                        // Not its result, which may count an expired message not yet swept.
                        same("ack $t $id") { s ->
                            s.deleteById(t, id)
                            s.drain(t)
                        }
                    }
                    in 60..69 -> {
                        val t = token()
                        val ids = List(random.nextInt(8)) { id() }
                        same("acks $t $ids") { s ->
                            s.deleteByIds(t, ids)
                            s.drain(t)
                        }
                    }
                    in 70..89 -> token().let { t -> same("poll $t") { s -> s.drain(t) } }
                    in 90..92 -> same("sweep") { it.evict() }
                    in 93..95 -> {
                        log.add("restart")
                        actual.close()
                        actual = open()
                    }
                    else -> {
                        val hours = listOf(1L, 24, 24 * 6, 24 * 7, 24 * 30).random(random)
                        // Expiry is in whole seconds in SQLite: stay off the edges.
                        now += hours * 3_600_000 + 1_500
                        log.add("$hours h pass")
                    }
                }
                now++
            }
        } finally {
            actual.close()
        }
    }
}
