package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.AnimeSkipSettingsDataStore
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.local.MDBListSettingsDataStore
import com.nuvio.tv.domain.model.AuthState
import com.nuvio.tv.domain.model.DebridSettings
import com.nuvio.tv.domain.model.MDBListSettings
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.ktor.http.Headers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The TV started without the account server and holds "old"; another device saved "newer" meanwhile. */
class ProviderCredentialSyncServiceTest {
    private var remoteKey = "newer"
    private val uploadedKeys = CopyOnWriteArrayList<String>()
    private var pullDelayMs = 0L
    private var awaitsDownload = true
    private val authState = MutableStateFlow<AuthState>(AuthState.Loading)
    private val debrid = MutableStateFlow(DebridSettings(torboxApiKey = "old"))
    private val mdbList = MutableStateFlow(MDBListSettings())
    private val service = ProviderCredentialSyncService(
        postgrest = postgrest(),
        authManager = mockk<AuthManager>(relaxed = true) {
            every { authState } returns this@ProviderCredentialSyncServiceTest.authState
            every { awaitsFirstDownload("provider_credentials", 1) } answers { awaitsDownload }
            every { markDownloaded("provider_credentials", 1) } answers { awaitsDownload = false }
        },
        profileManager = mockk<ProfileManager> { every { activeProfileId } returns MutableStateFlow(1) },
        debridSettingsDataStore = mockk<DebridSettingsDataStore> {
            every { settings } returns debrid
            coEvery { setProviderApiKey(any(), any()) } answers {
                if (firstArg<String>() == "torbox") debrid.value = debrid.value.copy(torboxApiKey = secondArg())
            }
        },
        mdbListSettingsDataStore = mockk<MDBListSettingsDataStore>(relaxed = true) {
            every { settings } returns mdbList
        },
        animeSkipSettingsDataStore = mockk<AnimeSkipSettingsDataStore>(relaxed = true) {
            every { clientId } returns MutableStateFlow("")
        },
        syncClientIdentity = mockk { every { currentClientId() } returns "tv-test" }
    )

    @Test
    fun `newer key survives an edit made right before the login recovers`() = runBlocking {
        // The first snapshot is taken before the account server turns out to be unreachable.
        awaitsDownload = false
        awaitDebounce()
        awaitsDownload = true
        mdbList.value = MDBListSettings(apiKey = "edited")
        authState.value = AuthState.FullAccount("user", "user@example.com")

        service.syncFromRemote(1).getOrThrow()
        awaitDebounce()

        assertFalse("old" in uploadedKeys)
        assertEquals("newer", remoteKey)
        assertEquals("newer", debrid.value.torboxApiKey)
    }

    @Test
    fun `newer key survives an edit that waits for the first download`() = runBlocking {
        awaitDebounce()
        pullDelayMs = 1_500
        authState.value = AuthState.FullAccount("user", "user@example.com")
        val sync = async { service.syncFromRemote(1) }
        delay(300)
        mdbList.value = MDBListSettings(apiKey = "edited")

        sync.await().getOrThrow()
        awaitDebounce()

        assertFalse("old" in uploadedKeys)
        assertEquals("newer", remoteKey)
        assertEquals("newer", debrid.value.torboxApiKey)
    }

    @Test
    fun `an edit after the first download is uploaded`() = runBlocking {
        awaitDebounce()
        authState.value = AuthState.FullAccount("user", "user@example.com")
        service.syncFromRemote(1).getOrThrow()
        awaitDebounce()

        debrid.value = debrid.value.copy(torboxApiKey = "mine")
        awaitDebounce()

        assertEquals("mine", remoteKey)
    }

    /** Local changes are handled after a 500 ms debounce. */
    private suspend fun awaitDebounce() = delay(1_200)

    private fun postgrest(): Postgrest {
        val postgrest = mockk<Postgrest>()
        every { postgrest.serializer } returns KotlinXSerializer()
        coEvery { postgrest.rpc(any(), any<JsonObject>()) } coAnswers {
            var body = JsonArray(emptyList())
            when (firstArg<String>()) {
                "sync_push_provider_credentials" -> uploadedKeys += secondArg<JsonObject>().getValue("p_credentials").jsonArray
                    .map { it.jsonObject }.first { it.getValue("provider").jsonPrimitive.content == "debrid:torbox" }
                    .getValue("credential_json").jsonObject.getValue("api_key").jsonPrimitive.content
                    .also { remoteKey = it }
                "sync_pull_provider_credentials" -> {
                    delay(pullDelayMs)
                    body = buildJsonArray {
                        addJsonObject {
                            put("provider", "debrid:torbox")
                            put("credential_json", buildJsonObject { put("api_key", remoteKey) })
                        }
                    }
                }
            }
            PostgrestResult(body.toString(), Headers.Empty, postgrest)
        }
        return postgrest
    }
}
