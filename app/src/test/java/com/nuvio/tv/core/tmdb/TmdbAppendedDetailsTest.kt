package com.nuvio.tv.core.tmdb

import com.nuvio.tv.data.remote.api.TmdbApi
import com.nuvio.tv.domain.model.ContentType
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/** Credits and alternative titles, which arrive with the title details. */
class TmdbAppendedDetailsTest {
    private val server = MockWebServer()
    private val requests = ConcurrentLinkedQueue<String>()
    private val movieAndSeries = listOf(ContentType.MOVIE, ContentType.SERIES)
    private var alternativeTitles: String? = null
    private var credits: String? = null
    private var detailsStatus = 200

    @Before
    fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val path = url.encodedPath
                requests += path
                val appended = url.queryParameter("append_to_response").orEmpty().split(',').mapNotNull { name ->
                    val value = if (name == "alternative_titles") alternativeTitles else credits.takeIf { name.endsWith("credits") }
                    value?.let { ",\"$name\":$it" }
                }.joinToString("")
                return when {
                    path.endsWith("/alternative_titles") -> MockResponse().setBody(alternativeTitles ?: "{}")
                    path.endsWith("credits") -> MockResponse().setBody(credits ?: "{}")
                    // Without a trailer the service asks again for an English one.
                    path.endsWith("/videos") ->
                        MockResponse().setBody("""{"id":10,"results":[{"key":"abcdefghijk","site":"YouTube"}]}""")
                    path.endsWith("/10") ->
                        MockResponse().setResponseCode(detailsStatus).setBody("""{"id":10,"title":"Title","overview":"Text"$appended}""")
                    else -> MockResponse().setBody("""{"id":10}""")
                }
            }
        }
        server.start()
    }

    @After
    fun tearDown() = server.shutdown()

    private fun fetch(type: ContentType) = runBlocking {
        val api = Retrofit.Builder()
            .baseUrl(server.url("/"))
            .addConverterFactory(MoshiConverterFactory.create(Moshi.Builder().add(KotlinJsonAdapterFactory()).build()))
            .build()
            .create(TmdbApi::class.java)
        TmdbMetadataService(api).fetchEnrichment("10", type)
    }

    @Test
    fun `credits and alternative titles come with the details`() {
        for ((type, key) in listOf(ContentType.MOVIE to "titles", ContentType.SERIES to "results")) {
            requests.clear()
            credits = """{"cast":[
                {"id":3,"name":"Third","character":"C","roles":[{"character":"C","episode_count":1}]},
                {"id":1,"name":"First","character":"A","roles":[{"character":"A","episode_count":9}]},
                {"id":2,"name":" ","character":"B"}],
                "crew":[{"id":4,"name":"Writer","job":"Writer","jobs":[{"job":"Writer","episode_count":1}]}]}"""
            alternativeTitles = """{"$key":[
                {"iso_3166_1":"IT","title":" Titolo ","type":""},
                {"iso_3166_1":"US","title":"  ","type":""},
                {"iso_3166_1":"US","type":"no title"},
                {"iso_3166_1":"JP","title":"タイトル","type":""},
                {"iso_3166_1":"FR","title":"Titolo","type":""}]}"""

            val enrichment = fetch(type)
            assertEquals(listOf("Third" to "C", "First" to "A"), enrichment?.castMembers?.map { it.name to it.character })
            assertEquals(listOf("Writer"), enrichment?.writer)
            assertEquals(listOf("Titolo", "タイトル", "Titolo"), enrichment?.alternativeTitles)
            // Four leave one of OkHttp's five slots per host to "More like this".
            assertEquals("$type: $requests", 4, requests.size)
        }
    }

    @Test
    fun `missing or malformed alternative titles do not fail the enrichment`() {
        val malformed = listOf(
            null, "null", "{}", "[]", "\"text\"", "7", """{"titles":{}}""", """{"titles":[1,null,"x",[]]}""",
            """{"titles":[{"title":{}}]}""", """{"success":false,"status_code":34,"status_message":"Not found"}"""
        )
        for (type in movieAndSeries) for (value in malformed) {
            alternativeTitles = value
            val enrichment = fetch(type)
            assertEquals("$type $value", "Title", enrichment?.localizedTitle)
            assertEquals("$type $value", emptyList<String>(), enrichment?.alternativeTitles)
        }
    }

    @Test
    fun `missing credits leave the rest of the title data`() {
        for (type in movieAndSeries) for (value in listOf(null, "null", "{}", """{"success":false,"status_code":34}""")) {
            credits = value
            val enrichment = fetch(type)
            assertEquals("$type $value", "Title", enrichment?.localizedTitle)
            assertEquals("$type $value", 0, enrichment?.castMembers?.size)
        }
    }

    @Test
    fun `malformed credits give no title data`() {
        for (type in movieAndSeries) for (value in listOf("[]", "\"text\"", """{"cast":{}}""", """{"cast":[{"id":"x"}]}""")) {
            credits = value
            assertNull("$type $value", fetch(type))
        }
    }

    @Test
    fun `failed details keep what the other requests returned`() {
        detailsStatus = 500
        credits = """{"cast":[{"id":1,"name":"First"}]}"""
        for (type in movieAndSeries) {
            val enrichment = fetch(type)
            assertNotNull("$type", enrichment)
            assertNull("$type", enrichment?.localizedTitle)
            assertEquals("$type", 1, enrichment?.trailers?.size)
            assertEquals("$type", 0, enrichment?.castMembers?.size)
        }
    }
}
