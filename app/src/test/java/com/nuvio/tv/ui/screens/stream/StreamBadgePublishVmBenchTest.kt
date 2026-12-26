package com.nuvio.tv.ui.screens.stream

import android.content.Context
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.streams.StreamBadgePresentation
import com.nuvio.tv.core.streams.StreamBadgeRules
import com.nuvio.tv.core.streams.StreamBadgeSettings
import com.nuvio.tv.data.local.PlayerSettings
import com.nuvio.tv.data.local.PlayerSettingsDataStore
import com.nuvio.tv.data.local.StreamAutoPlayMode
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.data.mediaserver.ServerStreams
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Meta
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.MetaRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.hunt.StreamsHuntFixtures as F
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test

/** Drives the real [StreamScreenViewModel] with fake edges; Main is one thread whose busy time is metered. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class StreamBadgePublishVmBenchTest {
    private class MeteredMain : CoroutineDispatcher() {
        val executor = Executors.newSingleThreadExecutor { Thread(it, "fake-main") }
        val busy = AtomicLong(); val longest = AtomicLong(); val tasks = AtomicInteger()
        override fun dispatch(context: CoroutineContext, block: Runnable) {
            executor.execute {
                val s = System.nanoTime()
                block.run()
                val d = System.nanoTime() - s
                busy.addAndGet(d); tasks.incrementAndGet(); longest.accumulateAndGet(d, ::maxOf)
            }
        }
    }

    private class Run(val mainBusy: Long, val mainLongest: Long, val lastEmissionToBadged: Long, val total: Long,
        val states: Int, val lists: Int, val autoPlayAt: Long?, val searchStartedAt: Long, val streams: List<com.nuvio.tv.domain.model.Stream>)

    private fun addon(i: Int) = Addon(id = "a$i", name = "Addon $i", version = "1", description = null, logo = null,
        baseUrl = "https://a$i.example", catalogs = emptyList(), types = emptyList(),
        resources = listOf(AddonResource("stream", listOf("series"), listOf("tt"))))

    private fun run(groups: List<AddonStreams>, rules: StreamBadgeRules, settings: PlayerSettings, gapMs: Long = 60,
        hanging: Boolean = false, contentId: String = "tt1234567", videoId: String = "tt1234567:2:1",
        metaDelayMs: Long = 0, waitAutoPlayMs: Long = 0): Run {
        val main = MeteredMain()
        Dispatchers.setMain(main)
        val store = ViewModelStore()
        val watcher = CoroutineScope(Dispatchers.Unconfined + Job())
        try {
            val started = System.nanoTime()
            val searchStarted = AtomicLong(); val lastEmission = AtomicLong(); val emitted = AtomicInteger()
            val streams = mockk<StreamRepository>(relaxed = true)
            every { streams.getStreamsFromAllAddons(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns flow {
                searchStarted.compareAndSet(0, System.nanoTime())
                emit(NetworkResult.Loading)
                val soFar = mutableListOf<AddonStreams>()
                groups.forEach { g ->
                    delay(gapMs)
                    soFar += g
                    lastEmission.set(System.nanoTime())
                    emit(NetworkResult.Success(soFar.toList()))
                    emitted.incrementAndGet()
                }
                if (hanging) awaitCancellation()
            }.flowOn(Dispatchers.IO).conflate()
            val badgeStore = mockk<StreamBadgeSettingsDataStore>()
            every { badgeStore.settings } returns flowOf(StreamBadgeSettings(rules = rules))
            val addons = mockk<AddonRepository>(relaxed = true)
            every { addons.getInstalledAddons() } returns flowOf((0 until groups.size + if (hanging) 1 else 0).map(::addon))
            val meta = mockk<MetaRepository>(relaxed = true)
            every { meta.getCachedMeta(any(), any()) } returns null
            every { meta.getMetaFromAllAddons(any(), any(), any()) } returns flow<NetworkResult<Meta>> {
                delay(metaDelayMs); emit(NetworkResult.Error("no meta"))
            }.flowOn(Dispatchers.IO)
            val player = mockk<PlayerSettingsDataStore>(relaxed = true)
            every { player.playerSettings } returns flowOf(settings)
            val servers = mockk<ServerStreams>()
            every { servers.isNativeRequest(any()) } returns false
            every { servers.sources(any(), any(), any(), any(), any(), any()) } returns emptyList()
            every { servers.preferredSourceNames(any(), any()) } returns emptySet()
            val vm = StreamScreenViewModel(
                context = mockk<Context>(relaxed = true), streamRepository = streams, addonRepository = addons,
                pluginManager = mockk(relaxed = true) { every { pluginsEnabled } returns flowOf(false) },
                metaRepository = meta, playerSettingsDataStore = player, streamLinkCacheDataStore = mockk(relaxed = true),
                streamBadgePresentation = StreamBadgePresentation(badgeStore), streamBadgeSettingsDataStore = badgeStore,
                bingeGroupCacheDataStore = mockk(relaxed = true), torrentSettings = mockk(relaxed = true),
                watchProgressRepository = mockk(relaxed = true), trackingScrobbleCoordinator = mockk(relaxed = true),
                directDebridResolver = mockk(relaxed = true), directDebridStreamPreparer = mockk(relaxed = true),
                debridStreamPresentation = mockk(relaxed = true), youTubeStreamResolver = mockk(relaxed = true),
                externalPlaybackTracker = mockk(relaxed = true), rewatchConsentRepository = mockk(relaxed = true),
                subtitleRepository = mockk(relaxed = true), subtitleFileCache = mockk(relaxed = true),
                torrentService = mockk(relaxed = true), usenetSourceSettings = mockk(relaxed = true),
                serverStreams = servers, serverPlayback = mockk(relaxed = true), party = mockk(relaxed = true),
                profileManager = mockk(relaxed = true),
                savedStateHandle = SavedStateHandle(mapOf("videoId" to videoId, "contentType" to "series", "title" to "Show",
                    "season" to "2", "episode" to "1", "genres" to "Drama", "year" to "2023", "runtime" to "50",
                    "contentId" to contentId, "profileId" to "1"))
            )
            store.put("vm", vm)
            val states = AtomicInteger(); val lists = AtomicInteger(); val autoAt = AtomicLong()
            var last: Any? = null
            watcher.launch {
                vm.uiState.collect {
                    states.incrementAndGet()
                    if (it.filteredStreams !== last) { last = it.filteredStreams; lists.incrementAndGet() }
                    if (it.autoPlayStream != null) autoAt.compareAndSet(0, System.nanoTime())
                }
            }
            val jobField = StreamScreenViewModel::class.java.getDeclaredField("streamBadgePresentationJob").apply { isAccessible = true }
            val namesField = StreamScreenViewModel::class.java.getDeclaredField("badgedAddonNames").apply { isAccessible = true }
            val badgedAt = AtomicLong()
            runBlocking {
                withTimeoutOrNull(120_000) {
                    while (true) {
                        val names = namesField.get(vm) as Set<*>
                        val all = vm.uiState.value.addonStreams.size == groups.size
                        if (emitted.get() == groups.size && all && (rules.imports.single().filters.isEmpty() || names.size >= groups.size) &&
                            (jobField.get(vm) as Job?)?.isActive != true) break
                        delay(2)
                    }
                    badgedAt.set(System.nanoTime())
                }
                if (waitAutoPlayMs > 0) withTimeoutOrNull(waitAutoPlayMs) { vm.uiState.first { it.autoPlayStream != null } }
                delay(30)
            }
            return Run(main.busy.get(), main.longest.get(), badgedAt.get() - lastEmission.get(), badgedAt.get() - started,
                states.get(), lists.get(), autoAt.get().takeIf { it > 0 }?.let { it - started }, searchStarted.get() - started, vm.uiState.value.allStreams)
        } finally {
            watcher.cancel()
            runBlocking { kotlinx.coroutines.withContext(main) { store.clear() } }
            Dispatchers.resetMain()
            main.executor.shutdown()
        }
    }

    private val manual = PlayerSettings(streamReuseLastLinkEnabled = false)

    private fun compare(addons: Int, n: Int, gapMs: Long, repeats: Int) {
        val rules = F.badgeRules(40); val groups = F.groups(addons, n)
        val expected = StreamBadgePresentation(mockk()).apply(groups, rules).flatMap { it.streams }
        run(groups, rules, manual, gapMs)
        val runs = (0 until repeats).map { run(groups, rules, manual, gapMs) }
        val wrong = runs.map { r -> if (r.streams.size != expected.size) -1 else r.streams.indices.count { r.streams[it] != expected[it] } }
        F.line("vm-badge-result", "addons" to addons, "n" to n, "gapMs" to gapMs, "runs" to repeats,
            "runsWithWrong" to wrong.count { it != 0 }, "wrongTotal" to wrong.sum(), "wrongMax" to wrong.max(),
            "lists" to F.median(runs.map { it.lists.toLong() }), "allBadgedMs" to F.ms(F.median(runs.map { it.lastEmissionToBadged })))
    }

    @Test fun single() { compare(1, 50, 60, 40); compare(1, 500, 60, 40); compare(1, 3000, 60, 5) }
    @Test fun many() { compare(10, 500, 60, 40); compare(10, 500, 5, 40); compare(25, 500, 20, 40); compare(10, 3000, 60, 8) }
}
