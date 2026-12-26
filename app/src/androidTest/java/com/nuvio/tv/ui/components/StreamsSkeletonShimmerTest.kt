package com.nuvio.tv.ui.components

import androidx.compose.runtime.Recomposer
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.nuvio.tv.ui.theme.NuvioTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StreamsSkeletonShimmerTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun shimmerMovesWithoutRecomposing() {
        composeRule.mainClock.autoAdvance = false
        composeRule.setContent { NuvioTheme { StreamsSkeletonList() } }
        repeat(10) { composeRule.mainClock.advanceTimeByFrame() }
        val firstFrame = capture()
        val recompositions = recompositionCount()

        repeat(30) { composeRule.mainClock.advanceTimeByFrame() }

        assertEquals("recompositions in 30 frames", 0L, recompositionCount() - recompositions)
        assertFalse("the shimmer must still move", capture().sameAs(firstFrame))
    }

    private fun capture() = composeRule.onRoot().captureToImage().asAndroidBitmap()

    private fun recompositionCount() = composeRule.runOnUiThread {
        Recomposer.runningRecomposers.value.sumOf { it.changeCount }
    }
}
