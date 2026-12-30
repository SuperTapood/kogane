package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.PlaceholderImageException
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IssueFallbackTest {
    private val title = "Bone (1991)"

    @Test
    fun `match the printed issue even when catalogue numbers are offset or missing`() {
        val original = SChapter.create().apply { name = "Issue #52"; chapter_number = 53f }
        val alternate = SChapter.create().apply { name = "$title Issue #052" }
        val number = issueNumber(original.name, title)!!
        assertEquals("52", number)
        assertEquals(alternate, matchingIssue(listOf(alternate), title, number))
        assertNull(matchingIssue(listOf(alternate, original), title, number))
        assertNull(matchingIssue(listOf(alternate), title, "53"))
        assertNull(issueNumber("Annual #52", title))
        assertNull(issueNumber("Issue #52 special", title))
        assertEquals("52.5", issueNumber("#52.50", title))
        assertTrue(matchesEdition(title, "Smith", "BONE (1991)", null))
        assertFalse(matchesEdition(title, null, "Bone (2005)", null))
        assertFalse(matchesEdition(title, null, "Bone", null))
        assertFalse(matchesEdition(title, "Smith", title, "Other"))
    }

    private fun image(size: Int) = Response.Builder()
        .request(Request.Builder().url("https://example.test").build())
        .protocol(Protocol.HTTP_1_1).code(200).message("OK")
        .body(ByteArray(size).toResponseBody()).build()

    @Test
    fun `mismatched counts empty images and bad decodes cannot select an alternate`() = runBlocking {
        val source = mockk<HttpSource>()
        val pages = List(4) { Page(it, imageUrl = "alt$it") }
        val cache = mockk<ChapterCache>()
        every { source.id } returns 2L
        coEvery { source.getImage(pages[3]) } returnsMany listOf(image(0), image(42))
        every { cache.isImageInCache(any()) } returns false
        every { cache.putWebsiteImageToCache(any(), any()) } throws PlaceholderImageException()
        val issue = AlternateIssue(source, pages)
        var searches = 0
        val fallback = IssueFallback(flow {
            searches++
            emit(issue.copy(pages = pages.drop(1)))
            emit(issue)
            emit(issue)
        }) { error("Bad selection") }
        assertNull(fallback.load(3, 4, cache, retry = false, allowSearch = false))
        assertEquals(0, searches)
        repeat(2) { assertNull(fallback.load(3, 4, cache, retry = false, allowSearch = true)) }
        assertEquals(1, searches)
        assertFalse(fallback.hasSelection)
        coVerify(exactly = 2) { source.getImage(any()) }
        verify(exactly = 1) { cache.putWebsiteImageToCache(any(), any()) }
    }

    @Test
    fun `reader cancellation stops discovery and never chooses an issue`(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        val fallback = IssueFallback(flow {
            started.complete(Unit)
            awaitCancellation()
        }) { error("Unexpected selection") }
        val job = launch { fallback.load(3, 4, mockk(), retry = false, allowSearch = true) }
        withTimeout(5000) { started.await() }
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertFalse(fallback.hasSelection)
    }

    @Test
    fun `same position loads from a validated alternative and stays selected without changing original URLs`() = runBlocking {
        val pages = List(5) { ReaderPage(it, imageUrl = "original$it") }
        val chapter = ReaderChapter(Chapter.create()).apply {
            state = ReaderChapter.State.Loaded(pages)
            pages.forEach { it.chapter = this }
        }
        val source = mockk<HttpSource>()
        val backup = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val prefs = mockk<PreferencesHelper>()
        val website = mockk<ReaderWebsite>(relaxUnitFun = true)
        every { prefs.preloadSize().get() } returns 0
        every { cache.isImageInCache(any()) } returns false
        coEvery { source.getImage(any()) } throws HttpException(403)
        coEvery { website.imageUrl(4) } returns "original3"
        coEvery { website.imageData("original3") } returns ByteArray(18)
        every { cache.putWebsiteImageToCache("original3", any()) } throws PlaceholderImageException()
        every { backup.id } returns 2L
        every { backup.name } returns "Comics"
        val other = List(5) { Page(it, imageUrl = "alt$it") }
        coEvery { backup.getImage(any()) } answers { image(20) }
        every { cache.putWebsiteImageToCache(match { it.startsWith("alternate:") }, any()) } returns Unit
        val selected = mutableListOf<String>()
        val fallback = IssueFallback(flowOf(AlternateIssue(backup, other))) { selected.add(it) }
        val loader = HttpPageLoader(chapter, source, cache, prefs, website, fallback)
        try {
            for (i in 3..4) {
                val page = pages[i]
                val job = launch { loader.loadPage(page) }
                withTimeout(5000) { page.statusFlow.first { it is Page.State.Ready || it is Page.State.Error } }
                job.cancelAndJoin()
                assertEquals(Page.State.Ready, page.status)
                assertEquals("original$i", page.imageUrl)
                assertEquals("alternate:2:alt$i", page.cacheKey)
                coVerify(exactly = 1) { backup.getImage(other[i]) }
            }
            assertEquals(listOf("Comics"), selected)
            coVerify(exactly = 1) { source.getImage(any()) }
        } finally {
            chapter.state = ReaderChapter.State.Wait
            loader.recycle()
        }
    }
}
