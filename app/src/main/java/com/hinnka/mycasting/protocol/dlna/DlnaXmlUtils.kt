package com.hinnka.mycasting.protocol.dlna

import java.util.Locale

/**
 * Parsed SOAP action request extracted from an HTTP POST to a UPnP control endpoint.
 */
data class SoapRequest(
    val serviceType: String,
    val actionName: String,
    val arguments: Map<String, String>,
)

/**
 * Parsed DIDL-Lite metadata from DLNA `CurrentURIMetaData`.
 */
data class DidlMetadata(
    val title: String = "",
    val artist: String = "",
    val mimeType: String? = null,
    val durationMs: Long = 0L,
    val upnpClass: String = "",
) {
    val isImage: Boolean
        get() = upnpClass.startsWith("object.item.imageItem", ignoreCase = true) ||
            mimeType?.startsWith("image/", ignoreCase = true) == true
}

/**
 * Pure-JVM XML, SOAP, DIDL-Lite, SCPD, GENA LastChange, and UPnP time formatting utilities.
 */
object DlnaXmlUtils {

    private val ENTITY_REGEX = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);")
    private val SOAP_BODY_REGEX = Regex(
        "<(?:[A-Za-z0-9_.-]+:)?Body\\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?Body>",
        setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
    )
    private val FIRST_ELEMENT_REGEX = Regex(
        "<(?:([A-Za-z0-9_.-]+):)?([A-Za-z0-9_.-]+)\\b([^>]*)>(.*?)</(?:\\1:)?\\2>",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val SELF_CLOSING_ACTION_REGEX = Regex(
        "<(?:([A-Za-z0-9_.-]+):)?([A-Za-z0-9_.-]+)\\b([^>]*)/>",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val CHILD_ELEMENT_REGEX = Regex(
        "<(?:([A-Za-z0-9_.-]+):)?([A-Za-z0-9_.-]+)\\b[^>]*>(.*?)</(?:\\1:)?\\2>|<([A-Za-z0-9_.-]+:)?([A-Za-z0-9_.-]+)\\b[^>]*/\\s*>",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val XMLNS_ATTR_REGEX = Regex("xmlns(?::[A-Za-z0-9_.-]+)?\\s*=\\s*[\"']([^\"']+)[\"']")
    private val RES_TAG_REGEX = Regex("<(?:[A-Za-z0-9_.-]+:)?res\\b([^>]*)>", RegexOption.IGNORE_CASE)
    private val PROTOCOL_INFO_ATTR_REGEX = Regex("protocolInfo\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)
    private val DURATION_ATTR_REGEX = Regex("duration\\s*=\\s*[\"']([^\"']+)[\"']", RegexOption.IGNORE_CASE)

    /**
     * Escapes XML special characters for text content and attribute values.
     */
    fun xmlEscape(input: String): String {
        if (input.isEmpty()) return input
        val sb = StringBuilder(input.length + 16)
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

    /**
     * Unescapes XML character/named entities in a SINGLE pass.
     * Preserves URL query tokens, percent-encoding, and double-escaped entities without corrupting signatures.
     */
    fun xmlUnescapeOnce(input: String): String {
        if (input.isEmpty() || !input.contains('&')) return input
        return ENTITY_REGEX.replace(input) { match ->
            when (val token = match.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                else -> {
                    val codePoint = if (token.startsWith("#x", ignoreCase = true)) {
                        token.substring(2).toIntOrNull(16)
                    } else if (token.startsWith("#")) {
                        token.substring(1).toIntOrNull(10)
                    } else {
                        null
                    }
                    if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                        String(Character.toChars(codePoint))
                    } else {
                        match.value
                    }
                }
            }
        }
    }

    /**
     * Parses a UPnP SOAP action request using `SOAPACTION` header and/or the SOAP XML body.
     * Argument values are XML-unescaped exactly once.
     */
    fun parseSoapRequest(soapActionHeader: String?, xmlBody: String): SoapRequest? {
        var serviceType = ""
        var actionName = ""

        if (!soapActionHeader.isNullOrBlank()) {
            val cleaned = soapActionHeader.trim().removeSurrounding("\"").trim()
            val hashIdx = cleaned.indexOf('#')
            if (hashIdx > 0 && hashIdx < cleaned.length - 1) {
                serviceType = cleaned.substring(0, hashIdx)
                actionName = cleaned.substring(hashIdx + 1)
            }
        }

        val bodyContent = SOAP_BODY_REGEX.find(xmlBody)?.groupValues?.get(1)?.trim() ?: xmlBody.trim()
        val actionMatch = FIRST_ELEMENT_REGEX.find(bodyContent)
        val actionArgsRaw: String

        if (actionMatch != null) {
            val tagName = actionMatch.groupValues[2]
            val attrs = actionMatch.groupValues[3]
            actionArgsRaw = actionMatch.groupValues[4]
            if (actionName.isBlank()) {
                actionName = tagName
            }
            if (serviceType.isBlank()) {
                serviceType = XMLNS_ATTR_REGEX.find(attrs)?.groupValues?.get(1).orEmpty()
            }
        } else {
            val selfClosing = SELF_CLOSING_ACTION_REGEX.find(bodyContent)
            if (selfClosing != null) {
                if (actionName.isBlank()) {
                    actionName = selfClosing.groupValues[2]
                }
                if (serviceType.isBlank()) {
                    serviceType = XMLNS_ATTR_REGEX.find(selfClosing.groupValues[3])?.groupValues?.get(1).orEmpty()
                }
            }
            actionArgsRaw = ""
        }

        if (actionName.isBlank()) return null

        val arguments = LinkedHashMap<String, String>()
        if (actionArgsRaw.isNotEmpty()) {
            for (match in CHILD_ELEMENT_REGEX.findAll(actionArgsRaw)) {
                val name = match.groupValues[2].ifEmpty { match.groupValues[5] }
                if (name.isEmpty()) continue
                val rawVal = if (match.groupValues[2].isNotEmpty()) match.groupValues[3] else ""
                val value = unwrapCdataOrUnescapeOnce(rawVal)
                arguments[name] = value
            }
        }

        return SoapRequest(
            serviceType = serviceType,
            actionName = actionName,
            arguments = arguments,
        )
    }

    private fun unwrapCdataOrUnescapeOnce(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("<![CDATA[") && trimmed.endsWith("]]>")) {
            return trimmed.substring(9, trimmed.length - 3)
        }
        return xmlUnescapeOnce(raw)
    }

    /**
     * Parses DIDL-Lite XML metadata (already unescaped once from SOAP `CurrentURIMetaData`).
     */
    fun parseDidlLiteMetadata(didlXml: String?): DidlMetadata {
        if (didlXml.isNullOrBlank()) return DidlMetadata()
        // Some senders double-escape DIDL-Lite; if there are no '<' chars but '&lt;' is present, unescape once.
        val normalized = if (!didlXml.contains('<') && didlXml.contains("&lt;")) {
            xmlUnescapeOnce(didlXml)
        } else {
            didlXml
        }

        val title = extractFirstTagText(normalized, "title")?.trim().orEmpty()
        val artist = extractFirstTagText(normalized, "artist")?.trim()
            ?.ifEmpty { null }
            ?: extractFirstTagText(normalized, "creator")?.trim().orEmpty()
        val upnpClass = extractFirstTagText(normalized, "class")?.trim().orEmpty()

        var mimeType: String? = null
        var durationMs = 0L

        val resMatch = RES_TAG_REGEX.find(normalized)
        if (resMatch != null) {
            val attrs = resMatch.groupValues[1]
            val protocolInfo = PROTOCOL_INFO_ATTR_REGEX.find(attrs)?.groupValues?.get(1)
            if (!protocolInfo.isNullOrBlank()) {
                val parts = protocolInfo.split(':')
                if (parts.size >= 3) {
                    val candidate = parts[2].trim()
                    if (candidate.isNotEmpty() && candidate != "*" && candidate != "*/*") {
                        mimeType = candidate
                    }
                }
            }
            val durationAttr = DURATION_ATTR_REGEX.find(attrs)?.groupValues?.get(1)
            if (!durationAttr.isNullOrBlank()) {
                durationMs = parseTimeToMs(durationAttr) ?: 0L
            }
        }

        return DidlMetadata(
            title = title,
            artist = artist,
            mimeType = mimeType,
            durationMs = durationMs,
            upnpClass = upnpClass,
        )
    }

    private fun extractFirstTagText(xml: String, localName: String): String? {
        val regex = Regex(
            "<(?:[A-Za-z0-9_.-]+:)?$localName\\b[^>]*>(.*?)</(?:[A-Za-z0-9_.-]+:)?$localName>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
        )
        val raw = regex.find(xml)?.groupValues?.get(1) ?: return null
        return unwrapCdataOrUnescapeOnce(raw)
    }

    /**
     * Formats milliseconds to strict zero-padded UTC `HH:mm:ss` (e.g., `00:04:12`).
     * Returns `00:00:00` when negative or zero.
     */
    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "00:00:00"
        val totalSeconds = ms / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    }

    /**
     * Parses UPnP duration / seek targets: `HH:mm:ss`, `H:mm:ss`, `HH:mm:ss.mmm`, `HH:mm:ss/fps`, `mm:ss`,
     * or optional leading `+` sign. Returns milliseconds or `null` if invalid.
     */
    fun parseTimeToMs(timeStr: String?): Long? {
        if (timeStr.isNullOrBlank()) return null
        val cleaned = timeStr.trim().removePrefix("+")
        if (cleaned.isEmpty() || cleaned.startsWith("-")) return null
        if (cleaned.equals("NOT_IMPLEMENTED", ignoreCase = true)) return null

        val parts = cleaned.split(':')
        if (parts.size !in 2..3) return null

        return try {
            val hours: Long
            val minutes: Long
            val secToken: String
            if (parts.size == 3) {
                hours = parts[0].toLong()
                minutes = parts[1].toLong()
                secToken = parts[2]
            } else {
                hours = 0L
                minutes = parts[0].toLong()
                secToken = parts[1]
            }
            if (hours < 0 || minutes < 0 || minutes > 59) return null

            val secondsPart: Long
            val millisPart: Long
            val dotIdx = secToken.indexOf('.')
            val slashIdx = secToken.indexOf('/')
            if (dotIdx >= 0) {
                secondsPart = secToken.substring(0, dotIdx).toLong()
                val fracRaw = secToken.substring(dotIdx + 1)
                if (fracRaw.isEmpty() || !fracRaw.all { it.isDigit() }) return null
                val padded = fracRaw.take(3).padEnd(3, '0')
                millisPart = padded.toLong()
            } else if (slashIdx >= 0) {
                secondsPart = secToken.substring(0, slashIdx).toLong()
                millisPart = 0L
            } else {
                secondsPart = secToken.toLong()
                millisPart = 0L
            }

            if (secondsPart < 0 || secondsPart > 59) return null
            ((hours * 3600L) + (minutes * 60L) + secondsPart) * 1000L + millisPart
        } catch (_: NumberFormatException) {
            null
        }
    }

    /**
     * Builds a standard UPnP SOAP response envelope.
     * Values in [params] should be raw (unescaped); this method XML-escapes them once.
     */
    fun buildSoapResponse(
        serviceType: String,
        actionName: String,
        params: List<Pair<String, String>> = emptyList(),
    ): String {
        val sb = StringBuilder(256)
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n")
        sb.append("<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" ")
        sb.append("s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">")
        sb.append("<s:Body>")
        sb.append("<u:").append(actionName).append("Response xmlns:u=\"").append(serviceType).append("\">")
        for ((key, value) in params) {
            sb.append('<').append(key).append('>')
            sb.append(xmlEscape(value))
            sb.append("</").append(key).append('>')
        }
        sb.append("</u:").append(actionName).append("Response>")
        sb.append("</s:Body></s:Envelope>")
        return sb.toString()
    }

    /**
     * Builds a UPnP SOAP 500 Fault envelope.
     */
    fun buildSoapFault(errorCode: Int, errorDescription: String): String {
        return """<?xml version="1.0" encoding="utf-8"?>
<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">
<s:Body>
<s:Fault>
<faultcode>s:Client</faultcode>
<faultstring>UPnPError</faultstring>
<detail>
<UPnPError xmlns="urn:schemas-upnp-org:control-1-0">
<errorCode>$errorCode</errorCode>
<errorDescription>${xmlEscape(errorDescription)}</errorDescription>
</UPnPError>
</detail>
</s:Fault>
</s:Body>
</s:Envelope>"""
    }

    /**
     * Builds the UPnP MediaRenderer:1 root device description XML (`/description.xml`).
     */
    fun buildDescriptionXml(
        friendlyName: String,
        udn: String,
        manufacturer: String = DlnaConstants.MANUFACTURER,
        manufacturerUrl: String = DlnaConstants.MANUFACTURER_URL,
        modelName: String = DlnaConstants.MODEL_NAME,
        modelDescription: String = DlnaConstants.MODEL_DESCRIPTION,
        modelNumber: String = DlnaConstants.MODEL_NUMBER,
        serialNumber: String = udn.take(12),
    ): String {
        val normalizedUdn = if (udn.startsWith("uuid:", ignoreCase = true)) udn else "uuid:$udn"
        return """<?xml version="1.0" encoding="utf-8"?>
<root xmlns="urn:schemas-upnp-org:device-1-0" xmlns:dlna="urn:schemas-dlna-org:device-1-0">
  <specVersion>
    <major>1</major>
    <minor>0</minor>
  </specVersion>
  <device>
    <deviceType>${DlnaConstants.DEVICE_TYPE_MEDIA_RENDERER}</deviceType>
    <friendlyName>${xmlEscape(friendlyName)}</friendlyName>
    <manufacturer>${xmlEscape(manufacturer)}</manufacturer>
    <manufacturerURL>${xmlEscape(manufacturerUrl)}</manufacturerURL>
    <modelDescription>${xmlEscape(modelDescription)}</modelDescription>
    <modelName>${xmlEscape(modelName)}</modelName>
    <modelNumber>${xmlEscape(modelNumber)}</modelNumber>
    <serialNumber>${xmlEscape(serialNumber)}</serialNumber>
    <UDN>${xmlEscape(normalizedUdn)}</UDN>
    <dlna:X_DLNADOC xmlns:dlna="urn:schemas-dlna-org:device-1-0">DMR-1.50</dlna:X_DLNADOC>
    <serviceList>
      <service>
        <serviceType>${DlnaConstants.SERVICE_TYPE_AV_TRANSPORT}</serviceType>
        <serviceId>${DlnaConstants.SERVICE_ID_AV_TRANSPORT}</serviceId>
        <SCPDURL>${DlnaConstants.PATH_SCPD_AV_TRANSPORT}</SCPDURL>
        <controlURL>${DlnaConstants.PATH_CONTROL_AV_TRANSPORT}</controlURL>
        <eventSubURL>${DlnaConstants.PATH_EVENT_AV_TRANSPORT}</eventSubURL>
      </service>
      <service>
        <serviceType>${DlnaConstants.SERVICE_TYPE_RENDERING_CONTROL}</serviceType>
        <serviceId>${DlnaConstants.SERVICE_ID_RENDERING_CONTROL}</serviceId>
        <SCPDURL>${DlnaConstants.PATH_SCPD_RENDERING_CONTROL}</SCPDURL>
        <controlURL>${DlnaConstants.PATH_CONTROL_RENDERING_CONTROL}</controlURL>
        <eventSubURL>${DlnaConstants.PATH_EVENT_RENDERING_CONTROL}</eventSubURL>
      </service>
      <service>
        <serviceType>${DlnaConstants.SERVICE_TYPE_CONNECTION_MANAGER}</serviceType>
        <serviceId>${DlnaConstants.SERVICE_ID_CONNECTION_MANAGER}</serviceId>
        <SCPDURL>${DlnaConstants.PATH_SCPD_CONNECTION_MANAGER}</SCPDURL>
        <controlURL>${DlnaConstants.PATH_CONTROL_CONNECTION_MANAGER}</controlURL>
        <eventSubURL>${DlnaConstants.PATH_EVENT_CONNECTION_MANAGER}</eventSubURL>
      </service>
    </serviceList>
  </device>
</root>"""
    }

    /**
     * Builds the inner AVTransport LastChange XML payload.
     * Always includes both `<TransportState val="..."/>` and `<AVTransportURI val="..."/>` inside `<InstanceID val="0">`.
     */
    fun buildAvTransportLastChangeXml(
        transportState: String,
        transportStatus: String = DlnaConstants.STATUS_OK,
        avTransportUri: String = "",
        avTransportUriMetaData: String = "",
        currentTrackUri: String = avTransportUri,
        currentTrackDuration: String = "00:00:00",
        numberOfTracks: Int = if (avTransportUri.isNotBlank()) 1 else 0,
        currentTransportActions: String = "Play,Pause,Stop,Seek",
        nextAvTransportUri: String = "",
    ): String {
        val sb = StringBuilder(384)
        sb.append("<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/AVT/\">")
        sb.append("<InstanceID val=\"0\">")
        sb.append("<TransportState val=\"").append(xmlEscape(transportState)).append("\"/>")
        sb.append("<TransportStatus val=\"").append(xmlEscape(transportStatus)).append("\"/>")
        sb.append("<AVTransportURI val=\"").append(xmlEscape(avTransportUri)).append("\"/>")
        sb.append("<AVTransportURIMetaData val=\"").append(xmlEscape(avTransportUriMetaData)).append("\"/>")
        sb.append("<CurrentTrackURI val=\"").append(xmlEscape(currentTrackUri)).append("\"/>")
        sb.append("<CurrentTrackDuration val=\"").append(xmlEscape(currentTrackDuration)).append("\"/>")
        sb.append("<CurrentMediaDuration val=\"").append(xmlEscape(currentTrackDuration)).append("\"/>")
        sb.append("<NumberOfTracks val=\"").append(numberOfTracks).append("\"/>")
        sb.append("<CurrentTransportActions val=\"").append(xmlEscape(currentTransportActions)).append("\"/>")
        if (nextAvTransportUri.isNotEmpty()) {
            sb.append("<NextAVTransportURI val=\"").append(xmlEscape(nextAvTransportUri)).append("\"/>")
        }
        sb.append("</InstanceID></Event>")
        return sb.toString()
    }

    /**
     * Builds the inner RenderingControl LastChange XML payload.
     */
    fun buildRenderingControlLastChangeXml(
        volume: Int,
        mute: Boolean,
    ): String {
        val clampedVol = volume.coerceIn(0, 100)
        val muteVal = if (mute) "1" else "0"
        return "<Event xmlns=\"urn:schemas-upnp-org:metadata-1-0/RCS/\">" +
            "<InstanceID val=\"0\">" +
            "<Volume channel=\"Master\" val=\"$clampedVol\"/>" +
            "<Mute channel=\"Master\" val=\"$muteVal\"/>" +
            "</InstanceID></Event>"
    }

    /**
     * Wraps a LastChange XML document inside a GENA `<e:propertyset>` XML body.
     */
    fun buildGenaPropertySetXml(lastChangeXml: String): String {
        return "<?xml version=\"1.0\" encoding=\"utf-8\"?>\r\n" +
            "<e:propertyset xmlns:e=\"urn:schemas-upnp-org:event-1-0\">" +
            "<e:property><LastChange>${xmlEscape(lastChangeXml)}</LastChange></e:property>" +
            "</e:propertyset>"
    }

    fun buildAvTransportScpdXml(): String = AV_TRANSPORT_SCPD_XML

    fun buildRenderingControlScpdXml(): String = RENDERING_CONTROL_SCPD_XML

    fun buildConnectionManagerScpdXml(): String = CONNECTION_MANAGER_SCPD_XML

    private val AV_TRANSPORT_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>SetAVTransportURI</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>CurrentURI</name><direction>in</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>
        <argument><name>CurrentURIMetaData</name><direction>in</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetNextAVTransportURI</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>NextURI</name><direction>in</direction><relatedStateVariable>NextAVTransportURI</relatedStateVariable></argument>
        <argument><name>NextURIMetaData</name><direction>in</direction><relatedStateVariable>NextAVTransportURIMetaData</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetMediaInfo</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>NrTracks</name><direction>out</direction><relatedStateVariable>NumberOfTracks</relatedStateVariable></argument>
        <argument><name>MediaDuration</name><direction>out</direction><relatedStateVariable>CurrentMediaDuration</relatedStateVariable></argument>
        <argument><name>CurrentURI</name><direction>out</direction><relatedStateVariable>AVTransportURI</relatedStateVariable></argument>
        <argument><name>CurrentURIMetaData</name><direction>out</direction><relatedStateVariable>AVTransportURIMetaData</relatedStateVariable></argument>
        <argument><name>NextURI</name><direction>out</direction><relatedStateVariable>NextAVTransportURI</relatedStateVariable></argument>
        <argument><name>NextURIMetaData</name><direction>out</direction><relatedStateVariable>NextAVTransportURIMetaData</relatedStateVariable></argument>
        <argument><name>PlayMedium</name><direction>out</direction><relatedStateVariable>PlaybackStorageMedium</relatedStateVariable></argument>
        <argument><name>RecordMedium</name><direction>out</direction><relatedStateVariable>RecordStorageMedium</relatedStateVariable></argument>
        <argument><name>WriteStatus</name><direction>out</direction><relatedStateVariable>RecordMediumWriteStatus</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetTransportInfo</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>CurrentTransportState</name><direction>out</direction><relatedStateVariable>TransportState</relatedStateVariable></argument>
        <argument><name>CurrentTransportStatus</name><direction>out</direction><relatedStateVariable>TransportStatus</relatedStateVariable></argument>
        <argument><name>CurrentSpeed</name><direction>out</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetPositionInfo</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Track</name><direction>out</direction><relatedStateVariable>CurrentTrack</relatedStateVariable></argument>
        <argument><name>TrackDuration</name><direction>out</direction><relatedStateVariable>CurrentTrackDuration</relatedStateVariable></argument>
        <argument><name>TrackMetaData</name><direction>out</direction><relatedStateVariable>CurrentTrackMetaData</relatedStateVariable></argument>
        <argument><name>TrackURI</name><direction>out</direction><relatedStateVariable>CurrentTrackURI</relatedStateVariable></argument>
        <argument><name>RelTime</name><direction>out</direction><relatedStateVariable>RelativeTimePosition</relatedStateVariable></argument>
        <argument><name>AbsTime</name><direction>out</direction><relatedStateVariable>AbsoluteTimePosition</relatedStateVariable></argument>
        <argument><name>RelCount</name><direction>out</direction><relatedStateVariable>RelativeCounterPosition</relatedStateVariable></argument>
        <argument><name>AbsCount</name><direction>out</direction><relatedStateVariable>AbsoluteCounterPosition</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetDeviceCapabilities</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>PlayMedia</name><direction>out</direction><relatedStateVariable>PossiblePlaybackStorageMedia</relatedStateVariable></argument>
        <argument><name>RecMedia</name><direction>out</direction><relatedStateVariable>PossibleRecordStorageMedia</relatedStateVariable></argument>
        <argument><name>RecQualityModes</name><direction>out</direction><relatedStateVariable>PossibleRecordQualityModes</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetTransportSettings</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>PlayMode</name><direction>out</direction><relatedStateVariable>CurrentPlayMode</relatedStateVariable></argument>
        <argument><name>RecQualityMode</name><direction>out</direction><relatedStateVariable>CurrentRecordQualityMode</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Stop</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Play</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Speed</name><direction>in</direction><relatedStateVariable>TransportPlaySpeed</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Pause</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Seek</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Unit</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekMode</relatedStateVariable></argument>
        <argument><name>Target</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_SeekTarget</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Next</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>Previous</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentTransportActions</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Actions</name><direction>out</direction><relatedStateVariable>CurrentTransportActions</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>TransportState</name><dataType>string</dataType><allowedValueList><allowedValue>STOPPED</allowedValue><allowedValue>PLAYING</allowedValue><allowedValue>PAUSED_PLAYBACK</allowedValue><allowedValue>TRANSITIONING</allowedValue><allowedValue>NO_MEDIA_PRESENT</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>TransportStatus</name><dataType>string</dataType><allowedValueList><allowedValue>OK</allowedValue><allowedValue>ERROR_OCCURRED</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>TransportPlaySpeed</name><dataType>string</dataType><defaultValue>1</defaultValue></stateVariable>
    <stateVariable sendEvents="no"><name>NumberOfTracks</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrack</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrackDuration</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentMediaDuration</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrackMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTrackURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AVTransportURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NextAVTransportURI</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>NextAVTransportURIMetaData</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PlaybackStorageMedium</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RecordStorageMedium</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RecordMediumWriteStatus</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PossiblePlaybackStorageMedia</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PossibleRecordStorageMedia</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PossibleRecordQualityModes</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentPlayMode</name><dataType>string</dataType><defaultValue>NORMAL</defaultValue></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentRecordQualityMode</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RelativeTimePosition</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AbsoluteTimePosition</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>RelativeCounterPosition</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>AbsoluteCounterPosition</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>CurrentTransportActions</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekMode</name><dataType>string</dataType><allowedValueList><allowedValue>REL_TIME</allowedValue><allowedValue>ABS_TIME</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_SeekTarget</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

    private val RENDERING_CONTROL_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>ListPresets</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>CurrentPresetNameList</name><direction>out</direction><relatedStateVariable>PresetNameList</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SelectPreset</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>PresetName</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_PresetName</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetMute</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>CurrentMute</name><direction>out</direction><relatedStateVariable>Mute</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetMute</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>DesiredMute</name><direction>in</direction><relatedStateVariable>Mute</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetVolume</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>CurrentVolume</name><direction>out</direction><relatedStateVariable>Volume</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>SetVolume</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>DesiredVolume</name><direction>in</direction><relatedStateVariable>Volume</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetVolumeDBRange</name>
      <argumentList>
        <argument><name>InstanceID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_InstanceID</relatedStateVariable></argument>
        <argument><name>Channel</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_Channel</relatedStateVariable></argument>
        <argument><name>MinValue</name><direction>out</direction><relatedStateVariable>VolumeDB</relatedStateVariable></argument>
        <argument><name>MaxValue</name><direction>out</direction><relatedStateVariable>VolumeDB</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>LastChange</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>PresetNameList</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>Mute</name><dataType>boolean</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>Volume</name><dataType>ui2</dataType><allowedValueRange><minimum>0</minimum><maximum>100</maximum><step>1</step></allowedValueRange></stateVariable>
    <stateVariable sendEvents="no"><name>VolumeDB</name><dataType>i2</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Channel</name><dataType>string</dataType><allowedValueList><allowedValue>Master</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_InstanceID</name><dataType>ui4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_PresetName</name><dataType>string</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""

    private val CONNECTION_MANAGER_SCPD_XML = """<?xml version="1.0" encoding="utf-8"?>
<scpd xmlns="urn:schemas-upnp-org:service-1-0">
  <specVersion><major>1</major><minor>0</minor></specVersion>
  <actionList>
    <action>
      <name>GetProtocolInfo</name>
      <argumentList>
        <argument><name>Source</name><direction>out</direction><relatedStateVariable>SourceProtocolInfo</relatedStateVariable></argument>
        <argument><name>Sink</name><direction>out</direction><relatedStateVariable>SinkProtocolInfo</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentConnectionIDs</name>
      <argumentList>
        <argument><name>ConnectionIDs</name><direction>out</direction><relatedStateVariable>CurrentConnectionIDs</relatedStateVariable></argument>
      </argumentList>
    </action>
    <action>
      <name>GetCurrentConnectionInfo</name>
      <argumentList>
        <argument><name>ConnectionID</name><direction>in</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>RcsID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_RcsID</relatedStateVariable></argument>
        <argument><name>AVTransportID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_AVTransportID</relatedStateVariable></argument>
        <argument><name>ProtocolInfo</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ProtocolInfo</relatedStateVariable></argument>
        <argument><name>PeerConnectionManager</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionManager</relatedStateVariable></argument>
        <argument><name>PeerConnectionID</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionID</relatedStateVariable></argument>
        <argument><name>Direction</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_Direction</relatedStateVariable></argument>
        <argument><name>Status</name><direction>out</direction><relatedStateVariable>A_ARG_TYPE_ConnectionStatus</relatedStateVariable></argument>
      </argumentList>
    </action>
  </actionList>
  <serviceStateTable>
    <stateVariable sendEvents="yes"><name>SourceProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>SinkProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="yes"><name>CurrentConnectionIDs</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionStatus</name><dataType>string</dataType><allowedValueList><allowedValue>OK</allowedValue><allowedValue>ContentFormatMismatch</allowedValue><allowedValue>InsufficientBandwidth</allowedValue><allowedValue>UnreliableChannel</allowedValue><allowedValue>Unknown</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionManager</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_Direction</name><dataType>string</dataType><allowedValueList><allowedValue>Input</allowedValue><allowedValue>Output</allowedValue></allowedValueList></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ProtocolInfo</name><dataType>string</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_ConnectionID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_AVTransportID</name><dataType>i4</dataType></stateVariable>
    <stateVariable sendEvents="no"><name>A_ARG_TYPE_RcsID</name><dataType>i4</dataType></stateVariable>
  </serviceStateTable>
</scpd>"""
}
