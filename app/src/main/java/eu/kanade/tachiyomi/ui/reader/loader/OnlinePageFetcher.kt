package eu.kanade.tachiyomi.ui.reader.loader

import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.cache.PlaceholderImageException
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.online.HttpSource

internal fun Exception.isRecoverablePageFailure(): Boolean =
    this is PlaceholderImageException || (this is HttpException && (code == 403 || code == 404 || code == 410))

/** One chapter, one serial queue. Both offline downloads and the viewer must validate the same bytes. */
internal class OnlinePageFetcher(
    private val source: HttpSource,
    private val chapterCache: ChapterCache,
    private val website: ReaderWebsite?,
) {
    suspend fun fetch(page: Page, forceDownload: Boolean = false): String {
        if (page.imageUrl.isNullOrEmpty()) {
            page.status = Page.State.LoadPage
            page.imageUrl = source.getImageUrl(page)
        }
        var imageUrl = requireNotNull(page.imageUrl)

        if (forceDownload || !chapterCache.isImageInCache(imageUrl)) {
            page.status = Page.State.DownloadImage
            try {
                chapterCache.putImageToCache(imageUrl, source.getImage(page))
            } catch (e: Exception) {
                val reader = website ?: throw e
                if (!e.isRecoverablePageFailure()) throw e
                val replacement = reader.imageUrl(page.number, refresh = forceDownload) ?: throw e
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
}
