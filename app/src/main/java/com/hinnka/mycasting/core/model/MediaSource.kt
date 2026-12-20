package com.hinnka.mycasting.core.model

enum class VideoCodec(val mimeType: String) {
    H264("video/avc"),
    HEVC("video/hevc"),
}

enum class AudioCodec(val mimeType: String) {
    PCM("audio/raw"),
    AAC_LC("audio/mp4a-latm"),
    AAC_ELD("audio/mp4a-latm"),
    ALAC("audio/alac"),
}

sealed interface MediaSource {
    data class UrlMedia(
        val url: String,
        val title: String = "",
        val artist: String = "",
        val mimeType: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val startPositionMs: Long = 0L,
        val isLive: Boolean = false,
        val metadataXml: String? = null,
    ) : MediaSource

    data class RawStreamMedia(
        val videoCodec: VideoCodec = VideoCodec.H264,
        val width: Int = 1920,
        val height: Int = 1080,
        val fps: Int = 30,
        val audioCodec: AudioCodec? = AudioCodec.PCM,
        val audioSampleRate: Int = 44100,
        val audioChannels: Int = 2,
        val lowLatency: Boolean = true,
    ) : MediaSource

    data class PhotoMedia(
        val imageBytes: ByteArray? = null,
        val imageUrl: String? = null,
        val headers: Map<String, String> = emptyMap(),
        val mimeType: String = "image/jpeg",
        val title: String = "",
        val assetKey: String? = null,
    ) : MediaSource {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is PhotoMedia) return false
            return imageBytes.contentEquals(other.imageBytes) &&
                imageUrl == other.imageUrl &&
                headers == other.headers &&
                mimeType == other.mimeType &&
                title == other.title &&
                assetKey == other.assetKey
        }

        override fun hashCode(): Int {
            var result = imageBytes?.contentHashCode() ?: 0
            result = 31 * result + (imageUrl?.hashCode() ?: 0)
            result = 31 * result + headers.hashCode()
            result = 31 * result + mimeType.hashCode()
            result = 31 * result + title.hashCode()
            result = 31 * result + (assetKey?.hashCode() ?: 0)
            return result
        }
    }
}
