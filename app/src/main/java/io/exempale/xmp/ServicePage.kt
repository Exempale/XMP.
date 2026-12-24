package io.exempale.xmp

import android.annotation.SuppressLint
import android.webkit.WebSettings
import android.webkit.WebView
import java.net.URI

private val yandexHosts = setOf("yandex.ru", "yandex.com", "yandex.kz", "yandex.by", "yandex.uz", "ya.ru")
private val youtubeHosts = setOf("youtube.com", "google.com")

internal fun trustedPage(url: String, youtube: Boolean): Boolean {
    val uri = try {
        URI(url)
    } catch (_: java.net.URISyntaxException) {
        return false
    }
    val host = uri.host?.lowercase() ?: return false
    if (uri.scheme != "https" || uri.rawUserInfo != null || (uri.port != -1 && uri.port != 443)) return false
    val domains = if (youtube) youtubeHosts else yandexHosts
    return domains.any { host == it || host.endsWith(".$it") }
}

// Both sign-in pages need scripts. Their clients restrict top-level navigation to
// provider HTTPS domains. No local content, mixed content or native JS bridge.
@SuppressLint("SetJavaScriptEnabled")
internal fun WebView.configureServicePage() {
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
    settings.domStorageEnabled = true
    settings.javaScriptEnabled = true
}
