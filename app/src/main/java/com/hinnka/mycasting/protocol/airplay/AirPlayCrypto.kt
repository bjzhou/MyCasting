package com.hinnka.mycasting.protocol.airplay

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Self-contained, pure-Kotlin cryptographic primitives for AirPlay on Android API 24–37:
 * - RFC 7748 X25519 (Curve25519 Diffie-Hellman)
 * - RFC 8032 Ed25519 (Edwards-curve Digital Signature Algorithm)
 * - Standard JCA SHA-512, AES-128-CTR, AES-128-CBC
 * - Pure-Kotlin Base64 (API 24 safe without java.util.Base64)
 * - AirPlay 1 / legacy mirroring /pair-setup & /pair-verify session state machine
 */
object AirPlayCrypto {

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val P_MINUS_2: BigInteger = P.subtract(TWO)
    private val P_MINUS_5_DIV_8: BigInteger = P.subtract(BigInteger.valueOf(5)).shiftRight(3)
    private val P_MINUS_1_DIV_4: BigInteger = P.subtract(BigInteger.ONE).shiftRight(2)
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252)
        .add(BigInteger("27742317777372353535851937790883648493"))
    private val A24: BigInteger = BigInteger.valueOf(121665)

    // Twisted Edwards parameter d = -121665 / 121666 mod p
    private val ED_D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)
    private val ED_2D: BigInteger = ED_D.shiftLeft(1).mod(P)

    // Square root of -1 mod p: 2^((p-1)/4) mod p
    private val SQRT_MINUS_1: BigInteger = TWO.modPow(P_MINUS_1_DIV_4, P)

    private val X25519_BASEPOINT: ByteArray = ByteArray(32).apply { this[0] = 9 }

    private val secureRandom = SecureRandom()

    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    )

    private val ED_IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    // Base point B for Ed25519: y = 4/5 mod p, x is the positive (even) root
    private val ED_BASE: ExtPoint = run {
        val by = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
        val bx = recoverEdX(by, sign = 0) ?: error("Invalid Ed25519 base point")
        ExtPoint(bx, by, BigInteger.ONE, bx.multiply(by).mod(P))
    }

    data class Ed25519KeyPair(
        val seed: ByteArray,
        val publicKey: ByteArray,
    ) {
        val publicKeyHex: String
            get() = publicKey.toHexLower()

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Ed25519KeyPair) return false
            return seed.contentEquals(other.seed) && publicKey.contentEquals(other.publicKey)
        }

        override fun hashCode(): Int = 31 * seed.contentHashCode() + publicKey.contentHashCode()
    }

    fun sha512(vararg chunks: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (chunk in chunks) {
            md.update(chunk)
        }
        return md.digest()
    }

    fun randomBytes(length: Int): ByteArray = ByteArray(length).also { secureRandom.nextBytes(it) }

    // -------------------------------------------------------------------------
    // RFC 7748 X25519
    // -------------------------------------------------------------------------

    fun x25519Base(scalar: ByteArray): ByteArray = x25519(scalar, X25519_BASEPOINT)

    fun x25519(scalar: ByteArray, uCoordinate: ByteArray): ByteArray {
        require(scalar.size == 32) { "X25519 scalar must be 32 bytes" }
        require(uCoordinate.size == 32) { "X25519 u-coordinate must be 32 bytes" }

        val kBytes = scalar.copyOf()
        kBytes[0] = (kBytes[0].toInt() and 248).toByte()
        kBytes[31] = (kBytes[31].toInt() and 127).toByte()
        kBytes[31] = (kBytes[31].toInt() or 64).toByte()
        val k = fromLittleEndian(kBytes)

        val uBytes = uCoordinate.copyOf()
        uBytes[31] = (uBytes[31].toInt() and 127).toByte()
        val x1 = fromLittleEndian(uBytes).mod(P)

        var x2 = BigInteger.ONE
        var z2 = BigInteger.ZERO
        var x3 = x1
        var z3 = BigInteger.ONE
        var swap = 0

        for (t in 254 downTo 0) {
            val kt = if (k.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap != 0) {
                val tx = x2
                x2 = x3
                x3 = tx
                val tz = z2
                z2 = z3
                z3 = tz
            }
            swap = kt

            val a = x2.add(z2).mod(P)
            val aa = a.multiply(a).mod(P)
            val b = x2.subtract(z2).mod(P)
            val bb = b.multiply(b).mod(P)
            val e = aa.subtract(bb).mod(P)
            val c = x3.add(z3).mod(P)
            val d = x3.subtract(z3).mod(P)
            val da = d.multiply(a).mod(P)
            val cb = c.multiply(b).mod(P)

            val daPlusCb = da.add(cb).mod(P)
            val daMinusCb = da.subtract(cb).mod(P)

            x3 = daPlusCb.multiply(daPlusCb).mod(P)
            z3 = x1.multiply(daMinusCb.multiply(daMinusCb).mod(P)).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply(aa.add(A24.multiply(e).mod(P)).mod(P)).mod(P)
        }

        if (swap != 0) {
            x2 = x3
            z2 = z3
        }

        val result = x2.multiply(z2.modPow(P_MINUS_2, P)).mod(P)
        return toLittleEndian32(result)
    }

    // -------------------------------------------------------------------------
    // RFC 8032 Ed25519
    // -------------------------------------------------------------------------

    fun generateEd25519KeyPair(seed: ByteArray = randomBytes(32)): Ed25519KeyPair {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val pub = ed25519PublicKeyFromSeed(seed)
        return Ed25519KeyPair(seed = seed.copyOf(), publicKey = pub)
    }

    /**
     * Derives a stable, deterministic Ed25519 identity keypair from a device-unique identifier
     * (e.g. [com.hinnka.mycasting.core.network.NetworkHelper.getDeviceUuid]).
     */
    fun deriveDeterministicEd25519KeyPair(deviceSeed: String): Ed25519KeyPair {
        val digest = sha512("mycasting-airplay-ed25519:$deviceSeed".toByteArray(Charsets.UTF_8))
        return generateEd25519KeyPair(digest.copyOfRange(0, 32))
    }

    fun ed25519PublicKeyFromSeed(seed: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed)
        val a = clampEdScalar(h)
        return encodeEdPoint(scalarMult(ED_BASE, a))
    }

    fun ed25519Sign(seed: ByteArray, message: ByteArray): ByteArray {
        require(seed.size == 32) { "Ed25519 seed must be 32 bytes" }
        val h = sha512(seed)
        val a = clampEdScalar(h)
        val prefix = h.copyOfRange(32, 64)
        val pubKey = encodeEdPoint(scalarMult(ED_BASE, a))

        val r = fromLittleEndian(sha512(prefix, message)).mod(L)
        val rEncoded = encodeEdPoint(scalarMult(ED_BASE, r))
        val k = fromLittleEndian(sha512(rEncoded, pubKey, message)).mod(L)
        val s = r.add(k.multiply(a)).mod(L)

        val sig = ByteArray(64)
        System.arraycopy(rEncoded, 0, sig, 0, 32)
        System.arraycopy(toLittleEndian32(s), 0, sig, 32, 32)
        return sig
    }

    fun ed25519Verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val aPoint = decodeEdPoint(publicKey) ?: return false
        val rBytes = signature.copyOfRange(0, 32)
        val rPoint = decodeEdPoint(rBytes) ?: return false
        val s = fromLittleEndian(signature.copyOfRange(32, 64))
        if (s < BigInteger.ZERO || s >= L) return false

        val k = fromLittleEndian(sha512(rBytes, publicKey, message)).mod(L)
        val lhs = scalarMult(ED_BASE, s)
        val rhs = pointAdd(rPoint, scalarMult(aPoint, k))
        return pointsEqual(lhs, rhs)
    }

    private fun clampEdScalar(hash64: ByteArray): BigInteger {
        val clamped = hash64.copyOfRange(0, 32)
        clamped[0] = (clamped[0].toInt() and 0xF8).toByte()
        clamped[31] = (clamped[31].toInt() and 0x7F).toByte()
        clamped[31] = (clamped[31].toInt() or 0x40).toByte()
        return fromLittleEndian(clamped)
    }

    private fun pointAdd(p1: ExtPoint, p2: ExtPoint): ExtPoint {
        val a = p1.y.subtract(p1.x).multiply(p2.y.subtract(p2.x)).mod(P)
        val b = p1.y.add(p1.x).multiply(p2.y.add(p2.x)).mod(P)
        val c = p1.t.multiply(ED_2D).mod(P).multiply(p2.t).mod(P)
        val d = p1.z.shiftLeft(1).multiply(p2.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return ExtPoint(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P),
        )
    }

    private fun scalarMult(point: ExtPoint, scalar: BigInteger): ExtPoint {
        var result = ED_IDENTITY
        var addend = point
        var k = scalar
        while (k.signum() > 0) {
            if (k.testBit(0)) {
                result = pointAdd(result, addend)
            }
            addend = pointAdd(addend, addend)
            k = k.shiftRight(1)
        }
        return result
    }

    private fun pointsEqual(p1: ExtPoint, p2: ExtPoint): Boolean {
        val xEq = p1.x.multiply(p2.z).subtract(p2.x.multiply(p1.z)).mod(P).signum() == 0
        val yEq = p1.y.multiply(p2.z).subtract(p2.y.multiply(p1.z)).mod(P).signum() == 0
        return xEq && yEq
    }

    private fun encodeEdPoint(point: ExtPoint): ByteArray {
        val zInv = point.z.modInverse(P)
        val x = point.x.multiply(zInv).mod(P)
        val y = point.y.multiply(zInv).mod(P)
        val encoded = toLittleEndian32(y)
        if (x.testBit(0)) {
            encoded[31] = (encoded[31].toInt() or 0x80).toByte()
        }
        return encoded
    }

    private fun decodeEdPoint(bytes: ByteArray): ExtPoint? {
        if (bytes.size != 32) return null
        val sign = (bytes[31].toInt() ushr 7) and 1
        val yBytes = bytes.copyOf()
        yBytes[31] = (yBytes[31].toInt() and 0x7F).toByte()
        val y = fromLittleEndian(yBytes)
        if (y >= P) return null
        val x = recoverEdX(y, sign) ?: return null
        return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun recoverEdX(y: BigInteger, sign: Int): BigInteger? {
        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = ED_D.multiply(y2).add(BigInteger.ONE).mod(P)
        val v3 = v.multiply(v).mod(P).multiply(v).mod(P)
        val v7 = v3.multiply(v3).mod(P).multiply(v).mod(P)
        var x = u.multiply(v3).mod(P)
            .multiply(u.multiply(v7).mod(P).modPow(P_MINUS_5_DIV_8, P))
            .mod(P)

        val check = v.multiply(x).mod(P).multiply(x).mod(P)
        if (check != u) {
            if (check == P.subtract(u).mod(P)) {
                x = x.multiply(SQRT_MINUS_1).mod(P)
            } else {
                return null
            }
        }
        if (x.signum() == 0 && sign == 1) return null
        if ((if (x.testBit(0)) 1 else 0) != sign) {
            x = P.subtract(x).mod(P)
        }
        return x
    }

    private fun fromLittleEndian(bytes: ByteArray): BigInteger {
        val be = ByteArray(bytes.size)
        for (i in bytes.indices) {
            be[bytes.size - 1 - i] = bytes[i]
        }
        return BigInteger(1, be)
    }

    private fun toLittleEndian32(value: BigInteger): ByteArray {
        val be = value.toByteArray()
        val out = ByteArray(32)
        var outIdx = 0
        for (i in be.size - 1 downTo 0) {
            if (outIdx >= 32) break
            out[outIdx++] = be[i]
        }
        return out
    }

    // -------------------------------------------------------------------------
    // AES Helpers & Mirror Stream Cipher
    // -------------------------------------------------------------------------

    fun createAesCtrCipher(key16: ByteArray, iv16: ByteArray): Cipher {
        require(key16.size == 16) { "AES-128 key must be 16 bytes" }
        require(iv16.size == 16) { "AES-128 IV must be 16 bytes" }
        return Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(iv16))
        }
    }

    /**
     * Decrypts a RAOP AES-128-CBC audio payload in-place or into a returned copy.
     * Per RAOP spec, only complete 16-byte blocks are encrypted; trailing <16 bytes remain cleartext.
     */
    fun decryptAesCbcRaop(
        key16: ByteArray,
        iv16: ByteArray,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size - offset,
    ): ByteArray {
        val out = data.copyOfRange(offset, offset + length)
        val blockLen = (length / 16) * 16
        if (blockLen <= 0) return out
        val cipher = Cipher.getInstance("AES/CBC/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key16, "AES"), IvParameterSpec(iv16))
        }
        val decrypted = cipher.doFinal(out, 0, blockLen)
        System.arraycopy(decrypted, 0, out, 0, blockLen)
        return out
    }

    /**
     * Derives the AirPlay video mirror stream AES-128-CTR key and IV from the 16-byte
     * base AES key (EAES key) and the 64-bit streamConnectionID.
     */
    fun deriveMirrorStreamKeyIv(eaesKey16: ByteArray, streamConnectionId: Long): Pair<ByteArray, ByteArray> {
        val idStr = unsignedLongToString(streamConnectionId)
        val keyHash = sha512("AirPlayStreamKey$idStr".toByteArray(Charsets.UTF_8), eaesKey16)
        val ivHash = sha512("AirPlayStreamIV$idStr".toByteArray(Charsets.UTF_8), eaesKey16)
        return keyHash.copyOfRange(0, 16) to ivHash.copyOfRange(0, 16)
    }

    /** API 24-safe unsigned 64-bit decimal formatting (Long.toUnsignedString requires API 26). */
    fun unsignedLongToString(value: Long): String {
        if (value >= 0L) return value.toString()
        val unsignedBytes = ByteArray(8)
        for (i in 0 until 8) {
            unsignedBytes[i] = ((value ushr ((7 - i) * 8)) and 0xFFL).toByte()
        }
        return BigInteger(1, unsignedBytes).toString()
    }

    /**
     * Derives the 16-byte EAES key from a FairPlay-decrypted 16-byte AES key and the
     * pair-verify 32-byte ECDH shared secret (or directly from ECDH shared secret if no FairPlay key).
     */
    fun deriveEaesKey(fairPlayKey16: ByteArray?, ecdhSharedSecret32: ByteArray?): ByteArray? {
        return when {
            fairPlayKey16 != null && ecdhSharedSecret32 != null -> {
                sha512(fairPlayKey16, ecdhSharedSecret32).copyOfRange(0, 16)
            }
            fairPlayKey16 != null -> fairPlayKey16.copyOf(16)
            ecdhSharedSecret32 != null -> sha512(ecdhSharedSecret32).copyOfRange(0, 16)
            else -> null
        }
    }

    // -------------------------------------------------------------------------
    // Hex & Pure-Kotlin Base64 (API 24+ safe)
    // -------------------------------------------------------------------------

    private val HEX_CHARS = "0123456789abcdef".toCharArray()

    fun ByteArray.toHexLower(): String {
        val chars = CharArray(size * 2)
        for (i in indices) {
            val v = this[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[v ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(chars)
    }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim().replace(" ", "").replace(":", "")
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "Invalid hex character in $hex" }
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private const val B64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private val B64_DECODE = IntArray(128) { -1 }.apply {
        for (i in B64_ALPHABET.indices) {
            this[B64_ALPHABET[i].code] = i
        }
    }

    fun base64Encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i++].toInt() and 0xFF
            val hasB1 = i < data.size
            val b1 = if (hasB1) data[i++].toInt() and 0xFF else 0
            val hasB2 = i < data.size
            val b2 = if (hasB2) data[i++].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(B64_ALPHABET[(triple ushr 18) and 0x3F])
            sb.append(B64_ALPHABET[(triple ushr 12) and 0x3F])
            sb.append(if (hasB1) B64_ALPHABET[(triple ushr 6) and 0x3F] else '=')
            sb.append(if (hasB2) B64_ALPHABET[triple and 0x3F] else '=')
        }
        return sb.toString()
    }

    fun base64Decode(input: String): ByteArray {
        val clean = StringBuilder(input.length)
        for (ch in input) {
            if (!ch.isWhitespace()) clean.append(ch)
        }
        if (clean.isEmpty()) return ByteArray(0)
        // Pad if unpadded (e.g. RAOP SDP aesiv omits trailing '=' padding)
        while (clean.length % 4 != 0) {
            clean.append('=')
        }
        val out = ByteArray((clean.length / 4) * 3)
        var outLen = 0
        var i = 0
        while (i < clean.length) {
            val c0 = decodeB64Char(clean[i++])
            val c1 = decodeB64Char(clean[i++])
            val ch2 = clean[i++]
            val ch3 = clean[i++]
            val c2 = if (ch2 == '=') 0 else decodeB64Char(ch2)
            val c3 = if (ch3 == '=') 0 else decodeB64Char(ch3)
            val triple = (c0 shl 18) or (c1 shl 12) or (c2 shl 6) or c3
            out[outLen++] = ((triple ushr 16) and 0xFF).toByte()
            if (ch2 != '=') out[outLen++] = ((triple ushr 8) and 0xFF).toByte()
            if (ch3 != '=') out[outLen++] = (triple and 0xFF).toByte()
        }
        return out.copyOf(outLen)
    }

    private fun decodeB64Char(ch: Char): Int {
        val code = ch.code
        if (code < 128) {
            val v = B64_DECODE[code]
            if (v >= 0) return v
        }
        throw IllegalArgumentException("Invalid Base64 character: $ch")
    }
}

/**
 * Per-connection AirPlay 1 / legacy mirroring `/pair-setup` & `/pair-verify` session state.
 * Stores the negotiated Curve25519 ECDH shared secret upon successful verification.
 */
class AirPlayPairingSession(
    private val serverIdentity: AirPlayCrypto.Ed25519KeyPair,
) {
    sealed class VerifyResult {
        data class Success(val responseBody: ByteArray) : VerifyResult()
        data class Error(val statusCode: Int, val message: String) : VerifyResult()
    }

    @Volatile
    var isVerified: Boolean = false
        private set

    @Volatile
    var sharedSecret: ByteArray? = null
        private set

    private var clientCurvePub: ByteArray? = null
    private var serverCurvePub: ByteArray? = null
    private var clientEdPub: ByteArray? = null
    private var pairVerifyCipher: Cipher? = null

    /**
     * Handles `POST /pair-setup` (32-byte client Ed25519 pubkey -> 32-byte server Ed25519 pubkey).
     */
    fun handlePairSetup(requestBody: ByteArray): ByteArray {
        if (requestBody.size >= 32) {
            clientEdPub = requestBody.copyOfRange(0, 32)
        }
        return serverIdentity.publicKey.copyOf()
    }

    /**
     * Handles `POST /pair-verify` M1 (flag=1, 68 bytes) and M2 (flag=0, 68 bytes).
     */
    fun handlePairVerify(requestBody: ByteArray): VerifyResult {
        if (requestBody.size < 4) {
            return VerifyResult.Error(400, "Pair-verify payload too short")
        }
        val flag = requestBody[0].toInt() and 0xFF
        return when (flag) {
            1 -> handlePairVerifyM1(requestBody)
            0 -> handlePairVerifyM2(requestBody)
            else -> VerifyResult.Error(400, "Unsupported pair-verify stage flag: $flag")
        }
    }

    private fun handlePairVerifyM1(body: ByteArray): VerifyResult {
        if (body.size < 68) {
            return VerifyResult.Error(400, "Pair-verify M1 requires 68 bytes, got ${body.size}")
        }
        val cliCurve = body.copyOfRange(4, 36)
        val cliEd = body.copyOfRange(36, 68)

        val srvEphemeralSecret = AirPlayCrypto.randomBytes(32)
        val srvCurve = AirPlayCrypto.x25519Base(srvEphemeralSecret)
        val secret = AirPlayCrypto.x25519(srvEphemeralSecret, cliCurve)

        val aesKey = AirPlayCrypto.sha512(
            "Pair-Verify-AES-Key".toByteArray(Charsets.UTF_8),
            secret,
        ).copyOfRange(0, 16)
        val aesIv = AirPlayCrypto.sha512(
            "Pair-Verify-AES-IV".toByteArray(Charsets.UTF_8),
            secret,
        ).copyOfRange(0, 16)

        val cipher = AirPlayCrypto.createAesCtrCipher(aesKey, aesIv)

        val signInput = ByteArray(64)
        System.arraycopy(srvCurve, 0, signInput, 0, 32)
        System.arraycopy(cliCurve, 0, signInput, 32, 32)
        val signature = AirPlayCrypto.ed25519Sign(serverIdentity.seed, signInput)
        val encryptedSig = cipher.update(signature) ?: ByteArray(0)
        if (encryptedSig.size != 64) {
            return VerifyResult.Error(500, "Pair-verify AES-CTR output length mismatch")
        }

        clientCurvePub = cliCurve
        serverCurvePub = srvCurve
        clientEdPub = cliEd
        sharedSecret = secret
        pairVerifyCipher = cipher
        isVerified = false

        val response = ByteArray(96)
        System.arraycopy(srvCurve, 0, response, 0, 32)
        System.arraycopy(encryptedSig, 0, response, 32, 64)
        return VerifyResult.Success(response)
    }

    private fun handlePairVerifyM2(body: ByteArray): VerifyResult {
        if (body.size < 68) {
            return VerifyResult.Error(400, "Pair-verify M2 requires 68 bytes, got ${body.size}")
        }
        val cipher = pairVerifyCipher
            ?: return VerifyResult.Error(400, "Pair-verify M2 received before M1")
        val cliCurve = clientCurvePub
            ?: return VerifyResult.Error(400, "Missing client Curve25519 key")
        val srvCurve = serverCurvePub
            ?: return VerifyResult.Error(400, "Missing server Curve25519 key")
        val cliEd = clientEdPub
            ?: return VerifyResult.Error(400, "Missing client Ed25519 key")

        val encryptedClientSig = body.copyOfRange(4, 68)
        // AES-CTR continues seamlessly from block 4 (after the 64-byte server signature in M1)
        val decryptedClientSig = cipher.update(encryptedClientSig) ?: ByteArray(0)
        if (decryptedClientSig.size != 64) {
            isVerified = false
            return VerifyResult.Error(401, "Client signature decryption failed")
        }

        val verifyInput = ByteArray(64)
        System.arraycopy(cliCurve, 0, verifyInput, 0, 32)
        System.arraycopy(srvCurve, 0, verifyInput, 32, 32)

        val valid = AirPlayCrypto.ed25519Verify(cliEd, verifyInput, decryptedClientSig)
        if (!valid) {
            isVerified = false
            return VerifyResult.Error(401, "Client Ed25519 signature verification failed")
        }

        isVerified = true
        return VerifyResult.Success(ByteArray(0))
    }

    fun reset() {
        isVerified = false
        sharedSecret = null
        clientCurvePub = null
        serverCurvePub = null
        clientEdPub = null
        pairVerifyCipher = null
    }
}
