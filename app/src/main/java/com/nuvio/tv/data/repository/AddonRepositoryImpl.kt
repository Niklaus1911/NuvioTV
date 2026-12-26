package com.nuvio.tv.data.repository

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.nuvio.tv.core.network.NetworkResult
import com.nuvio.tv.core.network.safeApiCall
import com.nuvio.tv.data.local.AddonPreferences
import com.nuvio.tv.data.mapper.toDomain
import com.nuvio.tv.data.remote.api.AddonApi
import com.nuvio.tv.domain.model.Addon
import com.nuvio.tv.domain.repository.AddonRepository
import com.nuvio.tv.ui.screens.home.shouldShowOnHome
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import com.nuvio.tv.core.auth.AuthManager
import com.nuvio.tv.core.sync.AddonSyncService
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.ExperimentalCoroutinesApi

/**
 * Scoped @Singleton on the class, not only on the @Binds in RepositoryModule. The binding scopes
 * the AddonRepository *interface*; anything injecting AddonRepositoryImpl directly would otherwise
 * get its own instance, with its own manifest cache, refresh clock and stateIn collector.
 */
@Singleton
class AddonRepositoryImpl(
    private val api: AddonApi,
    private val preferences: AddonPreferences,
    private val addonSyncService: AddonSyncService,
    private val authManager: AuthManager,
    private val context: Context,
    /**
     * The dispatcher backing syncScope, the manifest cache disk IO and installedAddonsFlow.
     * Injectable so tests can drive the flow and the background sweep on a test dispatcher
     * instead of racing real IO threads; production always gets Dispatchers.IO.
     */
    private val dispatcher: CoroutineDispatcher,
    /** Source of the refresh clock, injectable so the TTL policy can be tested without waiting. */
    private val clock: () -> Long,
    /** Optional disk-cache loader override for deterministic unit tests. */
    private val loadDiskManifests: (suspend () -> Map<String, Addon>?)? = null
) : AddonRepository {

    @Inject
    constructor(
        api: AddonApi,
        preferences: AddonPreferences,
        addonSyncService: AddonSyncService,
        authManager: AuthManager,
        @ApplicationContext context: Context
    ) : this(
        api = api,
        preferences = preferences,
        addonSyncService = addonSyncService,
        authManager = authManager,
        context = context,
        dispatcher = Dispatchers.IO,
        clock = System::currentTimeMillis
    )

    companion object {
        private const val TAG = "AddonRepository"
        private const val MANIFEST_CACHE_PREFS = "addon_manifest_cache"
        private const val MANIFEST_CACHE_KEY = "manifests_v2"
        private const val LEGACY_MANIFEST_CACHE_KEY = "manifests"
        private const val MANIFEST_SUFFIX = "/manifest.json"
        private const val MANIFEST_CACHE_TTL_MS = 6 * 60 * 60 * 1000L 
        private const val PARTIAL_LIST_INTERVAL_MS = 2_000L
    }

    private val syncScope = CoroutineScope(SupervisorJob() + dispatcher)
    private var syncJob: Job? = null
    var isSyncingFromRemote = false

    private fun canonicalizeUrl(url: String): String {
        val trimmed = url.trim().trimEnd('/')
        // Separate path from query string so we can detect /manifest.json
        // even when the URL carries query parameters (e.g. configurable addons).
        val queryStart = trimmed.indexOf('?')
        val path = if (queryStart >= 0) trimmed.substring(0, queryStart) else trimmed
        val query = if (queryStart >= 0) trimmed.substring(queryStart) else ""
        val cleanPath = if (path.endsWith(MANIFEST_SUFFIX, ignoreCase = true)) {
            path.dropLast(MANIFEST_SUFFIX.length).trimEnd('/')
        } else {
            path.trimEnd('/')
        }
        return cleanPath + query
    }

    private fun normalizeUrl(url: String): String = canonicalizeUrl(url).lowercase()

    private fun triggerRemoteSync() {
        if (isSyncingFromRemote) {
            Log.d(TAG, "triggerRemoteSync: skipped (syncing from remote)")
            return
        }
        if (!authManager.isAuthenticated) {
            Log.d(TAG, "triggerRemoteSync: skipped (not authenticated, state=${authManager.authState.value})")
            return
        }
        Log.d(TAG, "triggerRemoteSync: scheduling push in 500ms")
        syncJob?.cancel()
        syncJob = syncScope.launch {
            delay(500)
            val result = addonSyncService.pushToRemote()
            Log.d(TAG, "triggerRemoteSync: push result=${result.isSuccess} ${result.exceptionOrNull()?.message ?: ""}")
        }
    }

    private val gson = Gson()
    private val manifestCache = mutableMapOf<String, Addon>()
    private val manifestCacheLock = Any()
    private val manifestCacheRevision = MutableStateFlow(-1L)
    // Only for the cache misses of observeInstalledAddonsSource; fetchAddon always hits the network.
    private val inFlightManifests = ConcurrentHashMap<String, Deferred<NetworkResult<Addon>>>()
    /** True while the emitted list has catalogs for Home but still misses manifests that are loading. */
    @Volatile
    private var showsPartialList = false
    private val _installedAddons = MutableStateFlow<List<Addon>>(emptyList())
    private val installedAddonsFlow: StateFlow<List<Addon>> = _installedAddons.asStateFlow()
    private val _installedAddonsLoaded = MutableStateFlow(false)
    override val installedAddonsLoaded: StateFlow<Boolean> = _installedAddonsLoaded.asStateFlow()
    @Volatile
    private var lastManifestRefreshAttemptTime = 0L
    private var manifestRefreshJob: Job? = null
    private val manifestRefreshLock = Any()

    private data class InstalledAddonsEmission(
        val addons: List<Addon>,
        val markLoaded: Boolean
    )

    init {
        syncScope.launch { loadManifestCacheFromDisk() }
        syncScope.launch {
            observeInstalledAddonsSource().collect { emission ->
                _installedAddons.value = emission.addons
                if (emission.markLoaded) {
                    _installedAddonsLoaded.value = true
                }
            }
        }
    }

    private fun isCacheStale(): Boolean =
        clock() - lastManifestRefreshAttemptTime > MANIFEST_CACHE_TTL_MS

    /**
     * Scheduling is serialised so that the staleness check, the timestamp and the job assignment
     * happen as one step. Without the lock two recomputations can each observe a stale clock and
     * an inactive job before either launched coroutine runs, and both sweep - the timestamp alone
     * cannot prevent that, because it is written on the dispatcher rather than at the call site.
     *
     * The attempt is recorded here rather than after the fetches complete, so the record does not
     * depend on the sweep finishing or on fetchAddon staying exception-free. The cost is that a
     * cancelled sweep still counts as an attempt; nothing cancels this job or syncScope today, so
     * that only arises at process death, where the field dies with the process anyway.
     *
     * The policy this encodes is a minimum interval between refresh *starts*, not a guarantee of
     * freshness for a period after one completes. A sweep that outlived the TTL would therefore be
     * eligible to run again as soon as it finished. Do not "fix" that by moving the assignment to
     * completion: on an all-failed sweep that reinstates the bug this exists to prevent.
     */
    private fun scheduleManifestRefresh(urls: List<String>) {
        if (urls.isEmpty()) {
            // Nothing to attempt, so nothing is recorded - otherwise enabling an addon straight
            // afterwards inherits a full TTL window it never had.
            Log.d(TAG, "Background manifest refresh skipped: no enabled addons")
            return
        }
        synchronized(manifestRefreshLock) {
            if (manifestRefreshJob?.isActive == true) return
            // Re-checked under the lock: the caller tested this before we got here.
            if (!isCacheStale()) return
            lastManifestRefreshAttemptTime = clock()
            manifestRefreshJob = syncScope.launch {
                val refreshed = urls.map { url ->
                    async {
                        fetchAddon(url)
                    }
                }.awaitAll()
                // isCacheStale() is re-evaluated every time installedAddonsFlow's combine emits -
                // on any addon add, remove, rename, enable or disable, and on any manifest cache
                // mutation - so leaving the clock unset after a failed sweep makes each of those
                // schedule another full fetch of every addon, indefinitely, while offline or
                // while an addon is down. Manifests that are missing entirely are recovered by
                // the cache-miss path above, which does not consult this clock, so waiting out
                // the TTL here only delays refreshing manifests that are already cached and
                // usable.
                if (refreshed.any { it is NetworkResult.Success }) {
                    Log.d(TAG, "Background manifest refresh completed")
                } else {
                    Log.w(TAG, "Background manifest refresh failed for all ${urls.size} addon(s)")
                }
            }
        }
    }

    private fun readManifestCacheFromDisk(): Map<String, Addon>? {
        val prefs = context.getSharedPreferences(MANIFEST_CACHE_PREFS, Context.MODE_PRIVATE)
        if (prefs.contains(LEGACY_MANIFEST_CACHE_KEY)) {
            prefs.edit().remove(LEGACY_MANIFEST_CACHE_KEY).apply()
        }
        val json = prefs.getString(MANIFEST_CACHE_KEY, null) ?: return null
        val type = object : TypeToken<Map<String, Addon>>() {}.type
        return gson.fromJson(json, type)
    }

    private suspend fun loadManifestCacheFromDisk() = kotlinx.coroutines.withContext(dispatcher) {
        try {
            val cached = loadDiskManifests?.invoke() ?: readManifestCacheFromDisk() ?: return@withContext
            synchronized(manifestCacheLock) {
                manifestCache.putAll(cached)
            }
            Log.d(TAG, "Loaded ${cached.size} cached manifests from disk")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to load manifest cache from disk", e)
        } finally {
            manifestCacheRevision.update { if (it < 0L) 0L else it + 1L }
        }
    }

    private fun persistManifestCacheToDisk() {
        syncScope.launch {
            try {
                val snapshot = synchronized(manifestCacheLock) { manifestCache.toMap() }
                val prefs = context.getSharedPreferences(MANIFEST_CACHE_PREFS, Context.MODE_PRIVATE)
                prefs.edit().putString(MANIFEST_CACHE_KEY, gson.toJson(snapshot)).apply()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to persist manifest cache to disk", e)
            }
        }
    }

    /**
     * Every manifest that arrives bumps the revision and restarts observeInstalledAddonsSource. The
     * fetches run in syncScope so that the restarted flow rejoins the ones still running instead of
     * cancelling them. A finished fetch leaves the map, so a failed one is retried on the next restart.
     * A manifest that fetchAddon saved in the meantime is newer, so it is kept and returned.
     */
    private suspend fun awaitMissingManifest(url: String): NetworkResult<Addon> =
        inFlightManifests.computeIfAbsent(url) {
            // Lazy, so that it cannot finish before it is in the map and then stay there.
            val fetch = syncScope.async<NetworkResult<Addon>>(start = CoroutineStart.LAZY) {
                // It may have been cached between the caller's check and this one.
                getCachedManifest(url)?.let { return@async NetworkResult.Success(it) }
                val result = fetchManifest(url, replaceCached = false)
                getCachedManifest(url)?.let { NetworkResult.Success(it) } ?: result
            }
            fetch.invokeOnCompletion { inFlightManifests.remove(url, fetch) }
            fetch
        }.await()

    /** Stops the fetches of addons that were removed, disabled or belong to another profile. */
    private fun cancelManifestFetchesExcept(wantedUrls: Set<String>) {
        inFlightManifests.forEach { (url, fetch) ->
            // Removed here as well, because a cancelled fetch may take a moment to complete and
            // the addon could be back by then.
            if (url !in wantedUrls && inFlightManifests.remove(url, fetch)) fetch.cancel()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeInstalledAddonsSource(): Flow<InstalledAddonsEmission> =
        combine(
            preferences.installedAddonUrls,
            preferences.userSetNames,
            preferences.addonEnabledStates,
            // Home cancels and restarts its catalog loads for every new list, so manifests arriving in
            // quick succession would keep the first row away. The lists up to the first one with a
            // catalog for Home, the complete one and changes of the settings above are not held back.
            manifestCacheRevision.filter { it >= 0L }.transform { revision ->
                if (showsPartialList) delay(PARTIAL_LIST_INTERVAL_MS)
                emit(revision)
            }
        ) { urls, names, enabledStates, _ -> Triple(urls, names, enabledStates) }
        .flatMapLatest { (urls, userNames, enabledStates) ->
            flow {
                val enabledByUrl = enabledStates.mapKeys { (url, _) -> canonicalizeUrl(url) }
                cancelManifestFetchesExcept(
                    urls.map { canonicalizeUrl(it) }.filterTo(mutableSetOf()) { enabledByUrl[it] ?: true }
                )
                if (urls.isEmpty()) {
                    showsPartialList = false
                    emit(InstalledAddonsEmission(emptyList(), markLoaded = true))
                    return@flow
                }

                val cached = urls.mapNotNull { url ->
                    val canonical = canonicalizeUrl(url)
                    val enabled = enabledByUrl[canonical] ?: true
                    getCachedManifest(canonical)
                        ?.copy(enabled = enabled)
                        ?: if (!enabled) placeholderAddon(canonical, userNames, enabled) else null
                }
                val hasCacheMiss = urls.any { url ->
                    val canonical = canonicalizeUrl(url)
                    (enabledByUrl[canonical] ?: true) && getCachedManifest(canonical) == null
                }
                // Only mark installedAddonsLoaded from the cached branch when there is no
                // enabled cache miss or at least one enabled cached addon is already usable.
                val cachedReady = !hasCacheMiss || cached.any { it.enabled }
                showsPartialList = hasCacheMiss &&
                    cached.any { addon -> addon.enabled && addon.catalogs.any { it.shouldShowOnHome() } }
                if (cached.isNotEmpty()) {
                    emit(
                        InstalledAddonsEmission(
                            addons = applyDisplayNames(cached, userNames, enabledByUrl),
                            markLoaded = cachedReady
                        )
                    )
                }

                if (hasCacheMiss) {
                    val fresh = coroutineScope {
                        urls.map { url ->
                            async {
                                val canonical = canonicalizeUrl(url)
                                val enabled = enabledByUrl[canonical] ?: true
                                if (!enabled) {
                                    return@async getCachedManifest(canonical)
                                        ?.copy(enabled = false)
                                        ?: placeholderAddon(canonical, userNames, enabled = false)
                                }
                                // On failure fall back to a placeholder rather than null. Returning
                                // null drops the addon from the emitted list entirely, so an installed
                                // URL whose manifest has never been fetched successfully becomes
                                // invisible in the addon manager - and unremovable, because removal is
                                // driven by the listed row. The disabled branch above already does this.
                                // A placeholder carries no resources or catalogs, so it is not queried
                                // for streams and contributes no catalog rows until a real manifest
                                // arrives.
                                (getCachedManifest(canonical) ?: when (val result = awaitMissingManifest(canonical)) {
                                    is NetworkResult.Success -> result.data
                                    else -> placeholderAddon(canonical, userNames, enabled)
                                }).copy(enabled = enabled)
                            }
                        }.awaitAll()
                    }
                    showsPartialList = false

                    if (fresh != cached || !cachedReady) {
                        emit(
                            InstalledAddonsEmission(
                                addons = applyDisplayNames(fresh, userNames, enabledByUrl),
                                markLoaded = true
                            )
                        )
                    }
                } else {
                    if (isCacheStale() && urls.isNotEmpty()) {
                        scheduleManifestRefresh(
                            urls.filter { url -> enabledByUrl[canonicalizeUrl(url)] ?: true }
                        )
                    }
                }
            }.flowOn(dispatcher)
        }

    override fun getInstalledAddons(): Flow<List<Addon>> = installedAddonsFlow

    override suspend fun fetchAddon(baseUrl: String): NetworkResult<Addon> =
        fetchManifest(baseUrl, replaceCached = true)

    private suspend fun fetchManifest(baseUrl: String, replaceCached: Boolean): NetworkResult<Addon> {
        val cleanBaseUrl = canonicalizeUrl(baseUrl)
        val queryStart = cleanBaseUrl.indexOf('?')
        val basePath = if (queryStart >= 0) cleanBaseUrl.substring(0, queryStart).trimEnd('/') else cleanBaseUrl
        val baseQuery = if (queryStart >= 0) cleanBaseUrl.substring(queryStart) else ""
        val manifestUrl = "$basePath/manifest.json$baseQuery"

        return when (val result = safeApiCall(context) { api.getManifest(manifestUrl) }) {
            is NetworkResult.Success -> {
                val addon = result.data.toDomain(cleanBaseUrl)
                if (putCachedManifestIfChanged(cleanBaseUrl, addon, replaceCached)) {
                    Log.d(TAG, "Updated addon manifest cache url=$cleanBaseUrl version=${addon.version} configVersion=${addon.configVersion}")
                }
                NetworkResult.Success(addon)
            }
            is NetworkResult.Error -> {
                Log.w(TAG, "Failed to fetch addon manifest for url=$manifestUrl code=${result.code} message=${result.message}")
                result
            }
            NetworkResult.Loading -> NetworkResult.Loading
        }
    }

    override suspend fun addAddon(url: String) {
        val cleanUrl = canonicalizeUrl(url)
        if (!preferences.addAddon(cleanUrl)) return
        triggerRemoteSync()
    }

    override suspend fun removeAddon(url: String) {
        val cleanUrl = canonicalizeUrl(url)
        if (!preferences.removeAddon(cleanUrl)) return
        if (removeCachedManifest(cleanUrl)) {
            persistManifestCacheToDisk()
            bumpManifestCacheRevision()
        }
        triggerRemoteSync()
    }

    override suspend fun setAddonOrder(urls: List<String>) {
        if (!preferences.setAddonOrder(urls)) return
        triggerRemoteSync()
    }

    override suspend fun setAddonEnabled(url: String, enabled: Boolean) {
        val cleanUrl = canonicalizeUrl(url)
        if (!preferences.setAddonEnabled(cleanUrl, enabled)) return
        if (enabled && getCachedManifest(cleanUrl) == null) {
            fetchAddon(cleanUrl)
        }
        triggerRemoteSync()
    }

    suspend fun reconcileWithRemoteAddonUrls(
        remoteUrls: List<String>,
        removeMissingLocal: Boolean = true
    ) {
        val normalizedRemote = remoteUrls
            .map { canonicalizeUrl(it) }
            .filter { it.isNotBlank() }
            .distinctBy { normalizeUrl(it) }
        val remoteSet = normalizedRemote.map { normalizeUrl(it) }.toSet()

        val initialLocalUrls = preferences.installedAddonUrls.first()
        val initialLocalSet = initialLocalUrls.map { normalizeUrl(it) }.toSet()
        val shouldRemoveMissingLocal = if (removeMissingLocal && normalizedRemote.isEmpty() && initialLocalUrls.isNotEmpty()) {
            Log.w(
                TAG,
                "reconcileWithRemoteAddonUrls: remote list empty while local has ${initialLocalUrls.size} entries; preserving local addons"
            )
            false
        } else {
            removeMissingLocal
        }

     
        val localByNormalized = linkedMapOf<String, String>()
        initialLocalUrls.forEach { url ->
            localByNormalized.putIfAbsent(normalizeUrl(url), canonicalizeUrl(url))
        }

        val remoteOrdered = normalizedRemote.map { remote ->
            localByNormalized[normalizeUrl(remote)] ?: remote
        }

        val finalList = if (shouldRemoveMissingLocal) {
            remoteOrdered
        } else {
            val extras = initialLocalUrls
                .map { canonicalizeUrl(it) }
                .filter { normalizeUrl(it) !in remoteSet }
            remoteOrdered + extras
        }

        if (shouldRemoveMissingLocal) {
            val removedAny = initialLocalUrls
                .filter { normalizeUrl(it) !in remoteSet }
                .map { canonicalizeUrl(it) }
                .fold(false) { removed, url -> removeCachedManifest(url) || removed }
            if (removedAny) {
                persistManifestCacheToDisk()
                bumpManifestCacheRevision()
            }
        }


        val currentCanonical = initialLocalUrls.map { canonicalizeUrl(it) }
        if (finalList != currentCanonical) {
            preferences.setAddonOrder(finalList)
        }
    }

    private fun placeholderAddon(
        url: String,
        userSetNames: Map<String, String>,
        enabled: Boolean
    ): Addon {
        val canonical = canonicalizeUrl(url)
        val displayName = (userSetNames[canonical] ?: userSetNames[url])?.takeIf { it.isNotBlank() }
            ?: canonical.substringBefore("?").substringAfterLast("/").ifBlank { canonical }
        return Addon(
            id = canonical,
            name = displayName,
            displayName = displayName,
            version = "",
            description = null,
            logo = null,
            baseUrl = canonical,
            catalogs = emptyList(),
            types = emptyList(),
            rawTypes = emptyList(),
            resources = emptyList(),
            enabled = enabled
        )
    }

    private fun applyDisplayNames(
        addons: List<Addon>,
        userSetNames: Map<String, String>,
        enabledStates: Map<String, Boolean>
    ): List<Addon> {
        val withUserNames = addons.map { addon ->
            val canonical = canonicalizeUrl(addon.baseUrl)
            val userSetName = userSetNames[canonical] ?: userSetNames[addon.baseUrl]
            val enabled = enabledStates[canonical] ?: addon.enabled
            if (!userSetName.isNullOrBlank() && userSetName != addon.name) {
                addon.copy(displayName = userSetName, enabled = enabled)
            } else {
                addon.copy(enabled = enabled)
            }
        }

        val unrenamed = withUserNames.filter { it.displayName == it.name }
        val nameCounts = mutableMapOf<String, Int>()
        for (addon in unrenamed) {
            nameCounts[addon.name] = (nameCounts[addon.name] ?: 0) + 1
        }

        val nameCounters = mutableMapOf<String, Int>()
        return withUserNames.map { addon ->
            if (addon.displayName != addon.name) {
                addon
            } else if ((nameCounts[addon.name] ?: 0) <= 1) {
                addon
            } else {
                val occurrence = (nameCounters[addon.name] ?: 0) + 1
                nameCounters[addon.name] = occurrence
                if (occurrence == 1) {
                    addon
                } else {
                    addon.copy(displayName = "${addon.name} ($occurrence)")
                }
            }
        }
    }

    private fun getCachedManifest(url: String): Addon? =
        synchronized(manifestCacheLock) { manifestCache[url] }

    private fun putCachedManifestIfChanged(url: String, addon: Addon, replaceCached: Boolean): Boolean {
        val changed = synchronized(manifestCacheLock) {
            val existing = manifestCache[url]
            if (existing == null || (replaceCached && hasManifestChanged(existing, addon))) {
                manifestCache[url] = addon
                true
            } else {
                false
            }
        }
        if (changed) {
            persistManifestCacheToDisk()
            bumpManifestCacheRevision()
        }
        return changed
    }

    private fun removeCachedManifest(url: String): Boolean =
        synchronized(manifestCacheLock) {
            manifestCache.remove(url) != null
        }

    private fun bumpManifestCacheRevision() {
        // scheduleManifestRefresh fetches every addon in parallel and each success can call
        // this through putCachedManifestIfChanged, so a plain read-modify-write can lose an
        // increment and with it one re-emission of installedAddonsFlow.
        manifestCacheRevision.update { if (it < 0L) it else it + 1L }
    }

    private fun hasManifestChanged(existing: Addon, incoming: Addon): Boolean =
        existing.id != incoming.id ||
            existing.name != incoming.name ||
            existing.version != incoming.version ||
            existing.description != incoming.description ||
            existing.logo != incoming.logo ||
            existing.background != incoming.background ||
            existing.baseUrl != incoming.baseUrl ||
            existing.catalogs != incoming.catalogs ||
            existing.types != incoming.types ||
            existing.rawTypes != incoming.rawTypes ||
            existing.resources != incoming.resources ||
            existing.idPrefixes != incoming.idPrefixes ||
            existing.behaviorHints != incoming.behaviorHints ||
            existing.stremioAddonsConfig != incoming.stremioAddonsConfig ||
            existing.manifestLanguage != incoming.manifestLanguage ||
            existing.configVersion != incoming.configVersion
}
