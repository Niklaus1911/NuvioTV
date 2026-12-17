package com.nuvio.tv.data.local

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileDataStoreShadowCopyTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `rapid schedules are coalesced without overlapping and copy the final state`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        var state = 0
        val copiedStates = mutableListOf<Int>()
        val activeCopies = AtomicInteger(0)
        val maximumConcurrency = AtomicInteger(0)
        val coalescer = ShadowCopyCoalescer(scope, dispatcher) {
            val active = activeCopies.incrementAndGet()
            maximumConcurrency.updateAndGet { current -> maxOf(current, active) }
            val copiedState = state
            delay(1)
            copiedStates += copiedState
            activeCopies.decrementAndGet()
        }

        coalescer.schedule()
        runCurrent()
        repeat(100) { index ->
            state = index
            coalescer.schedule()
        }
        advanceUntilIdle()

        assertEquals(1, maximumConcurrency.get())
        assertTrue("copy count was ${copiedStates.size}", copiedStates.size < 10)
        assertEquals(99, copiedStates.last())
    }

    @Test
    fun `schedule racing with a finishing copy is run as a trailing copy`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(dispatcher)
        val firstCopyFinishing = CompletableDeferred<Unit>()
        val releaseFirstCopy = CompletableDeferred<Unit>()
        var copyCount = 0
        val coalescer = ShadowCopyCoalescer(scope, dispatcher) {
            copyCount++
            if (copyCount == 1) {
                firstCopyFinishing.complete(Unit)
                releaseFirstCopy.await()
            }
        }

        coalescer.schedule()
        runCurrent()
        firstCopyFinishing.await()
        coalescer.schedule()
        releaseFirstCopy.complete(Unit)
        advanceUntilIdle()

        assertEquals(2, copyCount)
    }

    @Test
    fun `failed temporary copy preserves backup and removes temporary file`() {
        val source = temporaryFolder.newFile("source")
        val backup = temporaryFolder.newFile("backup")
        source.writeText("new backup")
        backup.writeText("known good")

        assertTrue(copyFileAtomically(source, backup))
        assertEquals("new backup", backup.readText())
        backup.writeText("known good")

        val copied = copyFileAtomically(source, backup) { _, temporary ->
            temporary.writeText("partial copy")
            throw IOException("simulated read failure")
        }

        assertFalse(copied)
        assertEquals("known good", backup.readText())
        assertFalse(File("${backup.path}.tmp").exists())
    }
}
