package com.nuvio.tv.data.simkl

import com.nuvio.tv.core.tracking.TrackingCatalogReference
import com.nuvio.tv.core.tracking.TrackingEpisode
import com.nuvio.tv.core.tracking.TrackingExternalIds
import com.nuvio.tv.core.tracking.TrackingHistoryItem
import com.nuvio.tv.core.tracking.TrackingMediaKind
import com.nuvio.tv.core.tracking.TrackingMediaReference
import com.nuvio.tv.data.local.TraktSettingsDataStore
import com.nuvio.tv.profileManagerMock
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import kotlin.random.Random
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A batch mark finds its rows through [SimklEntryIndex], and finds the same rows a full scan does. */
class SimklMarkIndexTest {

    @Test
    fun `marking a season never reads the ids of unrelated library rows`() = runBlocking {
        var reads = 0
        val rows = List(200) { id ->
            val ids = mapOf("simkl" to JsonPrimitive(id + 1), "imdb" to JsonPrimitive("tt${id + 1}"))
            val counted = object : Map<String, JsonElement> by ids {
                override fun get(key: String): JsonElement? = ids[key].also { reads++ }
            }
            SimklLibraryEntry(show = SimklMedia(title = "Series $id", ids = counted))
        }
        val snapshot = SimklSyncSnapshot(entries = rows)
        val index = SimklEntryIndex(rows)
        val season = List(25) { number ->
            TrackingHistoryItem(
                TrackingMediaReference(
                    TrackingMediaKind.SHOW, "New series", ids = TrackingExternalIds(imdb = "tt999"),
                    episode = TrackingEpisode(season = 1, number = number + 1)
                )
            )
        }
        reads = 0

        val harness = SimklMarkHarness()
        val (marked, _) = harness.mark(snapshot, index, season, "{}")

        assertEquals(25, marked.entries.last().watchedEpisodesCount)
        assertEquals(0, reads)

        // Every episode is a repeat now, so each one looks for an open rewatch run. There is none.
        val markedIndex = SimklEntryIndex(marked.entries)
        reads = 0

        val (again, sent) = harness.mark(marked, markedIndex, season, "{}")

        assertEquals(marked, again)
        assertEquals("", sent)
        assertEquals(0, reads)
    }

    @Test
    fun `random libraries get the same marks with the index as with a full scan`() = runBlocking {
        val harness = SimklMarkHarness()
        var matched = 0
        var unmatched = 0
        var rewatches = 0
        repeat(3_000) { seed ->
            val case = SimklRandomMarks(seed)
            val rows = case.snapshot.entries
            val index = SimklEntryIndex(rows)
            case.marks.forEach { mark ->
                val target = mark.media.toSimklMedia()
                val type = mark.media.kind.toSimklMediaType()
                val result = SimklScrobbleResult(SimklScrobbleOutcome.SCROBBLE, null, 100.0, type, target, null)
                val row = scan(rows, target)
                assertEquals("seed=$seed", row, index.indexOfMatchingMedia(rows, target))
                assertEquals("seed=$seed", scan(rows, target, type), index.indexOfMatchingEntry(rows, result))
                if (row < 0) unmatched++ else matched++
            }
            val scanned = harness.mark(case.snapshot, null, case.marks, case.response)
            assertEquals("seed=$seed", scanned, harness.mark(case.snapshot, index, case.marks, case.response))
            if ("rewatch" in scanned.second) rewatches++
        }
        // Without these the libraries above would prove little.
        assertTrue("$matched $unmatched $rewatches", matched > 500 && unmatched > 500 && rewatches > 500)
    }

    @Test
    fun `a title fallback ignores case the way the scan does`() {
        val rows = listOf("İntikam", "ΟΔΟΣ").map { title -> SimklLibraryEntry(show = SimklMedia(title = title)) }
        val index = SimklEntryIndex(rows)
        val expected = listOf("intikam" to 0, "INTIKAM" to 0, "ıntikam" to 0, "οδοσ" to 1, "οδος" to 1, "intikan" to -1)
        for ((title, row) in expected) {
            assertEquals(title, row, scan(rows, SimklMedia(title = title)))
            assertEquals(title, row, index.indexOfMatchingMedia(rows, SimklMedia(title = title)))
        }
    }

    /** The scan every lookup of a mark used to do: the first row of the wanted type, else the first match. */
    private fun scan(rows: List<SimklLibraryEntry>, target: SimklMedia, type: SimklMediaType? = null): Int {
        var fallback = -1
        rows.forEachIndexed { index, row ->
            if (row.media?.matchesTarget(target) != true) return@forEachIndexed
            if (type == null || row.mediaType == type) return index
            if (fallback < 0) fallback = index
        }
        return fallback
    }
}

/** Runs marks through the real writer against a snapshot; returns the new snapshot and what was sent. */
internal class SimklMarkHarness {
    private val state = MutableStateFlow(SimklSyncState())
    private var index: SimklEntryIndex? = null
    private var response = ""
    private var sent = ""

    private val repository = mockk<SimklSyncRepository>(relaxed = true) {
        every { this@mockk.state } returns this@SimklMarkHarness.state
        every { currentEntryIndex() } answers { index }
    }
    private val auth = mockk<SimklAuthRepository> {
        every { this@mockk.state } returns MutableStateFlow(SimklAuthState(isAuthenticated = true, accountType = "pro"))
    }
    private val settings = mockk<TraktSettingsDataStore> {
        every { simklRewatchMode } returns MutableStateFlow(SimklRewatchMode.AUTOMATIC)
    }
    private val client = SimklApiClient(
        SimklHttpEngine { _, url, _, body -> sent += "$url $body"; SimklRawHttpResponse(200, response) },
        SimklApiConfiguration("client-id", "nuvio", "1.0"), { testSimklAuthorization() }, {}, sleep = {}
    )
    private val service = SimklMutationService(client) { receipt ->
        state.value = SimklSyncState(state.value.snapshot.applyMutationReceipt(receipt, 1_780_000_000_000L, index))
    }
    private val profiles = profileManagerMock()
    private val writer = SimklTrackingHistoryWriter(
        service, repository, profiles, settings, auth, mockk(relaxed = true)
    )

    suspend fun mark(
        snapshot: SimklSyncSnapshot,
        index: SimklEntryIndex?,
        items: List<TrackingHistoryItem>,
        response: String
    ): Pair<SimklSyncSnapshot, String> {
        state.value = SimklSyncState(snapshot)
        this.index = index
        this.response = response
        sent = ""
        writer.addToHistory(1, items)
        // The mocks would otherwise keep every call of thousands of cases.
        clearMocks(repository, auth, settings, profiles, answers = false)
        return state.value.snapshot to sent
    }
}

/** A small library full of duplicate and contradicting ids, and a batch of marks against it. */
internal class SimklRandomMarks(seed: Int) {
    private val random = Random(seed)
    private val pool = if (random.nextBoolean()) 4 else 25

    private fun <T> pick(vararg values: T): T = values[random.nextInt(values.size)]
    private fun <T> sometimes(value: () -> T): T? = if (random.nextInt(3) == 0) value() else null
    private fun id(): Long = 1L + random.nextInt(pool)
    private fun title(): String? = pick("Alpha", "ALPHA", " alpha ", "Beta", "beta", "Gamma ${id()}", "Delta ${id()}", null)
    private fun year(): Int? = pick(null, 2001, 2002)

    private fun ids() = TrackingExternalIds(
        simkl = sometimes(::id),
        imdb = sometimes { pick("tt", "TT") + id() },
        tmdb = sometimes(::id),
        tvdb = sometimes { id().toString() },
        mal = sometimes(::id),
        anidb = sometimes(::id),
        anilist = sometimes(::id),
        kitsu = sometimes(::id)
    )

    private fun media() = TrackingMediaReference(TrackingMediaKind.SHOW, title(), year(), ids()).toSimklMedia()

    private fun date(): String? = sometimes { "2026-05-0${1 + random.nextInt(9)}T10:00:00Z" }

    private fun row(): SimklLibraryEntry {
        val type = pick(*SimklMediaType.entries.toTypedArray())
        val media = if (random.nextInt(20) == 0) null else media()
        return SimklLibraryEntry(
            mediaType = type,
            lastWatchedAt = date(),
            status = pick(null, *SimklListStatus.entries.toTypedArray()),
            lastWatched = pick(null, "S01E02", "S02E01", "E3"),
            nextToWatch = pick(null, "S01E03", "S02E02", "E4"),
            show = media.takeIf { type != SimklMediaType.MOVIES },
            movie = media.takeIf { type == SimklMediaType.MOVIES },
            animeType = pick(null, "tv", "movie"),
            seasons = List(random.nextInt(3)) {
                SimklSeason(
                    pick(null, 0, 1, 2),
                    List(random.nextInt(4)) {
                        SimklEpisode(
                            number = 1 + random.nextInt(4),
                            watchedAt = date(),
                            tvdb = sometimes { SimklEpisodeMapping(random.nextInt(3), 1 + random.nextInt(4)) }
                        )
                    }
                )
            }
        )
    }

    private val sessions = List(random.nextInt(3)) { number ->
        row().copy(isRewatch = true, rewatchId = number + 1L, rewatchStatus = pick("active", "closed"))
    }

    val snapshot = SimklSyncSnapshot(
        isInitialized = true,
        entries = List(random.nextInt(14)) { row() },
        playback = List(random.nextInt(4)) { number ->
            val type = pick(*SimklMediaType.entries.toTypedArray())
            val media = media()
            SimklPlaybackSession(
                id = number + 1L,
                progress = 40.0,
                pausedAt = date(),
                episode = SimklPlaybackEpisode(pick(null, 1, 2), 1 + random.nextInt(4)).takeIf { type != SimklMediaType.MOVIES },
                show = media.takeIf { type == SimklMediaType.SHOWS },
                anime = media.takeIf { type == SimklMediaType.ANIME },
                movie = media.takeIf { type == SimklMediaType.MOVIES }
            )
        },
        rewatchSessions = sessions,
        rewatchRuns = deriveSimklRewatchRuns(sessions, offerRuns = true)
    )

    val marks: List<TrackingHistoryItem> = List(1 + random.nextInt(2)) {
        val kind = pick(*TrackingMediaKind.entries.toTypedArray())
        // Half of the titles are taken from the library, the way a mark of a known show is.
        val known = snapshot.entries.randomOrNull(random)?.media?.takeIf { random.nextBoolean() }
        val media = TrackingMediaReference(
            kind = kind,
            title = (if (known != null) known.title else title())?.takeIf(String::isNotBlank) ?: "Alpha",
            year = year(),
            ids = known?.toTrackingExternalIds() ?: ids(),
            catalog = sometimes { TrackingCatalogReference("tt${id()}", "series", "${pick("mal", "kitsu")}:${id()}:${1 + random.nextInt(4)}") }
        )
        val season = pick(null, 0, 1, 2)
        List(if (kind == TrackingMediaKind.MOVIE) 1 else 1 + random.nextInt(4)) { number ->
            TrackingHistoryItem(
                media = media.copy(
                    episode = TrackingEpisode(season, number + 1).takeIf { kind != TrackingMediaKind.MOVIE }
                ),
                watchedAtEpochMs = sometimes { 1_777_600_000_000L + random.nextInt(9) * 86_400_000L },
                isRewatch = random.nextInt(6) == 0
            )
        }
    }.flatten()

    /** The answer to the marks, naming a status for some of them. */
    val response: String = buildJsonObject {
        putJsonObject("added") {
            put("episodes", marks.size)
            putJsonArray("statuses") {
                marks.distinctBy { mark -> mark.media.stableKey }.forEach { mark ->
                    addJsonObject {
                        val media = mark.media.toSimklMedia()
                        putJsonObject("request") {
                            put("title", media.title)
                            put("ids", JsonObject(media.ids))
                        }
                        putJsonObject("response") {
                            put("status", pick(null, *SimklListStatus.entries.toTypedArray())?.apiValue)
                            put("simkl_type", pick(null, "movie", "tv", "anime"))
                            put("anime_type", pick(null, "tv", "movie"))
                        }
                    }
                }
            }
        }
    }.toString()
}
