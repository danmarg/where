package net.af0.where

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.JsonElement
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PostRateStatsTest {
    @Test
    fun `histograms count posts per token and per IP, then reset`() {
        val stats = PostRateStats()
        repeat(12) { stats.record("tok-a", "10.0.0.1", sessionFrame = true) }
        repeat(2) { stats.record("tok-b", "10.0.0.1", sessionFrame = true) }
        stats.record("tok-c", "10.0.0.2", sessionFrame = false)

        val snap = stats.snapshotAndReset()
        assertEquals(14, snap.sessionFrames)
        assertEquals(1, snap.otherPosts)
        assertEquals(3, snap.tokens.keys)
        assertEquals(12, snap.tokens.max)
        assertEquals(2, snap.tokens.median)
        // Buckets 1, 2-3, 4-6, 7-12, ...: tok-c, tok-b, -, tok-a.
        assertEquals(listOf(1, 1, 0, 1, 0, 0, 0, 0, 0), snap.tokens.buckets)
        assertEquals(2, snap.ips.keys)
        assertEquals(14, snap.ips.max)
        assertEquals(listOf(1, 0, 0, 0, 1, 0, 0, 0, 0), snap.ips.buckets)

        val empty = stats.snapshotAndReset()
        assertEquals(0, empty.sessionFrames + empty.otherPosts)
        assertEquals(0, empty.tokens.keys)
        assertEquals(0, empty.ips.max)
    }

    @Test
    fun `keys past the cap are counted in totals but not tracked`() {
        val stats = PostRateStats(maxKeys = 2)
        listOf("a", "b", "c", "d").forEach { stats.record(it, "ip", sessionFrame = true) }
        val snap = stats.snapshotAndReset()
        assertEquals(4, snap.sessionFrames)
        assertEquals(2, snap.tokens.keys)
        assertEquals(2, snap.tokens.untracked)
        assertEquals(1, snap.ips.keys)
        assertEquals(4, snap.ips.max)
        assertTrue(snap.format().contains("untracked=2"))
    }

    @Test
    fun `the log line carries no token or IP`() {
        val stats = PostRateStats()
        stats.record("secret-token-123", "203.0.113.9", sessionFrame = true)
        val line = stats.snapshotAndReset().format()
        assertFalse(line.contains("secret-token-123"), line)
        assertFalse(line.contains("203.0.113.9"), line)
        assertTrue(line.contains("posts=1"), line)
        assertTrue(line.contains("[1:1 "), line)
    }

    @Test
    fun `duplicates are counted apart and the window's real length is in the line`() {
        var now = 0L
        val stats = PostRateStats(clock = { now })
        stats.record("tok", "ip", sessionFrame = true)
        stats.recordDuplicate()
        stats.recordDuplicate()
        now = 37 * 60_000L + 5_000
        val snap = stats.snapshotAndReset()
        assertEquals(1, snap.sessionFrames)
        assertEquals(2, snap.duplicates)
        assertEquals(1, snap.tokens.max)
        val line = snap.format()
        assertTrue(line.contains("over the last 37 min"), line)
        assertTrue(line.contains("duplicates=2"), line)

        now += 60 * 60_000L
        assertTrue(stats.snapshotAndReset().format().contains("over the last 60 min"))
    }

    @Test
    fun `PUTs are recorded by type, a retried msgId counts as a duplicate, rejected ones not at all`() {
        val state = ServerState()
        testApplication {
            application { module(state) }

            suspend fun put(
                msgId: String,
                body: String,
            ) = client.put("/inbox/tok/$msgId") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }.status
            assertEquals(HttpStatusCode.NoContent, put("m1", """{"type":"$SESSION_FRAME_TYPE"}"""))
            assertEquals(HttpStatusCode.NoContent, put("m1", """{"type":"$SESSION_FRAME_TYPE"}"""))
            assertEquals(HttpStatusCode.NoContent, put("m2", """{"type":"test"}"""))
            assertEquals(HttpStatusCode.BadRequest, put("m3", """{"no_type":1}"""))
            // Inside the application: stopping it logs and resets the window.
            val snap = state.postRates.snapshotAndReset()
            assertEquals(1, snap.sessionFrames)
            assertEquals(1, snap.otherPosts)
            assertEquals(1, snap.duplicates)
            assertEquals(1, snap.tokens.keys)
            assertEquals(2, snap.tokens.max)
        }
    }

    @Test
    fun `a post the store rejects is not recorded`() {
        val rejecting =
            object : MailboxStore by InMemoryMailboxState() {
                override fun postResult(
                    token: String,
                    payload: JsonElement,
                    msgId: String?,
                ) = PostResult.REJECTED
            }
        val state = ServerState(mailbox = rejecting)
        testApplication {
            application { module(state) }
            val status =
                client.put("/inbox/tok/m1") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"type":"$SESSION_FRAME_TYPE"}""")
                }.status
            assertEquals(HttpStatusCode.TooManyRequests, status)
            val snap = state.postRates.snapshotAndReset()
            assertEquals(0, snap.sessionFrames + snap.otherPosts + snap.duplicates)
            assertEquals(0, snap.tokens.keys)
        }
    }

    @Test
    fun `stopping the server logs the partial window`() {
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        root.addAppender(appender)
        try {
            testApplication {
                application { module(ServerState()) }
                client.put("/inbox/tok/m1") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"type":"$SESSION_FRAME_TYPE"}""")
                }
            }
        } finally {
            root.detachAppender(appender)
        }
        val lines = appender.list.map { it.formattedMessage }.filter { it.startsWith("Post rates over") }
        assertEquals(1, lines.size, "expected one post-rate line at shutdown, got: $lines")
        assertTrue(lines.single().contains("posts=1"), lines.single())
    }
}
