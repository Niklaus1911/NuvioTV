package com.nuvio.tv.core.debrid

import com.nuvio.tv.data.local.DebridSettingsDataStore
import com.nuvio.tv.domain.model.AddonStreams
import com.nuvio.tv.domain.model.Stream
import com.nuvio.tv.domain.model.StreamDebridCacheState
import com.nuvio.tv.domain.model.StreamDebridCacheStatus
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LocalDebridAvailabilityService @Inject constructor(
    private val dataStore: DebridSettingsDataStore,
    private val localDebridService: LocalDebridService
) {
    fun newSession(scope: CoroutineScope): Session? = Session(scope)

    inner class Session internal constructor(
        private val scope: CoroutineScope
    ) {
        private val lookups = ConcurrentHashMap<LookupKey, Deferred<LookupResult>>()

        suspend fun markChecking(groups: List<AddonStreams>): List<AddonStreams> =
            this@LocalDebridAvailabilityService.markChecking(groups)

        suspend fun annotateCachedAvailability(groups: List<AddonStreams>): List<AddonStreams> {
            val account = cacheCheckAccount() ?: return groups
            val hashes = groups.flatMap { group ->
                group.streams.mapNotNull { stream ->
                    stream.localAvailabilityHash()
                        ?.takeUnless { stream.debridCacheStatus?.state in FINAL_CACHE_STATES }
                }
            }.distinct()
            if (hashes.isEmpty()) return groups

            val pending = LinkedHashMap<String, Deferred<LookupResult>>(hashes.size)
            val missing = mutableListOf<Pair<String, CompletableDeferred<LookupResult>>>()
            for (hash in hashes) {
                val key = LookupKey(account.provider.id, account.apiKey, hash)
                val fresh = CompletableDeferred<LookupResult>()
                val prior = lookups.putIfAbsent(key, fresh)
                if (prior != null) {
                    pending[hash] = prior
                } else {
                    pending[hash] = fresh
                    missing += hash to fresh
                }
            }

            if (missing.isNotEmpty()) {
                val batchJob = scope.launch {
                    val missingHashes = missing.map { it.first }
                    try {
                        val batchResult = localDebridService.checkCached(account, missingHashes)
                        for ((hash, deferred) in missing) {
                            val resolved = if (batchResult == null) {
                                LookupResult.Unknown
                            } else {
                                batchResult[hash]?.let(LookupResult::Cached) ?: LookupResult.NotCached
                            }
                            deferred.complete(resolved)
                        }
                    } catch (error: CancellationException) {
                        for ((_, deferred) in missing) {
                            deferred.cancel(error)
                        }
                        throw error
                    } catch (_: Exception) {
                        for ((_, deferred) in missing) {
                            deferred.complete(LookupResult.Unknown)
                        }
                    }
                }
                batchJob.invokeOnCompletion { cause ->
                    for ((_, deferred) in missing) {
                        if (!deferred.isCompleted) {
                            if (cause is CancellationException) {
                                deferred.cancel(cause)
                            } else {
                                deferred.complete(LookupResult.Unknown)
                            }
                        }
                    }
                }
            }

            val cached = buildMap(hashes.size) {
                pending.forEach { (hash, deferred) -> put(hash, deferred.await()) }
            }
            return groups.updateAvailabilityStatus { stream ->
                val hash = stream.localAvailabilityHash() ?: return@updateAvailabilityStatus stream
                if (stream.debridCacheStatus?.state in FINAL_CACHE_STATES) return@updateAvailabilityStatus stream
                when (val result = cached[hash]) {
                    is LookupResult.Cached -> stream.copy(
                        debridCacheStatus = StreamDebridCacheStatus(
                            providerId = account.provider.id,
                            providerName = account.provider.displayName,
                            state = StreamDebridCacheState.CACHED,
                            cachedName = result.item.name,
                            cachedSize = result.item.size
                        )
                    )
                    LookupResult.NotCached -> stream.copy(
                        debridCacheStatus = StreamDebridCacheStatus(
                            providerId = account.provider.id,
                            providerName = account.provider.displayName,
                            state = StreamDebridCacheState.NOT_CACHED
                        )
                    )
                    LookupResult.Unknown, null -> stream.copy(
                        debridCacheStatus = StreamDebridCacheStatus(
                            providerId = account.provider.id,
                            providerName = account.provider.displayName,
                            state = StreamDebridCacheState.UNKNOWN
                        )
                    )
                }
            }
        }
    }

    suspend fun markChecking(groups: List<AddonStreams>): List<AddonStreams> {
        val account = cacheCheckAccount() ?: return groups
        return groups.updateAvailabilityStatus { stream ->
            if (stream.localAvailabilityHash() == null || stream.debridCacheStatus?.state == StreamDebridCacheState.CACHED) {
                stream
            } else {
                stream.copy(
                    debridCacheStatus = StreamDebridCacheStatus(
                        providerId = account.provider.id,
                        providerName = account.provider.displayName,
                        state = StreamDebridCacheState.CHECKING
                    )
                )
            }
        }
    }

    suspend fun annotateCachedAvailability(groups: List<AddonStreams>): List<AddonStreams> {
        val account = cacheCheckAccount() ?: return groups
        val hashes = groups.flatMap { group ->
            group.streams.mapNotNull { stream ->
                stream.localAvailabilityHash()
                    ?.takeUnless { stream.debridCacheStatus?.state in FINAL_CACHE_STATES }
            }
        }.distinct()
        if (hashes.isEmpty()) return groups

        val cached = localDebridService.checkCached(account = account, hashes = hashes)
            ?: return groups.updateAvailabilityStatus { stream ->
                val hash = stream.localAvailabilityHash()
                if (hash == null) {
                    stream
                } else {
                    stream.copy(
                        debridCacheStatus = StreamDebridCacheStatus(
                            providerId = account.provider.id,
                            providerName = account.provider.displayName,
                            state = StreamDebridCacheState.UNKNOWN
                        )
                    )
                }
            }

        return groups.updateAvailabilityStatus { stream ->
            val hash = stream.localAvailabilityHash() ?: return@updateAvailabilityStatus stream
            if (stream.debridCacheStatus?.state in FINAL_CACHE_STATES) return@updateAvailabilityStatus stream
            val cachedItem = cached[hash]
            stream.copy(
                debridCacheStatus = StreamDebridCacheStatus(
                    providerId = account.provider.id,
                    providerName = account.provider.displayName,
                    state = if (cachedItem == null) StreamDebridCacheState.NOT_CACHED else StreamDebridCacheState.CACHED,
                    cachedName = cachedItem?.name,
                    cachedSize = cachedItem?.size
                )
            )
        }
    }

    suspend fun isCached(hash: String): Boolean? {
        val account = cacheCheckAccount() ?: return null
        return localDebridService.isCached(account, hash)
    }

    private suspend fun cacheCheckAccount(): DebridServiceCredential? {
        val settings = dataStore.settings.first()
        if (!settings.canResolvePlayableLinks) return null
        return settings.activeResolverCredential
            ?.takeIf { credential -> credential.provider.supports(DebridProviderCapability.LocalTorrentCacheCheck) }
    }
}

private data class LookupKey(
    val providerId: String,
    val apiKey: String,
    val hash: String
)

private sealed interface LookupResult {
    data class Cached(val item: LocalDebridCachedItem) : LookupResult
    data object NotCached : LookupResult
    data object Unknown : LookupResult
}

private val FINAL_CACHE_STATES = setOf(
    StreamDebridCacheState.CACHED,
    StreamDebridCacheState.NOT_CACHED
)

fun Stream.localAvailabilityHash(): String? =
    getEffectiveInfoHash()
        ?.trim()
        ?.lowercase()
        ?.takeIf { needsLocalDebridResolve() && it.isNotBlank() }

private fun List<AddonStreams>.updateAvailabilityStatus(
    transform: (Stream) -> Stream
): List<AddonStreams> =
    map { group ->
        var changed = false
        val updatedStreams = group.streams.map { stream ->
            val updated = transform(stream)
            if (updated != stream) changed = true
            updated
        }
        if (changed) group.copy(streams = updatedStreams) else group
    }
