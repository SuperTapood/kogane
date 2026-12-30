package eu.kanade.tachiyomi.ui.source.unifiedsearch

import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.interceptor.CloudflareBypassException
import eu.kanade.tachiyomi.source.LocalSource
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.util.system.ImageUtil
import eu.kanade.tachiyomi.util.system.withIOContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import yokai.i18n.MR

internal enum class ReadingSourceStatus(val label: StringResource) {
    UNCHECKED(MR.strings.reading_source_unchecked),
    CHECKING(MR.strings.reading_source_checking),
    SAMPLE_LOADED(MR.strings.reading_source_sample_loaded),
    CHAPTERS_FOUND(MR.strings.reading_source_chapters_found),
    PAGES_FOUND(MR.strings.reading_source_pages_found),
    NO_CHAPTERS(MR.strings.reading_source_no_chapters),
    NO_PAGES(MR.strings.reading_source_no_pages),
    INVALID_IMAGE(MR.strings.reading_source_invalid_image),
    WEBVIEW(MR.strings.reading_source_webview),
    ACCESS_DENIED(MR.strings.reading_source_access_denied),
    TIMED_OUT(MR.strings.reading_source_timed_out),
    FAILED(MR.strings.reading_source_failed),
    MISSING(MR.strings.source_not_installed),
}

internal fun Throwable.readingSourceFailure(): ReadingSourceStatus {
    val causes = generateSequence(this) { it.cause?.takeUnless { cause -> cause === it } }.take(10).toList()
    if (causes.any {
            it is CloudflareBypassException || it.message?.contains("webview", ignoreCase = true) == true
        }
    ) return ReadingSourceStatus.WEBVIEW
    if (causes.any { it is HttpException && (it.code == 401 || it.code == 403) }) {
        return ReadingSourceStatus.ACCESS_DENIED
    }
    return ReadingSourceStatus.FAILED
}

internal suspend fun checkReadingSource(source: Source, manga: Manga): ReadingSourceStatus =
    withIOContext {
        try {
            withTimeoutOrNull(45_000L) { loadSample(source, manga) } ?: ReadingSourceStatus.TIMED_OUT
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            error.readingSourceFailure()
        } catch (_: LinkageError) {
            ReadingSourceStatus.FAILED
        }
    }

private suspend fun loadSample(source: Source, manga: Manga): ReadingSourceStatus {
    val chapters = source.getMangaUpdate(
        manga.copy(),
        emptyList(),
        fetchDetails = false,
        fetchChapters = true,
    ).chapters
    val chapter = chapters.firstOrNull() ?: return ReadingSourceStatus.NO_CHAPTERS
    if (source is LocalSource) return ReadingSourceStatus.CHAPTERS_FOUND

    val page = source.getPageList(chapter).firstOrNull() ?: return ReadingSourceStatus.NO_PAGES
    if (source !is HttpSource) return ReadingSourceStatus.PAGES_FOUND
    if (page.imageUrl.isNullOrEmpty()) page.imageUrl = source.getImageUrl(page)
    return source.getImage(page).use { response ->
        if (!response.isSuccessful) throw HttpException(response.code)
        if (ImageUtil.findImageType(response.body.byteStream()) != null) {
            ReadingSourceStatus.SAMPLE_LOADED
        } else {
            ReadingSourceStatus.INVALID_IMAGE
        }
    }
}
