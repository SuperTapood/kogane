package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

interface ReaderWebsite {
    suspend fun imageUrl(number: Int, rejectedUrl: String): String?
    fun close()
}

/** Consult the reader's displayed image only when a direct download returned a striped placeholder. */
internal class BatCaveReader private constructor(
    private val context: Context,
    private val chapter: String,
) : ReaderWebsite {
    private var browser: WebView? = null

    override suspend fun imageUrl(number: Int, rejectedUrl: String): String? = withContext(Dispatchers.Main.immediate) {
        val url = "$chapter#page-$number"
        val view = browser ?: createBrowser().also { browser = it }
        view.loadUrl(url)
        val result = withTimeoutOrNull(10_000) {
            var candidate: String? = null
            while (candidate == null) {
                delay(150)
                if (browser !== view) break
                if (view.url != url) continue
                val value = suspendCancellableCoroutine<String> { continuation ->
                    view.evaluateJavascript(
                        """document.querySelector('img.reader__item[alt="Page: $number"]')?.src || ''""",
                    ) { continuation.resume(it) }
                }
                val src = Json.parseToJsonElement(value).jsonPrimitive.content
                if (src.isNotEmpty() && matchesPage(src, chapter, number)) candidate = src
            }
            candidate
        }
        if (result == null || result == rejectedUrl) destroyBrowser()
        result?.takeUnless { it == rejectedUrl }
    }

    private fun createBrowser() = WebView(context).apply {
        setDefaultSettings()
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.loadsImagesAutomatically = false
        settings.cacheMode = WebSettings.LOAD_NO_CACHE
        webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (browser === view) destroyBrowser()
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                request.url.toString().substringBefore('#') != chapter

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.scheme == "https" && (uri.host == "batcave.biz" || uri.host == "img.batcave.biz")) {
                    return null
                }
                return WebResourceResponse("text/plain", null, null)
            }
        }
    }

    override fun close() {
        Handler(Looper.getMainLooper()).post { destroyBrowser() }
    }

    private fun destroyBrowser() {
        browser?.destroy()
        browser = null
    }

    companion object {
        private const val SITE = "https://batcave.biz"
        private val chapterPath = Regex("/reader/[0-9]+/[0-9]+")

        fun create(context: Context, site: String, path: String): BatCaveReader? {
            if (site.trimEnd('/') != SITE || !chapterPath.matches(path)) return null
            return BatCaveReader(context.applicationContext, SITE + path)
        }

        internal fun matchesPage(src: String, chapter: String, number: Int): Boolean {
            val url = src.toHttpUrlOrNull() ?: return false
            if (!url.isHttps || url.host != "img.batcave.biz" || url.port != 443 ||
                url.username.isNotEmpty() || url.password.isNotEmpty()
            ) return false
            val parts = url.pathSegments
            return parts.size == 5 && parts[0] == "img" &&
                "$SITE/reader/${parts[2]}/${parts[3]}" == chapter && parts[4].startsWith("$number-")
        }
    }
}
