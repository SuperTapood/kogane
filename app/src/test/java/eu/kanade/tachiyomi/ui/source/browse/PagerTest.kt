package eu.kanade.tachiyomi.ui.source.browse

import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class PagerTest {
    @Test
    fun `first page survives when a fast source finishes before collection starts`() = runTest {
        val manga = SManga.create().apply {
            title = "Signal Courier"
            url = "/signal-courier"
        }
        val pager = object : Pager() {
            override suspend fun requestNextPage() {
                onPageReceived(MangasPage(listOf(manga), false))
            }
        }

        pager.requestNextPage()

        val (page, results) = withTimeout(1_000L) { pager.asFlow().first() }
        assertEquals(1, page)
        assertEquals(listOf(manga), results)
    }
}
