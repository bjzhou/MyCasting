package com.hinnka.mycasting.protocol.airplay

import com.hinnka.mycasting.protocol.airplay.AirPlayCrypto.toHexLower
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirPlayCryptoTest {

    /**
     * RFC 7748 Section 6.1 official X25519 Diffie-Hellman test vector.
     */
    @Test
    fun x25519MatchesRfc7748TestVector() {
        val alicePrivate = AirPlayCrypto.hexToBytes(
            "77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a",
        )
        val expectedAlicePublic =
            "8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a"

        val bobPrivate = AirPlayCrypto.hexToBytes(
            "5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb",
        )
        val expectedBobPublic =
            "de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f"

        val expectedShared =
            "4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742"

        val alicePublic = AirPlayCrypto.x25519Base(alicePrivate)
        val bobPublic = AirPlayCrypto.x25519Base(bobPrivate)
        assertEquals(expectedAlicePublic, alicePublic.toHexLower())
        assertEquals(expectedBobPublic, bobPublic.toHexLower())

        val sharedA = AirPlayCrypto.x25519(alicePrivate, bobPublic)
        val sharedB = AirPlayCrypto.x25519(bobPrivate, alicePublic)
        assertEquals(expectedShared, sharedA.toHexLower())
        assertArrayEquals(sharedA, sharedB)
    }

    /**
     * RFC 8032 Section 7.1 official Ed25519 Test 1 (empty message) and Test 2 (0x72).
     */
    @Test
    fun ed25519MatchesRfc8032TestVectors() {
        // Test 1: empty message
        val seed1 = AirPlayCrypto.hexToBytes(
            "9d61b19deffd5a60ba844af492ec2cc44449c5697b326919703bac031cae7f60",
        )
        val expectedPub1 =
            "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a"
        val expectedSig1 =
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"

        val pub1 = AirPlayCrypto.ed25519PublicKeyFromSeed(seed1)
        assertEquals(expectedPub1, pub1.toHexLower())

        val sig1 = AirPlayCrypto.ed25519Sign(seed1, ByteArray(0))
        assertEquals(expectedSig1, sig1.toHexLower())
        assertTrue(AirPlayCrypto.ed25519Verify(pub1, ByteArray(0), sig1))

        // Tampered signature must fail verification
        val badSig = sig1.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        assertFalse(AirPlayCrypto.ed25519Verify(pub1, ByteArray(0), badSig))

        // Test 2: 1-byte message 0x72
        val seed2 = AirPlayCrypto.hexToBytes(
            "4ccd089b28ff96da9db6c346ec114e0f5b8a319f35aba624da8cf6ed4fb8a6fb",
        )
        val expectedPub2 =
            "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c"
        val expectedSig2 =
            "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00"

        val pub2 = AirPlayCrypto.ed25519PublicKeyFromSeed(seed2)
        assertEquals(expectedPub2, pub2.toHexLower())

        val msg2 = byteArrayOf(0x72)
        val sig2 = AirPlayCrypto.ed25519Sign(seed2, msg2)
        assertEquals(expectedSig2, sig2.toHexLower())
        assertTrue(AirPlayCrypto.ed25519Verify(pub2, msg2, sig2))
        assertFalse(AirPlayCrypto.ed25519Verify(pub2, byteArrayOf(0x73), sig2))
    }

    @Test
    fun pairSetupAndPairVerifyHandshakeSucceedsEndToEnd() {
        val serverIdentity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("test-tv-uuid-1")
        val clientIdentity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("test-iphone-uuid-2")
        val session = AirPlayPairingSession(serverIdentity)

        // Step 1: /pair-setup
        val serverEdPub = session.handlePairSetup(clientIdentity.publicKey)
        assertArrayEquals(serverIdentity.publicKey, serverEdPub)

        // Step 2: /pair-verify M1
        val clientCurveSecret = AirPlayCrypto.randomBytes(32)
        val clientCurvePub = AirPlayCrypto.x25519Base(clientCurveSecret)
        val m1Request = ByteArray(68).apply {
            this[0] = 1
            System.arraycopy(clientCurvePub, 0, this, 4, 32)
            System.arraycopy(clientIdentity.publicKey, 0, this, 36, 32)
        }

        val m1Res = session.handlePairVerify(m1Request) as AirPlayPairingSession.VerifyResult.Success
        assertEquals(96, m1Res.responseBody.size)
        val serverCurvePub = m1Res.responseBody.copyOfRange(0, 32)
        val encryptedServerSig = m1Res.responseBody.copyOfRange(32, 96)

        // Client derives shared secret and verifies server signature
        val clientShared = AirPlayCrypto.x25519(clientCurveSecret, serverCurvePub)
        assertNotNull(session.sharedSecret)
        assertArrayEquals(clientShared, session.sharedSecret)

        val aesKey = AirPlayCrypto.sha512("Pair-Verify-AES-Key".toByteArray(), clientShared).copyOfRange(0, 16)
        val aesIv = AirPlayCrypto.sha512("Pair-Verify-AES-IV".toByteArray(), clientShared).copyOfRange(0, 16)
        val clientCipher = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv)

        val decryptedServerSig = clientCipher.update(encryptedServerSig)
        val serverSignedData = serverCurvePub + clientCurvePub
        assertTrue(
            "Server Ed25519 signature must verify",
            AirPlayCrypto.ed25519Verify(serverEdPub, serverSignedData, decryptedServerSig),
        )

        // Step 3: /pair-verify M2 (client signs clientCurvePub || serverCurvePub and encrypts with continuing CTR stream)
        val clientSig = AirPlayCrypto.ed25519Sign(clientIdentity.seed, clientCurvePub + serverCurvePub)
        val encryptedClientSig = clientCipher.update(clientSig)
        val m2Request = ByteArray(68).apply {
            this[0] = 0
            System.arraycopy(encryptedClientSig, 0, this, 4, 64)
        }

        val m2Res = session.handlePairVerify(m2Request)
        assertTrue("Expected M2 verification success, got $m2Res", m2Res is AirPlayPairingSession.VerifyResult.Success)
        assertTrue(session.isVerified)
    }

    @Test
    fun pairVerifyRejectsTamperedClientSignature() {
        val serverIdentity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("srv")
        val clientIdentity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("cli")
        val session = AirPlayPairingSession(serverIdentity)

        val clientCurvePub = AirPlayCrypto.x25519Base(AirPlayCrypto.randomBytes(32))
        val m1 = ByteArray(68).apply {
            this[0] = 1
            System.arraycopy(clientCurvePub, 0, this, 4, 32)
            System.arraycopy(clientIdentity.publicKey, 0, this, 36, 32)
        }
        assertTrue(session.handlePairVerify(m1) is AirPlayPairingSession.VerifyResult.Success)

        val bogusM2 = ByteArray(68).apply {
            this[0] = 0
            for (i in 4 until 68) this[i] = i.toByte()
        }
        val res = session.handlePairVerify(bogusM2)
        assertTrue(res is AirPlayPairingSession.VerifyResult.Error)
        assertEquals(401, (res as AirPlayPairingSession.VerifyResult.Error).statusCode)
        assertFalse(session.isVerified)
    }

    @Test
    fun base64RoundTripHandlesPaddingAndUnpaddedRaopStrings() {
        val raw = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val encoded = AirPlayCrypto.base64Encode(raw)
        assertArrayEquals(raw, AirPlayCrypto.base64Decode(encoded))
        // Unpadded Base64 as used in RAOP SDP a=aesiv
        assertArrayEquals(raw, AirPlayCrypto.base64Decode(encoded.trimEnd('=')))
    }

    @Test
    fun unsignedLongFormattingHandlesNegativeSigned64BitIdsOnApi24() {
        assertEquals("0", AirPlayCrypto.unsignedLongToString(0L))
        assertEquals("123456789", AirPlayCrypto.unsignedLongToString(123456789L))
        assertEquals("18446744073709551615", AirPlayCrypto.unsignedLongToString(-1L))
        assertEquals("9223372036854775808", AirPlayCrypto.unsignedLongToString(Long.MIN_VALUE))
    }
}
