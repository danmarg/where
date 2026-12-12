package net.af0.where.e2ee

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Sessions stored with the bootstrap public keys (aliceEkPub, bobEkPub) load with the Safety
 * Number's input in their place, keep the same Safety Number, and are rewritten on disk without
 * the keys (SessionStateCodec).
 */
class SessionStateMigrationTest {
    init {
        initializeE2eeTests()
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun aSessionStoredWithBootstrapKeysIsMigratedAndRewritten() =
        runTest {
            val driver = createTestSqlDriver()
            val bob = testE2eeManager(driver)
            val alice = testE2eeManager(createTestSqlDriver())
            val qr = alice.createInvite("Alice")
            val (init, _) = bob.processScannedQr(qr, "Bob")
            val paired = bob.listFriends().single()

            // The row as an older release stored it: both keys, no safetyNumberIkm.
            val current = E2eeStore.json.parseToJsonElement(SessionStateCodec.encode(E2eeStore.json, paired.session)).jsonObject
            val legacy =
                JsonObject(
                    current - "safetyNumberIkm" +
                        mapOf(
                            "aliceEkPub" to JsonPrimitive(Base64.encode(qr.ekPub.toByteArray())),
                            "bobEkPub" to JsonPrimitive(Base64.encode(init.ekPub)),
                        ),
                ).toString()
            driver.execute(null, "UPDATE Friends SET sessionBlob = ? WHERE id = ?", 2) {
                bindBytes(0, legacy.encodeToByteArray())
                bindString(1, paired.id)
            }

            val reloaded = testE2eeManager(driver).listFriends().single()
            assertEquals(paired.session, reloaded.session)
            assertEquals(paired.safetyNumber, reloaded.safetyNumber)
            assertEquals(paired.version, reloaded.version)

            val stored = storedBlob(driver, paired.id)
            assertFalse("aliceEkPub" in stored || "bobEkPub" in stored, stored)
            assertTrue("safetyNumberIkm" in stored, stored)
            // And it loads again as an ordinary, current blob.
            assertEquals(paired.session, testE2eeManager(driver).listFriends().single().session)
        }

    @Test
    fun aCurrentBlobIsNotMigrated() =
        runTest {
            val bob = testE2eeManager(createTestSqlDriver())
            val (_, paired) = bob.processScannedQr(testE2eeManager(createTestSqlDriver()).createInvite("A"), "Bob")
            val decoded = SessionStateCodec.decode(E2eeStore.json, SessionStateCodec.encode(E2eeStore.json, paired.session))
            assertFalse(decoded.migrated)
            assertEquals(paired.session, decoded.session)
        }

    /** Layouts that are neither current nor legacy are contradictory, so they are rejected. */
    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun aMixedOrPartialLayoutIsRejected() =
        runTest {
            val alice = testE2eeManager(createTestSqlDriver())
            val qr = alice.createInvite("A")
            val (init, paired) = testE2eeManager(createTestSqlDriver()).processScannedQr(qr, "Bob")
            val current = E2eeStore.json.parseToJsonElement(SessionStateCodec.encode(E2eeStore.json, paired.session)).jsonObject
            val aliceKey = "aliceEkPub" to JsonPrimitive(Base64.encode(qr.ekPub.toByteArray()))
            val bobKey = "bobEkPub" to JsonPrimitive(Base64.encode(init.ekPub))
            val withoutIkm = current - "safetyNumberIkm"
            val bad =
                mapOf(
                    "both legacy keys and the hash" to current + mapOf(aliceKey, bobKey),
                    "one legacy key and the hash" to current + mapOf(aliceKey),
                    "only aliceEkPub" to withoutIkm + mapOf(aliceKey),
                    "only bobEkPub" to withoutIkm + mapOf(bobKey),
                    "neither keys nor the hash" to withoutIkm,
                )
            bad.forEach { (what, fields) ->
                assertFailsWith<IllegalArgumentException>(what) {
                    SessionStateCodec.decode(E2eeStore.json, JsonObject(fields).toString())
                }
            }
        }

    private fun storedBlob(
        driver: app.cash.sqldelight.db.SqlDriver,
        id: String,
    ): String =
        driver.executeQuery(
            null,
            "SELECT sessionBlob FROM Friends WHERE id = ?",
            { cursor ->
                cursor.next()
                QueryResult.Value(cursor.getBytes(0)!!.decodeToString())
            },
            1,
        ) { bindString(0, id) }.value
}
