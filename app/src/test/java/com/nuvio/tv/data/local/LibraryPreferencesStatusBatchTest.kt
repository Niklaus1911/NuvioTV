package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.domain.model.LibraryStatusChange
import com.nuvio.tv.domain.model.LibrarySyncReducer
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibraryPreferencesStatusBatchTest {
    @get:Rule
    val folder = TemporaryFolder()

    @After
    fun tearDown() = unmockkObject(LibrarySyncReducer)

    @Test
    fun `library passes do not grow with the number of status changes`() = runBlocking {
        val one = passesFor(changeCount = 1)
        val many = passesFor(changeCount = 40)

        assertTrue("no passes counted", one > 0)
        assertEquals(one, many)
    }

    @Test
    fun `reports a change only when a status was stored`() = runBlocking {
        val preferences = libraryPreferences("result")
        preferences.applyRemoteSnapshot(PROFILE, listOf(item(0)), 1L)

        assertFalse(preferences.applyStatusChanges(emptyList(), PROFILE))
        assertFalse(preferences.applyStatusChanges(listOf(change(9)), PROFILE))
        assertTrue(preferences.applyStatusChanges(listOf(change(0)), PROFILE))
        assertFalse(preferences.applyStatusChanges(listOf(change(0)), PROFILE))
    }

    private suspend fun passesFor(changeCount: Int): Int {
        val preferences = libraryPreferences("library_$changeCount")
        preferences.applyRemoteSnapshot(PROFILE, List(40, ::item), 1L)
        var passes = 0
        mockkObject(LibrarySyncReducer)
        every { LibrarySyncReducer.sanitize(any()) } answers {
            passes += 1
            callOriginal()
        }
        assertTrue(preferences.applyStatusChanges(List(changeCount, ::change), PROFILE))
        unmockkObject(LibrarySyncReducer)

        val stored = preferences.getSyncState(PROFILE)
        assertEquals(changeCount, stored.items.count { it.status == TrackingListStatus.COMPLETED })
        assertEquals(changeCount, stored.pendingUpsertKeys.size)
        assertEquals(changeCount.toLong(), stored.mutationRevision)
        return passes
    }

    private fun libraryPreferences(name: String): LibraryPreferences {
        val store = PreferenceDataStoreFactory.create { folder.root.resolve("$name.preferences_pb") }
        val factory = mockk<ProfileDataStoreFactory> { every { get(any(), any()) } returns store }
        return LibraryPreferences(factory, mockk(relaxed = true))
    }

    private fun change(index: Int) = LibraryStatusChange("tt$index", "movie", TrackingListStatus.COMPLETED, 10L)

    private fun item(index: Int) = SavedLibraryItem(
        id = "tt$index",
        type = "movie",
        name = "Title $index",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null,
        addedAt = 1L
    )

    private companion object {
        const val PROFILE = 1
    }
}
