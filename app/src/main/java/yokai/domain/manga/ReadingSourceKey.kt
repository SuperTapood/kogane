package yokai.domain.manga

import eu.kanade.tachiyomi.domain.manga.models.Manga

data class ReadingSourceKey(val source: Long, val url: String)

val Manga.readingSourceKey: ReadingSourceKey
    get() = ReadingSourceKey(source, url)
