package com.nuvio.tv.bench

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.nuvio.tv.domain.model.ExperienceMode
import com.nuvio.tv.domain.model.HomeLayout
import com.nuvio.tv.domain.model.PosterShape
import com.nuvio.tv.domain.model.SavedLibraryItem
import com.nuvio.tv.domain.model.ServerCapabilities
import com.nuvio.tv.domain.model.ServerConfiguration
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.model.WatchedItem
import dagger.hilt.android.EntryPointAccessors
import io.github.jan.supabase.auth.user.UserInfo
import io.github.jan.supabase.auth.user.UserSession
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.ExperimentalTime
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith

/** Writes account state through the production stores. Driven by .github/10wh-drive.sh. */
@OptIn(ExperimentalTime::class)
@RunWith(AndroidJUnit4::class)
class StartupSeedTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
    private val args = InstrumentationRegistry.getArguments()
    private val entry = EntryPointAccessors.fromApplication(app, StartupBenchEntryPoint::class.java)

    @Test
    fun run() = runBlocking {
        when (args.getString("phase")) {
            "config" -> check(
                entry.serverConfigurationStore().saveCustom(
                    ServerConfiguration(
                        backendUrl = "http://10.0.2.2:8098",
                        publishableKey = "bench-key",
                        capabilities = ServerCapabilities(emailPasswordAuth = true, tvLogin = false),
                        isCustom = true
                    )
                )
            )
            "data" -> seedData(args.getString("n")!!.toInt())
            "session" -> seedSession(args.getString("token")!!)
            "profile" -> {
                val manager = entry.profileManager()
                manager.profiles.first { it.isNotEmpty() }
                check(manager.createProfile("Second", "#1E88E5") != null)
            }
            "remember" -> {
                val manager = entry.profileManager()
                val id = args.getString("id")!!.toInt()
                manager.profiles.first { list -> list.any { it.id == id } }
                manager.setActiveProfile(id)
                manager.setRememberLastProfileEnabled(true)
                check(manager.currentPersistedActiveProfileId() == id)
            }
            // Empty string: nothing was ever synced.
            "locks" -> entry.lockStates().replaceAll(
                args.getString("map").orEmpty().split(",").filter { it.contains("=") }
                    .associate { it.substringBefore("=").toInt() to it.substringAfter("=").toBoolean() }
            )
            "unseen" -> entry.onboarding().setHasSeenAuthQrOnFirstLaunch(false)
            else -> error("phase")
        }
        Thread.sleep(1500) // SharedPreferences.apply and shadow copies
    }

    private suspend fun seedSession(token: String) {
        val manager = entry.auth().sessionManager
        if (token == "none") {
            manager.deleteSession()
            entry.authNotice().markNuvioExplicitLogout()
            return
        }
        val valid = token == "valid"
        manager.saveSession(
            UserSession(
                accessToken = "access-$token",
                refreshToken = "refresh-$token",
                expiresIn = if (valid) 30L * 86_400 else 3_600,
                tokenType = "bearer",
                user = UserInfo(aud = "authenticated", id = "00000000-0000-4000-8000-000000000001", email = "bench@example.com"),
                expiresAt = if (valid) Clock.System.now() + 30.days else Clock.System.now() - 1.days
            )
        )
        entry.authNotice().markNuvioAuthenticated()
    }

    private suspend fun seedData(n: Int) {
        entry.onboarding().setHasSeenAuthQrOnFirstLaunch(true)
        entry.experienceMode().setMode(ExperienceMode.ADVANCED)
        entry.layout().setLayout(HomeLayout.MODERN)
        val addons = entry.addonPreferences()
        addons.installedAddonUrls.first().forEach { addons.removeAddon(it) }
        addons.addAddon("http://10.0.2.2:8099/bench")
        val now = System.currentTimeMillis()
        entry.watchProgress().saveProgressBatch(
            List(n) { i ->
                val series = i % 3 != 0
                val id = "tt%07d".format(if (series) 5_000_000 + i / 12 else i)
                WatchProgress(
                    contentId = id,
                    contentType = if (series) "series" else "movie",
                    name = "Benchmark title number $i",
                    poster = "http://10.0.2.2:8099/img/$id/poster.png",
                    backdrop = "http://10.0.2.2:8099/img/$id/backdrop.png",
                    logo = null,
                    videoId = if (series) "$id:1:${i % 12 + 1}" else id,
                    season = if (series) 1 else null,
                    episode = if (series) i % 12 + 1 else null,
                    episodeTitle = if (series) "Episode ${i % 12 + 1}" else null,
                    position = if (i % 4 == 0) 1_200_000L else 2_650_000L,
                    duration = 2_700_000L,
                    lastWatched = now - i * 3_600_000L
                )
            }
        )
        (0 until n * 2).chunked(2_000).forEach { chunk ->
            entry.watchedItems().markAsWatchedBatch(
                chunk.map { i ->
                    val id = "tt%07d".format(5_000_000 + i / 24)
                    WatchedItem(id, "series", "Benchmark series ${i / 24}", 1 + i % 24 / 12, 1 + i % 12, now - i * 600_000L)
                }
            )
        }
        entry.library().applyRemoteSnapshot(
            profileId = 1,
            remoteItems = List(n / 2) { i ->
                SavedLibraryItem(
                    id = "tt%07d".format(7_000_000 + i),
                    type = if (i % 2 == 0) "movie" else "series",
                    name = "Library title $i",
                    poster = "http://10.0.2.2:8099/img/lib$i/poster.png",
                    posterShape = PosterShape.POSTER,
                    background = "http://10.0.2.2:8099/img/lib$i/bg.png",
                    description = "A description of ordinary length for a title kept in the library. ".repeat(4),
                    releaseInfo = "${1980 + i % 45}",
                    imdbRating = 7.1f,
                    genres = listOf("Drama", "Comedy"),
                    addonBaseUrl = "http://10.0.2.2:8099/bench",
                    addedAt = now - i * 60_000L
                )
            },
            cursorEventId = 1L
        )
        val dir = java.io.File(app.filesDir, "datastore")
        android.util.Log.i("10WH", "10WH|seed|n=$n|datastoreBytes=${dir.listFiles().orEmpty().filter { it.name.endsWith("_pb") }.sumOf { it.length() }}")
    }
}
