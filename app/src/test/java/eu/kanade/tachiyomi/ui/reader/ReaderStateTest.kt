package eu.kanade.tachiyomi.ui.reader

import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.pager.spreadStatus
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ReaderStateTest {
    @Test
    fun `BatCave fallback opens the selected page and leaves other chapter links intact`() {
        val page = ReaderPage(12)
        val chapter = "https://batcave.biz/reader/10574/69770"
        assertEquals("$chapter#page-13", page.webViewUrl("$chapter#page-1"))
        val other = "https://example.org/reader/1#chapter"
        assertEquals(other, page.webViewUrl(other))
        assertNull(page.webViewUrl(null))
    }

    @Test
    fun `saved position stays inside the available chapter`() {
        val chapter = ReaderChapter(Chapter.create())
        assertNull(chapter.startPage)
        chapter.state = ReaderChapter.State.Loaded(emptyList())
        assertNull(chapter.startPage)
        chapter.state = ReaderChapter.State.Loaded(List(3) { ReaderPage(it) })
        for ((saved, expected) in listOf(-1 to 0, 1 to 1, 57 to 2)) {
            chapter.requestedPage = saved
            assertEquals(expected, chapter.startPage?.index)
        }
    }

    @Test
    fun `a spread waits for both pages and keeps errors visible in either order`() {
        val ready = Page.State.Ready
        val error = Page.State.Error
        for (state in listOf(Page.State.Queue, Page.State.LoadPage, Page.State.DownloadImage, ready, error)) {
            assertEquals(state, spreadStatus(ready, state))
            assertEquals(state, spreadStatus(state, ready))
            assertEquals(error, spreadStatus(error, state))
            assertEquals(error, spreadStatus(state, error))
        }
    }
}
