package eu.kanade.tachiyomi.ui.reader.loader

import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.preference.PreferencesHelper
import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.source.SourceManager
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.source.unifiedsearch.SearchMangaSources
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import yokai.domain.manga.MangaRepository
import yokai.domain.manga.normalizedMangaTitle
import yokai.domain.manga.titleWithoutPublicationYear

// Some catalogues assign sequential numbers even when the series starts at #0.
private val issueLabel = Regex("""^(?:issue\s*#?\s*|#\s*)(\d+(?:\.\d+)?)$""", RegexOption.IGNORE_CASE)

internal fun issueNumber(label: String, title: String): String? {
    val text = label.trim()
    val suffix = listOf(title, titleWithoutPublicationYear(title))
        .firstOrNull { it.isNotBlank() && text.startsWith(it, ignoreCase = true) }
        ?.let { text.drop(it.length).trimStart(' ', '-', ':') } ?: text
    val number = issueLabel.matchEntire(suffix)?.groupValues?.get(1) ?: return null
    return number.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString()
}

internal fun matchingIssue(issues: List<SChapter>, title: String, number: String): SChapter? =
    issues.singleOrNull { issueNumber(it.name, title) == number }

internal fun matchesEdition(title: String, author: String?, candidate: String, credit: String?): Boolean =
    title.isNotBlank() && normalizedMangaTitle(title) == normalizedMangaTitle(candidate) &&
        (author.isNullOrBlank() || credit.isNullOrBlank() || normalizedMangaTitle(author) == normalizedMangaTitle(credit))

internal data class AlternateIssue(val source: HttpSource, val pages: List<Page>)

private suspend fun <T> trySource(block: suspend () -> T?): T? = try {
    withTimeoutOrNull(6_000) { block() }
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    null
} catch (_: LinkageError) {
    // An incompatible extension should not take down the reader.
    null
}

private fun alternatives(manga: Manga, primary: HttpSource, number: String): Flow<AlternateIssue> = flow {
    val prefs = Injekt.get<PreferencesHelper>()
    if (prefs.incognitoMode().get() || primary.lang !in prefs.enabledLanguages().get()) return@flow
    val hidden = prefs.hiddenSources().get()
    val installed = Injekt.get<SourceManager>().getOnlineSources().filter {
        it.id != primary.id && it.lang == primary.lang && it.id.toString() !in hidden
    }.associateBy { it.id }

    suspend fun resolve(edition: Manga): AlternateIssue? {
        val source = installed[edition.source] ?: return null
        return trySource {
            val issues = source.getMangaUpdate(edition, emptyList(), fetchDetails = false, fetchChapters = true)
            val issue = matchingIssue(issues.chapters, edition.ogTitle, number) ?: return@trySource null
            AlternateIssue(source, source.getPageList(issue))
        }
    }

    fun matches(edition: Manga) = matchesEdition(manga.ogTitle, manga.ogAuthor, edition.ogTitle, edition.ogAuthor)

    // Prefer saved alternatives. Only send an automatic search to other enabled comics catalogues.
    val linked = manga.id?.let { Injekt.get<MangaRepository>().getReadingSources(it) }.orEmpty().filter(::matches)
    for (editions in linked.groupBy { it.source }.values) {
        val edition = editions.singleOrNull() ?: continue
        resolve(edition)?.let { emit(it) }
    }
    val catalogues = installed.values.filter { source ->
        source.name.contains("comic", ignoreCase = true) && linked.none { it.source == source.id }
    }
    SearchMangaSources(prefs).search(manga.ogTitle, catalogues).collect { result ->
        val edition = result.mangas.singleOrNull(::matches) ?: return@collect
        resolve(edition)?.let { emit(it) }
    }
}

/** Used serially by one chapter's page queue. Never change the saved source or its page URLs. */
internal class IssueFallback(
    private val candidates: Flow<AlternateIssue>,
    private val onSelected: suspend (String) -> Unit,
) {
    private var searched = false
    private var active: AlternateIssue? = null

    suspend fun load(index: Int, count: Int, cache: ChapterCache, retry: Boolean, allowSearch: Boolean): String? {
        suspend fun fetch(issue: AlternateIssue): String? = trySource {
            if (issue.pages.size != count) return@trySource null
            val page = issue.pages.getOrNull(index) ?: return@trySource null
            val source = issue.source
            if (page.imageUrl.isNullOrBlank()) page.imageUrl = source.getImageUrl(page)
            val url = page.imageUrl?.takeIf { it.isNotBlank() } ?: return@trySource null
            val key = "alternate:${source.id}:$url"
            if (!retry && cache.isImageInCache(key)) return@trySource key
            val bytes = source.getImage(page).use { response ->
                if (!response.isSuccessful) return@trySource null
                runInterruptible {
                    val body = response.body.source()
                    if (!body.request(12) || body.request(MAX_BYTES + 1)) null else body.readByteArray()
                }
            } ?: return@trySource null
            cache.putWebsiteImageToCache(key, bytes)
            key
        }

        active?.let { return fetch(it) }
        if (!allowSearch || (searched && !retry)) return null
        searched = true
        var key: String? = null
        val selected = withTimeoutOrNull(12_000) {
            candidates.catch { error ->
                // Preserve the original page failure if discovery itself is unavailable.
                currentCoroutineContext().ensureActive()
                if (error !is Exception && error !is LinkageError) throw error
            }.firstOrNull { candidate ->
                key = fetch(candidate)
                key != null
            }
        } ?: return null
        active = selected
        onSelected(selected.source.name)
        return key
    }

    val hasSelection: Boolean get() = active != null

    companion object {
        private const val MAX_BYTES = 8L * 1024 * 1024

        fun create(
            manga: Manga,
            primary: HttpSource,
            label: String,
            onSelected: suspend (String) -> Unit,
        ): IssueFallback? {
            val number = issueNumber(label, manga.ogTitle) ?: return null
            return IssueFallback(alternatives(manga, primary, number), onSelected)
        }
    }
}
