package com.nuvio.tv.bench

import android.graphics.Bitmap
import android.os.Debug
import android.util.Log
import android.view.Choreographer
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nuvio.tv.MainActivity
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.repository.CatalogRepositoryImpl
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.ContentType
import com.nuvio.tv.domain.model.HomeLayout
import com.nuvio.tv.ui.screens.home.HomeScreen
import com.nuvio.tv.ui.screens.home.HomeUiState
import com.nuvio.tv.ui.screens.home.HomeViewModel
import com.nuvio.tv.ui.screens.home.loadAllCatalogsPipeline
import com.nuvio.tv.ui.screens.home.observeModernHomePresentationPipeline
import com.nuvio.tv.ui.screens.home.snapshotCatalogKeys
import com.nuvio.tv.ui.theme.NuvioTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.ResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Converter
import retrofit2.Retrofit
import java.io.ByteArrayOutputStream
import java.lang.reflect.Type
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** Home on a weak device: real HomeViewModel (Hilt), real repository, Moshi and OkHttp, one loopback address per addon. */
@RunWith(AndroidJUnit4::class)
class HomeLimitInstrTest {

    private class Server : AutoCloseable {
        @Volatile var latencyMs = 0L
        @Volatile var bytesPerSec = 0L // shared by all connections, 0 = unlimited
        @Volatile var answer: (host: String, path: String) -> ByteArray? = { _, _ -> null }
        private val link = ReentrantLock(true)
        private val pool = Executors.newCachedThreadPool()
        private val socket = ServerSocket(0, 200, InetAddress.getByName("0.0.0.0"))
        val port get() = socket.localPort

        init { thread(isDaemon = true) { while (true) { val s = runCatching { socket.accept() }.getOrNull() ?: break; pool.execute { runCatching { serve(s) } } } } }

        private fun serve(s: Socket) {
            val reader = s.getInputStream().bufferedReader()
            val path = reader.readLine().split(' ')[1]
            var host = ""
            while (true) { val l = reader.readLine(); if (l.isNullOrEmpty()) break; if (l.startsWith("Host:", true)) host = l.substring(5).trim().substringBefore(':') }
            val body = answer(host, path)
            if (body == null) { s.getInputStream().read(); return } // silent until the client gives up
            if (path.startsWith("/catalog")) Thread.sleep(latencyMs)
            s.use {
                val out = s.getOutputStream()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                if (bytesPerSec == 0L) out.write(body) else {
                    var at = 0
                    while (at < body.size) {
                        val n = minOf(2048, body.size - at)
                        link.withLock { Thread.sleep(n * 1000L / bytesPerSec); out.write(body, at, n); out.flush() }
                        at += n
                    }
                }
                out.flush()
            }
        }

        override fun close() { socket.close(); pool.shutdownNow() }
    }

    private val parsing = AtomicInteger()
    private val peakParsing = AtomicInteger()

    private val api by lazy {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val client = NetworkModule.provideAddonPermissiveOkHttpClient(context, NetworkModule.provideOkHttpClient(context))
        val counting = object : Converter.Factory() {
            override fun responseBodyConverter(type: Type, annotations: Array<out Annotation>, retrofit: Retrofit): Converter<ResponseBody, *> {
                val next = retrofit.nextResponseBodyConverter<Any>(this, type, annotations)
                return Converter<ResponseBody, Any> { body ->
                    val now = parsing.incrementAndGet()
                    synchronized(peakParsing) { if (now > peakParsing.get()) peakParsing.set(now) }
                    try { next.convert(body) } finally { parsing.decrementAndGet() }
                }
            }
        }
        NetworkModule.provideAddonApi(NetworkModule.provideRetrofit(client, NetworkModule.provideMoshi()).newBuilder()
            .apply { converterFactories().add(0, counting) }.build())
    }

    private class Case(
        val name: String, val addons: Int, val catalogs: Int, val items: Int, val latencyMs: Long, val layout: HomeLayout,
        val bytesPerSec: Long = 0, val ui: Boolean = false, val silentFirst: Int = 0, val n: Int = 15, val warm: Int = 3
    )

    private class Sample(val first: Long, val top4: Long, val all: Long, val parses: Int, val heapKb: Long, val allocKb: Long,
        val gcs: Long, val gcMs: Long, val worstFrameMs: Long, val lateFrames: Int, val cpuMs: Long, val order: Int)

    private fun stat(name: String) = Debug.getRuntimeStat(name)?.toLongOrNull() ?: -1
    private fun used() = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } / 1024

    private fun catalog(id: String, items: Int, port: Int) = buildString {
        append("{\"metas\":[")
        for (i in 0 until items) {
            if (i > 0) append(',')
            append("{\"id\":\"tt$id$i\",\"type\":\"movie\",\"name\":\"Title $id $i\",\"poster\":\"http://127.0.0.200:$port/img/$id-${i % 12}.jpg\",")
            append("\"description\":\"${"lorem ipsum ".repeat(20)}\",\"releaseInfo\":\"2024\",\"genres\":[\"Drama\"]}")
        }
        append("]}")
    }.toByteArray()

    private suspend fun sample(activity: MainActivity, server: Server, c: Case, key: String): Sample {
        val addons = (0 until c.addons + if (c.silentFirst > 0) 1 else 0).map { i ->
            val silent = c.silentFirst > 0 && i == 0
            val id = if (silent) "dead" else "good$i"
            Addon(id = id, name = id, version = "1", description = null, logo = null,
                baseUrl = "http://127.0.0.${if (silent) 250 else i + 2}:${server.port}",
                catalogs = (1..if (silent) c.silentFirst else c.catalogs).map { CatalogDescriptor(ContentType.MOVIE, id = "$id-c$it", name = "$id-c$it") },
                types = listOf(ContentType.MOVIE), resources = listOf(AddonResource("catalog", listOf("movie"), null)), idPrefixes = emptyList())
        }
        val good = addons.filter { it.id != "dead" }.flatMap { a -> a.catalogs.map { "${a.id}_movie_${it.id}" } }
        val vm = withContext(Dispatchers.Main) {
            ViewModelProvider(activity)[key, HomeViewModel::class.java].also { vm ->
                // Only the catalog pipeline runs: no default addons, account or Continue Watching traffic.
                vm.viewModelScope.coroutineContext.cancelChildren()
                HomeViewModel::class.java.getDeclaredField("catalogRepository").apply { isAccessible = true }.set(
                    vm, CatalogRepositoryImpl(activity.applicationContext, api, vm.layoutPreferenceDataStore, vm.serverCatalog, MutableStateFlow(1)))
                vm.startupGracePeriodActive = false
                vm._initialCwResolved.value = true
                vm._uiState.value = HomeUiState(homeLayout = c.layout, layoutPreferencesReady = true, isLoading = true)
                vm.observeModernHomePresentationPipeline()
                if (c.ui) activity.setContent {
                    NuvioTheme { HomeScreen(viewModel = vm, onNavigateToDetail = { _, _, _ -> }, onContinueWatchingDetails = {}) }
                }
            }
        }
        if (c.ui) delay(700)
        Runtime.getRuntime().gc(); System.runFinalization(); Runtime.getRuntime().gc(); delay(50)
        peakParsing.set(0)
        val base = used(); var top = base; var sampling = true
        val sampler = thread { while (sampling) { top = maxOf(top, used()); Thread.sleep(2) } }
        val alloc = stat("art.gc.bytes-allocated"); val gcs = stat("art.gc.gc-count"); val gcMs = stat("art.gc.gc-time")
        var worst = 0L; var late = 0; var last = 0L; var frames = true
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(ns: Long) {
                val now = System.nanoTime()
                if (last != 0L) { val gap = (now - last) / 1_000_000; if (gap > worst) worst = gap; if (gap > 34) late++ }
                last = now
                if (frames) Choreographer.getInstance().postFrameCallback(this)
            }
        }
        val cpu = android.os.Process.getElapsedCpuTime()
        withContext(Dispatchers.Main) { Choreographer.getInstance().postFrameCallback(cb) }
        val start = System.nanoTime()
        withContext(Dispatchers.Main) {
            vm.loadAllCatalogsPipeline(addons, installedAddonsLoaded = true)
            vm.loadAllPendingLazyCatalogs()
        }
        suspend fun waitFor(keys: List<String>): Long {
            withTimeoutOrNull(200_000) { while (!vm.snapshotCatalogKeys().containsAll(keys)) delay(2) } ?: return -1
            return (System.nanoTime() - start) / 1_000_000
        }
        withTimeoutOrNull(200_000) { while (vm.snapshotCatalogKeys().none { it in good }) delay(2) }
        val first = (System.nanoTime() - start) / 1_000_000
        val top4 = waitFor(good.take(4))
        val all = waitFor(good)
        val parses = peakParsing.get()
        if (c.ui || c.silentFirst == 0) delay(if (c.ui) 800 else 350) // the last publish
        sampling = false; sampler.join()
        val order = vm._uiState.value.catalogRows.map { r -> r.catalogId + r.items.size + r.items.firstOrNull()?.id }.hashCode()
        val result = Sample(first, top4, all, parses, top - base, (stat("art.gc.bytes-allocated") - alloc) / 1024,
            stat("art.gc.gc-count") - gcs, stat("art.gc.gc-time") - gcMs, worst, late, android.os.Process.getElapsedCpuTime() - cpu, order)
        withContext(Dispatchers.Main) { frames = false; if (c.ui) activity.setContent { }; vm.viewModelScope.cancel() }
        return result
    }

    private val g = HomeLayout.GRID
    private val m = HomeLayout.MODERN

    @Test
    fun healthy() = run(
        Case("warm-up", 4, 3, 100, 20, g, n = 1, warm = 15),
        Case("one-addon", 1, 4, 100, 100, m), Case("four-addons", 4, 1, 100, 100, m),
        Case("4x3", 4, 3, 100, 100, g), Case("4x3-no-latency", 4, 3, 100, 0, g),
        Case("4x3-1000-items", 4, 3, 1000, 0, g, n = 11), Case("10x4", 10, 4, 100, 100, g, n = 11),
        Case("four-addons-2Mbit", 4, 1, 100, 100, m, bytesPerSec = 250_000), Case("4x3-2Mbit", 4, 3, 100, 100, g, bytesPerSec = 250_000, n = 7),
    )

    /** Every addon answers, but slower than the stall limit. */
    @Test
    fun slow() = run(
        Case("slow-warm-up", 4, 3, 100, 20, g, n = 1, warm = 6),
        Case("4x3-3s", 4, 3, 100, 3_000, g, n = 3, warm = 0), Case("4x3-3s-1000-items", 4, 3, 1000, 3_000, g, n = 3, warm = 0),
        Case("10x4-3s", 10, 4, 100, 3_000, g, n = 1, warm = 0),
        Case("four-addons-0.5Mbit", 4, 1, 100, 100, m, bytesPerSec = 62_500, n = 3, warm = 0),
        Case("4x3-0.5Mbit", 4, 3, 100, 100, g, bytesPerSec = 62_500, n = 3, warm = 0),
        Case("four-addons-0.5Mbit-75KB", 4, 1, 210, 100, m, bytesPerSec = 62_500, n = 3, warm = 0),
        Case("4x3-0.5Mbit-75KB", 4, 3, 210, 100, g, bytesPerSec = 62_500, n = 3, warm = 0),
        Case("4x3-0.5Mbit-150KB", 4, 3, 420, 100, g, bytesPerSec = 62_500, n = 1, warm = 0),
    )

    @Test
    fun ui() = run(
        Case("ui-warm-up", 4, 3, 100, 20, m, ui = true, n = 1, warm = 4),
        Case("ui-modern-4x3", 4, 3, 100, 100, m, ui = true), Case("ui-grid-4x3", 4, 3, 100, 100, g, ui = true),
    )

    @Test
    fun silent() = run(
        Case("silent-warm-up", 2, 3, 100, 20, m, n = 1, warm = 4),
        Case("silent-addon", 2, 3, 100, 100, m, silentFirst = 3, n = 1, warm = 0),
        Case("ui-silent-addon", 2, 3, 100, 100, m, silentFirst = 3, ui = true, n = 1, warm = 0),
    )

    private fun run(vararg cases: Case) {
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        lateinit var activity: MainActivity
        scenario.onActivity { activity = it }
        val jpg = ByteArrayOutputStream().also {
            Bitmap.createBitmap(300, 450, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff336699.toInt()) }.compress(Bitmap.CompressFormat.JPEG, 90, it)
        }.toByteArray()
        runBlocking(Dispatchers.Default) {
            withContext(Dispatchers.Main) { activity.setContent { } }
            delay(8_000) // app startup work
            Server().use { server ->
                for (c in cases) {
                    val bodies = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
                    server.latencyMs = c.latencyMs; server.bytesPerSec = c.bytesPerSec
                    server.answer = { host, path ->
                        when {
                            host == "127.0.0.250" -> null
                            path.startsWith("/img") -> jpg
                            else -> bodies.getOrPut(path) { catalog(Integer.toHexString(path.hashCode()), c.items, server.port) }
                        }
                    }
                    val all = List(c.warm + c.n) { sample(activity, server, c, "${c.name}-$it") }.drop(c.warm)
                    fun med(f: (Sample) -> Long) = all.map(f).sorted()[all.size / 2]
                    Log.i("10WH", "10WH|emu-home|case=${c.name}|n=${all.size}|firstRowMs=${med { it.first }}|top4Ms=${med { it.top4 }}|allRowsMs=${med { it.all }}" +
                        "|peakParses=${all.maxOf { it.parses }}|heapPeakKb=${med { it.heapKb }}|heapPeakMaxKb=${all.maxOf { it.heapKb }}|allocKb=${med { it.allocKb }}" +
                        "|gcs=${med { it.gcs }}|gcMs=${med { it.gcMs }}|worstFrameMs=${med { it.worstFrameMs }}|lateFrames=${med { it.lateFrames.toLong() }}|cpuMs=${med { it.cpuMs }}" +
                        "|orders=${all.map { it.order }.distinct()}")
                }
            }
        }
        scenario.close()
    }
}
