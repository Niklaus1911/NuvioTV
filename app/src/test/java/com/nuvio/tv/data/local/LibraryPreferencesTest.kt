package com.nuvio.tv.data.local

import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.nuvio.tv.TestPreferencesStore
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPreferencesTest {

    @Test
    fun `observeItems ignores unrelated preference edits`() = runBlocking {
        val store = TestPreferencesStore()
        val preferences = libraryPreferences(store)
        val emissions = Channel<List<SavedLibraryItem>>(Channel.UNLIMITED)
        val firstReceived = CompletableDeferred<Unit>()
        val collector = launch {
            preferences.observeItems(1).collect { items ->
                emissions.send(items)
                firstReceived.complete(Unit)
            }
        }

        withTimeout(5_000) { firstReceived.await() }
        assertEquals(emptyList<SavedLibraryItem>(), emissions.receive())

        store.edit { values ->
            values[stringPreferencesKey("library_sort_option")] = "title_asc"
            values[stringPreferencesKey("library_last_selected_list")] = "watchlist"
            values[stringPreferencesKey("library_last_selected_type")] = "movie"
            values[longPreferencesKey("library_delta_cursor")] = 42L
            values[longPreferencesKey("library_mutation_revision")] = 3L
        }
        assertEquals("title_asc", preferences.sortOption.first())
        delay(50)
        assertTrue(emissions.tryReceive().isFailure)

        val item = sampleItem("movie-after-unrelated")
        store.edit { values ->
            values[stringSetPreferencesKey("library_items")] = setOf(Gson().toJson(item))
        }

        assertEquals(listOf(item), withTimeout(5_000) { emissions.receive() })
        assertTrue(emissions.tryReceive().isFailure)
        collector.cancel()
    }

    @Test
    fun `observeItems emits sanitized items when item or pending keys change`() = runBlocking {
        val store = TestPreferencesStore()
        val preferences = libraryPreferences(store)
        val item = sampleItem("movie-1")
        val keyJson = Gson().toJson(LibrarySyncKey(contentId = item.id, contentType = item.type))

        val emissions = Channel<List<SavedLibraryItem>>(Channel.UNLIMITED)
        val firstReceived = CompletableDeferred<Unit>()
        val collector = launch {
            preferences.observeItems(1).collect { items ->
                emissions.send(items)
                firstReceived.complete(Unit)
            }
        }

        withTimeout(5_000) { firstReceived.await() }
        assertEquals(emptyList<SavedLibraryItem>(), emissions.receive())

        store.edit { values ->
            values[stringSetPreferencesKey("library_items")] = setOf(Gson().toJson(item))
        }
        assertEquals(listOf(item), withTimeout(5_000) { emissions.receive() })

        store.edit { values ->
            values[stringSetPreferencesKey("library_pending_deletes")] = setOf(keyJson)
        }
        assertEquals(emptyList<SavedLibraryItem>(), withTimeout(5_000) { emissions.receive() })

        // Pending upsert overrides a matching pending delete during sanitization.
        store.edit { values ->
            values[stringSetPreferencesKey("library_pending_upserts")] = setOf(keyJson)
        }
        assertEquals(listOf(item), withTimeout(5_000) { emissions.receive() })
        assertEquals(listOf(item), preferences.observeItems(1).first())
        collector.cancel()
    }

    private fun sampleItem(id: String) = SavedLibraryItem(
        id = id,
        type = "movie",
        name = "Movie $id",
        poster = null,
        posterShape = PosterShape.POSTER,
        background = null,
        description = null,
        releaseInfo = null,
        imdbRating = null,
        genres = emptyList(),
        addonBaseUrl = null
    )

    private fun libraryPreferences(store: TestPreferencesStore): LibraryPreferences {
        val factory = mockk<ProfileDataStoreFactory>()
        every { factory.get(any(), any()) } returns store
        val profileManager = mockk<ProfileManager>()
        every { profileManager.activeProfileId } returns MutableStateFlow(1)
        return LibraryPreferences(factory, profileManager)
    }
}
