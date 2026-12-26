package com.nuvio.tv.core.player

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import com.nuvio.tv.core.usenet.UsenetSidecar
import com.nuvio.tv.ui.screens.player.PlayerSubtitleUtils
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Named
import javax.inject.Singleton
import kotlin.coroutines.resume

/**
 * Downloads subtitle files from remote URLs to local cache and provides
 * content:// URIs via FileProvider so external players can read them.
 */
@Singleton
class SubtitleFileCache @Inject constructor(
    @ApplicationContext private val context: Context,
    // Callers pass addon-provided subtitle URLs, so use the permissive addon client.
    // Keep it that way: anything routed through here inherits permissive TLS.
    @param:Named("addonPermissive") private val okHttpClient: OkHttpClient
) {
    private val launches = AtomicInteger()

    private val cacheDir: File
        get() = File(context.cacheDir, SUBTITLE_CACHE_DIR).also { it.mkdirs() }

    /**
     * Downloads subtitle files and returns updated [SubtitleInput] list with
     * content:// URIs instead of HTTP URLs.
     *
     * Subtitles that fail to download are silently skipped (not included in result).
     * Returns null if no subtitles could be downloaded.
     *
     * A list too long for the launch intent is shortened. [selectedUrl] and then
     * [preferredLanguages], most wanted first, are kept before the rest.
     */
    suspend fun cacheSubtitles(
        subtitles: List<SubtitleInput>,
        episode: SubtitleEpisode? = null,
        preferredLanguages: List<String> = emptyList(),
        selectedUrl: String? = null,
    ): List<SubtitleInput>? {
        if (subtitles.isEmpty()) return null

        val cached = withContext(Dispatchers.IO.limitedParallelism(MAX_PARALLEL_DOWNLOADS)) {
            // Clean old cached subtitles before downloading new ones
            clearCache()
            // A folder per launch: one that was abandoned but still runs cannot write into the files of the next.
            val launchDir = File(cacheDir, "${launches.incrementAndGet()}").also { it.mkdirs() }

            fitLaunchIntent(subtitles, preferredLanguages, selectedUrl).mapIndexed { index, input ->
                async {
                    if (UsenetSidecar.isSubtitleUrl(input.url)) input else cacheSubtitle(input, launchDir, index, episode)
                }
            }.awaitAll()
        }.filterNotNull()

        return cached.ifEmpty { null }
    }

    /** Android does not deliver a launch whose intent is too large, so the other app would never open. */
    private fun fitLaunchIntent(
        subtitles: List<SubtitleInput>,
        preferredLanguages: List<String>,
        selectedUrl: String?,
    ): List<SubtitleInput> {
        if (subtitles.sumOf { maxIntentBytes(it) } <= MAX_SUBTITLE_INTENT_BYTES) return subtitles

        var bytesLeft = MAX_SUBTITLE_INTENT_BYTES
        return subtitles.withIndex()
            .groupBy { (_, input) ->
                val language = preferredLanguages.indexOfFirst { PlayerSubtitleUtils.matchesLanguageCode(input.lang, it) }
                when {
                    input.url == selectedUrl -> -1
                    language >= 0 -> language
                    else -> preferredLanguages.size
                }
            }
            .toSortedMap().values.flatten()
            .filter { (_, input) ->
                val bytes = maxIntentBytes(input)
                (bytes <= bytesLeft).also { fits -> if (fits) bytesLeft -= bytes }
            }
            .sortedBy { it.index }
            .map { it.value }
    }

    /** The intent repeats each subtitle as three links and three labels, at two bytes a character before Android 11. */
    private fun maxIntentBytes(input: SubtitleInput): Int {
        val label = input.lang.length + input.name.length
        val link = if (UsenetSidecar.isSubtitleUrl(input.url)) input.url.length else 80 + label
        return 6 * (link + label) + 250
    }

    private suspend fun cacheSubtitle(
        input: SubtitleInput,
        dir: File,
        index: Int,
        episode: SubtitleEpisode?,
    ): SubtitleInput? =
        try {
            val call = okHttpClient.newCall(Request.Builder().url(input.url).build())
            // execute() ignores coroutine cancellation: without this, a hanging server outlasts the caller's timeout.
            val localUri = suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resume(downloadToCache(call, input, dir, index, episode))
            }
            if (localUri != null) {
                input.copy(url = localUri.toString())
            } else {
                Log.w(TAG, "Failed to download subtitle: ${input.name}")
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Error caching subtitle: ${input.name}", e)
            null
        }

    /**
     * Downloads a single subtitle file and returns a content:// URI. Blocks the calling thread.
     */
    private fun downloadToCache(call: Call, input: SubtitleInput, dir: File, index: Int, episode: SubtitleEpisode?): Uri? {
        // Subtitles of one language and addon share a name, so the index keeps their files apart.
        val filename = "${sanitizeFilename("${input.lang}_${input.name}")}_${index + 1}.${guessExtension(input.url)}"
        val file = File(dir, filename)

        return try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    Log.w(TAG, "HTTP ${response.code} downloading subtitle: ${input.url}")
                    return null
                }

                // Six bodies can be in memory at once, so none may be unbounded.
                val maxBytes = SubtitleDownloadBody.MAX_ARCHIVE_BYTES
                val normalizedText = response.body?.let { SubtitleDownloadBody.decode(it, input.lang, maxBytes, episode) }
                    ?: return null
                val sanitizedText = com.nuvio.tv.ui.screens.player.SubtitleMojibakeSanitizer.sanitize(normalizedText).toString()
                file.writeText(sanitizedText, Charsets.UTF_8)
            }

            // Return content:// URI via FileProvider
            FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                file
            )
        } catch (e: Exception) {
            Log.w(TAG, "Failed to download subtitle file: ${input.url}", e)
            file.delete()
            null
        }
    }

    /**
     * Removes all cached subtitle files.
     */
    fun clearCache() {
        try {
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to clear subtitle cache", e)
        }
    }

    private fun guessExtension(url: String): String {
        val path = url.substringBefore('?').substringBefore('#').trimEnd('/')
        return when {
            path.endsWith(".vtt", ignoreCase = true) -> "vtt"
            path.endsWith(".ass", ignoreCase = true) -> "ass"
            path.endsWith(".ssa", ignoreCase = true) -> "ssa"
            path.endsWith(".ttml", ignoreCase = true) -> "ttml"
            path.endsWith(".dfxp", ignoreCase = true) -> "dfxp"
            else -> "srt"
        }
    }

    private fun sanitizeFilename(name: String): String {
        return name.replace(Regex("[^a-zA-Z0-9._\\-]"), "_")
            .take(100) // Limit filename length
    }

    companion object {
        private const val TAG = "SubtitleFileCache"
        private const val SUBTITLE_CACHE_DIR = "subtitles"
        private const val MAX_PARALLEL_DOWNLOADS = 6

        // The limit is about 500 KB on Android 9. The rest is for the video link, headers and skip segments.
        private const val MAX_SUBTITLE_INTENT_BYTES = 400 * 1024
    }
}
