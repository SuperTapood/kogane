package eu.kanade.tachiyomi.debug

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import eu.kanade.tachiyomi.source.UnmeteredSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.online.HttpSource
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

internal enum class DemoSeries(val slug: String, val title: String) {
    LANTERN_LIBRARY("lantern-library", "Lantern Library"),
    SIGNAL_COURIER("signal-courier", "Signal Courier"),
}

internal class DemoSource(
    override val id: Long,
    override val name: String,
    slug: String,
    private val panelColor: Int,
    private val requiresWebView: Boolean = false,
) : HttpSource(), UnmeteredSource {
    override val baseUrl = "https://$slug.kogane.test"
    override val lang = "en"
    override val supportsLatest = false
    private val pageImages = ConcurrentHashMap<Triple<DemoSeries, String, Int>, ByteArray>()

    fun createManga(series: DemoSeries): SManga = SManga.create().apply {
        url = "/${series.slug}"
        title = series.title
        author = "Kogane Demo"
        description = "Two sample chapters for testing the reader and switching sources."
        status = SManga.COMPLETED
    }

    override suspend fun getPopularManga(page: Int): MangasPage = getSearchManga(page, "", FilterList())

    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
        val matches = if (page == 1) {
            val term = query.trim()
            DemoSeries.entries.filter { it.title.contains(term, ignoreCase = true) }.map(::createManga)
        } else {
            emptyList()
        }
        return MangasPage(matches, false)
    }

    override suspend fun getMangaDetails(manga: SManga): SManga {
        val series = DemoSeries.entries.first { "/${it.slug}" == manga.url }
        return createManga(series).apply { initialized = true }
    }

    override suspend fun getChapterList(manga: SManga): List<SChapter> =
        (2 downTo 1).map { number ->
            SChapter.create().apply {
                url = "$baseUrl${manga.url}/chapter-$number"
                name = "Chapter $number"
                chapter_number = number.toFloat()
            }
        }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        if (requiresWebView) throw IOException("Simulated WebView requirement from $name")
        return List(3) { index ->
            val url = "${chapter.url}/page-${index + 1}.png"
            Page(index, url, url)
        }
    }

    override suspend fun getImage(page: Page): Response {
        val request = Request.Builder().url(page.imageUrl ?: page.url).build()
        val (slug, chapter) = request.url.pathSegments
        val series = DemoSeries.entries.first { it.slug == slug }
        val number = chapter.removePrefix("chapter-")
        val image = if ((number == "1" || number == "2") && page.number in 1..3) {
            pageImages.computeIfAbsent(Triple(series, number, page.number)) { (title, chapterNumber, pageNumber) ->
                drawPage(title.title, chapterNumber, pageNumber)
            }
        } else {
            drawPage(series.title, number, page.number)
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(image.toResponseBody("image/png".toMediaType()))
            .build()
    }

    private fun drawPage(title: String, chapter: String, page: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(480, 720, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            canvas.drawColor(Color.rgb(248, 240, 221))

            paint.color = panelColor
            canvas.drawRoundRect(24f, 24f, 456f, 550f, 16f, 16f, paint)
            paint.color = Color.rgb(250, 199, 106)
            val lanternX = 120f + page * 60f
            canvas.drawCircle(lanternX, 230f, 58f, paint)
            paint.color = Color.rgb(29, 38, 44)
            canvas.drawRect(65f, 384f, 415f, 391f, paint)
            canvas.drawRect(85f, 420f, 395f, 427f, paint)

            paint.typeface = Typeface.create("serif", Typeface.BOLD)
            paint.textSize = 38f
            canvas.drawText(title, 32f, 608f, paint)
            paint.typeface = Typeface.DEFAULT
            paint.textSize = 24f
            canvas.drawText("Chapter $chapter · Page $page", 32f, 651f, paint)
            canvas.drawText(name, 32f, 685f, paint)

            ByteArrayOutputStream().use { output ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
                output.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }
}
