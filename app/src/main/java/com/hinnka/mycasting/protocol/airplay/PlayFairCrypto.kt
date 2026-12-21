package com.hinnka.mycasting.protocol.airplay

/**
 * Pure-Kotlin port of the legacy FairPlay SAP v3 ("PlayFair") key derivation used by
 * UxPlay (`lib/playfair` C sources, GPL-3.0).
 *
 * Input to [decrypt] is the 164-byte selector-3 `/fp-setup` handshake request captured in
 * the receiver's FairPlay session and the 72-byte `ekey` from RTSP `SETUP`; output is the
 * 16-byte AES key that, once hashed with the pair-verify ECDH secret (SHA-512), becomes
 * the EAES key used for mirroring.
 *
 * The arithmetic mirrors the C implementation exactly (32-bit wrapping, little-endian
 * word views of byte buffers, unsigned shifts/divisions where C used `unsigned`).
 */
internal object PlayFairCrypto {

    private val T = PlayFairTables

    private val MD5_SHIFT = intArrayOf(
        7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
        5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
        4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
        6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21,
    )

    /**
     * The 64 standard MD5 sine constants (`floor(abs(sin(i + 1)) * 2^32)`), hardcoded so the
     * key schedule is bit-identical across JVM/Android libm implementations.
     */
    private val MD5_CONSTANT: IntArray = intArrayOf(
        0xd76aa478.toInt(), 0xe8c7b756.toInt(), 0x242070db, 0xc1bdceee.toInt(),
        0xf57c0faf.toInt(), 0x4787c62a, 0xa8304613.toInt(), 0xfd469501.toInt(),
        0x698098d8, 0x8b44f7af.toInt(), 0xffff5bb1.toInt(), 0x895cd7be.toInt(),
        0x6b901122, 0xfd987193.toInt(), 0xa679438e.toInt(), 0x49b40821,
        0xf61e2562.toInt(), 0xc040b340.toInt(), 0x265e5a51, 0xe9b6c7aa.toInt(),
        0xd62f105d.toInt(), 0x02441453, 0xd8a1e681.toInt(), 0xe7d3fbc8.toInt(),
        0x21e1cde6, 0xc33707d6.toInt(), 0xf4d50d87.toInt(), 0x455a14ed,
        0xa9e3e905.toInt(), 0xfcefa3f8.toInt(), 0x676f02d9, 0x8d2a4c8a.toInt(),
        0xfffa3942.toInt(), 0x8771f681.toInt(), 0x6d9d6122, 0xfde5380c.toInt(),
        0xa4beea44.toInt(), 0x4bdecfa9, 0xf6bb4b60.toInt(), 0xbebfbc70.toInt(),
        0x289b7ec6, 0xeaa127fa.toInt(), 0xd4ef3085.toInt(), 0x04881d05,
        0xd9d4d039.toInt(), 0xe6db99e5.toInt(), 0x1fa27cf8, 0xc4ac5665.toInt(),
        0xf4292244.toInt(), 0x432aff97, 0xab9423a7.toInt(), 0xfc93a039.toInt(),
        0x655b59c3, 0x8f0ccc92.toInt(), 0xffeff47d.toInt(), 0x85845dd1.toInt(),
        0x6fa87e4f, 0xfe2ce6e0.toInt(), 0xa3014314.toInt(), 0x4e0811a1,
        0xf7537e82.toInt(), 0xbd3af235.toInt(), 0x2ad7d2bb, 0xeb86d391.toInt(),
    )

    private val INDEX_MANGLE = intArrayOf(0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36, 0x6C)

    private fun ByteArray.u(i: Int): Int = this[i].toInt() and 0xFF

    private fun le32(buf: ByteArray, off: Int): Int {
        return (buf[off].toInt() and 0xFF) or
            ((buf[off + 1].toInt() and 0xFF) shl 8) or
            ((buf[off + 2].toInt() and 0xFF) shl 16) or
            ((buf[off + 3].toInt() and 0xFF) shl 24)
    }

    private fun putLe32(buf: ByteArray, off: Int, value: Int) {
        buf[off] = value.toByte()
        buf[off + 1] = (value ushr 8).toByte()
        buf[off + 2] = (value ushr 16).toByte()
        buf[off + 3] = (value ushr 24).toByte()
    }

    private fun rol32(value: Int, count: Int): Int = (value shl count) or (value ushr (32 - count))

    private fun rol8(value: Int, count: Int): Int =
        ((value shl count) and 0xFF) or ((value and 0xFF) ushr (8 - count))

    private fun u32Mod(value: Int, mod: Int): Int =
        ((value.toLong() and 0xFFFFFFFFL) % mod.toLong()).toInt()

    /**
     * Decrypts the 72-byte `ekey` using the 164-byte `/fp-setup` handshake request.
     * Mirrors `playfair_decrypt(message3, cipherText, keyOut)`.
     */
    fun decrypt(message3: ByteArray, ekey: ByteArray): ByteArray {
        require(message3.size == 164) { "PlayFair handshake request must be 164 bytes, got ${message3.size}" }
        require(ekey.size == 72) { "FairPlay ekey must be 72 bytes, got ${ekey.size}" }

        val sessionKey = generateSessionKey(T.DEFAULT_SAP, message3)
        val keySchedule = generateKeySchedule(sessionKey)

        val blockIn = ByteArray(16)
        for (i in 0 until 16) {
            blockIn[i] = (ekey[56 + i].toInt() xor T.Z_KEY[i].toInt()).toByte()
        }
        cycle(blockIn, keySchedule)

        val keyOut = ByteArray(16)
        for (i in 0 until 16) {
            var v = (blockIn[i].toInt() and 0xFF) xor (ekey[16 + i].toInt() and 0xFF)
            v = v xor (T.X_KEY[i].toInt() and 0xFF)
            v = v xor (T.Z_KEY[i].toInt() and 0xFF)
            keyOut[i] = v.toByte()
        }
        return keyOut
    }

    /** Mirrors `generate_session_key(oldSap, messageIn, sessionKey)` in omg_hax.c. */
    fun generateSessionKey(oldSap: ByteArray, messageIn: ByteArray): ByteArray {
        val decryptedMessage = ByteArray(128)
        decryptMessage(messageIn, decryptedMessage)

        val newSap = ByteArray(320)
        System.arraycopy(T.STATIC_SOURCE_1, 0, newSap, 0x000, 17)
        System.arraycopy(decryptedMessage, 0, newSap, 0x011, 128)
        System.arraycopy(oldSap, 0x080, newSap, 0x091, 128)
        System.arraycopy(T.STATIC_SOURCE_2, 0, newSap, 0x111, 47)

        val sessionKey = T.INITIAL_SESSION_KEY.copyOf()
        for (round in 0 until 5) {
            val base = newSap.copyOfRange(round * 64, round * 64 + 64)
            val md5 = ByteArray(16)
            modifiedMd5(base, sessionKey, md5)
            sapHash(base, sessionKey)
            for (i in 0 until 4) {
                putLe32(sessionKey, i * 4, le32(sessionKey, i * 4) + le32(md5, i * 4))
            }
        }

        for (i in 0 until 16 step 4) {
            val a = sessionKey[i]
            sessionKey[i] = sessionKey[i + 3]
            sessionKey[i + 3] = a
            val b = sessionKey[i + 1]
            sessionKey[i + 1] = sessionKey[i + 2]
            sessionKey[i + 2] = b
        }
        for (i in 0 until 16) {
            sessionKey[i] = (sessionKey.u(i) xor 121).toByte()
        }
        return sessionKey
    }

    /** Mirrors `generate_key_schedule(key_material, key_schedule[11][4])`. */
    private fun generateKeySchedule(keyMaterial: ByteArray): Array<IntArray> {
        val ks = Array(11) { IntArray(4) }
        val buf = ByteArray(16)
        for (i in 0 until 16) buf[i] = (keyMaterial[i].toInt() xor T.T_KEY[i].toInt()).toByte()

        var ti = 0
        for (round in 0 until 11) {
            ks[round][0] = le32(buf, 0)
            val base0 = ((31 * ti) % 40) * 256
            val base1 = ((31 * (ti + 1)) % 40) * 256
            val base2 = ((31 * (ti + 2)) % 40) * 256
            val base3 = ((31 * (ti + 3)) % 40) * 256
            ti += 4

            buf[0] = (buf.u(0) xor T.TABLE_S1.u(base0 + buf.u(13)) xor INDEX_MANGLE[round]).toByte()
            buf[1] = (buf.u(1) xor T.TABLE_S1.u(base1 + buf.u(14))).toByte()
            buf[2] = (buf.u(2) xor T.TABLE_S1.u(base2 + buf.u(15))).toByte()
            buf[3] = (buf.u(3) xor T.TABLE_S1.u(base3 + buf.u(12))).toByte()

            ks[round][1] = le32(buf, 4)
            putLe32(buf, 4, le32(buf, 4) xor le32(buf, 0))
            ks[round][2] = le32(buf, 8)
            putLe32(buf, 8, le32(buf, 8) xor le32(buf, 4))
            ks[round][3] = le32(buf, 12)
            putLe32(buf, 12, le32(buf, 12) xor le32(buf, 8))
        }
        return ks
    }

    private fun permuteBlock1(block: ByteArray) {
        val table = T.TABLE_S3
        block[0] = table.u(0x000 + block.u(0)).toByte()
        block[4] = table.u(0x400 + block.u(4)).toByte()
        block[8] = table.u(0x800 + block.u(8)).toByte()
        block[12] = table.u(0xC00 + block.u(12)).toByte()

        var tmp = block[13]
        block[13] = table.u(0x100 + block.u(9)).toByte()
        block[9] = table.u(0xD00 + block.u(5)).toByte()
        block[5] = table.u(0x900 + block.u(1)).toByte()
        block[1] = table.u(0x500 + (tmp.toInt() and 0xFF)).toByte()

        tmp = block[2]
        block[2] = table.u(0xA00 + block.u(10)).toByte()
        block[10] = table.u(0x200 + (tmp.toInt() and 0xFF)).toByte()
        tmp = block[6]
        block[6] = table.u(0xE00 + block.u(14)).toByte()
        block[14] = table.u(0x600 + (tmp.toInt() and 0xFF)).toByte()

        tmp = block[3]
        block[3] = table.u(0xF00 + block.u(7)).toByte()
        block[7] = table.u(0x300 + block.u(11)).toByte()
        block[11] = table.u(0x700 + block.u(15)).toByte()
        block[15] = table.u(0xB00 + (tmp.toInt() and 0xFF)).toByte()
    }

    private fun permuteBlock2(block: ByteArray, round: Int) {
        val table = T.TABLE_S4
        fun lookup(i: Int, b: Int): Int {
            val idx = (71 * i) % 144
            return table.u(idx * 256 + b)
        }

        val base = round * 16
        block[0] = lookup(base + 0, block.u(0)).toByte()
        block[4] = lookup(base + 4, block.u(4)).toByte()
        block[8] = lookup(base + 8, block.u(8)).toByte()
        block[12] = lookup(base + 12, block.u(12)).toByte()

        var tmp = block[13]
        block[13] = lookup(base + 13, block.u(9)).toByte()
        block[9] = lookup(base + 9, block.u(5)).toByte()
        block[5] = lookup(base + 5, block.u(1)).toByte()
        block[1] = lookup(base + 1, tmp.toInt() and 0xFF).toByte()

        tmp = block[2]
        block[2] = lookup(base + 2, block.u(10)).toByte()
        block[10] = lookup(base + 10, tmp.toInt() and 0xFF).toByte()
        tmp = block[6]
        block[6] = lookup(base + 6, block.u(14)).toByte()
        block[14] = lookup(base + 14, tmp.toInt() and 0xFF).toByte()

        tmp = block[3]
        block[3] = lookup(base + 3, block.u(7)).toByte()
        block[7] = lookup(base + 7, block.u(11)).toByte()
        block[11] = lookup(base + 11, block.u(15)).toByte()
        block[15] = lookup(base + 15, tmp.toInt() and 0xFF).toByte()
    }

    /** Mirrors `cycle(block, key_schedule)` in omg_hax.c. */
    private fun cycle(block: ByteArray, keySchedule: Array<IntArray>) {
        for (j in 0 until 4) {
            putLe32(block, j * 4, le32(block, j * 4) xor keySchedule[10][j])
        }
        permuteBlock1(block)

        val s5 = T.TABLE_S5
        val s6 = T.TABLE_S6
        val s7 = T.TABLE_S7
        val s8 = T.TABLE_S8

        for (round in 0 until 9) {
            val k = keySchedule[9 - round]
            val k0 = k[0]
            val k1 = k[1]
            val k2 = k[2]
            val k3 = k[3]

            val w0 = s5[block.u(3) xor ((k0 ushr 24) and 0xFF)] xor
                s6[block.u(2) xor ((k0 ushr 16) and 0xFF)] xor
                s8[block.u(0) xor (k0 and 0xFF)] xor
                s7[block.u(1) xor ((k0 ushr 8) and 0xFF)]
            val w1 = s5[block.u(7) xor ((k1 ushr 24) and 0xFF)] xor
                s6[block.u(6) xor ((k1 ushr 16) and 0xFF)] xor
                s7[block.u(5) xor ((k1 ushr 8) and 0xFF)] xor
                s8[block.u(4) xor (k1 and 0xFF)]
            val w2 = s5[block.u(11) xor ((k2 ushr 24) and 0xFF)] xor
                s6[block.u(10) xor ((k2 ushr 16) and 0xFF)] xor
                s7[block.u(9) xor ((k2 ushr 8) and 0xFF)] xor
                s8[block.u(8) xor (k2 and 0xFF)]
            val w3 = s5[block.u(15) xor ((k3 ushr 24) and 0xFF)] xor
                s6[block.u(14) xor ((k3 ushr 16) and 0xFF)] xor
                s7[block.u(13) xor ((k3 ushr 8) and 0xFF)] xor
                s8[block.u(12) xor (k3 and 0xFF)]

            putLe32(block, 0, w0)
            putLe32(block, 4, w1)
            putLe32(block, 8, w2)
            putLe32(block, 12, w3)

            permuteBlock2(block, 8 - round)
        }

        for (j in 0 until 4) {
            putLe32(block, j * 4, le32(block, j * 4) xor keySchedule[0][j])
        }
    }

    /** Mirrors `decryptMessage(messageIn, decryptedMessage)` in omg_hax.c. */
    private fun decryptMessage(messageIn: ByteArray, decryptedMessage: ByteArray) {
        val mode = messageIn[12].toInt() and 0xFF
        require(mode < 4) { "Invalid FairPlay message mode $mode" }
        val buffer = ByteArray(16)
        val tableS2 = T.TABLE_S2
        val tableS9 = T.TABLE_S9
        val tableS10 = T.TABLE_S10
        val messageKey = T.MESSAGE_KEY
        val messageIv = T.MESSAGE_IV

        for (i in 0 until 8) {
            for (j in 0 until 16) {
                buffer[j] = if (mode == 3) {
                    messageIn[(0x80 - 0x10 * i) + j]
                } else {
                    messageIn[0x10 * (i + 1) + j]
                }
            }

            for (j in 0 until 9) {
                val base = 0x80 - 0x10 * j
                fun sub(offset: Int, b: Int): Int {
                    val tableIdx = ((97 * (base + offset)) % 144) * 256
                    return tableS2.u(tableIdx + b) xor messageKey.u(mode * 144 + base + offset)
                }

                buffer[0x0] = sub(0x0, buffer.u(0x0)).toByte()
                buffer[0x4] = sub(0x4, buffer.u(0x4)).toByte()
                buffer[0x8] = sub(0x8, buffer.u(0x8)).toByte()
                buffer[0xc] = sub(0xc, buffer.u(0xc)).toByte()

                var tmp = buffer[0x0d]
                buffer[0x0d] = sub(0x0d, buffer.u(0x09)).toByte()
                buffer[0x09] = sub(0x09, buffer.u(0x05)).toByte()
                buffer[0x05] = sub(0x05, buffer.u(0x01)).toByte()
                buffer[0x01] = sub(0x01, tmp.toInt() and 0xFF).toByte()

                tmp = buffer[0x02]
                buffer[0x02] = sub(0x02, buffer.u(0x0a)).toByte()
                buffer[0x0a] = sub(0x0a, tmp.toInt() and 0xFF).toByte()
                tmp = buffer[0x06]
                buffer[0x06] = sub(0x06, buffer.u(0x0e)).toByte()
                buffer[0x0e] = sub(0x0e, tmp.toInt() and 0xFF).toByte()

                tmp = buffer[0x03]
                buffer[0x03] = sub(0x03, buffer.u(0x07)).toByte()
                buffer[0x07] = sub(0x07, buffer.u(0x0b)).toByte()
                buffer[0x0b] = sub(0x0b, buffer.u(0x0f)).toByte()
                buffer[0x0f] = sub(0x0f, tmp.toInt() and 0xFF).toByte()

                val w0 = tableS9[0x000 + buffer.u(0x0)] xor tableS9[0x100 + buffer.u(0x1)] xor
                    tableS9[0x200 + buffer.u(0x2)] xor tableS9[0x300 + buffer.u(0x3)]
                val w1 = tableS9[0x000 + buffer.u(0x4)] xor tableS9[0x100 + buffer.u(0x5)] xor
                    tableS9[0x200 + buffer.u(0x6)] xor tableS9[0x300 + buffer.u(0x7)]
                val w2 = tableS9[0x000 + buffer.u(0x8)] xor tableS9[0x100 + buffer.u(0x9)] xor
                    tableS9[0x200 + buffer.u(0xa)] xor tableS9[0x300 + buffer.u(0xb)]
                val w3 = tableS9[0x000 + buffer.u(0xc)] xor tableS9[0x100 + buffer.u(0xd)] xor
                    tableS9[0x200 + buffer.u(0xe)] xor tableS9[0x300 + buffer.u(0xf)]
                putLe32(buffer, 0, w0)
                putLe32(buffer, 4, w1)
                putLe32(buffer, 8, w2)
                putLe32(buffer, 12, w3)
            }

            // Table-s10 permutation
            buffer[0x0] = tableS10[(0x0 shl 8) + buffer.u(0x0)].toByte()
            buffer[0x4] = tableS10[(0x4 shl 8) + buffer.u(0x4)].toByte()
            buffer[0x8] = tableS10[(0x8 shl 8) + buffer.u(0x8)].toByte()
            buffer[0xc] = tableS10[(0xc shl 8) + buffer.u(0xc)].toByte()

            var tmp = buffer[0x0d]
            buffer[0x0d] = tableS10[(0x0d shl 8) + buffer.u(0x09)].toByte()
            buffer[0x09] = tableS10[(0x09 shl 8) + buffer.u(0x05)].toByte()
            buffer[0x05] = tableS10[(0x05 shl 8) + buffer.u(0x01)].toByte()
            buffer[0x01] = tableS10[(0x01 shl 8) + (tmp.toInt() and 0xFF)].toByte()

            tmp = buffer[0x02]
            buffer[0x02] = tableS10[(0x02 shl 8) + buffer.u(0x0a)].toByte()
            buffer[0x0a] = tableS10[(0x0a shl 8) + (tmp.toInt() and 0xFF)].toByte()
            tmp = buffer[0x06]
            buffer[0x06] = tableS10[(0x06 shl 8) + buffer.u(0x0e)].toByte()
            buffer[0x0e] = tableS10[(0x0e shl 8) + (tmp.toInt() and 0xFF)].toByte()

            tmp = buffer[0x03]
            buffer[0x03] = tableS10[(0x03 shl 8) + buffer.u(0x07)].toByte()
            buffer[0x07] = tableS10[(0x07 shl 8) + buffer.u(0x0b)].toByte()
            buffer[0x0b] = tableS10[(0x0b shl 8) + buffer.u(0x0f)].toByte()
            buffer[0x0f] = tableS10[(0x0f shl 8) + (tmp.toInt() and 0xFF)].toByte()

            if (mode != 3) {
                val xorWith = if (i > 0) messageIn else messageIv
                val xorOffset = if (i > 0) 0x10 * i else mode * 16
                val outOffset = 0x10 * i
                for (j in 0 until 16) {
                    decryptedMessage[outOffset + j] = (buffer[j].toInt() xor xorWith[xorOffset + j].toInt()).toByte()
                }
            } else {
                val outOffset = 0x70 - 0x10 * i
                val xorWith = if (i < 7) messageIn else messageIv
                val xorOffset = if (i < 7) 0x70 - 0x10 * i else mode * 16
                for (j in 0 until 16) {
                    decryptedMessage[outOffset + j] = (buffer[j].toInt() xor xorWith[xorOffset + j].toInt()).toByte()
                }
            }
        }
    }

    /** Mirrors `modified_md5(originalblockIn, keyIn, keyOut)` in modified_md5.c. */
    private fun modifiedMd5(originalBlockIn: ByteArray, keyIn: ByteArray, keyOut: ByteArray) {
        val blockWords = IntArray(16) { le32(originalBlockIn, it * 4) }
        var a = le32(keyIn, 0)
        var b = le32(keyIn, 4)
        var c = le32(keyIn, 8)
        var d = le32(keyIn, 12)

        fun f(x: Int, y: Int, z: Int): Int = (x and y) or (x.inv() and z)
        fun g(x: Int, y: Int, z: Int): Int = (x and z) or (y and z.inv())
        fun h(x: Int, y: Int, z: Int): Int = x xor y xor z
        fun ii(x: Int, y: Int, z: Int): Int = y xor (x or z.inv())

        fun swapWords(i: Int, j: Int) {
            val tmp = blockWords[i]
            blockWords[i] = blockWords[j]
            blockWords[j] = tmp
        }

        for (i in 0 until 64) {
            val j = when {
                i < 16 -> i
                i < 32 -> (5 * i + 1) % 16
                i < 48 -> (3 * i + 5) % 16
                else -> 7 * i % 16
            }
            val input = Integer.reverseBytes(blockWords[j])
            var z = a + input + MD5_CONSTANT[i]
            z = when {
                i < 16 -> rol32(z + f(b, c, d), MD5_SHIFT[i])
                i < 32 -> rol32(z + g(b, c, d), MD5_SHIFT[i])
                i < 48 -> rol32(z + h(b, c, d), MD5_SHIFT[i])
                else -> rol32(z + ii(b, c, d), MD5_SHIFT[i])
            }
            z += b
            val tmp = d
            d = c
            c = b
            b = z
            a = tmp
            if (i == 31) {
                swapWords(a and 15, b and 15)
                swapWords(c and 15, d and 15)
                swapWords((a ushr 4) and 15, (b ushr 4) and 15)
                swapWords((a ushr 8) and 15, (b ushr 8) and 15)
                swapWords((a ushr 12) and 15, (b ushr 12) and 15)
            }
        }

        putLe32(keyOut, 0, le32(keyIn, 0) + a)
        putLe32(keyOut, 4, le32(keyIn, 4) + b)
        putLe32(keyOut, 8, le32(keyIn, 8) + c)
        putLe32(keyOut, 12, le32(keyIn, 12) + d)
    }

    /** Mirrors `sap_hash(blockIn, keyOut)` in sap_hash.c (including `garble`). */
    private fun sapHash(blockIn: ByteArray, keyOut: ByteArray) {
        val blockWords = IntArray(16) { le32(blockIn, it * 4) }
        val buffer1 = ByteArray(210)
        for (i in 0 until 210) {
            val word = blockWords[(i % 64) shr 2]
            val shift = (3 - (i % 4)) shl 3
            buffer1[i] = ((word ushr shift) and 0xFF).toByte()
        }
        for (i in 0 until 840) {
            val x = buffer1.u(u32Mod(i - 155, 210))
            val y = buffer1.u(u32Mod(i - 57, 210))
            val z = buffer1.u(u32Mod(i - 13, 210))
            val w = buffer1.u(i % 210)
            val value = (rol8(y, 5) + (rol8(z, 3) xor w) - rol8(x, 7)) and 0xFF
            buffer1[i % 210] = value.toByte()
        }

        val buffer0 = byteArrayOf(
            0x96.toByte(), 0x5F, 0xC6.toByte(), 0x53, 0xF8.toByte(), 0x46, 0xCC.toByte(), 0x18,
            0xDF.toByte(), 0xBE.toByte(), 0xB2.toByte(), 0xF8.toByte(), 0x38, 0xD7.toByte(), 0xEC.toByte(), 0x22,
            0x03, 0xD1.toByte(), 0x20, 0x8F.toByte(),
        )
        val buffer2 = byteArrayOf(
            0x43, 0x54, 0x62, 0x7A, 0x18, 0xC3.toByte(), 0xD6.toByte(), 0xB3.toByte(),
            0x9A.toByte(), 0x56, 0xF6.toByte(), 0x1C, 0x14, 0x3F, 0x0C, 0x1D,
            0x3B, 0x36, 0x83.toByte(), 0xB1.toByte(), 0x39, 0x51, 0x4A, 0xAA.toByte(),
            0x09, 0x3E, 0xFE.toByte(), 0x44, 0xAF.toByte(), 0xDE.toByte(), 0xC3.toByte(), 0x20,
            0x9D.toByte(), 0x42, 0x3A,
        )
        val buffer3 = ByteArray(132)
        val buffer4 = byteArrayOf(
            0xED.toByte(), 0x25, 0xD1.toByte(), 0xBB.toByte(), 0xBC.toByte(), 0x27, 0x9F.toByte(), 0x02,
            0xA2.toByte(), 0xA9.toByte(), 0x11, 0x00, 0x0C, 0xB3.toByte(), 0x52, 0xC0.toByte(),
            0xBD.toByte(), 0xE3.toByte(), 0x1B, 0x49, 0xC7.toByte(),
        )

        PlayFairGarble.garble(buffer0, buffer1, buffer2, buffer3, buffer4)

        val i0Index = intArrayOf(18, 22, 23, 0, 5, 19, 32, 31, 10, 21, 30)

        for (i in 0 until 16) keyOut[i] = 0xE1.toByte()
        for (i in 0 until 11) {
            if (i == 3) {
                keyOut[i] = 0x3d
            } else {
                keyOut[i] = ((keyOut.u(i) + buffer3.u(i0Index[i] * 4)) and 0xFF).toByte()
            }
        }
        for (i in 0 until 20) keyOut[i % 16] = (keyOut.u(i % 16) xor buffer0.u(i)).toByte()
        for (i in 0 until 35) keyOut[i % 16] = (keyOut.u(i % 16) xor buffer2.u(i)).toByte()
        for (i in 0 until 210) keyOut[i % 16] = (keyOut.u(i % 16) xor buffer1.u(i)).toByte()

        for (j in 0 until 16) {
            for (i in 0 until 16) {
                val x = keyOut.u(Math.floorMod(i - 7, 16))
                val y = keyOut.u(i and 15)
                val z = keyOut.u(Math.floorMod(i - 37, 16))
                val w = keyOut.u(Math.floorMod(i - 177, 16))
                keyOut[i] = (rol8(x, 1) xor y xor rol8(z, 6) xor rol8(w, 5)).toByte()
            }
        }
    }
}
