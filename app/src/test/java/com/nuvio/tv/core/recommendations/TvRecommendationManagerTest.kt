package com.nuvio.tv.core.recommendations

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.net.Uri
import android.util.Log
import androidx.tvprovider.media.tv.TvContractCompat.WatchNextPrograms
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.domain.model.WatchProgress
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test

class TvRecommendationManagerTest {

    private val resolver: ContentResolver = mockk(relaxed = true)
    private val context: Context = mockk(relaxed = true)

    @Before
    fun setUp() {
        mockkStatic(Log::class)
        every { Log.w(any(), any<String>(), any()) } returns 0
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } returns mockk(relaxed = true)
        mockkStatic(ContentUris::class)
        every { ContentUris.withAppendedId(any(), any()) } returns mockk(relaxed = true)
        every { ContentUris.parseId(any()) } returns 500L
        every { context.contentResolver } returns resolver
        every { context.packageManager } returns mockk<PackageManager> {
            every { hasSystemFeature(PackageManager.FEATURE_LEANBACK) } returns true
        }
    }

    @After
    fun tearDown() = unmockkAll()

    @Test
    fun `one Watch Next scan serves every row of a sync`() = runBlocking {
        val rows = listOf("wn_tt1" to 1L, "wn_gone" to 9L, "wn_tt2" to 2L, "wn_tt1" to 3L, "other" to 4L)
        every { resolver.query(any(), any(), null, null, null) } answers { cursor(rows) }

        manager().updateWatchNext(listOf("tt1", "tt2", "tt3").map(::progress))

        verify(exactly = 1) { resolver.query(any(), isNull(inverse = true), null, null, null) }
        verify(exactly = 2) { resolver.update(any(), any(), null, null) }
        verify(exactly = 1) { resolver.insert(any(), any()) }
        verify(exactly = 1) { resolver.delete(any(), null, null) }
        listOf(1L, 2L, 9L).forEach { verify(exactly = 1) { ContentUris.withAppendedId(any(), it) } }
        verify(exactly = 0) { ContentUris.withAppendedId(any(), 3L) }
    }

    @Test
    fun `a failed scan looks each row up instead of inserting it again`() = runBlocking {
        var queries = 0
        every { resolver.query(any(), any(), null, null, null) } answers {
            if (queries++ == 0) null else cursor(listOf("wn_tt1" to 1L, "wn_tt2" to 2L))
        }

        manager().updateWatchNext(listOf("tt1", "tt2").map(::progress))

        verify(exactly = 2) { resolver.update(any(), any(), null, null) }
        verify(exactly = 0) { resolver.insert(any(), any()) }
        verify(exactly = 0) { resolver.delete(any(), null, null) }
    }

    @Test
    fun `first sync of a process writes only the rows whose stored values differ`() = runBlocking {
        every { resolver.query(any(), isNull(inverse = true), null, null, null) } answers {
            cursor(listOf("wn_tt1" to 1L, "wn_tt2" to 2L))
        }
        mockkConstructor(ContentValues::class)
        every { anyConstructed<ContentValues>().valueSet() } returns
            mutableMapOf<String, Any?>("title" to "Title").entries
        val stored = listOf(1L to "Title", 2L to "Old title")
        every { resolver.query(any(), null, null, null, null) } answers {
            var idx = -1
            mockk(relaxed = true) {
                every { columnNames } returns arrayOf("_id", "title")
                every { moveToNext() } answers { ++idx < stored.size }
                every { getLong(0) } answers { stored[idx].first }
                every { getString(1) } answers { stored[idx].second }
            }
        }

        manager().updateWatchNext(listOf("tt1", "tt2").map(::progress))

        verify(exactly = 0) { ContentUris.withAppendedId(any(), 1L) }
        verify(exactly = 1) { ContentUris.withAppendedId(any(), 2L) }
        verify(exactly = 1) { resolver.update(any(), any(), null, null) }
        verify(exactly = 0) { resolver.insert(any(), any()) }
    }

    private fun manager() = TvRecommendationManager(
        context,
        ProgramBuilder(context),
        mockk<LayoutPreferenceDataStore> {
            every { customPosterUrlPattern } returns flowOf("")
            every { customPosterEnabledScreens } returns flowOf(emptySet())
        }
    )

    private fun cursor(rows: List<Pair<String, Long>>) = mockk<Cursor>(relaxed = true) {
        var idx = -1
        every { moveToNext() } answers { ++idx < rows.size }
        every { getColumnIndex(WatchNextPrograms._ID) } returns 0
        every { getColumnIndexOrThrow(WatchNextPrograms._ID) } returns 0
        every { getColumnIndex(WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID) } returns 1
        every { getColumnIndexOrThrow(WatchNextPrograms.COLUMN_INTERNAL_PROVIDER_ID) } returns 1
        every { getLong(0) } answers { rows[idx].second }
        every { getString(1) } answers { rows[idx].first }
    }

    private fun progress(id: String) = WatchProgress(
        contentId = id, contentType = "movie", name = id, poster = null, backdrop = null, logo = null,
        videoId = id, season = null, episode = null, episodeTitle = null,
        position = 300_000L, duration = 5_400_000L, lastWatched = 1L
    )
}
