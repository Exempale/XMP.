package io.exempale.xmp

import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import io.exempale.provider.Sources

class ServiceAuthActivity : ComponentActivity() {
    private val service by lazy { intent.getStringExtra("service").orEmpty() }
    private val watchId by lazy {
        intent.getStringExtra("watchId")?.takeIf { service == Sources.YOUTUBE && it.matches(Regex("[A-Za-z0-9_-]{11}")) }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val cookies = CookieManager.getInstance()
        cookies.setAcceptCookie(true)
        enableEdgeToEdge()
        setContent { AuthScreen() }
    }

    @Composable
    private fun AuthScreen() {
        Column(Modifier.fillMaxSize().background(Color(0xff0d0d0f)).safeDrawingPadding().imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when (service) {
                        Sources.YOUTUBE -> if (watchId == null) "Вход в YouTube Music" else "YouTube Music"
                        else -> "Вход"
                    },
                    Modifier.weight(1f),
                    color = Color.White,
                    fontSize = 17.sp,
                )
                Button(
                    { complete() },
                    colors = ButtonDefaults.buttonColors(containerColor = Ruby),
                ) {
                    Text("Готово")
                }
            }
            if (watchId == null) Text(
                when (service) {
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
                        configureServicePage()
                        if (watchId != null) settings.mediaPlaybackRequiresUserGesture = false
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView, request: android.webkit.WebResourceRequest
                            ): Boolean = request.isForMainFrame && !trustedPage(request.url.toString(), youtube = true)

                            override fun onPageStarted(view: WebView, url: String, icon: android.graphics.Bitmap?) {
                                if (!trustedPage(url, youtube = true)) view.stopLoading()
                            }
                        }
                        loadUrl(watchId?.let { "https://music.youtube.com/watch?v=$it" } ?: "https://music.youtube.com/")
                    }
                },
                modifier = Modifier.fillMaxSize(),
                onRelease = { it.stopLoading(); it.destroy() },
            )
        }
    }

    private fun complete() {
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
