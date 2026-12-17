package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.nuvio.tv.TestPreferencesStore
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.PosterShape
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.async
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class LibraryPreferencesTest {
    @get:Rule
    val mainDispatcher = com.nuvio.tv.MainDispatcherRule()

    @Test
    fun `observeItems ignores unrelated preference edits`() = runTest {
        val store = TestPreferencesStore()
        val preferences = libraryPreferences(store)
        assertEquals(emptyList<SavedLibraryItem>(), preferences.observeItems(1).first())
        val nextEmission = async { preferences.observeItems(1).take(2).toList() }

        store.edit { values ->
            values[stringPreferencesKey("library_sort_option")] = "title_asc"
            values[stringPreferencesKey("library_last_selected_list")] = "watchlist"
            values[stringPreferencesKey("library_last_selected_type")] = "movie"
            values[longPreferencesKey("library_delta_cursor")] = 42L
            values[longPreferencesKey("library_mutation_revision")] = 3L
        }
        yield()

        assertEquals(false, nextEmission.isCompleted)
        nextEmission.cancel()
    }

    @Test
    fun `observeItems emits sanitized items when item or pending delete values change`() = runTest {
        val store = TestPreferencesStore()
        val preferences = libraryPreferences(store)
        val item = SavedLibraryItem(
            id = "movie-1", type = "movie", name = "Movie", poster = null,
            posterShape = PosterShape.POSTER, background = null, description = null,
            releaseInfo = null, imdbRating = null, genres = emptyList(), addonBaseUrl = null
        )
        assertEquals(emptyList<SavedLibraryItem>(), preferences.observeItems(1).first())
        val itemEmissions = async { preferences.observeItems(1).take(2).toList() }

        store.edit { values ->
            values[stringSetPreferencesKey("library_items")] = setOf(Gson().toJson(item))
        }
        assertEquals(listOf(emptyList(), listOf(item)), itemEmissions.await())

        val deleteEmission = async { preferences.observeItems(1).take(2).toList() }
        store.edit { values ->
            values[stringSetPreferencesKey("library_pending_deletes")] = setOf(
                Gson().toJson(LibrarySyncKey(contentId = item.id, contentType = item.type))
            )
        }
        assertEquals(listOf(item), deleteEmission.await().first())
        assertEquals(emptyList<SavedLibraryItem>(), preferences.observeItems(1).first())
    }

    private fun libraryPreferences(store: TestPreferencesStore): LibraryPreferences {
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns store
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        return LibraryPreferences(factory, profileManager)
    }
}
