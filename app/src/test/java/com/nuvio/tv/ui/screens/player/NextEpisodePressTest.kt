package com.nuvio.tv.ui.screens.player

import androidx.media3.exoplayer.ExoPlayer
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.party.PartyEvent
import com.nuvio.tv.core.party.PartyMedia
import com.nuvio.tv.core.party.PartyRepository
import com.nuvio.tv.core.party.PartyUiState
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
class NextEpisodePressTest {
    /** Episode and virtual time of every switch. */
    private val switches = mutableListOf<Pair<Int?, Long>>()
    private val state = MutableStateFlow(PlayerUiState())
    private val partyEvents = MutableSharedFlow<PartyEvent>(extraBufferCapacity = 1)
    private var nextVideo: Video? = null

    @Before
    fun setUp() {
        STATIC_FILES.forEach { mockkStatic(it) }
        offerNext(2)
    }

    @After
    fun tearDown() = STATIC_FILES.forEach { unmockkStatic(it) }

    @Test
    fun `a press switches as soon as the source is found`() = runTest {
        val controller = controller()

        controller.press()
        advanceTimeBy(SEARCH_MS + 1)

        assertEquals(listOf(2 to SEARCH_MS), switches)
    }

    @Test
    fun `autoplay still counts down for three seconds, also when the button is pressed meanwhile`() = runTest {
        val controller = controller()

        controller.playNextEpisode()
        controller.press()
        for (expected in 3 downTo 1) {
            advanceTimeBy(if (expected == 3) SEARCH_MS + 1 else 1_000)
            assertEquals(expected, (state.value.postPlayMode as PostPlayMode.AutoPlay).countdownSec)
            controller.press()
        }
        advanceTimeBy(10_000)

        assertEquals(listOf(2 to SEARCH_MS + 3_000), switches)
    }

    @Test
    fun `repeated presses during the search and after the switch play one episode once`() = runTest {
        val controller = controller()

        repeat(39) {
            controller.press()
            advanceTimeBy(100)
        }
        assertEquals(listOf(2 to SEARCH_MS), switches)

        // Four seconds after the first press the button is meant for the following episode.
        advanceTimeBy(101)
        controller.press()
        advanceTimeBy(SEARCH_MS + 1)
        assertEquals(listOf(2, 3), switches.map { it.first })
    }

    @Test
    fun `back during the search cancels and the button works again`() = runTest {
        val controller = controller()

        controller.press()
        advanceTimeBy(SEARCH_MS / 2)
        controller.onEvent(PlayerEvent.OnDismissNextEpisodeCard, showPlaybackControls = false)
        advanceTimeBy(10_000)
        assertEquals(emptyList<Any>(), switches)
        assertNull(state.value.postPlayMode)

        controller.press()
        advanceTimeBy(SEARCH_MS + 1)
        assertEquals(listOf(2), switches.map { it.first })
    }

    @Test
    fun `continue on the still watching prompt does not count down`() = runTest {
        val controller = controller()

        controller.onStillWatchingContinue()
        advanceTimeBy(SEARCH_MS + 1)

        assertEquals(listOf(2 to SEARCH_MS), switches)
    }

    @Test
    fun `following the watch party keeps the countdown`() = runTest {
        val controller = controller()
        controller.bindParty()
        runCurrent()

        partyEvents.tryEmit(
            PartyEvent.MediaChanged(PartyMedia(type = "series", metaId = "show", metaType = "series", season = 1, episode = 2))
        )
        advanceTimeBy(10_000)

        assertEquals(listOf(2 to SEARCH_MS + 3_000), switches)
    }

    @Test
    fun `the episode being left is saved before it is stopped and replaced`() = runTest {
        val steps = mutableListOf<String>()
        val searchDone = CompletableDeferred<Unit>()
        val scope = CoroutineScope(MainImmediateLike(StandardTestDispatcher(testScheduler)) + Job())
        val controller = controller(stubSwitch = false, scope = scope, search = { searchDone.await() })
        val player = mockk<ExoPlayer>(relaxed = true)
        every { controller._exoPlayer } returns player
        every { controller.flushPlaybackSnapshotForSwitchOrExit() } answers {
            scope.launch { steps += "save" }
        }
        every { controller.currentVideoId = any() } answers { steps += "replace" }
        every { player.stop() } answers {
            steps += "stop"
            throw CancellationException("the rest of the switch is not under test")
        }

        controller.press()
        searchDone.complete(Unit)
        runCurrent()
        scope.cancel()

        assertEquals(listOf("save", "stop"), steps)
    }

    private fun PlayerRuntimeController.press() =
        onEvent(PlayerEvent.OnPlayNextEpisode, showPlaybackControls = false)

    private fun offerNext(episode: Int) {
        nextVideo = Video(
            id = "show:1:$episode", title = "", released = null, thumbnail = null,
            season = 1, episode = episode, overview = null
        )
        state.value = state.value.copy(
            nextEpisode = NextEpisodeInfo(
                videoId = "show:1:$episode", season = 1, episode = episode, title = "", thumbnail = null,
                overview = null, released = null, hasAired = true, unairedMessage = null
            )
        )
    }

    private fun TestScope.controller(
        stubSwitch: Boolean = true,
        scope: CoroutineScope = backgroundScope,
        search: suspend () -> Unit = { delay(SEARCH_MS) }
    ): PlayerRuntimeController {
        val stream = Stream(
            name = "Source", title = null, description = null, url = "http://video/1.mkv", ytId = null,
            infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
            addonName = "Addon", addonLogo = null
        )
        val settings = PlayerSettings(
            streamAutoPlayMode = StreamAutoPlayMode.FIRST_STREAM,
            streamAutoPlayPreferBingeGroupForNextEpisode = false
        )
        val streams = mockk<StreamRepository>(relaxed = true)
        every {
            streams.getStreamsFromAllAddons(any(), any(), any(), any(), any(), any(), any(), any(), any())
        } returns flow {
            search()
            emit(NetworkResult.Success(listOf(AddonStreams("Addon", null, listOf(stream)))))
        }
        val settingsStore = mockk<PlayerSettingsDataStore>()
        every { settingsStore.playerSettings } returns flowOf(settings)
        val servers = mockk<ServerStreams>()
        every { servers.preferredSourceNames(any(), any()) } returns emptySet()
        val party = mockk<PartyRepository>()
        every { party.state } returns MutableStateFlow(PartyUiState())
        every { party.playback } returns MutableStateFlow(null)
        every { party.events } returns partyEvents

        val controller = mockk<PlayerRuntimeController>(relaxed = true)
        every { controller.scope } returns scope
        every { controller._uiState } returns state
        every { controller.contentType } returns "series"
        every { controller.contentId } returns "show"
        every { controller.currentSeason } returns 1
        every { controller.currentEpisode } returns 1
        every { controller.currentAddonName } returns null
        every { controller.currentFilename } returns null
        every { controller.currentStreamBingeGroup } returns null
        every { controller.partyRateNudge } returns null
        every { controller.hasObservedPlayerSettings } returns true
        every { controller.currentPlayerSettingsForReport } returns settings
        every { controller.playerSettingsDataStore } returns settingsStore
        every { controller.streamRepository } returns streams
        every { controller.serverStreams } returns servers
        every { controller.party } returns party
        every { controller.nextEpisodeVideo } answers { nextVideo }
        var searchJob: Job? = null
        every { controller.nextEpisodeAutoPlayJob } answers { searchJob }
        every { controller.nextEpisodeAutoPlayJob = any() } answers { searchJob = firstArg() }
        var repeatJob: Job? = null
        every { controller.nextEpisodeRepeatPressJob } answers { repeatJob }
        every { controller.nextEpisodeRepeatPressJob = any() } answers { repeatJob = firstArg() }

        coEvery { controller.streamAddonsFor(any()) } returns emptyList()
        coEvery { controller.streamSourceOrder(any()) } returns emptyList()
        coEvery { controller.resolveDirectDebridStreamIfNeeded(any(), any(), any()) } returns stream
        if (stubSwitch) {
            every { controller.switchToEpisodeStream(any(), any(), any(), any(), any(), any()) } answers {
                val played = arg<Video>(2).episode
                switches += played to testScheduler.currentTime
                offerNext(played!! + 1)
            }
        }
        return controller
    }

    /** Runs in place when already on its thread, the way Dispatchers.Main.immediate does. */
    private class MainImmediateLike(private val main: CoroutineDispatcher) : CoroutineDispatcher() {
        override fun isDispatchNeeded(context: CoroutineContext) = false
        override fun dispatch(context: CoroutineContext, block: Runnable) = main.dispatch(context, block)
    }

    private companion object {
        const val SEARCH_MS = 1_000L
        val STATIC_FILES = listOf("Streams", "Server", "PlaybackEvents")
            .map { "com.nuvio.tv.ui.screens.player.PlayerRuntimeController${it}Kt" }
    }
}
