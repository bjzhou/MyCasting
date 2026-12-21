package com.hinnka.mycasting.protocol.airplay

import java.security.SecureRandom

/**
 * Pluggable FairPlay key-exchange & stream-key decryption boundary.
 *
 * The default [AirPlayFairPlayDecryptor] implements the same FairPlay selector-2 ("FPLY"
 * v2) and legacy SAP v3 ("PlayFair") protocols that UxPlay uses for AirPlay screen
 * mirroring. [NoOpFairPlayDecryptor] remains available for tests or deployments that
 * deliberately want to advertise only the unencrypted/clean-room capabilities.
 */
interface FairPlayDecryptor {
    /** True if this implementation can negotiate FairPlay `/fp-setup` handshakes. */
    val isSupported: Boolean

    /**
     * Handles a `POST /fp-setup` binary payload.
     * @return Response bytes for `200 OK`, or `null` if FairPlay setup is not supported.
     */
    fun handleFpSetup(requestBody: ByteArray): ByteArray?

    /**
     * Decrypts the 72-byte FairPlay `ekey` received in RTSP `SETUP` into a 16-byte AES key.
     * @return 16-byte AES key, or `null` when FairPlay is unsupported / stream is unencrypted.
     */
    fun decryptAudioVideoKey(ekey: ByteArray): ByteArray?

    /** Resets any per-session FairPlay negotiation state. */
    fun reset() = Unit
}

/**
 * Stub with zero FairPlay support. Returns `null` for `/fp-setup` (graceful capability
 * rejection) so unencrypted or pure-ECDH AirPlay sessions keep working.
 */
class NoOpFairPlayDecryptor : FairPlayDecryptor {
    override val isSupported: Boolean = false

    override fun handleFpSetup(requestBody: ByteArray): ByteArray? = null

    override fun decryptAudioVideoKey(ekey: ByteArray): ByteArray? = null
}

/**
 * UxPlay-compatible FairPlay decryptor for AirPlay screen mirroring.
 *
 * Mirrors UxPlay's `lib/fairplay_playfair.c` dispatcher (commit
 * `026f9ba0a59d41002958e32f594c50d4be12c687`):
 *
 *  - **selector 2** (`FPLY` record version byte `0x02`): clean-room FairPlay v2 state machine
 *    ([FairPlayV2Session]) — 16-byte setup → 142-byte response, 164-byte handshake → 32-byte
 *    confirmation, then the authenticated 72-byte `ekey` unwraps to the 16-byte AES key.
 *  - **selector 3** (`0x03`): legacy SAP v3 "PlayFair" path ([PlayFairCrypto]) —
 *    the 16-byte setup returns one of four fixed 142-byte blobs, the 164-byte handshake
 *    echoes the last 20 bytes behind an `FPLY` header, and `ekey` is decrypted with the
 *    request captured at handshake time.
 *
 * All stateful methods are synchronized: a single instance is shared by the HTTP and RTSP
 * servers in [AirPlayReceiver]. Call [reset] when a client session is torn down.
 */
class AirPlayFairPlayDecryptor(
    private val random: SecureRandom = SecureRandom(),
) : FairPlayDecryptor {

    override val isSupported: Boolean = true

    private val lock = Any()

    /** 0 = no FairPlay negotiation yet, 2 = selector-2 v2 session, 3 = legacy SAP v3. */
    private var version: Int = 0
    private var v2Session: FairPlayV2Session? = null
    private var keyMsg: ByteArray = EMPTY
    private var keyMsgLen: Int = 0

    override fun handleFpSetup(requestBody: ByteArray): ByteArray? {
        synchronized(lock) {
            return when (requestBody.size) {
                16 -> handleSetupLocked(requestBody)
                164 -> handleHandshakeLocked(requestBody)
                else -> null
            }
        }
    }

    private fun handleSetupLocked(request: ByteArray): ByteArray? {
        resetLocked()
        val selector = request[4].toInt() and 0xFF
        if (selector == 0x02) {
            val session = FairPlayV2Session.newRandom(random)
            val response = session.setup(request) ?: return null
            v2Session = session
            version = 2
            return response
        }
        if (selector != 0x03) return null
        val mode = request[14].toInt() and 0xFF
        if (mode >= V3_SETUP_REPLIES.size) return null
        version = 3
        keyMsg = EMPTY
        keyMsgLen = 0
        return V3_SETUP_REPLIES[mode].copyOf()
    }

    private fun handleHandshakeLocked(request: ByteArray): ByteArray? {
        val selector = request[4].toInt() and 0xFF
        if (selector == 0x02) {
            if (version == 2) {
                val session = v2Session ?: return null
                return session.handshake(request)
            }
            // Fall through to the v3 validation, which will reject a version mismatch.
        }
        val mode = request[12].toInt() and 0xFF
        if (selector != 0x03 || mode >= 4) {
            resetLocked()
            return null
        }
        resetLocked()
        version = 3
        keyMsg = request.copyOf()
        keyMsgLen = request.size
        val response = ByteArray(32)
        System.arraycopy(V3_HANDSHAKE_HEADER, 0, response, 0, V3_HANDSHAKE_HEADER.size)
        System.arraycopy(request, 144, response, 12, 20)
        return response
    }

    override fun decryptAudioVideoKey(ekey: ByteArray): ByteArray? {
        synchronized(lock) {
            if (version == 2) {
                return v2Session?.decryptKey(ekey)
            }
            if (version != 3 || keyMsgLen != 164 || ekey.size != 72) return null
            return PlayFairCrypto.decrypt(keyMsg, ekey)
        }
    }

    override fun reset() {
        synchronized(lock) { resetLocked() }
    }

    private fun resetLocked() {
        version = 0
        v2Session = null
        keyMsg = EMPTY
        keyMsgLen = 0
    }

    companion object {
        private val EMPTY = ByteArray(0)

        /** `fp_header` from UxPlay's fairplay_playfair.c: FPLY 03 01 04 00 00 00 00 14. */
        val V3_HANDSHAKE_HEADER: ByteArray = byteArrayOf(
            0x46, 0x50, 0x4c, 0x59, 0x03, 0x01, 0x04, 0x00, 0x00, 0x00, 0x00, 0x14,
        )

        /**
         * The four fixed 142-byte selector-3 /fp-setup responses (`reply_message[4][142]` in
         * UxPlay's fairplay_playfair.c), indexed by the SAP mode at request byte 14.
         */
        val V3_SETUP_REPLIES: Array<ByteArray> = arrayOf(
        byteArrayOf(
            0x46, 0x50, 0x4c, 0x59, 0x03, 0x01, 0x02, 0x00, 0x00, 0x00, 0x00, 0x82.toByte(), 0x02, 0x00,
            0x0f, 0x9f.toByte(), 0x3f, 0x9e.toByte(), 0x0a, 0x25, 0x21, 0xdb.toByte(), 0xdf.toByte(), 0x31, 0x2a, 0xb2.toByte(), 0xbf.toByte(), 0xb2.toByte(),
            0x9e.toByte(), 0x8d.toByte(), 0x23, 0x2b, 0x63, 0x76, 0xa8.toByte(), 0xc8.toByte(), 0x18, 0x70, 0x1d, 0x22, 0xae.toByte(), 0x93.toByte(),
            0xd8.toByte(), 0x27, 0x37, 0xfe.toByte(), 0xaf.toByte(), 0x9d.toByte(), 0xb4.toByte(), 0xfd.toByte(), 0xf4.toByte(), 0x1c, 0x2d, 0xba.toByte(), 0x9d.toByte(), 0x1f,
            0x49, 0xca.toByte(), 0xaa.toByte(), 0xbf.toByte(), 0x65, 0x91.toByte(), 0xac.toByte(), 0x1f, 0x7b, 0xc6.toByte(), 0xf7.toByte(), 0xe0.toByte(), 0x66, 0x3d,
            0x21, 0xaf.toByte(), 0xe0.toByte(), 0x15, 0x65, 0x95.toByte(), 0x3e, 0xab.toByte(), 0x81.toByte(), 0xf4.toByte(), 0x18, 0xce.toByte(), 0xed.toByte(), 0x09,
            0x5a, 0xdb.toByte(), 0x7c, 0x3d, 0x0e, 0x25, 0x49, 0x09, 0xa7.toByte(), 0x98.toByte(), 0x31, 0xd4.toByte(), 0x9c.toByte(), 0x39,
            0x82.toByte(), 0x97.toByte(), 0x34, 0x34, 0xfa.toByte(), 0xcb.toByte(), 0x42, 0xc6.toByte(), 0x3a, 0x1c, 0xd9.toByte(), 0x11, 0xa6.toByte(), 0xfe.toByte(),
            0x94.toByte(), 0x1a, 0x8a.toByte(), 0x6d, 0x4a, 0x74, 0x3b, 0x46, 0xc3.toByte(), 0xa7.toByte(), 0x64, 0x9e.toByte(), 0x44, 0xc7.toByte(),
            0x89.toByte(), 0x55, 0xe4.toByte(), 0x9d.toByte(), 0x81.toByte(), 0x55, 0x00, 0x95.toByte(), 0x49, 0xc4.toByte(), 0xe2.toByte(), 0xf7.toByte(), 0xa3.toByte(), 0xf6.toByte(),
            0xd5.toByte(), 0xba.toByte(),
        ),
        byteArrayOf(
            0x46, 0x50, 0x4c, 0x59, 0x03, 0x01, 0x02, 0x00, 0x00, 0x00, 0x00, 0x82.toByte(), 0x02, 0x01,
            0xcf.toByte(), 0x32, 0xa2.toByte(), 0x57, 0x14, 0xb2.toByte(), 0x52, 0x4f, 0x8a.toByte(), 0xa0.toByte(), 0xad.toByte(), 0x7a, 0xf1.toByte(), 0x64,
            0xe3.toByte(), 0x7b, 0xcf.toByte(), 0x44, 0x24, 0xe2.toByte(), 0x00, 0x04, 0x7e, 0xfc.toByte(), 0x0a, 0xd6.toByte(), 0x7a, 0xfc.toByte(),
            0xd9.toByte(), 0x5d, 0xed.toByte(), 0x1c, 0x27, 0x30, 0xbb.toByte(), 0x59, 0x1b, 0x96.toByte(), 0x2e, 0xd6.toByte(), 0x3a, 0x9c.toByte(),
            0x4d, 0xed.toByte(), 0x88.toByte(), 0xba.toByte(), 0x8f.toByte(), 0xc7.toByte(), 0x8d.toByte(), 0xe6.toByte(), 0x4d, 0x91.toByte(), 0xcc.toByte(), 0xfd.toByte(), 0x5c, 0x7b,
            0x56, 0xda.toByte(), 0x88.toByte(), 0xe3.toByte(), 0x1f, 0x5c, 0xce.toByte(), 0xaf.toByte(), 0xc7.toByte(), 0x43, 0x19, 0x95.toByte(), 0xa0.toByte(), 0x16,
            0x65, 0xa5.toByte(), 0x4e, 0x19, 0x39, 0xd2.toByte(), 0x5b, 0x94.toByte(), 0xdb.toByte(), 0x64, 0xb9.toByte(), 0xe4.toByte(), 0x5d, 0x8d.toByte(),
            0x06, 0x3e, 0x1e, 0x6a, 0xf0.toByte(), 0x7e, 0x96.toByte(), 0x56, 0x16, 0x2b, 0x0e, 0xfa.toByte(), 0x40, 0x42,
            0x75, 0xea.toByte(), 0x5a, 0x44, 0xd9.toByte(), 0x59, 0x1c, 0x72, 0x56, 0xb9.toByte(), 0xfb.toByte(), 0xe6.toByte(), 0x51, 0x38,
            0x98.toByte(), 0xb8.toByte(), 0x02, 0x27, 0x72, 0x19, 0x88.toByte(), 0x57, 0x16, 0x50, 0x94.toByte(), 0x2a, 0xd9.toByte(), 0x46,
            0x68, 0x8a.toByte(),
        ),
        byteArrayOf(
            0x46, 0x50, 0x4c, 0x59, 0x03, 0x01, 0x02, 0x00, 0x00, 0x00, 0x00, 0x82.toByte(), 0x02, 0x02,
            0xc1.toByte(), 0x69, 0xa3.toByte(), 0x52, 0xee.toByte(), 0xed.toByte(), 0x35, 0xb1.toByte(), 0x8c.toByte(), 0xdd.toByte(), 0x9c.toByte(), 0x58, 0xd6.toByte(), 0x4f,
            0x16, 0xc1.toByte(), 0x51, 0x9a.toByte(), 0x89.toByte(), 0xeb.toByte(), 0x53, 0x17, 0xbd.toByte(), 0x0d, 0x43, 0x36, 0xcd.toByte(), 0x68,
            0xf6.toByte(), 0x38, 0xff.toByte(), 0x9d.toByte(), 0x01, 0x6a, 0x5b, 0x52, 0xb7.toByte(), 0xfa.toByte(), 0x92.toByte(), 0x16, 0xb2.toByte(), 0xb6.toByte(),
            0x54, 0x82.toByte(), 0xc7.toByte(), 0x84.toByte(), 0x44, 0x11, 0x81.toByte(), 0x21, 0xa2.toByte(), 0xc7.toByte(), 0xfe.toByte(), 0xd8.toByte(), 0x3d, 0xb7.toByte(),
            0x11, 0x9e.toByte(), 0x91.toByte(), 0x82.toByte(), 0xaa.toByte(), 0xd7.toByte(), 0xd1.toByte(), 0x8c.toByte(), 0x70, 0x63, 0xe2.toByte(), 0xa4.toByte(), 0x57, 0x55,
            0x59, 0x10, 0xaf.toByte(), 0x9e.toByte(), 0x0e, 0xfc.toByte(), 0x76, 0x34, 0x7d, 0x16, 0x40, 0x43, 0x80.toByte(), 0x7f,
            0x58, 0x1e, 0xe4.toByte(), 0xfb.toByte(), 0xe4.toByte(), 0x2c, 0xa9.toByte(), 0xde.toByte(), 0xdc.toByte(), 0x1b, 0x5e, 0xb2.toByte(), 0xa3.toByte(), 0xaa.toByte(),
            0x3d, 0x2e, 0xcd.toByte(), 0x59, 0xe7.toByte(), 0xee.toByte(), 0xe7.toByte(), 0x0b, 0x36, 0x29, 0xf2.toByte(), 0x2a, 0xfd.toByte(), 0x16,
            0x1d, 0x87.toByte(), 0x73, 0x53, 0xdd.toByte(), 0xb9.toByte(), 0x9a.toByte(), 0xdc.toByte(), 0x8e.toByte(), 0x07, 0x00, 0x6e, 0x56, 0xf8.toByte(),
            0x50, 0xce.toByte(),
        ),
        byteArrayOf(
            0x46, 0x50, 0x4c, 0x59, 0x03, 0x01, 0x02, 0x00, 0x00, 0x00, 0x00, 0x82.toByte(), 0x02, 0x03,
            0x90.toByte(), 0x01, 0xe1.toByte(), 0x72, 0x7e, 0x0f, 0x57, 0xf9.toByte(), 0xf5.toByte(), 0x88.toByte(), 0x0d, 0xb1.toByte(), 0x04, 0xa6.toByte(),
            0x25, 0x7a, 0x23, 0xf5.toByte(), 0xcf.toByte(), 0xff.toByte(), 0x1a, 0xbb.toByte(), 0xe1.toByte(), 0xe9.toByte(), 0x30, 0x45, 0x25, 0x1a,
            0xfb.toByte(), 0x97.toByte(), 0xeb.toByte(), 0x9f.toByte(), 0xc0.toByte(), 0x01, 0x1e, 0xbe.toByte(), 0x0f, 0x3a, 0x81.toByte(), 0xdf.toByte(), 0x5b, 0x69,
            0x1d, 0x76, 0xac.toByte(), 0xb2.toByte(), 0xf7.toByte(), 0xa5.toByte(), 0xc7.toByte(), 0x08, 0xe3.toByte(), 0xd3.toByte(), 0x28, 0xf5.toByte(), 0x6b, 0xb3.toByte(),
            0x9d.toByte(), 0xbd.toByte(), 0xe5.toByte(), 0xf2.toByte(), 0x9c.toByte(), 0x8a.toByte(), 0x17, 0xf4.toByte(), 0x81.toByte(), 0x48, 0x7e, 0x3a, 0xe8.toByte(), 0x63,
            0xc6.toByte(), 0x78, 0x32, 0x54, 0x22, 0xe6.toByte(), 0xf7.toByte(), 0x8e.toByte(), 0x16, 0x6d, 0x18, 0xaa.toByte(), 0x7f, 0xd6.toByte(),
            0x36, 0x25, 0x8b.toByte(), 0xce.toByte(), 0x28, 0x72, 0x6f, 0x66, 0x1f, 0x73, 0x88.toByte(), 0x93.toByte(), 0xce.toByte(), 0x44,
            0x31, 0x1e, 0x4b, 0xe6.toByte(), 0xc0.toByte(), 0x53, 0x51, 0x93.toByte(), 0xe5.toByte(), 0xef.toByte(), 0x72, 0xe8.toByte(), 0x68, 0x62,
            0x33, 0x72, 0x9c.toByte(), 0x22, 0x7d, 0x82.toByte(), 0x0c, 0x99.toByte(), 0x94.toByte(), 0x45, 0xd8.toByte(), 0x92.toByte(), 0x46, 0xc8.toByte(),
            0xc3.toByte(), 0x59,
        ),
        )
    }
}
