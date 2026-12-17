package com.nuvio.tv.ui.screens.player

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackTimelineLiveFlowTest {

    @Test
    fun `live flow ignores position and buffer ticks`() = runTest {
        val timeline = MutableStateFlow(PlaybackTimelineState(isLive = false))
        val emitted = mutableListOf<Boolean>()
        val collector: Job = launch {
            playbackIsLiveFlow(timeline).collect { emitted += it }
        }

        runCurrent()
        timeline.value = timeline.value.copy(currentPosition = 1_000L)
        runCurrent()
        timeline.value = timeline.value.copy(bufferedPosition = 2_000L)
        runCurrent()
        timeline.value = timeline.value.copy(isLive = true)
        runCurrent()
        timeline.value = timeline.value.copy(currentPosition = 3_000L)
        runCurrent()
        collector.cancel()

        assertEquals(listOf(false, true), emitted)
    }
}
