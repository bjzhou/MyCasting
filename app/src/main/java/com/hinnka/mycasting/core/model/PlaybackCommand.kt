package com.hinnka.mycasting.core.model

sealed interface PlaybackCommand {
    data object Play : PlaybackCommand
    data object Pause : PlaybackCommand
    data object Stop : PlaybackCommand
    data class SeekTo(val positionMs: Long) : PlaybackCommand
    data class SetVolume(val volume: Float) : PlaybackCommand
    data class SetMute(val muted: Boolean) : PlaybackCommand
    data class SetPlaybackSpeed(val speed: Float) : PlaybackCommand
    data object RequestKeyFrame : PlaybackCommand
}
