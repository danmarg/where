@file:OptIn(RawKeyAccess::class)

package net.af0.where.e2ee

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class KeyExchangeTest {
    init {
        initializeE2eeTests()
    }

    // ---------------------------------------------------------------------------
    // QR payload
    // ---------------------------------------------------------------------------

    @Test
    fun `aliceCreateQrPayload produces a valid payload`() {
        val (qr, ekPriv) = KeyExchange.aliceCreateQrPayload("Alice")

        assertEquals(32, qr.ekPub.size)

        // ekPriv is 32 bytes and non-zero.
        assertEquals(32, ekPriv.size)
        assertFalse(ekPriv.bytes.all { it == 0.toByte() })
    }

    @Test
    fun `aliceCreateQrPayload uses fresh ephemeral key each time`() {
        val (qr1, _) = KeyExchange.aliceCreateQrPayload("Alice")
        val (qr2, _) = KeyExchange.aliceCreateQrPayload("Alice")
        // Different ephemeral keys on each invocation.
        assertNotEquals(qr1.ekPub, qr2.ekPub)
    }

    // ---------------------------------------------------------------------------
    // Bob processing QR → KeyExchangeInit
    // ---------------------------------------------------------------------------

    @Test
    fun `bobProcessQr produces KeyExchangeInit with correct field sizes`() {
        val (qr, _) = KeyExchange.aliceCreateQrPayload("Alice")

        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")

        assertEquals(32, msg.ekPub.size)
        assertEquals(32, msg.keyConfirmation.size)
        // nonce(12) + tag(16) + nameLength(3) = 31
        assertEquals(31, msg.encryptedName.size)
    }

    @Test
    fun `bobProcessQr key_confirmation is valid`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")

        // Alice can verify the key_confirmation by computing SK herself
        val sk = SharedSecret(x25519(aliceEkPriv.bytes, msg.ekPub))
        assertTrue(KeyExchange.verifyKeyConfirmation(sk, qr.ekPub.toDhPublicKey(), DhPublicKey(msg.ekPub), msg.keyConfirmation))
    }

    // ---------------------------------------------------------------------------
    // Alice + Bob derive matching session state
    // ---------------------------------------------------------------------------

    @Test
    fun `alice and bob derive matching bidirectional tokens`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // After exchange, Bob is still on epoch 0 (derived from SK).
        // Alice has ratcheted to epoch 1.
        // Bob will move to epoch 1 (and 2) when he receives Alice's first message.

        // Let Alice send a message.
        val (alice1, msg1) = Session.encryptMessage(aliceSession, MessagePlaintext.Location(0.0, 0.0, 0.0, 0L))

        // Bob receives message 1 using Epoch 0 token.
        val (bob1, _) = Session.decryptMessage(bobSession, msg1).delivered()

        // After Bob processes Alice's message 1 (A1), he ratchets both his
        // receive and sending chains to Epoch 1.
        // So they now match on the SEND↔RECV tokens.
        assertEquals(alice1.sendToken.toHex(), bob1.recvToken.toHex(), "Alice sendToken (E1) = Bob recvToken (E1)")
        // Alice has NOT ratcheted her recv chain yet (waiting for B1).
        // Bob has ALREADY ratcheted his send chain (to B1).
        // Bob's prevSendToken (E1) matches Alice's current recvToken (E0).
        assertEquals(alice1.recvToken.toHex(), bob1.prevSendToken.toHex(), "Alice recvToken (E0) = Bob prevSendToken (E1)")
    }

    @Test
    fun `alice send chain matches bob recv chain and vice versa`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // Let Alice send a message.
        val (alice1, msg1) = Session.encryptMessage(aliceSession, MessagePlaintext.Location(0.0, 0.0, 0.0, 0L))

        // Bob receives message 1.
        val (bob1, _) = Session.decryptMessage(bobSession, msg1).delivered()

        // Alice's send chain must equal Bob's receive chain.
        assertEquals(alice1.sendChainKey, bob1.recvChainKey)

        // Bob's send chain (Epoch 1) does NOT yet match Alice's receive chain (Epoch 0).
        // Alice matches Bob's send chain only AFTER she receives his message and ratchets.
        assertNotEquals(bob1.sendChainKey, alice1.recvChainKey)
    }

    @Test
    fun `testBootstrapTokenHandshake - Alice first ratcheted message matches Bob bootstrap recvToken`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // Alice's session was ratcheted IMMEDIATELY in aliceProcessInit.
        // Her current sendToken is derived from RK1.
        // But her prevSendToken is derived from SK.

        // Alice sends her first location.
        // Protocol states she must use prevSendToken for the first message of a new epoch.
        val (_, aliceEnc) = Session.encryptMessage(aliceSession, MessagePlaintext.Location(1.0, 2.0, 3.0, 4L))

        // The token Alice actually posts to at the app layer (LocationClient logic)
        // would be prevSendToken. Let's verify that Alice's prevSendToken matches
        // Bob's initial recvToken.
        assertEquals(aliceSession.prevSendToken.toHex(), bobSession.recvToken.toHex())

        // And verify decryption works.
        val (_, pt) = Session.decryptMessage(bobSession, aliceEnc).delivered()
        assertTrue(pt is MessagePlaintext.Location)
    }

    @Test
    fun `aliceProcessInit rejects tampered key_confirmation`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val badMsg = msg.copy(keyConfirmation = ByteArray(32))

        val threw =
            try {
                KeyExchange.aliceProcessInit(badMsg, aliceEkPriv, qr.ekPub.toDhPublicKey())
                false
            } catch (_: AuthenticationException) {
                true
            }
        assertTrue(threw)
    }

    @Test
    fun `decryptSuggestedName round-trips the name Bob encrypted`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val sk = SharedSecret(x25519(aliceEkPriv.bytes, msg.ekPub))
        val name = KeyExchange.decryptSuggestedName(sk, qr.ekPub.toDhPublicKey(), DhPublicKey(msg.ekPub), msg.encryptedName)
        assertEquals("Bob", name)
        sk.zeroize()
    }

    @Test
    fun `decryptSuggestedName rejects wrong session key`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val wrongSk = SharedSecret(randomBytes(32))
        assertFailsWith<AuthenticationException> {
            KeyExchange.decryptSuggestedName(wrongSk, qr.ekPub.toDhPublicKey(), DhPublicKey(msg.ekPub), msg.encryptedName)
        }
        aliceEkPriv.zeroize()
        wrongSk.zeroize()
    }

    @Test
    fun `decryptSuggestedName rejects empty encryptedName`() {
        val sk = SharedSecret(randomBytes(32))
        val ekA = DhPublicKey(randomBytes(32))
        val ekB = DhPublicKey(randomBytes(32))
        assertFailsWith<AuthenticationException> {
            KeyExchange.decryptSuggestedName(sk, ekA, ekB, byteArrayOf())
        }
        sk.zeroize()
    }

    @Test
    fun `decryptSuggestedName fails with mismatched AAD`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val sk = SharedSecret(x25519(aliceEkPriv.bytes, msg.ekPub))

        // Try decrypting with a different Alice public key in AAD
        val wrongAliceEkPub = DhPublicKey(randomBytes(32))
        assertFailsWith<AuthenticationException> {
            KeyExchange.decryptSuggestedName(sk, wrongAliceEkPub, DhPublicKey(msg.ekPub), msg.encryptedName)
        }
        sk.zeroize()
    }

    @Test
    fun `name encryption and decryption works correctly`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")

        // Alice processes init and implicitly verifies name decryption
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())
        assertNotNull(aliceSession)

        // Verify that tampered encrypted name fails decryption
        val tamperedEncryptedName = msg.encryptedName.copyOf()
        tamperedEncryptedName[tamperedEncryptedName.size - 1] = (tamperedEncryptedName.last().toInt() xor 0xFF).toByte()
        val badMsg = msg.copy(encryptedName = tamperedEncryptedName)

        assertFailsWith<AuthenticationException> {
            KeyExchange.aliceProcessInit(badMsg, aliceEkPriv, qr.ekPub.toDhPublicKey())
        }
    }

    // ---------------------------------------------------------------------------
    // Key confirmation
    // ---------------------------------------------------------------------------

    @Test
    fun `key confirmation round-trip`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")

        // Both sides compute the same SK.
        val aliceSk = SharedSecret(x25519(aliceEkPriv.bytes, msg.ekPub))

        // Build confirmation from SK, verify it round-trips.
        val ekA = qr.ekPub.toDhPublicKey()
        val ekB = DhPublicKey(msg.ekPub)
        val confirmation = KeyExchange.buildKeyConfirmation(aliceSk, ekA, ekB)
        assertTrue(KeyExchange.verifyKeyConfirmation(aliceSk, ekA, ekB, confirmation))
    }

    @Test
    fun `key confirmation fails with wrong sk`() {
        val ekAPub = DhPublicKey(ByteArray(32) { 0xAA.toByte() })
        val ekBPub = DhPublicKey(ByteArray(32) { 0xBB.toByte() })
        val sk = SharedSecret(ByteArray(32) { 0xAA.toByte() })
        val wrongSk = SharedSecret(ByteArray(32) { 0xBB.toByte() })
        val confirmation = KeyExchange.buildKeyConfirmation(sk, ekAPub, ekBPub)
        assertFalse(KeyExchange.verifyKeyConfirmation(wrongSk, ekAPub, ekBPub, confirmation))
    }

    @Test
    fun `key confirmation fails with wrong ekAPub`() {
        val ekAPub = DhPublicKey(ByteArray(32) { 0xAA.toByte() })
        val ekBPub = DhPublicKey(ByteArray(32) { 0xBB.toByte() })
        val wrongEkAPub = DhPublicKey(ByteArray(32) { 0xCC.toByte() })
        val sk = SharedSecret(ByteArray(32) { 0xDD.toByte() })
        val confirmation = KeyExchange.buildKeyConfirmation(sk, ekAPub, ekBPub)
        assertFalse(KeyExchange.verifyKeyConfirmation(sk, wrongEkAPub, ekBPub, confirmation))
    }

    // ---------------------------------------------------------------------------
    // Session fingerprints
    // ---------------------------------------------------------------------------

    @Test
    fun `fingerprint is 32 bytes and deterministic`() {
        val ekPub = ByteArray(32) { it.toByte() }
        val fp1 = fingerprint(DhPublicKey(ekPub))
        val fp2 = fingerprint(DhPublicKey(ekPub))
        assertEquals(32, fp1.size)
        assertEquals(fp1, fp2)
    }

    @Test
    fun `session aliceFp and bobFp are set correctly`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // Both sides derive same aliceFp and bobFp
        assertEquals(aliceSession.aliceFp, bobSession.aliceFp)
        assertEquals(aliceSession.bobFp, bobSession.bobFp)
        // aliceFp = SHA-256(EK_A.pub)
        assertEquals(Fingerprint(sha256(qr.ekPub.bytes)), aliceSession.aliceFp)
        // bobFp = SHA-256(EK_B.pub)
        assertEquals(Fingerprint(sha256(msg.ekPub)), aliceSession.bobFp)
    }

    @Test
    fun `initSession derives distinct directional header keys`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")

        // Use a "raw" initSession for Alice to check Epoch 0 values before she ratchets
        val sk = SharedSecret(x25519(aliceEkPriv.bytes, msg.ekPub))
        val aliceFp = fingerprint(qr.ekPub.toDhPublicKey())
        val bobFp = fingerprint(DhPublicKey(msg.ekPub))
        val aliceSession0 =
            KeyExchange.initSession(
                sk,
                true,
                aliceEkPriv,
                qr.ekPub.toDhPublicKey(),
                DhPublicKey(msg.ekPub),
                aliceFp,
                bobFp,
            )

        // Within a session, send and receive header keys must be different (Epoch 0)
        assertNotEquals(aliceSession0.sendHeaderKey, aliceSession0.headerKey, "Alice send != recv header key")
        assertNotEquals(bobSession.sendHeaderKey, bobSession.headerKey, "Bob send != recv header key")

        // Cross-session matching: Alice send matches Bob recv, and vice-versa
        assertEquals(aliceSession0.sendHeaderKey, bobSession.headerKey, "Alice sendHeaderKey == Bob headerKey")
        assertEquals(bobSession.sendHeaderKey, aliceSession0.headerKey, "Bob sendHeaderKey == Alice headerKey")

        // nextHeaderKey should be the same for both
        assertEquals(aliceSession0.nextHeaderKey, bobSession.nextHeaderKey, "Alice and Bob share nextHeaderKey")
    }

    @Test
    fun `safetyNumber is symmetric`() {
        val ekA = DhPublicKey(generateX25519KeyPair().pub)
        val ekB = DhPublicKey(generateX25519KeyPair().pub)
        val sn1 = safetyNumber(ekA, ekB)
        val sn2 = safetyNumber(ekB, ekA)
        assertContentEquals(sn1, sn2)
    }

    @Test
    fun `safetyNumber returns 60 bytes`() {
        val ekA = DhPublicKey(generateX25519KeyPair().pub)
        val ekB = DhPublicKey(generateX25519KeyPair().pub)
        assertEquals(60, safetyNumber(ekA, ekB).size)
    }

    @Test
    fun `safetyNumber differs for different pairs`() {
        val ekA = DhPublicKey(generateX25519KeyPair().pub)
        val ekB = DhPublicKey(generateX25519KeyPair().pub)
        val ekC = DhPublicKey(generateX25519KeyPair().pub)
        val sn1 = safetyNumber(ekA, ekB)
        val sn2 = safetyNumber(ekA, ekC)
        assertNotEquals(sn1.toList(), sn2.toList())
    }

    @Test
    fun `formatSafetyNumber produces three lines of 4 groups of 5 decimal digits`() {
        val ekA = DhPublicKey(generateX25519KeyPair().pub)
        val ekB = DhPublicKey(generateX25519KeyPair().pub)
        val formatted = formatSafetyNumber(safetyNumber(ekA, ekB))
        val lines = formatted.split("\n")
        assertEquals(3, lines.size)
        val groups = lines.flatMap { it.split(" ") }
        assertEquals(12, groups.size)
        for (group in groups) {
            assertEquals(5, group.length)
            assertTrue(group.all { it.isDigit() }, "Expected all digits but got: $group")
            val v = group.toInt()
            assertTrue(v in 0..99999, "Group value out of range: $v")
        }
    }

    @Test
    fun `FriendEntry safetyNumber is stable across DH ratchet steps`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // Safety number before rotation
        val snBefore = formatSafetyNumber(safetyNumber(aliceSession.safetyNumberIkm))

        // Alice sends message 1
        val (alice1, message1) = Session.encryptMessage(aliceSession, MessagePlaintext.Location(0.0, 0.0, 0.0, 0L))

        // Bob receives message 1
        val (bob1, _) = Session.decryptMessage(bobSession, message1).delivered()

        // Bob sends message 2 (new DH epoch for Alice)
        val (bob2, message2) = Session.encryptMessage(bob1, MessagePlaintext.Location(0.0, 0.0, 0.0, 0L))

        // Alice receives message 2 (advances DH)
        val (alice2, _) = Session.decryptMessage(alice1, message2).delivered()

        // The Safety Number's input must be unchanged after DH ratchet
        assertEquals(aliceSession.safetyNumberIkm, alice2.safetyNumberIkm)

        val snAfter = formatSafetyNumber(safetyNumber(alice2.safetyNumberIkm))
        assertEquals(snBefore, snAfter, "Safety number changed after DH ratchet")
    }

    @Test
    fun `session safetyNumberIkm is that of the bootstrap keys`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // Derived from the original EK_A.pub and EK_B.pub, the same on both sides
        val expected = safetyNumberIkm(qr.ekPub.toDhPublicKey(), DhPublicKey(msg.ekPub))
        assertEquals(expected, aliceSession.safetyNumberIkm)
        assertEquals(expected, bobSession.safetyNumberIkm)
    }

    @Test
    fun `session state does not keep EK_A pub once both sides have ratcheted`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, bob0) = KeyExchange.bobProcessQr(qr, "Bob")
        val alice0 = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())
        val (alice1, m1) = Session.encryptMessage(alice0, MessagePlaintext.Keepalive())
        val (bob1, _) = Session.decryptMessage(bob0, m1).delivered()
        val (bob2, m2) = Session.encryptMessage(bob1, MessagePlaintext.Keepalive())
        val (alice2, _) = Session.decryptMessage(alice1, m2).delivered()
        val (_, m3) = Session.encryptMessage(alice2, MessagePlaintext.Keepalive())
        val (bob3, _) = Session.decryptMessage(bob2, m3).delivered()

        val ekA = qr.ekPub.toHex()
        val ekB = msg.ekPub.toHex()
        for (s in listOf(alice2, bob3)) {
            val stored = E2eeStore.json.encodeToString(SessionState.serializer(), s)
            for (key in listOf(ekA, ekB)) {
                // Keys are stored as Base64; skipped-key ids carry a DH key in hex.
                val b64 = E2eeStore.json.encodeToString(DhPublicKey.Serializer, DhPublicKey(key.hexToByteArray())).trim('"')
                assertFalse(stored.contains(b64), "a stored session still holds a bootstrap key")
                assertFalse(stored.contains(key), "a stored session still holds a bootstrap key")
            }
        }
    }

    @Test
    fun `aliceProcessInit detects key substitution via different session keys`() {
        // Alice creates a QR payload (EK_A).
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")

        // Bob (legitimately) processes the QR and creates a KeyExchangeInitMessage (EK_B) and a session.
        val (_, bobSession) = KeyExchange.bobProcessQr(qr, "Bob")

        // Attacker generates their own key pair (EK_M).
        val ekM = generateX25519KeyPair()

        // Attacker computes SK_AM = SharedSecret(x25519(ekM.priv, qr.ekPub.bytes)).
        val skAM = SharedSecret(x25519(ekM.priv, qr.ekPub.bytes))

        // Attacker constructs a tampered KeyExchangeInitMessage with EK_M.pub and a keyConfirmation
        // correctly computed over (SK_AM, EK_A.pub, EK_M.pub) using KeyExchange.buildKeyConfirmation.

        // Encrypt name under SK_AM
        val kName = hkdfSha256(skAM.bytes, null, "Where-v1-SuggestedName".encodeToByteArray(), 32)
        val nonce = randomBytes(12)
        val ct = aeadEncrypt(kName, nonce, "Attacker".encodeToByteArray(), qr.ekPub.bytes + ekM.pub)

        val tamperedMsg =
            KeyExchangeInitMessage(
                ekPub = ekM.pub.copyOf(),
                keyConfirmation = KeyExchange.buildKeyConfirmation(skAM, qr.ekPub.toDhPublicKey(), DhPublicKey(ekM.pub)),
                encryptedName = nonce + ct,
            )

        // Alice processes the tampered message using KeyExchange.aliceProcessInit and derives a session.
        val aliceSession = KeyExchange.aliceProcessInit(tamperedMsg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        // Verify that Alice's session keys (rootKey) are different from Bob's session keys.
        assertNotEquals(aliceSession.rootKey, bobSession.rootKey)

        // Verify that Alice's Safety Number is over EK_M.pub, not EK_B.pub, so it won't match Bob's.
        assertEquals(safetyNumberIkm(qr.ekPub.toDhPublicKey(), DhPublicKey(ekM.pub)), aliceSession.safetyNumberIkm)
        assertNotEquals(bobSession.safetyNumberIkm, aliceSession.safetyNumberIkm)
    }

    // ---------------------------------------------------------------------------
    // Discovery token (danmarg/where#5)
    // ---------------------------------------------------------------------------

    @Test
    fun `deriveDiscoveryToken produces 16 bytes`() {
        val secret = DiscoverySecret(ByteArray(32) { it.toByte() })
        assertEquals(16, deriveDiscoveryToken(secret).size)
    }

    @Test
    fun `deriveDiscoveryToken is deterministic`() {
        val secret = DiscoverySecret(ByteArray(32) { it.toByte() })
        assertEquals(deriveDiscoveryToken(secret), deriveDiscoveryToken(secret))
    }

    @Test
    fun `deriveDiscoveryToken differs for distinct secrets`() {
        val s1 = DiscoverySecret(ByteArray(32) { it.toByte() })
        val s2 = DiscoverySecret(ByteArray(32) { (it + 1).toByte() })
        assertNotEquals(deriveDiscoveryToken(s1), deriveDiscoveryToken(s2))
    }

    @Test
    fun `QrPayload discoveryToken matches deriveDiscoveryToken on discoverySecret`() {
        val (qr, _) = KeyExchange.aliceCreateQrPayload("Alice")
        assertEquals(deriveDiscoveryToken(qr.discoverySecret), qr.discoveryToken())
    }

    @Test
    fun `discovery token is distinct from session tokens`() {
        // Ensures the discovery address and the pairwise session address never collide.
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (initMsg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val aliceSession = KeyExchange.aliceProcessInit(initMsg, aliceEkPriv, qr.ekPub.toDhPublicKey())
        assertNotEquals(qr.discoveryToken().toHex(), aliceSession.sendToken.toHex(), "Discovery token ≠ send token")
        assertNotEquals(qr.discoveryToken().toHex(), aliceSession.recvToken.toHex(), "Discovery token ≠ recv token")
    }

    // ---------------------------------------------------------------------------
    // Protocol Versioning (#194)
    // ---------------------------------------------------------------------------

    @Test
    fun `bobProcessQr rejects higher protocol version`() {
        val (qr, _) = KeyExchange.aliceCreateQrPayload("Alice")
        val highV = qr.copy(protocolVersion = SUPPORTED_MAX_VERSION + 1)
        assertFailsWith<ProtocolVersionException> {
            KeyExchange.bobProcessQr(highV, "Bob")
        }
    }

    @Test
    fun `aliceProcessInit rejects higher protocol version`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val highV = msg.copy(protocolVersion = SUPPORTED_MAX_VERSION + 1)
        assertFailsWith<ProtocolVersionException> {
            KeyExchange.aliceProcessInit(highV, aliceEkPriv, qr.ekPub.toDhPublicKey())
        }
    }

    // ---------------------------------------------------------------------------
    // Boundary checks and message destination
    // ---------------------------------------------------------------------------

    @Test
    fun `a QR whose public key is the wrong size doesn't parse`() {
        val (qr, _) = KeyExchange.aliceCreateQrPayload("Alice")
        val short = qr.ekPub.bytes.copyOf(31)
        val json = Json.encodeToString(QrPayload.serializer(), qr)
        val tampered =
            json.replace(
                Json.encodeToString(InvitePublicKey.serializer(), qr.ekPub),
                Json.encodeToString(ByteArrayBase64Serializer, short),
            )
        assertFailsWith<IllegalArgumentException> { Json.decodeFromString(QrPayload.serializer(), tampered) }
    }

    @Test
    fun `aliceProcessInit rejects a public key of the wrong size`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        assertFailsWith<ProtocolException> {
            KeyExchange.aliceProcessInit(msg.copy(ekPub = msg.ekPub + 0), aliceEkPriv, qr.ekPub.toDhPublicKey())
        }
    }

    @Test
    fun `an epoch's first message goes to the previous mailbox and later ones to the current`() {
        val (qr, aliceEkPriv) = KeyExchange.aliceCreateQrPayload("Alice")
        val (msg, _) = KeyExchange.bobProcessQr(qr, "Bob")
        val alice = KeyExchange.aliceProcessInit(msg, aliceEkPriv, qr.ekPub.toDhPublicKey())

        val first = Session.encryptMessage(alice, MessagePlaintext.Keepalive())
        assertEquals(alice.prevSendToken, first.destination)
        val second = Session.encryptMessage(first.state, MessagePlaintext.Keepalive())
        assertEquals(alice.sendToken, second.destination)
        assertNotEquals(first.destination, second.destination)
    }
}
