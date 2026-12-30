package eu.kanade.tachiyomi.util.manga

import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.domain.manga.models.Manga
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class MangaCoverMetadataTest {
    @Test
    fun `online search result without a database id skips cover metadata caching`() {
        val result = Manga.create("/series", "Comic", 1)

        MangaCoverMetadata.setRatioAndColors(result.id, "https://example.com/cover.jpg", result.favorite)

        assertNull(MangaCoverMetadata.getColors(result))
        assertNull(MangaCoverMetadata.getVibrantColor(result.id))
        assertNull(MangaCoverMetadata.getRatio(result))
    }
}
