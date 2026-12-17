package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBehaviorHints
import com.nuvio.tv.domain.model.StreamDebridCacheState
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalDebridAvailabilityServiceTest {
    @Test
    fun `markChecking marks local torrent streams when cache provider is active`() = runTest {
        val service = service()
        val direct = stream(url = "https://example.com/video.mkv", infoHash = null)
        val torrent = stream(infoHash = "ABC123")

        val result = service.markChecking(listOf(group(listOf(direct, torrent))))
        val streams = result.single().streams

        assertNull(streams[0].debridCacheStatus)
        assertEquals(StreamDebridCacheState.CHECKING, streams[1].debridCacheStatus?.state)
        assertEquals(DebridProviders.TORBOX_ID, streams[1].debridCacheStatus?.providerId)
    }

    @Test
    fun `annotateCachedAvailability marks cached and not cached local torrents`() = runTest {
        val localDebridService = mockk<LocalDebridService>()
        coEvery {
            localDebridService.checkCached(any(), any())
        } returns mapOf(
            "abc123" to LocalDebridCachedItem(name = "cached.mkv", size = 123L)
        )
        val service = service(localDebridService)
        val cached = stream(name = "Cached", infoHash = "ABC123")
        val notCached = stream(name = "Not cached", infoHash = "DEF456")

        val result = service.annotateCachedAvailability(listOf(group(listOf(cached, notCached))))
        val streams = result.single().streams

        assertEquals(StreamDebridCacheState.CACHED, streams[0].debridCacheStatus?.state)
        assertEquals("cached.mkv", streams[0].debridCacheStatus?.cachedName)
        assertEquals(123L, streams[0].debridCacheStatus?.cachedSize)
        assertEquals(StreamDebridCacheState.NOT_CACHED, streams[1].debridCacheStatus?.state)
    }

    @Test
    fun `annotateCachedAvailability marks unknown when provider check fails`() = runTest {
        val localDebridService = mockk<LocalDebridService>()
        coEvery {
            localDebridService.checkCached(any(), any())
        } returns null
        val service = service(localDebridService)

        val result = service.annotateCachedAvailability(listOf(group(listOf(stream(infoHash = "ABC123")))))
        val status = result.single().streams.single().debridCacheStatus

        assertEquals(StreamDebridCacheState.UNKNOWN, status?.state)
        assertEquals(DebridProviders.TORBOX_ID, status?.providerId)
    }

    @Test
    fun `search session batches missing hashes and coalesces overlapping hashes across groups`() = runTest {
        val localDebridService = mockk<LocalDebridService>()
        coEvery { localDebridService.checkCached(any(), any()) } answers {
            val requested = secondArg<List<String>>()
            buildMap {
                if ("abc123" in requested) {
                    put("abc123", LocalDebridCachedItem("cached.mkv", 123L))
                }
                if ("ghi789" in requested) {
                    put("ghi789", LocalDebridCachedItem("extra.mkv", 456L))
                }
            }
        }
        val service = service(localDebridService)
        val session = service.newSession(this)

        val results = coroutineScope {
            listOf("Addon A", "Addon B", "Addon C").map { addonName ->
                async {
                    session.annotateCachedAvailability(
                        listOf(
                            group(addonName, listOf(stream(infoHash = "ABC123"), stream(infoHash = "DEF456")))
                        )
                    ).single()
                }
            }.awaitAll()
        }
        val partialOverlap = session.annotateCachedAvailability(
            listOf(group("Addon D", listOf(stream(infoHash = "DEF456"), stream(infoHash = "GHI789"))))
        ).single()

        assertEquals(3, results.size)
        assertEquals(List(3) { StreamDebridCacheState.CACHED }, results.map { it.streams[0].debridCacheStatus?.state })
        assertEquals(List(3) { StreamDebridCacheState.NOT_CACHED }, results.map { it.streams[1].debridCacheStatus?.state })
        assertEquals(StreamDebridCacheState.NOT_CACHED, partialOverlap.streams[0].debridCacheStatus?.state)
        assertEquals(StreamDebridCacheState.CACHED, partialOverlap.streams[1].debridCacheStatus?.state)
        coVerify(exactly = 1) { localDebridService.checkCached(any(), listOf("abc123", "def456")) }
        coVerify(exactly = 1) { localDebridService.checkCached(any(), listOf("ghi789")) }
        coVerify(exactly = 2) { localDebridService.checkCached(any(), any()) }
    }

    @Test
    fun `search session does not retain availability across searches`() = runTest {
        val localDebridService = mockk<LocalDebridService>()
        coEvery { localDebridService.checkCached(any(), any()) } returns emptyMap()
        val service = service(localDebridService)
        val group = group(listOf(stream(infoHash = "ABC123")))

        service.newSession(this).annotateCachedAvailability(listOf(group))
        service.newSession(this).annotateCachedAvailability(listOf(group))

        coVerify(exactly = 2) { localDebridService.checkCached(any(), listOf("abc123")) }
    }

    @Test
    fun `search session isolates provider lookup failure as unknown`() = runTest {
        val localDebridService = mockk<LocalDebridService>()
        coEvery { localDebridService.checkCached(any(), any()) } throws IllegalStateException("boom")
        val service = service(localDebridService)

        val result = service.newSession(this).annotateCachedAvailability(
            listOf(group(listOf(stream(infoHash = "ABC123"))))
        )

        assertEquals(StreamDebridCacheState.UNKNOWN, result.single().streams.single().debridCacheStatus?.state)
    }

    @Test
    fun `a later addon retries an unknown lookup in the same session`() = runTest {
        val provider = mockk<LocalDebridService>()
        var attempts = 0
        coEvery { provider.checkCached(any(), listOf("abc123")) } coAnswers {
            if (++attempts == 1) null else mapOf("abc123" to LocalDebridCachedItem("cached.mkv", 123L))
        }
        val session = service(provider).newSession(this)
        suspend fun lookup(name: String) = session.annotateCachedAvailability(
            listOf(group(name, listOf(stream(infoHash = "ABC123"))))
        ).single().streams.single().debridCacheStatus?.state

        assertEquals(StreamDebridCacheState.UNKNOWN, lookup("A"))
        assertEquals(StreamDebridCacheState.CACHED, lookup("B"))
        assertEquals(StreamDebridCacheState.CACHED, lookup("C"))
        assertEquals(2, attempts)
    }

    private fun service(
        localDebridService: LocalDebridService = mockk(relaxed = true)
    ): LocalDebridAvailabilityService {
        val dataStore = mockk<DebridSettingsDataStore>()
        every { dataStore.settings } returns flowOf(
            DebridSettings(
                enabled = true,
                torboxApiKey = "tb_token"
            )
        )
        return LocalDebridAvailabilityService(dataStore, localDebridService)
    }

    private fun group(streams: List<Stream>): AddonStreams = group("Addon", streams)

    private fun group(addonName: String, streams: List<Stream>): AddonStreams =
        AddonStreams(
            addonName = addonName,
            addonLogo = null,
            streams = streams
        )

    private fun stream(
        name: String = "Torrent",
        url: String? = null,
        infoHash: String? = "ABC123"
    ): Stream =
        Stream(
            name = name,
            title = name,
            description = null,
            url = url,
            ytId = null,
            infoHash = infoHash,
            fileIdx = null,
            externalUrl = null,
            behaviorHints = StreamBehaviorHints(
                notWebReady = null,
                bingeGroup = null,
                countryWhitelist = null,
                proxyHeaders = null,
                filename = "$name.mkv"
            ),
            addonName = "Addon",
            addonLogo = null
        )
}
