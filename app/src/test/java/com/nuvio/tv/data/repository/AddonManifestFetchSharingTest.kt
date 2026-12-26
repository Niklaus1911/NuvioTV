package com.nuvio.tv.data.repository

import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.data.remote.dto.AddonManifestDto
import com.nuvio.tv.data.remote.dto.CatalogDescriptorDto
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Response
import java.io.IOException

/**
 * Every manifest that arrives restarts the installed-addons flow. The fetches that are still
 * running must survive that, and must stop only when their addon is no longer wanted.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AddonManifestFetchSharingTest {

    private val slow = "https://slow.example"
    private val fast = "https://fast.example"

    private val urls = MutableStateFlow(listOf(slow, fast))
    private val enabledStates = MutableStateFlow(emptyMap<String, Boolean>())
    private val requests = mutableListOf<String>()
    private val cancelled = mutableListOf<String>()
    private val names = mutableMapOf<String, String>()
    private val catalogs = mutableMapOf<String, List<CatalogDescriptorDto>>()

    @Test
    fun `an arriving manifest does not restart the other fetches`() = runTest {
        val all = (1..10).map { "https://addon$it.example" }
        urls.value = all
        val repository = repository { url -> delay(100L * (all.indexOf(url) + 1)) }

        advanceTimeBy(100L * all.size)
        runCurrent()

        assertEquals(all, requests)
        assertEquals(all.map { "Real $it" }, repository.names())
    }

    @Test
    fun `a failed fetch is retried on the next restart while a running one is kept`() = runTest {
        val failing = "https://failing.example"
        urls.value = listOf(slow, failing, fast)
        val repository = repository { url ->
            when (url) {
                slow -> delay(1_000)
                fast -> delay(100)
                else -> if (requests.count { it == failing } == 1) throw IOException("dropped")
            }
        }

        advanceTimeBy(1_001)

        assertEquals(mapOf(slow to 1, failing to 2, fast to 1), requests.groupingBy { it }.eachCount())
        assertEquals(listOf("Real $slow", "Real $failing", "Real $fast"), repository.names())
    }

    @Test
    fun `a fetch stops when its addon is removed, disabled or signed out`() {
        val changes = listOf<() -> Unit>(
            { urls.value = listOf(fast) },
            { enabledStates.value = mapOf(slow to false) },
            { urls.value = emptyList() }
        )
        for (change in changes) runTest {
            requests.clear()
            cancelled.clear()
            urls.value = listOf(slow, fast)
            enabledStates.value = emptyMap()
            val repository = repository { url -> delay(if (url == slow) 1_000 else 100) }
            advanceTimeBy(500)

            change()
            advanceTimeBy(1_000)
            assertEquals(listOf(slow), cancelled)
            assertFalse("Real $slow" in repository.names())

            // It must not have reached the cache either, so bringing it back fetches it again.
            urls.value = listOf(slow, fast)
            enabledStates.value = emptyMap()
            advanceTimeBy(1_001)
            assertEquals(2, requests.count { it == slow })
            assertEquals(listOf("Real $slow", "Real $fast"), repository.names())
        }
    }

    @Test
    fun `an addon that returns before its cancelled fetch has ended gets a new one`() = runTest {
        val repository = repository { url ->
            if (url == slow) {
                try {
                    delay(1_000)
                } catch (e: CancellationException) {
                    withContext(NonCancellable) { delay(200) }
                    throw e
                }
            }
        }
        advanceTimeBy(500)

        urls.value = listOf(fast)
        runCurrent()
        urls.value = listOf(slow, fast)
        // The old fetch ends in between, and must not take the new one out of the map.
        advanceTimeBy(500)
        enabledStates.value = mapOf(fast to false)
        advanceTimeBy(501)

        assertEquals(2, requests.count { it == slow })
        assertEquals(listOf("Real $slow", "Real $fast"), repository.names())
    }

    @Test
    fun `a hanging addon does not hold back the others`() = runTest {
        val repository = repository { url -> if (url == slow) awaitCancellation() else delay(100) }

        advanceTimeBy(99)
        assertFalse(repository.installedAddonsLoaded.value)
        advanceTimeBy(2)

        assertTrue(repository.installedAddonsLoaded.value)
        assertEquals(listOf("Real $fast"), repository.names())
        assertEquals(1, requests.count { it == slow })

        // A change in the settings is not held back while the list is incomplete.
        enabledStates.value = mapOf(fast to false)
        runCurrent()
        assertFalse(repository.getInstalledAddons().first().single().enabled)
    }

    /** Home restarts its catalog loads for every list, so a burst must not turn into one list each. */
    @Test
    fun `manifests arriving in quick succession are listed together`() = runTest {
        val all = (1..10).map { "https://addon$it.example" }
        urls.value = all
        val repository = repository { url -> delay(90L * all.indexOf(url) + 50) }

        // The first one and the complete list at once.
        assertEquals(listOf(50L to 1, 860L to 10), listsOf(repository))
    }

    @Test
    fun `lists are grouped while an addon hangs and the others trickle in`() = runTest {
        val all = (1..40).map { "https://addon$it.example" }
        urls.value = all + slow
        val repository = repository { url -> if (url == slow) awaitCancellation() else delay(90L * all.indexOf(url) + 50) }

        assertEquals(listOf(50L to 1, 2_140L to 24, 4_140L to 40), listsOf(repository))
    }

    /** Without a catalog there is no first row to protect, and Home would show its empty state for longer. */
    @Test
    fun `an addon without catalogs for Home does not hold back the next one`() = runTest {
        val streams = "https://streams.example"
        val disabled = "https://disabled.example"
        catalogs[streams] = emptyList()
        catalogs[slow] = listOf(CatalogDescriptorDto("movie", "search", "Search", extraRequired = listOf("search")))
        urls.value = listOf(streams, slow, disabled, fast, "https://hanging.example")
        enabledStates.value = mapOf(disabled to false)
        val repository = repository { url ->
            when (url) {
                streams -> delay(50)
                slow -> delay(100)
                fast -> delay(150)
                else -> awaitCancellation()
            }
        }

        // The disabled one is listed as a placeholder from the start.
        assertEquals(listOf(0L to 1, 50L to 2, 100L to 3, 150L to 4), listsOf(repository))
    }

    @Test
    fun `an older shared answer does not replace a manifest saved in the meantime`() = runTest {
        val repository = repository { url ->
            if (url == fast) delay(100) else delay(if (requests.count { it == slow } == 1) 1_000 else 50)
        }
        advanceTimeBy(200)
        names[slow] = "Newer"
        launch { repository.fetchAddon(slow) }
        advanceTimeBy(100)
        names[slow] = "Older"

        // Once when the older answer completes the list, and once after the flow has restarted.
        advanceTimeBy(701)
        assertEquals(listOf("Newer", "Real $fast"), repository.names())
        advanceTimeBy(5_000)
        assertEquals(listOf("Newer", "Real $fast"), repository.names())
    }

    @Test
    fun `an explicit fetch does not join a running one`() = runTest {
        val repository = repository { delay(1_000) }
        advanceTimeBy(500)

        launch { repository.fetchAddon(slow) }
        runCurrent()

        assertEquals(2, requests.count { it == slow })
    }

    private fun AddonRepositoryImpl.names(): List<String> =
        (getInstalledAddons() as StateFlow).value.map { it.name }

    /** The time and size of every list within the next 20 seconds. */
    private fun TestScope.listsOf(repository: AddonRepositoryImpl): List<Pair<Long, Int>> {
        val lists = mutableListOf<Pair<Long, Int>>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repository.getInstalledAddons().collect { if (it.isNotEmpty()) lists += testScheduler.currentTime to it.size }
        }
        advanceTimeBy(20_000)
        return lists
    }

    private fun TestScope.repository(answer: suspend (url: String) -> Unit): AddonRepositoryImpl {
        val api = mockk<AddonApi>()
        coEvery { api.getManifest(any()) } coAnswers {
            val url = firstArg<String>().removeSuffix("/manifest.json")
            requests += url
            try {
                answer(url)
            } catch (e: CancellationException) {
                cancelled += url
                throw e
            }
            Response.success(
                AddonManifestDto(
                    id = url,
                    name = names[url] ?: "Real $url",
                    version = "1.0.0",
                    catalogs = catalogs[url] ?: listOf(CatalogDescriptorDto("movie", "top", "Top"))
                )
            )
        }
        val preferences = mockk<AddonPreferences>()
        every { preferences.installedAddonUrls } returns urls
        every { preferences.userSetNames } returns MutableStateFlow(emptyMap())
        every { preferences.addonEnabledStates } returns enabledStates
        return AddonRepositoryImpl(
            api = api,
            preferences = preferences,
            addonSyncService = mockk(relaxed = true),
            authManager = mockk(relaxed = true),
            context = mockk(relaxed = true),
            dispatcher = StandardTestDispatcher(testScheduler),
            clock = { 0L }
        )
    }
}
