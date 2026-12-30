package eu.kanade.tachiyomi.ui.source.unifiedsearch

import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.source.CatalogueSource
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SearchMangaSourcesTest {
    @Test
    fun `search prioritizes pinned sources and keeps five requests in flight`() = runTest {
        val started = mutableListOf<Long>()
        var active = 0
        var peak = 0
        val sources = (1L..8).map { id ->
            source(id, lang = if (id == 1L) "fr" else "en") {
                started += id
                peak = maxOf(peak, ++active)
                delay(100)
                active--
                MangasPage(emptyList(), false)
            }
        }

        val responses = search(pinned = setOf("8")).search("Signal Courier", sources).toList()

        assertEquals(listOf(8L, 2L, 3L, 4L, 5L), started.take(5))
        assertEquals(5, peak)
        assertEquals(sources.indices.toList(), responses.map { it.order }.sorted())
    }

    @Test
    fun `a source cancelling its own request does not leave a missing response`() = runTest {
        val sources = (1L..6).map { id ->
            source(id) {
                if (id == 1L) throw CancellationException("Source cancelled its request")
                MangasPage(emptyList(), false)
            }
        }

        val responses = search().search("Signal Courier", sources).toList().sortedBy { it.order }

        assertEquals(sources.indices.toList(), responses.map { it.order })
        assertEquals(listOf(ReadingSourceStatus.FAILED), responses.mapNotNull { it.failure })
    }

    @Test
    fun `a stalled source times out without holding up faster sources`() = runTest {
        val stalled = source(1) { awaitCancellation() }
        val fast = source(2) { MangasPage(emptyList(), false) }

        val responses = search().search("Signal Courier", listOf(stalled, fast)).toList()

        assertEquals(listOf(1, 0), responses.map { it.order })
        assertEquals(listOf(null, ReadingSourceStatus.TIMED_OUT), responses.map { it.failure })
    }

    @Test
    fun `cancelling the search stops active requests and leaves queued sources untouched`() = runTest {
        var started = 0
        var stopped = 0
        val sources = (1L..8).map { id ->
            source(id) {
                started++
                try {
                    awaitCancellation()
                } finally {
                    stopped++
                }
            }
        }
        val job = launch { search().search("Signal Courier", sources).collect() }

        runCurrent()
        job.cancelAndJoin()

        assertEquals(5, started)
        assertEquals(started, stopped)
    }

    @Test
    fun `catalogue changes reuse finished and running requests and discard replaced sources`() = runTest {
        val calls = mutableListOf<String>()
        val cancelled = mutableSetOf<String>()
        val release = CompletableDeferred<Unit>()
        val finished = source(1) { calls += "finished"; page("First") }
        val running = source(2) {
            calls += "running"
            release.await()
            page("Second")
        }
        fun pending(id: Long, label: String) = source(id) {
            calls += label
            try {
                awaitCancellation()
            } finally {
                cancelled += label
            }
        }
        val catalogues = MutableStateFlow(listOf(finished, running, pending(3, "old"), pending(4, "removed")))
        val snapshots = mutableListOf<SourceSearchSnapshot>()
        val search = search()
        backgroundScope.launch { search.search("Signal Courier", catalogues).collect { snapshots += it } }
        runCurrent()
        assertEquals(1, snapshots.last().completed)

        val replacement = source(3) { calls += "new"; page("Third") }
        val added = source(5) { calls += "added"; page("Fifth") }
        catalogues.value = listOf(added, finished, running, replacement)
        runCurrent()
        assertEquals(setOf("old", "removed"), cancelled)
        assertEquals(3, snapshots.last().completed)
        assertEquals(listOf("First", "Third", "Fifth"), snapshots.last().hits.map { it.title })

        release.complete(Unit)
        runCurrent()
        assertEquals(listOf("First", "Second", "Third", "Fifth"), snapshots.last().hits.map { it.title })
        assertEquals(4, snapshots.last().completed)
        assertEquals(4, snapshots.last().total)
        assertEquals(listOf("added", "finished", "new", "old", "removed", "running"), calls.sorted())
    }

    @Test
    fun `empty and failed responses advance progress without replacing the hits list`() = runTest {
        val hit = source(1) { page("First") }
        val empty = source(2) { delay(100); MangasPage(emptyList(), false) }
        val failed = source(3) { delay(200); throw IOException("WebView required") }

        val snapshots = search().search("Signal Courier", flowOf(listOf(hit, empty, failed))).toList()

        assertEquals(listOf(0, 1, 2, 3), snapshots.map { it.completed })
        assertTrue(snapshots.first().hits.isEmpty())
        assertSame(snapshots[1].hits, snapshots[2].hits)
        assertSame(snapshots[1].hits, snapshots[3].hits)
        assertEquals(1, snapshots.last().failures)
        assertEquals(1, snapshots.last().webViewFailures)
    }

    @Test
    fun `offline search keeps local and unmetered sources without contacting other HTTP sources`() = runTest {
        val local = source(1) { page("Local title") }
        val remote = mockk<HttpSource>()
        val unmetered = mockk<HttpSource>(moreInterfaces = arrayOf(UnmeteredSource::class))
        assertEquals(listOf(local, unmetered), listOf(local, remote, unmetered).availableForSearch(false))

        val result = search().search("Signal Courier", flowOf(listOf(local, remote))) { false }.toList().last()

        assertTrue(result.skippedNetworkSources)
        assertEquals(1, result.total)
        assertEquals(1, result.completed)
        assertEquals(listOf("Local title"), result.hits.map { it.title })
        coVerify(exactly = 0) { remote.getSearchManga(any(), any(), any()) }
    }

    private fun page(label: String) = MangasPage(listOf(SManga.create().apply {
        url = "/$label"
        title = label
    }), false)

    private fun TestScope.search(pinned: Set<String> = emptySet()) = SearchMangaSources(
        mockk<PreferencesHelper> {
            every { pinnedCatalogues() } returns mockk { every { get() } returns pinned }
            every { enabledLanguages() } returns mockk { every { get() } returns setOf("en") }
        },
        StandardTestDispatcher(testScheduler),
    )

    private fun source(sourceId: Long, lang: String = "en", request: suspend () -> MangasPage) = mockk<CatalogueSource> {
        every { id } returns sourceId
        every { this@mockk.lang } returns lang
        every { name } returns "Source $sourceId"
        every { getFilterList() } returns FilterList()
        coEvery { getSearchManga(1, "Signal Courier", any()) } coAnswers { request() }
    }
}
