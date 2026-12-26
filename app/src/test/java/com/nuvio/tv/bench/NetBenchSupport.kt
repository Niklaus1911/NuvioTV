package com.nuvio.tv.bench

import android.content.Context
import com.nuvio.tv.core.di.NetworkModule
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.model.AddonResource
import com.nuvio.tv.domain.model.CatalogDescriptor
import com.nuvio.tv.domain.model.ContentType
import io.mockk.every
import io.mockk.mockk
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import java.net.InetAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue

/** One server for every host: production clients keep their settings, only DNS points at loopback. */
class Net(private val handler: (host: String, path: String, body: String) -> MockResponse) : AutoCloseable {
    data class Hit(val host: String, val path: String, val atNs: Long)

    val hits = ConcurrentLinkedQueue<Hit>()
    val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val host = request.getHeader("Host").orEmpty().substringBefore(':')
                val path = request.path.orEmpty()
                hits += Hit(host, path, System.nanoTime())
                return handler(host, path, request.body.readUtf8())
            }
        }
        start(InetAddress.getByName("127.0.0.1"), 0)
    }
    val port get() = server.port
    fun url(host: String) = "http://$host:$port"
    fun count(predicate: (Hit) -> Boolean = { true }) = hits.count(predicate)
    override fun close() { runCatching { server.shutdown() } }
}

val loopback = object : Dns {
    override fun lookup(hostname: String) = listOf(InetAddress.getByName("127.0.0.1"))
}

fun OkHttpClient.onLoopback(): OkHttpClient = newBuilder().dns(loopback).build()

fun cacheContext(): Context = mockk<Context>(relaxed = true) {
    every { cacheDir } returns Files.createTempDirectory("10wh").toFile()
    every { getString(any()) } returns "text"
}

fun addonClient(): OkHttpClient = cacheContext().let { c ->
    NetworkModule.provideAddonPermissiveOkHttpClient(c, NetworkModule.provideOkHttpClient(c))
}

fun addonApi(client: OkHttpClient = addonClient().onLoopback()): AddonApi =
    NetworkModule.provideAddonApi(NetworkModule.provideRetrofit(client, NetworkModule.provideMoshi()))

fun json(body: String, delayMs: Long = 0): MockResponse = MockResponse().setBody(body)
    .setHeader("Content-Type", "application/json").setHeadersDelay(delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)

fun hang(): MockResponse = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

fun droppedMidBody(body: String): MockResponse = json(body).setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)

fun addon(
    id: String,
    base: String,
    catalogs: Int = 0,
    resources: List<String> = listOf("stream", "meta", "catalog")
) = Addon(
    id = id, name = id, version = "1", description = null, logo = null, baseUrl = base,
    catalogs = (1..catalogs).map { CatalogDescriptor(ContentType.MOVIE, id = "$id-c$it", name = "$id-c$it") },
    types = listOf(ContentType.MOVIE, ContentType.SERIES),
    resources = resources.map { AddonResource(it, listOf("movie", "series"), listOf("tt")) },
    idPrefixes = listOf("tt")
)

fun catalogJson(prefix: String, items: Int = 100) = buildString {
    append("{\"metas\":[")
    for (i in 0 until items) {
        if (i > 0) append(',')
        append("{\"id\":\"tt$prefix$i\",\"type\":\"movie\",\"name\":\"Title $i\",\"poster\":\"https://img.example/$i.jpg\",")
        append("\"description\":\"${"lorem ipsum ".repeat(20)}\",\"releaseInfo\":\"2024\",\"genres\":[\"Drama\"]}")
    }
    append("]}")
}

fun metaJson(name: String) = "{\"meta\":{\"id\":\"tt1\",\"type\":\"movie\",\"name\":\"$name\"}}"

fun out(name: String, vararg kv: Pair<String, Any>) =
    println("10WH|$name|" + kv.joinToString("|") { "${it.first}=${it.second}" })

fun msSince(ns: Long) = (System.nanoTime() - ns) / 1_000_000
fun median(v: List<Long>) = v.sorted()[v.size / 2]
