package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBadge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class StreamPresentationPipelineTest {

    private fun testStream(
        name: String,
        addonName: String,
        infoHash: String? = null,
        badges: List<StreamBadge> = emptyList()
    ) = Stream(
        name = name,
        title = name,
        description = null,
        url = if (infoHash == null) "https://example.com/$addonName/$name" else null,
        ytId = null,
        infoHash = infoHash,
        fileIdx = null,
        externalUrl = null,
        behaviorHints = null,
        addonName = addonName,
        addonLogo = null,
        badges = badges
    )

    @Test
    fun `applyBadgedStreams updates matching groups and preserves untouched group identity`() {
        val untouchedGroup = AddonStreams(
            addonName = "AddonA",
            addonLogo = null,
            streams = listOf(testStream("s1", "AddonA"))
        )
        val targetStream = testStream("s2", "AddonB", infoHash = "abc123")
        val targetGroup = AddonStreams(
            addonName = "AddonB",
            addonLogo = null,
            streams = listOf(targetStream)
        )
        val badge = StreamBadge(name = "4K")
        val badged = targetStream.copy(badges = listOf(badge))

        val result = applyBadgedStreams(
            addonStreams = listOf(untouchedGroup, targetGroup),
            badgedByKey = mapOf(badged.badgeMergeKey() to badged)
        )

        assertSame(untouchedGroup, result[0])
        assertEquals(listOf(badge), result[1].streams.single().badges)
    }

    @Test
    fun `reconcilePresentationCommit preserves concurrent addon filter selection`() {
        val sA = testStream("a1", "AddonA")
        val sB = testStream("b1", "AddonB")
        val groups = listOf(
            AddonStreams("AddonA", null, listOf(sA)),
            AddonStreams("AddonB", null, listOf(sB))
        )
        val presentation = StreamPresentationResult(
            mergedAddonStreams = groups,
            allStreams = listOf(sA, sB),
            availableAddons = listOf("AddonA", "AddonB"),
            currentFilter = null,
            fullFiltered = listOf(sA, sB),
            selectedAutoPlayStream = null
        )
        val liveState = StreamScreenUiState(
            selectedAddonFilter = "AddonB",
            filteredStreams = listOf(sB)
        )

        val committed = reconcilePresentationCommit(
            currentState = liveState,
            presentation = presentation,
            snapshotBadgedStreams = emptyMap(),
            autoPlayAllowed = false,
            groupStreams = ::groupStreamsByProvider
        )

        assertEquals("AddonB", committed.currentFilter)
        assertEquals(listOf(sB), committed.fullFiltered)
        assertEquals(listOf(sB), committed.paginatedStreams)
    }

    @Test
    fun `reconcilePresentationCommit does not resurrect consumed autoplay`() {
        val sA = testStream("a1", "AddonA")
        val presentation = StreamPresentationResult(
            mergedAddonStreams = listOf(AddonStreams("AddonA", null, listOf(sA))),
            allStreams = listOf(sA),
            availableAddons = listOf("AddonA"),
            currentFilter = null,
            fullFiltered = listOf(sA),
            selectedAutoPlayStream = sA
        )

        val committed = reconcilePresentationCommit(
            currentState = StreamScreenUiState(),
            presentation = presentation,
            snapshotBadgedStreams = emptyMap(),
            autoPlayAllowed = false,
            groupStreams = ::groupStreamsByProvider
        )

        assertNull(committed.effectiveAutoPlayStream)
    }

    @Test
    fun `reconcilePresentationCommit preserves badges added during background presentation`() {
        val rawStream = testStream("a1", "AddonA", infoHash = "deadbeef")
        val badge = StreamBadge(name = "HDR")
        val badgedStream = rawStream.copy(badges = listOf(badge))
        val presentation = StreamPresentationResult(
            mergedAddonStreams = listOf(AddonStreams("AddonA", null, listOf(rawStream))),
            allStreams = listOf(rawStream),
            availableAddons = listOf("AddonA"),
            currentFilter = null,
            fullFiltered = listOf(rawStream),
            selectedAutoPlayStream = null
        )
        val liveState = StreamScreenUiState(
            addonStreams = listOf(AddonStreams("AddonA", null, listOf(badgedStream))),
            allStreams = listOf(badgedStream),
            filteredStreams = listOf(badgedStream)
        )

        val committed = reconcilePresentationCommit(
            currentState = liveState,
            presentation = presentation,
            snapshotBadgedStreams = emptyMap(),
            autoPlayAllowed = false,
            groupStreams = ::groupStreamsByProvider
        )

        assertEquals(listOf(badge), committed.addonStreams.single().streams.single().badges)
        assertEquals(listOf(badge), committed.allStreams.single().badges)
        assertEquals(listOf(badge), committed.fullFiltered.single().badges)
    }

    @Test
    fun `reconcilePresentationCommit reuses precomputed filtered list when state is unchanged`() {
        val sA = testStream("a1", "AddonA")
        val precomputed = listOf(sA)
        val presentation = StreamPresentationResult(
            mergedAddonStreams = listOf(AddonStreams("AddonA", null, listOf(sA))),
            allStreams = listOf(sA),
            availableAddons = listOf("AddonA"),
            currentFilter = null,
            fullFiltered = precomputed,
            selectedAutoPlayStream = null
        )
        var groupCalls = 0

        val committed = reconcilePresentationCommit(
            currentState = StreamScreenUiState(filteredStreams = precomputed),
            presentation = presentation,
            snapshotBadgedStreams = emptyMap(),
            autoPlayAllowed = false,
            groupStreams = {
                groupCalls++
                it
            }
        )

        assertEquals(0, groupCalls)
        assertSame(precomputed, committed.fullFiltered)
    }
}
