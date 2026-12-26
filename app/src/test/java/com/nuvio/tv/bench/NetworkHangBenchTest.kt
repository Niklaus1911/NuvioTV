package com.nuvio.tv.bench

import android.content.Context
import com.nuvio.tv.core.calendar.CalendarRepository
import com.nuvio.tv.core.debrid.DebridStreamPresentation
import com.nuvio.tv.core.debrid.LocalDebridAvailabilityService
import com.nuvio.tv.core.debrid.LocalDebridService
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.plugin.PluginManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.usenet.UsenetSourceConfiguration
import com.nuvio.tv.core.usenet.UsenetSourceSettings
import com.nuvio.tv.data.local.*
import com.nuvio.tv.data.repository.CatalogRepositoryImpl
import com.nuvio.tv.data.repository.MetaRepositoryImpl
import com.nuvio.tv.data.repository.StreamRepositoryImpl
import com.nuvio.tv.domain.model.*
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.ui.screens.home.HomeViewModel
import com.nuvio.tv.ui.screens.home.loadAllCatalogsPipeline
import com.nuvio.tv.ui.screens.home.snapshotCatalogKeys
import androidx.lifecycle.viewModelScope
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.mockwebserver.MockResponse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors

/** What the user waits for when one server accepts the connection and never answers. Production timeouts. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkHangBenchTest {

    // ---- Home ----

    /** [dead] catalogs of a silent addon sit first, then 6 catalogs of an addon that answers in 100 ms. */
    private suspend fun home(dead: Int, lazyToo: Boolean) {
        Net { host, path, _ -> if (host.startsWith("dead")) hang() else json(catalogJson(path.hashCode().toString()), 100) }.use { net ->
            val vm = withContext(Dispatchers.Main) { homeViewModel(catalogRepository(addonApi())) }
            val addons = buildList {
                if (dead > 0) add(addon("dead", net.url("dead.test"), dead))
                add(addon("good", net.url("good.test"), 6))
            }
            val start = System.nanoTime()
            withContext(Dispatchers.Main) {
                vm.loadAllCatalogsPipeline(addons, installedAddonsLoaded = true)
                // The rows scroll into view and ask for their catalogs, as HomeRow placeholders do.
                if (lazyToo) vm.loadAllPendingLazyCatalogs()
            }
            suspend fun waitFor(n: Int): Long {
                withTimeoutOrNull(250_000) {
                    while (vm.snapshotCatalogKeys().count { it.contains("good") } < n) delay(5)
                } ?: return -1
                return msSince(start)
            }
            val expected = if (lazyToo) 6 else (4 - dead).coerceAtLeast(0)
            val first = waitFor(1)
            val all = waitFor(expected)
            out("home-dead-addon", "deadCatalogs" to dead, "lazy" to lazyToo, "firstGoodRowMs" to first,
                "goodRows" to expected, "allGoodRowsMs" to all, "requests" to net.count())
            withContext(Dispatchers.Main) { vm.viewModelScope.cancel() }
        }
    }

    // ---- Details: meta addons in order ----

    private suspend fun meta(silent: Int) {
        Net { host, _, _ -> if (host.startsWith("dead")) hang() else json(metaJson("ok"), 100) }.use { net ->
            val addons = (1..silent).map { addon("dead$it", net.url("dead$it.test")) } + addon("good", net.url("good.test"))
            val repo = MetaRepositoryImpl(cacheContext(), addonApi(), mockk(relaxed = true) {
                every { getInstalledAddons() } returns MutableStateFlow(addons)
            }, mockk(relaxed = true))
            val start = System.nanoTime()
            val result = repo.getMetaFromAllAddons("movie", "tt1", null).first { it !is NetworkResult.Loading }
            assertTrue(result is NetworkResult.Success)
            out("details-meta-silent-addon", "silentBefore" to silent, "ms" to msSince(start), "requests" to net.count())
        }
    }

    // ---- Streams: debrid cache check ----

    private suspend fun streams(addons: Int, torbox: () -> MockResponse, label: String) {
        val streamJson = { host: String ->
            "{\"streams\":[" + (0 until 30).joinToString(",") {
                "{\"name\":\"$host 1080p\",\"title\":\"t$it\",\"infoHash\":\"%040x\"}".format((host.hashCode().toLong() and 0xffffff) * 1000 + it)
            } + "]}"
        }
        Net { host, _, _ -> if (host == "torbox.test") torbox() else json(streamJson(host), 100) }.use { net ->
            val repo = streamRepository(net, (1..addons).map { addon("a$it", net.url("a$it.test"), resources = listOf("stream")) })
            val start = System.nanoTime()
            val seen = mutableListOf<Long>()
            repo.getStreamsFromAllAddons("movie", "tt1", null, null).collect {
                if (it is NetworkResult.Success) seen += msSince(start)
            }
            out("streams-debrid-check", "case" to label, "addons" to addons, "firstStreamsMs" to (seen.firstOrNull() ?: -1),
                "allMs" to (seen.lastOrNull() ?: -1), "torboxRequests" to net.count { it.host == "torbox.test" })
        }
    }

    // ---- First sign-in with one silent addon ----

    @Test
    fun `silent server`() {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try {
            runBlocking(Dispatchers.IO) {
                listOf<suspend () -> Unit>(
                    { home(0, false) }, { home(3, false) }, { home(9, true) }, { home(0, true) },
                    { meta(0) }, { meta(1) }, { meta(2) },
                    { streams(5, { json("{\"success\":true,\"data\":{}}", 100) }, "torbox-ok") },
                    { streams(1, ::hang, "torbox-silent") }, { streams(5, ::hang, "torbox-silent") },
                ).map { launch { it() } }.joinAll()
            }
        } finally {
            Dispatchers.resetMain(); main.close()
        }
    }

    @Test
    fun `connection dropped mid body`() = runBlocking<Unit>(Dispatchers.IO) {
        Net { host, path, _ ->
            when {
                host.startsWith("drop") -> droppedMidBody(if ("/catalog/" in path) catalogJson("1") else metaJson("x".repeat(20_000)))
                else -> json(metaJson("ok"), 50)
            }
        }.use { net ->
            val api = addonApi()
            var start = System.nanoTime()
            val row = catalogRepository(api).getCatalog(net.url("drop.test"), "drop", "drop", "c", "c", "movie", 0, 100,
                emptyMap(), true, com.nuvio.tv.core.poster.CustomPosterScreen.HOME).first { it !is NetworkResult.Loading }
            out("dropped-mid-body", "path" to "catalog", "result" to row::class.java.simpleName, "ms" to msSince(start), "requests" to net.count())
            net.hits.clear()
            val repo = MetaRepositoryImpl(cacheContext(), api, mockk(relaxed = true) {
                every { getInstalledAddons() } returns MutableStateFlow(
                    listOf(addon("drop", net.url("drop.test")), addon("good", net.url("good.test"))))
            }, mockk(relaxed = true))
            start = System.nanoTime()
            val meta = repo.getMetaFromAllAddons("movie", "tt1", null).first { it !is NetworkResult.Loading }
            out("dropped-mid-body", "path" to "meta", "result" to meta::class.java.simpleName, "ms" to msSince(start), "requests" to net.count())
        }
    }

}

/** The production stream search and cache check; only settings, plugins and presentation are stubs. */
fun streamRepository(net: Net, addons: List<Addon>): StreamRepositoryImpl {
    val settings = mockk<DebridSettingsDataStore> {
        every { settings } returns flowOf(DebridSettings(enabled = true, torboxApiKey = "k"))
    }
    val debridClient = NetworkModule.provideDirectDebridOkHttpClient().onLoopback()
    val torbox = NetworkModule.provideTorboxApi(
        NetworkModule.provideTorboxRetrofit(debridClient, NetworkModule.provideMoshi()).newBuilder()
            .baseUrl(net.url("torbox.test") + "/").build()
    )
    return StreamRepositoryImpl(
        context = cacheContext(),
        api = addonApi(),
        addonRepository = mockk(relaxed = true) { every { getInstalledAddons() } returns flowOf(addons) },
        pluginManager = mockk<PluginManager>(relaxed = true) {
            every { enabledScrapers } returns flowOf(emptyList())
            every { pluginsEnabled } returns flowOf(false)
            every { groupStreamsByRepository } returns flowOf(false)
            every { repositories } returns flowOf(emptyList())
        },
        profileManager = mockk(relaxed = true) { every { activeProfileId } returns MutableStateFlow(1) },
        debridSettingsDataStore = settings,
        tmdbService = mockk(relaxed = true),
        debridStreamPresentation = mockk<DebridStreamPresentation> {
            every { apply(any(), any<DebridSettings>(), any(), any()) } answers { firstArg<List<AddonStreams>>() }
        },
        localDebridAvailabilityService = LocalDebridAvailabilityService(settings, LocalDebridService(torbox, mockk())),
        usenetSourceSettings = mockk<UsenetSourceSettings> { every { read(any()) } returns UsenetSourceConfiguration() },
        builtInUsenetService = mockk { every { search(any(), any(), any(), any(), any(), any(), any()) } returns emptyFlow() },
        serverStreams = mockk {
            every { isNativeRequest(any()) } returns false
            every { revision } returns 0
            every { sources(any(), any(), any(), any(), any(), any()) } returns emptyList()
        }
    )
}

fun homeViewModel(
    catalogRepository: CatalogRepositoryImpl,
    addonRepository: AddonRepository = mockk(relaxed = true) {
        every { getInstalledAddons() } returns MutableStateFlow(emptyList())
        every { installedAddonsLoaded } returns MutableStateFlow(true)
    }
): HomeViewModel {
    val profileManager = mockk<ProfileManager>(relaxed = true) {
        every { activeProfileReady } returns MutableStateFlow(false)
        every { activeProfileId } returns MutableStateFlow(1)
    }
    val layout = mockk<LayoutPreferenceDataStore>(relaxed = true) {
        every { heroCatalogSelections } returns MutableStateFlow(emptyList())
        every { showUnairedNextUp } returns MutableStateFlow(true)
        every { showPremieresInCw } returns MutableStateFlow(false)
        every { continueWatchingSortMode } returns MutableStateFlow(ContinueWatchingSortMode.DEFAULT)
        every { nextUpFromFurthestEpisode } returns MutableStateFlow(false)
        every { detailImdbRatingsVisibility } returns MutableStateFlow(DetailImdbRatingsVisibility.SHOW_ALL)
    }
    val vm = HomeViewModel(
        appContext = mockk<Context>(relaxed = true),
        addonRepository = addonRepository,
        startupSyncService = mockk(relaxed = true) { every { manualAddonRefreshes } returns MutableSharedFlow() },
        catalogRepository = catalogRepository,
        watchProgressRepository = mockk<WatchProgressRepository>(relaxed = true) {
            every { watchedItems } returns MutableStateFlow(emptyList())
            every { allProgress } returns MutableStateFlow(emptyList())
            every { observeNextUpSeeds() } returns MutableStateFlow(emptyList())
        },
        libraryRepository = mockk(relaxed = true),
        metaRepository = mockk(relaxed = true),
        episodeShuffleStore = mockk(relaxed = true) {
            every { profiles } returns MutableStateFlow(EpisodeShuffleProfile(profileId = 1))
        },
        episodeShuffle = EpisodeShuffle(),
        collectionsDataStore = mockk(relaxed = true),
        layoutPreferenceDataStore = layout,
        playerSettingsDataStore = mockk(relaxed = true),
        tmdbSettingsDataStore = mockk(relaxed = true),
        mdbListSettingsDataStore = mockk(relaxed = true),
        traktSettingsDataStore = mockk(relaxed = true) {
            every { continueWatchingDaysCap } returns
                MutableStateFlow(TraktSettingsDataStore.CONTINUE_WATCHING_DAYS_CAP_ALL)
            every { dismissedNextUpKeys } returns MutableStateFlow(emptySet())
        },
        authSessionNoticeDataStore = mockk(relaxed = true) { every { pendingNotice } returns MutableStateFlow(null) },
        tmdbService = mockk(relaxed = true),
        tmdbMetadataService = mockk(relaxed = true),
        mdbListRepository = mockk(relaxed = true),
        imdbEpisodeRatingsRepository = mockk(relaxed = true),
        trailerService = mockk(relaxed = true),
        watchedSeriesStateHolder = mockk(relaxed = true),
        cwEnrichmentCache = mockk(relaxed = true) { every { cacheCleared } returns MutableStateFlow(0) },
        profileManager = profileManager,
        tvRecommendationManager = mockk(relaxed = true),
        simklSyncRepository = mockk(relaxed = true),
        simklRewatchWriter = mockk(relaxed = true),
        serverCatalog = mockk(relaxed = true) { every { addons } returns MutableStateFlow(emptyList()) },
        calendarRepository = mockk<CalendarRepository>(relaxed = true) {
            every { premieres } returns flowOf(emptyList())
            every { premiereRefreshIds } returns flowOf(emptySet())
        },
        trailerPlayerPool = mockk(relaxed = true),
        backgroundTrailerController = mockk(relaxed = true)
    )
    vm.startupGracePeriodActive = false
    vm.currentTmdbSettings = TmdbSettings(enabled = false)
    vm.catalogUpdateClockMs = { System.nanoTime() / 1_000_000 }
    vm._uiState.value = vm._uiState.value.copy(layoutPreferencesReady = true, homeLayout = HomeLayout.MODERN)
    return vm
}


fun catalogRepository(api: com.nuvio.tv.data.remote.api.AddonApi) = CatalogRepositoryImpl(
    context = cacheContext(), api = api,
    layoutPreferenceDataStore = mockk(relaxed = true) {
        every { customPosterUrlPattern } returns flowOf("")
        every { customPosterEnabledScreens } returns flowOf(emptySet())
    },
    serverCatalog = mockk(relaxed = true),
    activeProfileIdFlow = MutableStateFlow(1),
    elapsedRealtimeMs = { System.nanoTime() / 1_000_000 }
)

