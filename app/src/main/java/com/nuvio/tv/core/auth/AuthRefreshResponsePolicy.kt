package com.nuvio.tv.core.auth

import io.github.jan.supabase.annotations.SupabaseExperimental
import io.github.jan.supabase.auth.event.AuthEvent
import io.github.jan.supabase.auth.status.RefreshFailureCause
import io.github.jan.supabase.exceptions.HttpRequestException
import io.ktor.client.plugins.HttpRequestTimeoutException
import java.io.IOException

private const val TRANSIENT_AUTH_REFRESH_MESSAGE = "Transient Supabase auth refresh response"

internal class TransientAuthRefreshException(statusCode: Int) :
    IOException("$TRANSIENT_AUTH_REFRESH_MESSAGE: HTTP $statusCode")

/**
 * True when a login refresh failed without any answer: no connection, a dropped one or a timeout.
 * The Supabase client wraps [TransientAuthRefreshException], which is an answer, as a connection
 * error and keeps only its message.
 */
@OptIn(SupabaseExperimental::class)
internal fun isAccountServerUnreachable(event: AuthEvent): Boolean {
    val cause = (event as? AuthEvent.RefreshFailure)?.cause as? RefreshFailureCause.NetworkError ?: return false
    val error = cause.exception
    return (error is HttpRequestException || error is HttpRequestTimeoutException) &&
        error.message?.contains(TRANSIENT_AUTH_REFRESH_MESSAGE) != true
}

internal fun shouldRetryAuthRefreshResponse(
    statusCode: Int,
    path: String,
    grantType: String?,
    server: String?,
    cloudflareRay: String?
): Boolean {
    if (!path.endsWith("/auth/v1/token") || grantType != "refresh_token") return false
    if (statusCode == 408 || statusCode == 429) return true
    return statusCode == 403 && (
        !cloudflareRay.isNullOrBlank() ||
            server?.contains("cloudflare", ignoreCase = true) == true
        )
}

internal fun isInvalidAuthRefreshResponse(statusCode: Int, responseBody: String): Boolean {
    if (statusCode !in setOf(400, 401, 403)) return false
    val normalizedBody = responseBody.lowercase()
    return INVALID_AUTH_SESSION_MARKERS.any(normalizedBody::contains)
}

private val INVALID_AUTH_SESSION_MARKERS = listOf(
    "invalid refresh token",
    "refresh token is not valid",
    "refresh token not found",
    "refresh_token_not_found",
    "invalid_grant",
    "session not found",
    "session_not_found",
    "invalid session"
)
