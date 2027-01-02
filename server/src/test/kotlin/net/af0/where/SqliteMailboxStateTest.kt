package net.af0.where

import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteRecursively
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val DAY_MS = 24 * 60 * 60 * 1000L

/** The behaviour cases of [DynamoMailboxStateTest] against SQLite, plus what is specific to it. */
class SqliteMailboxStateTest {
    private val dir: Path = Files.createTempDirectory("sqlite-mailbox")
    private val db: Path = dir.resolve("mailbox.db")
    private val stores = mutableListOf<SqliteMailboxState>()
    private var now = 1_800_000_000_000L

    private fun open(path: Path = db) = SqliteMailboxState(path, clock = { now }).also { stores.add(it) }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest
    fun cleanUp() {
        stores.forEach { it.close() }
        dir.deleteRecursively()
    }

    private fun <T> sql(
        path: Path = db,
        block: (Connection) -> T,
    ): T = DriverManager.getConnection("jdbc:sqlite:$path").use(block)

    private fun exec(
        statement: String,
        path: Path = db,
    ) {
        sql(path) { c -> c.createStatement().use { it.execute(statement) } }
    }

    private fun count(
        from: String,
        path: Path = db,
    ): Int =
        sql(path) { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT count(*) FROM $from").use {
                    it.next()
                    it.getInt(1)
                }
            }
        }

    /** Queues [n] messages behind the store's back: [RATE_LIMIT_MAX_POSTS] is far below the depth cap. */
    private fun fill(
        token: String,
        n: Int,
        expiresAtSec: Long = (now + DAY_MS) / 1000,
    ) = exec(
        "WITH RECURSIVE i(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM i WHERE n < $n) " +
            "INSERT INTO messages (token, msg_id, posted_at, expires_at, payload) " +
            "SELECT '$token', 'fill-' || n, $now, $expiresAtSec, '\"fill\"' FROM i",
    )

    private fun frame(text: String): JsonElement =
        buildJsonObject {
            put("type", SESSION_FRAME_TYPE)
            put("text", text)
        }

    @Test
    fun `messages drain in posted order, stay until acked, and are kept apart by token`() {
        val state = open()
        // All in the same millisecond, with ids that don't sort in posting order.
        val ids = listOf("c", "a", "d", "b")
        ids.forEach { assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive(it), it)) }
        state.post("other", JsonPrimitive("x"), "a")
        assertEquals(ids.map(::JsonPrimitive), state.drain("t"))
        assertEquals(4, state.drain("t")?.size)

        assertTrue(state.deleteById("t", "a"))
        assertEquals(2, state.deleteByIds("t", listOf("c", "b", "b", "missing")))
        assertEquals(listOf<JsonElement>(JsonPrimitive("d")), state.drain("t"))
        assertEquals(1, state.drain("other")?.size)
        assertEquals(emptyList(), state.drain("empty"))
    }

    @Test
    fun `a drain returns at most a page, oldest first`() {
        val state = open()
        repeat(MAX_MESSAGES_PER_POLL + 5) {
            now++
            state.post("t", JsonPrimitive(it), "m$it")
        }
        assertEquals(List(MAX_MESSAGES_PER_POLL) { JsonPrimitive(it) }, state.drain("t"))
    }

    @Test
    fun `a retried msgId is a duplicate, also after the message was read`() {
        val state = open()
        assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive("a"), "m"))
        assertEquals(PostResult.DUPLICATE, state.postResult("t", JsonPrimitive("b"), "m"))
        state.deleteById("t", "m")
        assertEquals(PostResult.DUPLICATE, state.postResult("t", JsonPrimitive("a"), "m"))
        assertEquals(emptyList(), state.drain("t"))
    }

    @Test
    fun `a dedup record counts for exactly its 7 days`() {
        val state = open()
        state.post("t", JsonPrimitive("a"), "m")
        state.deleteById("t", "m")
        now += RECEIVED_IDS_TTL_MS - 1000
        assertEquals(PostResult.DUPLICATE, state.postResult("t", JsonPrimitive("a"), "m"))
        now += 1000
        // No evict() in between: expired records don't count even before they're swept.
        assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive("a"), "m"))
    }

    @Test
    fun `a retry of a message still queued keeps its place once its dedup record is gone`() {
        val state = open()
        state.post("t", frame("first"), "m1")
        now++
        state.post("t", frame("second"), "m2")
        now += RECEIVED_IDS_TTL_MS + 1000
        state.evict()
        assertEquals(0, count("received_ids"))
        assertEquals(PostResult.DUPLICATE, state.postResult("t", frame("changed"), "m1"))
        assertEquals(listOf(frame("first"), frame("second")), state.drain("t"))
        assertEquals(1, count("received_ids"))
    }

    @Test
    fun `session frames are kept for the retention and anything else 7 days`() {
        val state = open()
        state.post("t", frame("f"), "m1")
        state.post("t", JsonPrimitive("other"), "m2")
        now += SHORT_MESSAGE_TTL_MS
        assertEquals(listOf(frame("f")), state.drain("t"))
        now += MAILBOX_TTL_MS - SHORT_MESSAGE_TTL_MS - 1000
        assertEquals(1, state.drain("t")?.size)
        now += 1000
        assertEquals(emptyList(), state.drain("t"))
    }

    @Test
    fun `an expired message not yet swept is replaced`() {
        val state = open()
        state.post("t", JsonPrimitive("old"), "m")
        now += SHORT_MESSAGE_TTL_MS + 1000
        assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive("new"), "m"))
        assertEquals(listOf<JsonElement>(JsonPrimitive("new")), state.drain("t"))
    }

    @Test
    fun `a full queue refuses new messages without a trace, but not retries of queued ones`() {
        val state = open()
        state.post("t", JsonPrimitive("first"), "m1")
        fill("t", MAX_QUEUE_DEPTH - 1)
        exec("DELETE FROM received_ids")
        assertEquals(PostResult.REJECTED, state.postResult("t", JsonPrimitive("x"), "m2"))
        assertEquals(0, count("received_ids"))
        assertEquals(PostResult.DUPLICATE, state.postResult("t", JsonPrimitive("first"), "m1"))
        assertEquals(PostResult.STORED, state.postResult("elsewhere", JsonPrimitive("x"), "m2"))

        state.deleteById("t", "m1")
        assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive("x"), "m2"))
        assertEquals(PostResult.REJECTED, state.postResult("t", JsonPrimitive("x"), "m3"))
    }

    @Test
    fun `expired messages don't count toward the depth cap`() {
        val state = open()
        fill("t", MAX_QUEUE_DEPTH, expiresAtSec = now / 1000)
        assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive("x"), "m"))
    }

    @Test
    fun `a post without a msgId is never deduplicated`() {
        val state = open()
        repeat(2) { assertEquals(PostResult.STORED, state.postResult("t", JsonPrimitive("a"), null)) }
        assertEquals(2, state.drain("t")?.size)
        assertEquals(0, count("received_ids"))
    }

    @Test
    fun `evict removes exactly what has expired, across batches`() {
        val state = open()
        fill("old", 2_500, expiresAtSec = now / 1000)
        state.post("t", JsonPrimitive("live"), "m")
        exec(
            "WITH RECURSIVE i(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM i WHERE n < 2500) " +
                "INSERT INTO received_ids SELECT 'old', 'r' || n, ${now / 1000} FROM i",
        )
        state.evict()
        assertEquals(1, count("messages"))
        assertEquals(1, count("received_ids"))
    }

    @Test
    fun `evict gives space back once much of the file is free`() {
        val state = open()
        assertEquals(2, pragma("auto_vacuum"))
        exec(
            "WITH RECURSIVE i(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM i WHERE n < 10000) " +
                "INSERT INTO messages (token, msg_id, posted_at, expires_at, payload) " +
                "SELECT 'old', 'm' || n, 0, ${now / 1000}, hex(zeroblob(1000)) FROM i",
        )
        val before = pragma("page_count")
        state.evict()
        // One pass releases one batch of pages, plus any pointer-map page that became unneeded.
        assertTrue(before - pragma("page_count") in 1_000..1_010, "released ${before - pragma("page_count")} of $before pages")
    }

    private fun pragma(name: String): Int =
        sql { c ->
            c.createStatement().use { st ->
                st.executeQuery("PRAGMA $name").use {
                    it.next()
                    it.getInt(1)
                }
            }
        }

    @Test
    fun `malformed rows are removed and don't hide the messages behind them`() {
        val state = open()
        exec(
            "WITH RECURSIVE i(n) AS (SELECT 1 UNION ALL SELECT n + 1 FROM i WHERE n < 60) " +
                "INSERT INTO messages (token, msg_id, posted_at, expires_at, payload) " +
                "SELECT 't', 'bad' || n, 0, ${(now + DAY_MS) / 1000}, '{not json' FROM i",
        )
        state.post("t", JsonPrimitive("good"), "m")
        assertEquals(listOf<JsonElement>(JsonPrimitive("good")), state.drain("t"))
        assertEquals(1, count("messages"))
    }

    @Test
    fun `concurrent posts, polls and acks lose nothing`() {
        val state = open()
        val pool = Executors.newFixedThreadPool(8)
        try {
            val posts =
                (0 until 400).map { i ->
                    pool.submit(
                        Callable {
                            state.drain("t${i % 4}")
                            state.postResult("t${i % 4}", JsonPrimitive(i), "m$i").also {
                                if (i % 2 == 0) state.deleteById("t${i % 4}", "m$i")
                            }
                        },
                    )
                }
            assertTrue(posts.all { it.get(30, TimeUnit.SECONDS) == PostResult.STORED })
        } finally {
            pool.shutdownNow()
        }
        assertEquals(200, count("messages"))
        assertEquals(400, count("received_ids"))
    }

    @Test
    fun `a write waits for another process's short write lock`() {
        val state = open()
        sql { litestream ->
            litestream.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val post = pool.submit(Callable { state.postResult("t", JsonPrimitive("a"), "m") })
                Thread.sleep(300)
                assertTrue(!post.isDone)
                litestream.createStatement().use { it.execute("COMMIT") }
                assertEquals(PostResult.STORED, post.get(5, TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `external checkpoints leave the WAL alone`() {
        val posts = 800 // over 1,000 pages of WAL, SQLite's own threshold
        for (external in listOf(false, true)) {
            val path = dir.resolve("external-$external.db")
            val state = SqliteMailboxState(path, externalCheckpoints = external).also { stores.add(it) }
            repeat(posts) { state.post("t", JsonPrimitive("x".repeat(3000)), "m$it") }
            // Without checkpoints nothing has reached the database file itself.
            assertEquals(external, Files.size(path) < 1_000_000, "externalCheckpoints=$external")
        }
    }

    // -- Restarts, restores and the generation --

    @Test
    fun `a restart keeps the messages, the dedup records and the generation`() {
        val first = open()
        first.post("t", JsonPrimitive("a"), "m")
        val generation = first.generation
        assertTrue(generation.length <= 64)
        first.close()
        val second = open()
        assertEquals(generation, second.generation)
        assertEquals(1, second.drain("t")?.size)
        assertEquals(PostResult.DUPLICATE, second.postResult("t", JsonPrimitive("a"), "m"))
    }

    @Test
    fun `a restored or copied database gets a new generation, once`() {
        val first = open()
        first.close()
        val marker = dir.resolve("mailbox.db" + SqliteMailboxState.GENERATION_FILE_SUFFIX)

        // What the restoring entrypoint does: the data comes back without the file beside it.
        marker.deleteExisting()
        val restored = open()
        assertNotEquals(first.generation, restored.generation)
        restored.close()
        assertEquals(restored.generation, open().also { it.close() }.generation)

        // Another store's database put in place of this one's, with the file still there.
        val other = open(dir.resolve("other.db")).also { it.close() }
        Files.copy(dir.resolve("other.db"), db, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        val replaced = open().generation
        assertTrue(replaced != restored.generation && replaced != other.generation)
    }

    @Test
    fun `every acknowledged post survives a kill`() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process =
            ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), "net.af0.where.SqliteCrashWriterKt", db.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        val acked = mutableListOf<String>()
        try {
            process.inputStream.bufferedReader().useLines { lines ->
                for (line in lines) {
                    // Not a log line, nor an id cut off by the kill.
                    if (!Regex("m-[0-9]+-[0-9]+;").matches(line)) continue
                    acked.add(line.dropLast(1))
                    // SIGKILL, with posts still going on. Through the handle, which leaves the pipe readable.
                    if (acked.size == 300) process.toHandle().destroyForcibly()
                }
            }
        } finally {
            process.destroyForcibly().waitFor()
        }
        assertTrue(acked.size >= 300, "only ${acked.size} posts before the kill")
        val state = open()
        assertEquals(0, count("(SELECT 1 FROM pragma_integrity_check WHERE integrity_check <> 'ok')"))
        for (id in acked) assertEquals(PostResult.DUPLICATE, state.postResult("t-${id.hashCode() % 7}", JsonPrimitive(id), id))
        // A message and its dedup record are one transaction.
        assertEquals(0, count("(SELECT token, msg_id FROM messages EXCEPT SELECT token, msg_id FROM received_ids)"))
        assertEquals(count("messages"), count("received_ids"))
    }

    @Test
    fun `a database from a newer version is refused`() {
        open().close()
        exec("PRAGMA user_version = 99")
        assertFailsWith<IllegalStateException> { open() }
    }

    // -- Through the server --

    @Test
    fun `the HTTP API works on it and carries its generation`() {
        val store = open()
        val state = ServerState(mailbox = store, debug = true, storeGenerationOverride = null)
        testApplication {
            application { module(state) }
            val put = client.put("/inbox/tok/m1") { setBody("""{"type":"x","n":1}""") }
            assertEquals(HttpStatusCode.NoContent, put.status)
            val get = client.get("/inbox/tok")
            assertEquals("""[{"type":"x","n":1}]""", get.bodyAsText())
            assertEquals(store.generation, get.headers["Where-Store-Generation"])
        }
    }

    // -- Choosing and opening the store (openMailboxStore) --

    private fun openFrom(vararg env: Pair<String, String>) = openMailboxStore(mapOf("MAILBOX_SQLITE_PATH" to "$db", *env))

    @Test
    fun `the default store is unchanged`() {
        openFrom().use { assertTrue(it is InMemoryMailboxState) }
        assertFailsWith<IllegalStateException> { openFrom("FLY_APP_NAME" to "where-api") }
        assertFailsWith<IllegalStateException> { openFrom("MAILBOX_STORE" to "sqllite") }
        assertTrue(Files.notExists(db))
    }

    @Test
    fun `sqlite without AWS credentials starts empty locally and stays initialized`() {
        openFrom("MAILBOX_STORE" to "sqlite").use {
            assertTrue(it is SqliteMailboxState && it.initialized)
        }
        // Credentials appearing later must not import over a store in use.
        val aws = arrayOf("AWS_ACCESS_KEY_ID" to "x", "AWS_SECRET_ACCESS_KEY" to "x", "AWS_REGION" to "eu-central-1")
        openFrom("MAILBOX_STORE" to "sqlite", *aws).use { assertTrue(it is SqliteMailboxState) }
    }

    @Test
    fun `on Fly the database must be on a volume`() {
        // The test's temp dir may itself be a separate mount, so use one that is on the root disk.
        val onRoot = listOf("/", "/opt", "/usr").map(Path::of).first { Files.getFileStore(it) == Files.getFileStore(Path.of("/")) }
        val e =
            assertFailsWith<IllegalStateException> {
                openMailboxStore(
                    mapOf("FLY_APP_NAME" to "a", "MAILBOX_STORE" to "sqlite", "MAILBOX_SQLITE_PATH" to "$onRoot/mailbox.db"),
                )
            }
        assertTrue("volume" in e.message!!)
    }

    @Test
    fun `requests get a 503 and no generation until the store is open`() {
        val gate = java.util.concurrent.CountDownLatch(1)
        val starting =
            StartingMailboxStore(
                open = {
                    gate.await()
                    open()
                },
                onFailure = { throw AssertionError(it) },
            )
        testApplication {
            application { module(ServerState(mailbox = starting, debug = true, storeGenerationOverride = null)) }
            assertEquals(HttpStatusCode.OK, client.get("/health").status)
            val early = client.get("/inbox/tok")
            assertEquals(HttpStatusCode.ServiceUnavailable, early.status)
            assertEquals("30", early.headers["Retry-After"])
            assertNull(early.headers["Where-Store-Generation"])
            assertEquals(HttpStatusCode.ServiceUnavailable, client.put("/inbox/tok/m") { setBody("""{"type":"x"}""") }.status)
            starting.evict()

            gate.countDown()
            starting.awaitOpen(5_000)
            assertEquals(HttpStatusCode.OK, client.get("/inbox/tok").status)
        }
    }

    @Test
    fun `a store that fails to open is reported, unless the server is stopping`() {
        val failures = mutableListOf<Throwable>()
        StartingMailboxStore({ error("no") }, { failures.add(it) }).awaitOpen(5_000)
        assertEquals(listOf("no"), failures.map { it.message })
        StartingMailboxStore(
            open = {
                Thread.sleep(60_000)
                error("unreachable")
            },
            onFailure = { failures.add(it) },
        ).close()
        assertEquals(1, failures.size)
    }
}
