package com.hinnka.mycasting.protocol.airplay

/**
 * Pluggable FairPlay key-exchange & stream-key decryption boundary.
 *
 * MyCasting ships with [NoOpFairPlayDecryptor] (zero proprietary keys) so clean-room AirPlay
 * HTTP video/photo casting, unencrypted RAOP audio, and unencrypted / ECDH mirroring work
 * cleanly while allowing an external FairPlay provider to be plugged in if ever desired.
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
 * Default clean-room stub with zero proprietary FairPlay keys.
 * Returns `null` for `/fp-setup` (graceful capability rejection) and allows transparent
 * passthrough for unencrypted or pure-ECDH AirPlay sessions.
 */
class NoOpFairPlayDecryptor : FairPlayDecryptor {
    override val isSupported: Boolean = false

    override fun handleFpSetup(requestBody: ByteArray): ByteArray? = null

    override fun decryptAudioVideoKey(ekey: ByteArray): ByteArray? = null
}
