package com.nuvio.tv.core.network

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AddonRequestLimiterTest {

    private val limiter = AddonRequestLimiter()
    private val running = mutableListOf<String>()

    @Test
    fun `answering addons run three requests at a time in the order they were made`() = runTest {
        val names = listOf("a1", "a2", "b1", "a3", "a4", "c1")
        val jobs = names.map { hold(it) }
        runCurrent()
        names.forEachIndexed { index, _ ->
            assertEquals(names.drop(index).take(3), running)
            advance(500)
            jobs[index].cancelAndJoin()
            runCurrent()
        }
        assertEquals(emptyList<String>(), running)
    }

    @Test
    fun `an addon still loads beside three silent ones, and at most nine requests are open`() = runTest {
        val silent = listOf("a", "b", "c").flatMap { addon -> (1..3).map { hold("$addon$it") } }
        val healthy = hold("h1")
        runCurrent()
        assertEquals(listOf("a1", "a2", "a3"), running)
        advance(1_999)
        assertEquals(3, running.size)

        // Once something is stalled, the free permits go to the addons with the fewest open requests.
        advance(1)
        assertEquals(listOf("a1", "a2", "a3", "b1", "c1", "h1"), running)

        healthy.cancelAndJoin()
        val more = listOf("d", "e").flatMap { addon -> (1..3).map { hold("$addon$it") } }
        advance(60_000)
        assertEquals(9, running.size)

        (silent + more).forEach { it.cancelAndJoin() }
    }

    @Test
    fun `a request that is being answered keeps its place however long the download takes`() = runTest {
        val responses = List(3) { AddonResponse() }
        val jobs = responses.mapIndexed { index, response -> hold("a$index", response) } + hold("b1") + hold("c1")
        runCurrent()
        responses.forEach { it.started.complete() }
        advance(60_000)
        assertEquals(listOf("a0", "a1", "a2"), running)

        jobs.first().cancelAndJoin()
        runCurrent()
        assertEquals(listOf("a1", "a2", "b1"), running)

        jobs.forEach { it.cancelAndJoin() }
    }

    @Test
    fun `addons on one host share its three requests`() = runTest {
        val jobs = listOf("https://one.example/a", "https://one.example/b", "https://two.example").map { url ->
            launch { repeat(2) { launch { limiter.withPermit(url) { running += url; awaitCancellation() } } } }
        }
        advance(60_000)
        assertEquals(3, running.count { "one.example" in it })
        assertEquals(2, running.count { "two.example" in it })
        jobs.forEach { it.cancelAndJoin() }
    }

    @Test
    fun `cancelled, queued and failed requests give everything back`() = runTest {
        repeat(20) { round ->
            val jobs = listOf("a", "b", "c").flatMap { addon -> (1..4).map { hold("$addon$it") } }
            runCurrent()
            assertEquals("round $round", listOf("a1", "a2", "a3"), running)
            advance(round * 300L)
            // Cancelling a running request starts a queued one, which is cancelled before it resumes.
            jobs.forEach { it.cancel() }
            runCurrent()
            assertEquals("round $round", 0, running.size)
            runCatching { limiter.withPermit<Unit>("a") { error("offline") } }
        }
    }

    private fun TestScope.advance(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    /** Runs a request that never answers; the first letter of [name] is its addon. */
    private fun TestScope.hold(name: String, response: AddonResponse = AddonResponse()): Job = launch {
        limiter.withPermit(name.take(1), response) {
            running += name
            try {
                awaitCancellation()
            } finally {
                running -= name
            }
        }
    }
}
