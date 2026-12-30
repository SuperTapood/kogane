package yokai.domain.manga

import eu.kanade.tachiyomi.domain.manga.models.Manga
import eu.kanade.tachiyomi.util.lang.toNormalized
import java.text.Normalizer
import java.util.Locale

internal data class UnifiedMangaResult(val editions: List<Manga>) {
    val manga: Manga get() = editions.first()
}

private val whitespace = Regex("[\\p{Z}\\s]+")
private val publicationYearSuffix = Regex(
    """\s+\(((?:18|19|20)\d{2})(?:\s*[-–—]\s*(?:\d{4}|present)?)?\)$""",
    RegexOption.IGNORE_CASE,
)

internal fun normalizedMangaTitle(title: String): String =
    Normalizer.normalize(title, Normalizer.Form.NFKC)
        .toNormalized()
        .replace(whitespace, " ")
        .trim()
        .lowercase(Locale.ROOT)

internal fun titleWithoutPublicationYear(title: String): String =
    publicationYearSuffix.replace(title.trim(), "")

internal fun groupMangaSearchResults(
    library: List<Manga>,
    hits: List<Manga>,
    sourceLinks: Map<ReadingSourceKey, Long> = emptyMap(),
): List<UnifiedMangaResult> = UnifiedSearchIndex(library).group(hits, sourceLinks)

/** Index the library once per library update, not once per source response. */
internal class UnifiedSearchIndex(library: List<Manga>) {
    private val savedByKey = buildMap {
        for (manga in library) {
            val key = manga.readingSourceKey
            if (key !in this) put(key, Candidate(manga, key))
        }
    }
    private val savedById = savedByKey.values.associateBy { it.manga.id }
    private val savedBySeries = savedByKey.values.groupBy { it.series }

    fun group(hits: List<Manga>, sourceLinks: Map<ReadingSourceKey, Long>): List<UnifiedMangaResult> =
        groups(hits, sourceLinks).map { it.result() }.toList()

    fun search(query: String, hits: List<Manga>, sourceLinks: Map<ReadingSourceKey, Long>): List<UnifiedMangaResult> {
        val exact = normalizedMangaTitle(query)
        val series = titleWithoutPublicationYear(exact)
        val hitKeys = hits.mapTo(hashSetOf()) { it.readingSourceKey }
        return groups(hits, sourceLinks)
            .mapNotNull { group ->
                val candidate = group.primary
                if (!group.containsAny(hitKeys) && !candidate.title.contains(exact)) {
                    val displayTitle = candidate.manga.title
                    if (displayTitle == candidate.manga.ogTitle || !normalizedMangaTitle(displayTitle).contains(exact)) {
                        return@mapNotNull null
                    }
                }
                val rank = when {
                    candidate.title == exact -> 0
                    candidate.series == series -> 1
                    else -> 2
                }
                group to rank
            }
            .sortedWith(compareBy({ !it.first.primary.manga.favorite }, { it.second }))
            .map { it.first.result() }
            .toList()
    }

    /** Match editions only when title, year, credits and existing links leave one candidate. */
    private fun groups(hits: List<Manga>, sourceLinks: Map<ReadingSourceKey, Long>): Sequence<EditionGroup> {
        val savedGroups = mutableMapOf<ReadingSourceKey, EditionGroup>()
        fun groupFor(saved: Candidate): EditionGroup = savedGroups.getOrPut(saved.key) { EditionGroup(saved) }

        val seen = hashSetOf<ReadingSourceKey>()
        val hitsBySeries = hits.asSequence().mapNotNull { hit ->
            val key = hit.readingSourceKey
            if (!seen.add(key) || key in savedByKey) return@mapNotNull null
            val linked = sourceLinks[key]?.let(savedById::get) ?: return@mapNotNull Candidate(hit, key)
            val group = groupFor(linked)
            if (!group.hasSource(hit.source)) group.add(hit, key)
            null
        }.groupBy { it.series }
        val found = mutableListOf<EditionGroup>()
        for ((series, seriesHits) in hitsBySeries) {
            val groups = savedBySeries[series].orEmpty().mapTo(mutableListOf(), ::groupFor)
            val candidates = groups.map { it.primary } + seriesHits
            val years = candidates.mapNotNullTo(hashSetOf()) { it.year }
            val onlyYear = years.singleOrNull()
            fun matchYear(candidate: Candidate) = candidate.year ?: onlyYear

            val conflictingCreditYears = candidates.groupBy(::matchYear).filterValues { editions ->
                val firstCredit = editions.firstOrNull { it.credit.isNotEmpty() }?.credit
                firstCredit != null && editions.any { it.credit.isNotEmpty() && it.credit != firstCredit }
            }.keys
            val ambiguous = buildSet {
                for (editions in candidates.groupBy { matchYear(it) to it.manga.source }.values) {
                    if (editions.size < 2) continue
                    if (editions.any { it.credit.isEmpty() }) {
                        addAll(editions)
                    } else {
                        editions.groupBy { it.credit }.values.filter { it.size > 1 }.forEach { addAll(it) }
                    }
                }
            }
            for (hit in seriesHits) {
                val year = matchYear(hit)
                val group = if (series.isBlank() || (year == null && years.size > 1) || hit in ambiguous) {
                    null
                } else {
                    groups.singleOrNull { candidateGroup ->
                        val candidate = candidateGroup.primary
                        matchYear(candidate) == year && candidate !in ambiguous &&
                            !candidateGroup.hasSource(hit.manga.source) &&
                            (year !in conflictingCreditYears || (hit.credit.isNotEmpty() && hit.credit == candidate.credit))
                    }
                }
                if (group != null) {
                    group.add(hit.manga, hit.key)
                } else {
                    val newGroup = EditionGroup(hit)
                    groups += newGroup
                    found += newGroup
                }
            }
        }
        return savedByKey.values.asSequence().map(::groupFor) + found.asSequence()
    }

    private class Candidate(val manga: Manga, val key: ReadingSourceKey) {
        val title = normalizedMangaTitle(manga.ogTitle)
        val series: String
        val year: String?
        val credit = manga.ogAuthor?.let(::normalizedMangaTitle).orEmpty()

        init {
            val suffix = publicationYearSuffix.find(title)
            series = suffix?.let { title.substring(0, it.range.first) } ?: title
            year = suffix?.groups?.get(1)?.value
        }
    }

    private class EditionGroup(val primary: Candidate) {
        private var alternatives: MutableList<Pair<Manga, ReadingSourceKey>>? = null

        fun hasSource(source: Long): Boolean = primary.manga.source == source ||
            alternatives?.any { it.first.source == source } == true

        fun containsAny(keys: Set<ReadingSourceKey>): Boolean = primary.key in keys ||
            alternatives?.any { it.second in keys } == true

        fun add(manga: Manga, key: ReadingSourceKey) {
            val editions = alternatives ?: mutableListOf<Pair<Manga, ReadingSourceKey>>().also { alternatives = it }
            editions += manga to key
        }

        fun result() = UnifiedMangaResult(listOf(primary.manga) + alternatives.orEmpty().map { it.first })
    }
}
