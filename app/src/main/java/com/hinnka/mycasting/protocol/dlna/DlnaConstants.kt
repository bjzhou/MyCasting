package com.hinnka.mycasting.protocol.dlna

/**
 * UPnP AV MediaRenderer:1 / DLNA DMR protocol constants, URNs, paths, and MIME sink list.
 */
object DlnaConstants {
    // SSDP Multicast
    const val SSDP_MULTICAST_HOST = "239.255.255.250"
    const val SSDP_PORT = 1900
    const val SSDP_MAX_AGE_SECONDS = 1800
    const val SSDP_ALIVE_INTERVAL_MS = 45_000L

    // Preferred HTTP port (probed as fallback when multicast fails)
    const val DEFAULT_HTTP_PORT = 49152

    // HTTP Paths
    const val PATH_DESCRIPTION = "/description.xml"
    const val PATH_SCPD_AV_TRANSPORT = "/scpd/avtransport.xml"
    const val PATH_SCPD_RENDERING_CONTROL = "/scpd/renderingcontrol.xml"
    const val PATH_SCPD_CONNECTION_MANAGER = "/scpd/connectionmanager.xml"
    const val PATH_CONTROL_AV_TRANSPORT = "/control/avtransport"
    const val PATH_CONTROL_RENDERING_CONTROL = "/control/renderingcontrol"
    const val PATH_CONTROL_CONNECTION_MANAGER = "/control/connectionmanager"
    const val PATH_EVENT_AV_TRANSPORT = "/event/avtransport"
    const val PATH_EVENT_RENDERING_CONTROL = "/event/renderingcontrol"
    const val PATH_EVENT_CONNECTION_MANAGER = "/event/connectionmanager"

    // UPnP Device & Service Types
    const val ST_SSDP_ALL = "ssdp:all"
    const val NT_ROOT_DEVICE = "upnp:rootdevice"
    const val DEVICE_TYPE_MEDIA_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
    const val SERVICE_TYPE_AV_TRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
    const val SERVICE_TYPE_RENDERING_CONTROL = "urn:schemas-upnp-org:service:RenderingControl:1"
    const val SERVICE_TYPE_CONNECTION_MANAGER = "urn:schemas-upnp-org:service:ConnectionManager:1"

    // UPnP Service IDs
    const val SERVICE_ID_AV_TRANSPORT = "urn:upnp-org:serviceId:AVTransport"
    const val SERVICE_ID_RENDERING_CONTROL = "urn:upnp-org:serviceId:RenderingControl"
    const val SERVICE_ID_CONNECTION_MANAGER = "urn:upnp-org:serviceId:ConnectionManager"

    // UPnP Transport States
    const val STATE_STOPPED = "STOPPED"
    const val STATE_PLAYING = "PLAYING"
    const val STATE_PAUSED_PLAYBACK = "PAUSED_PLAYBACK"
    const val STATE_TRANSITIONING = "TRANSITIONING"
    const val STATE_NO_MEDIA_PRESENT = "NO_MEDIA_PRESENT"

    // UPnP Transport Status
    const val STATUS_OK = "OK"
    const val STATUS_ERROR_OCCURRED = "ERROR_OCCURRED"

    // UPnP Error Codes
    const val ERROR_INVALID_ACTION = 401
    const val ERROR_INVALID_ARGS = 402
    const val ERROR_ACTION_FAILED = 501
    const val ERROR_TRANSITION_NOT_AVAILABLE = 701
    const val ERROR_SEEK_MODE_NOT_SUPPORTED = 710
    const val ERROR_ILLEGAL_SEEK_TARGET = 711
    const val ERROR_INVALID_INSTANCE_ID = 718

    // Device Metadata
    const val MANUFACTURER = "PrismCast"
    const val MANUFACTURER_URL = "https://github.com/hinnka/MyCasting"
    const val MODEL_NAME = "PrismCast TV Receiver"
    const val MODEL_DESCRIPTION = "Lightweight Android TV & Projector DLNA Media Renderer"
    const val MODEL_NUMBER = "1.0"
    const val SERVER_HEADER = "Linux/5.4 UPnP/1.0 PrismCast/1.0"

    // Broad Sink Protocol Info for ConnectionManager:GetProtocolInfo
    val SINK_PROTOCOL_INFO: String = listOf(
        "http-get:*:video/mp4:*",
        "http-get:*:video/x-m4v:*",
        "http-get:*:video/x-matroska:*",
        "http-get:*:video/mkv:*",
        "http-get:*:video/x-flv:*",
        "http-get:*:video/webm:*",
        "http-get:*:video/MP2T:*",
        "http-get:*:video/mpeg:*",
        "http-get:*:video/avi:*",
        "http-get:*:video/x-msvideo:*",
        "http-get:*:video/quicktime:*",
        "http-get:*:video/3gpp:*",
        "http-get:*:video/x-ms-wmv:*",
        "http-get:*:application/vnd.apple.mpegurl:*",
        "http-get:*:application/x-mpegURL:*",
        "http-get:*:application/dash+xml:*",
        "http-get:*:audio/mpeg:*",
        "http-get:*:audio/mp3:*",
        "http-get:*:audio/mp4:*",
        "http-get:*:audio/aac:*",
        "http-get:*:audio/x-m4a:*",
        "http-get:*:audio/flac:*",
        "http-get:*:audio/x-flac:*",
        "http-get:*:audio/wav:*",
        "http-get:*:audio/x-wav:*",
        "http-get:*:audio/ogg:*",
        "http-get:*:audio/L16:*",
        "http-get:*:image/jpeg:*",
        "http-get:*:image/png:*",
        "http-get:*:image/webp:*",
        "http-get:*:image/gif:*",
        "http-get:*:*:*",
    ).joinToString(",")
}
