package com.nuvio.tv.core.player

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.nuvio.tv.core.usenet.UsenetEngineUrls
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SubtitleFileCacheTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val inFlight = AtomicInteger()
    private val mostInFlight = AtomicInteger()
    private val server = MockWebServer()
    private val dnsAnswer = CountDownLatch(1)
    private val dnsAsked = CountDownLatch(2)
    private val client = OkHttpClient.Builder()
        .readTimeout(20, TimeUnit.SECONDS)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname != "slow.test") return Dns.SYSTEM.lookup(hostname)
                dnsAsked.countDown()
                dnsAnswer.await(20, TimeUnit.SECONDS)
                return Dns.SYSTEM.lookup(server.hostName)
            }
        })
        .build()
    private val cache by lazy {
        SubtitleFileCache(
            mockk<Context> {
                every { cacheDir } returns folder.root
                every { packageName } returns "test"
            },
            client,
        )
    }

    @Before
    fun setUp() {
        mockkStatic(FileProvider::class)
        every { FileProvider.getUriForFile(any(), any(), any()) } answers {
            val path = thirdArg<File>().path
            mockk<Uri> { every { this@mockk.toString() } returns path }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                if ("hang" in path) return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
                if ("missing" in path) return MockResponse().setResponseCode(404)
                if ("dropped" in path) {
                    return MockResponse().setBody("x".repeat(100_000)).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                mostInFlight.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
                // The first subtitle answers last, so finishing order differs from the requested order.
                Thread.sleep(if (path.startsWith("/0")) 400 else 50)
                inFlight.decrementAndGet()
                return MockResponse().setBody("body of $path")
            }
        }
        server.start()
    }

    @After
    fun tearDown() {
        unmockkStatic(FileProvider::class)
        server.shutdown()
    }

    private fun filesOnDisk() =
        File(folder.root, "subtitles").walk().filter { it.isFile }.map { it.path }.toList()

    private fun subtitle(path: String, name: String = "English - Addon") =
        SubtitleInput(url = server.url(path).toString(), name = name, lang = "eng")

    @Test
    fun `downloads in parallel and keeps every subtitle in order`() = runBlocking {
        val inputs = (0 until 20).map { subtitle("/$it.srt") }

        val cached = cache.cacheSubtitles(inputs).orEmpty()

        assertEquals((0 until 20).map { "body of /$it.srt" }, cached.map { File(it.url).readText() })
        assertTrue("in flight: $mostInFlight", mostInFlight.get() in 2..6)
        assertTrue(cached.all { File(it.url).name.startsWith("eng_English_-_Addon_") && it.name == "English - Addon" })

        // The next launch replaces the files of this one.
        val next = cache.cacheSubtitles(inputs.take(1)).orEmpty()
        assertEquals(next.map { it.url }, filesOnDisk())
    }

    @Test
    fun `skips failed subtitles and passes Usenet subtitles through`() = runBlocking {
        UsenetEngineUrls.remember(1)
        val usenet = subtitle("/").copy(url = "http://127.0.0.1:1/subtitle/${"a".repeat(48)}/en.srt")
        val longName = subtitle("/last.vtt", name = "n".repeat(300))

        val cached = cache.cacheSubtitles(
            // "/1.srt" shares its name with the failing ones, which must not delete its file.
            listOf(subtitle("/missing"), usenet, subtitle("/1.srt"), subtitle("/dropped"), subtitle("/").copy(url = "not a url"), longName)
        ).orEmpty()

        assertEquals(listOf(usenet.name, "English - Addon", longName.name), cached.map { it.name })
        assertEquals(usenet.url, cached.first().url)
        assertEquals("body of /1.srt", File(cached[1].url).readText())
        val file = File(cached.last().url)
        assertEquals("body of /last.vtt", file.readText())
        assertTrue(file.name, file.extension == "vtt" && file.name.length <= 120)
        assertEquals(cached.drop(1).map { it.url }.toSet(), filesOnDisk().toSet())
        assertNull(cache.cacheSubtitles(listOf(subtitle("/missing"))))
    }

    @Test
    fun `a list too long for the launch intent keeps the wanted subtitles first`() = runBlocking {
        UsenetEngineUrls.remember(1)
        fun list(size: Int, name: String) = (0 until size).map {
            val lang = when { it >= size - 20 -> "pol"; it >= size - 40 -> "ger"; else -> "eng" }
            SubtitleInput("http://127.0.0.1:1/subtitle/${"a".repeat(48)}/$it.srt", name, lang)
        }

        val typical = list(297, "Portuguese (Brazil) - OpenSubtitles v3")
        assertEquals(typical, cache.cacheSubtitles(typical))

        val long = list(1_000, "n".repeat(100))
        val selected = long[900]
        val cached = cache.cacheSubtitles(long, preferredLanguages = listOf("pl", "de"), selectedUrl = selected.url).orEmpty()

        assertEquals(long.takeLast(40), cached.takeLast(40))
        assertEquals(selected, cached[cached.size - 41])
        assertEquals(long.take(cached.size - 41), cached.dropLast(41))
        // Three links, two names and a file name each, at two bytes a character; Android 9 delivers about 500 KB.
        assertTrue(cached.sumOf { 2 * (3 * it.url.length + 3 * it.name.length + it.lang.length) } < 400 * 1024)
        assertTrue("kept ${cached.size}", cached.size > 150)
    }

    @Test
    fun `a hanging server does not outlast the timeout`() = runBlocking {
        val start = System.nanoTime()

        val cached = withTimeoutOrNull(1_000) {
            cache.cacheSubtitles(listOf(subtitle("/1.srt"), subtitle("/hang"), subtitle("/2.srt")))
        }

        assertNull(cached)
        val tookMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 10_000)
        assertEquals(0, client.dispatcher.runningCallsCount())
    }

    @Test
    fun `an older launch does not touch the files of the next one`() = runBlocking {
        val slow = subtitle("/old.srt").let { it.copy(url = it.url.replace(server.hostName, "slow.test")) }
        val older = List(2) { launch(Dispatchers.Default) { cache.cacheSubtitles(listOf(slow)) } }
        assertTrue(dnsAsked.await(10, TimeUnit.SECONDS))
        older.first().cancel()

        val next = cache.cacheSubtitles(listOf(subtitle("/new.srt"))).orEmpty()
        dnsAnswer.countDown()
        older.joinAll()

        assertEquals("body of /new.srt", File(next.single().url).readText())
        assertEquals(next.map { it.url }, filesOnDisk())
    }
}
