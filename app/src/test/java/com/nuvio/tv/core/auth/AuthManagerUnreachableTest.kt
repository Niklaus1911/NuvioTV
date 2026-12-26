package com.nuvio.tv.core.auth

import com.nuvio.tv.domain.model.AuthState
import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.event.AuthEvent
import io.github.jan.supabase.auth.status.RefreshFailureCause
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import io.github.jan.supabase.exceptions.HttpRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestBuilder
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(SupabaseExperimental::class)
class AuthManagerUnreachableTest {
    private val status = MutableStateFlow<SessionStatus>(SessionStatus.Initializing)
    private val events = MutableSharedFlow<AuthEvent>(replay = 1)
    private val user = UserInfo(aud = "authenticated", id = "user", email = "user@example.com")
    private val session = UserSession(accessToken = "access", refreshToken = "", expiresIn = 3_600, tokenType = "bearer", user = user)
    private val auth = mockk<Auth>(relaxed = true) {
        every { sessionStatus } returns status
        every { events } returns this@AuthManagerUnreachableTest.events
        every { currentSessionOrNull() } answers { (status.value as? SessionStatus.Authenticated)?.session }
        every { currentAccessTokenOrNull() } answers { (status.value as? SessionStatus.Authenticated)?.session?.accessToken }
        every { currentUserOrNull() } answers { (status.value as? SessionStatus.Authenticated)?.session?.user }
        coEvery { retrieveUserForCurrentSession(any()) } returns user
    }
    private val manager = AuthManager(
        auth, mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true),
        mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true), mockk(relaxed = true)
    )
    private val noConnection = HttpRequestException("failed to connect", HttpRequestBuilder())

    @Test
    fun `a failure before the token expires is seen although the status does not change`() = runBlocking {
        events.emit(refreshFailure(noConnection))

        withTimeout(5_000) { manager.accountServerUnreachable.first { it } }
        assertTrue(manager.authState.value is AuthState.Loading)
    }

    @Test
    fun `a revoked login is signed out and not unreachable`() = runBlocking {
        status.value = SessionStatus.NotAuthenticated(isSignOut = true)
        withTimeout(5_000) { manager.authState.first { it is AuthState.SignedOut } }

        assertFalse(manager.accountServerUnreachable.value)
    }

    @Test
    fun `a failure during a session changes nothing`() = runBlocking {
        status.value = SessionStatus.Authenticated(session)
        withTimeout(5_000) { manager.authState.first { it is AuthState.FullAccount } }

        events.emit(refreshFailure(noConnection))
        delay(300)

        assertFalse(manager.accountServerUnreachable.value)
        assertTrue(manager.authState.value is AuthState.FullAccount)
    }

    @Test
    fun `account data is uploaded only after its first download`() = runBlocking {
        assertFalse(manager.awaitsFirstDownload("addons", 1))
        events.emit(refreshFailure(noConnection))
        withTimeout(5_000) { manager.accountServerUnreachable.first { it } }
        manager.markDownloaded("addons", 1)
        assertTrue("a download without a login does not count", manager.awaitsFirstDownload("addons", 1))

        status.value = SessionStatus.Authenticated(session)
        withTimeout(5_000) { manager.authState.first { it is AuthState.FullAccount } }
        assertTrue(manager.awaitsFirstDownload("addons", 1))
        manager.markDownloaded("addons", 1)

        assertFalse(manager.awaitsFirstDownload("addons", 1))
        assertTrue(manager.awaitsFirstDownload("addons", 2))
        assertTrue(manager.awaitsFirstDownload("plugins", 1))
    }

    @Test
    fun `only a missing answer counts as unreachable`() {
        assertTrue(isAccountServerUnreachable(refreshFailure(noConnection)))
        assertTrue(isAccountServerUnreachable(refreshFailure(HttpRequestTimeoutException("https://example.com", 10_000))))

        val rateLimited = HttpRequestException(TransientAuthRefreshException(429).message!!, HttpRequestBuilder())
        assertFalse(isAccountServerUnreachable(refreshFailure(rateLimited)))
        assertFalse(isAccountServerUnreachable(refreshFailure(SerializationException("not a token"))))
        assertFalse(isAccountServerUnreachable(AuthEvent.RefreshFailure(RefreshFailureCause.InternalServerError(mockk()))))
    }

    private fun refreshFailure(error: Throwable) = AuthEvent.RefreshFailure(RefreshFailureCause.NetworkError(error))
}
