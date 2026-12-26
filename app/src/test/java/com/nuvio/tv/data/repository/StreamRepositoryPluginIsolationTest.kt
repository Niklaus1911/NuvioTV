package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.debrid.DebridStreamPresentation
import com.nuvio.tv.core.debrid.LocalDebridAvailabilityService
import com.nuvio.tv.core.debrid.LocalDebridService
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.player.StreamAutoPlaySelector
import com.nuvio.tv.core.plugin.PluginManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.streams.*
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.usenet.BuiltInUsenetService
import com.nuvio.tv.core.usenet.BuiltInUsenetResult
import com.nuvio.tv.core.usenet.UsenetProvider
import com.nuvio.tv.core.usenet.UsenetIndexer
import com.nuvio.tv.core.usenet.UsenetSourceConfiguration
import com.nuvio.tv.core.usenet.UsenetSourceSettings
import com.nuvio.tv.core.usenet.NewznabProtocol
import com.nuvio.tv.core.usenet.UsenetRelease
import com.nuvio.tv.data.mediaserver.ServerStreamSource
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamAutoPlaySource
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.api.TorboxApi
import com.nuvio.tv.data.remote.dto.StreamDto
import com.nuvio.tv.data.remote.dto.StreamResponseDto
import com.nuvio.tv.data.remote.dto.TorboxCachedItemDto
import com.nuvio.tv.data.remote.dto.TorboxCheckCachedRequestDto
import com.nuvio.tv.data.remote.dto.TorboxEnvelopeDto
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.LocalScraperResult
import com.nuvio.tv.domain.model.pluginBingeGroup
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.RepositoryType
import com.nuvio.tv.domain.model.ScraperInfo
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.repository.AddonRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class StreamRepositoryPluginIsolationTest {
    @Test
    fun `addon results arrive while plugin TMDB lookup is pending`() = runBlocking {
        val harness = newHarness(listOf(compatibleScraper()))
        val tmdbResult = CompletableDeferred<String?>()
        coEvery { harness.tmdbService.ensureTmdbId("tt1341338", "movie") } coAnswers {
            tmdbResult.await()
        }

        val result = withTimeout(1_000) {
            harness.repository.getStreamsFromAllAddons(
                type = "movie",
                videoId = "tt1341338",
                season = null,
                episode = null
            ).first { it is NetworkResult.Success }
        }

        val groups = (result as NetworkResult.Success).data
        assertEquals(listOf("Fast Addon"), groups.map { it.addonName })
        assertEquals(1, groups.single().streams.size)
        assertTrue(tmdbResult.isActive)
        coVerify(exactly = 1) { harness.api.getStreams(any()) }
        tmdbResult.complete(null)
        Unit
    }

    @Test
    fun `TMDB lookup is skipped when no compatible plugin is enabled`() = runTest {
        val harness = newHarness(emptyList())

        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null
        ).toList()

        assertTrue(results.last() is NetworkResult.Success)
        coVerify(exactly = 0) { harness.tmdbService.ensureTmdbId(any(), any()) }
        coVerify(exactly = 1) { harness.api.getStreams(any()) }
    }

    /**
     * The stream path must read addon display info from the installed [Addon] it was given, not
     * refetch the manifest. fetchAddon is deliberately left stubbed on the harness so this asserts
     * the call is available and still not made, rather than merely un-stubbed.
     */
    @Test
    fun `stream lookup issues no manifest request`() = runTest {
        val harness = newHarness(emptyList())

        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null
        ).toList()

        val success = results.last() as NetworkResult.Success
        assertEquals(listOf("Fast Addon"), success.data.map { it.addonName })
        // Pins the URL too: the regression is not merely "one call happened", it is that the
        // stream request is the only request, built from the addon's own baseUrl.
        coVerify(exactly = 1) { harness.api.getStreams("https://addon.example/stream/movie/tt1341338.json") }
        coVerify(exactly = 0) { harness.addonRepository.fetchAddon(any()) }
    }

    @Test
    fun `streams carry the installed addon name and logo`() = runTest {
        val harness = newHarness(emptyList())

        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null
        ).toList()

        val success = results.last() as NetworkResult.Success
        val groups = success.data
        assertEquals(listOf("Fast Addon"), groups.map { it.addonName })
        assertEquals(listOf(ADDON_LOGO), groups.map { it.addonLogo })
        assertTrue(groups.single().streams.all { it.addonName == "Fast Addon" })
        assertTrue(groups.single().streams.all { it.addonLogo == ADDON_LOGO })
        coVerify(exactly = 0) { harness.addonRepository.fetchAddon(any()) }
    }

    @Test fun `built in and server sources complete without addons and replace sorted incremental results`() = runTest {
        val source = MutableStateFlow(UsenetSourceConfiguration(enabled = true,
            providers = listOf(UsenetProvider(name = "News", host = "news.test")),
            indexers = listOf(UsenetIndexer(name = "Indexer", apiUrl = "https://indexer.test/api"))))
        fun stream(title: String, addonName: String) = Stream(name = title, title = title, description = null,
            url = null, ytId = null, infoHash = null, fileIdx = null, externalUrl = null, behaviorHints = null,
            addonName = addonName, addonLogo = null, nzbUrl = "https://indexer.test/$title",
            servers = listOf("nntps://news.test:563/20"))
        val low = stream("720p", "Other Indexer")
        val high = stream("2160p", "Indexer")
        var searches = 0
        val results = flow {
            searches++
            emit(BuiltInUsenetResult(groups = listOf(AddonStreams(low.addonName, null, listOf(low)))))
            emit(BuiltInUsenetResult(groups = listOf(AddonStreams(high.addonName, null, listOf(high)))))
        }
        val serverStream = low.copy(addonName = "Server", url = "https://server.test/video", nzbUrl = null)
        val serverSource = ServerStreamSource("Server", preferred = false) {
            kotlinx.coroutines.yield()
            listOf(serverStream)
        }
        val harness = newHarness(emptyList(), source, results, emptyList(), listOf(serverSource))
        suspend fun load() = harness.repository.getStreamsFromAllAddons("movie", "tt123", null, null).toList()
        val last = (load().last() as NetworkResult.Success).data
        assertEquals(setOf(high.addonName, "Server"), last.map { it.addonName }.toSet())
        assertEquals(listOf(high), last.single { it.addonName == high.addonName }.streams)
        assertEquals(listOf(serverStream), last.single { it.addonName == "Server" }.streams)
        load()
        assertEquals(1, searches)
        source.value = source.value.copy(addonNameFormat = "nuvio usenet")
        load()
        assertEquals(2, searches)
        coVerify(exactly = 0) { harness.api.getStreams(any()) }
    }

    @Test fun `failing built in search does not cancel addon results`() = runTest {
        val source = MutableStateFlow(UsenetSourceConfiguration(enabled = true,
            providers = listOf(UsenetProvider(name = "News", host = "news.test")),
            indexers = listOf(UsenetIndexer(name = "Indexer", apiUrl = "https://indexer.test/api"))))
        val harness = newHarness(emptyList(), source, flow { throw IllegalStateException("secret-api-key") })
        val success = harness.repository.getStreamsFromAllAddons("movie", "tt123", null, null).toList()
            .last() as NetworkResult.Success
        assertEquals(listOf("Fast Addon"), success.data.map { it.addonName })
    }

    @Test fun `changing native ranking preserves addon NZB and media server stream order`() = runTest {
        val custom = StreamRankingProfile(preferredLanguages = listOf("nl"), topPerBucket = 0,
            sort = listOf(StreamRankingSort(StreamRankingKey.LANGUAGE)), rules = listOf(
                StreamRankingRule("Native results only", action = StreamRankingAction.REQUIRE,
                    conditions = listOf(StreamRankingCondition(StreamRankingField.TITLE, StreamRankingOperator.CONTAINS, "Native")))))
        val source = MutableStateFlow(UsenetSourceConfiguration(enabled = true,
            providers = listOf(UsenetProvider(name = "News", host = "news.test")),
            indexers = listOf(UsenetIndexer(name = "Indexer", apiUrl = "https://indexer.test/api")),
            ranking = StreamRankingSettings(StreamRankingPreset.CUSTOM, custom)))
        val high = UsenetRelease("Native.2160p.BluRay.REMUX.English-FraMeSToR", "https://indexer.test/high")
        val low = UsenetRelease("Native.1080p.WEB-DL.Dutch-Other", "https://indexer.test/low")
        fun serverStream(title: String) = Stream(name = title, title = title, description = null,
            url = "https://server.test/$title", ytId = null, infoHash = null, fileIdx = null, externalUrl = null,
            behaviorHints = null, addonName = "Server", addonLogo = null)
        val serverStreams = listOf(serverStream("720p"), serverStream("2160p"))
        val nativeResults = flow {
            val streams = NewznabProtocol.arrange(listOf(high, low), source.value).mapIndexed { rank, release ->
                serverStream(release.title).copy(addonName = BuiltInUsenetService.GROUP_NAME, url = null,
                    nzbUrl = release.nzbUrl, builtInUsenetRank = rank)
            }
            emit(BuiltInUsenetResult(groups = listOf(AddonStreams(BuiltInUsenetService.GROUP_NAME, null, streams))))
        }
        val harness = newHarness(emptyList(), source, nativeResults,
            serverSources = listOf(ServerStreamSource("Server", preferred = false) { serverStreams }))
        // Even addon-provided NZBs stay in the addon's order; only the native source is ranked.
        coEvery { harness.api.getStreams(any()) } returns Response.success(StreamResponseDto(streams = listOf(
            StreamDto(name = "Addon 720p", nzbUrl = "https://addon.test/low"),
            StreamDto(name = "Addon 2160p", nzbUrl = "https://addon.test/high"))))
        suspend fun load() = (harness.repository.getStreamsFromAllAddons("movie", "tt123", null, null)
            .toList().last() as NetworkResult.Success).data
        val before = load()
        assertEquals(listOf(low.title, high.title), before.single { it.addonName == BuiltInUsenetService.GROUP_NAME }.streams.map { it.title })
        source.value = source.value.copy(ranking = StreamRankingSettings(StreamRankingPreset.BEST_QUALITY))
        val after = load()
        assertEquals(listOf(high.title, low.title), after.single { it.addonName == BuiltInUsenetService.GROUP_NAME }.streams.map { it.title })
        for (groups in listOf(before, after)) {
            assertEquals(serverStreams, groups.single { it.addonName == "Server" }.streams)
            assertEquals(listOf("Addon 720p", "Addon 2160p"), groups.single { it.addonName == "Fast Addon" }.streams.map { it.name })
        }
        assertEquals(before.single { it.addonName == "Fast Addon" }, after.single { it.addonName == "Fast Addon" })
    }

    @Test
    fun `plugin continuation does not query addons`() = runTest {
        val scraper = compatibleScraper()
        val harness = newHarness(listOf(scraper))
        coEvery { harness.tmdbService.ensureTmdbId("tt1341338", "movie") } returns "123"
        every {
            harness.pluginManager.executeScrapersStreaming(
                "123",
                "movie",
                null,
                null,
                "local-plugin-plugin",
                true
            )
        } returns flowOf(
            scraper to listOf(
                LocalScraperResult(
                    title = "Episode",
                    url = "https://stream.example/ep.m3u8"
                )
            )
        )

        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null,
            priorityBingeGroup = "local-plugin-plugin",
            preferredPluginOnly = true,
            continuePluginOnly = true
        ).toList()

        val groups = (results.last() as NetworkResult.Success).data
        assertEquals(listOf("Plugin"), groups.map { it.addonName })
        coVerify(exactly = 0) { harness.api.getStreams(any()) }
    }

    @Test
    fun `a binge group priority alone reuses the finished search`() = runTest {
        val harness = newHarness(emptyList())

        harness.repository.getStreamsFromAllAddons(
            type = "movie", videoId = "tt1341338", season = null, episode = null
        ).toList()
        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null,
            priorityBingeGroup = "addon-release-group"
        ).toList()

        val groups = (results.last() as NetworkResult.Success).data
        assertEquals(listOf("Fast Addon"), groups.map { it.addonName })
        coVerify(exactly = 1) { harness.api.getStreams(any()) }
    }

    @Test
    fun `a full search does not reuse a plugin continuation`() = runTest {
        val scraper = compatibleScraper()
        val harness = newHarness(listOf(scraper))
        coEvery { harness.tmdbService.ensureTmdbId("tt1341338", "movie") } returns "123"
        every {
            harness.pluginManager.executeScrapersStreaming("123", "movie", null, null, "local-plugin-plugin", any())
        } returns flowOf(
            scraper to listOf(
                LocalScraperResult(
                    title = "Episode",
                    url = "https://stream.example/ep.m3u8"
                )
            )
        )

        harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null,
            priorityBingeGroup = "local-plugin-plugin",
            preferredPluginOnly = true,
            continuePluginOnly = true
        ).toList()
        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie",
            videoId = "tt1341338",
            season = null,
            episode = null,
            priorityBingeGroup = "local-plugin-plugin"
        ).toList()

        val groups = (results.last() as NetworkResult.Success).data
        assertEquals(setOf("Fast Addon", "Plugin"), groups.map { it.addonName }.toSet())
        coVerify(exactly = 1) { harness.api.getStreams(any()) }
    }

    @Test
    fun `repository grouping preserves each plugin provider name`() = runTest {
        assertPluginProviderNames(groupByRepository = true)
    }

    @Test
    fun `ungrouped plugins retain their existing group names`() = runTest {
        assertPluginProviderNames(groupByRepository = false)
    }

    private suspend fun assertPluginProviderNames(groupByRepository: Boolean) {
        val scrapers = listOf(
            compatibleScraper().copy(id = "first", name = "First provider", logo = ADDON_LOGO),
            compatibleScraper().copy(id = "second", name = "Second provider")
        )
        val harness = newHarness(scrapers)
        every { harness.pluginManager.groupStreamsByRepository } returns flowOf(groupByRepository)
        every { harness.pluginManager.repositories } returns flowOf(
            listOf(PluginRepository(id = "repo", name = "Repository", url = "https://repo.example"))
        )
        coEvery { harness.tmdbService.ensureTmdbId("tt1341338", "movie") } returns "123"
        every {
            harness.pluginManager.executeScrapersStreaming("123", "movie", null, null, null, false)
        } returns
            flowOf(*scrapers.map { scraper ->
                scraper to listOf(LocalScraperResult(
                    title = "Shared title",
                    url = "https://stream.example/${scraper.id}.m3u8"
                ))
            }.toTypedArray())

        val results = harness.repository.getStreamsFromAllAddons(
            type = "movie", videoId = "tt1341338", season = null, episode = null
        ).toList()
        val groups = (results.last() as NetworkResult.Success).data
        val pluginGroups = groups.filter { it.addonName != "Fast Addon" }
        assertEquals(
            if (groupByRepository) listOf("Repository") else scrapers.map { it.name },
            pluginGroups.map { it.addonName }
        )
        val streams = pluginGroups.flatMap { it.streams }
        assertEquals(scrapers.map { it.name }, streams.map { it.pluginSourceName })
        assertEquals(listOf(ADDON_LOGO, null), streams.map { it.addonLogo })
        assertEquals(scrapers.map { pluginBingeGroup(scraperId = it.id, url = "https://stream.example/" + it.id + ".m3u8", title = "Shared title") }, streams.map { it.behaviorHints?.bingeGroup })
        assertEquals(listOf("Shared title", "Shared title"), streams.map { it.title })
        assertTrue(streams.all { stream ->
            stream.addonName == if (groupByRepository) "Repository" else stream.pluginSourceName
        })
        assertTrue(groups.single { it.addonName == "Fast Addon" }.streams.all { it.pluginSourceName == null })
    }

    @Test
    fun `debrid checks share four slots and results keep their arrival order`() = runBlocking {
        val names = (1..6).map { "P$it" }
        val harness = pluginHarness(names.map { it to listOf(torrent(it)) })
        val running = AtomicInteger()
        val peak = AtomicInteger()
        val fourRunning = CompletableDeferred<Unit>()
        val finished = MutableStateFlow(emptySet<String>())
        coEvery { harness.availability.annotateCachedAvailability(any(), any()) } coAnswers {
            val name = firstArg<List<AddonStreams>>().single().addonName
            val now = running.incrementAndGet()
            peak.updateAndGet { maxOf(it, now) }
            if (now == 4) fourRunning.complete(Unit)
            fourRunning.await()
            // The first check ends last. The others leave time for a fifth one to start.
            if (name == "P1") finished.first { it.size == 5 } else delay(50)
            running.decrementAndGet()
            finished.update { it + name }
            firstArg()
        }

        val results = withTimeout(5_000) { harness.search().toList() }

        assertEquals(4, peak.get())
        assertEquals(names, harness.presented.map { it.addonName })
        assertEquals(names, (results.last() as NetworkResult.Success).data.map { it.addonName })
    }

    @Test
    fun `answers with the same group name merge in arrival order`() = runBlocking {
        val harness = pluginHarness(
            listOf("First" to listOf(torrent("Shared"), torrent("A")), "Second" to listOf(torrent("Shared"), torrent("B"))),
            groupByRepository = true
        )
        harness.delayCheck { group -> group.streams.first().pluginSourceName == "First" }

        val results = withTimeout(5_000) { harness.search().toList() }

        val streams = (results.last() as NetworkResult.Success).data.single().streams
        assertEquals(
            listOf("Second" to "Shared", "First" to "A", "Second" to "B"),
            streams.map { it.pluginSourceName to it.title }
        )
    }

    @Test
    fun `instant regex autoplay waits for a torrent that arrived first`() = runBlocking {
        val harness = pluginHarness(listOf(
            "Torrents" to listOf(torrent("Movie 2160p")),
            "Direct" to listOf(LocalScraperResult(title = "Movie 720p", url = "https://stream.example/video.m3u8"))
        ))
        harness.delayCheck { it.addonName == "Torrents" }

        // The stream screen gives up on instant autoplay when the first result has no match.
        val first = withTimeout(5_000) { harness.search().first { it is NetworkResult.Success } }

        val picked = StreamAutoPlaySelector.selectAutoPlayStream(
            streams = (first as NetworkResult.Success).data.flatMap { it.streams },
            mode = StreamAutoPlayMode.REGEX_MATCH,
            regexPattern = "2160p",
            source = StreamAutoPlaySource.ALL_SOURCES,
            installedAddonNames = emptySet(),
            selectedAddons = emptySet(),
            selectedPlugins = emptySet()
        )
        assertEquals("Movie 2160p", picked?.title)
    }

    @Test
    fun `torrents are shown unchecked and in order without a debrid service`() = runBlocking {
        val settings = mockk<DebridSettingsDataStore> { every { settings } returns flowOf(DebridSettings()) }
        val names = listOf("P1", "P2", "P3")
        val harness = pluginHarness(
            names.map { it to listOf(torrent(it)) },
            availability = LocalDebridAvailabilityService(settings, LocalDebridService(mockk(), mockk()))
        )

        withTimeout(5_000) { harness.search().toList() }

        assertEquals(names, harness.presented.map { it.addonName })
        assertTrue(harness.presented.all { group -> group.streams.all { it.debridCacheStatus == null } })
    }

    @Test
    fun `pausing plugins keeps a plugin result whose debrid check is running`() = runBlocking {
        val scraper = compatibleScraper()
        val harness = newHarness(listOf(scraper), addons = emptyList())
        coEvery { harness.tmdbService.ensureTmdbId("tt1341338", "movie") } returns "123"
        val searchPaused = CompletableDeferred<Unit>()
        every {
            harness.pluginManager.executeScrapersStreaming("123", "movie", null, null, null, false)
        } returns flow {
            emit(scraper to listOf(LocalScraperResult(title = "Torrent", url = "", infoHash = "a".repeat(40))))
            try {
                awaitCancellation()
            } finally {
                searchPaused.complete(Unit)
            }
        }
        coEvery { harness.availability.annotateCachedAvailability(any(), any()) } coAnswers {
            harness.repository.setLocalPluginSearchPaused(true)
            searchPaused.await()
            firstArg()
        }

        val result = withTimeout(5_000) { harness.search().first { it is NetworkResult.Success } }

        assertEquals(listOf("Plugin"), (result as NetworkResult.Success).data.map { it.addonName })
    }

    @Test
    fun `a debrid check that throws ends the search after the results before it`() = runBlocking {
        val harness = pluginHarness(listOf("P1", "P2", "P3").map { it to listOf(torrent(it)) })
        harness.delayCheck { it.addonName == "P1" }
        coEvery {
            harness.availability.annotateCachedAvailability(match { it.single().addonName == "P2" }, any())
        } throws IllegalStateException("boom")

        val results = withTimeout(5_000) { harness.search().toList() }

        assertEquals(listOf("P1"), harness.presented.map { it.addonName })
        assertEquals(listOf("P1"), (results.last() as NetworkResult.Success).data.map { it.addonName })
    }

    @Test
    fun `replacing a search cancels its running debrid checks`() = runBlocking {
        val names = listOf("P1", "P2")
        val harness = pluginHarness(names.map { it to listOf(torrent(it)) })
        val running = MutableStateFlow(0)
        coEvery { harness.availability.annotateCachedAvailability(any(), any()) } coAnswers {
            running.update { it + 1 }
            try {
                awaitCancellation()
            } finally {
                running.update { it - 1 }
            }
        }

        withTimeout(5_000) {
            val first = launch { harness.search().collect {} }
            running.first { it == 2 }
            coEvery { harness.availability.annotateCachedAvailability(any(), any()) } coAnswers { firstArg() }
            val last = harness.search(forceRefresh = true).toList().last() as NetworkResult.Success
            assertEquals(names, last.data.map { it.addonName })
            running.first { it == 0 }
            first.join()
        }
    }

    @Test
    fun `alias look-ups of a later answer wait until the earlier answer is done`() = runBlocking {
        val names = listOf("P1", "P2", "P3")
        val batches = MutableStateFlow(0)
        val lookUps = CopyOnWriteArrayList<String>()
        val running = AtomicInteger()
        val peaks = ConcurrentHashMap<String, Int>()
        val harness = pluginHarness(names.map { it to aliased(it, 6) }, availability = aliasTorbox(names,
            onBatch = { batches.update { it + 1 } },
            onLookUp = { name ->
                lookUps += name
                peaks.merge(name, running.incrementAndGet()) { a, b -> maxOf(a, b) }
                // The other sources have their batch answer, so they are ready for their look-ups.
                batches.first { it == names.size }
                delay(50)
                running.decrementAndGet()
                lookUps += name
            }
        ))

        withTimeout(5_000) { harness.search().toList() }

        assertEquals(names.flatMap { name -> List(12) { name } }, lookUps)
        // From the second source on, one of the five connections stays free to resolve a picked stream.
        assertEquals(mapOf("P1" to 5, "P2" to 4, "P3" to 4), peaks)
        assertEquals(names, harness.presented.map { it.addonName })
        assertTrue(harness.presented.all { group ->
            group.streams.all { it.debridCacheStatus?.state == StreamDebridCacheState.CACHED }
        })
    }

    @Test
    fun `alias look-ups go on after those of the earlier answer failed`() = runBlocking {
        val names = listOf("P1", "P2")
        val harness = pluginHarness(names.map { it to aliased(it) }, availability = aliasTorbox(names,
            onLookUp = { name -> if (name == "P1") throw IOException("boom") }
        ))

        withTimeout(5_000) { harness.search().toList() }

        assertEquals(
            listOf("P1" to StreamDebridCacheState.NOT_CACHED, "P2" to StreamDebridCacheState.CACHED),
            harness.presented.map { it.addonName to it.streams.map { s -> s.debridCacheStatus?.state }.distinct().single() }
        )
    }

    @Test
    fun `replacing a search cancels alias look-ups that run or wait`() = runBlocking {
        val names = listOf("P1", "P2")
        val batches = MutableStateFlow(0)
        val running = MutableStateFlow(0)
        val hang = MutableStateFlow(true)
        val lookUps = CopyOnWriteArrayList<String>()
        val harness = pluginHarness(names.map { it to aliased(it) }, availability = aliasTorbox(names,
            onBatch = { batches.update { it + 1 } },
            onLookUp = { name ->
                lookUps += name
                running.update { it + 1 }
                try {
                    if (hang.value) awaitCancellation()
                } finally {
                    running.update { it - 1 }
                }
            }
        ))

        withTimeout(5_000) {
            val first = launch { harness.search().collect {} }
            running.first { it == 2 }
            batches.first { it == 2 }
            hang.value = false
            val last = harness.search(forceRefresh = true).toList().last() as NetworkResult.Success
            assertEquals(names, last.data.map { it.addonName })
            running.first { it == 0 }
            first.join()
        }
        assertEquals(listOf("P1", "P1", "P1", "P1", "P2", "P2"), lookUps)
    }

    private fun aliased(name: String, count: Int = 2) = List(count) { torrent("$name $it") }

    /** Answers every batch with a hash nobody asked for, so each torrent is looked up on its own. */
    private fun aliasTorbox(
        names: List<String>,
        onBatch: suspend () -> Unit = {},
        onLookUp: suspend (String) -> Unit
    ): LocalDebridAvailabilityService {
        val sources = names.flatMap { name -> aliased(name, 6).map { it.infoHash to name } }.toMap()
        val settings = mockk<DebridSettingsDataStore> {
            every { settings } returns flowOf(DebridSettings(enabled = true, torboxApiKey = "key"))
        }
        val torbox = mockk<TorboxApi>()
        coEvery { torbox.checkCached(any(), any(), any()) } coAnswers {
            val hashes = thirdArg<TorboxCheckCachedRequestDto>().hashes
            if (hashes.size > 1) onBatch() else onLookUp(sources.getValue(hashes.single()))
            Response.success(TorboxEnvelopeDto(success = true, data = mapOf("f".repeat(40) to TorboxCachedItemDto())))
        }
        return LocalDebridAvailabilityService(settings, LocalDebridService(torbox, mockk()))
    }

    private fun Harness.search(forceRefresh: Boolean = false) = repository.getStreamsFromAllAddons(
        type = "movie", videoId = "tt1341338", season = null, episode = null, forceRefresh = forceRefresh
    )

    /** Makes the matching check outlast every other one. */
    private fun Harness.delayCheck(matches: (AddonStreams) -> Boolean) {
        coEvery { availability.annotateCachedAvailability(match { matches(it.single()) }, any()) } coAnswers {
            delay(150)
            firstArg()
        }
    }

    private fun torrent(title: String) =
        LocalScraperResult(title = title, url = "", infoHash = "%040x".format(title.hashCode()))

    /** One plugin per entry: unlike addons, their results arrive in a fixed order. */
    private fun pluginHarness(
        results: List<Pair<String, List<LocalScraperResult>>>,
        groupByRepository: Boolean = false,
        availability: LocalDebridAvailabilityService? = null
    ): Harness {
        val scrapers = results.map { (name, _) -> compatibleScraper().copy(id = name, name = name) }
        val harness = newHarness(scrapers, addons = emptyList(), debridAvailability = availability)
        every { harness.pluginManager.groupStreamsByRepository } returns flowOf(groupByRepository)
        every { harness.pluginManager.repositories } returns flowOf(
            listOf(PluginRepository(id = "repo", name = "Repository", url = "https://repo.example"))
        )
        coEvery { harness.tmdbService.ensureTmdbId("tt1341338", "movie") } returns "123"
        every {
            harness.pluginManager.executeScrapersStreaming("123", "movie", null, null, null, false)
        } returns flowOf(*scrapers.zip(results) { scraper, (_, streams) -> scraper to streams }.toTypedArray())
        return harness
    }

    private fun newHarness(enabledScrapers: List<ScraperInfo>,
        sources: MutableStateFlow<UsenetSourceConfiguration> = MutableStateFlow(UsenetSourceConfiguration()),
        usenetResults: Flow<BuiltInUsenetResult> = emptyFlow(),
        addons: List<Addon> = listOf(compatibleAddon()),
        serverSources: List<ServerStreamSource> = emptyList(),
        debridAvailability: LocalDebridAvailabilityService? = null
    ): Harness {
        val addon = compatibleAddon()
        val api = mockk<AddonApi>()
        coEvery { api.getStreams(any()) } returns Response.success(
            StreamResponseDto(
                streams = listOf(
                    StreamDto(
                        name = "Fast Stream",
                        url = "https://stream.example/video.m3u8"
                    )
                )
            )
        )

        val addonRepository = mockk<AddonRepository>()
        every { addonRepository.getInstalledAddons() } returns flowOf(addons)
        coEvery { addonRepository.fetchAddon(addon.baseUrl) } returns NetworkResult.Success(addon)

        val pluginManager = mockk<PluginManager>(relaxed = true)
        every { pluginManager.enabledScrapers } returns flowOf(enabledScrapers)
        every { pluginManager.pluginsEnabled } returns flowOf(enabledScrapers.isNotEmpty())
        every { pluginManager.groupStreamsByRepository } returns flowOf(false)
        every { pluginManager.repositories } returns flowOf(emptyList())

        val profileManager = mockk<ProfileManager>(relaxed = true)
        every { profileManager.activeProfileId } returns MutableStateFlow(1)

        val tmdbService = mockk<TmdbService>(relaxed = true)
        val debridSettingsDataStore = mockk<DebridSettingsDataStore>()
        every { debridSettingsDataStore.settings } returns flowOf(DebridSettings())
        val presentation = mockk<DebridStreamPresentation>()
        val presented = CopyOnWriteArrayList<AddonStreams>()
        every { presentation.apply(any(), any<DebridSettings>(), any(), any()) } answers {
            firstArg<List<AddonStreams>>().also { presented += it }
        }
        val availability = debridAvailability ?: mockk<LocalDebridAvailabilityService>().also { mock ->
            coEvery { mock.markChecking(any()) } coAnswers {
                firstArg<List<AddonStreams>>()
            }
            coEvery { mock.annotateCachedAvailability(any(), any()) } coAnswers {
                firstArg<List<AddonStreams>>()
            }
        }

        return Harness(
            repository = StreamRepositoryImpl(
                context = mockk<Context>(relaxed = true),
                api = api,
                addonRepository = addonRepository,
                pluginManager = pluginManager,
                profileManager = profileManager,
                debridSettingsDataStore = debridSettingsDataStore,
                tmdbService = tmdbService,
                debridStreamPresentation = presentation,
                localDebridAvailabilityService = availability,
                usenetSourceSettings = mockk<UsenetSourceSettings> {
                    every { read(any()) } answers { sources.value }
                },
                builtInUsenetService = mockk<BuiltInUsenetService> {
                    every { search(any(), any(), any(), any(), any(), any(), any()) } returns usenetResults
                },
                serverStreams = mockk {
                    every { isNativeRequest(any()) } returns false
                    every { revision } returns 0
                    every { sources(any(), any(), any(), any(), any(), any()) } returns serverSources
                }
            ),
            api = api,
            tmdbService = tmdbService,
            addonRepository = addonRepository,
            pluginManager = pluginManager,
            availability = availability,
            presented = presented
        )
    }

    private fun compatibleAddon(): Addon = Addon(
        id = "fast-addon",
        name = "Fast Addon",
        version = "1.0.0",
        description = null,
        logo = ADDON_LOGO,
        baseUrl = "https://addon.example",
        catalogs = emptyList(),
        types = emptyList(),
        resources = listOf(
            AddonResource(
                name = "stream",
                types = listOf("movie"),
                idPrefixes = listOf("tt")
            )
        )
    )

    private fun compatibleScraper(): ScraperInfo = ScraperInfo(
        id = "plugin",
        name = "Plugin",
        description = "",
        version = "1.0.0",
        filename = "plugin.js",
        supportedTypes = listOf("movie"),
        enabled = true,
        manifestEnabled = true,
        logo = null,
        contentLanguage = emptyList(),
        repositoryId = "repo",
        formats = null,
        type = RepositoryType.NUVIO_JS
    )

    private companion object {
        const val ADDON_LOGO = "https://addon.example/logo.png"
    }

    private data class Harness(
        val repository: StreamRepositoryImpl,
        val api: AddonApi,
        val tmdbService: TmdbService,
        val addonRepository: AddonRepository,
        val pluginManager: PluginManager,
        val availability: LocalDebridAvailabilityService,
        /** Every group handed to the presentation step, in the order the search handled them. */
        val presented: List<AddonStreams>
    )
}
