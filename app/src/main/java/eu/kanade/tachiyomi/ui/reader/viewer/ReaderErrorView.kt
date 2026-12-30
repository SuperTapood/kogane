package eu.kanade.tachiyomi.ui.reader.viewer

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout
import androidx.core.view.isVisible
import eu.kanade.tachiyomi.databinding.ReaderErrorBinding
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.viewer.pager.PagerViewer
import eu.kanade.tachiyomi.ui.webview.WebViewActivity
import eu.kanade.tachiyomi.util.system.openInBrowser
import yokai.i18n.MR
import yokai.util.lang.getString

class ReaderErrorView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LinearLayout(context, attrs) {
    lateinit var binding: ReaderErrorBinding
        private set

    var viewer: PagerViewer? = null
        set(value) {
            field = value
            binding.actionRetry.viewer = viewer
            binding.actionOpenInWebView.viewer = viewer
            binding.actionOpenInBrowser.viewer = viewer
        }

    override fun onFinishInflate() {
        super.onFinishInflate()
        binding = ReaderErrorBinding.bind(this)
    }

    fun configureView(url: String?, page: ReaderPage?): ReaderErrorBinding {
        binding.errorMessage.text = when (page?.imageFailure) {
            ReaderPage.ImageFailure.Placeholder -> context.getString(MR.strings.reader_placeholder, page.number)
            ReaderPage.ImageFailure.Unavailable -> context.getString(MR.strings.reader_unavailable, page.number)
            ReaderPage.ImageFailure.RateLimited -> context.getString(MR.strings.reader_rate_limited)
            null -> context.getString(MR.strings.decode_image_error)
        }
        binding.actionOpenInBrowser.isVisible = page?.imageFailure != null &&
            page.imageFailure != ReaderPage.ImageFailure.RateLimited &&
            url?.startsWith("https://batcave.biz/reader/") == true
        if (binding.actionOpenInBrowser.isVisible && url != null) {
            binding.actionOpenInBrowser.setOnClickListener {
                if (!context.openInBrowser(url, forceBrowser = true, fullBrowser = false)) {
                    context.openInBrowser(url, forceBrowser = true, fullBrowser = true)
                }
            }
        }
        if (url?.startsWith("http", true) == true) {
            binding.actionOpenInWebView.isVisible = true
            binding.actionOpenInWebView.setOnClickListener {
                context.startActivity(WebViewActivity.newIntent(context, url))
            }
        } else {
            binding.actionOpenInWebView.isVisible = false
        }
        binding.root.isVisible = true
        return binding
    }
}
