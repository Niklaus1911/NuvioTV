package com.nuvio.tv.bench

import androidx.lifecycle.viewModelScope
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.core.poster.CustomPosterScreen
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.HomeLayout
import com.nuvio.tv.ui.screens.home.HomeViewModel
import com.nuvio.tv.ui.screens.home.loadAllCatalogsPipeline
import com.nuvio.tv.ui.screens.home.snapshotCatalogKeys
import kotlinx.coroutines.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import okhttp3.ResponseBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Test
import retrofit2.Converter
import retrofit2.Retrofit
import java.lang.reflect.Type
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class HomeLimitBenchTest {

    private class Peak {
        val now = AtomicInteger(); val max = AtomicInteger()
        fun <T> track(block: () -> T): T {
            max.accumulateAndGet(now.incrementAndGet(), ::maxOf)
            try { return block() } finally { now.decrementAndGet() }
        }
    }

    private fun countingApi(peak: Peak): AddonApi {
        val retrofit = NetworkModule.provideRetrofit(addonClient().onLoopback(), NetworkModule.provideMoshi())
        val factory = object : Converter.Factory() {
            override fun responseBodyConverter(type: Type, annotations: Array<out Annotation>, retrofit: Retrofit): Converter<ResponseBody, *> {
                val next = retrofit.nextResponseBodyConverter<Any>(this, type, annotations)
                return Converter<ResponseBody, Any> { body -> peak.track { next.convert(body) } }
            }
        }
        return NetworkModule.provideAddonApi(retrofit.newBuilder().apply { converterFactories().add(0, factory) }.build())
    }

    private data class Sample(val first: Long, val top4: Long, val all: Long, val parses: Int, val requests: Int, val rows: Int)

    /** Loads Home once; "good" rows are the ones not on a dead or broken host. */
    private suspend fun load(
        addons: (Net) -> List<Addon>, layout: HomeLayout, prefetch: Boolean = false, api: AddonApi, peak: Peak,
        limitMs: Long = 250_000, answer: (host: String, path: String) -> MockResponse
    ): Sample {
        Net { host, path, _ -> answer(host, path) }.use { net ->
            val list = addons(net)
            val repo = catalogRepository(api)
            val vm: HomeViewModel = withContext(Dispatchers.Main) { homeViewModel(repo) }
            vm._uiState.value = vm._uiState.value.copy(homeLayout = layout)
            peak.max.set(0)
            val start = System.nanoTime()
            if (prefetch) list.flatMap { a -> a.catalogs.map { a to it } }.take(12).forEach { (a, c) ->
                repo.prefetchCatalog(a.baseUrl, a.id, a.displayName, c.id, c.name, c.apiType, 100, false, CustomPosterScreen.HOME, 1)
            }
            withContext(Dispatchers.Main) {
                vm.loadAllCatalogsPipeline(list, installedAddonsLoaded = true)
                vm.loadAllPendingLazyCatalogs()
            }
            val goodKeys = list.filter { it.id.startsWith("good") }.flatMap { a -> a.catalogs.map { "${a.id}_movie_${it.id}" } }
            suspend fun waitFor(keys: List<String>, n: Int): Long {
                withTimeoutOrNull(limitMs) { while (vm.snapshotCatalogKeys().count { it in keys } < n) delay(1) } ?: return -1
                return msSince(start)
            }
            val first = waitFor(goodKeys, 1)
            val top = waitFor(goodKeys.take(4), minOf(4, goodKeys.size))
            val all = waitFor(goodKeys, goodKeys.size)
            val sample = Sample(first, top, all, peak.max.get(), net.count(), vm.snapshotCatalogKeys().size)
            withContext(Dispatchers.Main) { vm.viewModelScope.cancel() }
            return sample
        }
    }

    private fun report(name: String, samples: List<Sample>, vararg kv: Pair<String, Any>) = out(
        name, *kv, "n" to samples.size, "firstRowMs" to median(samples.map { it.first }), "top4Ms" to median(samples.map { it.top4 }),
        "allRowsMs" to median(samples.map { it.all }), "peakParses" to samples.maxOf { it.parses },
        "requests" to samples.map { it.requests }.distinct(), "rows" to samples.map { it.rows }.distinct()
    )

    private fun onMain(block: suspend CoroutineScope.() -> Unit) {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        Dispatchers.setMain(main)
        try { runBlocking(Dispatchers.IO) { block() } } finally { Dispatchers.resetMain(); main.close() }
    }

    @Test
    fun `addons that never answer`() = onMain {
        class Case(val name: String, val prefetch: Boolean = false, val dead: List<Int>, val answer: () -> MockResponse = ::hang)
        val slow = { json(catalogJson("9"), 10_000) }
        listOf(
            Case("silent", dead = listOf()), Case("silent", dead = listOf(3)), Case("silent", dead = listOf(9)),
            Case("silent", dead = listOf(2, 2)), Case("silent", dead = listOf(3, 3)), Case("silent", dead = listOf(3, 3, 3)),
            Case("silent", dead = listOf(1, 1, 1)), Case("silent", dead = listOf(2, 2, 2)),
            Case("silent", prefetch = true, dead = listOf(3)), Case("silent", prefetch = true, dead = listOf(9)),
            Case("answers-in-10s", dead = listOf(3), answer = slow), Case("answers-in-10s", dead = listOf(9), answer = slow),
            Case("http-500", dead = listOf(9), answer = { MockResponse().setResponseCode(500) }),
            Case("dropped-mid-body", dead = listOf(9), answer = { droppedMidBody(catalogJson("1")) }),
            Case("dropped-at-start", dead = listOf(9), answer = { MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START) }),
        ).map { case ->
            launch {
                val peak = Peak()
                val s = load(
                    addons = { net ->
                        case.dead.mapIndexed { i, n -> addon("dead$i", net.url("dead$i.test"), n) } + addon("good", net.url("good.test"), 6)
                    },
                    layout = HomeLayout.MODERN, prefetch = case.prefetch, api = countingApi(peak), peak = peak
                ) { host, path -> if (host.startsWith("dead")) case.answer() else json(catalogJson(path.hashCode().toString()), 100) }
                report("home-bad-addon", listOf(s), "case" to case.name, "badCatalogs" to case.dead, "prefetch" to case.prefetch)
            }
        }.joinAll()
    }

    @Test
    fun `healthy addons`() = onMain {
        class Case(val addons: Int, val catalogs: Int, val items: Int, val latencyMs: Long, val layout: HomeLayout, val n: Int)
        val cases = listOf(
            Case(1, 1, 100, 100, HomeLayout.MODERN, 15), Case(1, 6, 100, 100, HomeLayout.MODERN, 15),
            Case(4, 1, 100, 100, HomeLayout.MODERN, 15), Case(4, 3, 100, 100, HomeLayout.GRID, 15),
            Case(4, 3, 100, 300, HomeLayout.GRID, 15), Case(4, 3, 100, 0, HomeLayout.GRID, 15),
            Case(4, 3, 1000, 0, HomeLayout.GRID, 15), Case(10, 4, 100, 300, HomeLayout.GRID, 7),
        )
        val peak = Peak(); val api = countingApi(peak)
        for ((round, runs) in listOf(true, false).withIndex()) for (c in cases) {
            val bodies = (0 until c.addons * c.catalogs).associate { "/catalog/movie/good${it / c.catalogs}-c${it % c.catalogs + 1}.json" to catalogJson("$it", c.items) }
            val samples = List(if (runs) 3 else c.n) {
                load({ net -> (0 until c.addons).map { addon("good$it", net.url("good$it.test"), c.catalogs) } }, c.layout, api = api, peak = peak) { _, path ->
                    json(bodies.getValue(path), c.latencyMs)
                }
            }
            if (round == 1) report("home-healthy", samples, "addons" to c.addons, "catalogsEach" to c.catalogs, "items" to c.items,
                "latencyMs" to c.latencyMs, "layout" to c.layout)
        }
    }

    /** Every connection shares one slow link. */
    private class Link(private val bytesPerSec: Long, private val latencyMs: Long, private val body: (String) -> ByteArray) : AutoCloseable {
        val requests = AtomicInteger()
        private var freeAt = 0L
        /** Reserves the link for [n] bytes and returns when they have passed, so sleeps do not add up. */
        private fun send(n: Int) {
            val until = synchronized(this) { freeAt = maxOf(System.nanoTime(), freeAt) + n * 1_000_000_000L / bytesPerSec; freeAt }
            Thread.sleep(maxOf(0L, (until - System.nanoTime()) / 1_000_000))
        }
        private val pool = Executors.newCachedThreadPool()
        private val socket = java.net.ServerSocket(0, 200, java.net.InetAddress.getByName("127.0.0.1"))
        fun url(host: String) = "http://$host:${socket.localPort}"
        init {
            pool.execute { while (true) { val s = runCatching { socket.accept() }.getOrNull() ?: break; pool.execute { runCatching { serve(s) } } } }
        }
        private fun serve(s: java.net.Socket) = s.use {
            val reader = s.getInputStream().bufferedReader()
            val path = reader.readLine().split(' ')[1]
            while (!reader.readLine().isNullOrEmpty()) Unit
            requests.incrementAndGet()
            Thread.sleep(latencyMs)
            val bytes = body(path); val out = s.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            var at = 0
            while (at < bytes.size) {
                val n = minOf(1024, bytes.size - at)
                send(n); out.write(bytes, at, n); out.flush()
                at += n
            }
        }
        override fun close() { socket.close(); pool.shutdownNow() }
    }

    /** Requests every row at once and waits for the "good" ones; [during] runs next to the load. */
    private suspend fun rows(
        list: List<Addon>, layout: HomeLayout, api: AddonApi, prefetch: Boolean = false, ready: suspend () -> Unit = {}, during: suspend () -> Unit = {}
    ): Triple<Long, Long, Long> = coroutineScope {
        val repo = catalogRepository(api)
        val vm: HomeViewModel = withContext(Dispatchers.Main) { homeViewModel(repo) }
        vm._uiState.value = vm._uiState.value.copy(homeLayout = layout)
        ready()
        val start = System.nanoTime()
        if (prefetch) list.flatMap { a -> a.catalogs.map { a to it } }.take(if (layout == HomeLayout.GRID) 12 else 4).forEach { (a, c) ->
            repo.prefetchCatalog(a.baseUrl, a.id, a.displayName, c.id, c.name, c.apiType, 100, false, CustomPosterScreen.HOME, 1)
        }
        withContext(Dispatchers.Main) {
            vm.loadAllCatalogsPipeline(list, installedAddonsLoaded = true)
            vm.loadAllPendingLazyCatalogs()
        }
        val side = launch { during() }
        val good = list.filter { it.id.startsWith("good") }.flatMap { a -> a.catalogs.map { "${a.id}_movie_${it.id}" } }
        suspend fun waitFor(keys: List<String>, n: Int): Long {
            if (keys.isEmpty()) return -1
            withTimeoutOrNull(100_000) { while (vm.snapshotCatalogKeys().count { it in keys } < n) delay(2) } ?: return -1
            return msSince(start)
        }
        val result = Triple(waitFor(good, 1), waitFor(good.take(4), minOf(4, good.size)), waitFor(good, good.size))
        side.join()
        withContext(Dispatchers.Main) { vm.viewModelScope.cancel() }
        result
    }

    private fun sized(path: String, kb: Int): ByteArray {
        val json = catalogJson(path.hashCode().toString(), 100)
        return (json.dropLast(1) + ",\"pad\":\"" + "x".repeat(maxOf(0, kb * 1000 - json.length - 10)) + "\"}").toByteArray()
    }

    @Test
    fun `slow links`() = onMain {
        class Case(val kb: Int, val kbit: Int, val addons: Int, val catalogs: Int, val layout: HomeLayout, val prefetch: Boolean)
        val cases = listOf(500, 2000).flatMap { kbit -> listOf(37, 75, 150).flatMap { kb ->
            listOf(Case(kb, kbit, 4, 3, HomeLayout.GRID, false), Case(kb, kbit, 4, 3, HomeLayout.GRID, true), Case(kb, kbit, 4, 1, HomeLayout.MODERN, true))
        } }
        repeat(3) { round ->
            val building = AtomicInteger(cases.size); val go = CompletableDeferred<Unit>()
            cases.map { c ->
                launch {
                    val peak = Peak()
                    Link(c.kbit * 125L, 100) { sized(it, c.kb) }.use { link ->
                        val (first, top4, all) = rows((0 until c.addons).map { addon("good$it", link.url("good$it.test"), c.catalogs) }, c.layout, countingApi(peak), c.prefetch,
                            ready = { if (building.decrementAndGet() == 0) go.complete(Unit); go.await() })
                        out("home-link", "kbit" to c.kbit, "rowKb" to c.kb, "addons" to c.addons, "catalogsEach" to c.catalogs, "layout" to c.layout, "prefetch" to c.prefetch,
                            "round" to round, "firstRowMs" to first, "top4Ms" to top4, "allRowsMs" to all, "peakParses" to peak.max.get(), "requests" to link.requests.get())
                    }
                }
            }.joinAll()
            io.mockk.clearAllMocks(answers = false)
        }
    }

    /** How often the prefetch of 12 rows asks for one of the first four rows after the sixth request. */
    @Test
    fun `prefetch order`() = onMain {
        val api = countingApi(Peak())
        val order = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val late = mutableListOf<Int>()
        Net { _, path, _ -> order += path; json(catalogJson("1", 1), 15) }.use { net ->
            repeat(330) { round ->
                order.clear()
                val repo = catalogRepository(api)
                val list = (0 until 4).map { addon("good$it", net.url("good$it.test"), 3) }
                list.flatMap { a -> a.catalogs.map { a to it } }.forEach { (a, c) ->
                    repo.prefetchCatalog(a.baseUrl, a.id, a.displayName, c.id, c.name, c.apiType, 100, false, CustomPosterScreen.HOME, 1)
                }
                while (order.size < 12) delay(2)
                delay(20)
                val top = listOf("good0-c1", "good0-c2", "good0-c3", "good1-c1")
                if (round >= 30) late += order.toList().indexOfLast { p -> top.any { it in p } }
            }
        }
        out("prefetch-order", "n" to late.size, "topRowsLate" to late.count { it >= 6 }, "lastTopRowPosition" to late.average())
    }

    @Test
    fun `many silent or slow addons`() = onMain {
        val silent = listOf(0, 1, 2, 3, 6).flatMap { k -> listOf(false, true).map { prefetch ->
            launch {
                Net { host, path, _ -> if (host.startsWith("dead")) hang() else json(catalogJson(path.hashCode().toString()), 100) }.use { net ->
                    val list = (0 until k).map { addon("dead$it", net.url("dead$it.test"), 3) } + addon("good", net.url("good.test"), 6)
                    val (first, top4, all) = rows(list, HomeLayout.GRID, countingApi(Peak()), prefetch)
                    out("home-silent", "silentAddons" to k, "prefetch" to prefetch, "firstRowMs" to first, "top4Ms" to top4, "allRowsMs" to all)
                }
            }
        } }
        val slow = listOf(4 to 3, 10 to 4).map { (n, c) ->
            launch {
                val peak = Peak()
                Net { _, path, _ -> json(catalogJson(path.hashCode().toString()), 3_000) }.use { net ->
                    val (first, top4, all) = rows((0 until n).map { addon("good$it", net.url("good$it.test"), c) }, HomeLayout.GRID, countingApi(peak))
                    out("home-all-slow-3s", "addons" to n, "catalogsEach" to c, "firstRowMs" to first, "top4Ms" to top4, "allRowsMs" to all, "peakParses" to peak.max.get())
                }
            }
        }
        (silent + slow).joinAll()
    }

    /** Two addons under different paths of one host; that host's metadata is asked for while Home loads. */
    @Test
    fun `addons sharing a host`() = onMain {
        class Case(val name: String, val first: () -> MockResponse?, val second: () -> MockResponse?)
        listOf(
            Case("both-silent", ::hang, ::hang), Case("both-3s", { null }, { null }), Case("one-silent-one-healthy", ::hang) { json(catalogJson("1"), 100) },
        ).map { c ->
            launch {
                Net { _, path, _ ->
                    if ("/meta/" in path) json(metaJson("m"), 100)
                    else (if (path.startsWith("/a/")) c.first() else c.second()) ?: json(catalogJson(path.hashCode().toString()), 3_000)
                }.use { net ->
                    val api = countingApi(Peak())
                    var metaMs = -1L
                    val list = listOf(addon(if (c.name == "both-3s") "good0" else "dead0", net.url("one.test") + "/a", 3),
                        addon(if (c.name == "both-silent") "dead1" else "good1", net.url("one.test") + "/b", 3))
                    val (first, _, all) = rows(list, HomeLayout.GRID, api, during = {
                        delay(2_700)
                        val start = System.nanoTime()
                        runCatching { api.getMeta(net.url("one.test") + "/a/meta/movie/tt1.json") }
                        metaMs = msSince(start)
                    })
                    out("home-shared-host", "case" to c.name, "firstRowMs" to first, "allRowsMs" to all, "metaMs" to metaMs)
                }
            }
        }.joinAll()
    }

    /**
     * A slow link that carries everything: DNS, connect, TLS handshake, headers and bodies of all connections wait in one queue.
     * The queue holds [bufferKb]; every connection starts with ten packets in flight and doubles per round trip.
     */
    private class SharedLink(
        kbit: Int, rttMs: Long, private val http2: Boolean, private val bufferKb: Int = 64, thinkMs: Long = 100, body: (String) -> ByteArray
    ) : AutoCloseable {
        private val bytesPerSec = kbit * 125L
        private val half = rttMs * 500_000
        private var freeAt = 0L
        private val pool = Executors.newCachedThreadPool()
        /** Absolute time first, then insertion order, so the bytes of a connection never overtake each other. */
        private class Event(val ns: Long, val seq: Long, val run: () -> Unit) : java.util.concurrent.Delayed {
            override fun getDelay(unit: java.util.concurrent.TimeUnit) = unit.convert(ns - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS)
            override fun compareTo(other: java.util.concurrent.Delayed) = compareValuesBy(this, other as Event, { it.ns }, { it.seq })
        }
        private val events = java.util.concurrent.DelayQueue<Event>()
        private val eventSeq = java.util.concurrent.atomic.AtomicLong()
        private val names = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
        private val server = okhttp3.mockwebserver.MockWebServer().apply {
            serverSocketFactory = object : javax.net.ServerSocketFactory() {
                override fun createServerSocket() = object : java.net.ServerSocket() {
                    override fun accept(): java.net.Socket = super.accept().apply { sendBufferSize = 16_384 }
                }
                override fun createServerSocket(p: Int) = error("unused")
                override fun createServerSocket(p: Int, b: Int) = error("unused")
                override fun createServerSocket(p: Int, b: Int, a: java.net.InetAddress?) = error("unused")
            }
            useHttps(tls.socketFactory, false)
            protocols = if (http2) listOf(okhttp3.Protocol.HTTP_2, okhttp3.Protocol.HTTP_1_1) else listOf(okhttp3.Protocol.HTTP_1_1)
            dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) =
                    json(body(request.path.orEmpty()).decodeToString(), thinkMs)
            }
            start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        }
        private val listener = java.net.ServerSocket(0, 200, java.net.InetAddress.getByName("127.0.0.1"))
        fun url(host: String) = "https://$host:${listener.localPort}"

        /** Queues [n] bytes and returns when they have left the link. */
        private fun reserve(n: Int): Long {
            while (true) {
                val wait = synchronized(this) {
                    val now = System.nanoTime()
                    val tooFull = freeAt - now - bufferKb * 1000 * 1_000_000_000L / bytesPerSec
                    if (tooFull <= 0) { freeAt = maxOf(now, freeAt) + n * 1_000_000_000L / bytesPerSec; return freeAt }
                    tooFull
                }
                Thread.sleep(wait / 1_000_000 + 1)
            }
        }
        private fun at(ns: Long, block: () -> Unit) {
            events.put(Event(ns, eventSeq.incrementAndGet(), block))
        }
        val dns = object : okhttp3.Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                if (names.put(hostname, true) == null) Thread.sleep((reserve(200) + 2 * half - System.nanoTime()) / 1_000_000)
                return listOf(java.net.InetAddress.getByName("127.0.0.1"))
            }
        }
        init { pool.execute { runCatching { while (true) { val e = events.take(); runCatching(e.run) } } } }
        init { pool.execute { while (true) { val s = runCatching { listener.accept() }.getOrNull() ?: break; pool.execute { runCatching { connect(s) } } } } }

        private fun connect(client: java.net.Socket) {
            client.tcpNoDelay = true
            val connected = reserve(60) + 2 * half
            val upstream = java.net.Socket().apply { receiveBufferSize = 8_192; tcpNoDelay = true; connect(java.net.InetSocketAddress("127.0.0.1", server.port)) }
            val close = { runCatching { client.close() }; runCatching { upstream.close() }; Unit }
            pool.execute {
                runCatching {
                    val buf = ByteArray(4096)
                    while (true) {
                        val n = client.getInputStream().read(buf); if (n < 0) break
                        val data = buf.copyOf(n)
                        at(maxOf(System.nanoTime(), connected) + half) { upstream.getOutputStream().apply { write(data); flush() } }
                    }
                }
                at(System.nanoTime() + half, close)
            }
            val lock = Object(); var inFlight = 0; var window = 14_000
            runCatching {
                val buf = ByteArray(1_400)
                while (true) {
                    val n = upstream.getInputStream().read(buf); if (n < 0) break
                    val data = buf.copyOf(n)
                    synchronized(lock) { while (inFlight + n > window) lock.wait(); inFlight += n }
                    val sent = reserve(n)
                    at(sent + half) { client.getOutputStream().apply { write(data); flush() } }
                    at(sent + 2 * half) { synchronized(lock) { inFlight -= n; window = minOf(window + n, 256_000); lock.notifyAll() } }
                }
            }
            at(maxOf(System.nanoTime(), synchronized(this) { freeAt }) + half, close)
        }
        override fun close() { listener.close(); pool.shutdownNow(); runCatching { server.shutdown() } }
    }

    /** Open requests, running downloads and how long headers took, for one client. */
    private class Calls : okhttp3.EventListener() {
        private val started = java.util.concurrent.ConcurrentHashMap<okhttp3.Call, Long>()
        private val downloading = java.util.concurrent.ConcurrentHashMap.newKeySet<okhttp3.Call>()
        val open = AtomicInteger(); val downloads = AtomicInteger()
        val headerMs = java.util.concurrent.ConcurrentLinkedQueue<Long>()
        override fun callStart(call: okhttp3.Call) { started[call] = System.nanoTime(); open.accumulateAndGet(started.size, ::maxOf) }
        override fun responseHeadersEnd(call: okhttp3.Call, response: okhttp3.Response) {
            headerMs += msSince(started[call] ?: return)
            downloading += call; downloads.accumulateAndGet(downloading.size, ::maxOf)
        }
        override fun callEnd(call: okhttp3.Call) { started.remove(call); downloading.remove(call) }
        val failures = java.util.concurrent.ConcurrentLinkedQueue<String>()
        override fun callFailed(call: okhttp3.Call, ioe: java.io.IOException) {
            failures += "${call.request().url.host}${call.request().url.encodedPath} after ${msSince(started[call] ?: 0)}: $ioe cause ${ioe.cause}"
            callEnd(call)
        }
        fun unfinished() = started.map { (c, at) -> "${c.request().url.host}${c.request().url.encodedPath} open ${msSince(at)}" }
    }

    @Test
    fun `https on a shared slow link`() = onMain {
        class Case(val kb: Int, val kbit: Int, val rtt: Long, val addons: Int, val http2: Boolean, val bufferKb: Int = 64, val thinkMs: Long = 100)
        val cases = listOf(false, true).flatMap { h2 ->
            listOf(500, 2000).flatMap { kbit -> listOf(100L, 300L).flatMap { rtt -> listOf(75, 150).flatMap { kb -> listOf(4, 6).map { Case(kb, kbit, rtt, it, h2) } } } } +
                Case(150, 500, 300, 6, h2, bufferKb = 128) + Case(75, 500, 100, 4, h2, thinkMs = 3_000) + Case(150, 500, 100, 4, h2, thinkMs = 3_000)
        }
        class Row(val first: Long, val top4: Long, val all: Long, val calls: Calls)
        val results = java.util.concurrent.ConcurrentHashMap<Pair<Case, Boolean>, List<Row>>()
        for (round in 0 until 4) for (prefetch in listOf(true)) {
            val building = AtomicInteger(cases.size); val go = CompletableDeferred<Unit>()
            cases.map { c ->
                launch {
                    SharedLink(c.kbit, c.rtt, c.http2, c.bufferKb, c.thinkMs) { sized(it, c.kb) }.use { link ->
                        val calls = Calls()
                        val client = addonClient().newBuilder().dns(link.dns).eventListener(calls).build()
                        val (first, top4, all) = rows((0 until c.addons).map { addon("good$it", link.url("good$it.test"), 3) }, HomeLayout.GRID, addonApi(client), prefetch,
                            ready = { if (building.decrementAndGet() == 0) go.complete(Unit); go.await() })
                        if (round > 0) results.merge(c to prefetch, listOf(Row(first, top4, all, calls))) { a, b -> a + b }
                        if (all < 0) out("home-https-lost", "round" to round, "http2" to c.http2, "kbit" to c.kbit, "rtt" to c.rtt, "rowKb" to c.kb, "addons" to c.addons, "thinkMs" to c.thinkMs,
                            "answered" to calls.headerMs.size, "failures" to calls.failures.toList(), "unfinished" to calls.unfinished())
                        else calls.failures.firstOrNull()?.let { out("home-https-failure", "round" to round, "what" to it) }
                        client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll()
                    }
                }
            }.joinAll()
            io.mockk.clearAllMocks(answers = false)
        }
        for (prefetch in listOf(true)) for (c in cases) {
            val r = results.getValue(c to prefetch)
            out("home-https", "http2" to c.http2, "prefetch" to prefetch, "kbit" to c.kbit, "rtt" to c.rtt, "rowKb" to c.kb, "addons" to c.addons, "bufferKb" to c.bufferKb, "thinkMs" to c.thinkMs,
                "firstRowMs" to median(r.map { it.first }), "top4Ms" to median(r.map { it.top4 }), "allRowsMs" to median(r.map { it.all }),
                "openMax" to r.map { it.calls.open.get() }, "downloadsMax" to r.map { it.calls.downloads.get() },
                "headersOver2s" to r.map { x -> x.calls.headerMs.count { it > 2_000 } }, "headersMaxMs" to r.maxOf { it.calls.headerMs.max() },
                "firsts" to r.map { it.first }, "top4s" to r.map { it.top4 })
        }
    }

    /** Modern: four rows at once, then one more every [stepMs], as when stepping down slowly. */
    @Test
    fun `rows requested one after the other`() = onMain {
        listOf(1, 2, 3, 4, 6).flatMap { silent -> listOf(300L, 1_000L).map { stepMs ->
            launch {
                Net { host, path, _ -> if (host.startsWith("dead")) hang() else json(catalogJson(path.hashCode().toString()), 100) }.use { net ->
                    val list = (0 until silent).map { addon("dead$it", net.url("dead$it.test"), 3) } + addon("good", net.url("good.test"), 3)
                    val vm: HomeViewModel = withContext(Dispatchers.Main) { homeViewModel(catalogRepository(countingApi(Peak()))) }
                    vm._uiState.value = vm._uiState.value.copy(homeLayout = HomeLayout.MODERN)
                    withContext(Dispatchers.Main) { vm.loadAllCatalogsPipeline(list, installedAddonsLoaded = true) }
                    val keys = list.flatMap { a -> a.catalogs.map { "${a.id}_movie_${it.id}" } }
                    val start = System.nanoTime()
                    val waits = keys.drop(4).mapIndexed { i, key ->
                        delay(maxOf(0, (i + 1) * stepMs - msSince(start)))
                        withContext(Dispatchers.Main) { vm.requestLazyCatalogLoad(key) }
                        val asked = System.nanoTime()
                        if (!key.startsWith("good")) null else async {
                            withTimeoutOrNull(400_000) { while (key !in vm.snapshotCatalogKeys()) delay(2) } ?: return@async -1L
                            msSince(asked)
                        }
                    }.filterNotNull().awaitAll()
                    out("home-stepwise", "silentAddons" to silent, "stepMs" to stepMs, "goodRowWaitMs" to waits, "openMax" to net.count())
                    withContext(Dispatchers.Main) { vm.viewModelScope.cancel() }
                }
            }
        } }.joinAll()
    }

    private companion object {
        /** Certificate with many names, so the handshake is about as large as with a real chain (4 KB). */
        val tls: javax.net.ssl.SSLContext by lazy {
            val store = java.nio.file.Files.createTempDirectory("10wh-tls").resolve("k.p12").toFile()
            ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "a", "-keyalg", "RSA", "-keysize", "2048", "-storetype", "PKCS12",
                "-keystore", store.path, "-storepass", "password", "-dname", "CN=localhost",
                "-ext", "SAN=" + (0 until 120).joinToString(",") { "dns:name$it.addons.example" }).inheritIO().start().waitFor()
            val ks = java.security.KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, "password".toCharArray()) } }
            val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, "password".toCharArray()) }
            javax.net.ssl.SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        }
    }
}
