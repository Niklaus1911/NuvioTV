package com.nuvio.tv.ui.screens.player

import com.nuvio.tv.domain.model.Subtitle
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Loads the "Sync by line" list through the real dialog functions, with one thread standing in for main. */
class SubtitleTimingCueLoadTest {

    private lateinit var mainThread: Thread
    private val main = Executors.newSingleThreadExecutor { task -> Thread(task).also { mainThread = it } }
        .asCoroutineDispatcher()
    private val scope = CoroutineScope(main)
    private val server = MockWebServer()
    private val state = MutableStateFlow(PlayerUiState())
    private var loadJob: Job? = null
    private val controller = mockk<PlayerRuntimeController>(relaxed = true)

    private val parseStarted = CountDownLatch(1)
    private val finishParse = CountDownLatch(1)
    @Volatile private var parseThread: Thread? = null

    @Before
    fun setUp() {
        val first = MockResponse()
            .setBody("1\n00:00:01,000 --> 00:00:02,000\n<i>Hello</i>\n\n2\n00:00:03,000 --> 00:00:04,000\nשלום.\n")
        val second = MockResponse().setBody("1\n00:00:05,000 --> 00:00:06,000\nSecond\n")
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = if (request.path == "/first.srt") first else second
        }
        server.start()
        state.value = PlayerUiState(selectedAddonSubtitle = subtitle("first"))
        every { controller._uiState } returns state
        every { controller.scope } returns scope
        every { controller.currentStreamUrl } returns "https://video.example/v.mkv"
        every { controller.currentHeaders } returns emptyMap()
        every { controller.streamSubtitles } returns emptyList()
        every { controller.currentEpisode } returns null
        every { controller.subtitleAutoSyncLoadJob } answers { loadJob }
        every { controller.subtitleAutoSyncLoadJob = any() } answers { loadJob = firstArg() }
        mockkObject(PlayerSubtitleCueParser)
    }

    @After
    fun tearDown() {
        finishParse.countDown()
        unmockkObject(PlayerSubtitleCueParser)
        scope.cancel()
        main.close()
        server.shutdown()
    }

    @Test
    fun `cues are parsed off the main thread`() = runBlocking {
        every { PlayerSubtitleCueParser.parseFromText(any(), any()) } answers {
            parseThread = Thread.currentThread()
            callOriginal()
        }

        withContext(main) { controller.showSubtitleTimingDialog() }
        val loaded = withTimeout(10_000) { state.first { it.subtitleAutoSyncCues.isNotEmpty() } }

        assertNotSame(mainThread, parseThread)
        assertEquals(
            listOf(
                SubtitleSyncCue(1_000, 2_000, "Hello"),
                SubtitleSyncCue(3_000, 4_000, "\u202B\u200Fשלום.\u202C")
            ),
            loaded.subtitleAutoSyncCues
        )
        assertEquals(false, loaded.subtitleAutoSyncLoading)
        assertNull(loaded.subtitleAutoSyncError)
    }

    @Test
    fun `cues of a subtitle that was replaced while parsing are dropped`() = runBlocking {
        val job = openDialogAndHoldParse()

        state.update { it.copy(selectedAddonSubtitle = subtitle("second")) }
        finishParse.countDown()
        withTimeout(10_000) { job.join() }

        assertEquals(emptyList<SubtitleSyncCue>(), state.value.subtitleAutoSyncCues)
        assertNull(state.value.subtitleAutoSyncError)
    }

    @Test
    fun `closing the dialog while parsing cancels the load`() = runBlocking {
        val job = openDialogAndHoldParse()

        withTimeout(5_000) { withContext(main) { controller.dismissSubtitleTimingDialog() } }
        finishParse.countDown()
        withTimeout(10_000) { job.join() }

        assertTrue(job.isCancelled)
        assertEquals(false, state.value.showSubtitleTimingDialog)
        assertEquals(emptyList<SubtitleSyncCue>(), state.value.subtitleAutoSyncCues)
        assertNull(state.value.subtitleAutoSyncError)
    }

    @Test
    fun `reopening after closing mid-parse loads the subtitle that replaced a loaded one`() = runBlocking {
        withContext(main) { controller.showSubtitleTimingDialog() }
        withTimeout(10_000) { state.first { it.subtitleAutoSyncCues.isNotEmpty() } }
        withContext(main) { controller.dismissSubtitleTimingDialog() }
        state.update { it.copy(selectedAddonSubtitle = subtitle("second")) }

        val job = openDialogAndHoldParse()
        withTimeout(5_000) { withContext(main) { controller.dismissSubtitleTimingDialog() } }
        finishParse.countDown()
        withTimeout(10_000) { job.join() }
        withContext(main) { controller.showSubtitleTimingDialog() }

        val reopened = withTimeout(10_000) { state.first { !it.subtitleAutoSyncLoading } }
        assertEquals(listOf(SubtitleSyncCue(5_000, 6_000, "Second")), reopened.subtitleAutoSyncCues)
    }

    @Test
    fun `a parse failure still shows its message`() = runBlocking {
        every { PlayerSubtitleCueParser.parseFromText(any(), any()) } throws IllegalStateException("bad file")

        withContext(main) { controller.showSubtitleTimingDialog() }
        val failed = withTimeout(10_000) { state.first { it.subtitleAutoSyncError != null } }

        assertEquals("bad file", failed.subtitleAutoSyncError)
        assertEquals(false, failed.subtitleAutoSyncLoading)
    }

    private suspend fun openDialogAndHoldParse(): Job {
        every { PlayerSubtitleCueParser.parseFromText(any(), any()) } answers {
            parseStarted.countDown()
            finishParse.await(10, TimeUnit.SECONDS)
            callOriginal()
        }
        withContext(main) { controller.showSubtitleTimingDialog() }
        assertTrue(parseStarted.await(10, TimeUnit.SECONDS))
        return checkNotNull(loadJob)
    }

    private fun subtitle(id: String) =
        Subtitle(id = id, url = server.url("/$id.srt").toString(), lang = "en", addonName = "Addon", addonLogo = null)
}
