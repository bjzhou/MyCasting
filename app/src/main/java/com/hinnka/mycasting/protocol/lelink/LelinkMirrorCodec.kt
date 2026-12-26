package com.hinnka.mycasting.protocol.lelink

import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Lelink v1 screen-mirror cryptography and frame helpers.
 *
 * Some older HappyCast/Lelink senders explicitly mark an encrypted IDR (header byte 127 = 1) and
 * encrypt only its slice bytes with AES-128-CBC:
 *   key = MD5("Happycast/1.0") XOR 0x78
 *   iv  = MD5(Stream-Time header string) XOR 0x78
 * The one-byte NAL header stays in the clear, and only complete 32-byte groups contribute
 * encrypted data (16-byte aligned). The trailing bytes and non-IDR frames stay plaintext.
 */
object LelinkCrypto {
    private const val KEY_SEED = "Happycast/1.0"
    private const val XOR_MASK = 0x78

    val mirrorKey: ByteArray by lazy(LazyThreadSafetyMode.PUBLICATION) {
        md5(KEY_SEED.toByteArray(Charsets.UTF_8)).also { xorInPlace(it) }
    }

    fun deriveMirrorIv(streamTime: String): ByteArray {
        return md5(streamTime.toByteArray(Charsets.UTF_8)).also { xorInPlace(it) }
    }

    fun decryptMirrorBlock(cipherText: ByteArray, iv: ByteArray): ByteArray {
        require(cipherText.isNotEmpty() && cipherText.size % 16 == 0) {
            "AES-CBC ciphertext must be a non-empty multiple of 16 bytes"
        }
        require(iv.size == 16) { "AES-CBC IV must be 16 bytes" }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(mirrorKey, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(cipherText)
    }

    private fun md5(input: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(input)

    private fun xorInPlace(bytes: ByteArray) {
        for (index in bytes.indices) {
            bytes[index] = (bytes[index].toInt() xor XOR_MASK).toByte()
        }
    }
}

data class LelinkMirrorHeader(
    val frameLength: Long,
    val typeAt4: Int,
    val payloadType: Int,
    val payloadFlags: Int,
    val marker: Int,
    val timestamp: Long,
    val width: Int,
    val height: Int,
    val keyFrameFlag: Boolean,
    val encryptionFlag: Boolean,
)

data class DecodedVideoFrame(
    val annexB: ByteArray,
    val isKeyFrame: Boolean,
)

data class LelinkAudioRtpPacket(
    val sequenceNumber: Int,
    val timestamp: Long,
    val ssrc: Long,
    val payload: ByteArray,
)

object LelinkMirrorCodec {
    const val MARKER_NORMAL: Int = 262
    const val MARKER_CONFIG_LEGACY: Int = 4
    const val MARKER_CONFIG_AVCC: Int = 6

    fun parseHeader(header: ByteArray): LelinkMirrorHeader {
        require(header.size >= LelinkProtocol.MIRROR_FRAME_HEADER_SIZE) {
            "Mirror frame header must be ${LelinkProtocol.MIRROR_FRAME_HEADER_SIZE} bytes"
        }
        val frameLength = readUInt32Le(header, 0)
        val widthBits = readUInt32Le(header, 16).toInt()
        val heightBits = readUInt32Le(header, 20).toInt()
        val explicitEncryptedKeyFrame = (header[127].toInt() and 0xFF) == 1
        return LelinkMirrorHeader(
            frameLength = frameLength,
            typeAt4 = readUInt16Le(header, 4),
            // Real senders use byte 4 as the payload type and byte 5 for flags (AirPlay/UxPlay
            // layout), while the legacy Lelink writer can use a little-endian 16-bit type.
            // Classifying by the low byte is correct for both (0=video, 1=codec config, >1 meta).
            payloadType = header[4].toInt() and 0xFF,
            payloadFlags = header[5].toInt() and 0xFF,
            marker = readUInt16Le(header, 6),
            timestamp = readUInt64Le(header, 8),
            width = Float.fromBits(widthBits).takeIf { it.isFinite() }?.toInt() ?: 0,
            height = Float.fromBits(heightBits).takeIf { it.isFinite() }?.toInt() ?: 0,
            keyFrameFlag = explicitEncryptedKeyFrame || ((header[5].toInt() and 0x10) != 0),
            encryptionFlag = explicitEncryptedKeyFrame,
        )
    }

    /**
     * Decrypts (when needed) a mirror payload and returns an Annex-B access unit ready for
     * [com.hinnka.mycasting.core.media.LowLatencyVideoDecoder].
     */
    fun decodeVideoFrame(
        rawPayload: ByteArray,
        keyFrameFlag: Boolean,
        iv: ByteArray?,
        decryptKeyFrames: Boolean = true,
    ): DecodedVideoFrame? {
        if (rawPayload.isEmpty()) return null
        val startCodeLength = annexBStartCodeLength(rawPayload)
        val avccUnits = if (startCodeLength == 0) parseAvccUnits(rawPayload) else null
        val firstNalHeaderOffset = when {
            startCodeLength > 0 -> startCodeLength
            avccUnits != null -> 4
            else -> 0
        }
        if (firstNalHeaderOffset >= rawPayload.size) return null

        val payload = rawPayload.copyOf()
        val nalType = payload[firstNalHeaderOffset].toInt() and 0x1F
        val isKeyFrame = keyFrameFlag || nalType == 5

        if (isKeyFrame && decryptKeyFrames && iv != null && iv.size == 16) {
            val encryptedStart = firstNalHeaderOffset + 1
            val encryptedBlocks = ((payload.size - encryptedStart).coerceAtLeast(0) / 32) * 16
            if (encryptedBlocks >= 16) {
                val cipherText = payload.copyOfRange(encryptedStart, encryptedStart + encryptedBlocks)
                val plainText = LelinkCrypto.decryptMirrorBlock(cipherText, iv)
                System.arraycopy(plainText, 0, payload, encryptedStart, plainText.size)
            }
        }

        val annexB = when {
            startCodeLength > 0 -> payload
            avccUnits != null -> parseAvccUnits(payload)?.let(::joinAnnexB) ?: payload
            else -> byteArrayOf(0, 0, 0, 1) + payload
        }
        return DecodedVideoFrame(annexB, isKeyFrame)
    }

    /**
     * Converts an H.264 AVCDecoderConfigurationRecord (from a mirror config frame) into an
     * Annex-B parameter-set access unit containing every SPS followed by every PPS.
     */
    fun configRecordToAnnexB(record: ByteArray): ByteArray? {
        if (record.size < 8 || (record[0].toInt() and 0xFF) != 1) return null
        var offset = 5
        val spsCount = record[offset++].toInt() and 0x1F
        if (spsCount <= 0) return null
        val out = ByteArrayOutputStream(record.size + 16)
        val units = ArrayList<ByteArray>(spsCount + 2)
        repeat(spsCount) {
            if (offset + 2 > record.size) return null
            val length = readUInt16Be(record, offset)
            offset += 2
            if (length <= 0 || offset + length > record.size) return null
            units += record.copyOfRange(offset, offset + length)
            offset += length
        }
        if (offset >= record.size) return null
        val ppsCount = record[offset++].toInt() and 0xFF
        if (ppsCount <= 0) return null
        repeat(ppsCount) {
            if (offset + 2 > record.size) return null
            val length = readUInt16Be(record, offset)
            offset += 2
            if (length <= 0 || offset + length > record.size) return null
            units += record.copyOfRange(offset, offset + length)
            offset += length
        }
        if (units.isEmpty()) return null
        for (unit in units) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(unit)
        }
        return out.toByteArray()
    }

    fun buildAnnexBConfig(sps: ByteArray, pps: ByteArray): ByteArray? {
        if (sps.isEmpty() || pps.isEmpty()) return null
        return byteArrayOf(0, 0, 0, 1) + sps + byteArrayOf(0, 0, 0, 1) + pps
    }

    /**
     * Parses an RTP packet carrying a raw AAC-ELD access unit (payload type 96). RTP padding,
     * CSRC entries, and header extensions are skipped. Returns null for anything malformed or
     * for a packet that is not Lelink mirror audio.
     */
    fun parseAudioRtp(bytes: ByteArray, length: Int = bytes.size): LelinkAudioRtpPacket? {
        if (length < 13 || length > bytes.size) return null
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        if (((b0 ushr 6) and 0x03) != 2) return null
        if ((b1 and 0x7F) != 96) return null
        val padding = (b0 and 0x20) != 0
        val hasExtension = (b0 and 0x10) != 0
        val csrcCount = b0 and 0x0F
        var offset = 12 + csrcCount * 4
        if (offset > length) return null
        if (hasExtension) {
            if (offset + 4 > length) return null
            val words = readUInt16Be(bytes, offset + 2)
            offset += 4 + words * 4
            if (offset > length) return null
        }
        var payloadEnd = length
        if (padding) {
            val pad = bytes[length - 1].toInt() and 0xFF
            if (pad <= 0 || offset + pad > payloadEnd) return null
            payloadEnd -= pad
        }
        if (payloadEnd <= offset) return null
        return LelinkAudioRtpPacket(
            sequenceNumber = readUInt16Be(bytes, 2),
            timestamp = readUInt32Be(bytes, 4).toLong() and 0xFFFF_FFFFL,
            ssrc = readUInt32Be(bytes, 8).toLong() and 0xFFFF_FFFFL,
            payload = bytes.copyOfRange(offset, payloadEnd),
        )
    }

    private fun annexBStartCodeLength(data: ByteArray): Int {
        if (data.size >= 4 &&
            data[0].toInt() == 0 && data[1].toInt() == 0 &&
            data[2].toInt() == 0 && data[3].toInt() == 1
        ) {
            return 4
        }
        if (data.size >= 3 && data[0].toInt() == 0 && data[1].toInt() == 0 && data[2].toInt() == 1) {
            return 3
        }
        return 0
    }

    /** Returns a defensive list of length-prefixed NAL units when [data] is a complete AVCC AU. */
    private fun parseAvccUnits(data: ByteArray): List<ByteArray>? {
        var offset = 0
        val units = ArrayList<ByteArray>(2)
        while (offset + 4 <= data.size) {
            val length = readUInt32Be(data, offset)
            offset += 4
            if (length <= 0 || length > data.size - offset) return null
            val header = data[offset].toInt() and 0xFF
            if ((header and 0x80) != 0 || (header and 0x1F) == 0) return null
            units += data.copyOfRange(offset, offset + length)
            offset += length
        }
        return if (offset == data.size && units.isNotEmpty()) units else null
    }

    private fun joinAnnexB(units: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(units.sumOf { it.size + 4 })
        for (unit in units) {
            out.write(byteArrayOf(0, 0, 0, 1))
            out.write(unit)
        }
        return out.toByteArray()
    }

    private fun readUInt16Le(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xFF) or ((data[offset + 1].toInt() and 0xFF) shl 8)

    private fun readUInt16Be(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun readUInt32Be(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 24) or
            ((data[offset + 1].toInt() and 0xFF) shl 16) or
            ((data[offset + 2].toInt() and 0xFF) shl 8) or
            (data[offset + 3].toInt() and 0xFF)

    private fun readUInt32Le(data: ByteArray, offset: Int): Long =
        (data[offset].toLong() and 0xFFL) or
            ((data[offset + 1].toLong() and 0xFFL) shl 8) or
            ((data[offset + 2].toLong() and 0xFFL) shl 16) or
            ((data[offset + 3].toLong() and 0xFFL) shl 24)

    private fun readUInt64Le(data: ByteArray, offset: Int): Long {
        var value = 0L
        for (index in 0 until 8) {
            value = value or ((data[offset + index].toLong() and 0xFFL) shl (index * 8))
        }
        return value
    }
}
