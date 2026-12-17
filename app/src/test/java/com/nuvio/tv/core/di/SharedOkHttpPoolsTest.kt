package com.nuvio.tv.core.di

import android.content.Context
import com.nuvio.tv.core.sync.SyncClientIdentity
import com.nuvio.tv.data.local.ProfileDataStore
import com.nuvio.tv.data.mdblist.MdbListConfiguration
import com.nuvio.tv.data.mediaserver.AndroidServerPersistence
import java.lang.reflect.Modifier
import java.nio.file.Files
import java.util.Collections
import java.util.IdentityHashMap
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedOkHttpPoolsTest {

    @Test
    fun `DI API clients share pools while preserving client policies`() {
        val cacheDirectory = Files.createTempDirectory("shared-okhttp-pools-").toFile()
        try {
            val context = mockk<Context>()
            every { context.cacheDir } returns cacheDirectory
            val dispatcher = NetworkModule.provideSharedOkHttpDispatcher()
            val connectionPool = NetworkModule.provideSharedOkHttpConnectionPool()
            val primary = NetworkModule.provideOkHttpClient(context, dispatcher, connectionPool)
            val addon = NetworkModule.provideAddonPermissiveOkHttpClient(context, primary)
            val trakt = NetworkModule.provideTraktOkHttpClient(primary)
            val custom = NetworkModule.provideCustomServerAuthHttpClient(dispatcher, connectionPool)
            val directDebrid = NetworkModule.provideDirectDebridOkHttpClient(dispatcher, connectionPool)
            val simkl = NetworkModule.provideSimklOkHttpClient(dispatcher, connectionPool)
            val mdbList = MdbListModule.http(
                MdbListConfiguration("client", "test"),
                dispatcher,
                connectionPool
            )
            val mediaServer = MediaServerModule.repository(
                mockk<AndroidServerPersistence>(relaxed = true),
                mockk<SyncClientIdentity>(relaxed = true),
                mockk<ProfileDataStore>(relaxed = true).also {
                    every { it.activeProfileId } returns flowOf(1)
                },
                dispatcher,
                connectionPool
            )

            val clients = buildList {
                add(primary)
                add(addon)
                add(trakt)
                add(custom)
                add(directDebrid)
                add(simkl)
                addAll(findClients(mdbList))
                mediaServer.providers.forEach { addAll(findClients(it)) }
            }.distinct()

            assertEquals("Expected all six standalone and derived API clients", 11, clients.size)
            clients.forEach {
                assertSame(dispatcher, it.dispatcher)
                assertSame(connectionPool, it.connectionPool)
            }

            assertNotNull(primary.cache)
            assertNotNull(addon.cache)
            assertNotEquals(primary.cache, addon.cache)
            assertEquals(null, custom.cache)
            assertEquals(null, directDebrid.cache)
            assertEquals(null, simkl.cache)

            assertEquals(30_000, primary.connectTimeoutMillis)
            assertEquals(60_000, primary.readTimeoutMillis)
            assertEquals(30_000, custom.connectTimeoutMillis)
            assertEquals(60_000, custom.readTimeoutMillis)
            assertEquals(30_000, directDebrid.connectTimeoutMillis)
            assertEquals(30_000, directDebrid.readTimeoutMillis)
            assertEquals(30_000, simkl.connectTimeoutMillis)
            assertEquals(60_000, simkl.readTimeoutMillis)
            val mdbListClient = findClients(mdbList).single()
            assertEquals(null, mdbListClient.cache)
            assertEquals(15_000, mdbListClient.connectTimeoutMillis)
            assertEquals(30_000, mdbListClient.readTimeoutMillis)
            assertEquals(45_000, mdbListClient.callTimeoutMillis)
            mediaServer.providers.forEach { provider ->
                val client = findClients(provider).single()
                assertEquals(null, client.cache)
                assertEquals(15_000, client.connectTimeoutMillis)
                assertEquals(30_000, client.readTimeoutMillis)
                assertEquals(45_000, client.callTimeoutMillis)
                assertTrue(client.interceptors.isEmpty())
            }

            assertTrue(primary.interceptors.isNotEmpty())
            assertTrue(custom.interceptors.isNotEmpty())
            assertTrue(directDebrid.interceptors.isNotEmpty())
            assertEquals(3, primary.interceptors.size)
            assertEquals(1, primary.networkInterceptors.size)
            assertEquals(2, custom.interceptors.size)
            assertEquals(2, directDebrid.interceptors.size)
            assertEquals(0, simkl.interceptors.size)
            assertTrue(mdbListClient.interceptors.isEmpty())
            assertEquals(primary.interceptors.size, addon.interceptors.size)
            assertEquals(primary.interceptors.size + 1, trakt.interceptors.size)
            assertNotEquals(primary.hostnameVerifier, addon.hostnameVerifier)
        } finally {
            cacheDirectory.deleteRecursively()
        }
    }

    private fun findClients(root: Any): List<OkHttpClient> {
        val clients = mutableListOf<OkHttpClient>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun visit(value: Any?) {
            if (value == null || !visited.add(value)) return
            if (value is OkHttpClient) {
                clients += value
                return
            }
            if (!value.javaClass.name.startsWith("com.nuvio.tv")) return
            var type: Class<*>? = value.javaClass
            while (type != null) {
                type.declaredFields.forEach { field ->
                    if (field.isSynthetic || Modifier.isStatic(field.modifiers) ||
                        field.type.isPrimitive || field.type == String::class.java
                    ) return@forEach
                    field.isAccessible = true
                    visit(field.get(value))
                }
                type = type.superclass
            }
        }

        visit(root)
        return clients
    }
}
