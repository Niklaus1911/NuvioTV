package com.nuvio.tv.ui.screens.stream

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.nuvio.tv.core.debrid.DirectDebridStreamPreparer
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.streams.StreamBadgeFilter
import com.nuvio.tv.core.streams.StreamBadgeImport
import com.nuvio.tv.core.streams.StreamBadgePresentation
import com.nuvio.tv.core.streams.StreamBadgeRules
import com.nuvio.tv.core.streams.StreamBadgeSettings
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.StreamDebridCacheStatus
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StreamBadgeUpdatesTest {

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val store = ViewModelStore()
    private val rules = StreamBadgeRules(
        listOf(StreamBadgeImport("https://example.org/b.json", listOf(StreamBadgeFilter(id = "1", name = "HD", pattern = "1080p", imageURL = "https://example.org/hd.png"))))
    )
    private val badgeStore = mockk<StreamBadgeSettingsDataStore> { every { settings } returns flowOf(StreamBadgeSettings(rules = rules)) }

    @Before
    fun setUp() = Dispatchers.setMain(main)

    @After
    fun tearDown() {
        runBlocking { withContext(main) { store.clear() } }
        unmockkObject(StreamAutoPlaySelector)
        Dispatchers.resetMain()
        main.close()
    }

    @Test
    fun `a long list is badged in few steps and the first one is still five streams`() = runBlocking<Unit> {
        val answer = AddonStreams("Addon", null, List(503, ::stream))
        val vm = viewModel(StreamBadgePresentation(badgeStore), answer, searchEnds = false)
        val badgedCounts = Collections.synchronizedList(mutableListOf<Int>())
        val watcher = CoroutineScope(Dispatchers.Unconfined)
        watcher.launch { vm.uiState.collect { state -> badgedCounts += state.allStreams.count { it.badges.isNotEmpty() } } }

        val badged = withTimeout(20_000) { vm.uiState.first { s -> s.allStreams.isNotEmpty() && s.allStreams.all { it.badges.isNotEmpty() } } }
        watcher.cancel()

        assertEquals(StreamBadgePresentation(badgeStore).apply(listOf(answer), rules), badged.addonStreams)
        val steps = badgedCounts.filter { it > 0 }.distinct()
        assertEquals(5, steps.first())
        assertTrue("badge steps: $steps", steps.size <= 8)
    }

    @Test
    fun `badges published while an answer is being merged are kept`() = runBlocking<Unit> {
        val merging = CountDownLatch(1)
        lateinit var vm: StreamScreenViewModel
        val merged = CountDownLatch(1)
        mockkObject(StreamAutoPlaySelector)
        // Runs inside the merge of the last answer, after it has read the shown streams.
        every { StreamAutoPlaySelector.selectAutoPlayStream(any(), any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            merging.countDown()
            runBlocking { withTimeout(10_000) { vm.uiState.first { s -> s.allStreams.all { it.badges.isNotEmpty() } } } }
            merged.countDown()
            null
        }
        val answer = AddonStreams("Addon", null, List(5, ::stream))
        val search = CountDownLatch(1)
        vm = viewModel(badgesAfter(merging), answer, search)
        search.countDown()

        assertTrue(withContext(Dispatchers.IO) { merged.await(20, TimeUnit.SECONDS) })
        withContext(main) { } // the merge has written its result
        assertTrue(vm.uiState.value.allStreams.all { it.badges.isNotEmpty() })
        assertTrue(vm.uiState.value.filteredStreams.all { it.badges.isNotEmpty() })
    }

    @Test
    fun `a link prepared while badges are matched is kept`() = runBlocking<Unit> {
        val prepared = CountDownLatch(1)
        val torrents = List(5) { i ->
            stream(i).copy(url = null, infoHash = "hash$i", debridCacheStatus = StreamDebridCacheStatus("torbox", "TorBox", StreamDebridCacheState.CACHED))
        }
        val preparer = mockk<DirectDebridStreamPreparer> {
            every { replacePreparedStream(any(), any(), any()) } answers { callOriginal() }
            coEvery { prepare(any(), any(), any(), any(), any(), any()) } coAnswers {
                arg<(Stream, Stream) -> Unit>(5)(torrents[0], torrents[0].copy(url = "https://example.org/prepared"))
                prepared.countDown()
            }
        }
        val vm = viewModel(badgesAfter(prepared), AddonStreams("Addon", null, torrents), preparer = preparer, searchEnds = false)

        val badged = withTimeout(20_000) { vm.uiState.first { s -> s.allStreams.isNotEmpty() && s.allStreams.all { it.badges.isNotEmpty() } } }
        assertEquals("https://example.org/prepared", badged.allStreams.first().url)
    }

    @Test
    fun `badges are completed after returning from a chosen source`() = runBlocking<Unit> {
        val chosen = CountDownLatch(1)
        val vm = viewModel(badgesAfter(chosen), AddonStreams("Addon", null, List(5, ::stream)), autoPlayTimeoutSeconds = 0)
        val completed = StreamScreenViewModel::class.java.getDeclaredField("streamLoadCompleted").apply { isAccessible = true }
        withTimeout(20_000) { while (!completed.getBoolean(vm)) delay(5) }

        withContext(main) { vm.cancelStreamsLoad() } // what choosing a source does
        chosen.countDown()
        withContext(main) { vm.onEvent(StreamScreenEvent.OnResume) }

        withTimeout(20_000) { vm.uiState.first { s -> s.allStreams.all { it.badges.isNotEmpty() } } }
    }

    /** Matches real badges, but only once [event] has happened. */
    private fun badgesAfter(event: CountDownLatch): StreamBadgePresentation {
        val real = StreamBadgePresentation(badgeStore)
        val presentation = mockk<StreamBadgePresentation>()
        coEvery { presentation.hasActiveFilters() } returns true
        coEvery { presentation.apply(any()) } coAnswers {
            event.await(10, TimeUnit.SECONDS)
            real.apply(firstArg<List<AddonStreams>>(), rules)
        }
        return presentation
    }

    private fun stream(i: Int) = Stream(
        name = "1080p $i", title = null, description = null, url = "https://example.org/$i", ytId = null,
        infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null, addonName = "Addon", addonLogo = null
    )

    private suspend fun viewModel(
        presentation: StreamBadgePresentation,
        answer: AddonStreams,
        start: CountDownLatch = CountDownLatch(0),
        preparer: DirectDebridStreamPreparer = mockk(relaxed = true),
        searchEnds: Boolean = true,
        autoPlayTimeoutSeconds: Int = 10
    ): StreamScreenViewModel = withContext(main) {
        val streams = mockk<StreamRepository>(relaxed = true)
        every { streams.getStreamsFromAllAddons(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow {
            withContext(Dispatchers.IO) { start.await(10, TimeUnit.SECONDS) }
            emit(NetworkResult.Success(listOf(answer)))
            if (!searchEnds) awaitCancellation()
        }
        StreamScreenViewModel(
            context = mockk(relaxed = true),
            streamRepository = streams,
            addonRepository = mockk<AddonRepository>(relaxed = true) { every { getInstalledAddons() } returns flowOf(emptyList()) },
            pluginManager = mockk(relaxed = true) { every { pluginsEnabled } returns flowOf(false) },
            metaRepository = mockk(relaxed = true) { every { getCachedMeta(any(), any()) } returns null },
            playerSettingsDataStore = mockk<PlayerSettingsDataStore>(relaxed = true) {
                every { playerSettings } returns flowOf(PlayerSettings(streamReuseLastLinkEnabled = false, streamAutoPlayTimeoutSeconds = autoPlayTimeoutSeconds))
            },
            streamLinkCacheDataStore = mockk(relaxed = true),
            streamBadgePresentation = presentation,
            streamBadgeSettingsDataStore = badgeStore,
            bingeGroupCacheDataStore = mockk(relaxed = true),
            torrentSettings = mockk(relaxed = true),
            watchProgressRepository = mockk(relaxed = true),
            trackingScrobbleCoordinator = mockk(relaxed = true),
            directDebridResolver = mockk(relaxed = true),
            directDebridStreamPreparer = preparer,
            debridStreamPresentation = mockk(relaxed = true),
            youTubeStreamResolver = mockk(relaxed = true),
            externalPlaybackTracker = mockk(relaxed = true),
            rewatchConsentRepository = mockk(relaxed = true),
            subtitleRepository = mockk(relaxed = true),
            subtitleFileCache = mockk(relaxed = true),
            torrentService = mockk(relaxed = true),
            usenetSourceSettings = mockk(relaxed = true),
            serverStreams = mockk<ServerStreams> {
                every { isNativeRequest(any()) } returns false
                every { sources(any(), any(), any(), any(), any(), any()) } returns emptyList()
                every { preferredSourceNames(any(), any()) } returns emptySet()
            },
            serverPlayback = mockk(relaxed = true),
            party = mockk(relaxed = true),
            profileManager = mockk(relaxed = true),
            savedStateHandle = SavedStateHandle(
                mapOf(
                    "videoId" to "tt1234567:2:1", "contentType" to "series", "title" to "Show", "season" to "2", "episode" to "1",
                    "genres" to "Drama", "year" to "2023", "runtime" to "50", "contentId" to "tt1234567", "profileId" to "1"
                )
            )
        ).also { store.put("vm", it) }
    }
}
