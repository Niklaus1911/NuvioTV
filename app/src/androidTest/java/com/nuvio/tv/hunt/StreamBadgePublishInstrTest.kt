@file:OptIn(InternalComposeTracingApi::class)

package com.nuvio.tv.hunt

import android.graphics.Bitmap
import android.os.Bundle
import android.os.Debug
import android.os.Looper
import android.view.Choreographer
import android.view.KeyEvent
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composer
import androidx.compose.runtime.CompositionTracer
import androidx.compose.runtime.InternalComposeTracingApi
import androidx.lifecycle.DEFAULT_ARGS_KEY
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.MutableCreationExtras
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.MainActivity
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.streams.StreamBadgePresentation
import com.nuvio.tv.data.local.StreamBadgeSettingsDataStore
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.flattenInSearchOrder
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.StreamRepository
import com.nuvio.tv.hunt.StreamsHuntFixtures as F
import com.nuvio.tv.ui.screens.stream.StreamScreen
import com.nuvio.tv.ui.screens.stream.StreamScreenUiState
import com.nuvio.tv.ui.screens.stream.StreamScreenViewModel
import com.nuvio.tv.ui.screens.stream.groupStreamsByProvider
import com.nuvio.tv.ui.theme.NuvioTheme
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The real StreamScreen + StreamScreenViewModel (Hilt dependencies); only the addon answers are faked.
 * prod = production badge job; quiet = same list, badge job disabled; once / timed = the same matching with
 * one publication / the first chunk at once and then at most one publication per 250 ms.
 */
@RunWith(AndroidJUnit4::class)
class StreamBadgePublishInstrTest {
    private enum class Mode { PROD, QUIET, ONCE, TIMED }
    private val MODES = listOf(Mode.PROD, Mode.QUIET) // the other two were for deciding whether to fix

    private class Case(val addons: Int, val n: Int, val scroll: Boolean, val samples: Int, val warm: Int)

    private class Sample(val busy: Long, val cpu: Long, val longest: Long, val over16: Int, val over32: Int, val missed: Int,
        val pubs: Int, val firstBadge: Long, val done: Long, val window: Long, val allocKb: Long, val gcs: Long, val result: Int, val top: List<Long>, val missing: Int)

    private val inst = InstrumentationRegistry.getInstrumentation()
    private lateinit var activity: MainActivity
    private lateinit var seed: StreamScreenViewModel

    private fun field(owner: Any, cls: Class<*>, name: String): Any? =
        cls.getDeclaredField(name).apply { isAccessible = true }.get(owner)

    @Suppress("UNCHECKED_CAST")
    private fun <T> dep(name: String): T = field(seed, StreamScreenViewModel::class.java, name) as T

    private val presentation by lazy { dep<StreamBadgePresentation>("streamBadgePresentation") }
    private val badgeStore by lazy {
        field(presentation, StreamBadgePresentation::class.java, "dataStore") as StreamBadgeSettingsDataStore
    }

    private val args = mapOf("videoId" to "tt1234567:2:1", "contentType" to "series", "title" to "Show", "season" to "2",
        "episode" to "1", "genres" to "Drama", "year" to "2023", "runtime" to "50", "contentId" to "tt1234567",
        "manualSelection" to "true")

    private fun viewModel(groups: List<AddonStreams>, gate: CompletableDeferred<Unit>): StreamScreenViewModel {
        val streams = object : StreamRepository by dep<StreamRepository>("streamRepository") {
            override fun getStreamsFromAllAddons(type: String, videoId: String, season: Int?, episode: Int?, forceRefresh: Boolean,
                priorityBingeGroup: String?, preferredPluginOnly: Boolean, continuePluginOnly: Boolean, contentId: String?
            ): Flow<NetworkResult<List<AddonStreams>>> = flow {
                emit(NetworkResult.Loading)
                gate.await()
                val soFar = mutableListOf<AddonStreams>()
                groups.forEach { g -> if (soFar.isNotEmpty()) delay(60); soFar += g; emit(NetworkResult.Success(soFar.toList())) }
            }.flowOn(Dispatchers.IO).conflate()
        }
        val installed = groups.indices.map { i ->
            Addon(id = "a$i", name = "Addon $i", version = "1", description = null, logo = null, baseUrl = "https://a$i.example",
                catalogs = emptyList(), types = emptyList(), resources = listOf(AddonResource("stream", listOf("series"), listOf("tt"))))
        }
        val addons = object : AddonRepository by dep<AddonRepository>("addonRepository") {
            override fun getInstalledAddons(): Flow<List<Addon>> = flowOf(installed)
        }
        return StreamScreenViewModel(
            context = dep("context"), streamRepository = streams, addonRepository = addons, pluginManager = dep("pluginManager"),
            metaRepository = dep("metaRepository"), playerSettingsDataStore = dep("playerSettingsDataStore"),
            streamLinkCacheDataStore = dep("streamLinkCacheDataStore"), streamBadgePresentation = presentation,
            streamBadgeSettingsDataStore = badgeStore, bingeGroupCacheDataStore = dep("bingeGroupCacheDataStore"),
            torrentSettings = dep("torrentSettings"), watchProgressRepository = dep("watchProgressRepository"),
            trackingScrobbleCoordinator = dep("trackingScrobbleCoordinator"), directDebridResolver = dep("directDebridResolver"),
            directDebridStreamPreparer = dep("directDebridStreamPreparer"), debridStreamPresentation = dep("debridStreamPresentation"),
            youTubeStreamResolver = dep("youTubeStreamResolver"), externalPlaybackTracker = dep("externalPlaybackTracker"),
            rewatchConsentRepository = dep("rewatchConsentRepository"), subtitleRepository = dep("subtitleRepository"),
            subtitleFileCache = dep("subtitleFileCache"), torrentService = dep("torrentService"),
            usenetSourceSettings = dep("usenetSourceSettings"), serverStreams = dep("serverStreams"),
            serverPlayback = dep("serverPlayback"), party = activity.partyRepository,
            profileManager = field(badgeStore, StreamBadgeSettingsDataStore::class.java, "profileManager") as ProfileManager,
            savedStateHandle = SavedStateHandle(args)
        )
    }

    private fun Stream.key() = addonName + (infoHash ?: url)

    /** The production loop with a different publication rule. */
    private suspend fun counterfactual(vm: StreamScreenViewModel, addons: Int, mode: Mode) {
        @Suppress("UNCHECKED_CAST")
        val state = field(vm, StreamScreenViewModel::class.java, "_uiState") as MutableStateFlow<StreamScreenUiState>
        val full = StreamScreenViewModel::class.java.getDeclaredField("streamFilterFullList").apply { isAccessible = true }
        fun publish(badged: List<Stream>) {
            val byKey = badged.associateBy { it.key() }
            state.update { s ->
                val groups = s.addonStreams.map { g -> g.copy(streams = g.streams.map { byKey[it.key()] ?: it }) }
                val all = groups.flattenInSearchOrder()
                val filtered = groupStreamsByProvider(all)
                full.set(vm, filtered)
                val end = s.filteredStreams.size.coerceAtLeast(100.coerceAtMost(filtered.size)).coerceAtMost(filtered.size)
                s.copy(addonStreams = groups, allStreams = all, filteredStreams = if (end >= filtered.size) filtered else filtered.subList(0, end))
            }
        }
        val done = HashSet<String>()
        var last = 0L
        while (done.size < addons) {
            val pending = state.first { s -> s.addonStreams.any { it.addonName !in done } }.addonStreams.filter { it.addonName !in done }
            val ready = ArrayList<Stream>()
            for (chunk in pending.flatMap { it.streams }.chunked(5)) {
                ready += presentation.apply(listOf(AddonStreams("", null, chunk))).first().streams
                if (mode == Mode.TIMED && System.nanoTime() - last > 250_000_000L) { publish(ready); ready.clear(); last = System.nanoTime() }
            }
            if (ready.isNotEmpty()) { publish(ready); last = System.nanoTime() }
            pending.forEach { done += it.addonName }
        }
    }

    // Main-thread meter; touched on the main thread only.
    private var start = 0L; private var busy = 0L; private var longest = 0L; private var over16 = 0; private var over32 = 0
    private var missed = 0; private var lastVsync = 0L; private var frames = false; private var cpu0 = 0L

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(ns: Long) {
            if (lastVsync != 0L) missed += (((ns - lastVsync) / 16_666_667.0 + 0.5).toInt() - 1).coerceAtLeast(0)
            lastVsync = ns
            if (frames) Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun stat(name: String) = Debug.getRuntimeStat(name)?.toLongOrNull() ?: 0

    private suspend fun sample(groups: List<AddonStreams>, c: Case, mode: Mode, minWindowMs: Long, tracer: CompositionTracer? = null): Sample {
        val expected = presentation.apply(groups).flatMap { it.streams }.map { it.badges }
        val gate = CompletableDeferred<Unit>()
        val store = ViewModelStore()
        val names = StreamScreenViewModel::class.java.getDeclaredField("badgedAddonNames").apply { isAccessible = true }
        val job = StreamScreenViewModel::class.java.getDeclaredField("streamBadgePresentationJob").apply { isAccessible = true }
        val vm = withContext(Dispatchers.Main) {
            viewModel(groups, gate).also { vm ->
                store.put("vm", vm)
                if (mode != Mode.PROD) names.set(vm, groups.mapTo(HashSet()) { it.addonName })
                activity.setContent {
                    NuvioTheme { StreamScreen(viewModel = vm, onBackPress = {}, onStreamSelected = {}, onAutoPlayResolved = {}) }
                }
            }
        }
        delay(900) // skeleton is up, enter animation is over
        Runtime.getRuntime().gc(); delay(60)
        val pubs = AtomicInteger(); val firstBadge = AtomicLong()
        val watcher = CoroutineScope(Dispatchers.Unconfined + Job())
        var lastList: Any? = null
        val top = LongArray(4); val sizes = intArrayOf(5, 10, 20, 50)
        var t0 = 0L
        watcher.launch {
            vm.uiState.collect { s ->
                if (s.filteredStreams !== lastList) { lastList = s.filteredStreams; pubs.incrementAndGet() }
                if (firstBadge.get() == 0L && s.filteredStreams.firstOrNull()?.badges?.isNotEmpty() == true) firstBadge.set(System.nanoTime())
                for (i in sizes.indices) if (top[i] == 0L && s.allStreams.size >= sizes[i]) {
                    if ((0 until sizes[i]).all { s.allStreams[it].badges.isNotEmpty() }) top[i] = System.nanoTime() else break
                }
            }
        }
        val alloc = stat("art.gc.bytes-allocated"); val gcs = stat("art.gc.gc-count")
        if (tracer != null) Composer.setTracer(tracer)
        withContext(Dispatchers.Main) {
            busy = 0; longest = 0; over16 = 0; over32 = 0; missed = 0; lastVsync = 0; start = 0; frames = true
            cpu0 = Debug.threadCpuTimeNanos()
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
        t0 = System.nanoTime()
        gate.complete(Unit)
        val other = if (mode == Mode.ONCE || mode == Mode.TIMED) watcher.launch(Dispatchers.Default) { counterfactual(vm, groups.size, mode) } else null
        val keys = if (c.scroll) watcher.launch(Dispatchers.IO) {
            delay(400)
            repeat(12) { runCatching { inst.sendKeyDownUpSync(KeyEvent.KEYCODE_DPAD_DOWN) }; delay(150) }
        } else null
        withTimeoutOrNull(120_000) {
            while (vm.uiState.value.addonStreams.size < groups.size) delay(2)
            when (mode) {
                Mode.PROD -> while ((names.get(vm) as Set<*>).size < groups.size || (job.get(vm) as Job?)?.isActive == true) delay(2)
                Mode.QUIET -> Unit
                else -> other!!.join()
            }
            Unit
        } ?: F.line("TIMEOUT", "mode" to mode)
        val done = System.nanoTime() - t0
        keys?.join()
        delay((minWindowMs - (System.nanoTime() - t0) / 1_000_000).coerceAtLeast(700))
        val result = withContext(Dispatchers.Main) {
            frames = false
            val s = vm.uiState.value
            Sample(busy, Debug.threadCpuTimeNanos() - cpu0, longest, over16, over32, missed, pubs.get(),
                if (firstBadge.get() == 0L) 0 else firstBadge.get() - t0, done, (System.nanoTime() - t0) / 1_000_000,
                (stat("art.gc.bytes-allocated") - alloc) / 1024, stat("art.gc.gc-count") - gcs,
                s.allStreams.map { it.stableKey() + it.badges.map { b -> b.name } }.hashCode(),
                top.map { if (it == 0L) 0 else it - t0 }, expected.indices.count { s.allStreams.getOrNull(it)?.badges != expected[it] })
        }
        if (tracer != null) Composer.setTracer(null)
        watcher.cancel()
        withContext(Dispatchers.Main) { activity.setContent { }; store.clear() }
        delay(120)
        return result
    }

    // One method per group of cases, so a run can take a part of them (CLASS#method) and parts can run side by side.
    @Test fun upTo500() = measure(Case(1, 50, false, 15, 3), Case(1, 500, false, 15, 2), Case(10, 500, false, 15, 2))
    @Test fun scroll500() = measure(Case(10, 500, true, 11, 1))
    @Test fun real1684() = measure(Case(1, 1684, false, 7, 1))
    @Test fun huge() = measure(Case(1, 3000, false, 7, 1), Case(10, 3000, false, 7, 1))
    @Test fun scrollHuge() = measure(Case(10, 3000, true, 5, 1))

    @Test fun lostBadgesOneAddon() = measure(Case(1, 50, false, 30, 2), Case(1, 500, false, 30, 1), lossOnly = true)
    @Test fun lostBadgesTenAddons() = measure(Case(10, 50, false, 30, 2), Case(10, 500, false, 30, 1), lossOnly = true)

    private fun measure(vararg cases: Case, lossOnly: Boolean = false) {
        inst.setInTouchMode(false)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        scenario.onActivity { activity = it }
        val dir = File(inst.targetContext.cacheDir, "bench-badges").apply { mkdirs() }
        repeat(40) { i ->
            File(dir, "b$i.png").outputStream().use {
                Bitmap.createBitmap(110, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff336699.toInt()) }.compress(Bitmap.CompressFormat.PNG, 90, it)
            }
        }
        runBlocking(Dispatchers.Default) {
            withContext(Dispatchers.Main) { activity.setContent { } }
            delay(8_000) // app startup work
            withContext(Dispatchers.Main) {
                val extras = MutableCreationExtras(activity.defaultViewModelCreationExtras)
                extras[DEFAULT_ARGS_KEY] = Bundle().apply { args.forEach { (k, v) -> putString(k, v) } }
                seed = ViewModelProvider(activity.viewModelStore, activity.defaultViewModelProviderFactory, extras)["seed", StreamScreenViewModel::class.java]
                seed.viewModelScope.cancel()
                Looper.getMainLooper().setMessageLogging { line ->
                    if (line.startsWith(">")) start = System.nanoTime() else if (start != 0L) {
                        val d = System.nanoTime() - start
                        busy += d; if (d > longest) longest = d
                        if (d > 16_666_667L) over16++
                        if (d > 32_000_000L) over32++
                    }
                }
            }
            badgeStore.setStreamBadgeRules(F.badgeRules(40, "file://" + dir.absolutePath))
            badgeStore.settings.first { it.rules.hasImport }
            F.line("env", "api" to android.os.Build.VERSION.SDK_INT, "cores" to Runtime.getRuntime().availableProcessors(), "focus" to activity.hasWindowFocus())
            for (c in cases) {
                val groups = F.groups(c.addons, c.n)
                if (lossOnly) {
                    val missing = List(c.warm + c.samples) { sample(groups, c, Mode.PROD, 0).missing }.drop(c.warm)
                    val hit = missing.filter { it > 0 }.sorted()
                    F.line("badge-loss", "addons" to c.addons, "n" to c.n, "searches" to missing.size, "searchesWithMissing" to hit.size,
                        "missingMedianWhenHit" to (hit.getOrNull(hit.size / 2) ?: 0), "missingMax" to (hit.lastOrNull() ?: 0), "missingTotal" to hit.sum())
                    continue
                }
                val runs = MODES.associateWith { ArrayList<Sample>() }
                repeat(c.warm + c.samples) { i ->
                    var window = 0L
                    for (mode in MODES) {
                        val s = sample(groups, c, mode, window)
                        if (mode == Mode.PROD) window = s.window
                        if (i >= c.warm) runs.getValue(mode) += s
                    }
                }
                val tag = arrayOf<Pair<String, Any?>>("addons" to c.addons, "n" to c.n, "scroll" to c.scroll)
                for ((mode, all) in runs) {
                    fun med(f: (Sample) -> Long) = F.median(all.map(f))
                    F.line("badge-ui", *tag, "mode" to mode, "samples" to all.size, "mainBusyMs" to F.ms(med { it.busy }), "mainCpuMs" to F.ms(med { it.cpu }),
                        "longestMs" to F.ms(med { it.longest }), "over16" to med { it.over16.toLong() }, "over32" to med { it.over32.toLong() },
                        "missedVsync" to med { it.missed.toLong() }, "lists" to med { it.pubs.toLong() }, "firstBadgeMs" to F.ms(med { it.firstBadge }),
                        "top5/10/20/50Ms" to (0..3).joinToString("/") { k -> F.ms(med { it.top[k] }) },
                        "allBadgedMs" to F.ms(med { it.done }), "windowMs" to med { it.window }, "allocKb" to med { it.allocKb }, "gcs" to med { it.gcs })
                }
                for ((a, b) in listOf(Mode.PROD to Mode.QUIET)) {
                    val pairs = runs.getValue(a).zip(runs.getValue(b))
                    fun diff(f: (Sample) -> Long) = pairs.map { (x, y) -> f(x) - f(y) }.sorted()
                    fun q(l: List<Long>) = "${F.ms(l[l.size / 2])}[${F.ms(l[l.size / 4])}..${F.ms(l[l.size * 3 / 4])}]"
                    F.line("badge-ui-diff", *tag, "pair" to "$a-$b", "mainBusyMs" to q(diff { it.busy }), "mainCpuMs" to q(diff { it.cpu }),
                        "over16" to diff { it.over16.toLong() }.let { it[it.size / 2] }, "over32" to diff { it.over32.toLong() }.let { it[it.size / 2] },
                        "missedVsync" to diff { it.missed.toLong() }.let { it[it.size / 2] })
                }
                F.line("badge-ui-same", *tag, "distinctResults" to runs.getValue(Mode.PROD).map { it.result }.distinct().size,
                    "searchesWithMissing" to runs.getValue(Mode.PROD).count { it.missing > 0 })
                for (mode in MODES) {
                    val counts = ConcurrentHashMap<String, Int>()
                    val tracer = object : CompositionTracer {
                        override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                            counts.merge(info.substringBefore(" (").substringAfterLast('.'), 1, Int::plus)
                        }
                        override fun traceEventEnd() = Unit
                        override fun isTraceInProgress() = true
                    }
                    sample(groups, c, mode, 0, tracer)
                    F.line("badge-ui-recompose", *tag, "mode" to mode, "all" to counts.values.sum(), "StreamScreen" to counts["StreamScreen"],
                        "RightStreamSection" to counts["RightStreamSection"], "StreamsList" to counts["StreamsList"], "StreamCard" to counts["StreamCard"],
                        "StreamBadgeChips" to counts["StreamBadgeChips"])
                }
            }
        }
        scenario.close()
    }
}
