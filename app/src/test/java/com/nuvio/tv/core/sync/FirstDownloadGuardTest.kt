package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.local.CollectionsDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.PluginDataStore
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.UserProfile
import com.nuvio.tv.domain.repository.AddonRepository
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.ktor.http.Headers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** These uploads replace the account's whole list, so an old copy must not go out. */
class FirstDownloadGuardTest {
    private val waiting = mutableSetOf("addons", "plugins", "collections", "home_catalogs", "profile_settings")
    private val calls = mutableListOf<String>()
    private var answer = "[]"
    private val postgrest = mockk<Postgrest>().also { postgrest ->
        every { postgrest.serializer } returns KotlinXSerializer()
        coEvery { postgrest.rpc(any(), any<JsonObject>()) } answers {
            synchronized(calls) { calls += firstArg<String>() }
            PostgrestResult(answer, Headers.Empty, postgrest)
        }
    }
    private val authManager = mockk<AuthManager>(relaxed = true) {
        every { authState } returns MutableStateFlow(AuthState.FullAccount("user", "user@example.com"))
        every { awaitsFirstDownload(any(), 1) } answers { firstArg<String>() in waiting }
        every { markDownloaded(any(), 1) } answers { waiting -= firstArg<String>() }
    }
    private val profileManager = mockk<ProfileManager>(relaxed = true) {
        every { activeProfileId } returns MutableStateFlow(1)
        every { activeProfile } returns UserProfile(1, "One", "#1E88E5")
        every { profiles } returns MutableStateFlow(listOf(UserProfile(1, "One", "#1E88E5")))
    }
    private val identity = mockk<SyncClientIdentity> { every { currentClientId() } returns "tv-test" }
    private val collections = mockk<CollectionsDataStore>(relaxed = true) {
        coEvery { exportCurrentProfileJson() } returns "[]"
        coEvery { getCurrentCollections() } returns emptyList()
    }

    @Test
    fun addons() = runBlocking {
        val preferences = mockk<AddonPreferences>(relaxed = true) {
            every { installedAddonUrls } returns flowOf(listOf("https://old.example"))
            every { userSetNames } returns flowOf(emptyMap())
            every { addonEnabledStates } returns flowOf(emptyMap())
        }
        val service = AddonSyncService(postgrest, authManager, preferences, profileManager, identity)

        assertRefusedUntil("sync_push_addons", upload = service::pushToRemote, download = {
            service.markDownloaded(profileId = 2)
            verify(exactly = 0) { authManager.markDownloaded(any(), any()) }
            service.markDownloaded(profileId = 1)
        })
    }

    @Test
    fun plugins() = runBlocking {
        val service = PluginSyncService(
            postgrest, authManager,
            mockk<PluginDataStore>(relaxed = true) { every { repositories } returns flowOf(emptyList()) },
            profileManager, identity
        )

        assertRefusedUntil("sync_push_plugins", upload = service::pushToRemote, download = service::markDownloaded)
    }

    @Test
    fun collections() = runBlocking {
        val service = CollectionSyncService(postgrest, authManager, collections, profileManager, identity)

        assertRefusedUntil("sync_push_collections", upload = service::pushToRemote) { service.pullFromRemote().getOrThrow() }
    }

    @Test
    fun homeCatalogs() = runBlocking {
        val service = homeCatalogService()

        assertRefusedUntil("sync_push_home_catalog_settings", upload = { service.pushToRemote() }) {
            service.pullFromRemote().getOrThrow()
        }
    }

    @Test
    fun unreadableHomeCatalogs() = runBlocking {
        answer = """[{"profile_id":1,"settings_json":{"items":"unreadable"}}]"""
        val service = homeCatalogService()

        assertRefusedUntil("sync_push_home_catalog_settings", upload = { service.pushToRemote() }) {
            service.pullFromRemote().getOrThrow()
        }
    }

    private fun homeCatalogService() = HomeCatalogSettingsSyncService(
        postgrest, authManager,
        mockk<LayoutPreferenceDataStore>(relaxed = true) {
            coEvery { getHomeCatalogSettingsState() } returns LocalHomeCatalogSettingsState()
            coEvery { exportCatalogSettingsToSyncPayload(any(), any()) } returns SyncHomeCatalogPayload()
        },
        profileManager,
        mockk<AddonRepository>(relaxed = true) { every { getInstalledAddons() } returns flowOf(emptyList()) },
        collections, identity
    )

    private suspend fun assertRefusedUntil(rpc: String, upload: suspend () -> Result<Unit>, download: suspend () -> Unit) {
        assertTrue(upload().isFailure)
        assertTrue(calls.isEmpty())

        download()
        upload().getOrThrow()

        assertEquals(rpc, calls.last())
    }
}
