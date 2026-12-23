package io.exempale.xmp

import android.annotation.SuppressLint
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.exempale.provider.Sources

/**
 * Вход в SoundCloud и YouTube Music через WebView, как рекомендуют SoundcloudPy и ytmusicapi:
 * после входа пользователя перехватываются client_id и oauth_token SoundCloud либо cookie
 * сессии music.youtube.com (SAPISID), из которых собирается авторизация внутреннего API.
 */
class ServiceAuthActivity : ComponentActivity() {
    private val service by lazy { intent.getStringExtra("service").orEmpty() }
    private val watchId by lazy {
        intent.getStringExtra("watchId")?.takeIf { service == Sources.YOUTUBE && it.matches(Regex("[A-Za-z0-9_-]{11}")) }
    }
    private var soundcloudClientId by mutableStateOf<String?>(null)

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        setContent { AuthScreen() }
    }

    @Composable
    private fun AuthScreen() {
        Column(Modifier.fillMaxSize().background(Color(0xff0d0d0f))) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when (service) {
                        Sources.SOUNDCLOUD -> "Вход в SoundCloud"
                        Sources.YOUTUBE -> if (watchId == null) "Вход в YouTube Music" else "YouTube Music"
                        else -> "Вход"
                    },
                    Modifier.weight(1f),
                    color = Color.White,
                    fontSize = 17.sp,
                )
                Button(
                    { finish() },
                    colors = ButtonDefaults.buttonColors(containerColor = Ruby),
                ) {
                    Text("Готово")
                }
            }
            if (watchId == null) Text(
                when (service) {
                    Sources.SOUNDCLOUD -> "Войдите, затем нажмите «Готово»"
                    Sources.YOUTUBE -> "Войдите в аккаунт Google, затем нажмите «Готово»"
                    else -> ""
                },
                Modifier.padding(horizontal = 14.dp),
                color = Ink,
                fontSize = 12.sp,
            )
            AndroidView(
                factory = { context ->
                    WebView(context).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        if (watchId != null) settings.mediaPlaybackRequiresUserGesture = false
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient =
                            object : WebViewClient() {
                                // client_id веб-клиента SoundCloud живёт в адресах api-v2.
                                override fun shouldInterceptRequest(
                                    view: WebView,
                                    request: WebResourceRequest,
                                ): WebResourceResponse? {
                                    if (request.url.host == "api-v2.soundcloud.com") {
                                        request.url.getQueryParameter("client_id")?.let {
                                            soundcloudClientId = it
                                        }
                                    }
                                    return null
                                }
                            }
                        loadUrl(watchId?.let { "https://music.youtube.com/watch?v=$it" } ?: loginUrl(service))
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.stopLoading(); it.destroy() },
            )
        }
    }

    override fun finish() {
        val payload = if (watchId == null) capture() else null
        if (payload != null) {
            intent.putExtra("payload", payload)
            setResult(RESULT_OK, intent)
        } else {
            setResult(RESULT_CANCELED)
        }
        super.finish()
    }

    /** Итоговый payload для connectService; null — вход не завершён. */
    private fun capture(): String? {
        val manager = CookieManager.getInstance()
        return when (service) {
            Sources.SOUNDCLOUD -> {
                val clientId = soundcloudClientId
                val jar = manager.getCookie("https://soundcloud.com").orEmpty()
                val token =
                    jar.split(";")
                        .map { it.trim() }
                        .firstOrNull { it.startsWith("oauth_token=") }
                        ?.substringAfter("=")
                if (clientId.isNullOrBlank()) null
                else listOf(clientId, token.orEmpty()).joinToString("\n")
            }
            Sources.YOUTUBE -> {
                val jar = manager.getCookie("https://music.youtube.com").orEmpty()
                jar.takeIf { raw ->
                    raw.split(';').any { entry ->
                        entry.trim().substringBefore('=') in setOf("SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID") &&
                            entry.substringAfter('=', "").isNotBlank()
                    }
                }
            }
            else -> null
        }
    }
}

/** Адрес входа, который пользователь открывает в приложении. */
private fun loginUrl(service: String) =
    when (service) {
        Sources.SOUNDCLOUD -> "https://soundcloud.com/signin"
        else -> "https://music.youtube.com/"
    }
