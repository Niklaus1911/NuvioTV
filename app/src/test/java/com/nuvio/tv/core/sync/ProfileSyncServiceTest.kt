package com.nuvio.tv.core.sync

import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.data.local.ProfileLockStateDataStore
import com.nuvio.tv.domain.model.UserProfile
import io.github.jan.supabase.postgrest.Postgrest
import io.github.jan.supabase.postgrest.result.PostgrestResult
import io.github.jan.supabase.serializer.KotlinXSerializer
import io.ktor.http.Headers
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileSyncServiceTest {
    private var answer: () -> String = { "[]" }
    private val calls = mutableListOf<String>()
    private var saved = mapOf(1 to true)
    private var userId: String? = "user"
    private var awaitsDownload = false
    private val service = ProfileSyncService(
        authManager = mockk<AuthManager>(relaxed = true) {
            every { currentUserId } answers { userId }
            every { awaitsFirstDownload("profiles", any()) } answers { awaitsDownload }
            every { markDownloaded("profiles", any()) } answers { awaitsDownload = false }
            coEvery { refreshSessionIfJwtExpired(any()) } returns false
        },
        postgrest = postgrest(),
        profileManager = mockk<ProfileManager>(relaxed = true) {
            every { profiles } returns MutableStateFlow(listOf(UserProfile(1, "Old name", "#1E88E5")))
        },
        syncClientIdentity = mockk { every { currentClientId() } returns "tv-test" },
        profileLockStateDataStore = mockk<ProfileLockStateDataStore> {
            coEvery { replaceAll(any()) } answers { saved = firstArg() }
        }
    )

    @Test
    fun `downloaded lock states are saved`() = runBlocking {
        answer = { """[{"profile_index":1,"pin_enabled":false},{"profile_index":2,"pin_enabled":true}]""" }

        service.pullProfileLockStates().getOrThrow()

        assertEquals(mapOf(1 to false, 2 to true), saved)
    }

    @Test
    fun `a failed download keeps the saved lock states`() = runBlocking {
        answer = { throw IOException("offline") }

        assertTrue(service.pullProfileLockStates().isFailure)

        assertEquals(mapOf(1 to true), saved)
    }

    @Test
    fun `an answer to a request without a session keeps the saved lock states`() = runBlocking {
        // Signed in for the app, but the expired token was not sent.
        service.pullProfileLockStates()
        assertEquals(mapOf(1 to true), saved)

        userId = null
        answer = { """[{"profile_index":1,"pin_enabled":false}]""" }
        service.pullProfileLockStates()
        assertEquals(mapOf(1 to true), saved)
    }

    @Test
    fun `a PIN cannot be verified offline`() = runBlocking {
        answer = { throw IOException("offline") }

        assertTrue(service.verifyProfilePin(1, "1234").isFailure)
    }

    @Test
    fun `an old profile list is not uploaded before the first download`() = runBlocking {
        awaitsDownload = true

        assertTrue(service.pushToRemote().isFailure)
        assertTrue(service.deleteProfileData(2).isFailure)
        assertTrue(calls.isEmpty())

        service.pullFromRemote(force = true).getOrThrow()
        service.pushToRemote().getOrThrow()
        assertEquals(listOf("sync_pull_profiles", "sync_push_profiles"), calls)
    }

    private fun postgrest(): Postgrest {
        val postgrest = mockk<Postgrest>()
        every { postgrest.serializer } returns KotlinXSerializer()
        coEvery { postgrest.rpc(any(), any<JsonObject>()) } answers {
            calls += firstArg<String>()
            PostgrestResult(answer(), Headers.Empty, postgrest)
        }
        coEvery { postgrest.rpc(any()) } answers {
            calls += firstArg<String>()
            PostgrestResult(answer(), Headers.Empty, postgrest)
        }
        return postgrest
    }
}
