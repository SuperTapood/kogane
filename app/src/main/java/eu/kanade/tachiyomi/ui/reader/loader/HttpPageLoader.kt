package eu.kanade.tachiyomi.ui.reader.loader

import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.PlaceholderImageException
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.util.system.launchIO
import eu.kanade.tachiyomi.util.system.withIOContext
import java.util.concurrent.PriorityBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

/**
 * Loader used to load chapters from an online source.
 */
class HttpPageLoader internal constructor(
    private val chapter: ReaderChapter,
    private val source: HttpSource,
    private val chapterCache: ChapterCache = Injekt.get(),
    private val preferences: PreferencesHelper = Injekt.get(),
    private val website: ReaderWebsite? = null,
    private val fallback: IssueFallback? = null,
) : PageLoader() {

    override val isLocal: Boolean = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * A queue used to manage requests one by one while allowing priorities.
     */
    private val queue = PriorityBlockingQueue<PriorityPage>()

    private val preloadSize = preferences.preloadSize().get().coerceAtLeast(0)

    init {
        scope.launchIO {
            flow {
                while (true) {
                    emit(runInterruptible { queue.take() })
                }
            }
                .filter { it.page.status is Page.State.Queue }
                .collect {
                    _loadPage(it.page, it.forceDownload, allowSearch = it.priority > 0)
                }
        }
    }

    /**
     * Recycles this loader and the active subscriptions and queue.
     */
    override fun recycle() {
        super.recycle()
        scope.cancel()
        website?.close()
        queue.clear()

        // Cache current page list progress for online chapters to allow a faster reopen
        chapter.pages?.let { pages ->
            launchIO {
                try {
                    // Convert to pages without reader information
                    val pagesToSave = pages.map { Page(it.index, it.url, it.imageUrl) }
                    chapterCache.putPageListToCache(chapter.chapter, pagesToSave)
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        throw e
                    }
                }
            }
        }
    }

    /**
     * Returns the page list for a chapter. It tries to return the page list from the local cache,
     * otherwise fallbacks to network.
     */
    override suspend fun getPages(): List<ReaderPage> {
        val pages = try {
            chapterCache.getPageListFromCache(chapter.chapter).takeIf { it.isNotEmpty() }
        } catch (e: Throwable) {
            if (e is CancellationException) {
                throw e
            }
            null
        } ?: source.getPageList(chapter.chapter)
        return pages.mapIndexed { index, page ->
            // Don't trust sources and use our own indexing
            ReaderPage(index, page.url, page.imageUrl)
        }
    }

    /**
     * Loads a page through the queue. Handles re-enqueueing pages if they were evicted from the cache.
     */
    override suspend fun loadPage(page: ReaderPage) = withIOContext {
        val imageUrl = page.cacheKey ?: page.imageUrl

        // Check if the image has been deleted
        if (page.status is Page.State.Ready && imageUrl != null && !chapterCache.isImageInCache(imageUrl)) {
            page.status = Page.State.Queue
        }

        // Automatically retry failed pages when subscribed to this page
        if (page.status is Page.State.Error) {
            page.status = Page.State.Queue
        }

        val queuedPages = mutableListOf<PriorityPage>()
        if (page.status is Page.State.Queue) {
            queuedPages += PriorityPage(page, 1).also { queue.offer(it) }
        }
        queuedPages += preloadNextPages(page, preloadSize)

        suspendCancellableCoroutine<Nothing> { continuation ->
            continuation.invokeOnCancellation {
                queuedPages.forEach {
                    if (it.page.status is Page.State.Queue) {
                        queue.remove(it)
                    }
                }
            }
        }
    }

    /**
     * Preloads the given [amount] of pages after the [currentPage] with a lower priority.
     * @return a list of [PriorityPage] that were added to the [queue]
     */
    private fun preloadNextPages(currentPage: ReaderPage, amount: Int): List<PriorityPage> {
        val pageIndex = currentPage.index
        val pages = currentPage.chapter.pages ?: return emptyList()
        if (pageIndex !in 0 until pages.lastIndex || amount == 0) return emptyList()

        return pages
            .subList(pageIndex + 1, pageIndex + 1 + min(amount, pages.lastIndex - pageIndex))
            .mapNotNull {
                if (it.status is Page.State.Queue) {
                    PriorityPage(it, 0).apply { queue.offer(this) }
                } else {
                    null
                }
            }
    }

    /**
     * Retries a page. This method is only called from user interaction on the viewer.
     */
    override fun retryPage(page: ReaderPage) {
        // A failed decode leaves the downloaded page marked Ready. Don't reuse those bytes.
        if (page.status !is Page.State.Error && page.status !is Page.State.Ready) return
        page.status = Page.State.Queue
        queue.offer(PriorityPage(page, 2, forceDownload = true))
    }

    /**
     * Data class used to keep ordering of pages in order to maintain priority.
     */
    private class PriorityPage(
        val page: ReaderPage,
        val priority: Int,
        val forceDownload: Boolean = false,
    ) : Comparable<PriorityPage> {
        companion object {
            private val idGenerator = AtomicInteger()
        }

        private val identifier = idGenerator.incrementAndGet()

        override fun compareTo(other: PriorityPage): Int {
            val p = other.priority.compareTo(priority)
            return if (p != 0) p else identifier.compareTo(other.identifier)
        }
    }

    // Some sources rotate the direct image links. A retry of the old link can return
    // a valid placeholder image even though the reader on the website has a new URL.
    private suspend fun refreshImageUrl(page: ReaderPage) {
        val pages = chapter.pages ?: return
        try {
            val fresh = source.getPageList(chapter.chapter)
            if (fresh.size != pages.size) return
            val match = fresh.getOrNull(page.index) ?: return
            if (page.url.isNotBlank() && match.url != page.url) return
            page.imageUrl = match.imageUrl?.takeIf { it.isNotBlank() } ?: source.getImageUrl(match)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The page list may be offline while the previous direct link still works.
        }
    }

    private fun Exception.canRecover(): Boolean =
        this is PlaceholderImageException || (this is HttpException && (code == 403 || code == 404 || code == 410))

    private suspend fun loadPrimary(page: ReaderPage, forceDownload: Boolean): String {
        if (forceDownload) {
            page.status = Page.State.LoadPage
            refreshImageUrl(page)
        }
        if (page.imageUrl.isNullOrEmpty()) {
            page.status = Page.State.LoadPage
            page.imageUrl = source.getImageUrl(page)
        }
        var imageUrl = page.imageUrl!!

        if (forceDownload || !chapterCache.isImageInCache(imageUrl)) {
            page.status = Page.State.DownloadImage
            try {
                chapterCache.putImageToCache(imageUrl, source.getImage(page))
            } catch (e: Exception) {
                val reader = website ?: throw e
                if (!e.canRecover()) throw e
                val replacement = reader.imageUrl(page.number) ?: throw e
                if (forceDownload || !chapterCache.isImageInCache(replacement)) {
                    val bytes = reader.imageData(replacement)
                    when {
                        bytes != null -> try {
                            chapterCache.putWebsiteImageToCache(replacement, bytes)
                        } catch (e: PlaceholderImageException) {
                            Logger.w { "BatCaveReader website also returned a placeholder (${bytes.size} bytes)" }
                            throw e
                        }
                        replacement != imageUrl -> {
                            val request = Page(page.index, page.url, replacement)
                            chapterCache.putImageToCache(replacement, source.getImage(request))
                        }
                        else -> throw e
                    }
                }
                page.imageUrl = replacement
                imageUrl = replacement
            }
        }
        return imageUrl
    }

    private suspend fun _loadPage(page: ReaderPage, forceDownload: Boolean, allowSearch: Boolean) {
        page.imageFailure = null
        try {
            val count = chapter.pages?.size ?: 0
            val selected = fallback?.hasSelection == true
            suspend fun alternate(): String? {
                if (fallback == null || count == 0) return null
                page.status = Page.State.DownloadImage
                return fallback.load(page.index, count, chapterCache, forceDownload, allowSearch)
            }

            val imageUrl = if (selected) {
                alternate() ?: loadPrimary(page, forceDownload)
            } else {
                try {
                    loadPrimary(page, forceDownload)
                } catch (e: Exception) {
                    if (!e.canRecover()) throw e
                    alternate() ?: throw e
                }
            }
            page.cacheKey = imageUrl
            page.stream = { chapterCache.getImageFile(imageUrl).inputStream() }
            page.status = Page.State.Ready
        } catch (e: Throwable) {
            if (website != null) {
                page.imageFailure = when {
                    e is PlaceholderImageException -> ReaderPage.ImageFailure.Placeholder
                    e is HttpException && e.code == 429 -> ReaderPage.ImageFailure.RateLimited
                    e is HttpException -> ReaderPage.ImageFailure.Unavailable
                    else -> null
                }
            }
            page.status = Page.State.Error
            if (e is CancellationException) {
                throw e
            }
        }
    }
}
