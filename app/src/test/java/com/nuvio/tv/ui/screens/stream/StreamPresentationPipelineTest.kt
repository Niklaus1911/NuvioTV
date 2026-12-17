package com.nuvio.tv.ui.screens.stream

import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamBadge
import org.junit.Assert.assertEquals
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
    fun `badge batch preserves playback links resolved after matching started`() {
        val raw = testStream("a", "Addon", infoHash = "abc123")
        val prepared = raw.copy(url = "https://example.com/resolved")
        val matched = raw.copy(badges = listOf(StreamBadge(name = "HDR")))
        val group = AddonStreams("Addon", null, listOf(prepared))

        val result = applyBadgedStreams(listOf(group), mapOf(raw.badgeMergeKey() to matched))

        assertEquals(prepared.copy(badges = matched.badges), result.single().streams.single())
    }

    @Test
    fun `empty badge result preserves current badges`() {
        val raw = testStream("a", "Addon", infoHash = "abc123")
        val current = raw.copy(badges = listOf(StreamBadge(name = "HDR")))
        val group = AddonStreams("Addon", null, listOf(current))

        val result = applyBadgedStreams(listOf(group), mapOf(raw.badgeMergeKey() to raw))

        assertSame(current, result.single().streams.single())
    }
}
