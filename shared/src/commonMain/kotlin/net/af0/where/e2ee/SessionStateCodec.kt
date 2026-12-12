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
 * the keys are dropped. The caller writes the converted blob back, so the keys leave the disk too.
 */
internal object SessionStateCodec {
    private const val LEGACY_ALICE_EK_PUB = "aliceEkPub"
    private const val LEGACY_BOB_EK_PUB = "bobEkPub"
    private const val SAFETY_NUMBER_IKM = "safetyNumberIkm"

    class Decoded(val session: SessionState, val migrated: Boolean)

    fun decode(
        json: Json,
        blob: String,
    ): Decoded {
        val stored = json.parseToJsonElement(blob).jsonObject
        if (LEGACY_ALICE_EK_PUB !in stored && LEGACY_BOB_EK_PUB !in stored) {
            return Decoded(json.decodeFromJsonElement(SessionState.serializer(), stored), migrated = false)
        }
        val fields = stored.toMutableMap()
        val alice = fields.remove(LEGACY_ALICE_EK_PUB)
        val bob = fields.remove(LEGACY_BOB_EK_PUB)
        if (SAFETY_NUMBER_IKM !in fields) {
            // Both are required in the old layout; a blob missing one fails to decode, as before.
            requireNotNull(alice) { "stored session has no $LEGACY_ALICE_EK_PUB" }
            requireNotNull(bob) { "stored session has no $LEGACY_BOB_EK_PUB" }
            val ikm =
                safetyNumberIkm(
                    json.decodeFromJsonElement(DhPublicKey.Serializer, alice),
                    json.decodeFromJsonElement(DhPublicKey.Serializer, bob),
                )
            fields[SAFETY_NUMBER_IKM] = json.encodeToJsonElement(SafetyNumberIkm.Serializer, ikm)
        }
        return Decoded(json.decodeFromJsonElement(SessionState.serializer(), JsonObject(fields)), migrated = true)
    }

    fun encode(
        json: Json,
        session: SessionState,
    ): String = json.encodeToString(SessionState.serializer(), session)
}
