package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.domain.model.WatchedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.random.Random

/** The set and map lookups of the older-series scan must pick what the per-series scans they replaced picked. */
class ContinueWatchingOlderSeedLookupTest {
    // Ids that are a prefix of another id, with and without the separator.
    private val ids = listOf("tt1", "tt12", "tt1|2", "tt1|2|3", "tmdb:1", "tmdb:12", "|", "", "tt1|", " tt1", "TT1")

    @Test
    fun `resolved ids match a prefix scan of every cache key`() {
        val random = Random(1)
        repeat(2_000) {
            val keys = List(random.nextInt(8)) {
                val suffix = listOf("|1|2|unaired=true", "|-1|-1|unaired=false|excluded=1,2", "|1", "").random(random)
                ids.random(random) + suffix
            }.toSet()

            val expected = ids.filter { contentId -> keys.none { it.startsWith("$contentId|") } }

            val resolved = contentIdsWithNextUpResolution(keys)
            assertEquals("keys=$keys", expected, ids.filter { it !in resolved })
        }
    }

    @Test
    fun `furthest episode matches a filter and max per series, ties included`() {
        val random = Random(2)
        fun number() = if (random.nextInt(6) == 0) null else random.nextInt(4)
        repeat(2_000) {
            val items = List(random.nextInt(40)) { index ->
                WatchedItem(ids.random(random), "series", "Title $index", number(), number(), watchedAt = random.nextLong(5))
            }
            val wanted = ids.shuffled(random).take(random.nextInt(ids.size + 1)).toSet()

            val furthest = furthestWatchedEpisodes(items, wanted)

            ids.forEach { contentId ->
                val expected = items
                    .filter { it.contentId == contentId && it.season != null && it.episode != null }
                    .maxWithOrNull(compareBy({ it.season }, { it.episode }))
                    .takeIf { contentId in wanted }
                assertSame("id=$contentId items=$items", expected, furthest[contentId])
            }
        }
    }
}
