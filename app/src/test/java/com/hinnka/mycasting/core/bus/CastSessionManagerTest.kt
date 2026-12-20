package com.hinnka.mycasting.core.bus

import com.hinnka.mycasting.core.model.AppSettings
import com.hinnka.mycasting.core.model.CastProtocol
import com.hinnka.mycasting.core.model.CastSession
import com.hinnka.mycasting.core.model.MediaSource
import com.hinnka.mycasting.core.model.PlaybackCommand
import com.hinnka.mycasting.core.model.PlaybackStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CastSessionManagerTest {

    private class FakeReceiver(override val protocol: CastProtocol) : ProtocolReceiver {
        override var isRunning: Boolean = true
        var disconnectCalls = 0
        val receivedCommands = mutableListOf<PlaybackCommand>()

        override suspend fun start(settings: AppSettings) {
            isRunning = true
        }

        override suspend fun stop() {
            isRunning = false
        }

        override suspend fun handleCommand(command: PlaybackCommand): Boolean {
            receivedCommands.add(command)
            return true
        }

        override suspend fun disconnectActiveClient() {
            disconnectCalls++
        }
    }

    @Test
    fun newSessionPreemptsOldSessionAndDisconnectsOldProtocol() = runTest {
        val manager = CastSessionManager(scope = TestScope(testScheduler))
        val dlna = FakeReceiver(CastProtocol.DLNA)
        val airplay = FakeReceiver(CastProtocol.AIRPLAY)
        manager.registerReceiver(dlna)
        manager.registerReceiver(airplay)

        val s1 = CastSession(
            sessionId = "s1",
            protocol = CastProtocol.DLNA,
            clientName = "Phone A",
            mediaSource = MediaSource.UrlMedia(url = "http://192.168.1.5/video.mp4"),
        )
        val s2 = CastSession(
            sessionId = "s2",
            protocol = CastProtocol.AIRPLAY,
            clientName = "iPhone B",
            mediaSource = MediaSource.RawStreamMedia(),
        )

        manager.startSession(s1)
        assertEquals("s1", manager.state.value.activeSession?.sessionId)

        manager.startSession(s2)
        advanceUntilIdle()

        assertEquals("s2", manager.state.value.activeSession?.sessionId)
        assertEquals(1, dlna.disconnectCalls)
        assertEquals(0, airplay.disconnectCalls)

        // Stale endSession from preempted s1 must NOT clear s2
        assertFalse(manager.endSession("s1"))
        assertEquals("s2", manager.state.value.activeSession?.sessionId)

        assertTrue(manager.endSession("s2"))
        assertNull(manager.state.value.activeSession)
    }

    @Test
    fun dispatchCommandRoutesToLocalHandlerAndActiveReceiver() = runTest {
        val manager = CastSessionManager(scope = TestScope(testScheduler))
        val dlna = FakeReceiver(CastProtocol.DLNA)
        manager.registerReceiver(dlna)

        val localCommands = mutableListOf<PlaybackCommand>()
        manager.setLocalCommandHandler { _, cmd ->
            localCommands.add(cmd)
            true
        }

        manager.startSession(
            CastSession(
                sessionId = "s1",
                protocol = CastProtocol.DLNA,
                clientName = "Android Phone",
                mediaSource = MediaSource.UrlMedia(url = "http://example.com/a.m3u8"),
            ),
        )

        assertTrue(manager.dispatchCommand(PlaybackCommand.Pause))
        advanceUntilIdle()

        assertEquals(listOf(PlaybackCommand.Pause), localCommands)
        assertEquals(listOf(PlaybackCommand.Pause), dlna.receivedCommands)

        manager.updatePlaybackState("s1") { it.copy(status = PlaybackStatus.PAUSED, positionMs = 12_000L) }
        assertEquals(PlaybackStatus.PAUSED, manager.state.value.activeSession?.playbackState?.status)
        assertEquals(12_000L, manager.state.value.activeSession?.playbackState?.positionMs)
    }

    @Test
    fun lifecycleNotificationsAreStrictlyFifoOrderedEvenUnderReentrantPreemption() = runTest {
        val manager = CastSessionManager(scope = TestScope(testScheduler))
        val transitions = mutableListOf<Pair<String?, String?>>()

        val s1 = CastSession("s1", CastProtocol.DLNA, "A", mediaSource = MediaSource.UrlMedia("http://a"))
        val s2 = CastSession("s2", CastProtocol.AIRPLAY, "B", mediaSource = MediaSource.RawStreamMedia())

        manager.addLifecycleListener { prev, curr ->
            transitions.add(prev?.sessionId to curr?.sessionId)
            // Simulate reentrant preemption triggered while processing s1 start
            if (curr?.sessionId == "s1") {
                manager.startSession(s2)
            }
        }

        manager.startSession(s1)
        assertEquals(listOf(null to "s1", "s1" to "s2"), transitions)
        assertEquals("s2", manager.state.value.activeSession?.sessionId)
    }
}
