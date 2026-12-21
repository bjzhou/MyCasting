package com.hinnka.mycasting.protocol.airplay

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-Kotlin port of UxPlay's clean-room FairPlay selector-2 ("FPLY" v2) receiver primitive
 * (`lib/fairplay_v2/fairplay_v2.c`, snapshot commit 026f9ba0a59d41002958e32f594c50d4be12c687).
 *
 * The protocol has three steps, all keyed off fixed-size FPLY records:
 *  - `setup`      : 16-byte request  -> 142-byte response containing the encrypted receiver SAP
 *  - `handshake`  : 164-byte request -> 32-byte confirmation response
 *  - `decryptKey` : 72-byte `ekey`   -> 16-byte raw AES key (authenticated with HMAC-SHA1)
 *
 * The block cipher used for the SAP exchange is an AES-like construction with mode-specific
 * round keys and mask tables; it is implemented here exactly as in the C reference.
 */
internal class FairPlayV2Session(
    receiverSap: ByteArray,
) {
    init {
        require(receiverSap.size == SAP_SIZE) { "FairPlay v2 receiver SAP must be 128 bytes" }
    }

    private val receiverSap: ByteArray = receiverSap.copyOf()
    private var senderSap: ByteArray = ByteArray(SAP_SIZE)
    private var mode: Int = 0
    private var hasSetup: Boolean = false
    private var hasHandshake: Boolean = false

    fun reset() {
        hasSetup = false
        hasHandshake = false
        senderSap.fill(0)
    }

    /** Processes a 16-byte selector-2 `/fp-setup` record. Returns the 142-byte response or null. */
    fun setup(request: ByteArray): ByteArray? {
        reset()
        if (request.size < 16) return null
        if (!validRecord(request, type = 1, payloadLength = 4)) return null
        if (request.u(12) != 2 || request.u(13) != 0 || request.u(14) >= 4 || request.u(15) != 0xbb) return null
        val requestMode = request.u(14)

        val response = ByteArray(SETUP_RESPONSE_SIZE)
        writeRecordHeader(response, type = 2, payloadLength = 130)
        response[12] = 2
        response[13] = requestMode.toByte()
        val encryptedSap = encryptSap(requestMode, receiverSap)
        System.arraycopy(encryptedSap, 0, response, 14, SAP_SIZE)

        mode = requestMode
        hasSetup = true
        hasHandshake = false
        senderSap.fill(0)
        return response
    }

    /** Processes a 164-byte selector-2 handshake record. Returns the 32-byte response or null. */
    fun handshake(request: ByteArray): ByteArray? {
        hasHandshake = false
        senderSap.fill(0)
        if (!hasSetup) return null
        if (request.size < HANDSHAKE_REQUEST_SIZE) return null
        if (!validRecord(request, type = 3, payloadLength = 152)) return null
        if (request.u(12) != mode) return null
        if (request.u(13) != 0x8f || request.u(14) != 0x1a || request.u(15) != 0x9c) return null

        val decryptedSenderSap = decryptSap(mode, request.copyOfRange(16, 16 + SAP_SIZE))
            ?: return null
        val expected = confirmation(decryptedSenderSap, receiverSap) ?: return null
        val provided = request.copyOfRange(144, 164)
        if (!MessageDigest.isEqual(expected, provided)) {
            senderSap.fill(0)
            return null
        }
        senderSap = decryptedSenderSap

        val response = ByteArray(HANDSHAKE_RESPONSE_SIZE)
        writeRecordHeader(response, type = 4, payloadLength = 20)
        System.arraycopy(expected, 0, response, 12, 20)
        hasHandshake = true
        return response
    }

    /** Authenticates and unwraps the 72-byte `ekey`; returns the 16-byte raw key or null. */
    fun decryptKey(encryptedKey: ByteArray): ByteArray? {
        if (!hasHandshake) return null
        if (encryptedKey.size < EKEY_SIZE) return null
        if (encryptedKey.u(0) != 0x46 || encryptedKey.u(1) != 0x50 ||
            encryptedKey.u(2) != 0x4c || encryptedKey.u(3) != 0x59 ||
            encryptedKey.u(4) != 0x01 || encryptedKey.u(5) != 0x02 ||
            encryptedKey.u(6) != 0x01 || encryptedKey.u(7) != 0x00
        ) return null
        if (be32(encryptedKey, 8) != 60 || be32(encryptedKey, 12) != 0 || be32(encryptedKey, 32) != 16) return null

        val wrappingKey = deriveWrappingKey(senderSap, receiverSap) ?: return null
        val recovered = aesEcbDecrypt(wrappingKey, encryptedKey, 56) ?: return null
        for (i in 0 until 16) {
            recovered[i] = (recovered[i].toInt() xor encryptedKey[16 + i].toInt()).toByte()
        }

        val macKey = deriveMacKey(senderSap, receiverSap) ?: return null
        val authenticated = ByteArray(52)
        System.arraycopy(encryptedKey, 0, authenticated, 0, 36)
        System.arraycopy(recovered, 0, authenticated, 36, 16)
        val expected = hmacSha1(macKey, authenticated) ?: return null
        if (!MessageDigest.isEqual(expected, encryptedKey.copyOfRange(36, 56))) {
            recovered.fill(0)
            return null
        }
        return recovered
    }

    fun isHandshakeComplete(): Boolean = hasHandshake

    // ---------------------------------------------------------------------
    // Record helpers
    // ---------------------------------------------------------------------

    private fun validRecord(record: ByteArray, type: Int, payloadLength: Int): Boolean {
        return record.size >= 12 &&
            record.u(0) == 0x46 && record.u(1) == 0x50 && record.u(2) == 0x4c && record.u(3) == 0x59 &&
            record.u(4) == 2 && record.u(5) == 1 && record.u(6) == type && record.u(7) == 0 &&
            be32(record, 8) == payloadLength
    }

    private fun writeRecordHeader(record: ByteArray, type: Int, payloadLength: Int) {
        record[0] = 0x46
        record[1] = 0x50
        record[2] = 0x4c
        record[3] = 0x59
        record[4] = 2
        record[5] = 1
        record[6] = type.toByte()
        record[7] = 0
        putBe32(record, 8, payloadLength)
    }

    // ---------------------------------------------------------------------
    // Key derivation helpers
    // ---------------------------------------------------------------------

    private fun deriveMacKey(senderSap: ByteArray, receiverSap: ByteArray): ByteArray? {
        return digest("SHA-1", MAC_PREFIX, senderSap, receiverSap, MAC_SUFFIX)?.takeIf { it.size == 20 }
    }

    private fun deriveWrappingKey(senderSap: ByteArray, receiverSap: ByteArray): ByteArray? {
        return digest("MD5", WRAPPING_PREFIX, senderSap, receiverSap, WRAPPING_SUFFIX)?.takeIf { it.size == 16 }
    }

    private fun confirmation(senderSap: ByteArray, receiverSap: ByteArray): ByteArray? {
        val macKey = deriveMacKey(senderSap, receiverSap) ?: return null
        return hmacSha1(macKey, byteArrayOf(2, 2))
    }

    private fun digest(algorithm: String, vararg chunks: ByteArray): ByteArray? {
        return try {
            val md = MessageDigest.getInstance(algorithm)
            for (chunk in chunks) md.update(chunk)
            md.digest()
        } catch (_: Exception) {
            null
        }
    }

    private fun hmacSha1(key: ByteArray, data: ByteArray): ByteArray? {
        return try {
            val mac = Mac.getInstance("HmacSHA1")
            mac.init(SecretKeySpec(key, "HmacSHA1"))
            mac.doFinal(data)
        } catch (_: Exception) {
            null
        }
    }

    private fun aesEcbDecrypt(key: ByteArray, source: ByteArray, offset: Int): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/ECB/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"))
            cipher.doFinal(source, offset, 16)
        } catch (_: Exception) {
            null
        }
    }

    // ---------------------------------------------------------------------
    // FairPlay v2 SAP block cipher (AES-like with mode-specific keys/masks)
    // ---------------------------------------------------------------------

    private fun encryptSap(sapMode: Int, plaintext: ByteArray): ByteArray {
        val keys = ROUND_KEYS[sapMode]
        val encrypted = ByteArray(SAP_SIZE)
        val previous = ByteArray(16)
        for (block in 0 until 8) {
            val state = ByteArray(16)
            for (i in 0 until 16) {
                var v = plaintext[block * 16 + i].toInt() xor INPUT_MASKS[sapMode * 16 + i]
                if (block > 0) v = v xor previous[i].toInt() xor CHAIN_MASKS[sapMode * 16 + i]
                state[i] = v.toByte()
            }
            encryptBlock(state, keys, 0)
            System.arraycopy(state, 0, previous, 0, 16)
            for (i in 0 until 16) {
                encrypted[block * 16 + i] = (state[i].toInt() xor OUTPUT_MASKS[sapMode * 16 + i]).toByte()
            }
        }
        return encrypted
    }

    private fun decryptSap(sapMode: Int, encrypted: ByteArray): ByteArray? {
        if (encrypted.size < SAP_SIZE) return null
        val keys = ROUND_KEYS[sapMode]
        val inverseSbox = INVERSE_SBOX
        val plaintext = ByteArray(SAP_SIZE)
        val previous = ByteArray(16)
        for (block in 0 until 8) {
            val state = ByteArray(16)
            for (i in 0 until 16) {
                state[i] = (encrypted[block * 16 + i].toInt() xor OUTPUT_MASKS[sapMode * 16 + i]).toByte()
            }
            val current = state.copyOf()
            decryptBlock(state, keys, 0, inverseSbox)
            for (i in 0 until 16) {
                var v = state[i].toInt() xor INPUT_MASKS[sapMode * 16 + i]
                if (block > 0) v = v xor previous[i].toInt() xor CHAIN_MASKS[sapMode * 16 + i]
                plaintext[block * 16 + i] = v.toByte()
            }
            System.arraycopy(current, 0, previous, 0, 16)
        }
        return plaintext
    }

    private fun encryptBlock(state: ByteArray, keys: ByteArray, keyOffset: Int) {
        xorKey(state, keys, keyOffset)
        sboxSubstitute(state)
        shiftRows(state)
        for (round in 1 until 10) {
            mixColumns(state)
            xorKey(state, keys, keyOffset + round * 16)
            sboxSubstitute(state)
            shiftRows(state)
        }
        xorKey(state, keys, keyOffset + 10 * 16)
    }

    private fun decryptBlock(state: ByteArray, keys: ByteArray, keyOffset: Int, inverseSbox: ByteArray) {
        xorKey(state, keys, keyOffset + 10 * 16)
        for (round in 9 downTo 1) {
            inverseShiftRows(state)
            for (i in 0 until 16) state[i] = inverseSbox[state[i].toInt() and 0xFF]
            xorKey(state, keys, keyOffset + round * 16)
            inverseMixColumns(state)
        }
        inverseShiftRows(state)
        for (i in 0 until 16) state[i] = inverseSbox[state[i].toInt() and 0xFF]
        xorKey(state, keys, keyOffset)
    }

    private fun xorKey(state: ByteArray, keys: ByteArray, offset: Int) {
        for (i in 0 until 16) state[i] = (state[i].toInt() xor keys[offset + i].toInt()).toByte()
    }

    private fun sboxSubstitute(state: ByteArray) {
        for (i in 0 until 16) state[i] = AES_SBOX[state[i].toInt() and 0xFF]
    }

    private fun shiftRows(state: ByteArray) {
        val previous = state.copyOf()
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                state[4 * column + row] = previous[4 * ((column + row) and 3) + row]
            }
        }
    }

    private fun inverseShiftRows(state: ByteArray) {
        val previous = state.copyOf()
        for (row in 0 until 4) {
            for (column in 0 until 4) {
                state[4 * column + row] = previous[4 * ((column - row + 4) and 3) + row]
            }
        }
    }

    private fun mixColumns(state: ByteArray) {
        for (column in 0 until 4) {
            val offset = column * 4
            val a = state[offset].toInt() and 0xFF
            val b = state[offset + 1].toInt() and 0xFF
            val c = state[offset + 2].toInt() and 0xFF
            val d = state[offset + 3].toInt() and 0xFF
            state[offset] = (gfMultiply(a, 2) xor gfMultiply(b, 3) xor c xor d).toByte()
            state[offset + 1] = (a xor gfMultiply(b, 2) xor gfMultiply(c, 3) xor d).toByte()
            state[offset + 2] = (a xor b xor gfMultiply(c, 2) xor gfMultiply(d, 3)).toByte()
            state[offset + 3] = (gfMultiply(a, 3) xor b xor c xor gfMultiply(d, 2)).toByte()
        }
    }

    private fun inverseMixColumns(state: ByteArray) {
        for (column in 0 until 4) {
            val offset = column * 4
            val a = state[offset].toInt() and 0xFF
            val b = state[offset + 1].toInt() and 0xFF
            val c = state[offset + 2].toInt() and 0xFF
            val d = state[offset + 3].toInt() and 0xFF
            state[offset] = (gfMultiply(a, 14) xor gfMultiply(b, 11) xor gfMultiply(c, 13) xor gfMultiply(d, 9)).toByte()
            state[offset + 1] = (gfMultiply(a, 9) xor gfMultiply(b, 14) xor gfMultiply(c, 11) xor gfMultiply(d, 13)).toByte()
            state[offset + 2] = (gfMultiply(a, 13) xor gfMultiply(b, 9) xor gfMultiply(c, 14) xor gfMultiply(d, 11)).toByte()
            state[offset + 3] = (gfMultiply(a, 11) xor gfMultiply(b, 13) xor gfMultiply(c, 9) xor gfMultiply(d, 14)).toByte()
        }
    }

    private fun gfMultiply(aIn: Int, bIn: Int): Int {
        var a = aIn and 0xFF
        var b = bIn and 0xFF
        var product = 0
        while (b != 0) {
            if ((b and 1) != 0) product = product xor a
            a = ((a shl 1) xor (if ((a and 0x80) != 0) 0x1b else 0)) and 0xFF
            b = b ushr 1
        }
        return product and 0xFF
    }

    // ---------------------------------------------------------------------
    // Byte helpers
    // ---------------------------------------------------------------------

    private fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF

    private fun be32(buf: ByteArray, off: Int): Int {
        return ((buf[off].toInt() and 0xFF) shl 24) or
            ((buf[off + 1].toInt() and 0xFF) shl 16) or
            ((buf[off + 2].toInt() and 0xFF) shl 8) or
            (buf[off + 3].toInt() and 0xFF)
    }

    private fun putBe32(buf: ByteArray, off: Int, value: Int) {
        buf[off] = (value ushr 24).toByte()
        buf[off + 1] = (value ushr 16).toByte()
        buf[off + 2] = (value ushr 8).toByte()
        buf[off + 3] = value.toByte()
    }

    companion object {
        const val SAP_SIZE = 128
        const val SETUP_REQUEST_SIZE = 16
        const val SETUP_RESPONSE_SIZE = 142
        const val HANDSHAKE_REQUEST_SIZE = 164
        const val HANDSHAKE_RESPONSE_SIZE = 32
        const val EKEY_SIZE = 72

        /** Creates a session with a fresh random 128-byte receiver SAP (as `fairplay_v2_init`). */
        fun newRandom(random: SecureRandom = SecureRandom()): FairPlayV2Session {
            val sap = ByteArray(SAP_SIZE)
            sap[1] = 1
            val randomPart = ByteArray(SAP_SIZE - 2)
            random.nextBytes(randomPart)
            System.arraycopy(randomPart, 0, sap, 2, randomPart.size)
            return FairPlayV2Session(sap)
        }

        private val AES_SBOX: ByteArray = byteArrayOf(
        0x63, 0x7c, 0x77, 0x7b, 0xf2.toByte(), 0x6b, 0x6f, 0xc5.toByte(), 0x30, 0x01, 0x67, 0x2b, 0xfe.toByte(), 0xd7.toByte(), 0xab.toByte(), 0x76,
        0xca.toByte(), 0x82.toByte(), 0xc9.toByte(), 0x7d, 0xfa.toByte(), 0x59, 0x47, 0xf0.toByte(), 0xad.toByte(), 0xd4.toByte(), 0xa2.toByte(), 0xaf.toByte(), 0x9c.toByte(), 0xa4.toByte(), 0x72, 0xc0.toByte(),
        0xb7.toByte(), 0xfd.toByte(), 0x93.toByte(), 0x26, 0x36, 0x3f, 0xf7.toByte(), 0xcc.toByte(), 0x34, 0xa5.toByte(), 0xe5.toByte(), 0xf1.toByte(), 0x71, 0xd8.toByte(), 0x31, 0x15,
        0x04, 0xc7.toByte(), 0x23, 0xc3.toByte(), 0x18, 0x96.toByte(), 0x05, 0x9a.toByte(), 0x07, 0x12, 0x80.toByte(), 0xe2.toByte(), 0xeb.toByte(), 0x27, 0xb2.toByte(), 0x75,
        0x09, 0x83.toByte(), 0x2c, 0x1a, 0x1b, 0x6e, 0x5a, 0xa0.toByte(), 0x52, 0x3b, 0xd6.toByte(), 0xb3.toByte(), 0x29, 0xe3.toByte(), 0x2f, 0x84.toByte(),
        0x53, 0xd1.toByte(), 0x00, 0xed.toByte(), 0x20, 0xfc.toByte(), 0xb1.toByte(), 0x5b, 0x6a, 0xcb.toByte(), 0xbe.toByte(), 0x39, 0x4a, 0x4c, 0x58, 0xcf.toByte(),
        0xd0.toByte(), 0xef.toByte(), 0xaa.toByte(), 0xfb.toByte(), 0x43, 0x4d, 0x33, 0x85.toByte(), 0x45, 0xf9.toByte(), 0x02, 0x7f, 0x50, 0x3c, 0x9f.toByte(), 0xa8.toByte(),
        0x51, 0xa3.toByte(), 0x40, 0x8f.toByte(), 0x92.toByte(), 0x9d.toByte(), 0x38, 0xf5.toByte(), 0xbc.toByte(), 0xb6.toByte(), 0xda.toByte(), 0x21, 0x10, 0xff.toByte(), 0xf3.toByte(), 0xd2.toByte(),
        0xcd.toByte(), 0x0c, 0x13, 0xec.toByte(), 0x5f, 0x97.toByte(), 0x44, 0x17, 0xc4.toByte(), 0xa7.toByte(), 0x7e, 0x3d, 0x64, 0x5d, 0x19, 0x73,
        0x60, 0x81.toByte(), 0x4f, 0xdc.toByte(), 0x22, 0x2a, 0x90.toByte(), 0x88.toByte(), 0x46, 0xee.toByte(), 0xb8.toByte(), 0x14, 0xde.toByte(), 0x5e, 0x0b, 0xdb.toByte(),
        0xe0.toByte(), 0x32, 0x3a, 0x0a, 0x49, 0x06, 0x24, 0x5c, 0xc2.toByte(), 0xd3.toByte(), 0xac.toByte(), 0x62, 0x91.toByte(), 0x95.toByte(), 0xe4.toByte(), 0x79,
        0xe7.toByte(), 0xc8.toByte(), 0x37, 0x6d, 0x8d.toByte(), 0xd5.toByte(), 0x4e, 0xa9.toByte(), 0x6c, 0x56, 0xf4.toByte(), 0xea.toByte(), 0x65, 0x7a, 0xae.toByte(), 0x08,
        0xba.toByte(), 0x78, 0x25, 0x2e, 0x1c, 0xa6.toByte(), 0xb4.toByte(), 0xc6.toByte(), 0xe8.toByte(), 0xdd.toByte(), 0x74, 0x1f, 0x4b, 0xbd.toByte(), 0x8b.toByte(), 0x8a.toByte(),
        0x70, 0x3e, 0xb5.toByte(), 0x66, 0x48, 0x03, 0xf6.toByte(), 0x0e, 0x61, 0x35, 0x57, 0xb9.toByte(), 0x86.toByte(), 0xc1.toByte(), 0x1d, 0x9e.toByte(),
        0xe1.toByte(), 0xf8.toByte(), 0x98.toByte(), 0x11, 0x69, 0xd9.toByte(), 0x8e.toByte(), 0x94.toByte(), 0x9b.toByte(), 0x1e, 0x87.toByte(), 0xe9.toByte(), 0xce.toByte(), 0x55, 0x28, 0xdf.toByte(),
        0x8c.toByte(), 0xa1.toByte(), 0x89.toByte(), 0x0d, 0xbf.toByte(), 0xe6.toByte(), 0x42, 0x68, 0x41, 0x99.toByte(), 0x2d, 0x0f, 0xb0.toByte(), 0x54, 0xbb.toByte(), 0x16,
    )

        private val INVERSE_SBOX: ByteArray = ByteArray(256).also { inverse ->
            for (i in 0 until 256) inverse[((AES_SBOX[i].toInt() and 0xFF))] = i.toByte()
        }

        private val INPUT_MASKS: IntArray = intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 8, 14, 49, 93, 204, 193, 78, 120, 144, 39, 84, 216, 22, 218, 65, 56, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)

        private val OUTPUT_MASKS: IntArray = intArrayOf(215, 34, 161, 186, 170, 16, 138, 245, 192, 216, 11, 60, 255, 237, 147, 225, 75, 102, 143, 87, 169, 3, 134, 157, 255, 220, 120, 18, 181, 112, 62, 197, 188, 183, 75, 177, 206, 221, 211, 94, 9, 200, 42, 115, 230, 99, 118, 238, 3, 233, 75, 217, 18, 175, 69, 141, 199, 122, 242, 81, 114, 108, 22, 165)

        private val CHAIN_MASKS: IntArray = intArrayOf(48, 225, 228, 79, 170, 3, 110, 102, 222, 210, 56, 222, 198, 5, 32, 58, 117, 110, 176, 15, 230, 250, 14, 163, 182, 240, 139, 119, 252, 114, 70, 39, 27, 90, 99, 84, 164, 242, 89, 49, 119, 142, 208, 5, 188, 15, 114, 228, 106, 99, 96, 229, 224, 197, 237, 164, 118, 15, 72, 213, 94, 128, 146, 132)

        private val MAC_PREFIX: ByteArray = byteArrayOf(
            0x61, 0x73, 0x64, 0x69, 0x75, 0x41, 0x44, 0x38, 0x41, 0x4b, 0x41, 0x39, 0x61, 0x3e, 0x2f, 0x3f,
    )

        private val MAC_SUFFIX: ByteArray = byteArrayOf(
            0x21, 0x44, 0x34, 0x48, 0x26, 0x32, 0x2a, 0x32, 0x30, 0x33, 0x6b, 0x6a, 0x67, 0x68, 0x61, 0x39,
    )

        private val WRAPPING_PREFIX: ByteArray = byteArrayOf(
            0x23, 0x6c, 0x2a, 0x47, 0x59, 0x26, 0x63, 0x71, 0x6e, 0x77, 0x6f, 0x2a, 0x26, 0x35, 0x73, 0x64,
    )

        private val WRAPPING_SUFFIX: ByteArray = byteArrayOf(
            0x35, 0x37, 0x62, 0x76, 0x26, 0x25, 0x6e, 0x69, 0x75, 0x6c, 0x71, 0x70, 0x64, 0x67, 0x33, 0x7a,
    )

        private val ROUND_KEYS: Array<ByteArray> = arrayOf(
            hexToBytes("523263286e2de137049c00832cd656070628a0846816a5207280964167be739daaa7fe01c2b15b21b031cd60d78fbefddd09aa0f1fb8f12eaf893c4e780682b3ba1ac7b3a5a2369d0a2b0ad3722d886072de17f3d77c216edd572bbdaf7aa3dd88d4d68a5fa8f7e482ffdc592d857f845f06895200ae7eb68251a2efafd4dd6b97c7f62b9769889d15382a72baecf71942af22dfd5c6aa42c0fe80307a1277296a7826bfc28ca7b268baa64b2d9d49bf"),
            hexToBytes("d5a9ce40a0f13f2229f9fc95e08eec568e837ccb618bcbd7015ec427a8d2509339d0a009585b6bde5905aff9f1d7ff6a33c6a2a86b9dc9763298668fc34f99e5bf287b86d4b5b2f0e62dd47f25624d9a05cbc3b9d17e71493753a5361231e8ace2505270332e2339047d860f164c6ea38bcf5837b8e17b0ebc9cfd01aad093a27b13629bc3f219957f6ee494d5be7736cee667980d147e0d727a9a99a7c4edafafd5919340a4e654640182428969293a"),
            hexToBytes("86989d3be7920dc2f5e37fd5f61124af7494da7735e813a22e6ac2d994cda344cb9ec155fe76d2f7d01c102e44d1b36af1f3c34e0f8511b9df9901979b48b2fdabc4975aa44186e37bd88774e0903589db5230bb7f13b65804cb312ce45b04a5c2a036d2bdb3808ab978b1a65d23b503a4754d9e19c6cd14a0be7cb2fd9dc9b17aa885ca636e48dec3d0346c3e4dfddd82fc4478e1920ca6224238ca1c0fc5177eedff55ed156b1c0842aafbfbe63371"),
            hexToBytes("48cb53065e61a30ea823779991ed11e35c6b5d40f0605667e9369b7a54370eb8c4c0316034a06707dd96fc7d89a1f2c5f24997c7c6e9f0c01b7f0cbd92defe78e7f22b88211bdb483a64d7f5a8ba298d0357764a224cad0218287af7b092537a6cbaacad4ef601af56de7b58e64c2822058e3f234b783e8c1da645d4fbea6df602b27d2c49ca43a0546c0674af866b825dcd6e5514072df5406b2b81efed40033d2d5e53386c7df2add2e1aff7294558"),
        )

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = ((Character.digit(hex[i * 2], 16) shl 4) or Character.digit(hex[i * 2 + 1], 16)).toByte()
            }
            return out
        }
    }
}
