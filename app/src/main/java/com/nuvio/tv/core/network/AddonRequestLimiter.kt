package com.nuvio.tv.core.network

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Tells an [AddonRequestLimiter] that response headers have arrived. It travels in the coroutine
 * context of the limited block and as the tag of its OkHttp request.
 */
class AddonResponse : AbstractCoroutineContextElement(AddonResponse) {
    val started = Job()

    companion object Key : CoroutineContext.Key<AddonResponse>
}

/**
 * Runs addon requests three at a time, in the order they were made. A request without response
 * headers after [STALLED_AFTER_MS] no longer counts towards that limit, so an addon that accepts
 * connections but never answers does not hold back the others until its read timeout. While a
 * request is stalled, the host with the fewest open requests goes next, so several silent addons
 * do not use up [MAX_WITH_STALLED].
 */
internal class AddonRequestLimiter {
    private class Request(val host: String, val response: AddonResponse) {
        val permit = CompletableDeferred<Unit>()
        var timedOut = false
        val isStalled get() = timedOut && !response.started.isCompleted
    }

    private val waiting = mutableListOf<Request>()
    private val running = mutableListOf<Request>()
    private val downloading = MutableStateFlow(false)

    suspend fun <T> withPermit(
        addonBaseUrl: String,
        response: AddonResponse = AddonResponse(),
        block: suspend () -> T
    ): T {
        // By host, because OkHttp shares its five connections per host with metadata and streams.
        val request = Request(addonBaseUrl.toHttpUrlOrNull()?.host ?: addonBaseUrl, response)
        startNext { waiting += request }
        response.started.invokeOnCompletion { startNext {} }
        try {
            request.permit.await()
            return withContext(response) {
                val stallTimer = launch {
                    // A running download can delay the other answers, so only the time without one counts.
                    downloading.collectLatest { busy ->
                        if (busy) return@collectLatest
                        delay(STALLED_AFTER_MS)
                        startNext { request.timedOut = true }
                    }
                }
                block().also { stallTimer.cancel() }
            }
        } finally {
            // A request cancelled between being started and resuming is already in running.
            startNext { if (!waiting.remove(request)) running.remove(request) }
        }
    }

    private fun startNext(change: () -> Unit) {
        val started = mutableListOf<Request>()
        synchronized(waiting) {
            change()
            while (running.size < MAX_WITH_STALLED && running.count { !it.isStalled } < MAX_CONCURRENT) {
                fun open(request: Request) = running.count { it.host == request.host }
                val eligible = waiting.filter { open(it) < MAX_CONCURRENT }
                val next = if (running.any { it.isStalled }) eligible.minByOrNull(::open) else eligible.firstOrNull()
                if (next == null) break
                waiting.remove(next)
                running.add(next)
                started.add(next)
            }
            downloading.value = running.any { it.response.started.isCompleted }
        }
        started.forEach { it.permit.complete(Unit) }
    }

    private companion object {
        const val MAX_CONCURRENT = 3
        const val MAX_WITH_STALLED = 24
        const val STALLED_AFTER_MS = 2_000L
    }
}
