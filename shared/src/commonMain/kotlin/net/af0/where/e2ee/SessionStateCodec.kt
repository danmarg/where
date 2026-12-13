package net.af0.where.e2ee

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Reads a stored [SessionState], migrating older layouts.
 *
 * Sessions used to keep both bootstrap public keys (`aliceEkPub`, `bobEkPub`) for the Safety
 * Number. They now keep only the Safety Number's input, [SessionState.safetyNumberIkm], because a
 * retained EK_A.pub plus a later break of X25519 recovers SK from the recorded KeyExchangeInit
 * (spec §5.5). A blob with the old fields is converted here: the hash is computed from them and
 * the keys are dropped. The caller writes the converted blob back, so the stored row drops them too.
 *
 * TODO(not before 2027-04-01): remove the legacy branch, once Play Console / App Store Connect show
 * builds older than this code (#505, Dec 2026) are a negligible share of active installs. A device
 * converts on its first launch of a build with this code. The date alone is not enough: it covers a
 * device that stopped launching the app (after ~90 days its sessions are lost to mailbox retention,
 * MAILBOX_RETENTION_SECONDS, anyway), but not one still running an old build without updating,
 * whose sessions are live and would be lost if it skipped straight to a build without this branch.
 * Keep rejecting the old fields (they then show as skipped rows in diagnostics, not silently
 * dropped). Also remove: the migrated-row write-back in
 * E2eeStore.loadFromDb and its query (updateSessionBlob in Friends.sq),
 * SessionStateMigrationTest, SessionStateGoldenTest's LEGACY_JSON / PRE_IKM_ALICE_INIT_JSON cases,
 * SessionMigrationResidueTest, and the conversion sentence in spec §8.2.
 */
internal object SessionStateCodec {
    private const val LEGACY_ALICE_EK_PUB = "aliceEkPub"
    private const val LEGACY_BOB_EK_PUB = "bobEkPub"
    private const val SAFETY_NUMBER_IKM = "safetyNumberIkm"

    class Decoded(val session: SessionState, val migrated: Boolean)

    /**
     * Accepts exactly two layouts: the current one (`safetyNumberIkm`, neither legacy key) and the
     * legacy one (both legacy keys, no `safetyNumberIkm`). Anything else, such as one legacy key
     * alone or legacy keys beside a `safetyNumberIkm`, is contradictory and rejected rather than
     * guessed at; the caller skips such a row and leaves it on disk (E2eeStore).
     */
    fun decode(
        json: Json,
        blob: String,
    ): Decoded {
        val stored = json.parseToJsonElement(blob).jsonObject
        val hasAlice = LEGACY_ALICE_EK_PUB in stored
        val hasBob = LEGACY_BOB_EK_PUB in stored
        val hasIkm = SAFETY_NUMBER_IKM in stored
        return when {
            hasIkm && !hasAlice && !hasBob ->
                Decoded(json.decodeFromJsonElement(SessionState.serializer(), stored), migrated = false)
            !hasIkm && hasAlice && hasBob -> {
                val fields = stored.toMutableMap()
                val ikm =
                    safetyNumberIkm(
                        json.decodeFromJsonElement(DhPublicKey.Serializer, fields.remove(LEGACY_ALICE_EK_PUB)!!),
                        json.decodeFromJsonElement(DhPublicKey.Serializer, fields.remove(LEGACY_BOB_EK_PUB)!!),
                    )
                fields[SAFETY_NUMBER_IKM] = json.encodeToJsonElement(SafetyNumberIkm.Serializer, ikm)
                Decoded(json.decodeFromJsonElement(SessionState.serializer(), JsonObject(fields)), migrated = true)
            }
            // Field names only: never the values, which are key material.
            else -> throw IllegalArgumentException(
                "stored session has an inconsistent layout: " +
                    "$SAFETY_NUMBER_IKM=$hasIkm $LEGACY_ALICE_EK_PUB=$hasAlice $LEGACY_BOB_EK_PUB=$hasBob",
            )
        }
    }

    fun encode(
        json: Json,
        session: SessionState,
    ): String = json.encodeToString(SessionState.serializer(), session)
}
