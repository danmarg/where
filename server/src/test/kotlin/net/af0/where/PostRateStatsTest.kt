package net.af0.where

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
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
        assertTrue(snap.format("x").contains("untracked=2"))
    }

    @Test
    fun `the log line carries no token or IP`() {
        val stats = PostRateStats()
        stats.record("secret-token-123", "203.0.113.9", sessionFrame = true)
        val line = stats.snapshotAndReset().format("the last hour")
        assertFalse(line.contains("secret-token-123"), line)
        assertFalse(line.contains("203.0.113.9"), line)
        assertTrue(line.contains("posts=1"), line)
        assertTrue(line.contains("[1:1 "), line)
    }

    @Test
    fun `accepted PUTs are recorded, rejected ones are not`() {
        val state = ServerState()
        testApplication {
            application { module(state) }
            val ok =
                client.put("/inbox/tok/m1") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"type":"test"}""")
                }
            assertEquals(HttpStatusCode.NoContent, ok.status)
            val bad =
                client.put("/inbox/tok/m2") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"no_type":1}""")
                }
            assertEquals(HttpStatusCode.BadRequest, bad.status)
        }
        val snap = state.postRates.snapshotAndReset()
        assertEquals(0, snap.sessionFrames)
        assertEquals(1, snap.otherPosts)
        assertEquals(1, snap.tokens.keys)
    }
}
