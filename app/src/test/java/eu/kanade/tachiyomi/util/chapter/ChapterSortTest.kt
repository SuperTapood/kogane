package eu.kanade.tachiyomi.util.chapter

import eu.kanade.tachiyomi.data.database.models.Chapter
import eu.kanade.tachiyomi.data.database.models.History
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class ChapterSortTest {
    private val special = chapter(1, "Holiday Special")
    private val first = chapter(2, "Issue #1")
    private val last = chapter(56, "Issue #55")
    private val issues = listOf(special, first, last)

    @Test
    fun `restored Bone progress takes priority over the unread holiday special`() {
        last.last_page_read = 6
        assertSame(last, issues.nextUnreadChapter(emptyList()))
    }

    @Test
    fun `most recently started unread issue wins even when history is unordered`() {
        first.last_page_read = 2
        last.last_page_read = 6
        val history = listOf(history(last, 20), history(special, 30), history(first, 10))

        assertSame(last, issues.nextUnreadChapter(history))
        assertSame(first, issues.dropLast(1).nextUnreadChapter(history))
        assertSame(first, issues.nextUnreadChapter(emptyList()))
    }

    @Test
    fun `completed chapters never resume and untouched chapters keep reading order`() {
        assertSame(special, issues.nextUnreadChapter(emptyList()))
        special.read = true
        last.last_page_read = 50
        last.read = true
        assertSame(first, issues.nextUnreadChapter(listOf(history(last, 20))))
        first.read = true
        assertNull(issues.nextUnreadChapter(emptyList()))
    }

    private fun chapter(id: Long, name: String) = Chapter.create().apply {
        this.id = id
        this.name = name
        chapter_number = id.toFloat()
    }

    private fun history(chapter: Chapter, time: Long) = History.create(chapter).apply { last_read = time }
}
