package com.nuvio.tv.data.repository

import android.content.Context
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Real addon client: a catalog that is still downloading is not treated like one that never answers. */
class CatalogRepositorySlowDownloadTest {

    @get:Rule
    val cacheFolder = TemporaryFolder()

    @Test
    fun `slow downloads do not start more downloads on the same link`() {
        val context = mockk<Context>(relaxed = true) { every { cacheDir } returns cacheFolder.root }
        val client = NetworkModule.provideAddonPermissiveOkHttpClient(context, NetworkModule.provideOkHttpClient(context))
        val repository = CatalogRepositoryImpl(
            context = context,
            api = NetworkModule.provideAddonApi(NetworkModule.provideRetrofit(client, NetworkModule.provideMoshi())),
            layoutPreferenceDataStore = mockk<LayoutPreferenceDataStore> {
                every { customPosterUrlPattern } returns flowOf("")
                every { customPosterEnabledScreens } returns flowOf(emptySet())
            },
            serverCatalog = mockk(relaxed = true),
            elapsedRealtimeMs = { 0L }
        )
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                // Headers at once, then a body that takes ten seconds.
                override fun dispatch(request: RecordedRequest) = MockResponse()
                    .setBody(" ".repeat(1_000))
                    .throttleBody(10, 100, TimeUnit.MILLISECONDS)
            }
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            for (host in listOf("localhost", "127.0.0.1")) repeat(2) { index ->
                repository.prefetchCatalog(
                    addonBaseUrl = "http://$host:${server.port}",
                    addonId = host,
                    addonName = host,
                    catalogId = "cat$index",
                    catalogName = "cat$index",
                    type = "movie"
                )
            }

            repeat(3) { assertNotNull(server.takeRequest(10, TimeUnit.SECONDS)) }
            assertNull("A fourth download started", server.takeRequest(3, TimeUnit.SECONDS))
            repository.clearPrefetchedCatalogs()
        }
        client.dispatcher.executorService.shutdown()
    }
}
