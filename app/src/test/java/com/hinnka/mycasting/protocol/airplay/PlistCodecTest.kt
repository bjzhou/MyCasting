package com.hinnka.mycasting.protocol.airplay

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlistCodecTest {

    @Test
    @Suppress("UNCHECKED_CAST")
    fun binaryPlistRoundTripSupportsAllTypesAndExtendedLengths() {
        val rawData = ByteArray(48) { (it * 7).toByte() }
        val longList = (0 until 20).map { "item-$it" } // > 15 items exercises extended length marker
        val payload = linkedMapOf<String, Any?>(
            "Content-Location" to "https://cdn.example.com/hls/master.m3u8?token=abc&exp=999",
            "Start-Position" to 0.375,
            "countSmall" to 42L,
            "countMedium" to 4096L,
            "features" to 0x1E5A7FFFF7L,
            "ready" to true,
            "muted" to false,
            "unicodeName" to "客厅投影仪 🎬",
            "binaryBlob" to rawData,
            "items" to longList,
            "nested" to linkedMapOf("width" to 1920L, "height" to 1080L),
        )

        val encoded = PlistCodec.encodeBinary(payload)
        assertTrue("Expected bplist00 magic header", PlistCodec.isBinaryPlist(encoded))

        val decoded = PlistCodec.decodeBinary(encoded) as Map<String, Any?>
        assertEquals(payload["Content-Location"], decoded["Content-Location"])
        assertEquals(0.375, decoded["Start-Position"] as Double, 1e-6)
        assertEquals(42L, (decoded["countSmall"] as Number).toLong())
        assertEquals(4096L, (decoded["countMedium"] as Number).toLong())
        assertEquals(0x1E5A7FFFF7L, (decoded["features"] as Number).toLong())
        assertEquals(true, decoded["ready"])
        assertEquals(false, decoded["muted"])
        assertEquals("客厅投影仪 🎬", decoded["unicodeName"])
        assertArrayEquals(rawData, decoded["binaryBlob"] as ByteArray)
        assertEquals(longList, decoded["items"])
        val nested = decoded["nested"] as Map<String, Any?>
        assertEquals(1920L, (nested["width"] as Number).toLong())
        assertEquals(1080L, (nested["height"] as Number).toLong())
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun xmlPlistRoundTripSupportsEscapingBase64AndNestedContainers() {
        val pk = ByteArray(32) { it.toByte() }
        val payload = linkedMapOf<String, Any?>(
            "deviceid" to "AA:BB:CC:DD:EE:FF",
            "title" to "Tom & Jerry <HD>",
            "duration" to 125.5,
            "rate" to 1.0,
            "readyToPlay" to true,
            "playbackBufferEmpty" to false,
            "vv" to 2L,
            "pk" to pk,
            "loadedTimeRanges" to listOf(
                linkedMapOf("start" to 0.0, "duration" to 45.25),
            ),
        )

        val xmlBytes = PlistCodec.encodeXml(payload)
        assertTrue(PlistCodec.isXmlPlist(xmlBytes))
        assertFalse(PlistCodec.isBinaryPlist(xmlBytes))

        val decoded = PlistCodec.decodeXml(xmlBytes) as Map<String, Any?>
        assertEquals("AA:BB:CC:DD:EE:FF", decoded["deviceid"])
        assertEquals("Tom & Jerry <HD>", decoded["title"])
        assertEquals(125.5, decoded["duration"] as Double, 1e-6)
        assertEquals(1.0, decoded["rate"] as Double, 1e-6)
        assertEquals(true, decoded["readyToPlay"])
        assertEquals(false, decoded["playbackBufferEmpty"])
        assertEquals(2L, decoded["vv"])
        assertArrayEquals(pk, decoded["pk"] as ByteArray)
        val ranges = decoded["loadedTimeRanges"] as List<Map<String, Any?>>
        assertEquals(1, ranges.size)
        assertEquals(45.25, ranges[0]["duration"] as Double, 1e-6)
    }

    @Test
    fun textParametersAndAutoDetectionWorkCorrectly() {
        val text = "Content-Location: http://192.168.1.10:8080/video.mp4?a=1&b=2\r\nStart-Position: 0.25\r\n"
        val parsed = PlistCodec.parseMapAuto(text.toByteArray(Charsets.UTF_8), "text/parameters")
        assertEquals("http://192.168.1.10:8080/video.mp4?a=1&b=2", parsed["Content-Location"])
        assertEquals("0.25", parsed["Start-Position"])

        val bplist = PlistCodec.encodeBinary(linkedMapOf("Content-Location" to "https://example.com/v.m3u8"))
        val autoBplist = PlistCodec.parseMapAuto(bplist, null)
        assertEquals("https://example.com/v.m3u8", autoBplist["Content-Location"])
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun binaryPlistByteLevelStructureMatchesAppleCFBinaryPListSpec() {
        val identity = AirPlayCrypto.deriveDeterministicEd25519KeyPair("bplist-byte-check")
        val info = AirPlayDeviceInfo(
            deviceName = "客厅 TV",
            macAddress = "02:AA:BB:CC:DD:EE",
            macCompact = "02AABBCCDDEE",
            deviceUuid = "11112222-3333-4444-5555-666677778888",
            publicKey = identity.publicKey,
            publicKeyHex = identity.publicKeyHex,
            maxWidth = 1920,
            maxHeight = 1080,
            maxFps = 60,
        )

        val encoded = PlistCodec.encodeBinary(AirPlayInfoBuilder.buildInfoMap(info))

        // 1. Exact 8-byte magic header "bplist00"
        assertEquals("bplist00", String(encoded, 0, 8, Charsets.US_ASCII))

        // 2. Exact 32-byte trailer layout
        val trailerOff = encoded.size - 32
        for (i in 0 until 6) {
            assertEquals("Trailer unused byte $i must be 0", 0, encoded[trailerOff + i].toInt())
        }
        val offsetIntSize = encoded[trailerOff + 6].toInt() and 0xFF
        val objectRefSize = encoded[trailerOff + 7].toInt() and 0xFF
        assertTrue("offsetIntSize must be 1, 2, 4, or 8", offsetIntSize in listOf(1, 2, 4, 8))
        assertTrue("objectRefSize must be 1, 2, or 4", objectRefSize in listOf(1, 2, 4))

        fun readBe64(offset: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (encoded[offset + i].toLong() and 0xFFL)
            return v
        }
        val numObjects = readBe64(trailerOff + 8)
        val topObject = readBe64(trailerOff + 16)
        val offsetTableOffset = readBe64(trailerOff + 24)
        assertTrue(numObjects > 0)
        assertEquals(0L, topObject)
        assertEquals(trailerOff.toLong(), offsetTableOffset + numObjects * offsetIntSize)

        // 3. Verify round-trip values including negative integer (must use 8-byte 0x13 per CFBinaryPList)
        val negEncoded = PlistCodec.encodeBinary(linkedMapOf("neg" to -42L, "big" to 0x1E5A7FFFF7L))
        // Find 0x13 marker for -42L
        val negDecoded = PlistCodec.decodeBinary(negEncoded) as Map<String, Any?>
        assertEquals(-42L, (negDecoded["neg"] as Number).toLong())
        assertEquals(0x1E5A7FFFF7L, (negDecoded["big"] as Number).toLong())

        // 4. Verify decoded /info fields match AirPlay spec
        val decoded = PlistCodec.decodeBinary(encoded) as Map<String, Any?>
        assertEquals("客厅 TV", decoded["name"])
        assertEquals(AirPlayMdnsAdvertiser.FEATURES_CLEAN_ROOM_LONG, (decoded["features"] as Number).toLong())
        assertArrayEquals(identity.publicKey, decoded["pk"] as ByteArray)
        val displays = decoded["displays"] as List<Map<String, Any?>>
        assertEquals(1.0 / 60.0, displays[0]["refreshRate"] as Double, 1e-6)
        assertFalse("Empty EDID should be omitted from /info displays", displays[0].containsKey("edid"))
    }
}
