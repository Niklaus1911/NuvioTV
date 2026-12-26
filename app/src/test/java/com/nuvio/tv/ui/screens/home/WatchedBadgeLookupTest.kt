package com.nuvio.tv.ui.screens.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.calendar.CalendarRepository
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.sync.StartupSyncService
import com.nuvio.tv.core.tmdb.TmdbService
import com.nuvio.tv.core.tracking.TrackingLibraryProviderRegistry
import com.nuvio.tv.core.tracking.TrackingProgressProvider
import com.nuvio.tv.core.tracking.TrackingProgressProviderRegistry
import com.nuvio.tv.core.tracking.TrackingProviderId
import com.nuvio.tv.core.tracking.TrackingSourceController
import com.nuvio.tv.data.local.AuthSessionNoticeDataStore
import com.nuvio.tv.data.local.CachedNextUpItem
import com.nuvio.tv.data.local.ContinueWatchingEnrichmentCache
import com.nuvio.tv.data.local.EpisodeShuffleProfile
import com.nuvio.tv.data.local.EpisodeShuffleStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.TraktSettingsDataStore
import com.nuvio.tv.data.local.WatchProgressSource
import com.nuvio.tv.data.local.WatchedSeriesStateHolder
import com.nuvio.tv.data.mediaserver.ServerCatalog
import com.nuvio.tv.data.simkl.SimklSyncRepository
import com.nuvio.tv.data.simkl.SimklSyncState
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.ContinueWatchingSortMode
import com.nuvio.tv.domain.model.DetailImdbRatingsVisibility
import com.nuvio.tv.domain.model.EpisodeShuffle
import com.nuvio.tv.domain.model.LibrarySourceMode
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.TmdbSettings
import com.nuvio.tv.domain.model.Video
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import com.nuvio.tv.inMemoryStoreFactory
import com.nuvio.tv.profileManagerMock
import com.nuvio.tv.testWatchProgress
import com.nuvio.tv.ui.util.formatEpisodeAirDateLabel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** The badge job looks up every watched show, far more than the 64 `cwBadgeEpisodeCache` keeps. */
@OptIn(ExperimentalCoroutinesApi::class)
class WatchedBadgeLookupTest {

    private val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val stores = ConcurrentHashMap<Pair<Int, String>, DataStore<Preferences>>()
    private val created = mutableListOf<HomeViewModel>()
    private val lookups = AtomicInteger()

    /** Every show has two watched episodes. */
    private val shows = (1..150).map { "tt%03d".format(it) }
    private val watched = MutableStateFlow(shows.associateWith { setOf(1 to 1, 1 to 2) })
    private var siblings = emptyMap<String, Set<String>>()
    private val nextUpSeeds = MutableStateFlow(emptyList<WatchProgress>())
    private var showUnaired = true
    private val progressSource = MutableStateFlow(WatchProgressSource.NUVIO_SYNC)
    private val savedCards = MutableStateFlow(emptyList<CachedNextUpItem>())

    @Before
    fun setUp() {
        Dispatchers.setMain(main)
        // Asks Android for the device's date pattern.
        mockkStatic(AIR_DATE_UTILS)
        every { formatEpisodeAirDateLabel(any()) } returns "soon"
    }

    @After
    fun tearDown() = runBlocking {
        created.forEach { it.viewModelScope.coroutineContext[Job]?.cancelAndJoin() }
        unmockkStatic(AIR_DATE_UTILS)
        Dispatchers.resetMain()
        main.close()
    }

    @Test
    fun `every finished show is ticked by the first launch and none is looked up again by the second`() = runBlocking {
        val finished = shows.filterIndexed { i, _ -> i % 2 == 0 }.toSet()
        siblings = mapOf(shows.first() to setOf(shows.first(), "mal:1"))
        val metadata = fakeMetadata { id -> meta(id, aired = if (id in finished) 2 else 3) }

        val first = newViewModel(metadata)
        awaitUntil { shows.all(first.watchedSeriesStateHolder::hasBeenValidated) }
        assertEquals(finished + "mal:1", first.watchedSeriesStateHolder.fullyWatchedSeriesIds.value)
        // Unfinished shows are checked again after the default TTL: one may be finished on another device.
        awaitUntil { "\"${shows.last()}\":" in storedDeadlines() }
        assertFalse("${Long.MAX_VALUE}" in storedDeadlines())
        first.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()

        lookups.set(0)
        val second = newViewModel(metadata)
        awaitUntil { second.cwLastBadgeEpisodeKeys == shows.toSet() }
        delay(300)
        assertEquals(0, lookups.get())
        assertEquals(finished + "mal:1", second.watchedSeriesStateHolder.fullyWatchedSeriesIds.value)
    }

    @Test
    fun `a failed lookup stays unvalidated and a known release keeps its own deadline`() = runBlocking {
        // Both are looked up first, so the shared cache has dropped them by the time the job publishes.
        val (failing, airing) = shows
        val nextRelease = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        val vm = newViewModel(fakeMetadata { id ->
            if (id == failing) null else meta(id, aired = 2, next = nextRelease.takeIf { id == airing })
        })
        val holder = vm.watchedSeriesStateHolder

        awaitUntil { (shows - failing).all(holder::hasBeenValidated) }
        assertFalse(holder.hasBeenValidated(failing))
        assertEquals((shows - failing).toSet(), holder.fullyWatchedSeriesIds.value)
        awaitUntil { "\"$airing\":${nextRelease.toEpochMilli()}" in storedDeadlines() }
    }

    @Test
    fun `the badge job does not hide a show the older Next Up scan has yet to reach`() = runBlocking {
        // The scan reads one show at a time in the opposite order, so the badge job ends well before it.
        nextUpSeeds.value = shows.mapIndexed { i, id -> seed(id, lastWatched = 1_000L + i) }
        val vm = newViewModel(fakeMetadata(delayMs = 10) { id -> meta(id, aired = 3) })

        awaitUntil { shows.all(vm.watchedSeriesStateHolder::hasBeenValidated) }
        awaitUntil { vm._uiState.value.continueWatchingItems.size == shows.size }
    }

    @Test
    fun `changes made while the badge job runs are not undone by it`() = runBlocking {
        val (unmarked, continued) = shows
        val airedSinceLookup = MutableStateFlow(false)
        val lastReached = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val vm = newViewModel(fakeMetadata { id ->
            if (id == shows.last()) { lastReached.complete(Unit); release.await() }
            meta(id, aired = if (id == continued && airedSinceLookup.value) 3 else 2)
        })
        val holder = vm.watchedSeriesStateHolder
        withTimeout(TIMEOUT_MS) { lastReached.await() }

        watched.value = watched.value - unmarked
        // Next Up finds an episode that aired after the job looked this show up, and clears its tick.
        holder.addIdsWithoutValidation(setOf(continued), 1)
        airedSinceLookup.value = true
        nextUpSeeds.value = listOf(seed(continued, lastWatched = 1_000L))
        awaitUntil { continued !in holder.fullyWatchedSeriesIds.value }
        release.complete(Unit)

        awaitUntil { holder.hasBeenValidated(shows.last()) }
        assertEquals((shows - unmarked - continued).toSet(), holder.fullyWatchedSeriesIds.value)
    }

    @Test
    fun `an unfinished show is checked again at its next release when the badge job publishes last`() =
        nextReleaseIsKept(badgeJobLast = true, showUnaired = true)

    @Test
    fun `an unfinished show is checked again at its next release when the Next Up scan publishes last`() =
        nextReleaseIsKept(badgeJobLast = false, showUnaired = true)

    @Test
    fun `with unaired episodes hidden the badge job publishing last keeps the next release`() =
        nextReleaseIsKept(badgeJobLast = true, showUnaired = false)

    @Test
    fun `with unaired episodes hidden the Next Up scan publishing last keeps the next release`() =
        nextReleaseIsKept(badgeJobLast = false, showUnaired = false)

    /** Every show has a skipped first episode, a watched second one and a third that airs in two days. */
    private fun nextReleaseIsKept(badgeJobLast: Boolean, showUnaired: Boolean) = runBlocking {
        this@WatchedBadgeLookupTest.showUnaired = showUnaired
        val nextRelease = Instant.now().plus(2, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS)
        // Each job ends with a show the other one does not have. It holds back the job that has to be last.
        val badgeOnly = "tt901"
        val scanOnly = "tt902"
        // Has an aired next episode, so it is validated by the last publish and not by the scan itself.
        val marker = shows.first()
        watched.value = (shows + badgeOnly).associateWith { setOf(1 to 2) }
        nextUpSeeds.value = (shows + scanOnly).mapIndexed { i, id -> seed(id, lastWatched = if (id == scanOnly) 1L else 1_000L + i) }
        val held = if (badgeJobLast) badgeOnly else scanOnly
        val release = CompletableDeferred<Unit>()
        val vm = newViewModel(fakeMetadata { id ->
            if (id == held) release.await()
            if (id == marker) meta(id, aired = 3) else meta(id, aired = 2, next = nextRelease)
        })
        val holder = vm.watchedSeriesStateHolder

        if (badgeJobLast) {
            awaitUntil { scanOnly in vm.cwProcessedOlderSeedContentIds }
            delay(300)
        } else {
            awaitUntil { holder.hasBeenValidated(badgeOnly) }
            assertFalse(holder.hasBeenValidated(marker))
        }
        release.complete(Unit)

        val last = if (badgeJobLast) badgeOnly else marker
        awaitUntil { "\"$last\":" in storedDeadlines() }
        val deadlines = storedDeadlines()
        assertEquals(emptyList<String>(), (shows - marker).filterNot { "\"$it\":${nextRelease.toEpochMilli()}" in deadlines })
    }

    @Test
    fun `selecting a provider brings every card and tick back`() =
        cardsAndTicksReturnAfter(WatchProgressSource.NUVIO_SYNC, WatchProgressSource.TRAKT)

    @Test
    fun `selecting Nuvio Sync brings every card and tick back`() =
        cardsAndTicksReturnAfter(WatchProgressSource.TRAKT, WatchProgressSource.NUVIO_SYNC)

    private fun cardsAndTicksReturnAfter(from: WatchProgressSource, to: WatchProgressSource) = runBlocking {
        progressSource.value = from
        val finished = shows.filterIndexed { i, _ -> i % 2 == 0 }.toSet()
        val unfinished = shows.toSet() - finished
        val seeds = shows.mapIndexed { i, id -> seed(id, lastWatched = 1_000L + i) }
        nextUpSeeds.value = seeds
        val metadata = fakeMetadata { id -> meta(id, aired = if (id in finished) 2 else 3) }
        suspend fun awaitAll(vm: HomeViewModel) = awaitUntil {
            shows.all(vm.watchedSeriesStateHolder::hasBeenValidated) &&
                vm.watchedSeriesStateHolder.fullyWatchedSeriesIds.value == finished &&
                vm._uiState.value.continueWatchingItems.size == unfinished.size &&
                savedCards.value.map { it.contentId }.toSet() == unfinished
        }
        val first = newViewModel(metadata)
        awaitAll(first)

        // The new source has the same shows, but not at once.
        val episodes = watched.value
        watched.value = emptyMap()
        nextUpSeeds.value = emptyList()
        sourceController(first).selectWatchProgressSource(to)
        delay(1_000)
        watched.value = episodes
        nextUpSeeds.value = seeds
        awaitAll(first)
        first.viewModelScope.coroutineContext[Job]!!.cancelAndJoin()

        // Changed again, and the app ends before Home has seen it.
        sourceController(first).selectWatchProgressSource(from)
        awaitUntil { storedDeadlines().isEmpty() }
        awaitAll(newViewModel(metadata))
    }

    private fun sourceController(vm: HomeViewModel) = TrackingSourceController(
        mockk<TraktSettingsDataStore>(relaxed = true) {
            coEvery { getWatchProgressSource(1) } answers { progressSource.value }
            coEvery { setWatchProgressSource(any(), 1) } answers { progressSource.value = firstArg() }
        },
        TrackingProgressProviderRegistry(
            setOf(mockk<TrackingProgressProvider>(relaxed = true) { every { providerId } returns TrackingProviderId.TRAKT })
        ),
        TrackingLibraryProviderRegistry(emptySet()), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), vm.watchedSeriesStateHolder, vm.cwEnrichmentCache, profileManagerMock()
    )

    @Test
    fun `three ids per show that fit the cache keep unfinished shows validated for good`() = runBlocking {
        // 32 shows as Trakt stores them. Their "trakt:" ids are never looked up, so 64 lookups are cached.
        val ids = shows.take(32).associateWith { setOf(it, it.replace("tt", "tmdb:"), it.replace("tt", "trakt:")) }
        siblings = ids.values.flatMap { all -> all.map { it to all - it } }.toMap()
        watched.value = siblings.mapValues { setOf(1 to 1, 1 to 2) }
        val vm = newViewModel(fakeMetadata { id -> meta(id, aired = 3) })

        awaitUntil { siblings.keys.all(vm.watchedSeriesStateHolder::hasBeenValidated) }
        awaitUntil { siblings.keys.all { "\"$it\":" in storedDeadlines() } }
        assertEquals(emptyList<String>(), siblings.keys.filterNot { "\"$it\":${Long.MAX_VALUE}" in storedDeadlines() })
    }

    private fun seed(id: String, lastWatched: Long) = testWatchProgress(
        id, "series", season = 1, episode = 2, position = 1L, duration = 1L, lastWatched = lastWatched, progressPercent = 100f
    )

    private suspend fun awaitUntil(done: suspend () -> Boolean) = withTimeout(TIMEOUT_MS) { while (!done()) delay(20) }

    private suspend fun storedDeadlines(): String =
        stores[1 to "watched_series_cache"]!!.data.first()[stringPreferencesKey("revalidate_after")].orEmpty()

    private fun fakeMetadata(delayMs: Long = 0, answer: suspend (String) -> Meta?): MetaRepository =
        object : MetaRepository by mockk<MetaRepository>(relaxed = true) {
            override fun getMetaFromPrimaryAddon(type: String, id: String): Flow<NetworkResult<Meta>> = flow {
                lookups.incrementAndGet()
                delay(delayMs)
                emit(answer(id)?.let { NetworkResult.Success(it) } ?: NetworkResult.Error("unavailable"))
            }
        }

    /** One season with [aired] aired episodes, and one more at [next]. */
    private fun meta(id: String, aired: Int, next: Instant? = null) = Meta(
        id = id, type = ContentType.SERIES, name = id, poster = null, posterShape = PosterShape.POSTER,
        background = null, logo = null, description = null, releaseInfo = null, imdbRating = null,
        genres = emptyList(), runtime = null, director = emptyList(), cast = emptyList(),
        videos = (List(aired) { "2020-01-01T00:00:00Z" } + listOfNotNull(next?.toString())).mapIndexed { i, released ->
            Video("$id:1:${i + 1}", "Episode ${i + 1}", released, thumbnail = null, season = 1, episode = i + 1, overview = null)
        },
        country = null, awards = null, language = null, links = emptyList()
    )

    private fun newViewModel(metadata: MetaRepository): HomeViewModel {
        val profiles = profileManagerMock()
        return HomeViewModel(
            mockk(relaxed = true),
            mockk<AddonRepository>(relaxed = true) {
                every { getInstalledAddons() } returns MutableStateFlow(emptyList())
                every { installedAddonsLoaded } returns MutableStateFlow(true)
            },
            mockk<StartupSyncService>(relaxed = true) { every { manualAddonRefreshes } returns MutableSharedFlow() },
            mockk(relaxed = true),
            mockk<WatchProgressRepository>(relaxed = true) {
                every { progressProviderResolved } returns MutableStateFlow(true)
                every { observeRemoteProgressLoaded() } returns MutableStateFlow(true)
                every { watchedItems } returns MutableStateFlow(emptyList())
                every { allProgress } returns MutableStateFlow(emptyList())
                every { observeNextUpSeeds() } returns nextUpSeeds
                every { observeWatchedMovieIds() } returns MutableStateFlow(emptySet())
                every { hasActiveTrackingProgressProvider() } returns false
                every { activeProviderContinueWatchingCutoffEpochMs(any(), any()) } returns null
                every { shouldUseAsNextUpSeed(any(), any()) } returns true
                coEvery { prepareNextUpSeed(any()) } answers { firstArg() }
                coEvery { getWatchedShowEpisodes() } answers { watched.value }
                coEvery { getShowIdSiblings() } returns siblings
            },
            mockk<LibraryRepository>(relaxed = true) {
                every { sourceMode } returns MutableStateFlow(LibrarySourceMode.LOCAL)
                every { listTabs } returns MutableStateFlow(emptyList())
            },
            metadata,
            mockk<EpisodeShuffleStore>(relaxed = true) { every { this@mockk.profiles } returns MutableStateFlow(EpisodeShuffleProfile(1, false)) },
            EpisodeShuffle(), mockk(relaxed = true),
            mockk<LayoutPreferenceDataStore>(relaxed = true) {
                every { heroCatalogSelections } returns MutableStateFlow(emptyList())
                every { showUnairedNextUp } returns MutableStateFlow(showUnaired)
                every { showPremieresInCw } returns MutableStateFlow(false)
                every { continueWatchingSortMode } returns MutableStateFlow(ContinueWatchingSortMode.DEFAULT)
                every { nextUpFromFurthestEpisode } returns MutableStateFlow(true)
                every { detailImdbRatingsVisibility } returns MutableStateFlow(DetailImdbRatingsVisibility.SHOW_ALL)
            },
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            mockk<TraktSettingsDataStore>(relaxed = true) {
                every { watchProgressSource } returns progressSource
                every { continueWatchingDaysCap } returns MutableStateFlow(TraktSettingsDataStore.CONTINUE_WATCHING_DAYS_CAP_ALL)
                every { dismissedNextUpKeys } returns MutableStateFlow(emptySet())
            },
            mockk<AuthSessionNoticeDataStore>(relaxed = true) { every { pendingNotice } returns MutableStateFlow(null) },
            mockk<TmdbService>(relaxed = true) { every { cachedTmdbId(any()) } returns null },
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
            WatchedSeriesStateHolder(inMemoryStoreFactory(stores), profiles),
            mockk<ContinueWatchingEnrichmentCache>(relaxed = true) {
                every { cacheCleared } returns MutableStateFlow(0)
                coEvery { getInProgressSnapshot(any()) } returns emptyList()
                coEvery { getNextUpSnapshot(any()) } answers { savedCards.value }
                coEvery { saveNextUpSnapshot(any(), any(), any()) } answers { savedCards.value = firstArg() }
                coEvery { getNoNextUpSeeds(any()) } returns emptyMap()
                coEvery { getPremiereEnrichments(any()) } returns emptyList()
            },
            profiles, mockk(relaxed = true),
            mockk<SimklSyncRepository>(relaxed = true) { every { state } returns MutableStateFlow(SimklSyncState()) },
            mockk(relaxed = true),
            mockk<ServerCatalog>(relaxed = true) { every { addons } returns MutableStateFlow(emptyList()) },
            mockk<CalendarRepository>(relaxed = true) {
                every { premieres } returns flowOf(emptyList())
                every { premiereRefreshIds } returns flowOf(emptySet())
            },
            mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
        ).also {
            it.startupGracePeriodActive = false
            it.currentTmdbSettings = TmdbSettings(enabled = false)
            created += it
        }
    }

    private companion object {
        const val TIMEOUT_MS = 20_000L
        const val AIR_DATE_UTILS = "com.nuvio.tv.ui.util.AirDateUtilsKt"
    }
}
