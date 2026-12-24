package io.exempale.xmp

import androidx.core.net.toUri

import android.app.Activity
import androidx.core.view.WindowInsetsCompat.Type
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import java.security.SecureRandom
import android.util.Base64

class MusicOAuthActivity : Activity() {
    private lateinit var browser: WebView
    private val redirect = "https://music.yandex.ru/"
    private val state = Base64.encodeToString(
        ByteArray(32).also { SecureRandom().nextBytes(it) },
        Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP
    )
    private var completed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        browser = WebView(this)
        val container = android.widget.FrameLayout(this)
        container.addView(browser)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(container) { view, insets ->
            val safe = insets.getInsets(Type.systemBars() or Type.displayCutout() or Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        setContentView(container)
        browser.configureServicePage()
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                return accept(request.url) || !trustedPage(request.url.toString(), youtube = false)
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!trustedPage(url, youtube = false) || accept(url.toUri())) view.stopLoading()
            }
        }
        browser.loadUrl("https://oauth.yandex.ru/authorize".toUri().buildUpon()
            .appendQueryParameter("response_type", "token")
            .appendQueryParameter("client_id", "23cabbbdc6cd418abb4b39c32c41195d")
            .appendQueryParameter("redirect_uri", redirect)
            .appendQueryParameter("state", state)
            .build().toString())
    }

    private fun accept(uri: Uri): Boolean {
        if (uri.scheme != "https" || uri.host != "music.yandex.ru" ||
            uri.port !in listOf(-1, 443) || uri.path.orEmpty() !in listOf("", "/")) return false
        val fragment = uri.encodedFragment ?: return false
        val params = "https://localhost/?$fragment".toUri()
        val token = params.getQueryParameter("access_token")
        if (token.isNullOrBlank() && params.getQueryParameter("error") == null) return false
        if (!completed) {
            completed = true
            if (!token.isNullOrBlank() && params.getQueryParameter("state") == state) {
                setResult(RESULT_OK, Intent().putExtra("token", token))
            }
            finish()
        }
        return true
    }

    override fun onDestroy() {
        browser.stopLoading()
        (browser.parent as? android.view.ViewGroup)?.removeView(browser)
        browser.destroy()
        super.onDestroy()
    }
}
