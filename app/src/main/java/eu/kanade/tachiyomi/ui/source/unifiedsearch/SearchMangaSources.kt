package eu.kanade.tachiyomi.ui.source.unifiedsearch

import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapMerge
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal data class SourceSearchResult(
    val order: Int,
    val mangas: List<Manga> = emptyList(),
    val failure: ReadingSourceStatus? = null,
)

internal class SourceSearchSnapshot(
    val hits: List<Manga>,
    val total: Int,
    val completed: Int,
    val failures: Int,
    val webViewFailures: Int,
    val skippedNetworkSources: Boolean,
)

internal fun List<CatalogueSource>.availableForSearch(networkAvailable: Boolean): List<CatalogueSource> =
    if (networkAvailable) this else filter { it !is HttpSource || it is UnmeteredSource }

internal class SearchMangaSources(
    private val preferences: PreferencesHelper,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    fun search(query: String, sources: List<CatalogueSource>): Flow<SourceSearchResult> = flow {
        emitAll(orderedSources(sources).withIndex().searchConcurrently { (index, source) ->
            searchSource(source, query, index)
        })
    }.flowOn(dispatcher)

    /** Keep completed and in-flight requests for unchanged sources until the query is cancelled. */
    fun search(
        query: String,
        catalogues: Flow<List<CatalogueSource>>,
        networkAvailable: () -> Boolean = { true },
    ): Flow<SourceSearchSnapshot> = channelFlow {
        val requests = mutableMapOf<Long, SourceRequest>()
        val permits = Semaphore(CONCURRENCY)
        catalogues.collectLatest { installed ->
            val sources = installed.availableForSearch(networkAvailable())
            val skippedNetworkSources = sources.size < installed.size
            val sourcesById = sources.associateBy { it.id }
            requests.entries.removeAll { (id, request) ->
                if (sourcesById[id] === request.source) return@removeAll false
                request.result.cancel()
                true
            }

            val ordered = orderedSources(sources)
            val results = arrayOfNulls<SourceSearchResult>(ordered.size)
            val pending = mutableListOf<IndexedValue<SourceRequest>>()
            var completed = 0
            var failures = 0
            var webViewFailures = 0
            fun record(result: SourceSearchResult) {
                results[result.order] = result
                completed++
                if (result.failure != null) failures++
                if (result.failure == ReadingSourceStatus.WEBVIEW) webViewFailures++
            }

            ordered.forEachIndexed { index, source ->
                val request = requests.getOrPut(source.id) {
                    val result = this@channelFlow.async(start = CoroutineStart.LAZY) {
                        permits.withPermit { searchSource(source, query, index) }
                    }
                    SourceRequest(source, result)
                }
                if (request.result.isCompleted) {
                    record(request.result.getCompleted().copy(order = index))
                } else {
                    pending += IndexedValue(index, request)
                }
            }

            // Reuse the same hits list when a response only changes the progress indicator.
            var hits = results.flatMap { it?.mangas.orEmpty() }
            suspend fun publish() = send(
                SourceSearchSnapshot(hits, results.size, completed, failures, webViewFailures, skippedNetworkSources),
            )
            publish()
            pending.searchConcurrently { (index, request) -> request.result.await().copy(order = index) }
                .collect { result ->
                    record(result)
                    if (result.mangas.isNotEmpty()) hits = results.flatMap { it?.mangas.orEmpty() }
                    publish()
                }
        }
    }.flowOn(dispatcher)

    private fun orderedSources(sources: List<CatalogueSource>): List<CatalogueSource> {
        val pinned = preferences.pinnedCatalogues().get()
        val languages = preferences.enabledLanguages().get()
        return sources.sortedWith(
            compareBy<CatalogueSource>(
                { it.id.toString() !in pinned },
                { it.lang !in languages },
                { it.name },
                { it.lang },
                { it.id },
            ),
        )
    }

    private fun <T> Iterable<T>.searchConcurrently(search: suspend (T) -> SourceSearchResult): Flow<SourceSearchResult> =
        asFlow().flatMapMerge(concurrency = CONCURRENCY) { item -> flow { emit(search(item)) } }

    private suspend fun searchSource(source: CatalogueSource, query: String, index: Int): SourceSearchResult {
        return try {
            val hits = withTimeoutOrNull(45_000L) {
                source.getSearchManga(1, query, source.getFilterList()).mangas.mapNotNull { it.toEdition(source.id) }
            } ?: return SourceSearchResult(index, failure = ReadingSourceStatus.TIMED_OUT)
            SourceSearchResult(index, hits)
        } catch (error: Exception) {
            // A source can cancel its own request without cancelling the search workers.
            currentCoroutineContext().ensureActive()
            SourceSearchResult(index, failure = error.readingSourceFailure())
        } catch (_: LinkageError) {
            SourceSearchResult(index, failure = ReadingSourceStatus.FAILED)
        }
    }

    private fun SManga.toEdition(sourceId: Long): Manga? {
        return try {
            if (url.isBlank() || title.isBlank()) return null
            Manga.create(url, title, sourceId).apply { copyFrom(this@toEdition) }
        } catch (_: UninitializedPropertyAccessException) {
            null
        }
    }

    private data class SourceRequest(val source: CatalogueSource, val result: Deferred<SourceSearchResult>)

    private companion object {
        const val CONCURRENCY = 5
    }
}
