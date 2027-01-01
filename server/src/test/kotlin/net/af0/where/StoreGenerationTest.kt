package net.af0.where

import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.testing.*
import net.af0.where.e2ee.STORE_GENERATION_HEADER
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class StoreGenerationTest {
    @Test
    fun `every mailbox response carries the state's store generation`() {
        val state = ServerState(storeGenerationOverride = "gen-1")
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
    fun `by default the header is the store's own generation`() {
        val mailbox = InMemoryMailboxState()
        val state = ServerState(mailbox = mailbox, storeGenerationOverride = null)
        testApplication {
            application { module(state) }
            assertEquals(mailbox.generation, client.get("/inbox/tok").headers[STORE_GENERATION_HEADER])
        }
    }

    @Test
    fun `without a configured generation there is no header`() {
        // A store that tracks no generation.
        val state =
            ServerState(
                mailbox =
                    object : MailboxStore by InMemoryMailboxState() {
                        override val generation: String? = null
                    },
                storeGenerationOverride = null,
            )
        testApplication {
            application { module(state) }
            assertNull(client.get("/inbox/tok").headers[STORE_GENERATION_HEADER])
        }
    }
}
