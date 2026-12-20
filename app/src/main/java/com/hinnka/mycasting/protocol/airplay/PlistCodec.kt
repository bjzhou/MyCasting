package com.hinnka.mycasting.protocol.airplay

import org.w3c.dom.Element
import org.w3c.dom.Node
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Clean-room Apple Property List (Plist) and `text/parameters` codec supporting:
 * - Binary Plist (`bplist00`) encoding & decoding
 * - XML Plist (`<?xml ...><plist version="1.0">`) encoding & decoding
 * - AirPlay `text/parameters` key-value parsing & formatting
 */
object PlistCodec {

    private val BPLIST_MAGIC = "bplist00".toByteArray(Charsets.US_ASCII)
    // Apple Cocoa epoch: 2001-01-01T00:00:00Z = 978307200 seconds after Unix epoch
    private const val APPLE_EPOCH_OFFSET_SECONDS = 978307200.0

    fun isBinaryPlist(data: ByteArray): Boolean {
        if (data.size < 8) return false
        for (i in 0 until 6) {
            if (data[i] != BPLIST_MAGIC[i]) return false
        }
        return true
    }

    fun isXmlPlist(data: ByteArray): Boolean {
        val prefix = String(data, 0, data.size.coerceAtMost(256), Charsets.UTF_8).trimStart()
        return prefix.startsWith("<?xml") || prefix.startsWith("<plist") || prefix.startsWith("<!DOCTYPE plist")
    }

    /**
     * Auto-detects binary plist, XML plist, or `text/parameters` and returns a String-keyed map.
     */
    @Suppress("UNCHECKED_CAST")
    fun parseMapAuto(data: ByteArray, contentType: String? = null): Map<String, Any?> {
        if (data.isEmpty()) return emptyMap()
        val ct = contentType?.lowercase(Locale.US).orEmpty()
        return when {
            isBinaryPlist(data) || ct.contains("binary-plist") -> {
                (decodeBinary(data) as? Map<String, Any?>) ?: emptyMap()
            }
            isXmlPlist(data) || ct.contains("plist+xml") || ct.contains("text/xml") -> {
                (decodeXml(data) as? Map<String, Any?>) ?: emptyMap()
            }
            else -> parseTextParameters(String(data, Charsets.UTF_8))
        }
    }

    // -------------------------------------------------------------------------
    // text/parameters Codec
    // -------------------------------------------------------------------------

    fun parseTextParameters(text: String): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val colonIdx = line.indexOf(':')
            if (colonIdx <= 0) continue
            val key = line.substring(0, colonIdx).trim()
            val value = line.substring(colonIdx + 1).trim()
            result[key] = value
        }
        return result
    }

    fun formatTextParameters(params: Map<String, Any?>): ByteArray {
        val sb = StringBuilder()
        for ((k, v) in params) {
            sb.append(k).append(": ").append(v?.toString().orEmpty()).append("\n")
        }
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    // -------------------------------------------------------------------------
    // XML Plist Encoder & Decoder
    // -------------------------------------------------------------------------

    fun encodeXml(root: Any?): ByteArray {
        val sb = StringBuilder(512)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append("<!DOCTYPE plist PUBLIC \"-//Apple//DTD PLIST 1.0//EN\" \"http://www.apple.com/DTDs/PropertyList-1.0.dtd\">\n")
        sb.append("<plist version=\"1.0\">\n")
        writeXmlValue(sb, root, indent = 0)
        sb.append("</plist>\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    private fun writeXmlValue(sb: StringBuilder, value: Any?, indent: Int) {
        val pad = "\t".repeat(indent)
        when (value) {
            null -> sb.append(pad).append("<string></string>\n")
            is Boolean -> sb.append(pad).append(if (value) "<true/>\n" else "<false/>\n")
            is Byte, is Short, is Int, is Long -> {
                sb.append(pad).append("<integer>").append(value.toString()).append("</integer>\n")
            }
            is Float -> {
                sb.append(pad).append("<real>").append(formatReal(value.toDouble())).append("</real>\n")
            }
            is Double -> {
                sb.append(pad).append("<real>").append(formatReal(value)).append("</real>\n")
            }
            is String -> {
                sb.append(pad).append("<string>").append(escapeXml(value)).append("</string>\n")
            }
            is ByteArray -> {
                sb.append(pad).append("<data>").append(AirPlayCrypto.base64Encode(value)).append("</data>\n")
            }
            is Date -> {
                val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                sb.append(pad).append("<date>").append(fmt.format(value)).append("</date>\n")
            }
            is Map<*, *> -> {
                sb.append(pad).append("<dict>\n")
                for ((k, v) in value) {
                    if (k == null) continue
                    sb.append(pad).append("\t<key>").append(escapeXml(k.toString())).append("</key>\n")
                    writeXmlValue(sb, v, indent + 1)
                }
                sb.append(pad).append("</dict>\n")
            }
            is List<*> -> {
                if (value.isEmpty()) {
                    sb.append(pad).append("<array/>\n")
                } else {
                    sb.append(pad).append("<array>\n")
                    for (item in value) {
                        writeXmlValue(sb, item, indent + 1)
                    }
                    sb.append(pad).append("</array>\n")
                }
            }
            else -> {
                sb.append(pad).append("<string>").append(escapeXml(value.toString())).append("</string>\n")
            }
        }
    }

    private fun formatReal(v: Double): String {
        if (!v.isFinite() || v == 0.0) return "0.0"
        return String.format(Locale.US, "%.6f", v).trimEnd('0').let {
            if (it.endsWith('.')) "${it}0" else it
        }
    }

    private fun escapeXml(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            when (ch) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun decodeXml(data: ByteArray): Any? {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = false
            isValidating = false
            // Disable external DTD/entity loading cleanly on both Android & JVM
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            runCatching { setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false) }
        }
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> org.xml.sax.InputSource(java.io.StringReader("")) }
        val doc = builder.parse(ByteArrayInputStream(data))
        val root = doc.documentElement ?: return null
        val firstChild = firstElementChild(root) ?: return null
        return parseXmlElement(firstChild)
    }

    private fun firstElementChild(node: Node): Element? {
        var child = node.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE) return child as Element
            child = child.nextSibling
        }
        return null
    }

    private fun parseXmlElement(element: Element): Any? {
        return when (element.tagName.lowercase(Locale.US)) {
            "dict" -> {
                val map = LinkedHashMap<String, Any?>()
                var child = element.firstChild
                var currentKey: String? = null
                while (child != null) {
                    if (child.nodeType == Node.ELEMENT_NODE) {
                        val el = child as Element
                        if (el.tagName.equals("key", ignoreCase = true)) {
                            currentKey = el.textContent ?: ""
                        } else if (currentKey != null) {
                            map[currentKey] = parseXmlElement(el)
                            currentKey = null
                        }
                    }
                    child = child.nextSibling
                }
                map
            }
            "array" -> {
                val list = mutableListOf<Any?>()
                var child = element.firstChild
                while (child != null) {
                    if (child.nodeType == Node.ELEMENT_NODE) {
                        list.add(parseXmlElement(child as Element))
                    }
                    child = child.nextSibling
                }
                list
            }
            "string" -> element.textContent ?: ""
            "integer" -> element.textContent?.trim()?.toLongOrNull() ?: 0L
            "real" -> element.textContent?.trim()?.toDoubleOrNull() ?: 0.0
            "true" -> true
            "false" -> false
            "data" -> AirPlayCrypto.base64Decode(element.textContent ?: "")
            "date" -> {
                val text = element.textContent?.trim().orEmpty()
                runCatching {
                    val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                        timeZone = TimeZone.getTimeZone("UTC")
                    }
                    fmt.parse(text)
                }.getOrNull() ?: Date(0L)
            }
            else -> element.textContent ?: ""
        }
    }

    // -------------------------------------------------------------------------
    // Binary Plist (bplist00) Encoder & Decoder
    // -------------------------------------------------------------------------

    fun encodeBinary(root: Any?): ByteArray {
        val objects = mutableListOf<Any?>()
        collectObjects(root, objects)

        val numObjects = objects.size
        val refSize = when {
            numObjects <= 0xFF -> 1
            numObjects <= 0xFFFF -> 2
            else -> 4
        }

        // Map identity/structural references during serialization using preorder index tracking
        val objectIndices = IdentityHashMapWrapper()
        val flatObjects = mutableListOf<Any?>()
        fun assignIndices(obj: Any?): Int {
            val idx = flatObjects.size
            flatObjects.add(obj)
            when (obj) {
                is Map<*, *> -> {
                    val entries = obj.entries.filter { it.key != null }
                    val keyIndices = IntArray(entries.size) { i -> assignIndices(entries[i].key.toString()) }
                    val valIndices = IntArray(entries.size) { i -> assignIndices(entries[i].value) }
                    objectIndices.dictChildren[idx] = keyIndices to valIndices
                }
                is List<*> -> {
                    val itemIndices = IntArray(obj.size) { i -> assignIndices(obj[i]) }
                    objectIndices.arrayChildren[idx] = itemIndices
                }
            }
            return idx
        }
        assignIndices(root)

        val out = ByteArrayOutputStream(512)
        out.write(BPLIST_MAGIC)

        val offsets = LongArray(flatObjects.size)
        for (i in flatObjects.indices) {
            offsets[i] = out.size().toLong()
            writeBinaryObject(out, flatObjects[i], i, objectIndices, refSize)
        }

        val offsetTableOffset = out.size().toLong()
        val offsetIntSize = when {
            offsetTableOffset <= 0xFFL -> 1
            offsetTableOffset <= 0xFFFFL -> 2
            offsetTableOffset <= 0xFFFFFFFFL -> 4
            else -> 8
        }

        for (offset in offsets) {
            writeUnsignedBe(out, offset, offsetIntSize)
        }

        // 32-byte trailer: 6 unused bytes, offsetIntSize(1), objectRefSize(1),
        // numObjects(8), topObject(8), offsetTableOffset(8)
        out.write(ByteArray(6))
        out.write(offsetIntSize)
        out.write(refSize)
        writeLongBe(out, flatObjects.size.toLong())
        writeLongBe(out, 0L)
        writeLongBe(out, offsetTableOffset)

        return out.toByteArray()
    }

    private class IdentityHashMapWrapper {
        val dictChildren = HashMap<Int, Pair<IntArray, IntArray>>()
        val arrayChildren = HashMap<Int, IntArray>()
    }

    private fun collectObjects(obj: Any?, out: MutableList<Any?>) {
        out.add(obj)
        when (obj) {
            is Map<*, *> -> {
                for ((k, v) in obj) {
                    if (k == null) continue
                    collectObjects(k.toString(), out)
                    collectObjects(v, out)
                }
            }
            is List<*> -> {
                for (item in obj) collectObjects(item, out)
            }
        }
    }

    private fun writeBinaryObject(
        out: ByteArrayOutputStream,
        obj: Any?,
        index: Int,
        refs: IdentityHashMapWrapper,
        refSize: Int,
    ) {
        when (obj) {
            null -> out.write(0x00)
            is Boolean -> out.write(if (obj) 0x09 else 0x08)
            is Byte, is Short, is Int, is Long -> {
                writeBinaryInt(out, (obj as Number).toLong())
            }
            is Float -> {
                out.write(0x22)
                val bits = java.lang.Float.floatToRawIntBits(obj)
                writeUnsignedBe(out, bits.toLong() and 0xFFFFFFFFL, 4)
            }
            is Double -> {
                out.write(0x23)
                val bits = java.lang.Double.doubleToRawLongBits(obj)
                writeLongBe(out, bits)
            }
            is Date -> {
                out.write(0x33)
                val appleSecs = (obj.time / 1000.0) - APPLE_EPOCH_OFFSET_SECONDS
                writeLongBe(out, java.lang.Double.doubleToRawLongBits(appleSecs))
            }
            is ByteArray -> {
                writeMarkerAndLength(out, 0x40, obj.size)
                out.write(obj)
            }
            is String -> {
                if (obj.all { it.code in 0..0x7F }) {
                    val ascii = obj.toByteArray(Charsets.US_ASCII)
                    writeMarkerAndLength(out, 0x50, ascii.size)
                    out.write(ascii)
                } else {
                    val utf16 = obj.toByteArray(Charsets.UTF_16BE)
                    writeMarkerAndLength(out, 0x60, obj.length)
                    out.write(utf16)
                }
            }
            is List<*> -> {
                val items = refs.arrayChildren[index] ?: IntArray(0)
                writeMarkerAndLength(out, 0xA0, items.size)
                for (ref in items) {
                    writeUnsignedBe(out, ref.toLong(), refSize)
                }
            }
            is Map<*, *> -> {
                val (keys, vals) = refs.dictChildren[index] ?: (IntArray(0) to IntArray(0))
                writeMarkerAndLength(out, 0xD0, keys.size)
                for (ref in keys) {
                    writeUnsignedBe(out, ref.toLong(), refSize)
                }
                for (ref in vals) {
                    writeUnsignedBe(out, ref.toLong(), refSize)
                }
            }
            else -> {
                val s = obj.toString()
                val ascii = s.toByteArray(Charsets.US_ASCII)
                writeMarkerAndLength(out, 0x50, ascii.size)
                out.write(ascii)
            }
        }
    }

    private fun writeBinaryInt(out: ByteArrayOutputStream, value: Long) {
        when {
            value in 0..0xFFL -> {
                out.write(0x10)
                out.write(value.toInt())
            }
            value in 0..0xFFFFL -> {
                out.write(0x11)
                writeUnsignedBe(out, value, 2)
            }
            value in 0..0xFFFFFFFFL -> {
                out.write(0x12)
                writeUnsignedBe(out, value, 4)
            }
            else -> {
                out.write(0x13)
                writeLongBe(out, value)
            }
        }
    }

    private fun writeMarkerAndLength(out: ByteArrayOutputStream, markerHigh: Int, length: Int) {
        if (length < 15) {
            out.write(markerHigh or length)
        } else {
            out.write(markerHigh or 0x0F)
            writeBinaryInt(out, length.toLong())
        }
    }

    private fun writeUnsignedBe(out: ByteArrayOutputStream, value: Long, byteCount: Int) {
        for (i in byteCount - 1 downTo 0) {
            out.write(((value ushr (i * 8)) and 0xFFL).toInt())
        }
    }

    private fun writeLongBe(out: ByteArrayOutputStream, value: Long) {
        writeUnsignedBe(out, value, 8)
    }

    fun decodeBinary(data: ByteArray): Any? {
        require(data.size >= 40 && isBinaryPlist(data)) { "Invalid binary plist header or size" }
        val trailerOffset = data.size - 32
        val offsetIntSize = data[trailerOffset + 6].toInt() and 0xFF
        val objectRefSize = data[trailerOffset + 7].toInt() and 0xFF
        val numObjects = readLongBe(data, trailerOffset + 8).toInt()
        val topObject = readLongBe(data, trailerOffset + 16).toInt()
        val offsetTableOffset = readLongBe(data, trailerOffset + 24).toInt()

        require(offsetIntSize in listOf(1, 2, 4, 8)) { "Invalid offsetIntSize: $offsetIntSize" }
        require(objectRefSize in listOf(1, 2, 4)) { "Invalid objectRefSize: $objectRefSize" }
        require(numObjects >= 0 && offsetTableOffset + numObjects * offsetIntSize <= trailerOffset) {
            "Corrupt binary plist offset table"
        }

        val offsets = IntArray(numObjects) { i ->
            readUnsignedBe(data, offsetTableOffset + i * offsetIntSize, offsetIntSize).toInt()
        }

        fun readObjectAt(index: Int, depth: Int): Any? {
            require(depth < 64) { "Binary plist nesting depth exceeded" }
            require(index in offsets.indices) { "Binary plist object ref out of bounds: $index" }
            val pos = offsets[index]
            val marker = data[pos].toInt() and 0xFF
            val type = (marker ushr 4) and 0x0F
            val info = marker and 0x0F

            return when (type) {
                0x0 -> when (info) {
                    0x0 -> null
                    0x8 -> false
                    0x9 -> true
                    else -> null
                }
                0x1 -> {
                    val byteCount = 1 shl info
                    if (byteCount == 8) {
                        readLongBe(data, pos + 1)
                    } else if (byteCount == 16) {
                        // 128-bit integer: take lower 64 bits
                        readLongBe(data, pos + 9)
                    } else {
                        readUnsignedBe(data, pos + 1, byteCount)
                    }
                }
                0x2 -> {
                    val byteCount = 1 shl info
                    val bb = ByteBuffer.wrap(data, pos + 1, byteCount).order(ByteOrder.BIG_ENDIAN)
                    if (byteCount == 4) bb.float.toDouble() else bb.double
                }
                0x3 -> {
                    val bb = ByteBuffer.wrap(data, pos + 1, 8).order(ByteOrder.BIG_ENDIAN)
                    val appleSecs = bb.double
                    Date(((appleSecs + APPLE_EPOCH_OFFSET_SECONDS) * 1000.0).toLong())
                }
                0x4 -> {
                    val (len, start) = readLength(data, pos, info)
                    data.copyOfRange(start, start + len)
                }
                0x5 -> {
                    val (len, start) = readLength(data, pos, info)
                    String(data, start, len, Charsets.US_ASCII)
                }
                0x6 -> {
                    val (charCount, start) = readLength(data, pos, info)
                    String(data, start, charCount * 2, Charsets.UTF_16BE)
                }
                0x7 -> {
                    val (len, start) = readLength(data, pos, info)
                    String(data, start, len, Charsets.UTF_8)
                }
                0x8 -> {
                    val byteCount = info + 1
                    readUnsignedBe(data, pos + 1, byteCount)
                }
                0xA -> {
                    val (count, start) = readLength(data, pos, info)
                    val list = ArrayList<Any?>(count)
                    for (i in 0 until count) {
                        val ref = readUnsignedBe(data, start + i * objectRefSize, objectRefSize).toInt()
                        list.add(readObjectAt(ref, depth + 1))
                    }
                    list
                }
                0xD -> {
                    val (count, start) = readLength(data, pos, info)
                    val map = LinkedHashMap<String, Any?>(count)
                    val valStart = start + count * objectRefSize
                    for (i in 0 until count) {
                        val kRef = readUnsignedBe(data, start + i * objectRefSize, objectRefSize).toInt()
                        val vRef = readUnsignedBe(data, valStart + i * objectRefSize, objectRefSize).toInt()
                        val key = readObjectAt(kRef, depth + 1)?.toString() ?: ""
                        map[key] = readObjectAt(vRef, depth + 1)
                    }
                    map
                }
                else -> null
            }
        }

        return readObjectAt(topObject, 0)
    }

    private fun readLength(data: ByteArray, markerPos: Int, info: Int): Pair<Int, Int> {
        if (info != 0x0F) return info to (markerPos + 1)
        val intMarker = data[markerPos + 1].toInt() and 0xFF
        val byteCount = 1 shl (intMarker and 0x0F)
        val len = readUnsignedBe(data, markerPos + 2, byteCount).toInt()
        return len to (markerPos + 2 + byteCount)
    }

    private fun readUnsignedBe(data: ByteArray, offset: Int, byteCount: Int): Long {
        var result = 0L
        for (i in 0 until byteCount) {
            result = (result shl 8) or (data[offset + i].toLong() and 0xFFL)
        }
        return result
    }

    private fun readLongBe(data: ByteArray, offset: Int): Long = readUnsignedBe(data, offset, 8)
}
