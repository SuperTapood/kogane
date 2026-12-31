package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.PlaceholderImageException
import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.storage.hasHorizontalNoise
import eu.kanade.tachiyomi.util.storage.webPFileSize
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HttpPageLoaderTest {
    @Test
    fun `reader can return from the site landing page only to its own chapter`() {
        val chapter = "https://batcave.biz/reader/10574/69768"
        val landing = "https://batcave.biz/_c"
        assertTrue(BatCaveReader.isReaderNavigation(landing, chapter))
        assertTrue(BatCaveReader.isReaderNavigation("$landing?next=reader", chapter))
        assertTrue(BatCaveReader.isReaderNavigation(chapter, chapter))
        assertTrue(BatCaveReader.isReaderNavigation("$chapter#page-4", chapter))
        assertFalse(BatCaveReader.isReaderNavigation("http://batcave.biz/_c", chapter))
        assertFalse(BatCaveReader.isReaderNavigation("https://batcave.biz.example.org/_c", chapter))
        assertFalse(BatCaveReader.isReaderNavigation("$landing/other", chapter))
        assertFalse(BatCaveReader.isReaderNavigation("https://batcave.biz/reader/10574/69767", chapter))
    }

    @Test
    fun `downloads reuse the validated replacement for the same page without a second request`() = runBlocking {
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val website = mockk<ReaderWebsite>()
        val page = Page(3, imageUrl = "old")
        val response = mockk<Response>()
        every { cache.isImageInCache("old") } returns false
        every { cache.isImageInCache("new") } returns false andThen true
        coEvery { source.getImage(page) } returns response
        every { cache.putImageToCache("old", response) } throws PlaceholderImageException()
        coEvery { website.imageUrl(4, refresh = false) } returns "new"
        coEvery { website.imageData("new") } returns ByteArray(20)
        every { cache.putWebsiteImageToCache("new", any()) } returns Unit

        val fetcher = OnlinePageFetcher(source, cache, website)
        assertEquals("new", fetcher.fetch(page))
        assertEquals("new", page.imageUrl)
        assertEquals("new", fetcher.fetch(page))
        coVerify(exactly = 1) { source.getImage(any()) }
        coVerify(exactly = 1) { website.imageData("new") }
        verify(exactly = 1) { cache.putWebsiteImageToCache("new", any()) }
    }

    @Test
    fun `a broken download cannot reuse a second placeholder as a completed page`() = runBlocking {
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val website = mockk<ReaderWebsite>()
        val page = Page(0, imageUrl = "original")
        every { cache.isImageInCache(any()) } returns false
        coEvery { source.getImage(page) } throws HttpException(403)
        coEvery { website.imageUrl(1, refresh = false) } returns "replacement"
        coEvery { website.imageData("replacement") } returns ByteArray(20)
        every { cache.putWebsiteImageToCache("replacement", any()) } throws PlaceholderImageException()

        val result = runCatching { OnlinePageFetcher(source, cache, website).fetch(page) }
        assertTrue(result.exceptionOrNull() is PlaceholderImageException)
        assertEquals("original", page.imageUrl)
        assertFalse(page.status is Page.State.Ready)
    }

    @Test
    fun `RIFF size detects a truncated WebP without consuming the page`() {
        val header = Buffer().writeUtf8("RIFF").writeIntLe(115954).writeUtf8("WEBPVP8 ")
        val original = header.snapshot()
        assertEquals(115962L, header.webPFileSize())
        assertEquals(original, header.snapshot())
        assertNull(Buffer().writeUtf8("RIFF0000WAVE").webPFileSize())
        assertNull(Buffer().writeUtf8("RIFF").webPFileSize())
        assertNull(Buffer().writeUtf8("not a WebP image").webPFileSize())
    }

    @Test
    fun `retry after a decode failure replaces the cached image`() = runBlocking {
        val url = "https://img.example.test/page.jpg"
        val page = ReaderPage(14, imageUrl = url).apply { status = Page.State.Ready }
        val response = mockk<Response>()
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val preferences = mockk<PreferencesHelper>()
        every { preferences.preloadSize().get() } returns 0
        every { cache.isImageInCache(url) } returns true
        every { cache.putImageToCache(url, response) } returns Unit
        coEvery { source.getImage(page) } returns response
        val loader = HttpPageLoader(ReaderChapter(Chapter.create()), source, cache, preferences)
        try {
            loader.retryPage(page)
            withTimeout(5000) { page.statusFlow.first { it is Page.State.Ready } }
            coVerify(exactly = 1) { source.getImage(page) }
            verify(exactly = 1) { cache.putImageToCache(url, response) }
        } finally {
            loader.recycle()
        }
    }

    @Test
    fun `striped placeholder is distinct from solid or illustrated pages`() {
        fun gray(value: Int) = (value and 255) * 0x010101
        assertTrue(hasHorizontalNoise { _, y -> gray(y * 11) })
        assertFalse(hasHorizontalNoise { _, _ -> gray(128) })
        assertFalse(hasHorizontalNoise { x, y -> gray(x * 13 + y * 11) })
        assertFalse(hasHorizontalNoise { _, y -> (y * 11) and 255 })
    }

    @Test
    fun `manual refresh reacquires the direct URL for the same page`() = runBlocking {
        val fresh = "https://img.example.test/new.jpg"
        val page = ReaderPage(0, imageUrl = "https://img.example.test/old.jpg").apply { status = Page.State.Ready }
        val chapter = ReaderChapter(Chapter.create().apply { url = "/chapter" }).apply {
            state = ReaderChapter.State.Loaded(listOf(page))
        }
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val preferences = mockk<PreferencesHelper>()
        val response = mockk<Response>()
        every { preferences.preloadSize().get() } returns 0
        coEvery { source.getPageList(chapter.chapter) } returns listOf(Page(1, imageUrl = fresh))
        coEvery { source.getImage(page) } returns response
        every { cache.putImageToCache(fresh, response) } returns Unit
        val loader = HttpPageLoader(chapter, source, cache, preferences)
        try {
            loader.retryPage(page)
            withTimeout(5000) { page.statusFlow.first { it is Page.State.Ready } }
            assertEquals(fresh, page.imageUrl)
            verify(exactly = 1) { cache.putImageToCache(fresh, response) }
        } finally {
            chapter.state = ReaderChapter.State.Wait
            loader.recycle()
        }
    }

    @Test
    fun `website replacement stays on the same host chapter and page`() {
        val chapter = "https://batcave.biz/reader/10574/69767"
        val valid = "https://img.batcave.biz/img/11/10574/69767/4-scan.jpg?s=sample"
        assertTrue(BatCaveReader.matchesPage(valid, chapter, 4))
        assertFalse(BatCaveReader.matchesPage(valid, chapter, 5))
        assertFalse(BatCaveReader.matchesPage(valid, "$chapter-extra", 4))
        assertFalse(BatCaveReader.matchesPage(valid.replace("69767", "69770"), chapter, 4))
        assertFalse(BatCaveReader.matchesPage(valid.replace("https:", "http:"), chapter, 4))
        assertFalse(BatCaveReader.matchesPage(valid.replace(".biz/", ".biz.example.org/"), chapter, 4))
    }

    @Test
    fun `striped response is replaced and the working link is retained for reopen`() = runBlocking {
        val bad = "https://img.batcave.biz/img/11/10574/69767/4-bad.jpg"
        val good = bad.replace("bad", "scan")
        val page = ReaderPage(3, imageUrl = bad).apply { status = Page.State.Error }
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val preferences = mockk<PreferencesHelper>()
        val website = mockk<ReaderWebsite>(relaxUnitFun = true)
        val first = mockk<Response>()
        val second = mockk<Response>()
        every { preferences.preloadSize().get() } returns 0
        coEvery { source.getImage(page) } returns first
        every { cache.putImageToCache(bad, first) } throws PlaceholderImageException()
        coEvery { website.imageUrl(4, refresh = true) } returns good
        coEvery { website.imageData(good) } returns null
        coEvery { source.getImage(match { it.index == 3 && it.imageUrl == good }) } returns second
        every { cache.putImageToCache(good, second) } returns Unit
        val loader = HttpPageLoader(ReaderChapter(Chapter.create()), source, cache, preferences, website)
        try {
            loader.retryPage(page)
            withTimeout(5000) { page.statusFlow.first { it is Page.State.Ready } }
            assertEquals(good, page.imageUrl)
            verify(exactly = 1) { cache.putImageToCache(good, second) }
        } finally {
            loader.recycle()
        }
        verify(exactly = 1) { website.close() }
    }

    @Test
    fun `a second placeholder cannot become a ready page or trigger another fallback`() = runBlocking {
        val original = "https://img.batcave.biz/img/11/10574/69767/4-first.jpg"
        val page = ReaderPage(3, imageUrl = original).apply { status = Page.State.Error }
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val preferences = mockk<PreferencesHelper>()
        val website = mockk<ReaderWebsite>(relaxUnitFun = true)
        every { preferences.preloadSize().get() } returns 0
        coEvery { source.getImage(any()) } returns mockk<Response>()
        every { cache.putImageToCache(any(), any()) } throws PlaceholderImageException()
        coEvery { website.imageUrl(4, refresh = true) } returns original.replace("first", "second")
        coEvery { website.imageData(any()) } returns null
        val loader = HttpPageLoader(ReaderChapter(Chapter.create()), source, cache, preferences, website)
        try {
            loader.retryPage(page)
            withTimeout(5000) { page.statusFlow.first { it is Page.State.Error } }
            assertEquals(original, page.imageUrl)
            assertEquals(ReaderPage.ImageFailure.Placeholder, page.imageFailure)
            coVerify(exactly = 1) { website.imageUrl(any(), any()) }
            verify(exactly = 2) { cache.putImageToCache(any(), any()) }
        } finally {
            loader.recycle()
        }
    }

    @Test
    fun `same URL can load through the browser after direct HTTP failure`() = runBlocking {
        val url = "https://img.batcave.biz/img/11/10574/69768/4-scan.jpg"
        val page = ReaderPage(3, imageUrl = url).apply { status = Page.State.Error }
        val source = mockk<HttpSource>()
        val cache = mockk<ChapterCache>()
        val preferences = mockk<PreferencesHelper>()
        val website = mockk<ReaderWebsite>(relaxUnitFun = true)
        val bytes = ByteArray(20)
        every { preferences.preloadSize().get() } returns 0
        coEvery { source.getImage(page) } throws HttpException(403)
        coEvery { website.imageUrl(4, refresh = true) } returns url
        coEvery { website.imageData(url) } returns bytes
        every { cache.putWebsiteImageToCache(url, bytes) } returns Unit
        val loader = HttpPageLoader(ReaderChapter(Chapter.create()), source, cache, preferences, website)
        try {
            loader.retryPage(page)
            withTimeout(5000) { page.statusFlow.first { it is Page.State.Ready } }
            coVerify(exactly = 1) { source.getImage(any()) }
            verify(exactly = 1) { cache.putWebsiteImageToCache(url, bytes) }
        } finally {
            loader.recycle()
        }
    }

    @Test
    fun `rate limits do not trigger a second request`() = runBlocking {
        val page = ReaderPage(3, imageUrl = "https://img.batcave.biz/page.jpg").apply { status = Page.State.Error }
        val source = mockk<HttpSource>()
        val preferences = mockk<PreferencesHelper>()
        val website = mockk<ReaderWebsite>(relaxUnitFun = true)
        every { preferences.preloadSize().get() } returns 0
        coEvery { source.getImage(page) } throws HttpException(429)
        val loader = HttpPageLoader(ReaderChapter(Chapter.create()), source, mockk(), preferences, website)
        try {
            loader.retryPage(page)
            withTimeout(5000) { page.statusFlow.first { it is Page.State.Error } }
            assertEquals(ReaderPage.ImageFailure.RateLimited, page.imageFailure)
            coVerify(exactly = 0) { website.imageUrl(any(), any()) }
        } finally {
            loader.recycle()
        }
    }
}
