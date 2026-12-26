package com.nuvio.tv.bench

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.StrictMode
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.profile.ProfileManager
import com.nuvio.tv.core.sync.ProfileSyncService
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.local.AppOnboardingDataStore
import com.nuvio.tv.data.local.AuthSessionNoticeDataStore
import com.nuvio.tv.data.local.ExperienceModeDataStore
import com.nuvio.tv.data.local.LayoutPreferenceDataStore
import com.nuvio.tv.data.local.LibraryPreferences
import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.data.local.ProfileLockStateDataStore
import com.nuvio.tv.data.local.ServerConfigurationStore
import com.nuvio.tv.data.local.TmdbSettingsDataStore
import com.nuvio.tv.data.local.WatchProgressPreferences
import com.nuvio.tv.data.local.WatchedItemsPreferences
import com.nuvio.tv.domain.model.LibraryEntryInput
import com.nuvio.tv.domain.model.WatchProgress
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.domain.repository.LibraryRepository
import com.nuvio.tv.domain.repository.WatchProgressRepository
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import io.github.jan.supabase.auth.Auth
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

@EntryPoint
@InstallIn(SingletonComponent::class)
interface StartupBenchEntryPoint {
    fun serverConfigurationStore(): ServerConfigurationStore
    fun auth(): Auth
    fun addonPreferences(): AddonPreferences
    fun onboarding(): AppOnboardingDataStore
    fun authNotice(): AuthSessionNoticeDataStore
    fun experienceMode(): ExperienceModeDataStore
    fun layout(): LayoutPreferenceDataStore
    fun library(): LibraryPreferences
    fun watchProgress(): WatchProgressPreferences
    fun watchedItems(): WatchedItemsPreferences
    fun profileManager(): ProfileManager
    fun lockStates(): ProfileLockStateDataStore
    fun authManager(): AuthManager
    fun addonRepository(): AddonRepository
    fun libraryRepository(): LibraryRepository
    fun watchProgressRepository(): WatchProgressRepository
    fun tmdb(): TmdbSettingsDataStore
    fun debrid(): DebridSettingsDataStore
    fun profileSync(): ProfileSyncService
}

/** Measures a real launch from outside production code. Created before Application.onCreate. */
class StartupProbe : ContentProvider() {
    private val startUptime = if (Build.VERSION.SDK_INT >= 24) Process.getStartUptimeMillis() else SystemClock.uptimeMillis()
    private val opens = ConcurrentHashMap<String, AtomicInteger>()
    private val writes = ConcurrentHashMap<String, AtomicInteger>()
    private val violations = ConcurrentHashMap<String, AtomicInteger>()
    private val violationCount = AtomicInteger()
    private val observers = mutableListOf<FileObserver>()
    @Volatile private var activity: ComponentActivity? = null
    @Volatile private var drawn = false
    private var hooked: Activity? = null

    private fun t() = SystemClock.uptimeMillis() - startUptime
    private fun log(s: String) { Log.i("10WH", "10WH|$s") }

    override fun onCreate(): Boolean {
        val app = context!!.applicationContext as Application
        val flags = app.codeCacheDir
        if (!File(flags, "probe_marks").exists()) return true
        log("mark|provider|ms=${t()}")
        val deep = File(flags, "probe_deep").exists()
        app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) {
                if (activity == null && a is ComponentActivity) {
                    activity = a
                    log("mark|activityCreated|ms=${t()}")
                    watchPicker(a)
                }
            }
            override fun onActivityStarted(a: Activity) = Unit
            override fun onActivityResumed(a: Activity) {
                log("mark|resumed|ms=${t()}")
                if (a !== hooked) {
                    hooked = a
                    val original = a.window.callback
                    a.window.callback = object : Window.Callback by original {
                        override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                            log("mark|key${event.keyCode}.${event.action}|ms=${t()}")
                            return original.dispatchKeyEvent(event)
                        }
                    }
                }
            }
            override fun onActivityPaused(a: Activity) = Unit
            override fun onActivityStopped(a: Activity) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
        if (deep) startDeep(app)
        thread(name = "startup-probe", isDaemon = true) {
            while (!drawn && t() < 60_000) {
                if (activity?.fullyDrawnReporter?.isFullyDrawnReported == true) {
                    drawn = true
                    log("mark|fullyDrawn|ms=${t()}")
                }
                SystemClock.sleep(10)
            }
            snapshot("atDrawn")
            if (deep) {
                SystemClock.sleep(10_000)
                snapshot("drawnPlus10s")
            }
        }
        return true
    }

    /** Logs when the profile picker's title is first laid out on screen. */
    private fun watchPicker(a: Activity) {
        val handler = Handler(Looper.getMainLooper())
        handler.post(object : Runnable {
            override fun run() {
                val shown = roots(a.window.decorView).any { root ->
                    root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false).any { node ->
                        node.size.height > 0 &&
                            node.config.getOrNull(SemanticsProperties.Text)?.any { it.text.contains("watching") } == true
                    }
                }
                if (shown) log("mark|picker|ms=${t()}") else if (t() < 120_000) handler.postDelayed(this, 50)
            }
        })
    }

    private fun roots(view: View): List<RootForTest> =
        listOfNotNull(view as? RootForTest) + ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { roots(g.getChildAt(it)) } }).orEmpty()

    private fun startDeep(app: Application) {
        val mask = FileObserver.OPEN or FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO
        val dirs = listOf(File(app.filesDir, "datastore"), File(app.dataDir, "shared_prefs"), app.filesDir) +
            (app.filesDir.listFiles()?.filter { it.isDirectory && it.name != "datastore" } ?: emptyList())
        dirs.filter { it.exists() }.forEach { dir ->
            @Suppress("DEPRECATION")
            val observer = object : FileObserver(dir.path, mask) {
                override fun onEvent(event: Int, path: String?) {
                    if (path == null || File(dir, path).isDirectory) return
                    val key = "${dir.name}/$path"
                    if (event and OPEN != 0) opens.getOrPut(key) { AtomicInteger() }.incrementAndGet()
                    if (event and (CLOSE_WRITE or MOVED_TO) != 0) writes.getOrPut(key) { AtomicInteger() }.incrementAndGet()
                }
            }
            observer.startWatching()
            observers += observer
        }
        if (Build.VERSION.SDK_INT >= 28) {
            StrictMode.setThreadPolicy(
                StrictMode.ThreadPolicy.Builder().detectDiskReads().detectDiskWrites()
                    .penaltyListener({ it.run() }) { v ->
                        violationCount.incrementAndGet()
                        val at = v.stackTrace.firstOrNull { it.className.startsWith("com.nuvio.tv") && !it.className.contains(".bench.") }
                        val name = at?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                            ?: v.stackTrace.drop(4).firstOrNull { !it.className.startsWith("android.os") && !it.className.startsWith("java.") && !it.className.startsWith("libcore") }?.let { "lib:${it.className.substringAfterLast('.')}.${it.methodName}" }
                            ?: "?"
                        violations.getOrPut(name) { AtomicInteger() }.incrementAndGet()
                    }.build()
            )
        }
        val main = Looper.getMainLooper().thread
        thread(name = "startup-sampler", isDaemon = true, priority = Thread.MAX_PRIORITY) {
            val self = HashMap<String, Long>()
            val blocked = HashMap<String, Long>()
            var last = SystemClock.uptimeMillis()
            var busy = 0L
            var end = Long.MAX_VALUE
            while (SystemClock.uptimeMillis() < end) {
                SystemClock.sleep(8)
                val stack = main.stackTrace
                val state = main.state
                val now = SystemClock.uptimeMillis()
                val dt = now - last
                last = now
                if (drawn && end == Long.MAX_VALUE) end = now + 200
                if (t() > 60_000) break
                if (stack.any { it.methodName == "nativePollOnce" }) continue
                busy += dt
                val at = stack.firstOrNull { it.className.startsWith("com.nuvio.tv") && !it.className.contains(".bench.") }
                    ?.let { "${it.className.substringAfter("com.nuvio.tv.")}.${it.methodName}" }
                    ?: ("sys:" + (stack.getOrNull(0)?.let { "${it.className.substringAfterLast('.')}.${it.methodName}" } ?: "?"))
                self[at] = (self[at] ?: 0) + dt
                if (state != Thread.State.RUNNABLE) blocked[at] = (blocked[at] ?: 0) + dt
            }
            log("main|busyMs=$busy")
            self.entries.sortedByDescending { it.value }.take(30).forEach { log("mainTop|${it.key}|ms=${it.value}") }
            blocked.entries.sortedByDescending { it.value }.take(12).forEach { log("mainBlocked|${it.key}|ms=${it.value}") }
        }
    }

    private fun snapshot(at: String) {
        val io = runCatching { File("/proc/self/io").readLines().joinToString("|") { it.replace(": ", "=") } }.getOrElse { "io=${it.javaClass.simpleName}" }
        log("io|$at|$io")
        log(
            "gc|$at|allocated=${Debug.getRuntimeStat("art.gc.bytes-allocated")}|count=${Debug.getRuntimeStat("art.gc.gc-count")}" +
                "|gcMs=${Debug.getRuntimeStat("art.gc.gc-time")}|cpuMs=${Process.getElapsedCpuTime()}|threads=${Thread.activeCount()}"
        )
        if (opens.isEmpty()) return
        log("files|$at|opens=${opens.values.sumOf { it.get() }}|distinctOpened=${opens.size}|writes=${writes.values.sumOf { it.get() }}|distinctWritten=${writes.size}")
        opens.entries.sortedByDescending { it.value.get() }.take(12).forEach { log("fileOpen|$at|${it.key}|n=${it.value.get()}") }
        writes.entries.sortedByDescending { it.value.get() }.take(20).forEach { log("fileWrite|$at|${it.key}|n=${it.value.get()}") }
        log("mainDisk|$at|violations=${violationCount.get()}")
        violations.entries.sortedByDescending { it.value.get() }.take(20).forEach { log("mainDiskAt|$at|${it.key}|n=${it.value.get()}") }
    }

    /** `adb shell content call`: acts as the user would, through the production repositories. */
    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val e = EntryPointAccessors.fromApplication(context!!.applicationContext, StartupBenchEntryPoint::class.java)
        val out = runBlocking(Dispatchers.IO) {
            when (method) {
                "edit" -> {
                    val n = arg!!
                    e.addonRepository().addAddon("http://10.0.2.2:8099/edit-$n")
                    e.libraryRepository().toggleDefault(LibraryEntryInput(itemId = "tt77-$n", itemType = "movie", title = "Edit $n"))
                    e.watchProgressRepository().saveProgress(
                        WatchProgress(
                            contentId = "tt88-$n", contentType = "movie", name = "Edit $n", poster = null, backdrop = null, logo = null,
                            videoId = "tt88-$n", season = null, episode = null, episodeTitle = null,
                            position = 600_000L, duration = 6_000_000L, lastWatched = System.currentTimeMillis()
                        )
                    )
                    e.tmdb().setLanguage(if (n == "old") "it" else "de")
                    e.debrid().setTorboxApiKey("key-$n")
                    "ok"
                }
                // What the profile screen does for "Add profile".
                "addprofile" -> {
                    val created = e.profileManager().createProfile(arg!!, "#1E88E5")
                    "created=${created != null},uploaded=${e.profileSync().pushToRemote().isSuccess}"
                }
                "signout" -> { e.authManager().signOut(); "ok" }
                else -> {
                    val pm = e.profileManager()
                    val library = e.library().libraryItems.first()
                    val progress = e.watchProgress().allRawProgress.first()
                    "auth=${e.authManager().authState.value.javaClass.simpleName}|active=${pm.activeProfileId.value}" +
                        "|profiles=${pm.profiles.value.map { it.name }}|remember=${pm.rememberLastProfileEnabled.value}" +
                        "|ever=${pm.hasEverSelectedProfile.value}|locks=${e.lockStates().pinEnabled.first()}" +
                        "|qrSeen=${e.onboarding().hasSeenAuthQrOnFirstLaunch.first()}" +
                        "|addons=${e.addonPreferences().installedAddonUrls.first().map { it.substringAfterLast('/') }}" +
                        "|library=${library.size}${library.map { it.id }.filter { it.startsWith("tt77") }.sorted()}" +
                        "|progress=${progress.size}${progress.map { it.contentId }.filter { it.startsWith("tt88") }.sorted()}" +
                        "|lang=${e.tmdb().settings.first().language}|key=${e.debrid().settings.first().torboxApiKey}"
                }
            }
        }
        return Bundle().apply { putString("r", out) }
    }

    override fun query(u: Uri, p: Array<String>?, s: String?, a: Array<String>?, o: String?) = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<String>?) = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<String>?) = 0
}
