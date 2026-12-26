package com.nuvio.tv.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.nuvio.tv.TestPreferencesStore
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.tracking.TrackingListStatus
import com.nuvio.tv.domain.model.LibrarySyncKey
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryPreferencesDecodeTest {
    private val stores = mutableMapOf<Int, TestPreferencesStore>()
    private val profileIds = MutableStateFlow(1)
    private val storeThreads = CopyOnWriteArrayList<Thread>()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val edited = CountDownLatch(1)

    @Volatile
    private var onStoreRequested = {}
    private val preferences = LibraryPreferences(
        factory = mockk {
            every { get(any(), any()) } answers {
                onStoreRequested()
                val store = store(firstArg())
                object : DataStore<Preferences> by store {
                    override val data = store.data.onEach { storeThreads += Thread.currentThread() }

                    // Like the real DataStore, runs the edit on the caller's thread.
                    override suspend fun updateData(transform: suspend (Preferences) -> Preferences) =
                        store.updateData { storeThreads += Thread.currentThread(); transform(it) }.also { edited.countDown() }
                }
            }
        },
        profileManager = mockk<ProfileManager> { every { activeProfileId } returns profileIds }
    )

    @After
    fun tearDown() = scope.cancel()

    @Test
    fun `adding an item decodes only that item`() = runBlocking {
        preferences.applyRemoteSnapshot(1, (0 until 500).map { item("tt$it") }, 1L)
        val emissions = List(3) { collect(preferences.observeItems(1)) }
        val before = emissions.first().await(1)
        emissions.forEach { it.await(1).forEachIndexed { index, item -> assertSame(before[index], item) } }

        preferences.addItem(item("new"), 1)

        emissions.forEach { collector ->
            val items = collector.await(2)
            assertEquals(before + item("new"), items)
            before.forEachIndexed { index, item -> assertSame(item, items[index]) }
        }
    }

    @Test
    fun `writes that leave the items alone do not emit them again`() = runBlocking {
        preferences.addItem(item("a"), 1)
        val emissions = collect(preferences.observeItems(1))
        emissions.await(1)
        val settings = listOf(preferences.sortOption, preferences.lastSelectedList, preferences.lastSelectedType).map { collect(it) }
        settings.forEach { it.await(1) }

        preferences.setSortOption("title")
        preferences.setLastSelectedList("all")
        preferences.setLastSelectedType("movie")
        delay(QUIET_MS)
        assertTrue(preferences.acknowledgePush(1, preferences.getSyncState(1).mutationRevision))
        delay(QUIET_MS)

        assertFalse(preferences.getSyncState(1).hasPendingMutations)
        assertEquals(1, emissions.size)
        assertEquals(listOf(listOf(null, "title"), listOf(null, "all"), listOf(null, "movie")), settings.map { it.toList() })
    }

    @Test
    fun `changing only the pending keys hides and restores an item`() = runBlocking {
        val stored = setOf(json(item("a")), json(item("b")))
        store(1).edit { it[ITEMS] = stored }
        val emissions = collect(preferences.observeItems(1))
        assertEquals(listOf("a", "b"), emissions.await(1).map { it.id })

        store(1).edit { it[PENDING_DELETES] = setOf(json(LibrarySyncKey("a", "movie"))) }
        assertEquals(listOf("b"), emissions.await(2).map { it.id })

        store(1).edit { it[PENDING_UPSERTS] = setOf(json(LibrarySyncKey("a", "movie"))) }
        assertEquals(listOf("a", "b"), emissions.await(3).map { it.id })
    }

    @Test
    fun `malformed entries are skipped and duplicates keep the last value in the first place`() = runBlocking {
        store(1).edit {
            it[ITEMS] = linkedSetOf(
                json(item("a")), "{broken", json(item("b")), "null", json(item("a").copy(type = "Movie", name = "Newer"))
            )
        }

        repeat(2) {
            assertEquals(
                listOf(item("a").copy(type = "Movie", name = "Newer"), item("b")),
                preferences.observeItems(1).first()
            )
        }
    }

    @Test
    fun `profiles stay separate and a cleared profile is empty`() = runBlocking {
        preferences.addItem(item("first"), 1)
        preferences.addItem(item("second"), 2)
        val active = collect(preferences.libraryItems)
        assertEquals(listOf("first"), active.await(1).map { it.id })

        profileIds.value = 2
        assertEquals(listOf("second"), active.await(2).map { it.id })

        store(2).edit { it.clear() }
        assertEquals(emptyList<SavedLibraryItem>(), active.await(3))
        assertEquals(emptyList<SavedLibraryItem>(), preferences.getAllItems(2))
        assertEquals(listOf("first"), preferences.getAllItems(1).map { it.id })
    }

    @Test
    fun `an edit is visible to the next read`() = runBlocking {
        repeat(200) {
            preferences.addItem(item("a"), 1)
            assertTrue(preferences.isInLibrary("a", "Movie").first())
            preferences.removeItem("a", "movie", 1)
            assertFalse(preferences.isInLibrary("a", "movie").first())
        }
    }

    @Test
    fun `items are read and edited off the calling thread`() = runBlocking {
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ui ->
            withContext(ui) {
                preferences.addItem(item("a"), 1)
                assertTrue(preferences.containsItem("a", "movie", 1))
                assertTrue(preferences.isInLibrary("a", "movie").first())
                preferences.removeItem("a", "movie", 1)
                assertEquals(4, storeThreads.size)
                assertFalse(Thread.currentThread() in storeThreads)
            }
        }
    }

    @Test
    fun `edits started one after another are applied in that order`() = runBlocking {
        val adding = CompletableDeferred<Unit>()
        // Holds the first edit back before it reaches the store, so that the second overtakes it if it can.
        onStoreRequested = {
            onStoreRequested = {}
            adding.complete(Unit)
            edited.await(QUIET_MS, TimeUnit.MILLISECONDS)
        }
        Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { ui ->
            val add = launch(ui) { preferences.addItem(item("a"), 1) }
            adding.await()
            val remove = launch(ui) { preferences.removeItem("a", "movie", 1) }
            joinAll(add, remove)
        }
        assertEquals(emptyList<SavedLibraryItem>(), preferences.getAllItems(1))
    }

    private fun store(profileId: Int) = synchronized(stores) { stores.getOrPut(profileId) { TestPreferencesStore() } }

    private fun json(value: Any) = Gson().toJson(value)

    private fun <T> collect(flow: Flow<T>) =
        CopyOnWriteArrayList<T>().also { seen -> scope.launch { flow.collect { seen.add(it) } } }

    private suspend fun <T> List<T>.await(count: Int): T {
        withTimeout(10_000) { while (size < count) delay(5) }
        return get(count - 1)
    }

    private fun item(id: String) = SavedLibraryItem(
        id = id, type = "movie", name = "Name $id", poster = null, posterShape = PosterShape.POSTER, background = null,
        description = null, releaseInfo = null, imdbRating = 7.5f, genres = listOf("Drama"), addonBaseUrl = null,
        addedAt = 1L, status = TrackingListStatus.PLAN_TO_WATCH, statusUpdatedAt = 1L
    )

    private companion object {
        const val QUIET_MS = 300L
        val ITEMS = stringSetPreferencesKey("library_items")
        val PENDING_UPSERTS = stringSetPreferencesKey("library_pending_upserts")
        val PENDING_DELETES = stringSetPreferencesKey("library_pending_deletes")
    }
}
