package com.hinnka.mycasting.protocol.airplay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.Inet4Address
import java.net.InetAddress

class AirPlayMdnsAdvertiserTest {

    private fun sampleDeviceInfo(
        uuid: String = "11112222-3333-4444-5555-666677778888",
        fairPlaySupported: Boolean = false,
    ): AirPlayDeviceInfo {
        val keyPair = AirPlayCrypto.deriveDeterministicEd25519KeyPair(uuid)
        return AirPlayDeviceInfo(
            deviceName = "Living Room Projector",
            macAddress = "02:AA:BB:CC:DD:EE",
            macCompact = "02AABBCCDDEE",
            deviceUuid = uuid,
            publicKey = keyPair.publicKey,
            publicKeyHex = keyPair.publicKeyHex,
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
            fairPlaySupported = fairPlaySupported,
        )
    }

    @Test
    fun cleanRoomAirPlayAndRaopTxtRecordsOmitFairPlayAndMirroringBits() {
        val info = sampleDeviceInfo(fairPlaySupported = false)
        val airplayTxt = AirPlayMdnsAdvertiser.buildAirPlayTxtRecords(info)
        val raopTxt = AirPlayMdnsAdvertiser.buildRaopTxtRecords(info)

        // All TXT entries must stay within DNS-SD 255-byte limit
        AirPlayMdnsAdvertiser.validateTxtRecords(airplayTxt)
        AirPlayMdnsAdvertiser.validateTxtRecords(raopTxt)

        // _airplay._tcp assertions
        assertEquals("02:AA:BB:CC:DD:EE", airplayTxt["deviceid"])
        assertEquals(info.deviceUuid, airplayTxt["pi"])
        assertNotEquals(AirPlayMdnsAdvertiser.BLACKLISTED_PI_UUID, airplayTxt["pi"])
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_CLEAN_ROOM_TXT, airplayTxt["features"])
        assertEquals("0x4", airplayTxt["flags"])
        assertEquals("AppleTV3,2", airplayTxt["model"])
        assertEquals("220.68", airplayTxt["srcvers"])
        assertEquals("2", airplayTxt["vv"])
        assertEquals(64, airplayTxt["pk"]?.length)

        // Verify capability bits: Video/Photo/HLS/Slideshow/PhotoCaching/Audio/LegacyPairing/RAOP ON
        val featuresLong = AirPlayMdnsAdvertiser.parseFeaturesToLong(airplayTxt["features"]!!)
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_CLEAN_ROOM_LONG, featuresLong)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_VIDEO)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_PHOTO)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_VIDEO_VOLUME_CONTROL)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_VIDEO_HLS)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SLIDESHOW)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_AUDIO)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_PHOTO_CACHING)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SUPPORTS_LEGACY_PAIRING)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_RAOP)

        // Verify FairPlay, RSA, Screen Mirroring, CoreUtils, and HomeKit bits are ALL OFF
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_VIDEO_FAIRPLAY)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SCREEN)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SCREEN_ROTATE)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_FPSAP_V25_AES_GCM)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_AUTH4_FAIRPLAY)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_AUTH1_RSA)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_COREUTILS_PAIRING)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_HOMEKIT)

        // _raop._tcp assertions (unencrypted et=0, no compressed ALAC in cn)
        assertEquals(
            "02AABBCCDDEE@Living Room Projector",
            AirPlayMdnsAdvertiser.buildRaopServiceName(info.macCompact, info.deviceName),
        )
        assertEquals("1", raopTxt["txtvers"])
        assertEquals("AppleTV3,2", raopTxt["am"])
        assertEquals("2", raopTxt["ch"])
        assertEquals("0,2,3", raopTxt["cn"])
        assertEquals("true", raopTxt["da"])
        assertEquals("0", raopTxt["et"])
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_CLEAN_ROOM_TXT, raopTxt["ft"])
        assertEquals("0,1,2", raopTxt["md"])
        assertEquals(airplayTxt["pk"], raopTxt["pk"])
        assertEquals("0x4", raopTxt["sf"])
        assertEquals("44100", raopTxt["sr"])
        assertEquals("16", raopTxt["ss"])
        assertEquals("UDP", raopTxt["tp"])
        assertEquals("65537", raopTxt["vn"])
        assertEquals("220.68", raopTxt["vs"])
        assertEquals("2", raopTxt["vv"])
    }

    @Test
    fun fairPlayEnabledModeAdvertisesFullFeaturesAndEncryptionTypes() {
        val info = sampleDeviceInfo(fairPlaySupported = true)
        val airplayTxt = AirPlayMdnsAdvertiser.buildAirPlayTxtRecords(info)
        val raopTxt = AirPlayMdnsAdvertiser.buildRaopTxtRecords(info)

        assertEquals("0x5A7FFFF7,0x1E", airplayTxt["features"])
        val featuresLong = AirPlayMdnsAdvertiser.parseFeaturesToLong(airplayTxt["features"]!!)
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_FAIRPLAY_LONG, featuresLong)
        assertEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_HOMEKIT)

        // Screen mirroring capability bits (7 = mirroring, 8 = screen rotation) plus the
        // FairPlay bits that a FairPlay-capable receiver must advertise alongside them.
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SCREEN)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SCREEN_ROTATE)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_VIDEO_FAIRPLAY)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_FPSAP_V25_AES_GCM)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_AUTH4_FAIRPLAY)
        assertEquals("0,3,5", raopTxt["et"])
        assertEquals("0,2,3", raopTxt["cn"])
        assertEquals("0x5A7FFFF7,0x1E", raopTxt["ft"])
    }

    @Test
    fun defaultFairPlayDecryptorEnablesMirroringBitsInMdnsFeatures() {
        val decryptor = AirPlayFairPlayDecryptor()
        assertTrue("production decryptor must report FairPlay support", decryptor.isSupported)

        // Mirrors AirPlayReceiver.buildCurrentDeviceInfo(): fairPlaySupported comes from the decryptor.
        val info = sampleDeviceInfo(fairPlaySupported = decryptor.isSupported)
        val featuresLong = AirPlayMdnsAdvertiser.parseFeaturesToLong(
            AirPlayMdnsAdvertiser.buildAirPlayTxtRecords(info)["features"]!!,
        )
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SCREEN)
        assertNotEquals(0L, featuresLong and AirPlayMdnsAdvertiser.FEATURE_BIT_SCREEN_ROTATE)
        assertTrue(AirPlayMdnsAdvertiser.featuresTxtFor(info).startsWith("0x5A7FFFF7"))
    }

    @Test
    fun raopPortBlacklistedUuidAndBindAddressValidationWorks() {
        assertTrue(AirPlayMdnsAdvertiser.isValidRaopPort(5000, 7000))
        assertFalse("RAOP port must never equal 7000", AirPlayMdnsAdvertiser.isValidRaopPort(7000, 7000))
        assertFalse("RAOP port must not be in 52244..52266", AirPlayMdnsAdvertiser.isValidRaopPort(52244, 7000))
        assertFalse("RAOP port must not be in 52244..52266", AirPlayMdnsAdvertiser.isValidRaopPort(52255, 7000))
        assertFalse("RAOP port must not be in 52244..52266", AirPlayMdnsAdvertiser.isValidRaopPort(52266, 7000))

        // Blacklisted pi UUID must be rejected
        val blacklisted = sampleDeviceInfo(uuid = AirPlayMdnsAdvertiser.BLACKLISTED_PI_UUID)
        val threwUuid = runCatching {
            AirPlayMdnsAdvertiser.validateConfiguration(blacklisted, 7000, 5000)
        }.isFailure
        assertTrue("Expected validation failure for blacklisted pi UUID", threwUuid)

        // Loopback IPv4 must be rejected by start()
        val advertiser = AirPlayMdnsAdvertiser()
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        val threwLoopback = runCatching {
            advertiser.start(loopback, sampleDeviceInfo(), 7000, 5000)
        }.isFailure
        assertTrue("Expected failure when binding JmDNS to loopback", threwLoopback)

        // Link-local IPv4 must also be rejected
        val linkLocal = InetAddress.getByName("169.254.1.10") as Inet4Address
        val threwLinkLocal = runCatching {
            advertiser.start(linkLocal, sampleDeviceInfo(), 7000, 5000)
        }.isFailure
        assertTrue("Expected failure when binding JmDNS to link-local IPv4", threwLinkLocal)

        // Hostname sanitization handles Unicode names cleanly and stays DNS-label safe
        assertEquals("mycasting-tv-ddee", AirPlayMdnsAdvertiser.sanitizeHostName("客厅投影仪", "02AABBCCDDEE"))
        assertEquals("Living-Room-TV-ddee", AirPlayMdnsAdvertiser.sanitizeHostName("Living   Room TV!", "02AABBCCDDEE"))
    }
}
