package yokai.domain.manga

import eu.kanade.tachiyomi.data.database.models.create
import eu.kanade.tachiyomi.domain.manga.models.Manga
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class UnifiedMangaSearchTest {
    @Test
    fun `normalized title matches use the saved edition`() {
        val saved = edition(1, "/saved", "Witch’s  Hat", favorite = true)
        val hit = edition(2, "/alternate", "  ＷＩＴＣＨ'S HAT ")

        val result = groupMangaSearchResults(listOf(saved), listOf(hit, hit)).single()

        assertEquals(saved, result.manga)
        assertEquals(listOf(saved, hit), result.editions)
    }

    @Test
    fun `series with an optional publication year use the saved edition`() {
        val saved = edition(1, "/absolute-batman", "Absolute Batman (2024-)", "DC", favorite = true)
        val hit = edition(2, "/absolute-batman", "Absolute Batman")

        val result = groupMangaSearchResults(listOf(saved), listOf(hit)).single()
        assertEquals(listOf(saved, hit), result.editions)
        assertEquals("Absolute Batman", titleWithoutPublicationYear(saved.ogTitle))
    }

    @Test
    fun `a title shared by different publication years leaves undated matches separate`() {
        val older = edition(1, "/batman-1940", "Batman (1940)", "DC")
        val current = edition(1, "/batman-2016", "Batman (2016)", "DC")
        val match = edition(2, "/batman-2016", "Batman (2016–Present)")
        val undated = edition(3, "/batman", "Batman")

        val groups = groupMangaSearchResults(emptyList(), listOf(older, current, match, undated))
        assertEquals(listOf(listOf(older), listOf(current, match), listOf(undated)), groups.map { it.editions })
    }

    @Test
    fun `different creators and an unknown creator stay separate`() {
        val first = edition(1, "/first", "Blue", "First Creator")
        val second = edition(2, "/second", "Blue", "Second Creator")
        val unknown = edition(3, "/unknown", "Blue")
        val matching = edition(4, "/matching", "Blue", "first creator")

        val groups = groupMangaSearchResults(emptyList(), listOf(first, second, unknown, matching))

        assertEquals(listOf(listOf(first, matching), listOf(second), listOf(unknown)), groups.map { it.editions })
    }

    @Test
    fun `multiple candidates from one source are kept separate when ambiguous`() {
        val single = edition(1, "/match", "Batman")
        val first = edition(2, "/first", "Batman")
        val second = edition(2, "/second", "Batman")

        val groups = groupMangaSearchResults(emptyList(), listOf(single, first, second))

        assertEquals(3, groups.size)
        assertTrue(groups.all { it.editions.size == 1 })
    }

    @Test
    fun `existing library records stay distinct and known source links survive a title change`() {
        val saved = edition(1, "/saved", "Blue", favorite = true)
        val other = edition(2, "/other", "Blue", favorite = true)
        val linked = edition(3, "/linked", "The blue story")
        val ambiguous = edition(4, "/ambiguous", "Blue")

        val groups = groupMangaSearchResults(
            listOf(saved, other),
            listOf(linked, ambiguous),
            mapOf(linked.readingSourceKey to saved.id!!),
        )

        assertEquals(listOf(listOf(saved, linked), listOf(other), listOf(ambiguous)), groups.map { it.editions })
    }

    @Test
    fun `indexed search ranks saved exact and series matches before saved aliases and external results`() {
        val alias = object : Manga by edition(1, "/alias", "Another Story", favorite = true) {
            override var title = "Signal Courier Archive"
        }
        val year = edition(2, "/year", "Signal Courier (2024-)", favorite = true)
        val exact = edition(3, "/exact", "Signal Courier", favorite = true)
        val external = edition(4, "/external", "Unrelated network hit")
        val library = UnifiedSearchIndex(listOf(alias, year, exact))

        val rows = library.search(" Signal  Courier ", listOf(external), emptyMap())
        val searchAgain = library.search(" Signal  Courier ", emptyList(), emptyMap())

        assertEquals(listOf(exact, year, alias, external), rows.map { it.manga })
        assertEquals(listOf(exact, year, alias), searchAgain.map { it.manga })
    }

    @Test
    fun `late source details preserve library state`() {
        val saved = edition(1, "/saved", "Blue", favorite = true)
        val update = saved.toSourceDetailsUpdate()

        assertEquals("Blue", update.title)
        assertNull(update.favorite)
        assertNull(update.dateAdded)
        assertNull(update.viewerFlags)
        assertNull(update.chapterFlags)
    }

    private fun edition(
        source: Long,
        url: String,
        title: String,
        author: String? = null,
        favorite: Boolean = false,
    ): Manga = Manga.create(url, title, source).apply {
        id = source
        this.ogAuthor = author
        this.favorite = favorite
    }
}
