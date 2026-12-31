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
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import co.touchlab.kermit.Logger
import eu.kanade.tachiyomi.util.system.setDefaultSettings
import kotlin.coroutines.resume
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

interface ReaderWebsite {
    suspend fun imageUrl(number: Int, refresh: Boolean = false): String?
    suspend fun imageData(url: String): ByteArray?
    fun close()
}

/** Read the website's displayed page when the extension's direct link fails. */
internal class BatCaveReader private constructor(
    private val context: Context,
    private val chapter: String,
) : ReaderWebsite {
    private var browser: WebView? = null
    private var pending: CompletableDeferred<ByteArray?>? = null
    private val canReceiveImages by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)
    }

    override suspend fun imageUrl(number: Int, refresh: Boolean): String? = withContext(Dispatchers.Main.immediate) {
        val url = "$chapter#page-$number"
        // Loading the same hash can leave both an expired document and a cached placeholder
        // in place. An explicit Retry gets a new document without clearing other sites' data.
        if (refresh) destroyBrowser()
        val view = browser ?: createBrowser().also { browser = it }
        view.settings.cacheMode = if (refresh) WebSettings.LOAD_NO_CACHE else WebSettings.LOAD_DEFAULT
        view.loadUrl(url)
        val result = withTimeoutOrNull(10_000) {
            var candidate: String? = null
            var restoredPage = false
            while (candidate == null) {
                delay(150)
                if (browser !== view) break
                // A first visit can return through the site's landing page without the fragment.
                // Only restore it on the original chapter, once, after the navigation completes.
                if (!restoredPage && view.url == chapter && view.progress == 100) {
                    restoredPage = true
                    view.loadUrl(url)
                    continue
                }
                if (view.url != url || view.progress != 100) continue
                val value = suspendCancellableCoroutine<String> { continuation ->
                    view.evaluateJavascript(
                        """
                        (() => {
                            if (document.readyState !== 'complete' || location.href !== ${JsonPrimitive(url)}) return '';
                            const img = document.querySelector('img.reader__item[alt="Page: $number"]');
                            return img?.currentSrc || img?.src || '';
                        })()
                        """.trimIndent(),
                    ) { continuation.resume(it) }
                }
                val src = Json.parseToJsonElement(value).jsonPrimitive.content
                if (src.isNotEmpty() && matchesPage(src, chapter, number)) candidate = src
            }
            candidate
        }
        if (result == null) {
            Logger.w { "BatCaveReader could not locate a matching image" }
            destroyBrowser()
        }
        result
    }

    // The site may display the same URL that the extension failed to load. Only accept a
    // CORS-readable image from the validated reader link. Never expose a native request API.
    override suspend fun imageData(url: String): ByteArray? = withContext(Dispatchers.Main.immediate) {
        val view = browser ?: return@withContext null
        val page = view.url?.substringAfter("#page-")?.toIntOrNull() ?: return@withContext null
        if (!canReceiveImages || view.url != "$chapter#page-$page" || !matchesPage(url, chapter, page)) {
            return@withContext null
        }
        val reply = CompletableDeferred<ByteArray?>()
        pending = reply
        try {
            view.evaluateJavascript(
                """
                (async () => {
                    try {
                        // On a first visit the site's service worker may still be activating.
                        const workers = navigator.serviceWorker;
                        if (workers && !workers.controller) {
                            const registration = await workers.getRegistration();
                            if (registration?.installing || registration?.waiting) {
                                await Promise.race([workers.ready, new Promise(resolve => setTimeout(resolve, 1500))]);
                            }
                        }
                        if (location.href !== ${JsonPrimitive("$chapter#page-$page")}) throw Error();
                        const response = await fetch(${JsonPrimitive(url)}, {redirect: 'error'});
                        if (!response.ok || !response.headers.get('Content-Type')?.startsWith('image/')) {
                            throw Error();
                        }
                        const blob = await response.blob();
                        if (blob.size < 12 || blob.size > $MAX_BYTES) throw Error();
                        koganePage.postMessage(await blob.arrayBuffer());
                    } catch (_) {
                        koganePage.postMessage('failed');
                    }
                })()
                """.trimIndent(),
                null,
            )
            withTimeoutOrNull(10_000) { reply.await() }.also {
                if (it == null) {
                    Logger.w { "BatCaveReader received no readable image" }
                    destroyBrowser()
                }
            }
        } finally {
            pending = null
        }
    }

    private fun createBrowser() = WebView(context).apply {
        // The extension's HTTP client uses the default WebView cookie jar. Keep the site's
        // own reader state in one persistent profile, independent of extension requests.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            WebViewCompat.setProfile(this, "KoganeBatCave")
        }
        setDefaultSettings()
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.loadsImagesAutomatically = false
        if (canReceiveImages) {
            WebViewCompat.addWebMessageListener(this, "koganePage", setOf(SITE)) { view, message, _, mainFrame, _ ->
                if (mainFrame && view === browser && view.url?.substringBefore('#') == chapter) {
                    val bytes = if (message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) message.arrayBuffer else null
                    pending?.complete(bytes?.takeIf { it.size in 12..MAX_BYTES })
                }
            }
        }
        webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (browser === view) destroyBrowser()
                return true
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                !request.isForMainFrame || !isReaderNavigation(request.url.toString(), chapter)

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                if (uri.scheme == "https" && (uri.host == "batcave.biz" || uri.host == "img.batcave.biz")) {
                    return null
                }
                return WebResourceResponse("text/plain", "UTF-8", byteArrayOf().inputStream())
            }
        }
    }

    override fun close() {
        Handler(Looper.getMainLooper()).post { destroyBrowser() }
    }

    private fun destroyBrowser() {
        pending?.complete(null)
        browser?.destroy()
        browser = null
    }

    companion object {
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val SITE = "https://batcave.biz"
        private val chapterPath = Regex("/reader/[0-9]+/[0-9]+")

        fun create(context: Context, site: String, path: String): BatCaveReader? {
            if (site.trimEnd('/') != SITE || !chapterPath.matches(path)) return null
            return BatCaveReader(context.applicationContext, SITE + path)
        }

        internal fun isReaderNavigation(target: String, chapter: String): Boolean =
            target.substringBefore('#') == chapter || target.substringBefore('?').substringBefore('#') == "$SITE/_c"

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
