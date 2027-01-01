package net.af0.where

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import net.af0.where.e2ee.STORE_GENERATION_HEADER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class StoreGenerationTest {
    @Test
    fun `every mailbox response carries the state's store generation`() {
        val state = ServerState(storeGeneration = "gen-1")
        testApplication {
            application { module(state) }
            val put =
                client.put("/inbox/tok/m1") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"type":"test"}""")
                }
            assertEquals(HttpStatusCode.NoContent, put.status)
            assertEquals("gen-1", put.headers[STORE_GENERATION_HEADER])
            assertEquals("gen-1", client.get("/inbox/tok").headers[STORE_GENERATION_HEADER])
            assertEquals("gen-1", client.delete("/inbox/tok?ids=m1").headers[STORE_GENERATION_HEADER])
            assertEquals("gen-1", client.delete("/inbox/tok/m1").headers[STORE_GENERATION_HEADER])
            // Not a mailbox response.
            assertNull(client.get("/health").headers[STORE_GENERATION_HEADER])
        }
    }

    @Test
    fun `each process gets a fresh random generation`() {
        val a = ServerState().storeGeneration
        val b = ServerState().storeGeneration
        assertEquals(32, a.length)
        assertNotEquals(a, b)
    }
}
