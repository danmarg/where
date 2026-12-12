package net.af0.where.e2ee

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import net.af0.where.db.WhereDatabase
import java.io.File
import java.util.Properties
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * After migrating a session stored with the bootstrap public keys, the old row's bytes (with
 * EK_A.pub) are gone from the database files, not just from the live row: the rewrite lands in the
 * same pages and overwrites them, so no VACUUM is needed. If a layout change ever leaves the old
 * bytes in free pages or the WAL, this fails.
 */
class SessionMigrationResidueTest {
    init {
        initializeE2eeTests()
    }

    @OptIn(ExperimentalEncodingApi::class)
    @Test
    fun migrationLeavesNoCopyOfTheBootstrapKeyInTheFile() =
        runTest {
            val dir = kotlin.io.path.createTempDirectory("where-residue").toFile()
            try {
                val path = File(dir, "where.db").path
                // Alice's side: after her eager ratchet her live state no longer holds EK_A.pub
                // (Bob's would, as remoteDhPub, until his first ratchet step).
                // As on a device: WAL mode, and secure_delete off (freed pages keep their bytes).
                val props =
                    Properties().apply {
                        setProperty("journal_mode", "WAL")
                        setProperty("secure_delete", "false")
                    }
                val driver =
                    JdbcSqliteDriver("jdbc:sqlite:$path", props)
                        .also { WhereDatabase.Schema.create(it) }
                val alice = testE2eeManager(driver)
                val qr = alice.createInvite("Alice")
                val (init, _) = testE2eeManager(createTestSqlDriver()).processScannedQr(qr, "Bob")
                val paired = requireNotNull(alice.processKeyExchangeInit(init, "Bob", qr.ekPub))
                val aliceKey = Base64.encode(qr.ekPub.toByteArray())
                // Pairing itself may leave old bytes around (the invite row); start from a clean file.
                driver.execute(null, "VACUUM", 0)
                assertFalse(containsInFiles(dir, aliceKey), "setup: EK_A.pub on disk before the legacy row is written")

                val current = E2eeStore.json.parseToJsonElement(SessionStateCodec.encode(E2eeStore.json, paired.session)).jsonObject
                val legacy =
                    JsonObject(
                        current - "safetyNumberIkm" +
                            mapOf(
                                "aliceEkPub" to JsonPrimitive(aliceKey),
                                "bobEkPub" to JsonPrimitive(Base64.encode(init.ekPub)),
                            ),
                    ).toString()
                driver.execute(null, "UPDATE Friends SET sessionBlob = ? WHERE id = ?", 2) {
                    bindBytes(0, legacy.encodeToByteArray())
                    bindString(1, paired.id)
                }
                // An old install's row was written long ago, so it sits in the main file, not the WAL.
                driver.executeQuery(null, "PRAGMA wal_checkpoint(TRUNCATE)", { c -> QueryResult.Value(c.next().value) }, 0)
                assertTrue(containsInFiles(dir, aliceKey), "setup: the legacy key should be on disk")

                testE2eeManager(driver).listFriends().single()

                assertFalse(containsInFiles(dir, aliceKey), "EK_A.pub still in the database files after migration")
                driver.close()
            } finally {
                dir.deleteRecursively()
            }
        }

    private fun containsInFiles(
        dir: File,
        needle: String,
    ): Boolean {
        val bytes = needle.encodeToByteArray()
        return dir.listFiles().orEmpty().any { f -> indexOf(f.readBytes(), bytes) >= 0 }
    }

    private fun indexOf(
        hay: ByteArray,
        needle: ByteArray,
    ): Int {
        outer@ for (i in 0..hay.size - needle.size) {
            for (j in needle.indices) if (hay[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
