package net.af0.where

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.services.dynamodb.DynamoDbClient
import software.amazon.awssdk.services.dynamodb.model.AttributeValue
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException
import software.amazon.awssdk.services.dynamodb.model.ScanRequest
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** [DynamoImport] from a real (containerized) DynamoDB Local, as filled by [DynamoMailboxState]. */
class DynamoImportTest {
    companion object {
        private val container =
            GenericContainer(DockerImageName.parse("amazon/dynamodb-local:latest"))
                .withExposedPorts(8000)
                .waitingFor(Wait.forListeningPort())
                .apply { start() }
    }

    private val suffix = UUID.randomUUID().toString().take(8)
    private val messages = "messages_$suffix"
    private val received = "received_$suffix"
    private val dir: Path = Files.createTempDirectory("dynamo-import")
    private val client = createDynamoDbClient("test", "test", "us-east-1", "http://${container.host}:${container.getMappedPort(8000)}")
    private val sqlite = SqliteMailboxState(dir.resolve("mailbox.db"))

    @AfterTest
    fun cleanUp() {
        sqlite.close()
        client.close()
        dir.toFile().deleteRecursively()
    }

    private fun dynamo(compact: Boolean = true) =
        DynamoMailboxState(
            // Its own client: close() would close ours.
            createDynamoDbClient("test", "test", "us-east-1", "http://${container.host}:${container.getMappedPort(8000)}"),
            messagesTable = messages,
            receivedIdsTable = received,
            compactPayloads = compact,
        )

    private fun import(from: DynamoDbClient = client) =
        DynamoImport(from, sqlite, messagesTable = messages, receivedIdsTable = received, throttleDelayMs = 1).run()

    /** A location message as clients send it, which the compact layout applies to; [size] in bytes. */
    private fun frame(
        msgId: String,
        size: Int = 600,
    ): JsonElement =
        buildJsonObject {
            put("type", SESSION_FRAME_TYPE)
            put("v", 1)
            put("envelope", Base64.getEncoder().encodeToString(ByteArray(80) { it.toByte() }))
            put("ct", Base64.getEncoder().encodeToString(ByteArray(size) { (it + msgId.hashCode()).toByte() }))
            put("msgId", msgId)
        }

    private fun putRaw(
        table: String,
        vararg attributes: Pair<String, AttributeValue>,
    ) = client.putItem { it.tableName(table).item(mapOf(*attributes)) }

    private fun s(v: String) = AttributeValue.fromS(v)

    private fun n(v: Long) = AttributeValue.fromN(v.toString())

    /** Passes scans through to [client], or has [before] throw first. */
    private fun intercepting(before: (Int) -> Unit): DynamoDbClient {
        var scans = 0
        return java.lang.reflect.Proxy.newProxyInstance(
            DynamoDbClient::class.java.classLoader,
            arrayOf(DynamoDbClient::class.java),
        ) { _, method, args ->
            check(method.name == "scan") { "the import may only read: ${method.name}" }
            before(scans++)
            client.scan(args[0] as ScanRequest)
        } as DynamoDbClient
    }

    private val throttled =
        DynamoDbException.builder()
            .message("throttled")
            .awsErrorDetails(
                software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder().errorCode("ThrottlingException").build(),
            )
            .build()

    @Test
    fun `mailboxes come over whole, over several pages, in both layouts`() {
        // ~2 MB, so each table scan takes more than one 1 MB page.
        val tokens = List(10) { "token-$it" }
        val expected =
            dynamo(compact = false).use { json ->
                dynamo(compact = true).use { compact ->
                    for (i in 0 until 40) {
                        for (t in tokens) (if (i % 2 == 0) json else compact).post(t, frame("$t-m$i", 3_500), "$t-m$i")
                        Thread.sleep(1) // distinct postedAt within a token
                    }
                    compact.post("init", buildJsonObject { put("type", "KeyExchangeInit") }, "init-1")
                    // Read and acked: only its dedup record remains.
                    compact.post("acked", frame("gone"), "gone")
                    compact.deleteById("acked", "gone")
                    (tokens + "init").associateWith { compact.drain(it) }
                }
            }
        var scans = 0
        val result = import(intercepting { scans = it + 1 })
        assertTrue(scans > 2, "expected several pages, got $scans scans")
        assertEquals(DynamoImport.Counts(scanned = 401, live = 401, added = 401, expired = 0, malformed = 0), result.messages)
        assertEquals(DynamoImport.Counts(scanned = 402, live = 402, added = 402, expired = 0, malformed = 0), result.receivedIds)
        assertTrue(sqlite.initialized)
        for ((token, drained) in expected) {
            assertEquals(40.takeIf { token != "init" } ?: 1, drained?.size)
            // Byte for byte, in the same order.
            assertEquals(drained?.map { it.toString() }, sqlite.drain(token)?.map { it.toString() })
        }
        assertEquals(PostResult.DUPLICATE, sqlite.postResult("acked", frame("gone"), "gone"))
        assertEquals(PostResult.STORED, sqlite.postResult("acked", frame("new"), "new"))
    }

    @Test
    fun `expired and unreadable items are counted and left out`() {
        dynamo().close() // creates the tables
        val now = System.currentTimeMillis()
        val live = n(now / 1000 + 1000)
        putRaw(messages, "token" to s("t"), "msgId" to s("ok"), "postedAt" to n(now), "expiresAt" to live, "payload" to s("\"ok\""))
        putRaw(messages, "token" to s("t"), "msgId" to s("old"), "postedAt" to n(1), "expiresAt" to n(now / 1000 - 1), "payload" to s("1"))
        putRaw(messages, "token" to s("t"), "msgId" to s("bad"), "postedAt" to n(now), "expiresAt" to live, "payload" to s("{nope"))
        putRaw(messages, "token" to s("t"), "msgId" to s("half"), "postedAt" to n(now), "expiresAt" to live, "v" to n(1))
        putRaw(messages, "token" to s("t"), "msgId" to s("no-expiry"), "postedAt" to n(now), "payload" to s("1"))
        putRaw(received, "token" to s("t"), "msgId" to s("old"), "expiresAt" to n(now / 1000 - 1))
        val result = import()
        assertEquals(DynamoImport.Counts(scanned = 5, live = 1, added = 1, expired = 1, malformed = 3), result.messages)
        assertEquals(DynamoImport.Counts(scanned = 1, live = 0, added = 0, expired = 1, malformed = 0), result.receivedIds)
        assertEquals(listOf("\"ok\""), sqlite.drain("t")?.map { it.toString() })
    }

    @Test
    fun `throttling is waited out`() {
        dynamo().use { it.post("t", frame("m"), "m") }
        val result = import(intercepting { if (it < 5) throw throttled })
        assertEquals(1, result.messages.added)
    }

    @Test
    fun `an import that died halfway starts over`() {
        dynamo().use { it.post("t", frame("m"), "m") }
        // The messages are in when the second table's scan fails.
        assertFailsWith<IllegalStateException> { import(intercepting { if (it == 1) error("died") }) }
        assertEquals(1, sqlite.messageCount())
        assertFalse(sqlite.initialized)

        assertEquals(1, import().messages.added)
        assertEquals(1, sqlite.messageCount())
    }

    @Test
    fun `a store already in use only gets what it is missing`() {
        dynamo().use {
            it.post("t", frame("m1"), "m1")
            it.post("t", frame("m2"), "m2")
        }
        import()
        sqlite.deleteById("t", "m1") // DynamoDB still has it: a lost write, as far as the import can tell.
        sqlite.post("t", frame("only-sqlite"), "only-sqlite")
        val result = import()
        assertEquals(2, result.messages.live)
        assertEquals(1, result.messages.added)
        assertEquals(0, result.receivedIds.added)
        assertEquals(listOf(frame("m1"), frame("m2"), frame("only-sqlite")), sqlite.drain("t"))
    }

    @Test
    fun `missing tables fail the import rather than start empty`() {
        assertFailsWith<ResourceNotFoundException> { import() }
        assertFalse(sqlite.initialized)
    }
}
