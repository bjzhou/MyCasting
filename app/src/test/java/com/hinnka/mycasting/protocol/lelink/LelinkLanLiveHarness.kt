package com.hinnka.mycasting.protocol.lelink

import com.hinnka.mycasting.core.bus.CastSessionManager
import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.MediaSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manual LAN diagnostic harness. Normal CI runs skip it. Start explicitly with `--tests` and
 * `LELINK_HARNESS_SECONDS`, `LELINK_HARNESS_LOG`, and optionally `LELINK_HARNESS_IP` environment
 * variables; it advertises the real Lelink v1 receiver on the host LAN and logs HTTP requests,
 * mirror units, audio packets, and session changes for a physical-phone capture.
 */
class LelinkLanLiveHarness {

    @Test
    fun runLanDiagnosticHarness() {
        val seconds = System.getenv("LELINK_HARNESS_SECONDS")?.toLongOrNull() ?: 0L
        assumeTrue("Manual LAN harness only runs with LELINK_HARNESS_SECONDS", seconds > 0L)
        val logFile = File(
            System.getenv("LELINK_HARNESS_LOG")
                ?: File(System.getProperty("java.io.tmpdir"), "mycasting-lelink-live.log").absolutePath,
        )
        logFile.parentFile?.mkdirs()
        logFile.writeText("")
        val bitstreamFile = File(logFile.parentFile, "stream.h264")
        bitstreamFile.writeBytes(ByteArray(0))
        val bitstreamLock = Any()
        val logLock = Any()
        val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        fun log(message: String) {
            synchronized(logLock) {
                logFile.appendText("${stamp.format(Date())} $message\n")
            }
        }

        val ip = resolveHarnessIp()
        log("HARNESS start ip=${ip.hostAddress} seconds=$seconds log=${logFile.absolutePath}")
        val sessionManager = CastSessionManager()
        val videoCount = AtomicInteger(0)
        val audioCount = AtomicInteger(0)
        val headerCount = AtomicInteger(0)

        val videoSink = LelinkMirrorVideoSink { data, offset, length, ptsUs, isAvcc ->
            val count = videoCount.incrementAndGet()
            synchronized(bitstreamLock) {
                bitstreamFile.appendBytes(data.copyOfRange(offset, offset + length))
            }
            val types = annexBNalTypes(data, offset, length)
            if (count <= 12 || count % 60 == 0 || "5" in types || "7" in types || "8" in types) {
                log(
                    "VIDEO #$count len=$length ptsUs=$ptsUs avcc=$isAvcc nalTypes=[$types] " +
                        "head=${hexPreview(data, offset, length, 32)}",
                )
            }
        }
        val audioSink = LelinkMirrorAudioSink { data, offset, length, ptsUs ->
            val count = audioCount.incrementAndGet()
            if (count <= 8 || count % 200 == 0) {
                log("AUDIO #$count len=$length ptsUs=$ptsUs avcc=false head=${hexPreview(data, offset, length, 20)}")
            }
        }
        val requestObserver: (LelinkHttpRequest, String) -> Unit = { request, remoteIp ->
            val interestingHeaders = listOf(
                "content-type",
                "user-agent",
                "stream-time",
                "transport",
                "cseq",
                "lelink-client-id",
                "x-lelink-client-id",
                "lelink-session-id",
                "x-lelink-session-id",
                "lelink-platform",
                "x-lelink-platform",
            ).mapNotNull { name -> request.headers[name]?.let { "$name=$it" } }.joinToString(" ")
            val body = if (request.body.isEmpty()) {
                ""
            } else {
                " bodyLen=${request.body.size} body=${printable(request.body, 700)}"
            }
            log("HTTP ${request.method} ${request.target} version=${request.version} from=$remoteIp $interestingHeaders$body")
        }

        val receiver = LelinkReceiver(
            sessionManager = sessionManager,
            localIpv4Provider = { ip },
            deviceMacProvider = { "02:4C:45:4C:49:4E" },
            deviceUuidProvider = { "7b807f98-7f4d-4bc3-9f94-8fcc4c454c49" },
            videoSink = videoSink,
            audioSink = audioSink,
            multicastLockAcquirer = null,
            preferredControlPort = 52245,
            discoveryUdpPort = 25353,
            bindAddress = null,
            enableDiscovery = true,
            enableMdns = true,
            enableUdpAnnouncements = true,
            requestObserver = requestObserver,
            frameHeaderObserver = { header, bytes ->
                val count = headerCount.incrementAndGet()
                if (count <= 16 || header.payloadType != 0 || header.marker == 0 || header.keyFrameFlag) {
                    if (count <= 40 || count % 120 == 0) {
                        log(
                            "HEADER #$count len=${header.frameLength} payloadType=${header.payloadType} " +
                                "payloadFlags=${header.payloadFlags} typeAt4=${header.typeAt4} " +
                                "marker=${header.marker} width=${header.width} height=${header.height} " +
                                "keyFlag=${header.keyFrameFlag} bytes0_15=${hexPreview(bytes, 0, 16, 16)}",
                        )
                    }
                }
            },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                receiver.start(
                    AppSettings(
                        deviceName = "MyCasting-LiveDiag",
                        maxFps = 60,
                    ),
                )
            }
            val observeJob = scope.launch {
                var previous = ""
                sessionManager.state.collect { state ->
                    val session = state.activeSession
                    val source = session?.mediaSource
                    val fingerprint = buildString {
                        append("session=").append(session?.sessionId)
                        append(" protocol=").append(session?.protocol)
                        append(" client=").append(session?.clientName)
                        append(" source=").append(source?.javaClass?.simpleName)
                        if (source is MediaSource.RawStreamMedia) {
                            append(" raw=").append(source.videoCodec).append(':')
                                .append(source.width).append('x').append(source.height)
                                .append(" audio=").append(source.audioCodec)
                        }
                        if (source is MediaSource.UrlMedia) append(" url=").append(source.url)
                        append(" playback=").append(session?.playbackState?.status)
                        append(" pos=").append(session?.playbackState?.positionMs)
                        append(" err=").append(session?.playbackState?.errorMessage)
                    }
                    if (fingerprint != previous) {
                        previous = fingerprint
                        log("SESSION $fingerprint")
                    }
                }
            }
            log(
                "HARNESS ready control=${receiver.localControlPort} mirror=${receiver.localMirrorPort} " +
                    "udp=${receiver.isUdpDiscoveryRunning} mdns=${receiver.isMdnsAdvertising}",
            )
            val stopFile = File(logFile.parentFile, "STOP")
            stopFile.delete()
            val deadline = System.currentTimeMillis() + seconds * 1000L
            while (System.currentTimeMillis() < deadline && !stopFile.exists()) {
                Thread.sleep(500L)
            }
            log("HARNESS stopping reason=${if (stopFile.exists()) "STOP file" else "timeout"} videos=${videoCount.get()} audios=${audioCount.get()}")
            observeJob.cancel()
        } finally {
            runBlocking { receiver.stop() }
            scope.cancel()
            log("HARNESS stopped")
        }
    }

    private fun resolveHarnessIp(): Inet4Address {
        System.getenv("LELINK_HARNESS_IP")?.takeIf { it.isNotBlank() }?.let { literal ->
            return InetAddress.getByName(literal) as Inet4Address
        }
        val interfaces = NetworkInterface.getNetworkInterfaces()
        val candidates = ArrayList<Inet4Address>()
        while (interfaces.hasMoreElements()) {
            val iface = interfaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val name = iface.name.lowercase(Locale.US)
            if (name.startsWith("vethernet") || name.startsWith("docker") || name.startsWith("tun") ||
                name.startsWith("tap") || name.startsWith("utun")
            ) {
                continue
            }
            val addresses = iface.inetAddresses
            while (addresses.hasMoreElements()) {
                val address = addresses.nextElement()
                if (address is Inet4Address && address.isSiteLocalAddress) candidates += address
            }
        }
        return candidates.firstOrNull() ?: (InetAddress.getLocalHost() as Inet4Address)
    }

    private fun annexBNalTypes(data: ByteArray, offset: Int, length: Int): String {
        val types = ArrayList<String>()
        var index = offset
        val end = offset + length
        while (index + 3 < end) {
            val headerLength = when {
                index + 4 <= end && data[index].toInt() == 0 && data[index + 1].toInt() == 0 &&
                    data[index + 2].toInt() == 0 && data[index + 3].toInt() == 1 -> 4
                data[index].toInt() == 0 && data[index + 1].toInt() == 0 && data[index + 2].toInt() == 1 -> 3
                else -> 0
            }
            if (headerLength > 0) {
                val headerIndex = index + headerLength
                if (headerIndex < end) types += (data[headerIndex].toInt() and 0x1F).toString()
                index = headerIndex + 1
            } else {
                index++
            }
        }
        return types.take(8).joinToString(",")
    }

    private fun hexPreview(data: ByteArray, offset: Int, length: Int, maxBytes: Int): String {
        val count = minOf(length, maxBytes)
        if (count <= 0) return ""
        return (0 until count).joinToString("") { "%02x".format(data[offset + it]) }
    }

    private fun printable(data: ByteArray, maxBytes: Int): String {
        val text = String(data, 0, minOf(data.size, maxBytes), Charsets.UTF_8)
        return text.replace("\r", "\\r").replace("\n", "\\n")
    }
}
