package com.hinnka.mycasting.protocol.airplay

import android.util.Log
import java.net.Inet4Address
import java.net.InetAddress
import javax.jmdns.JmDNS
import javax.jmdns.ServiceInfo

/**
 * Shared AirPlay device descriptor used across mDNS advertisement, HTTP `/server-info` + `/info`,
 * and RTSP `/info`.
 */
data class AirPlayDeviceInfo(
    val deviceName: String,
    val macAddress: String,
    val macCompact: String,
    val deviceUuid: String,
    val publicKey: ByteArray,
    val publicKeyHex: String,
    val maxWidth: Int = 1920,
    val maxHeight: Int = 1080,
    val maxFps: Int = 60,
    val fairPlaySupported: Boolean = false,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is AirPlayDeviceInfo) return false
        return deviceName == other.deviceName &&
            macAddress == other.macAddress &&
            macCompact == other.macCompact &&
            deviceUuid == other.deviceUuid &&
            publicKey.contentEquals(other.publicKey) &&
            publicKeyHex == other.publicKeyHex &&
            maxWidth == other.maxWidth &&
            maxHeight == other.maxHeight &&
            maxFps == other.maxFps &&
            fairPlaySupported == other.fairPlaySupported
    }

    override fun hashCode(): Int {
        var r = deviceName.hashCode()
        r = 31 * r + macAddress.hashCode()
        r = 31 * r + macCompact.hashCode()
        r = 31 * r + deviceUuid.hashCode()
        r = 31 * r + publicKey.contentHashCode()
        r = 31 * r + publicKeyHex.hashCode()
        r = 31 * r + maxWidth
        r = 31 * r + maxHeight
        r = 31 * r + maxFps
        r = 31 * r + fairPlaySupported.hashCode()
        return r
    }
}

/**
 * JmDNS-based Bonjour / mDNS advertiser for `_airplay._tcp.local.` and `_raop._tcp.local.`.
 *
 * Binds explicitly to the active LAN IPv4 address (rejecting loopback/link-local addresses and
 * avoiding Android NsdManager TXT/IPv6 bugs on API 24–30) and enforces AirPlay compatibility rules:
 * - Unique per-device `pi` UUID (never the blacklisted `2e388006-13ba-4041-9a67-25dd4a43d536`)
 * - Honest feature & encryption advertisement:
 *   - FairPlay mode (`fairPlaySupported = true` — the production default, because
 *     [AirPlayReceiver] wires in [AirPlayFairPlayDecryptor]): advertises `features=0x5A7FFFF7,0x1E`
 *     and RAOP `et=0,3,5`, which enables the Screen Mirroring (bit 7) and Screen Rotation (bit 8)
 *     capability bits together with the FairPlay bits iOS/macOS require for mirroring.
 *   - Clean-room mode (`fairPlaySupported = false`): advertises `features=0x4C3FAA3B`
 *     (Video, Photo, HLS, Slideshow, PhotoCaching, Audio, LegacyPairing, RAOP — explicitly clearing
 *     FairPlay bits 2/12/14, RSA bit 23, Screen Mirroring bits 7/8, CoreUtils bit 38, HomeKit bit 46)
 *     and RAOP `et=0`, `cn=0,2,3` so senders never attempt the missing `/fp-setup` path.
 * - Separate `_raop._tcp.local.` port (default 5000, never 7000 or 52244..52266)
 * - `<MAC_COMPACT>@<DeviceName>` RAOP instance naming
 */
class AirPlayMdnsAdvertiser {

    private val lock = Any()
    private var jmdns: JmDNS? = null
    private var airplayService: ServiceInfo? = null
    private var raopService: ServiceInfo? = null
    private var boundIp: InetAddress? = null

    val isAdvertising: Boolean
        get() = synchronized(lock) { jmdns != null && airplayService != null }

    fun start(
        bindAddress: Inet4Address,
        deviceInfo: AirPlayDeviceInfo,
        airplayPort: Int,
        raopPort: Int,
    ) {
        require(!bindAddress.isLoopbackAddress && !bindAddress.isLinkLocalAddress && !bindAddress.isAnyLocalAddress) {
            "mDNS bindAddress must be an active LAN IPv4 address, got ${bindAddress.hostAddress}"
        }
        validateConfiguration(deviceInfo, airplayPort, raopPort)

        synchronized(lock) {
            stopLocked()

            val hostName = sanitizeHostName(deviceInfo.deviceName, deviceInfo.macCompact)
            val dns = JmDNS.create(bindAddress, hostName)

            val airplayTxt = buildAirPlayTxtRecords(deviceInfo)
            val raopTxt = buildRaopTxtRecords(deviceInfo)
            validateTxtRecords(airplayTxt)
            validateTxtRecords(raopTxt)
            val raopInstanceName = buildRaopServiceName(deviceInfo.macCompact, deviceInfo.deviceName)

            val airplayInfo = ServiceInfo.create(
                SERVICE_TYPE_AIRPLAY,
                deviceInfo.deviceName,
                airplayPort,
                0,
                0,
                airplayTxt,
            )
            val raopInfo = ServiceInfo.create(
                SERVICE_TYPE_RAOP,
                raopInstanceName,
                raopPort,
                0,
                0,
                raopTxt,
            )

            dns.registerService(airplayInfo)
            dns.registerService(raopInfo)

            jmdns = dns
            airplayService = airplayInfo
            raopService = raopInfo
            boundIp = bindAddress
            Log.i(
                TAG,
                "Advertising mDNS on ${bindAddress.hostAddress}: " +
                    "${deviceInfo.deviceName} ($SERVICE_TYPE_AIRPLAY:$airplayPort) & " +
                    "$raopInstanceName ($SERVICE_TYPE_RAOP:$raopPort)",
            )
        }
    }

    fun stop() {
        synchronized(lock) {
            stopLocked()
        }
    }

    private fun stopLocked() {
        val dns = jmdns ?: return
        runCatching { airplayService?.let { dns.unregisterService(it) } }
        runCatching { raopService?.let { dns.unregisterService(it) } }
        runCatching { dns.unregisterAllServices() }
        runCatching { dns.close() }
        jmdns = null
        airplayService = null
        raopService = null
        boundIp = null
    }

    companion object {
        private const val TAG = "AirPlayMdnsAdvertiser"

        const val SERVICE_TYPE_AIRPLAY = "_airplay._tcp.local."
        const val SERVICE_TYPE_RAOP = "_raop._tcp.local."

        const val DEFAULT_AIRPLAY_PORT = 7000
        const val DEFAULT_RAOP_PORT = 5000

        // AirPlay feature bit positions
        const val FEATURE_BIT_VIDEO = 1L shl 0
        const val FEATURE_BIT_PHOTO = 1L shl 1
        const val FEATURE_BIT_VIDEO_FAIRPLAY = 1L shl 2
        const val FEATURE_BIT_VIDEO_VOLUME_CONTROL = 1L shl 3
        const val FEATURE_BIT_VIDEO_HLS = 1L shl 4
        const val FEATURE_BIT_SLIDESHOW = 1L shl 5
        const val FEATURE_BIT_SCREEN = 1L shl 7
        const val FEATURE_BIT_SCREEN_ROTATE = 1L shl 8
        const val FEATURE_BIT_AUDIO = 1L shl 9
        const val FEATURE_BIT_AUDIO_REDUNDANT = 1L shl 11
        const val FEATURE_BIT_FPSAP_V25_AES_GCM = 1L shl 12
        const val FEATURE_BIT_PHOTO_CACHING = 1L shl 13
        const val FEATURE_BIT_AUTH4_FAIRPLAY = 1L shl 14
        const val FEATURE_BIT_AUTH1_RSA = 1L shl 23
        const val FEATURE_BIT_SUPPORTS_LEGACY_PAIRING = 1L shl 27
        const val FEATURE_BIT_RAOP = 1L shl 30
        const val FEATURE_BIT_COREUTILS_PAIRING = 1L shl 38
        const val FEATURE_BIT_HOMEKIT = 1L shl 46

        /**
         * Clean-room AirPlay feature bitmask (`0x4C3FAA3B`) for Video, Photo, HLS, Slideshow,
         * PhotoCaching, Audio, LegacyPairing (Ed25519/X25519), and RAOP.
         *
         * Explicitly clears FairPlay (`bit 2`, `bit 12`, `bit 14`), RSA (`bit 23`), Screen
         * Mirroring (`bit 7`, `bit 8` — strictly requires FairPlay SAP v3 on iOS 9–18),
         * CoreUtils AirPlay 2 (`bit 38`), and HomeKit (`bit 46`) so iOS 15–18 connects cleanly
         * without aborting on `/fp-setup` `501 Not Implemented`.
         */
        const val FEATURES_CLEAN_ROOM_TXT = "0x4C3FAA3B"
        const val FEATURES_CLEAN_ROOM_LONG = 0x4C3FAA3BL

        /**
         * Full FairPlay + Screen Mirroring feature bitmask (`0x5A7FFFF7,0x1E`), used when
         * [fairPlaySupported] is true — i.e. the production [AirPlayFairPlayDecryptor] is active.
         * Includes Screen Mirroring bit 7 and Screen Rotation bit 8.
         * Explicitly omits HomeKit bit 46 (`1L << 46`).
         */
        const val FEATURES_FAIRPLAY_TXT = "0x5A7FFFF7,0x1E"
        const val FEATURES_FAIRPLAY_LONG = 0x1E5A7FFFF7L

        /** Default advertised features (clean-room mode). */
        const val FEATURES_TXT = FEATURES_CLEAN_ROOM_TXT
        const val FEATURES_LONG = FEATURES_CLEAN_ROOM_LONG

        const val STATUS_FLAGS_TXT = "0x4"
        const val STATUS_FLAGS_INT = 0x4
        const val MODEL = "AppleTV3,2"
        const val SOURCE_VERSION = "220.68"
        const val VV = "2"

        /** Unencrypted RAOP only (`et=0`) for clean-room mode; `et=0,3,5` when FairPlay is enabled. */
        const val RAOP_ET_CLEAN_ROOM = "0"
        const val RAOP_ET_FAIRPLAY = "0,3,5"

        /** Supported RAOP codecs: PCM (0), AAC-LC (2), AAC-ELD (3) — omits compressed ALAC (1) which has no decoder. */
        const val RAOP_CN_CLEAN_ROOM = "0,2,3"
        const val RAOP_CN_FAIRPLAY = "0,2,3"

        fun featuresTxtFor(deviceInfo: AirPlayDeviceInfo): String =
            if (deviceInfo.fairPlaySupported) FEATURES_FAIRPLAY_TXT else FEATURES_CLEAN_ROOM_TXT

        fun featuresLongFor(deviceInfo: AirPlayDeviceInfo): Long =
            if (deviceInfo.fairPlaySupported) FEATURES_FAIRPLAY_LONG else FEATURES_CLEAN_ROOM_LONG

        /** Blacklisted hardcoded UUID from legacy open-source samples that senders reject. */
        const val BLACKLISTED_PI_UUID = "2e388006-13ba-4041-9a67-25dd4a43d536"

        val FORBIDDEN_RAOP_PORT_RANGE = 52244..52266

        fun isValidRaopPort(port: Int, airplayPort: Int = DEFAULT_AIRPLAY_PORT): Boolean {
            return port in 1..65535 &&
                port != airplayPort &&
                port != DEFAULT_AIRPLAY_PORT &&
                port !in FORBIDDEN_RAOP_PORT_RANGE
        }

        fun validateConfiguration(
            deviceInfo: AirPlayDeviceInfo,
            airplayPort: Int,
            raopPort: Int,
        ) {
            require(!deviceInfo.deviceUuid.equals(BLACKLISTED_PI_UUID, ignoreCase = true)) {
                "AirPlay pi UUID must never use blacklisted UUID $BLACKLISTED_PI_UUID"
            }
            require(deviceInfo.publicKeyHex.length == 64) {
                "Ed25519 pk must be 64 hex chars, got ${deviceInfo.publicKeyHex.length}"
            }
            require(isValidRaopPort(raopPort, airplayPort)) {
                "Invalid RAOP port $raopPort (must not equal AirPlay port $airplayPort, 7000, or 52244..52266)"
            }
        }

        fun buildRaopServiceName(macCompact: String, deviceName: String): String {
            val cleanMac = macCompact.replace(":", "").uppercase()
            return "$cleanMac@$deviceName"
        }

        fun buildAirPlayTxtRecords(deviceInfo: AirPlayDeviceInfo): Map<String, String> {
            return linkedMapOf(
                "deviceid" to deviceInfo.macAddress.uppercase(),
                "features" to featuresTxtFor(deviceInfo),
                "flags" to STATUS_FLAGS_TXT,
                "model" to MODEL,
                "pi" to deviceInfo.deviceUuid,
                "pk" to deviceInfo.publicKeyHex,
                "srcvers" to SOURCE_VERSION,
                "vv" to VV,
            )
        }

        fun buildRaopTxtRecords(deviceInfo: AirPlayDeviceInfo): Map<String, String> {
            val et = if (deviceInfo.fairPlaySupported) RAOP_ET_FAIRPLAY else RAOP_ET_CLEAN_ROOM
            val cn = if (deviceInfo.fairPlaySupported) RAOP_CN_FAIRPLAY else RAOP_CN_CLEAN_ROOM
            return linkedMapOf(
                "txtvers" to "1",
                "am" to MODEL,
                "ch" to "2",
                "cn" to cn,
                "da" to "true",
                "et" to et,
                "ft" to featuresTxtFor(deviceInfo),
                "md" to "0,1,2",
                "pk" to deviceInfo.publicKeyHex,
                "pw" to "false",
                "sf" to STATUS_FLAGS_TXT,
                "sr" to "44100",
                "ss" to "16",
                "tp" to "UDP",
                "vn" to "65537",
                "vs" to SOURCE_VERSION,
                "vv" to VV,
            )
        }

        fun validateTxtRecords(txt: Map<String, String>) {
            for ((k, v) in txt) {
                val entryBytes = "$k=$v".toByteArray(Charsets.UTF_8).size
                require(entryBytes <= 255) {
                    "DNS-SD TXT entry '$k' exceeds 255 bytes ($entryBytes bytes)"
                }
            }
        }

        fun parseFeaturesToLong(featuresTxt: String): Long {
            val parts = featuresTxt.split(',')
            val low = parts[0].trim().removePrefix("0x").removePrefix("0X").toLong(16) and 0xFFFFFFFFL
            val high = if (parts.size > 1) {
                parts[1].trim().removePrefix("0x").removePrefix("0X").toLong(16) and 0xFFFFFFFFL
            } else {
                0L
            }
            return (high shl 32) or low
        }

        internal fun sanitizeHostName(name: String, macCompact: String = ""): String {
            val cleaned = name.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')
            val suffix = macCompact.replace(":", "").takeLast(4).lowercase()
            val base = if (cleaned.isEmpty()) "mycasting-tv" else cleaned.take(40)
            return if (suffix.isNotEmpty()) "$base-$suffix" else base
        }
    }
}
