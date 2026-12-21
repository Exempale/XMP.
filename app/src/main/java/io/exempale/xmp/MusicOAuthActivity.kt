package io.exempale.xmp

import android.app.Activity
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
        setContentView(browser)
        browser.settings.javaScriptEnabled = true
        browser.settings.domStorageEnabled = true
        browser.settings.allowFileAccess = false
        browser.settings.allowContentAccess = false
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return false
                return accept(request.url) || request.url.scheme != "https"
            }
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (accept(Uri.parse(url))) view.stopLoading()
            }
        }
        browser.loadUrl(Uri.parse("https://oauth.yandex.ru/authorize").buildUpon()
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
        val params = Uri.parse("https://localhost/?$fragment")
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
        browser.destroy()
        super.onDestroy()
    }
}
