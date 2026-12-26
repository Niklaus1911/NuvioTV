package com.nuvio.tv.core.plugin

import com.nuvio.tv.data.local.PluginDataStore
import com.nuvio.tv.domain.model.PluginRepository
import com.nuvio.tv.domain.model.ScraperInfo
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class PluginManagerDownloadTest {
    private val server = MockWebServer()
    private val dataStore = mockk<PluginDataStore>(relaxed = true)
    private val savedCode = Collections.synchronizedList(mutableListOf<Pair<String, String>>())
    private val savedLists = Collections.synchronizedList(mutableListOf<List<ScraperInfo>>())

    @After
    fun tearDown() = server.shutdown()

    @Test
    fun `scrapers download in parallel up to the limit and are saved in manifest order`() = runBlocking {
        val ids = (1..25).map { "s$it" }
        val inFlight = AtomicInteger()
        val peak = AtomicInteger()
        val firstFive = CountDownLatch(5)
        server.servePlugins(manifest(ids)) { request ->
            peak.accumulateAndGet(inFlight.incrementAndGet(), ::maxOf)
            firstFive.countDown()
            firstFive.await(2, TimeUnit.SECONDS)
            // Later scrapers answer first, so completion order differs from manifest order.
            Thread.sleep(50L - 2 * request.scraperId().drop(1).toInt() + 10)
            inFlight.decrementAndGet()
            MockResponse().setBody(request.scraperId())
        }

        manager(existing = emptyList()).refreshRepository("repo")

        assertEquals(5, peak.get())
        assertEquals(51, server.requestCount)
        assertEquals(ids.map { "repo:$it" to it }.toSet(), savedCode.toSet())
        assertEquals(ids.map { "repo:$it" }, savedLists.single().map { it.id })
    }

    @Test
    fun `scrapers that fail to download keep their old row and code`() = runBlocking {
        server.servePlugins(manifest(listOf("ok1", "missing", "oversized", "dropped", "ok2"))) { request ->
            when (request.scraperId()) {
                "missing" -> MockResponse().setResponseCode(404)
                "oversized" -> MockResponse().setHeader("Content-Length", 6 * 1024 * 1024)
                "dropped" -> MockResponse().setBody("x".repeat(200_000))
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                else -> MockResponse().setBody("new")
            }
        }
        val existing = listOf("ok1", "missing", "oversized", "dropped", "ok2").map { scraper("repo", it, enabled = it != "ok2") } +
            scraper("other", "x")

        manager(existing).refreshRepository("repo")

        assertEquals(setOf("repo:ok1" to "new", "repo:ok2" to "new"), savedCode.toSet())
        val saved = savedLists.single()
        assertEquals(
            listOf("repo:missing", "repo:oversized", "repo:dropped", "other:x", "repo:ok1", "repo:ok2"),
            saved.map { it.id },
        )
        assertEquals(existing.filter { it.id !in setOf("repo:ok1", "repo:ok2") }, saved.take(4))
        assertTrue(saved[4].enabled)
        assertFalse(saved[5].enabled)
    }

    @Test
    fun `the last of several scrapers with the same id wins`() = runBlocking {
        val manifest = """{"name":"Repo","version":"1","scrapers":[
            {"id":"a","name":"First","version":"1","filename":"slow.js","enabled":false},
            {"id":"b","name":"B","version":"1","filename":"b.js"},
            {"id":"a","name":"Last","version":"2","filename":"fast.js"}]}"""
        server.servePlugins(manifest) { request ->
            if (request.scraperId() == "slow") Thread.sleep(200)
            MockResponse().setBody(request.scraperId())
        }

        manager(existing = emptyList()).refreshRepository("repo")

        assertEquals(listOf("slow", "fast"), savedCode.filter { it.first == "repo:a" }.map { it.second })
        val saved = savedLists.single()
        assertEquals(listOf("B", "Last"), saved.map { it.name })
        assertEquals(listOf(true, false), saved.map { it.enabled })
    }

    @Test
    fun `cancelling a refresh starts no further requests and saves nothing more`() = runBlocking {
        val cancelled = CountDownLatch(1)
        val firstSaved = CountDownLatch(1)
        val firstPath = AtomicReference<String>()
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val ids = (1..15).map { "s$it" }
        // Every id is listed twice, so a cancelled scraper also has a next entry it must not start.
        server.servePlugins(manifest(ids + ids)) { request ->
            requests += "${request.method} ${request.path}"
            firstPath.compareAndSet(null, request.path)
            if (request.path != firstPath.get()) cancelled.await(10, TimeUnit.SECONDS)
            MockResponse().setBody("new")
        }
        val manager = manager(existing = emptyList(), onCodeSaved = { firstSaved.countDown() })

        val refresh = launch(Dispatchers.IO) { manager.refreshRepository("repo") }
        assertTrue(firstSaved.await(10, TimeUnit.SECONDS))
        refresh.cancel()
        cancelled.countDown()
        refresh.join()

        assertEquals(listOf("GET ${firstPath.get()}"), requests.filter { it.startsWith("GET") })
        assertTrue("$requests", requests.count { it.startsWith("HEAD") } <= 6)
        assertEquals(1, savedCode.size)
        assertTrue(savedLists.isEmpty())
        // The lock is free again for the next user action.
        manager.toggleScraper("repo:s1", false)
    }

    private fun manager(existing: List<ScraperInfo>, onCodeSaved: () -> Unit = {}): PluginManager {
        server.start()
        every { dataStore.repositories } returns flowOf(
            listOf(PluginRepository(id = "repo", name = "Repo", url = server.url("/manifest.json").toString())),
        )
        every { dataStore.scrapers } returns flowOf(existing)
        coEvery { dataStore.saveScraperCode(any(), any()) } coAnswers {
            savedCode += firstArg<String>() to secondArg<String>()
            onCodeSaved()
        }
        coEvery { dataStore.saveScrapers(any()) } coAnswers { savedLists += firstArg<List<ScraperInfo>>().toList() }
        return PluginManager(
            dataStore = dataStore,
            runtime = mockk(relaxed = true),
            pluginSyncService = mockk(relaxed = true),
            authManager = mockk(relaxed = true),
            externalRepoParser = mockk(relaxed = true),
            externalExtensionLoader = mockk(relaxed = true),
            externalExtensionRunner = mockk(relaxed = true),
        )
    }

    private fun manifest(ids: List<String>) = ids.withIndex().joinToString(
        prefix = """{"name":"Repo","version":"1","scrapers":[""",
        postfix = "]}",
    ) { (at, id) -> """{"id":"$id","name":"$id","version":"2","filename":"$at/$id.js"}""" }

    private fun scraper(repositoryId: String, id: String, enabled: Boolean = true) = ScraperInfo(
        id = "$repositoryId:$id",
        repositoryId = repositoryId,
        name = "Old $id",
        description = "",
        version = "1",
        filename = "$id.js",
        supportedTypes = listOf("movie"),
        enabled = enabled,
        manifestEnabled = true,
        logo = null,
        contentLanguage = emptyList(),
        formats = null,
    )
}

private fun RecordedRequest.scraperId() = path!!.substringAfterLast('/').removeSuffix(".js")

/** Answers by path instead of by arrival order, because scrapers are requested in parallel. */
internal fun MockWebServer.servePlugins(manifest: String, scraper: (RecordedRequest) -> MockResponse) {
    dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.path == "/manifest.json") return MockResponse().setBody(manifest)
            val response = scraper(request)
            // A HEAD answer has the headers of the GET answer, but no body.
            return if (request.method == "HEAD" && response.getBody() != null) {
                MockResponse().setHeader("Content-Length", response.getBody()!!.size)
            } else {
                response
            }
        }
    }
}
